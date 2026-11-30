package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * AI 助手写操作任务状态（计划级审批 + 确定性执行 + 幂等）。
 *
 * <p>Phase 2 引入：写意图（如 GROUP_CREATE）经槽位解析后不再让 LLM 直接调用写工具，而是由
 * {@code GroupWorkflowAgent} 生成结构化 {@code ExecutionPlan} 落库为本记录（status=pending），
 * 前端一次审批后经 {@code DeterministicExecutor} 确定性落库。{@code idempotency_key} 保证重试/
 * 重复审批不重复创建；状态机 pending→approved→executed/failed 或 pending→rejected。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AgentTaskState {

    /** 状态：待审批 */
    public static final String STATUS_PENDING = "pending";
    /** 状态：已审批（执行中） */
    public static final String STATUS_APPROVED = "approved";
    /** 状态：已执行成功 */
    public static final String STATUS_EXECUTED = "executed";
    /** 状态：已拒绝 */
    public static final String STATUS_REJECTED = "rejected";
    /** 状态：执行失败 */
    public static final String STATUS_FAILED = "failed";

    // 自增ID
    private Long id;
    // 计划ID(审批往返定位)
    private String planId;
    // 会话ID
    private String sessionId;
    // 关联的用户消息序号
    private Integer turnNo;
    // 归属用户ID
    private String userId;
    // 意图( IntentType 名 )
    private String intent;
    // 幂等键 sha256(intent+canonical(resolvedSlots)+userId)
    private String idempotencyKey;
    // 解析后槽位JSON(确定性执行依据)
    private String resolvedSlots;
    // 计划预览JSON(规则树/预估/目标)
    private String plan;
    // 状态: pending/approved/executed/rejected/failed
    private String status;
    // 执行结果JSON
    private String result;
    // 创建时间
    private Date gmtCreate;
    // 修改时间
    private Date gmtModified;
}
