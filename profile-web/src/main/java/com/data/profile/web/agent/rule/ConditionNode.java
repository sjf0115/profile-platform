package com.data.profile.web.agent.rule;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 功能：人群圈选条件的递归过滤树节点（已解析态）。
 *
 * <p>对应 GROUP_CREATE slot schema 的 {@code condition_node}（{@code condition_leaf} 或
 * {@code condition_group} 二选一）。{@link com.data.profile.web.agent.router.SlotResolver}
 * 把 LLM 抽取的原始条件（标签名/算子别名/口语取值）确定性解析为本结构（真实 labelId、
 * 归一算子、类型校验后的取值），再由 {@code GroupTools.buildNestedRule} 无损映射为平台
 * 现有规则模型。</p>
 *
 * <p>叶子节点承载单标签条件；分组节点用 {@code logic(AND/OR)} 组合其 {@code children}。
 * 初期受平台固定层级限制，仅保证「顶层 AND + 单层分组」两层无损映射（见 buildNestedRule）。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ConditionNode {

    /** 节点类型：叶子（单标签条件） */
    public static final String LEAF = "leaf";
    /** 节点类型：逻辑分组（and/or） */
    public static final String GROUP = "group";

    /** 节点类型：{@link #LEAF} 或 {@link #GROUP} */
    private String nodeType;

    /** 分组逻辑：AND / OR（仅 group 节点有效） */
    private String logic;

    /** 子节点列表（仅 group 节点有效） */
    @Builder.Default
    private List<ConditionNode> children = new ArrayList<>();

    /** 标签ID（仅 leaf 节点，已解析为真实 label_id） */
    private String labelId;

    /** 标签名（仅 leaf 节点，展示用） */
    private String labelName;

    /** 归一后的标准算子（仅 leaf 节点，来自 get_label_operators 合法集合） */
    private String op;

    /** 类型校验后的取值（仅 leaf 节点，统一字符串） */
    @Builder.Default
    private List<String> values = new ArrayList<>();

    public boolean isGroup() {
        return GROUP.equals(nodeType);
    }

    public boolean isLeaf() {
        return LEAF.equals(nodeType);
    }

    /**
     * 构造叶子节点。
     */
    public static ConditionNode leaf(String labelId, String labelName, String op, List<String> values) {
        return ConditionNode.builder()
                .nodeType(LEAF)
                .labelId(labelId)
                .labelName(labelName)
                .op(op)
                .values(values == null ? new ArrayList<>() : values)
                .build();
    }

    /**
     * 构造分组节点。
     */
    public static ConditionNode group(String logic, List<ConditionNode> children) {
        return ConditionNode.builder()
                .nodeType(GROUP)
                .logic(logic)
                .children(children == null ? new ArrayList<>() : children)
                .build();
    }
}
