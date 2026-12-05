package com.data.profile.web.service;

import com.data.profile.web.dao.LabelMapper;
import com.data.profile.web.dao.LabelValueCodeMapper;
import com.data.profile.web.model.Label;
import com.data.profile.web.model.LabelConfig;
import com.data.profile.web.model.LabelValueCode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 功能：标签值字典统一翻译入口（code ↔ name）。
 *
 * <p>设计原则：数据库与圈选条件永远存 {@code code}（如 10001），展示层与 AI 语义层翻译为 {@code name}
 * （如 华为应用市场）。因分布数据来自 ClickHouse、字典在 MySQL，翻译只能在<b>应用层</b>做。</p>
 *
 * <p>按标签 {@code code_source} 分流：
 * <ul>
 *   <li>{@code 0}/null —— 无映射，原样返回 code；</li>
 *   <li>{@code 1} —— 标签内联，读 {@code LabelConfig.valueMapping}；</li>
 *   <li>{@code 2} —— 共享码表，按 {@code dictType} 读 {@code profile_meta_label_value_code}。</li>
 * </ul>
 * 内置短 TTL 本地缓存（标签编辑 / 码表变更时主动失效），未命中兜底返回原始 code。</p>
 *
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Slf4j
@Service
public class LabelValueDictService {

    /** 无映射 */
    public static final int CODE_SOURCE_NONE = 0;
    /** 标签内联 */
    public static final int CODE_SOURCE_INLINE = 1;
    /** 共享码表 */
    public static final int CODE_SOURCE_DICT = 2;

    /** 缓存 TTL（毫秒）：兜底防码表外部变更长期不生效 */
    private static final long TTL_MILLIS = 5 * 60 * 1000L;

    @Resource
    private LabelMapper labelMapper;
    @Resource
    private LabelValueCodeMapper labelValueCodeMapper;

    /** labelId -> 缓存条目（code->name 保序 Map + 过期时间） */
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /**
     * 取某标签的 code -> name 映射（保序）。无映射返回空 Map。
     */
    public Map<String, String> codeToNameMap(String labelId) {
        if (StringUtils.isBlank(labelId)) {
            return Collections.emptyMap();
        }
        CacheEntry entry = cache.get(labelId);
        long now = System.currentTimeMillis();
        if (entry != null && entry.expireAt > now) {
            return entry.codeToName;
        }
        Map<String, String> map = loadCodeToName(labelId);
        cache.put(labelId, new CacheEntry(map, now + TTL_MILLIS));
        return map;
    }

    /**
     * code -> name 展示名；未映射兜底返回原始 code。
     */
    public String displayName(String labelId, String code) {
        if (code == null) {
            return null;
        }
        Map<String, String> map = codeToNameMap(labelId);
        if (map.isEmpty()) {
            return code;
        }
        return map.getOrDefault(code, code);
    }

    /**
     * 反查：把用户/LLM 给出的中文名（或本身就是 code）规范为存储用的 code。
     * <p>命中 code 直接返回；命中 name 返回对应 code；都无法命中返回 {@code null}（调用方决定澄清或原样）。</p>
     */
    public String codeForName(String labelId, String nameOrCode) {
        if (StringUtils.isBlank(nameOrCode)) {
            return null;
        }
        Map<String, String> map = codeToNameMap(labelId);
        if (map.isEmpty()) {
            return null;
        }
        String key = nameOrCode.trim();
        // 1) 本身就是合法 code
        if (map.containsKey(key)) {
            return key;
        }
        // 2) 按 name 反查（忽略大小写与首尾空格）
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (key.equalsIgnoreCase(StringUtils.trimToEmpty(e.getValue()))) {
                return e.getKey();
            }
        }
        return null;
    }

    /**
     * 给圈选值下拉与 AI 候选用的有序可选项（code + name）。无映射返回空列表。
     */
    public List<LabelConfig.ValueItem> optionsFor(String labelId) {
        Map<String, String> map = codeToNameMap(labelId);
        List<LabelConfig.ValueItem> options = new ArrayList<>(map.size());
        for (Map.Entry<String, String> e : map.entrySet()) {
            LabelConfig.ValueItem item = new LabelConfig.ValueItem();
            item.setCode(e.getKey());
            item.setName(e.getValue());
            options.add(item);
        }
        return options;
    }

    /**
     * 该标签是否配置了值映射。
     */
    public boolean hasMapping(String labelId) {
        return !codeToNameMap(labelId).isEmpty();
    }

    /**
     * 主动失效某标签缓存（标签编辑保存、或绑定码表变更时调用）。
     */
    public void invalidate(String labelId) {
        if (StringUtils.isNotBlank(labelId)) {
            cache.remove(labelId);
        }
    }

    /**
     * 失效全部缓存（共享码表整体变更时调用，简单可靠）。
     */
    public void invalidateAll() {
        cache.clear();
    }

    // ==================== 内部加载 ====================

    private Map<String, String> loadCodeToName(String labelId) {
        Label label = labelMapper.selectByLabelId(labelId);
        if (label == null || label.getCodeSource() == null
                || label.getCodeSource() == CODE_SOURCE_NONE) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new LinkedHashMap<>();
        if (label.getCodeSource() == CODE_SOURCE_INLINE) {
            LabelConfig config = label.getConfig();
            if (config != null && config.getValueMapping() != null) {
                for (LabelConfig.ValueItem item : config.getValueMapping()) {
                    if (item != null && StringUtils.isNotBlank(item.getCode())) {
                        map.put(item.getCode().trim(), StringUtils.defaultString(item.getName(), item.getCode()));
                    }
                }
            }
        } else if (label.getCodeSource() == CODE_SOURCE_DICT) {
            String dictType = label.getDictType();
            if (StringUtils.isNotBlank(dictType)) {
                List<LabelValueCode> rows = labelValueCodeMapper.selectByDictType(dictType);
                if (rows != null) {
                    for (LabelValueCode row : rows) {
                        if (row != null && StringUtils.isNotBlank(row.getCode())) {
                            map.put(row.getCode().trim(), StringUtils.defaultString(row.getName(), row.getCode()));
                        }
                    }
                }
            }
        }
        return map;
    }

    /** 缓存条目 */
    private static class CacheEntry {
        final Map<String, String> codeToName;
        final long expireAt;

        CacheEntry(Map<String, String> codeToName, long expireAt) {
            this.codeToName = codeToName;
            this.expireAt = expireAt;
        }
    }
}
