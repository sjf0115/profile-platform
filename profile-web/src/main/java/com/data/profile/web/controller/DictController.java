package com.data.profile.web.controller;

import com.data.profile.web.model.DictType;
import com.data.profile.web.model.LabelValueCode;
import com.data.profile.web.model.LabelConfig;
import com.data.profile.web.service.DictService;
import com.data.profile.web.service.LabelValueDictService;
import com.data.profile.web.vo.Response;
import com.data.profile.common.enums.ResponseCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 标签值字典管理：码空间（dict_type）与值域码表（code -&gt; name）维护，以及标签解析后的候选值查询。
 * 作者：SmartSi
 * CSDN博客：https://smartsi.blog.csdn.net/
 * 公众号：大数据生态
 */
@Slf4j
@RestController
@RequestMapping(value = "/dict", produces = MediaType.APPLICATION_JSON_VALUE)
public class DictController {

    @Autowired
    private DictService dictService;
    @Autowired
    private LabelValueDictService labelValueDictService;

    // 码空间列表（下拉）
    @GetMapping(value = "/types")
    public Response<List<DictType>> listTypes() {
        return Response.success(dictService.listTypes());
    }

    // 保存码空间（新增/更新中文名与备注）
    @PostMapping(value = "/type")
    public Response<Boolean> saveType(@RequestBody DictType req) {
        log.info("保存码空间: {}", req == null ? null : req.getDictType());
        try {
            dictService.saveType(req);
            return Response.success(true);
        } catch (IllegalArgumentException e) {
            return Response.error(e.getMessage(), ResponseCode.ERROR);
        }
    }

    // 某码空间的明细码值
    @GetMapping(value = "/type/{dictType}/values")
    public Response<List<LabelValueCode>> listValues(@PathVariable("dictType") String dictType) {
        return Response.success(dictService.listValues(dictType));
    }

    // 全量保存某码空间的明细码值
    @PostMapping(value = "/type/{dictType}/values")
    public Response<Boolean> saveValues(@PathVariable("dictType") String dictType,
                                        @RequestBody List<LabelValueCode> values) {
        log.info("保存码空间明细: dictType={}, count={}", dictType, values == null ? 0 : values.size());
        try {
            dictService.saveValues(dictType, values);
            return Response.success(true);
        } catch (IllegalArgumentException e) {
            return Response.error(e.getMessage(), ResponseCode.ERROR);
        }
    }

    // 某标签解析后的候选值（圈选值下拉用：合并内联/共享映射结果）
    @GetMapping(value = "/label/{labelId}/options")
    public Response<List<LabelConfig.ValueItem>> labelOptions(@PathVariable("labelId") String labelId) {
        return Response.success(labelValueDictService.optionsFor(labelId));
    }
}
