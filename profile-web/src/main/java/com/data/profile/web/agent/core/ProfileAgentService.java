package com.data.profile.web.agent.core;

import com.data.profile.web.agent.config.AgentProperties;
import com.data.profile.web.agent.dto.AgentChatTurn;
import com.data.profile.web.agent.dto.HistoryTurnVO;
import com.data.profile.web.security.UserContext;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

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

    /**
     * 生成/规范化会话ID（仅做空值兜底，归属解析在 {@link #beginTurn} 完成）。
     */
    public String resolveSessionId(String sessionId) {
        return StringUtils.isNotBlank(sessionId) ? sessionId : UUID.randomUUID().toString();
    }

    /**
     * 开启一轮对话：解析/创建会话（首条消息生成标题）、落盘用户消息。
     *
     * @param sessionId   前端传入的会话ID（可为空）
     * @param message     用户消息
     * @param userContext 请求线程捕获的用户上下文
     * @return 本轮对话句柄（含真实 sessionId 与用户消息序号）
     */
    public AgentChatTurn beginTurn(String sessionId, String message, UserContext userContext) {
        String userId = userContext.getUser().getUserId();
        String sid = agentSessionService.resolveOrCreate(sessionId, userId, message);
        int userTurnNo = agentSessionService.nextTurnNo(sid);
        agentSessionService.saveUserTurn(sid, message, userTurnNo);
        return new AgentChatTurn(sid, userTurnNo);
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

        return profileReActAgent.streamEvents(snapshot, runtimeContext)
                .doOnNext(event -> collect(event, replyAccumulator, trace))
                .doOnComplete(() -> {
                    String reply = replyAccumulator.toString();
                    if (StringUtils.isNotBlank(reply)) {
                        // 流被中断时可能残留 running 步骤，落盘前统一标记为失败，避免回放时转圈
                        finalizeTrace(trace);
                        agentSessionService.saveAssistantTurn(sessionId, reply, trace, turn.getUserTurnNo() + 1);
                    }
                    agentSessionService.touch(sessionId);
                })
                .doOnError(err -> log.error("AI 助手对话失败: sessionId={}, err={}", sessionId, err.getMessage(), err));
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
