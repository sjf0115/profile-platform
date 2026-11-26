package com.data.profile.web.agent.dto;

import lombok.Data;

/**
 * 功能：AI 助手会话摘要（侧边栏列表项）。
 *
 * @author SmartSi
 */
@Data
public class SessionVO {
    /** 会话ID */
    private String sessionId;
    /** 会话标题 */
    private String title;
    /** 最后活跃时间（毫秒时间戳，便于前端按时间分组） */
    private Long lastActiveAt;
}
