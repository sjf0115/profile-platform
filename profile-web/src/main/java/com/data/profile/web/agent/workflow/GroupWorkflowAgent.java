package com.data.profile.web.agent.workflow;

import com.data.profile.common.utils.JSONUtils;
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
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 功能：GROUP_CREATE 写域「工作流 Agent」——只负责理解结果 → 生成结构化 {@link ExecutionPlan}，绝不落库。
 *
 * <p>对齐计划 3.3「写域 = 代码状态机/图 orchestrator」：LLM 仅在 SlotExtract 节点抽槽，本类在其后把
 * {@code SlotResolver} 产出的确定性解析槽位（真实 ID/归一算子/校验后取值）组装为人类可读的执行计划，
 * 并在 {@link AgentUserContextSupport#runAs} 内做 dry-run 预估（{@code estimateGroupCount}，只读不落库）。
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

    /**
     * 由确定性解析槽位生成 GROUP_CREATE 执行计划（含 dry-run 预估）。
     *
     * @param planId        计划ID（审批往返定位）
     * @param resolvedSlots {@code SlotResolver} 产出的解析后槽位（含类型化 condition_filter）
     * @param ctx           用户上下文（预估在 runAs 内执行，复用权限与归属语义）
     * @return 执行计划（供 SSE plan_preview 下发 + task_state 落库）
     */
    @SuppressWarnings("unchecked")
    public ExecutionPlan buildPlan(String planId, Map<String, Object> resolvedSlots, UserContext ctx) {
        Map<String, Object> rs = resolvedSlots == null ? new LinkedHashMap<>() : resolvedSlots;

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
                    sb.append(" ").append(String.join("、", values));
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
