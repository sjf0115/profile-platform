package com.data.profile.web.agent.tool;

import com.data.profile.common.enums.GroupType;
import com.data.profile.common.enums.TriggerMode;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.converter.GroupConverter;
import com.data.profile.web.dto.GroupRequest;
import com.data.profile.web.model.Group;
import com.data.profile.web.model.GroupRule;
import com.data.profile.web.model.Rule;
import com.data.profile.web.model.RuleExpression;
import com.data.profile.web.model.RuleFilter;
import com.data.profile.web.model.RuleFilterExpression;
import com.data.profile.web.model.RuleFilterGroup;
import com.data.profile.web.model.RuleGroup;
import com.data.profile.web.model.TaskInstance;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.GroupService;
import com.data.profile.web.service.TaskExecutionService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 功能：业务能力工具 —— 创建/预估/执行人群（群组）。
 *
 * <p>关键设计：绝不让大模型直接吐出 5 层嵌套的 GroupRule JSON，而是只接收扁平的语义参数
 * （标签ID列表、操作符列表、取值列表、组合逻辑），由本类 Java 代码确定性地组装成与前端
 * group/create 完全一致的规则结构，保证规则格式正确。</p>
 *
 * <p>规则结构（与前端 GroupRuleConfig.convertToBackendRule 对齐）：
 * GroupRule(type=rule) -> RuleExpression(logic=AND) -> RuleGroup(logic=组合逻辑)
 * -> Rule(type=1 标签) -> RuleFilterExpression(AND) -> RuleFilterGroup(AND) -> RuleFilter(type=1)。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class GroupTools {

    @Resource
    private GroupService groupService;
    @Resource
    private TaskExecutionService taskExecutionService;

    @Tool(name = "estimate_group",
            description = "预估一个人群规则圈选的人数（只读，不落库）。用于创建人群前向用户确认规模。"
                    + "调用前必须先用 list_online_labels 获取真实 label_id、用 get_label_operators 选择 op。"
                    + "label_ids/operators/values 三个数组一一对应，表示多个筛选条件；values 每项为该条件的取值，"
                    + "多值用英文逗号分隔，is_null/is_not_null 时传空字符串。logic 为条件间组合逻辑 AND 或 OR。",
            readOnly = true, concurrencySafe = true)
    public String estimateGroup(
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID", required = true) String entityIdentifierId,
            @ToolParam(name = "label_ids", description = "标签ID数组，来自 list_online_labels", required = true) List<String> labelIds,
            @ToolParam(name = "operators", description = "操作符数组，来自 get_label_operators，如 eq/gte/in", required = true) List<String> operators,
            @ToolParam(name = "values", description = "取值数组，与标签一一对应，多值用英文逗号分隔", required = true) List<String> values,
            @ToolParam(name = "label_names", description = "标签名称数组（可选，仅用于展示）", required = false) List<String> labelNames,
            @ToolParam(name = "logic", description = "条件组合逻辑: AND 或 OR，默认 AND", required = false) String logic,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                GroupRule rule = buildRule(labelIds, operators, values, labelNames, logic);
                long count = groupService.estimateGroupCount(rule);
                return "预估人群规模: " + count + " 人";
            } catch (Exception e) {
                log.error("AI 助手预估人群失败: {}", e.getMessage(), e);
                return "预估人群失败: " + e.getMessage();
            }
        });
    }

    @Tool(name = "create_group",
            description = "创建一个规则型人群（群组）。调用前必须先用 list_entities 获取 entity_identifier_id、"
                    + "用 list_online_labels 获取真实 label_id、用 get_label_operators 选择 op。"
                    + "label_ids/operators/values 三个数组一一对应表示多个筛选条件；values 每项多值用英文逗号分隔，"
                    + "is_null/is_not_null 时传空字符串。logic 为条件间组合逻辑 AND 或 OR。"
                    + "建议先用 estimate_group 预估规模并征得用户确认后再创建。",
            readOnly = false, concurrencySafe = false)
    public String createGroup(
            @ToolParam(name = "group_name", description = "人群名称，需唯一", required = true) String groupName,
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID，来自 list_entities", required = true) String entityIdentifierId,
            @ToolParam(name = "label_ids", description = "标签ID数组，来自 list_online_labels", required = true) List<String> labelIds,
            @ToolParam(name = "operators", description = "操作符数组，来自 get_label_operators", required = true) List<String> operators,
            @ToolParam(name = "values", description = "取值数组，与标签一一对应，多值用英文逗号分隔", required = true) List<String> values,
            @ToolParam(name = "label_names", description = "标签名称数组（可选，仅用于展示）", required = false) List<String> labelNames,
            @ToolParam(name = "logic", description = "条件组合逻辑: AND 或 OR，默认 AND", required = false) String logic,
            @ToolParam(name = "group_desc", description = "人群描述（可选）", required = false) String groupDesc,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                GroupRule rule = buildRule(labelIds, operators, values, labelNames, logic);
                GroupRequest request = new GroupRequest();
                request.setGroupName(groupName);
                request.setGroupDesc(groupDesc);
                request.setGroupType(GroupType.RULE.getCode());
                request.setEntityIdentifierId(entityIdentifierId);
                request.setGroupRule(rule);
                request.setOwner(userContext.getUser().getUserId());

                Group group = GroupConverter.request2do(request);
                int result = groupService.create(group);
                if (result > 0) {
                    return "人群创建成功: groupId=" + group.getGroupId()
                            + ", groupName=" + groupName
                            + ", 预估人数=" + group.getGroupCount();
                }
                return "人群创建失败，请稍后重试或联系管理员";
            } catch (Exception e) {
                log.error("AI 助手创建人群失败: {}", e.getMessage(), e);
                return "人群创建失败: " + e.getMessage();
            }
        });
    }

    @Tool(name = "execute_group",
            description = "立即执行一个已存在人群的圈选任务（手动触发）。入参 group_id 来自 create_group 返回或 list_groups。",
            readOnly = false, concurrencySafe = false)
    public String executeGroup(
            @ToolParam(name = "group_id", description = "人群ID", required = true) String groupId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                TaskInstance instance = taskExecutionService.executeByRelatedId(groupId, TriggerMode.MANUAL);
                return "人群圈选任务已触发: groupId=" + groupId + ", instanceId=" + instance.getInstanceId();
            } catch (Exception e) {
                log.error("AI 助手执行人群圈选失败: {}", e.getMessage(), e);
                return "人群圈选执行失败: " + e.getMessage();
            }
        });
    }

    /**
     * 确定性组装规则型 GroupRule，结构与前端 group/create 完全一致。
     */
    private GroupRule buildRule(List<String> labelIds, List<String> operators, List<String> values,
                                List<String> labelNames, String logic) {
        if (labelIds == null || labelIds.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个标签筛选条件");
        }
        if (operators == null || operators.size() != labelIds.size()) {
            throw new IllegalArgumentException("operators 数量必须与 label_ids 一致");
        }
        String combineLogic = StringUtils.isNotBlank(logic) ? logic.trim().toUpperCase() : "AND";
        if (!"AND".equals(combineLogic) && !"OR".equals(combineLogic)) {
            combineLogic = "AND";
        }

        List<Rule> rules = new ArrayList<>();
        for (int i = 0; i < labelIds.size(); i++) {
            String labelId = labelIds.get(i);
            String op = operators.get(i);
            String rawValue = (values != null && i < values.size()) ? values.get(i) : "";
            String labelName = (labelNames != null && i < labelNames.size()) ? labelNames.get(i) : "";
            List<String> valueList = splitValues(rawValue);

            RuleFilter filter = RuleFilter.builder()
                    .type(1)
                    .id(labelId)
                    .name(labelName)
                    .op(op)
                    .supportOps(Collections.singletonList(op))
                    .values(valueList)
                    .build();

            RuleFilterGroup filterGroup = RuleFilterGroup.builder()
                    .logic("AND")
                    .filters(Collections.singletonList(filter))
                    .build();

            RuleFilterExpression filterExpression = RuleFilterExpression.builder()
                    .logic("AND")
                    .filterGroups(Collections.singletonList(filterGroup))
                    .build();

            Rule rule = Rule.builder()
                    .type("1")
                    .filterExpression(filterExpression)
                    .build();
            rules.add(rule);
        }

        RuleGroup ruleGroup = RuleGroup.builder()
                .logic(combineLogic)
                .rules(rules)
                .build();

        RuleExpression expression = RuleExpression.builder()
                .logic("AND")
                .ruleGroups(Collections.singletonList(ruleGroup))
                .build();

        return GroupRule.builder()
                .type("rule")
                .expression(expression)
                .build();
    }

    private List<String> splitValues(String rawValue) {
        if (StringUtils.isBlank(rawValue)) {
            return Collections.emptyList();
        }
        String[] parts = rawValue.split(",");
        List<String> result = new ArrayList<>();
        for (String p : parts) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result.isEmpty() ? Collections.emptyList() : result;
    }

    /**
     * 确定性组装「递归条件树」为规则型 GroupRule（结构与 {@link #buildRule} 完全一致，兼容前端 group/create）。
     *
     * <p>映射关系（对齐计划 3.4「AST → GroupRule」）：
     * <ul>
     *   <li>顶层数组（隐式 AND）→ {@code RuleExpression(logic=AND)}，每个顶层节点 → 一个 {@code RuleGroup}；</li>
     *   <li>{@code condition_leaf} → {@code RuleGroup(AND)} 内单个 {@code Rule → RuleFilterExpression(AND)
     *       → RuleFilterGroup(AND) → RuleFilter}；</li>
     *   <li>{@code condition_group(and/or)} → {@code RuleGroup(logic=AND/OR)}，其每个叶子子节点 → 一个 {@code Rule}。</li>
     * </ul>
     * 平台规则模型为<b>固定 5 层</b>（非无限递归），故仅支持「顶层 AND + 单层分组」两层无损映射；
     * 分组内再嵌分组（第 3 层）抛 {@link IllegalArgumentException}（roadmap：扩展模型/执行器后放开）。</p>
     *
     * @param conditions 已解析的条件树顶层节点列表（{@link SlotResolver} 产出，隐式 AND）
     * @return 规则型 GroupRule
     */
    public GroupRule buildNestedRule(List<ConditionNode> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个圈选条件");
        }
        List<RuleGroup> ruleGroups = new ArrayList<>();
        for (ConditionNode node : conditions) {
            ruleGroups.add(toRuleGroup(node));
        }
        RuleExpression expression = RuleExpression.builder()
                .logic("AND")
                .ruleGroups(ruleGroups)
                .build();
        return GroupRule.builder()
                .type("rule")
                .expression(expression)
                .build();
    }

    /**
     * 单个顶层条件节点 → RuleGroup。叶子 → AND 单规则组；分组 → 按 logic 组合其叶子子规则。
     */
    private RuleGroup toRuleGroup(ConditionNode node) {
        if (node == null) {
            throw new IllegalArgumentException("圈选条件节点不能为空");
        }
        if (node.isLeaf()) {
            return RuleGroup.builder()
                    .logic("AND")
                    .rules(Collections.singletonList(toRule(node)))
                    .build();
        }
        if (node.isGroup()) {
            List<ConditionNode> children = node.getChildren();
            if (children == null || children.isEmpty()) {
                throw new IllegalArgumentException("分组条件不能为空");
            }
            List<Rule> rules = new ArrayList<>();
            for (ConditionNode child : children) {
                if (child == null || !child.isLeaf()) {
                    throw new IllegalArgumentException("暂不支持超过两层的嵌套条件（分组内不能再嵌套分组）");
                }
                rules.add(toRule(child));
            }
            return RuleGroup.builder()
                    .logic(normalizeLogic(node.getLogic()))
                    .rules(rules)
                    .build();
        }
        throw new IllegalArgumentException("未知的条件节点类型: " + node.getNodeType());
    }

    /**
     * 叶子条件 → Rule（type=1 标签）→ RuleFilterExpression(AND) → RuleFilterGroup(AND) → RuleFilter。
     */
    private Rule toRule(ConditionNode leaf) {
        List<String> values = leaf.getValues() == null ? Collections.emptyList() : leaf.getValues();
        RuleFilter filter = RuleFilter.builder()
                .type(1)
                .id(leaf.getLabelId())
                .name(StringUtils.defaultString(leaf.getLabelName()))
                .op(leaf.getOp())
                .supportOps(Collections.singletonList(leaf.getOp()))
                .values(values)
                .build();
        RuleFilterGroup filterGroup = RuleFilterGroup.builder()
                .logic("AND")
                .filters(Collections.singletonList(filter))
                .build();
        RuleFilterExpression filterExpression = RuleFilterExpression.builder()
                .logic("AND")
                .filterGroups(Collections.singletonList(filterGroup))
                .build();
        return Rule.builder()
                .type("1")
                .filterExpression(filterExpression)
                .build();
    }

    private String normalizeLogic(String logic) {
        if (StringUtils.isBlank(logic)) {
            return "AND";
        }
        return "OR".equals(logic.trim().toUpperCase()) ? "OR" : "AND";
    }
}
