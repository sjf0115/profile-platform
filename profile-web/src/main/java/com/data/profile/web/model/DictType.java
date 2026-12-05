package com.data.profile.web.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 功能：标签值码空间注册表（共享字典的类型，承载中文名）
 * <p>dict_type 为稳定英文/拼音码（如 app_channel），type_name 为中文名（如 安装渠道）。</p>
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class DictType {
    private Long id;
    // 码空间稳定标识(英文/拼音), 如 app_channel
    private String dictType;
    // 码空间中文名, 如 安装渠道
    private String typeName;
    // 备注
    private String remark;
    // 是否有效: 1-有效,0-无效
    private Integer isValid;
    // 创建者
    private String creator;
    // 最后修改者
    private String modifier;
    // 创建时间
    private Date gmtCreate;
    // 最后修改时间
    private Date gmtModified;
}
