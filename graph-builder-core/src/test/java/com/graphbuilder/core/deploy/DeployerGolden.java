package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployProgress;
import com.graphbuilder.core.backend.DeployRequest;
import com.graphbuilder.core.backend.GraphBackend;
import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.embedding.EmbeddingProgress;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.VectorStores;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-2c 的对拍夹具：装载 {@code parity/dump-deployer.js} 在 Node 版
 * {@code tools/graph-deployer.js} 上实跑产出的 golden（B 段 {@code resolve} + C 段
 * {@code orchestrate}），并提供与之<b>逐一对应</b>的输入夹具与假实现。
 *
 * <p>做法上有两处与 {@code DeployGolden} / {@code GraphBackendGolden} 不同的取舍：
 * <ol>
 *   <li><b>输入直接从 golden 里取</b>：dump 脚本把每个用例的 {@code opts} 原样
 *       {@code JSON.stringify} 进了 golden，因此 Java 侧不必再手写一遍文档/目标/基线，
 *       只需 {@link Json#read} 回来喂给 {@link GraphDeployer}。少一份手抄就少一处抄错的机会，
 *       而「输入是否忠实」由 golden 自身保证。</li>
 *   <li><b>假后端 / 假向量库 / 假 embedder 只记录，不实现协议</b>：Node 侧的
 *       {@code makeFakeBackend} 也是这样——它把 {@code deployDocument} 收到的入参投影成
 *       一个扁平对象，真正的写库行为由 {@code backendScript} 决定（返回 summary 或抛错）。</li>
 * </ol>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.11。
 */
public final class DeployerGolden {

    /** dump 脚本的 {@code FixedDate} 起点；本段 golden 不含时间字段，留着是为了与 server 侧对齐。 */
    public static final String FIXED_NOW = "2026-11-08T09:10:11.123Z";

    /** 所有 id 断言共用的 graphId（带斜杠，顺带钉住「id 不做转义」这一点）。 */
    public static final String GRAPH_ID = "org/custom/asset-a/org-graph-v3";

    public static final String ASSET_ID = "asset-a";

    /** B 段用例数（golden 里没有 {@code caseCounts}，守卫值写死在夹具上）。 */
    public static final int RESOLVE_CASES = 15;

    /** C 段用例数。 */
    public static final int ORCHESTRATE_CASES = 44;

    private static final String RESOURCE = "/parity/deployer-golden.json";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();
    private static final Map<String, Set<String>> DEFERRED = new LinkedHashMap<>();

    private static JsonNode golden;

    private DeployerGolden() {
    }

    // ── golden 装载与守卫 ──

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = DeployerGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-deployer.js 生成并提交到 test resources", RESOURCE)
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

    /** 段守卫：用例数必须与夹具里写死的期望一致。 */
    public static void assertSectionSize(String section, int expected) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数", section)
                .isEqualTo(expected);
    }

    /**
     * B 段的用例记录：{@code {opts, ok, value?}} 或 {@code {opts, ok:false, error}}。
     * 这一段 golden 存的是<b>对象</b>（不是紧凑串），因为 dump 脚本对 resolve 没做二次 stringify。
     */
    public static ObjectNode resolveCase(String name) {
        JsonNode node = section("resolve").path(name);
        assertThat(node.isObject()).as("golden.resolve.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    /** C 段的用例记录：{@code {opts, ok, result?|error+code, events, backendCalls, vectorCalls, embedCalls}}。 */
    public static ObjectNode orchestrateCase(String name) {
        JsonNode node = section("orchestrate").path(name);
        assertThat(node.isTextual()).as("golden.orchestrate.%s 应是紧凑串", name).isTrue();
        return (ObjectNode) Json.read(node.asText());
    }

    public static void markCovered(String section, String name) {
        covered(section).add(name);
    }

    /**
     * 显式登记「本轮不移植、留待后续子批次」的用例。
     *
     * <p>登记后 {@link #assertSectionCovered} 不再报它缺失，但清单与理由钉在测试里——
     * 比「悄悄少写一个断言」强，因为漏项是可见的、有归期的。
     */
    public static void defer(String section, String reason, String... names) {
        Set<String> deferred = DEFERRED.computeIfAbsent(section, key -> new LinkedHashSet<>());
        for (String name : names) {
            assertThat(section(section).has(name))
                    .as("golden.%s.%s 应存在（延期理由：%s）", section, name, reason)
                    .isTrue();
            deferred.add(name);
        }
    }

    private static Set<String> covered(String section) {
        return COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>());
    }

    /** 覆盖守卫：这一段 golden 的每个用例都必须被断言过，或已被 {@link #defer} 显式登记。 */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = covered(section);
            Set<String> deferred = DEFERRED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name) && !deferred.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
        }
    }

    /** golden 里的路径一律是 {@code <work>} 占位；比对前把 Java 侧的一次性目录换成同一占位。 */
    public static String scrub(String text, Path workDir) {
        return text == null ? null : text.replace(workDir.toString(), "<work>");
    }

    // ── 输入夹具（与 dump 脚本的 seedData / seedExtraData 逐字对应）──

    public static ObjectNode template() {
        try (InputStream stream = DeployerGolden.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static ObjectNode sceneFixture(int index) {
        return (ObjectNode) Json.read("""
                {
                  "scene_id": "S%d",
                  "scene_type": "LEAF",
                  "semantic_definition": { "userGoal": "目标%d", "description": "描述%d" },
                  "retrieval_profile": { "aliases": ["别名%d"], "recallTermSets": ["召回%d", "召回%db"] }
                }
                """.formatted(index, index, index, index, index, index));
    }

    /** 带场景的图文档（{@code LEAF.scenes} 驱动素材收集与向量行）。{@code scenes} 是<b>字符串</b>。 */
    public static ObjectNode treeDoc(String tag) {
        ArrayNode leaf1Scenes = Json.arr();
        leaf1Scenes.add(sceneFixture(0));
        ArrayNode leaf2Scenes = Json.arr();
        leaf2Scenes.add(sceneFixture(1));
        return (ObjectNode) Json.read("""
                {
                  "graphId": "%s",
                  "tag": "%s",
                  "nodes": [
                    { "id": "root", "type": "DOMAIN", "properties": { "func_id": "1", "title": "域" } },
                    { "id": "cat", "type": "CATEGORY", "properties": { "func_id": "1.1", "title": "类" } },
                    { "id": "leaf1", "type": "LEAF", "properties": { "func_id": "1.1.1", "title": "叶子一", "menu": "菜单A", "scenes": %s } },
                    { "id": "leaf2", "type": "LEAF", "properties": { "func_id": "1.1.2", "title": "叶子二", "menu": "菜单A", "scenes": %s } }
                  ],
                  "edges": [
                    { "source": "root", "target": "cat", "type": "has_child" },
                    { "source": "cat", "target": "leaf1", "type": "has_child" },
                    { "source": "cat", "target": "leaf2", "type": "has_child" },
                    { "source": "leaf1", "target": "leaf2", "type": "confusable_with", "properties": { "confusable_note": "口径不同" } }
                  ]
                }
                """.formatted(GRAPH_ID, tag, Json.quote(Json.write(leaf1Scenes)),
                        Json.quote(Json.write(leaf2Scenes))));
    }

    /** 场景全空的文档：{@code collectSceneMaterials} 返回 0 条素材 → deployGraph 抛「无可向量化素材」。 */
    public static ObjectNode bareDoc() {
        return (ObjectNode) Json.read("""
                {
                  "nodes": [{ "id": "root", "type": "DOMAIN", "properties": { "func_id": "1", "title": "域" } }],
                  "edges": []
                }
                """);
    }

    /**
     * 一次性资产夹具：注册表 + manifest + 版本文件 + 草稿 + 模板，外加 dump 脚本
     * {@code seedExtraData()} 追加的三种畸形形态（包裹式 payload / active 悬空 / manifest 损坏）。
     */
    public static void seed(Path workDir) {
        Path dataDir = workDir.resolve("data");
        write(dataDir.resolve("graph-assets-registry.json"), """
                {"assets":[
                  {"assetId":"asset-a","name":"黄金资产","description":"golden fixture","createdAt":"2026-01-02T03:04:05.000Z"},
                  {"assetId":"asset-empty","name":"空资产","description":"no published version","createdAt":"2026-01-02T03:04:06.000Z"},
                  {"assetId":"asset-wrapped","name":"包裹式资产","description":"payload.document","createdAt":"2026-01-02T03:04:07.000Z"},
                  {"assetId":"asset-dangling","name":"悬空资产","description":"no template","createdAt":"2026-01-02T03:04:08.000Z"},
                  {"assetId":"asset-broken","name":"损坏资产","description":"corrupt manifest","createdAt":"2026-01-02T03:04:09.000Z"}
                ],"builtinMeta":{}}""");

        Path base = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve(ASSET_ID);
        write(base.resolve("template.json"), Json.write(template()));
        write(base.resolve("org-graph-v1.json"), Json.write(treeDoc("v1")));
        write(base.resolve("org-graph-v2.json"), Json.write(treeDoc("v2")));
        write(base.resolve("org-graph-manifest.json"), """
                {"asset_id":"asset-a","active_version":"org-graph-v2","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json","published_at":"2026-02-01T00:00:00.000Z"},
                  {"version":"org-graph-v2","file":"org-graph-v2.json","published_at":"2026-02-02T00:00:00.000Z"},
                  {"version":"org-graph-v9","file":"org-graph-v9.json","published_at":"2026-02-09T00:00:00.000Z"}
                ],"deployedVersions":{"hg-remote":{"version":"org-graph-v1","deployId":"deploy-prev-1",
                  "graphId":"%s","mode":"full","at":"2026-03-01T00:00:00.000Z"}},"auditLog":[]}"""
                .formatted(GRAPH_ID));
        write(base.resolve("drafts").resolve("org-graph-draft.json"), Json.write(treeDoc("draft")));

        Path empty = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-empty");
        write(empty.resolve("template.json"), Json.write(template()));
        write(empty.resolve("org-graph-manifest.json"),
                "{\"asset_id\":\"asset-empty\",\"active_version\":null,\"versions\":[]}");

        Path wrapped = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-wrapped");
        write(wrapped.resolve("template.json"), Json.write(template()));
        ObjectNode wrappedPayload = Json.obj();
        ObjectNode meta = Json.obj();
        meta.put("note", "包裹式：document 在外层");
        wrappedPayload.set("meta", meta);
        wrappedPayload.set("document", treeDoc("wrapped"));
        write(wrapped.resolve("org-graph-v1.json"), Json.write(wrappedPayload));
        write(wrapped.resolve("org-graph-manifest.json"), """
                {"asset_id":"asset-wrapped","active_version":"org-graph-v1","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json"}]}""");

        Path dangling = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-dangling");
        write(dangling.resolve("org-graph-manifest.json"), """
                {"asset_id":"asset-dangling","active_version":"org-graph-v77","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json"}]}""");
        write(dangling.resolve("org-graph-v1.json"), Json.write(treeDoc("dangling")));
        write(dangling.resolve("drafts").resolve("org-graph-draft.json"), Json.write(treeDoc("dangling-draft")));

        Path broken = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-broken");
        write(broken.resolve("org-graph-manifest.json"), "{ 这不是 JSON");
    }

    private static void write(Path file, String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── 假实现 ──

    /** {@code backendScript} 的返回值：{@code summary} 为 null 时用默认 summary，{@code failure} 非 null 时抛。 */
    public record ScriptOutcome(ObjectNode summary, RuntimeException failure) {

        public static ScriptOutcome ofSummary(ObjectNode summary) {
            return new ScriptOutcome(summary, null);
        }

        public static ScriptOutcome ofFailure(RuntimeException failure) {
            return new ScriptOutcome(null, failure);
        }
    }

    /** dump 脚本的 {@code backendScript(opts, index, call)}。 */
    public interface BackendScript {

        ScriptOutcome apply(DeployRequest request, int index);
    }

    /** dump 脚本的 {@code embedScript(texts)}。 */
    public interface EmbedScript {

        JsonNode vectors(List<String> texts);
    }

    /**
     * 一次编排跑批的全部记录面 + 可替换的脚本钩子。
     *
     * <p>四份记录（events / backendCalls / vectorCalls / embedCalls）与 golden 的四个字段一一对应，
     * 存的都是<b>紧凑串</b>——dump 脚本对每个元素单独 {@code JSON.stringify}，
     * 这样「元素内部的数字写法」也被钉住（例如 {@code batch:300} 而不是 {@code 300.0}）。
     */
    public static final class Harness {

        private final Path workDir;
        private final List<String> events = new ArrayList<>();
        private final List<String> backendCalls = new ArrayList<>();
        private final List<String> vectorCalls = new ArrayList<>();
        private final List<String> embedCalls = new ArrayList<>();
        private final GraphBackends backends;
        private final VectorStores vectorStores;
        private final GraphDeployer deployer;
        private int backendSeen;
        private BackendScript backendScript;
        private EmbedScript embedScript;

        Harness(Path workDir) {
            this.workDir = workDir;
            Map<String, String> env = Map.of();
            this.backends = new GraphBackends(throwingTransport(), env);
            this.vectorStores = new VectorStores(throwingTransport(), env);
            this.backends.registerBackend("hugegraph", new FakeBackend("hugegraph"));
            this.backends.registerBackend("neo4j", new FakeBackend("neo4j"));
            this.vectorStores.registerVectorStore("milvus", new FakeVectorStore("milvus"));
            this.vectorStores.registerVectorStore("neo4j-native", new FakeVectorStore("neo4j-native"));
            this.deployer = new GraphDeployer(workDir.resolve("data"), backends, vectorStores,
                    this::embed, () -> embedCalls.add("{\"flushed\":true}"));
        }

        /** 任何真实的出站 HTTP 都是夹具错误：假后端/假向量库不该发请求。 */
        private static HttpTransport throwingTransport() {
            return request -> {
                throw new AssertionError("对拍夹具不应发起真实 HTTP 请求: " + request.url());
            };
        }

        public Harness backendScript(BackendScript script) {
            this.backendScript = script;
            return this;
        }

        public Harness embedScript(EmbedScript script) {
            this.embedScript = script;
            return this;
        }

        public GraphDeployer deployer() {
            return deployer;
        }

        /**
         * 跑一个 C 段用例：入参直接取 golden 里存的 {@code opts} 原文。
         *
         * <p>「输入也从 golden 取」是刻意选择——dump 脚本已经把每个用例的 {@code opts}
         * {@code JSON.stringify} 进去了，Java 侧再手抄一遍文档/目标/基线只会引入抄错的机会。
         * {@code opts} 字段原样回填（它是输入不是输出），其余字段才是被对拍的产物。
         */
        public ObjectNode run(String caseName) {
            String optsText = DeployerGolden.orchestrateCase(caseName).get("opts").asText();
            JsonNode opts = Json.read(optsText);
            ObjectNode record = Json.obj();
            record.put("opts", optsText);
            try {
                ObjectNode result = deployer.deployGraph(opts, event -> events.add(Json.stringify(event)));
                record.put("ok", true);
                record.put("result", scrub(Json.stringify(result)));
            } catch (RuntimeException failure) {
                record.put("ok", false);
                record.put("error", scrub(messageOf(failure)));
                String code = failure instanceof RemoteServiceException remote ? remote.code() : null;
                if (code == null) {
                    record.putNull("code");
                } else {
                    record.put("code", code);
                }
            }
            record.set("events", stringArray(events));
            record.set("backendCalls", stringArray(backendCalls));
            record.set("vectorCalls", stringArray(vectorCalls));
            record.set("embedCalls", stringArray(embedCalls));
            return record;
        }

        private JsonNode embed(List<String> texts, EmbeddingProgress progress) {
            ObjectNode call = Json.obj();
            ArrayNode textsArray = Json.arr();
            texts.forEach(textsArray::add);
            call.set("texts", textsArray);
            call.put("hasProgress", progress != null);
            embedCalls.add(Json.stringify(call));
            if (progress != null) {
                progress.onProgress(texts.size(), texts.size());
            }
            JsonNode vectors = embedScript == null ? defaultVectors(texts) : embedScript.vectors(texts);
            return vectors;
        }

        /** {@code texts.map((text, i) => [1, 0.5 + i, 0.25])}。 */
        private static JsonNode defaultVectors(List<String> texts) {
            ArrayNode vectors = Json.arr();
            for (int index = 0; index < texts.size(); index += 1) {
                ArrayNode vector = Json.arr();
                Json.putNumber(vector, 1d);
                Json.putNumber(vector, 0.5d + index);
                Json.putNumber(vector, 0.25d);
                vectors.add(vector);
            }
            return vectors;
        }

        private String scrub(String text) {
            return text.replace(workDir.toString(), "<work>");
        }

        private static String messageOf(Throwable failure) {
            String message = failure.getMessage();
            return message == null ? String.valueOf(failure) : message;
        }

        private static ArrayNode stringArray(List<String> values) {
            ArrayNode array = Json.arr();
            values.forEach(array::add);
            return array;
        }

        /** dump 脚本的 {@code makeFakeBackend}：投影入参 + 按脚本决定 summary / 抛错。 */
        private final class FakeBackend implements GraphBackend {

            private final String id;

            private FakeBackend(String id) {
                this.id = id;
            }

            @Override
            public String id() {
                return id;
            }

            @Override
            public ObjectNode capabilities() {
                ObjectNode capabilities = Json.obj();
                boolean neo4j = "neo4j".equals(id);
                capabilities.put("nativeVector", neo4j);
                capabilities.put("multiLabel", neo4j);
                capabilities.put("externalVector", !neo4j);
                return capabilities;
            }

            @Override
            public ObjectNode deployDocument(DeployRequest request) {
                int index = backendSeen++;
                backendCalls.add(Json.stringify(callJson(request, index)));
                ScriptOutcome script = backendScript == null ? null : backendScript.apply(request, index);
                if (script != null && script.failure() != null) {
                    throw script.failure();
                }
                // Node 的 else 分支只看 script.events（本段用例没有一个用 events），
                // 因此「只给了 summary」时默认事件流照样发——顺序是 connecting → done → return。
                emit(request, "connecting");
                emit(request, "done");
                if (script != null && script.summary() != null) {
                    return script.summary();
                }
                ObjectNode summary = Json.obj();
                summary.put("backend", id);
                ObjectNode written = Json.obj();
                written.put("vertices", 4);
                written.put("edges", 4);
                summary.set("written", written);
                return summary;
            }

            private void emit(DeployRequest request, String phase) {
                DeployProgress progress = request.onProgress();
                if (progress != null) {
                    progress.onProgress(phase, Json.obj());
                }
            }

            private ObjectNode callJson(DeployRequest request, int index) {
                ObjectNode call = Json.obj();
                call.put("backend", id);
                call.put("index", index);
                call.put("graphId", request.graphId());
                JsonNode target = request.target();
                call.put("targetId", JsonValues.truthy(target) ? jsStringOrNull(target.get("id")) : null);
                Double batch = request.batch();
                if (batch == null) {
                    call.putNull("batch");
                } else {
                    Json.putNumber(call, "batch", batch);
                }
                call.set("steps", request.steps());
                call.put("mode", request.mode());
                JsonNode diff = request.diff();
                call.put("hasDiff", JsonValues.truthy(diff));
                if (JsonValues.truthy(diff)) {
                    List<String> keys = new ArrayList<>();
                    diff.fieldNames().forEachRemaining(keys::add);
                    keys.sort(null);
                    ArrayNode sorted = Json.arr();
                    keys.forEach(sorted::add);
                    call.set("diffKeys", sorted);
                } else {
                    call.putNull("diffKeys");
                }
                JsonNode prebuilt = request.prebuilt();
                if (JsonValues.truthy(prebuilt)) {
                    ArrayNode keys = Json.arr();
                    prebuilt.fieldNames().forEachRemaining(keys::add);
                    call.set("prebuiltKeys", keys);
                } else {
                    call.putNull("prebuiltKeys");
                }
                call.put("embeddedCount", sizeOrNull(prebuilt, "embedded"));
                call.put("vectorRowCount", sizeOrNull(prebuilt, "vectorRows"));
                call.put("treeRowCount", nestedSizeOrNull(prebuilt, "tree", "treeRows"));
                call.put("sceneMetaRowCount", nestedSizeOrNull(prebuilt, "sceneMeta", "rows"));
                JsonNode clean = request.clean();
                if (clean == null || clean.isMissingNode()) {
                    call.put("clean", "<undefined>");
                } else {
                    call.set("clean", clean);
                }
                VectorStore store = request.vectorStore();
                call.put("hasVectorStore", store != null);
                call.put("vectorStoreProvider", store == null ? null : store.provider());
                // Node 是 Object.assign({}, opts, {backend, vectorStore})——backend 恒在；
                // Java 的 DeployRequest 不带 backend（接收者就是后端本身），因此恒真。
                call.put("hasBackend", true);
                call.put("hasTemplate", JsonValues.truthy(request.template()));
                JsonNode document = request.document();
                if (JsonValues.truthy(document) && document.get("tag") != null
                        && !document.get("tag").isMissingNode()) {
                    call.set("documentTag", document.get("tag"));
                } else if (document != null && document.isNull()) {
                    call.putNull("documentTag");
                }
                call.put("progressIsFunction", request.onProgress() != null);
                return call;
            }

            private String jsStringOrNull(JsonNode value) {
                return value == null || value.isMissingNode() ? null : JsonValues.jsString(value);
            }

            private Integer sizeOrNull(JsonNode prebuilt, String field) {
                JsonNode node = JsonValues.truthy(prebuilt) ? prebuilt.get(field) : null;
                return JsonValues.isArray(node) ? node.size() : null;
            }

            private Integer nestedSizeOrNull(JsonNode prebuilt, String outer, String inner) {
                JsonNode node = JsonValues.truthy(prebuilt) ? prebuilt.get(outer) : null;
                JsonNode nested = JsonValues.truthy(node) ? node.get(inner) : null;
                return JsonValues.isArray(nested) ? nested.size() : null;
            }
        }

        /** dump 脚本的 {@code makeFakeVectorStore}：只记录，不被本段用例触发。 */
        private final class FakeVectorStore implements VectorStore {

            private final String id;

            private FakeVectorStore(String id) {
                this.id = id;
            }

            @Override
            public String provider() {
                return id;
            }

            @Override
            public String mode() {
                return "ann";
            }

            @Override
            public boolean external() {
                return !"neo4j-native".equals(id);
            }

            @Override
            public ObjectNode capabilities() {
                ObjectNode capabilities = Json.obj();
                capabilities.put("ann", true);
                if ("neo4j-native".equals(id)) {
                    capabilities.put("managedBy", "neo4j");
                } else {
                    capabilities.put("provider", id);
                    capabilities.put("groupMode", "leaf");
                }
                return capabilities;
            }

            @Override
            public ObjectNode ensure(ObjectNode args) {
                vectorCalls.add(Json.stringify(opCall("ensure", args, "graphId", "dim")));
                ObjectNode result = Json.obj();
                result.put("provider", id);
                result.put("created", false);
                return result;
            }

            @Override
            public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
                ObjectNode call = opCall("upsert", args, "graphId");
                JsonNode rows = args == null ? null : args.get("rows");
                call.put("rows", JsonValues.isArray(rows) ? rows.size() : 0);
                vectorCalls.add(Json.stringify(call));
                ObjectNode result = Json.obj();
                result.put("upserted", JsonValues.isArray(rows) ? rows.size() : 0);
                return result;
            }

            @Override
            public double count(ObjectNode args) {
                vectorCalls.add(Json.stringify(opCall("count", args, "graphId")));
                return 0d;
            }

            @Override
            public ObjectNode pruneStale(ObjectNode args) {
                vectorCalls.add(Json.stringify(opCall("prune", args, "graphId")));
                ObjectNode result = Json.obj();
                result.put("deleted", 0);
                return result;
            }

            @Override
            public void close() {
                ObjectNode call = Json.obj();
                call.put("op", "close");
                call.put("id", id);
                vectorCalls.add(Json.stringify(call));
            }

            private ObjectNode opCall(String op, ObjectNode args, String... fields) {
                ObjectNode call = Json.obj();
                call.put("op", op);
                call.put("id", id);
                for (String field : fields) {
                    JsonNode value = args == null ? null : args.get(field);
                    if (value == null || value.isMissingNode()) {
                        call.putNull(field);
                    } else {
                        call.set(field, value);
                    }
                }
                return call;
            }
        }
    }

    /** 新建一个已播种一次性数据目录的跑批夹具。 */
    public static Harness harness(Path workDir) {
        seed(workDir);
        return new Harness(workDir);
    }

    /** 组装 C 段的 {@code opts}：{@code deployGraph} 的入参（{@code onProgress} 由 Java 侧另接）。 */
    public static ObjectNode optsOf(String caseName) {
        JsonNode parsed = Json.read(orchestrateCase(caseName).get("opts").asText());
        assertThat(JsonValues.isObject(parsed)).as("golden.orchestrate.%s.opts 应是对象", caseName).isTrue();
        return (ObjectNode) parsed;
    }

    /** {@code RemoteServiceException} 带 summary 的抛法（{@code secondTargetFails} 用）。 */
    public static RemoteServiceException failureWithSummary(String message, JsonNode summary) {
        return new RemoteServiceException("Error", null, message).withSummary(summary);
    }

    /** {@code Object.assign(new Error(msg), {body})} 的等价物（{@code errorBodyFallback} 用）。 */
    public static RemoteServiceException failureWithBody(String message, JsonNode body) {
        return new RemoteServiceException("Error", null, message, null, null, body);
    }

    /** 裸 {@code new Error(msg)}：不是 {@link RemoteServiceException}，因此 summary 收成 null。 */
    public static RuntimeException bareFailure(String message) {
        return new RuntimeException(message);
    }

}
