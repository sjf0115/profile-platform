package com.data.profile.web.agent.router;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.intent.IntentResult;
import com.data.profile.web.agent.intent.IntentResult.Candidate;
import com.data.profile.web.agent.intent.IntentResult.Clarification;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.slot.SlotState;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.model.Label;
import com.data.profile.web.security.UserContext;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能：GROUP_CREATE 槽位确定性解析器（SlotResolve 节点）。
 *
 * <p>把 {@link SlotExtractor} 抽取的「自然值」原始槽位（标签名、算子别名、口语取值）用纯 Java
 * 确定性解析为可落库的结构：名称→真实 ID、算子归一、按标签数据类型校验算子合法性与取值类型，
 * 并把递归条件树解析为 {@link ConditionNode}（交由 {@code GroupTools.buildNestedRule} 无损映射为
 * 平台规则模型）。这是「LLM 只管理解、确定性代码管解析校验」防幻觉的关键一环。</p>
 *
 * <p>解析状态机：每槽落 {@code RESOLVED/AMBIGUOUS/MISSING/INVALID}；任一非 RESOLVED 即
 * {@code needClarify}，并聚合为「批量澄清」（一次性问全部缺/歧义槽，减少对话轮次），每条澄清带
 * 可点候选（实体/标签/算子/人群）。enum 运行时注入已让模型直选合法值，此处主要承担 enum 外口语名
 * 回退 fuzzy resolve 与对 catalog 的防御性二次校验。</p>
 *
 * <p>本类绝不调用 LLM、绝不抛异常中断对话：任何不确定都转化为结构化澄清。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class SlotResolver {

    /** 单条澄清的候选项上限（资源安全阀 + 前端可点列表不宜过长） */
    private static final int CANDIDATE_LIMIT = 15;

    @Resource
    private SemanticCatalog semanticCatalog;

    /**
     * 解析 GROUP_CREATE 原始槽位。
     *
     * @param rawSlots {@link SlotExtractor} 产出的原始槽位（可为 null）
     * @param ctx      用户上下文（权限内解析候选）
     * @return 意图结果（intent=GROUP_CREATE，含 resolvedSlots/slotStates/needClarify/clarifications；
     *         confidence 由调用方从路由结果回填）
     */
    public IntentResult resolveGroupCreate(JsonNode rawSlots, UserContext ctx) {
        IntentResult.IntentResultBuilder builder = IntentResult.builder().intent(IntentType.GROUP_CREATE);

        if (rawSlots == null || rawSlots.isNull()) {
            return builder
                    .needClarify(true)
                    .clarificationText("我没能理解您的人群圈选需求，请补充要圈选的实体与标签条件。")
                    .clarifications(new ArrayList<>(Collections.singletonList(Clarification.builder()
                            .slotPath("condition_filter")
                            .question("请描述圈选条件，例如「实体=用户，且 最近30天消费金额 大于 1000」")
                            .build())))
                    .slotStates(singleState("condition_filter", SlotState.MISSING))
                    .build();
        }

        Map<String, Object> rawMap = toRawMap(rawSlots);
        builder.rawSlots(rawMap);

        // 澄清逃逸字段：模型主动请求澄清时，翻译为规则前必须剥离，直接短路
        String clarifyText = text(rawSlots, "clarification_needed");
        if (StringUtils.isNotBlank(clarifyText)) {
            Map<String, SlotState> states = new LinkedHashMap<>();
            states.put("clarification_needed", SlotState.MISSING);
            return builder
                    .needClarify(true)
                    .clarificationText(clarifyText)
                    .slotStates(states)
                    .clarifications(new ArrayList<>(Collections.singletonList(Clarification.builder()
                            .slotPath("clarification_needed")
                            .question(clarifyText)
                            .build())))
                    .build();
        }

        ResolveCtx rc = new ResolveCtx(ctx);

        // 1) 实体（决定标签解析的命名空间）
        String entityIdentifierId = resolveEntity(text(rawSlots, "entity"), rc);
        rc.entityIdentifierId = entityIdentifierId;

        Map<String, Object> resolved = new LinkedHashMap<>();
        if (entityIdentifierId != null) {
            resolved.put("entity_identifier_id", entityIdentifierId);
        }

        // 2) 人群名/描述（可选自由文本，原样保留）
        String groupName = text(rawSlots, "group_name");
        if (StringUtils.isNotBlank(groupName)) {
            resolved.put("group_name", groupName);
            rc.resolved("group_name");
        }
        String groupDesc = text(rawSlots, "group_desc");
        if (StringUtils.isNotBlank(groupDesc)) {
            resolved.put("group_desc", groupDesc);
            rc.resolved("group_desc");
        }

        // 3) 条件过滤树（递归解析）
        JsonNode cf = rawSlots.get("condition_filter");
        if (cf == null || !cf.isArray() || cf.size() == 0) {
            rc.missing("condition_filter", "请至少提供一个圈选条件（标签 + 操作符 + 取值）", Collections.emptyList());
        } else {
            for (int i = 0; i < cf.size(); i++) {
                resolveNode(cf.get(i), rc, "condition_filter[" + i + "]");
            }
        }
        if (!rc.tree.isEmpty()) {
            resolved.put("condition_filter", rc.tree);
        }

        // 4) segments（可选，已有人群二次圈选）
        JsonNode seg = rawSlots.get("segments");
        if (seg != null && seg.isArray() && seg.size() > 0) {
            List<String> segIds = resolveSegments(seg, rc);
            if (!segIds.isEmpty()) {
                resolved.put("segments", segIds);
            }
        }

        boolean needClarify = rc.needClarify() || entityIdentifierId == null || rc.tree.isEmpty();
        return builder
                .needClarify(needClarify)
                .slotStates(rc.slotStates)
                .clarifications(rc.clarifications)
                .resolvedSlots(resolved)
                .build();
    }

    // ==================== 逐槽解析 ====================

    private String resolveEntity(String entityRaw, ResolveCtx rc) {
        if (StringUtils.isBlank(entityRaw)) {
            rc.missing("entity", "请选择要圈选的实体", entityCandidates(rc.ctx));
            return null;
        }
        List<EntityIdentifierDTO> hits = semanticCatalog.matchEntity(entityRaw, rc.ctx);
        if (hits.isEmpty()) {
            rc.invalid("entity", "未找到实体「" + entityRaw + "」，请从候选中选择", entityCandidates(rc.ctx));
            return null;
        }
        if (hits.size() > 1) {
            rc.ambiguous("entity", "实体「" + entityRaw + "」匹配到多个，请选择", candidatesFromEntities(hits));
            return null;
        }
        rc.resolved("entity");
        return hits.get(0).getEntityIdentifierId();
    }

    /**
     * 递归解析单个条件节点（leaf 或 group），解析成功的节点追加到 {@code rc.tree}。
     */
    private void resolveNode(JsonNode node, ResolveCtx rc, String path) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.has("and") || node.has("or")) {
            resolveGroup(node, rc, path);
        } else {
            ConditionNode leaf = resolveLeaf(node, rc, path);
            if (leaf != null) {
                rc.tree.add(leaf);
            }
        }
    }

    /**
     * 解析分组节点（and/or）。受平台固定 5 层规则模型限制，仅支持「顶层 AND + 单层分组」两层，
     * 分组内再嵌分组判 INVALID（roadmap：扩展模型/执行器后再放开任意深度）。
     */
    private void resolveGroup(JsonNode node, ResolveCtx rc, String path) {
        boolean hasAnd = node.has("and");
        boolean hasOr = node.has("or");
        if (hasAnd && hasOr) {
            rc.invalid(path, "同一分组不能同时包含 and 与 or，请拆成两个独立条件", Collections.emptyList());
            return;
        }
        String logic = hasOr ? "OR" : "AND";
        JsonNode arr = hasOr ? node.get("or") : node.get("and");
        if (arr == null || !arr.isArray() || arr.size() == 0) {
            rc.invalid(path, "分组条件不能为空，请至少提供一个子条件", Collections.emptyList());
            return;
        }
        List<ConditionNode> children = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            JsonNode child = arr.get(i);
            String cpath = path + "." + logic.toLowerCase() + "[" + i + "]";
            if (child != null && (child.has("and") || child.has("or"))) {
                rc.invalid(cpath, "暂不支持超过两层的嵌套条件（分组内不能再嵌套分组），请简化为最多两层",
                        Collections.emptyList());
                continue;
            }
            ConditionNode leaf = resolveLeaf(child, rc, cpath);
            if (leaf != null) {
                children.add(leaf);
            }
        }
        if (!children.isEmpty()) {
            rc.tree.add(ConditionNode.group(logic, children));
        }
    }

    /**
     * 解析叶子条件：标签名→ID、算子归一+类型校验、取值类型强转。全部通过返回 {@link ConditionNode}，
     * 否则记录澄清并返回 {@code null}。
     */
    private ConditionNode resolveLeaf(JsonNode leaf, ResolveCtx rc, String path) {
        if (leaf == null || leaf.isNull()) {
            rc.missing(path, "请提供完整的圈选条件（标签 + 操作符 + 取值）", Collections.emptyList());
            return null;
        }
        // 标签
        String labelRaw = text(leaf, "label");
        if (StringUtils.isBlank(labelRaw)) {
            rc.missing(path + ".label", "请指定该条件使用的标签", labelCandidates(rc.entityIdentifierId, rc.ctx));
            return null;
        }
        List<Label> labelHits = semanticCatalog.matchLabel(labelRaw, rc.entityIdentifierId, rc.ctx);
        if (labelHits.isEmpty()) {
            rc.invalid(path + ".label", "未找到标签「" + labelRaw + "」，请从候选中选择",
                    labelCandidates(rc.entityIdentifierId, rc.ctx));
            return null;
        }
        if (labelHits.size() > 1) {
            rc.ambiguous(path + ".label", "标签「" + labelRaw + "」匹配到多个，请选择", candidatesFromLabels(labelHits));
            return null;
        }
        Label label = labelHits.get(0);
        String labelId = label.getLabelId();
        String labelName = label.getLabelName();
        Integer dataType = label.getLabelDataType();

        // 算子
        String opRaw = text(leaf, "operator");
        String op = semanticCatalog.normalizeOperator(opRaw);
        if (op == null) {
            rc.invalid(path + ".operator", "不支持的操作符「" + StringUtils.defaultString(opRaw) + "」，请选择",
                    opCandidates(dataType));
            return null;
        }
        if (!semanticCatalog.isValidOperator(op, dataType)) {
            rc.invalid(path + ".operator",
                    "标签「" + labelName + "」不支持操作符「" + op + "」，可用："
                            + semanticCatalog.operatorsForDataType(dataType),
                    opCandidates(dataType));
            return null;
        }

        // 取值（判空类算子不带 values）
        List<String> values = new ArrayList<>();
        if (!semanticCatalog.isNullaryOperator(op)) {
            List<String> rawValues = toStringList(leaf.get("values"));
            if (rawValues.isEmpty()) {
                rc.missing(path + ".values", "请提供标签「" + labelName + "」的取值", Collections.emptyList());
                return null;
            }
            for (String v : rawValues) {
                String coerced = coerceValue(v, dataType, rc, path + ".values");
                if (coerced == null) {
                    return null;
                }
                values.add(coerced);
            }
        }

        rc.resolved(path);
        return ConditionNode.leaf(labelId, labelName, op, values);
    }

    private List<String> resolveSegments(JsonNode seg, ResolveCtx rc) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < seg.size(); i++) {
            JsonNode item = seg.get(i);
            String raw = item == null || item.isNull() ? null : item.asText();
            if (StringUtils.isBlank(raw)) {
                continue;
            }
            String path = "segments[" + i + "]";
            List<GroupDTO> hits = semanticCatalog.matchGroup(raw.trim(), rc.ctx);
            if (hits.isEmpty()) {
                rc.invalid(path, "未找到人群「" + raw + "」", groupCandidates(rc.ctx));
            } else if (hits.size() > 1) {
                rc.ambiguous(path, "人群「" + raw + "」匹配到多个，请选择", candidatesFromGroups(hits));
            } else {
                ids.add(hits.get(0).getGroupId());
                rc.resolved(path);
            }
        }
        return ids;
    }

    /**
     * 按标签数据类型强转/校验取值。合法返回规范值，非法记录澄清并返回 {@code null}。
     */
    private String coerceValue(String raw, Integer dataType, ResolveCtx rc, String path) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            rc.invalid(path, "取值不能为空", Collections.emptyList());
            return null;
        }
        if (dataType != null && dataType == SemanticCatalog.DATA_TYPE_NUMBER) {
            String normalized = v.startsWith("+") ? v.substring(1) : v;
            if (!normalized.matches("-?\\d+(\\.\\d+)?")) {
                rc.invalid(path, "数值型标签的取值必须是规范数字（如 1000、3.5），当前「" + raw + "」不合法",
                        Collections.emptyList());
                return null;
            }
            return normalized;
        }
        if (dataType != null && dataType == SemanticCatalog.DATA_TYPE_DATE) {
            if (!v.matches("\\d{4}([-/]\\d{1,2}([-/]\\d{1,2})?)?.*")) {
                rc.invalid(path, "时间型标签的取值需为日期格式（如 2024-01-01），当前「" + raw + "」不合法",
                        Collections.emptyList());
                return null;
            }
            return v;
        }
        return v;
    }

    // ==================== 候选构造（澄清可点项） ====================

    private List<Candidate> entityCandidates(UserContext ctx) {
        List<Candidate> list = new ArrayList<>();
        for (EntityIdentifierDTO e : semanticCatalog.listEntityIdentifiers(ctx)) {
            String name = StringUtils.defaultIfBlank(e.getEntityIdentifierName(), e.getEntityName());
            list.add(Candidate.builder().id(e.getEntityIdentifierId()).name(name).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromEntities(List<EntityIdentifierDTO> hits) {
        List<Candidate> list = new ArrayList<>();
        for (EntityIdentifierDTO e : hits) {
            String name = StringUtils.defaultIfBlank(e.getEntityIdentifierName(), e.getEntityName());
            list.add(Candidate.builder().id(e.getEntityIdentifierId()).name(name).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> labelCandidates(String entityIdentifierId, UserContext ctx) {
        List<Label> labels = StringUtils.isNotBlank(entityIdentifierId)
                ? semanticCatalog.listOnlineLabels(entityIdentifierId, ctx)
                : semanticCatalog.recallLabels(null, CANDIDATE_LIMIT, ctx);
        List<Candidate> list = new ArrayList<>();
        for (Label l : labels) {
            list.add(Candidate.builder().id(l.getLabelId()).name(l.getLabelName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromLabels(List<Label> hits) {
        List<Candidate> list = new ArrayList<>();
        for (Label l : hits) {
            list.add(Candidate.builder().id(l.getLabelId()).name(l.getLabelName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> opCandidates(Integer dataType) {
        List<Candidate> list = new ArrayList<>();
        for (String op : semanticCatalog.operatorsForDataType(dataType)) {
            list.add(Candidate.builder().id(op).name(op).build());
        }
        return list;
    }

    private List<Candidate> groupCandidates(UserContext ctx) {
        List<Candidate> list = new ArrayList<>();
        for (GroupDTO g : semanticCatalog.listGroups(null, ctx)) {
            list.add(Candidate.builder().id(g.getGroupId()).name(g.getGroupName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromGroups(List<GroupDTO> hits) {
        List<Candidate> list = new ArrayList<>();
        for (GroupDTO g : hits) {
            list.add(Candidate.builder().id(g.getGroupId()).name(g.getGroupName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    // ==================== 工具方法 ====================

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return StringUtils.isBlank(s) ? null : s.trim();
    }

    private static List<String> toStringList(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node == null || node.isNull()) {
            return list;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && !item.isNull()) {
                    String s = item.asText();
                    if (StringUtils.isNotBlank(s)) {
                        list.add(s.trim());
                    }
                }
            }
        } else {
            String s = node.asText();
            if (StringUtils.isNotBlank(s)) {
                list.add(s.trim());
            }
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toRawMap(JsonNode rawSlots) {
        try {
            Map<String, Object> map = JSONUtils.parseObject(rawSlots.toString(), Map.class);
            return map == null ? new LinkedHashMap<>() : map;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, SlotState> singleState(String path, SlotState state) {
        Map<String, SlotState> m = new LinkedHashMap<>();
        m.put(path, state);
        return m;
    }

    /**
     * 解析上下文：承载用户上下文、已解析实体、条件树、逐槽状态与批量澄清。
     */
    private static class ResolveCtx {
        final UserContext ctx;
        String entityIdentifierId;
        final List<ConditionNode> tree = new ArrayList<>();
        final List<Clarification> clarifications = new ArrayList<>();
        final Map<String, SlotState> slotStates = new LinkedHashMap<>();

        ResolveCtx(UserContext ctx) {
            this.ctx = ctx;
        }

        void resolved(String path) {
            slotStates.put(path, SlotState.RESOLVED);
        }

        void missing(String path, String question, List<Candidate> candidates) {
            add(path, SlotState.MISSING, question, candidates);
        }

        void ambiguous(String path, String question, List<Candidate> candidates) {
            add(path, SlotState.AMBIGUOUS, question, candidates);
        }

        void invalid(String path, String question, List<Candidate> candidates) {
            add(path, SlotState.INVALID, question, candidates);
        }

        private void add(String path, SlotState state, String question, List<Candidate> candidates) {
            slotStates.put(path, state);
            clarifications.add(Clarification.builder()
                    .slotPath(path)
                    .question(question)
                    .candidates(candidates == null ? new ArrayList<>() : candidates)
                    .build());
        }

        boolean needClarify() {
            return !clarifications.isEmpty();
        }
    }
}
