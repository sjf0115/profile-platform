package com.data.profile.web.agent.slot;

/**
 * 功能：槽位值类型。
 *
 * <p>用于 {@link SlotDef} 声明槽位的数据形态，驱动 {@code SlotResolver} 选择解析/校验策略，
 * 并与 slot JSON Schema 的字段类型对齐。CONDITION_GROUP 表示递归过滤树（人群圈选条件）。</p>
 *
 * @author SmartSi
 */
public enum SlotType {

    /** 自由文本 */
    STRING,
    /** 枚举（取值来自运行时注入的 enum） */
    ENUM,
    /** 数值 */
    NUMBER,
    /** 日期/时间 */
    DATE,
    /** 实体引用（名/ID → entity_identifier_id） */
    ENTITY_REF,
    /** 标签引用（名/ID → label_id） */
    LABEL_REF,
    /** 人群引用（名/ID → group_id） */
    GROUP_REF,
    /** 递归条件过滤树（leaf/group/node） */
    CONDITION_GROUP,
    /** 普通数组 */
    ARRAY
}
