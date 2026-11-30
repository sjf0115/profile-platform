package com.data.profile.web.agent.workflow;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 功能：写操作的「执行计划」预览（Plan-then-Approve-then-Execute 的核心载体）。
 *
 * <p>由工作流 Agent（如 {@link GroupWorkflowAgent}）在槽位确定性解析完成后生成：LLM 只负责理解与
 * 生成计划，绝不直接落库。计划包含人类可读的动作/标题/摘要、dry-run 预估、规则树可读展示、风险提示，
 * 前端渲染为 Plan 预览卡片，用户一次审批后交 {@code DeterministicExecutor} 确定性执行。</p>
 *
 * <p>本对象会被序列化为 JSON：一路随 SSE {@code plan_preview} 事件下发前端渲染，一路落
 * {@code profile_agent_task_state.plan} 供审计与审批往返。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ExecutionPlan {

    /** 计划ID（审批往返定位，与 task_state.plan_id 一致） */
    private String planId;

    /** 意图（IntentType 名，如 GROUP_CREATE） */
    private String intent;

    /** 人类可读动作，如「创建人群」 */
    private String action;

    /** 计划标题，如「创建人群：高价值用户」 */
    private String title;

    /** 一句话摘要（同时作为助手回复文本落盘，保证历史回放可读） */
    private String summary;

    /** dry-run 预估人数（null 表示不适用或预估失败） */
    private Long estimatedCount;

    /** 规则树/参数的可读展示行 */
    @Builder.Default
    private List<PlanField> fields = new ArrayList<>();

    /** 风险提示（如预估为 0、名称可能重复等） */
    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    /** 圈选原因/补充说明（可选） */
    private String reason;

    /**
     * 计划展示行（label/value + 语义 kind 供前端差异化渲染）。
     */
    @Data
    @Builder
    @AllArgsConstructor
    @NoArgsConstructor
    public static class PlanField {
        /** 展示类型：普通文本 */
        public static final String KIND_TEXT = "text";
        /** 展示类型：圈选条件（规则树） */
        public static final String KIND_CONDITION = "condition";
        /** 展示类型：预估人数（高亮） */
        public static final String KIND_ESTIMATE = "estimate";
        /** 展示类型：投递/执行目标 */
        public static final String KIND_TARGET = "target";

        /** 字段名，如「圈选实体」 */
        private String label;
        /** 字段值，如「用户(user_id)」 */
        private String value;
        /** 语义类型：text/condition/estimate/target */
        @Builder.Default
        private String kind = KIND_TEXT;
    }
}
