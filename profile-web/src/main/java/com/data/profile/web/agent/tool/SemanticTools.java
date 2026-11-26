package com.data.profile.web.agent.tool;

import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.dto.DatasetDTO;
import com.data.profile.web.dto.DatasetFieldDTO;
import com.data.profile.web.dto.EntityDTO;
import com.data.profile.web.dto.EntityIdentifierDTO;
import com.data.profile.web.dto.GroupDTO;
import com.data.profile.web.dto.DataSourceDTO;
import com.data.profile.web.model.DataSource;
import com.data.profile.web.model.Entity;
import com.data.profile.web.model.EntityIdentifier;
import com.data.profile.web.model.Group;
import com.data.profile.web.model.Label;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.DataSourceService;
import com.data.profile.web.service.EntityIdentifierService;
import com.data.profile.web.service.EntityService;
import com.data.profile.web.service.GroupService;
import com.data.profile.web.service.LabelService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：语义层工具（只读元数据查询）。
 *
 * <p>画像平台 AI 化准确性的核心保障：Agent 在构造标签/人群参数前，必须先通过这些工具
 * 查询平台元数据（实体、实体标识、可用数据集与字段、在线标签、操作符、数据源、已有人群），
 * 拿到真实的 ID/字段名后再调用业务能力工具，避免凭空捏造参数。</p>
 *
 * @author SmartSi
 */
@Component
public class SemanticTools {

    @Resource
    private EntityService entityService;
    @Resource
    private EntityIdentifierService entityIdentifierService;
    @Resource
    private LabelService labelService;
    @Resource
    private GroupService groupService;
    @Resource
    private DataSourceService dataSourceService;

    @Tool(name = "list_entities",
            description = "查询平台所有实体及其实体标识（entity_identifier）。返回实体ID、实体名称、实体标识ID、实体标识名称。"
                    + "创建标签/人群前必须先用它确定 entity_identifier_id。",
            readOnly = true, concurrencySafe = true)
    public String listEntities(UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            List<EntityDTO> entities = entityService.getList(new Entity());
            List<EntityIdentifierDTO> identifiers = entityIdentifierService.getList(new EntityIdentifier());
            StringBuilder sb = new StringBuilder();
            sb.append("实体列表:\n");
            if (entities == null || entities.isEmpty()) {
                sb.append("  (无)\n");
            } else {
                for (EntityDTO e : entities) {
                    sb.append("  - entityId=").append(e.getEntityId())
                            .append(", entityName=").append(e.getEntityName()).append("\n");
                }
            }
            sb.append("实体标识列表:\n");
            if (identifiers == null || identifiers.isEmpty()) {
                sb.append("  (无)\n");
            } else {
                for (EntityIdentifierDTO i : identifiers) {
                    sb.append("  - entityIdentifierId=").append(i.getEntityIdentifierId())
                            .append(", entityIdentifierName=").append(i.getEntityIdentifierName())
                            .append(", 所属实体=").append(i.getEntityName())
                            .append("(").append(i.getEntityId()).append(")").append("\n");
                }
            }
            return sb.toString();
        });
    }

    @Tool(name = "list_available_datasets",
            description = "查询某实体标识下可用于人群规则/标签绑定的数据集及其字段。"
                    + "入参 entity_identifier_id 来自 list_entities。返回数据集ID、名称、表名及字段名/类型，"
                    + "创建标签绑定字段或理解可用数据时必查。",
            readOnly = true, concurrencySafe = true)
    public String listAvailableDatasets(
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID", required = true) String entityIdentifierId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            List<DatasetDTO> datasets = groupService.getAvailableTables(entityIdentifierId);
            StringBuilder sb = new StringBuilder();
            if (datasets == null || datasets.isEmpty()) {
                return "实体标识 " + entityIdentifierId + " 下暂无可用数据集";
            }
            for (DatasetDTO d : datasets) {
                sb.append("- datasetId=").append(d.getDatasetId())
                        .append(", datasetName=").append(d.getDatasetName())
                        .append(", tableName=").append(d.getTableName())
                        .append(", entityField=").append(d.getEntityField()).append("\n");
                List<DatasetFieldDTO> fields = d.getFields();
                if (fields != null && !fields.isEmpty()) {
                    sb.append("    字段: ");
                    for (DatasetFieldDTO f : fields) {
                        sb.append(f.getFieldName()).append("(").append(f.getFieldType()).append(") ");
                    }
                    sb.append("\n");
                }
            }
            return sb.toString();
        });
    }

    @Tool(name = "list_online_labels",
            description = "查询某实体标识下所有在线可用标签（可用于人群规则筛选与人群分析）。"
                    + "入参 entity_identifier_id 来自 list_entities。返回标签ID、名称、数据类型。"
                    + "构造人群筛选条件或选择分析标签前必查。",
            readOnly = true, concurrencySafe = true)
    public String listOnlineLabels(
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID", required = true) String entityIdentifierId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            List<Label> labels = labelService.getOnlineLabels(entityIdentifierId);
            if (labels == null || labels.isEmpty()) {
                return "实体标识 " + entityIdentifierId + " 下暂无在线标签";
            }
            StringBuilder sb = new StringBuilder();
            for (Label l : labels) {
                sb.append("- labelId=").append(l.getLabelId())
                        .append(", labelName=").append(l.getLabelName())
                        .append(", labelDataType=").append(dataTypeName(l.getLabelDataType())).append("\n");
            }
            return sb.toString();
        });
    }

    @Tool(name = "get_label_operators",
            description = "查询人群规则中标签筛选支持的操作符（operator）及其适用数据类型。"
                    + "构造人群筛选条件时，op 必须从这里选择：文本型(1)可用 eq/ne/contains/not_contains/is_null/is_not_null；"
                    + "数值型(2)/时间型(3)可用 eq/ne/gte/gt/lte/lt/in/not_in。",
            readOnly = true, concurrencySafe = true)
    public String getLabelOperators(UserContext userContext) {
        return "标签操作符(code: 含义 [适用数据类型 1文本/2数值/3时间]):\n"
                + "- eq: 等于 [1,2,3]\n"
                + "- ne: 不等于 [1,2,3]\n"
                + "- gte: 大于等于 [2,3]\n"
                + "- gt: 大于 [2,3]\n"
                + "- lte: 小于等于 [2,3]\n"
                + "- lt: 小于 [2,3]\n"
                + "- contains: 包含 [1]\n"
                + "- not_contains: 不包含 [1]\n"
                + "- is_null: 为空 [1]\n"
                + "- is_not_null: 不为空 [1]\n"
                + "- in: 在范围内 [2,3]\n"
                + "- not_in: 不在范围内 [2,3]\n";
    }

    @Tool(name = "list_datasources",
            description = "查询平台已配置的数据源列表（投递目标）。返回数据源ID、名称、类型。人群投递前必查以确定 datasource_id。",
            readOnly = true, concurrencySafe = true)
    public String listDatasources(UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            List<DataSourceDTO> list = dataSourceService.getList(new DataSource());
            if (list == null || list.isEmpty()) {
                return "暂无可用数据源";
            }
            StringBuilder sb = new StringBuilder();
            for (DataSourceDTO d : list) {
                sb.append("- datasourceId=").append(d.getDatasourceId())
                        .append(", datasourceName=").append(d.getDatasourceName())
                        .append(", datasourceType=").append(d.getDatasourceType()).append("\n");
            }
            return sb.toString();
        });
    }

    @Tool(name = "list_groups",
            description = "查询某实体标识下已有人群（群组），用于人群分析、对比或投递时确定 group_id。"
                    + "入参 entity_identifier_id 可选，为空则查询全部。返回人群ID、名称、人数。",
            readOnly = true, concurrencySafe = true)
    public String listGroups(
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID，可为空表示查询全部", required = false) String entityIdentifierId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            Group query = new Group();
            if (StringUtils.isNotBlank(entityIdentifierId)) {
                query.setEntityIdentifierId(entityIdentifierId);
            }
            List<GroupDTO> groups = groupService.getList(query);
            if (groups == null || groups.isEmpty()) {
                return "暂无人群";
            }
            StringBuilder sb = new StringBuilder();
            for (GroupDTO g : groups) {
                sb.append("- groupId=").append(g.getGroupId())
                        .append(", groupName=").append(g.getGroupName())
                        .append(", groupCount=").append(g.getGroupCount())
                        .append(", entityIdentifierId=").append(g.getEntityIdentifierId()).append("\n");
            }
            return sb.toString();
        });
    }

    private String dataTypeName(Integer labelDataType) {
        if (labelDataType == null) {
            return "未知";
        }
        switch (labelDataType) {
            case 1:
                return "文本型";
            case 2:
                return "数值型";
            case 3:
                return "时间型";
            default:
                return "未知(" + labelDataType + ")";
        }
    }
}
