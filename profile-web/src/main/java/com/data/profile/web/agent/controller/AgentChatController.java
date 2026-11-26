package com.data.profile.web.agent.controller;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.core.ProfileAgentService;
import com.data.profile.web.agent.dto.AgentChatTurn;
import com.data.profile.web.agent.dto.ChatRequest;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.security.UserContextHolder;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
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

import javax.annotation.Resource;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    @Resource
    private ProfileAgentService profileAgentService;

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

        if (request == null || StringUtils.isBlank(request.getMessage())) {
            sendError(emitter, "消息内容不能为空");
            emitter.complete();
            return emitter;
        }

        String message = request.getMessage();

        // 2. 开启轮次：解析/创建会话并落盘用户消息（会话已 MySQL 持久化）
        AgentChatTurn turn;
        try {
            turn = profileAgentService.beginTurn(request.getSessionId(), message, userContext);
        } catch (Exception e) {
            log.error("AI 助手开启轮次失败: sessionId={}", request.getSessionId(), e);
            sendError(emitter, StringUtils.defaultIfBlank(e.getMessage(), "开启对话失败"));
            emitter.complete();
            return emitter;
        }
        String sessionId = turn.getSessionId();

        // 3. 首个事件回传真实 sessionId，便于前端续接会话
        send(emitter, event("session").put("sessionId", sessionId).build());

        AtomicBoolean completed = new AtomicBoolean(false);
        Flux<AgentEvent> flux = profileAgentService.continueTurn(turn, userContext);

        Disposable disposable = flux
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        ev -> handleEvent(emitter, ev),
                        err -> {
                            log.error("AI 助手对话流异常: sessionId={}", sessionId, err);
                            if (completed.compareAndSet(false, true)) {
                                sendError(emitter, StringUtils.defaultIfBlank(err.getMessage(), "对话处理失败"));
                                emitter.complete();
                            }
                        },
                        () -> {
                            if (completed.compareAndSet(false, true)) {
                                send(emitter, event("done").build());
                                emitter.complete();
                            }
                        }
                );

        // 4. 客户端断开/超时/完成时释放订阅
        emitter.onCompletion(disposable::dispose);
        emitter.onTimeout(() -> {
            disposable.dispose();
            emitter.complete();
        });
        emitter.onError(t -> disposable.dispose());

        return emitter;
    }

    private void handleEvent(SseEmitter emitter, AgentEvent ev) {
        try {
            if (ev instanceof TextBlockDeltaEvent) {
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
