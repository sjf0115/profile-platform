package com.data.profile.web.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 功能：计划审批 + 确定性执行的返回结果。
 *
 * <p>Phase 2「计划级审批 + 确定性执行器」的出口 DTO：用户对 {@code ExecutionPlan} 一次审批后，
 * 后端 REST 接口（{@code POST /agent/plan/approve}）返回本对象，前端据此把 Plan 卡片切换为
 * 「已执行/已拒绝/执行失败」态并展示结果摘要（如新建人群 ID、预估人数）。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class PlanResultVO {

    /** 计划ID（与审批请求一致，前端定位对应卡片） */
    private String planId;

    /** 意图（IntentType 名，如 GROUP_CREATE） */
    private String intent;

    /** 终态：executed / rejected / failed（对齐 AgentTaskState 状态常量） */
    private String status;

    /** 是否执行成功（仅 executed 为 true） */
    private boolean success;

    /** 人类可读结果摘要（成功/失败/拒绝均给出，用于卡片展示与历史回放） */
    private String message;

    /** 幂等命中：本次未重复执行，而是复用了同幂等键的历史成功结果 */
    private boolean deduped;

    /** 新建人群ID（GROUP_CREATE 成功时回填，其余为 null） */
    private String groupId;

    /** 新建人群名称（GROUP_CREATE 回填） */
    private String groupName;

    /** 预估/实际人数（GROUP_CREATE 回填，可为 null） */
    private Long estimatedCount;
}
