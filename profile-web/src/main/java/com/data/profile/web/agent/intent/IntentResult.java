package com.data.profile.web.agent.intent;

import com.data.profile.web.agent.slot.SlotState;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能：监督者 {@code IntentRouter} 的结构化输出信封。
 *
 * <p>承载一次意图识别 + 槽位抽取的结果：意图、置信度、原始槽位（LLM 抽取的自然值）、
 * 逐槽解析状态、解析后槽位（ID/归一值）、是否需要澄清及结构化澄清问句（带候选）、以及 Plan 摘要。
 * rawSlots 与 resolvedSlots 双留痕，便于审计与回放。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class IntentResult {

    /** 识别出的意图（绝不 null，未识别回退 FALLBACK） */
    private IntentType intent;

    /** 置信度 0~1 */
    private double confidence;

    /** LLM 抽取的原始槽位（自然值：标签名、算子别名、口语取值） */
    @Builder.Default
    private Map<String, Object> rawSlots = new LinkedHashMap<>();

    /** 逐槽解析状态 */
    @Builder.Default
    private Map<String, SlotState> slotStates = new LinkedHashMap<>();

    /** 解析后的槽位（真实 ID / 归一算子 / 类型校验后的值） */
    @Builder.Default
    private Map<String, Object> resolvedSlots = new LinkedHashMap<>();

    /** 是否需要澄清（任一槽 MISSING/AMBIGUOUS/INVALID 或 intent 触发 clarification_needed） */
    private boolean needClarify;

    /** 结构化澄清问句（批量，一次性问全部缺/歧义槽，减少对话轮次） */
    @Builder.Default
    private List<Clarification> clarifications = new ArrayList<>();

    /** 模型给出的 clarification_needed 文本（逃逸字段，翻译为规则前必须剥离） */
    private String clarificationText;

    /** 低置信兜底：当 confidence 低于阈值时置 true，路由层据此走澄清/兜底 */
    private boolean lowConfidence;

    /**
     * 单条澄清问句（带可点候选）。
     */
    @Data
    @Builder
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Clarification {
        /** 槽位路径，如 condition_filter[0].label */
        private String slotPath;
        /** 澄清问句 */
        private String question;
        /** 候选项（单选/多选） */
        @Builder.Default
        private List<Candidate> candidates = new ArrayList<>();
    }

    /**
     * 澄清候选项（id 用于回填，name 用于展示）。
     */
    @Data
    @Builder
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Candidate {
        private String id;
        private String name;
    }
}
