package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.service.DeployService;
import jakarta.servlet.GenericServlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockFilterConfig;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RequestLogFilter} 与 {@link RequestContexts} 的行为测试，逐条对齐 {@code server.js}
 * 里 {@code http.createServer} 回调的开头那段。
 *
 * <p><b>为什么值得单独钉</b>：这个过滤器是「前后端日志凭 {@code X-Request-Id} 串成一条链」的
 * 唯一生产者，而它的四条出口是<b>短路</b>的——判序一改，500 就会退化成「慢请求」、
 * 4xx 就会退化成「请求完成」，级别错了在日志里几乎看不出来（行还是那一行）。
 * 时钟与随机数都从构造器注入，于是 {@code requestId} 与 {@code durationMs} 都可复算。
 *
 * <p>⚠ {@code AppLog} 的运行时是<b>进程级静态</b>：每个用例自己装一个收集 sink，
 * {@code @AfterEach} 复位，免得污染同一 JVM 里其它靠 {@code AppLog} 出日志的对拍测试。
 */
@DisplayName("HTTP 请求日志：requestId 串联、四条出口的级别短路、同步异常兜底")
class RequestLogFilterTest {

    private static final long STARTED_AT = 1_762_567_890_123L;

    private final List<String> levels = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong(STARTED_AT);

    @AfterEach
    void restore() {
        RequestContextHolder.resetRequestAttributes();
        AppLog.install(null);
    }

    /** 装一个 debug 级、固定时钟、收集整行的运行时（debug 才看得见健康检查那几条）。 */
    private void captureLogs() {
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "debug"), clock::get,
                (level, line) -> {
                    levels.add(level);
                    lines.add(line);
                }));
    }

    private RequestLogFilter filter() {
        return filter(5000L);
    }

    private RequestLogFilter filter(long slowRequestMs) {
        return new RequestLogFilter(slowRequestMs, clock::get, () -> 0.5d);
    }

    // ── requestId ──

    @Test
    @DisplayName("请求头带了 X-Request-Id 就原样复用（trim 后），并写回响应头")
    void reusesUpstreamRequestId() throws Exception {
        captureLogs();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/org-graph/status");
        request.addHeader(RequestLogFilter.REQUEST_ID_HEADER, "  upstream-42  ");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new RequestLogFilter(new GraphBuilderProperties()).doFilter(request, response, okChain());

        assertThat(response.getHeader(RequestLogFilter.REQUEST_ID_HEADER)).isEqualTo("upstream-42");
        assertThat(request.getAttribute(RequestLogFilter.REQUEST_ID_ATTRIBUTE)).isEqualTo("upstream-42");
        assertThat(meta(lines.get(0)).get("requestId").asText()).isEqualTo("upstream-42");
    }

    @Test
    @DisplayName("请求头缺失或全空白时自造：req-<startedAt 的 36 进制>-<4 位随机>")
    void generatesRequestIdWhenHeaderBlank() throws Exception {
        captureLogs();
        String expected = "req-" + Long.toString(STARTED_AT, 36) + "-" + DeployService.randomSuffix(0.5d);
        for (String header : new String[]{null, "   "}) {
            lines.clear();
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/org-graph/status");
            if (header != null) {
                request.addHeader(RequestLogFilter.REQUEST_ID_HEADER, header);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter().doFilter(request, response, okChain());

            assertThat(response.getHeader(RequestLogFilter.REQUEST_ID_HEADER))
                    .as("header=%s", header).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("requestId 同时挂进 request attribute，供下游与 RequestContexts 取用")
    void exposesRequestIdToRequestContexts() throws Exception {
        captureLogs();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/org-graph/extract");
        request.addHeader(RequestLogFilter.REQUEST_ID_HEADER, "req-downstream");
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<Object> seen = new ArrayList<>();

        filter().doFilter(request, response, chain((req, res) -> {
            // 过滤器链里还没有 Spring MVC 的请求上下文 ⇒ 两个读口都折成「没有请求」
            seen.add(RequestContexts.current());
            seen.add(RequestContexts.requestId());
            seen.add(RequestContexts.elapsedMs());
            // 宿主（FrameworkServlet / RequestContextFilter）发布上下文之后才取得到。
            // ⚠ elapsedMs 读的是真实墙钟（对齐 Node 的 Date.now() - startedAt），
            //   注入的时钟管不到它，所以这里把开始时刻也换成墙钟再断言。
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
            req.setAttribute(RequestLogFilter.STARTED_AT_ATTRIBUTE, System.currentTimeMillis() - 120L);
            seen.add(RequestContexts.requestId());
            long elapsed = RequestContexts.elapsedMs();
            seen.add(elapsed >= 120L && elapsed < 60_000L);
            res.setStatus(200);
        }));

        assertThat(seen).containsExactly(null, null, 0L, "req-downstream", true);
    }

    // ── 四条出口的级别短路 ──

    @Test
    @DisplayName("判序即契约：500 → error、404 → warn、慢 → warn、健康检查 → debug、其余 → info")
    void shortCircuitsByStatusThenDurationThenPath() throws Exception {
        captureLogs();
        assertThat(run("GET", "/api/org-graph/status", 200, 0)).containsExactly("info", "请求完成");
        assertThat(run("GET", "/healthz", 200, 0)).containsExactly("debug", "请求完成");
        assertThat(run("GET", "/api/health", 200, 0)).containsExactly("debug", "请求完成");
        assertThat(run("GET", "/assets/index.html", 200, 0)).containsExactly("debug", "请求完成");
        assertThat(run("GET", "/api/org-graph/status", 200, 5000)).containsExactly("warn", "慢请求");
        assertThat(run("GET", "/api/org-graph/status", 404, 9000)).containsExactly("warn", "请求返回错误状态");
        assertThat(run("GET", "/api/org-graph/status", 502, 9000)).containsExactly("error", "请求处理失败");
        // 健康检查失败仍是 5xx/4xx 优先，不会因为路径落进 debug
        assertThat(run("GET", "/healthz", 503, 0)).containsExactly("error", "请求处理失败");
    }

    @Test
    @DisplayName("慢请求阈值可配：graph-builder.slow-request-ms 生效，未达阈值仍记 info")
    void slowThresholdIsConfigurable() throws Exception {
        captureLogs();
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setSlowRequestMs(50L);
        RequestLogFilter configured = new RequestLogFilter(properties.getSlowRequestMs(), clock::get, () -> 0.5d);

        assertThat(run(configured, "GET", "/api/org-graph/status", 200, 49))
                .containsExactly("info", "请求完成");
        assertThat(run(configured, "GET", "/api/org-graph/status", 200, 50))
                .containsExactly("warn", "慢请求");
    }

    @Test
    @DisplayName("meta 键序固定 requestId,method,path,status,durationMs,completed")
    void completionMetaKeyOrder() throws Exception {
        captureLogs();
        run("POST", "/api/org-graph/extract", 201, 7);

        JsonNode meta = meta(lines.get(0));
        assertThat(fieldNames(meta)).containsExactly(
                "requestId", "method", "path", "status", "durationMs", "completed");
        assertThat(meta.get("method").asText()).isEqualTo("POST");
        assertThat(meta.get("path").asText()).isEqualTo("/api/org-graph/extract");
        assertThat(meta.get("status").asInt()).isEqualTo(201);
        assertThat(meta.get("durationMs").asLong()).isEqualTo(7L);
        // 链路里把时钟推进了 7ms，所以信封时间戳是「记日志那一刻」而非请求起点
        assertThat(lines.get(0)).startsWith(moduleSegment("2025-11-08T02:11:30.130Z"));
    }

    @Test
    @DisplayName("initFilterBean 打一行启动自检：日志配置生效 {logLevel,slowRequestMs}")
    void initLogsEffectiveConfiguration() throws Exception {
        captureLogs();
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setSlowRequestMs(1234L);
        new RequestLogFilter(properties).init(new MockFilterConfig());

        assertThat(levels).containsExactly("info");
        assertThat(message(lines.get(0))).isEqualTo("日志配置生效");
        assertThat(Json.write(meta(lines.get(0)))).isEqualTo("{\"logLevel\":\"debug\",\"slowRequestMs\":1234}");
    }

    // ── 同步异常兜底 ──

    @Test
    @DisplayName("链里抛异常：不外泄，记 error 请求处理异常，并回 500 {ok,error,requestId}")
    void chainFailureBecomesInternalError() throws Exception {
        captureLogs();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/org-graph/status");
        request.addHeader(RequestLogFilter.REQUEST_ID_HEADER, "req-boom");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain((req, res) -> {
            throw new IllegalStateException("炸了");
        }));

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"ok\":false,\"error\":\"INTERNAL_ERROR\",\"requestId\":\"req-boom\"}");
        assertThat(messages()).containsExactly("请求处理异常", "请求处理失败");
        assertThat(levels).containsExactly("error", "error");
        JsonNode failure = meta(lines.get(0));
        assertThat(fieldNames(failure)).containsExactly("requestId", "method", "path", "error");
        assertThat(failure.get("error").get("error").asText())
                .isEqualTo("IllegalStateException: 炸了");
        assertThat(failure.get("error").get("stack").asText()).contains("RequestLogFilterTest");
    }

    @Test
    @DisplayName("响应已提交时不覆盖 body（Node 的 res.writableEnded 门禁）")
    void committedResponseIsLeftAlone() throws Exception {
        captureLogs();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/org-graph/status");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain((req, res) -> {
            res.setStatus(200);
            res.getOutputStream().write("半截响应".getBytes(StandardCharsets.UTF_8));
            res.flushBuffer();
            throw new IllegalStateException("写到一半炸了");
        }));

        assertThat(response.isCommitted()).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("半截响应");
        assertThat(messages()).containsExactly("请求处理异常", "请求完成");
    }

    // ── 小工具 ──

    /** 跑一发请求，返回「级别 + 消息」两条，便于把短路判序一次看完。 */
    private List<String> run(String method, String path, int status, long advanceMs) throws Exception {
        return run(filter(), method, path, status, advanceMs);
    }

    private List<String> run(RequestLogFilter target, String method, String path,
                             int status, long advanceMs) throws Exception {
        levels.clear();
        lines.clear();
        clock.set(STARTED_AT);
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader(RequestLogFilter.REQUEST_ID_HEADER, "req-fixed");
        MockHttpServletResponse response = new MockHttpServletResponse();

        target.doFilter(request, response, chain((req, res) -> {
            clock.addAndGet(advanceMs);
            res.setStatus(status);
        }));

        assertThat(levels).hasSize(1);
        return List.of(levels.get(0), message(lines.get(0)));
    }

    private static MockFilterChain okChain() {
        return chain((req, res) -> res.setStatus(200));
    }

    private static MockFilterChain chain(Action action) {
        return new MockFilterChain(new GenericServlet() {
            @Override
            public void service(ServletRequest request, ServletResponse response)
                    throws ServletException, IOException {
                try {
                    action.run((HttpServletRequest) request, (HttpServletResponse) response);
                } catch (ServletException | IOException | RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new ServletException(failure);
                }
            }
        });
    }

    @FunctionalInterface
    private interface Action {
        void run(HttpServletRequest request, HttpServletResponse response) throws Exception;
    }

    /** AppLog 信封的前缀：ISO 时间 + 级别（{@code INFO} 后是两个空格）+ 模块名。 */
    private static String moduleSegment(String isoMillis) {
        return isoMillis + " INFO  [http] ";
    }

    private List<String> messages() {
        List<String> all = new ArrayList<>();
        for (String line : lines) {
            all.add(message(line));
        }
        return all;
    }

    private static String message(String line) {
        String rest = line.substring(line.indexOf("] ") + 2);
        int brace = rest.indexOf('{');
        return brace < 0 ? rest : rest.substring(0, brace - 1);
    }

    private static JsonNode meta(String line) {
        return Json.read(line.substring(line.indexOf('{')));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
