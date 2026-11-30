package com.data.profile.web.agent.slot;

/**
 * 功能：槽位解析策略。
 *
 * <p>声明 {@link SlotDef} 对应的确定性解析方式，由 {@code SlotResolver} 执行（Java 侧，非 LLM）：
 * 名称→ID、算子归一、值类型校验、递归条件树解析。enum 运行时注入后，解析主要承担「enum 外口语名
 * 回退 fuzzy resolve」与「对 catalog 的防御性二次校验」。</p>
 *
 * @author SmartSi
 */
public enum ResolveType {

    /** 无需解析（自由文本/已由 enum 约束） */
    NONE,
    /** 名称/ID → 真实 ID（实体、标签、人群） */
    NAME_TO_ID,
    /** 算子别名 → 标准 op（对齐 get_label_operators） */
    ENUM_NORMALIZE,
    /** 取值按数据类型校验/强转（数值规范十进制、日期格式、枚举受控值） */
    TYPE_COERCE,
    /** 递归条件过滤树解析（leaf/group/node，逐叶 NAME_TO_ID + ENUM_NORMALIZE + TYPE_COERCE） */
    LABEL_CONDITION
}
