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

    /**
     * 会话内最后一条用户消息的序号（重新生成用；无则返回 0）
     */
    Integer selectLastUserTurnNo(@Param("sessionId") String sessionId);

    /**
     * 会话首条用户消息正文（生成语义标题用）
     */
    String selectFirstUserContent(@Param("sessionId") String sessionId);

    /**
     * 删除会话内最后一条助手消息（重新生成前清理旧回复）
     */
    int deleteLastAssistant(@Param("sessionId") String sessionId);

    /**
     * 删除会话内 turn_no >= 指定值的全部消息（编辑历史消息后截断重发用）
     */
    int deleteFromTurn(@Param("sessionId") String sessionId, @Param("turnNo") int turnNo);

    int deleteBySessionId(@Param("sessionId") String sessionId);

    int deleteBySessionIds(@Param("sessionIds") List<String> sessionIds);
}
