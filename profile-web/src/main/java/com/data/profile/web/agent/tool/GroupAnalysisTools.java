package com.data.profile.web.agent.tool;

import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.dto.AnalysisLabelDTO;
import com.data.profile.web.dto.DistributionItemDTO;
import com.data.profile.web.dto.GroupAnalysisRequest;
import com.data.profile.web.dto.LabelDistributionDTO;
import com.data.profile.web.model.GroupAnalysis;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.GroupAnalysisService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：业务能力工具 —— 人群分析（可分析标签查询、标签分布分析、保存分析）。
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class GroupAnalysisTools {

    @Resource
    private GroupAnalysisService groupAnalysisService;

    @Tool(name = "list_analyzable_labels",
            description = "查询某实体标识下可用于人群分析的标签列表。入参 entity_identifier_id 来自 list_entities。"
                    + "返回标签ID、名称、数据类型、来源数据集。做人群分析选择标签前必查。",
            readOnly = true, concurrencySafe = true)
    public String listAnalyzableLabels(
            @ToolParam(name = "entity_identifier_id", description = "实体标识ID", required = true) String entityIdentifierId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                List<AnalysisLabelDTO> labels = groupAnalysisService.getAvailableLabels(entityIdentifierId);
                if (labels == null || labels.isEmpty()) {
                    return "实体标识 " + entityIdentifierId + " 下暂无可分析标签";
                }
                StringBuilder sb = new StringBuilder();
                for (AnalysisLabelDTO l : labels) {
                    sb.append("- labelId=").append(l.getLabelId())
                            .append(", labelName=").append(l.getLabelName())
                            .append(", datasetName=").append(l.getDatasetName()).append("\n");
                }
                return sb.toString();
            } catch (Exception e) {
                log.error("AI 助手查询可分析标签失败: {}", e.getMessage(), e);
                return "查询可分析标签失败: " + e.getMessage();
            }
        });
    }

    @Tool(name = "analyze_label_distribution",
            description = "分析某人群在某个标签上的取值分布（各取值的数量与占比），可选对比人群。"
                    + "入参 group_id 来自 list_groups/create_group，label_id 来自 list_analyzable_labels。"
                    + "compare_group_id 可选，用于对比分析。",
            readOnly = true, concurrencySafe = true)
    public String analyzeLabelDistribution(
            @ToolParam(name = "group_id", description = "目标人群ID", required = true) String groupId,
            @ToolParam(name = "label_id", description = "要分析的标签ID", required = true) String labelId,
            @ToolParam(name = "compare_group_id", description = "对比人群ID（可选）", required = false) String compareGroupId,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                GroupAnalysisRequest request = new GroupAnalysisRequest();
                request.setGroupId(groupId);
                request.setLabelId(labelId);
                if (compareGroupId != null && !compareGroupId.trim().isEmpty()) {
                    request.setCompareGroupIds(java.util.Collections.singletonList(compareGroupId.trim()));
                }
                LabelDistributionDTO dto = groupAnalysisService.getLabelDistribution(request);
                if (dto == null) {
                    return "获取标签分布失败，请稍后重试或联系管理员";
                }
                StringBuilder sb = new StringBuilder();
                sb.append("人群[").append(groupId).append("] 在标签[").append(dto.getLabelName())
                        .append("] 上的分布").append("\n");
                List<DistributionItemDTO> items = dto.getValues();
                if (items == null || items.isEmpty()) {
                    sb.append("  (无分布数据)");
                    return sb.toString();
                }
                for (DistributionItemDTO item : items) {
                    sb.append("  - 取值=").append(item.getValue())
                            .append(", 人数=").append(item.getCurrentCount())
                            .append(", 占比=").append(formatRate(item.getCurrentRate()));
                    if (item.getCompareCount() != null) {
                        sb.append(", 对比人数=").append(item.getCompareCount())
                                .append(", 对比占比=").append(formatRate(item.getCompareRate()));
                    }
                    sb.append("\n");
                }
                return sb.toString();
            } catch (Exception e) {
                log.error("AI 助手分析标签分布失败: {}", e.getMessage(), e);
                return "分析标签分布失败: " + e.getMessage();
            }
        });
    }

    @Tool(name = "save_group_analysis",
            description = "保存一个人群分析配置（把一个或多个标签的分析结果固化保存，便于后续查看）。"
                    + "入参 group_id 来自 list_groups，label_ids 来自 list_analyzable_labels，compare_group_ids 可选。",
            readOnly = false, concurrencySafe = false)
    public String saveGroupAnalysis(
            @ToolParam(name = "analysis_name", description = "分析名称", required = true) String analysisName,
            @ToolParam(name = "group_id", description = "目标人群ID", required = true) String groupId,
            @ToolParam(name = "label_ids", description = "要分析的标签ID数组", required = true) List<String> labelIds,
            @ToolParam(name = "compare_group_ids", description = "对比人群ID数组（可选）", required = false) List<String> compareGroupIds,
            @ToolParam(name = "analysis_desc", description = "分析描述（可选）", required = false) String analysisDesc,
            UserContext userContext) {
        return AgentUserContextSupport.runAs(userContext, () -> {
            try {
                GroupAnalysis analysis = new GroupAnalysis();
                analysis.setAnalysisName(analysisName);
                analysis.setAnalysisDesc(analysisDesc);
                analysis.setGroupId(groupId);
                analysis.setLabelIdList(labelIds);
                analysis.setCompareGroupIdList(compareGroupIds);
                int result = groupAnalysisService.saveAnalysis(analysis);
                if (result > 0) {
                    return "人群分析保存成功: analysisId=" + analysis.getAnalysisId() + ", analysisName=" + analysisName;
                }
                return "人群分析保存失败，请稍后重试";
            } catch (Exception e) {
                log.error("AI 助手保存人群分析失败: {}", e.getMessage(), e);
                return "保存人群分析失败: " + e.getMessage();
            }
        });
    }

    private String formatRate(Double rate) {
        if (rate == null) {
            return "-";
        }
        return String.format("%.2f%%", rate * 100);
    }
}
