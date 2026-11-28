package com.graphbuilder.server.web;

import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;

/**
 * org-graph 路由的「一发请求一行」失败日志，对应 Node 侧
 * {@code routes/org-graph.js} 里 {@code execute().catch(...)} 那段。
 *
 * <p>抽成独立类而不是塞进 {@link GlobalExceptionHandler}，理由有两个：
 * <ul>
 *   <li>Node 那条 catch <b>只包 org-graph 路由</b>，而 {@code GlobalExceptionHandler} 是全局的
 *       ——于是这里用 {@link #PATH_PREFIX} 做门禁，别的路由不进这条日志；</li>
 *   <li>对拍要能收集整行：{@code extract-routes-golden.json} 的 {@code logs} 数组里
 *       {@code org-graph 请求失败} 是逐字比对的，测试需要一个带收集 sink 的 {@link AppLogger}
 *       走同一段渲染代码。</li>
 * </ul>
 *
 * <p><b>5xx 与 4xx 分开</b>：5xx 是真正的服务端故障，记 {@code error} 并带 stack；
 * 4xx 多为参数/门禁拒绝，属预期，只记一行 {@code warn}（不带 stack，避免刷屏）。
 */
public final class OrgGraphRequestLogs {

    /** Node 的 {@code handleOrgGraphRequest} 只管这个前缀。 */
    public static final String PATH_PREFIX = "/api/org-graph/";

    /** {@code error.code || 'ORG_GRAPH_ERROR'}。 */
    public static final String DEFAULT_CODE = "ORG_GRAPH_ERROR";

    private static final AppLogger DEFAULT = AppLog.createLogger("org-graph");

    private OrgGraphRequestLogs() {
    }

    /** 生产装配用的 logger（走 {@link AppLog} 的全局输出端）。 */
    public static AppLogger logger() {
        return DEFAULT;
    }

    /** 该路径是否归 org-graph 管。 */
    public static boolean covers(String path) {
        return path != null && path.startsWith(PATH_PREFIX);
    }

    /** 走默认 logger 的便捷重载。 */
    public static void failure(String requestId, String method, String path, String asset,
                               int status, String code, long durationMs, String message, Throwable error) {
        failure(DEFAULT, requestId, method, path, asset, status, code, durationMs, message, error);
    }

    /**
     * 记一发失败请求。上下文键序即 Node 的对象字面量顺序：
     * {@code requestId, method, path, asset, status, code, durationMs, message[, stack]}。
     *
     * @param requestId 为空时<b>整个键都不写</b>（Node 的对拍生成器不经过 HTTP 层，
     *                  {@code req.requestId} 是 {@code undefined}，被 {@code JSON.stringify} 丢掉）
     */
    public static void failure(AppLogger log, String requestId, String method, String path, String asset,
                               int status, String code, long durationMs, String message, Throwable error) {
        AppLog.Fields fields = AppLog.fields()
                .putIfPresent("requestId", emptyToNull(requestId))
                .put("method", method)
                .put("path", path)
                .put("asset", asset == null ? "" : asset)
                .put("status", status)
                .put("code", code == null || code.isEmpty() ? DEFAULT_CODE : code)
                .put("durationMs", durationMs)
                .put("message", message);
        if (status >= 500) {
            fields.put("stack", AppLog.stackTrace(error));
            log.error("org-graph 请求失败", fields.build());
            return;
        }
        log.warn("org-graph 请求被拒绝", fields.build());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
