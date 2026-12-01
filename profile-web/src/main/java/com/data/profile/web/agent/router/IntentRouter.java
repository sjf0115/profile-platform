package com.data.profile.web.agent.router;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.config.AgentProperties;
import com.data.profile.web.agent.intent.IntentResult;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.support.AgentMonitorLog;
import com.data.profile.web.dao.AgentTraceMapper;
import com.data.profile.web.model.AgentTrace;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 功能：监督者 / 意图路由器。
 *
 * <p>用便宜的结构化输出把用户消息归类到 8 类意图之一（见 {@link IntentType}），产出
 * {@link IntentResult}（intent + confidence + lowConfidence）。这是「Router + 专家 Agent」主干的入口。</p>
 *
 * <p><b>Phase 0 为 shadow 模式</b>：{@link #classifyShadowAsync} 在独立线程池异步分类并写入
 * {@code profile_agent_trace}（phase=shadow）+ 日志，<b>完全不改变现有单 ReActAgent 的行为</b>，
 * 仅用于人工抽检意图准确率。正式分发在 Phase 1 接入。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class IntentRouter {

    /** shadow 阶段标识 */
    public static final String PHASE_SHADOW = "shadow";
    /** 正式路由阶段标识 */
    public static final String PHASE_LIVE = "live";

    @Resource
    private DashScopeChatModel dashScopeChatModel;
    @Resource
    private AgentTraceMapper agentTraceMapper;
    @Resource
    private AgentProperties agentProperties;

    /** 意图清单提示词片段（由枚举动态生成，避免与 IntentType 漂移） */
    private final String intentCatalogPrompt = buildIntentCatalogPrompt();

    /** shadow 分类异步线程池（守护线程，绝不阻塞对话主流程） */
    private final ExecutorService shadowExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "agent-intent-shadow");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        shadowExecutor.shutdownNow();
    }

    /**
     * 同步意图分类（结构化输出）。任何异常都降级为 FALLBACK + confidence=0，保证调用方不中断。
     *
     * @param userMessage 用户消息
     * @return 意图结果（intent 绝不 null）
     */
    public IntentResult classify(String userMessage) {
        long start = System.currentTimeMillis();
        if (StringUtils.isBlank(userMessage)) {
            return fallbackResult(0.0);
        }
        try {
            String prompt = "你是严格的意图分类器。把用户消息归类到下面【唯一】一个意图，只输出 JSON，不要任何解释或代码块。\n"
                    + intentCatalogPrompt
                    + "\n输出格式（intent 必须是上面列出的英文名之一）：\n"
                    + "{\"intent\":\"GROUP_CREATE\",\"confidence\":0.93}\n\n"
                    + "用户消息：" + StringUtils.abbreviate(userMessage, 1000);

            List<Msg> msgs = Collections.singletonList(
                    UserMessage.builder().name("user").textContent(prompt).build());
            StringBuilder sb = new StringBuilder();
            dashScopeChatModel.stream(msgs, Collections.<ToolSchema>emptyList(),
                            GenerateOptions.builder().temperature(0.0).maxTokens(60).build())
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

            IntentResult result = parseClassification(sb.toString());
            result.setLowConfidence(result.getConfidence() < agentProperties.getRouterConfidenceThreshold());
            if (log.isDebugEnabled()) {
                log.debug("意图分类完成: intent={}, confidence={}, latencyMs={}",
                        result.getIntent(), result.getConfidence(), System.currentTimeMillis() - start);
            }
            return result;
        } catch (Exception e) {
            log.warn("意图分类失败，降级 FALLBACK: err={}", e.getMessage());
            return fallbackResult(0.0);
        }
    }

    /**
     * shadow 异步分类：仅记录到 {@code profile_agent_trace} + 日志，不改变现有对话行为。
     * 受 {@code agent.router-shadow-enabled} 开关控制；任何异常都被吞掉，绝不影响主流程。
     */
    public void classifyShadowAsync(String sessionId, Integer turnNo, String userId, String userMessage) {
        if (!agentProperties.isRouterShadowEnabled()) {
            return;
        }
        shadowExecutor.submit(() -> {
            long start = System.currentTimeMillis();
            String intentName = IntentType.FALLBACK.name();
            Double confidence = 0.0;
            String status = "ok";
            try {
                IntentResult result = classify(userMessage);
                intentName = result.getIntent().name();
                confidence = result.getConfidence();
                log.info("[shadow-intent] sessionId={}, turnNo={}, intent={}, confidence={}, lowConfidence={}",
                        sessionId, turnNo, intentName, confidence, result.isLowConfidence());
                AgentMonitorLog.emit(AgentMonitorLog.STAGE_INTENT, sessionId,
                        "mode", PHASE_SHADOW, "turnNo", turnNo, "intent", intentName,
                        "confidence", confidence, "low", result.isLowConfidence(),
                        "latencyMs", System.currentTimeMillis() - start);
            } catch (Exception e) {
                status = "error";
                log.warn("[shadow-intent] 分类异常: sessionId={}, err={}", sessionId, e.getMessage());
            }
            try {
                AgentTrace trace = AgentTrace.builder()
                        .sessionId(sessionId)
                        .turnNo(turnNo)
                        .userId(userId)
                        .phase(PHASE_SHADOW)
                        .intent(intentName)
                        .confidence(confidence)
                        .latencyMs(System.currentTimeMillis() - start)
                        .status(status)
                        .build();
                agentTraceMapper.insert(trace);
            } catch (Exception e) {
                log.warn("[shadow-intent] 写入 agent_trace 失败: sessionId={}, err={}", sessionId, e.getMessage());
            }
        });
    }

    /**
     * 正式路由分类（Phase 1）：同步分类 + 写入 {@code profile_agent_trace}（phase=live）。
     *
     * <p>与 shadow 不同，本方法在对话主链路（boundedElastic 调度线程）同步执行，分类结果直接驱动
     * 专家 Agent 分发。任何异常都降级为 FALLBACK，保证对话不中断；trace 写入失败被吞掉。</p>
     *
     * @return 意图结果（intent 绝不 null）
     */
    public IntentResult classifyLive(String sessionId, Integer turnNo, String userId, String userMessage) {
        long start = System.currentTimeMillis();
        IntentResult result = classify(userMessage);
        AgentMonitorLog.emit(AgentMonitorLog.STAGE_INTENT, sessionId,
                "mode", PHASE_LIVE, "turnNo", turnNo, "intent", result.getIntent().name(),
                "confidence", result.getConfidence(), "low", result.isLowConfidence(),
                "latencyMs", System.currentTimeMillis() - start);
        try {
            AgentTrace trace = AgentTrace.builder()
                    .sessionId(sessionId)
                    .turnNo(turnNo)
                    .userId(userId)
                    .phase(PHASE_LIVE)
                    .intent(result.getIntent().name())
                    .confidence(result.getConfidence())
                    .latencyMs(System.currentTimeMillis() - start)
                    .status("ok")
                    .build();
            agentTraceMapper.insert(trace);
        } catch (Exception e) {
            log.warn("[live-intent] 写入 agent_trace 失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
        return result;
    }

    /**
     * 解析模型输出的分类 JSON；容忍 ```json 代码块包裹与前后噪声。
     */
    private IntentResult parseClassification(String raw) {
        if (StringUtils.isBlank(raw)) {
            return fallbackResult(0.0);
        }
        String json = extractJsonObject(raw);
        JsonNode node = JSONUtils.parseNode(json);
        if (node == null) {
            return fallbackResult(0.0);
        }
        String intentStr = node.hasNonNull("intent") ? node.get("intent").asText() : null;
        double confidence = node.hasNonNull("confidence") ? node.get("confidence").asDouble(0.0) : 0.0;
        IntentType intent = IntentType.fromCode(intentStr);
        return IntentResult.builder()
                .intent(intent)
                .confidence(confidence)
                .build();
    }

    /**
     * 从文本中截取第一个 '{' 到最后一个 '}' 的子串（剥离代码块/解释性噪声）。
     */
    private String extractJsonObject(String text) {
        int l = text.indexOf('{');
        int r = text.lastIndexOf('}');
        if (l >= 0 && r > l) {
            return text.substring(l, r + 1);
        }
        return text.trim();
    }

    private IntentResult fallbackResult(double confidence) {
        return IntentResult.builder()
                .intent(IntentType.FALLBACK)
                .confidence(confidence)
                .lowConfidence(true)
                .build();
    }

    private static String buildIntentCatalogPrompt() {
        StringBuilder sb = new StringBuilder("【可选意图】\n");
        for (IntentType type : IntentType.values()) {
            sb.append("- ").append(type.name()).append(": ").append(type.getDesc()).append("\n");
        }
        return sb.toString();
    }
}
