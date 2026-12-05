package com.data.profile.web.dao;

import com.data.profile.web.model.LabelValueCode;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 功能：标签值域码表明细 Mapper
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Mapper
public interface LabelValueCodeMapper {

    /** 某码空间下全部有效码值，按 sort 升序 */
    List<LabelValueCode> selectByDictType(String dictType);

    int insertSelective(LabelValueCode row);

    int batchInsert(@Param("list") List<LabelValueCode> list);

    int updateByPrimaryKeySelective(LabelValueCode row);

    /** 全量覆盖某码空间明细（先删后插，用于编辑页整体保存） */
    int deleteByDictType(String dictType);
}
