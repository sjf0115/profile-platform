package com.data.profile.web.agent.observability;

import com.data.profile.web.agent.dto.AgentMetricsVO;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.router.IntentRouter;
import com.data.profile.web.dao.AgentTaskStateMapper;
import com.data.profile.web.dao.AgentTraceMapper;
import com.data.profile.web.model.AgentTaskState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能：AI 助手在线运营指标服务（Phase 3「在线指标」）。
 *
 * <p>基于 {@code profile_agent_trace} 与 {@code profile_agent_task_state} 的聚合查询，在指定时间窗口内
 * 计算计划点名的四项核心指标——澄清率、审批拒绝率、工具/流程错误率、fallback 率，并附意图分布与
 * 任务态分布。全部为只读聚合，供运营看板与告警消费，不改动任何业务链路。</p>
 *
 * <p>阶段/状态口径与埋点侧保持一致：意图分布取 {@code phase=live} 分类轨迹；澄清率取 {@code phase=slot}
 * 中 {@code status=clarify} 占比；错误率取全阶段 {@code status=error} 占比；审批拒绝率取任务态
 * {@code rejected /（executed+rejected+failed）}。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Service
public class AgentMetricsService {

    /** slot 解析阶段标识（与 {@code ProfileAgentService.PHASE_SLOT} 一致） */
    private static final String PHASE_SLOT = "slot";
    /** slot 阶段触发澄清的状态标识（与 {@code ProfileAgentService.recordSlotTrace} 一致） */
    private static final String STATUS_CLARIFY = "clarify";
    /** 轨迹错误状态标识 */
    private static final String STATUS_ERROR = "error";
    /** 一天的毫秒数 */
    private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;
    /** 统计窗口上限（天），防止超大 days 触发全表聚合慢查询 */
    private static final int MAX_WINDOW_DAYS = 90;

    @Resource
    private AgentTraceMapper agentTraceMapper;
    @Resource
    private AgentTaskStateMapper agentTaskStateMapper;

    /**
     * 计算最近 {@code days} 天的在线指标。
     *
     * @param days 统计窗口（天）；<=0 时按 7 天兜底，超过 {@value #MAX_WINDOW_DAYS} 天按上限截断
     * @return 指标聚合结果（绝不返回 null）
     */
    public AgentMetricsVO metrics(int days) {
        int window = days <= 0 ? 7 : Math.min(days, MAX_WINDOW_DAYS);
        Date since = new Date(System.currentTimeMillis() - (long) window * ONE_DAY_MS);

        // 1) 意图分布 + fallback 率（live 阶段分类轨迹）
        Map<String, Long> intentDist =
                toCountMap(agentTraceMapper.statIntentByPhase(IntentRouter.PHASE_LIVE, since), "intent");
        long liveTotal = sum(intentDist);
        long fallback = intentDist.getOrDefault(IntentType.FALLBACK.name(), 0L);

        // 2) 澄清率（slot 阶段：clarify / 全部 slot 轨迹）
        Map<String, Long> slotStatus = toCountMap(agentTraceMapper.statStatusByPhase(PHASE_SLOT, since), "status");
        long slotTotal = sum(slotStatus);
        long slotClarify = slotStatus.getOrDefault(STATUS_CLARIFY, 0L);

        // 3) 错误率（全阶段：error / 全部轨迹）——工具/流程健康度代理指标
        Map<String, Long> allStatus = toCountMap(agentTraceMapper.statStatusByPhase(null, since), "status");
        long traceTotal = sum(allStatus);
        long traceError = allStatus.getOrDefault(STATUS_ERROR, 0L);

        // 4) 任务态分布 + 审批拒绝率（rejected / 审批终态）
        Map<String, Long> taskDist = toCountMap(agentTaskStateMapper.statByStatus(since), "status");
        long executed = taskDist.getOrDefault(AgentTaskState.STATUS_EXECUTED, 0L);
        long rejected = taskDist.getOrDefault(AgentTaskState.STATUS_REJECTED, 0L);
        long failed = taskDist.getOrDefault(AgentTaskState.STATUS_FAILED, 0L);
        long terminal = executed + rejected + failed;

        return AgentMetricsVO.builder()
                .days(window)
                .liveClassifications(liveTotal)
                .intentDistribution(intentDist)
                .fallbackRate(rate(fallback, liveTotal))
                .slotTotal(slotTotal)
                .slotClarify(slotClarify)
                .clarifyRate(rate(slotClarify, slotTotal))
                .traceTotal(traceTotal)
                .traceError(traceError)
                .errorRate(rate(traceError, traceTotal))
                .taskStatusDistribution(taskDist)
                .planExecuted(executed)
                .planRejected(rejected)
                .planApprovedTerminal(terminal)
                .approvalRejectRate(rate(rejected, terminal))
                .build();
    }

    /**
     * 把聚合行 {@code [{keyField=..., cnt=...}, ...]} 转为有序计数 Map（key 为空归入 "unknown"）。
     */
    private Map<String, Long> toCountMap(List<Map<String, Object>> rows, String keyField) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (rows == null) {
            return result;
        }
        for (Map<String, Object> row : rows) {
            if (row == null) {
                continue;
            }
            Object k = row.get(keyField);
            Object v = row.get("cnt");
            String key = k == null ? "unknown" : String.valueOf(k);
            long cnt = v instanceof Number ? ((Number) v).longValue() : 0L;
            result.merge(key, cnt, Long::sum);
        }
        return result;
    }

    private long sum(Map<String, Long> counts) {
        long total = 0L;
        for (Long v : counts.values()) {
            total += v == null ? 0L : v;
        }
        return total;
    }

    private double rate(long numerator, long denominator) {
        return denominator <= 0 ? 0.0 : (double) numerator / denominator;
    }
}
