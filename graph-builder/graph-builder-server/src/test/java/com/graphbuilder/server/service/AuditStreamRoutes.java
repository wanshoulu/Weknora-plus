package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.quality.GraphAudit;
import com.graphbuilder.core.quality.PartitionedAudit;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.AuditStreamController;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3E-2 路由面对拍的共用夹具：装载 {@code parity/dump-auditstream.js} 在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden（{@code streams} 段 41 例；台账 #297
 * 从 49 例删掉了 6 例代理与 2 例 session-id 场景），
 * 并铺一份<b>逐资产对应</b>的目录树（asset-a 有模板 / asset-b 无模板 / asset-c 模板损坏）。
 *
 * <p>与 {@code GraphAuditRoutes} 同规则做成 server 模块自己的一份（core 与 server 不共用 test-jar）。
 *
 * <p><b>比的是 SSE 帧的字节</b>：这个端点没有 {@code {success,data}} 外壳、状态码恒 200，
 * 契约全在「哪几帧、什么次序、每帧逐字长什么样」上，所以 {@link #call} 收的是
 * {@code MockHttpServletResponse} 的<b>整段响应体</b>，按 {@code \n\n} 切回帧再逐字比。
 *
 * <p><b>模型回放以 prompt 全文的 sha1 为主键</b>（不是按次序 shift）：分治路径的重试退避在 Node 里走
 * {@code setTimeout} 宏任务、4 个 worker 轮转（实测 {@code partitionedAllBatchesFail} 的调用序是
 * {@code [A,B,C,D]} 三轮再 {@code [G]} 三轮），Java 的对拍用<b>同步执行器</b>是逐批跑完
 * （{@code A,A,A,B,B,B,…}）——两侧调用<b>次序</b>必然不同，但 {@code onBatch} / {@code onProgress}
 * 的次序相同 ⇒ <b>帧序</b>（也就是 SSE 契约本身）完全一致。于是 {@link #assertLlmCalls} 比的是
 * 「按 sha1 排序后的调用集合 + 总数」，帧序另行逐字比。
 *
 * <p>{@code promptRecord}（行数 + 头 20 行 + 尾 5 行）<b>不能</b>当回放主键：{@code tree(40,26)} 切成
 * 4 批时第 2、3 批的 {@code lines} 都是 440、head/tail 逐字相同（差异全在中间的节点清单里），
 * 而假模型的回复是「批内发现第N批」⇒ 按 record 建索引会把两批的回复串台。record 只给人看
 * （prompt 组装漂移时能读出差异在哪几行），机器一律走 {@code promptSha1}。
 *
 * <p><b>大请求体按 recipe 重建</b>：9 个大图用例的正文有 60KB–1.1MB，golden 只记配方
 * （{@code wide} / {@code tree} / {@code chain} / {@code pad}），Java 侧按同一配方重建，
 * 并用 golden 记的 {@code requestBodyBytes} 钉住「重建出来的字节数与 Node 实发的一致」。
 *
 * <p><b>对话建图移除之后（台账 #297）</b>：SSE 端点从
 * {@code /api/org-graph/builder-agent/v1/sessions/:id/audit-stream} 改为
 * {@code /api/org-graph/audit-stream}，原先「同一前缀里其余路径 Node 503 / Java 404」的
 * 6 例代理分流用例已从 golden 删除；{@link #assertRouteGuards} 改为钉新路径的
 * 精确匹配（GET、末尾斜杠、多段、旧前缀都不得命中）。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.24。
 */
final class AuditStreamRoutes {

    /** {@code streams} 段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    static final Map<String, Integer> CASE_COUNTS = Map.of("streams", 41);
    /** 全部用例累计的模型调用次数（golden 的 {@code llmCallCount}）。 */
    static final int LLM_CALL_COUNT = 69;

    private static final String RESOURCE = "/parity/auditstream-golden.json";
    /** {@link #callWithBody} 用的样例路径（与 golden 的 {@code streamPath} 同形）。 */
    private static final String PATH_SAMPLE = "/api/org-graph/audit-stream";
    private static final String WORK_SENTINEL = "<work>/data";

    /** 超过此行数的 prompt 只比对「行数 + 头 20 行 + 尾 5 行」（与生成器的 {@code promptRecord} 同规则）。 */
    private static final int PROMPT_FULL_LIMIT = 150;

    /**
     * Java 侧不写死正则，而是<b>从控制器注解反推</b>出 Spring 的 {@link PathPattern}，
     * 再用 {@link #assertRouteGuards} 钉住「精确路径 + POST」的口径。
     */
    private static final PathPattern STREAM_PATTERN = streamPatternFromAnnotations();

    private static final Set<String> COVERED = new LinkedHashSet<>();
    private static final Set<String> SYSTEMS = new LinkedHashSet<>();

    private static JsonNode golden;
    private static Path dataDir;

    private AuditStreamRoutes() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = AuditStreamRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-auditstream.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    static JsonNode scenario(String name) {
        JsonNode node = loadGolden().path("streams").path(name);
        assertThat(node.isObject()).as("golden.streams.%s 应存在", name).isTrue();
        return node;
    }

    static List<String> scenarioNames() {
        List<String> names = new ArrayList<>();
        loadGolden().path("streams").fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 段守卫：用例数与累计调用数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    static void assertSectionSize() {
        assertThat(loadGolden().path("streams").size())
                .as("golden.streams 的用例数应与 caseCounts 一致")
                .isEqualTo((int) loadGolden().path("caseCounts").path("streams").asDouble())
                .isEqualTo(CASE_COUNTS.get("streams"));
        assertThat(loadGolden().path("llmCallCount").asText())
                .as("golden.llmCallCount：全部用例累计的模型调用次数")
                .isEqualTo(String.valueOf(LLM_CALL_COUNT));
    }

    /** 覆盖守卫：golden 里 {@code streams} 的每个用例都必须被断言过，反之亦然。 */
    static void assertCovered() {
        List<String> missing = new ArrayList<>();
        for (String name : scenarioNames()) {
            if (!COVERED.contains(name)) {
                missing.add(name);
            }
        }
        assertThat(missing).as("golden.streams 有未对拍的用例").isEmpty();
        assertThat(COVERED).as("夹具断言了 golden 里不存在的用例")
                .hasSize(scenarioNames().size());
    }

    /**
     * 顶层守卫：SSE 三个响应头、路径样例、{@code AUDIT_LIMITS}、system prompt 与 opts 口径。
     *
     * <p>{@code llmOpts} 是 {@code ["null"]}——Node 的 {@code callLLMJson(prompt, system)} 从不传第三参，
     * 于是 maxTokens / temperature / timeout 全走默认（8192 / 0.2 / 300s）；Java 侧显式传
     * {@link LlmClient.Options#defaults()}，两者是同一件事（双向登记，见 {@link #assertLlmCalls}）。
     */
    static void assertGoldenGuards() {
        assertThat(loadGolden().path("sseHeaders").asText())
                .as("golden.sseHeaders：三个响应头的字面量（Content-Type 带那个空格）")
                .isEqualTo("{\"Content-Type\":\"text/event-stream; charset=utf-8\","
                        + "\"Cache-Control\":\"no-cache\",\"Connection\":\"keep-alive\"}");
        assertThat(loadGolden().path("streamPath").asText())
                .as("golden.streamPath 应能被 Java 的 SSE 映射接住")
                .matches(path -> streamPathMatches("POST", path));
        assertThat(Json.stringify(GraphAudit.limits()))
                .as("AUDIT_LIMITS：流式端点与 POST /audit 共用同一套阈值")
                .isEqualTo(loadGolden().path("auditLimits").asText());
        assertThat(SYSTEMS).as("golden.llmSystems：全程只用一句 system prompt")
                .containsExactlyInAnyOrderElementsOf(readStringArray(loadGolden().path("llmSystems").asText()));
        assertThat(readStringArray(loadGolden().path("llmOpts").asText()))
                .as("golden.llmOpts：Node 侧从未传第三参")
                .containsExactly("null");
        assertThat(GraphAudit.AUDIT_SYSTEM_PROMPT)
                .as("system prompt 的字面量")
                .isEqualTo(readStringArray(loadGolden().path("llmSystems").asText()).get(0));
    }

    private static List<String> readStringArray(String text) {
        List<String> values = new ArrayList<>();
        Json.read(text).forEach(item -> values.add(item.asText()));
        return values;
    }

    // ── 路径匹配：Spring 的映射 vs Node 的正则 ──

    /**
     * 从 {@link AuditStreamController} 的注解反推出 SSE 映射的 {@link PathPattern}。
     * 这样「映射变了 ⇒ 哪些用例该走代理」会跟着变，不会与生产代码脱钩。
     */
    private static PathPattern streamPatternFromAnnotations() {
        String base = String.join("", AuditStreamController.class.getAnnotation(RequestMapping.class).value());
        String suffix = null;
        for (Method method : AuditStreamController.class.getDeclaredMethods()) {
            PostMapping mapping = method.getAnnotation(PostMapping.class);
            if (mapping != null) {
                assertThat(suffix).as("AuditStreamController 应只有一个 @PostMapping").isNull();
                suffix = String.join("", mapping.value());
            }
        }
        assertThat(suffix).as("AuditStreamController 应有一个 @PostMapping").isNotNull();
        return PathPatternParser.defaultInstance.parse(base + suffix);
    }

    /** 该 method + url 会不会落到 Java 的 SSE 映射上（查询参数不参与匹配）。 */
    static boolean streamPathMatches(String method, String url) {
        return "POST".equals(method) && STREAM_PATTERN.matches(PathContainer.parsePath(pathOf(url)));
    }

    private static String pathOf(String url) {
        int question = url.indexOf('?');
        return question < 0 ? url : url.substring(0, question);
    }

    /**
     * 路由口径守卫（台账 #297）：golden 的每一个 {@code url} 都必须落到 SSE 映射上，
     * 而 GET、末尾斜杠、多一段、旧 {@code builder-agent} 前缀都<b>不得</b>命中。
     * 旧前缀的负例同时钉住「网关/前端若还有残留调用，会拿到 404 而不是悄悄生效」。
     */
    static void assertRouteGuards() {
        assertThat(loadGolden().path("streamPath").asText())
                .isEqualTo("/api/org-graph/audit-stream");
        for (String name : scenarioNames()) {
            JsonNode scenario = scenario(name);
            assertThat(streamPathMatches(scenario.get("method").asText(), scenario.get("url").asText()))
                    .as("streams.%s：%s %s 应落到 SSE 映射", name,
                            scenario.get("method").asText(), scenario.get("url").asText())
                    .isTrue();
        }
        assertThat(streamPathMatches("GET", "/api/org-graph/audit-stream")).isFalse();
        assertThat(streamPathMatches("POST", "/api/org-graph/audit-stream/")).isFalse();
        assertThat(streamPathMatches("POST", "/api/org-graph/audit-stream/x")).isFalse();
        assertThat(streamPathMatches("POST", "/api/org-graph/builder-agent/v1/sessions/s-1/audit-stream"))
                .isFalse();
    }

    // ── 装配 ──

    record Harness(AuditStreamController stream, StubLlm llm,
                   AuditStreamService auditStream, OrgGraphService orgGraph, AssetStore assetStore,
                   DataPaths paths) {
    }

    /**
     * 对拍用的 {@link AuditStreamService}：只把分治编排的执行器与退避换成可控实现，
     * 其余（事件次序、门禁、prompt 组装、llm 三态）全走生产代码。
     *
     * <p>Node 侧「模型不可用」那个用例真睡了 7.2 秒（3 次批次重试 + 3 次全局重试，
     * 退避 {@code 1200 * (attempt + 1)}），换成注入式之后是瞬时的，且退避<b>次数</b>不变。
     */
    static final class SyncAuditStreamService extends AuditStreamService {

        private static final PartitionedAudit.Options SYNC = PartitionedAudit.Options.builder()
                .sleeper(millis -> {
                })
                .executor(Runnable::run)
                .build();

        SyncAuditStreamService(OrgGraphService orgGraph, AssetStore assetStore, LlmClient llmClient) {
            super(orgGraph, assetStore, llmClient);
        }

        @Override
        public void stream(JsonNode body, EventSink sink) {
            stream(body, sink, SYNC);
        }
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
        AuditStreamService auditStream = new SyncAuditStreamService(orgGraph, assetStore, llm);
        buildFixtureTree(paths, registry);
        return new Harness(new AuditStreamController(auditStream), llm,
                auditStream, orgGraph, assetStore, paths);
    }

    /**
     * 与 {@code parity/dump-auditstream.js} 的 {@code buildFixtureTree} 逐资产对应：
     * asset-a 有模板、asset-b <b>没有</b>模板、asset-c 的模板是损坏的 {@code {oops}。
     *
     * <p>后两者钉的是「零帧断流」：{@code resolveAsset} 与 {@code loadTemplate} 都在
     * {@code handleAuditStream} 的 try <b>之外</b>，抛出后冒到 {@code :2436} 的外层 {@code .catch}
     * （只 {@code console.error} + {@code res.end()}）⇒ 客户端拿到 200 + SSE 头 + <b>空 body</b>。
     *
     * <p><b>多出一个 Node 夹具里没有的资产 {@code "12"}（带可用模板）</b>，专为
     * {@code assetNotStringZeroFrames} 那例服务：Node 的 {@code resolveAsset} 是
     * {@code r.assetId === assetId} 的<b>严格比较</b>，数字 {@code 12} 永不匹配 ⇒ 404 ⇒ 零帧。
     * 若 Java 夹具里没有 id 为 {@code "12"} 的资产，那么「把非字符串折成字符串再查」这个错误实现
     * 也会因为查不到而给出同样的零帧 —— 用例就成了空测。有了这个资产（且模板可用），
     * 折字符串的实现会给出 4 帧而红掉，严格比较才真的被钉住。
     * 它排在注册表<b>末尾</b>，不影响 {@code defaultAssetId()}（两侧都取第一条 = asset-a）。
     */
    private static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        String template = loadGolden().path("template").asText();
        Files.createDirectories(paths.assetStorageDir("asset-a"));
        Files.writeString(paths.assetTemplate("asset-a"), template, StandardCharsets.UTF_8);
        Files.createDirectories(paths.assetStorageDir("asset-b"));
        Files.createDirectories(paths.assetStorageDir("asset-c"));
        Files.writeString(paths.assetTemplate("asset-c"), "{oops", StandardCharsets.UTF_8);
        Files.createDirectories(paths.assetStorageDir("12"));
        Files.writeString(paths.assetTemplate("12"), template, StandardCharsets.UTF_8);

        ObjectNode store = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(EnhanceRoutes.record("asset-a", "甲资产", "3E-2 夹具", "2026-01-01T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-b", "乙资产", "无模板", "2026-01-02T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-c", "丙资产", "模板损坏", "2026-01-03T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("12", "数字资产", "严格比较专用", "2026-01-04T00:00:00.000Z"));
        store.set("assets", assets);
        store.set("builtinMeta", Json.obj());
        registry.saveRegistry(store);
    }

    // ── 请求体：原文 or recipe 重建 ──

    /**
     * 取得该用例实发的请求体字节。
     *
     * <p>小图用例的正文由 golden 原样带过来（{@code requestBody}），大图用例只带配方
     * （{@code recipe}），这里按 {@code dump-auditstream.js} 的同名函数重建 —— 键序、
     * {@code wide} 的边<b>不带</b> {@code properties}、{@code 0100000 + i} 的字符串拼接都逐字照抄，
     * 再用 golden 的 {@code requestBodyBytes} 钉住重建结果（字节数不对就说明配方实现漂了）。
     *
     * @return {@code null} 表示 Node 那边一个 {@code data} 事件都没发（GET 走代理那例）
     */
    static byte[] requestBody(JsonNode scenario) {
        JsonNode raw = scenario.get("requestBody");
        if (raw != null && !raw.isNull()) {
            byte[] bytes = raw.asText().getBytes(StandardCharsets.UTF_8);
            assertThat(bytes.length).as("golden 的 requestBody 与 requestBodyBytes 应自洽")
                    .isEqualTo(scenario.get("requestBodyBytes").asInt());
            return bytes;
        }
        JsonNode recipe = scenario.get("recipe");
        if (recipe == null || recipe.isNull()) {
            assertThat(scenario.get("requestBodyBytes").asInt()).isZero();
            return null;
        }
        ObjectNode body = Json.obj();
        body.put("asset", "asset-a");
        body.set("document", buildDocument(Json.readObject(recipe.asText())));
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        assertThat(bytes.length)
                .as("按 recipe %s 重建出的请求体字节数应与 Node 实发的一致", recipe.asText())
                .isEqualTo(scenario.get("requestBodyBytes").asInt());
        return bytes;
    }

    static ObjectNode buildDocument(ObjectNode recipe) {
        String kind = recipe.get("kind").asText();
        return switch (kind) {
            case "wide" -> wideDoc(recipe.get("edgeCount").asInt(), orDefault(recipe.get("nodeCount"), 2),
                    recipe.path("danglingEdge").asBoolean(false));
            case "tree" -> treeDoc(recipe.get("domains").asInt(), recipe.get("leavesPer").asInt());
            case "chain" -> chainDoc(recipe.get("count").asInt());
            case "pad" -> padDoc(recipe.get("chars").asInt());
            default -> throw new AssertionError("未知 recipe：" + kind);
        };
    }

    /** Node 的 {@code nodeCount || 2}：缺省与 0 都回落到 2。 */
    private static int orDefault(JsonNode value, int fallback) {
        int parsed = value == null ? 0 : value.asInt(0);
        return parsed == 0 ? fallback : parsed;
    }

    /** 两节点间 N 条平行边：越过 {@code edgeCap} 触发分治，prompt 与 golden 都小一个量级。 */
    static ObjectNode wideDoc(int edgeCount, int nodeCount, boolean danglingEdge) {
        ArrayNode nodes = Json.arr();
        nodes.add(node("a", "ROOT", props("title", "甲", "func_id", "00000000")));
        for (int index = 1; index < nodeCount; index += 1) {
            nodes.add(node("b" + index, "DOMAIN", props("title", "乙" + index, "func_id", "0100000" + index)));
        }
        ArrayNode edges = Json.arr();
        for (int index = 0; index < edgeCount; index += 1) {
            // ⚠ 这里的边**没有** properties 键（Node 原文是对象字面量，不走 edge() 助手）
            ObjectNode parallel = Json.obj();
            parallel.put("id", "e" + index);
            parallel.put("type", "has_child");
            parallel.put("source", "a");
            parallel.put("target", "b" + (1 + (index % (nodeCount - 1))));
            edges.add(parallel);
        }
        if (danglingEdge) {
            edges.add(edge("dangling", "a", "ghost"));
        }
        return document(nodes, edges);
    }

    /** 三层树：扇出 26 &lt; hub 阈值 45、叶子只有 title ⇒ 确定性发现为空（于是没有 batch 0 那一帧）。 */
    static ObjectNode treeDoc(int domains, int leavesPer) {
        ArrayNode nodes = Json.arr();
        ArrayNode edges = Json.arr();
        nodes.add(node("ROOT:r", "ROOT", props("title", "根")));
        for (int domain = 0; domain < domains; domain += 1) {
            String domainId = "DOMAIN:d" + domain;
            nodes.add(node(domainId, "DOMAIN", props("title", "业务域" + domain)));
            edges.add(edge("er" + domain, "ROOT:r", domainId));
            for (int leaf = 0; leaf < leavesPer; leaf += 1) {
                String leafId = "LEAF:d" + domain + "i" + leaf;
                nodes.add(node(leafId, "LEAF", props("title", "意图" + domain + "_" + leaf)));
                edges.add(edge("e" + domain + "_" + leaf, domainId, leafId));
            }
        }
        return document(nodes, edges);
    }

    /** 单连通长链：LEAF→LEAF 违反 source_types/target_types，另带 unused_type（DOMAIN 无实例）。 */
    static ObjectNode chainDoc(int count) {
        ArrayNode nodes = Json.arr();
        ArrayNode edges = Json.arr();
        for (int index = 0; index < count; index += 1) {
            nodes.add(node("n" + index, "LEAF", props("title", "节点" + index)));
        }
        for (int index = 0; index < count - 1; index += 1) {
            edges.add(edge("en" + index, "n" + index, "n" + (index + 1)));
        }
        return document(nodes, edges);
    }

    /** 单节点塞一条超长描述：请求体越过 1MB 默认上限，钉 {@code handleAuditStream} 自己传的 64MB。 */
    static ObjectNode padDoc(int chars) {
        ArrayNode nodes = Json.arr();
        nodes.add(node("ROOT:r", "ROOT", props("title", "根")));
        nodes.add(node("LEAF:pad", "LEAF",
                props("title", "填充", "description", "x".repeat(chars))));
        ArrayNode edges = Json.arr();
        edges.add(edge("e-pad", "ROOT:r", "LEAF:pad"));
        return document(nodes, edges);
    }

    private static ObjectNode document(ArrayNode nodes, ArrayNode edges) {
        ObjectNode document = Json.obj();
        document.set("nodes", nodes);
        document.set("edges", edges);
        return document;
    }

    private static ObjectNode node(String id, String type, ObjectNode properties) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        node.set("properties", properties);
        return node;
    }

    private static ObjectNode edge(String id, String source, String target) {
        ObjectNode edge = Json.obj();
        edge.put("id", id);
        edge.put("type", "has_child");
        edge.put("source", source);
        edge.put("target", target);
        edge.set("properties", Json.obj());
        return edge;
    }

    private static ObjectNode props(String... keysAndValues) {
        ObjectNode properties = Json.obj();
        for (int index = 0; index < keysAndValues.length; index += 2) {
            properties.put(keysAndValues[index], keysAndValues[index + 1]);
        }
        return properties;
    }

    // ── 路径擦除 ──

    /** 把 Java 的一次性数据目录擦成生成器用的同一个哨兵，好与 golden 逐字比对。 */
    static String scrub(String text) {
        if (text == null || dataDir == null) {
            return text;
        }
        return text.replace(dataDir.toString(), WORK_SENTINEL);
    }

    // ── 调用与比对 ──

    /**
     * 一次调用的可观测面。
     *
     * @param status  响应状态码（这个端点恒 200）
     * @param headers 三个 SSE 响应头按 golden 的键序拼出的 JSON 文本
     * @param frames  响应体按 {@code \n\n} 切回的帧（含分隔符）
     */
    record Outcome(int status, String headers, List<String> frames) {
    }

    /** 按 golden 记录的 method / url / 请求体原样打一遍控制器。 */
    static Outcome call(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        String method = scenario.get("method").asText();
        String url = scenario.get("url").asText();
        harness.llm().script(scenario);

        assertThat(streamPathMatches(method, url))
                .as("streams.%s：%s %s 应落到 SSE 映射", name, method, url)
                .isTrue();

        byte[] bytes = requestBody(scenario);
        MockHttpServletRequest request = new MockHttpServletRequest(method, pathOf(url));
        request.setRequestURI(pathOf(url));
        request.setContentType("application/json");
        request.setContent(bytes == null ? new byte[0] : bytes);
        MockHttpServletResponse response = new MockHttpServletResponse();
        try {
            harness.stream().auditStream(request, response);
        } catch (IOException | RuntimeException error) {
            throw new AssertionError("streams." + name + "：异常不该逃逸出控制器——Node 侧 :2436 的"
                    + "外层 .catch 会把它吞掉再 end()，一旦逃逸到 GlobalExceptionHandler 就变成 500 标准壳了", error);
        }
        ObjectNode headers = Json.obj();
        headers.put("Content-Type", response.getHeader("Content-Type"));
        headers.put("Cache-Control", response.getHeader("Cache-Control"));
        headers.put("Connection", response.getHeader("Connection"));
        return new Outcome(response.getStatus(), Json.stringify(headers), bodyFrames(response));
    }

    /**
     * 用<b>指定的</b>请求体打一遍 SSE 控制器（模型回放脚本取自 {@code scriptFrom} 那个用例）。
     * 只为 golden 表达不出来的 Java 侧特征测试服务（台账 #213）。
     */
    static Outcome callWithBody(Harness harness, String body, String scriptFrom) {
        harness.llm().script(scenario(scriptFrom));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH_SAMPLE);
        request.setRequestURI(PATH_SAMPLE);
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        try {
            harness.stream().auditStream(request, response);
        } catch (IOException | RuntimeException error) {
            throw new AssertionError("请求体 " + body + " 不该让异常逃逸出控制器", error);
        }
        ObjectNode headers = Json.obj();
        headers.put("Content-Type", response.getHeader("Content-Type"));
        headers.put("Cache-Control", response.getHeader("Cache-Control"));
        headers.put("Connection", response.getHeader("Connection"));
        return new Outcome(response.getStatus(), Json.stringify(headers), bodyFrames(response));
    }

    private static List<String> bodyFrames(MockHttpServletResponse response) {
        String body;
        try {
            body = response.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return splitFrames(body);
    }

    /**
     * 按 {@code \n\n} 切回帧，<b>并把分隔符留在每帧末尾</b>（golden 记的就是
     * {@code 'data: {...}\n\n'} 这个原文）。切完若还有残余，说明有一帧没收尾——
     * 那正是「多写了半个帧」或「帧尾少一个换行」的形状，直接红。
     */
    static List<String> splitFrames(String body) {
        List<String> frames = new ArrayList<>();
        int start = 0;
        while (true) {
            int hit = body.indexOf("\n\n", start);
            if (hit < 0) {
                break;
            }
            frames.add(body.substring(start, hit + 2));
            start = hit + 2;
        }
        assertThat(body.substring(start))
                .as("SSE 响应体应由完整的帧拼成，末尾不该有残余")
                .isEmpty();
        return frames;
    }

    /** 一个用例的完整对拍：分发归属、状态码、响应头、帧逐字、事件类型序、end 载荷、模型调用记录。 */
    static void assertScenario(Harness harness, String name) {
        JsonNode scenario = scenario(name);
        Outcome outcome = call(harness, name);

        assertThat(scenario.get("handled").asBoolean())
                .as("streams.%s：Node 侧应被 org-graph 路由家族接住", name).isTrue();
        assertThat(scenario.get("timeout").asBoolean())
                .as("streams.%s：Node 侧应正常 end()", name).isFalse();
        assertThat(scenario.get("ended").asBoolean())
                .as("streams.%s：Node 侧应 end()", name).isTrue();

        assertStreamed(name, scenario, outcome);
        assertLlmCalls(name, harness.llm(), Json.read(scenario.get("llmCalls").asText()));
        COVERED.add(name);
    }

    private static void assertStreamed(String name, JsonNode scenario, Outcome outcome) {
        assertThat(outcome.status()).as("streams.%s 的状态码", name)
                .isEqualTo(scenario.get("status").asInt());
        assertThat(outcome.headers()).as("streams.%s 的响应头", name)
                .isEqualTo(scenario.get("headers").asText());
        assertFrames(name, scenario, outcome.frames());
        JsonNode payload = scenario.get("payload");
        assertThat(payload == null || payload.isNull())
                .as("streams.%s：Node 的 res.end() 不带载荷", name).isTrue();
    }

    /**
     * 帧序比对，<b>两级</b>：
     *
     * <ol>
     *   <li>先按原序逐字比。绝大多数用例在这一级就过——所有批次一次成功时，Node 的 4 个 worker
     *       等深推进，完成序即提交序，与 Java 的同步执行器一致；</li>
     *   <li>不过则要求 golden 的这一例<b>确有批次重试</b>（同一个 promptSha1 出现两次以上），
     *       并把「已完成 N/M 批」这类<b>完成计数帧</b>从两侧同时摘出来，分别按原序比。
     *       摘完之后剩下的帧（起手 progress、findings、汇总 progress、merged、warning、done）
     *       仍须<b>逐字逐序</b>相同。</li>
     * </ol>
     *
     * <p>为什么要第二级：Node 的重试退避是 {@code setTimeout(1200 * (attempt + 1))}，
     * 于是「有一批失败」时其余批次会先跑完 —— golden 里 {@code partitionedBatchTwoFails} 的完成序是
     * 1、3、4、2，而 Java 的对拍用同步执行器是 1、2、3、4，{@code 已完成 2/4 批} 那一帧因此
     * 落在不同位置。<b>这个次序在生产里本来就不确定</b>（取决于各批模型的真实时延），
     * 把它钉死等于钉一个计时假象；而计数帧自身的字节（{@code current} 递增到 {@code total}）
     * 与其余帧的相对次序仍然全部钉住。
     */
    private static void assertFrames(String name, JsonNode scenario, List<String> actualFrames) {
        List<String> actual = new ArrayList<>();
        actualFrames.forEach(frame -> actual.add(scrub(frame)));
        List<String> expected = new ArrayList<>();
        scenario.get("frames").forEach(frame -> expected.add(scrub(frame.asText())));

        if (actual.equals(expected)) {
            assertThat(Json.stringify(textArray(eventTypesOf(actual))))
                    .as("streams.%s 的事件类型序", name)
                    .isEqualTo(scenario.get("eventTypes").asText());
            return;
        }

        assertThat(hasRetriedBatch(scenario))
                .as("streams.%s 的帧序与 golden 不同，而 golden 的这一例并没有批次重试"
                        + "（只有重试才会让完成序依赖时钟）⇒ 这是真的帧序漂移。%n期望 %s%n实际 %s",
                        name, expected, actual)
                .isTrue();
        assertThat(withoutCompletionFrames(actual))
                .as("streams.%s 摘掉完成计数帧后的帧序（逐字）", name)
                .isEqualTo(withoutCompletionFrames(expected));
        assertThat(completionFrames(actual))
                .as("streams.%s 的完成计数帧（逐字，按原序）", name)
                .isEqualTo(completionFrames(expected));
        assertThat(Json.stringify(textArray(eventTypesOf(withoutCompletionFrames(actual)))))
                .as("streams.%s 摘掉完成计数帧后的事件类型序", name)
                .isEqualTo(Json.stringify(textArray(eventTypesOf(withoutCompletionFrames(expected)))));
    }

    /** golden 的这一例里有没有「同一个 prompt 被调用多次」——也就是分治路径真的重试过。 */
    private static boolean hasRetriedBatch(JsonNode scenario) {
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode call : Json.read(scenario.get("llmCalls").asText())) {
            if (!seen.add(call.get("promptSha1").asText())) {
                return true;
            }
        }
        return false;
    }

    /** Node 的 {@code reportProgress} 第二态：{@code '已完成 ' + done + '/' + total + ' 批'}。 */
    private static final Pattern COMPLETION_STEP = Pattern.compile("^已完成 \\d+/\\d+ 批$");

    private static boolean isCompletionFrame(String frame) {
        if (!frame.startsWith("data: {\"type\":\"progress\"")) {
            return false;
        }
        JsonNode event = Json.parseStrict(frame.substring("data: ".length(), frame.length() - 2));
        return COMPLETION_STEP.matcher(event.path("step").asText("")).matches();
    }

    private static List<String> completionFrames(List<String> frames) {
        List<String> picked = new ArrayList<>();
        for (String frame : frames) {
            if (isCompletionFrame(frame)) {
                picked.add(frame);
            }
        }
        return picked;
    }

    private static List<String> withoutCompletionFrames(List<String> frames) {
        List<String> picked = new ArrayList<>();
        for (String frame : frames) {
            if (!isCompletionFrame(frame)) {
                picked.add(frame);
            }
        }
        return picked;
    }

    /** 复算 golden 的 {@code eventTypes}：每帧剥掉 {@code data: } 与帧尾后取 {@code type}。 */
    static List<String> eventTypesOf(List<String> frames) {
        List<String> types = new ArrayList<>();
        for (String frame : frames) {
            String json = frame.startsWith("data: ") ? frame.substring("data: ".length()) : frame;
            if (json.endsWith("\n\n")) {
                json = json.substring(0, json.length() - 2);
            }
            try {
                JsonNode parsed = Json.parseStrict(json);
                types.add(parsed.has("type") ? parsed.get("type").asText() : null);
            } catch (RuntimeException error) {
                types.add("<unparsable>");
            }
        }
        return types;
    }

    /**
     * 模型调用记录比对。
     *
     * <p><b>排序后比集合，不比原始次序</b>：Node 的重试退避走宏任务、worker 轮转，Java 的对拍用
     * 同步执行器逐批跑完，两侧次序必然不同（详见类注释）；但每批的 prompt 是确定的，
     * 于是「哪些 prompt 被调用了几次」两侧一致。帧序另行逐字比，那才是 SSE 契约。
     *
     * <p>{@code opts} 两侧表达方式不同，按<b>双向登记</b>处理：golden 记 Node 的 {@code undefined}
     * （折成 {@code null}），Java 记 {@link LlmClient.Options#defaults()}——同一件事。
     */
    private static void assertLlmCalls(String name, StubLlm llm, JsonNode expected) {
        assertThat(llm.calls).as("streams.%s 的模型调用次数", name).hasSize(expected.size());
        List<String> actual = new ArrayList<>();
        for (StubLlm.Call call : llm.calls) {
            SYSTEMS.add(call.system());
            actual.add(call.sha1() + "\u0000" + call.system() + "\u0000" + promptRecord(scrub(call.prompt())));
        }
        List<String> wanted = new ArrayList<>();
        for (JsonNode call : expected) {
            wanted.add(call.get("promptSha1").asText() + "\u0000" + call.get("system").asText()
                    + "\u0000" + Json.stringify(call.get("prompt")));
            assertThat(call.get("opts").isNull())
                    .as("streams.%s：Node 未传 opts（sha1=%s）", name, call.get("promptSha1").asText())
                    .isTrue();
        }
        List<String> sortedActual = new ArrayList<>(actual);
        List<String> sortedWanted = new ArrayList<>(wanted);
        sortedActual.sort(String::compareTo);
        sortedWanted.sort(String::compareTo);
        assertThat(sortedActual).as("streams.%s 的模型调用集合（sha1 + system + prompt 记录）", name)
                .isEqualTo(sortedWanted);
        for (StubLlm.Call call : llm.calls) {
            assertThat(call.options()).as("streams.%s：Java 用全默认值", name)
                    .isEqualTo(LlmClient.Options.defaults());
            assertThat(String.valueOf(splitLines(call.prompt()).size()))
                    .as("streams.%s：prompt 行数（sha1=%s）", name, call.sha1())
                    .isEqualTo(promptLinesOf(expected, call.sha1()));
        }
    }

    private static String promptLinesOf(JsonNode expected, String sha1) {
        for (JsonNode call : expected) {
            if (sha1.equals(call.get("promptSha1").asText())) {
                return call.get("promptLines").asText();
            }
        }
        throw new AssertionError("golden 里没有 sha1=" + sha1 + " 的调用记录");
    }

    /** 与生成器同规则：小 prompt 存全文，超 150 行的只存行数 + 头 20 行 + 尾 5 行。 */
    static String promptRecord(String text) {
        List<String> lines = splitLines(text == null ? "" : text);
        ObjectNode record = Json.obj();
        record.put("lines", lines.size());
        if (lines.size() <= PROMPT_FULL_LIMIT) {
            record.put("full", text);
        } else {
            record.put("head", String.join("\n", lines.subList(0, 20)));
            record.put("tail", String.join("\n", lines.subList(lines.size() - 5, lines.size())));
        }
        return Json.stringify(record);
    }

    /** JS 的 {@code text.split('\n')}：保留末尾空串。 */
    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (true) {
            int hit = text.indexOf('\n', start);
            if (hit < 0) {
                lines.add(text.substring(start));
                return lines;
            }
            lines.add(text.substring(start, hit));
            start = hit + 1;
        }
    }

    private static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            if (value == null) {
                array.addNull();
            } else {
                array.add(value);
            }
        }
        return array;
    }

    /**
     * 模型桩：<b>纯数据驱动的回放</b>，回复取自 golden 的 {@code llmCalls[]}，按 prompt 全文的
     * sha1 查表（理由见类注释）。
     *
     * <p><b>先记录再判定</b>：Node 的假实现是「push 进 llmCalls，然后才发现 route 为 null 并抛」，
     * 于是「模型不可用」的用例在 golden 里也有调用记录（分治那条是 15 次 = 4 批 × 3 + 全局 × 3）。
     * Java 侧同样先记录、再按 golden 的 {@code throws} 抛——与 {@code RoutedLlmClient} /
     * {@code OpenAiCompatibleLlmClient} 的行为一致（两者都在 {@code chat} 内部判定路由后抛）。
     *
     * <p><b>一条回放约定</b>：golden 的 {@code throws} 是 {@code String((e && e.message) || e)}，
     * 于是「message 是空串」与「message 恰好是 {@code Error}」在 golden 里都是 {@code "Error"}
     * （{@code String(new Error(''))} 就是 {@code 'Error'}）。这里一律按<b>前者</b>回放
     * （抛出空 message 的异常），这样 {@code smallLlmThrowsEmptyMessage} 才真的走一遍
     * {@code AuditStreamService.jsErrorText} 的空串回落支；本夹具里没有哪个用例的 message 真是
     * {@code "Error"}，两种读法在帧上不可区分。
     */
    static final class StubLlm implements LlmClient {

        private static final LlmRoute ROUTE =
                new LlmRoute("fake.local", "/chat/completions", "sk-fake", "fake-model", "fake");
        private static final String EMPTY_MESSAGE_MARK = "Error";

        final List<Call> calls = new ArrayList<>();
        private final Map<String, JsonNode> script = new LinkedHashMap<>();

        record Call(String sha1, String prompt, String system, Options options) {
        }

        void script(JsonNode scenario) {
            calls.clear();
            script.clear();
            for (JsonNode step : Json.read(scenario.get("llmCalls").asText())) {
                String sha1 = step.get("promptSha1").asText();
                JsonNode previous = script.put(sha1, step);
                if (previous != null) {
                    // 回复是 prompt 的纯函数（生成器按 isGlobalPrompt / batchNoOf 派发）⇒ 同一 sha1 只能有一种结果
                    assertThat(Json.stringify(previous))
                            .as("同一 prompt 不该有两种回放结果 sha1=%s", sha1)
                            .isEqualTo(Json.stringify(step));
                }
            }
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
            String sha1 = Json.sha1Hex(prompt);
            calls.add(new Call(sha1, prompt, system, options));
            JsonNode step = script.get(sha1);
            assertThat(step)
                    .as("prompt 在 golden 里没有回放记录 sha1=%s lines=%d head=%s", sha1,
                            splitLines(prompt).size(), promptRecord(prompt))
                    .isNotNull();
            JsonNode failure = step.get("throws");
            if (failure != null && !failure.isNull()) {
                String text = failure.asText();
                throw new GraphBuilderException(ErrorCodes.LLM_UNAVAILABLE,
                        EMPTY_MESSAGE_MARK.equals(text) ? "" : text, 503);
            }
            JsonNode reply = step.get("reply");
            if (reply == null || reply.isNull()) {
                return null;
            }
            if (reply.isObject() && reply.path("undefined").asBoolean(false)) {
                return null;
            }
            return reply.asText();
        }
    }
}
