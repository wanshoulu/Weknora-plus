package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.review.NodeReview;
import com.graphbuilder.core.review.NodeReviewText;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.GraphBuilderToolsController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3E-1 路由面对拍的共用夹具：装载 {@code parity/dump-nodereview.js} 在 Node 版
 * {@code routes/graph-builder-tools.js} 上实跑产出的 golden（B 段 {@code templateSpec} 27 例
 * + C 段 {@code routes} 75 例），并按 golden 自带的 {@code registry} / {@code templates}
 * 铺一份资产目录树。
 *
 * <p>与 {@code GenerateRoutes} 同规则做成 server 模块自己的一份（core 与 server 不共用 test-jar）。
 *
 * <p><b>打的是控制器而不是服务</b>：这个端点有三处形状只有控制器能钉住——
 * 请求体按 <b>UTF-8 读字节</b>（不看 {@code Content-Type} 的 charset）、响应头是 Node
 * {@code sendJSON} 写死的 {@code application/json; charset=utf-8}（带那个空格）、
 * 以及响应体<b>不套</b> {@code {success,data}}。
 *
 * <p><b>模型是纯数据驱动的回放</b>：golden 的每条 {@code llmCalls[]} 都记了
 * {@code {system, opts, prompt, reply, throws}}，{@link StubLlm} 按次序消费
 * {@code reply} / {@code throws}——「哪个场景喂了哪段回复」不靠两边测试代码各自手写，
 * 于是这一层不可能悄悄分叉。这正是 docs/00-migration-plan.md Phase 3 的验收口径：
 * <b>模型自由文本走录制回放，整形与校验逻辑走逐字对拍</b>。
 *
 * <p><b>{@code generatedAt} 不擦哨兵</b>：golden 把 {@code global.Date} 钉成
 * {@code 2026-01-02T03:04:05.678Z}，Java 侧给服务注入同一个 {@code Clock.fixed}，
 * 于是时间戳可以逐字比对——比 {@code GenerateRoutes} 的 {@code <iso>} 擦除法更严。
 *
 * <p><b>唯一擦除的是请求体解析失败的文案</b>：V8 与 Jackson 的 SyntaxError 文本不同
 * （同台账 #171 / #175 口径），两侧都折成 {@code 请求体解析失败：<parse-error>}。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.23。
 */
final class NodeReviewRoutes {

    /** B / C 两段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    static final Map<String, Integer> CASE_COUNTS = Map.of("templateSpec", 27, "routes", 75);
    /** 全部场景累计的模型调用次数（golden 的 {@code llmCallCount}）。 */
    static final int LLM_CALL_COUNT = 60;

    private static final String RESOURCE = "/parity/nodereview-routes-golden.json";
    /** 生成器给 JS {@code undefined} 用的哨兵。 */
    private static final String UNDEF = "__undef__";
    /** 生成器给「模板文件损坏」用的哨兵（真实内容是 {@code {oops}）。 */
    private static final String CORRUPT_TEMPLATE = "{oops";
    private static final String PARSE_ERROR_SENTINEL = "<parse-error>";
    private static final Pattern PARSE_ERROR = Pattern.compile("^(请求体解析失败：)[\\s\\S]*$");
    private static final String PATH = "/api/graph-builder/tools/node-review";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();
    private static int totalLlmCalls;
    private static final Set<String> SEEN_SYSTEMS = new LinkedHashSet<>();
    private static final Set<String> SEEN_OPTS = new LinkedHashSet<>();

    private static JsonNode golden;
    private static Path dataDir;

    private NodeReviewRoutes() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = NodeReviewRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-nodereview.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /** golden 钉住的 {@code new Date().toISOString()}；服务注入的固定时钟用同一个时刻。 */
    static Instant fixedNow() {
        return Instant.parse(loadGolden().path("fixedNow").asText());
    }

    static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    static JsonNode scenario(String name) {
        JsonNode node = section("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return node;
    }

    static List<String> scenarioNames() {
        return names("routes");
    }

    static JsonNode templateSpecRecord(String name) {
        JsonNode node = section("templateSpec").path(name);
        assertThat(node.isObject()).as("golden.templateSpec.%s 应存在", name).isTrue();
        return node;
    }

    static List<String> templateSpecNames() {
        return names("templateSpec");
    }

    private static List<String> names(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ── 守卫 ──

    static void assertSectionSize() {
        for (Map.Entry<String, Integer> entry : CASE_COUNTS.entrySet()) {
            assertThat(section(entry.getKey()).size())
                    .as("golden.%s 的用例数应与 caseCounts 一致", entry.getKey())
                    .isEqualTo((int) loadGolden().path("caseCounts").path(entry.getKey()).asDouble())
                    .isEqualTo(entry.getValue());
        }
    }

    /**
     * 覆盖守卫（双向）：两段 golden 的<b>每个</b>用例都必须被断言过，Java 侧也不能断言
     * golden 里没有的名字。这批场景里「四道丢弃门禁的次序」那几条最容易被后来的人
     * 当成重复用例删掉，于是漏一条就红。
     */
    static void assertCovered() {
        for (String section : List.of("templateSpec", "routes")) {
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

    /** 全局守卫：累计调用次数、system 去重集、opts 去重集三项与 golden 的全局字段对拍。 */
    static void assertLlmTotals() {
        assertThat(totalLlmCalls).as("golden.llmCallCount：全部场景累计的模型调用次数")
                .isEqualTo(loadGolden().path("llmCallCount").asInt())
                .isEqualTo(LLM_CALL_COUNT);
        assertThat(SEEN_SYSTEMS).as("golden.llmSystems：node-review 用过的 system prompt 去重集")
                .containsExactlyInAnyOrderElementsOf(decodedStrings("llmSystems"));
        assertThat(SEEN_OPTS).as("golden.llmOpts：node-review 用过的 opts 去重集（恒为 maxTokens 12000）")
                .containsExactlyInAnyOrderElementsOf(foldedOpts());
    }

    /** golden 的 {@code llmSystems} 是 {@code compact(system)} 去重后的字符串数组，要再解一层。 */
    private static List<String> decodedStrings(String field) {
        List<String> values = new ArrayList<>();
        Json.read(loadGolden().path(field).asText())
                .forEach(item -> values.add(Json.read(item.asText()).asText()));
        return values;
    }

    /** golden 的 {@code llmOpts} 是 {@code compact(opts)} 去重后的字符串数组，折成 maxTokens 整数串。 */
    private static Set<String> foldedOpts() {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode item : Json.read(loadGolden().path("llmOpts").asText())) {
            values.add(String.valueOf(foldMaxTokens(Json.read(item.asText()).path("maxTokens"))));
        }
        return values;
    }

    /**
     * Node 的第三参恒为 {@code {maxTokens: 12000}}（写死在源码里，不受请求体影响），
     * Java 的 {@link LlmClient.Options} 只有 {@code int}，直接取整即可；
     * {@code temperature} / {@code timeoutMillis} 记 0 表示「走默认」——Node 的 opts 里
     * 根本没有这两个键，{@code callLLMJson} 内部硬编码 0.2 与 300s。
     */
    private static int foldMaxTokens(JsonNode raw) {
        return JsonValues.truthy(raw) ? (int) JsonValues.jsNumber(raw) : LlmClient.DEFAULT_MAX_TOKENS;
    }

    static void markCovered(String section, String name) {
        assertThat(section(section).has(name)).as("golden.%s.%s 应存在", section, name).isTrue();
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    // ── 装配 ──

    record Harness(GraphBuilderToolsController controller, NodeReviewService service, StubLlm llm,
                   OrgGraphService orgGraph, DataPaths paths) {
    }

    static Harness harness(Path tempDir) throws IOException {
        dataDir = tempDir;
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(tempDir);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registry = new AssetRegistryStore(paths);
        AssetStore assetStore = new AssetStore(paths, properties);
        StubLlm llm = new StubLlm();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        OrgGraphService orgGraph = new OrgGraphService(registry, assetStore, quality, properties);
        // 固定时钟：generatedAt 与 golden 逐字相同，不必擦成哨兵
        NodeReviewService service = new NodeReviewService(orgGraph, llm,
                Clock.fixed(fixedNow(), ZoneOffset.UTC));
        GraphBuilderToolsController controller = new GraphBuilderToolsController(service);
        buildFixtureTree(paths, registry);
        return new Harness(controller, service, llm, orgGraph, paths);
    }

    /**
     * 按 golden 的 {@code registry} 与 {@code templates} 铺目录树——<b>不</b>在 Java 里重打一遍
     * 模板内容，于是「Java 少写一个字段」这类偏差不会被两侧的夹具差异互相掩盖。
     *
     * <p>{@code templates} 的三种值：{@code "null"} = 刻意不放 template.json
     * （{@code readIfExists} → null → 模板小节整个消失）；{@code {"__corrupt":true}} = 写
     * {@code {oops}（Node 的 {@code JSON.parse} 与 Java 的 {@code readIfExists} 都失败）；
     * 其余是模板原文。
     *
     * <p>每份模板都带 {@code starter_graph}，所以 Node require 路由时跑的
     * {@code migrateRegistryAssetTemplates()} 是幂等空转、不回写文件——Java 侧不必复刻迁移。
     */
    private static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        registry.saveRegistry(Json.readObject(loadGolden().path("registry").asText()));
        JsonNode templates = Json.read(loadGolden().path("templates").asText());
        Iterator<Map.Entry<String, JsonNode>> iterator = templates.fields();
        while (iterator.hasNext()) {
            Map.Entry<String, JsonNode> entry = iterator.next();
            String assetId = entry.getKey();
            Files.createDirectories(paths.assetStorageDir(assetId));
            JsonNode raw = entry.getValue();
            assertThat(raw.isTextual()).as("golden.templates.%s 应是字符串", assetId).isTrue();
            String text = raw.asText();
            if ("null".equals(text)) {
                continue;
            }
            JsonNode parsed = Json.read(text);
            Files.writeString(paths.assetTemplate(assetId),
                    parsed.isObject() && parsed.has("__corrupt") ? CORRUPT_TEMPLATE : text,
                    StandardCharsets.UTF_8);
        }
    }

    // ── B 段：buildTemplateFieldSpec ──

    /**
     * 镜像 Node 的 {@code buildTemplateFieldSpec(assetId, kind, element)} <b>整体</b>
     * （含 {@code if (!assetId) return ''} 与那层只包住 resolve + 读盘 + parse 的 try/catch），
     * 只是把「读盘」换成 Java 的 {@link Json#readIfExists}。
     */
    static String templateSpecOf(Harness harness, String name) {
        JsonNode record = templateSpecRecord(name);
        JsonNode assetIdNode = decode(record.get("assetId"));
        JsonNode kindNode = decode(record.get("kind"));
        JsonNode element = decode(record.get("element"));
        // Node: var assetId = String(body.assetId || '').trim() —— 路由层已归一，这里同样归一
        String assetId = JsonValues.jsTrim(
                JsonValues.truthy(assetIdNode) ? JsonValues.jsString(assetIdNode) : "");
        String kind = JsonValues.truthy(kindNode)
                ? JsonValues.jsString(kindNode) : NodeReviewText.KIND_DEFAULT;
        assertThat(record.get("throws").isNull())
                .as("golden.templateSpec.%s：Node 侧没有抛异常（抛了就说明踩到了 #206 那条偏离）", name)
                .isTrue();
        if (assetId.isEmpty()) {
            return "";
        }
        JsonNode template;
        try {
            template = Json.readIfExists(harness.orgGraph().resolve(assetId).templatePath());
        } catch (RuntimeException error) {
            return "";
        }
        return NodeReview.templateFieldSpec(template, kind, element);
    }

    /**
     * golden 自带的模板原文（{@code rec(readTemplate(...))}）→ 节点。
     * {@code "null"} 与 {@code {"__corrupt":true}} 都还原成 null：这两种情况下 Node 的
     * {@code JSON.parse(readFileSync(...))} 抛错被内层 catch 接成 {@code return ''}，
     * 语义上等价于「模板读不出来」。
     */
    static JsonNode templateGoldenOf(String name) {
        JsonNode raw = templateSpecRecord(name).get("template");
        if (raw == null || raw.isNull()) {
            return null;
        }
        assertThat(raw.isTextual()).as("golden.templateSpec.%s 的 template 应是字符串", name).isTrue();
        if ("null".equals(raw.asText())) {
            return null;
        }
        JsonNode parsed = Json.read(raw.asText());
        return parsed.isObject() && parsed.has("__corrupt") ? null : parsed;
    }

    /**
     * 用 golden 自带的模板原文直接喂 core（绕过磁盘），把「模板解析 + 类型匹配」与
     * 「资产解析 + 读盘」两层分开钉：{@link #templateSpecOf} 走的是完整 Node 镜像，
     * 这一条只走 {@link NodeReview#templateFieldSpec}，于是夹具树铺错了不会把 core 的
     * 回归一起掩盖掉。
     */
    static String templateSpecFromGoldenTemplate(String name) {
        JsonNode record = templateSpecRecord(name);
        JsonNode kindNode = decode(record.get("kind"));
        String kind = JsonValues.truthy(kindNode)
                ? JsonValues.jsString(kindNode) : NodeReviewText.KIND_DEFAULT;
        return NodeReview.templateFieldSpec(templateGoldenOf(name), kind, decode(record.get("element")));
    }

    /**
     * 给「golden 表达不出来的手写场景」造一份最小回放脚本：一次模型调用、固定回复、不抛错。
     * 形状与 golden 的 {@code llmCalls[]} 完全一致，于是 {@link StubLlm} 不需要第二条代码路径。
     */
    static JsonNode replayScenario(String reply) {
        ObjectNode step = Json.obj();
        step.putNull("throws");
        step.put("reply", reply);
        ArrayNode steps = Json.arr();
        steps.add(step);
        return Json.obj().put("llmCalls", Json.stringify(steps));
    }

    // ── C 段：路由面 ──

    record Outcome(int status, String contentType, List<String> bodyKeys, ObjectNode body) {
    }

    /** 按 golden 记录的 requestBody 原样打一遍控制器（原文进、原文出，不经任何反序列化）。 */
    static Outcome call(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        JsonNode rawBody = scenario.get("requestBody");
        assertThat(rawBody).as("golden.routes.%s 应带 requestBody", name).isNotNull();
        String text = rawBody.isNull() ? "" : rawBody.asText();
        // noBodyAtAll：Node 那边是「一个 data 事件都没发就 end」⇒ Buffer.concat([]) = ''
        byte[] bytes = UNDEF.equals(text) ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
        harness.llm().script(scenario);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setRequestURI(PATH);
        request.setContentType("application/json");
        request.setContent(bytes);

        ResponseEntity<ObjectNode> response;
        try {
            response = harness.controller().nodeReview(request);
        } catch (IOException | RuntimeException error) {
            throw new AssertionError("routes." + name + "：异常不该逃逸出 NodeReviewService——"
                    + "一旦落到 GlobalExceptionHandler，响应壳就变成 {success,error{code}} 了", error);
        }
        ObjectNode body = response.getBody();
        assertThat(body).as("routes.%s 的响应体不该为空", name).isNotNull();

        ObjectNode scrubbed = body.deepCopy();
        JsonNode error = scrubbed.get("error");
        if (error != null && error.isTextual()) {
            scrubbed.put("error",
                    PARSE_ERROR.matcher(error.asText()).replaceAll("$1" + PARSE_ERROR_SENTINEL));
        }
        return new Outcome(response.getStatusCode().value(),
                response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE), keysOf(body), scrubbed);
    }

    /** 一个场景的完整对拍：状态码、Content-Type、响应体键序、响应体逐字、模型调用记录。 */
    static void assertScenario(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        Outcome outcome = call(harness, name);

        assertThat(outcome.status()).as("routes.%s 的状态码", name)
                .isEqualTo(scenario.get("status").asInt());
        assertThat(outcome.contentType()).as("routes.%s 的 Content-Type", name)
                .isEqualTo(scenario.get("contentType").asText());
        assertThat(Json.stringify(textArray(outcome.bodyKeys())))
                .as("routes.%s 的响应体键序", name)
                .isEqualTo(scenario.get("bodyKeys").asText());
        assertThat(Json.stringify(outcome.body()))
                .as("routes.%s 的响应体（逐字，含 items[].id 的 sha1 前 12 位）", name)
                .isEqualTo(scenario.get("body").asText());

        assertLlmCalls(name, harness.llm(), Json.read(scenario.get("llmCalls").asText()));
        markCovered("routes", name);
    }

    private static void assertLlmCalls(String name, StubLlm llm, JsonNode expected) {
        assertThat(llm.calls).as("routes.%s 的模型调用次数", name).hasSize(expected.size());
        for (int index = 0; index < expected.size(); index += 1) {
            JsonNode call = expected.get(index);
            StubLlm.Call actual = llm.calls.get(index);
            totalLlmCalls += 1;
            SEEN_SYSTEMS.add(actual.system());
            SEEN_OPTS.add(String.valueOf(actual.options().maxTokens()));
            assertThat(actual.prompt())
                    .as("routes.%s 第 %d 次调用的 prompt（整段逐字）", name, index)
                    .isEqualTo(call.get("prompt").asText());
            assertThat(actual.system()).as("routes.%s 第 %d 次调用的 system", name, index)
                    .isEqualTo(call.get("system").asText());
            assertThat(actual.options()).as("routes.%s 第 %d 次调用的 opts", name, index)
                    .isEqualTo(new LlmClient.Options(foldMaxTokens(call.path("opts").path("maxTokens")), 0d, 0L));
        }
    }

    private static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /** {@code rec(value)} 的反操作：哨兵还原成 undefined，其余按 JSON 解一层。 */
    static JsonNode decode(JsonNode raw) {
        assertThat(raw).as("golden 记录不该缺字段").isNotNull();
        if (raw.isNull()) {
            return raw;
        }
        assertThat(raw.isTextual()).as("golden 的入参应是 JSON.stringify 后的字符串").isTrue();
        return UNDEF.equals(raw.asText()) ? MissingNode.getInstance() : Json.read(raw.asText());
    }

    /**
     * 模型桩：按 golden 的 {@code llmCalls[]} 逐条回放。
     *
     * <p>{@code throws} 非 null 时抛 {@link GraphBuilderException}（对应 Node 桩里那个
     * {@code Object.assign(new Error(message), {code, statusCode:503})}）；
     * 消息是<b>空串</b>也要照样抛——路由靠 {@code error.message || '未知错误'} 回落，
     * 于是「模型挂了但没给原因」这条路径才有人钉住。
     * {@code reply} 为 JSON null 时返回 {@code null}，对应 Node 桩的 {@code reply: () => null}
     * ⇒ {@code String(llmRaw || '')} 折成空串 ⇒ 解析失败 502。
     */
    static final class StubLlm implements LlmClient {

        private static final LlmRoute ROUTE =
                new LlmRoute("fake.local", "/chat/completions", "sk-fake", "fake-model", "fake");

        final List<Call> calls = new ArrayList<>();
        private final Deque<JsonNode> script = new ArrayDeque<>();

        record Call(String prompt, String system, Options options) {
        }

        void script(JsonNode scenario) {
            calls.clear();
            script.clear();
            Json.read(scenario.path("llmCalls").asText()).forEach(script::add);
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmRoute route() {
            return ROUTE;
        }

        @Override
        public String chat(String prompt, String system, Options options) {
            calls.add(new Call(prompt, system, options));
            JsonNode step = script.poll();
            assertThat(step).as("模型被多调了一次（golden 里没有对应的回放记录）").isNotNull();
            JsonNode failure = step.get("throws");
            if (failure != null && !failure.isNull()) {
                throw new GraphBuilderException("LLM_UNAVAILABLE", failure.asText(), 503);
            }
            JsonNode reply = step.get("reply");
            return reply == null || reply.isNull() ? null : reply.asText();
        }
    }
}
