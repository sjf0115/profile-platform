package com.data.profile.web.agent.slot;

/**
 * 功能：槽位解析状态机。
 *
 * <p>每个槽位经 {@code SlotResolver} 确定性解析后落入以下状态之一，状态聚合驱动批量澄清：
 * 任一槽位为 MISSING/AMBIGUOUS/INVALID 即触发 needClarify。enum 运行时注入后模型直接选合法值，
 * 可大幅减少 AMBIGUOUS。</p>
 *
 * @author SmartSi
 */
public enum SlotState {

    /** 原始态：LLM 刚抽取、尚未解析 */
    RAW,
    /** 已解析：名称→ID/算子归一/值类型校验全部通过 */
    RESOLVED,
    /** 歧义：命中多个候选，需用户从候选中选择 */
    AMBIGUOUS,
    /** 缺失：必填槽位未提供 */
    MISSING,
    /** 非法：值类型/算子/取值不合法 */
    INVALID
}
