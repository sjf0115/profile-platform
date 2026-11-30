package com.data.profile.web.agent.controller;

import com.data.profile.web.agent.dto.AgentMetricsVO;
import com.data.profile.web.agent.dto.IntentEvalReportVO;
import com.data.profile.web.agent.observability.AgentMetricsService;
import com.data.profile.web.agent.observability.IntentEvalService;
import com.data.profile.web.annotation.RequiresPermission;
import com.data.profile.web.vo.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 功能：AI 助手运营/评测接口（Phase 3「在线指标 + 离线评测」出口）。
 *
 * <p>面向运营与质量守门，提供两个只读/手动触发端点：
 * <ul>
 *   <li>{@code GET /agent/ops/metrics?days=7}：指定时间窗口内的在线指标
 *       （澄清率/审批拒绝率/错误率/fallback 率 + 意图分布 + 任务态分布）；</li>
 *   <li>{@code POST /agent/ops/eval/intent}：手动触发意图分类离线评测，逐条真实调用分类模型
 *       比对 golden 语料，返回总体/各意图准确率与错分样本。</li>
 * </ul>
 * 受全局认证拦截器保护，不改动对话主链路。</p>
 *
 * @author SmartSi
 */
@Slf4j
@RestController
@RequestMapping(value = "/agent/ops", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentOpsController {

    @Resource
    private AgentMetricsService agentMetricsService;
    @Resource
    private IntentEvalService intentEvalService;

    /**
     * 在线运营指标（默认统计最近 7 天，上限 90 天）。运营/质量守门用，需 {@code agent:ops} 权限。
     */
    @RequiresPermission(code = "agent:ops", name = "AI助手-运营")
    @GetMapping("/metrics")
    public Response<AgentMetricsVO> metrics(@RequestParam(required = false, defaultValue = "7") int days) {
        return Response.success(agentMetricsService.metrics(days));
    }

    /**
     * 手动触发意图分类离线评测（会逐条真实调用分类模型，属高成本离线任务）。
     * 需 {@code agent:ops} 权限，避免任意登录用户反复触发导致 token 成本失控。
     */
    @RequiresPermission(code = "agent:ops", name = "AI助手-运营")
    @PostMapping("/eval/intent")
    public Response<IntentEvalReportVO> evalIntent() {
        IntentEvalReportVO report = intentEvalService.runIntentEval();
        log.info("[ops] 意图评测触发完成: total={}, accuracy={}", report.getTotal(), report.getAccuracy());
        return Response.success(report);
    }
}
