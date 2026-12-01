package com.data.profile.web.agent.core;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.config.AgentProperties;
import com.data.profile.web.agent.dto.AgentChatTurn;
import com.data.profile.web.agent.dto.HistoryTurnVO;
import com.data.profile.web.agent.intent.IntentResult;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.router.IntentRouter;
import com.data.profile.web.agent.router.SlotExtractor;
import com.data.profile.web.agent.router.SlotResolver;
import com.data.profile.web.agent.support.AgentMonitorLog;
import com.data.profile.web.agent.workflow.ExecutionPlan;
import com.data.profile.web.agent.workflow.GroupWorkflowAgent;
import com.data.profile.web.dao.AgentTaskStateMapper;
import com.data.profile.web.dao.AgentTraceMapper;
import com.data.profile.web.model.AgentTaskState;
import com.data.profile.web.model.AgentTrace;
import com.data.profile.web.security.UserContext;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 功能：AI 助手对话编排服务。
 *
 * <p>职责：
 * <ol>
 *   <li>会话轮次编排：{@link #beginTurn} 完成会话归属解析与用户消息落盘，
 *       {@link #continueTurn} 从 MySQL 加载上下文快照并发起流式对话；</li>
 *   <li>把请求线程捕获的 {@link UserContext} 写入 {@link RuntimeContext}，供工具方法注入；</li>
 *   <li>流式过程中累积助手回复与工具调用轨迹，流结束时持久化助手轮次并刷新会话活跃时间。</li>
 * </ol>
 *
 * <p>会话历史已持久化到 MySQL（{@link AgentSessionService}），重启不丢、支持列表与回放。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Service
public class ProfileAgentService {

    /** 助手消息署名 */
    public static final String AGENT_NAME = "profile-copilot";

    /** 澄清事件名（CustomEvent name，前端据此渲染澄清问句卡片） */
    public static final String CLARIFY_EVENT = "clarify";
    /** 计划预览事件名（CustomEvent name，前端据此渲染 Plan 预览 + 审批卡片） */
    public static final String PLAN_PREVIEW_EVENT = "plan_preview";
    /** slot 解析阶段 trace 标识 */
    private static final String PHASE_SLOT = "slot";
    /** plan 生成阶段 trace 标识 */
    private static final String PHASE_PLAN = "plan";

    /** 工具步骤状态：调用中 */
    private static final String STEP_RUNNING = "running";
    /** 工具步骤状态：成功 */
    private static final String STEP_SUCCESS = "success";
    /** 工具步骤状态：失败 */
    private static final String STEP_ERROR = "error";

    @Resource
    private ReActAgent profileReActAgent;
    @Resource
    private ReActAgent metaQaAgent;
    @Resource
    private AgentProperties agentProperties;
    @Resource
    private AgentSessionService agentSessionService;
    @Resource
    private DashScopeChatModel dashScopeChatModel;
    @Resource
    private IntentRouter intentRouter;
    @Resource
    private SlotExtractor slotExtractor;
    @Resource
    private SlotResolver slotResolver;
    @Resource
    private GroupWorkflowAgent groupWorkflowAgent;
    @Resource
    private AgentTaskStateMapper agentTaskStateMapper;
    @Resource
    private AgentTraceMapper agentTraceMapper;

    /** 正在回复中的会话集合（会话级并发防护：同一会话同时只允许一轮对话） */
    private final Set<String> activeSessions = ConcurrentHashMap.newKeySet();

    /** 标题生成异步线程池（避免阻塞对话流） */
    private final ExecutorService titleExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "agent-title-gen");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        titleExecutor.shutdownNow();
    }

    /**
     * 生成/规范化会话ID（仅做空值兜底，归属解析在 {@link #beginTurn} 完成）。
     */
    public String resolveSessionId(String sessionId) {
        return StringUtils.isNotBlank(sessionId) ? sessionId : UUID.randomUUID().toString();
    }

    /**
     * 开启一轮对话：解析/创建会话（首条消息生成标题）、落盘用户消息。
     *
     * <p>会话级并发防护：同一会话正在回复时拒绝新一轮，避免上下文互相污染与 turn_no 竞态。</p>
     *
     * @param sessionId   前端传入的会话ID（可为空）
     * @param message     用户消息
     * @param userContext 请求线程捕获的用户上下文
     * @return 本轮对话句柄（含真实 sessionId 与用户/助手消息序号）
     */
    public AgentChatTurn beginTurn(String sessionId, String message, UserContext userContext) {
        String userId = userContext.getUser().getUserId();
        String sid = agentSessionService.resolveOrCreate(sessionId, userId, message);
        acquireSessionLock(sid);
        try {
            int userTurnNo = agentSessionService.nextTurnNo(sid);
            agentSessionService.saveUserTurn(sid, message, userTurnNo);
            // Phase 0 shadow：仅在正式路由未开启时异步分类抽检，避免与 Phase 1 live 分类重复调用模型
            if (!agentProperties.isRouterLiveEnabled()) {
                intentRouter.classifyShadowAsync(sid, userTurnNo, userId, message);
            }
            return new AgentChatTurn(sid, userTurnNo, userTurnNo + 1);
        } catch (RuntimeException e) {
            releaseSession(sid);
            throw e;
        }
    }

    /**
     * 开启一轮「重新生成」：复用最后一条用户消息，删除旧助手回复后重新流式作答。
     *
     * @return 轮次句柄；会话不存在/归属他人/无可重生成消息时返回 {@code null}
     */
    public AgentChatTurn beginRegenerateTurn(String sessionId, UserContext userContext) {
        if (StringUtils.isBlank(sessionId)) {
            return null;
        }
        String userId = userContext.getUser().getUserId();
        // 先加锁再做变更：避免加锁失败（会话忙）时已删除旧回复造成数据丢失
        acquireSessionLock(sessionId);
        AgentChatTurn turn;
        try {
            turn = agentSessionService.prepareRegenerateTurn(sessionId, userId);
        } catch (RuntimeException e) {
            releaseSession(sessionId);
            throw e;
        }
        if (turn == null) {
            releaseSession(sessionId);
            return null;
        }
        return turn;
    }

    /**
     * 释放会话并发锁（供 Controller 在订阅前异常时兜底调用）。
     */
    public void releaseSession(String sessionId) {
        if (sessionId != null) {
            activeSessions.remove(sessionId);
        }
    }

    private void acquireSessionLock(String sessionId) {
        if (!activeSessions.add(sessionId)) {
            throw new IllegalStateException("当前会话正在回复中，请等待完成或先停止后再试");
        }
    }

    /**
     * 发起流式对话：从 MySQL 加载最近 N 条历史作为模型上下文快照。
     *
     * @param turn        {@link #beginTurn} 产出的轮次句柄
     * @param userContext 请求线程捕获的用户上下文
     * @return AgentScope 事件流
     */
    public Flux<AgentEvent> continueTurn(AgentChatTurn turn, UserContext userContext) {
        String sessionId = turn.getSessionId();
        String userId = userContext.getUser().getUserId();
        int userTurnNo = turn.getUserTurnNo();
        List<Msg> loaded = agentSessionService.loadContext(sessionId, agentProperties.getMaxHistoryMessages());
        // Phase 3 记忆加固：按 token 预算从最旧历史裁剪，始终保留最后一条（本轮用户消息）
        List<Msg> snapshot = trimToTokenBudget(loaded, agentProperties.getMaxContextTokens());
        String userMessage = lastUserText(snapshot);

        RuntimeContext runtimeContext = RuntimeContext.builder()
                .sessionId(sessionId)
                .userId(userId)
                .put(UserContext.class, userContext)
                .build();

        StringBuilder replyAccumulator = new StringBuilder();
        List<HistoryTurnVO.ToolStep> trace = Collections.synchronizedList(new ArrayList<>());
        ThinkingTracker thinking = new ThinkingTracker();
        boolean firstTurn = userTurnNo <= 1;

        // 监督者路由：在订阅时（boundedElastic 线程）同步分类并按意图分发到专家 Agent，绝不阻塞请求线程
        return Flux.defer(() -> routeAndStream(sessionId, userTurnNo, userId, userMessage, snapshot, runtimeContext, userContext))
                .doOnNext(event -> collect(event, replyAccumulator, trace, thinking))
                .doFinally(signal -> {
                    // 无论正常完成/用户中断(cancel)/异常，都释放并发锁并落盘助手轮次，保证前后端一致
                    releaseSession(sessionId);
                    finalizeTrace(trace);
                    thinking.close();
                    String reply = replyAccumulator.toString();
                    String status;
                    String content;
                    if (signal == SignalType.CANCEL) {
                        status = AgentSessionService.STATUS_STOPPED;
                        content = StringUtils.isBlank(reply) ? "（已停止）" : reply;
                    } else if (signal == SignalType.ON_ERROR) {
                        status = AgentSessionService.STATUS_ERROR;
                        content = StringUtils.isBlank(reply) ? "（本轮回复失败，请重试）" : reply;
                    } else {
                        status = AgentSessionService.STATUS_OK;
                        content = StringUtils.isBlank(reply) ? "（本轮无文本回复）" : reply;
                    }
                    try {
                        String thinkingText = StringUtils.trimToNull(thinking.text());
                        agentSessionService.saveAssistantTurn(sessionId, content, trace,
                                thinkingText, thinkingText != null ? thinking.totalMs() : null,
                                turn.getAssistantTurnNo(), status);
                        agentSessionService.touch(sessionId);
                    } catch (Exception e) {
                        log.error("落盘助手轮次失败: sessionId={}", sessionId, e);
                    }
                    // 首轮成功完成后异步生成语义标题（失败静默保留截断标题）
                    if (firstTurn && signal == SignalType.ON_COMPLETE) {
                        generateTitleAsync(sessionId, content);
                    }
                })
                .doOnError(err -> log.error("AI 助手对话失败: sessionId={}, err={}", sessionId, err.getMessage(), err));
    }

    /**
     * 监督者路由：分类后按意图分发到专家 Agent（在 {@code Flux.defer} 内于 boundedElastic 线程执行）。
     *
     * <ul>
     *   <li>META_QUERY / FALLBACK → 只读 {@code metaQaAgent}（仅语义工具）；</li>
     *   <li>五个写意图（GROUP_CREATE / GROUP_EXECUTE / GROUP_ANALYZE / GROUP_EXPORT / LABEL_CREATE）
     *       → 槽位流水线（抽取→解析→澄清）后生成执行计划并下发 {@code plan_preview}（审批后确定性执行）；</li>
     *   <li>COMPOSITE 等其余意图 → 现有全工具 {@code profileReActAgent} 兜底。</li>
     * </ul>
     * 路由未开启/分类异常/空消息都安全回退到主 ReAct，保证对话不中断。
     */
    private Flux<AgentEvent> routeAndStream(String sessionId, int userTurnNo, String userId, String userMessage,
                                            List<Msg> snapshot, RuntimeContext runtimeContext, UserContext userContext) {
        if (!agentProperties.isRouterLiveEnabled() || StringUtils.isBlank(userMessage)) {
            return profileReActAgent.streamEvents(snapshot, runtimeContext);
        }
        IntentResult intent;
        try {
            intent = intentRouter.classifyLive(sessionId, userTurnNo, userId, userMessage);
        } catch (Exception e) {
            log.warn("意图路由失败，回退主 ReAct: sessionId={}, err={}", sessionId, e.getMessage());
            return profileReActAgent.streamEvents(snapshot, runtimeContext);
        }
        IntentType type = intent.getIntent();
        if (log.isDebugEnabled()) {
            log.debug("[live-route] sessionId={}, intent={}, confidence={}, low={}",
                    sessionId, type, intent.getConfidence(), intent.isLowConfidence());
        }
        switch (type) {
            case META_QUERY:
            case FALLBACK:
                return metaQaAgent.streamEvents(snapshot, runtimeContext);
            case GROUP_CREATE:
            case GROUP_EXECUTE:
            case GROUP_ANALYZE:
            case GROUP_EXPORT:
            case LABEL_CREATE:
                return writeIntentSlotFlow(type, sessionId, userTurnNo, userId, userMessage,
                        snapshot, runtimeContext, userContext, intent);
            default:
                // COMPOSITE 等：继续走全工具 ReAct 兜底
                return profileReActAgent.streamEvents(snapshot, runtimeContext);
        }
    }

    /**
     * 写意图槽位流水线（五意图通用）：SlotExtract（LLM 结构化输出 + enum 注入）→ SlotResolve（Java 确定性）。
     * 缺槽/歧义→澄清短路（仅发 clarify 事件）；解析完成→生成执行计划并下发 plan_preview，
     * 由用户一次审批后经 {@code AgentPlanService}/{@code DeterministicExecutor} 确定性落库（LLM 退出写路径）。
     * 流水线任意环节异常都回退全工具 {@code profileReActAgent}，保证对话不中断。
     */
    private Flux<AgentEvent> writeIntentSlotFlow(IntentType type, String sessionId, int userTurnNo, String userId,
                                                 String userMessage, List<Msg> snapshot, RuntimeContext runtimeContext,
                                                 UserContext userContext, IntentResult intent) {
        IntentResult resolved;
        JsonNode rawSlots;
        try {
            rawSlots = slotExtractor.extract(sessionId, type, userMessage, userContext);
            resolved = slotResolver.resolve(type, rawSlots, userContext);
            resolved.setConfidence(intent.getConfidence());
            resolved.setLowConfidence(intent.isLowConfidence());
            AgentMonitorLog.emit(AgentMonitorLog.STAGE_SLOT_RESOLVE, sessionId,
                    "intent", type.name(),
                    "status", resolved.isNeedClarify() ? "clarify" : "complete",
                    "rawSlotsNull", rawSlots == null,
                    "clarifyCount", resolved.getClarifications() == null ? 0 : resolved.getClarifications().size());
        } catch (Exception e) {
            log.warn("{} 槽位流水线异常，回退主 ReAct: sessionId={}, err={}", type, sessionId, e.getMessage());
            AgentMonitorLog.emit(AgentMonitorLog.STAGE_SLOT_RESOLVE, sessionId,
                    "intent", type.name(), "status", "error", "err", e.getMessage());
            return profileReActAgent.streamEvents(snapshot, runtimeContext);
        }
        recordSlotTrace(sessionId, userTurnNo, userId, type, resolved, rawSlots);
        if (resolved.isNeedClarify()) {
            return clarifyFlux(resolved);
        }
        try {
            return planPreviewFlux(sessionId, userTurnNo, userId, resolved, userContext);
        } catch (Exception e) {
            log.warn("{} 计划生成异常，回退主 ReAct: sessionId={}, err={}", type, sessionId, e.getMessage());
            return profileReActAgent.streamEvents(snapshot, runtimeContext);
        }
    }

    /**
     * 生成写意图执行计划（GROUP_CREATE 含 dry-run 预估）→ 落库待审批任务态（status=pending）→ 写计划轨迹 →
     * 下发 {@code plan_preview} 事件（携带计划摘要文本 + 结构化计划）。审批经独立 REST 往返
     * （{@code POST /agent/plan/approve}）由 {@code AgentPlanService} 做状态机 CAS/幂等/确定性执行。
     */
    private Flux<AgentEvent> planPreviewFlux(String sessionId, int userTurnNo, String userId,
                                             IntentResult resolved, UserContext userContext) {
        IntentType type = resolved.getIntent() == null ? IntentType.GROUP_CREATE : resolved.getIntent();
        String planId = UUID.randomUUID().toString();
        Map<String, Object> resolvedSlots = resolved.getResolvedSlots();
        ExecutionPlan plan = groupWorkflowAgent.buildPlan(planId, type, resolvedSlots, userContext);
        String idempotencyKey = GroupWorkflowAgent.idempotencyKey(
                type.name(), resolvedSlots, userId);

        agentTaskStateMapper.insert(AgentTaskState.builder()
                .planId(planId)
                .sessionId(sessionId)
                .turnNo(userTurnNo)
                .userId(userId)
                .intent(type.name())
                .idempotencyKey(idempotencyKey)
                .resolvedSlots(JSONUtils.toJsonString(resolvedSlots))
                .plan(JSONUtils.toJsonString(plan))
                .status(AgentTaskState.STATUS_PENDING)
                .build());
        recordPlanTrace(sessionId, userTurnNo, userId, type, plan);
        AgentMonitorLog.emit(AgentMonitorLog.STAGE_PLAN, sessionId,
                "planId", planId, "intent", type.name(),
                "fields", plan.getFields() == null ? 0 : plan.getFields().size());

        Map<String, Object> value = new LinkedHashMap<>();
        value.put("text", plan.getSummary());
        value.put("plan", plan);
        return Flux.<AgentEvent>just(new CustomEvent(PLAN_PREVIEW_EVENT, value));
    }

    /**
     * 写入计划生成阶段结构化轨迹（plan JSON 留痕），失败被吞掉不影响主流程。
     */
    private void recordPlanTrace(String sessionId, int userTurnNo, String userId, IntentType type, ExecutionPlan plan) {
        try {
            agentTraceMapper.insert(AgentTrace.builder()
                    .sessionId(sessionId)
                    .turnNo(userTurnNo)
                    .userId(userId)
                    .phase(PHASE_PLAN)
                    .intent(type.name())
                    .plan(JSONUtils.toJsonString(plan))
                    .status("ok")
                    .build());
        } catch (Exception e) {
            log.warn("[plan] 写入 agent_trace 失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /**
     * 澄清短路：发一个 {@code clarify} CustomEvent（携带问句文本 + 结构化候选）后立即完成流。
     */
    private Flux<AgentEvent> clarifyFlux(IntentResult resolved) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("text", buildClarifyText(resolved));
        value.put("clarifications", resolved.getClarifications());
        return Flux.<AgentEvent>just(new CustomEvent(CLARIFY_EVENT, value));
    }

    /**
     * 把结构化澄清聚合为一段可读问句（批量一次性问全部缺/歧义槽）。
     */
    private String buildClarifyText(IntentResult result) {
        List<IntentResult.Clarification> cs = result.getClarifications();
        if (cs == null || cs.isEmpty()) {
            return StringUtils.defaultIfBlank(result.getClarificationText(), clarifyFallback(result.getIntent()));
        }
        StringBuilder sb = new StringBuilder(clarifyPrefix(result.getIntent()));
        int idx = 1;
        for (IntentResult.Clarification c : cs) {
            sb.append(idx++).append(". ").append(StringUtils.defaultString(c.getQuestion()));
            List<IntentResult.Candidate> cands = c.getCandidates();
            if (cands != null && !cands.isEmpty()) {
                sb.append("（可选：");
                int j = 0;
                for (IntentResult.Candidate cand : cands) {
                    if (j >= 8) {
                        sb.append(" 等");
                        break;
                    }
                    if (j > 0) {
                        sb.append("、");
                    }
                    sb.append(StringUtils.defaultString(cand.getName()));
                    j++;
                }
                sb.append("）");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 按意图生成澄清问句前缀（避免对非 GROUP_CREATE 意图误显示「人群圈选」）。
     */
    private static String clarifyPrefix(IntentType intent) {
        if (intent == null) {
            return "为了准确完成操作，请补充以下信息：\n";
        }
        switch (intent) {
            case GROUP_CREATE:  return "为了准确完成人群圈选，请补充以下信息：\n";
            case GROUP_EXECUTE: return "为了准确触发人群计算，请补充以下信息：\n";
            case GROUP_ANALYZE: return "为了准确保存人群分析，请补充以下信息：\n";
            case GROUP_EXPORT:  return "为了准确创建人群投递，请补充以下信息：\n";
            case LABEL_CREATE:  return "为了准确创建标签，请补充以下信息：\n";
            default:            return "为了准确完成操作，请补充以下信息：\n";
        }
    }

    /**
     * 无结构化澄清项时的兜底话术（按意图区分）。
     */
    private static String clarifyFallback(IntentType intent) {
        if (intent == IntentType.GROUP_CREATE) {
            return "请补充人群圈选条件（实体、标签、操作符、取值）。";
        }
        return "请补充完成该操作所需的信息。";
    }

    /**
     * 取快照最后一条消息文本（本轮用户消息：beginTurn/prepareRegenerateTurn 均先落盘用户消息再加载上下文）。
     */
    private String lastUserText(List<Msg> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return null;
        }
        Msg last = snapshot.get(snapshot.size() - 1);
        return last == null ? null : last.getTextContent();
    }

    /**
     * token 预算裁剪（Phase 3 记忆加固）：按 {@link #approxTokens} 的 CJK 感知近似估算 token，
     * 从最旧历史消息开始丢弃，始终保留最后一条（本轮用户消息），保证上下文不超预算且当前意图不丢失。
     * {@code maxTokens <= 0} 或快照不足两条时原样返回；返回连续后缀子列表，不修改入参。
     */
    private List<Msg> trimToTokenBudget(List<Msg> snapshot, int maxTokens) {
        if (maxTokens <= 0 || snapshot == null || snapshot.size() <= 1) {
            return snapshot;
        }
        int n = snapshot.size();
        int used = 0;
        int keepFrom = n - 1;
        for (int i = n - 1; i >= 0; i--) {
            int t = approxTokens(snapshot.get(i));
            if (i == n - 1) {
                // 最后一条（本轮用户消息）无条件保留
                used += t;
                keepFrom = i;
                continue;
            }
            if (used + t > maxTokens) {
                break;
            }
            used += t;
            keepFrom = i;
        }
        if (keepFrom == 0) {
            return snapshot;
        }
        List<Msg> trimmed = new ArrayList<>(snapshot.subList(keepFrom, n));
        log.info("[memory] 上下文超预算裁剪: {} -> {} 条, approxTokens={}, budget={}",
                n, trimmed.size(), used, maxTokens);
        return trimmed;
    }

    /**
     * 近似 token 估算（仅用于预算裁剪的粗粒度控制，非精确计费）。
     *
     * <p>按字符类型加权：CJK（中日韩）字符约 1 token/字，其余（英文/数字/符号）约 3.5 字符/token。
     * 旧实现统一按「2 字符 ≈ 1 token」会显著<b>低估中文</b>（中文常接近 1 token/字），导致裁剪偏松、
     * 极端下超出模型上下文窗口；此处在中文画像场景更保守（宁可多裁），保证上下文不超预算。</p>
     */
    private int approxTokens(Msg msg) {
        if (msg == null) {
            return 0;
        }
        String text = msg.getTextContent();
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        for (int i = 0; i < text.length(); i++) {
            if (isCjk(text.charAt(i))) {
                cjk++;
            }
        }
        int other = text.length() - cjk;
        // CJK ≈ 1 token/字；其余 ≈ 1 token / 3.5 字
        return (int) Math.ceil(cjk + other / 3.5) + 1;
    }

    /**
     * 是否 CJK 字符（中日韩统一表意文字 + 全角标点/形式），用于 token 近似加权。
     */
    private boolean isCjk(char c) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(c);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
    }

    /**
     * 写入 slot 解析阶段结构化轨迹（raw/resolved 双留痕 + 是否澄清），失败被吞掉不影响主流程。
     */
    private void recordSlotTrace(String sessionId, int userTurnNo, String userId, IntentType type,
                                 IntentResult resolved, JsonNode rawSlots) {
        try {
            agentTraceMapper.insert(AgentTrace.builder()
                    .sessionId(sessionId)
                    .turnNo(userTurnNo)
                    .userId(userId)
                    .phase(PHASE_SLOT)
                    .intent(type.name())
                    .confidence(resolved.getConfidence())
                    .rawSlots(rawSlots == null ? null : rawSlots.toString())
                    .resolvedSlots(JSONUtils.toJsonString(resolved.getResolvedSlots()))
                    .status(resolved.isNeedClarify() ? "clarify" : "ok")
                    .build());
        } catch (Exception e) {
            log.warn("[slot] 写入 agent_trace 失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /**
     * 异步生成会话语义标题（用同模型，不阻塞对话流）。失败不影响主流程。
     */
    private void generateTitleAsync(String sessionId, String firstReply) {
        titleExecutor.submit(() -> {
            try {
                String firstUser = StringUtils.defaultString(agentSessionService.getFirstUserContent(sessionId));
                String prompt = "请为以下对话生成一个简洁的中文标题，不超过 16 个字，不加标点与引号，直接输出标题本身。\n"
                        + "用户：" + StringUtils.abbreviate(firstUser, 200) + "\n"
                        + "助手：" + StringUtils.abbreviate(firstReply, 200);
                List<Msg> msgs = Collections.singletonList(
                        UserMessage.builder().name("user").textContent(prompt).build());
                StringBuilder sb = new StringBuilder();
                dashScopeChatModel.stream(msgs, Collections.<ToolSchema>emptyList(),
                                GenerateOptions.builder().temperature(0.3).maxTokens(40).build())
                        .toIterable()
                        .forEach(resp -> {
                            if (resp.getContent() != null) {
                                resp.getContent().forEach(b -> {
                                    if (b instanceof TextBlock) {
                                        sb.append(((TextBlock) b).getText());
                                    }
                                });
                            }
                        });
                String title = sb.toString().replaceAll("[\\r\\n\"\u300c\u300d]", "").trim();
                if (StringUtils.isNotBlank(title)) {
                    agentSessionService.updateTitleInternal(sessionId, title);
                }
            } catch (Exception e) {
                log.warn("自动生成会话标题失败: sessionId={}, err={}", sessionId, e.getMessage());
            }
        });
    }

    /**
     * 流式事件采集：累积增量文本、记录工具调用开始/结束状态、采集思考过程与耗时。
     */
    private void collect(AgentEvent event, StringBuilder replyAccumulator,
                         List<HistoryTurnVO.ToolStep> trace, ThinkingTracker thinking) {
        if (event instanceof ThinkingBlockStartEvent) {
            thinking.onStart();
        } else if (event instanceof ThinkingBlockDeltaEvent) {
            thinking.onDelta(((ThinkingBlockDeltaEvent) event).getDelta());
        } else if (event instanceof ThinkingBlockEndEvent) {
            thinking.onEnd();
        } else if (event instanceof TextBlockDeltaEvent) {
            String delta = ((TextBlockDeltaEvent) event).getDelta();
            if (delta != null) {
                replyAccumulator.append(delta);
            }
        } else if (event instanceof ToolCallStartEvent) {
            trace.add(new HistoryTurnVO.ToolStep(((ToolCallStartEvent) event).getToolCallName(), STEP_RUNNING));
        } else if (event instanceof ToolResultEndEvent) {
            ToolResultEndEvent tre = (ToolResultEndEvent) event;
            String state = tre.getState() != null && STEP_SUCCESS.equalsIgnoreCase(tre.getState().name())
                    ? STEP_SUCCESS : STEP_ERROR;
            // 回落最近一个同名 running 步骤并定稿
            synchronized (trace) {
                for (int i = trace.size() - 1; i >= 0; i--) {
                    HistoryTurnVO.ToolStep step = trace.get(i);
                    if (StringUtils.equals(step.getName(), tre.getToolCallName())
                            && STEP_RUNNING.equals(step.getState())) {
                        step.setState(state);
                        break;
                    }
                }
            }
        } else if (event instanceof RequireUserConfirmEvent) {
            // 敏感写操作确认事件携带工具入参，采集为审计摘要（流式工具事件不携带入参）
            List<ToolUseBlock> calls = ((RequireUserConfirmEvent) event).getToolCalls();
            if (calls != null) {
                for (ToolUseBlock call : calls) {
                    HistoryTurnVO.ToolStep step = new HistoryTurnVO.ToolStep(call.getName(), STEP_RUNNING);
                    step.setArgs(StringUtils.abbreviate(JSONUtils.toJsonString(call.getInput()), 500));
                    trace.add(step);
                }
            }
        } else if (event instanceof CustomEvent) {
            // 澄清短路 / 计划预览：把携带的文本累积为助手回复，保证落盘与历史回放可见
            CustomEvent ce = (CustomEvent) event;
            String name = ce.getName();
            if ((CLARIFY_EVENT.equals(name) || PLAN_PREVIEW_EVENT.equals(name)) && ce.getValue() != null) {
                Object text = ce.getValue().get("text");
                if (text != null) {
                    replyAccumulator.append(text);
                }
            }
        }
    }

    /**
     * 落盘前把残留的 running 步骤标记为失败。调用方需持有 trace 锁或保证流已结束。
     */
    private void finalizeTrace(List<HistoryTurnVO.ToolStep> trace) {
        synchronized (trace) {
            for (HistoryTurnVO.ToolStep step : trace) {
                if (STEP_RUNNING.equals(step.getState())) {
                    step.setState(STEP_ERROR);
                }
            }
        }
    }

    /**
     * 思考过程采集器：累积 ThinkingBlock 增量文本，并按 Start→End 相位累加思考实际耗时。
     *
     * <p>ReAct 多轮迭代可能产生多个思考块，文本聚合为一段、耗时求和；
     * 流结束（含中断/异常）时 {@link #close()} 兜底关闭未闭合相位。</p>
     */
    private static final class ThinkingTracker {
        private final StringBuilder text = new StringBuilder();
        private long phaseStartMs = 0L;
        private long totalMs = 0L;

        void onStart() {
            if (phaseStartMs == 0L) {
                phaseStartMs = System.currentTimeMillis();
            }
        }

        void onDelta(String delta) {
            if (delta != null) {
                text.append(delta);
            }
        }

        void onEnd() {
            if (phaseStartMs > 0L) {
                totalMs += System.currentTimeMillis() - phaseStartMs;
                phaseStartMs = 0L;
            }
        }

        /** 兜底关闭未闭合相位（中断/异常等无 End 事件场景）。 */
        void close() {
            onEnd();
        }

        String text() {
            return text.toString();
        }

        long totalMs() {
            return totalMs;
        }
    }
}
