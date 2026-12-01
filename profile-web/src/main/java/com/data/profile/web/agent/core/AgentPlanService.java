package com.data.profile.web.agent.core;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.PlanResultVO;
import com.data.profile.web.agent.exec.DeterministicExecutor;
import com.data.profile.web.agent.guard.Guardrails;
import com.data.profile.web.agent.support.AgentMonitorLog;
import com.data.profile.web.dao.AgentTaskStateMapper;
import com.data.profile.web.dao.AgentTraceMapper;
import com.data.profile.web.model.AgentTaskState;
import com.data.profile.web.model.AgentTrace;
import com.data.profile.web.security.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：计划级审批编排服务（Phase 2「计划审批 + 确定性执行」的中枢）。
 *
 * <p>用户对 Plan 预览卡片一次审批后，前端 REST 回调本服务，完成：
 * <ol>
 *   <li><b>归属校验</b>：计划必须属于当前用户，跨用户按「不存在」语义处理；</li>
 *   <li><b>状态机 CAS</b>：{@code pending→approved}（或 {@code pending→rejected}），并发双审批只允许一次成功流转；</li>
 *   <li><b>幂等去重</b>：同幂等键 + 同用户已成功执行过，则复用历史结果，绝不重复创建；</li>
 *   <li><b>确定性执行</b>：交 {@link DeterministicExecutor} 落库（LLM 全程不参与）；</li>
 *   <li><b>审计与回放</b>：终态与结果写回 {@code agent_task_state}，审批写 {@code agent_trace}，
 *       并把结果摘要补写进会话历史，保证刷新/回放可见。</li>
 * </ol>
 *
 * @author SmartSi
 */
@Slf4j
@Service
public class AgentPlanService {

    /** 审批阶段 agent_trace 标识 */
    private static final String PHASE_APPROVE = "approve";
    /** agent_trace 正常状态：流程按预期完成（含用户拒绝、配额拦截等预期业务结果） */
    private static final String TRACE_OK = "ok";
    /** agent_trace 错误状态：确定性执行真正失败等异常 */
    private static final String TRACE_ERROR = "error";

    @Resource
    private AgentTaskStateMapper agentTaskStateMapper;
    @Resource
    private AgentTraceMapper agentTraceMapper;
    @Resource
    private DeterministicExecutor deterministicExecutor;
    @Resource
    private AgentSessionService agentSessionService;
    @Resource
    private Guardrails guardrails;

    /**
     * 审批一个待执行计划。
     *
     * @param planId   计划ID
     * @param approved true=批准并执行；false=拒绝
     * @param ctx      审批请求线程捕获的用户上下文
     * @return 执行/拒绝结果（绝不抛异常，异常均转为 failed 结果）
     */
    public PlanResultVO approve(String planId, boolean approved, UserContext ctx) {
        if (StringUtils.isBlank(planId)) {
            return PlanResultVO.builder().status(AgentTaskState.STATUS_FAILED)
                    .success(false).message("计划ID不能为空").build();
        }
        String userId = ctx.getUser().getUserId();
        AgentTaskState state = agentTaskStateMapper.selectByPlanId(planId);
        if (state == null || !StringUtils.equals(state.getUserId(), userId)) {
            log.warn("[approve] 计划不存在或归属校验失败: planId={}, userId={}", planId, userId);
            return PlanResultVO.builder().planId(planId).status(AgentTaskState.STATUS_FAILED)
                    .success(false).message("计划不存在或无权操作").build();
        }
        PlanResultVO result = approved ? approveAndExecute(state, ctx) : reject(state);
        AgentMonitorLog.emit(AgentMonitorLog.STAGE_APPROVE, state.getSessionId(),
                "planId", planId, "decision", approved ? "approved" : "rejected",
                "intent", state.getIntent(), "status", result.getStatus(), "success", result.isSuccess());
        return result;
    }

    /**
     * 拒绝：CAS pending→rejected，落终态并补写会话历史。
     */
    private PlanResultVO reject(AgentTaskState state) {
        int rows = agentTaskStateMapper.compareAndSetStatus(state.getPlanId(),
                AgentTaskState.STATUS_PENDING, AgentTaskState.STATUS_REJECTED);
        if (rows == 0) {
            return currentResult(state.getPlanId(), "该计划已处理，无需重复操作");
        }
        PlanResultVO result = PlanResultVO.builder()
                .planId(state.getPlanId())
                .intent(state.getIntent())
                .status(AgentTaskState.STATUS_REJECTED)
                .success(false)
                .message("已取消该计划，未做任何变更。")
                .build();
        agentTaskStateMapper.updateResult(state.getPlanId(), AgentTaskState.STATUS_REJECTED,
                JSONUtils.toJsonString(result));
        recordTrace(state, "rejected", TRACE_OK);
        appendSessionMessage(state, result.getMessage());
        return result;
    }

    /**
     * 批准并执行：CAS pending→approved（并发防护）→ 幂等去重 → 确定性执行 → 落终态。
     */
    private PlanResultVO approveAndExecute(AgentTaskState state, UserContext ctx) {
        // Phase 3 守卫：写配额校验，在状态机 CAS 之前拦截。被拦截的计划保持 pending，
        // 配额恢复后用户可重新审批，不产生终态污染（幂等键仍防重复创建）。
        String blocked = guardrails.checkWriteQuota(state.getUserId(), state.getIntent());
        if (blocked != null) {
            log.warn("[approve] 写配额拦截，保持 pending: planId={}, userId={}, intent={}",
                    state.getPlanId(), state.getUserId(), state.getIntent());
            recordTrace(state, "blocked", TRACE_OK);
            return PlanResultVO.builder()
                    .planId(state.getPlanId())
                    .intent(state.getIntent())
                    .status(AgentTaskState.STATUS_FAILED)
                    .success(false)
                    .message(blocked)
                    .build();
        }
        int rows = agentTaskStateMapper.compareAndSetStatus(state.getPlanId(),
                AgentTaskState.STATUS_PENDING, AgentTaskState.STATUS_APPROVED);
        if (rows == 0) {
            // 已被处理（双击/重复请求）：幂等返回当前终态，绝不重复执行
            return currentResult(state.getPlanId(), "该计划已处理，无需重复审批");
        }

        // 幂等键去重：同键同用户已成功执行过 → 复用历史结果，不重复创建
        List<AgentTaskState> executed = agentTaskStateMapper.selectExecutedByIdempotencyKey(
                state.getIdempotencyKey(), state.getUserId());
        if (executed != null && !executed.isEmpty()) {
            PlanResultVO dedup = reusePriorResult(executed.get(0), state.getPlanId());
            agentTaskStateMapper.updateResult(state.getPlanId(), AgentTaskState.STATUS_EXECUTED,
                    JSONUtils.toJsonString(dedup));
            recordTrace(state, "approved", TRACE_OK);
            appendSessionMessage(state, dedup.getMessage());
            return dedup;
        }

        PlanResultVO result = deterministicExecutor.execute(state, ctx);
        String terminal = result.isSuccess() ? AgentTaskState.STATUS_EXECUTED : AgentTaskState.STATUS_FAILED;
        agentTaskStateMapper.updateResult(state.getPlanId(), terminal, JSONUtils.toJsonString(result));
        recordTrace(state, "approved", result.isSuccess() ? TRACE_OK : TRACE_ERROR);
        appendSessionMessage(state, result.getMessage());
        return result;
    }

    /**
     * 读取当前终态结果（重复审批/已处理时幂等返回）。
     */
    private PlanResultVO currentResult(String planId, String fallbackMsg) {
        AgentTaskState cur = agentTaskStateMapper.selectByPlanId(planId);
        if (cur != null && StringUtils.isNotBlank(cur.getResult())) {
            PlanResultVO vo = JSONUtils.parseObject(cur.getResult(), PlanResultVO.class);
            if (vo != null) {
                vo.setPlanId(planId);
                vo.setDeduped(true);
                return vo;
            }
        }
        String status = cur == null ? AgentTaskState.STATUS_FAILED : cur.getStatus();
        return PlanResultVO.builder()
                .planId(planId)
                .intent(cur == null ? null : cur.getIntent())
                .status(status)
                .success(AgentTaskState.STATUS_EXECUTED.equals(status))
                .deduped(true)
                .message(fallbackMsg)
                .build();
    }

    /**
     * 复用同幂等键的历史成功结果（改写 planId 并标记 deduped）。
     */
    private PlanResultVO reusePriorResult(AgentTaskState prior, String planId) {
        PlanResultVO vo = StringUtils.isBlank(prior.getResult())
                ? null : JSONUtils.parseObject(prior.getResult(), PlanResultVO.class);
        if (vo == null) {
            vo = PlanResultVO.builder().intent(prior.getIntent()).build();
        }
        vo.setPlanId(planId);
        vo.setStatus(AgentTaskState.STATUS_EXECUTED);
        vo.setSuccess(true);
        vo.setDeduped(true);
        if (StringUtils.isBlank(vo.getMessage())) {
            vo.setMessage("该操作此前已成功执行，本次未重复创建。");
        }
        return vo;
    }

    /**
     * 写入审批阶段结构化轨迹（approval + trace 状态），失败被吞掉不影响主流程。
     *
     * <p>{@code traceStatus} 表达「本条轨迹是否为一次异常」，与业务审批结果（approval）解耦：
     * 用户拒绝（rejected）、配额拦截（blocked）都是<b>预期内的正常业务结果</b>，记 {@link #TRACE_OK}；
     * 仅确定性执行真正失败才记 {@link #TRACE_ERROR}。这样在线指标 errorRate 只反映工具/流程真实故障，
     * 不被正常限流/拒绝虚高。</p>
     */
    private void recordTrace(AgentTaskState state, String approval, String traceStatus) {
        try {
            agentTraceMapper.insert(AgentTrace.builder()
                    .sessionId(state.getSessionId())
                    .turnNo(state.getTurnNo())
                    .userId(state.getUserId())
                    .phase(PHASE_APPROVE)
                    .intent(state.getIntent())
                    .plan(state.getPlan())
                    .approval(approval)
                    .status(traceStatus)
                    .build());
        } catch (Exception e) {
            log.warn("[approve] 写入 agent_trace 失败: planId={}, err={}", state.getPlanId(), e.getMessage());
        }
    }

    /**
     * 把审批结果摘要补写进会话历史（独立 REST 往返，非 SSE 流），保证刷新/回放可见。
     */
    private void appendSessionMessage(AgentTaskState state, String text) {
        if (StringUtils.isBlank(state.getSessionId()) || StringUtils.isBlank(text)) {
            return;
        }
        try {
            int turnNo = agentSessionService.nextTurnNo(state.getSessionId());
            // 审批摘要非流式产生，无工具轨迹与思考过程
            agentSessionService.saveAssistantTurn(state.getSessionId(), text, null, null, null, turnNo,
                    AgentSessionService.STATUS_OK);
            agentSessionService.touch(state.getSessionId());
        } catch (Exception e) {
            log.warn("[approve] 补写会话历史失败: planId={}, err={}", state.getPlanId(), e.getMessage());
        }
    }
}
