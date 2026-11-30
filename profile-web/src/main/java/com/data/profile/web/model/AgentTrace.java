package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * AI 助手结构化审计轨迹（意图/置信度/槽位/计划/审批/工具/成本/时延）。
 *
 * <p>Phase 0 以 shadow 模式写入：仅记录 {@code IntentRouter} 的分类结果，不改变现有单 Agent 行为，
 * 用于人工抽检意图准确率。后续 Phase 逐步补全 plan/approval/tokens/latency 等字段。</p>
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AgentTrace {
    // 自增ID
    private Long id;
    // 会话ID
    private String sessionId;
    // 关联的用户消息序号
    private Integer turnNo;
    // 触发用户ID
    private String userId;
    // 阶段: shadow-影子分类(不改行为), live-正式路由
    private String phase;
    // 识别意图( IntentType 名 )
    private String intent;
    // 置信度 0~1
    private Double confidence;
    // LLM 抽取的原始槽位JSON
    private String rawSlots;
    // 解析后槽位JSON
    private String resolvedSlots;
    // 计划摘要JSON(Phase2)
    private String plan;
    // 审批结果: approved/rejected/null(Phase2)
    private String approval;
    // 工具调用轨迹JSON
    private String tools;
    // token 消耗
    private Integer tokens;
    // 端到端时延(毫秒)
    private Long latencyMs;
    // 状态: ok/error
    private String status;
    // 创建时间
    private Date gmtCreate;
}
