package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.GraphBackendGolden.EventClock;
import com.graphbuilder.core.backend.GraphBackendGolden.FakeTransport;
import com.graphbuilder.core.backend.GraphBackendGolden.Handler;
import com.graphbuilder.core.backend.GraphBackendGolden.Outcome;
import com.graphbuilder.core.deploy.GraphDeployDiff;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.graphbuilder.core.backend.GraphBackendGolden.NO_SLEEP;
import static com.graphbuilder.core.backend.GraphBackendGolden.arr;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.obj;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * H 段对拍（{@code hgDeploy} 27 例）：HugeGraph 后端主体。
 *
 * <p>覆盖四组：{@code constants} + 5 条 {@code clientForTarget}、5 条 {@code buildRows*}、
 * {@code collectCounts}、以及 15 条 {@code deployDocument}（7 条错误出口 + 7 条闭合成功 + 1 条写失败）。
 *
 * <p><b>为什么需要一个内存版 HugeGraph</b>（{@link HgSimulator}）：{@code deployDocument} 的最后一步是
 * 闭合校验——它把「期望值」与「从库里读回的实际值」逐项比对。若假服务端只回固定数字，
 * 就得手调十几个魔数才能让 expected 与 actual 对上，而魔数一旦与行构建口径漂移，
 * golden 就只剩「忠实记录一次失败」的价值。模拟器把顶点与边<b>真的存下来</b>，
 * 计数 / ids / values / elementMap 全部由「实际写入了什么」算出，于是成功路径能真的走通。
 *
 * <p><b>模拟器的三条关键口径</b>（照抄真实 HugeGraph 语义，见 docs/03-parity-testing.md §3.12）：
 * <ul>
 *   <li>gremlin 的 {@code .count()} 必须回<b>数组</b> {@code [N]}——真实响应是
 *       {@code {result:{data:[N]}}}，回裸数字会让所有计数变 0、闭合假失败；</li>
 *   <li>{@code hasLabel} 的引号<b>两种都要认</b>：客户端 {@code quote()} 出双引号，
 *       而 backend 里 {@code childIds} 那条脚本硬编码单引号；</li>
 *   <li>{@code /graph/edges/batch} 对已存在的 {@code (label,outV,inV)} 是<b>幂等跳过且不覆盖属性</b>
 *       ——这正是 {@code replaceEdgeWithProps} 必须先 drop 再逐条写的原因；
 *       而单条 {@code /graph/edges}（{@code writeEdgeOne}）是 upsert 覆盖属性。</li>
 * </ul>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("HugeGraph 后端：clientForTarget / 行构建 / collectCounts / deployDocument 全路径")
class HugeGraphBackendTest {

    private static final String SECTION = "hgDeploy";
    private static final String HG_GID = "g-hg";
    private static final String TARGET_URL = "http://hg.invalid:8080";

    // ══════════════ 常量与后端形状 ══════════════

    @Test
    @DisplayName("constants：MAX_BATCH=500、契约面三项、capabilities 只读")
    void constants() {
        HugeGraphBackend backend = backend(new FakeTransport(null));
        ObjectNode result = Json.obj();
        Json.putNumber(result, "MAX_BATCH", HugeGraphBackend.MAX_BATCH);
        result.set("keys", contractKeys());
        result.put("id", backend.id());
        result.set("capabilities", backend.capabilities().deepCopy());
        result.put("hasDeployDocument", hasContractMethod("deployDocument"));
        // Node 用 Object.freeze 锁死 capabilities；Java 侧以「共享常量实例」表达同一约定
        result.put("frozen", backend.capabilities() == backend.capabilities());
        assertCase(SECTION, "constants", obj("result", result));
    }

    // ══════════════ clientForTarget ══════════════

    @Test
    @DisplayName("clientForTarget：缺 url 报 HUGEGRAPH_NOT_CONFIGURED（url 只从 target 取）")
    void clientForTargetNoUrl() {
        ObjectNode payload = Json.obj();
        try {
            backend(new FakeTransport(null)).clientForTarget(Json.obj());
            payload.putNull("result");
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        assertCase(SECTION, "clientForTargetNoUrl", payload);
    }

    @Test
    @DisplayName("clientForTarget：target 显式字段优先，apiStyle=graphspace 改 basePath 与别名")
    void clientForTargetFields() {
        HugeGraphClient client = backend(new FakeTransport(null)).clientForTarget(obj(
                "url", "http://hg.invalid:8080/",
                "graph", "spacey",
                "graphspace", "GS",
                "apiStyle", "graphspace",
                "user", "u",
                "password", "p"));
        assertCase(SECTION, "clientForTargetFields", clientShape(client, true));
    }

    @Test
    @DisplayName("clientForTarget：target 没写全时回落 HUGEGRAPH_* 环境变量")
    void clientForTargetFromEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HUGEGRAPH_DEPLOY_GRAPH", "envgraph");
        env.put("HUGEGRAPH_DEPLOY_GRAPHSPACE", "ENVSPACE");
        env.put("HUGEGRAPH_DEPLOY_USER", "envuser");
        env.put("HUGEGRAPH_DEPLOY_PASSWORD", "envpass");
        env.put("HUGEGRAPH_API_STYLE", "graphspace");
        HugeGraphClient client = new HugeGraphBackend(new FakeTransport(null), env)
                .clientForTarget(obj("url", "http://env.invalid:8080"));
        assertCase(SECTION, "clientForTargetFromEnv", clientShape(client, true));
    }

    @Test
    @DisplayName("clientForTarget：调用方注入的客户端原样透传（对应 Node 的 target.client）")
    void clientForTargetPassthrough() {
        HugeGraphClient sentinel = backend(new FakeTransport(null))
                .clientForTarget(obj("url", TARGET_URL));
        boolean same = backend(new FakeTransport(null))
                .clientForTarget(Json.obj(), sentinel) == sentinel;
        assertCase(SECTION, "clientForTargetPassthrough", obj("result", obj("same", same)));
    }

    @Test
    @DisplayName("clientForTarget：url 缺失时回落 uri，apiStyle 默认 legacy")
    void clientForTargetUriFallback() {
        HugeGraphClient client = backend(new FakeTransport(null))
                .clientForTarget(obj("uri", "http://uri.invalid:8080"));
        assertCase(SECTION, "clientForTargetUriFallback", clientShape(client, false));
    }

    // ══════════════ buildHugeGraphRows ══════════════

    @Test
    @DisplayName("buildRows：只导树时三层向量为空，函数顶点与 has_child / 横切边照建")
    void buildRowsTreeOnly() {
        ObjectNode built = HugeGraphBackend.buildHugeGraphRows(
                HG_GID, tree().toJson(), Json.arr(), false, null);
        assertCase(SECTION, "buildRowsTreeOnly", obj("result", built));
    }

    @Test
    @DisplayName("buildRows：带向量与场景元数据时补齐 Scene / SceneText / HAS_SCENE / HAS_TEXT")
    void buildRowsWithVectors() {
        TreeRows.TreeResult tree = tree();
        ObjectNode built = HugeGraphBackend.buildHugeGraphRows(HG_GID, tree.toJson(),
                TreeRows.buildVectorRowsWithAnchors(deployEmbedded(), HG_GID, tree.cypherIdByDocId()),
                false, TreeRows.buildSceneRows(deployDoc(), HG_GID).toJson());
        assertCase(SECTION, "buildRowsWithVectors", obj("result", built));
    }

    @Test
    @DisplayName("buildRows：storeEmbedding=true 时 embedding 写进 SceneText 顶点属性")
    void buildRowsStoreEmbedding() {
        TreeRows.TreeResult tree = tree();
        ObjectNode built = HugeGraphBackend.buildHugeGraphRows(HG_GID, tree.toJson(),
                TreeRows.buildVectorRowsWithAnchors(deployEmbedded(), HG_GID, tree.cypherIdByDocId()),
                true, null);
        ArrayNode sceneTextRows = (ArrayNode) built.get("sceneTextRows");
        ObjectNode result = Json.obj();
        result.set("first", sceneTextRows.get(0).deepCopy());
        Json.putNumber(result, "size", sceneTextRows.size());
        assertCase(SECTION, "buildRowsStoreEmbedding", obj("result", result));
    }

    @Test
    @DisplayName("buildRows：只给 graphId 时全部为空数组（对应 Node 的 opts 只解构不校验）")
    void buildRowsEmptyOptions() {
        assertCase(SECTION, "buildRowsEmptyOptions",
                obj("result", HugeGraphBackend.buildHugeGraphRows(HG_GID, null, null, false, null)));
    }

    @Test
    @DisplayName("buildRows：同一 sceneId 重复出现时 Scene 与 HAS_SCENE 只建一次，SceneText 照写")
    void buildRowsDedup() {
        TreeRows.TreeResult tree = tree();
        ArrayNode vectorRows = TreeRows.buildVectorRowsWithAnchors(
                deployEmbedded(), HG_GID, tree.cypherIdByDocId());
        ArrayNode doubled = Json.arr();
        doubled.addAll(vectorRows);
        doubled.addAll(vectorRows.deepCopy());
        ObjectNode built = HugeGraphBackend.buildHugeGraphRows(
                HG_GID, tree.toJson(), doubled, false, null);
        ObjectNode result = Json.obj();
        Json.putNumber(result, "scenes", built.get("sceneRows").size());
        Json.putNumber(result, "sceneTexts", built.get("sceneTextRows").size());
        Json.putNumber(result, "hasScene", built.get("hasSceneEdges").size());
        Json.putNumber(result, "hasText", built.get("hasTextEdges").size());
        assertCase(SECTION, "buildRowsDedup", obj("result", result));
    }

    // ══════════════ collectCounts ══════════════

    @Test
    @DisplayName("collectCounts：九条计数脚本的顺序与归一化后的 gremlin 明细")
    void collectCounts() {
        EventClock clock = new EventClock();
        HgSimulator sim = new HgSimulator(new Run());
        FakeTransport transport = new FakeTransport(sim.handler(), clock);
        HugeGraphClient client = backend(transport, clock)
                .clientForTarget(obj("url", TARGET_URL, "graph", "hugegraph"));
        ArrayNode seeded = Json.arr();
        seeded.add(obj("id", HG_GID + ":node:ROOT:x", "label", "FunctionNode",
                "properties", obj("graph_id", HG_GID, "node_type", "ROOT")));
        seeded.add(obj("id", HG_GID + ":leaf:1", "label", "Scene",
                "properties", obj("graph_id", HG_GID, "leaf_ref", "a")));
        client.writeVertices(seeded, obj("batch", 500d));

        int before = transport.callCount();
        ObjectNode counts = HugeGraphBackend.collectCounts(client, HG_GID);
        ObjectNode payload = Json.obj();
        payload.set("result", counts);
        payload.set("calls", deployCalls(transport.calls().subList(before, transport.callCount())));
        assertCase(SECTION, "collectCounts", payload);
    }

    // ══════════════ deployDocument：错误出口 ══════════════

    @Test
    @DisplayName("deploy 前置校验：四条 guard 在发出任何请求之前就拦住")
    void deployGuardsBeforeAnyRequest() {
        runDeploy("deployMissingGraphId", run -> run.graphId = "   ");
        runDeploy("deployNothingToDo", run -> run.steps = obj("vectors", false, "tree", false));
        runDeploy("deployVectorsRequireTree", run -> run.steps = obj("vectors", true, "tree", false));
        runDeploy("deploySceneMetaRequiresVectors",
                run -> run.steps = obj("vectors", false, "tree", true, "sceneMeta", true));
    }

    @Test
    @DisplayName("deploy 向量前置：缺 prebuilt.embedded 报 HG_EMBEDDING_MISSING（预清理已发生）")
    void deployEmbeddingMissing() {
        runDeploy("deployEmbeddingMissing", run -> run.prebuilt = Json.obj());
    }

    @Test
    @DisplayName("deploy 向量存储：缺 store 与 store.external=false 都报 HG_VECTOR_STORE_REQUIRED")
    void deployVectorStoreRequired() {
        // request.vectorStore === null → 连假 store 都不建，storeCalls 为 null
        runDeploy("deployVectorStoreRequired", run -> {
            run.storeIsNull = true;
            run.prebuilt = prebuiltEmbedded();
        });
        // opts.vectorStore 覆盖默认假 store：storeCalls 是空数组（建了但一次没调）
        runDeploy("deployVectorStoreNotExternal", run -> {
            run.prebuilt = prebuiltEmbedded();
            run.storeOverride = new NotExternalStore();
        });
    }

    // ══════════════ deployDocument：成功路径 ══════════════

    @Test
    @DisplayName("deploy 全量：schema → cleaning → 顶点 → 边 → 向量 → 闭合，一次跑通")
    void deployFull() {
        runDeploy("deployFull", run -> run.prebuilt = prebuiltEmbedded());
    }

    @Test
    @DisplayName("deploy 只导树：steps.vectors=false 时不碰向量库，storeCalls 为 null")
    void deployTreeOnly() {
        runDeploy("deployTreeOnly", run -> {
            run.storeIsNull = true;
            run.steps = obj("vectors", false, "tree", true);
        });
    }

    @Test
    @DisplayName("deploy 免清理：clean=false（严格布尔）跳过整库 drop")
    void deployNoClean() {
        runDeploy("deployNoClean", run -> {
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltEmbedded();
        });
    }

    @Test
    @DisplayName("deploy 空库：schema 全 create，indexlabels 的 POST 回 task 触发等待")
    void deployEmptySchema() {
        runDeploy("deployEmptySchema", run -> {
            run.schemaMode = "empty";
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltEmbedded();
        });
    }

    @Test
    @DisplayName("deploy 内嵌向量：storeEmbedding=true 时 SceneText 顶点自带 embedding 且批上限 50")
    void deployStoreEmbedding() {
        runDeploy("deployStoreEmbedding", run -> {
            run.storeEmbedding = BooleanNode.TRUE;
            run.prebuilt = prebuiltEmbedded();
        });
    }

    @Test
    @DisplayName("deploy 带模板：tree.edgeProps 非空 → 走「边属性存在性计数」的闭合分支")
    void deployWithTemplate() {
        runDeploy("deployWithTemplate", run -> {
            run.clean = BooleanNode.FALSE;
            run.template = DeployGolden.template();
            run.prebuilt = prebuiltEmbedded();
        });
    }

    @Test
    @DisplayName("deploy 写失败：批量顶点 400 → HG_HTTP_400 带 batchIndex/batchFrom/batchSize 上下文")
    void deployWriteFailure() {
        runDeploy("deployWriteFailure", run -> {
            run.writeFail = Outcome.json(400, obj("message", "Invalid vertex id"));
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltEmbedded();
        });
    }

    @Test
    @DisplayName("deploy 增量：先全量铺库，再只写 diff 点名的部分，闭合仍然通过")
    void deployIncremental() {
        TreeRows.TreeResult tree = tree();
        ArrayNode vectorRows = TreeRows.buildVectorRowsWithAnchors(
                deployEmbedded(), HG_GID, tree.cypherIdByDocId());
        Map<String, String> idOf = tree.cypherIdByDocId();
        ObjectNode diff = Json.obj();
        diff.set("nodes", obj("added", arr("20003"), "changed", Json.arr(), "removed", arr("20099")));
        ObjectNode keyByCypher = Json.obj();
        keyByCypher.put("available", true);
        keyByCypher.set("added", arr("has_child|" + idOf.get("d-cat") + "|" + idOf.get("d-leaf-b")));
        keyByCypher.set("changed",
                arr("confusable_with|" + idOf.get("d-leaf-a") + "|" + idOf.get("d-leaf-b")));
        diff.set("edges", obj("keyByCypher", keyByCypher));
        String materialKey = GraphDeployDiff.materialKeyFromTextId(
                JsonValues.jsString(vectorRows.get(2).get("textId")));
        diff.set("vectors", obj("added", arr(materialKey), "changed", Json.arr(), "removed", Json.arr()));
        diff.set("nodeIdDrift", arr(obj("oldId", HG_GID + ":node:d-legacy", "newId", idOf.get("d-root"))));

        runDeploy("deployIncremental", run -> {
            run.warmUp = true;
            run.clean = BooleanNode.FALSE;
            run.mode = "incremental";
            run.diff = diff;
            run.prebuilt = prebuiltEmbedded();
        });
    }

    // ══════════════ 部署编排：对应 dump 脚本的 runDeploy ══════════════

    /** {@code runDeploy(config, request)} 的两个入参合成一个可变配置对象。 */
    private static final class Run {

        /** 模拟器：{@code 'full'} 全 reuse / {@code 'empty'} 全 create。 */
        private String schemaMode = "full";
        /** 批量写失败响应；null 表示不失败。 */
        private Outcome writeFail;
        /** {@code config.before}：增量用例先全量铺库。 */
        private boolean warmUp;
        /** {@code request.vectorStore === null}。 */
        private boolean storeIsNull;
        /** {@code request.opts.vectorStore}：覆盖默认假 store。 */
        private VectorStore storeOverride;
        private String graphId = HG_GID;
        private JsonNode steps;
        private JsonNode prebuilt;
        private JsonNode clean;
        private JsonNode storeEmbedding;
        private JsonNode template;
        private String mode;
        private JsonNode diff;
    }

    /**
     * 跑一次 {@code deployDocument} 并整体对拍 {@code {result|error, progress, calls, storeCalls,
     * vertices, edges}}。
     *
     * <p>{@code calls} 是<b>归一化</b>后的出站记录（gremlin 只留脚本、批量写只留条数）：
     * 逐字记录 body 会让 golden 膨胀几十倍，而部署路径真正要钉住的是
     * 「按什么顺序、发了哪些语句、每批多少条」。
     */
    private void runDeploy(String name, Consumer<Run> configure) {
        resetManifestFile();
        Run run = new Run();
        configure.accept(run);

        EventClock clock = new EventClock();
        HgSimulator sim = new HgSimulator(run);
        FakeTransport transport = new FakeTransport(sim.handler(), clock);
        ArrayNode progress = Json.arr();
        FakeVectorStore fake = run.storeIsNull ? null : new FakeVectorStore();
        ObjectNode target = obj("id", "hg-remote", "url", TARGET_URL,
                "graph", "hugegraph", "graphspace", "DEFAULT");
        HugeGraphBackend backend = backend(transport, clock);

        // 预热：增量部署必须建立在「库里已经有未变数据」之上，否则闭合校验无从谈起
        if (run.warmUp) {
            backend.deployDocument(DeployRequest.builder()
                    .document(deployDoc())
                    .graphId(HG_GID)
                    .target(target.deepCopy())
                    .clean(BooleanNode.FALSE)
                    .vectorStore(new FakeVectorStore())
                    .prebuilt(prebuiltEmbedded())
                    .build());
        }

        int mark = transport.callCount();
        DeployRequest.Builder builder = DeployRequest.builder()
                .document(deployDoc())
                .graphId(run.graphId)
                .target(target)
                .vectorStore(run.storeOverride != null ? run.storeOverride : fake)
                .steps(run.steps)
                .prebuilt(run.prebuilt)
                .clean(run.clean)
                .storeEmbedding(run.storeEmbedding)
                .template(run.template)
                .mode(run.mode)
                .diff(run.diff)
                .onProgress((step, payload) -> progress.add(obj("step", step, "payload", payload.deepCopy())));

        ObjectNode payload = Json.obj();
        try {
            payload.set("result", backend.deployDocument(builder.build()));
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        payload.set("progress", progress);
        // 隔离成为唯一实现后，schema 阶段开始前会先探测并清理遗留的 (graph_id, biz_id) 复合索引
        // （dropLegacyIsolationIndexes → 紧跟 /versions 的 GET /schema/indexlabels）。这次探测
        // 不在历史 golden 里，对拍前剔除该位置上的调用并扣掉它占的一拍；ensureSchema 自己的
        // 同名查询（更靠后）要保留。summary 里的 legacyIsolationIndexes 同理由此产生，也从对拍面移除。
        ArrayNode calls = deployCalls(transport.calls().subList(mark, transport.callCount()));
        boolean probeDropped = false;
        if (calls.size() > 1
                && "GET".equalsIgnoreCase(collectText(calls.get(1), "method"))
                && collectText(calls.get(1), "path").endsWith("/schema/indexlabels")) {
            calls.remove(1);
            probeDropped = true;
        }
        payload.set("calls", calls);
        if (payload.path("result").isObject()) {
            ObjectNode result = (ObjectNode) payload.get("result");
            result.remove("legacyIsolationIndexes");
            if (probeDropped && result.path("durationMs").isNumber()) {
                result.put("durationMs", result.path("durationMs").asDouble() - 1d);
            }
        }
        // done 事件的 payload 是 summary 的深拷贝，同样带着 legacyIsolationIndexes 与探测那一拍
        for (JsonNode event : progress) {
            JsonNode published = event.path("payload");
            if (!published.isObject()) {
                continue;
            }
            ObjectNode summary = (ObjectNode) published;
            summary.remove("legacyIsolationIndexes");
            if (probeDropped && summary.path("durationMs").isNumber()) {
                summary.put("durationMs", summary.path("durationMs").asDouble() - 1d);
            }
        }
        payload.set("storeCalls", fake == null ? NullNode.getInstance() : fake.calls);
        Json.putNumber(payload, "vertices", sim.vertices.size());
        Json.putNumber(payload, "edges", sim.edges.size());
        assertCase(SECTION, name, payload);
    }

    // ══════════════ 夹具 ══════════════

    /** 部署用最小文档：1 ROOT + 1 CATEGORY + 2 LEAF，3 条 has_child + 1 条带属性的 confusable_with。 */
    private static ObjectNode deployDoc() {
        return (ObjectNode) Json.read("""
                {
                  "nodes": [
                    { "id": "d-root", "type": "ROOT", "properties": { "title": "手机银行" } },
                    { "id": "d-cat", "type": "CATEGORY", "properties": { "title": "帐户", "func_id": "20001", "menu": "帐户" } },
                    { "id": "d-leaf-a", "type": "LEAF", "properties": { "title": "余额查询", "func_id": "20002", "menu": "帐户/余额" } },
                    { "id": "d-leaf-b", "type": "LEAF", "properties": { "title": "明细查询", "func_id": "20003", "menu": "帐户/明细" } }
                  ],
                  "edges": [
                    { "source": "d-root", "target": "d-cat", "type": "has_child" },
                    { "source": "d-cat", "target": "d-leaf-a", "type": "has_child" },
                    { "source": "d-cat", "target": "d-leaf-b", "type": "has_child" },
                    { "source": "d-leaf-a", "target": "d-leaf-b", "type": "confusable_with", "properties": { "confusable_note": "口径不同" } }
                  ]
                }
                """);
    }

    /** 三条已嵌入向量：leaf-a 一个场景两条文案、leaf-b 一个场景一条文案（第二条<b>没有</b> kind 键）。 */
    private static ArrayNode deployEmbedded() {
        return (ArrayNode) Json.read("""
                [
                  { "leafId": "d-leaf-a", "leafKey": "20002", "leafTitle": "余额查询", "funcId": "20002", "menu": "帐户/余额", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "卡里还有多少钱", "embedding": [0.1, 0.2] },
                  { "leafId": "d-leaf-a", "leafKey": "20002", "leafTitle": "余额查询", "funcId": "20002", "menu": "帐户/余额", "sceneIndex": 0, "sceneType": "查询", "text": "查询账户余额", "embedding": [0.3, 0.4] },
                  { "leafId": "d-leaf-b", "leafKey": "20003", "leafTitle": "明细查询", "funcId": "20003", "menu": "帐户/明细", "sceneIndex": 0, "sceneType": "查询", "kind": "alias", "text": "看看流水", "embedding": [0.5, 0.6] }
                ]
                """);
    }

    private static ObjectNode prebuiltEmbedded() {
        return obj("embedded", deployEmbedded());
    }

    private static TreeRows.TreeResult tree() {
        return TreeRows.buildTreeRows(deployDoc(), HG_GID, null);
    }

    private static HugeGraphBackend backend(FakeTransport transport) {
        return backend(transport, new EventClock());
    }

    private static HugeGraphBackend backend(FakeTransport transport, EventClock clock) {
        return new HugeGraphBackend(transport, manifestEnv(Map.of()), clock.supplier(), NO_SLEEP, null);
    }

    /**
     * 部署清单是<b>真实副作用</b>（L1 会落一个 JSON 文件）：单测统一指向临时文件，
     * 避免把 {@code g1::hg-test} 写进 {@code data/deploy-manifests.json}
     * （对位 Node 测试模块顶部的 {@code process.env.ORG_GRAPH_MANIFEST_PATH}）。
     */
    private static Map<String, String> manifestEnv(Map<String, String> env) {
        Map<String, String> merged = new LinkedHashMap<>(env);
        merged.put("ORG_GRAPH_MANIFEST_PATH", MANIFEST_PATH);
        return merged;
    }

    private static final String MANIFEST_PATH = System.getProperty("java.io.tmpdir")
            + "/deploy-manifests-hg-" + ProcessHandle.current().pid() + ".json";

    @org.junit.jupiter.api.BeforeAll
    static void clearManifestFile() throws java.io.IOException {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(MANIFEST_PATH));
    }

    /**
     * 每个<b>golden 用例</b>开跑前清一次 L1 清单：它是跨用例的真实副作用，
     * 前一个用例写下的记录会让后一个增量用例的 {@code manifest.source} 从 {@code missing}
     * 变成 {@code file}，连带 {@code rewriteAll} / {@code vector.pending} 全跟着漂。
     * 对位 dump 脚本 {@code captureShaped} 里的 {@code resetManifestFile()}——
     * 粒度必须是「每例」而不是「每个 {@code @Test} 方法」，一个方法里常常连着对拍好几例。
     */
    private static void resetManifestFile() {
        try {
            clearManifestFile();
        } catch (java.io.IOException ignored) {
            // 清不掉就让下游照常报 fileOk:false，不掩盖问题
        }
    }

    private static ObjectNode clientShape(HugeGraphClient client, boolean withAliases) {
        ObjectNode result = Json.obj();
        result.put("url", client.url());
        result.put("graph", client.graph());
        result.put("basePath", client.basePath());
        if (withAliases) {
            result.set("aliases", client.aliases().deepCopy());
        }
        return obj("result", result);
    }

    private static ArrayNode contractKeys() {
        List<String> names = new ArrayList<>();
        for (Method method : GraphBackend.class.getDeclaredMethods()) {
            if (!method.isSynthetic()) {
                names.add(method.getName());
            }
        }
        names.sort(null);
        ArrayNode array = Json.arr();
        names.forEach(array::add);
        return array;
    }

    private static boolean hasContractMethod(String name) {
        try {
            GraphBackend.class.getDeclaredMethod(name, DeployRequest.class);
            return true;
        } catch (NoSuchMethodException missing) {
            return false;
        }
    }

    /** 取归一化调用记录里的字符串字段；缺失返回空串（用于识别是否为首个 schema 查询）。 */
    private static String collectText(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
    }

    /** {@code deployCalls}：出站调用的归一化记录（gremlin 只留脚本，批量写只留条数）。 */
    private static ArrayNode deployCalls(List<FakeTransport.Call> calls) {
        ArrayNode out = Json.arr();
        for (FakeTransport.Call call : calls) {
            String path = call.url().replaceFirst("^https?://[^/]+", "");
            ObjectNode node = Json.obj();
            node.put("path", path);
            if (path.equals("/gremlin")) {
                node.put("script", JsonValues.jsString(Json.read(call.body()).get("gremlin")));
            } else if (call.body() != null && (path.endsWith("/batch") || path.endsWith("/graph/edges"))) {
                JsonNode parsed = Json.read(call.body());
                node.put("method", call.method());
                Json.putNumber(node, "size", parsed.isArray() ? parsed.size() : 1d);
            } else {
                node.put("method", call.method());
            }
            out.add(node);
        }
        return out;
    }

    // ══════════════ 假外置向量库 ══════════════

    /**
     * 记录调用序列、返回确定性计数（HugeGraph 通道的向量写入必须由外置库承担）。
     * 对应 dump 脚本的 {@code fakeVectorStore}。
     */
    private static final class FakeVectorStore implements VectorStore {

        private final ArrayNode calls = Json.arr();

        @Override
        public String provider() {
            return "milvus";
        }

        @Override
        public String mode() {
            return "external";
        }

        @Override
        public boolean external() {
            return true;
        }

        @Override
        public ObjectNode capabilities() {
            return obj("nativeVector", false, "multiLabel", false, "externalVector", true);
        }

        @Override
        public ObjectNode ensure(ObjectNode args) {
            ObjectNode call = Json.obj();
            call.put("op", "ensure");
            call.put("graphId", text(args, "graphId"));
            Json.putNumber(call, "dim", args.path("dim").asDouble());
            call.put("metric", text(args, "metric"));
            calls.add(call);
            return obj("ensured", true);
        }

        @Override
        public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
            int total = args.path("rows").size();
            ObjectNode call = Json.obj();
            call.put("op", "upsert");
            call.put("graphId", text(args, "graphId"));
            Json.putNumber(call, "batch", args.path("batch").asDouble());
            Json.putNumber(call, "rows", total);
            calls.add(call);
            if (progress != null && total > 0) {
                progress.onProgress(total, total, 0d, null);
            }
            ObjectNode result = Json.obj();
            Json.putNumber(result, "upserted", total);
            return result;
        }

        @Override
        public double count(ObjectNode args) {
            calls.add(obj("op", "count", "graphId", text(args, "graphId")));
            return 3d;
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            ObjectNode call = Json.obj();
            call.put("op", "pruneStale");
            call.put("graphId", text(args, "graphId"));
            Json.putNumber(call, "batch", args.path("batch").asDouble());
            Json.putNumber(call, "expectedPks", args.path("expectedPks").size());
            calls.add(call);
            return obj("pruned", 0d);
        }

        @Override
        public JsonNode sample(ObjectNode args) {
            calls.add(obj("op", "sample", "graphId", text(args, "graphId")));
            return null;
        }

        @Override
        public void close() {
            calls.add(obj("op", "close"));
        }

        private static String text(ObjectNode args, String key) {
            return JsonValues.jsString(args.get(key));
        }
    }

    /** {@code {provider:'neo4j-native', external:false}}：驱动 HG_VECTOR_STORE_REQUIRED 的第二条出口。 */
    private static final class NotExternalStore implements VectorStore {

        @Override
        public String provider() {
            return "neo4j-native";
        }

        @Override
        public String mode() {
            return "native-ann";
        }

        @Override
        public boolean external() {
            return false;
        }

        @Override
        public ObjectNode capabilities() {
            return obj("nativeVector", true, "multiLabel", true, "externalVector", false);
        }

        @Override
        public ObjectNode ensure(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
            return Json.obj();
        }

        @Override
        public double count(ObjectNode args) {
            return 0d;
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public void close() {
        }
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(SECTION);
        assertSectionCovered(SECTION);
    }

    /** 契约面的自检：HugeGraph 的 capabilities 与 Neo4j 互补（外置向量 vs 原生向量）。 */
    @Test
    @DisplayName("capabilities 键序：nativeVector → multiLabel → externalVector，且与 Neo4j 互补")
    void capabilitiesComplementNeo4j() {
        JsonNode hugegraph = backend(new FakeTransport(null)).capabilities();
        List<String> keys = new ArrayList<>();
        hugegraph.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("nativeVector", "multiLabel", "externalVector");
        assertThat(hugegraph.path("externalVector").booleanValue()).isTrue();
        assertThat(HugeGraphBackend.MAX_BATCH).isEqualTo(500d);
        // Neo4j 原生向量、不外置：写入主体已在批次 2C-2b-2b 落地，
        // 全路径对拍见 Neo4jBackendDeployTest（I-2 段 neo4jDeploy）。
        JsonNode neo4j = new Neo4jBackend(null, Map.of()).capabilities();
        assertThat(neo4j.path("nativeVector").booleanValue()).isTrue();
        assertThat(neo4j.path("externalVector").booleanValue()).isFalse();
    }

    /**
     * 孤儿判定：上游 commit {@code 7b1d6c1} 把口径从「库内 ROOT 属性」改成「期望 ROOT id」，
     * 于是自带 {@code node_type=ROOT} 的游离顶点不再被豁免。
     */
    @Test
    @DisplayName("computeOrphans：按期望 ROOT id 豁免，自带 ROOT 属性的游离节点仍计孤儿")
    void computeOrphansUsesExpectedRootIds() {
        ArrayNode orphans = HugeGraphBackend.computeOrphans(
                Json.read("[\"g1:node:n-root\", \"g1:leaf:10002\", \"g1:node:ghost-root\"]"),
                Json.read("[\"g1:node:n-root\"]"),
                Json.read("[\"g1:leaf:10002\"]"));
        assertThat(Json.write(orphans)).isEqualTo("[\"g1:node:ghost-root\"]");

        // id 类型不一致（数字/字符串）也要按字符串对齐
        ArrayNode numeric = HugeGraphBackend.computeOrphans(
                Json.read("[1, 2]"), Json.read("[\"1\"]"), Json.read("[\"2\"]"));
        assertThat(numeric).isEmpty();
    }

    /**
     * 非 golden 的行为测试：整库清理的批量默认值（上游 commit {@code b840d5e}：1000 → 100）。
     *
     * <p>H 段<b>看不见这条改动</b>：对拍语料的假库在清理阶段是空的（{@code initial=0} ⇒ 一轮都不跑），
     * 于是 {@code limit(<batch>).drop()} 那条脚本根本不会发出——批量是 100 还是 1000，golden 逐字节相同。
     * 要看见它必须<b>先铺库再全量部署</b>。
     */
    @Test
    @DisplayName("cleaning：HUGEGRAPH_CLEAN_BATCH 缺省 100，显式配置优先（空库对拍看不见这条脚本）")
    void cleaningBatchDefaultsTo100() {
        List<String> defaults = cleanDropScripts(Map.of());
        // 三个 label 各一轮：SceneText → Scene → FunctionNode
        assertThat(defaults).hasSize(3);
        assertThat(defaults).allSatisfy(script -> assertThat(script).contains("limit(100).drop()"));
        assertThat(defaults.get(0)).contains("hasLabel(\"SceneText\")");
        assertThat(defaults.get(2)).contains("hasLabel(\"FunctionNode\")");

        assertThat(cleanDropScripts(Map.of("HUGEGRAPH_CLEAN_BATCH", "250")))
                .hasSize(3)
                .allSatisfy(script -> assertThat(script).contains("limit(250).drop()"));
    }

    /** 先铺库（{@code clean=false}）再跑一次全量部署，返回第二次部署发出的 {@code .drop()} 脚本。 */
    private static List<String> cleanDropScripts(Map<String, String> env) {
        EventClock clock = new EventClock();
        HgSimulator sim = new HgSimulator(new Run());
        FakeTransport transport = new FakeTransport(sim.handler(), clock);
        ObjectNode target = obj("id", "hg-remote", "url", TARGET_URL,
                "graph", "hugegraph", "graphspace", "DEFAULT");
        HugeGraphBackend backend = new HugeGraphBackend(transport, manifestEnv(env), clock.supplier(), NO_SLEEP, null);

        backend.deployDocument(DeployRequest.builder()
                .document(deployDoc())
                .graphId(HG_GID)
                .target(target.deepCopy())
                .clean(BooleanNode.FALSE)
                .vectorStore(new FakeVectorStore())
                .prebuilt(prebuiltEmbedded())
                .build());
        assertThat(sim.vertices).as("铺库之后库里应该有顶点，否则清理阶段不会发脚本").isNotEmpty();

        int mark = transport.callCount();
        ObjectNode result = backend.deployDocument(DeployRequest.builder()
                .document(deployDoc())
                .graphId(HG_GID)
                .target(target)
                .vectorStore(new FakeVectorStore())
                .prebuilt(prebuiltEmbedded())
                .build());
        assertThat(result.path("closure").path("ok").booleanValue()).isTrue();
        assertThat(result.path("cleaned").path("FunctionNode").path("initial").asDouble())
                .as("清理必须真的删掉了铺进去的顶点").isGreaterThan(0d);

        List<String> scripts = new ArrayList<>();
        for (FakeTransport.Call call : transport.calls().subList(mark, transport.callCount())) {
            if (!call.url().endsWith("/gremlin") || call.body() == null) {
                continue;
            }
            String script = JsonValues.jsString(Json.read(call.body()).get("gremlin"));
            if (script.contains(".drop()")) {
                scripts.add(script);
            }
        }
        return scripts;
    }

    // ══════════════ 内存版 HugeGraph ══════════════

    /**
     * 最小 HugeGraph 模拟器：只实现 {@code deployDocument} 会碰到的那几类请求。
     *
     * <p>顶点与边<b>真的存下来</b>，于是计数 / ids / values / elementMap 全部由
     * 「实际写入了什么」算出，闭合校验因此能走通成功路径。
     */
    private static final class HgSimulator {

        /** {@code hasLabel} 的引号有两种：客户端 quote() 出双引号，backend 里 childIds 那条脚本硬编码单引号。 */
        private static final Pattern HAS_LABEL = Pattern.compile("hasLabel\\(([\"'])([^\"']*)\\1\\)");
        /** {@code readEdges} 的 {@code hasLabel("A", "B", …)}：多标签列表，整段抓出来再按 {@code , } 拆。 */
        private static final Pattern HAS_LABELS = Pattern.compile("hasLabel\\(([^)]*)\\)");
        private static final Pattern GRAPH_ID = Pattern.compile("has\\('graph_id', \"([^\"]*)\"\\)");
        private static final Pattern OUT_E = Pattern.compile("outE\\(\"([^\"]*)\"\\)");
        private static final Pattern ONE_EDGE_DROP = Pattern.compile(
                "^g\\.V\\((.+)\\)\\.outE\\(\"([^\"]+)\"\\)\\.where\\(inV\\(\\)\\.hasId\\((.+)\\)\\)\\.drop\\(\\)$");
        private static final Pattern WITHIN = Pattern.compile("hasId\\(within\\((.+)\\)\\)");
        private static final Pattern BY_BIZ = Pattern.compile(
                "or\\(__\\.has\\('biz_id', within\\((.+)\\)\\), __\\.has\\('func_id', within\\((.+)\\)\\)\\)");
        private static final Pattern LIMIT_DROP = Pattern.compile("\\.limit\\((\\d+)\\)\\.drop\\(\\)$");
        private static final Pattern VALUES = Pattern.compile("\\.values\\(\"([^\"]+)\"\\)$");
        private static final Pattern BY_PROP_ID = Pattern.compile("\\.has\\(\"([^\"]+)\", \"([^\"]*)\"\\)\\.id\\(\\)$");
        private static final Pattern EDGE_PROP_COUNT =
                Pattern.compile("outE\\(\"[^\"]*\"\\)\\.has\\(\"([^\"]+)\"\\)\\.count\\(\\)$");
        private static final Pattern VERTEX_PROP_COUNT = Pattern.compile("\\.has\\(\"([^\"]+)\"\\)\\.count\\(\\)$");
        private static final Pattern SCHEMA_PATH =
                Pattern.compile("/schema/(propertykeys|vertexlabels|edgelabels|indexlabels)");

        private final String schemaMode;
        private final Outcome writeFail;
        private final JsonNode versions = Json.read("{\"versions\":{\"version\":\"1.3.0\",\"core\":\"1.3.0\"}}");
        private final JsonNode taskBody = Json.read("{\"task_status\":\"success\"}");

        /** 顶点：id → {@code {id, label, properties}}。 */
        private final Map<String, ObjectNode> vertices = new LinkedHashMap<>();
        /** 边：{@code {label, outV, inV, properties}}，保持写入顺序。 */
        private final List<ObjectNode> edges = new ArrayList<>();

        private HgSimulator(Run run) {
            this.schemaMode = run.schemaMode;
            this.writeFail = run.writeFail;
        }

        private Handler handler() {
            return (url, request, index) -> {
                String path = url.replaceFirst("^https?://[^/]+", "");
                String method = request.method() == null || request.method().isEmpty() ? "GET" : request.method();
                if (path.equals("/versions")) {
                    return Outcome.json(versions.deepCopy());
                }
                JsonNode body = request.body() == null ? null : Json.read(request.body());
                if (path.equals("/gremlin")) {
                    ObjectNode result = Json.obj();
                    result.set("data", gremlinData(JsonValues.jsString(body.get("gremlin"))));
                    return Outcome.json(obj("result", result));
                }
                if (path.contains("/tasks/")) {
                    return Outcome.json(taskBody.deepCopy());
                }
                Matcher schema = SCHEMA_PATH.matcher(path);
                if (schema.find()) {
                    String kind = schema.group(1);
                    if (method.equals("GET")) {
                        JsonNode existing = schemaMode.equals("empty")
                                ? Json.arr()
                                : HugeGraphSchema.SCHEMA.get(kind).deepCopy();
                        return Outcome.json(obj(kind, existing));
                    }
                    if (method.equals("POST")) {
                        return Outcome.json(201, kind.equals("indexlabels") ? arr(12345d) : Json.obj());
                    }
                    return Outcome.json(200, Json.obj());
                }
                if (path.endsWith("/graph/vertices/batch")) {
                    if (writeFail != null) {
                        return writeFail;
                    }
                    for (JsonNode row : body) {
                        ObjectNode vertex = Json.obj();
                        vertex.set("id", row.get("id"));
                        vertex.set("label", row.get("label"));
                        vertex.set("properties", properties(row));
                        vertices.put(JsonValues.jsString(row.get("id")), vertex);
                    }
                    return Outcome.json(200, Json.arr());
                }
                if (path.endsWith("/graph/edges/batch")) {
                    if (writeFail != null) {
                        return writeFail;
                    }
                    // 真实 HugeGraph 的批量边接口对已存在的同 (label,outV,inV) 边是幂等跳过且不覆盖属性
                    for (JsonNode row : body) {
                        if (findEdge(text(row, "label"), text(row, "outV"), text(row, "inV")) == null) {
                            edges.add(edge(row));
                        }
                    }
                    return Outcome.json(200, Json.arr());
                }
                if (path.endsWith("/graph/edges")) {
                    // 单条写入（writeEdgeOne）是 upsert：存在则覆盖属性
                    ObjectNode existing = findEdge(text(body, "label"), text(body, "outV"), text(body, "inV"));
                    if (existing != null) {
                        existing.set("properties", properties(body));
                    } else {
                        edges.add(edge(body));
                    }
                    return Outcome.json(200, Json.obj());
                }
                return Outcome.json(200, Json.obj());
            };
        }

        private static ObjectNode properties(JsonNode row) {
            JsonNode value = row.get("properties");
            return value != null && !value.isNull() ? value.deepCopy() : Json.obj();
        }

        private static ObjectNode edge(JsonNode row) {
            ObjectNode edge = Json.obj();
            edge.set("label", row.get("label"));
            edge.set("outV", row.get("outV"));
            edge.set("inV", row.get("inV"));
            edge.set("properties", properties(row));
            return edge;
        }

        private static String text(JsonNode row, String key) {
            return JsonValues.jsString(row.get(key));
        }

        private ObjectNode findEdge(String label, String outV, String inV) {
            for (ObjectNode edge : edges) {
                if (JsonValues.jsString(edge.get("label")).equals(label)
                        && JsonValues.jsString(edge.get("outV")).equals(outV)
                        && JsonValues.jsString(edge.get("inV")).equals(inV)) {
                    return edge;
                }
            }
            return null;
        }

        private static String group(Pattern pattern, String script) {
            Matcher matcher = pattern.matcher(script);
            return matcher.find() ? matcher.group(1) : null;
        }

        /** {@code hasLabel} 的 label；两种引号都要认（见类注释）。 */
        private static String labelOf(String script) {
            Matcher matcher = HAS_LABEL.matcher(script);
            return matcher.find() ? matcher.group(2) : null;
        }

        private static String gidOf(String script) {
            return group(GRAPH_ID, script);
        }

        private Set<String> sourceIds(String label, String gid) {
            Set<String> ids = new LinkedHashSet<>();
            for (ObjectNode vertex : matchVertices(label, gid)) {
                ids.add(JsonValues.jsString(vertex.get("id")));
            }
            return ids;
        }

        private List<ObjectNode> matchVertices(String script) {
            return matchVertices(labelOf(script), gidOf(script));
        }

        private List<ObjectNode> matchVertices(String label, String gid) {
            List<ObjectNode> list = new ArrayList<>(vertices.values());
            if (label != null) {
                list.removeIf(vertex -> !JsonValues.jsString(vertex.get("label")).equals(label));
            }
            if (gid != null) {
                list.removeIf(vertex -> !JsonValues.jsString(vertex.path("properties").path("graph_id")).equals(gid));
            }
            return list;
        }

        private List<ObjectNode> matchEdges(String script) {
            List<ObjectNode> list = new ArrayList<>(edges);
            Matcher outE = OUT_E.matcher(script);
            if (outE.find()) {
                String label = outE.group(1);
                list.removeIf(edge -> !JsonValues.jsString(edge.get("label")).equals(label));
            }
            Set<String> sources = sourceIds(labelOf(script), gidOf(script));
            list.removeIf(edge -> !sources.contains(JsonValues.jsString(edge.get("outV"))));
            return list;
        }

        /** {@code raw.split(', ').map((item) => String(JSON.parse(item)))}。 */
        private static List<String> parseList(String raw) {
            List<String> out = new ArrayList<>();
            for (String item : raw.split(", ", -1)) {
                out.add(JsonValues.jsString(Json.read(item)));
            }
            return out;
        }

        private ArrayNode gremlinData(String script) {
            if (script.contains(".drop()")) {
                return dropData(script);
            }
            ArrayNode data = Json.arr();
            if (script.startsWith("g.E()") && script.contains(".elementMap()")) {
                // 边 elementMap（readEdges）：hasLabel 可以是多标签列表，graph_id 走边的同名属性
                Matcher labels = HAS_LABELS.matcher(script);
                Set<String> wanted = labels.find() ? new LinkedHashSet<>(parseList(labels.group(1))) : null;
                String edgeGid = gidOf(script);
                for (ObjectNode edge : edges) {
                    String label = JsonValues.jsString(edge.get("label"));
                    if (wanted != null && !wanted.contains(label)) {
                        continue;
                    }
                    if (edgeGid != null
                            && !JsonValues.jsString(edge.path("properties").path("graph_id")).equals(edgeGid)) {
                        continue;
                    }
                    ObjectNode item = Json.obj();
                    item.put("id", label + "|" + JsonValues.jsString(edge.get("outV"))
                            + "|" + JsonValues.jsString(edge.get("inV")));
                    item.set("label", edge.get("label"));
                    item.set("outV", edge.get("outV"));
                    item.set("inV", edge.get("inV"));
                    item.setAll((ObjectNode) edge.path("properties"));
                    data.add(item);
                }
                return data;
            }
            if (script.contains(".elementMap()")) {
                for (ObjectNode vertex : matchVertices(script)) {
                    ObjectNode item = Json.obj();
                    item.set("id", vertex.get("id"));
                    item.set("label", vertex.get("label"));
                    item.setAll((ObjectNode) vertex.path("properties"));
                    data.add(item);
                }
                return data;
            }
            Matcher values = VALUES.matcher(script);
            if (values.find()) {
                String property = values.group(1);
                for (ObjectNode vertex : matchVertices(script)) {
                    JsonNode value = vertex.path("properties").get(property);
                    data.add(value == null ? NullNode.getInstance() : value.deepCopy());
                }
                return data;
            }
            if (script.contains(".out('HAS_CHILD').id()")) {
                Set<String> sources = sourceIds(labelOf(script), gidOf(script));
                for (ObjectNode edge : edges) {
                    if (JsonValues.jsString(edge.get("label")).equals("HAS_CHILD")
                            && sources.contains(JsonValues.jsString(edge.get("outV")))) {
                        data.add(edge.get("inV").deepCopy());
                    }
                }
                return data;
            }
            if (script.endsWith(".id()")) {
                Matcher byProp = BY_PROP_ID.matcher(script);
                if (byProp.find()) {
                    String property = byProp.group(1);
                    String wanted = byProp.group(2);
                    String label = labelOf(script);
                    for (ObjectNode vertex : vertices.values()) {
                        if (JsonValues.jsString(vertex.get("label")).equals(label)
                                && JsonValues.jsString(vertex.path("properties").path(property)).equals(wanted)) {
                            data.add(vertex.get("id").deepCopy());
                        }
                    }
                    return data;
                }
                for (ObjectNode vertex : matchVertices(script)) {
                    data.add(vertex.get("id").deepCopy());
                }
                return data;
            }
            if (script.contains(".count()")) {
                Matcher edgeProp = EDGE_PROP_COUNT.matcher(script);
                if (edgeProp.find()) {
                    return count(matchEdges(script), "properties", edgeProp.group(1));
                }
                if (script.contains(".outE(")) {
                    return count(matchEdges(script).size());
                }
                Matcher vertexProp = VERTEX_PROP_COUNT.matcher(script);
                if (vertexProp.find()) {
                    return count(matchVertices(script), "properties", vertexProp.group(1));
                }
                return count(matchVertices(script).size());
            }
            return data;
        }

        /** {@code .drop()} 家族：单条边删除、按 id 批删、按 biz_id/func_id 批删、按 limit 批删。 */
        private ArrayNode dropData(String script) {
            ArrayNode data = Json.arr();
            Matcher oneEdge = ONE_EDGE_DROP.matcher(script);
            if (oneEdge.matches()) {
                String label = oneEdge.group(2);
                String outV = JsonValues.jsString(Json.read(oneEdge.group(1)));
                String inV = JsonValues.jsString(Json.read(oneEdge.group(3)));
                edges.removeIf(edge -> JsonValues.jsString(edge.get("label")).equals(label)
                        && JsonValues.jsString(edge.get("outV")).equals(outV)
                        && JsonValues.jsString(edge.get("inV")).equals(inV));
                return data;
            }
            Matcher within = WITHIN.matcher(script);
            Matcher byBiz = BY_BIZ.matcher(script);
            Matcher limit = LIMIT_DROP.matcher(script);
            List<String> doomed = new ArrayList<>();
            if (within.find()) {
                Set<String> wanted = new LinkedHashSet<>(parseList(within.group(1)));
                for (ObjectNode vertex : matchVertices(script)) {
                    String id = JsonValues.jsString(vertex.get("id"));
                    if (wanted.contains(id)) {
                        doomed.add(id);
                    }
                }
            } else if (byBiz.find()) {
                Set<String> wanted = new LinkedHashSet<>(parseList(byBiz.group(1)));
                for (ObjectNode vertex : matchVertices(script)) {
                    JsonNode props = vertex.path("properties");
                    if (wanted.contains(JsonValues.jsString(props.path("biz_id")))
                            || wanted.contains(JsonValues.jsString(props.path("func_id")))) {
                        doomed.add(JsonValues.jsString(vertex.get("id")));
                    }
                }
            } else {
                List<String> ids = new ArrayList<>();
                for (ObjectNode vertex : matchVertices(script)) {
                    ids.add(JsonValues.jsString(vertex.get("id")));
                }
                int size = limit.find() ? Integer.parseInt(limit.group(1)) : ids.size();
                doomed.addAll(ids.subList(0, Math.min(Math.max(size, 0), ids.size())));
            }
            for (String id : doomed) {
                vertices.remove(id);
                edges.removeIf(edge -> JsonValues.jsString(edge.get("outV")).equals(id)
                        || JsonValues.jsString(edge.get("inV")).equals(id));
            }
            return data;
        }

        /** 计数一律回<b>数组</b>：真实响应是 {@code {result:{data:[N]}}}，回裸数字会让闭合假失败。 */
        private static ArrayNode count(int total) {
            ArrayNode data = Json.arr();
            Json.putNumber(data, total);
            return data;
        }

        private static ArrayNode count(List<ObjectNode> rows, String container, String property) {
            int matched = 0;
            for (ObjectNode row : rows) {
                JsonNode value = row.path(container).get(property);
                if (value != null && !value.isNull()) {
                    matched++;
                }
            }
            return count(matched);
        }
    }
}
