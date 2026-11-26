package com.data.profile.web.agent.tool;

import com.data.profile.common.enums.LabelSourceType;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.converter.LabelConverter;
import com.data.profile.web.dto.LabelRequest;
import com.data.profile.web.model.Label;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.LabelService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 功能：业务能力工具 —— 创建标签。
 *
 * <p>采用「数据集导入」方式（sourceType=2）：绑定一个已存在数据集的字段作为标签取值来源。
 * 调用前 Agent 必须先用 list_entities 确定 entity_identifier_id、用 list_available_datasets
 * 确定 dataset_id 与 dataset_field_name。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class LabelTools {

    @Resource
    private LabelService labelService;

    @Tool(name = "create_label",
            description = "创建一个数据集导入型标签。调用前必须先用 list_entities 获取 entity_identifier_id、"
                    + "用 list_available_datasets 获取 dataset_id 和字段名 dataset_field_name。"
                    + "label_data_type: 1-文本型,2-数值型,3-时间型（需与所选字段类型一致）。",
            readOnly = false, concurrencySafe = false)
    public String createLabel(
            @ToolParam(name = "label_name", description = "标签名称，需唯一", required = true) String labelName,
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID，来自 list_entities", required = true) String entityIdentifierId,
            @ToolParam(name = "dataset_id", description = "绑定的数据集ID，来自 list_available_datasets", required = true) String datasetId,
            @ToolParam(name = "dataset_field_name", description = "绑定的数据集字段名，来自 list_available_datasets", required = true) String datasetFieldName,
            @ToolParam(name = "label_data_type", description = "标签数据类型: 1-文本型,2-数值型,3-时间型", required = true) Integer labelDataType,
            @ToolParam(name = "label_desc", description = "标签描述", required = false) String labelDesc,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                LabelRequest request = new LabelRequest();
                request.setLabelName(labelName);
                request.setLabelDesc(labelDesc);
                // 属性标签
                request.setLabelType("1");
                request.setLabelDataType(labelDataType);
                // 分布类型默认非枚举，组织类型默认单值，加工类型默认事实标签，时效默认离线
                request.setLabelDistType(2);
                request.setLabelOrganizeType(1);
                request.setLabelProduceType(1);
                request.setLabelTimeType(1);
                request.setEntityIdentifierId(entityIdentifierId);
                request.setSourceType(LabelSourceType.DATASET.getCode());
                request.setDatasetId(datasetId);
                request.setDatasetFieldName(datasetFieldName);
                request.setOwner(userContext.getUser().getUserId());

                Label label = LabelConverter.request2do(request);
                int result = labelService.create(label, datasetId, datasetFieldName);
                if (result > 0) {
                    return "标签创建成功: labelId=" + label.getLabelId() + ", labelName=" + labelName;
                }
                return "标签创建失败，请稍后重试或联系管理员";
            } catch (Exception e) {
                log.error("AI 助手创建标签失败: {}", e.getMessage(), e);
                return "标签创建失败: " + e.getMessage();
            }
        });
    }
}
