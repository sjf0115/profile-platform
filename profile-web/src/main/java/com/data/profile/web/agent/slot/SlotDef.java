package com.data.profile.web.agent.slot;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 功能：槽位元定义（schema 的 schema）。
 *
 * <p>描述单个槽位的元数据，驱动 {@code SlotResolver} 的解析/校验与自动澄清，并与
 * {@code resources/agent/slot-schema/*.slots.json} 的字段约束对齐。每个意图持有一组 SlotDef。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class SlotDef {

    /** 槽位名（与 JSON Schema properties 键一致，如 entity/condition_filter） */
    private String name;

    /** 值类型 */
    private SlotType type;

    /** 是否必填（注意：核心槽绝不放进 Schema 顶层 required，以保住 clarification_needed 逃逸口；
     *  这里的 required 仅用于解析期判定 MISSING，不等于 Schema 顶层 required） */
    private boolean required;

    /** 基数：SINGLE / MULTI / NESTED */
    private String cardinality;

    /** 解析策略 */
    private ResolveType resolve;

    /** 解析所依据的元数据目录（如 entity/label/operator/group），用于 enum 运行时注入与防御校验 */
    private List<String> catalog;

    /** 数组类槽位的元素上限（资源安全阀，服务端会再夹逼一次） */
    private Integer maxItems;

    /** 取值类型是否需依据所选 label 的数据类型动态校验（CONDITION_GROUP 叶子用） */
    private boolean valueTypeFromLabel;

    /** 缺失/歧义时的澄清问句模板 */
    private String clarifyPrompt;
}
