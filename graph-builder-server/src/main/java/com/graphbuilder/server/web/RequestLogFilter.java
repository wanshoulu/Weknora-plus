package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.service.DeployService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * 每发请求一行访问日志，对应 Node 侧 {@code server.js} 里 {@code http.createServer} 回调的
 * 开头那段（{@code requestId} + {@code res.on('finish'/'close')}）。
 *
 * <h2>请求 id 串起前后端</h2>
 * 优先透传上游（nginx / 网关）的 {@code X-Request-Id}，没有才自造一个
 * （{@code 'req-' + startedAt.toString(36) + '-' + Math.random().toString(36).slice(2,6)}）。
 * id 同时写回响应头、挂进 request attribute，于是
 * {@link OrgGraphRequestLogs} 记的失败行、{@code web/src/utils/logger.ts} 打的前端行
 * 都能凭它跟这一行对上。
 *
 * <h2>四条出口，级别各不相同</h2>
 * 判据是<b>短路</b>的（与 Node 的连续 {@code return} 一致）：
 * {@code status>=500} → error；{@code >=400} → warn；{@code durationMs>=slowRequestMs} → warn
 * （慢请求往往就是用户感知到的「卡住」，排障优先看这条）；健康检查与非 {@code /api/} 路径 → debug
 * （避免刷屏，{@code LOG_LEVEL=debug} 时可见）；其余 → info。
 *
 * <h2>同步异常兜底</h2>
 * Node 侧以前同步异常会冒泡成 {@code uncaughtException} 直接把进程打死；现在至少留下
 * {@code requestId} + stack，并回一个带 {@code requestId} 的 500，让用户能报出可追查的 id。
 */
public class RequestLogFilter extends OncePerRequestFilter {

    /** 请求 id 的头名（读入与写回同名，便于网关侧原样透传）。 */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    /** request attribute：本次请求的 id，供下游（异常处理器等）取用。 */
    public static final String REQUEST_ID_ATTRIBUTE = "graphbuilder.requestId";

    /** request attribute：本次请求的开始时刻（epoch 毫秒）。 */
    public static final String STARTED_AT_ATTRIBUTE = "graphbuilder.startedAt";

    /** 同步异常兜底时那个 500 体的 {@code error} 字段（逐字对齐 Node）。 */
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private static final AppLogger LOG = AppLog.createLogger("http");

    private final long slowRequestMs;
    private final LongSupplier clock;
    private final DoubleSupplier random;

    public RequestLogFilter(GraphBuilderProperties properties) {
        this(properties == null ? 5000L : properties.getSlowRequestMs(),
                System::currentTimeMillis, Math::random);
    }

    /** 时钟与随机数都可注入：对拍要求 {@code requestId} 可复算。 */
    public RequestLogFilter(long slowRequestMs, LongSupplier clock, DoubleSupplier random) {
        this.slowRequestMs = slowRequestMs;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.random = random == null ? Math::random : random;
    }

    /** 启动自检：把生效的级别与慢请求阈值各打一行，避免「配了却没生效」查半天。 */
    @Override
    protected void initFilterBean() {
        LOG.info("日志配置生效", AppLog.fields()
                .put("logLevel", AppLog.currentLevel())
                .put("slowRequestMs", slowRequestMs)
                .build());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startedAt = clock.getAsLong();
        String requestId = requestIdOf(request, startedAt);
        request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
        request.setAttribute(STARTED_AT_ATTRIBUTE, startedAt);
        response.setHeader(REQUEST_ID_HEADER, requestId);
        String path = pathOf(request);
        try {
            chain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException error) {
            LOG.error("请求处理异常", AppLog.fields()
                    .put("requestId", requestId)
                    .put("method", request.getMethod())
                    .put("path", path)
                    .error("error", error)
                    .build());
            if (!response.isCommitted()) {
                sendInternalError(response, requestId);
            }
        } finally {
            // finish = 正常写完；close = 连接被客户端中断（此时没有 finish），两者都留痕。
            // Servlet 侧没有这两个事件，统一在 finally 里记一次（等价于 Node 的 logged 幂等门禁）。
            logCompletion(request, response, requestId, path, startedAt);
        }
    }

    /** {@code String(req.headers['x-request-id'] || '').trim() || 自造}。 */
    private String requestIdOf(HttpServletRequest request, long startedAt) {
        String header = request.getHeader(REQUEST_ID_HEADER);
        String trimmed = header == null ? "" : header.trim();
        if (!trimmed.isEmpty()) {
            return trimmed;
        }
        return "req-" + Long.toString(startedAt, 36) + "-" + DeployService.randomSuffix(random.getAsDouble());
    }

    /** Node 的 {@code req.pathname || req.url || '-'}（不含 query）。 */
    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || uri.isEmpty()) {
            String url = request.getQueryString() == null ? null : request.getQueryString();
            return url == null || url.isEmpty() ? "-" : url;
        }
        return uri;
    }

    private void logCompletion(HttpServletRequest request, HttpServletResponse response,
                               String requestId, String path, long startedAt) {
        long durationMs = clock.getAsLong() - startedAt;
        int status = response.getStatus();
        ObjectNode meta = AppLog.fields()
                .put("requestId", requestId)
                .put("method", request.getMethod())
                .put("path", path)
                .put("status", status)
                .put("durationMs", durationMs)
                // res.writableFinished 的 Servlet 等价物：响应已提交即视为写完了
                .put("completed", response.isCommitted())
                .build();
        if (status >= 500) {
            LOG.error("请求处理失败", meta);
            return;
        }
        if (status >= 400) {
            LOG.warn("请求返回错误状态", meta);
            return;
        }
        if (durationMs >= slowRequestMs) {
            LOG.warn("慢请求", meta);
            return;
        }
        // 健康检查/静态资源成功请求默认不进 info，避免刷屏（排障时 LOG_LEVEL=debug 可见）
        if ("/healthz".equals(path) || "/api/health".equals(path) || !path.startsWith("/api/")) {
            LOG.debug("请求完成", meta);
            return;
        }
        LOG.info("请求完成", meta);
    }

    /** {@code sendJson(res, 500, {ok:false, error:'INTERNAL_ERROR', requestId})}。 */
    private static void sendInternalError(HttpServletResponse response, String requestId) throws IOException {
        ObjectNode body = Json.obj();
        body.put("ok", false);
        body.put("error", INTERNAL_ERROR);
        body.put("requestId", requestId);
        response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(Json.stringify(body).getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }
}
