package com.data.profile.web.agent.controller;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.core.ProfileAgentService;
import com.data.profile.web.agent.dto.AgentChatTurn;
import com.data.profile.web.agent.dto.ChatRequest;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.agent.support.AgentErrorMapper;
import com.data.profile.web.agent.support.AgentMonitorLog;
import com.data.profile.web.security.UserContextHolder;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.ToolUseBlock;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 功能：AI 助手 SSE 流式对话接口。
 *
 * <p>用 {@link SseEmitter} 桥接 AgentScope 的 {@code Flux<AgentEvent>}：把增量文本、工具调用、
 * 完成/错误等事件规范化为 JSON 单行消息推给前端。Reactor 流在 boundedElastic 调度线程执行，
 * 避免阻塞 Tomcat 请求线程。用户上下文在请求线程捕获后透传进事件流。</p>
 *
 * <p>下发事件（data 均为单行 JSON）：
 * {@code {"type":"session","sessionId":...}} /
 * {@code {"type":"delta","content":...}} /
 * {@code {"type":"tool","name":...}} /
 * {@code {"type":"tool_result","name":...,"state":...}} /
 * {@code {"type":"confirm","tools":[...]}} /
 * {@code {"type":"clarify","text":...,"clarifications":[...]}} /
 * {@code {"type":"plan_preview","text":...,"plan":{...}}} /
 * {@code {"type":"done"}} /
 * {@code {"type":"error","message":...}}。</p>
 *
 * @author SmartSi
 */
@Slf4j
@RestController
@RequestMapping("/agent")
public class AgentChatController {

    /** SSE 超时时间：5 分钟 */
    private static final long SSE_TIMEOUT = 5 * 60 * 1000L;
    /** 心跳间隔：20 秒（防中间代理提前掉空闲连接） */
    private static final long HEARTBEAT_SECONDS = 20L;
    /** 单条消息最大长度 */
    private static final int MAX_MESSAGE_LENGTH = 8000;
    /** 每用户每分钟最大对话次数 */
    private static final int RATE_LIMIT_PER_MINUTE = 20;

    @Resource
    private ProfileAgentService profileAgentService;

    /** 用户级固定窗口限流计数 */
    private final Map<String, RateWindow> rateLimits = new ConcurrentHashMap<>();

    /** SSE 心跳定时线程池 */
    private final ScheduledExecutorService heartbeatScheduler =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "agent-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    @PreDestroy
    public void shutdown() {
        heartbeatScheduler.shutdownNow();
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest request) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);

        // 1. 在请求线程捕获用户上下文（Reactor 线程内 ThreadLocal 会丢失）
        UserContext userContext;
        try {
            userContext = UserContextHolder.getUserContext();
        } catch (Exception e) {
            sendError(emitter, "未登录或登录已失效，请先登录");
            emitter.complete();
            return emitter;
        }

        // 2. 用户级限流（调用付费 LLM，防滥用）
        String userId = userContext.getUser().getUserId();
        if (!tryAcquireRate(userId)) {
            sendError(emitter, "请求过于频繁，请稍后再试");
            emitter.complete();
            return emitter;
        }

        boolean regenerate = request != null && request.isRegenerate();
        String message = request == null ? null : request.getMessage();
        if (!regenerate) {
            if (StringUtils.isBlank(message)) {
                sendError(emitter, "消息内容不能为空");
                emitter.complete();
                return emitter;
            }
            if (message.length() > MAX_MESSAGE_LENGTH) {
                sendError(emitter, "消息过长（上限 " + MAX_MESSAGE_LENGTH + " 字），请精简后重试");
                emitter.complete();
                return emitter;
            }
        }

        // 3. 开启轮次：普通对话落盘用户消息；重新生成复用最后一条用户消息并清理旧回复
        AgentChatTurn turn;
        try {
            turn = regenerate
                    ? profileAgentService.beginRegenerateTurn(request.getSessionId(), userContext)
                    : profileAgentService.beginTurn(request.getSessionId(), message, userContext);
        } catch (Exception e) {
            String ref = AgentErrorMapper.newRef();
            log.error("AI 助手开启轮次失败: sessionId={}, ref={}, category={}",
                    request == null ? null : request.getSessionId(), ref, AgentErrorMapper.category(e), e);
            AgentMonitorLog.emit(AgentMonitorLog.STAGE_ERROR, request == null ? null : request.getSessionId(),
                    "phase", "beginTurn", "ref", ref, "category", AgentErrorMapper.category(e));
            sendError(emitter, AgentErrorMapper.toUserMessage(e, ref));
            emitter.complete();
            return emitter;
        }
        if (turn == null) {
            sendError(emitter, "没有可重新生成的消息");
            emitter.complete();
            return emitter;
        }
        String sessionId = turn.getSessionId();

        // 4. 首个事件回传真实 sessionId 与轮次序号，便于前端续接会话及编辑重发定位
        send(emitter, event("session").put("sessionId", sessionId)
                .put("userTurnNo", turn.getUserTurnNo())
                .put("assistantTurnNo", turn.getAssistantTurnNo()).build());

        AtomicBoolean completed = new AtomicBoolean(false);
        // 5. 心跳：长工具调用期间定期发送 SSE 注释帧，防代理掉线
        ScheduledFuture<?> ping = heartbeatScheduler.scheduleAtFixedRate(
                () -> sendComment(emitter), HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);

        try {
            Flux<AgentEvent> flux = profileAgentService.continueTurn(turn, userContext);
            Disposable disposable = flux
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(
                            ev -> handleEvent(emitter, ev),
                            err -> {
                                String ref = AgentErrorMapper.newRef();
                                log.error("AI 助手对话流异常: sessionId={}, ref={}, category={}",
                                        sessionId, ref, AgentErrorMapper.category(err), err);
                                AgentMonitorLog.emit(AgentMonitorLog.STAGE_ERROR, sessionId,
                                        "phase", "stream", "ref", ref, "category", AgentErrorMapper.category(err));
                                ping.cancel(false);
                                if (completed.compareAndSet(false, true)) {
                                    sendError(emitter, AgentErrorMapper.toUserMessage(err, ref));
                                    emitter.complete();
                                }
                            },
                            () -> {
                                ping.cancel(false);
                                if (completed.compareAndSet(false, true)) {
                                    send(emitter, event("done").build());
                                    emitter.complete();
                                }
                            }
                    );

            // 6. 客户端断开/超时/完成时取消心跳并释放订阅
            emitter.onCompletion(() -> {
                ping.cancel(false);
                disposable.dispose();
            });
            emitter.onTimeout(() -> {
                ping.cancel(false);
                disposable.dispose();
                emitter.complete();
            });
            emitter.onError(t -> {
                ping.cancel(false);
                disposable.dispose();
            });
        } catch (Exception e) {
            // 订阅前异常：释放会话并发锁与心跳，避免死锁
            ping.cancel(false);
            profileAgentService.releaseSession(sessionId);
            log.error("AI 助手订阅对话流失败: sessionId={}", sessionId, e);
            if (completed.compareAndSet(false, true)) {
                sendError(emitter, "对话处理失败");
                emitter.complete();
            }
        }

        return emitter;
    }

    /**
     * 用户级固定窗口限流（每分钟 {@link #RATE_LIMIT_PER_MINUTE} 次）。
     */
    private boolean tryAcquireRate(String userId) {
        long now = System.currentTimeMillis();
        RateWindow w = rateLimits.computeIfAbsent(userId, k -> new RateWindow());
        synchronized (w) {
            if (now - w.windowStart >= 60_000L) {
                w.windowStart = now;
                w.count = 0;
            }
            if (w.count >= RATE_LIMIT_PER_MINUTE) {
                return false;
            }
            w.count++;
            return true;
        }
    }

    /**
     * 发送 SSE 注释帧（:ping）作为心跳，前端解析时自动忽略非 data: 行。
     */
    private void sendComment(SseEmitter emitter) {
        try {
            emitter.send(SseEmitter.event().comment("ping"));
        } catch (IOException | IllegalStateException e) {
            // 连接已关闭，忽略（后续 onComplete/onError 会取消心跳）
        }
    }

    /** 固定窗口限流计数单元。 */
    private static final class RateWindow {
        private long windowStart = System.currentTimeMillis();
        private int count = 0;
    }

    private void handleEvent(SseEmitter emitter, AgentEvent ev) {
        try {
            if (ev instanceof ThinkingBlockDeltaEvent) {
                // 思考过程增量：前端渲染为 DeepSeek 式可折叠思考块（流式展开、完成折叠）
                String delta = ((ThinkingBlockDeltaEvent) ev).getDelta();
                if (StringUtils.isNotEmpty(delta)) {
                    send(emitter, event("thinking").put("content", delta).build());
                }
            } else if (ev instanceof TextBlockDeltaEvent) {
                String delta = ((TextBlockDeltaEvent) ev).getDelta();
                if (StringUtils.isNotEmpty(delta)) {
                    send(emitter, event("delta").put("content", delta).build());
                }
            } else if (ev instanceof ToolCallStartEvent) {
                send(emitter, event("tool").put("name", ((ToolCallStartEvent) ev).getToolCallName()).build());
            } else if (ev instanceof ToolResultEndEvent) {
                ToolResultEndEvent tre = (ToolResultEndEvent) ev;
                send(emitter, event("tool_result")
                        .put("name", tre.getToolCallName())
                        .put("state", tre.getState() != null ? tre.getState().name() : "")
                        .build());
            } else if (ev instanceof RequireUserConfirmEvent) {
                List<String> names = ((RequireUserConfirmEvent) ev).getToolCalls() == null
                        ? new ArrayList<>()
                        : ((RequireUserConfirmEvent) ev).getToolCalls().stream()
                        .map(ToolUseBlock::getName).collect(Collectors.toList());
                send(emitter, event("confirm").put("tools", names).build());
            } else if (ev instanceof CustomEvent) {
                // 澄清短路 / 计划预览：下发结构化事件，前端渲染为澄清卡片或 Plan 审批卡片
                CustomEvent ce = (CustomEvent) ev;
                String name = ce.getName();
                Map<String, Object> v = ce.getValue() == null ? new LinkedHashMap<>() : ce.getValue();
                if (ProfileAgentService.CLARIFY_EVENT.equals(name)) {
                    send(emitter, event("clarify")
                            .put("text", v.get("text"))
                            .put("clarifications", v.get("clarifications"))
                            .build());
                } else if (ProfileAgentService.PLAN_PREVIEW_EVENT.equals(name)) {
                    send(emitter, event("plan_preview")
                            .put("text", v.get("text"))
                            .put("plan", v.get("plan"))
                            .build());
                }
            } else if (ev instanceof AgentEndEvent) {
                // 结束以 Flux onComplete 为准，这里不重复下发 done
                log.debug("收到 AgentEndEvent: replyId={}", ((AgentEndEvent) ev).getReplyId());
            }
        } catch (Exception e) {
            log.warn("处理 Agent 事件失败: {}", e.getMessage());
        }
    }

    private void send(SseEmitter emitter, Map<String, Object> payload) {
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(JSONUtils.toJsonString(payload), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            log.warn("下发 SSE 消息失败: {}", e.getMessage());
        }
    }

    private void sendError(SseEmitter emitter, String message) {
        send(emitter, event("error").put("message", message).build());
    }

    private MapBuilder event(String type) {
        return new MapBuilder(type);
    }

    /** 轻量有序 Map 构造器，保证事件 JSON 字段顺序稳定。 */
    private static final class MapBuilder {
        private final Map<String, Object> map = new LinkedHashMap<>();

        MapBuilder(String type) {
            map.put("type", type);
        }

        MapBuilder put(String key, Object value) {
            map.put(key, value);
            return this;
        }

        Map<String, Object> build() {
            return map;
        }
    }
}
