package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.extract.GraphExtractor;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.spi.ExtractEngineFactory;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.OrgGraphController;
import com.graphbuilder.server.web.OrgGraphRequestLogs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3D-1a 路由面对拍的共用夹具：装载 {@code parity/dump-extract.js} 在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden（C {@code cache} 36 步 /
 * D {@code progress} 18 例 / E {@code routes} 12 场景）。
 *
 * <p>与其它 {@code *Routes} 同规则做成 server 模块自己的一份（core 与 server 不共用 test-jar）。
 *
 * <h2>C / D 两段是「脚本解释器」而不是「用例表」</h2>
 * golden 把每一步<b>做了什么</b>也记下来了：C 段的 {@code script}（{@code mkdir / write / utimes /
 * read / upsert / prune} 六种算子）与 D 段 {@code set} 步的五个实参。Java 侧只是这两份脚本的
 * 解释器（{@link #runCacheOp} / {@link #runProgressStep}），<b>不再自己手写一遍夹具</b>。
 *
 * <p>这条纪律是批次 3C-2 换来的：那轮有两处变异一开始跑绿，原因是 12 份模板夹具都带齐了
 * {@code template_id} + {@code template_version}，「{@code JSON.stringify} 丢掉 undefined 键」
 * 没有任何输入能激活。<b>反向验证跑绿时先怀疑夹具退化</b>——而夹具只要还由两侧的测试代码
 * 各写一份，退化就是迟早的事。同一轮还修掉了生成器自己的三处脚本事故
 * （{@code readEmptyFile} 的 {@code write:''} 被真值判定吃掉、{@code pruneDeletesStale}
 * 目录里根本没有 {@code .json}、{@code pruneMixedFreshAndStale} 去 utimes 上一步已删掉的文件），
 * 详见 docs/03-parity-testing.md §3.20。
 *
 * <h2>三处不可对拍量</h2>
 * <ul>
 *   <li>{@code upsertExtractCheckpoint} 的 {@code updatedAt} 是 {@code new Date().toISOString()}：
 *       生成器擦成 {@code <iso>} 并<b>分别记 seen / iso 两个计数</b>，Java 侧走真实时钟、
 *       按同一规则擦与计数，于是「格式写错了」会让 iso 计数对不上；</li>
 *   <li>{@code pruneExtractCache} 的 {@code Date.now()} 与文件 {@code mtime}：生成器用
 *       {@code utimesSync} 显式钉 mtime（{@code ageMs} 进 golden），Java 侧用
 *       {@link Files#setLastModifiedTime} 钉同一个偏移，于是「用错时钟 / 用错 TTL」都会红；</li>
 *   <li>{@code getExtractProgress} 的 30 分钟 TTL：生成器<b>打桩了 {@code Date.now}</b>，
 *       golden 记 {@code base} + 每步的 {@code at} 偏移，Java 侧用 {@link TestClock} 喂同一个绝对值。</li>
 * </ul>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.20。
 */
final class ExtractRoutes {

    /** 三段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    static final Map<String, Integer> CASE_COUNTS =
            Map.of("cache", 36, "progress", 18, "routes", 12, "extract", 96);

    /** 生成器给 JS {@code undefined} 用的哨兵。 */
    static final String UNDEF = "__undef__";
    /** C 段唯一那个资产（{@code resolveAsset('asset-a')}）。 */
    static final String ASSET = "asset-a";

    private static final String RESOURCE = "/parity/extract-routes-golden.json";
    private static final String ISO_SENTINEL = "<iso>";
    private static final Pattern ISO_MILLIS =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$");
    private static final Set<String> CACHE_CALL_OPS = Set.of("read", "upsert", "prune");
    private static final String PROGRESS_PATH = "/api/org-graph/extract-progress";
    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private ExtractRoutes() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = ExtractRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-extract.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    static JsonNode record(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    static List<String> names(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    /**
     * golden 自带的有序步骤清单（{@code cacheSteps} / {@code progressSteps} / {@code routeSteps}）。
     * E 段的字段名是<b>单数</b> {@code routeSteps}（生成器里那一段的变量就叫 {@code route}），
     * 与前两段的 {@code <section>Steps} 构词不一致，这里显式映射一次。
     */
    static List<String> steps(String section) {
        String field = "routes".equals(section) ? "routeSteps" : section + "Steps";
        assertThat(loadGolden().path(field).isTextual()).as("golden.%s 应存在", field).isTrue();
        List<String> values = new ArrayList<>();
        Json.read(loadGolden().path(field).asText()).forEach(item -> values.add(item.asText()));
        return values;
    }

    // ── 守卫 ──

    static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
    }

    /**
     * 顺序守卫：这几段是<b>有序脚本</b>（后一步依赖前一步留下的盘上 / 内存状态），
     * Java 侧的执行顺序必须与 golden 记录的顺序逐位一致。
     * 少了这条守卫，把 {@code @Order} 写乱或漏跑一步都可能是绿的。
     */
    static void assertStepOrder(String section, List<String> executed) {
        assertThat(executed).as("golden.%sSteps：执行顺序", section).isEqualTo(steps(section));
    }

    static void markCovered(String section, String name) {
        assertThat(section(section).has(name)).as("golden.%s.%s 应存在", section, name).isTrue();
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    static void assertSectionCovered(String... sections) {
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

    // ── 全局量 ──

    static String digest(String key) {
        return Json.readObject(loadGolden().path("cacheDigests").asText()).path(key).asText();
    }

    static long extractCacheTtlMs() {
        return (long) Double.parseDouble(loadGolden().path("extractCacheTtlMs").asText());
    }

    static long progressBase() {
        return (long) Double.parseDouble(loadGolden().path("progressBase").asText());
    }

    static long progressTtlMs() {
        return (long) Double.parseDouble(loadGolden().path("progressTtlMs").asText());
    }

    /** golden 记的缓存目录相对路径，用来钉 {@link DataPaths#extractCacheDir} 的布局。 */
    static String cacheDirRel() {
        return loadGolden().path("cacheDirRel").asText();
    }

    // ── 实参还原 ──

    /** golden 里的一个形参 → 实参节点；{@link #UNDEF} 还原成 {@code undefined}。 */
    static JsonNode arg(JsonNode record, String field) {
        JsonNode raw = record.get(field);
        assertThat(raw).as("golden 脚本缺 %s 字段", field).isNotNull();
        if (raw.isTextual() && UNDEF.equals(raw.asText())) {
            return MissingNode.getInstance();
        }
        return raw;
    }

    /** {@code extra} 记的是 {@code JSON.stringify} 后的串，{@code null} 表示实参就是 undefined。 */
    static ObjectNode extraOf(JsonNode step) {
        JsonNode raw = step.get("extra");
        return raw == null || raw.isNull() ? null : Json.readObject(raw.asText());
    }

    // ── C 段：文件系统脚本解释器 ──

    /**
     * {@code scrubIso}：把 {@code updatedAt} 的 ISO 串折成哨兵，同时统计
     * {@code state[0]} 出现次数、{@code state[1]} 合法 ISO 次数。
     */
    static JsonNode scrubIso(JsonNode value, int[] state) {
        if (value == null || value.isNull() || value.isValueNode()) {
            return value;
        }
        if (value.isArray()) {
            ArrayNode array = Json.arr();
            value.forEach(item -> array.add(scrubIso(item, state)));
            return array;
        }
        ObjectNode object = Json.obj();
        value.fields().forEachRemaining(entry -> {
            if ("updatedAt".equals(entry.getKey()) && entry.getValue().isTextual()) {
                state[0] += 1;
                if (ISO_MILLIS.matcher(entry.getValue().asText()).matches()) {
                    state[1] += 1;
                    object.put(entry.getKey(), ISO_SENTINEL);
                } else {
                    object.set(entry.getKey(), entry.getValue());
                }
                return;
            }
            object.set(entry.getKey(), scrubIso(entry.getValue(), state));
        });
        return object;
    }

    /** {@code cacheFileState()}：目录存在性 + 排序后的文件名 + 每个文件的擦除后内容与两个计数。 */
    static ObjectNode cacheFileState(Path cacheDir) {
        ObjectNode state = Json.obj();
        if (!Files.exists(cacheDir)) {
            state.put("exists", false);
            state.set("names", Json.arr());
            return state;
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> stream = Files.list(cacheDir)) {
            stream.map(path -> path.getFileName().toString()).sorted().forEach(names::add);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        ArrayNode nameArray = Json.arr();
        names.forEach(nameArray::add);
        ArrayNode files = Json.arr();
        for (String name : names) {
            Path file = cacheDir.resolve(name);
            String raw = readText(file);
            JsonNode parsed = parseOrNull(raw);
            int[] stamps = new int[2];
            ObjectNode entry = Json.obj();
            entry.put("name", name);
            entry.put("raw", parsed == null ? raw : Json.write(scrubIso(parsed, stamps)));
            entry.put("seen", stamps[0]);
            entry.put("iso", stamps[1]);
            files.add(entry);
        }
        state.put("exists", true);
        state.set("names", nameArray);
        state.put("files", Json.write(files));
        return state;
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code try { JSON.parse(raw) } catch { null }}——严格解析，与 Node 同口径。 */
    private static JsonNode parseOrNull(String raw) {
        try {
            return Json.parseStrict(raw);
        } catch (RuntimeException error) {
            return null;
        }
    }

    /**
     * C 段脚本算子解释器。返回 {@code null} 表示这个算子不产出值
     * （{@code mkdir / write / utimes}），调用方只在 {@code read / upsert / prune} 上取结果。
     */
    static JsonNode runCacheOp(JsonNode op, ExtractCacheStore store) {
        Path cacheDir = store.cacheDir(ASSET);
        switch (op.path("op").asText()) {
            case "mkdir":
                createDirectories(cacheDir);
                return null;
            case "write":
                createDirectories(cacheDir);
                writeText(cacheDir.resolve(fileNameOf(op)), op.path("text").asText());
                return null;
            case "utimes":
                touch(op, cacheDir, System.currentTimeMillis() - op.path("ageMs").asLong());
                return null;
            case "utimesAt":
                touch(op, cacheDir, op.path("atMs").asLong());
                return null;
            case "read":
                return store.read(ASSET, digest(op.path("digest").asText()));
            case "upsert":
                return store.upsert(ASSET, digest(op.path("digest").asText()),
                        op.path("entry").deepCopy());
            case "prune": {
                // atMs 非零 = 生成器打桩了 Date.now；Java 侧走注入的固定时钟，
                // 于是「恰好等于 TTL」这条边界可以精确复现（真实时钟永远踩不到）
                long atMs = op.path("atMs").asLong();
                if (atMs == 0) {
                    return IntNode.valueOf(store.prune(ASSET));
                }
                store.clock().fix(atMs);
                try {
                    return IntNode.valueOf(store.prune(ASSET));
                } finally {
                    store.clock().system();
                }
            }
            default:
                throw new IllegalArgumentException("golden 脚本里有未知算子：" + op.path("op").asText());
        }
    }

    /** {@code utimes} / {@code utimesAt}：{@code op.name} 缺省 = 目录里的全部文件。 */
    private static void touch(JsonNode op, Path cacheDir, long millis) {
        FileTime at = FileTime.fromMillis(millis);
        for (String name : op.hasNonNull("name") ? List.of(op.path("name").asText()) : listNames(cacheDir)) {
            setLastModified(cacheDir.resolve(name), at);
        }
    }

    /** {@code op.name} 缺省 = {@code <DIGEST_A>.json}（与生成器的 runOp 同一条默认）。 */
    private static String fileNameOf(JsonNode op) {
        return op.hasNonNull("name") ? op.path("name").asText() : digest("a") + ".json";
    }

    private static List<String> listNames(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.map(path -> path.getFileName().toString()).sorted().toList();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void writeText(Path file, String text) {
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void setLastModified(Path file, FileTime at) {
        try {
            Files.setLastModifiedTime(file, at);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * golden 的 {@code prepare} → 摆盘。
     *
     * <p>判定口径与生成器一致：{@code "reset"} 删整个目录；{@code {write}} 的 {@code write}
     * 用 {@code !== undefined} 判（<b>不是</b>真值判定——{@code readEmptyFile} 写的就是空串，
     * 早先的真值写法让那条用例退化成了 {@code readCorrupt} 的重跑）；{@code {remove}} 删单个文件。
     */
    static void prepareCacheDir(JsonNode spec, ExtractCacheStore store) {
        Path cacheDir = store.cacheDir(ASSET);
        if (spec.isNull()) {
            return;
        }
        if (spec.isTextual()) {
            assertThat(spec.asText()).as("golden 的 prepare 只认 reset").isEqualTo("reset");
            deleteRecursively(cacheDir);
            return;
        }
        if (spec.has("write")) {
            createDirectories(cacheDir);
            String name = spec.hasNonNull("file") ? spec.path("file").asText() : digest("a") + ".json";
            writeText(cacheDir.resolve(name), spec.path("write").asText());
            return;
        }
        if (spec.hasNonNull("remove")) {
            deleteRecursively(cacheDir.resolve(spec.path("remove").asText()));
        }
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── D / E 段：时钟 ──

    /**
     * 可注入时钟。D 段按 golden 的 {@code base + at} 钉死<b>绝对值</b>；
     * E 段只在 {@code progressExpiredIs404} 里拨一次 -31 分钟的<b>偏移</b>
     * （Node 侧是临时打桩 {@code Date.now} 写一条旧记录，再把桩拆掉）。
     */
    static final class TestClock implements LongSupplier {

        private static final long UNSET = Long.MIN_VALUE;

        private final AtomicLong absolute = new AtomicLong(UNSET);
        private final AtomicLong offset = new AtomicLong();

        void fix(long value) {
            offset.set(0);
            absolute.set(value);
        }

        void offsetBy(long millis) {
            absolute.set(UNSET);
            offset.set(millis);
        }

        void system() {
            absolute.set(UNSET);
            offset.set(0);
        }

        @Override
        public long getAsLong() {
            long fixed = absolute.get();
            return fixed == UNSET ? System.currentTimeMillis() + offset.get() : fixed;
        }
    }

    // ── 装配 ──

    record Harness(OrgGraphController controller, ExtractService extract, ExtractCacheStore cacheStore,
                   ExtractProgressRegistry registry, TestClock clock, DataPaths paths) {
    }

    /** 铺一份只含 {@code asset-a} 的资产目录树（registry + template 都取 golden 自带的那份）。 */
    static Harness harness(Path tempDir) throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(tempDir);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registry = new AssetRegistryStore(paths);
        registry.saveRegistry(Json.readObject(loadGolden().path("registry").asText()));
        AssetStore assetStore = new AssetStore(paths, properties);
        Files.createDirectories(paths.assetStorageDir(ASSET));
        Files.writeString(paths.assetTemplate(ASSET), loadGolden().path("template").asText(),
                StandardCharsets.UTF_8);
        QualityScanCache.clear();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        OrgGraphService orgGraph = new OrgGraphService(registry, assetStore, quality, properties);
        TestClock clock = new TestClock();
        ExtractCacheStore cacheStore = new ExtractCacheStore(paths);
        ExtractProgressRegistry progress = new ExtractProgressRegistry(clock);
        ExtractService extract = new ExtractService(cacheStore, progress);
        AssetContentService content = new AssetContentService(registry, assetStore);
        OrgGraphController controller = new OrgGraphController(orgGraph, quality, content,
                null, null, null, extract);
        return new Harness(controller, extract, cacheStore, progress, clock, paths);
    }

    /** 缓存目录相对 {@code @TempDir} 的路径，用来与 golden 的 {@code cacheDirRel} 对拍。 */
    static String cacheDirRelOf(Harness harness) {
        return harness.paths().dataDir().relativize(harness.paths().extractCacheDir(ASSET))
                .toString().replace('\\', '/');
    }

    // ── E 段：调用与比对 ──

    record Outcome(int status, List<String> envelopeKeys, JsonNode payload) {
    }

    /**
     * 按 golden 记录的 method / url 打一遍控制器，并把异常按 {@code GlobalExceptionHandler}
     * 的三条分支翻译成响应体。
     *
     * <p>{@code progressWrongMethod}（POST）与 {@code progressUnknownPath} 在 Node 侧都落到路由表
     * 末尾的 {@code ORG_GRAPH_ROUTE_NOT_FOUND}，Java 侧的结构等价物分别是
     * 「控制器上没有 POST 映射」（由反射断言，不打控制器）与 {@link OrgGraphController#notFound()}。
     */
    static Outcome call(Harness harness, String name) {
        JsonNode scenario = record("routes", name);
        String url = scenario.path("url").asText();
        ObjectNode envelope;
        int status;
        try {
            if ("GET".equals(scenario.path("method").asText()) && PROGRESS_PATH.equals(pathOf(url))) {
                envelope = Api.ok(harness.extract().progress(queryParam(url, "jobId")));
            } else {
                // POST / 未知路径都落到 Node 路由表末尾的兜底分支
                envelope = harness.controller().notFound();
            }
            status = 200;
        } catch (GraphBuilderException error) {
            envelope = Api.fail(error.code(), error.getMessage());
            status = error.statusCode();
        } catch (RuntimeException error) {
            envelope = Api.fail("ORG_GRAPH_ERROR", error.getMessage() == null ? "内部错误" : error.getMessage());
            status = 500;
        }
        return new Outcome(status, keysOf(envelope), envelope);
    }

    /** golden 的 url 去掉查询串后的路径部分。 */
    static String pathOf(String url) {
        int question = url.indexOf('?');
        return question < 0 ? url : url.substring(0, question);
    }

    static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /** golden 里的 url 形如 {@code /api/org-graph/extract-progress?jobId=r1}；缺参数时回 null。 */
    static String queryParam(String url, String name) {
        int question = url.indexOf('?');
        if (question < 0) {
            return null;
        }
        for (String pair : url.substring(question + 1).split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && name.equals(pair.substring(0, equals))) {
                return pair.substring(equals + 1);
            }
        }
        return null;
    }

    /** golden 的 {@code envelopeKeys} / {@code dataKeys} / {@code payload} 都是紧凑串。 */
    static List<String> stringList(String compactJson) {
        if (compactJson == null || "null".equals(compactJson)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        Json.read(compactJson).forEach(item -> values.add(item.asText()));
        return values;
    }

    /** C 段脚本里「调目标函数」的那一步（每个用例恰好一步，生成器已断言）。 */
    static boolean isCacheCallOp(JsonNode op) {
        return CACHE_CALL_OPS.contains(op.path("op").asText());
    }

    // ── F 段：POST /extract 编排（批次 3D-3，96 例）──

    /**
     * F 段的五个夹具资产（顺序 = golden {@code extractRegistry.assets} 的序）。
     * {@code asset-f1} 用仓库内那份与 Node 同源的 v4 真模板，其余四个是生成器内联的小模板。
     */
    static final List<String> EXTRACT_ASSETS =
            List.of("asset-f1", "asset-f2", "asset-f3", "asset-f4", "asset-f5");

    /** golden 的 {@code extractTemplates['asset-f1']} 就是这个哨兵串（模板全文不进 golden）。 */
    private static final String V4_FIXTURE = "/fixtures/template.intent.v4.json";

    record ExtractHarness(ExtractService extract, ScriptedLlm llm, ScriptedEngines engines,
                          ExtractCacheStore cacheStore, ExtractProgressRegistry progress,
                          DataPaths paths, List<String> logs, AppLogger routeLog) {
    }

    /**
     * F 段的装配：五个资产 + 两份桩（LLM 路由 / 抽取引擎）+ 一个日志收集器。
     *
     * <p>与 C/D/E 段那个 {@link #harness(Path)} <b>完全独立</b>——Node 侧生成器也把 F 段放在
     * 自己的沙箱目录里跑（{@code <workDir>/f}），两段的 registry 与资产目录互不相干。
     */
    static ExtractHarness extractHarness(Path tempDir) throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(tempDir);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registry = new AssetRegistryStore(paths);
        ObjectNode registryJson = Json.readObject(loadGolden().path("extractRegistry").asText());
        registry.saveRegistry(registryJson);
        assertThat(namesOf(registryJson.path("assets")))
                .as("golden.extractRegistry 的资产清单").isEqualTo(EXTRACT_ASSETS);
        AssetStore assetStore = new AssetStore(paths, properties);
        JsonNode templates = Json.readObject(loadGolden().path("extractTemplates").asText());
        // 生成器写的是 compact(TEMPLATE_SENTINEL)——比 extractTemplates 多包了一层引号
        String sentinel = Json.read(loadGolden().path("extractTemplateSentinel").asText()).asText();
        String v4 = null;
        for (String assetId : EXTRACT_ASSETS) {
            Files.createDirectories(paths.assetStorageDir(assetId));
            String raw = templates.path(assetId).asText();
            if (sentinel.equals(raw)) {
                if (v4 == null) {
                    v4 = readResource(V4_FIXTURE);
                }
                raw = v4;
            }
            Files.writeString(paths.assetTemplate(assetId), raw, StandardCharsets.UTF_8);
        }
        // Node 侧 require 路由模块时就跑 migrateRegistryAssetTemplates()：给缺 starter_graph 的
        // 私有模板补一份空图并**回写磁盘**（幂等）。生成器的沙箱是「先铺模板、后 require」，
        // 于是 asset-f3 的 T_PLAIN 落盘后立刻被补上 {nodes:[],edges:[]}——模板校验少一条
        // STARTER_GRAPH_INVALID、rootTitle 仍是 null。Java 侧的等价物是 StartupReconciler
        // 调的那个 migrateAssetTemplates()，这里按同一顺序补跑一次。
        registry.migrateAssetTemplates();
        // 资产目录布局与 Node 沙箱一致（data/graphs/org/custom/<assetId>），顺带钉住 DataPaths
        assertThat(("data/" + paths.dataDir().relativize(paths.assetStorageDir("asset-f1"))
                .toString().replace('\\', '/')))
                .as("golden.extractCustomDirRel：资产目录布局")
                .isEqualTo(loadGolden().path("extractCustomDirRel").asText() + "/asset-f1");
        QualityScanCache.clear();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        OrgGraphService orgGraph = new OrgGraphService(registry, assetStore, quality, properties);
        TestClock clock = new TestClock();
        ExtractCacheStore cacheStore = new ExtractCacheStore(paths);
        ExtractProgressRegistry progress = new ExtractProgressRegistry(clock);
        List<String> logs = new ArrayList<>();
        ScriptedLlm llm = new ScriptedLlm();
        ScriptedEngines engines = new ScriptedEngines();
        ExtractService extract = new ExtractService(orgGraph, assetStore, llm, engines,
                cacheStore, progress, logs::add);
        // 路由层那行 `org-graph 请求失败` 由 GlobalExceptionHandler 出，harness 不经过 Spring MVC，
        // 于是单独给一个同样「只收 error 级」的 logger（Node 的 dumper 只打桩 console.error）
        AppLogger routeLog = AppLog.createLogger("org-graph", (level, line) -> {
            if ("error".equals(level)) {
                logs.add(line);
            } else {
                AppLog.defaultSink().write(level, line);
            }
        });
        return new ExtractHarness(extract, llm, engines, cacheStore, progress, paths, logs, routeLog);
    }

    private static String readResource(String resource) throws IOException {
        try (InputStream stream = ExtractRoutes.class.getResourceAsStream(resource)) {
            assertThat(stream).as("%s 应随仓库发布", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> namesOf(JsonNode assets) {
        List<String> names = new ArrayList<>();
        assets.forEach(item -> names.add(item.path("assetId").asText()));
        return names;
    }

    /** F 段的摆盘算子：{@code rmCache} / {@code mkdirCache} / {@code seedCache}。 */
    static void runExtractPrepare(JsonNode op, ExtractHarness harness) {
        switch (op.path("op").asText()) {
            case "rmCache":
                for (String assetId : customAssetDirs(harness.paths())) {
                    deleteRecursively(harness.cacheStore().cacheDir(assetId));
                }
                return;
            case "mkdirCache":
                createDirectories(cacheDirOf(op, harness));
                return;
            case "seedCache": {
                Path dir = cacheDirOf(op, harness);
                createDirectories(dir);
                JsonNode body = op.get("body");
                Path file = dir.resolve(op.path("name").asText());
                writeText(file, body.isTextual() ? body.asText() : Json.write(body));
                // Node: if (op.ageMs) utimesSync(...)——0 与缺省都不钉 mtime
                long ageMs = op.path("ageMs").asLong();
                if (ageMs != 0) {
                    setLastModified(file, FileTime.fromMillis(System.currentTimeMillis() - ageMs));
                }
                return;
            }
            default:
                throw new IllegalArgumentException("golden 的 prepare 里有未知算子：" + op.path("op").asText());
        }
    }

    /** {@code dirOf(assetId)}：缺省落 {@code asset-f1}（生成器同一条默认）。 */
    private static Path cacheDirOf(JsonNode op, ExtractHarness harness) {
        String assetId = op.hasNonNull("asset") ? op.path("asset").asText() : EXTRACT_ASSETS.get(0);
        return harness.cacheStore().cacheDir(assetId);
    }

    /** {@code fs.readdirSync(F_CUSTOM_DIR).sort()}：资产目录名升序 ⇒ 快照逐字节确定。 */
    private static List<String> customAssetDirs(DataPaths paths) {
        Path dir = paths.orgStorageDir().resolve("custom");
        return Files.exists(dir) ? listNames(dir) : List.of();
    }

    /**
     * {@code scrubIsoAny}：<b>任何</b>长成 ISO 的字符串都擦成哨兵，并把处数记进 {@code state[0]}。
     *
     * <p>与 C 段那个只认 {@code updatedAt} 键的 {@link #scrubIso} 不同——ID 直连分支的产物里带
     * {@code provenance.generatedAt} 与 {@code metadata.generated_at} 两类时间戳，
     * 按<b>值形状</b>擦才不会漏。计数必须一起记：只擦不数就看不出「本该有时间戳的地方一个都没有」。
     */
    static JsonNode scrubIsoAny(JsonNode value, int[] state) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return NullNode.getInstance();
        }
        if (value.isTextual()) {
            if (ISO_MILLIS.matcher(value.asText()).matches()) {
                state[0] += 1;
                return TextNode.valueOf(ISO_SENTINEL);
            }
            return value;
        }
        if (value.isArray()) {
            ArrayNode array = Json.arr();
            value.forEach(item -> array.add(scrubIsoAny(item, state)));
            return array;
        }
        if (value.isObject()) {
            ObjectNode object = Json.obj();
            value.fields().forEachRemaining(entry -> object.set(entry.getKey(),
                    scrubIsoAny(entry.getValue(), state)));
            return object;
        }
        return value;
    }

    /** {@code scrubF}：一次性目录的绝对路径折成哨兵，免得 golden 里带上机器相关的路径。 */
    static JsonNode scrubWork(JsonNode value, Path workDir) {
        String work = workDir.toAbsolutePath().toString();
        return replaceText(value, work);
    }

    private static JsonNode replaceText(JsonNode value, String work) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return NullNode.getInstance();
        }
        if (value.isTextual()) {
            return TextNode.valueOf(value.asText().replace(work, "<work>"));
        }
        if (value.isArray()) {
            ArrayNode array = Json.arr();
            value.forEach(item -> array.add(replaceText(item, work)));
            return array;
        }
        if (value.isObject()) {
            ObjectNode object = Json.obj();
            value.fields().forEachRemaining(entry -> object.set(entry.getKey(),
                    replaceText(entry.getValue(), work)));
            return object;
        }
        return value;
    }

    /**
     * 抽取后<b>所有</b>资产 cache 目录的快照：文件名就是 {@code buildExtractDigest} 的产物
     * ⇒ 钉住摘要的四个实参。
     *
     * <p>⚠ 必须遍历全部资产而不是只看一个：{@code buildExtractDigest(asset, …)} 用的是
     * <b>请求里的原始 asset 值</b>（缺省时是空串），而 {@code readExtractCheckpoint(a, …)} /
     * {@code pruneExtractCache(a)} 用的是<b>解析后的资产目录</b>——两者不是同一个东西
     * （{@code assetDefaultsToFirstRegistryAsset} 的摘要键是空串的 sha1，文件却落在
     * {@code asset-f1} 的目录下）。
     */
    static JsonNode cacheSnapshot(ExtractHarness harness) {
        ArrayNode files = Json.arr();
        String nullText = Json.write(NullNode.getInstance());
        for (String assetId : customAssetDirs(harness.paths())) {
            Path dir = harness.cacheStore().cacheDir(assetId);
            if (!Files.exists(dir)) {
                continue;
            }
            for (String name : listNames(dir)) {
                JsonNode parsed = parseOrNull(readText(dir.resolve(name)));
                int[] iso = new int[1];
                JsonNode scrubbed = parsed == null ? NullNode.getInstance() : scrubIsoAny(parsed, iso);
                ObjectNode entry = Json.obj();
                entry.put("assetId", assetId);
                entry.put("name", name);
                entry.put("keys", parsed != null && parsed.isObject()
                        ? Json.write(jsKeys(parsed)) : nullText);
                entry.put("docKeys", parsed != null && JsonValues.truthy(parsed.get("docs"))
                        ? Json.write(jsKeys(parsed.get("docs"))) : nullText);
                entry.put("gleanedKeys", parsed != null && JsonValues.truthy(parsed.get("gleaned"))
                        ? Json.write(jsKeys(parsed.get("gleaned"))) : nullText);
                entry.put("total", parsed != null && parsed.has("total")
                        ? Json.write(parsed.get("total")) : nullText);
                entry.put("isoCount", iso[0]);
                entry.put("body", Json.write(scrubbed));
                files.add(entry);
            }
        }
        return files;
    }

    /** {@code compact(Object.keys(value))} 的那份键序（走 JS 的枚举序，不是 Map 的插入序）。 */
    static ArrayNode jsKeys(JsonNode value) {
        List<String> insertion = new ArrayList<>();
        if (value != null && value.isObject()) {
            value.fieldNames().forEachRemaining(insertion::add);
        }
        ArrayNode keys = Json.arr();
        JsonValues.jsObjectKeys(insertion).forEach(keys::add);
        return keys;
    }

    /** 打完一发 {@code POST /extract} 之后，golden 记下来的全部可观测量。 */
    record ExtractOutcome(int status, JsonNode envelopeKeys, JsonNode payload, int isoCount,
                          JsonNode dataKeys, int routeCalls, JsonNode ctor, JsonNode invocations,
                          JsonNode cacheAfter, JsonNode progressAfter, JsonNode logs) {
    }

    /**
     * 跑一个 F 段用例：摆盘 → 装桩 → 打 {@code POST /extract} → （jobId 非空时）回读进度表。
     *
     * <p>异常按 {@code GlobalExceptionHandler} 的三条分支翻译成响应体，口径与 E 段的
     * {@link #call} 完全一致。
     */
    static ExtractOutcome callExtract(ExtractHarness harness, String name) {
        JsonNode scenario = record("extract", name);
        harness.engines().reset(scenario);
        harness.llm().reset(scenario);
        harness.logs().clear();
        for (JsonNode op : Json.read(scenario.path("prepare").asText())) {
            runExtractPrepare(op, harness);
        }
        ObjectNode body = Json.readObject(scenario.path("body").asText());
        String url = scenario.path("url").asText();
        int[] iso = new int[1];
        Response posted = invokeExtract(harness, body, queryParam(url, "asset"));
        JsonNode payload = scrubWork(scrubIsoAny(posted.envelope(), iso), harness.paths().dataDir());
        // ⚠ 回读进度表是**生成器的观测通道**，它的判据是 `String(body.jobId) !== ''`（对原值），
        // 与路由自己那条 `String(body.jobId || '')`（先过 `||`）**不是同一个口径**：
        // jobId 为 0 时路由折成 '' 一个字都不写，生成器却仍按 '0' 回读一次 ⇒ 拿到 404。
        // 这条差异本身就是 jobIdFalsyZeroWritesNoProgress 要钉的东西，别在夹具里抹平。
        JsonNode rawJobId = body.get("jobId");
        String jobId = rawJobId == null || rawJobId.isNull() || rawJobId.isMissingNode()
                ? "" : JsonValues.jsString(rawJobId);
        JsonNode progressAfter = NullNode.getInstance();
        if (!jobId.isEmpty()) {
            int[] progressIso = new int[1];
            Response polled = invokeProgress(harness, jobId);
            ObjectNode record = Json.obj();
            record.put("status", polled.status());
            record.set("payload", scrubWork(scrubIsoAny(polled.envelope(), progressIso),
                    harness.paths().dataDir()));
            record.put("isoCount", progressIso[0]);
            progressAfter = record;
        }
        return new ExtractOutcome(posted.status(), jsKeys(payload), payload, iso[0],
                payload.path("data").isObject() ? jsKeys(payload.get("data")) : NullNode.getInstance(),
                harness.llm().routeCalls, harness.engines().ctorRecord(),
                harness.engines().invocationRecord(), harness.engines().cacheAfter(harness),
                progressAfter, logsRecord(harness.logs()));
    }

    /** 一发请求的 {@code (状态码, 响应体)}；异常按 {@code GlobalExceptionHandler} 的三条分支翻译。 */
    private record Response(int status, ObjectNode envelope) {
    }

    /** 打一发 {@code POST /extract}。 */
    private static Response invokeExtract(ExtractHarness harness, ObjectNode body, String queryAsset) {
        long startedAt = System.currentTimeMillis();
        String path = "/api/org-graph/extract";
        String asset = queryAsset == null ? "" : queryAsset;
        try {
            return new Response(200, Api.ok(harness.extract().extract(body, queryAsset)));
        } catch (GraphBuilderException error) {
            OrgGraphRequestLogs.failure(harness.routeLog(), null, "POST", path, asset, error.statusCode(),
                    error.code(), System.currentTimeMillis() - startedAt, error.getMessage(), error);
            return new Response(error.statusCode(), Api.fail(error.code(), error.getMessage()));
        } catch (RuntimeException error) {
            String message = error.getMessage() == null ? "内部错误" : error.getMessage();
            OrgGraphRequestLogs.failure(harness.routeLog(), null, "POST", path, asset, 500,
                    OrgGraphRequestLogs.DEFAULT_CODE, System.currentTimeMillis() - startedAt, message, error);
            return new Response(500, Api.fail("ORG_GRAPH_ERROR", message));
        }
    }

    /** 打一发 {@code GET /extract-progress}（golden 在 jobId 非空时顺手回读一次）。 */
    private static Response invokeProgress(ExtractHarness harness, String jobId) {
        try {
            return new Response(200, Api.ok(harness.extract().progress(jobId)));
        } catch (GraphBuilderException error) {
            return new Response(error.statusCode(), Api.fail(error.code(), error.getMessage()));
        } catch (RuntimeException error) {
            return new Response(500, Api.fail("ORG_GRAPH_ERROR",
                    error.getMessage() == null ? "内部错误" : error.getMessage()));
        }
    }

    private static JsonNode logsRecord(List<String> logs) {
        ArrayNode array = Json.arr();
        logs.forEach(line -> array.add(eraseVolatile(line)));
        return array;
    }

    /**
     * golden 里 {@code logs} 的期望值：整段是 compact JSON 串，逐行擦掉不可移植内容后再摆回数组。
     *
     * <p>⚠ 期望值与实际值<b>两侧都要擦</b>——Node 侧的时间戳是生成器跑出来的、栈是 V8 的，
     * Java 侧的时间戳是真实墙钟、栈是 JVM 的，只擦一侧等于没擦。
     */
    static JsonNode expectedLogs(JsonNode scenario) {
        ArrayNode array = Json.arr();
        for (JsonNode line : Json.read(scenario.path("logs").asText())) {
            array.add(eraseVolatile(line.asText()));
        }
        return array;
    }

    /** 行首的 ISO 时间戳（{@code AppLog.format} 与 JS 的 {@code toISOString()} 同形）。 */
    private static final Pattern LOG_ISO = Pattern.compile("^\\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z ");

    /** {@code "stack":"…"}：Node 是 V8 栈、Java 是 JVM 栈，逐字对不上也不必对上。 */
    private static final Pattern LOG_STACK = Pattern.compile("\"stack\":\"(?:[^\"\\\\]|\\\\.)*\"");

    /** {@code "durationMs":N}：实测耗时，每次跑都不一样。 */
    private static final Pattern LOG_DURATION = Pattern.compile("\"durationMs\":-?\\d+(?:\\.\\d+)?");

    /**
     * 擦掉日志行里三类不可移植的内容：ISO 时间戳 → {@code <iso>}、stack → {@code <stack>}、
     * durationMs → {@code <ms>}。
     *
     * <p>与 core 的 {@code GraphExtractorGolden.eraseVolatile} 同口径（那边还要折 {@code "error"}
     * 里的引擎错误文案；F 段的日志一条都没有 {@code error} 键，用不上）。server 模块拿不到 core 的
     * test-jar，于是这里复制一份——<b>改一边记得改另一边</b>。
     */
    static String eraseVolatile(String line) {
        if (line == null) {
            return null;
        }
        String erased = LOG_STACK.matcher(line).replaceAll("\"stack\":\"<stack>\"");
        erased = LOG_DURATION.matcher(erased).replaceAll("\"durationMs\":<ms>");
        return LOG_ISO.matcher(erased).replaceFirst("<iso> ");
    }

    /**
     * {@code tools/llm-client.js} 的桩：只记 {@code getLLMRoute()} 的调用次数与返回值。
     * {@code chat} 被调到即失败——F 段一例都不该触达真的模型调用。
     */
    static final class ScriptedLlm implements LlmClient {

        private LlmRoute route;
        private int routeCalls;

        void reset(JsonNode scenario) {
            JsonNode json = Json.read(scenario.path("route").asText());
            route = json.isNull() ? null : new LlmRoute(fieldOf(json, "host"), fieldOf(json, "path"),
                    fieldOf(json, "apiKey"), fieldOf(json, "model"),
                    json.hasNonNull("provider") ? json.path("provider").asText() : null);
            routeCalls = 0;
        }

        private static String fieldOf(JsonNode json, String key) {
            return json.hasNonNull(key) ? json.path(key).asText() : null;
        }

        @Override
        public boolean available() {
            return route != null;
        }

        @Override
        public LlmRoute route() {
            routeCalls += 1;
            return route;
        }

        @Override
        public String chat(String prompt, String system, Options options) {
            throw new IllegalStateException("F 段不应触达 LlmClient.chat");
        }
    }

    /**
     * {@code tools/graph-extractor.js} 的桩：记下<b>构造入参 + docs + opts + hook 触发序</b>，
     * 按 golden 的 {@code hooks} 脚本回放回调，最后按 {@code result} 返回或按 {@code throws} 抛。
     *
     * <p>桩打在「整个 GraphExtractor」这一层而不是 {@code _callLLM}：内核 30 个方法由
     * {@code graphextractor-golden.json} 的 381 例逐字钉住，路由面一例都不重复。
     */
    static final class ScriptedEngines implements ExtractEngineFactory {

        private JsonNode hookScript = Json.arr();
        private JsonNode result = NullNode.getInstance();
        private String failure;
        private ObjectNode ctor;
        private final List<ObjectNode> invocations = new ArrayList<>();

        void reset(JsonNode scenario) {
            ctor = null;
            invocations.clear();
            hookScript = Json.read(scenario.path("hooks").asText());
            result = Json.read(scenario.path("result").asText());
            JsonNode thrown = Json.read(scenario.path("throws").asText());
            failure = thrown.isNull() ? null : thrown.asText();
        }

        @Override
        public ExtractEngine create(JsonNode options) {
            ctor = ctorRecordOf(options);
            return this::invoke;
        }

        JsonNode ctorRecord() {
            return ctor == null ? NullNode.getInstance() : ctor;
        }

        JsonNode invocationRecord() {
            ArrayNode array = Json.arr();
            invocations.forEach(array::add);
            return array;
        }

        JsonNode cacheAfter(ExtractHarness harness) {
            return cacheSnapshot(harness);
        }

        /** {@code FX.ctor} 那五个字段。两张派生表只记<b>键序</b>（全文由内核语料钉住）。 */
        private static ObjectNode ctorRecordOf(JsonNode options) {
            JsonNode opts = JsonValues.isObject(options) ? options : Json.obj();
            String nullText = Json.write(NullNode.getInstance());
            ObjectNode record = Json.obj();
            record.put("keys", Json.write(jsKeys(opts)));
            record.put("llmRoute", opts.get("llmRoute") == null ? UNDEF : Json.write(opts.get("llmRoute")));
            record.put("rootTitle", opts.get("rootTitle") == null ? UNDEF : Json.write(opts.get("rootTitle")));
            JsonNode entityTypes = opts.get("entityTypes");
            record.put("entityTypeKeys", JsonValues.truthy(entityTypes)
                    ? Json.write(jsKeys(entityTypes)) : nullText);
            JsonNode relationTypes = opts.get("relationTypes");
            record.put("relationTypeKeys", JsonValues.truthy(relationTypes)
                    ? Json.write(jsKeys(relationTypes)) : nullText);
            return record;
        }

        private ObjectNode invoke(List<JsonNode> docs, GraphExtractor.ResumableOptions options) {
            List<JsonNode> list = docs == null ? List.of() : docs;
            ObjectNode snapshot = options.snapshot();
            ObjectNode record = Json.obj();
            record.put("docCount", list.size());
            ArrayNode docArray = Json.arr();
            for (JsonNode doc : list) {
                ObjectNode item = Json.obj();
                item.set("id", doc.get("id"));
                item.set("title", doc.get("title"));
                item.set("content", doc.get("content"));
                docArray.add(item);
            }
            record.put("docs", Json.write(docArray));
            record.put("docKeys", Json.write(list.isEmpty() ? Json.arr() : jsKeys(list.get(0))));
            ArrayNode lengths = Json.arr();
            for (JsonNode doc : list) {
                // Node 是 list.map(d => String(d.content).length)——数组元素是**数字**不是字符串
                lengths.add(JsonValues.jsString(doc.get("content")).length());
            }
            record.put("lengths", Json.write(lengths));
            record.put("optKeys", Json.write(jsKeys(snapshot)));
            record.put("gleaning", snapshot.get("gleaning") == null ? UNDEF
                    : Json.write(snapshot.get("gleaning")));
            record.put("concurrency", snapshot.get("concurrency") == null ? UNDEF
                    : Json.write(snapshot.get("concurrency")));
            record.put("completedKeys", Json.write(jsKeys(orEmpty(snapshot.get("completed")))));
            record.put("gleanedKeys", Json.write(jsKeys(orEmpty(snapshot.get("gleaned")))));
            ObjectNode hooks = Json.obj();
            hooks.put("onDocDone", snapshot.path("onDocDone").booleanValue());
            hooks.put("onGleanStart", snapshot.path("onGleanStart").booleanValue());
            hooks.put("onGleanDone", snapshot.path("onGleanDone").booleanValue());
            record.put("hooks", Json.write(hooks));
            record.set("hookLog", Json.arr());
            invocations.add(record);

            ArrayNode hookLog = Json.arr();
            for (JsonNode step : hookScript) {
                String hook = step.path("hook").asText();
                switch (hook) {
                    case "docDone": {
                        GraphExtractor.DocDone callback = options.docDone();
                        if (callback == null) {
                            throw new IllegalStateException("onDocDone 缺失");
                        }
                        callback.onDocDone(step.path("docId").asText(),
                                entitiesOf(step.get("entities")), entitiesOf(step.get("relations")));
                        break;
                    }
                    case "gleanStart": {
                        GraphExtractor.GleanStart callback = options.gleanStart();
                        if (callback == null) {
                            throw new IllegalStateException("onGleanStart 缺失");
                        }
                        callback.onGleanStart(step.path("gleanTotal").asInt());
                        break;
                    }
                    case "gleanDone": {
                        GraphExtractor.GleanDone callback = options.gleanDone();
                        if (callback == null) {
                            throw new IllegalStateException("onGleanDone 缺失");
                        }
                        callback.onGleanDone(step.path("docId").asText(),
                                entitiesOf(step.get("entities")), entitiesOf(step.get("relations")));
                        break;
                    }
                    default:
                        throw new IllegalArgumentException("unknown hook: " + hook);
                }
                hookLog.add(hook);
            }
            record.put("hookLog", Json.write(hookLog));
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
            return (ObjectNode) result;
        }

        private static JsonNode orEmpty(JsonNode value) {
            return JsonValues.isObject(value) ? value : Json.obj();
        }

        /** {@code step.entities || []}：缺键即空表。 */
        private static List<ObjectNode> entitiesOf(JsonNode array) {
            List<ObjectNode> values = new ArrayList<>();
            if (JsonValues.isArray(array)) {
                array.forEach(item -> values.add((ObjectNode) item));
            }
            return values;
        }
    }
}
