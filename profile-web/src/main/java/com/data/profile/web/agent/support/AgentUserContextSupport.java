package com.data.profile.web.agent.support;

import com.data.profile.web.security.UserContext;
import com.data.profile.web.security.UserContextHolder;

import java.util.function.Supplier;

/**
 * 功能：Agent 工具执行期的用户上下文透传支持。
 *
 * <p>AgentScope 的工具方法运行在 Reactor 调度线程，原请求线程的 {@link UserContextHolder}
 * ThreadLocal 会丢失。控制器在请求线程捕获 {@link UserContext} 并写入
 * {@code RuntimeContext}，框架再把它注入到工具方法的 {@code UserContext} 形参；
 * 工具执行时用本类在 try/finally 中重建并清理 ThreadLocal，确保 Service 层的
 * 创建人归属与鉴权正确。</p>
 *
 * @author SmartSi
 */
public final class AgentUserContextSupport {

    private AgentUserContextSupport() {
    }

    /**
     * 在指定用户上下文中执行动作，执行完毕（含异常）后清理 ThreadLocal。
     *
     * @param userContext 由 RuntimeContext 注入的用户上下文
     * @param action      业务动作
     * @param <T>         返回类型
     * @return 业务动作返回值
     */
    public static <T> T runAs(UserContext userContext, Supplier<T> action) {
        if (userContext == null || userContext.getUser() == null) {
            throw new IllegalStateException("缺少用户上下文，请先登录后再使用 AI 助手");
        }
        UserContextHolder.setUserContext(userContext);
        try {
            return action.get();
        } finally {
            UserContextHolder.clear();
        }
    }

    /**
     * 无返回值版本。
     */
    public static void runAs(UserContext userContext, Runnable action) {
        runAs(userContext, () -> {
            action.run();
            return null;
        });
    }
}
