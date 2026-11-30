package com.data.profile.web.agent.exec;

import com.data.profile.common.enums.GroupType;
import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.PlanResultVO;
import com.data.profile.web.agent.rule.ConditionNode;
import com.data.profile.web.agent.support.AgentUserContextSupport;
import com.data.profile.web.agent.tool.GroupTools;
import com.data.profile.web.converter.GroupConverter;
import com.data.profile.web.dto.GroupRequest;
import com.data.profile.web.model.AgentTaskState;
import com.data.profile.web.model.Group;
import com.data.profile.web.model.GroupRule;
import com.data.profile.web.security.UserContext;
import com.data.profile.web.service.GroupService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 功能：确定性执行器 —— 审批通过后，把 {@code AgentTaskState} 中的解析槽位确定性落库。
 *
 * <p>对齐计划 3.3「LLM 退出写关键路径」：本类不含任何 LLM 调用，仅按意图分支执行「已审批」的写操作。
 * 执行依据是持久化在 {@code resolved_slots} 中的真实 ID/归一算子/校验后取值（由 {@code SlotResolver}
 * 产出、{@code GroupWorkflowAgent} 生成计划时定稿），经 {@code GroupTools.buildNestedRule} 无损映射为
 * 平台规则模型后调用现有 {@code GroupService.create} 落库，全程在 {@link AgentUserContextSupport#runAs}
 * 内执行以保证创建人归属与鉴权正确。</p>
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

    @Resource
    private GroupTools groupTools;
    @Resource
    private GroupService groupService;

    /**
     * 执行已审批的计划。
     *
     * @param state 任务态（含 intent 与 resolved_slots JSON）
     * @param ctx   审批请求线程捕获的用户上下文
     * @return 执行结果（executed/failed；不抛异常，失败以 message 返回）
     */
    public PlanResultVO execute(AgentTaskState state, UserContext ctx) {
        String intent = state == null ? null : state.getIntent();
        if (INTENT_GROUP_CREATE.equals(intent)) {
            return executeGroupCreate(state, ctx);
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
                return fail(planId, "解析槽位为空，无法执行创建");
            }
            String entityId = text(rs, "entity_identifier_id");
            String groupName = text(rs, "group_name");
            String groupDesc = text(rs, "group_desc");
            if (StringUtils.isBlank(entityId) || StringUtils.isBlank(groupName)) {
                return fail(planId, "缺少必要参数（圈选实体或人群名称），无法执行创建");
            }
            JsonNode cf = rs.get("condition_filter");
            if (cf == null || !cf.isArray() || cf.size() == 0) {
                return fail(planId, "圈选条件为空，无法创建人群");
            }
            List<ConditionNode> conditions = JSONUtils.toList(cf.toString(), ConditionNode.class);
            if (conditions == null || conditions.isEmpty()) {
                return fail(planId, "圈选条件解析为空，无法创建人群");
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
                return fail(planId, "人群创建失败，请稍后重试或联系管理员");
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
            return fail(planId, "人群创建失败：" + StringUtils.defaultString(e.getMessage()));
        }
    }

    private static PlanResultVO fail(String planId, String message) {
        return PlanResultVO.builder()
                .planId(planId)
                .intent(INTENT_GROUP_CREATE)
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
