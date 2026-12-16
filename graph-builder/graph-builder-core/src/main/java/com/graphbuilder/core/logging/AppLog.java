package com.graphbuilder.core.logging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.JsErrorName;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 统一日志工具，移植自 {@code tools/logger.js}。
 *
 * <p>目的与 Node 侧一致：让线上日志可直接定位问题——每行带 ISO 时间戳、级别、模块与结构化上下文；
 * 敏感字段统一脱敏、超长内容统一截断，避免把 API Key / 密码 / 整份文档写进日志。
 *
 * <p>用法：
 * <pre>{@code
 * AppLogger log = AppLog.createLogger("deploy");
 * log.info("部署开始", AppLog.fields().put("asset", assetId).put("version", version).build());
 * log.error("部署失败", throwable);                        // Throwable 直接传，自动带 stack
 * log.error("部署失败", AppLog.fields().error("error", e)); // 也可放进上下文
 * }</pre>
 *
 * <p>级别：{@code LOG_LEVEL=debug|info|warn|error|silent}（默认 {@code info}）。
 * {@code debug} 用于逐条明细（每批请求、每阶段进度），生产默认不输出，排障时再打开。
 *
 * <p><b>行格式即契约</b>：{@code <ISO> <LEVEL 左对齐 5> [<module>] <message> <meta JSON>}。
 * {@code parity/dump-*.js} 捕获的就是这一行，golden 逐字比对，改一个空格就会红。
 *
 * <p><b>为什么落 {@code System.err}/{@code System.out} 而不是 slf4j</b>：Node 侧自己拼好了整行
 * （时间戳 + 级别 + 模块），交给 {@code console.error/warn/log} 直出；若再套一层日志框架，
 * 框架会二次加前缀，golden 就对不上了。{@code core} 是零 Spring 依赖模块，宿主若要接管，
 * 用 {@link #install} 换掉 {@link Sink} 即可。
 */
public final class AppLog {

    /** 级别名 → 阈值。{@code silent} 是「什么都不输出」，没有对应的写入级别。 */
    public static final Map<String, Integer> LEVELS = levels();

    public static final String DEFAULT_LEVEL = "info";

    /** 单个字符串值的截断上限（字符数，与 JS 的 UTF-16 码元同口径）。 */
    public static final int MAX_STRING = 300;

    /** 异常 stack 的截断上限。 */
    public static final int MAX_STACK = 2000;

    /** 数组只保留前若干项，超出部分折成一条 {@code …(+N项)}。 */
    public static final int MAX_ARRAY = 20;

    /** 对象嵌套超过该深度折成 {@code [object]}。 */
    public static final int MAX_DEPTH = 3;

    /**
     * 只匹配真正的凭据字段：{@code max_tokens} / {@code tokenUsage} 这类用量字段不应被脱敏，
     * 因此 {@code token} 必须整词匹配（{@code ^token$}）。
     */
    public static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(pass(word)?|api[-_]?key|secret|authorization|cookie|credential|private[-_]?key"
                    + "|ssh[-_]?password|^token$|access[-_]?token|refresh[-_]?token)",
            Pattern.CASE_INSENSITIVE);

    /** ISO-8601 UTC 毫秒时间戳，等价于 JS 的 {@code new Date().toISOString()}。 */
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final String REDACTED = "[REDACTED]";

    private static final System.Logger FALLBACK = System.getLogger(AppLog.class.getName());

    /** 可替换的运行时（环境变量视图 / 时钟 / 输出端）。{@link #install} 传 null 复位成默认。 */
    private static volatile Runtime runtime = new Runtime(null, System::currentTimeMillis, null);

    private AppLog() {
    }

    /**
     * @param env   环境变量视图；null 表示读 {@link System#getenv()}
     * @param clock 毫秒时钟；null 表示 {@link System#currentTimeMillis()}
     * @param sink  输出端；null 表示按级别落 {@code System.err}（warn/error）或 {@code System.out}
     */
    public record Runtime(Map<String, String> env, LongSupplier clock, Sink sink) {
    }

    /** 一行日志的出口。{@code level} 是 {@link #LEVELS} 的键（小写）。 */
    @FunctionalInterface
    public interface Sink {

        void write(String level, String line);
    }

    /** 替换运行时（测试用）；传 null 复位成默认。 */
    public static void install(Runtime value) {
        runtime = value == null
                ? new Runtime(null, System::currentTimeMillis, null)
                : new Runtime(value.env(), value.clock() == null ? System::currentTimeMillis : value.clock(),
                value.sink());
    }

    /** {@code createLogger(module)}：{@code module} 为空时回落 {@code app}。 */
    public static AppLogger createLogger(String module) {
        return new AppLogger(module == null || module.isEmpty() ? "app" : module, null);
    }

    /** 指定输出端的 logger：{@code GraphExtractor} 的 {@code LogSink} 接缝走这条。 */
    public static AppLogger createLogger(String module, Sink sink) {
        return new AppLogger(module == null || module.isEmpty() ? "app" : module, sink);
    }

    /**
     * 只换级别，<b>保留</b>当前的时钟与输出端。空串 / null 一律不动。
     *
     * <p>给「配置不在环境变量里」的宿主用：{@code AppLog} 是零依赖的 core 组件，自己读
     * {@code System.getenv("LOG_LEVEL")}；而 Spring 侧推荐把值写进 {@code config/config.yml}
     * ——那是框架的属性源，不是进程环境变量，{@link #install} 之外还得有个桥。
     * 这条就是那个桥，比整体 {@code install} 安全：不会顺手把宿主装好的 {@link Sink} 顶掉。
     *
     * <p>{@code LOG_LEVEL} 是本类唯一读的环境变量，于是「env 视图从 null 换成只含这一项的 Map」
     * 不会遮蔽任何其它配置。
     */
    public static void installLevel(String level) {
        if (level == null || level.trim().isEmpty()) {
            return;
        }
        Runtime current = runtime;
        Map<String, String> env = new LinkedHashMap<>();
        if (current.env() != null) {
            env.putAll(current.env());
        }
        env.put("LOG_LEVEL", level.trim());
        runtime = new Runtime(Collections.unmodifiableMap(env), current.clock(), current.sink());
    }

    /** 当前生效级别，供启动日志自检（{@code Object.keys(LEVELS).find(...)}）。 */
    public static String currentLevel() {
        int threshold = threshold();
        for (Map.Entry<String, Integer> entry : LEVELS.entrySet()) {
            if (entry.getValue() == threshold) {
                return entry.getKey();
            }
        }
        return DEFAULT_LEVEL;
    }

    /** 该级别在当前阈值下是否会输出。 */
    public static boolean enabled(String level) {
        Integer weight = LEVELS.get(level);
        return weight != null && weight >= threshold();
    }

    /** {@code sanitizeMeta(meta)}：null → null；非对象 → {@code {value}}；对象逐项脱敏截断。 */
    public static JsonNode sanitize(JsonNode meta) {
        if (meta == null || meta.isNull() || meta.isMissingNode()) {
            return null;
        }
        if (!meta.isContainerNode()) {
            ObjectNode wrapper = Json.obj();
            putSanitized(wrapper, "value", meta, 0);
            return wrapper;
        }
        return sanitizeValue(meta, 0);
    }

    /**
     * {@code errorFields(error)}：把异常折成结构化字段。
     *
     * <p>键序即 Node 的对象字面量顺序：{@code error} → {@code errorCode} → {@code statusCode} →
     * {@code stack}。{@code error} 的写法是 {@code name !== 'Error' ? name + ': ' + message : message}。
     */
    public static ObjectNode errorFields(Throwable error) {
        ObjectNode fields = Json.obj();
        if (error == null) {
            fields.put("error", "null");
            return fields;
        }
        String name = errorName(error);
        String message = error.getMessage() == null ? "" : error.getMessage();
        fields.put("error", !name.isEmpty() && !"Error".equals(name) ? name + ": " + message : message);
        String code = errorCode(error);
        if (code != null) {
            fields.put("errorCode", code);
        }
        Integer status = errorStatus(error);
        if (status != null) {
            Json.putNumber(fields, "statusCode", status);
        }
        fields.put("stack", truncate(stackTraceOf(error), MAX_STACK));
        return fields;
    }

    /**
     * {@code err.stack} 的 Java 等价物：完整堆栈字符串，按 {@link #MAX_STACK} 截断。
     * 供调用点把 stack 直接塞进上下文（Node 的 {@code Object.assign(meta, {stack: err.stack})}）。
     */
    public static String stackTrace(Throwable error) {
        return error == null ? "" : truncate(stackTraceOf(error), MAX_STACK);
    }

    /** {@code format(level, module, message, meta)}：拼出 golden 逐字比对的那一行。 */
    public static String format(String level, String module, String message, JsonNode meta) {
        StringBuilder line = new StringBuilder(ISO.format(Instant.ofEpochMilli(runtime.clock().getAsLong())))
                .append(' ')
                .append(padLevel(level))
                .append(" [").append(module).append("] ")
                .append(message == null ? "" : message);
        if (JsonValues.truthy(meta)) {
            line.append(' ').append(serialize(meta));
        }
        return line.toString();
    }

    /**
     * 默认输出端：{@code error} → {@code console.error}、{@code warn} → {@code console.warn}、
     * 其余 → {@code console.log}。Node 侧就是这三条，行本身已由 {@link #format} 拼好，
     * 因此这里直出、不再套日志框架（否则框架会二次加前缀，golden 就对不上）。
     */
    public static Sink defaultSink() {
        return (level, line) -> {
            if ("error".equals(level) || "warn".equals(level)) {
                System.err.println(line);
            } else {
                System.out.println(line);
            }
        };
    }

    /** 建一个上下文对象（{@code Json.obj()} 的语义化别名，让调用点读起来像 Node 的字面量）。 */
    public static Fields fields() {
        return new Fields();
    }

    // ── 内部 ──

    /** 写一行：先按阈值过滤，再脱敏、拼行、交给 sink。 */
    static void write(String level, String module, String message, JsonNode meta, Sink sink) {
        if (!enabled(level)) {
            return;
        }
        String line = format(level, module, message, sanitize(meta));
        Sink target = sink != null ? sink : runtime.sink();
        (target == null ? defaultSink() : target).write(level, line);
    }

    private static String serialize(JsonNode meta) {
        try {
            return Json.stringify(meta);
        } catch (RuntimeException failure) {
            FALLBACK.log(System.Logger.Level.DEBUG, "日志上下文序列化失败", failure);
            return "{\"meta\":\"[unserializable]\"}";
        }
    }

    private static String padLevel(String level) {
        String upper = level.toUpperCase(Locale.ROOT);
        return upper.length() >= 5 ? upper : upper + " ".repeat(5 - upper.length());
    }

    private static int threshold() {
        String raw = envValue("LOG_LEVEL");
        raw = raw == null ? DEFAULT_LEVEL : raw.trim().toLowerCase(Locale.ROOT);
        Integer weight = LEVELS.get(raw);
        return weight == null ? LEVELS.get(DEFAULT_LEVEL) : weight;
    }

    private static String envValue(String key) {
        Map<String, String> env = runtime.env();
        if (env != null) {
            return env.get(key);
        }
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? null : value;
    }

    /** {@code truncate(text, limit)}：超长时补 {@code …(+N字)}，N 是被截掉的字符数。 */
    static String truncate(String text, int limit) {
        int max = limit == 0 ? MAX_STRING : limit;
        String value = text == null ? "" : text;
        return value.length() > max ? value.substring(0, max) + "…(+" + (value.length() - max) + "字)" : value;
    }

    private static JsonNode sanitizeValue(JsonNode value, int depth) {
        if (value == null || value.isMissingNode()) {
            return Json.mapper().getNodeFactory().nullNode();
        }
        if (value.isTextual()) {
            return Json.mapper().getNodeFactory().textNode(truncate(value.textValue(), MAX_STRING));
        }
        if (value.isArray()) {
            ArrayNode head = Json.arr();
            int index = 0;
            for (JsonNode item : value) {
                if (index >= MAX_ARRAY) {
                    break;
                }
                head.add(sanitizeValue(item, depth + 1));
                index += 1;
            }
            if (value.size() > MAX_ARRAY) {
                head.add("…(+" + (value.size() - MAX_ARRAY) + "项)");
            }
            return head;
        }
        if (value.isObject()) {
            if (depth >= MAX_DEPTH) {
                return Json.mapper().getNodeFactory().textNode("[object]");
            }
            ObjectNode out = Json.obj();
            value.fields().forEachRemaining(entry -> putSanitized(out, entry.getKey(), entry.getValue(), depth + 1));
            return out;
        }
        return value;
    }

    /** {@code out[key] = SENSITIVE_KEY.test(key) ? '[REDACTED]' : sanitizeValue(v, depth)}；null 值保留。 */
    private static void putSanitized(ObjectNode out, String key, JsonNode value, int depth) {
        if (value == null || value.isMissingNode()) {
            // Node: if (value[key] === undefined) return; —— JSON 里没有 undefined，缺失键不进循环
            return;
        }
        if (SENSITIVE_KEY.matcher(key).find()) {
            out.put(key, REDACTED);
            return;
        }
        out.set(key, sanitizeValue(value, depth));
    }

    private static String errorName(Throwable error) {
        // 移植过来的异常自带 JS 侧的 error.name（裸 Error / MilvusError / SyntaxError…），
        // 类名（GraphBuilderException 之类）在 Node 侧根本不存在，直接用会让日志多一段前缀
        if (error instanceof JsErrorName named) {
            String jsName = named.jsName();
            if (jsName != null && !jsName.isEmpty()) {
                return jsName;
            }
        }
        // JS 的 new Error(msg).name === 'Error'，Java 侧最接近的就是裸 RuntimeException
        if (error.getClass() == RuntimeException.class || error.getClass() == Exception.class) {
            return "Error";
        }
        return error.getClass().getSimpleName();
    }

    private static String errorCode(Throwable error) {
        return error instanceof JsErrorName named ? named.jsCode() : null;
    }

    private static Integer errorStatus(Throwable error) {
        return error instanceof JsErrorName named ? named.jsStatus() : null;
    }

    private static String stackTraceOf(Throwable error) {
        StringWriter writer = new StringWriter();
        error.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    private static Map<String, Integer> levels() {
        Map<String, Integer> levels = new LinkedHashMap<>();
        levels.put("debug", 10);
        levels.put("info", 20);
        levels.put("warn", 30);
        levels.put("error", 40);
        levels.put("silent", 100);
        return Collections.unmodifiableMap(levels);
    }

    /**
     * 结构化上下文的建造器。
     *
     * <p>键序即 Node 对象字面量的书写顺序，{@link #build()} 之后原样进 JSON，因此调用点
     * 必须按 Node 的顺序 {@code put}。数字统一走 {@link Json#putNumber}，避免 {@code 3.0}。
     */
    public static final class Fields {

        private final ObjectNode node = Json.obj();

        public Fields put(String key, String value) {
            if (value == null) {
                node.putNull(key);
            } else {
                node.put(key, value);
            }
            return this;
        }

        public Fields put(String key, double value) {
            Json.putNumber(node, key, value);
            return this;
        }

        public Fields put(String key, long value) {
            Json.putNumber(node, key, value);
            return this;
        }

        public Fields put(String key, boolean value) {
            node.put(key, value);
            return this;
        }

        public Fields put(String key, JsonNode value) {
            if (value == null) {
                node.putNull(key);
            } else {
                node.set(key, value);
            }
            return this;
        }

        /**
         * {@code {key: value}}；{@code value} 为 null 时<b>整个键都不写</b>。
         *
         * <p>对应 JS 的 {@code {statusCode: err.statusCode}}——值为 {@code undefined} 时
         * {@code JSON.stringify} 会把这个键整个丢掉，而不是写成 {@code null}。
         */
        public Fields putIfPresent(String key, Integer value) {
            if (value != null) {
                Json.putNumber(node, key, value);
            }
            return this;
        }

        /** {@link #putIfPresent(String, Integer)} 的字符串版。 */
        public Fields putIfPresent(String key, String value) {
            if (value != null) {
                node.put(key, value);
            }
            return this;
        }

        /** {@code {key: errorFields(throwable)}}：对应 Node 的 {@code {key: err}}。 */
        public Fields error(String key, Throwable error) {
            node.set(key, errorFields(error));
            return this;
        }

        /** 字符串数组（Node 的 {@code targets.map(...)} 那类）。 */
        public Fields list(String key, Iterable<String> values) {
            ArrayNode array = Json.arr();
            if (values != null) {
                values.forEach(array::add);
            }
            node.set(key, array);
            return this;
        }

        public ObjectNode build() {
            return node;
        }
    }
}
