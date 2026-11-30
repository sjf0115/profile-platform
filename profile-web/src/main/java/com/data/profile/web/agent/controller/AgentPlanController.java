package com.data.profile.web.agent.controller;

import com.data.profile.common.enums.ResponseCode;
import com.data.profile.web.agent.core.AgentPlanService;
import com.data.profile.web.agent.dto.PlanApproveRequest;
import com.data.profile.web.agent.dto.PlanResultVO;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.security.UserContextHolder;
import com.data.profile.web.vo.Response;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 功能：AI 助手「计划级审批」接口（Phase 2）。
 *
 * <p>写意图（如 GROUP_CREATE）经槽位解析后生成 {@code ExecutionPlan} 并通过 SSE {@code plan_preview}
 * 事件下发前端；用户一次审批后由本接口回调 {@link AgentPlanService} 完成状态机 CAS、幂等去重与
 * 确定性执行。审批是独立 REST 往返，不占用 SSE 对话流，受全局认证拦截器保护。</p>
 *
 * @author SmartSi
 */
@Slf4j
@RestController
@RequestMapping(value = "/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentPlanController {

    @Resource
    private AgentPlanService agentPlanService;

    /**
     * 审批（批准执行 / 拒绝）一个待执行计划，返回确定性执行结果。
     */
    @PostMapping("/plan/approve")
    public Response<PlanResultVO> approve(@RequestBody PlanApproveRequest request) {
        UserContext ctx;
        try {
            ctx = UserContextHolder.getUserContext();
        } catch (Exception e) {
            return Response.error("未登录或登录已失效，请先登录", ResponseCode.ERROR);
        }
        if (request == null || StringUtils.isBlank(request.getPlanId())) {
            return Response.error("计划ID不能为空", ResponseCode.ERROR);
        }
        try {
            PlanResultVO result = agentPlanService.approve(request.getPlanId(), request.isApproved(), ctx);
            return Response.success(result);
        } catch (Exception e) {
            log.error("[approve] 计划审批失败: planId={}", request.getPlanId(), e);
            return Response.error(StringUtils.defaultIfBlank(e.getMessage(), "计划审批失败"), ResponseCode.ERROR);
        }
    }
}
