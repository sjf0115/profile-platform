package com.data.profile.web.agent.core;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.HistoryTurnVO;
import com.data.profile.web.agent.dto.SessionVO;
import com.data.profile.web.dao.AgentSessionMapper;
import com.data.profile.web.dao.AgentSessionMessageMapper;
import com.data.profile.web.model.AgentSession;
import com.data.profile.web.model.AgentSessionMessage;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 功能：AI 助手会话领域服务（MySQL 持久化）。
 *
 * <p>职责：
 * <ol>
 *   <li>会话归属解析与创建（标题取首条用户消息截断），越权 sessionId 换发新会话；</li>
 *   <li>轮次消息读写：用户/助手消息落盘、助手轮次携带工具轨迹 trace JSON；</li>
 *   <li>模型上下文快照：取最近 N 条消息重建 {@link Msg} 列表（加载即裁剪）；</li>
 *   <li>会话列表/历史回放/删除，全部带归属校验，跨用户按「资源不存在」语义处理。</li>
 * </ol>
 *
 * @author SmartSi
 */
@Slf4j
@Service
public class AgentSessionService {

    /** 会话标题最大长度（首条用户消息截断） */
    private static final int TITLE_MAX_LENGTH = 30;

    /** 消息角色：用户 */
    private static final String ROLE_USER = "user";
    /** 消息角色：助手 */
    private static final String ROLE_ASSISTANT = "assistant";

    @Resource
    private AgentSessionMapper agentSessionMapper;
    @Resource
    private AgentSessionMessageMapper agentSessionMessageMapper;

    /**
     * 解析/创建会话：空 sessionId 新建；已存在且归属当前用户则刷新活跃时间；
     * 已存在但归属他人时换发新会话，避免跨用户写入。
     *
     * @return 实际使用的会话ID
     */
    public String resolveOrCreate(String sessionId, String userId, String firstMessage) {
        String sid = StringUtils.isNotBlank(sessionId) ? sessionId : UUID.randomUUID().toString();
        AgentSession existing = agentSessionMapper.selectBySessionId(sid);
        if (existing == null) {
            create(sid, userId, firstMessage);
            return sid;
        }
        if (!StringUtils.equals(existing.getUserId(), userId)) {
            log.warn("会话归属校验失败，换发新会话: sessionId={}, userId={}", sid, userId);
            String fresh = UUID.randomUUID().toString();
            create(fresh, userId, firstMessage);
            return fresh;
        }
        touch(sid);
        return sid;
    }

    /**
     * 刷新会话最后活跃时间。
     */
    public void touch(String sessionId) {
        agentSessionMapper.touch(sessionId, new Date());
    }

    /**
     * 会话内下一个消息序号（从 1 开始递增）。
     */
    public int nextTurnNo(String sessionId) {
        Integer max = agentSessionMessageMapper.maxTurnNo(sessionId);
        return (max == null ? 0 : max) + 1;
    }

    /**
     * 落盘用户消息。
     */
    public void saveUserTurn(String sessionId, String content, int turnNo) {
        insertMessage(sessionId, ROLE_USER, content, null, turnNo);
    }

    /**
     * 落盘助手回复（携带工具调用轨迹）。
     */
    public void saveAssistantTurn(String sessionId, String content, List<HistoryTurnVO.ToolStep> trace, int turnNo) {
        String traceJson = (trace == null || trace.isEmpty()) ? null : JSONUtils.toJsonString(trace);
        insertMessage(sessionId, ROLE_ASSISTANT, content, traceJson, turnNo);
    }

    /**
     * 加载模型上下文快照：最近 max 条消息按时间序重建 {@link Msg} 列表。
     */
    public List<Msg> loadContext(String sessionId, int max) {
        int limit = max > 0 ? max : Integer.MAX_VALUE;
        List<AgentSessionMessage> recent = agentSessionMessageMapper.selectRecent(sessionId, limit);
        if (recent == null || recent.isEmpty()) {
            return new ArrayList<>();
        }
        // selectRecent 为倒序，反转为时间序
        Collections.reverse(recent);
        List<Msg> msgs = new ArrayList<>(recent.size());
        for (AgentSessionMessage m : recent) {
            if (StringUtils.isEmpty(m.getContent())) {
                continue;
            }
            msgs.add(ROLE_USER.equals(m.getRole())
                    ? UserMessage.builder().name(ROLE_USER).textContent(m.getContent()).build()
                    : AssistantMessage.builder().name(ProfileAgentService.AGENT_NAME).textContent(m.getContent()).build());
        }
        return msgs;
    }

    /**
     * 当前用户会话列表（按最后活跃时间倒序）。
     */
    public List<SessionVO> listSessions(String userId) {
        List<AgentSession> sessions = agentSessionMapper.selectByUserId(userId);
        if (sessions == null || sessions.isEmpty()) {
            return new ArrayList<>();
        }
        return sessions.stream().map(s -> {
            SessionVO vo = new SessionVO();
            vo.setSessionId(s.getSessionId());
            vo.setTitle(s.getTitle());
            vo.setLastActiveAt(s.getLastActiveAt() == null ? 0L : s.getLastActiveAt().getTime());
            return vo;
        }).collect(Collectors.toList());
    }

    /**
     * 会话历史回放（含工具轨迹）。
     *
     * @return 历史轮次列表；会话不存在或归属他人时返回 {@code null}（由 Controller 转「不存在」语义）
     */
    public List<HistoryTurnVO> getHistory(String sessionId, String userId) {
        if (!isOwned(sessionId, userId)) {
            return null;
        }
        List<AgentSessionMessage> messages = agentSessionMessageMapper.selectBySessionId(sessionId);
        if (messages == null || messages.isEmpty()) {
            return new ArrayList<>();
        }
        return messages.stream().map(m -> {
            HistoryTurnVO vo = new HistoryTurnVO();
            vo.setRole(m.getRole());
            vo.setContent(m.getContent());
            vo.setTools(StringUtils.isBlank(m.getTrace())
                    ? new ArrayList<>()
                    : JSONUtils.toList(m.getTrace(), HistoryTurnVO.ToolStep.class));
            return vo;
        }).collect(Collectors.toList());
    }

    /**
     * 删除单个会话（消息 + 会话），带归属校验。
     *
     * @return 是否删除成功
     */
    public boolean deleteSession(String sessionId, String userId) {
        if (!isOwned(sessionId, userId)) {
            return false;
        }
        agentSessionMessageMapper.deleteBySessionId(sessionId);
        agentSessionMapper.deleteBySessionId(sessionId);
        return true;
    }

    /**
     * 清空当前用户全部会话。
     */
    public boolean clearUserSessions(String userId) {
        List<AgentSession> sessions = agentSessionMapper.selectByUserId(userId);
        if (sessions != null && !sessions.isEmpty()) {
            List<String> ids = sessions.stream()
                    .map(AgentSession::getSessionId)
                    .collect(Collectors.toList());
            agentSessionMessageMapper.deleteBySessionIds(ids);
        }
        agentSessionMapper.deleteByUserId(userId);
        return true;
    }

    /**
     * 归属校验：会话存在且属于当前用户。
     */
    private boolean isOwned(String sessionId, String userId) {
        AgentSession session = agentSessionMapper.selectBySessionId(sessionId);
        return session != null && StringUtils.equals(session.getUserId(), userId);
    }

    private void create(String sessionId, String userId, String firstMessage) {
        Date now = new Date();
        agentSessionMapper.insert(AgentSession.builder()
                .sessionId(sessionId)
                .userId(userId)
                .title(buildTitle(firstMessage))
                .lastActiveAt(now)
                .creator(userId)
                .modifier(userId)
                .build());
    }

    private void insertMessage(String sessionId, String role, String content, String trace, int turnNo) {
        agentSessionMessageMapper.insert(AgentSessionMessage.builder()
                .sessionId(sessionId)
                .role(role)
                .content(content)
                .trace(trace)
                .turnNo(turnNo)
                .build());
    }

    /**
     * 会话标题：首条用户消息截断 30 字。
     */
    private String buildTitle(String firstMessage) {
        String text = StringUtils.defaultIfBlank(firstMessage, "新会话").trim();
        return text.length() <= TITLE_MAX_LENGTH ? text : text.substring(0, TITLE_MAX_LENGTH);
    }
}
