package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.deploy.GraphDeployDiff;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.MilvusStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增量闭合加固的单元回归（移植自 Node {@code tests/incremental-closure-hardening.test.js}，
 * 上游 commit {@code f07499e}；「场景锚定边不参与基线边数统计」一条来自 {@code e8b640e}）。
 *
 * <p>上游把这套新增能力（内容摘要、期望/实际哈希、部署清单、向量闭合）的覆盖<b>全部</b>放在这个
 * 独立文件里，而不是塞进两个后端的部署对拍——因为部署对拍的假 driver 不认识新增的分页回读语句，
 * 走不到「哈希一致」这条路径。Java 侧沿用同一分工：
 * <ul>
 *   <li>本类钉<b>因果</b>：归一化口径、字段白名单、清单门禁三态、哈希差异定位、灰度档位；</li>
 *   <li>{@code Neo4jBackendDeployTest} / {@code HugeGraphBackendTest} 钉<b>字节形态</b>。</li>
 * </ul>
 *
 * <p>两处刻意的形态差异（语义不变）：
 * <ul>
 *   <li>Node 的 {@code Map<id,…>} 在 Java 一律是 {@link ObjectNode}（插入序即迭代序）；</li>
 *   <li>Node 把 {@code hashes/hashRecords/hashDigests/idSets/propKeys} 直接挂在 {@code actual} 上，
 *       Java 走 {@link DeployClosure.ActualSide} 旁路（{@code evaluateClosure} 返回前反正要删掉它们）。</li>
 * </ul>
 */
@DisplayName("增量闭合加固：内容摘要 / 部署清单 / 向量闭合")
class IncrementalClosureHardeningTest {

    /** {@code material(overrides)} 的基线；键序即 Node 的对象字面量序。 */
    private static final String MATERIAL_BASE = """
            { "leafKey": "1001", "leafTitle": "转账", "menu": "首页/转账",
              "sceneType": "leaf", "sceneIndex": 0, "kind": "query", "text": "怎么转账" }
            """;

    /** {@code vectorRow(overrides)} 的基线。 */
    private static final String VECTOR_ROW_BASE = """
            { "textId": "1001:st:0:0", "sceneId": "g:scene:1001:0", "leafRef": "leaf:1",
              "sceneType": "leaf", "kind": "query", "text": "怎么转账", "leafTitle": "转账",
              "menu": "首页/转账", "embedding": [1, 0, 0] }
            """;

    /** {@code SCENE_META_PROPS[0]}：场景元数据里的第一个扁平属性。 */
    private static final String META_PROP = PropertyRegistry.SCENE_META_PROPS.get(0);

    // ── 夹具 ──

    /** {@code Object.assign(base, overrides)}：新键追加在末尾，已有键保持原位。 */
    private static ObjectNode material(String overrides) {
        ObjectNode base = Json.readObject(MATERIAL_BASE);
        if (overrides != null && !overrides.isBlank()) {
            base.setAll(Json.readObject(overrides));
        }
        return base;
    }

    private static ObjectNode vectorRow(String overrides) {
        ObjectNode base = Json.readObject(VECTOR_ROW_BASE);
        if (overrides != null && !overrides.isBlank()) {
            base.setAll(Json.readObject(overrides));
        }
        return base;
    }

    /** 当前向量化状态：Node 的 {@code embeddingStatus()} 读环境变量，这里直接给一份等价形状。 */
    private static ObjectNode embeddingStatus() {
        ObjectNode status = Json.obj();
        status.put("enabled", true);
        status.put("provider", "siliconflow");
        status.put("model", "Qwen/Qwen3-Embedding-4B");
        Json.putNumber(status, "dim", 1024);
        status.put("apiStyle", "openai");
        return status;
    }

    private static ObjectNode validManifest(String graphId, String targetId, JsonNode embedding, String counts) {
        return DeployManifest.buildManifest(new DeployManifest.BuildSpec(
                DeployManifest.manifestKey(graphId, targetId), graphId, targetId,
                embedding, Json.read(counts), null, null));
    }

    /**
     * 一棵最小功能树 + 一条向量行 + 一行场景。
     *
     * <p>{@code tree} 的形状就是 {@code TreeRows.TreeResult#toJson()} 的产物，
     * 因此可以直接喂给 {@code buildExpectedHashes} / {@code buildExpectedClosure}。
     */
    private static ObjectNode hashFixture() {
        ObjectNode fixture = Json.obj();
        fixture.put("sceneId", "g:scene:1001:0");
        fixture.put("textId", "1001:st:0:0");

        ArrayNode vectorRows = Json.arr();
        vectorRows.add(Json.readObject("""
                { "textId": "1001:st:0:0", "sceneId": "g:scene:1001:0", "leafRef": "leaf:1",
                  "leafId": "leaf:1", "leafKey": "1001", "sceneType": "leaf", "sceneIndex": 0,
                  "kind": "query", "text": "怎么转账", "sceneRef": "g:scene:1001:0", "leafTitle": "转账" }
                """));
        fixture.set("vectorRows", vectorRows);

        ArrayNode sceneRows = Json.arr();
        ObjectNode sceneRow = Json.readObject("""
                { "sceneId": "g:scene:1001:0", "leafKey": "1001", "sceneIndex": 0,
                  "docNodeId": "n1", "sceneType": "leaf", "title": "转账", "props": {} }
                """);
        ((ObjectNode) sceneRow.get("props")).put(META_PROP, "元数据值");
        sceneRows.add(sceneRow);
        fixture.set("sceneRows", sceneRows);

        ObjectNode tree = Json.obj();
        tree.set("byType", Json.readObject("""
                { "ROOT": 1, "DOMAIN": 0, "CATEGORY": 0, "LEAF": 1 }
                """));
        tree.set("treeRows", Json.read("""
                [{ "cypherId": "g:node:root", "type": "ROOT", "name": "根", "node_role": "",
                   "func_id": "", "menu": "", "scope_in": [], "navigation_terms": [], "description": "" }]
                """));
        tree.set("leafRows", Json.read("""
                [{ "cypherId": "leaf:1", "title": "转账", "name": "转账", "node_role": "leaf",
                   "func_id": "1001", "menu": "首页/转账", "scope_in": ["账户"],
                   "navigation_terms": [], "description": "转账功能" }]
                """));
        tree.set("edgeRows", Json.read("""
                [{ "srcId": "g:node:root", "dstId": "leaf:1" }]
                """));
        tree.set("relationRows", Json.read("""
                [{ "type": "same_as", "srcId": "leaf:1", "dstId": "leaf:1",
                   "props": { "confusable_note": "同义" } }]
                """));
        tree.set("edgeProps", Json.readObject("{ \"confusable_note\": 1 }"));
        tree.set("edgeFieldKeys", Json.read("[\"confusable_note\"]"));
        tree.set("cypherIdByDocId", Json.readObject("{ \"n1\": \"leaf:1\" }"));
        fixture.set("tree", tree);
        return fixture;
    }

    /** Neo4j 侧「库里读回来」的行：字段名用 Neo4j 的真实列名（{@code type} 而不是 {@code node_type}）。 */
    private static ObjectNode neo4jActualRows(ObjectNode fixture) {
        JsonNode tree = fixture.get("tree");
        JsonNode leaf = tree.path("leafRows").get(0);
        JsonNode root = tree.path("treeRows").get(0);
        JsonNode vectorRows = fixture.get("vectorRows");
        JsonNode sceneRows = fixture.get("sceneRows");

        ObjectNode rows = Json.obj();
        ArrayNode nodes = Json.arr();
        ObjectNode rootNode = Json.obj();
        rootNode.put("id", root.path("cypherId").asText());
        rootNode.put("name", root.path("name").asText());
        rootNode.put("title", root.path("name").asText());
        rootNode.put("type", "ROOT");
        rootNode.put("node_role", "");
        rootNode.put("func_id", "");
        rootNode.put("menu", "");
        rootNode.set("scope_in", Json.arr());
        rootNode.set("navigation_terms", Json.arr());
        rootNode.put("description", "");
        nodes.add(rootNode);

        ObjectNode leafNode = Json.obj();
        leafNode.put("id", leaf.path("cypherId").asText());
        leafNode.put("name", leaf.path("name").asText());
        leafNode.put("title", leaf.path("title").asText());
        leafNode.put("type", "LEAF");
        leafNode.put("node_role", leaf.path("node_role").asText());
        leafNode.put("func_id", leaf.path("func_id").asText());
        leafNode.put("menu", leaf.path("menu").asText());
        leafNode.set("scope_in", leaf.path("scope_in").deepCopy());
        leafNode.set("navigation_terms", Json.arr());
        leafNode.put("description", leaf.path("description").asText());
        nodes.add(leafNode);
        rows.set("nodes", nodes);

        ObjectNode scene = Json.obj();
        scene.put("id", sceneRows.get(0).path("sceneId").asText());
        scene.put("scene_type", "leaf");
        Json.putNumber(scene, "scene_index", 0d);
        scene.put("leaf_ref", vectorRows.get(0).path("leafRef").asText());
        scene.put("leaf_key", "1001");
        scene.put("title", "转账");
        scene.put(META_PROP, "元数据值");
        ArrayNode scenes = Json.arr();
        scenes.add(scene);
        rows.set("scenes", scenes);

        ObjectNode text = Json.obj();
        text.put("id", vectorRows.get(0).path("textId").asText());
        text.put("text", "怎么转账");
        text.put("text_kind", "query");
        text.put("scene_ref", vectorRows.get(0).path("sceneId").asText());
        text.put("leaf_ref", vectorRows.get(0).path("leafRef").asText());
        text.put("title", "转账");
        ArrayNode texts = Json.arr();
        texts.add(text);
        rows.set("texts", texts);

        rows.set("edges", Json.read("""
                [{ "key": "HAS_CHILD::g:node:root::leaf:1", "props": {} },
                 { "key": "SAME_AS::leaf:1::leaf:1", "props": { "confusable_note": "同义" } }]
                """));
        return rows;
    }

    // ── P0：内容摘要 ──

    @Test
    @DisplayName("content-hash：类型差异与键顺序不影响哈希")
    void contentHashIgnoresTypeAndKeyOrder() {
        assertThat(ContentHash.normalize(Json.read("3"))).isEqualTo("3");
        assertThat(ContentHash.normalize(Json.read("\"3\""))).isEqualTo("3");
        assertThat(ContentHash.normalize(Json.read("true"))).isEqualTo("true");
        assertThat(ContentHash.normalize(NullNode.getInstance())).isEmpty();
        assertThat(ContentHash.normalize(Json.arr())).isEmpty();
        assertThat(ContentHash.normalize(Json.obj())).isEmpty();
        assertThat(ContentHash.recordHash(Json.readObject("{ \"a\": 1, \"b\": \"x\" }")))
                .isEqualTo(ContentHash.recordHash(Json.readObject("{ \"b\": \"x\", \"a\": 1 }")));
        // Node 侧还断言 digestOf(对象) === digestOf(Map)：Java 只有 ObjectNode 一种形态，
        // 等价命题是「键序不同的两份摘要表给出同一个聚合摘要」。
        assertThat(ContentHash.digestOf(Json.readObject("{ \"b\": \"h2\", \"a\": \"h1\" }")))
                .isEqualTo(ContentHash.digestOf(Json.readObject("{ \"a\": \"h1\", \"b\": \"h2\" }")));
    }

    @Test
    @DisplayName("content-hash：compareHashes 给出缺失/多余/不一致")
    void compareHashesReportsMissingExtraMismatched() {
        ContentHash.Comparison result = ContentHash.compareHashes(
                Json.readObject("{ \"a\": \"1\", \"b\": \"2\" }"),
                Json.readObject("{ \"b\": \"3\", \"c\": \"4\" }"));
        assertThat(texts(result.missing())).containsExactly("a");
        assertThat(texts(result.extra())).containsExactly("c");
        assertThat(texts(result.mismatched())).containsExactly("b");
        assertThat(result.ok()).isFalse();
    }

    @Test
    @DisplayName("property-registry：hashFields 排除结构键/向量，并把 node_type 统一成 type")
    void hashFieldsExcludeStructuralKeysAndEmbedding() {
        List<String> neo4j = PropertyRegistry.hashFields("neo4j", "FunctionNode");
        List<String> hugeGraph = PropertyRegistry.hashFields("hugegraph", "FunctionNode");
        for (List<String> list : List.of(neo4j, hugeGraph)) {
            assertThat(list).contains("type");
            assertThat(list).doesNotContain("id", "biz_id", "graph_id");
            assertThat(list.stream().filter("type"::equals).count()).isEqualTo(1);
        }
        assertThat(neo4j).doesNotContain("node_type");
        assertThat(hugeGraph).doesNotContain("node_type");
        // SceneText 的 embedding 体积大、单独抽样校验，不进内容哈希
        assertThat(PropertyRegistry.hashFields("neo4j", "SceneText")).doesNotContain("embedding");
    }

    // ── P0：向量四态与 pendingKeys ──

    @Test
    @DisplayName("diff：区分改文案 / 改元数据 / 未变，并给出 pendingKeys")
    void diffSeparatesTextChangedMetaChangedAndUnchanged() {
        ArrayNode base = Json.arr();
        base.add(material(null));                                        // 不变
        base.add(material("{ \"text\": \"旧文案\" }"));                   // 改文案
        base.add(material("{ \"leafTitle\": \"旧标题\" }"));              // 改元数据
        base.add(material("{ \"kind\": \"reply\", \"text\": \"将被删除\" }")); // 删除
        ArrayNode target = Json.arr();
        target.add(material(null));                                        // 不变
        target.add(material("{ \"text\": \"新文案\" }"));                   // 改文案
        target.add(material("{ \"leafTitle\": \"新标题\" }"));              // 改元数据
        target.add(material("{ \"kind\": \"reply\", \"text\": \"新增\", \"sceneIndex\": 1 }")); // 新增

        ObjectNode diff = GraphDeployDiff.diffDocuments(emptyDocument(), emptyDocument(),
                new GraphDeployDiff.Options(base, target, null, null, List.of()));

        assertThat(diff.path("vectors").path("textChanged")).hasSize(1);
        assertThat(diff.path("vectors").path("metaChanged")).hasSize(1);
        assertThat(diff.path("vectors").path("unchanged")).hasSize(1);
        assertThat(diff.path("summary").path("vectors").path("needEmbedding").asInt()).isEqualTo(2);
        assertThat(diff.path("summary").path("vectors").path("rewriteAll").asBoolean()).isFalse();
        assertThat(diff.path("vectors").path("pendingKeys")).hasSize(3);
        assertThat(GraphDeployDiff.pendingVectorKeys(diff)).hasSize(3);
        // 反解口径：pendingKeys 的元素能还原成 materialKey
        for (JsonNode key : diff.path("vectors").path("pendingKeys")) {
            String textId = "x:st:" + JsonValues.jsString(key).replace('#', ':');
            assertThat(GraphDeployDiff.materialKeyFromTextId(textId)).isNotNull();
        }
    }

    @Test
    @DisplayName("diff：rewriteAll 时 pendingVectorKeys 返回 null（全量写）")
    void pendingVectorKeysIsNullWhenRewriteAll() {
        ArrayNode materials = Json.arr();
        materials.add(material(null));
        ObjectNode diff = GraphDeployDiff.diffDocuments(emptyDocument(), emptyDocument(),
                new GraphDeployDiff.Options(materials, materials.deepCopy(), null, null, List.of()));
        ((ObjectNode) diff.get("vectors")).put("rewriteAll", true);
        assertThat(GraphDeployDiff.pendingVectorKeys(diff)).isNull();
    }

    private static ObjectNode emptyDocument() {
        return Json.readObject("{ \"nodes\": [], \"edges\": [] }");
    }

    // ── P0：部署清单 ──

    @Test
    @DisplayName("manifest：指纹/解析/数量校验")
    void manifestFingerprintParseAndVersionCheck() {
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
        assertThat(fingerprint.path("key").asText()).isNotEmpty();
        assertThat(fingerprint.path("model").asText()).isNotEmpty();

        ObjectNode manifest = validManifest("g1", "hg-remote", fingerprint,
                "{ \"nodes\": 10, \"edges\": 9, \"scenes\": 5, \"sceneTexts\": 30 }");
        assertThat(DeployManifest.parseManifest(manifest, manifest.get("key").asText()).ok()).isTrue();

        ObjectNode bumped = manifest.deepCopy();
        Json.putNumber(bumped, "schemaVersion", 99d);
        assertThat(DeployManifest.parseManifest(bumped, bumped.get("key").asText()).ok()).isFalse();
        assertThat(DeployManifest.parseManifest(manifest, "other::key").ok()).isFalse();
    }

    @Test
    @DisplayName("manifest：读取缺失 → 确定性全量重写；指纹变化 → 全量重写；一致 → 增量")
    void decideVectorRewriteThreeStates() {
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());

        DeployManifest.Decision missing = DeployManifest.decideVectorRewrite(
                new DeployManifest.ReadResult(null, "missing", "manifest_missing", null, null, false), fingerprint);
        assertThat(missing.toJson()).isEqualTo(Json.readObject("""
                { "rewriteAll": true, "reason": "manifest_missing" }
                """));

        ObjectNode changed = fingerprint.deepCopy();
        changed.put("key", "deadbeefdeadbeef");
        ObjectNode changedManifest = Json.obj();
        changedManifest.set("embedding", changed);
        assertThat(DeployManifest.decideVectorRewrite(readOf(changedManifest), fingerprint).toJson())
                .isEqualTo(Json.readObject("{ \"rewriteAll\": true, \"reason\": \"embedding_changed\" }"));

        ObjectNode sameManifest = Json.obj();
        sameManifest.set("embedding", fingerprint.deepCopy());
        assertThat(DeployManifest.decideVectorRewrite(readOf(sameManifest), fingerprint).toJson())
                .isEqualTo(Json.readObject("{ \"rewriteAll\": false, \"reason\": null }"));
    }

    private static DeployManifest.ReadResult readOf(ObjectNode manifest) {
        return new DeployManifest.ReadResult(manifest, "graph", null, null, null, false);
    }

    @Test
    @DisplayName("manifest：基线数量与上次成功部署不符时不可信")
    void baselineSaneRejectsCountMismatch() {
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
        ObjectNode manifest = validManifest("g1", "remote", fingerprint,
                "{ \"nodes\": 2, \"edges\": 2, \"scenes\": 1, \"sceneTexts\": 3 }");

        DeployManifest.Gate ok = DeployManifest.baselineSane(baselineOf("""
                { "vertices": [1, 2],
                  "edges": [{ "label": "HAS_CHILD" }, { "label": "SAME_AS" }],
                  "scenes": [1], "sceneTexts": [1, 2, 3] }
                """), manifest, "g1");
        assertThat(ok.ok()).isTrue();

        DeployManifest.Gate bad = DeployManifest.baselineSane(baselineOf("""
                { "vertices": [1],
                  "edges": [{ "label": "HAS_CHILD" }, { "label": "SAME_AS" }],
                  "scenes": [1], "sceneTexts": [1, 2, 3] }
                """), manifest, "g1");
        assertThat(bad.ok()).isFalse();
        assertThat(bad.reason()).contains("baseline_count_mismatch");
    }

    @Test
    @DisplayName("manifest：场景锚定边不参与基线边数统计（上游 e8b640e）")
    void sceneAnchorEdgesAreNotCountedAsBusinessEdges() {
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
        ObjectNode manifest = validManifest("g1", "remote", fingerprint,
                "{ \"nodes\": 2, \"edges\": 2, \"scenes\": 1, \"sceneTexts\": 3 }");
        // HAS_SCENE 是「场景 → 功能号」的锚定边，随 Scene 顶点一起重建；
        // 计进基线边数会让门禁在库结构正常时也判定「计数不符」，白白降级成全量。
        DeployManifest.Gate gate = DeployManifest.baselineSane(baselineOf("""
                { "vertices": [1, 2],
                  "edges": [{ "label": "HAS_CHILD" }, { "label": "SAME_AS" },
                            { "label": "HAS_SCENE" }, { "label": "HAS_SCENE" }],
                  "scenes": [1], "sceneTexts": [1, 2, 3] }
                """), manifest, "g1");
        assertThat(gate.ok()).isTrue();
        assertThat(DeployManifest.countBusinessEdges(Json.read("""
                [{ "label": "HAS_CHILD" }, { "label": "HAS_SCENE" }, { "type": "same_as" }]
                """))).isEqualTo(2d);
    }

    @Test
    @DisplayName("manifest：基线门禁只在「有清单且计数不符」时降级全量")
    void baselineGateOnlyDowngradesOnRealMismatch() {
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
        ObjectNode manifest = validManifest("g1", "remote", fingerprint,
                "{ \"nodes\": 2, \"edges\": 2, \"scenes\": 1, \"sceneTexts\": 3 }");
        DeployManifest.ReadResult read = readOf(manifest);
        JsonNode good = Json.read("{ \"nodes\": 2, \"edges\": 2, \"scenes\": 1, \"sceneTexts\": 3 }");

        assertThat(DeployManifest.evaluateBaselineGate(read, good, "g1").ok()).isTrue();
        assertThat(DeployManifest.evaluateBaselineGate(read,
                Json.read("{ \"nodes\": 1, \"edges\": 2, \"scenes\": 1, \"sceneTexts\": 3 }"), "g1").ok()).isFalse();
        // 无清单 / 无计数都不降级：分别走 rewriteAll 与「无法判定」
        assertThat(DeployManifest.evaluateBaselineGate(
                new DeployManifest.ReadResult(null, "missing", "manifest_missing", null, null, false), good, "g1")
                .toJson()).isEqualTo(Json.readObject("{ \"ok\": true, \"reason\": \"manifest_missing\" }"));
        assertThat(DeployManifest.evaluateBaselineGate(read, null, "g1").toJson())
                .isEqualTo(Json.readObject("{ \"ok\": true, \"reason\": \"baseline_counts_unavailable\" }"));
    }

    private static ObjectNode baselineOf(String raw) {
        ObjectNode baseline = Json.obj();
        baseline.set("raw", Json.read(raw));
        return baseline;
    }

    @Test
    @DisplayName("manifest：L2 → L1 → manifest_missing 的读取顺序")
    void readDeployManifestPrefersGraphThenFile(@TempDir Path dir) {
        Path filePath = dir.resolve("deploy-manifests.json");
        ObjectNode fingerprint = DeployManifest.embeddingFingerprint(embeddingStatus());
        String key = DeployManifest.manifestKey("g1", "remote");
        ObjectNode manifest = validManifest("g1", "remote", fingerprint,
                "{ \"nodes\": 1, \"edges\": 1, \"scenes\": 1, \"sceneTexts\": 1 }");

        // ① L2 命中：不读文件也是 graph
        DeployManifest.ReadResult fromGraph = DeployManifest.readDeployManifest(
                new DeployManifest.ReadArgs("neo4j", "g1", "remote", null,
                        payloadSession(Json.stringify(manifest)), filePath));
        assertThat(fromGraph.source()).isEqualTo("graph");
        assertThat(fromGraph.manifest().get("key").asText()).isEqualTo(key);

        // ② L2 失败 → 回退 L1
        DeployManifest.writeDeployManifest(new DeployManifest.WriteArgs("neo4j", key, manifest,
                null, failingSession(), filePath, () -> 0L));
        DeployManifest.ReadResult fromFile = DeployManifest.readDeployManifest(
                new DeployManifest.ReadArgs("neo4j", "g1", "remote", null, null, filePath));
        assertThat(fromFile.source()).isEqualTo("file");
        assertThat(fromFile.manifest().get("key").asText()).isEqualTo(key);

        // ③ 两层都没有 → missing
        DeployManifest.ReadResult missing = DeployManifest.readDeployManifest(
                new DeployManifest.ReadArgs("neo4j", "g2", "remote", null, null, dir.resolve("none.json")));
        assertThat(missing.source()).isEqualTo("missing");
        assertThat(missing.reason()).isEqualTo("manifest_missing");

        // ④ L2 有坏数据 + 无 L1 → manifest_invalid（而不是静默当成 missing）
        DeployManifest.ReadResult invalid = DeployManifest.readDeployManifest(
                new DeployManifest.ReadArgs("neo4j", "g1", "remote", null,
                        payloadSession("{bad json"), dir.resolve("none.json")));
        assertThat(invalid.source()).isEqualTo("missing");
        assertThat(invalid.reason()).isEqualTo("manifest_invalid");

        // ⑤ 预置清单（预演复用基线连接）：不碰 session 也能走 L2
        DeployManifest.ReadResult preset = DeployManifest.readDeployManifest(
                DeployManifest.ReadArgs.withPreset("neo4j", "g1", "remote", null, null,
                        filePath, manifest));
        assertThat(preset.source()).isEqualTo("graph");
        assertThat(preset.manifest().get("key").asText()).isEqualTo(key);

        // ⑥ 预置为 null（确实读过但没有）→ 不算 L2，回退 L1（与 Node `presetGraphPayload: null` 同口径）
        DeployManifest.ReadResult presetNull = DeployManifest.readDeployManifest(
                DeployManifest.ReadArgs.withPreset("neo4j", "g1", "remote", null, null, filePath, null));
        assertThat(presetNull.source()).isEqualTo("file");

        // ⑦ 预置坏数据 → 与现读坏数据一样回退 L1
        DeployManifest.ReadResult presetBad = DeployManifest.readDeployManifest(
                DeployManifest.ReadArgs.withPreset("neo4j", "g1", "remote", null, null,
                        filePath, "{bad json"));
        assertThat(presetBad.source()).isEqualTo("file");

        // ⑧ 预置值是文本型 JsonNode（预演的真实形态：ServerBaselineReader 把 payload 包成
        //    TextNode、HugeGraph 的 valueMap 也把 payload 当字符串返回）→ 仍须认出 L2
        DeployManifest.ReadResult presetTextNode = DeployManifest.readDeployManifest(
                DeployManifest.ReadArgs.withPreset("neo4j", "g1", "remote", null, null, filePath,
                        Json.mapper().getNodeFactory().textNode(Json.stringify(manifest))));
        assertThat(presetTextNode.source()).isEqualTo("graph");
        assertThat(presetTextNode.manifest().get("key").asText()).isEqualTo(key);

        // ⑨ 现读通道返回文本型 JsonNode（HugeGraph gremlin 的 valueMap 形态）→ 同样认出 L2
        DeployManifest.ReadResult fromTextNode = DeployManifest.readDeployManifest(
                new DeployManifest.ReadArgs("neo4j", "g1", "remote", null,
                        payloadSessionNode(Json.mapper().getNodeFactory()
                                .textNode(Json.stringify(manifest))), filePath));
        assertThat(fromTextNode.source()).isEqualTo("graph");
    }

    /** 最小假 session：{@code run} 恒回一条文本型 {@code payload} 记录（HugeGraph valueMap 形态）。 */
    private static Neo4jDriver.Session payloadSessionNode(JsonNode payload) {
        return new Neo4jDriver.Session() {
            @Override
            public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
                return Neo4jDriver.Result.of(Neo4jDriver.Record.of("payload", payload));
            }

            @Override
            public Neo4jDriver.Transaction beginTransaction() {
                throw new UnsupportedOperationException("清单读写不用显式事务");
            }

            @Override
            public void close() {
            }
        };
    }

    /** 最小假 session：{@code run} 恒回一条 {@code payload} 记录。 */
    private static Neo4jDriver.Session payloadSession(String payload) {
        return new Neo4jDriver.Session() {
            @Override
            public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
                return Neo4jDriver.Result.of(Neo4jDriver.Record.of("payload", payload));
            }

            @Override
            public Neo4jDriver.Transaction beginTransaction() {
                throw new UnsupportedOperationException("清单读写不用显式事务");
            }

            @Override
            public void close() {
            }
        };
    }

    /** 最小假 session：{@code run} 恒抛错（模拟目标库离线）。 */
    private static Neo4jDriver.Session failingSession() {
        return new Neo4jDriver.Session() {
            @Override
            public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
                throw new IllegalStateException("offline");
            }

            @Override
            public Neo4jDriver.Transaction beginTransaction() {
                throw new UnsupportedOperationException("清单读写不用显式事务");
            }

            @Override
            public void close() {
            }
        };
    }

    // ── P1：逐 ID 内容哈希 ──

    @Test
    @DisplayName("closure-hash：Neo4j 期望/实际逐 ID 哈希一致")
    void neo4jExpectedAndActualHashesMatch() {
        ObjectNode fixture = hashFixture();
        ClosureHash.Bundle expected = ClosureHash.buildExpectedHashes("neo4j",
                fixture.get("tree"), fixture.get("vectorRows"), fixture.get("sceneRows"));
        ObjectNode rows = neo4jActualRows(fixture);
        ClosureHash.Bundle actual = ClosureHash.buildActualHashes("neo4j",
                rows.get("nodes"), rows.get("scenes"), rows.get("texts"), rows.get("edges"));

        for (String category : List.of("nodes", "scenes", "texts", "edges")) {
            ClosureHash.CategoryCheck check = ClosureHash.compareHashCategory(
                    categoryInput(expected, category), categoryInput(actual, category), 5);
            assertThat(check.diff().ok()).as("%s 应一致：%s", category, check.diff().toJson()).isTrue();
        }
        assertThat(expected.digests().get("nodes")).isEqualTo(actual.digests().get("nodes"));
    }

    @Test
    @DisplayName("closure-hash：HugeGraph 的 node_type / graph_id / 无 leaf_key 由同一口径吸收")
    void hugeGraphDifferencesAreAbsorbedByCanonicalization() {
        ObjectNode fixture = hashFixture();
        ClosureHash.Bundle expected = ClosureHash.buildExpectedHashes("hugegraph",
                fixture.get("tree"), fixture.get("vectorRows"), fixture.get("sceneRows"));
        ClosureHash.Bundle actual = ClosureHash.buildActualHashes("hugegraph",
                hugeGraphNodes(fixture),
                hugeGraphScenes(fixture),
                hugeGraphTexts(fixture),
                Json.read("""
                        [{ "key": "HAS_CHILD::g:node:root::leaf:1", "props": { "graph_id": "g" } },
                         { "key": "SAME_AS::leaf:1::leaf:1",
                           "props": { "graph_id": "g", "confusable_note": "同义" } }]
                        """));
        // HugeGraph 的 Scene 不写 leaf_key：库里读回的记录没这个键，哈希字段表里也不能有，
        // 否则期望侧（带 leaf_key）与实际侧（不带）恒不相等，每轮增量都会误报「Scene 内容不一致」。
        assertThat(actual.records().path("scenes").path(fixture.get("sceneId").asText()).has("leaf_key")).isFalse();
        assertThat(texts(expected.fields().path("scenes"))).doesNotContain("leaf_key");
        assertThat(texts(actual.fields().path("scenes"))).doesNotContain("leaf_key");

        for (String category : List.of("nodes", "scenes", "texts", "edges")) {
            ClosureHash.CategoryCheck check = ClosureHash.compareHashCategory(
                    categoryInput(expected, category), categoryInput(actual, category), 5);
            assertThat(check.diff().ok()).as("%s 应一致：%s", category, Json.stringify(check.samples())).isTrue();
        }
    }

    /** HugeGraph 库里读回的顶点行：类型列叫 {@code node_type}，还多一个 {@code biz_id}。 */
    private static ArrayNode hugeGraphNodes(ObjectNode fixture) {
        JsonNode tree = fixture.path("tree");
        JsonNode root = tree.path("treeRows").get(0);
        JsonNode leaf = tree.path("leafRows").get(0);
        ArrayNode nodes = Json.arr();
        ObjectNode rootNode = Json.obj();
        rootNode.put("id", root.path("cypherId").asText());
        rootNode.put("node_type", "ROOT");
        rootNode.put("name", root.path("name").asText());
        rootNode.put("title", root.path("name").asText());
        rootNode.put("node_role", "");
        rootNode.put("func_id", "");
        rootNode.put("menu", "");
        rootNode.set("scope_in", Json.arr());
        rootNode.set("navigation_terms", Json.arr());
        rootNode.put("description", "");
        rootNode.put("biz_id", "n0");
        nodes.add(rootNode);

        ObjectNode leafNode = Json.obj();
        leafNode.put("id", leaf.path("cypherId").asText());
        leafNode.put("node_type", "LEAF");
        leafNode.put("name", leaf.path("name").asText());
        leafNode.put("title", leaf.path("title").asText());
        leafNode.put("node_role", leaf.path("node_role").asText());
        leafNode.put("func_id", leaf.path("func_id").asText());
        leafNode.put("menu", leaf.path("menu").asText());
        leafNode.set("scope_in", leaf.path("scope_in").deepCopy());
        leafNode.set("navigation_terms", Json.arr());
        leafNode.put("description", leaf.path("description").asText());
        leafNode.put("biz_id", "n1");
        nodes.add(leafNode);
        return nodes;
    }

    private static ArrayNode hugeGraphScenes(ObjectNode fixture) {
        ArrayNode scenes = Json.arr();
        ObjectNode scene = Json.obj();
        scene.put("id", fixture.get("sceneId").asText());
        scene.put("scene_type", "leaf");
        Json.putNumber(scene, "scene_index", 0d);
        scene.put("leaf_ref", "leaf:1");
        scene.put("title", "转账");
        scene.put("biz_id", fixture.get("sceneId").asText());
        scene.put(META_PROP, "元数据值");
        scenes.add(scene);
        return scenes;
    }

    private static ArrayNode hugeGraphTexts(ObjectNode fixture) {
        ArrayNode texts = Json.arr();
        ObjectNode text = Json.obj();
        text.put("id", fixture.get("textId").asText());
        text.put("text", "怎么转账");
        text.put("text_kind", "query");
        text.put("scene_ref", fixture.get("sceneId").asText());
        text.put("leaf_ref", "leaf:1");
        text.put("title", "转账");
        text.put("biz_id", fixture.get("textId").asText());
        texts.add(text);
        return texts;
    }

    /** Node 的 {@code { hashes: expected.hashes[key], records: expected.records[key] }}。 */
    private static ObjectNode categoryInput(ClosureHash.Bundle bundle, String category) {
        ObjectNode input = Json.obj();
        input.set("hashes", bundle.hashes().get(category));
        input.set("records", bundle.records().get(category));
        return input;
    }

    @Test
    @DisplayName("closure-hash：字段级差异定位到具体 ID 与字段")
    void hashDiffLocatesIdAndField() {
        ObjectNode fixture = hashFixture();
        ClosureHash.Bundle expected = ClosureHash.buildExpectedHashes("neo4j",
                fixture.get("tree"), fixture.get("vectorRows"), fixture.get("sceneRows"));
        ObjectNode rows = neo4jActualRows(fixture);
        ((ObjectNode) rows.path("nodes").get(1)).put("menu", "旧菜单");
        ClosureHash.Bundle actual = ClosureHash.buildActualHashes("neo4j",
                rows.get("nodes"), rows.get("scenes"), rows.get("texts"), rows.get("edges"));

        ClosureHash.CategoryCheck check = ClosureHash.compareHashCategory(
                categoryInput(expected, "nodes"), categoryInput(actual, "nodes"), 5);
        assertThat(check.diff().ok()).isFalse();
        assertThat(texts(check.diff().mismatched())).containsExactly("leaf:1");
        JsonNode sample = check.samples().get(0);
        assertThat(sample.path("id").asText()).isEqualTo("leaf:1");
        assertThat(sample.path("field").asText()).isEqualTo("menu");
        assertThat(sample.path("expected").asText()).isEqualTo("首页/转账");
        assertThat(sample.path("actual").asText()).isEqualTo("旧菜单");
    }

    @Test
    @DisplayName("closure：哈希不符默认仅告警，CLOSURE_HASH_MODE=fail 时才阻断")
    void hashMismatchWarnsByDefaultAndFailsOnDemand() {
        ObjectNode fixture = hashFixture();
        JsonNode steps = Json.read("{ \"tree\": true, \"vectors\": false }");
        DeployClosure.Expected expected = DeployClosure.buildExpectedClosure(
                emptyDocument(), steps, fixture.get("tree"), null, null, null, "neo4j");

        ObjectNode rows = neo4jActualRows(fixture);
        ((ObjectNode) rows.path("nodes").get(1)).put("menu", "旧菜单");
        ArrayNode treeEdges = Json.arr();
        for (JsonNode edge : rows.path("edges")) {
            if (edge.path("key").asText().startsWith("HAS_CHILD")) {
                treeEdges.add(edge);
            }
        }
        ClosureHash.Bundle hashed = ClosureHash.buildActualHashes("neo4j",
                rows.get("nodes"), Json.arr(), Json.arr(), treeEdges);

        ObjectNode actual = Json.obj();
        actual.set("nodes", Json.readObject("""
                { "total": 2, "byType": { "ROOT": 1, "DOMAIN": 0, "CATEGORY": 0, "LEAF": 1 } }
                """));
        actual.set("edges", Json.readObject("{ \"hasChild\": 1, \"sameAs\": 1, \"confusableWith\": 0 }"));
        actual.set("edgeProps", Json.readObject("{ \"confusable_note\": 1 }"));
        Json.putNumber(actual, "orphans", 0d);
        DeployClosure.ActualSide side = new DeployClosure.ActualSide(
                hashed.hashes(), hashed.records(), hashed.digests(), null, null);

        ObjectNode warn = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options("skip", null, null, null, null, null, null, null), side);
        assertThat(warn.path("ok").asBoolean()).isTrue();
        assertThat(warn.path("nodesHashed").asBoolean()).isFalse();
        assertThat(texts(warn.path("warnings"))).anyMatch(item -> item.contains("FunctionNode 内容不一致"));
        assertThat(warn.path("hashes").path("nodes").path("mismatch").asInt()).isEqualTo(1);

        ObjectNode fail = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options("skip", null, null, "fail", null, null, null, null), side);
        assertThat(fail.path("ok").asBoolean()).isFalse();
        assertThat(texts(fail.path("failures"))).anyMatch(item -> item.contains("FunctionNode 内容不一致"));
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : array) {
            out.add(JsonValues.jsString(item));
        }
        return out;
    }

    // ── P1：向量库标量闭合与新鲜度抽样 ──

    @Test
    @DisplayName("vector-closure：抽样固定可复现，且覆盖每个 (sceneType, kind) 分组")
    void pickVectorSamplesIsStableAndCoversGroups() {
        ArrayNode rows = Json.arr();
        for (int index = 0; index < 30; index += 1) {
            rows.add(vectorRow(String.format(
                    "{ \"textId\": \"t%d\", \"sceneType\": \"%s\", \"kind\": \"%s\", \"embedding\": [%d, 1, 0] }",
                    index, index % 2 == 1 ? "leaf" : "category", index % 3 == 1 || index % 3 == 2 ? "query" : "reply",
                    index)));
        }
        ArrayNode first = VectorClosure.pickVectorSamples(rows, 8d);
        ArrayNode second = VectorClosure.pickVectorSamples(rows, 8d);
        assertThat(textIds(first)).isEqualTo(textIds(second));
        assertThat(first).hasSizeLessThanOrEqualTo(8);

        Set<String> groups = new TreeSet<>();
        for (JsonNode row : first) {
            groups.add(row.path("sceneType").asText("") + '\u0000' + row.path("kind").asText(""));
        }
        assertThat(new ArrayList<>(groups)).containsExactly(
                "category\u0000query", "category\u0000reply", "leaf\u0000query", "leaf\u0000reply");
    }

    private static List<String> textIds(ArrayNode rows) {
        List<String> out = new ArrayList<>();
        for (JsonNode row : rows) {
            out.add(row.path("textId").asText());
        }
        return out;
    }

    @Test
    @DisplayName("vector-closure：新鲜度比较区分一致 / 近似 / 不一致")
    void compareFreshnessSeparatesPassWarnFail() {
        ArrayNode rows = Json.arr();
        rows.add(vectorRow("{ \"textId\": \"a\", \"embedding\": [1, 0, 0] }"));
        rows.add(vectorRow("{ \"textId\": \"b\", \"embedding\": [0, 1, 0] }"));
        ObjectNode stored = Json.obj();
        stored.set("a", Json.read("[1, 0, 0]"));
        stored.set("b", Json.read("[0, 0.9, 0.1]"));

        ObjectNode check = VectorClosure.compareFreshness(rows, stored, 3d);
        assertThat(check.path("sampled").asInt()).isEqualTo(2);
        assertThat(check.path("fail").asInt()).isZero();
        assertThat(check.path("warn").asInt()).isEqualTo(1);
        assertThat(check.path("minCosine").asDouble()).isLessThan(1d);

        ObjectNode missing = VectorClosure.compareFreshness(rows, Json.obj(), 3d);
        assertThat(missing.path("fail").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("vector-closure：Milvus 标量逐 pk 比对给出缺失/多余/字段级样例")
    void verifyVectorStoreComparesScalarsPerPk() {
        ArrayNode rows = Json.arr();
        rows.add(vectorRow(null));
        ArrayNode expectedRows = Json.arr();
        for (JsonNode row : rows) {
            expectedRows.add(MilvusStore.expectedScalars(row));
        }

        ArrayNode stale = expectedRows.deepCopy();
        ((ObjectNode) stale.get(0)).put("menu", "旧菜单");
        ObjectNode embeddings = Json.obj();
        embeddings.set("1001:st:0:0", Json.read("[1, 0, 0]"));
        ObjectNode check = VectorClosure.verifyVectorStore(new VectorClosure.Args(
                new ScalarStore(stale, embeddings), "g", rows, 3d, null, 1d));
        assertThat(check).isNotNull();
        assertThat(check.path("count").asInt()).isEqualTo(1);
        assertThat(check.path("missingPks")).isEmpty();
        assertThat(check.path("scalars").path("mismatch").asInt()).isEqualTo(1);
        assertThat(check.path("scalars").path("samples").get(0).path("field").asText()).isEqualTo("menu");
        assertThat(check.path("scalars").path("samples").get(0).path("actual").asText()).isEqualTo("旧菜单");
        assertThat(check.path("freshness").path("pass").asInt()).isEqualTo(1);

        ArrayNode withExtra = expectedRows.deepCopy();
        withExtra.add(MilvusStore.expectedScalars(vectorRow("{ \"textId\": \"extra\" }")));
        ObjectNode extra = VectorClosure.verifyVectorStore(VectorClosure.Args.of(
                new ScalarStore(withExtra, Json.obj()), "g", rows, 0d, "off"));
        assertThat(extra.path("extraPks")).containsExactly(Json.read("\"extra\""));
        // freshness='off' 时整个键都不写（Node 侧是 undefined，JSON 里表现为缺键）
        assertThat(extra.has("freshness")).isFalse();
    }

    // ── P2-2：多余属性检测（CLOSURE_PROPS_MODE） ──

    @Test
    @DisplayName("property-registry：allowedPropKeys 按后端真实字段名放行，并保留结构键")
    void allowedPropKeysUseBackendSpecificNames() {
        List<String> neo = PropertyRegistry.allowedPropKeys("neo4j", "FunctionNode");
        assertThat(neo).contains("type", "menu", "graph_id", "embedding");
        assertThat(neo).doesNotContain("node_type");

        List<String> huge = PropertyRegistry.allowedPropKeys("hugegraph", "FunctionNode");
        assertThat(huge).contains("node_type", "biz_id", "graph_id");

        // HugeGraph 不写 leaf_key：库里出现即为残留，必须能报出来
        assertThat(PropertyRegistry.allowedPropKeys("hugegraph", "Scene")).doesNotContain("leaf_key");
        // 两库都可能存 embedding（本地场景），属于结构键，不参与多余属性判定
        assertThat(PropertyRegistry.allowedPropKeys("hugegraph", "SceneText")).contains("embedding");
    }

    @Test
    @DisplayName("closure-hash：多余属性按 PropertyKey 聚合计数并保留样例")
    void countExtraPropsAggregatesByKey() {
        ObjectNode keySets = Json.readObject("""
                { "n1": ["name", "legacy_x"],
                  "n2": ["name", "legacy_x", "legacy_y"],
                  "n3": ["name"] }
                """);
        ClosureHash.ExtraProps check = ClosureHash.countExtraProps(keySets, Set.of("name"), 5);
        assertThat(check.checked()).isEqualTo(3);
        assertThat(check.ok()).isFalse();
        assertThat(Json.stringify(check.extra()))
                .isEqualTo("[{\"key\":\"legacy_x\",\"count\":2},{\"key\":\"legacy_y\",\"count\":1}]");
        List<String> samples = new ArrayList<>();
        for (JsonNode sample : check.samples()) {
            samples.add(sample.path("id").asText() + ":" + sample.path("key").asText());
        }
        assertThat(samples).containsExactly("n1:legacy_x", "n2:legacy_x", "n2:legacy_y");
    }

    @Test
    @DisplayName("closure：多余属性按灰度告警/阻断，Milvus schema 漂移同口径")
    void extraPropsFollowGrayscale() {
        ObjectNode expectedJson = Json.readObject("""
                { "steps": { "tree": false, "vectors": true },
                  "vectors": { "sceneText": 0, "scene": 0, "hasScene": 0, "hasText": 0, "leafAnchors": 0 },
                  "propAllowed": { "scenes": ["scene_type"], "texts": ["text"] },
                  "integrity": { "ignoredEdgesByType": {} } }
                """);
        ObjectNode actual = Json.readObject("""
                { "vectors": { "sceneText": 0, "scene": 0, "hasScene": 0, "hasText": 0 },
                  "references": {},
                  "vectorStore": { "count": 0, "expected": 0, "missingPks": [], "extraPks": [],
                    "textMismatch": 0, "scalars": { "checked": 0, "mismatch": 0, "samples": [] },
                    "freshness": null, "schemaExtra": ["legacy_field"] } }
                """);
        ObjectNode propKeys = Json.obj();
        propKeys.set("scenes", Json.readObject("{ \"s1\": [\"scene_type\", \"legacy_x\"] }"));
        DeployClosure.ActualSide side = new DeployClosure.ActualSide(null, null, null, null, propKeys);
        DeployClosure.Expected expected =
                new DeployClosure.Expected(expectedJson, Json.obj(), Json.obj());
        JsonNode steps = expectedJson.get("steps");

        ObjectNode warn = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options("skip", null, null, null, null, null, null, "warn"), side);
        assertThat(warn.path("propsClosed").asBoolean()).isFalse();
        assertThat(warn.path("ok").asBoolean()).isTrue();
        assertThat(Json.stringify(warn.path("props").path("scenes").path("extra")))
                .isEqualTo("[{\"key\":\"legacy_x\",\"count\":1}]");
        assertThat(Json.stringify(warn.path("props").path("vectorStore").path("extra")))
                .isEqualTo("[{\"key\":\"legacy_field\",\"count\":1}]");
        assertThat(texts(warn.path("warnings"))).anyMatch(item -> item.contains("多余属性：Scene.legacy_x=1"));
        assertThat(texts(warn.path("warnings"))).anyMatch(item -> item.contains("多余属性：Milvus.legacy_field=1"));

        ObjectNode fail = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options("skip", null, null, null, null, null, null, "fail"), side);
        assertThat(fail.path("propsClosed").asBoolean()).isFalse();
        assertThat(fail.path("ok").asBoolean()).isFalse();
        assertThat(texts(fail.path("failures"))).anyMatch(item -> item.contains("多余属性：Scene.legacy_x=1"));

        ObjectNode off = DeployClosure.evaluateClosure(steps, expected, actual,
                new DeployClosure.Options("skip", null, null, null, null, null, null, "off"), side);
        assertThat(off.path("propsClosed").asBoolean()).isTrue();
        assertThat(off.path("props").isNull()).isTrue();
        assertThat(off.path("ok").asBoolean()).isTrue();
    }

    /**
     * 最小向量库桩：只实现闭合校验要用的两个能力。
     *
     * <p>{@code readSchemaFields} 刻意<b>不</b>声明支持——对齐 Node 侧那个只有
     * {@code readScalars} / {@code readEmbeddings} 两个字面量方法的假 store，
     * 于是 {@code schemaExtra} 键不出现（Node 侧是 {@code undefined}）。
     */
    private static final class ScalarStore implements VectorStore {

        private final ArrayNode scalars;
        private final ObjectNode embeddings;

        private ScalarStore(ArrayNode scalars, ObjectNode embeddings) {
            this.scalars = scalars;
            this.embeddings = embeddings;
        }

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
        public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
            return Json.obj();
        }

        @Override
        public double count(ObjectNode args) {
            return scalars.size();
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public void close() {
        }

        @Override
        public boolean supports(String capability) {
            return VectorStore.CAP_READ_SCALARS.equals(capability)
                    || VectorStore.CAP_READ_EMBEDDINGS.equals(capability);
        }

        @Override
        public ArrayNode readScalars(ObjectNode args) {
            return scalars;
        }

        @Override
        public ObjectNode readEmbeddings(ObjectNode args) {
            return embeddings;
        }
    }
}
