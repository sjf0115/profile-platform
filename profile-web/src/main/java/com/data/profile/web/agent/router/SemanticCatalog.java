package com.data.profile.web.agent.router;

import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.dto.AnalysisLabelDTO;
import com.data.profile.web.dto.DataSourceDTO;
import com.data.profile.web.dto.DatasetDTO;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.model.DataSource;
import com.data.profile.web.model.EntityIdentifier;
import com.data.profile.web.model.Group;
import com.data.profile.web.model.Label;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.DataSourceService;
import com.data.profile.web.service.EntityIdentifierService;
import com.data.profile.web.service.GroupAnalysisService;
import com.data.profile.web.service.GroupService;
import com.data.profile.web.service.LabelService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 功能：语义目录 —— 槽位「enum 运行时注入」候选源 + 「名称→真实ID」确定性解析源。
 *
 * <p>画像 AI 化准确率的两大支柱在此收敛：
 * <ol>
 *   <li><b>事前约束</b>：按权限 + 相关性召回实体/标签/人群/算子候选，灌入 slot schema 的 enum，
 *       让模型直接选合法值（取代「写自然名→事后 fuzzy 纠偏」）；</li>
 *   <li><b>确定性解析</b>：对 enum 外口语名做名称→ID 匹配、算子归一、按标签数据类型校验算子合法性。</li>
 * </ol>
 * 所有查询都在 {@link AgentUserContextSupport#runAs} 内执行，复用平台 Service 的权限与归属语义，
 * 与 {@code SemanticTools} 只读工具层同源，保证「注入候选」与「解析校验」口径一致。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class SemanticCatalog {

    /** 文本型标签数据类型 */
    public static final int DATA_TYPE_TEXT = 1;
    /** 数值型标签数据类型 */
    public static final int DATA_TYPE_NUMBER = 2;
    /** 时间型标签数据类型 */
    public static final int DATA_TYPE_DATE = 3;

    /** 全量标准算子（对齐 get_label_operators） */
    private static final List<String> ALL_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "eq", "ne", "gt", "gte", "lt", "lte", "contains", "not_contains",
            "is_null", "is_not_null", "in", "not_in"));

    /** 文本型可用算子 */
    private static final List<String> TEXT_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "eq", "ne", "contains", "not_contains", "is_null", "is_not_null"));

    /** 数值/时间型可用算子 */
    private static final List<String> NUM_DATE_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "eq", "ne", "gt", "gte", "lt", "lte", "in", "not_in"));

    /** 判空类算子（不带 values） */
    private static final List<String> NULLARY_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "is_null", "is_not_null"));

    /** 算子别名归一表（key 已小写去空格） */
    private static final Map<String, String> OPERATOR_ALIASES = buildOperatorAliases();

    @Resource
    private EntityIdentifierService entityIdentifierService;
    @Resource
    private LabelService labelService;
    @Resource
    private GroupService groupService;
    @Resource
    private DataSourceService dataSourceService;
    @Resource
    private GroupAnalysisService groupAnalysisService;

    // ==================== 候选召回（enum 注入） ====================

    /**
     * 可圈选实体标识候选（按权限）。
     */
    public List<EntityIdentifierDTO> listEntityIdentifiers(UserContext ctx) {
        return AgentUserContextSupport.runAs(ctx, () -> {
            List<EntityIdentifierDTO> list = entityIdentifierService.getList(new EntityIdentifier());
            return list == null ? new ArrayList<>() : list;
        });
    }

    /**
     * 某实体标识下的在线标签候选（按权限）。
     */
    public List<Label> listOnlineLabels(String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(entityIdentifierId)) {
            return new ArrayList<>();
        }
        return AgentUserContextSupport.runAs(ctx, () -> {
            List<Label> labels = labelService.getOnlineLabels(entityIdentifierId);
            return labels == null ? new ArrayList<>() : labels;
        });
    }

    /**
     * entity 未知时的跨实体标签召回：按关键词相关性取 Top-N（用于 slot schema 的 label enum 注入）。
     * 相关性优先级：完全相等 &gt; 前缀 &gt; 包含；无关键词时按实体顺序取前 N 个。
     */
    public List<Label> recallLabels(String keyword, int limit, UserContext ctx) {
        int max = limit > 0 ? limit : 20;
        List<EntityIdentifierDTO> entities = listEntityIdentifiers(ctx);
        List<Label> all = new ArrayList<>();
        for (EntityIdentifierDTO e : entities) {
            all.addAll(listOnlineLabels(e.getEntityIdentifierId(), ctx));
            if (all.size() >= 500) {
                break; // 资源安全阀：避免超大目录全量加载
            }
        }
        if (StringUtils.isBlank(keyword)) {
            return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
        }
        String kw = keyword.trim().toLowerCase(Locale.ROOT);
        List<Label> exact = new ArrayList<>();
        List<Label> prefix = new ArrayList<>();
        List<Label> contains = new ArrayList<>();
        for (Label l : all) {
            String name = StringUtils.defaultString(l.getLabelName()).toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            if (name.equals(kw)) {
                exact.add(l);
            } else if (name.startsWith(kw) || kw.contains(name)) {
                prefix.add(l);
            } else if (name.contains(kw)) {
                contains.add(l);
            }
        }
        List<Label> ranked = new ArrayList<>();
        ranked.addAll(exact);
        ranked.addAll(prefix);
        ranked.addAll(contains);
        return ranked.size() > max ? new ArrayList<>(ranked.subList(0, max)) : ranked;
    }

    /**
     * 已有人群候选（segments 二次圈选用），entityIdentifierId 为空则查全部。
     */
    public List<GroupDTO> listGroups(String entityIdentifierId, UserContext ctx) {
        return AgentUserContextSupport.runAs(ctx, () -> {
            Group query = new Group();
            if (StringUtils.isNotBlank(entityIdentifierId)) {
                query.setEntityIdentifierId(entityIdentifierId);
            }
            List<GroupDTO> list = groupService.getList(query);
            return list == null ? new ArrayList<>() : list;
        });
    }

    /**
     * 可用数据源候选（GROUP_EXPORT 投递目标）。
     */
    public List<DataSourceDTO> listDatasources(UserContext ctx) {
        return AgentUserContextSupport.runAs(ctx, () -> {
            List<DataSourceDTO> list = dataSourceService.getList(new DataSource());
            return list == null ? new ArrayList<>() : list;
        });
    }

    /**
     * 某实体标识下可用于标签绑定/人群规则的数据集候选（含字段清单）。
     */
    public List<DatasetDTO> listDatasets(String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(entityIdentifierId)) {
            return new ArrayList<>();
        }
        return AgentUserContextSupport.runAs(ctx, () -> {
            List<DatasetDTO> list = groupService.getAvailableTables(entityIdentifierId);
            return list == null ? new ArrayList<>() : list;
        });
    }

    /**
     * 跨实体数据集召回（LABEL_CREATE 抽取期 entity 未知时的 enum 注入源），带资源安全阀。
     */
    public List<DatasetDTO> recallDatasets(int limit, UserContext ctx) {
        int max = limit > 0 ? limit : 20;
        List<DatasetDTO> all = new ArrayList<>();
        for (EntityIdentifierDTO e : listEntityIdentifiers(ctx)) {
            all.addAll(listDatasets(e.getEntityIdentifierId(), ctx));
            if (all.size() >= 200) {
                break; // 资源安全阀：避免超大目录全量加载
            }
        }
        return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
    }

    /**
     * 某实体标识下可分析标签候选（GROUP_ANALYZE 的 labels enum 注入源）。
     */
    public List<AnalysisLabelDTO> listAnalyzableLabels(String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(entityIdentifierId)) {
            return new ArrayList<>();
        }
        return AgentUserContextSupport.runAs(ctx, () -> {
            List<AnalysisLabelDTO> list = groupAnalysisService.getAvailableLabels(entityIdentifierId);
            return list == null ? new ArrayList<>() : list;
        });
    }

    /**
     * 跨实体可分析标签召回：按关键词相关性取 Top-N（对齐 {@link #recallLabels} 的排序策略）。
     */
    public List<AnalysisLabelDTO> recallAnalyzableLabels(String keyword, int limit, UserContext ctx) {
        int max = limit > 0 ? limit : 20;
        List<AnalysisLabelDTO> all = new ArrayList<>();
        for (EntityIdentifierDTO e : listEntityIdentifiers(ctx)) {
            all.addAll(listAnalyzableLabels(e.getEntityIdentifierId(), ctx));
            if (all.size() >= 500) {
                break; // 资源安全阀
            }
        }
        if (StringUtils.isBlank(keyword)) {
            return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
        }
        String kw = keyword.trim().toLowerCase(Locale.ROOT);
        List<AnalysisLabelDTO> exact = new ArrayList<>();
        List<AnalysisLabelDTO> prefix = new ArrayList<>();
        List<AnalysisLabelDTO> contains = new ArrayList<>();
        for (AnalysisLabelDTO l : all) {
            String name = StringUtils.defaultString(l.getLabelName()).toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            if (name.equals(kw)) {
                exact.add(l);
            } else if (name.startsWith(kw) || kw.contains(name)) {
                prefix.add(l);
            } else if (name.contains(kw)) {
                contains.add(l);
            }
        }
        List<AnalysisLabelDTO> ranked = new ArrayList<>();
        ranked.addAll(exact);
        ranked.addAll(prefix);
        ranked.addAll(contains);
        return ranked.size() > max ? new ArrayList<>(ranked.subList(0, max)) : ranked;
    }

    /**
     * 按标签数据类型返回合法算子子集（结构层拦截非法组合）。
     */
    public List<String> operatorsForDataType(Integer dataType) {
        if (dataType == null) {
            return ALL_OPERATORS;
        }
        if (dataType == DATA_TYPE_TEXT) {
            return TEXT_OPERATORS;
        }
        return NUM_DATE_OPERATORS;
    }

    // ==================== 确定性解析（名称→ID / 算子归一 / 校验） ====================

    /**
     * 实体解析：先按 entity_identifier_id 精确匹配，再按标识名/实体名匹配。返回候选（0/1/多）。
     */
    public List<EntityIdentifierDTO> matchEntity(String nameOrId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<EntityIdentifierDTO> all = listEntityIdentifiers(ctx);
        for (EntityIdentifierDTO e : all) {
            if (key.equalsIgnoreCase(e.getEntityIdentifierId())) {
                return Collections.singletonList(e); // ID 精确命中，唯一
            }
        }
        List<EntityIdentifierDTO> hits = new ArrayList<>();
        String lower = key.toLowerCase(Locale.ROOT);
        for (EntityIdentifierDTO e : all) {
            String idName = StringUtils.defaultString(e.getEntityIdentifierName()).toLowerCase(Locale.ROOT);
            String entName = StringUtils.defaultString(e.getEntityName()).toLowerCase(Locale.ROOT);
            if (idName.equals(lower) || entName.equals(lower)) {
                hits.add(e);
            }
        }
        if (!hits.isEmpty()) {
            return hits;
        }
        for (EntityIdentifierDTO e : all) {
            String idName = StringUtils.defaultString(e.getEntityIdentifierName()).toLowerCase(Locale.ROOT);
            String entName = StringUtils.defaultString(e.getEntityName()).toLowerCase(Locale.ROOT);
            if ((!idName.isEmpty() && (idName.contains(lower) || lower.contains(idName)))
                    || (!entName.isEmpty() && (entName.contains(lower) || lower.contains(entName)))) {
                hits.add(e);
            }
        }
        return hits;
    }

    /**
     * 标签解析：在指定实体标识下按 label_id 精确或 label_name 匹配。entityIdentifierId 为空则跨实体。
     */
    public List<Label> matchLabel(String nameOrId, String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<Label> pool = StringUtils.isNotBlank(entityIdentifierId)
                ? listOnlineLabels(entityIdentifierId, ctx)
                : recallLabels(null, 500, ctx);
        for (Label l : pool) {
            if (key.equalsIgnoreCase(l.getLabelId())) {
                return Collections.singletonList(l); // ID 精确命中，唯一
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<Label> exact = new ArrayList<>();
        List<Label> fuzzy = new ArrayList<>();
        for (Label l : pool) {
            String name = StringUtils.defaultString(l.getLabelName()).toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            if (name.equals(lower)) {
                exact.add(l);
            } else if (name.contains(lower) || lower.contains(name)) {
                fuzzy.add(l);
            }
        }
        if (!exact.isEmpty()) {
            return exact;
        }
        return fuzzy;
    }

    /**
     * 人群解析：按 group_id 精确或 group_name 匹配。
     */
    public List<GroupDTO> matchGroup(String nameOrId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<GroupDTO> all = listGroups(null, ctx);
        for (GroupDTO g : all) {
            if (key.equalsIgnoreCase(g.getGroupId())) {
                return Collections.singletonList(g);
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<GroupDTO> hits = new ArrayList<>();
        for (GroupDTO g : all) {
            String name = StringUtils.defaultString(g.getGroupName()).toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && (name.equals(lower) || name.contains(lower) || lower.contains(name))) {
                hits.add(g);
            }
        }
        return hits;
    }

    /**
     * 数据源解析：按 datasource_id 精确或 datasource_name 匹配（GROUP_EXPORT 的 datasource 槽）。
     */
    public List<DataSourceDTO> matchDatasource(String nameOrId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<DataSourceDTO> all = listDatasources(ctx);
        for (DataSourceDTO d : all) {
            if (key.equalsIgnoreCase(d.getDatasourceId())) {
                return Collections.singletonList(d); // ID 精确命中，唯一
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<DataSourceDTO> hits = new ArrayList<>();
        for (DataSourceDTO d : all) {
            String name = StringUtils.defaultString(d.getDatasourceName()).toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && (name.equals(lower) || name.contains(lower) || lower.contains(name))) {
                hits.add(d);
            }
        }
        return hits;
    }

    /**
     * 数据集解析：按 dataset_id 精确或 dataset_name 匹配（LABEL_CREATE 的 dataset 槽）。
     * entityIdentifierId 为空则跨实体召回；命中结果携带 fields 字段清单，供 dataset_field_name 校验。
     */
    public List<DatasetDTO> matchDataset(String nameOrId, String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<DatasetDTO> pool = StringUtils.isNotBlank(entityIdentifierId)
                ? listDatasets(entityIdentifierId, ctx)
                : recallDatasets(200, ctx);
        for (DatasetDTO d : pool) {
            if (key.equalsIgnoreCase(d.getDatasetId())) {
                return Collections.singletonList(d); // ID 精确命中，唯一
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<DatasetDTO> hits = new ArrayList<>();
        for (DatasetDTO d : pool) {
            String name = StringUtils.defaultString(d.getDatasetName()).toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && (name.equals(lower) || name.contains(lower) || lower.contains(name))) {
                hits.add(d);
            }
        }
        return hits;
    }

    /**
     * 可分析标签解析：按 label_id 精确或 label_name 匹配（GROUP_ANALYZE 的 labels 槽）。
     * entityIdentifierId 为空则跨实体召回。
     */
    public List<AnalysisLabelDTO> matchAnalyzableLabel(String nameOrId, String entityIdentifierId, UserContext ctx) {
        if (StringUtils.isBlank(nameOrId)) {
            return new ArrayList<>();
        }
        String key = nameOrId.trim();
        List<AnalysisLabelDTO> pool = StringUtils.isNotBlank(entityIdentifierId)
                ? listAnalyzableLabels(entityIdentifierId, ctx)
                : recallAnalyzableLabels(null, 500, ctx);
        for (AnalysisLabelDTO l : pool) {
            if (key.equalsIgnoreCase(l.getLabelId())) {
                return Collections.singletonList(l); // ID 精确命中，唯一
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        List<AnalysisLabelDTO> exact = new ArrayList<>();
        List<AnalysisLabelDTO> fuzzy = new ArrayList<>();
        for (AnalysisLabelDTO l : pool) {
            String name = StringUtils.defaultString(l.getLabelName()).toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            if (name.equals(lower)) {
                exact.add(l);
            } else if (name.contains(lower) || lower.contains(name)) {
                fuzzy.add(l);
            }
        }
        if (!exact.isEmpty()) {
            return exact;
        }
        return fuzzy;
    }

    /**
     * 算子归一：别名/中英文/符号 → 标准 op；无法识别返回 {@code null}（调用方判 INVALID）。
     */
    public String normalizeOperator(String rawOp) {
        if (StringUtils.isBlank(rawOp)) {
            return null;
        }
        String key = rawOp.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (ALL_OPERATORS.contains(key)) {
            return key;
        }
        return OPERATOR_ALIASES.get(key);
    }

    /**
     * 校验算子是否适用于该标签数据类型。
     */
    public boolean isValidOperator(String op, Integer dataType) {
        if (StringUtils.isBlank(op)) {
            return false;
        }
        return operatorsForDataType(dataType).contains(op);
    }

    /**
     * 是否判空类算子（不带 values）。
     */
    public boolean isNullaryOperator(String op) {
        return NULLARY_OPERATORS.contains(op);
    }

    private static Map<String, String> buildOperatorAliases() {
        Map<String, String> m = new LinkedHashMap<>();
        putAliases(m, "eq", "=", "==", "等于", "is", "相等");
        putAliases(m, "ne", "!=", "<>", "不等于", "notequal", "不等");
        putAliases(m, "gt", ">", "大于", "greater", "超过");
        putAliases(m, "gte", ">=", "≥", "大于等于", "不小于", "至少", "不低于");
        putAliases(m, "lt", "<", "小于", "less", "低于");
        putAliases(m, "lte", "<=", "≤", "小于等于", "不大于", "至多", "不超过", "不高于");
        putAliases(m, "contains", "包含", "含", "like", "包括");
        putAliases(m, "not_contains", "不包含", "不含", "notlike", "不包括");
        putAliases(m, "is_null", "为空", "空", "null", "isnull", "没填", "未填写");
        putAliases(m, "is_not_null", "不为空", "非空", "notnull", "有值", "isnotnull");
        putAliases(m, "in", "在范围内", "属于", "inrange", "介于");
        putAliases(m, "not_in", "不在范围内", "不属于", "notin");
        return m;
    }

    private static void putAliases(Map<String, String> m, String canonical, String... aliases) {
        for (String a : aliases) {
            m.put(a.toLowerCase(Locale.ROOT).replaceAll("\\s+", ""), canonical);
        }
    }
}
