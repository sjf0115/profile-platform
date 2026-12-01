package com.data.profile.web.agent.support;

import org.apache.commons.lang3.StringUtils;

import java.util.Locale;
import java.util.UUID;

/**
 * 功能：AI 助手错误信息映射器（信任边界处的错误 sanitization）。
 *
 * <p>业界通行做法（OWASP 错误处理规范 / 云厂商错误码设计 / 主流 LLM 对话产品）：原始错误
 * （模型厂商 HTTP dump、SSE event 流、stack trace、request_id、帮助链接等）<b>不得跨越信任边界</b>
 * 直达前端——服务端用 {@code log.error} 记录完整细节（含反馈码便于检索），前端只收到
 * 「分类化、可行动」的友好文案：</p>
 * <ul>
 *   <li>业务友好文案（如「当前会话正在回复中」）原样透传，不二次包装；</li>
 *   <li>技术性错误沿 cause 链聚合关键词后归类（限流/认证/参数/内容安全/超时/网络/服务端），
 *       映射为统一可行动文案并附反馈码，供用户报障时引用；</li>
 *   <li>归类失败一律兜底通用文案，绝不回传原始文本。</li>
 * </ul>
 *
 * @author SmartSi
 */
public final class AgentErrorMapper {

    /** 错误分类（日志/监控聚合用，不下发前端） */
    public static final String CAT_BUSINESS = "business";
    public static final String CAT_RATE_LIMIT = "rate_limit";
    public static final String CAT_AUTH = "auth";
    public static final String CAT_SAFETY = "content_safety";
    public static final String CAT_TIMEOUT = "timeout";
    public static final String CAT_BAD_REQUEST = "bad_request";
    public static final String CAT_NETWORK = "network";
    public static final String CAT_SERVER = "server";
    public static final String CAT_UNKNOWN = "unknown";

    /** cause 链聚合长度上限（防超长 dump 撑爆日志行） */
    private static final int RAW_MAX_LEN = 2000;

    private AgentErrorMapper() {
    }

    /**
     * 生成 8 位 hex 反馈码：随友好文案下发用户，服务端日志同值记录便于检索关联。
     */
    public static String newRef() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    /**
     * 面向用户的错误文案：业务友好文案透传；技术性错误按分类映射并附反馈码。
     *
     * @param err 原始异常（可为 null）
     * @param ref {@link #newRef()} 生成的反馈码
     */
    public static String toUserMessage(Throwable err, String ref) {
        String top = err == null ? null : StringUtils.trimToNull(err.getMessage());
        if (top != null && isBusinessFriendly(top)) {
            return top;
        }
        return friendlyOf(category(err)) + "（反馈码 " + ref + "）";
    }

    /**
     * 错误分类：业务透传白名单优先，其余沿 cause 链聚合关键词匹配。
     */
    public static String category(Throwable err) {
        String top = err == null ? null : StringUtils.trimToNull(err.getMessage());
        if (top != null && isBusinessFriendly(top)) {
            return CAT_BUSINESS;
        }
        String s = rawMessage(err).toLowerCase(Locale.ROOT);
        if (containsAny(s, "429", "throttling", "rate limit", "ratelimit", "too many requests")) {
            return CAT_RATE_LIMIT;
        }
        if (containsAny(s, "401", "403", "unauthorized", "forbidden", "accessdenied",
                "invalidapikey", "freetier", "api key", "apikey")) {
            return CAT_AUTH;
        }
        if (containsAny(s, "datainspection", "content policy", "content_filter", "sensitive", "inappropriate")) {
            return CAT_SAFETY;
        }
        if (containsAny(s, "timeout", "timed out", "time out")) {
            return CAT_TIMEOUT;
        }
        if (containsAny(s, "400", "invalidparameter", "invalidrequest", "invalid parameter",
                "invalid request", "url error", "bad request")) {
            return CAT_BAD_REQUEST;
        }
        if (containsAny(s, "http/2", "goaway", "connection", "socket", "broken pipe", "reset", "eof")) {
            return CAT_NETWORK;
        }
        if (containsAny(s, "500", "502", "503", "504", "internalerror", "internal error",
                "serviceunavailable", "service unavailable")) {
            return CAT_SERVER;
        }
        return CAT_UNKNOWN;
    }

    /**
     * 分类对应的友好文案（可行动：告知用户下一步该做什么）。
     */
    private static String friendlyOf(String category) {
        switch (category) {
            case CAT_RATE_LIMIT:
                return "当前请求过于频繁或模型服务限流，请稍后再试";
            case CAT_AUTH:
                return "模型服务认证或额度异常，请联系管理员检查配置";
            case CAT_SAFETY:
                return "请求内容可能触发安全策略，请调整后重试";
            case CAT_TIMEOUT:
                return "模型服务响应超时，请稍后重试";
            case CAT_BAD_REQUEST:
                return "本轮请求未被模型服务接受，请调整表述后重试";
            case CAT_NETWORK:
                return "网络连接不稳定导致对话中断，请稍后重试";
            case CAT_SERVER:
                return "模型服务暂时不可用，请稍后重试";
            default:
                return "对话处理失败，请稍后重试；如持续出现请联系管理员";
        }
    }

    /**
     * 是否业务友好文案（可直接透传给用户）：含中文且不含任何技术性标记
     * （HTTP/status/event 流/JSON/异常类名/request_id 等）。
     */
    private static boolean isBusinessFriendly(String message) {
        if (!message.matches(".*[\\u4e00-\\u9fa5].*")) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return !containsAny(lower, "http", "status", "event:", "data:", "{", "}",
                "exception", "request_id", "error", "code:", "com.", "org.");
    }

    /**
     * 沿 cause 链聚合全部异常消息（日志与关键词匹配用），截断防超长。
     */
    private static String rawMessage(Throwable err) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = err;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (StringUtils.isNotBlank(cur.getMessage())) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(cur.getMessage());
            }
            cur = cur.getCause();
        }
        if (sb.length() == 0) {
            return err == null ? "" : StringUtils.defaultString(err.getClass().getSimpleName());
        }
        return sb.length() > RAW_MAX_LEN ? sb.substring(0, RAW_MAX_LEN) : sb.toString();
    }

    private static boolean containsAny(String text, String... keys) {
        for (String key : keys) {
            if (text.contains(key)) {
                return true;
            }
        }
        return false;
    }
}
