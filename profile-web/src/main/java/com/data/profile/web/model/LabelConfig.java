package com.data.profile.web.model;

import com.google.gson.annotations.SerializedName;
import lombok.Data;

import java.util.List;

/**
 * 功能：标签配置
 * 作者：@SmartSi
 * 博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 * 日期：2026/3/17 23:21
 */
@Data
public class LabelConfig {
    // 文件上传-原始上传路径
    @SerializedName("origin_path")
    private String originPath;
    // 文件上传-实际存储路径
    @SerializedName("physical_path")
    private String physicalPath;

    // 标签值内联映射(code_source=1)：code -> name，数组以保留展示顺序
    @SerializedName("value_mapping")
    private List<ValueItem> valueMapping;

    /**
     * 功能：标签值内联映射项（小枚举直接用，无需共享码表）
     */
    @Data
    public static class ValueItem {
        // 值码，如 10001
        private String code;
        // 业务名，如 华为应用市场
        private String name;
        // 展示排序
        private Integer sort;
    }
}
