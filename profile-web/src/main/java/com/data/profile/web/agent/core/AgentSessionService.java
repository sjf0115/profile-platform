package com.data.profile.web.agent.core;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.AgentChatTurn;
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
import org.springframework.transaction.annotation.Transactional;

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

    /** 助手消息状态：正常 */
    public static final String STATUS_OK = "ok";
    /** 助手消息状态：用户中断 */
    public static final String STATUS_STOPPED = "stopped";
    /** 助手消息状态：失败 */
    public static final String STATUS_ERROR = "error";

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
        insertMessage(sessionId, ROLE_USER, content, null, STATUS_OK, turnNo);
    }

    /**
     * 落盘助手回复（携带工具调用轨迹、思考过程与状态）。
     *
     * <p>trace 列新数据统一序列化为包装对象 {@code {tools, thinking, thinkMs}}；
     * 历史存量的裸 ToolStep 数组由 {@link #getHistory} 按首字符兼容解析。</p>
     */
    public void saveAssistantTurn(String sessionId, String content, List<HistoryTurnVO.ToolStep> trace,
                                  String thinking, Long thinkMs, int turnNo, String status) {
        String traceJson = null;
        boolean hasTools = trace != null && !trace.isEmpty();
        if (hasTools || StringUtils.isNotBlank(thinking)) {
            HistoryTurnVO.TracePayload payload = new HistoryTurnVO.TracePayload();
            payload.setTools(hasTools ? trace : new ArrayList<>());
            payload.setThinking(StringUtils.trimToNull(thinking));
            payload.setThinkMs(StringUtils.isNotBlank(thinking) ? thinkMs : null);
            traceJson = JSONUtils.toJsonString(payload);
        }
        insertMessage(sessionId, ROLE_ASSISTANT, content, traceJson,
                StringUtils.defaultIfBlank(status, STATUS_OK), turnNo);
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
     * 当前用户会话列表（按最后活跃时间倒序；keyword 非空时按标题模糊过滤）。
     */
    public List<SessionVO> listSessions(String userId, String keyword) {
        List<AgentSession> sessions = agentSessionMapper.selectByUserId(userId, StringUtils.trimToNull(keyword));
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
            vo.setStatus(m.getStatus());
            vo.setTurnNo(m.getTurnNo());
            vo.setTools(new ArrayList<>());
            String trace = m.getTrace();
            if (StringUtils.isNotBlank(trace)) {
                String trimmed = trace.trim();
                if (trimmed.startsWith("[")) {
                    // 历史存量：裸 ToolStep JSON 数组
                    vo.setTools(JSONUtils.toList(trace, HistoryTurnVO.ToolStep.class));
                } else {
                    // 新格式：包装对象 {tools, thinking, thinkMs}
                    HistoryTurnVO.TracePayload payload =
                            JSONUtils.parseObject(trace, HistoryTurnVO.TracePayload.class);
                    if (payload != null) {
                        if (payload.getTools() != null) {
                            vo.setTools(payload.getTools());
                        }
                        vo.setThinking(payload.getThinking());
                        vo.setThinkMs(payload.getThinkMs());
                    }
                }
            }
            return vo;
        }).collect(Collectors.toList());
    }

    /**
     * 删除单个会话（消息 + 会话），带归属校验。
     *
     * @return 是否删除成功
     */
    @Transactional(rollbackFor = Exception.class)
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
    @Transactional(rollbackFor = Exception.class)
    public boolean clearUserSessions(String userId) {
        List<AgentSession> sessions = agentSessionMapper.selectByUserId(userId, null);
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
     * 重命名会话标题（带归属校验）。
     *
     * @return 是否成功；会话不存在或归属他人时返回 false
     */
    public boolean renameSession(String sessionId, String userId, String title) {
        if (!isOwned(sessionId, userId)) {
            return false;
        }
        String clean = StringUtils.trimToEmpty(title);
        if (clean.isEmpty()) {
            return false;
        }
        agentSessionMapper.updateTitle(sessionId,
                clean.length() <= TITLE_MAX_LENGTH * 2 ? clean : clean.substring(0, TITLE_MAX_LENGTH * 2));
        return true;
    }

    /**
     * 内部更新标题（LLM 自动生成用，无归属校验，仅由服务内部异步调用）。
     */
    public void updateTitleInternal(String sessionId, String title) {
        if (StringUtils.isBlank(title)) {
            return;
        }
        String clean = title.trim();
        agentSessionMapper.updateTitle(sessionId,
                clean.length() <= TITLE_MAX_LENGTH ? clean : clean.substring(0, TITLE_MAX_LENGTH));
    }

    /**
     * 会话首条用户消息正文（生成语义标题用）。
     */
    public String getFirstUserContent(String sessionId) {
        return agentSessionMessageMapper.selectFirstUserContent(sessionId);
    }

    /**
     * 准备「重新生成」轮次：校验归属 → 删除最后一条助手回复 → 定位最后一条用户消息序号。
     * 返回的 {@link AgentChatTurn} 复用已有用户消息（不重复落盘），助手序号 = 用户序号 + 1。
     *
     * @return 轮次句柄；无可重新生成的用户消息时返回 {@code null}
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentChatTurn prepareRegenerateTurn(String sessionId, String userId) {
        if (!isOwned(sessionId, userId)) {
            return null;
        }
        Integer lastUserTurn = agentSessionMessageMapper.selectLastUserTurnNo(sessionId);
        if (lastUserTurn == null || lastUserTurn == 0) {
            return null;
        }
        // 删除旧的助手回复（可能多条，逐条删至最后一条用户消息之后无助手消息）
        agentSessionMessageMapper.deleteLastAssistant(sessionId);
        touch(sessionId);
        return new AgentChatTurn(sessionId, lastUserTurn, lastUserTurn + 1);
    }

    /**
     * 截断会话：删除 turn_no >= 指定值的全部消息（编辑历史消息后重发前调用），带归属校验。
     *
     * @return 是否成功；会话不存在或归属他人时返回 false
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean truncateFromTurn(String sessionId, String userId, int turnNo) {
        if (!isOwned(sessionId, userId)) {
            return false;
        }
        if (turnNo <= 0) {
            return false;
        }
        agentSessionMessageMapper.deleteFromTurn(sessionId, turnNo);
        touch(sessionId);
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

    private void insertMessage(String sessionId, String role, String content, String trace, String status, int turnNo) {
        agentSessionMessageMapper.insert(AgentSessionMessage.builder()
                .sessionId(sessionId)
                .role(role)
                .content(content)
                .trace(trace)
                .status(status)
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
