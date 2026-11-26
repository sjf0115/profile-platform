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
}
