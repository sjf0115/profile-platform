package com.data.profile.web.agent.exec;

import com.data.profile.common.enums.GroupType;
import com.data.profile.common.enums.LabelSourceType;
import com.data.profile.common.enums.TriggerMode;
import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.PlanResultVO;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.agent.tool.GroupTools;
import com.data.profile.web.converter.GroupConverter;
import com.data.profile.web.converter.LabelConverter;
import com.data.profile.web.dto.ExportDTO;
import com.data.profile.web.dto.ExportRequest;
import com.data.profile.web.dto.GroupRequest;
import com.data.profile.web.dto.LabelRequest;
import com.data.profile.web.model.AgentTaskState;
import com.data.profile.web.model.Group;
import com.data.profile.web.model.GroupAnalysis;
import com.data.profile.web.model.GroupRule;
import com.data.profile.web.model.Label;
import com.data.profile.web.model.TaskInstance;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.ExportService;
import com.data.profile.web.service.GroupAnalysisService;
import com.data.profile.web.service.GroupService;
import com.data.profile.web.service.LabelService;
import com.data.profile.web.service.TaskExecutionService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能：确定性执行器 —— 审批通过后，把 {@code AgentTaskState} 中的解析槽位确定性落库。
 *
 * <p>对齐计划 3.3「LLM 退出写关键路径」：本类不含任何 LLM 调用，仅按意图分支执行「已审批」的写操作。
 * 执行依据是持久化在 {@code resolved_slots} 中的真实 ID/归一算子/校验后取值（由 {@code SlotResolver}
 * 产出、{@code GroupWorkflowAgent} 生成计划时定稿），在 {@link AgentUserContextSupport#runAs} 内直调
 * 平台 Service 落库（GROUP_CREATE 经 {@code GroupTools.buildNestedRule} 无损映射为规则模型），
 * 保证创建人归属与鉴权正确。支持意图：GROUP_CREATE / GROUP_EXECUTE / GROUP_ANALYZE /
 * GROUP_EXPORT / LABEL_CREATE。</p>
 *
 * <p>幂等由上层 {@code AgentPlanService}（状态机 CAS + 幂等键去重）保证；本类只负责「执行一次」的确定性动作。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Component
public class DeterministicExecutor {

    /** 意图：创建人群 */
    private static final String INTENT_GROUP_CREATE = "GROUP_CREATE";
    /** 意图：执行人群计算 */
    private static final String INTENT_GROUP_EXECUTE = "GROUP_EXECUTE";
    /** 意图：保存人群分析 */
    private static final String INTENT_GROUP_ANALYZE = "GROUP_ANALYZE";
    /** 意图：创建人群投递 */
    private static final String INTENT_GROUP_EXPORT = "GROUP_EXPORT";
    /** 意图：创建标签 */
    private static final String INTENT_LABEL_CREATE = "LABEL_CREATE";

    @Resource
    private GroupTools groupTools;
    @Resource
    private GroupService groupService;
    @Resource
    private TaskExecutionService taskExecutionService;
    @Resource
    private GroupAnalysisService groupAnalysisService;
    @Resource
    private ExportService exportService;
    @Resource
    private LabelService labelService;

    /**
     * 执行已审批的计划。
     *
     * @param state 任务态（含 intent 与 resolved_slots JSON）
     * @param ctx   审批请求线程捕获的用户上下文
     * @return 执行结果（executed/failed；不抛异常，失败以 message 返回）
     */
    public PlanResultVO execute(AgentTaskState state, UserContext ctx) {
        String intent = state == null ? null : state.getIntent();
        if (intent != null) {
            switch (intent) {
                case INTENT_GROUP_CREATE:  return executeGroupCreate(state, ctx);
                case INTENT_GROUP_EXECUTE: return executeGroupExecute(state, ctx);
                case INTENT_GROUP_ANALYZE: return executeGroupAnalyze(state, ctx);
                case INTENT_GROUP_EXPORT:  return executeGroupExport(state, ctx);
                case INTENT_LABEL_CREATE:  return executeLabelCreate(state, ctx);
                default: break;
            }
        }
        return PlanResultVO.builder()
                .planId(state == null ? null : state.getPlanId())
                .intent(intent)
                .status(AgentTaskState.STATUS_FAILED)
                .success(false)
                .message("暂不支持该意图的确定性执行：" + StringUtils.defaultString(intent))
                .build();
    }

    /**
     * GROUP_CREATE：解析槽位 → buildNestedRule → GroupRequest → create（runAs 内落库）。
     */
    private PlanResultVO executeGroupCreate(AgentTaskState state, UserContext ctx) {
        String planId = state.getPlanId();
        try {
            JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
            if (rs == null || rs.isNull()) {
                return fail(planId, INTENT_GROUP_CREATE, "解析槽位为空，无法执行创建");
            }
            String entityId = text(rs, "entity_identifier_id");
            String groupName = text(rs, "group_name");
            String groupDesc = text(rs, "group_desc");
            if (StringUtils.isBlank(entityId) || StringUtils.isBlank(groupName)) {
                return fail(planId, INTENT_GROUP_CREATE, "缺少必要参数（圈选实体或人群名称），无法执行创建");
            }
            JsonNode cf = rs.get("condition_filter");
            if (cf == null || !cf.isArray() || cf.size() == 0) {
                return fail(planId, INTENT_GROUP_CREATE, "圈选条件为空，无法创建人群");
            }
            List<ConditionNode> conditions = JSONUtils.toList(cf.toString(), ConditionNode.class);
            if (conditions == null || conditions.isEmpty()) {
                return fail(planId, INTENT_GROUP_CREATE, "圈选条件解析为空，无法创建人群");
            }

            GroupRule rule = groupTools.buildNestedRule(conditions);
            GroupRequest request = new GroupRequest();
            request.setGroupName(groupName);
            request.setGroupDesc(groupDesc);
            request.setGroupType(GroupType.RULE.getCode());
            request.setEntityIdentifierId(entityId);
            request.setGroupRule(rule);
            request.setOwner(ctx.getUser().getUserId());

            Group group = GroupConverter.request2do(request);
            int rows = AgentUserContextSupport.runAs(ctx, () -> groupService.create(group));
            if (rows <= 0) {
                return fail(planId, INTENT_GROUP_CREATE, "人群创建失败，请稍后重试或联系管理员");
            }
            Long count = group.getGroupCount() == null ? null : group.getGroupCount().longValue();
            return PlanResultVO.builder()
                    .planId(planId)
                    .intent(INTENT_GROUP_CREATE)
                    .status(AgentTaskState.STATUS_EXECUTED)
                    .success(true)
                    .groupId(group.getGroupId())
                    .groupName(groupName)
                    .estimatedCount(count)
                    .message("人群创建成功：《" + groupName + "》（groupId=" + group.getGroupId()
                            + (count == null ? "" : "，人数=" + count) + "）")
                    .build();
        } catch (Exception e) {
            log.error("[exec] GROUP_CREATE 执行失败: planId={}, err={}", planId, e.getMessage(), e);
            return fail(planId, INTENT_GROUP_CREATE, "人群创建失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    /**
     * GROUP_EXECUTE：手动触发已有人群的圈选计算（runAs 内直调 TaskExecutionService）。
     */
    private PlanResultVO executeGroupExecute(AgentTaskState state, UserContext ctx) {
        String planId = state.getPlanId();
        try {
            JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
            String groupId = text(rs, "group_id");
            String groupName = text(rs, "group_name");
            if (StringUtils.isBlank(groupId)) {
                return fail(planId, INTENT_GROUP_EXECUTE, "缺少目标人群，无法执行计算");
            }
            TaskInstance instance = AgentUserContextSupport.runAs(ctx,
                    () -> taskExecutionService.executeByRelatedId(groupId, TriggerMode.MANUAL));
            String instanceId = instance == null ? null : instance.getInstanceId();
            return PlanResultVO.builder()
                    .planId(planId)
                    .intent(INTENT_GROUP_EXECUTE)
                    .status(AgentTaskState.STATUS_EXECUTED)
                    .success(true)
                    .groupId(groupId)
                    .groupName(groupName)
                    .message("人群计算已触发：《" + StringUtils.defaultIfBlank(groupName, groupId)
                            + "》（instanceId=" + StringUtils.defaultString(instanceId) + "）")
                    .build();
        } catch (Exception e) {
            log.error("[exec] GROUP_EXECUTE 执行失败: planId={}, err={}", planId, e.getMessage(), e);
            return fail(planId, INTENT_GROUP_EXECUTE, "人群计算触发失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    /**
     * GROUP_ANALYZE：保存人群分析配置（runAs 内直调 GroupAnalysisService.saveAnalysis）。
     */
    private PlanResultVO executeGroupAnalyze(AgentTaskState state, UserContext ctx) {
        String planId = state.getPlanId();
        try {
            JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
            String groupId = text(rs, "group_id");
            String groupName = text(rs, "group_name");
            JsonNode labelIdsNode = rs == null ? null : rs.get("label_ids");
            List<String> labelIds = labelIdsNode == null ? null
                    : JSONUtils.toList(labelIdsNode.toString(), String.class);
            if (StringUtils.isBlank(groupId) || labelIds == null || labelIds.isEmpty()) {
                return fail(planId, INTENT_GROUP_ANALYZE, "缺少目标人群或分析标签，无法保存分析");
            }
            JsonNode compareNode = rs.get("compare_group_ids");
            List<String> compareIds = compareNode == null || compareNode.isNull()
                    ? null : JSONUtils.toList(compareNode.toString(), String.class);
            String analysisName = text(rs, "analysis_name");
            String analysisDesc = text(rs, "analysis_desc");

            GroupAnalysis analysis = new GroupAnalysis();
            analysis.setAnalysisName(analysisName);
            analysis.setAnalysisDesc(analysisDesc);
            analysis.setGroupId(groupId);
            analysis.setLabelIdList(labelIds);
            analysis.setCompareGroupIdList(compareIds);
            int rows = AgentUserContextSupport.runAs(ctx, () -> groupAnalysisService.saveAnalysis(analysis));
            if (rows <= 0) {
                return fail(planId, INTENT_GROUP_ANALYZE, "人群分析保存失败，请稍后重试");
            }
            return PlanResultVO.builder()
                    .planId(planId)
                    .intent(INTENT_GROUP_ANALYZE)
                    .status(AgentTaskState.STATUS_EXECUTED)
                    .success(true)
                    .groupId(groupId)
                    .groupName(groupName)
                    .message("人群分析已保存：《" + StringUtils.defaultString(analysisName)
                            + "》（analysisId=" + StringUtils.defaultString(analysis.getAnalysisId()) + "）")
                    .build();
        } catch (Exception e) {
            log.error("[exec] GROUP_ANALYZE 执行失败: planId={}, err={}", planId, e.getMessage(), e);
            return fail(planId, INTENT_GROUP_ANALYZE, "人群分析保存失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    /**
     * GROUP_EXPORT：创建投递任务（runAs 内直调 ExportService.create）；
     * execute_now=true 时续调手动触发，触发失败则计划整体标 failed 并附「任务已创建但触发失败」。
     */
    private PlanResultVO executeGroupExport(AgentTaskState state, UserContext ctx) {
        String planId = state.getPlanId();
        try {
            JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
            String groupId = text(rs, "group_id");
            String groupName = text(rs, "group_name");
            String datasourceId = text(rs, "datasource_id");
            String tableName = text(rs, "table_name");
            String targetColumn = text(rs, "target_column");
            String exportName = text(rs, "export_name");
            String exportDesc = text(rs, "export_desc");
            if (StringUtils.isBlank(groupId) || StringUtils.isBlank(datasourceId)
                    || StringUtils.isBlank(tableName) || StringUtils.isBlank(targetColumn)
                    || StringUtils.isBlank(exportName)) {
                return fail(planId, INTENT_GROUP_EXPORT, "缺少必要投递参数（人群/数据源/表/列/任务名），无法创建投递");
            }
            boolean executeNow = rs.path("execute_now").asBoolean(false);

            Map<String, Object> config = new LinkedHashMap<>();
            config.put("group_id", groupId);
            config.put("datasource_id", datasourceId);
            config.put("table_name", tableName);
            config.put("target_column", targetColumn);

            ExportRequest request = new ExportRequest();
            request.setExportName(exportName);
            request.setExportDesc(exportDesc);
            // 1-群组投递，1-数据源投递，1-手动触发（对齐前端 export/create）
            request.setExportType(1);
            request.setExportMode(1);
            request.setExportConfig(JSONUtils.toJsonString(config));
            request.setSchedulerType(1);
            request.setOwner(ctx.getUser().getUserId());

            ExportDTO dto = AgentUserContextSupport.runAs(ctx, () -> exportService.create(request));
            if (dto == null || StringUtils.isBlank(dto.getExportId())) {
                return fail(planId, INTENT_GROUP_EXPORT, "投递任务创建失败，请稍后重试");
            }
            String exportId = dto.getExportId();

            String triggerNote = "";
            if (executeNow) {
                try {
                    TaskInstance instance = AgentUserContextSupport.runAs(ctx,
                            () -> taskExecutionService.executeByRelatedId(exportId, TriggerMode.MANUAL));
                    triggerNote = "，并已触发执行（instanceId="
                            + (instance == null ? "" : StringUtils.defaultString(instance.getInstanceId())) + "）";
                } catch (Exception te) {
                    // 二段执行失败：任务已落库，计划整体标 failed 并附明确提示（不重试创建，避免重复投递任务）
                    log.error("[exec] GROUP_EXPORT 触发执行失败（任务已创建）: planId={}, exportId={}, err={}",
                            planId, exportId, te.getMessage(), te);
                    return fail(planId, INTENT_GROUP_EXPORT, "投递任务已创建（exportId=" + exportId
                            + "）但触发执行失败：" + StringUtils.defaultString(te.getMessage())
                            + "。可在投递管理页手动执行，勿重复创建。");
                }
            }
            return PlanResultVO.builder()
                    .planId(planId)
                    .intent(INTENT_GROUP_EXPORT)
                    .status(AgentTaskState.STATUS_EXECUTED)
                    .success(true)
                    .groupId(groupId)
                    .groupName(groupName)
                    .message("投递任务创建成功：《" + exportName + "》（exportId=" + exportId + "）" + triggerNote)
                    .build();
        } catch (Exception e) {
            log.error("[exec] GROUP_EXPORT 执行失败: planId={}, err={}", planId, e.getMessage(), e);
            return fail(planId, INTENT_GROUP_EXPORT, "投递任务创建失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    /**
     * LABEL_CREATE：数据集字段绑定方式创建标签（固定属性对齐 LabelTools.createLabel，
     * runAs 内直调 LabelService.create；重名等权威校验由 Service 执行期兜底）。
     */
    private PlanResultVO executeLabelCreate(AgentTaskState state, UserContext ctx) {
        String planId = state.getPlanId();
        try {
            JsonNode rs = JSONUtils.parseNode(state.getResolvedSlots());
            String labelName = text(rs, "label_name");
            String entityId = text(rs, "entity_identifier_id");
            String datasetId = text(rs, "dataset_id");
            String fieldName = text(rs, "dataset_field_name");
            JsonNode dt = rs == null ? null : rs.get("label_data_type");
            Integer dataType = dt != null && dt.canConvertToInt() ? dt.asInt() : null;
            if (StringUtils.isBlank(labelName) || StringUtils.isBlank(entityId)
                    || StringUtils.isBlank(datasetId) || StringUtils.isBlank(fieldName) || dataType == null) {
                return fail(planId, INTENT_LABEL_CREATE, "缺少必要参数（标签名/实体/数据集/绑定字段/数据类型），无法创建标签");
            }
            String labelDesc = text(rs, "label_desc");

            LabelRequest request = new LabelRequest();
            request.setLabelName(labelName);
            request.setLabelDesc(labelDesc);
            // 属性标签；分布/组织/加工/时效默认值对齐 LabelTools.createLabel
            request.setLabelType("1");
            request.setLabelDataType(dataType);
            request.setLabelDistType(2);
            request.setLabelOrganizeType(1);
            request.setLabelProduceType(1);
            request.setLabelTimeType(1);
            request.setEntityIdentifierId(entityId);
            request.setSourceType(LabelSourceType.DATASET.getCode());
            request.setDatasetId(datasetId);
            request.setDatasetFieldName(fieldName);
            request.setOwner(ctx.getUser().getUserId());

            Label label = LabelConverter.request2do(request);
            int rows = AgentUserContextSupport.runAs(ctx, () -> labelService.create(label, datasetId, fieldName));
            if (rows <= 0) {
                return fail(planId, INTENT_LABEL_CREATE, "标签创建失败，请稍后重试或联系管理员");
            }
            return PlanResultVO.builder()
                    .planId(planId)
                    .intent(INTENT_LABEL_CREATE)
                    .status(AgentTaskState.STATUS_EXECUTED)
                    .success(true)
                    .message("标签创建成功：《" + labelName + "》（labelId="
                            + StringUtils.defaultString(label.getLabelId()) + "）")
                    .build();
        } catch (Exception e) {
            log.error("[exec] LABEL_CREATE 执行失败: planId={}, err={}", planId, e.getMessage(), e);
            return fail(planId, INTENT_LABEL_CREATE, "标签创建失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    private static PlanResultVO fail(String planId, String intent, String message) {
        return PlanResultVO.builder()
                .planId(planId)
                .intent(intent)
                .status(AgentTaskState.STATUS_FAILED)
                .success(false)
                .message(message)
                .build();
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return StringUtils.isBlank(s) ? null : s.trim();
    }
}
