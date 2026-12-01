package com.data.profile.web.agent.router;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.intent.SlotSchema;
import com.data.profile.web.agent.support.AgentMonitorLog;
import com.data.profile.web.dto.AnalysisLabelDTO;
import com.data.profile.web.dto.DataSourceDTO;
import com.data.profile.web.dto.DatasetDTO;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.model.Label;
import com.data.profile.web.security.UserContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * 功能：写意图槽位抽取器（LLM structured output + enum 运行时注入）。
 *
 * <p>流程 SlotExtract 节点的落地：先按「权限 + 关键词相关性」把实体/标签/人群/算子/数据源/数据集候选
 * 灌入对应意图 slot schema 的 enum 占位（事前约束，让模型只能选合法值），再用低温结构化输出让模型产出
 * 符合 schema 的原始槽位 JSON。抽取结果是「自然值」（标签名、算子别名、口语取值），
 * 交由 {@link SlotResolver} 做确定性的名称→ID/算子归一/类型校验。</p>
 *
 * <p>支持意图：GROUP_CREATE / GROUP_EXECUTE / GROUP_ANALYZE / GROUP_EXPORT / LABEL_CREATE，
 * schema 按 {@code {intent小写}.slots.json} 加载，injectEnums/buildPrompt 按意图分支。</p>
 *
 * <p>任何异常都返回 {@code null}，调用方据此降级（回退现有 ReAct 或触发澄清），绝不中断对话。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class SlotExtractor {

    /** 实体 enum 注入上限 */
    private static final int ENTITY_ENUM_LIMIT = 20;
    /** 标签 enum 注入上限（按关键词相关性召回 Top-N） */
    private static final int LABEL_ENUM_LIMIT = 30;
    /** 人群 enum 注入上限（GROUP_CREATE segments / 其他意图 group 槽） */
    private static final int GROUP_ENUM_LIMIT = 20;
    /** 数据源 enum 注入上限（GROUP_EXPORT） */
    private static final int DATASOURCE_ENUM_LIMIT = 20;
    /** 数据集 enum 注入上限（LABEL_CREATE） */
    private static final int DATASET_ENUM_LIMIT = 20;

    /** 全量算子（抽取期未知标签数据类型，注入全集，由 SlotResolver 按类型二次校验） */
    private static final List<String> ALL_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "eq", "ne", "gt", "gte", "lt", "lte", "contains", "not_contains",
            "is_null", "is_not_null", "in", "not_in"));

    @Resource
    private DashScopeChatModel dashScopeChatModel;
    @Resource
    private SemanticCatalog semanticCatalog;

    /**
     * 抽取指定写意图的原始槽位。
     *
     * @param sessionId   会话ID（监控日志关联用）
     * @param intent      写意图（决定 schema 文件、enum 注入分支与提示词角色句）
     * @param userMessage 用户消息
     * @param ctx         用户上下文（权限召回候选用）
     * @return 原始槽位 JsonNode；抽取失败/无 schema 时返回 {@code null}
     */
    public JsonNode extract(String sessionId, IntentType intent, String userMessage, UserContext ctx) {
        long start = System.currentTimeMillis();
        if (intent == null || StringUtils.isBlank(userMessage)) {
            return null;
        }
        SlotSchema schema = SlotSchema.load(intent);
        if (schema == null || schema.getSchemaNode() == null) {
            log.warn("{} slot schema 缺失，跳过槽位抽取", intent);
            return null;
        }
        try {
            ObjectNode schemaWithEnums = injectEnums(intent, schema.getSchemaNode(), userMessage, ctx);
            String prompt = buildPrompt(intent, schemaWithEnums, userMessage);
            String raw = callModel(prompt);
            JsonNode slots = parseJsonObject(sessionId, raw);
            AgentMonitorLog.emit(AgentMonitorLog.STAGE_SLOT_EXTRACT, sessionId,
                    "intent", intent.name(),
                    "status", slots == null ? "parse_failed" : "ok",
                    "rawLen", raw == null ? 0 : raw.length(),
                    "latencyMs", System.currentTimeMillis() - start);
            return slots;
        } catch (Exception e) {
            log.warn("{} 槽位抽取失败，降级: err={}", intent, e.getMessage());
            AgentMonitorLog.emit(AgentMonitorLog.STAGE_SLOT_EXTRACT, sessionId,
                    "intent", intent.name(),
                    "status", "error", "err", e.getMessage(),
                    "latencyMs", System.currentTimeMillis() - start);
            return null;
        }
    }

    /**
     * 按意图把运行时候选灌入 schema 的 enum 占位。
     */
    private ObjectNode injectEnums(IntentType intent, JsonNode schemaNode, String userMessage, UserContext ctx) {
        ObjectNode root = (ObjectNode) schemaNode.deepCopy();
        switch (intent) {
            case GROUP_CREATE:
                injectGroupCreateEnums(root, userMessage, ctx);
                break;
            case GROUP_EXECUTE:
                setEnum(root, "/properties/group", groupNames(ctx));
                break;
            case GROUP_ANALYZE:
                injectGroupAnalyzeEnums(root, userMessage, ctx);
                break;
            case GROUP_EXPORT:
                setEnum(root, "/properties/group", groupNames(ctx));
                setEnum(root, "/properties/datasource", datasourceNames(ctx));
                break;
            case LABEL_CREATE:
                setEnum(root, "/properties/entity", entityNames(ctx));
                setEnum(root, "/properties/dataset", datasetNames(ctx));
                break;
            default:
                break;
        }
        return root;
    }

    /** GROUP_CREATE：entity / segments / condition_leaf.label / operator 四处注入。 */
    private void injectGroupCreateEnums(ObjectNode root, String userMessage, UserContext ctx) {
        List<String> entityNames = entityNames(ctx);
        setEnum(root, "/properties/entity", entityNames);

        List<String> groupNames = groupNames(ctx);
        setEnum(root, "/properties/segments/items", groupNames);

        List<String> labelNames = new ArrayList<>();
        for (Label l : semanticCatalog.recallLabels(userMessage, LABEL_ENUM_LIMIT, ctx)) {
            if (StringUtils.isNotBlank(l.getLabelName()) && !labelNames.contains(l.getLabelName())) {
                labelNames.add(l.getLabelName());
            }
        }
        setEnum(root, "/definitions/condition_leaf/properties/label", labelNames);
        setEnum(root, "/definitions/condition_leaf/properties/operator", ALL_OPERATORS);

        if (log.isDebugEnabled()) {
            log.debug("GROUP_CREATE enum 注入: entities={}, labels={}, segments={}",
                    entityNames.size(), labelNames.size(), groupNames.size());
        }
    }

    /** GROUP_ANALYZE：group / compare_groups 共用人群候选，labels 跨实体召回可分析标签。 */
    private void injectGroupAnalyzeEnums(ObjectNode root, String userMessage, UserContext ctx) {
        List<String> groupNames = groupNames(ctx);
        setEnum(root, "/properties/group", groupNames);
        setEnum(root, "/properties/compare_groups/items", groupNames);

        List<String> labelNames = new ArrayList<>();
        for (AnalysisLabelDTO l : semanticCatalog.recallAnalyzableLabels(userMessage, LABEL_ENUM_LIMIT, ctx)) {
            if (StringUtils.isNotBlank(l.getLabelName()) && !labelNames.contains(l.getLabelName())) {
                labelNames.add(l.getLabelName());
            }
        }
        setEnum(root, "/properties/labels/items", labelNames);

        if (log.isDebugEnabled()) {
            log.debug("GROUP_ANALYZE enum 注入: groups={}, labels={}", groupNames.size(), labelNames.size());
        }
    }

    private List<String> entityNames(UserContext ctx) {
        List<String> names = new ArrayList<>();
        for (EntityIdentifierDTO e : semanticCatalog.listEntityIdentifiers(ctx)) {
            String name = StringUtils.defaultIfBlank(e.getEntityIdentifierName(), e.getEntityName());
            if (StringUtils.isNotBlank(name) && !names.contains(name)) {
                names.add(name);
            }
            if (names.size() >= ENTITY_ENUM_LIMIT) {
                break;
            }
        }
        return names;
    }

    private List<String> groupNames(UserContext ctx) {
        List<String> names = new ArrayList<>();
        for (GroupDTO g : semanticCatalog.listGroups(null, ctx)) {
            if (StringUtils.isNotBlank(g.getGroupName()) && !names.contains(g.getGroupName())) {
                names.add(g.getGroupName());
            }
            if (names.size() >= GROUP_ENUM_LIMIT) {
                break;
            }
        }
        return names;
    }

    private List<String> datasourceNames(UserContext ctx) {
        List<String> names = new ArrayList<>();
        for (DataSourceDTO d : semanticCatalog.listDatasources(ctx)) {
            if (StringUtils.isNotBlank(d.getDatasourceName()) && !names.contains(d.getDatasourceName())) {
                names.add(d.getDatasourceName());
            }
            if (names.size() >= DATASOURCE_ENUM_LIMIT) {
                break;
            }
        }
        return names;
    }

    /** LABEL_CREATE 抽取期 entity 未知，跨实体召回数据集候选（带资源安全阀）。 */
    private List<String> datasetNames(UserContext ctx) {
        List<String> names = new ArrayList<>();
        for (DatasetDTO d : semanticCatalog.recallDatasets(DATASET_ENUM_LIMIT, ctx)) {
            if (StringUtils.isNotBlank(d.getDatasetName()) && !names.contains(d.getDatasetName())) {
                names.add(d.getDatasetName());
            }
        }
        return names;
    }

    /**
     * 在 schema 指定节点上写入 enum 数组（覆盖占位）。节点不存在则忽略。
     */
    private void setEnum(ObjectNode root, String pointer, List<String> values) {
        JsonNode target = root.at(pointer);
        if (!(target instanceof ObjectNode)) {
            return;
        }
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (String v : values) {
            arr.add(v);
        }
        ((ObjectNode) target).set("enum", arr);
    }

    /**
     * 按意图生成提示词：角色句 + 硬性约束 + 注入后的 schema + 用户消息。
     * GROUP_CREATE 保持 Phase 1 验证过的专属话术；其余写意图共用通用约束 + 各自角色/专属规则。
     */
    private String buildPrompt(IntentType intent, ObjectNode schemaWithEnums, String userMessage) {
        if (intent == IntentType.GROUP_CREATE) {
            return "你是严格的人群圈选槽位抽取器。请依据下面的 JSON Schema，从用户消息中抽取圈选条件，"
                    + "只输出一个符合 Schema 的 JSON 对象，不要任何解释、不要代码块。\n"
                    + "【硬性约束】\n"
                    + "1. entity/label/operator/segments 只能从各自 enum 中选合法值；enum 为空或没有合适值时，"
                    + "不要臆造，改用 clarification_needed 说明还需要用户澄清什么。\n"
                    + "2. 每个叶子条件必须给 label 与 operator；除 is_null/is_not_null 外必须给 values。\n"
                    + "3. values 统一字符串；数值用规范十进制（如 \"1000\"，禁止 \"1千\"、\"+42\"）。\n"
                    + "4. 信息不足以确定合法条件时，只输出 {\"clarification_needed\":\"...\"}。\n\n"
                    + "【JSON Schema】\n" + schemaWithEnums.toString() + "\n\n"
                    + "【用户消息】\n" + StringUtils.abbreviate(userMessage, 1500);
        }
        return "你是严格的" + rolePhrase(intent) + "槽位抽取器。请依据下面的 JSON Schema，从用户消息中抽取槽位，"
                + "只输出一个符合 Schema 的 JSON 对象，不要任何解释、不要代码块。\n"
                + "【硬性约束】\n"
                + "1. 带 enum 的槽位只能从 enum 中选合法值；enum 为空或没有合适值时，不要臆造，"
                + "改用 clarification_needed 说明还需要用户澄清什么。\n"
                + "2. 自由文本槽位（表名/列名/字段名/名称等）只能取用户明确表述，用户没给就用 "
                + "clarification_needed 询问，绝不猜测。\n"
                + "3. 可选槽位用户未提及时直接省略，不要编造。\n"
                + intentSpecificRules(intent)
                + "4. 信息不足时，只输出 {\"clarification_needed\":\"...\"}。\n\n"
                + "【JSON Schema】\n" + schemaWithEnums.toString() + "\n\n"
                + "【用户消息】\n" + StringUtils.abbreviate(userMessage, 1500);
    }

    private String rolePhrase(IntentType intent) {
        switch (intent) {
            case GROUP_EXECUTE: return "人群计算执行";
            case GROUP_ANALYZE: return "人群分析配置";
            case GROUP_EXPORT: return "人群投递任务";
            case LABEL_CREATE:  return "标签创建";
            default:            return "写操作";
        }
    }

    private String intentSpecificRules(IntentType intent) {
        switch (intent) {
            case GROUP_ANALYZE:
                return "【专属规则】labels 至少选一个可分析标签；compare_groups 仅在用户明确提到对比人群时给出。\n";
            case GROUP_EXPORT:
                return "【专属规则】execute_now 仅在用户明确表达「立即投递/马上执行」时为 true，否则省略。\n";
            case LABEL_CREATE:
                return "【专属规则】dataset_field_name 须是用户明确给出的数据集字段名；"
                        + "label_data_type 按字段语义尽力给出（1-文本/2-数值/3-时间），服务端会按字段真实类型校正。\n";
            default:
                return "";
        }
    }

    /**
     * 低温结构化输出调用（复用主模型）。异常向上抛出由调用方兜底。
     */
    private String callModel(String prompt) {
        List<Msg> msgs = Collections.singletonList(
                UserMessage.builder().name("user").textContent(prompt).build());
        StringBuilder sb = new StringBuilder();
        dashScopeChatModel.stream(msgs, Collections.<ToolSchema>emptyList(),
                        GenerateOptions.builder().temperature(0.0).maxTokens(1000).build())
                .toIterable()
                .forEach(resp -> {
                    if (resp.getContent() != null) {
                        resp.getContent().forEach(b -> {
                            if (b instanceof TextBlock) {
                                sb.append(((TextBlock) b).getText());
                            }
                        });
                    }
                });
        return sb.toString();
    }

    /**
     * 解析模型输出中的第一个 JSON 对象（剥离 ```json 包裹与前后噪声），
     * 并对括号不匹配的畸形输出（截断/多余闭括号）做自动修复。
     */
    private JsonNode parseJsonObject(String sessionId, String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        int l = raw.indexOf('{');
        int r = raw.lastIndexOf('}');
        String json = (l >= 0 && r > l) ? raw.substring(l, r + 1) : raw.trim();
        String repaired = repairBrackets(json);
        if (!repaired.equals(json)) {
            log.info("[slot] 模型输出 JSON 括号不匹配，已自动修复: sessionId={}, before={}, after={}",
                    sessionId, StringUtils.abbreviate(json, 300), StringUtils.abbreviate(repaired, 300));
        }
        JsonNode node = JSONUtils.parseNode(repaired);
        if (node == null) {
            log.warn("[slot] 修复后仍无法解析，降级澄清/回退: sessionId={}, raw={}",
                    sessionId, StringUtils.abbreviate(raw, 800));
        }
        return node;
    }

    /**
     * 括号修复：逐字符扫描（识别字符串字面量与转义），缺失的闭括号自动补齐、
     * 根层孤立的闭括号丢弃——救回模型截断/多吐闭括号等常见畸形输出。
     *
     * <p>典型场景：模型输出 {@code {...,[{...},{...]]}}（叶节点缺 {@code }}）或
     * {@code {...,[{...},{...}]}（外层缺 {@code }}），修复后均可正常解析，
     * 避免一次括号畸形就丢掉整轮槽位（降级 ReAct 烧更多 token）。</p>
     */
    static String repairBrackets(String json) {
        StringBuilder out = new StringBuilder(json.length() + 8);
        Deque<Character> stack = new ArrayDeque<>();
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
            } else if (c == '{' || c == '[') {
                stack.push(c);
                out.append(c);
            } else if (c == '}' || c == ']') {
                // 栈顶不匹配 = 中间缺闭括号：先补齐栈顶闭括号，再重新匹配当前字符
                while (!stack.isEmpty() && !matches(stack.peek(), c)) {
                    out.append(closerFor(stack.pop()));
                }
                if (stack.isEmpty()) {
                    continue;   // 根层孤立闭括号：丢弃
                }
                stack.pop();
                out.append(c);
            } else {
                out.append(c);
            }
        }
        if (inString) {
            out.append('"');
        }
        while (!stack.isEmpty()) {
            out.append(closerFor(stack.pop()));
        }
        return out.toString();
    }

    private static boolean matches(char open, char closer) {
        return (open == '{' && closer == '}') || (open == '[' && closer == ']');
    }

    private static char closerFor(char open) {
        return open == '{' ? '}' : ']';
    }
}
