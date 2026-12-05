package com.data.profile.web.dao;

import com.data.profile.web.model.DictType;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 功能：标签值码空间注册表 Mapper
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Mapper
public interface DictTypeMapper {

    DictType selectByDictType(String dictType);

    List<DictType> selectAll();

    int insertSelective(DictType row);

    int updateByDictTypeSelective(DictType row);

    int deleteByDictType(String dictType);
}
