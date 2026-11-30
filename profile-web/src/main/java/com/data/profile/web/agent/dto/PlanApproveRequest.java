package com.data.profile.web.agent.dto;

import lombok.Data;

/**
 * 功能：计划审批请求体（{@code POST /agent/plan/approve}）。
 *
 * <p>Phase 2「计划级审批」：前端 Plan 预览卡片点击「批准执行 / 取消」后，携带 {@code planId} 与
 * {@code approved} 回调后端；后端据 {@code planId} 定位待审批的 {@code AgentTaskState}，做状态机 CAS
 * 流转与幂等校验后交确定性执行器落库。审批是独立 REST 往返，不占用 SSE 对话流。</p>
 *
 * @author SmartSi
 */
@Data
public class PlanApproveRequest {

    /** 计划ID（定位待审批任务，必填） */
    private String planId;

    /** 是否批准：true=批准并执行，false=拒绝（终止该计划） */
    private boolean approved;

    /** 会话ID（可选，用于把审批结果补写进会话历史，缺省则取任务态中记录的会话） */
    private String sessionId;
}
