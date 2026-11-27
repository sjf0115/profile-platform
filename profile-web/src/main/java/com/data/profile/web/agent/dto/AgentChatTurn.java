package com.data.profile.web.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 功能：一轮对话的会话上下文句柄。
 *
 * <p>{@code beginTurn} 阶段完成会话归属解析与用户消息落盘后产出，
 * 供 Controller 回传真实 sessionId（首包 session 事件）并驱动后续流式对话。</p>
 *
 * @author SmartSi
 */
@Data
@AllArgsConstructor
public class AgentChatTurn {
    /** 实际使用的会话 ID（可能与请求传入不同：空则新建、越权则换发） */
    private String sessionId;
    /** 本轮用户消息的序号 */
    private int userTurnNo;
    /** 本轮助手回复的序号（beginTurn 时一次性分配，避免与用户轮分开计算产生竞态） */
    private int assistantTurnNo;
}
