package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.quality.AssetRules;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3D-2a + 3D-2b 的对拍夹具：装载 {@code parity/dump-graphextractor.js} 在 Node 版
 * {@code tools/graph-extractor.js} 上实跑产出的 golden。
 *
 * <p>确定性十段（3D-2a，254 例）：A {@code nameNorm} 42 / B {@code coerce} 38 / C {@code parse} 23 /
 * D {@code prompt} 11 / E {@code resolve} 24 / F {@code rename} 34 / G {@code endpoints} 14 /
 * H {@code fields} 29 / I {@code orphans} 18 / J {@code ancestor} 21。
 *
 * <p>出网七段（3D-2b，90 例）：K {@code llmCall} 16 / L {@code batch} 8 / M {@code pipeline} 7 /
 * N {@code content} 4 / O {@code resumable} 17 / P {@code crossChunk} 15 / Q {@code repair} 21。
 * 合计 <b>344 例</b>。这七段的模型回包不是录制的真实响应，而是生成器里<b>脚本化的假
 * {@code _callLLM}</b>（{@code args.script} 按调用序消费，用尽即 reject）——于是「多调用一次」
 * 与「少调用一次」在两侧都变红，而不是静默吞掉。
 *
 * <h2>出网段多出来的四个断言面</h2>
 * <ul>
 *   <li>{@code calls} / {@code https}——<b>调用记录</b>。K 段记 {@code https.request} 的
 *       {@code (hostname, port, path, method, headers, timeoutMs, body)}；L–Q 段记每次
 *       {@code _callLLM} 的 {@code (prompt, system)}，或（{@code concurrency > 1} 时）只记
 *       {@code (doc, system)}。⚠ 原本还有一面 {@code offline}（内网信封通道），随离线模块
 *       整体删除，golden 里的 {@code offline} 键与两条离线用例也一并删了。</li>
 *   <li>{@code throws}——{@code {name, message}}，{@code name} 是 JS 的 {@code error.name}
 *       （{@code Error} / {@code SyntaxError}）。</li>
 *   <li>{@code sleeps}——重试退避的毫秒序列（只在非空时出现），钉住「歇 2s 重试一次」的次数。</li>
 *   <li>{@code opts.llmRoute}——路由对象本身（K 段的 payload / Authorization / URL 全由它推导）。</li>
 * </ul>
 *
 * <h2>全声明式：{@code args} 是入参，{@code opts} 是构造参数</h2>
 * 每条用例把<b>入参</b>（{@code args}）与<b>实际用来构造 {@code GraphExtractor} 的那份 options</b>
 * （{@code opts}）都记在 golden 里，Java 侧是<b>解释器</b>——按 {@code args.op} 分派、
 * 按 {@code opts} 造实例，不另备一份输入夹具，也<b>不按用例名硬编码 schema</b>。
 *
 * <p>{@code opts} 由生成器<b>回写</b>：各 section 的 case 函数各有各的默认 schema
 * （A/B 的一部分与 D 用 {@code {}} 即常量表，C/E/F/G/H/I/J 用 v4 派生表，
 * 个别用例还单独降级成 {@code {entityTypes: v4}}）。若不记下来，生成器改了默认值 Java 侧会照旧绿。
 * 回写用的是<b>引用反查</b>（{@code SCHEMA_BY_REFERENCE}），8KB 的派生表以哨兵
 * {@link #SCHEMA_SENTINEL} 出现，Java 侧在 {@link #options} 里换回真表。
 *
 * <p>⚠ {@code opts} 必须与 {@code args} <b>分开存</b>：{@code resolveArgs} 只做浅拷贝，
 * 被测方法会就地改写入参（{@code _resolveEntities} 合并实体、守卫链改 {@code e.name} / {@code e.type}），
 * 等 fn 跑完再序列化 {@code args} 记下来的就是后置状态而不是入参。
 *
 * <h2>{@code logs} 也是断言</h2>
 * 统一日志改造后每条守卫日志都带一个<b>别处观察不到的计数</b>
 * （{@code _fillFieldsFromPaths} 的 overridden、{@code _enforceRelationEndpoints} 的
 * swapped/retyped/dropped、{@code _attachOrphansFromPaths} 的 attached/created、
 * {@code _dropRedundantAncestorEdges} 的 dropped/edits），所以
 * {@link #assertCase} 除了逐字比产物还逐条比日志。日志通过
 * {@link GraphExtractor.LogSink} 收集（{@link #run}）——该接缝<b>只收 error 级</b>，
 * 对齐生成器打桩 {@code console.error} 的口径（{@code log.debug} 落 stdout、
 * {@code log.warn} 落 stderr 之外的通道，都不进 golden 的 {@code logs}）。
 *
 * <p>⚠ 日志行里有三类<b>不可移植</b>的内容，两侧都过一遍 {@link #eraseVolatile} 再比：
 * <ol>
 *   <li><b>ISO 时间戳</b>——Node 侧被生成器钉成 {@code FIXED_NOW}，Java 侧走
 *       {@code AppLog} 的真实墙钟，折成 {@code <iso>}；</li>
 *   <li><b>{@code "stack"} 字段</b>——V8 的调用栈里全是 Node 仓的绝对路径与行号，
 *       JVM 的栈帧无从对应，折成 {@code <stack>}；</li>
 *   <li><b>{@code "error"} 字段里的引擎文案</b>——{@code SyntaxError} / {@code TypeError}
 *       的措辞随 V8 版本漂移（{@code parsed.entities.map is not a function} 这类），
 *       按台账 #166 / #175 的既定口径折成 {@code <syntax>}；
 *       {@code socket hang up} / {@code LLM 请求超时（300s）} 这类<b>业务文案照样逐字比</b>。</li>
 * </ol>
 * {@code outputSnippet} / {@code responseSnippet} / {@code outputLength} 等预览字段<b>不擦</b>。
 *
 * <h2>为什么产物比对走 {@code Json.stringify} 而不是 {@code Json.write}</h2>
 * {@code _coerceEntity} 的 {@code confidence = Math.min(1, Math.max(0, e.confidence || 0.7))}
 * 在 {@code e.confidence === 'abc'} 时得 NaN，而 {@code JSON.stringify(NaN) === 'null'}。
 * {@link Json#write} 会写出非标准的 {@code NaN} ⇒ 必须用 {@link Json#stringify}。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.22。
 */
public final class GraphExtractorGolden {

    /** 十八段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。{@code Map.of} 最多十对 ⇒ 用 ofEntries。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.ofEntries(
            Map.entry("nameNorm", 42), Map.entry("coerce", 38), Map.entry("parse", 23),
            Map.entry("prompt", 11), Map.entry("resolve", 24), Map.entry("rename", 34),
            Map.entry("endpoints", 14), Map.entry("fields", 29), Map.entry("orphans", 18),
            Map.entry("ancestor", 21),
            Map.entry("llmCall", 16), Map.entry("batch", 9), Map.entry("pipeline", 12),
            Map.entry("content", 4), Map.entry("resumable", 19), Map.entry("crossChunk", 16),
            Map.entry("repair", 24), Map.entry("concurrency", 25));

    /** 十八段的固定顺序（与 golden 的 {@code sections} 数组双向守卫）。 */
    public static final List<String> SECTIONS = List.of(
            "nameNorm", "coerce", "parse", "prompt", "resolve",
            "rename", "endpoints", "fields", "orphans", "ancestor",
            "llmCall", "batch", "pipeline", "content", "resumable", "crossChunk", "repair",
            "concurrency");

    /** 十八段之和，写死以防「golden 与本类同时被改小」。 */
    public static final int CASE_TOTAL = 379;

    /** 确定性十段（3D-2a）。 */
    public static final List<String> DETERMINISTIC_SECTIONS = SECTIONS.subList(0, 10);

    /** 出网七段（3D-2b）。 */
    public static final List<String> NETWORK_SECTIONS = SECTIONS.subList(10, 17);

    /**
     * 第十八段（3D-2b 反向验证补的）：并发夹法与 gleaning 开关。
     *
     * <p>单独成段是因为这两个表达式在 K–Q 七段的<b>任何</b>断言面上都不可观测——worker 池的
     * 宽度既不改变调用序（两侧都是 doc 下标序）、也不改变产物，而 O 段对拍注入的还是单线程
     * FIFO executor。变异 {@code Number(x) || 3} 的 0 分支与上限 8 因此双双跑绿。
     */
    public static final List<String> CONCURRENCY_SECTIONS = SECTIONS.subList(17, 18);

    /** 生成器把 Node 的 {@code Date} 钉成的固定时刻。 */
    public static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    /** {@code opts} 里代表「v4 模板派生的资产 schema」的哨兵串。 */
    public static final String SCHEMA_SENTINEL = "@schema:v4";

    /** 只有 {@code has_child} 一条边的极简 schema。 */
    public static final String HAS_CHILD_ONLY_SENTINEL = "@schema:hasChildOnly";

    /** 没有 {@code has_child} 的极简 schema（{@code _attachOrphansFromPaths} 的头道门禁）。 */
    public static final String NO_HAS_CHILD_SENTINEL = "@schema:none";

    /** 组织图谱口径的极简 schema（3D-2b 出网段专用：进 prompt 只有几十字节，golden 不膨胀）。 */
    public static final String MINI_SCHEMA_SENTINEL = "@schema:mini";

    /**
     * 「两个键只有大小写不同」的极简关系表：钉住 {@code _discoverCrossChunkRelations} 的去重键
     * <b>不对 type 做 {@code toLowerCase}</b>（只对 source/target 做）。
     */
    public static final String MINI_CASE_SCHEMA_SENTINEL = "@schema:miniCase";

    /** {@code args.typeMap} 里代表常量实体表 {@code ENTITY_TYPES} 的哨兵串。 */
    public static final String ENTITY_TABLE_SENTINEL = "@table:entityTypes";

    /** {@code args.typeMap} 里代表常量关系表 {@code RELATION_TYPES} 的哨兵串。 */
    public static final String RELATION_TABLE_SENTINEL = "@table:relationTypes";

    /** v4 模板 starter ROOT 的 {@code properties.title}。 */
    public static final String ROOT_TITLE_V4 = "手机银行";

    /** JS 的 {@code undefined}：生成器把返回值 undefined 记成这个字符串。 */
    public static final TextNode UNDEFINED = TextNode.valueOf("__undefined__");

    /** V8 的 {@code SyntaxError} 文案擦除后的固定值。 */
    public static final String SYNTAX = "<syntax>";

    /** 生成器 {@code scrubMessage} 的前缀集（V8 的 JSON 解析文案开头那几个词）。 */
    private static final Pattern SYNTAX_PREFIX =
            Pattern.compile("^(Unexpected|Expected|Unterminated|Invalid|No content|Bad control|Illegal)");

    /** {@code failedDocs[].error} 里那段解析文案的前缀（与 {@link #PARSE_ERROR_PREFIX} 同值）。 */
    private static final String FAILED_DOC_PARSE_MARKER = "LLM 输出无法解析为实体 JSON: ";

    /** {@link #FIXED_NOW} 对应的 epoch 毫秒：注入的时钟两次读表都返回它 ⇒ {@code stats.timeMs} 恒 0。 */
    public static final long FIXED_EPOCH_MILLIS = java.time.Instant.parse(FIXED_NOW).toEpochMilli();

    private static final String PARSE_ERROR_PREFIX = "LLM 输出无法解析为实体 JSON: ";

    private static final String RESOURCE = "/parity/graphextractor-golden.json";
    private static final String TEMPLATE_RESOURCE = "/fixtures/template.intent.v4.json";

    /** 日志行首的 ISO 时间戳（Node 侧钉成 {@code FIXED_NOW}，Java 侧是真实墙钟）。 */
    private static final Pattern LOG_ISO =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z ");

    /** 日志 meta 里的 {@code "stack"} 字段：V8 的栈帧带 Node 仓绝对路径，无从逐字复现。 */
    private static final Pattern LOG_STACK =
            Pattern.compile("\"stack\":\"(?:[^\"\\\\]|\\\\.)*\"");

    /** 日志 meta 里的 {@code "durationMs"}：{@code log.timer()} 的实测耗时，每次跑都不一样。 */
    private static final Pattern LOG_DURATION =
            Pattern.compile("\"durationMs\":-?\\d+(?:\\.\\d+)?");

    /** 日志 meta 里的 {@code "error"} <b>字符串</b>字段（{@code errorFields} 的第一项）。 */
    private static final Pattern LOG_ERROR_VALUE =
            Pattern.compile("\"error\":\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** JS 引擎自带的错误名：措辞由 V8 决定，与 Jackson / JVM 的异常文案必然分叉。 */
    private static final Pattern ENGINE_ERROR =
            Pattern.compile("^(SyntaxError|TypeError|ReferenceError|RangeError): ");

    /** JS 的 {@code String.prototype.split}（保留尾部空段），给 {@code buildDocumentHeaderFormat} 用。 */
    private static final Pattern BLANK_LINE = Pattern.compile("\n\n");

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;
    private static ObjectNode template;

    private GraphExtractorGolden() {
    }

    /** 一次用例执行的两个产物：被测实例（已按 {@code opts} 造好）与收集到的 {@code console.error}。 */
    public record Run(GraphExtractor extractor, List<String> logs) { }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = GraphExtractorGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-graphextractor.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /** 一条用例的完整记录（{@code args} + {@code opts} + {@code result} + {@code logs}）。 */
    public static JsonNode record(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    public static List<String> names(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 用例的入参（{@code JSON.stringify} 后的紧凑串解析回来）。 */
    public static ObjectNode args(String section, String name) {
        JsonNode raw = record(section, name).get("args");
        assertThat(raw).as("golden.%s.%s 缺 args 字段", section, name).isNotNull();
        JsonNode parsed = Json.read(raw.asText());
        assertThat(parsed.isObject()).as("golden.%s.%s 的 args 应是对象", section, name).isTrue();
        return (ObjectNode) parsed;
    }

    /** {@code args.op}：解释器的分派键。 */
    public static String op(String section, String name) {
        String op = args(section, name).path("op").asText(null);
        assertThat(op).as("golden.%s.%s 的 args 缺 op 字段", section, name).isNotNull();
        return op;
    }

    /**
     * 构造 {@code GraphExtractor} 用的 options（哨兵已换回真表）。
     *
     * <p>三条哨兵与生成器的 {@code resolveArgs} 一一对应；其余键（本批只有 {@code rootTitle}）原样透传。
     * {@code rootTitle: null} 必须保持 null——Node 的 {@code rootTitle === undefined ? '手机银行' : null}
     * 与构造器里的 {@code truthy()} 判定合起来才是「无根名」那条支路。
     */
    public static ObjectNode options(String section, String name) {
        JsonNode raw = record(section, name).get("opts");
        ObjectNode resolved = Json.obj();
        if (raw == null || raw.isNull()) {
            return resolved;
        }
        JsonNode parsed = Json.read(raw.asText());
        parsed.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (value.isTextual() && "entityTypes".equals(key)) {
                if (SCHEMA_SENTINEL.equals(value.asText())) {
                    resolved.set(key, v4EntityTypes());
                } else if (MINI_SCHEMA_SENTINEL.equals(value.asText())) {
                    resolved.set(key, miniEntityTypes());
                } else {
                    resolved.set(key, value.deepCopy());
                }
                return;
            }
            if (value.isTextual() && "relationTypes".equals(key)) {
                if (SCHEMA_SENTINEL.equals(value.asText())) {
                    resolved.set(key, v4RelationTypes());
                } else if (MINI_SCHEMA_SENTINEL.equals(value.asText())) {
                    resolved.set(key, miniRelationTypes());
                } else if (MINI_CASE_SCHEMA_SENTINEL.equals(value.asText())) {
                    resolved.set(key, miniCaseRelationTypes());
                } else if (HAS_CHILD_ONLY_SENTINEL.equals(value.asText())) {
                    resolved.set(key, onlyRelation("has_child"));
                } else if (NO_HAS_CHILD_SENTINEL.equals(value.asText())) {
                    resolved.set(key, onlyRelation("related_to"));
                } else {
                    resolved.set(key, value.deepCopy());
                }
                return;
            }
            resolved.set(key, value.deepCopy());
        });
        return resolved;
    }

    private static ObjectNode onlyRelation(String type) {
        ObjectNode node = Json.obj();
        node.set(type, v4RelationTypes().get(type).deepCopy());
        return node;
    }

    /** 按 {@code opts} 造一个被测实例，并把它的 {@code console.error} 收进 {@link Run#logs()}。 */
    public static Run run(String section, String name) {
        record(section, name);
        List<String> logs = new ArrayList<>();
        return new Run(new GraphExtractor(options(section, name), null, logs::add), logs);
    }

    /**
     * 出网段（K–Q）的一次执行：被测实例 + 收进来的 {@code console.error} + 记下来的退避毫秒。
     *
     * <p>时钟钉成 {@link #FIXED_NOW}（两次读表同值 ⇒ {@code stats.timeMs} 恒 0），
     * executor 缺省是直接执行器（{@code Runnable::run}）⇒ worker 逐个跑到底，
     * 调用顺序 = doc 下标序，与 Node 的假 LLM 调度一致。
     */
    public record AsyncRun(GraphExtractor extractor, List<String> logs, List<Long> sleeps) { }

    public static AsyncRun runAsync(String section, String name, GraphExtractor.LlmCall llmCall) {
        return runAsync(section, name, llmCall, Runnable::run);
    }

    public static AsyncRun runAsync(String section, String name, GraphExtractor.LlmCall llmCall,
                                    Executor executor) {
        record(section, name);
        List<String> logs = new ArrayList<>();
        List<Long> sleeps = new ArrayList<>();
        GraphExtractor extractor = new GraphExtractor(options(section, name), llmCall, logs::add,
                sleeps::add, fixedClock(), executor == null ? Runnable::run : executor);
        return new AsyncRun(extractor, logs, sleeps);
    }

    /** 生成器把 Node 的 {@code Date} 钉成的固定时钟。 */
    public static GraphExtractor.Clock fixedClock() {
        return new GraphExtractor.Clock() {

            @Override
            public long nowMillis() {
                return FIXED_EPOCH_MILLIS;
            }

            @Override
            public String isoTimestamp() {
                return FIXED_NOW;
            }
        };
    }

    /** 用例的期望产物（{@code JSON.stringify} 后的紧凑串）。 */
    public static String expected(String section, String name) {
        JsonNode record = record(section, name);
        assertThat(record.has("throws"))
                .as("golden.%s.%s 是 throws 用例，Java 侧需单独断言", section, name)
                .isFalse();
        JsonNode result = record.get("result");
        assertThat(result).as("golden.%s.%s 缺 result 字段", section, name).isNotNull();
        return result.asText();
    }

    /** 用例的期望日志（已过 {@link #eraseVolatile}，与实际日志同口径）。 */
    public static List<String> expectedLogs(String section, String name) {
        List<String> lines = new ArrayList<>();
        record(section, name).path("logs").forEach(item -> lines.add(eraseVolatile(item.asText())));
        return lines;
    }

    /**
     * 擦掉日志行里三类不可移植的内容（见类注释「{@code logs} 也是断言」）。
     *
     * <p>⚠ 期望值与实际值<b>都要过</b>：Node 侧的时间戳是生成器钉的、栈是 V8 的，
     * Java 侧的时间戳是真实墙钟、栈是 JVM 的，只擦一侧等于没擦。
     */
    public static String eraseVolatile(String line) {
        if (line == null) {
            return null;
        }
        String erased = LOG_STACK.matcher(line).replaceAll("\"stack\":\"<stack>\"");
        erased = LOG_DURATION.matcher(erased).replaceAll("\"durationMs\":<ms>");
        java.util.regex.Matcher errors = LOG_ERROR_VALUE.matcher(erased);
        StringBuilder folded = new StringBuilder();
        while (errors.find()) {
            String value = errors.group(1);
            String replacement = ENGINE_ERROR.matcher(value).find()
                    || !scrubMessage(value).equals(value) ? SYNTAX : value;
            errors.appendReplacement(folded,
                    java.util.regex.Matcher.quoteReplacement("\"error\":\"" + replacement + "\""));
        }
        errors.appendTail(folded);
        return LOG_ISO.matcher(folded.toString()).replaceFirst("<iso> ");
    }

    /** {@code parseCase} 的擦除：{@code parseError} 的<b>值</b>整体折成固定前缀 + {@code <syntax>}。 */
    public static JsonNode eraseParseError(JsonNode parsed) {
        if (parsed instanceof ObjectNode object && object.path("parseError").isTextual()
                && !object.path("parseError").asText().isEmpty()) {
            object.put("parseError", PARSE_ERROR_PREFIX + SYNTAX);
        }
        return parsed;
    }

    // ── 后置状态的统一形状（与生成器的 state() 逐字同构）──

    public static ObjectNode state(JsonNode out) {
        ObjectNode node = Json.obj();
        node.set("out", out == null ? NullNode.getInstance() : out);
        return node;
    }

    public static ObjectNode state(JsonNode out, List<ObjectNode> entities) {
        ObjectNode node = state(out);
        node.set("entities", arrayOf(entities));
        return node;
    }

    public static ObjectNode state(JsonNode out, List<ObjectNode> entities, List<ObjectNode> relations) {
        ObjectNode node = state(out, entities);
        node.set("relations", arrayOf(relations));
        return node;
    }

    /** {@code Object.keys(obj)}。 */
    public static ArrayNode keys(JsonNode object) {
        ArrayNode array = Json.arr();
        object.fieldNames().forEachRemaining(array::add);
        return array;
    }

    /** ⚠ 列表里可以有 Java {@code null}（golden 的 {@code alignDropsMissingSourceOrTarget} 就传了 {@code null} 边）。 */
    public static ArrayNode arrayOf(List<ObjectNode> items) {
        ArrayNode array = Json.arr();
        items.forEach(item -> array.add(item == null ? NullNode.getInstance() : item));
        return array;
    }

    /** JS 的 {@code String} 返回值（{@code null} 是 JS 的 {@code null}，不是 {@code "null"}）。 */
    public static JsonNode text(String value) {
        return value == null ? NullNode.getInstance() : TextNode.valueOf(value);
    }

    public static JsonNode number(double value) {
        return DoubleNode.valueOf(value);
    }

    public static JsonNode integer(int value) {
        return IntNode.valueOf(value);
    }

    // ── args 里的实参取用（实体 / 关系必须是可就地改写的 ObjectNode，列表必须是可 add 的）──

    public static List<ObjectNode> objectList(JsonNode array) {
        List<ObjectNode> items = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                items.add(item.isNull() ? null : (ObjectNode) item);
            }
        }
        return items;
    }

    /** {@code args.entities}（缺省 → 空表，与生成器的 {@code a.entities || []} 同口径）。 */
    public static List<ObjectNode> entities(JsonNode args) {
        return objectList(args.get("entities"));
    }

    public static List<ObjectNode> relations(JsonNode args) {
        return objectList(args.get("relations"));
    }

    public static List<JsonNode> docs(JsonNode args) {
        List<JsonNode> items = new ArrayList<>();
        JsonNode array = args.get("docs");
        if (array != null && array.isArray()) {
            array.forEach(items::add);
        }
        return items;
    }

    public static List<JsonNode> batch(JsonNode args) {
        List<JsonNode> items = new ArrayList<>();
        JsonNode array = args.get("batch");
        if (array != null && array.isArray()) {
            array.forEach(items::add);
        }
        return items;
    }

    /** {@code parseCase} 的默认 batch：{@code args.batch} 缺省时用 golden 顶层的 {@code defaultBatch}。 */
    public static List<JsonNode> parseBatch(JsonNode args) {
        if (args.has("batch")) {
            return batch(args);
        }
        List<JsonNode> items = new ArrayList<>();
        value("defaultBatch").forEach(items::add);
        return items;
    }

    /** JS 的 {@code s.split(sep)}（保留尾部空段）。 */
    public static List<String> jsSplit(String text, Pattern separator) {
        List<String> parts = new ArrayList<>();
        for (String part : separator.split(text, -1)) {
            parts.add(part);
        }
        return parts;
    }

    public static Pattern blankLine() {
        return BLANK_LINE;
    }

    // ── golden 顶层的全局量（都是 {@code JSON.stringify} 后的紧凑串）──

    public static String compact(String key) {
        JsonNode node = loadGolden().path(key);
        assertThat(node.isTextual()).as("golden.%s 应是字符串", key).isTrue();
        return node.asText();
    }

    public static JsonNode value(String key) {
        return Json.read(compact(key));
    }

    public static ObjectNode v4EntityTypes() {
        return (ObjectNode) value("v4EntityTypes");
    }

    public static ObjectNode v4RelationTypes() {
        return (ObjectNode) value("v4RelationTypes");
    }

    public static ObjectNode miniEntityTypes() {
        return (ObjectNode) value("miniEntityTypes");
    }

    public static ObjectNode miniRelationTypes() {
        return (ObjectNode) value("miniRelationTypes");
    }

    public static ObjectNode miniCaseRelationTypes() {
        return (ObjectNode) value("miniCaseRelationTypes");
    }

    /**
     * R 段的自证防线：golden 顶层记着生成器<b>从 Node 源码里机械抽取</b>的两段原文
     * （{@code tools/graph-extractor.js} 的 {@code var concurrency = …} 与
     * {@code if (opts.gleaning !== false)}）。这里逐字对拍 ⇒ Java 的转录
     * （{@link GraphExtractor#clampConcurrency} / {@link GraphExtractor#gleaningEnabled}）
     * 与 Node 的原文两端都被钉住；Node 改了那两行，生成器的正则会失配并直接报错。
     */
    public static void assertExtractedExpressions() {
        assertThat(compact("concurrencyExpr"))
                .as("golden.concurrencyExpr 应是 Node 源码里抽取的并发夹法原文")
                .isEqualTo("Math.max(1, Math.min(Number(opts.concurrency) || 3, 8))");
        assertThat(compact("gleaningExpr"))
                .as("golden.gleaningExpr 应是 Node 源码里抽取的 gleaning 门禁原文")
                .isEqualTo("opts.gleaning !== false");
    }

    /** golden 顶层的 {@code llmRoutes}：{@code {route, custom, noKey, noModel}} 四种路由形状。 */
    public static ObjectNode llmRoutes() {
        return (ObjectNode) value("llmRoutes");
    }

    /** 一条用例的 {@code opts.llmRoute}（生成器已把路由名解析成对象）。 */
    public static JsonNode route(String section, String name) {
        return record(section, name).path("opts").isTextual()
                ? Json.read(record(section, name).path("opts").asText()).get("llmRoute")
                : null;
    }

    public static ObjectNode template() {
        if (template == null) {
            try (InputStream stream = GraphExtractorGolden.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
                assertThat(stream).as("%s 应存在于 test resources", TEMPLATE_RESOURCE).isNotNull();
                template = (ObjectNode) Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return template.deepCopy();
    }

    /**
     * 常量与派生表的双向守卫：
     * <ul>
     *   <li>{@code ENTITY_TYPES} / {@code RELATION_TYPES} 必须与 golden 的
     *       {@code entityTypesDefault} / {@code relationTypesDefault} 逐字相同
     *       （键序即 {@code Object.keys} 序，会直接进 prompt）；</li>
     *   <li>{@link AssetRules#deriveEntityTypes} / {@link AssetRules#deriveRelationTypes}
     *       必须与 golden 的 {@code v4EntityTypes} / {@code v4RelationTypes} 逐字相同——
     *       这一条顺带把批次 3B-2 的 {@code AssetRules} 与 Node 的
     *       {@code routes/org-graph.js:240 deriveEntityTypes} 对上了。</li>
     * </ul>
     */
    public static void assertConstants() {
        assertThat(Json.stringify(GraphExtractor.ENTITY_TYPES))
                .as("GraphExtractor.ENTITY_TYPES 应与 golden.entityTypesDefault 逐字相同")
                .isEqualTo(compact("entityTypesDefault"));
        assertThat(Json.stringify(GraphExtractor.RELATION_TYPES))
                .as("GraphExtractor.RELATION_TYPES 应与 golden.relationTypesDefault 逐字相同")
                .isEqualTo(compact("relationTypesDefault"));
        assertThat(Json.stringify(AssetRules.deriveEntityTypes(template())))
                .as("AssetRules.deriveEntityTypes 应与 golden.v4EntityTypes 逐字相同")
                .isEqualTo(compact("v4EntityTypes"));
        assertThat(Json.stringify(AssetRules.deriveRelationTypes(template())))
                .as("AssetRules.deriveRelationTypes 应与 golden.v4RelationTypes 逐字相同")
                .isEqualTo(compact("v4RelationTypes"));
    }

    // ── 断言入口 ──

    /**
     * 产物逐字全比 + 日志逐条全比，并把该用例记进覆盖表。
     *
     * <p>⚠ 日志两侧都要过 {@link #eraseVolatile}：Node 侧带的是 V8 的栈帧与引擎文案，
     * Java 侧带的是 JVM 的栈帧与 Jackson 的异常文案（{@code JsonParseException} /
     * {@code JsonEOFException} 随版本与 {@code StreamReadFeature} 配置漂移），只擦一侧等于没擦。
     */
    public static void assertCase(String section, String name, JsonNode result, List<String> actualLogs) {
        assertThat(Json.stringify(result))
                .as("golden.%s.%s：产物逐字对拍", section, name)
                .isEqualTo(expected(section, name));
        List<String> erased = new ArrayList<>();
        actualLogs.forEach(line -> erased.add(eraseVolatile(line)));
        assertThat(erased)
                .as("golden.%s.%s：error 级日志逐条对拍", section, name)
                .containsExactlyElementsOf(expectedLogs(section, name));
        markCovered(section, name);
    }

    /**
     * 出网段的产物断言：{@code result} 逐字全比 + {@code logs} 逐条全比 + {@code sleeps} 全比。
     *
     * <p>⚠ {@code failedDocs[].error} 里嵌着解析文案，两侧都要擦（生成器 {@code scrubFailedDocs}，
     * 本类 {@link #scrubFailedDocs}），否则 Jackson 与 V8 的措辞差异会顶穿对拍。
     */
    public static void assertAsyncResult(String section, String name, JsonNode result, AsyncRun run) {
        assertThat(Json.stringify(scrubFailedDocs(result)))
                .as("golden.%s.%s：产物逐字对拍", section, name)
                .isEqualTo(expected(section, name));
        assertLogs(section, name, run.logs());
        assertThat(run.sleeps())
                .as("golden.%s.%s：重试退避毫秒序列", section, name)
                .containsExactlyElementsOf(expectedSleeps(section, name));
        markCovered(section, name);
    }

    /** 出网段的 {@code throws} 断言：{@code {name, message}} 逐字比（message 过 {@link #scrubMessage}）。 */
    public static void assertThrown(String section, String name, Throwable error, AsyncRun run) {
        JsonNode expected = record(section, name).get("throws");
        assertThat(expected).as("golden.%s.%s 应是 throws 用例", section, name).isNotNull();
        ObjectNode actual = Json.obj();
        actual.put("name", jsNameOf(error));
        actual.put("message", scrubMessage(error.getMessage()));
        assertThat(Json.stringify(actual))
                .as("golden.%s.%s：抛出的 {name, message}", section, name)
                .isEqualTo(Json.stringify(expected));
        assertLogs(section, name, run.logs());
        assertThat(run.sleeps())
                .as("golden.%s.%s：重试退避毫秒序列", section, name)
                .containsExactlyElementsOf(expectedSleeps(section, name));
        markCovered(section, name);
    }

    /** 该用例应当抛出；没抛就是红（防「golden 记了 throws 而 Java 静默返回」）。 */
    public static void assertThrowsAsync(String section, String name, AsyncRun run,
                                         java.util.function.Supplier<Object> call) {
        JsonNode expected = record(section, name).get("throws");
        assertThat(expected).as("golden.%s.%s 应是 throws 用例", section, name).isNotNull();
        try {
            Object value = call.get();
            org.assertj.core.api.Assertions.fail("golden.%s.%s 期望抛出 %s，实际返回 %s",
                    section, name, expected.path("name").asText(), Json.stringify(Json.read(String.valueOf(value))));
        } catch (RuntimeException error) {
            assertThrown(section, name, error, run);
        }
    }

    private static void assertLogs(String section, String name, List<String> actualLogs) {
        List<String> erased = new ArrayList<>();
        actualLogs.forEach(line -> erased.add(eraseVolatile(line)));
        assertThat(erased)
                .as("golden.%s.%s：error 级日志逐条对拍", section, name)
                .containsExactlyElementsOf(expectedLogs(section, name));
    }

    /**
     * golden 的 {@code sleeps}：重试退避的毫秒序列。
     *
     * <p>⚠ 生成器写的是 {@code compact(sleeps)}——一个 <b>JSON 字符串</b>（{@code "[2000]"}），
     * 不是数组，所以要先 {@code Json.read} 回来；且「只在非空时写」⇒ 缺省等价于空表。
     */
    public static List<Long> expectedSleeps(String section, String name) {
        List<Long> sleeps = new ArrayList<>();
        JsonNode raw = record(section, name).get("sleeps");
        if (raw == null || raw.isNull()) {
            return sleeps;
        }
        assertThat(raw.isTextual()).as("golden.%s.%s 的 sleeps 应是 JSON 字符串", section, name).isTrue();
        Json.read(raw.asText()).forEach(item -> sleeps.add((long) item.asDouble()));
        return sleeps;
    }

    /** JS 的 {@code error.name}：{@code LlmCallException} 自带，其余一律 {@code Error}。 */
    public static String jsNameOf(Throwable error) {
        return error instanceof GraphExtractor.LlmCallException call ? call.jsName() : "Error";
    }

    /**
     * 生成器 {@code scrubMessage} 的逐字翻版：V8 与 Jackson 的 JSON 解析文案都不可移植，
     * 折成 {@code <syntax>}；其余消息（{@code socket hang up} / {@code LLM 请求超时（300s）} /
     * {@code No documents provided}）原样比。
     *
     * <p>{@link #eraseVolatile} 复用它来判日志 meta 里的 {@code "error"} 字符串，
     * 另外再叠一层 {@link #ENGINE_ERROR}（{@code TypeError: … is not a function} 这类
     * 不含 {@code JSON} 字样的引擎文案同样不可移植）。
     */
    public static String scrubMessage(String message) {
        String text = message == null ? "" : message;
        if (SYNTAX_PREFIX.matcher(text).find() || text.toUpperCase(java.util.Locale.ROOT).contains("JSON")) {
            return SYNTAX;
        }
        return text;
    }

    /**
     * 生成器 {@code scrubFailedDocs} 的逐字翻版：把 {@code failedDocs[].error} 里
     * {@code LLM 输出无法解析为实体 JSON: } 之后的部分整体折成 {@code <syntax>}。
     */
    public static JsonNode scrubFailedDocs(JsonNode result) {
        if (result == null) {
            return null;
        }
        // 生成器的 scrubFailedDocs 作用在**方法返回值**上；对拍时它被包在 state 的 `out` 里
        // （O 段的 state 形状是 {out, calls, hooks}），所以两处都要擦。
        scrubFailedDocsIn(result.get("failedDocs"));
        JsonNode out = result.get("out");
        if (out != null && out.isObject()) {
            scrubFailedDocsIn(out.get("failedDocs"));
        }
        return result;
    }

    private static void scrubFailedDocsIn(JsonNode failedDocs) {
        if (failedDocs == null || !failedDocs.isArray()) {
            return;
        }
        for (JsonNode failure : failedDocs) {
            JsonNode error = failure.get("error");
            if (error != null && error.isTextual()) {
                String text = error.asText();
                int index = text.indexOf(FAILED_DOC_PARSE_MARKER);
                if (index >= 0) {
                    ((ObjectNode) failure).put("error",
                            text.substring(0, index) + FAILED_DOC_PARSE_MARKER + SYNTAX);
                }
            }
        }
    }

    // ── 守卫 ──

    /** 段守卫：键数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
    }

    /** 全局守卫：{@code caseCounts.total} 必须等于十段之和，且与夹具写死的总数一致。 */
    public static void assertTotal() {
        int sum = CASE_COUNTS.values().stream().mapToInt(Integer::intValue).sum();
        assertThat((int) loadGolden().path("caseCounts").path("total").asDouble())
                .as("golden.caseCounts.total 应是十段之和")
                .isEqualTo(sum)
                .isEqualTo(CASE_TOTAL);
        assertThat(loadGolden().path("fixedNow").asText()).isEqualTo(FIXED_NOW);
        assertThat(loadGolden().path("schemaSentinel").asText()).isEqualTo(SCHEMA_SENTINEL);
        assertThat(loadGolden().path("entityTableSentinel").asText()).isEqualTo(ENTITY_TABLE_SENTINEL);
        assertThat(loadGolden().path("relationTableSentinel").asText()).isEqualTo(RELATION_TABLE_SENTINEL);
        assertThat(loadGolden().path("rootTitleV4").asText()).isEqualTo(ROOT_TITLE_V4);
        List<String> sections = new ArrayList<>();
        loadGolden().path("sections").forEach(item -> sections.add(item.asText()));
        assertThat(sections).containsExactlyElementsOf(SECTIONS);
        assertThat(CASE_COUNTS.keySet()).containsExactlyInAnyOrderElementsOf(SECTIONS);
        CASE_COUNTS.forEach((section, count) -> assertThat(section(section).size())
                .as("golden.%s 的用例数", section)
                .isEqualTo(count));
    }

    public static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 覆盖守卫（双向）：golden 的每个键都必须被断言过，Java 侧也不能断言 golden 里没有的名字。
     * 新增 golden 用例而忘了对拍会红；删掉一个断言也会红。
     */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = COVERED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
            List<String> unknown = new ArrayList<>();
            seen.forEach(name -> {
                if (!section(section).has(name)) {
                    unknown.add(name);
                }
            });
            assertThat(unknown).as("Java 侧断言了 golden.%s 里不存在的用例", section).isEmpty();
        }
    }
}
