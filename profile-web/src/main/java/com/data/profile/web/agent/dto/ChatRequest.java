package com.data.profile.web.agent.dto;

import lombok.Data;

/**
 * 功能：AI 助手对话请求体。
 *
 * @author SmartSi
 */
@Data
public class ChatRequest {
    /** 用户消息 */
    private String message;
    /** 会话ID，为空时由后端生成并在首个 SSE 事件返回 */
    private String sessionId;
    /** 是否重新生成：true 时复用会话最后一条用户消息重跑，忽略 message */
    private boolean regenerate;
}
