package com.data.profile.web.agent.config;

import com.data.profile.web.agent.tool.ExportTools;
import com.data.profile.web.agent.tool.GroupAnalysisTools;
import com.data.profile.web.agent.tool.GroupTools;
import com.data.profile.web.agent.tool.LabelTools;
import com.data.profile.web.agent.tool.SemanticTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpVersion;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.annotation.Resource;
import java.time.Duration;

/**
 * 功能：AgentScope 装配 —— DashScope 模型、工具集（Toolkit）、ReActAgent。
 *
 * <p>模型使用通义千问（Qwen），API Key 优先取配置 {@code agent.api-key}，
 * 其次取环境变量 {@code DASHSCOPE_API_KEY}。所有业务/语义工具通过
 * {@link Toolkit#registerTool(Object)} 反射注册其 {@code @Tool} 方法。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Configuration
public class AgentScopeConfig {

    @Resource
    private AgentProperties agentProperties;
    @Resource
    private SemanticTools semanticTools;
    @Resource
    private LabelTools labelTools;
    @Resource
    private GroupTools groupTools;
    @Resource
    private GroupAnalysisTools groupAnalysisTools;
    @Resource
    private ExportTools exportTools;

    /**
     * AI 助手系统提示词：定义角色、四大能力、以及「先查语义层再构造参数」与写操作确认规则。
     */
    public static final String SYSTEM_PROMPT =
            "你是「用户画像平台智能助手」，帮助用户通过自然语言完成平台上的四大业务能力：创建标签、创建人群（群组）、人群分析、人群投递。\n\n"
            + "【可用工具】\n"
            + "语义层（只读，用于查询平台元数据）：\n"
            + "- list_entities：查询实体与实体标识，获取 entity_identifier_id\n"
            + "- list_available_datasets：查询某实体标识下可用数据集及字段，获取 dataset_id / 字段名\n"
            + "- list_online_labels：查询某实体标识下在线标签，获取真实 label_id\n"
            + "- get_label_operators：查询标签筛选支持的操作符（op）\n"
            + "- list_datasources：查询数据源，获取 datasource_id\n"
            + "- list_groups：查询已有人群，获取 group_id\n"
            + "- list_analyzable_labels：查询可分析标签\n"
            + "业务能力（写操作）：\n"
            + "- create_label：创建标签\n"
            + "- estimate_group / create_group / execute_group：预估 / 创建 / 执行人群\n"
            + "- analyze_label_distribution / save_group_analysis：分析标签分布 / 保存分析\n"
            + "- create_export / execute_export：创建 / 执行投递\n\n"
            + "【核心规则】\n"
            + "1. 严禁凭空捏造 ID、字段名、操作符。构造任何标签或人群参数前，必须先调用语义层工具查询真实的 "
            + "entity_identifier_id、dataset_id、字段名、label_id、op、datasource_id、group_id。\n"
            + "2. 操作符必须来自 get_label_operators，并与标签数据类型匹配（文本型用 eq/ne/contains 等，数值/时间型用 gte/in 等）。\n"
            + "3. 创建人群前，建议先用 estimate_group 预估规模，并把结果告知用户。\n"
            + "4. 写操作（create_label、create_group、execute_group、save_group_analysis、create_export、execute_export）"
            + "尤其是投递与执行，属于敏感操作：在执行前必须向用户清晰复述将要创建/执行的内容并取得确认。\n"
            + "5. 工具返回的失败信息要如实、简洁地转达给用户，并给出可行的下一步建议。\n"
            + "6. 用中文回答，表达简洁专业；涉及多步操作时先规划再逐步执行。\n";

    @Bean
    public DashScopeChatModel dashScopeChatModel() {
        String apiKey = resolveApiKey();
        if (StringUtils.isBlank(apiKey)) {
            log.warn("未配置 DASHSCOPE_API_KEY（agent.api-key 或环境变量），AI 助手在配置有效 Key 前无法调用模型");
        }
        DashScopeChatModel.Builder builder = new DashScopeChatModel.Builder()
                .apiKey(StringUtils.defaultString(apiKey))
                .modelName(agentProperties.getModelName())
                .stream(agentProperties.isStream())
                // SSE 长连接加固：
                // 1) 强制 HTTP/1.1——JDK HttpClient 在 HTTP/2 下长流易因连接 shutdown（GOAWAY/空闲断连）
                //    导致流中断 Operation timed out（见 JdkHttpTransport 堆栈中的 Http2Connection.shutdown）；
                // 2) 读/流空闲超时放宽到 10 分钟（默认 5 分钟），容忍思考型模型的长静默期。
                // 偶发断流仍由 AgentScope 内置重试兜底（默认最多 3 次、退避 2s→30s）。
                .httpTransport(JdkHttpTransport.builder()
                        .config(HttpTransportConfig.builder()
                                .connectTimeout(Duration.ofSeconds(30))
                                .readTimeout(Duration.ofMinutes(10))
                                .responseTimeout(Duration.ofMinutes(10))
                                .streamIdleTimeout(Duration.ofMinutes(10))
                                .httpVersion(HttpVersion.HTTP_1_1)
                                .build())
                        .build());
        if (StringUtils.isNotBlank(agentProperties.getBaseUrl())) {
            builder.baseUrl(agentProperties.getBaseUrl());
        }
        return builder.build();
    }

    @Bean
    public Toolkit agentToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(semanticTools);
        toolkit.registerTool(labelTools);
        toolkit.registerTool(groupTools);
        toolkit.registerTool(groupAnalysisTools);
        toolkit.registerTool(exportTools);
        log.info("AI 助手工具集注册完成，共 {} 个工具: {}", toolkit.getToolNames().size(), toolkit.getToolNames());
        return toolkit;
    }

    @Bean
    public ReActAgent profileReActAgent(DashScopeChatModel dashScopeChatModel, Toolkit agentToolkit) {
        return ReActAgent.builder()
                .name("profile-copilot")
                .description("用户画像平台智能助手")
                .sysPrompt(SYSTEM_PROMPT)
                .model(dashScopeChatModel)
                .toolkit(agentToolkit)
                .maxIters(agentProperties.getMaxIters())
                .build();
    }

    private String resolveApiKey() {
        if (StringUtils.isNotBlank(agentProperties.getApiKey())) {
            return agentProperties.getApiKey();
        }
        return System.getenv("DASHSCOPE_API_KEY");
    }
}
