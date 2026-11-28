package com.graphbuilder.server.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 当前请求的读取口，对应 Node 侧挂在 {@code req} 上的那两个字段
 * （{@code req.requestId} 与 {@code server.js} 里的 {@code startedAt}）。
 *
 * <p>为什么走 {@link RequestContextHolder} 而不是给每个方法加 {@code HttpServletRequest} 形参：
 * Node 的 {@code requestId} 是<b>顺着 req 对象流下去</b>的，路由深处随手就能取；Java 侧要在
 * 服务层拿到它，要么把形参一路穿透（污染十几个与日志无关的签名，端点测试还得凭空造 request），
 * 要么从 Spring 的请求上下文里取。这里选后者，并把「取不到」显式折成 {@code null} /
 * {@code 0}——脱离 MVC 的直接调用（对拍 harness、单测）本来就没有请求 id，
 * 而 {@code AppLog.Fields.putIfPresent} 会把 null 键整个丢掉，正好对上 Node 的
 * {@code req.requestId === undefined}。
 */
public final class RequestContexts {

    private RequestContexts() {
    }

    /** 当前请求；脱离 MVC 时返回 {@code null}。 */
    public static HttpServletRequest current() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    /** {@link RequestLogFilter} 写入的请求 id；取不到返回 {@code null}。 */
    public static String requestId() {
        HttpServletRequest request = current();
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(RequestLogFilter.REQUEST_ID_ATTRIBUTE);
        return value == null ? null : String.valueOf(value);
    }

    /** 本次请求已耗费的毫秒数；取不到开始时刻时返回 {@code 0}。 */
    public static long elapsedMs() {
        HttpServletRequest request = current();
        if (request == null) {
            return 0L;
        }
        Object value = request.getAttribute(RequestLogFilter.STARTED_AT_ATTRIBUTE);
        if (!(value instanceof Number startedAt)) {
            return 0L;
        }
        long at = startedAt.longValue();
        return at == 0L ? 0L : System.currentTimeMillis() - at;
    }
}
