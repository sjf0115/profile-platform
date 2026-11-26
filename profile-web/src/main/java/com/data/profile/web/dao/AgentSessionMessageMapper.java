package com.data.profile.web.dao;

import com.data.profile.web.model.AgentSessionMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * AI 助手会话消息 Mapper
 */
@Mapper
public interface AgentSessionMessageMapper {

    int insert(AgentSessionMessage message);

    /**
     * 会话全部消息（按 turn_no 升序，用于历史回放）
     */
    List<AgentSessionMessage> selectBySessionId(@Param("sessionId") String sessionId);

    /**
     * 会话最近 limit 条消息（按 turn_no 倒序返回，调用方自行反转为时间序）
     */
    List<AgentSessionMessage> selectRecent(@Param("sessionId") String sessionId, @Param("limit") int limit);

    /**
     * 会话内最大消息序号（无消息时返回 0）
     */
    Integer maxTurnNo(@Param("sessionId") String sessionId);

    int deleteBySessionId(@Param("sessionId") String sessionId);

    int deleteBySessionIds(@Param("sessionIds") List<String> sessionIds);
}
