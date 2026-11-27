package com.data.profile.web.agent.core;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.config.AgentProperties;
import com.data.profile.web.agent.dto.AgentChatTurn;
import com.data.profile.web.agent.dto.HistoryTurnVO;
import com.data.profile.web.security.UserContext;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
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
import java.util.List;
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

    /** 工具步骤状态：调用中 */
    private static final String STEP_RUNNING = "running";
    /** 工具步骤状态：成功 */
    private static final String STEP_SUCCESS = "success";
    /** 工具步骤状态：失败 */
    private static final String STEP_ERROR = "error";

    @Resource
    private ReActAgent profileReActAgent;
    @Resource
    private AgentProperties agentProperties;
    @Resource
    private AgentSessionService agentSessionService;
    @Resource
    private DashScopeChatModel dashScopeChatModel;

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
        List<Msg> snapshot = agentSessionService.loadContext(sessionId, agentProperties.getMaxHistoryMessages());

        RuntimeContext runtimeContext = RuntimeContext.builder()
                .sessionId(sessionId)
                .userId(userContext.getUser().getUserId())
                .put(UserContext.class, userContext)
                .build();

        StringBuilder replyAccumulator = new StringBuilder();
        List<HistoryTurnVO.ToolStep> trace = Collections.synchronizedList(new ArrayList<>());
        boolean firstTurn = turn.getUserTurnNo() <= 1;

        return profileReActAgent.streamEvents(snapshot, runtimeContext)
                .doOnNext(event -> collect(event, replyAccumulator, trace))
                .doFinally(signal -> {
                    // 无论正常完成/用户中断(cancel)/异常，都释放并发锁并落盘助手轮次，保证前后端一致
                    releaseSession(sessionId);
                    finalizeTrace(trace);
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
                        agentSessionService.saveAssistantTurn(sessionId, content, trace,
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
     * 流式事件采集：累积增量文本、记录工具调用开始/结束状态。
     */
    private void collect(AgentEvent event, StringBuilder replyAccumulator, List<HistoryTurnVO.ToolStep> trace) {
        if (event instanceof TextBlockDeltaEvent) {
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
}
