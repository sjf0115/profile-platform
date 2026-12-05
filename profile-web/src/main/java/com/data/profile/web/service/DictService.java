package com.data.profile.web.service;

import com.data.profile.web.dao.DictTypeMapper;
import com.data.profile.web.dao.LabelValueCodeMapper;
import com.data.profile.web.model.DictType;
import com.data.profile.web.model.LabelValueCode;
import com.data.profile.web.security.UserContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：标签值码空间 / 值域码表维护服务（共享字典 CRUD）。
 * <p>写操作后失效 {@link LabelValueDictService} 缓存，保证展示与圈选即时生效。</p>
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Slf4j
@Service
public class DictService {

    @Resource
    private DictTypeMapper dictTypeMapper;
    @Resource
    private LabelValueCodeMapper labelValueCodeMapper;
    @Resource
    private LabelValueDictService labelValueDictService;

    /** 全部有效码空间（前端下拉） */
    public List<DictType> listTypes() {
        return dictTypeMapper.selectAll();
    }

    public DictType getType(String dictType) {
        return dictTypeMapper.selectByDictType(dictType);
    }

    /**
     * 保存码空间（不存在则新增，存在则更新中文名/备注）。
     */
    public int saveType(DictType req) {
        if (req == null || StringUtils.isBlank(req.getDictType())) {
            throw new IllegalArgumentException("dict_type 不能为空");
        }
        String userId = UserContextHolder.currentUserId();
        DictType existing = dictTypeMapper.selectByDictType(req.getDictType());
        if (existing == null) {
            req.setIsValid(req.getIsValid() == null ? 1 : req.getIsValid());
            req.setCreator(userId);
            req.setModifier(userId);
            int r = dictTypeMapper.insertSelective(req);
            log.info("新增码空间: dictType={}, typeName={}", req.getDictType(), req.getTypeName());
            return r;
        }
        req.setModifier(userId);
        return dictTypeMapper.updateByDictTypeSelective(req);
    }

    /** 某码空间下的全部有效码值（按 sort 升序） */
    public List<LabelValueCode> listValues(String dictType) {
        if (StringUtils.isBlank(dictType)) {
            return java.util.Collections.emptyList();
        }
        return labelValueCodeMapper.selectByDictType(dictType);
    }

    /**
     * 全量覆盖某码空间的明细（先删后插），保存后失效字典缓存。
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveValues(String dictType, List<LabelValueCode> values) {
        if (StringUtils.isBlank(dictType)) {
            throw new IllegalArgumentException("dict_type 不能为空");
        }
        labelValueCodeMapper.deleteByDictType(dictType);
        if (values != null && !values.isEmpty()) {
            int i = 0;
            for (LabelValueCode row : values) {
                if (row == null || StringUtils.isBlank(row.getCode())) {
                    continue;
                }
                row.setDictType(dictType);
                if (row.getSort() == null) {
                    row.setSort(i);
                }
                row.setIsValid(row.getIsValid() == null ? 1 : row.getIsValid());
                i++;
            }
            List<LabelValueCode> cleaned = values.stream()
                    .filter(r -> r != null && StringUtils.isNotBlank(r.getCode()))
                    .collect(java.util.stream.Collectors.toList());
            if (!cleaned.isEmpty()) {
                labelValueCodeMapper.batchInsert(cleaned);
            }
        }
        // 共享码表变更影响所有引用该 dict_type 的标签，简单可靠地整体失效
        labelValueDictService.invalidateAll();
        log.info("保存码空间明细: dictType={}, count={}", dictType, values == null ? 0 : values.size());
    }
}
