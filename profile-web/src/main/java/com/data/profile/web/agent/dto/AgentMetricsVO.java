package com.data.profile.web.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 功能：AI 助手在线运营指标（Phase 3「在线指标」出口 VO）。
 *
 * <p>由 {@code AgentMetricsService} 基于 {@code profile_agent_trace} 与 {@code profile_agent_task_state}
 * 的聚合查询在指定时间窗口内计算，覆盖计划点名的四项核心指标：澄清率、审批拒绝率、
 * 工具/流程错误率、fallback 率，并附意图分布与任务态分布，供运营看板与告警消费。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AgentMetricsVO {

    /** 统计窗口（天） */
    private int days;

    /** live 阶段意图分类总数 */
    private long liveClassifications;

    /** 意图分布（live 阶段，intent 名 → 次数） */
    @Builder.Default
    private Map<String, Long> intentDistribution = new LinkedHashMap<>();

    /** fallback 率 = FALLBACK 数 / live 分类总数 */
    private double fallbackRate;

    /** slot 阶段轨迹总数 */
    private long slotTotal;

    /** slot 阶段触发澄清的次数 */
    private long slotClarify;

    /** 澄清率 = slot 澄清数 / slot 轨迹总数 */
    private double clarifyRate;

    /** 全部阶段轨迹总数 */
    private long traceTotal;

    /** 错误轨迹数（status=error） */
    private long traceError;

    /** 错误率 = 错误轨迹数 / 全部轨迹数（工具/流程健康度代理指标） */
    private double errorRate;

    /** 任务态分布（status → 次数） */
    @Builder.Default
    private Map<String, Long> taskStatusDistribution = new LinkedHashMap<>();

    /** 执行成功的计划数（executed） */
    private long planExecuted;

    /** 被拒绝的计划数（rejected） */
    private long planRejected;

    /** 审批终态数（executed + rejected + failed） */
    private long planApprovedTerminal;

    /** 审批拒绝率 = rejected / 审批终态数 */
    private double approvalRejectRate;
}
