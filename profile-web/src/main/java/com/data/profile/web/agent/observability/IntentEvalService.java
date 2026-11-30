package com.data.profile.web.agent.observability;

import com.data.profile.common.utils.JSONUtils;
import com.data.profile.web.agent.dto.IntentEvalReportVO;
import com.data.profile.web.agent.intent.IntentResult;
import com.data.profile.web.agent.intent.IntentType;
import com.data.profile.web.agent.router.IntentRouter;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能：意图分类离线评测服务（Phase 3「离线评测集」）。
 *
 * <p>加载 classpath 下 {@code agent/eval/intent-golden.json} 的 golden 语料（每意图若干条 utterance +
 * 期望 intent），逐条调用 {@link IntentRouter#classify(String)}（<b>纯分类，不写 trace、不产生副作用</b>）
 * 并与期望比对，产出总体准确率、各意图准确率明细与错分样本，作为意图提示词/模型改动的回归质量门。</p>
 *
 * <p>注意：评测会真实调用分类模型（每条一次），属手动触发的离线任务，不在对话主链路。</p>
 *
 * @author SmartSi
 */
@Slf4j
@Service
public class IntentEvalService {

    /** golden 语料 classpath 路径 */
    private static final String GOLDEN_RESOURCE = "agent/eval/intent-golden.json";

    @Resource
    private IntentRouter intentRouter;

    /**
     * 运行意图分类评测。
     *
     * @return 评测报告（golden 缺失/为空时 total=0、accuracy=0，绝不返回 null）
     */
    public IntentEvalReportVO runIntentEval() {
        List<GoldenCase> cases = loadGolden();
        int total = 0;
        int correct = 0;
        Map<String, int[]> perIntentAcc = new LinkedHashMap<>();
        List<IntentEvalReportVO.Miss> misses = new ArrayList<>();

        for (GoldenCase c : cases) {
            if (c == null || StringUtils.isBlank(c.getUtterance())) {
                continue;
            }
            IntentType expectedType = parseExpected(c.getIntent());
            if (expectedType == null) {
                log.warn("[intent-eval] golden 语料 intent 非法，已跳过（请修正评测集）: intent={}, utterance={}",
                        c.getIntent(), c.getUtterance());
                continue;
            }
            String expected = expectedType.name();
            total++;
            int[] acc = perIntentAcc.computeIfAbsent(expected, k -> new int[2]);
            acc[0]++;

            IntentResult result;
            try {
                result = intentRouter.classify(c.getUtterance());
            } catch (Exception e) {
                log.warn("[intent-eval] 分类异常: utterance={}, err={}", c.getUtterance(), e.getMessage());
                result = null;
            }
            String actual = result == null || result.getIntent() == null
                    ? IntentType.FALLBACK.name() : result.getIntent().name();
            double confidence = result == null ? 0.0 : result.getConfidence();

            if (expected.equals(actual)) {
                correct++;
                acc[1]++;
            } else {
                misses.add(IntentEvalReportVO.Miss.builder()
                        .utterance(c.getUtterance())
                        .expected(expected)
                        .actual(actual)
                        .confidence(confidence)
                        .build());
            }
        }

        List<IntentEvalReportVO.IntentStat> perIntent = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : perIntentAcc.entrySet()) {
            int t = entry.getValue()[0];
            int c = entry.getValue()[1];
            perIntent.add(IntentEvalReportVO.IntentStat.builder()
                    .intent(entry.getKey())
                    .total(t)
                    .correct(c)
                    .accuracy(t <= 0 ? 0.0 : (double) c / t)
                    .build());
        }

        IntentEvalReportVO report = IntentEvalReportVO.builder()
                .total(total)
                .correct(correct)
                .accuracy(total <= 0 ? 0.0 : (double) correct / total)
                .perIntent(perIntent)
                .misses(misses)
                .build();
        log.info("[intent-eval] 评测完成: total={}, correct={}, accuracy={}, misses={}",
                total, correct, report.getAccuracy(), misses.size());
        return report;
    }

    /**
     * 严格解析 golden 语料的期望意图：仅接受合法 {@link IntentType} 名（忽略大小写与首尾空白），
     * 非法返回 {@code null}（由调用方跳过并告警）。避免评测集拼写错误经 {@code fromCode} 静默降级为
     * FALLBACK，导致「期望意图」被污染、准确率失真。
     */
    private IntentType parseExpected(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String normalized = raw.trim().toUpperCase();
        for (IntentType type : IntentType.values()) {
            if (type.name().equals(normalized)) {
                return type;
            }
        }
        return null;
    }

    /**
     * 加载 golden 语料；缺失或解析失败返回空列表（评测降级为 total=0，不抛异常）。
     */
    private List<GoldenCase> loadGolden() {
        try {
            ClassPathResource resource = new ClassPathResource(GOLDEN_RESOURCE);
            try (InputStream is = resource.getInputStream()) {
                String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                List<GoldenCase> list = JSONUtils.toList(json, GoldenCase.class);
                return list == null ? new ArrayList<>() : list;
            }
        } catch (Exception e) {
            log.error("[intent-eval] 加载 golden 语料失败: resource={}, err={}", GOLDEN_RESOURCE, e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * golden 语料单条：一句用户话语 + 期望意图名。
     */
    @Data
    public static class GoldenCase {
        /** 用户话语 */
        private String utterance;
        /** 期望意图（IntentType 名，大小写不敏感） */
        private String intent;
    }
}
