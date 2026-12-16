package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.backend.DeployGolden;
import com.graphbuilder.core.backend.DeployRequest;
import com.graphbuilder.core.backend.GraphBackend;
import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vector.MilvusLexiconStore;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import com.graphbuilder.core.vector.VectorStoreGolden.Handler;
import com.graphbuilder.core.vector.VectorStores;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.vector.VectorStoreGolden.ok;
import static com.graphbuilder.core.vector.VectorStoreGolden.okData;
import static com.graphbuilder.core.vector.VectorStoreGolden.router;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 词表同步的<b>接线</b>回归（docs/07-milvus-keyword-recall.md §5.1 / §5.3 / §5.4，单测 L11 / L13 / L14）。
 *
 * <p>钉住的是编排层的四条约束，而不是同步算法本身（那部分在 {@code MilvusLexiconStoreTest}）：
 * <ul>
 *   <li><b>R2</b>：接线点在 {@code GraphDeployer} 而不在 {@code HugeGraphBackend} ⇒ 图后端是 neo4j 时词表照写；</li>
 *   <li><b>R3</b>：{@code steps.sceneMeta=false} 时自行重建场景行 ⇒ 纯图结构部署也能收敛；</li>
 *   <li><b>门禁</b>：{@code provider != milvus} 或宿主自定义了 milvus ⇒ 摘要里<b>没有</b> {@code lexicon} 键、零 HTTP；</li>
 *   <li><b>U-4</b>：词表同步失败 ⇒ 该 target {@code failed}，异常原样上抛（不 catch 成 warn）。</li>
 * </ul>
 */
@DisplayName("部署编排：词表同步的接线、门禁与失败处置")
class GraphDeployerLexiconTest {

    private static final String GRAPH_ID = "org/custom/asset-a/org-graph-v3";
    private static final String COLLECTION = "graph_scene_text_lexicon";
    private static final String MILVUS_URL = "http://mv:19530";

    @Test
    @DisplayName("L13（R2）：图后端是 neo4j、向量 provider 是 milvus ⇒ 词表照写")
    void writesLexiconRegardlessOfGraphBackend(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(2)));
        RecordingBackend backend = new RecordingBackend("neo4j");
        ObjectNode result = deploy(workDir, transport, backend, null, target("neo4j", "milvus"), steps(true));

        assertThat(result.path("failed").asBoolean()).isFalse();
        JsonNode lexicon = result.path("results").path("t1").path("summary").path("lexicon");
        assertThat(lexicon.path("provider").asText()).isEqualTo(MilvusLexiconStore.PROVIDER);
        assertThat(lexicon.path("collection").asText()).isEqualTo(COLLECTION);
        assertThat(lexicon.path("expected").asInt()).isEqualTo(2);
        assertThat(lexicon.path("upserted").asInt()).isEqualTo(2);
        assertThat(lexicon.path("remaining").asInt()).isEqualTo(2);
        assertThat(backend.deployed).as("图后端确实先跑过").isEqualTo(1);
        assertThat(paths(transport)).contains("collections/create", "entities/upsert");
        assertThat(upsertedPks(transport)).hasSize(2);
    }

    @Test
    @DisplayName("L14（R3）：steps.sceneMeta=false 时自行重建场景行，结果与开着时一致")
    void syncsWhenSceneMetaStepDisabled(@TempDir Path workDir) {
        FakeTransport withMeta = new FakeTransport(router(healthyRoutes(2)));
        deploy(workDir, withMeta, new RecordingBackend("hugegraph"), null,
                target("hugegraph", "milvus"), steps(true));
        FakeTransport withoutMeta = new FakeTransport(router(healthyRoutes(2)));
        ObjectNode result = deploy(workDir, withoutMeta, new RecordingBackend("hugegraph"), null,
                target("hugegraph", "milvus"), steps(false));

        assertThat(result.path("results").path("t1").path("summary").path("lexicon").path("expected").asInt())
                .as("词表不跟随 steps.sceneMeta 开关（U-7：独立恒同步）")
                .isEqualTo(2);
        assertThat(Json.stringify(upsertRows(withoutMeta)))
                .isEqualTo(Json.stringify(upsertRows(withMeta)));
    }

    @Test
    @DisplayName("L11：provider=neo4j-native ⇒ 摘要没有 lexicon 键，且一个 Milvus 请求都不发")
    void skipsLexiconForNativeProvider(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(2)));
        ObjectNode result = deploy(workDir, transport, new RecordingBackend("neo4j"), null,
                target("neo4j", null), steps(true));

        assertThat(result.path("failed").asBoolean()).isFalse();
        assertThat(result.path("results").path("t1").path("summary").has("lexicon"))
                .as("跳过是常态，不该给每个非 Milvus 目标的摘要多加一个键")
                .isFalse();
        assertThat(transport.callCount()).isZero();
    }

    @Test
    @DisplayName("L11：宿主自定义了 milvus 向量存储 ⇒ 词表让路（那个实现指向的未必是 Milvus）")
    void skipsLexiconWhenHostOverridesMilvus(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(2)));
        VectorStores stores = stores(transport);
        stores.registerVectorStore("milvus", new StubVectorStore());
        ObjectNode result = deploy(workDir, transport, new RecordingBackend("hugegraph"), stores,
                target("hugegraph", "milvus"), steps(true));

        assertThat(result.path("failed").asBoolean()).isFalse();
        assertThat(result.path("results").path("t1").path("summary").has("lexicon")).isFalse();
        assertThat(transport.callCount()).isZero();
    }

    @Test
    @DisplayName("§5.4：进度事件复用 vectors 阶段，事件体带 provider=milvus-lexicon 与 done/total")
    void emitsProgressUnderVectorsPhase(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(2)));
        List<ObjectNode> events = new ArrayList<>();
        deploy(workDir, transport, new RecordingBackend("hugegraph"), null,
                target("hugegraph", "milvus"), steps(true), events);

        List<ObjectNode> lexiconEvents = events.stream()
                .filter(event -> MilvusLexiconStore.PROVIDER.equals(event.path("data").path("provider").asText()))
                .toList();
        assertThat(lexiconEvents).isNotEmpty();
        assertThat(lexiconEvents.get(0).path("type").asText()).isEqualTo("target");
        assertThat(lexiconEvents.get(0).path("target").asText()).isEqualTo("t1");
        assertThat(lexiconEvents.get(0).path("phase").asText())
                .as("不新增阶段名：DeployStepPlan 的键序即前端渲染契约")
                .isEqualTo("vectors");
        assertThat(lexiconEvents.get(0).path("data").path("total").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("U-4：词表自校验不符 ⇒ 该 target failed，异常原样上抛（不静默吞掉）")
    void marksTargetFailedWhenLexiconSyncFails(@TempDir Path workDir) {
        Map<String, Handler> routes = healthyRoutes(99);
        FakeTransport transport = new FakeTransport(router(routes));
        ObjectNode result = deploy(workDir, transport, new RecordingBackend("hugegraph"), null,
                target("hugegraph", "milvus"), steps(true));

        JsonNode failed = result.path("results").path("t1");
        assertThat(failed.path("status").asText()).isEqualTo("failed");
        assertThat(failed.path("error").asText()).contains("词表行数自校验不符");
        assertThat(result.path("failed").asBoolean()).isTrue();
        assertThat(result.path("failures").toString()).contains("t1");
    }

    @Test
    @DisplayName("§5.1：图后端部署失败 ⇒ 不写词表（避免「图库是旧版、词表是新版」的错配）")
    void skipsLexiconWhenBackendFails(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(2)));
        RecordingBackend backend = new RecordingBackend("hugegraph");
        backend.failure = new RemoteServiceException("Error", "HG_TASK_FAILED", "图库部署失败");
        ObjectNode result = deploy(workDir, transport, backend, null, target("hugegraph", "milvus"), steps(true));

        assertThat(result.path("results").path("t1").path("status").asText()).isEqualTo("failed");
        assertThat(paths(transport)).as("图库失败就不该碰词表 collection").isEmpty();
    }

    @Test
    @DisplayName("§3.5：文档里有一条超长关键词 ⇒ 部署 failed，且一个写请求都没发")
    void failsDeploymentOnOverlongKeyword(@TempDir Path workDir) {
        FakeTransport transport = new FakeTransport(router(healthyRoutes(1)));
        ObjectNode document = DeployGolden.sceneDoc(nodes(DeployGolden.sceneNode("LEAF:long",
                DeployGolden.overrides("scenes", Json.write(longAliasScenes())))));
        ObjectNode result = deploy(workDir, transport, new RecordingBackend("hugegraph"), null,
                target("hugegraph", "milvus"), steps(true), new ArrayList<>(), document);

        JsonNode failed = result.path("results").path("t1");
        assertThat(failed.path("status").asText()).isEqualTo("failed");
        assertThat(failed.path("error").asText()).contains("词表字段超长").contains("rp_aliases");
        assertThat(paths(transport)).noneMatch(path -> path.startsWith("entities/"));
    }

    // ── 夹具 ──

    /** 记录调用次数的假图后端；{@code failure} 非空时模拟图库部署失败。 */
    private static final class RecordingBackend implements GraphBackend {

        private final String id;
        private int deployed;
        private RuntimeException failure;

        private RecordingBackend(String id) {
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ObjectNode capabilities() {
            ObjectNode capabilities = Json.obj();
            capabilities.put("nativeVector", "neo4j".equals(id));
            capabilities.put("multiLabel", true);
            capabilities.put("externalVector", !"neo4j".equals(id));
            return capabilities;
        }

        @Override
        public ObjectNode deployDocument(DeployRequest request) {
            if (failure != null) {
                throw failure;
            }
            deployed++;
            ObjectNode summary = Json.obj();
            summary.put("backend", id);
            Json.putNumber(summary, "durationMs", 1);
            return summary;
        }
    }

    /** {@code VectorStore} 的最小实现：宿主自定义了 milvus 时，词表必须让路。 */
    private static final class StubVectorStore implements com.graphbuilder.core.backend.VectorStore {

        @Override
        public String provider() {
            return "milvus";
        }

        @Override
        public String mode() {
            return "external-ann";
        }

        @Override
        public boolean external() {
            return true;
        }

        @Override
        public ObjectNode capabilities() {
            return Json.obj();
        }

        @Override
        public ObjectNode ensure(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public ObjectNode upsert(ObjectNode args, com.graphbuilder.core.backend.VectorProgress progress) {
            return Json.obj();
        }

        @Override
        public double count(ObjectNode args) {
            return 0;
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public void close() {
        }
    }

    private static ObjectNode deploy(Path workDir, FakeTransport transport, GraphBackend backend,
                                     VectorStores stores, ObjectNode target, ObjectNode steps) {
        return deploy(workDir, transport, backend, stores, target, steps, new ArrayList<>(), document());
    }

    private static ObjectNode deploy(Path workDir, FakeTransport transport, GraphBackend backend,
                                     VectorStores stores, ObjectNode target, ObjectNode steps,
                                     List<ObjectNode> events) {
        return deploy(workDir, transport, backend, stores, target, steps, events, document());
    }

    private static ObjectNode deploy(Path workDir, FakeTransport transport, GraphBackend backend,
                                     VectorStores stores, ObjectNode target, ObjectNode steps,
                                     List<ObjectNode> events, ObjectNode document) {
        GraphBackends backends = new GraphBackends(transport, Map.of());
        backends.registerBackend(backend.id(), backend);
        GraphDeployer deployer = new GraphDeployer(workDir.resolve("data"), backends,
                stores == null ? stores(transport) : stores,
                (texts, progress) -> {
                    ArrayNode vectors = Json.arr();
                    for (int index = 0; index < texts.size(); index++) {
                        vectors.add(Json.read("[0.1,0.2]"));
                    }
                    return vectors;
                }, null);

        ObjectNode options = Json.obj();
        options.set("document", document);
        options.put("graphId", GRAPH_ID);
        options.set("targets", nodes(target));
        options.set("steps", steps);
        return deployer.deployGraph(options, events::add);
    }

    private static VectorStores stores(FakeTransport transport) {
        return new VectorStores(transport, Map.of(), () -> 1_700_000_000_000L, millis -> {
        });
    }

    private static ObjectNode target(String backend, String provider) {
        ObjectNode target = Json.obj();
        target.put("id", "t1");
        target.put("backend", backend);
        target.put("uri", "bolt://fake");
        if (provider != null) {
            ObjectNode vector = Json.obj();
            vector.put("provider", provider);
            vector.put("url", MILVUS_URL);
            vector.put("collection", "graph_scene_text");
            target.set("vector", vector);
        }
        return target;
    }

    private static ObjectNode steps(boolean sceneMeta) {
        ObjectNode steps = Json.obj();
        steps.put("vectors", true);
        steps.put("tree", true);
        steps.put("sceneMeta", sceneMeta);
        return steps;
    }

    private static ObjectNode document() {
        return DeployGolden.sceneDoc(nodes(
                DeployGolden.sceneNode("LEAF:a", null),
                DeployGolden.sceneNode("LEAF:b",
                        DeployGolden.overrides("func_id", "F002", "title", "跨行转账"))));
    }

    /** 一条 513 字节的别名 ⇒ 触发 §3.5 的硬失败。 */
    private static ArrayNode longAliasScenes() {
        ObjectNode retrieval = Json.obj();
        ArrayNode aliases = Json.arr();
        aliases.add("a".repeat(LexiconRows.ARRAY_ELEMENT_MAX_LENGTH + 1));
        retrieval.set("aliases", aliases);
        ObjectNode scene = Json.obj();
        scene.put("scene_type", "QUERY");
        ObjectNode semantic = Json.obj();
        semantic.put("description", "说明");
        scene.set("semantic_definition", semantic);
        scene.set("retrieval_profile", retrieval);
        ArrayNode scenes = Json.arr();
        scenes.add(scene);
        return scenes;
    }

    /** 一条健康的 Milvus 路由表：建表 / 载入 / upsert / 删除都成功，query 按 outputFields 分派。 */
    private static Map<String, Handler> healthyRoutes(double count) {
        Map<String, Handler> routes = new LinkedHashMap<>();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        routes.put("collections/create", (url, request, index) -> ok());
        routes.put("collections/load", (url, request, index) -> ok());
        routes.put("collections/get_load_state",
                (url, request, index) -> okData(TextNode.valueOf("LoadStateLoaded")));
        routes.put("entities/upsert", (url, request, index) -> ok());
        routes.put("entities/delete", (url, request, index) -> ok());
        routes.put("entities/query", (url, request, index) -> {
            JsonNode body = Json.read(request.body());
            if ("count(*)".equals(body.path("outputFields").get(0).asText())) {
                ObjectNode row = Json.obj();
                Json.putNumber(row, "count(*)", count);
                ArrayNode data = Json.arr();
                data.add(row);
                return okData(data);
            }
            return okData(Json.arr());
        });
        return routes;
    }

    private static ArrayNode nodes(JsonNode... items) {
        ArrayNode list = Json.arr();
        for (JsonNode item : items) {
            list.add(item);
        }
        return list;
    }

    private static List<String> paths(FakeTransport transport) {
        List<String> paths = new ArrayList<>();
        for (JsonNode call : transport.storeCallsJson()) {
            paths.add(call.path("path").asText());
        }
        return paths;
    }

    private static ArrayNode upsertRows(FakeTransport transport) {
        for (JsonNode call : transport.storeCallsJson()) {
            if ("entities/upsert".equals(call.path("path").asText())) {
                return (ArrayNode) call.path("body").path("data");
            }
        }
        throw new AssertionError("没有发出 entities/upsert 请求");
    }

    private static List<String> upsertedPks(FakeTransport transport) {
        List<String> pks = new ArrayList<>();
        for (JsonNode row : upsertRows(transport)) {
            pks.add(row.path("pk").asText());
        }
        return pks;
    }
}
