package com.data.profile.web.agent.router;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.intent.IntentResult;
import com.data.profile.web.agent.intent.IntentResult.Candidate;
import com.data.profile.web.agent.intent.IntentResult.Clarification;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.slot.SlotState;
import com.data.profile.web.dto.AnalysisLabelDTO;
import com.data.profile.web.dto.DataSourceDTO;
import com.data.profile.web.dto.DatasetDTO;
import com.data.profile.web.dto.DatasetFieldDTO;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.model.Label;
import com.data.profile.web.model.LabelConfig;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.LabelValueDictService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 功能：写意图槽位确定性解析器（SlotResolve 节点）。
 *
 * <p>把 {@link SlotExtractor} 抽取的「自然值」原始槽位（标签名、算子别名、口语取值）用纯 Java
 * 确定性解析为可落库的结构：名称→真实 ID、算子归一、按标签数据类型校验算子合法性与取值类型，
 * 并把递归条件树解析为 {@link ConditionNode}（交由 {@code GroupTools.buildNestedRule} 无损映射为
 * 平台规则模型）。这是「LLM 只管理解、确定性代码管解析校验」防幻觉的关键一环。</p>
 *
 * <p>支持意图：GROUP_CREATE / GROUP_EXECUTE / GROUP_ANALYZE / GROUP_EXPORT / LABEL_CREATE，
 * 统一入口 {@link #resolve}，各意图一个私有分支；公共子逻辑（澄清逃逸剥离、单人群解析、
 * 人群数组解析）已抽取复用。</p>
 *
 * <p>解析状态机：每槽落 {@code RESOLVED/AMBIGUOUS/MISSING/INVALID}；任一非 RESOLVED 即
 * {@code needClarify}，并聚合为「批量澄清」（一次性问全部缺/歧义槽，减少对话轮次），每条澄清带
 * 可点候选（实体/标签/算子/人群/数据源/数据集/字段）。enum 运行时注入已让模型直选合法值，
 * 此处主要承担 enum 外口语名回退 fuzzy resolve 与对 catalog 的防御性二次校验。</p>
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

    @Resource
    private LabelValueDictService labelValueDictService;

    /**
     * 统一解析入口：按意图分发到对应解析分支。
     *
     * @param intent   写意图
     * @param rawSlots {@link SlotExtractor} 产出的原始槽位（可为 null）
     * @param ctx      用户上下文（权限内解析候选）
     * @return 意图结果（含 resolvedSlots/slotStates/needClarify/clarifications；
     *         confidence 由调用方从路由结果回填）
     */
    public IntentResult resolve(IntentType intent, JsonNode rawSlots, UserContext ctx) {
        if (intent == null) {
            return resolveGroupCreate(rawSlots, ctx);
        }
        switch (intent) {
            case GROUP_CREATE:   return resolveGroupCreate(rawSlots, ctx);
            case GROUP_EXECUTE:  return resolveGroupExecute(rawSlots, ctx);
            case GROUP_ANALYZE:  return resolveGroupAnalyze(rawSlots, ctx);
            case GROUP_EXPORT:   return resolveGroupExport(rawSlots, ctx);
            case LABEL_CREATE:   return resolveLabelCreate(rawSlots, ctx);
            default:             return resolveGroupCreate(rawSlots, ctx);
        }
    }
    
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
    
        IntentResult escape = clarifyEscape(IntentType.GROUP_CREATE, rawSlots, builder);
        if (escape != null) {
            return escape;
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

    // ==================== 公共子逻辑（澄清逃逸 / 人群槽解析） ====================

    /** 各意图 rawSlots 缺失时的兜底澄清引导语 */
    private static final Map<IntentType, String> NULL_SLOT_MESSAGES = buildNullSlotMessages();

    /**
     * 公共澄清逃逸：rawSlots 缺失 → 意图专属引导语；模型主动 clarification_needed → 原话短路。
     * 命中返回澄清结果，未命中返回 {@code null}（并已把 rawSlots 写入 builder）。
     */
    private IntentResult clarifyEscape(IntentType intent, JsonNode rawSlots,
                                       IntentResult.IntentResultBuilder builder) {
        if (rawSlots == null || rawSlots.isNull()) {
            String guide = NULL_SLOT_MESSAGES.getOrDefault(intent, "我没能理解您的需求，请补充关键信息。");
            return builder
                    .needClarify(true)
                    .clarificationText(guide)
                    .clarifications(new ArrayList<>(Collections.singletonList(Clarification.builder()
                            .slotPath("raw_slots")
                            .question(guide)
                            .build())))
                    .slotStates(singleState("raw_slots", SlotState.MISSING))
                    .build();
        }
        builder.rawSlots(toRawMap(rawSlots));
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
        return null;
    }

    /**
     * 单人群槽解析（group 槽公共逻辑）：名称→ID 精确唯一命中返回 DTO；
     * 缺失/未命中/歧义记录批量澄清并返回 {@code null}。
     */
    private GroupDTO resolveGroupSlot(String path, String raw, ResolveCtx rc) {
        if (StringUtils.isBlank(raw)) {
            rc.missing(path, "请指定目标人群", groupCandidates(rc.ctx));
            return null;
        }
        List<GroupDTO> hits = semanticCatalog.matchGroup(raw.trim(), rc.ctx);
        if (hits.isEmpty()) {
            rc.invalid(path, "未找到人群「" + raw + "」，请从候选中选择", groupCandidates(rc.ctx));
            return null;
        }
        if (hits.size() > 1) {
            rc.ambiguous(path, "人群「" + raw + "」匹配到多个，请选择", candidatesFromGroups(hits));
            return null;
        }
        rc.resolved(path);
        return hits.get(0);
    }

    /**
     * 人群数组槽解析（GROUP_ANALYZE 的 compare_groups）：逐项匹配；数组为空视为「未提供」，
     * 单项未命中/歧义记澄清（不短路其余项）。
     */
    private List<String> resolveGroupArray(String path, JsonNode arr, ResolveCtx rc) {
        List<String> ids = new ArrayList<>();
        if (arr == null || !arr.isArray() || arr.size() == 0) {
            rc.missing(path, "请提供人群（可从候选中选择）", groupCandidates(rc.ctx));
            return ids;
        }
        for (int i = 0; i < arr.size(); i++) {
            JsonNode item = arr.get(i);
            String raw = item == null || item.isNull() ? null : item.asText();
            if (StringUtils.isBlank(raw)) {
                continue;
            }
            String itemPath = path + "[" + i + "]";
            List<GroupDTO> hits = semanticCatalog.matchGroup(raw.trim(), rc.ctx);
            if (hits.isEmpty()) {
                rc.invalid(itemPath, "未找到人群「" + raw + "」", groupCandidates(rc.ctx));
            } else if (hits.size() > 1) {
                rc.ambiguous(itemPath, "人群「" + raw + "」匹配到多个，请选择", candidatesFromGroups(hits));
            } else {
                ids.add(hits.get(0).getGroupId());
                rc.resolved(itemPath);
            }
        }
        return ids;
    }

    // ==================== 各意图解析分支 ====================

    /**
     * GROUP_EXECUTE：仅解析目标人群（group → group_id/group_name）。
     */
    private IntentResult resolveGroupExecute(JsonNode rawSlots, UserContext ctx) {
        IntentResult.IntentResultBuilder builder = IntentResult.builder().intent(IntentType.GROUP_EXECUTE);
        IntentResult escape = clarifyEscape(IntentType.GROUP_EXECUTE, rawSlots, builder);
        if (escape != null) {
            return escape;
        }
        ResolveCtx rc = new ResolveCtx(ctx);
        Map<String, Object> resolved = new LinkedHashMap<>();

        GroupDTO group = resolveGroupSlot("group", text(rawSlots, "group"), rc);
        if (group != null) {
            resolved.put("group_id", group.getGroupId());
            resolved.put("group_name", group.getGroupName());
        }

        return builder
                .needClarify(rc.needClarify() || group == null)
                .slotStates(rc.slotStates)
                .clarifications(rc.clarifications)
                .resolvedSlots(resolved)
                .build();
    }

    /**
     * GROUP_ANALYZE：目标人群 + 可分析标签数组（在人群所属实体命名空间内解析），
     * 对比人群/名称/描述可选。
     */
    private IntentResult resolveGroupAnalyze(JsonNode rawSlots, UserContext ctx) {
        IntentResult.IntentResultBuilder builder = IntentResult.builder().intent(IntentType.GROUP_ANALYZE);
        IntentResult escape = clarifyEscape(IntentType.GROUP_ANALYZE, rawSlots, builder);
        if (escape != null) {
            return escape;
        }
        ResolveCtx rc = new ResolveCtx(ctx);
        Map<String, Object> resolved = new LinkedHashMap<>();

        GroupDTO group = resolveGroupSlot("group", text(rawSlots, "group"), rc);
        String entityId = group == null ? null : group.getEntityIdentifierId();
        if (group != null) {
            resolved.put("group_id", group.getGroupId());
            resolved.put("group_name", group.getGroupName());
        }

        // 分析标签（数组，逐项在可分析标签池内解析；label_names 供计划渲染）
        List<String> labelIds = new ArrayList<>();
        List<String> labelNames = new ArrayList<>();
        JsonNode labels = rawSlots.get("labels");
        if (labels == null || !labels.isArray() || labels.size() == 0) {
            rc.missing("labels", "请至少选择一个要分析的标签", analyzableLabelCandidates(entityId, rc.ctx));
        } else {
            for (int i = 0; i < labels.size(); i++) {
                JsonNode item = labels.get(i);
                String raw = item == null || item.isNull() ? null : item.asText();
                if (StringUtils.isBlank(raw)) {
                    continue;
                }
                String path = "labels[" + i + "]";
                List<AnalysisLabelDTO> hits = semanticCatalog.matchAnalyzableLabel(raw.trim(), entityId, rc.ctx);
                if (hits.isEmpty()) {
                    rc.invalid(path, "标签「" + raw + "」不可分析或未找到，请从候选中选择",
                            analyzableLabelCandidates(entityId, rc.ctx));
                } else if (hits.size() > 1) {
                    rc.ambiguous(path, "标签「" + raw + "」匹配到多个，请选择", candidatesFromAnalysisLabels(hits));
                } else {
                    labelIds.add(hits.get(0).getLabelId());
                    labelNames.add(hits.get(0).getLabelName());
                    rc.resolved(path);
                }
            }
        }
        if (!labelIds.isEmpty()) {
            resolved.put("label_ids", labelIds);
            resolved.put("label_names", labelNames);
        }

        // 对比人群（可选：槽位未提供时不记澄清）
        JsonNode compare = rawSlots.get("compare_groups");
        if (compare != null && compare.isArray() && compare.size() > 0) {
            List<String> compareIds = new ArrayList<>();
            for (int i = 0; i < compare.size(); i++) {
                JsonNode item = compare.get(i);
                String raw = item == null || item.isNull() ? null : item.asText();
                if (StringUtils.isBlank(raw)) {
                    continue;
                }
                String path = "compare_groups[" + i + "]";
                List<GroupDTO> hits = semanticCatalog.matchGroup(raw.trim(), rc.ctx);
                if (hits.isEmpty()) {
                    rc.invalid(path, "未找到对比人群「" + raw + "」", groupCandidates(rc.ctx));
                } else if (hits.size() > 1) {
                    rc.ambiguous(path, "对比人群「" + raw + "」匹配到多个，请选择", candidatesFromGroups(hits));
                } else {
                    compareIds.add(hits.get(0).getGroupId());
                    rc.resolved(path);
                }
            }
            if (!compareIds.isEmpty()) {
                resolved.put("compare_group_ids", compareIds);
            }
        }

        String analysisName = text(rawSlots, "analysis_name");
        if (StringUtils.isNotBlank(analysisName)) {
            resolved.put("analysis_name", analysisName);
        }
        String analysisDesc = text(rawSlots, "analysis_desc");
        if (StringUtils.isNotBlank(analysisDesc)) {
            resolved.put("analysis_desc", analysisDesc);
        }

        boolean needClarify = rc.needClarify() || group == null || labelIds.isEmpty();
        return builder
                .needClarify(needClarify)
                .slotStates(rc.slotStates)
                .clarifications(rc.clarifications)
                .resolvedSlots(resolved)
                .build();
    }

    /**
     * GROUP_EXPORT：人群 + 数据源 + 表名/目标列（自由文本必填）+ 可选项。
     */
    private IntentResult resolveGroupExport(JsonNode rawSlots, UserContext ctx) {
        IntentResult.IntentResultBuilder builder = IntentResult.builder().intent(IntentType.GROUP_EXPORT);
        IntentResult escape = clarifyEscape(IntentType.GROUP_EXPORT, rawSlots, builder);
        if (escape != null) {
            return escape;
        }
        ResolveCtx rc = new ResolveCtx(ctx);
        Map<String, Object> resolved = new LinkedHashMap<>();

        GroupDTO group = resolveGroupSlot("group", text(rawSlots, "group"), rc);
        if (group != null) {
            resolved.put("group_id", group.getGroupId());
            resolved.put("group_name", group.getGroupName());
        }

        String dsRaw = text(rawSlots, "datasource");
        DataSourceDTO datasource = null;
        if (StringUtils.isBlank(dsRaw)) {
            rc.missing("datasource", "请指定投递目标数据源", datasourceCandidates(rc.ctx));
        } else {
            List<DataSourceDTO> hits = semanticCatalog.matchDatasource(dsRaw, rc.ctx);
            if (hits.isEmpty()) {
                rc.invalid("datasource", "未找到数据源「" + dsRaw + "」，请从候选中选择", datasourceCandidates(rc.ctx));
            } else if (hits.size() > 1) {
                rc.ambiguous("datasource", "数据源「" + dsRaw + "」匹配到多个，请选择", candidatesFromDatasources(hits));
            } else {
                datasource = hits.get(0);
                rc.resolved("datasource");
            }
        }
        if (datasource != null) {
            resolved.put("datasource_id", datasource.getDatasourceId());
            resolved.put("datasource_name", datasource.getDatasourceName());
        }

        String tableName = text(rawSlots, "table_name");
        if (StringUtils.isBlank(tableName)) {
            rc.missing("table_name", "请提供目标数据源中的表名", Collections.emptyList());
        } else {
            resolved.put("table_name", tableName);
            rc.resolved("table_name");
        }
        String targetColumn = text(rawSlots, "target_column");
        if (StringUtils.isBlank(targetColumn)) {
            rc.missing("target_column", "请提供写入实体ID的目标列名", Collections.emptyList());
        } else {
            resolved.put("target_column", targetColumn);
            rc.resolved("target_column");
        }

        String exportName = text(rawSlots, "export_name");
        if (StringUtils.isNotBlank(exportName)) {
            resolved.put("export_name", exportName);
        }
        String exportDesc = text(rawSlots, "export_desc");
        if (StringUtils.isNotBlank(exportDesc)) {
            resolved.put("export_desc", exportDesc);
        }
        JsonNode execNow = rawSlots.get("execute_now");
        boolean executeNow = execNow != null && !execNow.isNull() && execNow.asBoolean(false);
        resolved.put("execute_now", executeNow);
        rc.resolved("execute_now");

        boolean needClarify = rc.needClarify() || group == null || datasource == null
                || StringUtils.isBlank(tableName) || StringUtils.isBlank(targetColumn);
        return builder
                .needClarify(needClarify)
                .slotStates(rc.slotStates)
                .clarifications(rc.clarifications)
                .resolvedSlots(resolved)
                .build();
    }

    /**
     * LABEL_CREATE：标签名 + 实体 + 数据集 + 绑定字段（按数据集字段清单确定性校验）。
     * label_data_type 以字段真实类型启发式推断为准，模型值仅在无法推断时兜底（冲突由计划 warnings 提示）。
     * 重名校验：resolve 期按在线标签池 best-effort 拦截，权威校验由 LabelService.create 执行期兜底。
     */
    private IntentResult resolveLabelCreate(JsonNode rawSlots, UserContext ctx) {
        IntentResult.IntentResultBuilder builder = IntentResult.builder().intent(IntentType.LABEL_CREATE);
        IntentResult escape = clarifyEscape(IntentType.LABEL_CREATE, rawSlots, builder);
        if (escape != null) {
            return escape;
        }
        ResolveCtx rc = new ResolveCtx(ctx);
        Map<String, Object> resolved = new LinkedHashMap<>();

        // 1) 标签名（必填；在线标签池内 best-effort 重名拦截）
        String labelName = text(rawSlots, "label_name");
        if (StringUtils.isBlank(labelName)) {
            rc.missing("label_name", "请提供新标签的名称", Collections.emptyList());
        } else {
            resolved.put("label_name", labelName);
            rc.resolved("label_name");
            List<Label> dup = semanticCatalog.matchLabel(labelName, null, rc.ctx);
            for (Label l : dup) {
                if (labelName.equalsIgnoreCase(StringUtils.defaultString(l.getLabelName()))) {
                    rc.invalid("label_name", "标签名「" + labelName + "」已存在，请换一个名称",
                            Collections.emptyList());
                    break;
                }
            }
        }

        // 2) 实体（决定数据集解析命名空间）
        String entityId = resolveEntity(text(rawSlots, "entity"), rc);
        rc.entityIdentifierId = entityId;
        if (entityId != null) {
            resolved.put("entity_identifier_id", entityId);
        }

        // 3) 数据集（entity 已解析则限定该实体下）
        String datasetRaw = text(rawSlots, "dataset");
        DatasetDTO dataset = null;
        if (StringUtils.isBlank(datasetRaw)) {
            rc.missing("dataset", "请指定要绑定字段的数据集", datasetCandidates(entityId, rc.ctx));
        } else {
            List<DatasetDTO> hits = semanticCatalog.matchDataset(datasetRaw, entityId, rc.ctx);
            if (hits.isEmpty()) {
                rc.invalid("dataset", "未找到数据集「" + datasetRaw + "」，请从候选中选择",
                        datasetCandidates(entityId, rc.ctx));
            } else if (hits.size() > 1) {
                rc.ambiguous("dataset", "数据集「" + datasetRaw + "」匹配到多个，请选择", candidatesFromDatasets(hits));
            } else {
                dataset = hits.get(0);
                rc.resolved("dataset");
            }
        }
        if (dataset != null) {
            resolved.put("dataset_id", dataset.getDatasetId());
            resolved.put("dataset_name", dataset.getDatasetName());
        }

        // 4) 绑定字段（按所选数据集字段清单确定性校验，不匹配→澄清附字段+类型候选）
        String fieldRaw = text(rawSlots, "dataset_field_name");
        DatasetFieldDTO field = null;
        if (StringUtils.isBlank(fieldRaw)) {
            rc.missing("dataset_field_name", "请指定要绑定的数据集字段", datasetFieldCandidates(dataset));
        } else if (dataset == null) {
            rc.missing("dataset_field_name", "请先确定数据集，我再校验字段「" + fieldRaw + "」是否可用",
                    Collections.emptyList());
        } else {
            field = matchDatasetField(dataset, fieldRaw);
            if (field == null) {
                rc.invalid("dataset_field_name", "数据集「" + dataset.getDatasetName() + "」中不存在字段「"
                        + fieldRaw + "」，请从字段清单中选择", datasetFieldCandidates(dataset));
            } else {
                resolved.put("dataset_field_name", field.getFieldName());
                rc.resolved("dataset_field_name");
            }
        }

        // 5) 数据类型：字段真实类型启发式推断优先，模型值仅在无法推断时兜底
        Integer modelType = null;
        JsonNode dt = rawSlots.get("label_data_type");
        if (dt != null && !dt.isNull() && dt.canConvertToInt()) {
            int v = dt.asInt();
            if (v >= SemanticCatalog.DATA_TYPE_TEXT && v <= SemanticCatalog.DATA_TYPE_DATE) {
                modelType = v;
            }
        }
        Integer dataType = field == null ? null : inferDataType(field.getFieldType());
        if (dataType == null) {
            dataType = modelType;
        }
        if (dataType != null) {
            resolved.put("label_data_type", dataType);
            rc.resolved("label_data_type");
        }

        String labelDesc = text(rawSlots, "label_desc");
        if (StringUtils.isNotBlank(labelDesc)) {
            resolved.put("label_desc", labelDesc);
        }

        boolean needClarify = rc.needClarify() || StringUtils.isBlank(labelName)
                || entityId == null || dataset == null || field == null;
        return builder
                .needClarify(needClarify)
                .slotStates(rc.slotStates)
                .clarifications(rc.clarifications)
                .resolvedSlots(resolved)
                .build();
    }

    /** 大小写不敏感匹配数据集字段；未命中返回 null。 */
    private static DatasetFieldDTO matchDatasetField(DatasetDTO dataset, String fieldRaw) {
        List<DatasetFieldDTO> fields = dataset.getFields();
        if (fields == null || StringUtils.isBlank(fieldRaw)) {
            return null;
        }
        String key = fieldRaw.trim();
        for (DatasetFieldDTO f : fields) {
            if (key.equalsIgnoreCase(StringUtils.defaultString(f.getFieldName()).trim())) {
                return f;
            }
        }
        return null;
    }

    /** 按字段真实类型启发式推断标签数据类型：日期时间→3；数值→2；其余→1；空类型→null（模型值兜底）。 */
    private static Integer inferDataType(String fieldType) {
        if (StringUtils.isBlank(fieldType)) {
            return null;
        }
        String t = fieldType.toLowerCase(Locale.ROOT);
        if (t.contains("date") || t.contains("time")) {
            return SemanticCatalog.DATA_TYPE_DATE;
        }
        if (t.contains("int") || t.contains("decimal") || t.contains("double")
                || t.contains("float") || t.contains("numeric") || t.contains("number")) {
            return SemanticCatalog.DATA_TYPE_NUMBER;
        }
        return SemanticCatalog.DATA_TYPE_TEXT;
    }

    private static Map<IntentType, String> buildNullSlotMessages() {
        Map<IntentType, String> m = new LinkedHashMap<>();
        m.put(IntentType.GROUP_CREATE, "我没能理解您的人群圈选需求，请补充要圈选的实体与标签条件，"
                + "例如「实体=用户，且 最近30天消费金额 大于 1000」。");
        m.put(IntentType.GROUP_EXECUTE, "我没能理解您要执行的人群计算，请告诉我要执行的人群名称。");
        m.put(IntentType.GROUP_ANALYZE, "我没能理解您的人群分析需求，请补充目标人群与分析标签。");
        m.put(IntentType.GROUP_EXPORT, "我没能理解您的人群投递需求，请补充人群、数据源、表名与目标列。");
        m.put(IntentType.LABEL_CREATE, "我没能理解您的标签创建需求，请补充标签名、实体、数据集与绑定字段。");
        return Collections.unmodifiableMap(m);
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
                // 值字典标签：先把用户/LLM 给的中文名反查为存储 code（ClickHouse 按 code 过滤），
                // 反查不到（既非 code 也非已知 name）则澄清并给出候选，避免落库 code 不匹配返回 0 人。
                String valueForCoerce = v;
                if (label.getCodeSource() != null && label.getCodeSource() != LabelValueDictService.CODE_SOURCE_NONE) {
                    String code = labelValueDictService.codeForName(labelId, v);
                    if (code == null) {
                        rc.invalid(path + ".values", "取值「" + v + "」不在标签「" + labelName + "」的可选值中，请从候选中选择",
                                valueCandidates(labelId));
                        return null;
                    }
                    valueForCoerce = code;
                }
                String coerced = coerceValue(valueForCoerce, dataType, rc, path + ".values");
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

    /** 标签值字典候选（code -> name），用于值反查失败时的可点澄清。 */
    private List<Candidate> valueCandidates(String labelId) {
        List<Candidate> list = new ArrayList<>();
        for (LabelConfig.ValueItem item : labelValueDictService.optionsFor(labelId)) {
            list.add(Candidate.builder().id(item.getCode()).name(item.getName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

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

    private List<Candidate> datasourceCandidates(UserContext ctx) {
        List<Candidate> list = new ArrayList<>();
        for (DataSourceDTO d : semanticCatalog.listDatasources(ctx)) {
            list.add(Candidate.builder().id(d.getDatasourceId()).name(d.getDatasourceName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromDatasources(List<DataSourceDTO> hits) {
        List<Candidate> list = new ArrayList<>();
        for (DataSourceDTO d : hits) {
            list.add(Candidate.builder().id(d.getDatasourceId()).name(d.getDatasourceName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> datasetCandidates(String entityIdentifierId, UserContext ctx) {
        List<DatasetDTO> datasets = StringUtils.isNotBlank(entityIdentifierId)
                ? semanticCatalog.listDatasets(entityIdentifierId, ctx)
                : semanticCatalog.recallDatasets(CANDIDATE_LIMIT, ctx);
        List<Candidate> list = new ArrayList<>();
        for (DatasetDTO d : datasets) {
            list.add(Candidate.builder().id(d.getDatasetId()).name(d.getDatasetName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromDatasets(List<DatasetDTO> hits) {
        List<Candidate> list = new ArrayList<>();
        for (DatasetDTO d : hits) {
            list.add(Candidate.builder().id(d.getDatasetId()).name(d.getDatasetName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> analyzableLabelCandidates(String entityIdentifierId, UserContext ctx) {
        List<AnalysisLabelDTO> labels = StringUtils.isNotBlank(entityIdentifierId)
                ? semanticCatalog.listAnalyzableLabels(entityIdentifierId, ctx)
                : semanticCatalog.recallAnalyzableLabels(null, CANDIDATE_LIMIT, ctx);
        List<Candidate> list = new ArrayList<>();
        for (AnalysisLabelDTO l : labels) {
            list.add(Candidate.builder().id(l.getLabelId()).name(l.getLabelName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    private List<Candidate> candidatesFromAnalysisLabels(List<AnalysisLabelDTO> hits) {
        List<Candidate> list = new ArrayList<>();
        for (AnalysisLabelDTO l : hits) {
            list.add(Candidate.builder().id(l.getLabelId()).name(l.getLabelName()).build());
            if (list.size() >= CANDIDATE_LIMIT) {
                break;
            }
        }
        return list;
    }

    /** 数据集字段候选：名称展示「字段名（类型）」，供绑定字段澄清可点。 */
    private List<Candidate> datasetFieldCandidates(DatasetDTO dataset) {
        List<Candidate> list = new ArrayList<>();
        if (dataset == null || dataset.getFields() == null) {
            return list;
        }
        for (DatasetFieldDTO f : dataset.getFields()) {
            String name = StringUtils.defaultString(f.getFieldName());
            if (StringUtils.isBlank(name)) {
                continue;
            }
            String display = StringUtils.isBlank(f.getFieldType())
                    ? name : name + "（" + f.getFieldType() + "）";
            list.add(Candidate.builder().id(name).name(display).build());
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
