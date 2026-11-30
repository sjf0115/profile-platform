package com.data.profile.web.agent.intent;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.slot.SlotDef;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 功能：意图槽位 Schema 持有者 + classpath 加载器。
 *
 * <p>每个意图对应一份 draft-07 JSON Schema（{@code resources/agent/slot-schema/{intent}.slots.json}），
 * 作为「LLM structured output 约束」与「服务端入参校验」的单一事实源。本类负责按意图加载原始
 * schema 文本与解析后的 {@link JsonNode}，并持有可运行的 {@link SlotDef} 列表（Phase 1 由
 * SlotResolver 使用）。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class SlotSchema {

    /** schema 资源目录前缀 */
    private static final String SCHEMA_DIR = "agent/slot-schema/";

    /** 所属意图 */
    private IntentType intent;

    /** 原始 draft-07 schema 文本（enum 为运行时占位，注入后再交给模型） */
    private String schemaJson;

    /** 解析后的 schema 节点（便于运行时把候选灌入 enum 占位） */
    private JsonNode schemaNode;

    /** 槽位元定义列表（驱动解析/校验/澄清） */
    private List<SlotDef> slotDefs;

    /**
     * 意图对应的 schema 资源路径，如 {@code agent/slot-schema/group_create.slots.json}。
     */
    public static String resourcePath(IntentType intent) {
        return SCHEMA_DIR + intent.name().toLowerCase() + ".slots.json";
    }

    /**
     * 从 classpath 加载指定意图的 slot schema；资源缺失或读取失败返回 {@code null}（调用方降级处理）。
     */
    public static SlotSchema load(IntentType intent) {
        if (intent == null) {
            return null;
        }
        String path = resourcePath(intent);
        try (InputStream in = SlotSchema.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                log.debug("未找到意图 {} 的 slot schema 资源: {}", intent, path);
                return null;
            }
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return SlotSchema.builder()
                    .intent(intent)
                    .schemaJson(json)
                    .schemaNode(JSONUtils.parseNode(json))
                    .build();
        } catch (Exception e) {
            log.warn("加载 slot schema 失败: intent={}, path={}, err={}", intent, path, e.getMessage());
            return null;
        }
    }
}
