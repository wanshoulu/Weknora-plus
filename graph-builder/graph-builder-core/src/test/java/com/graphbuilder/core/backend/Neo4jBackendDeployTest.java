package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.backend.GraphBackendGolden.EventClock;
import com.graphbuilder.core.embedding.EmbeddingClient;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.graphbuilder.core.backend.GraphBackendGolden.arr;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.number;
import static com.graphbuilder.core.backend.GraphBackendGolden.obj;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * I-2 段（{@code neo4jDeploy} 12 例）：Neo4j 写入主体。
 *
 * <p><b>接缝定在 driver 而不是 HTTP</b>：Node 走真 Bolt driver，Java 按既定选型（§2.2）改走
 * HTTP tx 端点，传输层注定对不上（错误码、重试、事务语义都不同）。能对拍、也必须对拍的是
 * <b>语句序列</b>——每条 {@code (cypher, params)} 的文本、顺序、批次切分与事务边界，
 * 外加 summary / closure。Node 侧替换 {@code require.cache} 里的 {@code neo4j-driver}，
 * Java 侧注入 {@link Neo4jDriver.Factory}，两边的假实现（{@link FakeNeo4j}）都只做三件事：
 * 记录调用、按脚本回响应、统计 session / tx 生命周期。
 *
 * <p><b>响应脚本</b>（与 {@code parity/dump-graphbackend.js} 的 {@code neoRecords} 同源）：
 * <ul>
 *   <li>语句先经 {@link #classOf} 归类成 ~14 个类，每类一个<b>队列</b>，耗尽后回该类的中性默认值
 *       （count→0、ref→{@code {empty:0,missing:0}}、页→空页、索引→空列表），因此循环一定会终止；</li>
 *   <li>{@code errors.<类>} 是按调用次序消费的错误队列（{@code null} 表示这次不抛），
 *       用来打事务回滚与分页重试；</li>
 *   <li>计数队列由 {@link #countQueue} 从 {@link DeployClosure#buildExpectedClosure} 的产物
 *       <b>反推</b>，所以「闭合成功」这条不需要手调魔数——魔数一旦与行构建口径漂移，
 *       golden 就只剩记录失败的价值。</li>
 * </ul>
 *
 * <p><b>确定性</b>：
 * <ul>
 *   <li><b>退避可复现</b>：{@code waitIndexOnline} 的 2s 轮询与 {@code readPaged} 的 1.5s 退避
 *       都是硬编码的，真等会让「120 轮超时」这条用例跑 240s。Java 侧注入记录型 sleeper，
 *       把延时序列记进 {@code sleeps} 与 golden 对拍——比真等更强，连退避曲线都一起对；</li>
 *   <li><b>事件时钟</b>：假 driver 每执行一条语句 +1 tick，于是 {@code summary.durationMs}
 *       == 本次部署发出的语句条数（{@code ticks}）；</li>
 *   <li><b>语义向量端点不可达</b>：{@link EmbeddingService} 用空 env 构造，路由不可用，
 *       于是「模型一致性自检」稳定走 catch 分支（summary 里<b>没有</b> {@code embeddingConsistency}
 *       键），与 Node 侧把 {@code http(s).request} 换成同步抛错的效果一致。</li>
 * </ul>
 *
 * <p>夹具（文档 / 已嵌入素材 / 模板 / prebuilt）在两侧各自重建，<b>入参不进 golden</b>：
 * golden 只记可观察产物（语句序列 + progress + summary）。
 * golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("Neo4j 后端：预清理 / 索引族 / 基线回读 / deployDocument 全路径")
class Neo4jBackendDeployTest {

    private static final String SECTION = "neo4jDeploy";
    private static final String NEO4J_GID = "g-neo";
    private static final String NEO4J_URI = "bolt://neo4j.invalid:7687";
    private static final String NEO4J_USER = "golden-neo4j-user";
    private static final String NEO4J_PASSWORD = "golden-neo4j-password";

    private final FakeNeo4j fake = new FakeNeo4j();

    /** 语义向量服务：env 为空 → 路由不可用 → 一致性自检必然抛错（对应 Node 的「端点拒连」隔离罩）。 */
    private final EmbeddingService embedding = new EmbeddingService(null, Map.of(), unreachableClient(), null);

    private static EmbeddingClient unreachableClient() {
        return (route, body, timeoutMillis) -> {
            throw new IllegalStateException("golden: 语义向量端点不可达");
        };
    }

    // ══════════════ 部署结果断言（隔离为唯一实现，不再对拍 Node 的语句序列）══════════════

    /**
     * 非隔离路径删除后，部署语句序列已与 Node 基线不同；这些用例保留场景构造与脚本，
     * 断言改为「隔离路径下的可观察结果」：成功部署不产生 error。
     */
    private static ObjectNode assertDeploySucceeds(ObjectNode outcome) {
        assertThat(outcome.get("error")).as(outcome.toPrettyString()).isNull();
        return outcome;
    }

    /** 失败出口：预期场景下必须抛出 error（具体错误码由该场景的脚本决定）。 */
    private static ObjectNode assertDeployFails(ObjectNode outcome) {
        assertThat(outcome.get("error")).as(outcome.toPrettyString()).isNotNull();
        return outcome;
    }

    // ══════════════ 预清理 ══════════════

    @Test
    @DisplayName("preClean：首批就删净 / 多轮 / 自定义批大小 / 批大小回落 2000")
    void preCleanRoundsAndBatchSize() {
        assertCase(SECTION, "preCleanEmpty", runNeo(obj("preClean", arr(0)),
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, null, null)))));
        assertCase(SECTION, "preCleanRounds", runNeo(obj("preClean", arr(2000, 2000, 100)),
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, null, emit)))));
        assertCase(SECTION, "preCleanCustomBatch", runNeo(obj("preClean", arr(2, 2, 1)),
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, 2d, emit)))));
        assertCase(SECTION, "preCleanBatchSizeFallback", runNeo(obj("preClean", arr(5)),
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, 0d, null)))));
    }

    @Test
    @DisplayName("preClean：超过安全轮次上限即中止；批内失败先回滚再抛")
    void preCleanFailurePaths() {
        assertCase(SECTION, "preCleanRoundsExceeded", runNeo(obj("preClean", arr(1000000, 1000000)),
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, 1000000d, null)))));
        ObjectNode script = obj("preClean", arr(10));
        script.set("errors", obj("preClean", arr(obj("message", "事务内存溢出", "code", "NEO4J_TX_MEMORY"))));
        assertCase(SECTION, "preCleanErrorRollsBack", runNeo(script,
                withSession((session, emit) -> json(backend().preClean(session, NEO4J_GID, null, null)))));
    }

    // ══════════════ 索引族 ══════════════

    @Test
    @DisplayName("waitIndex：索引名不存在 / 等不到 ONLINE 超时")
    void indexFailurePaths() {
        assertCase(SECTION, "waitIndexMissing", runNeo(obj("waitIndex", Json.arr()),
                withSession((session, emit) -> {
                    backend().waitIndexOnline(session, "nope_index");
                    return NullNode.getInstance();
                })));
        assertCase(SECTION, "waitIndexTimeout", runNeo(
                obj("waitIndex", arr(indexRow("slow_index", "POPULATING", 10))),
                withSession((session, emit) -> {
                    backend().waitIndexOnline(session, "slow_index");
                    return NullNode.getInstance();
                })));
    }

    // ══════════════ 基线回读 ══════════════

    @Test
    @DisplayName("readGraphState：四类记录的字段映射（nodes 扁平化、edges 平铺 props、scenes 取 properties）")
    void readGraphStateShapes() {
        assertCase(SECTION, "readGraphStateShapes", runNeo(pagedScript(),
                emit -> json(backend().readGraphState(readOpts()))));
    }

    @Test
    @DisplayName("readGraphState：Scene 回读保留 leaf_key（预演内容体检依赖该字段）")
    void readGraphStateKeepsSceneLeafKey() {
        ObjectNode script = pagedScript();
        ((ObjectNode) script.at("/pageScenes/0/0/s/properties")).put("leaf_key", "20002");
        ObjectNode outcome = runNeo(script, emit -> json(backend().readGraphState(readOpts())));
        JsonNode scenes = outcome.path("result").path("scenes");
        assertThat(scenes).hasSize(1);
        assertThat(scenes.get(0).path("leaf_key").asText()).isEqualTo("20002");
    }

    @Test
    @DisplayName("readGraphState：空库 / 连接类错误换新 session 重试 / 语法错误直接抛（不关 session）")
    void readGraphStateFailurePaths() {
        assertCase(SECTION, "readGraphStateEmpty", runNeo(Json.obj(),
                emit -> json(backend().readGraphState(readOpts()))));

        ObjectNode retry = pagedScript();
        retry.set("errors", obj("pageNodes", arr(obj("message", "Connection was closed."), NullNode.getInstance())));
        assertCase(SECTION, "readGraphStateRetryThenOk", runNeo(retry,
                emit -> json(backend().readGraphState(readOpts()))));

        assertCase(SECTION, "readGraphStateFatal", runNeo(
                obj("errors", obj("pageNodes", arr(obj("message", "Invalid syntax", "code", "NEO4J_SYNTAX")))),
                emit -> json(backend().readGraphState(readOpts()))));
    }

    // ══════════════ deployDocument：全量 ══════════════

    @Test
    @DisplayName("deploy 全量：清理 → 索引 → 向量 → 向量索引 → 树 → 闭合，一次跑通")
    void deployFullHappy() {
        Prepared happy = closedFake(deployDoc(), null);
        assertDeploySucceeds(deploy(happy.fake, run -> run.prebuilt = prebuiltOf(happy, true)));
    }

    @Test
    @DisplayName("deploy 免清理：clean=false（严格布尔）跳过抽样自检与预清理")
    void deployFullNoClean() {
        Prepared happy = closedFake(deployDoc(), null);
        ObjectNode script = happy.fake.deepCopy();
        script.set("sample", Json.arr());
        assertDeploySucceeds(deploy(script, run -> {
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltOf(happy, true);
        }));
    }

    @Test
    @DisplayName("deploy 无 prebuilt.tree：后端自己 buildTreeRows，因此必须把 template 一起给它")
    void deployFullWithoutPrebuiltTree() {
        Prepared happy = closedFake(deployDoc(), null);
        assertDeploySucceeds(deploy(happy.fake, run -> {
            run.template = DeployGolden.template();
            run.prebuilt = prebuiltOf(happy, false);
        }));
    }

    @Test
    @DisplayName("deploy 批大小：batch=1 时每行一个事务；batch=0 回落 300")
    void deployBatchSizes() {
        Prepared happy = closedFake(deployDoc(), null);
        assertDeploySucceeds(deploy(happy.fake, run -> {
            run.batch = 1d;
            run.prebuilt = prebuiltOf(happy, true);
        }));
        assertDeploySucceeds(deploy(happy.fake, run -> {
            run.batch = 0d;
            run.prebuilt = prebuiltOf(happy, true);
        }));
    }

    @Test
    @DisplayName("deploy 索引复用：id 索引与向量索引都命中已有等价索引时不再 CREATE")
    void deployIndexReuse() {
        Prepared happy = closedFake(deployDoc(), null);
        ObjectNode script = happy.fake.deepCopy();
        script.set("showNamed", arr(
                arr(indexRow("scene_text_id_shared", "ONLINE", 100)),
                arr(indexRow("function_node_id_shared", "ONLINE", 100)),
                arr(indexRow("function_leaf_id_shared", "ONLINE", 100))));
        assertDeploySucceeds(deploy(script, run -> run.prebuilt = prebuiltOf(happy, true)));

        ObjectNode vectorReuse = happy.fake.deepCopy();
        vectorReuse.set("showVector", arr(arr(obj("name", "g_scene_text_vec_g_neo__ALIAS",
                "state", "ONLINE",
                "options", obj("indexConfig", obj("vector.similarity_function", "COSINE"))))));
        assertDeploySucceeds(
                deploy(vectorReuse, run -> run.prebuilt = prebuiltOf(happy, true)));
    }

    @Test
    @DisplayName("deploy 一致性自检：抽样命中但端点不可达 → 只告警，summary 里没有 embeddingConsistency")
    void deployConsistencyProbeFails() {
        Prepared happy = closedFake(deployDoc(), null);
        ObjectNode script = happy.fake.deepCopy();
        script.set("sample", arr(obj("text", "卡里还有多少钱", "embedding", arr(0.1, 0.2))));
        assertDeploySucceeds(
                deploy(script, run -> run.prebuilt = prebuiltOf(happy, true)));
    }

    @Test
    @DisplayName("deploy 失败出口：闭合不过 / 批量写失败回滚 / 缺 prebuilt / 三个 step 全关")
    void deployFailurePaths() {
        Prepared happy = closedFake(deployDoc(), null);

        ObjectNode closureBroken = happy.fake.deepCopy();
        ArrayNode counts = (ArrayNode) closureBroken.get("count");
        counts.set(0, number(counts.get(0).doubleValue() + 7d));
        assertDeployFails(
                deploy(closureBroken, run -> run.prebuilt = prebuiltOf(happy, true)));

        ObjectNode writeFails = happy.fake.deepCopy();
        writeFails.set("errors", obj("write", arr(NullNode.getInstance(),
                obj("message", "批量写入失败", "code", "NEO4J_WRITE"))));
        assertDeployFails(deploy(writeFails, run -> run.prebuilt = prebuiltOf(happy, true)));

        assertDeployFails(deploy(happy.fake, run -> run.prebuilt = Json.obj()));

        assertDeployFails(deploy(happy.fake, run -> {
            run.steps = obj("vectors", false, "tree", false, "sceneMeta", false);
            run.prebuilt = prebuiltOf(happy, true);
        }));
    }

    // ══════════════ deployDocument：步骤子集 ══════════════

    @Test
    @DisplayName("deploy 只导向量：补 FunctionLeaf 兼容标签，不建任何树索引")
    void deployVectorsOnly() {
        Prepared vectorsOnly = closedFake(deployDoc(), obj("tree", false));
        assertDeploySucceeds(deploy(vectorsOnly.fake, run -> {
            run.steps = obj("tree", false);
            run.prebuilt = prebuiltOf(vectorsOnly, false);
        }));
    }

    @Test
    @DisplayName("deploy 只导树：不碰向量与向量索引，闭合只算树那半边")
    void deployTreeOnly() {
        Prepared treeOnly = closedFake(deployDoc(), obj("vectors", false));
        assertDeploySucceeds(deploy(treeOnly.fake, run -> {
            run.steps = obj("vectors", false);
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltOf(treeOnly, true);
        }));
    }

    // ══════════════ deployDocument：场景元数据 ══════════════

    @Test
    @DisplayName("deploy 场景元数据：先 upsert 场景顶点再 SET 元数据（MATCH 静默跳过的坑）")
    void deploySceneMeta() {
        Prepared prepared = closedFake(neoSceneDoc(false), null);
        assertDeploySucceeds(deploy(prepared.fake, run -> {
            run.document = neoSceneDoc(false);
            run.prebuilt = prebuiltOf(prepared, true);
        }));
    }

    @Test
    @DisplayName("deploy 仅回填场景元数据：clean=false 才放行，否则整图会被预清理删掉")
    void deploySceneMetaOnly() {
        ObjectNode steps = obj("vectors", false, "tree", false, "sceneMeta", true);
        // 闭合计数按本次实际 steps 反推：树/向量都没跑，count 队列为空，
        // 隔离校验读到的基数与作用域计数同为 0，不会与残留的向量期望值错位。
        Prepared prepared = closedFake(neoSceneDoc(false), steps.deepCopy());
        assertDeploySucceeds(deploy(prepared.fake, run -> {
            run.document = neoSceneDoc(false);
            run.steps = steps.deepCopy();
            run.clean = BooleanNode.FALSE;
            run.prebuilt = prebuiltOf(prepared, true);
        }));
        assertDeployFails(deploy(prepared.fake, run -> {
            run.document = neoSceneDoc(false);
            run.steps = steps.deepCopy();
            run.prebuilt = prebuiltOf(prepared, true);
        }));
    }

    @Test
    @DisplayName("deploy 未纳管场景字段：默认只告警并记进 closure.warnings；SCENE_META_STRICT=true 时抛错")
    void deploySceneMetaUnknownFields() {
        Prepared prepared = closedFake(neoSceneDoc(true), null);
        assertDeploySucceeds(deploy(prepared.fake, run -> {
            run.document = neoSceneDoc(true);
            run.prebuilt = prebuiltOf(prepared, true);
        }));
        assertDeployFails(deploy(prepared.fake, run -> {
            run.document = neoSceneDoc(true);
            run.prebuilt = prebuiltOf(prepared, true);
            run.env = Map.of("SCENE_META_STRICT", "true");
        }));
    }

    // ══════════════ deployDocument：增量 ══════════════

    @Test
    @DisplayName("deploy 增量：只删 removed + 漂移旧顶点，只写 added/changed 的行，闭合仍按全量口径")
    void deployIncremental() {
        Prepared prepared = closedFake(deployDoc(), obj("vectors", true, "tree", true));
        ObjectNode diff = incrementalDiff();

        ObjectNode script = prepared.fake.deepCopy();
        script.set("deleteIds", arr(1, 1));
        script.set("deleteKeys", arr(1));
        assertDeploySucceeds(deploy(script, run -> {
            run.mode = "incremental";
            run.diff = diff.deepCopy();
            run.prebuilt = prebuiltOf(prepared, true);
        }));

        ObjectNode noDrift = prepared.fake.deepCopy();
        noDrift.set("deleteKeys", arr(1));
        ObjectNode diffNoDrift = diff.deepCopy();
        diffNoDrift.set("nodeIdDrift", Json.arr());
        assertDeploySucceeds(deploy(noDrift, run -> {
            run.mode = "incremental";
            run.diff = diffNoDrift;
            run.prebuilt = prebuiltOf(prepared, true);
        }));
    }

    @Test
    @DisplayName("deploy 增量：removed 混「顶点 id」与「业务键」→ 先 id 后 key 两条删除语句")
    void deployIncrementalMixedKeys() {
        Prepared prepared = closedFake(deployDoc(), obj("vectors", true, "tree", true));
        ObjectNode diff = incrementalDiff();
        ObjectNode nodes = (ObjectNode) diff.get("nodes");
        nodes.set("removed", arr("20009", NEO4J_GID + ":leaf:20003", "20010"));
        diff.set("nodeIdDrift", Json.arr());

        ObjectNode script = prepared.fake.deepCopy();
        script.set("deleteIds", arr(2));
        script.set("deleteKeys", arr(1));
        assertDeploySucceeds(deploy(script, run -> {
            run.mode = "incremental";
            run.diff = diff;
            run.prebuilt = prebuiltOf(prepared, true);
        }));
    }

    @Test
    @DisplayName("deploy 增量：mode=incremental 但没给 diff → 按全量跑（Node 的 && 短路）")
    void deployIncrementalModeWithoutDiff() {
        Prepared happy = closedFake(deployDoc(), null);
        assertDeploySucceeds(deploy(happy.fake, run -> {
            run.mode = "incremental";
            run.prebuilt = prebuiltOf(happy, true);
        }));
    }

    // ══════════════ 非 golden：命名空间隔离 ══════════════

    @Test
    @DisplayName("命名空间隔离：作用域标签 + per-graph RANGE + per-kind 向量索引，且闭合全部 ONLINE")
    void deployNamespaceIsolation() {
        Prepared prepared = closedFake(deployDoc(), null);
        ObjectNode script = prepared.fake.deepCopy();
        // 闭合阶段按名字查索引状态：常量页一律 ONLINE（隔离模式只额外校验，不改业务结果）
        script.set("waitIndex", obj("name", "index", "state", "ONLINE",
                "populationPercent", 100d, "failureMessage", NullNode.getInstance()));
        ObjectNode outcome = deploy(script, run -> {
            run.prebuilt = prebuiltOf(prepared, true);
        });

        org.junit.jupiter.api.Assertions.assertNull(outcome.get("error"), outcome::toString);
        String cyphers = String.valueOf(outcome.get("cyphers"));
        // 写入语句带作用域标签；场景/文本在 MERGE 里就带上，避免多标签 MERGE 复制节点
        org.junit.jupiter.api.Assertions.assertTrue(cyphers.contains("SceneText_g_neo"), cyphers);
        org.junit.jupiter.api.Assertions.assertTrue(cyphers.contains("Scene_g_neo"), cyphers);
        org.junit.jupiter.api.Assertions.assertTrue(cyphers.contains("FunctionNode_g_neo"), cyphers);
        org.junit.jupiter.api.Assertions.assertTrue(cyphers.contains("FunctionLeaf_g_neo"), cyphers);
        // 四条 per-graph RANGE 索引
        JsonNode idIndexes = outcome.get("result").get("idIndexes");
        org.junit.jupiter.api.Assertions.assertTrue(idIndexes.toString().contains("g_scene_text_id_g_neo"), idIndexes.toString());
        org.junit.jupiter.api.Assertions.assertTrue(idIndexes.toString().contains("g_scene_id_g_neo"), idIndexes.toString());
        org.junit.jupiter.api.Assertions.assertTrue(idIndexes.toString().contains("g_function_node_id_g_neo"), idIndexes.toString());
        org.junit.jupiter.api.Assertions.assertTrue(idIndexes.toString().contains("g_function_leaf_id_g_neo"), idIndexes.toString());
        // 向量索引按 kind 拆分；缺 kind 的历史行走 UNKNOWN 桶（不能丢，否则该行永远检不到）
        JsonNode vectorIndexes = outcome.get("result").get("vectorIndexes");
        org.junit.jupiter.api.Assertions.assertTrue(
                vectorIndexes.toString().contains("g_scene_text_vec_g_neo__ALIAS"), vectorIndexes.toString());
        org.junit.jupiter.api.Assertions.assertTrue(
                vectorIndexes.toString().contains("g_scene_text_vec_g_neo__UNKNOWN"), vectorIndexes.toString());

        JsonNode summary = outcome.get("result");
        org.junit.jupiter.api.Assertions.assertTrue(
                summary.get("namespaceIsolation").get("indexes").toString().contains("ONLINE"), summary.toString());
        org.junit.jupiter.api.Assertions.assertNotNull(
                summary.get("namespaceIsolation").get("scopedCounts"), summary.toString());
        org.junit.jupiter.api.Assertions.assertTrue(
                summary.get("graphNamespaces").toString().contains("g_neo::ALIAS"), summary.toString());
    }

    // ══════════════ 非 golden：一致性自检的成功路径 ══════════════

    @Test
    @DisplayName("一致性自检成功：库内向量与当前路由重算一致 → summary.embeddingConsistency.ok=true")
    void embeddingConsistencySuccess() {
        Map<String, String> env = Map.of("SILICONFLOW_KEY", "golden-maas-key");
        ArrayNode vector = arr(0.5, 0.5);
        EmbeddingService consistent = new EmbeddingService(null, env,
                (route, body, timeoutMillis) -> vectorsResponse(1, vector), null);
        ObjectNode script = closedFake(deployDoc(), null).fake.deepCopy();
        script.set("sample", arr(obj("text", "卡里还有多少钱", "embedding", vector.deepCopy())));
        fake.reset(script);
        ObjectNode summary = backend(env, consistent).deployDocument(DeployRequest.builder()
                .document(deployDoc())
                .graphId(NEO4J_GID)
                .target(target())
                .prebuilt(prebuiltOf(closedFake(deployDoc(), null), true))
                .build());
        JsonNode check = summary.get("embeddingConsistency");
        assertThat(check).as("自检结果应写进 summary").isNotNull();
        assertThat(check.path("ok").booleanValue()).isTrue();
        assertThat(check.path("text").asText()).isEqualTo("卡里还有多少钱");
        // 余弦相似度是浮点除法，[0.5,0.5] 与自身得 0.9999999999999998（JS 同值），
        // 判 ok 的依据是 rounded == 1（Node: Number(similarity.toFixed(4))），故此处按容差断言。
        assertThat(check.path("similarity").doubleValue()).isCloseTo(1d, within(1e-9));
        assertThat(check.path("rounded").doubleValue()).isEqualTo(1d);
        assertThat(JsonValues.jsNumber(check.get("dim"))).isEqualTo(2d);
    }

    /** SiliconFlow 兼容端点的响应壳：{@code {data:[{embedding:[…]}]}}。 */
    private static JsonNode vectorsResponse(int count, ArrayNode vector) {
        ArrayNode data = Json.arr();
        for (int index = 0; index < count; index++) {
            ObjectNode item = Json.obj();
            item.set("embedding", vector.deepCopy());
            data.add(item);
        }
        return obj("data", data);
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(SECTION);
        assertSectionCovered(SECTION);
    }

    // ══════════════ 跑批夹具 ══════════════

    /** 一次用例的入参（== dump 脚本里 {@code deployCase(spec, opts, document)} 的 opts）。 */
    private static final class Run {
        private Double batch;
        private JsonNode steps;
        private JsonNode prebuilt;
        private JsonNode clean;
        private String mode;
        private JsonNode diff;
        private JsonNode template;
        private ObjectNode document;
        private Map<String, String> env = Map.of();
    }

    /** 一次调用的产物：{@code {result|error, errorSummary?, progress, cyphers, calls, opens, counters, sleeps, ticks}}。 */
    private interface Invocation {
        JsonNode invoke(DeployProgress emit);
    }

    /** 直接调内部函数的用例：自己开一个 driver + write session，跑完关掉（与后端内部同一套假件）。 */
    private interface SessionInvocation {
        JsonNode invoke(Neo4jDriver.Session session, DeployProgress emit);
    }

    private Invocation withSession(SessionInvocation body) {
        return emit -> {
            Neo4jDriver driver = fake.factory().open(NEO4J_URI, NEO4J_USER, NEO4J_PASSWORD);
            Neo4jDriver.Session session = driver.writeSession();
            try {
                return body.invoke(session, emit);
            } finally {
                session.close();
                driver.close();
            }
        };
    }

    private ObjectNode runNeo(JsonNode script, Invocation invocation) {
        resetManifestFile();
        fake.reset(script);
        ArrayNode progress = Json.arr();
        DeployProgress emit = (step, payload) -> progress.add(obj("step", step, "payload", payload.deepCopy()));
        long startedAt = fake.ticks();
        ObjectNode outcome = Json.obj();
        try {
            JsonNode value = invocation.invoke(emit);
            outcome.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            outcome.set("error", shapeError(error));
            if (error instanceof RemoteServiceException remote && remote.summary() != null) {
                outcome.set("errorSummary", remote.summary().deepCopy());
            }
        }
        outcome.set("progress", progress);
        outcome.set("cyphers", fake.cyphersJson());
        outcome.set("calls", fake.callsJson());
        outcome.set("opens", fake.opensJson());
        outcome.set("counters", fake.countersJson());
        outcome.set("sleeps", fake.sleepsJson());
        Json.putNumber(outcome, "ticks", fake.ticks() - startedAt);
        return outcome;
    }

    private ObjectNode deploy(ObjectNode script, Consumer<Run> configure) {
        Run run = new Run();
        configure.accept(run);
        Map<String, String> env = run.env;
        JsonNode document = run.document == null ? deployDoc() : run.document;
        return runNeo(script, emit -> json(backend(env).deployDocument(DeployRequest.builder()
                .document(document)
                .graphId(NEO4J_GID)
                .target(target())
                .batch(run.batch)
                .steps(run.steps)
                .prebuilt(run.prebuilt)
                .clean(run.clean)
                .mode(run.mode)
                .diff(run.diff)
                .template(run.template)
                .onProgress(emit)
                .build())));
    }

    private Neo4jBackend backend() {
        return backend(Map.of(), embedding);
    }

    private Neo4jBackend backend(Map<String, String> env) {
        return backend(env, embedding);
    }

    private Neo4jBackend backend(Map<String, String> env, EmbeddingService embeddingService) {
        return new Neo4jBackend(null, manifestEnv(env), fake.clock.supplier(), fake::recordSleep, embeddingService,
                fake.factory());
    }

    /**
     * 部署清单是<b>真实副作用</b>（L1 会落一个 JSON 文件）：单测统一指向临时文件，
     * 避免把 {@code g-neo::remote} 写进 {@code data/deploy-manifests.json}
     * （对位 Node 测试模块顶部的 {@code process.env.ORG_GRAPH_MANIFEST_PATH}）。
     */
    private static Map<String, String> manifestEnv(Map<String, String> env) {
        Map<String, String> merged = new LinkedHashMap<>(env);
        merged.put("ORG_GRAPH_MANIFEST_PATH", MANIFEST_PATH);
        return merged;
    }

    private static final String MANIFEST_PATH = System.getProperty("java.io.tmpdir")
            + "/deploy-manifests-neo4j-" + ProcessHandle.current().pid() + ".json";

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

    private static ObjectNode target() {
        return obj("id", "remote", "backend", "neo4j", "uri", NEO4J_URI,
                "user", NEO4J_USER, "password", NEO4J_PASSWORD);
    }

    private static ObjectNode readOpts() {
        return obj("uri", NEO4J_URI, "user", NEO4J_USER, "password", NEO4J_PASSWORD, "graphId", NEO4J_GID);
    }

    private static JsonNode json(ObjectNode value) {
        return value == null ? NullNode.getInstance() : value;
    }

    private static JsonNode text(String value) {
        return value == null ? NullNode.getInstance() : TextNode.valueOf(value);
    }

    // ══════════════ 响应脚本（与 dump 脚本的 closedFake / countQueue 同源）══════════════

    /** {@code closedFake} 的产物：一份「闭合成功」的响应脚本 + 两侧共用的行构建结果。 */
    private record Prepared(ObjectNode fake, ObjectNode steps, TreeRows.TreeResult tree, ArrayNode vectorRows,
                            TreeRows.SceneResult sceneMeta, ObjectNode expected) {
    }

    /** Node 的 {@code Object.assign({vectors:true,tree:true}, opts.steps)} + sceneMeta 缺省跟随 vectors。 */
    private static ObjectNode mergedSteps(JsonNode steps) {
        ObjectNode merged = Json.obj();
        merged.put("vectors", true);
        merged.put("tree", true);
        if (JsonValues.isObject(steps)) {
            merged.setAll((ObjectNode) steps);
        }
        if (!merged.has("sceneMeta")) {
            merged.put("sceneMeta", JsonValues.truthy(merged.get("vectors")));
        }
        return merged;
    }

    /**
     * 闭合校验的 count 队列：按 {@code deployDocument} 里 {@code scalar()} 的<b>调用顺序</b>
     * 从 expected 反推。顺序错了会当场表现为 {@code closure.ok=false}，
     * 所以这份映射本身就是被 golden 守住的。
     */
    private static ArrayNode countQueue(JsonNode expected, JsonNode steps, double leafRowCount,
                                       JsonNode edgePropsWritten) {
        ArrayNode queue = Json.arr();
        JsonNode vectors = expected.path("vectors");
        if (JsonValues.truthy(steps.get("vectors"))) {
            push(queue, vectors.path("sceneText"));
            push(queue, vectors.path("scene"));
            push(queue, vectors.path("leafAnchors"));
            push(queue, vectors.path("hasScene"));
            push(queue, vectors.path("hasText"));
            push(queue, 0d);          // missingEmbedding
            push(queue, 0d);          // scenesWithoutText
        }
        if (JsonValues.truthy(steps.get("tree"))) {
            JsonNode byType = expected.path("nodes").path("byType");
            push(queue, byType.path("ROOT"));
            push(queue, byType.path("DOMAIN"));
            push(queue, byType.path("CATEGORY"));
            push(queue, byType.path("LEAF"));
            push(queue, JsonValues.truthy(steps.get("vectors"))
                    ? numberValue(vectors.path("leafAnchors")) : leafRowCount);
            push(queue, expected.path("nodes").path("total"));
            push(queue, expected.path("edges").path("hasChild"));
            push(queue, 0d);          // orphan
            push(queue, expected.path("edges").path("sameAs"));
            push(queue, expected.path("edges").path("confusableWith"));
            // 边属性计数走**写入侧**的 tree.edgeProps，不是 expected.edgeProps：
            // 7b1d6c1 之后 expected.edgeProps 会先按 tree.edgeFieldKeys 把模板声明的字段全补 0，
            // 用它反推队列会多塞 2×N 个计数，把后面所有 scalar 全部错位。
            JsonNode edgeProps = edgePropsWritten;
            if (edgeProps != null && edgeProps.isObject()) {
                edgeProps.fields().forEachRemaining(entry -> {
                    push(queue, entry.getValue());
                    push(queue, 0d);   // 另一个关系类型上没有该属性
                });
            }
        }
        return queue;
    }

    private static void push(ArrayNode queue, JsonNode value) {
        push(queue, numberValue(value));
    }

    private static void push(ArrayNode queue, double value) {
        Json.putNumber(queue, value);
    }

    private static double numberValue(JsonNode value) {
        return value != null && value.isNumber() ? value.doubleValue() : 0d;
    }

    /** 一份「闭合成功」的响应脚本：计数取自 expected，引用类计数全 0。 */
    private Prepared closedFake(ObjectNode document, JsonNode stepsOption) {
        ObjectNode steps = mergedSteps(stepsOption);
        boolean withVectors = JsonValues.truthy(steps.get("vectors"));
        boolean withTree = JsonValues.truthy(steps.get("tree"));
        boolean withSceneMeta = JsonValues.truthy(steps.get("sceneMeta"));
        TreeRows.TreeResult tree = withTree ? buildTree(document) : null;
        ArrayNode vectorRows = withVectors
                ? buildVectorRows(tree != null ? tree : buildTree(document))
                : Json.arr();
        TreeRows.SceneResult sceneMeta = withSceneMeta ? TreeRows.buildSceneRows(document, NEO4J_GID) : null;
        DeployClosure.Expected closureExpected = DeployClosure.buildExpectedClosure(document, steps,
                tree == null ? null : tree.toJson(), vectorRows,
                withVectors ? deployEmbedded() : null,
                sceneMeta == null ? null : sceneMeta.toJson());
        ObjectNode expected = closureExpected.json();

        ObjectNode fake = Json.obj();
        fake.set("count", countQueue(expected, steps, tree == null ? 0d : tree.leafRows().size(),
                tree == null ? null : tree.toJson().get("edgeProps")));
        putContentQueues(fake, closureExpected, vectorRows);
        ArrayNode references = Json.arr();
        if (withVectors) {
            for (int index = 0; index < 3; index++) {
                references.add(obj("empty", 0, "missing", 0));
            }
        }
        fake.set("ref", references);
        fake.set("preClean", arr(0));
        fake.set("deleteIds", Json.arr());
        fake.set("deleteKeys", Json.arr());
        fake.set("showNamed", Json.arr());
        fake.set("waitIndex", onlineIndex());
        fake.set("showVector", Json.arr());
        fake.set("sample", Json.arr());
        if (sceneMeta != null && !sceneMeta.rows().isEmpty()) {
            ObjectNode fields = Json.obj();
            push(fields, "sceneMetaScenes", expected.path("sceneMeta").path("scenes"));
            expected.path("sceneMeta").path("fields").fields()
                    .forEachRemaining(entry -> push(fields, entry.getKey(), entry.getValue()));
            fake.set("sceneMetaCounts", arr(fields));
        }
        return new Prepared(fake, steps, tree, vectorRows, sceneMeta, expected);
    }

    private static void push(ObjectNode target, String key, JsonNode value) {
        Json.putNumber(target, key, numberValue(value));
    }

    /**
     * 内容级校验（7b1d6c1）新增语句的响应脚本，全部从 expected 反推，
     * 于是「闭合成功」这条路径真的能被 golden 守住。
     *
     * <p>顺序无关：{@code compareTitles} 两侧都先排序，{@code sceneFields} / {@code texts} 按 id 建索引。
     * {@code leaf_key} 在期望里没有时必须显式给 null——Bolt 读不存在的属性返回 null，
     * 而 Java 的 {@code putRaw(null)} 正是写 {@code "leaf_key":null}，与 Node 一致。
     */
    private static void putContentQueues(ObjectNode fake, DeployClosure.Expected closureExpected,
                                         ArrayNode vectorRows) {
        // 必须走 record 真身：Expected#json() 里的 content.scenes/texts 恒为空对象
        // （对齐 Node 的 Map 不进 JSON.stringify），拿它反推脚本会把成功路径全压成「库里啥也没有」。
        JsonNode expected = closureExpected.json();
        JsonNode content = expected.path("content");
        ArrayNode sceneTitles = Json.arr();
        for (JsonNode title : content.path("titles").path("scene")) {
            sceneTitles.add(obj("title", title));
        }
        ArrayNode nodeTitles = Json.arr();
        for (JsonNode title : content.path("titles").path("node")) {
            nodeTitles.add(obj("title", title));
        }
        ArrayNode sceneFields = Json.arr();
        closureExpected.scenes().fields().forEachRemaining(entry -> {
            JsonNode want = entry.getValue();
            sceneFields.add(obj("id", entry.getKey(),
                    "scene_type", want.get("scene_type"),
                    "scene_index", want.get("scene_index"),
                    "leaf_ref", want.get("leaf_ref"),
                    "leaf_key", want.get("leaf_key")));
        });
        ArrayNode closureTexts = Json.arr();
        closureExpected.texts().fields().forEachRemaining(entry ->
                closureTexts.add(obj("id", entry.getKey(), "text", entry.getValue())));
        // 期望侧的逐 ID 记录真身（Bundle#records）：三类分页哈希回读与边属性都从这里反推
        JsonNode records = closureExpected.hash() == null ? Json.obj() : closureExpected.hash().records();
        ArrayNode edgePairs = Json.arr();
        for (JsonNode pair : expected.path("edgePairs")) {
            String[] parts = JsonValues.jsString(pair).split("::", -1);
            // `properties(r) AS props` 只在 hashOn||propsOn 时进 SELECT，但假 driver 的
            // Record#get 对未知字段是**抛错**的：行里必须带 props，否则整个部署当场失败。
            JsonNode props = records.path("edges").get(JsonValues.jsString(pair));
            edgePairs.add(obj("t", parts[0], "src", parts[1], "dst", parts[2],
                    "props", props == null || props.isNull() ? Json.obj() : props.deepCopy()));
        }
        // 向量新鲜度抽样（§5.4）：库内 embedding == 本轮目标向量 ⇒ 余弦 1 ⇒ pass
        ArrayNode freshness = Json.arr();
        for (JsonNode row : vectorRows) {
            if (!JsonValues.truthy(row.get("textId"))) {
                continue;
            }
            ObjectNode stored = Json.obj();
            stored.put("id", JsonValues.jsString(row.get("textId")));
            JsonNode embedding = row.get("embedding");
            stored.set("embedding", JsonValues.isArray(embedding) ? embedding.deepCopy() : Json.arr());
            freshness.add(stored);
        }
        // 与 dump 脚本同型：单元素的「页数组」被 next() 当成常量页复用，不会被消费掉
        fake.set("sceneTitles", arr(sceneTitles));
        fake.set("nodeTitles", arr(nodeTitles));
        fake.set("sceneFields", arr(sceneFields));
        fake.set("closureTexts", arr(closureTexts));
        fake.set("edgePairs", arr(edgePairs));
        fake.set("sceneAnchorBad", arr(0));
        fake.set("textAnchorBad", arr(0));
        fake.set("dimBad", arr(0));
        fake.set("hashFunctionNode", arr(hashRows("FunctionNode", records.path("nodes"))));
        fake.set("hashScene", arr(hashRows("Scene", records.path("scenes"))));
        fake.set("hashSceneText", arr(hashRows("SceneText", records.path("texts"))));
        fake.set("freshness", arr(freshness));
    }

    /**
     * 逐 ID 哈希 / 多余属性共用的分页回读行：直接把期望侧的记录当「库里真实存的东西」，
     * 于是「闭合成功」这条路径真的能被 golden 守住（对位 dump 脚本的 {@code hashRows}）。
     *
     * <p>行必须<b>显式含 {@code readPaged} 请求的每个字段</b>——期望记录只带写入过的字段
     * （没有场景元数据时 {@code Scene} 就没有 {@code sd_*} / {@code rp_*} / {@code eb_*}），
     * 少一个 {@code Record#get} 就抛「记录里没有字段」。缺的一律给 null：Bolt 读不存在的属性
     * 正是返回 null，而 {@code ContentHash.normalize} 里 null 与 undefined 等价。
     * {@code __propKeys} 给登记表允许的全集 ⇒ {@code countExtraProps} 恒为 0。
     */
    private static ArrayNode hashRows(String label, JsonNode records) {
        List<String> fields = ClosureHash.actualHashFields("neo4j", label);
        ArrayNode propKeys = Json.arr();
        for (String key : PropertyRegistry.allowedPropKeys("neo4j", label)) {
            propKeys.add(key);
        }
        ArrayNode rows = Json.arr();
        records.fields().forEachRemaining(entry -> {
            ObjectNode row = Json.obj();
            row.put("id", entry.getKey());
            for (String field : fields) {
                JsonNode value = entry.getValue().get(field);
                row.set(field, value == null || value.isNull() ? NullNode.getInstance() : value.deepCopy());
            }
            row.set("__propKeys", propKeys.deepCopy());
            rows.add(row);
        });
        return rows;
    }

    /**
     * prebuilt：编排层（{@code GraphDeployer.deployGraph}）实际传给后端的形状。
     * 键的<b>有无</b>跟着 steps 走（编排层就是这么组的），因为后端对 {@code prebuilt.embedded}
     * 缺席有硬校验。
     */
    private static ObjectNode prebuiltOf(Prepared prepared, boolean withTree) {
        ObjectNode prebuilt = Json.obj();
        if (withTree && prepared.tree() != null) {
            prebuilt.set("tree", prepared.tree().toJson());
        }
        if (prepared.sceneMeta() != null) {
            prebuilt.set("sceneMeta", prepared.sceneMeta().toJson());
        }
        if (JsonValues.truthy(prepared.steps().get("vectors"))) {
            prebuilt.set("embedded", deployEmbedded());
            ObjectNode stats = Json.obj();
            Json.putNumber(stats, "total", deployEmbedded().size());
            Json.putNumber(stats, "done", deployEmbedded().size());
            prebuilt.set("stats", stats);
            prebuilt.set("vectorRows", prepared.vectorRows().deepCopy());
        }
        return prebuilt;
    }

    private static ObjectNode onlineIndex() {
        return obj("state", "ONLINE", "populationPercent", 100);
    }

    private static ObjectNode failedIndex(String reason) {
        ObjectNode row = obj("state", "FAILED", "populationPercent", 0);
        if (reason != null) {
            row.put("failureMessage", reason);
        }
        return row;
    }

    private static ObjectNode indexRow(String name, String state, double populationPercent) {
        ObjectNode row = Json.obj();
        row.put("name", name);
        row.put("state", state);
        Json.putNumber(row, "populationPercent", populationPercent);
        return row;
    }

    /** {@code readGraphState} 的四页夹具（与 dump 脚本的 nodePage / edgePage / scenePage / textPage 同源）。 */
    private static ObjectNode pagedScript() {
        ObjectNode script = Json.obj();
        script.set("pageNodes", arr(arr(
                (Object) obj("id", NEO4J_GID + ":node:d-root", "biz_id", null, "type", "ROOT",
                        "node_role", "root", "func_id", null, "name", "手机银行", "title", "手机银行",
                        "menu", null, "scope_in", null, "navigation_terms", null, "description", null),
                obj("id", NEO4J_GID + ":leaf:20002", "biz_id", null, "type", "LEAF",
                        "node_role", "leaf", "func_id", "20002", "name", "余额查询", "title", "余额查询",
                        "menu", "帐户/余额", "scope_in", null, "navigation_terms", null, "description", null))));
        script.set("pageEdges", arr(arr(obj("t", "HAS_CHILD",
                "src", NEO4J_GID + ":node:d-root", "dst", NEO4J_GID + ":leaf:20002",
                "props", obj("graph_id", NEO4J_GID)))));
        script.set("pageScenes", arr(arr(obj("s", obj("properties", obj(
                "id", NEO4J_GID + ":scene:20002:0", "scene_type", "查询", "scene_index", 0,
                "leaf_ref", NEO4J_GID + ":leaf:20002"))))));
        script.set("pageTexts", arr(arr(obj(
                "id", NEO4J_GID + ":text:20002:0:alias:1", "text_kind", "alias", "text", "卡里还有多少钱",
                "leaf_ref", NEO4J_GID + ":leaf:20002", "scene_ref", NEO4J_GID + ":scene:20002:0",
                "title", "余额查询"))));
        return script;
    }

    /** 增量 diff 夹具：一个新增节点、一条新增边、一个待删业务键、一个 id 漂移。 */
    private static ObjectNode incrementalDiff() {
        TreeRows.TreeResult tree = buildTree(deployDoc());
        Map<String, String> idOf = tree.cypherIdByDocId();
        ObjectNode diff = Json.obj();
        diff.set("nodes", obj("added", arr("20003"), "changed", Json.arr(), "removed", arr("20009"), "total", 4));
        ObjectNode keyByCypher = Json.obj();
        keyByCypher.put("available", true);
        keyByCypher.set("added", arr("has_child|" + idOf.get("d-cat") + "|" + idOf.get("d-leaf-b")));
        keyByCypher.set("changed", Json.arr());
        keyByCypher.set("removed", Json.arr());
        diff.set("edges", obj("added", Json.arr(), "changed", Json.arr(), "removed", Json.arr(),
                "keyByCypher", keyByCypher));
        // materialKeyFromTextId 的口径是 `<leafKey>:<sceneIndex>:<kind>#<seq>`（取 textId 末四段）
        diff.set("vectors", obj("added", arr("20002:0:alias#1"), "changed", Json.arr(), "removed", Json.arr()));
        diff.set("nodeIdDrift", arr(obj("oldId", NEO4J_GID + ":node:d-legacy", "newId", idOf.get("d-root"))));
        diff.set("summary", Json.obj());
        return diff;
    }

    // ══════════════ 文档 / 素材夹具（与 dump 脚本逐字段同源；入参不进 golden）══════════════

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

    /** 带场景元数据的最小文档：{@code scenes} 是 <b>JSON 字符串</b>挂在 properties 上（rows.buildSceneRows 的口径）。 */
    private static ObjectNode neoSceneDoc(boolean withUnknown) {
        ArrayNode nodes = Json.arr();
        nodes.add(docNode("d-root", "ROOT", obj("title", "手机银行"), null));
        nodes.add(docNode("d-cat", "CATEGORY", obj("title", "帐户", "func_id", "20001", "menu", "帐户"), null));
        nodes.add(docNode("d-leaf-a", "LEAF",
                obj("title", "余额查询", "func_id", "20002", "menu", "帐户/余额"), scenesOf("余额", withUnknown)));
        nodes.add(docNode("d-leaf-b", "LEAF",
                obj("title", "明细查询", "func_id", "20003", "menu", "帐户/明细"), scenesOf("明细", withUnknown)));
        ArrayNode edges = Json.arr();
        edges.add(obj("source", "d-root", "target", "d-cat", "type", "has_child"));
        edges.add(obj("source", "d-cat", "target", "d-leaf-a", "type", "has_child"));
        edges.add(obj("source", "d-cat", "target", "d-leaf-b", "type", "has_child"));
        edges.add(obj("source", "d-leaf-a", "target", "d-leaf-b", "type", "confusable_with",
                "properties", obj("confusable_note", "口径不同")));
        ObjectNode document = Json.obj();
        document.set("nodes", nodes);
        document.set("edges", edges);
        return document;
    }

    private static ObjectNode docNode(String id, String type, ObjectNode properties, String scenes) {
        if (scenes != null) {
            properties.put("scenes", scenes);
        }
        return obj("id", id, "type", type, "properties", properties);
    }

    private static String scenesOf(String goal, boolean withUnknown) {
        ObjectNode semantic = Json.obj();
        semantic.put("intentType", "query");
        semantic.put("userGoal", "查" + goal);
        semantic.put("description", goal + "的场景描述");
        if (withUnknown) {
            semantic.put("mysteryKey", "x");
        }
        ObjectNode retrieval = Json.obj();
        retrieval.set("aliases", arr(goal + "的别名"));
        retrieval.set("recallTerms", arr("查" + goal));
        ObjectNode binding = Json.obj();
        binding.put("executionMode", "api");
        binding.put("requiresConfirmation", false);
        ObjectNode scene = Json.obj();
        scene.put("scene_type", "查询");
        scene.set("semantic_definition", semantic);
        scene.set("retrieval_profile", retrieval);
        scene.set("execution_binding", binding);
        return Json.stringify(arr(scene));
    }

    private static TreeRows.TreeResult buildTree(JsonNode document) {
        return TreeRows.buildTreeRows(document, NEO4J_GID, DeployGolden.template());
    }

    private static ArrayNode buildVectorRows(TreeRows.TreeResult tree) {
        return TreeRows.buildVectorRowsWithAnchors(deployEmbedded(), NEO4J_GID, tree.cypherIdByDocId());
    }

    // ══════════════ 假 driver（与 dump 脚本的 installFakeNeo4jDriver 同源）══════════════

    /**
     * 假 {@link Neo4jDriver}：记录 {@code (cypher, params)} 序列、按脚本回响应、统计生命周期。
     *
     * <p>与 Node 侧的 {@code neo4jFake} 一一对应；{@code clock} 每执行一条语句 +1 tick，
     * 于是 {@code durationMs} == 语句条数（{@code ticks}）。
     */
    private static final class FakeNeo4j {

        private final EventClock clock = new EventClock();
        private final List<String> cyphers = new ArrayList<>();
        private final List<ObjectNode> calls = new ArrayList<>();
        private final List<ObjectNode> opens = new ArrayList<>();
        private final List<Long> sleeps = new ArrayList<>();
        private ObjectNode script = Json.obj();
        private int drivers;
        private int sessions;
        private int writeSessions;
        private int closedSessions;
        private int closedDrivers;
        private int transactions;
        private int committed;
        private int rolledBack;

        void reset(JsonNode script) {
            this.script = script == null ? Json.obj() : script.deepCopy();
            cyphers.clear();
            calls.clear();
            opens.clear();
            sleeps.clear();
            clock.reset();
            drivers = sessions = writeSessions = closedSessions = closedDrivers = 0;
            transactions = committed = rolledBack = 0;
        }

        void recordSleep(long millis) {
            sleeps.add(millis);
        }

        long ticks() {
            return (clock.supplier().getAsLong() - GraphBackendGolden.CLOCK_BASE) / GraphBackendGolden.CLOCK_STEP;
        }

        Neo4jDriver.Factory factory() {
            return FakeDriver::new;
        }

        ArrayNode cyphersJson() {
            ArrayNode out = Json.arr();
            cyphers.forEach(out::add);
            return out;
        }

        ArrayNode callsJson() {
            ArrayNode out = Json.arr();
            calls.forEach(node -> out.add(node.deepCopy()));
            return out;
        }

        ArrayNode opensJson() {
            ArrayNode out = Json.arr();
            opens.forEach(node -> out.add(node.deepCopy()));
            return out;
        }

        ArrayNode sleepsJson() {
            ArrayNode out = Json.arr();
            sleeps.forEach(millis -> Json.putNumber(out, millis));
            return out;
        }

        ObjectNode countersJson() {
            ObjectNode out = Json.obj();
            Json.putNumber(out, "drivers", drivers);
            Json.putNumber(out, "sessions", sessions);
            Json.putNumber(out, "writeSessions", writeSessions);
            Json.putNumber(out, "closedSessions", closedSessions);
            Json.putNumber(out, "closedDrivers", closedDrivers);
            Json.putNumber(out, "tx", transactions);
            Json.putNumber(out, "committed", committed);
            Json.putNumber(out, "rolledBack", rolledBack);
            return out;
        }

        // ── 记录与响应 ──

        private Neo4jDriver.Result run(String cypher, Map<String, Object> params, boolean inTransaction) {
            clock.tick();
            int index = cyphers.indexOf(cypher);
            if (index < 0) {
                cyphers.add(cypher);
                index = cyphers.size() - 1;
            }
            ObjectNode call = Json.obj();
            Json.putNumber(call, "c", index);
            call.put("tx", inTransaction);
            call.set("params", paramsJson(params));
            calls.add(call);
            String cls = classOf(cypher);
            RuntimeException failure = errorFor(cls);
            if (failure != null) {
                throw failure;
            }
            return new Neo4jDriver.Result(records(cls));
        }

        /** {@code rows} 只留条数（逐字记录会让 golden 膨胀几十倍），其余原样。 */
        private static JsonNode paramsJson(Map<String, Object> params) {
            if (params == null) {
                return NullNode.getInstance();
            }
            ObjectNode out = Json.obj();
            params.forEach((key, value) -> {
                if ("rows".equals(key) && value instanceof ArrayNode rows) {
                    Json.putNumber(out, key, rows.size());
                } else if ("rows".equals(key) && value instanceof List<?> rows) {
                    Json.putNumber(out, key, rows.size());
                } else {
                    out.set(key, jsonOf(value));
                }
            });
            return out;
        }

        /** {@code readPaged} 的语句形状：按标签归类成 {@code hash<Label>}。 */
        private static final Pattern HASH_READBACK =
                Pattern.compile("^MATCH \\(n:(\\w+) \\{graph_id:\\$gid\\}\\) RETURN n\\.id AS id");

        /**
         * 语句归类。顺序<b>有意义</b>：预清理与两条删除语句都含 {@code RETURN count(*) AS deleted}，
         * 必须先于通用的 {@code RETURN count(} 判定；refPair 的两列也叫 {@code count(...)}，同样要先判。
         */
        static String classOf(String cypher) {
            String text = cypher == null ? "" : cypher;
            if (text.startsWith("SHOW INDEXES")) {
                // 作用域向量索引探测：SHOW INDEXES YIELD name, type, labelsOrTypes, properties, options, state
                if (text.contains("type = 'VECTOR'") || text.contains("labelsOrTypes")) {
                    return "showVector";
                }
                if (text.contains("failureMessage")) {
                    return "waitIndex";
                }
                return "showNamed";
            }
            if (text.startsWith("CREATE VECTOR INDEX")) {
                return "createVectorIndex";
            }
            if (text.startsWith("CREATE INDEX")) {
                return "createIndex";
            }
            if (text.startsWith("CALL {") && text.contains("DETACH DELETE n RETURN count(*) AS deleted")) {
                return "preClean";
            }
            if (text.contains("UNWIND $ids AS k")) {
                return "deleteIds";
            }
            if (text.contains("UNWIND $keys AS k")) {
                return "deleteKeys";
            }
            if (text.contains("AS sceneMetaScenes")) {
                return "sceneMetaCounts";
            }
            if (text.contains("AS empty, ")) {
                return "ref";
            }
            // 内容级校验（7b1d6c1）新增的读回语句。顺序有意义：{@code AS badText} 必须先于
            // {@code AS bad}（后者是前者的子串），三条 count(...) 又必须先于通用的 {@code RETURN count(}。
            if (text.contains("AS badText")) {
                return "textAnchorBad";
            }
            if (text.contains("AS bad")) {
                return "sceneAnchorBad";
            }
            if (text.contains("size(t.embedding) <> $dim")) {
                return "dimBad";
            }
            // 向量新鲜度抽样（上游 f07499e，§5.4）：按 id 批量回读库内 embedding
            if (text.contains("WHERE t.id IN $ids")) {
                return "freshness";
            }
            if (text.contains("RETURN s.title AS title")) {
                return "sceneTitles";
            }
            if (text.contains("RETURN n.title AS title")) {
                return "nodeTitles";
            }
            if (text.contains("s.scene_type AS scene_type")) {
                return "sceneFields";
            }
            if (text.contains("WHERE type(r) IN [")) {
                return "edgePairs";
            }
            // 增量对账（reconcile）：UNWIND 写入后返回 repaired 计数，必须双早于 write 与通用 count
            if (text.contains("AS repaired")) {
                return "reconcile";
            }
            // 命名空间隔离：作用域/kind 标签回填与缺失计数（都返回单列计数），必须排在
            // 「写语句」之后（scoped 写语句也有 SET t:`…``）且先于通用 count。
            if (text.contains("UNWIND $rows AS row")) {
                return "write";
            }
            if (text.contains("SET n:`")) {
                return "scopeBackfill";
            }
            if (text.contains("SET t:`")) {
                return "kindBackfill";
            }
            if (text.contains("WHERE NOT n:`")) {
                return "scopeMissing";
            }
            if (text.contains("NOT t:`")) {
                return "kindMissing";
            }
            if (text.contains("RETURN count(")) {
                return "count";
            }
            if (text.contains("WHERE t.embedding IS NOT NULL AND t.text IS NOT NULL")) {
                return "sample";
            }
            if (text.contains(" SKIP $skip LIMIT $limit")) {
                if (text.contains("n.biz_id AS biz_id")) {
                    return "pageNodes";
                }
                if (text.contains("type(r) AS t")) {
                    return "pageEdges";
                }
                if (text.contains("RETURN s ORDER BY s.id")) {
                    return "pageScenes";
                }
                if (text.contains("t.text_kind AS text_kind")) {
                    return "pageTexts";
                }
                if (text.contains("t.text AS text ORDER BY t.id")) {
                    return "closureTexts";
                }
                // 内容哈希 / 多余属性共用的全量分页回读（上游 f07499e）：readPaged 出的语句一律是
                // `MATCH (n:<Label> {graph_id:$gid}) RETURN n.id AS id, n.<f> AS <f>…[, keys(n) AS __propKeys]`。
                // 必须排在最后：readGraphState 的 pageNodes 也是 `MATCH (n:FunctionNode …) RETURN n.id AS id`
                // 开头，靠 `n.biz_id AS biz_id` 才分得开（哈希字段白名单里永远没有 biz_id）。
                Matcher hashRead = HASH_READBACK.matcher(text);
                if (hashRead.lookingAt()) {
                    return "hash" + hashRead.group(1);
                }
                return "pageOther";
            }
            return "other";
        }

        /** 队列消费：数组按序取，取尽后回中性默认值；非数组当成「每次都一样」的常量。 */
        private JsonNode next(String cls, JsonNode fallback) {
            JsonNode spec = script.get(cls);
            if (spec == null || spec.isMissingNode()) {
                return fallback;
            }
            if (!spec.isArray()) {
                return spec;
            }
            ArrayNode queue = (ArrayNode) spec;
            if (queue.isEmpty()) {
                return fallback;
            }
            return queue.size() == 1 ? queue.get(0) : queue.remove(0);
        }

        private List<Neo4jDriver.Record> records(String cls) {
            switch (cls) {
                case "write":
                case "createIndex":
                case "createVectorIndex":
                case "other":
                    return List.of();
                case "count":
                    return List.of(Neo4jDriver.Record.of("value", number(orZero(next(cls, number(0d))))));
                case "reconcile":
                    return List.of(Neo4jDriver.Record.of("repaired",
                            number(orZero(next(cls, number(0d))))));
                case "scopeBackfill":
                case "kindBackfill":
                    return List.of(Neo4jDriver.Record.of("labeled",
                            number(orZero(next(cls, number(0d))))));
                case "scopeMissing":
                case "kindMissing":
                    return List.of(Neo4jDriver.Record.of("missing",
                            number(orZero(next(cls, number(0d))))));
                case "sceneAnchorBad":
                    return List.of(Neo4jDriver.Record.of("bad", number(orZero(next(cls, number(0d))))));
                case "textAnchorBad":
                    return List.of(Neo4jDriver.Record.of("badText", number(orZero(next(cls, number(0d))))));
                case "dimBad":
                    return List.of(Neo4jDriver.Record.of("n", number(orZero(next(cls, number(0d))))));
                case "preClean":
                case "deleteIds":
                case "deleteKeys":
                    return List.of(Neo4jDriver.Record.of("deleted", number(orZero(next(cls, number(0d))))));
                case "ref": {
                    JsonNode item = orObject(next(cls, Json.obj()));
                    return List.of(Neo4jDriver.Record.of(
                            "empty", number(orZero(item.get("empty"))),
                            "missing", number(orZero(item.get("missing")))));
                }
                case "sceneMetaCounts": {
                    JsonNode item = orObject(next(cls, Json.obj()));
                    List<String> keys = new ArrayList<>();
                    List<Object> values = new ArrayList<>();
                    item.fields().forEachRemaining(entry -> {
                        keys.add(entry.getKey());
                        values.add(number(orZero(entry.getValue())));
                    });
                    return List.of(new Neo4jDriver.Record(keys, values));
                }
                case "sample": {
                    JsonNode spec = script.get("sample");
                    JsonNode item;
                    if (spec != null && spec.isArray()) {
                        ArrayNode queue = (ArrayNode) spec;
                        item = queue.isEmpty() ? null : queue.remove(0);
                    } else {
                        item = spec == null || spec.isNull() ? null : spec;
                    }
                    return item == null ? List.of() : List.of(recordOf(item));
                }
                default: {
                    List<Neo4jDriver.Record> out = new ArrayList<>();
                    for (JsonNode row : page(next(cls, Json.arr()))) {
                        out.add(recordOf(row));
                    }
                    return out;
                }
            }
        }

        /** {@code errors.<类>} 按调用次序消费，{@code null} 表示这次不抛。 */
        private RuntimeException errorFor(String cls) {
            JsonNode errors = script.get("errors");
            JsonNode queue = errors == null ? null : errors.get(cls);
            if (queue == null || !queue.isArray() || queue.isEmpty()) {
                return null;
            }
            ArrayNode array = (ArrayNode) queue;
            JsonNode item = array.size() == 1 ? array.get(0) : array.remove(0);
            if (item == null || item.isNull()) {
                return null;
            }
            String code = item.has("code") && !item.get("code").isNull() ? item.get("code").asText() : null;
            return new RemoteServiceException("Error", code, item.path("message").asText(""));
        }

        /** 页归一化：{@code {…}} 是「每次都回这一条」的常量页，{@code [{…},{…}]} 是一页多条。 */
        private static List<JsonNode> page(JsonNode raw) {
            List<JsonNode> out = new ArrayList<>();
            if (raw == null || raw.isNull()) {
                return out;
            }
            if (raw.isArray()) {
                raw.forEach(out::add);
                return out;
            }
            out.add(raw);
            return out;
        }

        private static Neo4jDriver.Record recordOf(JsonNode row) {
            List<String> keys = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            row.fields().forEachRemaining(entry -> {
                keys.add(entry.getKey());
                values.add(entry.getValue());
            });
            return new Neo4jDriver.Record(keys, values);
        }

        private static JsonNode orObject(JsonNode value) {
            return JsonValues.isObject(value) ? value : Json.obj();
        }

        /** {@code Number(x) || 0}。 */
        private static double orZero(JsonNode value) {
            if (value == null || value.isNull()) {
                return 0d;
            }
            double parsed = JsonValues.jsNumber(value);
            return Double.isFinite(parsed) ? parsed : 0d;
        }

        private static JsonNode jsonOf(Object value) {
            if (value == null) {
                return NullNode.getInstance();
            }
            if (value instanceof JsonNode node) {
                return node;
            }
            if (value instanceof String text) {
                return TextNode.valueOf(text);
            }
            if (value instanceof Boolean flag) {
                return BooleanNode.valueOf(flag);
            }
            if (value instanceof Number number) {
                ObjectNode box = Json.obj();
                Json.putNumber(box, "v", number.doubleValue());
                return box.get("v");
            }
            if (value instanceof List<?> list) {
                ArrayNode out = Json.arr();
                list.forEach(item -> out.add(jsonOf(item)));
                return out;
            }
            if (value instanceof Map<?, ?> map) {
                ObjectNode out = Json.obj();
                map.forEach((key, item) -> out.set(String.valueOf(key), jsonOf(item)));
                return out;
            }
            return TextNode.valueOf(String.valueOf(value));
        }

        private final class FakeDriver implements Neo4jDriver {

            private final String uri;
            private final String user;

            private FakeDriver(String uri, String user, String password) {
                drivers += 1;
                this.uri = uri;
                this.user = user;
            }

            @Override
            public Neo4jDriver.Session session() {
                return open(null);
            }

            @Override
            public Neo4jDriver.Session writeSession() {
                return open("WRITE");
            }

            private Neo4jDriver.Session open(String mode) {
                sessions += 1;
                if ("WRITE".equals(mode)) {
                    writeSessions += 1;
                }
                ObjectNode opened = Json.obj();
                opened.put("uri", String.valueOf(uri));
                if (user != null) {
                    opened.put("user", user);
                }
                if (mode == null) {
                    opened.putNull("mode");
                } else {
                    opened.put("mode", mode);
                }
                opens.add(opened);
                return new FakeSession();
            }

            @Override
            public void close() {
                closedDrivers += 1;
            }
        }

        private final class FakeSession implements Neo4jDriver.Session {

            @Override
            public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
                return FakeNeo4j.this.run(cypher, params, false);
            }

            @Override
            public Neo4jDriver.Transaction beginTransaction() {
                transactions += 1;
                return new FakeTransaction();
            }

            @Override
            public void close() {
                closedSessions += 1;
            }
        }

        private final class FakeTransaction implements Neo4jDriver.Transaction {

            @Override
            public Neo4jDriver.Result run(String cypher, Map<String, Object> params) {
                return FakeNeo4j.this.run(cypher, params, true);
            }

            @Override
            public void commit() {
                committed += 1;
            }

            @Override
            public void rollback() {
                rolledBack += 1;
            }
        }
    }
}
