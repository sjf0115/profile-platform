package com.data.profile.web.agent.guard;

import com.data.profile.web.agent.config.AgentProperties;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.dao.AgentTaskStateMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Date;

/**
 * 功能：AI 助手写操作守卫（Phase 3「Guardrails」）。
 *
 * <p>在计划审批执行前做安全校验，当前实现写操作配额限流：同一用户对同一写意图，24 小时内已成功执行
 * （{@code executed}）的次数达到 {@code agent.max-write-executions-per-day} 上限时拒绝，防止误操作/滥用
 * 造成批量落库。校验挂在 {@code AgentPlanService.approveAndExecute} 的状态机 CAS 之前——被拦截的计划
 * 保持 {@code pending}，配额恢复后用户可重新审批，不产生终态污染。</p>
 *
 * <p>fail-open 策略：配额查询本身异常时放行（DB 仍是最终事实源，幂等键已防重复创建），
 * 避免守卫组件故障阻断正常业务。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class Guardrails {

    /** 一天的毫秒数（配额滑动窗口） */
    private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;

    @Resource
    private AgentTaskStateMapper agentTaskStateMapper;
    @Resource
    private AgentProperties agentProperties;

    /**
     * 写操作配额校验。
     *
     * @param userId 用户ID
     * @param intent 意图名（IntentType 名）
     * @return {@code null} 表示放行；非 null 为面向用户的拒绝原因
     */
    public String checkWriteQuota(String userId, String intent) {
        int limit = agentProperties.getMaxWriteExecutionsPerDay();
        if (limit <= 0 || StringUtils.isBlank(userId) || StringUtils.isBlank(intent)) {
            return null;
        }
        IntentType type = IntentType.fromCode(intent);
        if (!type.isWriteDomain()) {
            // 非写域意图（只读/控制类）不限流
            return null;
        }
        try {
            Date since = new Date(System.currentTimeMillis() - ONE_DAY_MS);
            int used = agentTaskStateMapper.countExecuted(userId, intent, since);
            if (used >= limit) {
                log.warn("[guard] 写配额超限拦截: userId={}, intent={}, used={}, limit={}",
                        userId, intent, used, limit);
                return String.format("今日「%s」操作已达上限（%d 次/天），请明日再试或联系管理员。",
                        type.getDesc(), limit);
            }
        } catch (Exception e) {
            log.warn("[guard] 写配额查询失败，放行: userId={}, intent={}, err={}", userId, intent, e.getMessage());
        }
        return null;
    }
}
