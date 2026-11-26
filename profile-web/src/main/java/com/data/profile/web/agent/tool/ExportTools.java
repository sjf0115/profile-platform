package com.data.profile.web.agent.tool;

import com.data.profile.common.enums.TriggerMode;
import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.dto.ExportDTO;
import com.data.profile.web.dto.ExportRequest;
import com.data.profile.web.model.TaskInstance;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.ExportService;
import com.data.profile.web.service.TaskExecutionService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 功能：业务能力工具 —— 人群投递（把人群数据投递到目标数据源的表）。
 *
 * <p>投递配置 export_config 为 JSON 字符串，结构与前端 export/create 一致：
 * {@code {"group_id":..., "datasource_id":..., "table_name":..., "target_column":...}}。
 * 投递属于敏感写操作，调用前应向用户确认目标人群、数据源与表。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class ExportTools {

    @Resource
    private ExportService exportService;
    @Resource
    private TaskExecutionService taskExecutionService;

    @Tool(name = "create_export",
            description = "创建一个人群投递任务（把人群数据投递到目标数据源的表）。投递是敏感操作，"
                    + "创建前必须向用户确认。入参 group_id 来自 list_groups/create_group，"
                    + "datasource_id 来自 list_datasources，table_name 为目标表名，target_column 为写入实体ID的列名。",
            readOnly = false, concurrencySafe = false)
    public String createExport(
            @ToolParam(name = "export_name", description = "投递名称，需唯一", required = true) String exportName,
            @ToolParam(name = "group_id", description = "要投递的人群ID", required = true) String groupId,
            @ToolParam(name = "datasource_id", description = "目标数据源ID，来自 list_datasources", required = true) String datasourceId,
            @ToolParam(name = "table_name", description = "目标表名", required = true) String tableName,
            @ToolParam(name = "target_column", description = "写入实体ID的目标列名", required = true) String targetColumn,
            @ToolParam(name = "export_desc", description = "投递描述（可选）", required = false) String exportDesc,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                Map<String, Object> config = new LinkedHashMap<>();
                config.put("group_id", groupId);
                config.put("datasource_id", datasourceId);
                config.put("table_name", tableName);
                config.put("target_column", targetColumn);

                ExportRequest request = new ExportRequest();
                request.setExportName(exportName);
                request.setExportDesc(exportDesc);
                // 1-群组投递
                request.setExportType(1);
                // 1-数据源投递
                request.setExportMode(1);
                request.setExportConfig(JSONUtils.toJsonString(config));
                // 1-手动触发
                request.setSchedulerType(1);
                request.setOwner(userContext.getUser().getUserId());

                ExportDTO dto = exportService.create(request);
                return "投递任务创建成功: exportId=" + dto.getExportId() + ", exportName=" + exportName
                        + "。如需立即执行请调用 execute_export。";
            } catch (Exception e) {
                log.error("AI 助手创建投递失败: {}", e.getMessage(), e);
                return "创建投递失败: " + e.getMessage();
            }
        });
    }

    @Tool(name = "execute_export",
            description = "立即执行一个已存在的投递任务（手动触发）。这是敏感操作，执行前必须向用户确认。"
                    + "入参 export_id 来自 create_export 返回。",
            readOnly = false, concurrencySafe = false)
    public String executeExport(
            @ToolParam(name = "export_id", description = "投递任务ID", required = true) String exportId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                if (StringUtils.isBlank(exportId)) {
                    return "投递执行失败: export_id 不能为空";
                }
                TaskInstance instance = taskExecutionService.executeByRelatedId(exportId, TriggerMode.MANUAL);
                return "投递任务已触发执行: exportId=" + exportId + ", instanceId=" + instance.getInstanceId();
            } catch (Exception e) {
                log.error("AI 助手执行投递失败: {}", e.getMessage(), e);
                return "投递执行失败: " + e.getMessage();
            }
        });
    }
}
