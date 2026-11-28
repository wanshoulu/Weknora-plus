package com.graphbuilder.core.logging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.JsErrorName;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AppLog} / {@link AppLogger} 的口径测试，逐条对齐 {@code tools/logger.js}。
 *
 * <p><b>行格式即契约</b>：{@code parity/dump-*.js} 捕获的就是这一整行，golden 逐字比对，
 * 改一个空格、换一个键序、多写一个 null 键都会让对拍变红。于是这里钉的不是「大概对」，
 * 而是时间戳形状、级别左对齐宽度、模块前缀、meta 的 JSON 键序，以及四类折叠/脱敏规则。
 *
 * <p>每个用例都自带 env 视图 + 固定时钟 + 收集 sink，{@code @AfterEach} 复位，
 * 免得污染同一 JVM 里其它靠 {@code AppLog} 出日志的对拍测试。
 */
@DisplayName("统一日志：级别、脱敏、截断、折叠与行格式")
class AppLogTest {

    /** {@code new Date(…).toISOString()} 的固定值，避免每行都要擦时间戳。 */
    private static final long FIXED_MILLIS = 1_762_567_890_123L;

    private static final String FIXED_ISO = "2025-11-08T02:11:30.123Z";

    private final List<String> lines = new ArrayList<>();
    private final List<String> levels = new ArrayList<>();

    @AfterEach
    void restore() {
        AppLog.install(null);
    }

    /** 装一个「指定级别 + 固定时钟 + 收集整行」的运行时。 */
    private AppLogger logger(String module, String level) {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", level), clock::get,
                (emittedLevel, line) -> {
                    levels.add(emittedLevel);
                    lines.add(line);
                }));
        return AppLog.createLogger(module);
    }

    // ── 行格式 ──

    @Test
    @DisplayName("行格式：<ISO> <LEVEL 左对齐5> [module] message metaJSON")
    void lineShape() {
        AppLogger log = logger("deployer", "debug");
        log.info("部署编排完成", AppLog.fields().put("graphId", "g1").put("targets", 2L).build());
        assertThat(lines).containsExactly(FIXED_ISO + " INFO  [deployer] 部署编排完成 "
                + "{\"graphId\":\"g1\",\"targets\":2}");
    }

    @Test
    @DisplayName("级别名左对齐补到 5 位：INFO/WARN 补空格，ERROR/DEBUG 不补")
    void levelIsPaddedToFive() {
        AppLogger log = logger("m", "debug");
        log.debug("a");
        log.info("b");
        log.warn("c");
        log.error("d");
        assertThat(lines).containsExactly(
                FIXED_ISO + " DEBUG [m] a",
                FIXED_ISO + " INFO  [m] b",
                FIXED_ISO + " WARN  [m] c",
                FIXED_ISO + " ERROR [m] d");
    }

    @Test
    @DisplayName("meta 为空时行尾不留空格；整数不带小数点")
    void noMetaNoTrailingSpace() {
        AppLogger log = logger("m", "info");
        log.warn("没有上下文");
        assertThat(lines).containsExactly(FIXED_ISO + " WARN  [m] 没有上下文");
        log.info("数字口径", AppLog.fields().put("n", 3d).put("m", 3.5d).build());
        assertThat(lines.get(1)).endsWith("{\"n\":3,\"m\":3.5}");
    }

    @Test
    @DisplayName("模块名留空回落成 app")
    void emptyModuleFallsBackToApp() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of(), clock::get,
                (level, line) -> lines.add(line)));
        AppLog.createLogger("").info("x");
        assertThat(lines).containsExactly(FIXED_ISO + " INFO  [app] x");
    }

    // ── 级别过滤 ──

    @Test
    @DisplayName("级别阈值：低于阈值的整行都不写（sink 一次都不调）")
    void levelThreshold() {
        AppLogger log = logger("m", "warn");
        log.debug("d");
        log.info("i");
        log.warn("w");
        log.error("e");
        assertThat(levels).containsExactly("warn", "error");
        assertThat(AppLog.currentLevel()).isEqualTo("warn");
        assertThat(AppLog.enabled("info")).isFalse();
        assertThat(AppLog.enabled("error")).isTrue();
    }

    @Test
    @DisplayName("silent 什么都不输出；非法级别回落 info")
    void silentAndUnknownLevel() {
        AppLogger silent = logger("m", "silent");
        silent.error("e");
        assertThat(lines).isEmpty();

        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "nope"), clock::get,
                (level, line) -> lines.add(line)));
        assertThat(AppLog.currentLevel()).isEqualTo("info");
    }

    @Test
    @DisplayName("installLevel 只换级别，保留宿主装好的输出端")
    void installLevelKeepsSink() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of(), clock::get, (level, line) -> lines.add(line)));
        AppLog.installLevel("");
        assertThat(AppLog.currentLevel()).isEqualTo("info");
        AppLog.installLevel(" ERROR ");
        assertThat(AppLog.currentLevel()).isEqualTo("error");
        AppLog.createLogger("m").info("被滤掉");
        AppLog.createLogger("m").error("留下");
        assertThat(lines).containsExactly(FIXED_ISO + " ERROR [m] 留下");
    }

    // ── 脱敏 ──

    @Test
    @DisplayName("凭据字段整体折成 [REDACTED]，用量字段不动")
    void sensitiveKeysAreRedacted() {
        AppLogger log = logger("m", "info");
        log.info("凭据", AppLog.fields()
                .put("password", "p")
                .put("apiKey", "k")
                .put("api_key", "k2")
                .put("sshPassword", "s")
                .put("accessToken", "a")
                .put("refresh_token", "r")
                .put("Authorization", "Bearer x")
                .put("cookie", "c")
                .put("credential", "cr")
                .put("privateKey", "pk")
                .put("secret", "se")
                .put("token", "t")
                .build());
        JsonNode meta = Json.read(metaOf(lines.get(0)));
        List<String> credentialKeys = fieldNames(meta);
        assertThat(credentialKeys).hasSize(12);
        for (String key : credentialKeys) {
            assertThat(meta.get(key).asText()).as("%s 应被脱敏", key).isEqualTo("[REDACTED]");
        }

        log.info("用量", AppLog.fields()
                .put("max_tokens", 8000L)
                .put("tokenUsage", 12L)
                .put("tokens", 3L)
                .build());
        assertThat(metaOf(lines.get(1))).isEqualTo("{\"max_tokens\":8000,\"tokenUsage\":12,\"tokens\":3}");
    }

    @Test
    @DisplayName("嵌套对象里的凭据键同样脱敏")
    void redactionIsRecursive() {
        AppLogger log = logger("m", "info");
        ObjectNode nested = Json.obj();
        nested.put("password", "p");
        nested.put("model", "deepseek-chat");
        log.info("嵌套", AppLog.fields().put("route", nested).build());
        assertThat(metaOf(lines.get(0)))
                .isEqualTo("{\"route\":{\"password\":\"[REDACTED]\",\"model\":\"deepseek-chat\"}}");
    }

    // ── 截断与折叠 ──

    @Test
    @DisplayName("超长字符串截到 300 字并补 …(+N字)")
    void longStringsAreTruncated() {
        AppLogger log = logger("m", "info");
        log.info("长文本", AppLog.fields().put("text", "x".repeat(AppLog.MAX_STRING + 7)).build());
        assertThat(metaOf(lines.get(0)))
                .isEqualTo("{\"text\":\"" + "x".repeat(AppLog.MAX_STRING) + "…(+7字)\"}");
        log.info("刚好到限", AppLog.fields().put("text", "x".repeat(AppLog.MAX_STRING)).build());
        assertThat(metaOf(lines.get(1))).doesNotContain("…(+");
    }

    @Test
    @DisplayName("数组只留前 20 项，超出折成一条 …(+N项)")
    void longArraysAreFolded() {
        AppLogger log = logger("m", "info");
        List<String> values = new ArrayList<>();
        for (int index = 0; index < AppLog.MAX_ARRAY + 3; index += 1) {
            values.add("v" + index);
        }
        log.info("长数组", AppLog.fields().list("items", values).build());
        JsonNode items = Json.read(metaOf(lines.get(0))).get("items");
        assertThat(items).hasSize(AppLog.MAX_ARRAY + 1);
        assertThat(items.get(AppLog.MAX_ARRAY).asText()).isEqualTo("…(+3项)");
    }

    @Test
    @DisplayName("对象嵌套超过 3 层折成 [object]")
    void deepObjectsAreFolded() {
        AppLogger log = logger("m", "info");
        ObjectNode level4 = Json.obj();
        level4.put("leaf", 1);
        ObjectNode level3 = Json.obj();
        level3.set("l4", level4);
        ObjectNode level2 = Json.obj();
        level2.set("l3", level3);
        log.info("深对象", AppLog.fields().put("l1", level2).build());
        assertThat(metaOf(lines.get(0))).isEqualTo("{\"l1\":{\"l3\":{\"l4\":\"[object]\"}}}");
    }

    // ── 异常 ──

    @Test
    @DisplayName("errorFields 的键序是 error → errorCode → statusCode → stack")
    void errorFieldsKeyOrder() {
        AppLogger log = logger("m", "info");
        log.error("炸了", new Coded("坏消息", "SOME_CODE", 502));
        JsonNode meta = Json.read(metaOf(lines.get(0)));
        assertThat(fieldNames(meta)).containsExactly("error", "errorCode", "statusCode", "stack");
        assertThat(meta.get("error").asText()).isEqualTo("NamedError: 坏消息");
        assertThat(meta.get("errorCode").asText()).isEqualTo("SOME_CODE");
        assertThat(meta.get("statusCode").asInt()).isEqualTo(502);
        assertThat(meta.get("stack").asText()).contains("Coded");
    }

    @Test
    @DisplayName("裸 Error 不带名字前缀，code/status 为 null 时整键不写")
    void plainErrorHasNoNamePrefix() {
        AppLogger log = logger("m", "info");
        log.error("炸了", new Plain("坏消息"));
        JsonNode meta = Json.read(metaOf(lines.get(0)));
        assertThat(fieldNames(meta)).containsExactly("error", "stack");
        assertThat(meta.get("error").asText()).isEqualTo("坏消息");
    }

    @Test
    @DisplayName("异常直接当 meta 传时折成 errorFields；stack 截到 2000 字")
    void throwableAsMeta() {
        AppLogger log = logger("m", "info");
        log.warn("上下文里带异常", AppLog.fields().error("error", new Plain("boom")).build());
        assertThat(fieldNames(Json.read(metaOf(lines.get(0))))).contains("error");
        assertThat(AppLog.stackTrace(new Plain("boom"))).isNotEmpty();
        assertThat(AppLog.truncate("x".repeat(AppLog.MAX_STACK + 42), AppLog.MAX_STACK))
                .isEqualTo("x".repeat(AppLog.MAX_STACK) + "…(+42字)");
    }

    @Test
    @DisplayName("非对象 meta 包成 {value:…}；null meta 不写上下文")
    void scalarMetaIsWrapped() {
        assertThat(Json.write(AppLog.sanitize(Json.mapper().getNodeFactory().textNode("x"))))
                .isEqualTo("{\"value\":\"x\"}");
        assertThat(AppLog.sanitize(null)).isNull();
    }

    // ── putIfPresent：JS undefined 语义 ──

    @Test
    @DisplayName("putIfPresent 传 null 时整个键都不写（JSON.stringify 丢 undefined）")
    void putIfPresentDropsNullKeys() {
        AppLogger log = logger("m", "info");
        log.info("缺键", AppLog.fields()
                .putIfPresent("statusCode", (Integer) null)
                .putIfPresent("model", (String) null)
                .put("kept", 1L)
                .build());
        assertThat(metaOf(lines.get(0))).isEqualTo("{\"kept\":1}");
    }

    @Test
    @DisplayName("put(String, null) 写的是 null 而不是丢键——两条 API 刻意不同")
    void putNullKeepsTheKey() {
        AppLogger log = logger("m", "info");
        log.info("留键", AppLog.fields().put("jobId", (String) null).build());
        assertThat(metaOf(lines.get(0))).isEqualTo("{\"jobId\":null}");
    }

    // ── timer ──

    @Test
    @DisplayName("timer 的 durationMs 永远排第一，调用方同名键会覆盖它")
    void timerPutsDurationFirst() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "info"), clock::get,
                (level, line) -> lines.add(line)));
        AppLogger log = AppLog.createLogger("m");
        AppLogger.Timer timer = log.timer(clock::get);
        clock.addAndGet(1200);
        timer.info("完成", AppLog.fields().put("asset", "a1").build());
        assertThat(metaOf(lines.get(0))).isEqualTo("{\"durationMs\":1200,\"asset\":\"a1\"}");
        assertThat(timer.elapsed()).isEqualTo(1200L);

        timer.info("覆盖", AppLog.fields().put("durationMs", 7L).build());
        assertThat(metaOf(lines.get(1))).isEqualTo("{\"durationMs\":7}");
    }

    @Test
    @DisplayName("timer 也能带异常：durationMs 仍在 errorFields 之前")
    void timerWithThrowable() {
        AtomicLong clock = new AtomicLong(FIXED_MILLIS);
        AppLog.install(new AppLog.Runtime(Map.of("LOG_LEVEL", "info"), clock::get,
                (level, line) -> lines.add(line)));
        AppLogger.Timer timer = AppLog.createLogger("m").timer(clock::get);
        clock.addAndGet(5);
        timer.error("中止", new Plain("boom"));
        assertThat(fieldNames(Json.read(metaOf(lines.get(0)))))
                .containsExactly("durationMs", "error", "stack");
    }

    // ── 小工具 ──

    /** 行里第一个 {@code { } 之后的部分就是 meta JSON。 */
    private static String metaOf(String line) {
        int brace = line.indexOf('{');
        assertThat(brace).as("这行应当带 meta：%s", line).isPositive();
        return line.substring(brace);
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 自带 JS 侧 {@code name} / {@code code} / {@code statusCode} 的异常。 */
    private static final class Coded extends RuntimeException implements JsErrorName {

        private final String code;
        private final int status;

        Coded(String message, String code, int status) {
            super(message);
            this.code = code;
            this.status = status;
        }

        @Override
        public String jsName() {
            return "NamedError";
        }

        @Override
        public String jsCode() {
            return code;
        }

        @Override
        public Integer jsStatus() {
            return status;
        }
    }

    /** 裸 {@code new Error(msg)} 的等价物：{@code name === 'Error'}，没有 code / status。 */
    private static final class Plain extends RuntimeException implements JsErrorName {

        Plain(String message) {
            super(message);
        }

        @Override
        public String jsName() {
            return "Error";
        }
    }
}
