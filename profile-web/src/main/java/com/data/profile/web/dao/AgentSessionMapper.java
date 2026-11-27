package com.data.profile.web.dao;

import com.data.profile.web.model.AgentSession;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;

/**
 * AI 助手会话 Mapper
 */
@Mapper
public interface AgentSessionMapper {

    int insert(AgentSession session);

    /**
     * 刷新会话最后活跃时间
     */
    int touch(@Param("sessionId") String sessionId, @Param("lastActiveAt") Date lastActiveAt);

    /**
     * 更新会话标题
     */
    int updateTitle(@Param("sessionId") String sessionId, @Param("title") String title);

    AgentSession selectBySessionId(@Param("sessionId") String sessionId);

    /**
     * 某用户的会话列表（按最后活跃时间倒序；keyword 非空时按标题模糊过滤）
     */
    List<AgentSession> selectByUserId(@Param("userId") String userId, @Param("keyword") String keyword);

    int deleteBySessionId(@Param("sessionId") String sessionId);

    int deleteByUserId(@Param("userId") String userId);
}
