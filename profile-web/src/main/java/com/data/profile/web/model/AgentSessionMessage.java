package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * AI 助手会话消息
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AgentSessionMessage {
    // 自增ID
    private Long id;
    // 会话ID
    private String sessionId;
    // 消息角色: user/assistant
    private String role;
    // 消息正文
    private String content;
    // 工具调用轨迹JSON
    private String trace;
    // 助手消息状态: ok-正常, stopped-用户中断, error-失败
    private String status;
    // 消息序号(会话内递增)
    private Integer turnNo;
    // 创建时间
    private Date gmtCreate;
}
