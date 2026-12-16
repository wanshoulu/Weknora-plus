package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployRequest;
import com.graphbuilder.core.backend.GraphBackend;
import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.source.SceneMaterials;
import com.graphbuilder.core.vector.VectorStores;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增量编排的回归（对应 Node 的 {@code tests/graph-deploy-incremental.test.js}）。
 *
 * <p>线上故障复盘：增量部署时 diff 拿不到 {@code targetMaterials}，{@code vectors.added/changed}
 * 恒为空，后端据此把所有 SceneText 过滤成「无需写入」→ 场景建出来了、文本一条没写，
 * 闭合校验报 {@code SceneText=1665/24492}、{@code 空场景=1925}、{@code Scene=2208/1925}。
 * 修复口径是「目标素材在 diff 之前收集一次、diff 与向量化共用」，本类钉住这条编排顺序，
 * 以及服务器基线素材/来源的透传。
 */
@DisplayName("graph-deployer：增量模式的目标素材收集与基线透传")
class GraphDeployerIncrementalTest {

    @Test
    @DisplayName("增量 diff：目标素材必须先于 diff 收集，新增功能的素材才能进 added")
    void collectsTargetMaterialsBeforeDiff(@TempDir Path workDir) {
        ObjectNode target = docOf(
                leaf("F001", "查询卡号", List.of("查卡号", "卡号是多少")),
                leaf("F002", "查询余额", List.of("查余额", "余额怎么查")));
        ObjectNode base = docOf(leaf("F001", "查询卡号", List.of("查卡号", "卡号是多少")));
        // 基线素材按服务端还原口径提供（与目标侧同 pk）
        ArrayNode baseMaterials = (ArrayNode) SceneMaterials.collectSceneMaterials(base).get("materials");
        // 3 条素材（标题+描述 1 条 + 2 条别名）；召回词组不参与向量化
        assertThat(baseMaterials).hasSize(3);

        CapturingBackend backend = new CapturingBackend();
        GraphDeployer deployer = deployer(workDir, backend);

        ObjectNode opts = Json.obj();
        opts.set("document", target);
        opts.put("graphId", "g-inc");
        ObjectNode targetEntry = Json.obj();
        targetEntry.put("id", "t1");
        targetEntry.put("backend", "fake-inc");
        targetEntry.put("uri", "bolt://fake");
        opts.set("targets", arr(targetEntry));
        opts.put("mode", "incremental");
        ObjectNode baseDocuments = Json.obj();
        baseDocuments.set("t1", base);
        opts.set("baseDocuments", baseDocuments);
        ObjectNode baseMaterialsByTarget = Json.obj();
        baseMaterialsByTarget.set("t1", baseMaterials);
        opts.set("baseMaterialsByTarget", baseMaterialsByTarget);
        ObjectNode baseSources = Json.obj();
        baseSources.put("t1", "server");
        opts.set("baseSources", baseSources);
        ObjectNode steps = Json.obj();
        steps.put("vectors", true);
        steps.put("tree", true);
        opts.set("steps", steps);

        ObjectNode result = deployer.deployGraph(opts, event -> {
        });

        assertThat(result.path("failed").asBoolean()).isFalse();
        DeployRequest request = backend.captured;
        assertThat(request).isNotNull();
        JsonNode diff = request.diff();
        // 关键断言：目标侧新增的 3 条素材必须被判成 added，否则后端会一条 SceneText 都不写
        assertThat(diff.path("summary").path("vectors").path("total").asInt()).isEqualTo(6);
        assertThat(diff.path("summary").path("vectors").path("added").asInt()).isEqualTo(3);
        assertThat(diff.path("summary").path("vectors").path("unchanged").asInt()).isEqualTo(3);
        assertThat(diff.path("vectors").path("removed")).isEmpty();
        assertThat(diff.path("baselineSource").asText()).isEqualTo("server");
        // 收集一次、两处复用：向量化拿到的条数与 diff 的全集一致
        assertThat(request.prebuilt().path("vectorRows")).hasSize(6);
    }

    @Test
    @DisplayName("增量：文档没有可向量化素材时在 diff 之前就报错，不会白跑一趟基线比对")
    void rejectsDocumentWithoutMaterialsBeforeDiff(@TempDir Path workDir) {
        CapturingBackend backend = new CapturingBackend();
        GraphDeployer deployer = deployer(workDir, backend);

        ObjectNode opts = Json.obj();
        opts.set("document", docOf(bareLeaf("F001")));
        opts.put("graphId", "g-inc");
        ObjectNode targetEntry = Json.obj();
        targetEntry.put("id", "t1");
        targetEntry.put("backend", "fake-inc");
        targetEntry.put("uri", "bolt://fake");
        opts.set("targets", arr(targetEntry));
        opts.put("mode", "incremental");
        ObjectNode baseDocuments = Json.obj();
        baseDocuments.set("t1", docOf(bareLeaf("F001")));
        opts.set("baseDocuments", baseDocuments);

        assertThat(catchMessage(() -> deployer.deployGraph(opts, event -> {
        }))).contains("该文档没有可向量化的场景素材");
        assertThat(backend.captured).isNull();
    }

    // ── 夹具 ──────────────────────────────────────────────────────────────────

    private static GraphDeployer deployer(Path workDir, GraphBackend backend) {
        HttpTransport transport = request -> {
            throw new AssertionError("增量回归夹具不应发起真实 HTTP 请求: " + request.url());
        };
        Map<String, String> env = Map.of();
        GraphBackends backends = new GraphBackends(transport, env);
        backends.registerBackend("fake-inc", backend);
        VectorStores vectorStores = new VectorStores(transport, env);
        // 桩向量化：每条文本回一个二维向量，绝不出网
        return new GraphDeployer(workDir.resolve("data"), backends, vectorStores,
                (texts, progress) -> {
                    ArrayNode vectors = Json.arr();
                    for (int index = 0; index < texts.size(); index += 1) {
                        vectors.add(Json.read("[0.1,0.2]"));
                    }
                    return vectors;
                }, null);
    }

    private static String catchMessage(Runnable body) {
        try {
            body.run();
        } catch (RuntimeException failure) {
            return failure.getMessage() == null ? String.valueOf(failure) : failure.getMessage();
        }
        throw new AssertionError("应当抛错但没有");
    }

    /** 一个带单场景的 LEAF 节点；funcId 决定节点业务键。 */
    private static ObjectNode leaf(String funcId, String title, List<String> aliases) {
        ObjectNode retrievalProfile = Json.obj();
        ArrayNode aliasArray = Json.arr();
        aliases.forEach(aliasArray::add);
        retrievalProfile.set("aliases", aliasArray);
        ArrayNode recallTermSets = Json.arr();
        recallTermSets.add(title + "词组");
        retrievalProfile.set("recallTermSets", recallTermSets);
        ObjectNode semanticDefinition = Json.obj();
        semanticDefinition.put("userGoal", title);
        semanticDefinition.put("description", title + "说明");
        ObjectNode scene = Json.obj();
        scene.put("scene_type", "QUERY");
        scene.set("semantic_definition", semanticDefinition);
        scene.set("retrieval_profile", retrievalProfile);

        ObjectNode node = Json.obj();
        node.put("id", "LEAF:" + funcId);
        node.put("type", "LEAF");
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", funcId);
        properties.put("menu", "账户管理");
        // scenes 在文档里是 JSON 字符串（与线上还原口径一致）
        properties.put("scenes", Json.stringify(arr(scene)));
        node.set("properties", properties);
        return node;
    }

    /** 没有 scenes 的 LEAF：用于「无素材直接抛」这条。 */
    private static ObjectNode bareLeaf(String funcId) {
        ObjectNode node = Json.obj();
        node.put("id", "LEAF:" + funcId);
        node.put("type", "LEAF");
        ObjectNode properties = Json.obj();
        properties.put("title", "t-" + funcId);
        properties.put("func_id", funcId);
        node.set("properties", properties);
        return node;
    }

    private static ArrayNode arr(JsonNode... items) {
        ArrayNode array = Json.arr();
        for (JsonNode item : items) {
            array.add(item);
        }
        return array;
    }

    private static ObjectNode docOf(ObjectNode... nodes) {
        ObjectNode document = Json.obj();
        ArrayNode nodeArray = Json.arr();
        for (ObjectNode node : nodes) {
            nodeArray.add(node);
        }
        document.set("nodes", nodeArray);
        document.set("edges", Json.arr());
        return document;
    }

    /** 假后端：只把 {@link DeployRequest} 记下来，回一个最小 summary。 */
    private static final class CapturingBackend implements GraphBackend {

        private DeployRequest captured;

        @Override
        public String id() {
            return "fake-inc";
        }

        @Override
        public ObjectNode capabilities() {
            ObjectNode capabilities = Json.obj();
            capabilities.put("nativeVector", true);
            capabilities.put("multiLabel", true);
            capabilities.put("externalVector", false);
            return capabilities;
        }

        @Override
        public ObjectNode deployDocument(DeployRequest request) {
            captured = request;
            ObjectNode summary = Json.obj();
            summary.put("targetId", JsonValues.jsString(request.target().get("id")));
            summary.put("backend", "fake-inc");
            Json.putNumber(summary, "durationMs", 1);
            request.onProgress().onProgress("done", Json.obj());
            return summary;
        }
    }
}
