package com.data.profile.web.agent.intent;

import org.apache.commons.lang3.StringUtils;

/**
 * 功能：AI 助手意图分类枚举（8 类 = 6 原子 + 2 控制）。
 *
 * <p>意图是监督者 {@code IntentRouter} 结构化输出的核心字段，也是路由分发到专家子 Agent 的依据。
 * 其中 4 个写域意图（LABEL_CREATE/GROUP_CREATE/GROUP_ANALYZE/GROUP_EXPORT）与运维意图
 * GROUP_EXECUTE 走「代码状态机工作流 + 计划级审批 + 确定性执行器」；META_QUERY 走只读 ReAct；
 * COMPOSITE 由监督者规划器分解、不单独设 Agent；FALLBACK 为无工具单次调用。</p>
 *
 * @author SmartSi
 */
public enum IntentType {

    /** 创建标签（写域） */
    LABEL_CREATE("创建标签", true, false),
    /** 圈选人群，含 estimate 预估（写域） */
    GROUP_CREATE("圈选人群", true, false),
    /** 执行/重跑人群圈选、查任务状态（写/运维） */
    GROUP_EXECUTE("执行人群圈选", true, false),
    /** 人群分析：分布 + 保存（写域） */
    GROUP_ANALYZE("人群分析", true, false),
    /** 人群投递，含 execute_export（写域） */
    GROUP_EXPORT("人群投递", true, false),
    /** 元数据探索/解释（只读） */
    META_QUERY("元数据查询", false, false),
    /** 多意图串联，触发监督者规划分解（控制，不设 Agent） */
    COMPOSITE("多意图组合", false, true),
    /** 闲聊/超纲（控制，兜底） */
    FALLBACK("闲聊或超纲", false, true);

    /** 中文描述（用于提示词与日志） */
    private final String desc;
    /** 是否写域意图（落库/触发任务，需计划级审批 + 确定性执行） */
    private final boolean writeDomain;
    /** 是否控制类意图（COMPOSITE/FALLBACK，不对应独立专家 Agent） */
    private final boolean control;

    IntentType(String desc, boolean writeDomain, boolean control) {
        this.desc = desc;
        this.writeDomain = writeDomain;
        this.control = control;
    }

    public String getDesc() {
        return desc;
    }

    public boolean isWriteDomain() {
        return writeDomain;
    }

    public boolean isControl() {
        return control;
    }

    /**
     * 宽松解析：忽略大小写与首尾空白；无法识别时回退 {@link #FALLBACK}（绝不返回 null，
     * 保证路由链路不因模型吐错枚举名而中断）。
     */
    public static IntentType fromCode(String code) {
        if (StringUtils.isBlank(code)) {
            return FALLBACK;
        }
        String normalized = code.trim().toUpperCase();
        for (IntentType type : values()) {
            if (type.name().equals(normalized)) {
                return type;
            }
        }
        return FALLBACK;
    }
}
