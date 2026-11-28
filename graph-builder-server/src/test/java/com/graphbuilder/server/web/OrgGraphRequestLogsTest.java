package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OrgGraphRequestLogs} 的行为测试，逐条对齐 {@code routes/org-graph.js} 里
 * {@code execute().catch(...)} 那段。
 *
 * <p><b>为什么值得单独钉</b>：{@code extract-routes-golden.json} 的 {@code logs} 段只覆盖了
 * <b>error 分支、且行里没有 {@code requestId} 键</b>（生成器不经过 HTTP 层，
 * 见 {@code 03-parity-testing.md} §7.25 #227）。于是 warn 分支、带 {@code requestId} 的路径、
 * {@code code} 回落、{@code asset} 兜底这四条在 golden 里<b>一条都看不见</b>，
 * 而它们正是「4xx 不刷屏、5xx 必带 stack」这条纪律的全部实现。
 *
 * <p>⚠ {@code AppLog} 的运行时是<b>进程级静态</b>：每个用例自己装一个收集 sink，
 * {@code @AfterEach} 复位，免得污染同一 JVM 里其它靠 {@code AppLog} 出日志的对拍测试。
 */
@DisplayName("org-graph 失败日志：路径门禁、5xx/4xx 分级、上下文键序")
class OrgGraphRequestLogsTest {

    private static final long FIXED_MILLIS = 1_762_567_890_123L;

    private static final String FIXED_ISO = "2025-11-08T02:11:30.123Z";

    private final List<String> levels = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();

    @AfterEach
    void restore() {
        AppLog.install(null);
    }

    /** 装一个 debug 级、固定时钟、收集整行的运行时。 */
    private void captureLogs() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "debug"), clock::get,
                (level, line) -> {
                    levels.add(level);
                    lines.add(line);
                }));
    }

    // ── 路径门禁 ──

    @Test
    @DisplayName("covers() 只认 /api/org-graph/ 前缀：null、别的路由、org-graphX 都不进这条日志")
    void coversOnlyOrgGraphPrefix() {
        assertThat(OrgGraphRequestLogs.covers("/api/org-graph/assets")).isTrue();
        assertThat(OrgGraphRequestLogs.covers("/api/org-graph/")).isTrue();
        assertThat(OrgGraphRequestLogs.covers("/api/org-graph/deploy/preview")).isTrue();
        assertThat(OrgGraphRequestLogs.covers("/api/org-graphX")).isFalse();
        assertThat(OrgGraphRequestLogs.covers("/api/assets")).isFalse();
        assertThat(OrgGraphRequestLogs.covers("/healthz")).isFalse();
        assertThat(OrgGraphRequestLogs.covers(null)).isFalse();
    }

    // ── 5xx：error + stack ──

    @Test
    @DisplayName("5xx：error 级 + 消息「org-graph 请求失败」+ stack 恒在末位")
    void serverErrorCarriesStack() {
        captureLogs();
        IllegalStateException failure = new IllegalStateException("Neo4j 基线读取未移植");

        OrgGraphRequestLogs.failure("req-1", "POST", "/api/org-graph/deploy", "scene-graph",
                502, "ORG_GRAPH_DEPLOY_FAILED", 12L, failure.getMessage(), failure);

        assertThat(levels).containsExactly("error");
        assertThat(lines.get(0))
                .startsWith(FIXED_ISO + " ERROR [org-graph] org-graph 请求失败 {");
        JsonNode meta = meta(lines.get(0));
        assertThat(fieldNames(meta)).containsExactly("requestId", "method", "path", "asset",
                "status", "code", "durationMs", "message", "stack");
        assertThat(meta.get("requestId").asText()).isEqualTo("req-1");
        assertThat(meta.get("asset").asText()).isEqualTo("scene-graph");
        assertThat(meta.get("status").asInt()).isEqualTo(502);
        assertThat(meta.get("code").asText()).isEqualTo("ORG_GRAPH_DEPLOY_FAILED");
        assertThat(meta.get("durationMs").asLong()).isEqualTo(12L);
        // stack 进 meta 之后还要过 sanitize 的 300 字截断（截断口径由 AppLogTest 钉），
        // 这里只钉「是这个异常的栈」+「确实被截过」
        assertThat(meta.get("stack").asText())
                .startsWith("java.lang.IllegalStateException: Neo4j 基线读取未移植")
                .contains("\tat ")
                .endsWith("字)");
        assertThat(AppLog.stackTrace(failure).length()).isGreaterThan(AppLog.MAX_STRING);
    }

    @Test
    @DisplayName("分级门禁是 status >= 500：499 记 warn 无 stack，500 起记 error 有 stack")
    void levelGateIsStatus500() {
        captureLogs();

        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/assets", "", 499, "C", 1L, "m", null);
        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/assets", "", 500, "C", 1L, "m", null);

        assertThat(levels).containsExactly("warn", "error");
        assertThat(messages()).containsExactly("org-graph 请求被拒绝", "org-graph 请求失败");
        assertThat(meta(lines.get(0)).has("stack")).isFalse();
        assertThat(meta(lines.get(1)).has("stack")).isTrue();
    }

    @Test
    @DisplayName("没有异常对象的 5xx 仍写 stack 键（值为空串），不因缺 stack 而换分支")
    void stackKeySurvivesNullThrowable() {
        captureLogs();

        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/assets", "", 503, "C", 1L, "m", null);

        assertThat(levels).containsExactly("error");
        assertThat(meta(lines.get(0)).get("stack").asText()).isEmpty();
    }

    // ── 4xx：warn，整行逐字 ──

    @Test
    @DisplayName("4xx：warn 级 + 消息「org-graph 请求被拒绝」+ 不带 stack（整行逐字比对）")
    void rejectionIsWarnWithoutStack() {
        captureLogs();

        OrgGraphRequestLogs.failure("req-2", "GET", "/api/org-graph/assets", "",
                400, "ORG_GRAPH_VALIDATION_FAILED", 3L, "asset 不能为空", null);

        assertThat(levels).containsExactly("warn");
        assertThat(lines).containsExactly(FIXED_ISO + " WARN  [org-graph] org-graph 请求被拒绝 "
                + "{\"requestId\":\"req-2\",\"method\":\"GET\",\"path\":\"/api/org-graph/assets\","
                + "\"asset\":\"\",\"status\":400,\"code\":\"ORG_GRAPH_VALIDATION_FAILED\","
                + "\"durationMs\":3,\"message\":\"asset 不能为空\"}");
    }

    // ── 缺省值口径 ──

    @Test
    @DisplayName("requestId 为 null → 整个键都不写（Node 的 undefined 被 JSON.stringify 丢掉）")
    void nullRequestIdDropsKey() {
        captureLogs();

        OrgGraphRequestLogs.failure(null, "GET", "/api/org-graph/status", null,
                404, null, 0L, "组织图谱路由不存在", null);

        JsonNode meta = meta(lines.get(0));
        assertThat(fieldNames(meta)).containsExactly("method", "path", "asset", "status",
                "code", "durationMs", "message");
        assertThat(meta.get("asset").asText()).isEmpty();
        assertThat(meta.get("code").asText()).isEqualTo("ORG_GRAPH_ERROR");
        assertThat(meta.get("durationMs").asLong()).isZero();
    }

    @Test
    @DisplayName("空串与 null 同价：requestId 丢键、code 回落 ORG_GRAPH_ERROR；asset 为 null 才兜成空串")
    void emptyStringsBehaveLikeNull() {
        captureLogs();

        OrgGraphRequestLogs.failure("", "GET", "/api/org-graph/status", "scene-graph",
                404, "", 1L, "m", null);

        JsonNode meta = meta(lines.get(0));
        assertThat(meta.has("requestId")).isFalse();
        assertThat(meta.get("code").asText()).isEqualTo(OrgGraphRequestLogs.DEFAULT_CODE);
        assertThat(meta.get("asset").asText()).isEqualTo("scene-graph");
    }

    @Test
    @DisplayName("message 为 null 时写成 JSON null，不抛、也不回落成空串")
    void nullMessageBecomesJsonNull() {
        captureLogs();

        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/status", "", 500, "C", 1L, null, null);

        JsonNode meta = meta(lines.get(0));
        assertThat(meta.get("message").isNull()).isTrue();
        assertThat(fieldNames(meta)).containsExactly("requestId", "method", "path", "asset",
                "status", "code", "durationMs", "message", "stack");
    }

    // ── 两个重载走同一段渲染 ──

    @Test
    @DisplayName("注入 logger 的重载与默认重载同渲染；默认 logger 的模块名是 org-graph")
    void injectedLoggerSharesRendering() {
        captureLogs();
        AppLogger collecting = AppLog.createLogger("org-graph");

        OrgGraphRequestLogs.failure(collecting, "req-9", "POST", "/api/org-graph/extract", "a",
                502, "ORG_GRAPH_EXTRACT_ALL_FAILED", 7L, "文档抽取全部失败",
                new IllegalStateException("boom"));

        assertThat(OrgGraphRequestLogs.logger().module()).isEqualTo("org-graph");
        assertThat(levels).containsExactly("error");
        assertThat(lines.get(0)).contains(" ERROR [org-graph] org-graph 请求失败 {");
        assertThat(messages()).containsExactly("org-graph 请求失败");
    }

    @Test
    @DisplayName("级别阈值照旧生效：LOG_LEVEL=error 时 warn 行整条被丢掉")
    void warnIsDroppedAtErrorLevel() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "error"), clock::get,
                (level, line) -> {
                    levels.add(level);
                    lines.add(line);
                }));

        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/status", "", 404, "C", 1L, "m", null);
        OrgGraphRequestLogs.failure("r", "GET", "/api/org-graph/status", "", 500, "C", 1L, "m", null);

        assertThat(levels).containsExactly("error");
        assertThat(messages()).containsExactly("org-graph 请求失败");
    }

    private List<String> messages() {
        List<String> all = new ArrayList<>();
        for (String line : lines) {
            all.add(message(line));
        }
        return all;
    }

    /** {@code [org-graph] } 之后、meta 之前那一段就是消息。 */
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
