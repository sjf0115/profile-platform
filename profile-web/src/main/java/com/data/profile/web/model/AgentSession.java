package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * AI 助手会话
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AgentSession {
    // 自增ID
    private Long id;
    // 会话ID
    private String sessionId;
    // 归属用户ID
    private String userId;
    // 会话标题(首条用户消息截断)
    private String title;
    // 最后活跃时间
    private Date lastActiveAt;
    // 创建者
    private String creator;
    // 修改者
    private String modifier;
    // 创建时间
    private Date gmtCreate;
    // 修改时间
    private Date gmtModified;
}
