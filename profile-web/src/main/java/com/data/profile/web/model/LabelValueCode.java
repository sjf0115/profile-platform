package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 功能：标签值域码表明细（共享字典：code -> name）
 * <p>按 dict_type 归组，(dict_type, code) 唯一。</p>
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class LabelValueCode {
    private Long id;
    // 所属码空间, 指向 profile_meta_dict_type.dict_type
    private String dictType;
    // 值码, 如 10001
    private String code;
    // 业务名, 如 华为应用市场
    private String name;
    // 展示排序, 从0开始
    private Integer sort;
    // 预留: 别名/图标/多语言 JSON
    private String ext;
    // 是否有效: 1-有效,0-无效
    private Integer isValid;
    // 创建时间
    private Date gmtCreate;
    // 最后修改时间
    private Date gmtModified;
}
