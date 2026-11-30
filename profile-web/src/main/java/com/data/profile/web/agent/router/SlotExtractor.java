package com.data.profile.web.agent.router;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.intent.SlotSchema;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 功能：GROUP_CREATE 槽位抽取器（LLM structured output + enum 运行时注入）。
 *
 * <p>流程 SlotExtract 节点的落地：先按「权限 + 关键词相关性」把实体/标签/人群/算子候选灌入
 * slot schema 的 enum 占位（事前约束，让模型只能选合法值），再用低温结构化输出让模型产出
 * 符合 schema 的原始槽位 JSON。抽取结果是「自然值」（标签名、算子别名、口语取值），
 * 交由 {@link SlotResolver} 做确定性的名称→ID/算子归一/类型校验。</p>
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
    /** 人群 segment enum 注入上限 */
    private static final int GROUP_ENUM_LIMIT = 20;

    /** 全量算子（抽取期未知标签数据类型，注入全集，由 SlotResolver 按类型二次校验） */
    private static final List<String> ALL_OPERATORS = Collections.unmodifiableList(Arrays.asList(
            "eq", "ne", "gt", "gte", "lt", "lte", "contains", "not_contains",
            "is_null", "is_not_null", "in", "not_in"));

    @Resource
    private DashScopeChatModel dashScopeChatModel;
    @Resource
    private SemanticCatalog semanticCatalog;

    /**
     * 抽取 GROUP_CREATE 原始槽位。
     *
     * @param userMessage 用户消息
     * @param ctx         用户上下文（权限召回候选用）
     * @return 原始槽位 JsonNode；抽取失败/无 schema 时返回 {@code null}
     */
    public JsonNode extractGroupCreate(String userMessage, UserContext ctx) {
        if (StringUtils.isBlank(userMessage)) {
            return null;
        }
        SlotSchema schema = SlotSchema.load(IntentType.GROUP_CREATE);
        if (schema == null || schema.getSchemaNode() == null) {
            log.warn("GROUP_CREATE slot schema 缺失，跳过槽位抽取");
            return null;
        }
        try {
            ObjectNode schemaWithEnums = injectEnums(schema.getSchemaNode(), userMessage, ctx);
            String prompt = buildPrompt(schemaWithEnums, userMessage);
            String raw = callModel(prompt);
            JsonNode slots = parseJsonObject(raw);
            if (slots == null) {
                log.warn("GROUP_CREATE 槽位抽取解析为空: raw={}", StringUtils.abbreviate(raw, 200));
            }
            return slots;
        } catch (Exception e) {
            log.warn("GROUP_CREATE 槽位抽取失败，降级: err={}", e.getMessage());
            return null;
        }
    }

    /**
     * 把运行时候选灌入 schema 的 enum 占位（entity / segments / condition_leaf.label / operator）。
     */
    private ObjectNode injectEnums(JsonNode schemaNode, String userMessage, UserContext ctx) {
        ObjectNode root = (ObjectNode) schemaNode.deepCopy();

        List<String> entityNames = new ArrayList<>();
        for (EntityIdentifierDTO e : semanticCatalog.listEntityIdentifiers(ctx)) {
            String name = StringUtils.defaultIfBlank(e.getEntityIdentifierName(), e.getEntityName());
            if (StringUtils.isNotBlank(name) && !entityNames.contains(name)) {
                entityNames.add(name);
            }
            if (entityNames.size() >= ENTITY_ENUM_LIMIT) {
                break;
            }
        }
        setEnum(root, "/properties/entity", entityNames);

        List<String> groupNames = new ArrayList<>();
        for (GroupDTO g : semanticCatalog.listGroups(null, ctx)) {
            if (StringUtils.isNotBlank(g.getGroupName()) && !groupNames.contains(g.getGroupName())) {
                groupNames.add(g.getGroupName());
            }
            if (groupNames.size() >= GROUP_ENUM_LIMIT) {
                break;
            }
        }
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
        return root;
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

    private String buildPrompt(ObjectNode schemaWithEnums, String userMessage) {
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
     * 解析模型输出中的第一个 JSON 对象（剥离 ```json 包裹与前后噪声）。
     */
    private JsonNode parseJsonObject(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        int l = raw.indexOf('{');
        int r = raw.lastIndexOf('}');
        String json = (l >= 0 && r > l) ? raw.substring(l, r + 1) : raw.trim();
        return JSONUtils.parseNode(json);
    }
}
