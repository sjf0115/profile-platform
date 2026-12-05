package com.data.profile.web.agent.workflow;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.agent.tool.GroupTools;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.model.GroupRule;
import com.data.profile.web.agent.router.SemanticCatalog;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.GroupService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 功能：写域「工作流 Agent」——只负责理解结果 → 生成结构化 {@link ExecutionPlan}，绝不落库。
 *
 * <p>对齐计划 3.3「写域 = 代码状态机/图 orchestrator」：LLM 仅在 SlotExtract 节点抽槽，本类在其后把
 * {@code SlotResolver} 产出的确定性解析槽位（真实 ID/归一算子/校验后取值）组装为人类可读的执行计划。
 * GROUP_CREATE 在 {@link AgentUserContextSupport#runAs} 内做 dry-run 预估（{@code estimateGroupCount}，
 * 只读不落库）；其余写意图无预估（estimatedCount=null）。
 * 计划落 {@code profile_agent_task_state}(status=pending)，用户一次审批后交 {@code DeterministicExecutor}
 * 确定性执行——LLM 全程退出写关键路径。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class GroupWorkflowAgent {

    /** 算子 → 中文可读标签（计划渲染用） */
    private static final Map<String, String> OP_LABELS = buildOpLabels();

    @Resource
    private GroupTools groupTools;
    @Resource
    private GroupService groupService;
    @Resource
    private SemanticCatalog semanticCatalog;

    @Resource
    private com.data.profile.web.service.LabelValueDictService labelValueDictService;

    /**
     * 由确定性解析槽位生成指定写意图的执行计划。
     *
     * @param planId        计划ID（审批往返定位）
     * @param intent        写意图（决定计划分支）
     * @param resolvedSlots {@code SlotResolver} 产出的解析后槽位（含类型化 condition_filter）
     * @param ctx           用户上下文（预估/名称解析在 runAs 内执行，复用权限与归属语义）
     * @return 执行计划（供 SSE plan_preview 下发 + task_state 落库）
     */
    public ExecutionPlan buildPlan(String planId, IntentType intent, Map<String, Object> resolvedSlots, UserContext ctx) {
        Map<String, Object> rs = resolvedSlots == null ? new LinkedHashMap<>() : resolvedSlots;
        IntentType type = intent == null ? IntentType.GROUP_CREATE : intent;
        switch (type) {
            case GROUP_EXECUTE: return buildGroupExecutePlan(planId, rs, ctx);
            case GROUP_ANALYZE: return buildGroupAnalyzePlan(planId, rs, ctx);
            case GROUP_EXPORT:  return buildGroupExportPlan(planId, rs, ctx);
            case LABEL_CREATE:  return buildLabelCreatePlan(planId, rs);
            case GROUP_CREATE:
            default:            return buildGroupCreatePlan(planId, rs, ctx);
        }
    }

    /**
     * GROUP_CREATE：含 dry-run 预估与自动命名回写（Phase 1 验证过的原逻辑）。
     */
    @SuppressWarnings("unchecked")
    private ExecutionPlan buildGroupCreatePlan(String planId, Map<String, Object> rs, UserContext ctx) {

        String entityId = str(rs.get("entity_identifier_id"));
        String entityName = resolveEntityName(entityId, ctx);

        List<ConditionNode> conditions = new ArrayList<>();
        Object tree = rs.get("condition_filter");
        if (tree instanceof List) {
            for (Object o : (List<Object>) tree) {
                if (o instanceof ConditionNode) {
                    conditions.add((ConditionNode) o);
                }
            }
        }

        boolean autoName = false;
        String groupName = str(rs.get("group_name"));
        if (StringUtils.isBlank(groupName)) {
            groupName = "AI人群_" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
            autoName = true;
        }
        // 回写最终人群名到解析槽位：保证「计划预览展示的名称」与「审批后执行落库的名称」完全一致
        rs.put("group_name", groupName);
        String groupDesc = str(rs.get("group_desc"));
        List<String> segmentNames = resolveSegmentNames(rs.get("segments"), ctx);

        // dry-run 预估（只读，不落库）：规则树无损映射为平台 GroupRule 后交由现有引擎估算
        Long estimated = null;
        List<String> warnings = new ArrayList<>();
        try {
            final List<ConditionNode> conds = conditions;
            GroupRule rule = groupTools.buildNestedRule(conds);
            estimated = AgentUserContextSupport.runAs(ctx, () -> groupService.estimateGroupCount(rule));
        } catch (Exception e) {
            log.warn("[plan] GROUP_CREATE 预估失败（不阻断计划生成）: planId={}, err={}", planId, e.getMessage());
            warnings.add("预估人数暂不可用：" + StringUtils.defaultString(e.getMessage()));
        }
        if (estimated != null && estimated == 0L) {
            warnings.add("预估人数为 0，请检查圈选条件是否过严。");
        }
        if (autoName) {
            warnings.add("未指定人群名称，已自动命名为「" + groupName + "」。");
        }
        if (!segmentNames.isEmpty()) {
            warnings.add("叠加已有人群（segments）当前版本仅展示，执行时暂不合并（后续版本支持）。");
        }

        List<ExecutionPlan.PlanField> fields = new ArrayList<>();
        fields.add(field("人群名称", groupName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("圈选实体", entityName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("圈选条件", renderTree(conditions), ExecutionPlan.PlanField.KIND_CONDITION));
        if (!segmentNames.isEmpty()) {
            fields.add(field("叠加已有人群", String.join("、", segmentNames), ExecutionPlan.PlanField.KIND_TARGET));
        }
        if (StringUtils.isNotBlank(groupDesc)) {
            fields.add(field("人群描述", groupDesc, ExecutionPlan.PlanField.KIND_TEXT));
        }
        if (estimated != null) {
            fields.add(field("预估人数", estimated + " 人", ExecutionPlan.PlanField.KIND_ESTIMATE));
        }

        String summary = estimated != null
                ? "已为你生成人群圈选计划：《" + groupName + "》，预估约 " + estimated + " 人。请核对圈选条件后点击「批准执行」，或「取消」放弃。"
                : "已为你生成人群圈选计划：《" + groupName + "》。请核对圈选条件后点击「批准执行」，或「取消」放弃。";

        return ExecutionPlan.builder()
                .planId(planId)
                .intent("GROUP_CREATE")
                .action("创建人群")
                .title("创建人群：" + groupName)
                .summary(summary)
                .estimatedCount(estimated)
                .fields(fields)
                .warnings(warnings)
                .reason(StringUtils.isNotBlank(groupDesc) ? groupDesc : null)
                .build();
    }

    /**
     * GROUP_EXECUTE：触发已有人群的计算（无 dry-run 预估）。
     */
    private ExecutionPlan buildGroupExecutePlan(String planId, Map<String, Object> rs, UserContext ctx) {
        String groupId = str(rs.get("group_id"));
        String groupName = str(rs.get("group_name"));
        if (StringUtils.isBlank(groupName)) {
            groupName = resolveGroupName(groupId, ctx);
        }
        List<ExecutionPlan.PlanField> fields = new ArrayList<>();
        fields.add(field("目标人群", groupName, ExecutionPlan.PlanField.KIND_TARGET));
        fields.add(field("触发方式", "手动触发（立即排队计算）", ExecutionPlan.PlanField.KIND_TEXT));
        List<String> warnings = new ArrayList<>();
        warnings.add("执行将触发人群计算任务，消耗计算资源；重复执行会生成新的任务实例。");
        return ExecutionPlan.builder()
                .planId(planId)
                .intent("GROUP_EXECUTE")
                .action("执行人群计算")
                .title("执行人群计算：" + groupName)
                .summary("已为你生成人群计算执行计划：《" + groupName + "》。请确认后点击「批准执行」，或「取消」放弃。")
                .fields(fields)
                .warnings(warnings)
                .build();
    }

    /**
     * GROUP_ANALYZE：保存人群分析配置（无 dry-run 预估；名称缺省自动生成并回写）。
     */
    private ExecutionPlan buildGroupAnalyzePlan(String planId, Map<String, Object> rs, UserContext ctx) {
        String groupId = str(rs.get("group_id"));
        String groupName = str(rs.get("group_name"));
        if (StringUtils.isBlank(groupName)) {
            groupName = resolveGroupName(groupId, ctx);
        }
        List<String> labelNames = stringList(rs.get("label_names"));
        String labelText = labelNames.isEmpty() ? "（未指定）" : String.join("、", labelNames);

        String analysisName = str(rs.get("analysis_name"));
        boolean autoName = false;
        if (StringUtils.isBlank(analysisName)) {
            analysisName = groupName + "_分析_" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
            autoName = true;
        }
        // 回写最终分析名：保证「计划预览展示的名称」与「审批后执行落库的名称」完全一致
        rs.put("analysis_name", analysisName);

        List<String> compareIds = stringList(rs.get("compare_group_ids"));
        String compareText = compareIds.isEmpty() ? null : resolveGroupNames(compareIds, ctx);

        List<ExecutionPlan.PlanField> fields = new ArrayList<>();
        fields.add(field("分析名称", analysisName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("目标人群", groupName, ExecutionPlan.PlanField.KIND_TARGET));
        fields.add(field("分析标签", labelText, ExecutionPlan.PlanField.KIND_TEXT));
        if (compareText != null) {
            fields.add(field("对比人群", compareText, ExecutionPlan.PlanField.KIND_TARGET));
        }
        String desc = str(rs.get("analysis_desc"));
        if (StringUtils.isNotBlank(desc)) {
            fields.add(field("分析描述", desc, ExecutionPlan.PlanField.KIND_TEXT));
        }
        List<String> warnings = new ArrayList<>();
        if (autoName) {
            warnings.add("未指定分析名称，已自动命名为「" + analysisName + "」。");
        }
        return ExecutionPlan.builder()
                .planId(planId)
                .intent("GROUP_ANALYZE")
                .action("保存人群分析")
                .title("保存人群分析：" + analysisName)
                .summary("已为你生成人群分析计划：《" + analysisName + "》，分析人群《" + groupName
                        + "》。请核对后点击「批准执行」，或「取消」放弃。")
                .fields(fields)
                .warnings(warnings)
                .reason(StringUtils.isNotBlank(desc) ? desc : null)
                .build();
    }

    /**
     * GROUP_EXPORT：创建人群投递任务（execute_now=true 时审批后立即触发投递；名称缺省自动生成并回写）。
     */
    private ExecutionPlan buildGroupExportPlan(String planId, Map<String, Object> rs, UserContext ctx) {
        String groupId = str(rs.get("group_id"));
        String groupName = str(rs.get("group_name"));
        if (StringUtils.isBlank(groupName)) {
            groupName = resolveGroupName(groupId, ctx);
        }
        String datasourceName = StringUtils.defaultIfBlank(str(rs.get("datasource_name")), str(rs.get("datasource_id")));
        String tableName = str(rs.get("table_name"));
        String targetColumn = str(rs.get("target_column"));
        boolean executeNow = Boolean.parseBoolean(str(rs.get("execute_now")));

        String exportName = str(rs.get("export_name"));
        boolean autoName = false;
        if (StringUtils.isBlank(exportName)) {
            exportName = groupName + "_投递_" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
            autoName = true;
        }
        // 回写最终投递任务名：保证预览与落库一致
        rs.put("export_name", exportName);

        List<ExecutionPlan.PlanField> fields = new ArrayList<>();
        fields.add(field("投递任务名称", exportName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("投递人群", groupName, ExecutionPlan.PlanField.KIND_TARGET));
        fields.add(field("目标数据源", datasourceName, ExecutionPlan.PlanField.KIND_TARGET));
        fields.add(field("目标表", tableName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("目标列", targetColumn, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("立即执行", executeNow ? "是（审批后立即触发投递）" : "否（仅创建任务）", ExecutionPlan.PlanField.KIND_TEXT));
        String desc = str(rs.get("export_desc"));
        if (StringUtils.isNotBlank(desc)) {
            fields.add(field("投递描述", desc, ExecutionPlan.PlanField.KIND_TEXT));
        }
        List<String> warnings = new ArrayList<>();
        warnings.add("投递为敏感写操作：将把人群数据写入目标数据源的表「"
                + tableName + (StringUtils.isBlank(targetColumn) ? "" : "." + targetColumn) + "」。");
        if (executeNow) {
            warnings.add("已选择立即执行：审批通过后将立刻触发投递任务。");
        }
        if (autoName) {
            warnings.add("未指定投递任务名称，已自动命名为「" + exportName + "」。");
        }
        return ExecutionPlan.builder()
                .planId(planId)
                .intent("GROUP_EXPORT")
                .action("创建人群投递")
                .title("创建人群投递：" + exportName)
                .summary("已为你生成人群投递计划：《" + exportName + "》，把《" + groupName + "》投递到 "
                        + datasourceName + " 的表「" + tableName + "」。请核对后点击「批准执行」，或「取消」放弃。")
                .fields(fields)
                .warnings(warnings)
                .reason(StringUtils.isNotBlank(desc) ? desc : null)
                .build();
    }

    /**
     * LABEL_CREATE：创建标签（数据集字段绑定；无 dry-run 预估）。
     */
    private ExecutionPlan buildLabelCreatePlan(String planId, Map<String, Object> rs) {
        String labelName = str(rs.get("label_name"));
        String datasetName = StringUtils.defaultIfBlank(str(rs.get("dataset_name")), str(rs.get("dataset_id")));
        String fieldName = str(rs.get("dataset_field_name"));
        String dataTypeText = dataTypeLabel(rs.get("label_data_type"));

        List<ExecutionPlan.PlanField> fields = new ArrayList<>();
        fields.add(field("标签名称", labelName, ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("所属实体", str(rs.get("entity_identifier_id")), ExecutionPlan.PlanField.KIND_TEXT));
        fields.add(field("绑定数据集", datasetName, ExecutionPlan.PlanField.KIND_TARGET));
        fields.add(field("绑定字段", fieldName, ExecutionPlan.PlanField.KIND_TEXT));
        if (StringUtils.isNotBlank(dataTypeText)) {
            fields.add(field("数据类型", dataTypeText, ExecutionPlan.PlanField.KIND_TEXT));
        }
        String desc = str(rs.get("label_desc"));
        if (StringUtils.isNotBlank(desc)) {
            fields.add(field("标签描述", desc, ExecutionPlan.PlanField.KIND_TEXT));
        }
        List<String> warnings = new ArrayList<>();
        warnings.add("标签数据类型已按绑定字段「" + fieldName + "」的真实类型自动确定。");
        return ExecutionPlan.builder()
                .planId(planId)
                .intent("LABEL_CREATE")
                .action("创建标签")
                .title("创建标签：" + labelName)
                .summary("已为你生成标签创建计划：《" + labelName + "》，绑定数据集「" + datasetName
                        + "」的字段「" + fieldName + "」。请核对后点击「批准执行」，或「取消」放弃。")
                .fields(fields)
                .warnings(warnings)
                .reason(StringUtils.isNotBlank(desc) ? desc : null)
                .build();
    }

    /**
     * 幂等键：sha256(intent + canonical(resolvedSlots) + userId)。相同意图/槽位/用户 → 相同键，
     * 用于重试/重复审批去重（见 {@code AgentPlanService}）。canonical 用 {@link TreeMap} 固定顶层键序。
     */
    public static String idempotencyKey(String intent, Map<String, Object> resolvedSlots, String userId) {
        Map<String, Object> canonical = resolvedSlots == null
                ? new TreeMap<>() : new TreeMap<>(resolvedSlots);
        String raw = StringUtils.defaultString(intent) + "|"
                + JSONUtils.toJsonString(canonical) + "|"
                + StringUtils.defaultString(userId);
        return sha256Hex(raw);
    }

    // ==================== 计划可读渲染 ====================

    /**
     * 渲染条件树为可读文本：顶层隐式 AND；分组按 logic 用「且/或」连接；叶子为「标签 算子 取值」。
     */
    private String renderTree(List<ConditionNode> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return "（无条件）";
        }
        List<String> parts = new ArrayList<>();
        for (ConditionNode n : conditions) {
            parts.add(renderNode(n));
        }
        return String.join(" 且 ", parts);
    }

    private String renderNode(ConditionNode node) {
        if (node == null) {
            return "";
        }
        if (node.isLeaf()) {
            StringBuilder sb = new StringBuilder();
            sb.append(StringUtils.defaultIfBlank(node.getLabelName(), node.getLabelId()));
            sb.append(" ").append(opLabel(node.getOp()));
            if (!semanticCatalog.isNullaryOperator(node.getOp())) {
                List<String> values = node.getValues();
                if (values != null && !values.isEmpty()) {
                    // 计划卡片展示用业务名（无字典时等于 code）
                    List<String> display = new ArrayList<>(values.size());
                    for (String v : values) {
                        display.add(labelValueDictService.displayName(node.getLabelId(), v));
                    }
                    sb.append(" ").append(String.join("、", display));
                }
            }
            return sb.toString();
        }
        if (node.isGroup()) {
            List<String> parts = new ArrayList<>();
            if (node.getChildren() != null) {
                for (ConditionNode c : node.getChildren()) {
                    parts.add(renderNode(c));
                }
            }
            String joiner = "OR".equalsIgnoreCase(node.getLogic()) ? " 或 " : " 且 ";
            return "（" + String.join(joiner, parts) + "）";
        }
        return "";
    }

    private static String opLabel(String op) {
        if (StringUtils.isBlank(op)) {
            return "";
        }
        return OP_LABELS.getOrDefault(op, op);
    }

    private String resolveEntityName(String entityId, UserContext ctx) {
        if (StringUtils.isBlank(entityId)) {
            return "";
        }
        try {
            for (EntityIdentifierDTO e : semanticCatalog.listEntityIdentifiers(ctx)) {
                if (entityId.equals(e.getEntityIdentifierId())) {
                    return StringUtils.defaultIfBlank(e.getEntityIdentifierName(), e.getEntityName());
                }
            }
        } catch (Exception e) {
            log.warn("[plan] 解析实体名失败，回退展示ID: entityId={}, err={}", entityId, e.getMessage());
        }
        return entityId;
    }

    @SuppressWarnings("unchecked")
    private List<String> resolveSegmentNames(Object segments, UserContext ctx) {
        List<String> names = new ArrayList<>();
        if (!(segments instanceof List)) {
            return names;
        }
        List<String> ids = new ArrayList<>();
        for (Object o : (List<Object>) segments) {
            if (o != null && StringUtils.isNotBlank(String.valueOf(o))) {
                ids.add(String.valueOf(o));
            }
        }
        if (ids.isEmpty()) {
            return names;
        }
        try {
            List<GroupDTO> all = semanticCatalog.listGroups(null, ctx);
            for (String id : ids) {
                String name = id;
                for (GroupDTO g : all) {
                    if (id.equals(g.getGroupId())) {
                        name = StringUtils.defaultIfBlank(g.getGroupName(), id);
                        break;
                    }
                }
                names.add(name);
            }
        } catch (Exception e) {
            log.warn("[plan] 解析叠加人群名失败，回退展示ID: err={}", e.getMessage());
            names.addAll(ids);
        }
        return names;
    }

    // ==================== 工具方法 ====================

    private static ExecutionPlan.PlanField field(String label, String value, String kind) {
        return ExecutionPlan.PlanField.builder().label(label).value(value).kind(kind).build();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 对象→字符串列表（解析槽位里的 List 值，容忍 null/非列表）。 */
    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object o) {
        List<String> list = new ArrayList<>();
        if (o instanceof List) {
            for (Object item : (List<Object>) o) {
                if (item != null && StringUtils.isNotBlank(String.valueOf(item))) {
                    list.add(String.valueOf(item));
                }
            }
        }
        return list;
    }

    /** 标签数据类型码→可读文本。 */
    private static String dataTypeLabel(Object dataType) {
        String v = str(dataType);
        switch (v) {
            case "1": return "文本型";
            case "2": return "数值型";
            case "3": return "时间型";
            default:  return v;
        }
    }

    /** 按人群ID解析名称（计划展示用；失败回退展示ID）。 */
    private String resolveGroupName(String groupId, UserContext ctx) {
        if (StringUtils.isBlank(groupId)) {
            return "";
        }
        return resolveGroupNames(Collections.singletonList(groupId), ctx);
    }

    /** 批量按人群ID解析名称（顿号连接；失败回退展示ID）。 */
    private String resolveGroupNames(List<String> groupIds, UserContext ctx) {
        if (groupIds == null || groupIds.isEmpty()) {
            return "";
        }
        try {
            List<GroupDTO> all = semanticCatalog.listGroups(null, ctx);
            List<String> names = new ArrayList<>();
            for (String id : groupIds) {
                String name = id;
                for (GroupDTO g : all) {
                    if (id.equals(g.getGroupId())) {
                        name = StringUtils.defaultIfBlank(g.getGroupName(), id);
                        break;
                    }
                }
                names.add(name);
            }
            return String.join("、", names);
        } catch (Exception e) {
            log.warn("[plan] 解析人群名失败，回退展示ID: err={}", e.getMessage());
            return String.join("、", groupIds);
        }
    }

    private static String sha256Hex(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                String hex = Integer.toHexString(b & 0xFF);
                if (hex.length() == 1) {
                    sb.append('0');
                }
                sb.append(hex);
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 必然可用；兜底返回原串哈希，保证不抛出中断主流程
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static Map<String, String> buildOpLabels() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("eq", "等于");
        m.put("ne", "不等于");
        m.put("gt", "大于");
        m.put("gte", "大于等于");
        m.put("lt", "小于");
        m.put("lte", "小于等于");
        m.put("contains", "包含");
        m.put("not_contains", "不包含");
        m.put("is_null", "为空");
        m.put("is_not_null", "不为空");
        m.put("in", "属于");
        m.put("not_in", "不属于");
        return m;
    }
}
