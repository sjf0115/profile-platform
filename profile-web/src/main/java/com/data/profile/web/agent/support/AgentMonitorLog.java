package com.data.profile.web.agent.support;

import com.data.profile.common.utils.JSONUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 功能：Agent 中间过程监控日志（单行 JSON，独立 logger 名 {@code AGENT_MONITOR}）。
 *
 * <p>定位：补齐「轮次内中间态」的实时观测层，与既有两层观测互补——</p>
 * <ul>
 *   <li>{@code profile_agent_trace} 表：跨轮次结构化审计（intent/slot/plan/approve 相位），供在线指标与回放；</li>
 *   <li>SSE 事件流 {@code collect()}：轮次内事件采集（等价 Hook 拦截点，thinking/tool 增量均经此）；</li>
 *   <li><b>本类</b>：实时单行 JSON 日志（意图识别、槽位抽取/解析、计划、审批、错误分类），
 *       便于 grep/日志平台聚合分析故障（如模型畸形输出、澄清率突增），不依赖 DB 查询。</li>
 * </ul>
 *
 * <p><b>为什么不用 AgentScope Hook？</b>Hook 拦截的是 Agent 内部推理循环，而本系统所有中间事件
 * 已经通过 {@code streamEvents} 的 Flux 事件流暴露（collect 即拦截点），再挂 Hook 会与事件流重复
 * 且耦合框架内部 API；意图/槽位等「路由层」中间态本就在 Agent 之外产生，用显式埋点更直接可控。</p>
 *
 * <p>每行一条 JSON（字段顺序稳定：stage/ts/sessionId/...），绝不抛异常影响主流程。
 * 如需独立文件落盘，在日志配置中为 {@code AGENT_MONITOR} 加 appender 即可（additivity=false）。</p>
 *
 * @author SmartSi
 */
public final class AgentMonitorLog {

    /** 独立 logger 名：日志平台可按名路由/聚合 */
    public static final String LOGGER_NAME = "AGENT_MONITOR";

    private static final Logger MONITOR = LoggerFactory.getLogger(LOGGER_NAME);

    /** 阶段：意图识别 */
    public static final String STAGE_INTENT = "intent";
    /** 阶段：槽位抽取（LLM 结构化输出 + 解析/修复） */
    public static final String STAGE_SLOT_EXTRACT = "slot_extract";
    /** 阶段：槽位确定性解析（名称→ID/算子归一/澄清） */
    public static final String STAGE_SLOT_RESOLVE = "slot_resolve";
    /** 阶段：执行计划生成 */
    public static final String STAGE_PLAN = "plan";
    /** 阶段：计划审批执行 */
    public static final String STAGE_APPROVE = "approve";
    /** 阶段：对话流错误（sanitization 后） */
    public static final String STAGE_ERROR = "error";

    private AgentMonitorLog() {
    }

    /**
     * 输出一条单行 JSON 监控日志。
     *
     * @param stage     阶段标识（见 {@code STAGE_*} 常量）
     * @param sessionId 会话ID（可为 null）
     * @param kvPairs   追加字段（key, value 交替；key 非 String 时取 toString）
     */
    public static void emit(String stage, String sessionId, Object... kvPairs) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", stage);
            m.put("ts", System.currentTimeMillis());
            if (sessionId != null) {
                m.put("sessionId", sessionId);
            }
            if (kvPairs != null) {
                for (int i = 0; i + 1 < kvPairs.length; i += 2) {
                    m.put(String.valueOf(kvPairs[i]), kvPairs[i + 1]);
                }
            }
            MONITOR.info(JSONUtils.toJsonString(m));
        } catch (Exception e) {
            // 监控日志绝不影响主流程
        }
    }
}
