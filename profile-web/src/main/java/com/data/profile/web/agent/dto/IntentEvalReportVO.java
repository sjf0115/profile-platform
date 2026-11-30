package com.data.profile.web.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 功能：意图分类离线评测报告（Phase 3「离线评测集」出口 VO）。
 *
 * <p>由 {@code IntentEvalService} 加载 {@code resources/agent/eval/intent-golden.json} 的 golden
 * 语料（每意图若干条 utterance + 期望 intent），逐条调用 {@code IntentRouter.classify} 比对得到。
 * 报告含总体准确率、各意图准确率明细与错分样本，用于回归意图模型/提示词改动的质量守门。</p>
 *
 * @author SmartSi
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class IntentEvalReportVO {

    /** 参评样本总数 */
    private int total;

    /** 分类正确数 */
    private int correct;

    /** 总体准确率 = correct / total */
    private double accuracy;

    /** 各意图准确率明细 */
    @Builder.Default
    private List<IntentStat> perIntent = new ArrayList<>();

    /** 错分样本（expected != actual），便于定位提示词/枚举盲区 */
    @Builder.Default
    private List<Miss> misses = new ArrayList<>();

    /**
     * 单意图评测统计。
     */
    @Data
    @Builder
    @AllArgsConstructor
    @NoArgsConstructor
    public static class IntentStat {
        /** 期望意图名（IntentType 名） */
        private String intent;
        /** 该意图样本数 */
        private int total;
        /** 该意图分类正确数 */
        private int correct;
        /** 该意图准确率 */
        private double accuracy;
    }

    /**
     * 单条错分样本。
     */
    @Data
    @Builder
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Miss {
        /** 原始语料 */
        private String utterance;
        /** 期望意图 */
        private String expected;
        /** 实际分类意图 */
        private String actual;
        /** 实际分类置信度 */
        private double confidence;
    }
}
