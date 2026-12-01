package com.data.profile.web.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 功能：AI 助手配置项，绑定 application.yml 中 {@code agent.*} 前缀。
 *
 * <p>提供模型（DashScope/Qwen）、流式开关、ReAct 迭代上限、会话记忆窗口等参数。
 * {@code apiKey} 建议留空，由环境变量 {@code DASHSCOPE_API_KEY} 注入，避免硬编码入库。</p>
 *
 * @author SmartSi
 */
@Component
@ConfigurationProperties(prefix = "agent")
public class AgentProperties {

    /** 是否启用 AI 助手 */
    private boolean enabled = true;

    /** DashScope API Key，为空时回退环境变量 DASHSCOPE_API_KEY */
    private String apiKey;

    /** 模型名称兜底默认值（仅当配置完全缺失时生效）；实际以 application.yml 的
     *  agent.model-name 或环境变量 DASHSCOPE_MODEL_NAME 为准 */
    private String modelName = "qwen3.8-max-0902";

    /** 自定义 base url（可选） */
    private String baseUrl;

    /** 是否开启流式输出 */
    private boolean stream = true;

    /** ReAct 最大迭代轮次 */
    private int maxIters = 10;

    /** 单会话保留的最大历史消息条数 */
    private int maxHistoryMessages = 40;

    /** 是否开启意图路由 shadow 模式（Phase 0：异步分类仅写 trace/日志，不改变现有对话行为） */
    private boolean routerShadowEnabled = true;

    /** 意图路由置信度阈值：低于该值判定 lowConfidence，路由层据此走澄清/兜底 */
    private double routerConfidenceThreshold = 0.6;

    /** 是否开启意图路由正式分发（Phase 1：分类后按意图分发到专家 Agent）。
     *  开启后 shadow 异步分类自动让位，避免同一轮重复调用分类模型。 */
    private boolean routerLiveEnabled = true;

    /** 写操作每日配额上限（每用户每意图 24h 内 executed 次数上限）；<=0 表示不限。Phase 3 守卫。 */
    private int maxWriteExecutionsPerDay = 50;

    /** 上下文 token 预算（近似）：超出后从最旧历史消息开始裁剪，始终保留最后一条用户消息。<=0 表示不裁剪。 */
    private int maxContextTokens = 12000;

    /** 是否开启对话 Agent 的思考模式（DashScope enable_thinking）：开启后 SSE 下发 thinking 事件、
     *  前端展示 DeepSeek 式可折叠思考块。仅作用于对话 Agent 专用模型 Bean，
     *  意图路由/槽位抽取等结构化输出调用不受影响。 */
    private boolean enableThinking = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public int getMaxIters() {
        return maxIters;
    }

    public void setMaxIters(int maxIters) {
        this.maxIters = maxIters;
    }

    public int getMaxHistoryMessages() {
        return maxHistoryMessages;
    }

    public void setMaxHistoryMessages(int maxHistoryMessages) {
        this.maxHistoryMessages = maxHistoryMessages;
    }

    public boolean isRouterShadowEnabled() {
        return routerShadowEnabled;
    }

    public void setRouterShadowEnabled(boolean routerShadowEnabled) {
        this.routerShadowEnabled = routerShadowEnabled;
    }

    public double getRouterConfidenceThreshold() {
        return routerConfidenceThreshold;
    }

    public void setRouterConfidenceThreshold(double routerConfidenceThreshold) {
        this.routerConfidenceThreshold = routerConfidenceThreshold;
    }

    public boolean isRouterLiveEnabled() {
        return routerLiveEnabled;
    }

    public void setRouterLiveEnabled(boolean routerLiveEnabled) {
        this.routerLiveEnabled = routerLiveEnabled;
    }

    public int getMaxWriteExecutionsPerDay() {
        return maxWriteExecutionsPerDay;
    }

    public void setMaxWriteExecutionsPerDay(int maxWriteExecutionsPerDay) {
        this.maxWriteExecutionsPerDay = maxWriteExecutionsPerDay;
    }

    public int getMaxContextTokens() {
        return maxContextTokens;
    }

    public void setMaxContextTokens(int maxContextTokens) {
        this.maxContextTokens = maxContextTokens;
    }

    public boolean isEnableThinking() {
        return enableThinking;
    }

    public void setEnableThinking(boolean enableThinking) {
        this.enableThinking = enableThinking;
    }
}
