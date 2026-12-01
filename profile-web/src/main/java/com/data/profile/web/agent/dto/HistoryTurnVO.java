package com.data.profile.web.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 功能：AI 助手历史会话单轮消息（回放用）。
 *
 * <p>assistant 轮次携带工具调用轨迹 {@link ToolStep}，与流式对话期间前端展示的工具步骤结构一致，
 * 回放时无需二次转换。该结构同时作为 trace 字段 JSON 的序列化载体。</p>
 *
 * @author SmartSi
 */
@Data
public class HistoryTurnVO {
    /** 消息角色：user/assistant */
    private String role;
    /** 消息正文 */
    private String content;
    /** 助手消息状态：ok-正常, stopped-用户中断, error-失败 */
    private String status;
    /** 消息序号（编辑历史消息后截断重发用） */
    private Integer turnNo;
    /** 工具调用步骤（assistant 轮次） */
    private List<ToolStep> tools;
    /** 模型思考过程全文（assistant 轮次；思考模式开启时落盘，回放渲染为可折叠思考块） */
    private String thinking;
    /** 思考累计耗时（毫秒）：本轮各 ThinkingBlock 实际时长之和，不含中间工具执行耗时 */
    private Long thinkMs;

    /**
     * trace 列序列化包装对象（新数据统一对象格式）。
     *
     * <p>历史存量数据为裸 ToolStep JSON 数组，读取时按首字符 {@code [} 兼容解析。</p>
     */
    @Data
    public static class TracePayload {
        /** 工具调用步骤 */
        private List<ToolStep> tools;
        /** 模型思考过程全文 */
        private String thinking;
        /** 思考累计耗时（毫秒） */
        private Long thinkMs;
    }

    /**
     * 工具调用步骤。
     */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class ToolStep {
        /** 工具名 */
        private String name;
        /** 状态：running-调用中（仅流式期间），success-成功，error-失败 */
        private String state;
        /** 入参摘要（审计用，截断；前端回放不展示） */
        private String args;

        public ToolStep(String name, String state) {
            this.name = name;
            this.state = state;
        }
    }
}
