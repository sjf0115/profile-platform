package com.data.profile.web.agent.controller;

import com.data.profile.common.enums.ResponseCode;
import com.data.profile.web.agent.core.AgentSessionService;
import com.data.profile.web.agent.dto.HistoryTurnVO;
import com.data.profile.web.agent.dto.SessionVO;
import com.data.profile.web.security.UserContextHolder;
import com.data.profile.web.vo.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：AI 助手会话管理接口（列表/历史回放/删除）。
 *
 * <p>会话归属当前登录用户（UserContext），跨用户访问按「会话不存在」语义返回，
 * 避免泄露会话存在性。受全局认证拦截器保护。</p>
 *
 * @author SmartSi
 */
@Slf4j
@RestController
@RequestMapping(value = "/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentSessionController {

    @Resource
    private AgentSessionService agentSessionService;

    /**
     * 当前用户会话列表（按最后活跃时间倒序，前端按时间分组展示）。
     */
    @GetMapping("/sessions")
    public Response<List<SessionVO>> listSessions() {
        return Response.success(agentSessionService.listSessions(UserContextHolder.currentUserId()));
    }

    /**
     * 会话历史回放（含工具调用轨迹）。
     */
    @GetMapping("/sessions/{sessionId}/history")
    public Response<List<HistoryTurnVO>> getHistory(@PathVariable String sessionId) {
        List<HistoryTurnVO> history = agentSessionService.getHistory(sessionId, UserContextHolder.currentUserId());
        if (history == null) {
            return Response.error("会话不存在", ResponseCode.ERROR);
        }
        return Response.success(history);
    }

    /**
     * 删除单个会话。
     */
    @DeleteMapping("/sessions/{sessionId}")
    public Response<Boolean> deleteSession(@PathVariable String sessionId) {
        boolean deleted = agentSessionService.deleteSession(sessionId, UserContextHolder.currentUserId());
        if (!deleted) {
            return Response.error("会话不存在", ResponseCode.ERROR);
        }
        return Response.success(true);
    }

    /**
     * 清空当前用户全部会话。
     */
    @DeleteMapping("/sessions")
    public Response<Boolean> clearSessions() {
        return Response.success(agentSessionService.clearUserSessions(UserContextHolder.currentUserId()));
    }
}
