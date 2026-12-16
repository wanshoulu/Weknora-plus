package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.OrgGraphController;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3B-1 路由面对拍的共用夹具：装载 {@code parity/dump-qualitytools.js} H 段在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden（33 个场景），并铺一份<b>逐字段对应</b>的资产目录树。
 *
 * <p>与 {@code EnhanceRoutes} 同规则做成 server 模块自己的一份（core 与 server 不共用 test-jar，
 * 原因见 README「已知限制」）。
 *
 * <p><b>输入直接取自 golden</b>：每个场景的 {@code requestBody} 与 {@code url} 都是生成器实跑时
 * 真正发给 Node 路由的原文，Java 侧照单全收（含查询参数里的 {@code asset}），于是两侧不可能
 * 因为「夹具各自手写」而互相掩盖偏差。
 *
 * <p><b>假模型</b>：Node 侧靠 {@code require.cache} 抢占 {@code tools/llm-client.js}，Java 侧用
 * {@link StubLlm} 顶上 {@link LlmClient} SPI。{@code getLLMRoute} 的四级优先级已由批次 3A 的
 * {@code LlmRoutesGoldenTest} / {@code RoutedLlmClientGoldenTest} 覆盖，这里只验路由面自己的逻辑。
 *
 * <p><b>路径擦除</b>：{@code ORG_GRAPH_TEMPLATE_MISSING} 的文案里带模板绝对路径，生成器已把它
 * 擦成 {@code <work>/data/...}；Java 侧按 {@link #scrub} 把 {@code @TempDir} 擦成同一个哨兵。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.16。
 */
final class QualityToolsRoutes {

    /** H 段的场景数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    static final Map<String, Integer> CASE_COUNTS = Map.of("routes", 33);

    private static final String RESOURCE = "/parity/qualitytools-routes-golden.json";
    private static final String WORK_SENTINEL = "<work>/data";
    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private QualityToolsRoutes() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = QualityToolsRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-qualitytools.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    static JsonNode root() {
        return loadGolden();
    }

    static JsonNode scenario(String name) {
        JsonNode node = loadGolden().path("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return node;
    }

    static List<String> scenarioNames() {
        List<String> names = new ArrayList<>();
        loadGolden().path("routes").fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 段守卫：场景数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    static void assertSectionSize() {
        assertThat(loadGolden().path("routes").size())
                .as("golden.routes 的场景数应与 caseCounts 一致")
                .isEqualTo((int) loadGolden().path("caseCounts").path("routes").asDouble())
                .isEqualTo(CASE_COUNTS.get("routes"));
    }

    /**
     * 覆盖守卫（按前缀）：H 段的 33 个场景由两个测试类分头对拍（{@code resolve*} 13 条、
     * {@code fill*} 20 条），而 JUnit 不保证类间执行顺序，所以每个类只守卫<b>自己那一半</b>。
     * 两个 {@code @AfterAll} 合起来才等于「H 段全覆盖」，任一侧漏拍都会红。
     */
    static void assertPrefixCovered(String prefix, int expected) {
        Set<String> seen = COVERED.getOrDefault("routes", Set.of());
        List<String> missing = new ArrayList<>();
        List<String> total = new ArrayList<>();
        loadGolden().path("routes").fieldNames().forEachRemaining(name -> {
            if (!name.startsWith(prefix)) {
                return;
            }
            total.add(name);
            if (!seen.contains(name)) {
                missing.add(name);
            }
        });
        assertThat(total).as("golden.routes 里 %s* 的场景数", prefix).hasSize(expected);
        assertThat(missing).as("golden.routes 里 %s* 有未对拍的场景", prefix).isEmpty();
    }

    // ── 路径擦除 ──

    private static Path dataDir;

    /** 把 Java 的一次性数据目录擦成生成器用的同一个哨兵，好与 golden 逐字比对。 */
    static String scrub(String text) {
        if (text == null || dataDir == null) {
            return text;
        }
        return text.split(dataDir.toString(), -1).length == 1
                ? text
                : text.replace(dataDir.toString(), WORK_SENTINEL);
    }

    static JsonNode scrubNode(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode() || !value.isTextual()) {
            return value;
        }
        return com.fasterxml.jackson.databind.node.TextNode.valueOf(scrub(value.asText()));
    }

    // ── 装配 ──

    record Harness(OrgGraphController controller, GraphToolsService tools, StubLlm llm,
                   OrgGraphService orgGraph, AssetStore assetStore, DataPaths paths) {
    }

    static Harness harness(Path tempDir) throws IOException {
        dataDir = tempDir;
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(tempDir);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registry = new AssetRegistryStore(paths);
        AssetStore assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        StubLlm llm = new StubLlm();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        OrgGraphService orgGraph = new OrgGraphService(registry, assetStore, quality, properties);
        GraphToolsService tools = new GraphToolsService(orgGraph, assetStore, llm);
        AssetContentService content = new AssetContentService(registry, assetStore);
        OrgGraphController controller =
                new OrgGraphController(orgGraph, quality, content, null, null, tools, null);
        buildFixtureTree(paths, registry);
        return new Harness(controller, tools, llm, orgGraph, assetStore, paths);
    }

    /**
     * 与 {@code parity/dump-qualitytools.js} 的 {@code buildFixtureTree} 逐资产对应：
     * asset-a 有模板、asset-b <b>没有</b>模板（{@code /resolve-entities} 吞掉、{@code /fill-gaps} 抛 500）、
     * asset-c 的模板是损坏的 {@code {oops}。
     */
    private static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        String template = loadGolden().path("template").asText();
        Files.createDirectories(paths.assetStorageDir("asset-a"));
        Files.writeString(paths.assetTemplate("asset-a"), template, StandardCharsets.UTF_8);
        Files.createDirectories(paths.assetStorageDir("asset-b"));
        Files.createDirectories(paths.assetStorageDir("asset-c"));
        Files.writeString(paths.assetTemplate("asset-c"), "{oops", StandardCharsets.UTF_8);

        ObjectNode store = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(EnhanceRoutes.record("asset-a", "甲资产", "3B 夹具", "2026-01-01T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-b", "乙资产", "无模板", "2026-01-02T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-c", "丙资产", "模板损坏", "2026-01-03T00:00:00.000Z"));
        store.set("assets", assets);
        store.set("builtinMeta", Json.obj());
        registry.saveRegistry(store);
    }

    // ── 调用与比对 ──

    record Outcome(int status, List<String> envelopeKeys, JsonNode data, JsonNode error) {
    }

    /** 按 golden 记录的 method / url / requestBody 原样打一遍控制器。 */
    static Outcome call(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        assertThat(scenario.get("method").asText()).as("golden.routes.%s 的 method", name).isEqualTo("POST");
        String url = scenario.get("url").asText();
        ObjectNode body = Json.readObject(scenario.get("requestBody").asText());
        String queryAsset = queryParam(url);
        harness.llm().calls.clear();
        try {
            // 控制器方法本身就返回 {success,data} 外壳，这里不再包一层
            ObjectNode envelope = url.contains("/fill-gaps")
                    ? harness.controller().fillGaps(body, queryAsset)
                    : harness.controller().resolveEntities(body, queryAsset);
            return new Outcome(200, keysOf(envelope), envelope.get("data"), null);
        } catch (GraphBuilderException error) {
            ObjectNode envelope = Api.fail(error.code(), error.getMessage());
            return new Outcome(error.statusCode(), keysOf(envelope), null, envelope.get("error"));
        }
    }

    /**
     * 一个场景的完整对拍：状态码、外壳键序、data / error 逐字（路径擦除后）、以及模型调用记录。
     */
    static void assertScenario(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        Outcome outcome = call(harness, name);

        assertThat(outcome.status()).as("routes.%s 的状态码", name).isEqualTo(scenario.get("status").asInt());
        assertThat(Json.stringify(textArray(outcome.envelopeKeys)))
                .as("routes.%s 的外壳键序", name)
                .isEqualTo(scenario.get("envelopeKeys").asText());

        JsonNode expectedData = scenario.get("data");
        if (expectedData == null || expectedData.isNull()) {
            assertThat(outcome.data()).as("routes.%s 不应有 data", name).isNull();
        } else {
            assertThat(outcome.data()).as("routes.%s 应有 data", name).isNotNull();
            assertThat(Json.stringify(scrubDeep(outcome.data())))
                    .as("routes.%s 的 data", name)
                    .isEqualTo(expectedData.asText());
        }

        JsonNode expectedError = scenario.get("error");
        if (expectedError == null || expectedError.isNull()) {
            assertThat(outcome.error()).as("routes.%s 不应有 error", name).isNull();
        } else {
            assertThat(outcome.error()).as("routes.%s 应有 error", name).isNotNull();
            assertThat(Json.stringify(scrubDeep(outcome.error())))
                    .as("routes.%s 的 error", name)
                    .isEqualTo(expectedError.asText());
        }

        assertLlmCalls(name, harness.llm(), Json.read(scenario.get("llmCalls").asText()));
        COVERED.computeIfAbsent("routes", key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 模型调用记录逐条比对。
     *
     * <p>{@code opts} 两侧的表达方式不同，按<b>双向登记</b>处理：golden 记的是 Node 的
     * {@code undefined}（折成 {@code null}，因为 {@code callLLMJson(prompt, system)} 不传第三参），
     * Java 记的是 {@link LlmClient.Options#defaults()}——两者指的是同一件事
     * （8192 / 0.2 / 300s，见 {@code tools/llm-client.js} 的默认值）。
     */
    private static void assertLlmCalls(String name, StubLlm llm, JsonNode expected) {
        assertThat(llm.calls).as("routes.%s 的模型调用次数", name).hasSize(expected.size());
        for (int index = 0; index < expected.size(); index += 1) {
            JsonNode call = expected.get(index);
            StubLlm.Call actual = llm.calls.get(index);
            assertThat(actual.system()).as("routes.%s 第 %d 次调用的 system", name, index)
                    .isEqualTo(call.get("system").asText());
            assertThat(call.get("opts").isNull())
                    .as("routes.%s 第 %d 次调用：Node 未传 opts", name, index).isTrue();
            assertThat(actual.options()).as("routes.%s 第 %d 次调用：Java 用全默认值", name, index)
                    .isEqualTo(LlmClient.Options.defaults());
            assertThat(actual.prompt()).as("routes.%s 第 %d 次调用的 prompt", name, index)
                    .isEqualTo(call.get("prompt").asText());
        }
    }

    private static JsonNode scrubDeep(JsonNode value) {
        if (value == null || value.isNull() || value.isValueNode()) {
            return scrubNode(value);
        }
        if (value.isArray()) {
            ArrayNode array = Json.arr();
            value.forEach(item -> array.add(scrubDeep(item)));
            return array;
        }
        ObjectNode object = Json.obj();
        value.fields().forEachRemaining(entry -> object.set(entry.getKey(), scrubDeep(entry.getValue())));
        return object;
    }

    private static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        while (iterator.hasNext()) {
            keys.add(iterator.next());
        }
        return keys;
    }

    /** golden 里的 url 形如 {@code /api/org-graph/fill-gaps?asset=asset-a}；没有查询参数时回 null。 */
    private static String queryParam(String url) {
        int question = url.indexOf('?');
        if (question < 0) {
            return null;
        }
        for (String pair : url.substring(question + 1).split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && "asset".equals(pair.substring(0, equals))) {
                return pair.substring(equals + 1);
            }
        }
        return null;
    }

    /**
     * 模型桩：与生成器用 {@code require.cache} 顶掉 {@code tools/llm-client.js} 的那份同构——
     * 可切「无路由」（触发 503）、可换回包、可抛错，并逐次记录 {@code {prompt, system, options}}。
     */
    static final class StubLlm implements LlmClient {

        private static final LlmRoute ROUTE =
                new LlmRoute("fake.local", "/chat/completions", "sk-fake", "fake-model", "fake");

        final List<Call> calls = new ArrayList<>();
        String reply = "{\"fills\":[]}";
        GraphBuilderException error;
        boolean noRoute;

        record Call(String prompt, String system, Options options) {
        }

        void reply(String response) {
            this.reply = response;
            this.error = null;
        }

        void failWith(GraphBuilderException failure) {
            this.error = failure;
        }

        void noRoute(boolean disabled) {
            this.noRoute = disabled;
        }

        @Override
        public boolean available() {
            return !noRoute;
        }

        @Override
        public LlmRoute route() {
            return noRoute ? null : ROUTE;
        }

        @Override
        public String chat(String prompt, String system, Options options) {
            calls.add(new Call(prompt, system, options));
            if (error != null) {
                throw error;
            }
            return reply;
        }
    }
}
