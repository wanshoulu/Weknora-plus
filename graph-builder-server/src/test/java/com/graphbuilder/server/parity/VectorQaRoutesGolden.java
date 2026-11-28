package com.graphbuilder.server.parity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vectorqa.VectorQaConfig;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.core.vectorqa.VectorQaTexts;
import com.graphbuilder.core.vectorqa.VectorQaWorker;
import com.graphbuilder.core.vectorqa.VectorQaWorkbook;
import com.graphbuilder.server.adapter.PoiWorkbookReader;
import com.graphbuilder.server.service.VectorQaJobRegistry;
import com.graphbuilder.server.service.VectorQaLogSink;
import com.graphbuilder.server.service.VectorQaMaintenance;
import com.graphbuilder.server.service.VectorQaService;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;
import com.graphbuilder.server.spi.WorkbookReader;
import com.graphbuilder.server.web.VectorQaHttpRequest;
import com.graphbuilder.server.web.VectorQaHttpResponse;
import com.graphbuilder.server.web.VectorQaRouter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 V7 的对拍夹具：装载 {@code parity/dump-vectorqa.js --routes-out} 在 <b>Node 版
 * {@code routes/vector-qa.js} 的 19 个端点</b>上实跑产出的 <b>L 段</b> golden（182 例），
 * 并在 Java 侧<b>逐句回放</b>每条用例自己记下的脚本。
 *
 * <p><b>为什么是「回放脚本」而不是「回放入参」</b>：前面几段（A/B/…/K）的用例都是
 * 「一组入参 → 一个产物」的纯函数对拍，{@code args} 就是全部真相。L 段不是——一条用例是
 * <b>一串有状态的动作</b>（铺任务目录、装假件、打几发 HTTP、排空队列、再拍观测面），
 * 只记最后一发的入参等于把前面九步全丢掉。于是生成器把 {@code ctx.*} 助手的每次调用
 * <b>顺手记进 {@code args.script}</b>（不是手写的第二份真相，是调用的副产品），
 * 本类照着那份脚本一句一句重放。生成器改了用例 ⇒ 脚本变 ⇒ 这里不可能「照旧绿」。
 *
 * <p><b>四处跨语言的对位取舍</b>（都写进 docs/03 §3.39）：
 * <ol>
 *   <li><b>假 embedding 服务的状态是「全局」的</b>：Node 的 {@code rtEmbed}
 *       是生成器模块级变量，{@code rtCase} <b>只</b>重置 {@code rtSpawn} 与 {@code rtLogs}，
 *       <b>不</b>重置 {@code rtEmbed} ⇒ 一条没装假件的用例会<b>继承上一条</b>的
 *       {@code calls} 与 {@code spec}（golden 里 {@code bodyOver20MbIs413} 之类明明没碰
 *       embedding，{@code sideEffects.embed} 却是 {@code [{"op":"status"}]}，就是这么来的）。
 *       Java 侧照抄这个「泄漏」：{@link #EMBEDDING} 是<b>静态单例</b>，
 *       182 例必须<b>按 golden 的插入序在同一个 JVM 里连着跑</b>。
 *       ⇒ 这也是本段<b>只有一个测试类</b>的原因：拆成读 / 写两个类，
 *       JUnit 不保证类间顺序，第 94 例继承到的状态就不对了；</li>
 *   <li><b>沙箱目录名的全局序号抹平</b>：Node 的沙箱是
 *       {@code <workDir>/sandbox/<全局计数>-rt-<用例名>}，那个计数是生成器<b>整轮</b>累加的
 *       （A…K 段也在用），Java 侧无从复现 ⇒ 两侧同时把 {@code sandbox/\d+-rt-} 归一成
 *       {@code sandbox/rt-}（{@link #SANDBOX_COUNTER}）。归一的只是<b>目录名里的序号</b>，
 *       任务 ID（{@code vq-<毫秒>-<随机>}）两侧都由钉死的时钟 + ticking 随机源给出，逐字相同；</li>
 *   <li><b>子进程的「稍后退出」用延时近似</b>：Node 的假 child 在
 *       {@code setImmediate} 里跑 worker、发消息、再 {@code emit('close')}——
 *       而 {@code rtCall} 的 Promise 是在 {@code res.end()} 里<b>同步</b> resolve 的，
 *       于是「响应已发出、子进程还没退」这个先后关系在 Node 是<b>确定</b>的。
 *       Java 没有 setImmediate，改用 {@link #CHILD_EXIT_DELAY_MS} 的延时退出：
 *       观测面在 {@code handle()} 返回后立刻拍（≪ 延时），{@code settle} 的超时又远大于延时
 *       ⇒ 同一个先后关系被复现。这是<b>时间近似</b>而不是语义等价，
 *       所以延时取值必须同时满足「大于一次观测的耗时」与「小于 settle 的超时」。</li>
 *   <li><b>Node 的两级延迟，Java 侧分成两种等待</b>：Node 是单线程，假件的两半落在
 *       <b>不同</b>的延迟级别上。<b>①「向量化」是微任务级</b>：{@code pumpEmbed} 起的是一条
 *       Promise 链，任何一次 {@code await} 都会把它排空——所以
 *       {@code uploadTestsetCsvIsAccepted} 脚本里<b>一个 settle 都没有</b>、{@code stateAfter}
 *       却是四个 false。<b>②「假子进程」是 {@code setImmediate} 级</b>：整个身子
 *       （跑 worker / 发消息 / 发 stderr / 自然退出）以及 {@code kill} 触发的那次
 *       {@code emit('close')} 全在 immediate 队列里，<b>只有走完整整一轮事件循环才推进</b>——
 *       而脚本里唯一会走完一轮的地方是 {@code settle}（外加 {@code bootstrap} /
 *       {@code readyRun} / {@code readyTestset} 尾巴上那次 {@code rtSettle}）。
 *       于是 {@code cancelQueuedRunWritesCancelledFileAtOnce} 能把「{@code kill('SIGTERM')}
 *       已发出、子进程还没退」拍下来（{@code runActive:true}）：{@code POST /cancel} 之后
 *       那发 GET 的 handler 是<b>同步</b>的，{@code res.end()} 经 nextTick 就 resolve，
 *       脚本一路微任务走到 observe，事件循环<b>一轮都没走完</b>。
 *       Java 侧对位成两种等待：{@code call} 之后只等<b>向量化</b>一侧静默
 *       （{@link #DRAIN_AFTER_CALL_MILLIS}，见 {@code drainEmbeds}），运行那一侧一律留给
 *       {@code settle}；子进程的退出（自然的与被 kill 的）统一延时
 *       {@link #CHILD_EXIT_DELAY_MS}，取值只要「大于从 launch 到 observe 的无 settle 路径耗时、
 *       小于 {@link #SETTLE_SHORT_MILLIS}」即可。两条都已按 golden 全量核过：凡是
 *       {@code stateAfter} 非静默的 16 例，脚本里必有一个 {@code hang} 或 {@code neverExit}；
 *       凡是子进程自然退出的例，launch 与 observe 之间必有一次 {@code settle}。</li>
 * </ol>
 *
 * <p><b>观测面</b>：每例恰好一个 {@code final:true} 的 {@code observe}，11 个基础键
 * （{@code method, url, handled, status, headers, bodyKind, body, bodyKeys, filesAfter,
 * stateAfter, sideEffects}）+ 至多几个附加键（{@code taskJsonAfter} / {@code taskFileAfter} /
 * {@code runFileAfter} / {@code runParams} / {@code taskFileUnchanged} / {@code logLineCount}），
 * 结构化的一面<b>全是 {@code JSON.stringify} 后的字符串</b>（与生成器的 {@code compact()} 同口径），
 * 于是「键序」也参与比对。
 *
 * <p>golden 重算方式见 docs/03 §3.39。
 */
public final class VectorQaRoutesGolden {

    private VectorQaRoutesGolden() {
    }

    // ══════════════════════ 常量 ══════════════════════

    private static final String RESOURCE = "/parity/vectorqa-routes-golden.json";

    /** 二进制夹具目录（{@code parity/build-binary-fixtures.js} 生成、提交进仓库）。 */
    private static final String FIXTURES = "/fixtures/";

    /** L 段用例数。 */
    public static final int TOTAL = 182;

    /** 读面（前 93 例：L0 路由骨架 / L1 env+tasks / L2 task / L3 items / L3b export+matrix / L4 suggest / L5 500 / L6 runDetail）。 */
    public static final int READ_TOTAL = 93;

    /** 写面（后 89 例：W1 createTask … W9 delete+maintenance）。 */
    public static final int WRITE_TOTAL = 89;

    /** 机械抽取串的条数（{@code routeSources}，见 {@code VectorQaRouteSources}）。 */
    public static final int SOURCE_COUNT = 93;

    /** 生成器把 Node 的 {@code Date} 钉成的固定时刻（与 core / B 段同一个值）。 */
    public static final String FIXED_NOW = "2026-11-11T01:02:03.456Z";

    /** {@link #FIXED_NOW} 的毫秒数。 */
    public static final long FIXED_MILLIS = 1794358923456L;

    /** {@code const RT_SOURCE_FIXTURE}。 */
    public static final String SOURCE_FIXTURE = "vq-routes.xlsx";

    /** {@code const RT_TESTSET_FIXTURE}。 */
    public static final String TESTSET_FIXTURE = "vq-routes-testset.xlsx";

    /** {@code const RT_TASK_NAME}。 */
    public static final String TASK_NAME = "L 段语料";

    /** {@code const RT_PID}：假子进程的 pid（写进运行记录的 {@code pid} 键）。 */
    public static final int PID = 4242;

    /** {@code const RT_PREFIX}。 */
    public static final String PREFIX = "/api/vector-qa";

    /**
     * 子进程「稍后退出」的延时（毫秒）。见类注释取舍 ③：必须大于一次观测的耗时、
     * 小于 {@link #SETTLE_DEFAULT_MILLIS}。
     */
    static final long CHILD_EXIT_DELAY_MS = 120L;

    /**
     * 一发 {@code call} 之后等<b>向量化</b>一侧静默的上限（毫秒）。见类注释取舍 ④。
     *
     * <p>只需要覆盖「假 embedding 跑完一批 + 登记处落盘」这点活（毫秒级），取 250 是留了
     * 两个数量级的余量；装了 {@code hang} 的那几例永远等不到静默、每发 call 都要白等满这一段
     * ⇒ 取值不能大。与 {@link #CHILD_EXIT_DELAY_MS} <b>没有</b>大小关系上的约束
     * （那一级只由 {@code settle} 推进）。
     */
    static final long DRAIN_AFTER_CALL_MILLIS = 250L;

    /**
     * {@code script.code} 的三值口径：
     * {@code child.emit('close', script.code === undefined ? 0 : script.code, …)}
     * ——键<b>缺席</b>给 {@code 0}，键在而值是 {@code null} 给 {@code null}（被信号结束时就是这样）。
     *
     * <p>⚠ 这里<b>不能</b>写成嵌套三元：{@code cond ? node.asInt() : (has ? null : 0)} 的第二支是
     * {@code int}、第三支是 {@code Integer} ⇒ JLS 15.25 判成<b>数值</b>条件表达式、
     * 对第三支做二元数值提升 ⇒ {@code null} 被拆箱成 NPE；而这个 NPE 发生在假子进程
     * <b>自己的线程</b>上（无声无息地死掉，运行记录永远停在 {@code queued}）。
     */
    private static Integer exitCodeOf(ObjectNode script) {
        if (!script.has("code")) {
            return Integer.valueOf(0);
        }
        JsonNode node = script.get("code");
        return node.isNull() ? null : Integer.valueOf(node.asInt());
    }

    /** {@code script.signal === undefined ? null : script.signal}。 */
    private static String exitSignalOf(ObjectNode script) {
        return script.hasNonNull("signal") ? script.get("signal").asText() : null;
    }

    /** {@code rtSettle(routes)}（无 {@code limit}）的超时。 */
    static final long SETTLE_DEFAULT_MILLIS = 3_000L;

    /** {@code rtSettle(routes, 3)} 的超时。 */
    static final long SETTLE_SHORT_MILLIS = 400L;

    /** 假 embedding 服务永久阻塞时用来「挂住」的闩（守护线程，进程退出即弃）。 */
    private static final List<CountDownLatch> HANGS = new CopyOnWriteArrayList<>();

    /** Node 沙箱目录名里的全局计数（Java 不可复现）⇒ 两侧一起归一掉。 */
    private static final Pattern SANDBOX_COUNTER = Pattern.compile("sandbox/\\d+-rt-");

    /** 日志擦除的第 ② 步：把「某个 Error/Exception 类名 + 冒号 + 消息」整段折成哨兵。 */
    private static final Pattern LOG_ERROR =
            Pattern.compile("(?:[A-Za-z_$][\\w$]*\\.)*[A-Za-z_$][\\w$]*(?:Error|Exception)(?::[^\\n]*)?");

    /** {@code const RT_VECTORS}：按文本序号循环取，于是「同一段语料两次跑」永远同向量。 */
    static final double[][] VECTORS = {
            {1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {0.9, 0.1, 0}, {0.1, 0.9, 0},
            {0, 0.1, 0.9}, {0.6, 0.6, 0.2}, {0.62, 0.58, 0.2},
    };

    /** {@code const RT_CONFIG}（<b>未</b> normalize 的那份；{@code emptyValues} 由 normalize 补）。 */
    static final String CONFIG_JSON = "{\"sheet\":\"功能树\",\"idColumn\":\"功能ID\",\"nameColumn\":\"功能名称\","
            + "\"fields\":[{\"column\":\"问题\",\"kind\":\"query\",\"separators\":[\"；\"],"
            + "\"inLibrary\":false,\"asQuery\":true},"
            + "{\"column\":\"答案\",\"kind\":\"answer\",\"separators\":[],"
            + "\"inLibrary\":true,\"asQuery\":false}],"
            + "\"intentColumn\":\"意图\",\"intentValues\":[\"是\"]}";

    /** {@code RT_CLEARED_KEYS}：子进程「看不见」的八个模型 Key。 */
    static final List<String> CLEARED_KEYS = List.of(
            "QWEN_KEY", "DEEPSEEK_KEY", "KIMI_KEY", "GLM_KEY", "VOLCANO_KEY",
            "SILICONFLOW_KEY", "QWEN_EMBEDDING_API_KEY", "LLM_KEY");

    /** 覆盖守卫（本类只有一个测试类 ⇒ 不存在跨类共享可变集合的排序问题）。 */
    private static final Set<String> COVERED = new LinkedHashSet<>();

    private static JsonNode root;

    /** 假 embedding 服务：<b>静态</b>，状态跨用例继承（见类注释取舍 ①）。 */
    static final FakeEmbedding EMBEDDING = new FakeEmbedding();

    /** 表格解析：POI（B 段已逐字对拍过 SheetJS）。 */
    static final WorkbookReader WORKBOOK = new PoiWorkbookReader();

    /**
     * 起一条守护线程（不挡 JVM 退出）——<b>一个假子进程一条</b>。
     *
     * <p>⚠ 这里刻意<b>不用</b>共享的 {@code ScheduledThreadPoolExecutor}：真子进程之间互不争用，
     * 而线程池的核心线程数是一道<b>上界</b>。一旦两条 {@code close()} 同时在跑（其中一条可能
     * 真跑一遍 worker，几十毫秒；{@code terminate()} 的退出也排在同一个池上），
     * 第三条就得在队列里等——这段等待直接吃 {@code settle} 的超时预算，于是
     * 「子进程该退出的时候还没退出」变成一种<b>随机器负载浮动</b>的偶发红
     * （实测过 {@code createRunChildSignalWritesSignalName} 与
     * {@code cancelQueuedRunWritesCancelledFileAtOnce} 两例在两次运行之间翻脸）。
     * 一进程一线程把上界彻底拿掉，也更贴 OS 的进程模型。
     */
    private static Thread childThread(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    // ══════════════════════ golden 装载 ══════════════════════

    public static synchronized JsonNode root() {
        if (root == null) {
            root = Json.parseStrict(new String(resource(RESOURCE), StandardCharsets.UTF_8));
        }
        return root;
    }

    /** {@code routes}：<b>dict</b>，插入序 = 生成器的执行序（回放必须按这个序）。 */
    public static ObjectNode routes() {
        JsonNode node = root().path("routes");
        assertThat(node.isObject()).as("golden.routes 应是对象").isTrue();
        return (ObjectNode) node;
    }

    /** golden 的用例名（插入序）。 */
    public static List<String> names() {
        List<String> out = new ArrayList<>();
        routes().fieldNames().forEachRemaining(out::add);
        return out;
    }

    public static ObjectNode record(String name) {
        JsonNode node = routes().path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    /** 用例的 {@code args}（golden 里存的是 {@code JSON.stringify} 后的<b>字符串</b>）。 */
    public static ObjectNode args(String name) {
        JsonNode node = record(name).path("args");
        assertThat(node.isTextual()).as("golden.routes.%s.args 应是字符串", name).isTrue();
        JsonNode parsed = Json.parseStrict(node.asText());
        assertThat(parsed.isObject()).as("golden.routes.%s.args 解析后应是对象", name).isTrue();
        return (ObjectNode) parsed;
    }

    /** {@code args.script}：本类回放的<b>唯一</b>真相。 */
    public static ArrayNode script(String name) {
        JsonNode node = args(name).path("script");
        assertThat(node.isArray()).as("golden.routes.%s.args.script 应是数组", name).isTrue();
        return (ArrayNode) node;
    }

    /** 顶层的机械抽取串（{@code routeSources}，<b>纯字符串</b>）。 */
    public static String routeSource(String key) {
        JsonNode node = root().path("routeSources").path(key);
        assertThat(node.isTextual()).as("golden.routeSources.%s 应是字符串", key).isTrue();
        return node.asText();
    }

    public static JsonNode routeFixture() {
        return root().path("routeFixture");
    }

    static byte[] resource(String path) {
        try (InputStream stream = VectorQaRoutesGolden.class.getResourceAsStream(path)) {
            assertThat(stream).as("%s 应提交到 test resources", path).isNotNull();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            stream.transferTo(buffer);
            return buffer.toByteArray();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code /fixtures/<名>} 的字节（两侧读的是同一份提交进仓库的文件）。 */
    public static byte[] fixture(String name) {
        return resource(FIXTURES + name);
    }

    // ══════════════════════ 擦除 ══════════════════════

    /**
     * {@code rtScrubText}：把沙箱根的绝对路径折成 {@code <WORK>}，
     * 再抹掉 Node 沙箱目录名里的<b>全局计数</b>（见类注释取舍 ②）。
     *
     * @param base 本例沙箱的根（{@code <tmp>/vq-routes-…}）；{@code null} 时只做计数归一
     */
    static String scrubText(String text, Path base) {
        if (text == null) {
            return null;
        }
        String out = text;
        if (base != null) {
            out = out.replace(base.toString(), "<WORK>");
        }
        return SANDBOX_COUNTER.matcher(out).replaceAll("sandbox/rt-");
    }

    /** 对拍时<b>两侧同时</b>做的计数归一（golden 侧 {@code base == null}）。 */
    static String normalizeCounter(String text) {
        return text == null ? null : SANDBOX_COUNTER.matcher(text).replaceAll("sandbox/rt-");
    }

    /** {@code rtScrub}：只擦字符串，结构（键序、数字、布尔、null）原样保留。 */
    static JsonNode scrubNode(JsonNode value, Path base) {
        if (value == null || value.isNull()) {
            return NullNode.getInstance();
        }
        if (value.isTextual()) {
            return Json.mapper().getNodeFactory().textNode(scrubText(value.asText(), base));
        }
        if (value.isArray()) {
            ArrayNode out = Json.arr();
            for (JsonNode item : value) {
                out.add(scrubNode(item, base));
            }
            return out;
        }
        if (value.isObject()) {
            ObjectNode out = Json.obj();
            value.fields().forEachRemaining(entry -> out.set(entry.getKey(), scrubNode(entry.getValue(), base)));
            return out;
        }
        return value;
    }

    /**
     * {@code rtScrubLog}：① 只留第一物理行 → ② {@code rtScrubText} → ③ 把
     * 「Error/Exception 类名 + 冒号 + 消息」整段折成 {@code <error>}。
     *
     * <p><b>中文文案不擦</b>：{@code [vector-qa] 已清理过期任务 1 个：vq-…} 是契约。
     */
    static String scrubLog(String line, Path base) {
        String text = String.valueOf(line);
        int cut = text.indexOf('\n');
        String first = cut < 0 ? text : text.substring(0, cut);
        return LOG_ERROR.matcher(scrubText(first, base)).replaceAll("<error>");
    }

    /** {@code compact(value)} = {@code JSON.stringify(value)}；{@code null} → 字面量 {@code null}。 */
    static String compact(JsonNode value) {
        return value == null ? "null" : Json.stringify(value);
    }

    // ══════════════════════ 覆盖守卫（「列表即覆盖」）══════════════════════

    /**
     * 读面 93 例（golden 插入序的前 93 个）。
     *
     * <p>为什么把名单<b>写死</b>在这里而不是「前 93 个」这么算：写死之后，
     * 生成器在中间插一条用例，{@link #assertPartition()} 的
     * 「并集 == golden 键集」与「93 / 89 / 182」两个计数会一起红，
     * 而不是悄悄把一条写面用例算进读面。
     */
    public static final List<String> READ_CASES = List.of(
            "routeOutsidePrefixIsUnhandled", "routePrefixRootHasNoSegments", "routeTrailingSlashIsStill404",
            "routeUnknownSegmentIs404", "routeWrongMethodIs404", "routeTooManySegmentsIs404",
            "routeMalformedUrlIsUnhandled", "routeQueryStringDoesNotAffectMatching",
            "routePercentEncodedIdIsNotDecoded", "routeOptionsIs204WithThreeCorsHeaders",
            "routeOptionsOnPrefixRoot", "bodyInvalidJsonIs400", "bodyEmptyStringBecomesEmptyObject",
            "bodyNoChunkAtAllBecomesEmptyObject", "bodyOver20MbIs413", "bodyChunksAfterTooLargeAreIgnored",
            "envEnabledReturnsFourKeys", "envDisabledFoldsEmptyStringsToNull", "envEnabledIsDoubleBangCoercion",
            "tasksEmptyRootIs200EmptyArray", "tasksListsSeededTask", "tasksOrderIsNewestFirst",
            "tasksIgnoresDirectoriesThatAreNotTaskIds", "tasksPrunesExpiredTaskOnRead",
            "tasksKeepsExpiredTaskWhileBusy", "tasksReconcilesEmbeddingWithoutJob",
            "tasksReconcilesTestsetWithoutJob", "tasksReconcilesQueuedRunWithoutJob",
            "tasksReconcileLeavesRunFileAloneWhenAlreadyTerminal",
            "tasksListItemCarriesPreviewAndEmbeddingAndCounts", "tasksListItemEmbeddingWithoutModelIsNull",
            "tasksListItemEmbeddingActualDimFallsBackToNull", "tasksListItemErrorFallsBackToNull",
            "taskDetailAppendsActivityAsLastKey", "taskDetailKeepsUnknownTaskJsonKeys",
            "taskDetailMissingTaskIs404", "taskDetailIllegalIdIs404Not500", "taskDetailActivityIsEmptyShape",
            "taskDetailActivityShowsRunningEmbedProgress", "taskDetailActivityShowsQueuedEmbedAtPositionOne",
            "taskDetailReconcilesInterruptedBeforeReturning", "taskDetailEquivalenceIntentCachedIsKept",
            "taskDetailEquivalenceIntentRecomputedOnColumnChange",
            "taskDetailEquivalenceIntentRecomputedOnValuesChange",
            "taskDetailEquivalenceIntentDroppedWhenNoIntentColumn",
            "taskDetailEquivalenceIntentSwallowsMissingTexts",
            "itemsCoverageFirstPage", "itemsSecondPageIsSliced", "itemsPageSizeAboveMaxFallsBackToDefault",
            "itemsPageSizeZeroFallsBackToDefault", "itemsPageEmptyStringFallsBackToOne",
            "itemsPageNonIntegerFallsBackToOne", "itemsPageAtUpperBoundIsKept", "itemsFormatRawReturnsJsonlRows",
            "itemsKeywordFilterSearchesDisplayColumns", "itemsKeywordFilterMatchesAnyColumn",
            "itemsFieldFilterMatchesRawFieldExactly", "itemsFieldFilterOnUnknownFieldDropsEverything",
            "itemsFiltersCombine", "itemsUnknownCheckIs400WithTableList", "itemsMissingCheckIs400",
            "itemsRunNotDoneIs409", "itemsRunNotFoundIs404", "itemsRunIdWithTestsetPrefixIs404",
            "itemsOnEvaluateRunUsesEvaluateTables", "itemsUnknownCheckOnEvaluateRunListsThreeTables",
            "exportDownloadsCsvWithBomAndCrlf", "exportFileNameSaysLibraryCheck",
            "exportOnEvaluateRunFileNameSaysOutOfLibrary", "exportAppliesFiltersWithoutPaging",
            "matrixDownloadHasContentLengthAndStreamedBody", "matrixMissingIs404WithLongMessage",
            "matrixNotGeneratedWhenExcludingNonIntent",
            "suggestEquivalenceGroupsByName", "suggestEquivalenceExcludeNonIntentSkipsThem",
            "suggestEquivalenceExcludeTrueLiteral", "suggestEquivalenceExcludeIgnoredWithoutIntentColumn",
            "suggestEquivalenceWithoutTextsIs409", "suggestEquivalenceWithoutConfigIs409",
            "internalErrorIs500WithGenericCode", "internalErrorIsLoggedButNotInBody",
            "runDetailCarriesEveryRunFileKeyPlusTwo", "runDetailOnEvaluateRunKeepsTestsetId",
            "runDetailShowsActiveJobAtPositionZero", "runDetailShowsQueuedJobAtPositionOne",
            "runDetailProgressFromIpcMessage", "runDetailIgnoresNonProgressMessage",
            "runDetailUnknownRunIdIs404", "runDetailTestsetPrefixedRunIdIs404", "runDetailInvalidRunIdIs404",
            "runDetailDotSegmentsAreNormalizedBeforeMatching", "runDetailReconcilesInterruptedBeforeReturn",
            "runDetailMissingTaskIs404");

    /** 写面 89 例（golden 插入序的后 89 个）。 */
    public static final List<String> WRITE_CASES = List.of(
            "createTaskReturnsIdExpiresAndTask", "createTaskNameIsTrimmedAndSlicedTo100",
            "createTaskBlankNameFallsBackToFileName", "createTaskMissingFileNameIs400",
            "createTaskNonStringFileNameIs400", "createTaskWrongExtensionIs400", "createTaskMissingBase64Is400",
            "createTaskEmptyBase64Is400", "createTaskBase64DecodesToZeroBytesIs400",
            "createTaskNotZipMagicIs400", "createTaskNoHeaderSheetIs400", "createTaskFileNameIsBasenameOfPath",
            "createTaskLongFileNameIsSlicedBeforeExtnameCheck", "createTaskParseFailureIs400",
            "putConfigSavesTextsAndMarksConfigured", "putConfigBodyWithoutConfigWrapper",
            "putConfigDryRunWritesNothing", "putConfigDryRunInvalidIsStill200",
            "putConfigSingleSheetFillsSheetName", "putConfigInvalidIs400WithValidationDetails",
            "putConfigNoUniqueTextsIs400WithPreviewDetails", "putConfigUnknownSheetIs400",
            "putConfigOnEmbeddingIs409TaskBusy", "putConfigOnReadyIs409StatusInvalid",
            "putConfigMissingTaskIs404",
            "putIntentSavesAndRecomputesValidation", "putIntentDryRunWritesNothing",
            "putIntentWithoutTextsIs409", "putIntentInvalidColumnIs400WithValidation",
            "putIntentOnUploadedIs409StatusInvalid", "putIntentClearingColumnDropsPreviewIntent",
            "putIntentReturnsEquivalenceIntent",
            "startEmbedReturnsTaskAndPositionZero", "startEmbedDisabledIs400", "startEmbedWithoutTextsIs409",
            "startEmbedOnUploadedIs409StatusInvalid", "startEmbedWritesVectorsAndMarksReady",
            "startEmbedRemovesPartialDirAfterSuccess", "startEmbedFailureWritesFailedWithProgress",
            "startEmbedCacheInconsistencyWritesConsistency", "startEmbedSecondTaskQueuesAtPositionOne",
            "cancelWithNoJobsReturnsZeros", "cancelActiveEmbedOnlyFlagsTheJob",
            "cancelQueuedEmbedWritesFailedAtOnce", "cancelRunningRunSendsSigtermAndWritesCancelled",
            "cancelQueuedRunWritesCancelledFileAtOnce", "cancelQueuedTestsetEmbedWritesFailed",
            "createRunSpawnsWorkerAndReturnsRunning", "createRunNotReadyIs409",
            "createRunBadParamsIs400JoinedBySemicolon", "createRunUseEquivalenceWithoutListIs400",
            "createRunExcludeNonIntentWithoutTextsIs409", "createRunExcludeNonIntentWithoutIdsIs400",
            "createRunRecordsIntentScope", "createRunRecordsEquivalenceSnapshot",
            "createRunRealWorkerWritesDoneAndMatrix", "createRunChildExitCodeOneWritesStderrLastLine",
            "createRunChildSignalWritesSignalName", "createRunSpawnThrowsWritesFailed",
            "createRunSecondQueuesWhileFirstRuns",
            "uploadTestsetQueuesEmbeddingAtPositionZero", "uploadTestsetCsvIsAccepted",
            "uploadTestsetWrongExtensionIs400", "uploadTestsetMissingQueryColumnIs400WithDetails",
            "uploadTestsetNotReadyIs409", "uploadTestsetDisabledIs400", "uploadTestsetDimMismatchIs400",
            "uploadTestsetEmbedsToReady", "uploadTestsetEmbedFailureWritesErrorCode",
            "uploadTestsetQueryDimMismatchFailsTheTestset",
            "evaluateCreatesEvaluateRun", "evaluateUnknownTestsetIs404", "evaluateWhileEmbeddingIs409TaskBusy",
            "evaluateWithoutVectorsIs409StatusInvalid",
            "putEquivalenceSavesGroupsAndSummary", "putEquivalenceEmptyTextRemovesFile",
            "putEquivalenceMissingTextIs400", "putEquivalenceUnknownIdsAreWarned",
            "putEquivalenceWhileRunActiveIs409", "putEquivalenceFileNameIsBasenameAndSliced",
            "putEquivalenceNotReadyIs409",
            "cloneTaskCopiesSourceAndResetsToUploaded", "cloneTaskNotReadyIs409",
            "deleteTaskRemovesWholeDirectory", "deleteTaskCancelsRunningChildWithSigterm",
            "deleteTaskEscalatesToSigkillWhenSigtermIgnored", "deleteTaskMissingIs404",
            "maintenanceReconcilesInterruptedTasksOnStart", "maintenancePrunesExpiredAndLogsOneLine");

    /**
     * 分区守卫：读 / 写两份名单<b>不相交</b>、并集<b>恰好</b>是 golden 的键集、
     * 计数 93 / 89 / 182，而且顺序与 golden 的插入序一致（回放顺序的前提）。
     */
    public static void assertPartition() {
        List<String> ordered = names();
        List<String> union = new ArrayList<>(READ_CASES);
        union.addAll(WRITE_CASES);
        assertThat(READ_CASES).as("读面用例数").hasSize(READ_TOTAL);
        assertThat(WRITE_CASES).as("写面用例数").hasSize(WRITE_TOTAL);
        assertThat(new LinkedHashSet<>(union)).as("读 / 写两份名单不应相交").hasSize(TOTAL);
        assertThat(union).as("名单的并集应等于 golden 的键集，且顺序一致")
                .containsExactlyElementsOf(ordered);
    }

    /** 覆盖守卫（双向）：golden 的每例都被回放过，回放过的每例都在 golden 里。 */
    public static void assertCovered() {
        List<String> missing = new ArrayList<>();
        for (String name : names()) {
            if (!COVERED.contains(name)) {
                missing.add(name);
            }
        }
        assertThat(missing).as("golden.routes 里有未回放的用例").isEmpty();
        List<String> unknown = new ArrayList<>();
        for (String name : COVERED) {
            if (!routes().has(name)) {
                unknown.add(name);
            }
        }
        assertThat(unknown).as("Java 侧回放了 golden.routes 里不存在的用例").isEmpty();
        assertThat(COVERED).as("L 段用例数").hasSize(TOTAL);
    }

    /** golden 自带的计数、生成器名、批次号与语料指纹（防止「跑的是另一份 golden」）。 */
    public static void assertTotal() {
        assertThat((int) root().path("caseCounts").path("total").asDouble())
                .as("golden.caseCounts.total").isEqualTo(routes().size()).isEqualTo(TOTAL);
        assertThat((int) root().path("caseCounts").path("routes").asDouble())
                .as("golden.caseCounts.routes").isEqualTo(TOTAL);
        assertThat(root().path("generator").asText()).isEqualTo("dump-vectorqa.js");
        assertThat(root().path("phase").asText()).isEqualTo("V7");
        assertThat(root().path("fixedNow").asText()).isEqualTo(FIXED_NOW);
        assertThat(root().path("fixedMillis").asLong()).isEqualTo(FIXED_MILLIS);
        assertThat(root().path("fixtureDir").asText())
                .isEqualTo("graph-builder-server/src/test/resources/fixtures");
        JsonNode fixture = routeFixture();
        assertThat(fixture.path("sourceFixture").asText()).isEqualTo(SOURCE_FIXTURE);
        assertThat(fixture.path("testsetFixture").asText()).isEqualTo(TESTSET_FIXTURE);
        assertThat(fixture.path("taskName").asText()).isEqualTo(TASK_NAME);
        assertThat((int) fixture.path("pid").asDouble()).isEqualTo(PID);
        assertThat(fixture.path("sourceBytes").asLong()).isEqualTo(fixture(SOURCE_FIXTURE).length);
        assertThat(fixture.path("testsetBytes").asLong()).isEqualTo(fixture(TESTSET_FIXTURE).length);
        ArrayNode cleared = (ArrayNode) fixture.path("clearedKeys");
        List<String> keys = new ArrayList<>();
        cleared.forEach(node -> keys.add(node.asText()));
        assertThat(keys).as("子进程看不见的八个模型 Key").containsExactlyElementsOf(CLEARED_KEYS);
        int sources = 0;
        for (java.util.Iterator<String> it = root().path("routeSources").fieldNames(); it.hasNext(); ) {
            it.next();
            sources += 1;
        }
        assertThat(sources).as("机械抽取串的条数").isEqualTo(SOURCE_COUNT);
        // 每例恰好一个 observe 且 final:true，且没有一例是 threw（生成器的异常折成 threw）
        for (String name : names()) {
            ObjectNode caseRecord = record(name);
            assertThat(caseRecord.has("threw")).as("%s 不应是 threw 用例", name).isFalse();
            int observes = 0;
            for (JsonNode step : script(name)) {
                if ("observe".equals(step.path("op").asText())) {
                    observes += 1;
                    assertThat(step.path("final").asBoolean()).as("%s 的 observe 应是 final", name).isTrue();
                }
            }
            assertThat(observes).as("%s 应恰好一个 observe", name).isEqualTo(1);
        }
    }

    /**
     * 语料指纹：把 {@code routeFixture} 里那四份<b>推导产物</b>在 Java 侧重算一遍。
     *
     * <p>这四份不是入参而是「用同一份 xlsx 跑一遍 Node 的 workbook / texts / config 得到的东西」
     * ⇒ 它们对上了，才说明后面 182 例的失败<b>只可能</b>出在路由与队列，而不是出在
     * 「两侧读的表格根本不一样」。
     */
    public static void assertFixture() {
        JsonNode fixture = routeFixture();
        VectorQaWorkbook workbook = WORKBOOK.read(fixture(SOURCE_FIXTURE));
        assertThat(compact(VectorQaWorkbook.summarizeSheets(workbook)))
                .as("routeFixture.sheets：summarizeSheets 的产物")
                .isEqualTo(compact(fixture.path("sheets")));
        VectorQaConfig config = VectorQaConfig.normalize(Json.parseStrict(CONFIG_JSON));
        assertThat(compact(config.toJson()))
                .as("routeFixture.config：normalizeConfig(RT_CONFIG) 的产物")
                .isEqualTo(compact(fixture.path("config")));
        VectorQaTexts.Extracted extracted =
                VectorQaTexts.extractTexts(VectorQaWorkbook.getSheet(workbook, config.sheet()), config);
        ArrayNode texts = Json.arr();
        VectorQaTexts.uniqueTexts(extracted).forEach(texts::add);
        assertThat(compact(texts)).as("routeFixture.uniqueTexts").isEqualTo(compact(fixture.path("uniqueTexts")));
        assertThat(compact(extracted.toJson().path("ids")))
                .as("routeFixture.ids：extractTexts 的产物")
                .isEqualTo(compact(fixture.path("ids")));
    }

    // ══════════════════════ 假件 ══════════════════════

    /**
     * 假 embedding 服务（对位 {@code dump-vectorqa.js:7784–7822} 的 {@code rtInstallEmbedding}）。
     *
     * <p><b>静态单例、状态跨用例继承</b>——见类注释取舍 ①。三个记录面逐字照抄：
     * {@code {op:'status'}} / {@code {op:'embed', index, count, cache}} / {@code {op:'verify', text}}。
     *
     * <p>⚠ {@code hang} 的 happens-before：记录<b>推完之后</b>才调
     * {@link VectorQaJobRegistry#firstEmbedRequestIssued()}，再永久阻塞。
     * 这是复现 Node「{@code embedAll} 的同步前缀跑在请求线程上」的唯一办法：
     * 少了这一步，{@code POST /embed} 的响应会在 {@code {op:'embed'}} 记录出现<b>之前</b>就发出，
     * {@code startEmbedReturnsTaskAndPositionZero} 之类的 {@code sideEffects.embed} 立刻红。
     */
    static final class FakeEmbedding implements VectorQaEmbeddingPort {

        private final List<ObjectNode> calls = Collections.synchronizedList(new ArrayList<>());
        private volatile ObjectNode spec = Json.obj();
        private volatile VectorQaJobRegistry registry;

        void attach(VectorQaJobRegistry target) {
            this.registry = target;
        }

        /** {@code rtInstallEmbedding(spec)}：换 spec <b>并清空</b>调用记录。 */
        void install(JsonNode target) {
            this.spec = target instanceof ObjectNode object ? object.deepCopy() : Json.obj();
            calls.clear();
        }

        /** {@code resetLogs} / {@code resetAll}：只清记录，spec 不动。 */
        void resetCalls() {
            calls.clear();
        }

        List<ObjectNode> calls() {
            synchronized (calls) {
                List<ObjectNode> copy = new ArrayList<>(calls.size());
                for (ObjectNode call : calls) {
                    copy.add(call.deepCopy());
                }
                return copy;
            }
        }

        boolean hanging() {
            return JsonValues.truthy(spec.get("hang"));
        }

        @Override
        public ObjectNode embeddingStatus() {
            ObjectNode record = Json.obj();
            record.put("op", "status");
            calls.add(record);
            ObjectNode status = Json.obj();
            status.put("enabled", true);
            status.put("model", "qwen3-embedding-4b");
            status.put("dim", 3);
            status.put("cached", 7);
            status.put("provider", "qwen");
            JsonNode override = spec.get("status");
            if (override != null && override.isObject()) {
                override.fields().forEachRemaining(entry -> status.set(entry.getKey(),
                        entry.getValue().deepCopy()));
            }
            return status;
        }

        @Override
        public ArrayNode embedTexts(List<String> texts, String cache, ObjectNode stats) {
            long index;
            synchronized (calls) {
                index = calls.stream().filter(item -> "embed".equals(item.path("op").asText())).count();
            }
            ObjectNode record = Json.obj();
            record.put("op", "embed");
            record.put("index", index);
            record.put("count", texts.size());
            record.put("cache", cache);
            calls.add(record);
            VectorQaJobRegistry current = registry;
            if (current != null) {
                current.firstEmbedRequestIssued();
            }
            if (hanging()) {
                CountDownLatch latch = new CountDownLatch(1);
                HANGS.add(latch);
                try {
                    latch.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("hang released");
            }
            JsonNode batch = batchAt(index);
            if (batch != null && batch.hasNonNull("throws")) {
                // Node: Promise.reject(Object.assign(new Error(msg), errorProps || {}))
                // ⇒ 没有 code / consistency，登记处折成 VECTOR_QA_EMBED_FAILED
                throw new RuntimeException(batch.get("throws").asText());
            }
            if (stats != null) {
                List<Integer> hits = new ArrayList<>();
                JsonNode hitsNode = spec.get("hits");
                if (hitsNode != null && hitsNode.isArray()) {
                    hitsNode.forEach(hit -> hits.add(hit.asInt()));
                }
                stats.put("cacheHits", hits.size());
                stats.put("fetched", texts.size() - hits.size());
                ArrayNode indexes = stats.putArray("hitIndexes");
                hits.forEach(indexes::add);
            }
            JsonNode scripted = batch == null ? null : batch.get("vectors");
            ArrayNode out = Json.arr();
            for (int position = 0; position < texts.size(); position += 1) {
                ArrayNode row = out.addArray();
                if (scripted != null && scripted.isArray()) {
                    scripted.get(position).forEach(value -> row.add(Json.jsNumber(value.asDouble())));
                } else {
                    for (double value : VECTORS[position % VECTORS.length]) {
                        row.add(Json.jsNumber(value));
                    }
                }
            }
            return out;
        }

        @Override
        public ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector) {
            ObjectNode record = Json.obj();
            record.put("op", "verify");
            record.put("text", text);
            calls.add(record);
            JsonNode scripted = spec.get("verify");
            if (scripted instanceof ObjectNode object) {
                return object.deepCopy();
            }
            ObjectNode out = Json.obj();
            out.put("ok", true);
            out.set("similarity", Json.jsNumber(1d));
            out.set("rounded", Json.jsNumber(1d));
            out.putNull("reason");
            return out;
        }

        private JsonNode batchAt(long index) {
            JsonNode batches = spec.get("batches");
            if (batches == null || !batches.isArray() || index >= batches.size()) {
                return null;
            }
            JsonNode batch = batches.get((int) index);
            return batch == null || batch.isNull() ? null : batch;
        }
    }

    /**
     * 收集 {@code console.log} / {@code console.error} 的行（对位 {@code rtLogs}）。
     *
     * <p><b>一次调用 = 一行</b>：Node 侧是 {@code items.map(String).join(' ')}，
     * 所以调用方必须自己拼好整行（{@link VectorQaLogSink} 的契约）。
     */
    static final class CollectingLogs implements VectorQaLogSink {

        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void info(String message) {
            lines.add(message);
        }

        @Override
        public void error(String message) {
            lines.add(message);
        }

        void clear() {
            lines.clear();
        }

        List<String> lines() {
            synchronized (lines) {
                return new ArrayList<>(lines);
            }
        }
    }

    /**
     * 假子进程启动器（对位 {@code dump-vectorqa.js:7825–7899} 的 {@code rtFakeSpawn}）。
     *
     * <p>Node 那边「语言专属的四面」（可执行文件是 node、脚本路径、cwd、stdio 第四路 ipc、
     * env 继承 PATH）是<b>断言</b>而不是记录；Java 侧对位的是
     * {@code java -cp … VectorQaWorkerMain} + stdout 当 IPC + env 根本不继承，
     * 逐字比等于比两种语言的进程模型 ⇒ 这里只记<b>两侧都成立</b>的那四面：
     * {@code worker / taskDirArg / runIdArg / modelKeysHidden}，外加 {@code kills}。
     *
     * <p>{@code modelKeysHidden} 的口径统一成「子进程看不见这八个 Key」：
     * Node 是把 env 里的值清成空串，Java 是{@code PASSTHROUGH_ENV} 之外根本不透传。
     */
    static final class FakeLauncher implements VectorQaWorkerLauncher {

        private final List<ObjectNode> calls = Collections.synchronizedList(new ArrayList<>());
        private final Path base;
        private final VectorQaStore store;
        private volatile ObjectNode script = Json.obj();

        FakeLauncher(Path base, VectorQaStore store) {
            this.base = base;
            this.store = store;
        }

        /** {@code rtSpawn.script = spec}：<b>不</b>清调用记录（与 embedding 那半不同）。 */
        void install(JsonNode target) {
            this.script = target instanceof ObjectNode object ? object.deepCopy() : Json.obj();
        }

        void resetCalls() {
            calls.clear();
        }

        List<ObjectNode> calls() {
            synchronized (calls) {
                List<ObjectNode> copy = new ArrayList<>(calls.size());
                for (ObjectNode call : calls) {
                    copy.add(call.deepCopy());
                }
                return copy;
            }
        }

        @Override
        public Run launch(Path taskDir, String runId, Listener listener) {
            ObjectNode current = script;
            if (JsonValues.truthy(current.get("spawnThrows"))) {
                throw new RuntimeException(current.get("spawnThrows").asText());
            }
            ObjectNode record = Json.obj();
            record.put("worker", true);
            record.put("taskDirArg", scrubText(taskDir.toString(), base));
            record.put("runIdArg", runId);
            ArrayNode hidden = record.putArray("modelKeysHidden");
            CLEARED_KEYS.forEach(hidden::add);
            ArrayNode kills = record.putArray("kills");
            calls.add(record);
            FakeChild child = new FakeChild(current, kills, listener, taskDir, runId, store);
            childThread("vq-routes-fake-child", () -> {
                try {
                    Thread.sleep(CHILD_EXIT_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                child.close();
            });
            return child;
        }
    }

    /**
     * 一个假子进程：{@code setImmediate} 里那段（跑 worker → 发消息 → 发 stderr → 退出）
     * 在 Java 侧是 {@link #close()}，由 {@link #childThread(String, Runnable)} 延时触发
     * （类注释取舍 ③）。
     *
     * <p>{@code neverExit} <b>只挡「退出」这一步</b>：进度消息与 stderr 照发，
     * 于是「运行中的作业」能被观测到（{@code runDetailProgressFromIpcMessage} 那几例全靠它）。
     */
    static final class FakeChild implements VectorQaWorkerLauncher.Run {

        private final ObjectNode script;
        private final ArrayNode kills;
        private final VectorQaWorkerLauncher.Listener listener;
        private final Path taskDir;
        private final String runId;
        private final VectorQaStore store;
        private final StringBuilder stderr = new StringBuilder();
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile boolean closed;
        private volatile VectorQaWorkerLauncher.Exit exit;

        FakeChild(ObjectNode script, ArrayNode kills, VectorQaWorkerLauncher.Listener listener, Path taskDir,
                  String runId,
                  VectorQaStore store) {
            this.script = script;
            this.kills = kills;
            this.listener = listener;
            this.taskDir = taskDir;
            this.runId = runId;
            this.store = store;
        }

        /** Node 的那个 {@code setImmediate} 回调，逐句对位。 */
        synchronized void close() {
            List<JsonNode> messages = new ArrayList<>();
            if (JsonValues.truthy(script.get("runWorker"))) {
                // 真跑一遍 worker：时钟钉死、pid 钉死、channel 收消息（对位 wkCall）
                LongSupplier millis = () -> FIXED_MILLIS;
                LongSupplier pid = () -> (long) PID;
                VectorQaWorker.Options options =
                        new VectorQaWorker.Options(store, messages::add, millis, pid, null);
                try {
                    VectorQaWorker.main(taskDir, runId, options);
                } catch (RuntimeException ignored) {
                    // wkCall 把 threw 记在 child.workerThrew 上，不参与观测面（golden 里没有这一面）；
                    // 抛之前已经发出的进度消息**照样保留**（Node 侧同一个口径）
                }
            }
            for (JsonNode message : script.path("messages")) {
                messages.add(message);
            }
            for (JsonNode message : messages) {
                if (listener != null) {
                    listener.onMessage(message);
                }
            }
            if (script.hasNonNull("stderr")) {
                appendStderr(script.get("stderr").asText());
            }
            if (JsonValues.truthy(script.get("neverExit"))) {
                return;
            }
            if (closed) {
                return;
            }
            markExited(new VectorQaWorkerLauncher.Exit(exitCodeOf(script), exitSignalOf(script)));
        }

        private void appendStderr(String chunk) {
            if (stderr.length() < VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS) {
                stderr.append(chunk);
            }
        }

        private synchronized void markExited(VectorQaWorkerLauncher.Exit value) {
            if (closed) {
                return;
            }
            closed = true;
            exit = value;
            done.countDown();
        }

        /**
         * {@code child.kill(name)}：kills <b>无条件</b>记一笔（同 Node 的假件）。
         *
         * <p>⚠ 退出同样走 {@link #CHILD_EXIT_DELAY_MS} 的延时：Node 的假件是
         * {@code setImmediate(() => child.emit('close', null, name))}，与「自然退出」那半
         * <b>同一级</b>延迟（类注释取舍 ③④）。立即退出会让
         * {@code cancelQueuedRunWritesCancelledFileAtOnce} 的 {@code runActive} 变成 false——
         * 那一例的 golden 是 {@code true}，因为 Node 从 {@code kill} 到观测之间
         * <b>一轮事件循环都没走完</b>（后面那发 GET 的 handler 是同步的，
         * {@code res.end()} 经 nextTick 就 resolve 了）。
         */
        private void signal(String name, boolean forcible) {
            synchronized (kills) {
                kills.add(name);
            }
            if (forcible || !JsonValues.truthy(script.get("ignoreSigterm"))) {
                childThread("vq-routes-fake-kill", () -> {
                    try {
                        Thread.sleep(CHILD_EXIT_DELAY_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    markExited(new VectorQaWorkerLauncher.Exit(null, name));
                });
            }
        }

        @Override
        public int await() throws InterruptedException {
            done.await();
            VectorQaWorkerLauncher.Exit value = exit;
            return value == null || value.code() == null ? 0 : value.code();
        }

        @Override
        public boolean awaitExited(long millis) throws InterruptedException {
            return done.await(millis, TimeUnit.MILLISECONDS);
        }

        @Override
        public VectorQaWorkerLauncher.Exit exit() {
            return closed ? exit : null;
        }

        @Override
        public void terminate() {
            signal("SIGTERM", false);
        }

        @Override
        public void destroy() {
            signal("SIGKILL", true);
        }

        @Override
        public void cancel() {
            terminate();
            try {
                if (!awaitExited(VectorQaWorkerLauncher.KILL_WAIT_MILLIS)) {
                    destroy();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public boolean alive() {
            return !closed;
        }

        @Override
        public synchronized String stderrTail() {
            return stderr.substring(0,
                    Math.min(stderr.length(), VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS));
        }
    }

    // ══════════════════════ 回放 ══════════════════════

    /** 一发 HTTP 的可观测结果（{@code rtCall} 的产物 + 回填的 {@code method} / {@code url}）。 */
    record Response(String method, String url, boolean handled, int status,
                    Map<String, String> headers, String body) {
    }

    /** {@code crypto.randomBytes(3)} 的「最后一个字节随调用次数异或」版（对位 {@code randomTicking}）。 */
    static Supplier<byte[]> tickingRandom() {
        AtomicInteger tick = new AtomicInteger();
        return () -> {
            byte[] bytes = {(byte) 0xab, (byte) 0xab, (byte) 0xab};
            bytes[bytes.length - 1] = (byte) (0xab ^ (tick.incrementAndGet() & 0xff));
            return bytes;
        };
    }

    /**
     * 一条用例的<b>独立沙箱</b>：一份临时目录 + 一套全新的 store / 登记处 / 服务 / 路由
     * （对位 Node 的 {@code process.env.VECTOR_QA_DATA_DIR = tasksRoot} + {@code delete require.cache}），
     * 时钟钉死、随机源 ticking 且<b>每例归零</b>（于是 ID 序列 {@code …ababaa / …ababa9 / …ababa8} 恒定）。
     *
     * <p>⚠ 唯一<b>不</b>重置的是 {@link #EMBEDDING}（类注释取舍 ①）。
     */
    static final class Harness implements AutoCloseable {

        private final String name;
        private final Path base;
        private final Path tasksRoot;
        private final VectorQaStore store;
        private final CollectingLogs logs;
        private final FakeLauncher launcher;
        private final VectorQaJobRegistry registry;
        private final VectorQaRouter router;
        private final VectorQaMaintenance maintenance;
        private final Map<String, JsonNode> vars = new LinkedHashMap<>();
        private final Map<String, String> snapshots = new LinkedHashMap<>();
        private Response last;
        private ObjectNode result;

        Harness(String name) {
            this.name = name;
            try {
                this.base = Files.createTempDirectory("vq-routes-");
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            this.tasksRoot = base.resolve("sandbox").resolve("rt-" + name).resolve("tasks");
            try {
                Files.createDirectories(tasksRoot);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            this.store = new VectorQaStore(tasksRoot, () -> FIXED_MILLIS, tickingRandom());
            this.logs = new CollectingLogs();
            this.launcher = new FakeLauncher(base, store);
            this.registry = new VectorQaJobRegistry(store, EMBEDDING, launcher, logs, true);
            this.router = new VectorQaRouter(new VectorQaService(store, registry, EMBEDDING, WORKBOOK), logs);
            this.maintenance = new VectorQaMaintenance(registry);
            EMBEDDING.attach(registry);
        }

        /** 沙箱只在队列排空后删；还挂着作业（hang / neverExit）就留着，免得守护线程写一个已删的目录。 */
        @Override
        public void close() {
            maintenance.stop();
            if (registry.awaitIdle(200L)) {
                deleteRecursively(base);
            }
        }

        ObjectNode run() {
            for (JsonNode node : script(name)) {
                step((ObjectNode) node);
            }
            assertThat(result).as("%s 的脚本必须以一个 observe 收尾", name).isNotNull();
            return result;
        }

        private void step(ObjectNode op) {
            String kind = op.path("op").asText();
            switch (kind) {
                case "install" -> {
                    if (op.has("embedding")) {
                        EMBEDDING.install(op.get("embedding"));
                    }
                    if (op.has("child")) {
                        launcher.install(op.get("child"));
                    }
                }
                case "seed" -> seed(op.path("spec"));
                case "bootstrap" -> bootstrap(op.path("spec"));
                case "readyRun" -> readyRun(op.path("spec"));
                case "readyTestset" -> readyTestset(op.path("taskId").asText(), op.path("spec"));
                case "call" -> last = callStep(op);
                case "settle" -> settle(op.get("limit"));
                case "resetLogs" -> {
                    launcher.resetCalls();
                    EMBEDDING.resetCalls();
                }
                case "resetAll" -> {
                    launcher.resetCalls();
                    EMBEDDING.resetCalls();
                    logs.clear();
                }
                case "write" -> write(op.path("path").asText(), op.path("text").asText());
                case "writeJson" -> writeJson(op.path("path").asText(), op.path("json").asText());
                case "mkdir" -> mkdir(op.path("path").asText());
                case "rm" -> rm(op.path("path").asText());
                case "patchTask" -> patchTask(op.get("set"), op.get("del"));
                case "setVar" -> vars.put(op.path("name").asText(),
                        Json.parseStrict(op.path("value").asText()));
                case "snapshot" -> snapshots.put(op.path("name").asText(), readText(at(op.path("path").asText())));
                case "maintenance" -> maintenance.start();
                case "observe" -> result = observe(last, op.path("extras"));
                default -> throw new IllegalStateException("未知的脚本动作：" + kind + "（用例 " + name + "）");
            }
        }

        // ── call ──

        private Response callStep(ObjectNode op) {
            String method = op.path("method").asText();
            String url = op.path("url").asText();
            Response response;
            if (op.has("chunks")) {
                response = call(method, url, chunks(op.get("chunks")));
            } else if (op.has("upload")) {
                response = call(method, url, uploadBody(op.get("upload")).getBytes(StandardCharsets.UTF_8));
            } else if (!op.path("hasBody").asBoolean()) {
                response = call(method, url, null);
            } else {
                JsonNode body = op.get("body");
                String text = body == null || body.isNull() ? "" : body.asText();
                response = call(method, url, text.getBytes(StandardCharsets.UTF_8));
            }
            // 类注释取舍 ④：响应已经拍成不可变副本，这里排空的只有**向量化**那一侧
            drainEmbeds();
            return response;
        }

        /**
         * 只等<b>向量化</b>一侧静默（类注释取舍 ④）——{@code registry.awaitIdle} 的窄口径版。
         *
         * <p>运行那一侧<b>刻意不等</b>：Node 的假子进程整个身子都在 {@code setImmediate} 里，
         * 只有 {@code settle}（以及 {@code bootstrap} / {@code readyRun} / {@code readyTestset}
         * 尾巴上那次 {@code rtSettle}）会推进事件循环；一发 {@code call} 之后的
         * nextTick / 微任务链<b>推不动它</b>。这里要是连运行一起等，
         * {@code cancelQueuedRunWritesCancelledFileAtOnce} 与
         * {@code createRunSpawnsWorkerAndReturnsRunning} 的 {@code runActive:true} 就都保不住了。
         */
        private void drainEmbeds() {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_AFTER_CALL_MILLIS);
            while (System.nanoTime() < deadline) {
                JsonNode state = registry.state();
                if (!state.path("embedActive").asBoolean() && state.path("embedQueue").asInt() == 0) {
                    return;
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        /** {@code chunks}：{@code [[长度, 填充字节], …]} → 一整块字节（超限判定只看总长）。 */
        private static byte[] chunks(JsonNode spec) {
            long total = 0L;
            for (JsonNode chunk : spec) {
                total += chunk.get(0).asLong();
            }
            assertThat(total).as("chunks 的总长应能装进 int").isLessThanOrEqualTo(Integer.MAX_VALUE);
            byte[] out = new byte[(int) total];
            int at = 0;
            for (JsonNode chunk : spec) {
                int size = chunk.get(0).asInt();
                java.util.Arrays.fill(out, at, at + size, (byte) chunk.get(1).asInt());
                at += size;
            }
            return out;
        }

        /** {@code rtUploadBody}：{@code from} 四选一（fixture / text / bytes / base64），{@code drop} 删键。 */
        private String uploadBody(JsonNode spec) {
            ObjectNode body = Json.obj();
            if (spec.has("fileName")) {
                body.set("fileName", spec.get("fileName"));
            }
            String base64 = null;
            JsonNode from = spec.get("from");
            if (from != null && from.isObject()) {
                if (from.hasNonNull("fixture")) {
                    base64 = Base64.getEncoder().encodeToString(fixture(from.get("fixture").asText()));
                } else if (from.hasNonNull("text")) {
                    base64 = Base64.getEncoder()
                            .encodeToString(from.get("text").asText().getBytes(StandardCharsets.UTF_8));
                } else if (from.has("bytes")) {
                    byte[] raw = new byte[from.get("bytes").size()];
                    for (int index = 0; index < raw.length; index += 1) {
                        raw[index] = (byte) from.get("bytes").get(index).asInt();
                    }
                    base64 = Base64.getEncoder().encodeToString(raw);
                } else if (from.hasNonNull("base64")) {
                    base64 = from.get("base64").asText();
                }
            }
            if (base64 != null) {
                body.put("base64", base64);
            }
            JsonNode extra = spec.get("extra");
            if (extra != null && extra.isObject()) {
                extra.fields().forEachRemaining(entry -> body.set(entry.getKey(), entry.getValue()));
            }
            JsonNode drop = spec.get("drop");
            if (drop != null && drop.isArray()) {
                drop.forEach(key -> body.remove(key.asText()));
            }
            return Json.write(body);
        }

        private Response call(String method, String url, byte[] body) {
            VectorQaHttpResponse response = new VectorQaHttpResponse();
            boolean handled = router.handle(new VectorQaHttpRequest(method, url, "localhost", body), response);
            if (!handled) {
                return new Response(method, url, false, 0, Map.of(), null);
            }
            return new Response(method, url, true, response.status(), response.headers(), response.bodyText());
        }

        // ── 铺垫 ──

        /** {@code ctx.seedTask(spec)}：直接铺一个任务目录（不走 HTTP）。 */
        private void seed(JsonNode spec) {
            byte[] source = sourceBytes(spec);
            VectorQaWorkbook workbook = WORKBOOK.read(source);
            VectorQaConfig suggested = VectorQaConfig.suggest(workbook.sheets());
            ObjectNode task = store.createTask(new VectorQaStore.NewTask(
                    fileName(spec, SOURCE_FIXTURE), source,
                    VectorQaWorkbook.summarizeSheets(workbook),
                    suggested == null ? NullNode.getInstance() : suggested.toJson(),
                    spec.hasNonNull("name") ? spec.get("name").asText() : TASK_NAME, null, null));
            String taskId = task.path("taskId").asText();
            vars.put("taskId", Json.mapper().getNodeFactory().textNode(taskId));
            JsonNode patch = spec.get("task");
            if (patch != null && patch.isObject()) {
                ObjectNode full = store.readTask(taskId);
                patch.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isTextual() && "@delete".equals(entry.getValue().asText())) {
                        full.remove(entry.getKey());
                    } else {
                        full.set(entry.getKey(), entry.getValue().deepCopy());
                    }
                });
                store.writeTask(full);
            }
            JsonNode files = spec.get("files");
            if (files != null && files.isArray()) {
                Path taskDir = store.taskDir(taskId);
                Normalized normalized = configOf(spec);
                VectorQaConfig config = normalized.config();
                for (JsonNode kind : files) {
                    switch (kind.asText()) {
                        case "texts" -> {
                            VectorQaTexts.Extracted extracted = VectorQaTexts.extractTexts(
                                    VectorQaWorkbook.getSheet(workbook,
                                            Json.parseStrict(CONFIG_JSON).path("sheet").asText()), config);
                            store.writeJsonAtomic(VectorQaStore.textsFile(taskDir), extracted.toJson());
                        }
                        case "config" -> {
                            ObjectNode current = store.readTask(taskId);
                            current.set("config", config.toJson());
                            store.writeTask(current);
                        }
                        case "vectors" -> {
                            VectorQaTexts.Extracted extracted = VectorQaTexts.Extracted
                                    .fromJson(store.readJsonSafe(VectorQaStore.textsFile(taskDir)));
                            List<String> texts = VectorQaTexts.uniqueTexts(extracted);
                            List<double[]> rows = new ArrayList<>();
                            for (int index = 0; index < texts.size(); index += 1) {
                                rows.add(VECTORS[index % VECTORS.length].clone());
                            }
                            store.writeVectors(taskDir, 3, texts, rows);
                        }
                        case "equivalence" -> {
                            JsonNode value = spec.get("equivalence");
                            ObjectNode payload = value instanceof ObjectNode object ? object.deepCopy() : Json.obj();
                            if (value == null || value.isNull()) {
                                ArrayNode groups = payload.putArray("groups");
                                groups.addArray().add("A").add("G");
                                payload.putArray("warnings");
                                payload.put("fileName", "");
                                payload.put("updatedAt", FIXED_NOW);
                            }
                            store.writeJsonAtomic(VectorQaStore.equivalenceFile(taskDir), payload);
                        }
                        case "matrix" -> writeText(VectorQaStore.matrixFile(taskDir),
                                spec.hasNonNull("matrixText") ? spec.get("matrixText").asText()
                                        : "\uFEFFid,other,cosine\r\nA,G,0.900000\r\n");
                        default -> throw new IllegalStateException("未知的 seed.files 项：" + kind.asText());
                    }
                }
            }
        }

        /** {@code ctx.doBootstrap(spec)}：建 → 配 →（可选）向量化 → 排空。 */
        private void bootstrap(JsonNode spec) {
            EMBEDDING.install(spec.get("embedding"));
            launcher.install(spec.get("child"));
            byte[] bytes = sourceBytes(spec);
            ObjectNode createBody = Json.obj();
            createBody.put("fileName", fileName(spec, SOURCE_FIXTURE));
            createBody.put("base64", Base64.getEncoder().encodeToString(bytes));
            createBody.put("name", spec.hasNonNull("name") ? spec.get("name").asText() : TASK_NAME);
            Response created = call("POST", PREFIX + "/tasks", Json.write(createBody).getBytes(StandardCharsets.UTF_8));
            if (created.status() != 200) {
                return;
            }
            String taskId = Json.parseStrict(created.body()).path("data").path("taskId").asText();
            vars.put("taskId", Json.mapper().getNodeFactory().textNode(taskId));
            if ("create".equals(spec.path("stopAfter").asText())) {
                return;
            }
            ObjectNode configBody = Json.obj();
            configBody.set("config", configOf(spec).source());
            Response configured = call("PUT", PREFIX + "/tasks/" + taskId + "/config",
                    Json.write(configBody).getBytes(StandardCharsets.UTF_8));
            if (configured.status() != 200 || "config".equals(spec.path("stopAfter").asText())) {
                return;
            }
            Response embedded = call("POST", PREFIX + "/tasks/" + taskId + "/embed", null);
            if (embedded.status() != 200) {
                return;
            }
            settle(null);
        }

        /** {@code ctx.readyRun(spec)}：bootstrap 之后再跑一次<b>真</b>质检。 */
        private void readyRun(JsonNode spec) {
            bootstrap(spec);
            if (!vars.containsKey("taskId")) {
                return;
            }
            ObjectNode child = Json.obj();
            child.put("runWorker", true);
            JsonNode override = spec.get("child");
            if (override != null && override.isObject()) {
                override.fields().forEachRemaining(entry -> child.set(entry.getKey(), entry.getValue().deepCopy()));
            }
            launcher.install(child);
            JsonNode runBody = spec.has("runBody") ? spec.get("runBody") : Json.obj();
            ObjectNode body = runBody instanceof ObjectNode object ? object.deepCopy() : Json.obj();
            if (!spec.has("runBody")) {
                body.put("excludeNonIntent", false);
            }
            String taskId = vars.get("taskId").asText();
            Response created = call("POST", PREFIX + "/tasks/" + taskId + "/runs",
                    Json.write(body).getBytes(StandardCharsets.UTF_8));
            if (created.status() != 200) {
                return;
            }
            vars.put("runId", Json.parseStrict(created.body()).path("data").path("runId"));
            settle(null);
        }

        /** {@code ctx.readyTestset(taskId, spec)}：上传测试集并向量化到 ready。 */
        private void readyTestset(String taskId, JsonNode spec) {
            EMBEDDING.install(spec.get("embedding"));
            byte[] bytes = spec.has("bytesBase64")
                    ? Base64.getDecoder().decode(spec.get("bytesBase64").asText())
                    : fixture(TESTSET_FIXTURE);
            ObjectNode body = Json.obj();
            body.put("fileName", spec.hasNonNull("fileName") ? spec.get("fileName").asText() : TESTSET_FIXTURE);
            body.put("base64", Base64.getEncoder().encodeToString(bytes));
            Response uploaded = call("POST", PREFIX + "/tasks/" + taskId + "/testsets",
                    Json.write(body).getBytes(StandardCharsets.UTF_8));
            if (uploaded.status() != 200) {
                return;
            }
            vars.put("tsId", Json.parseStrict(uploaded.body()).path("data").path("tsId"));
            settle(null);
        }

        /** {@code rtWithFixture}：{@code fixture} 换成真字节（{@code fileName} 缺省跟着它）。 */
        private static byte[] sourceBytes(JsonNode spec) {
            if (spec.has("sourceBase64")) {
                return Base64.getDecoder().decode(spec.get("sourceBase64").asText());
            }
            if (spec.hasNonNull("fixture")) {
                return fixture(spec.get("fixture").asText());
            }
            return fixture(SOURCE_FIXTURE);
        }

        private static String fileName(JsonNode spec, String fallback) {
            if (spec.hasNonNull("fileName")) {
                return spec.get("fileName").asText();
            }
            if (spec.hasNonNull("fixture")) {
                return spec.get("fixture").asText();
            }
            return fallback;
        }

        /** {@code T.normalizeConfig(options.config === undefined ? RT_CONFIG : options.config)}。 */
        private static Normalized configOf(JsonNode spec) {
            JsonNode raw = spec.has("config") ? spec.get("config") : Json.parseStrict(CONFIG_JSON);
            return new Normalized(raw.deepCopy(), VectorQaConfig.normalize(raw));
        }

        /** 配置的<b>原文</b>（发 HTTP 用）与 <b>normalize 后</b>的（铺 texts.json 用）。 */
        record Normalized(JsonNode source, VectorQaConfig config) {
        }

        // ── 文件动作 ──

        /** {@code at(relative)}：相对任务目录；{@code @root/} 前缀相对 tasks 根。 */
        private Path at(String relative) {
            if (relative == null || relative.isEmpty()) {
                throw new IllegalArgumentException("path 必须是非空字符串");
            }
            if (relative.startsWith("@root/")) {
                return tasksRoot.resolve(relative.substring("@root/".length()));
            }
            JsonNode taskId = vars.get("taskId");
            if (taskId == null || taskId.isNull()) {
                throw new IllegalStateException("还没有 taskId，路径 " + relative + " 无从定位");
            }
            return store.taskDir(taskId.asText()).resolve(relative);
        }

        private void write(String relative, String text) {
            writeText(at(relative), text);
        }

        private void writeJson(String relative, String json) {
            Path target = at(relative);
            mkdirs(target.getParent());
            store.writeJsonAtomic(target, scrubNode(Json.parseStrict(json), null));
        }

        private void mkdir(String relative) {
            mkdirs(at(relative));
        }

        private void rm(String relative) {
            deleteRecursively(at(relative));
        }

        private void patchTask(JsonNode set, JsonNode del) {
            ObjectNode task = store.readTask(vars.get("taskId").asText());
            if (set != null && !set.isNull()) {
                JsonNode parsed = Json.parseStrict(set.asText());
                parsed.fields().forEachRemaining(entry ->
                        task.set(entry.getKey(), scrubNode(entry.getValue(), null)));
            }
            if (del != null && del.isArray()) {
                del.forEach(key -> task.remove(key.asText()));
            }
            store.writeTask(task);
        }

        private void settle(JsonNode limit) {
            registry.awaitIdle(limit == null || limit.isNull() ? SETTLE_DEFAULT_MILLIS : SETTLE_SHORT_MILLIS);
        }

        // ── observe ──

        private ObjectNode observe(Response response, JsonNode extras) {
            assertThat(response).as("%s 的 observe 之前必须有一发 call", name).isNotNull();
            ObjectNode entry = Json.obj();
            entry.put("method", response.method());
            entry.put("url", scrubText(response.url(), base));
            entry.put("handled", response.handled());
            entry.put("status", response.status());
            Map<String, String> sorted = new TreeMap<>();
            response.headers().forEach((key, value) -> sorted.put(key, scrubText(value, base)));
            ObjectNode headers = Json.obj();
            sorted.forEach(headers::put);
            entry.put("headers", compact(headers));
            String contentType = sorted.getOrDefault("Content-Type", "");
            String text = response.body();
            if (text == null) {
                entry.put("bodyKind", "none");
                entry.putNull("body");
                entry.putNull("bodyKeys");
            } else if (contentType.startsWith("text/csv")) {
                entry.put("bodyKind", "csv");
                entry.put("body", scrubText(text, base));
                entry.put("bodyKeys", String.valueOf(countOccurrences(text, "\r\n")));
            } else if (text.isEmpty()) {
                entry.put("bodyKind", "empty");
                entry.putNull("body");
                entry.putNull("bodyKeys");
            } else {
                JsonNode parsed = Json.parseStrict(text);
                entry.put("bodyKind", "json");
                entry.put("body", compact(scrubNode(parsed, base)));
                if (parsed.isObject()) {
                    ArrayNode keys = Json.arr();
                    parsed.fieldNames().forEachRemaining(keys::add);
                    entry.put("bodyKeys", compact(keys));
                } else {
                    entry.putNull("bodyKeys");
                }
            }
            // 500 的兜底文案是 V8 的 TypeError 文本（Java 侧是 NPE 的文本），不构成契约 ⇒ 折成哨兵
            if (response.status() >= 500 && "json".equals(entry.path("bodyKind").asText())) {
                ObjectNode parsed = (ObjectNode) Json.parseStrict(entry.get("body").asText());
                if ("VECTOR_QA_INTERNAL_ERROR".equals(parsed.path("error").path("code").asText())) {
                    ((ObjectNode) parsed.path("error")).put("message", "<internal>");
                    entry.put("body", compact(parsed));
                    entry.put("errorMessageScrubbed", true);
                }
            }
            entry.put("filesAfter", compact(filesAfter()));
            entry.put("stateAfter", compact(registry.state()));
            ObjectNode sideEffects = Json.obj();
            ArrayNode spawn = sideEffects.putArray("spawn");
            launcher.calls().forEach(spawn::add);
            ArrayNode embed = sideEffects.putArray("embed");
            EMBEDDING.calls().forEach(embed::add);
            ArrayNode logLines = sideEffects.putArray("logs");
            for (String line : logs.lines()) {
                logLines.add(scrubLog(line, base));
            }
            entry.put("sideEffects", compact(sideEffects));
            List<String> wanted = new ArrayList<>();
            extras.forEach(extra -> wanted.add(extra.asText()));
            // `scrubMessage`：把 error.message 里第一个「：」之后的部分折成 <scrubbed>——那半截是
            // 底层库的措辞（SheetJS 的 Unsupported ZIP file vs POI 的 Unable to read the entire file）
            if (wanted.contains("scrubMessage") && "json".equals(entry.path("bodyKind").asText())) {
                ObjectNode parsed = (ObjectNode) Json.parseStrict(entry.get("body").asText());
                JsonNode message = parsed.path("error").get("message");
                if (message != null && message.isTextual()) {
                    String value = message.asText();
                    int cut = value.indexOf('：');
                    ((ObjectNode) parsed.path("error"))
                            .put("message", (cut >= 0 ? value.substring(0, cut + 1) : value) + "<scrubbed>");
                    entry.put("body", compact(parsed));
                    entry.put("errorMessageScrubbed", true);
                }
            }
            for (String extra : wanted) {
                if ("scrubMessage".equals(extra)) {
                    continue;
                }
                appendExtra(entry, extra);
            }
            return entry;
        }

        private void appendExtra(ObjectNode entry, String extra) {
            switch (extra) {
                case "taskJson" -> entry.put("taskJsonAfter",
                        compact(scrubNode(taskJson(varText("taskId")), base)));
                case "taskEquivalence" -> {
                    JsonNode task = taskJson(varText("taskId"));
                    entry.put("taskFileAfter",
                            compact(scrubNode(task == null ? null : task.get("equivalence"), base)));
                }
                case "runFile" -> entry.put("runFileAfter", compact(scrubNode(runJson(), base)));
                case "runParams" -> {
                    JsonNode run = runJson();
                    entry.put("runParams", compact(scrubNode(run == null ? null : run.get("params"), base)));
                }
                case "taskFileUnchanged" -> entry.put("taskFileUnchanged",
                        snapshots.get("taskFile") != null
                                && snapshots.get("taskFile").equals(readText(at("task.json"))));
                case "logLineCount" -> entry.put("logLineCount",
                        Json.parseStrict(entry.get("sideEffects").asText()).path("logs").size());
                default -> throw new IllegalStateException("未知的观测附加键：" + extra);
            }
        }

        private String varText(String key) {
            JsonNode value = vars.get(key);
            assertThat(value).as("%s 的脚本应先记下 %s", name, key).isNotNull();
            return value.asText();
        }

        private JsonNode taskJson(String taskId) {
            return store.readJsonSafe(VectorQaStore.taskFile(store.taskDir(taskId)));
        }

        private JsonNode runJson() {
            return store.readJsonSafe(
                    VectorQaStore.runFile(store.taskDir(varText("taskId")), varText("runId")));
        }

        /** {@code rtFiles(tasksRoot)}：全部<b>文件</b>（不含目录）的相对 posix 路径，升序。 */
        private ArrayNode filesAfter() {
            List<String> found = new ArrayList<>();
            if (Files.exists(tasksRoot)) {
                try (Stream<Path> stream = Files.walk(tasksRoot)) {
                    stream.filter(path -> !Files.isDirectory(path))
                            .forEach(path -> found.add(tasksRoot.relativize(path).toString().replace('\\', '/')));
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }
            Collections.sort(found);
            ArrayNode out = Json.arr();
            found.forEach(out::add);
            return out;
        }
    }

    // ── 小工具 ──

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int at = text.indexOf(needle);
        while (at >= 0) {
            count += 1;
            at = text.indexOf(needle, at + needle.length());
        }
        return count;
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void writeText(Path file, String text) {
        mkdirs(file.getParent());
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void mkdirs(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            Files.createDirectories(directory);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> all = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : all) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    return;
                }
            }
        } catch (IOException ignored) {
            // 沙箱删不掉不影响对拍结论（临时目录由操作系统回收）
        }
    }

    /**
     * 回放一条用例并把 11 + N 个观测键<b>逐字</b>对拍（含键序）。
     *
     * <p>⚠ 182 例必须<b>按 golden 的插入序、在同一个 JVM 里连着跑</b>
     * （类注释取舍 ①：假 embedding 服务的状态跨用例继承）。
     */
    public static void assertCase(String name) {
        ObjectNode expected = record(name).deepCopy();
        expected.remove("args");
        try (Harness harness = new Harness(name)) {
            ObjectNode actual = harness.run();
            String actualText = compact(actual);
            String expectedText = normalizeCounter(compact(expected));
            if (!actualText.equals(expectedText)) {
                dumpFailure(name, expectedText, actualText);
            }
            assertThat(actualText)
                    .as("golden.routes.%s：观测面逐字对拍", name)
                    .isEqualTo(expectedText);
        }
        COVERED.add(name);
    }

    /**
     * 对不上时把两侧原文各写一份到 {@code -Dvq.dumpFailures=<目录>}（只在排查时开）。
     *
     * <p>断言消息里那串转义过的 JSON 没法直接喂给工具比对；写成两个文件之后
     * {@code diff <(jq -S . expected.json) <(jq -S . actual.json)} 一眼就能看出差在哪个键。
     */
    private static void dumpFailure(String name, String expectedText, String actualText) {
        String dir = System.getProperty("vq.dumpFailures");
        if (dir == null || dir.isEmpty()) {
            return;
        }
        try {
            Path target = Path.of(dir);
            Files.createDirectories(target);
            Files.writeString(target.resolve(name + ".expected.json"), expectedText, StandardCharsets.UTF_8);
            Files.writeString(target.resolve(name + ".actual.json"), actualText, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 排查用的旁路，写不出来不该掩盖真正的失败
        }
    }
}
