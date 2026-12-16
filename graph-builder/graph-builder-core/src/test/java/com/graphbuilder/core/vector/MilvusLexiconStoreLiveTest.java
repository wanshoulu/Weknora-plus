package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployGolden;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.backend.TreeRows;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 词表 collection 的<b>真库</b>联调（docs/07-milvus-keyword-recall.md §10.3 的 A1 / A3 ~ A11 / A14）。
 *
 * <p>默认<b>跳过</b>：只给了 {@code MILVUS_LIVE_URL}（或 {@code -DmilvusLiveUrl}）才跑，
 * 与 {@code NodeParityTest}「找不到语料就跳过而不是红」同一口径——CI 上没有 Milvus 不该失败。
 *
 * <pre>
 * scripts/milvus-standalone.sh up
 * MILVUS_LIVE_URL=http://localhost:19530 mvn -pl graph-builder-core test \
 *     -Dtest=MilvusLexiconStoreLiveTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * <p>⚠ 用独立 collection（缺省 {@code graph_scene_text_lexicon_livetest}）与独立 {@code graph_id}，
 * 跑完自动 drop（{@code MILVUS_LIVE_KEEP=1} 可保留人工查看），<b>绝不触碰</b> {@code graph_scene_text}
 * 与生产词表 collection。
 *
 * <p>本类是 §10.3 里「必须打真库才能验」的那一半：单测用假传输层钉住请求形状，
 * 但「服务端是否真的接受 Java 构造的建表载荷」「upsert/delete/count 是否真的收敛」
 * 只有真库能回答。用例按 {@code @Order} 串成一条增量时间线（全量 → 改 → 加 → 删 → 重跑 → 脏数据）。
 */
@DisplayName("词表存储：真 Milvus 2.6.0 联调（A1 / A3 ~ A11 / A14）")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MilvusLexiconStoreLiveTest {

    private static final String DEFAULT_COLLECTION = "graph_scene_text_lexicon_livetest";
    private static final String GRAPH_ID = "live/lexicon-it/org-graph-v1";
    private static final String OTHER_GRAPH_ID = "live/lexicon-it/org-graph-v2";

    private static MilvusLexiconStore store;
    private static String collection;

    @BeforeAll
    static void connect() {
        String url = firstNonBlank(System.getProperty("milvusLiveUrl"), System.getenv("MILVUS_LIVE_URL"));
        Assumptions.assumeTrue(!url.isEmpty(),
                "未给 MILVUS_LIVE_URL（或 -DmilvusLiveUrl），跳过真库联调");
        collection = firstNonBlank(System.getenv("MILVUS_LIVE_LEXICON_COLLECTION"), DEFAULT_COLLECTION);
        ObjectNode options = Json.obj();
        options.put("url", url);
        options.put("collection", collection);
        store = MilvusLexiconStore.create(options, env(), new JdkTransport(),
                System::currentTimeMillis, millis -> {
                });
        List<String> existing = new ArrayList<>();
        store.client().listCollections().forEach(item -> existing.add(JsonValues.jsString(item)));
        if (existing.contains(collection)) {
            store.client().dropCollection(collection);
        }
    }

    @AfterAll
    static void tearDown() {
        if (store == null) {
            return;
        }
        try {
            if (System.getenv("MILVUS_LIVE_KEEP") == null) {
                List<String> existing = new ArrayList<>();
                store.client().listCollections().forEach(item -> existing.add(JsonValues.jsString(item)));
                if (existing.contains(collection)) {
                    store.client().dropCollection(collection);
                }
            }
        } finally {
            store.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("A1/A3/A4/A16：首次同步自动建表，Java 载荷被真服务端接受，行数 == 场景数")
    void fullSyncCreatesAndFills() {
        ObjectNode document = documentV1();
        ObjectNode result = store.sync(args(GRAPH_ID, document), null);

        assertThat(result.path("created").asBoolean()).as("首次部署即建表，无需人工介入").isTrue();
        assertThat(result.path("provider").asText()).isEqualTo(MilvusLexiconStore.PROVIDER);
        assertThat(result.path("collection").asText()).isEqualTo(collection);
        assertThat(result.path("dim").asInt()).isEqualTo(LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        assertThat(result.path("expected").asInt()).isEqualTo(3);
        assertThat(result.path("upserted").asInt()).isEqualTo(3);
        assertThat(result.path("pruned").asInt()).isZero();
        assertThat(result.path("remaining").asInt()).isEqualTo(3);
        // A4：真库行数 == sceneMeta.rows.length（不是 Scene 顶点数，§4.4）
        assertThat(store.count(countArgs(GRAPH_ID)))
                .isEqualTo(TreeRows.buildSceneRows(document, GRAPH_ID).rows().size());

        // A1 / A16 的强形态：真服务端 describe 回来的 schema 就是 §3.2 那 14 个字段
        JsonNode data = describe();
        List<JsonNode> fields = fields(data);
        List<String> names = new ArrayList<>();
        for (JsonNode field : fields) {
            names.add(field.path("name").asText());
        }
        assertThat(names).containsExactlyInAnyOrderElementsOf(LexiconRows.LEXICON_ENTITY_FIELDS);
        List<String> partitionKeys = new ArrayList<>();
        for (JsonNode field : fields) {
            if (field.path("partitionKey").asBoolean(false)) {
                partitionKeys.add(field.path("name").asText());
            }
        }
        assertThat(partitionKeys).containsExactly("graph_id");
        assertThat(data.path("enableDynamicField").asBoolean(true)).isFalse();
        assertThat(data.path("partitionsNum").asInt()).isEqualTo(16);
        assertThat(fieldParam(vectorField(fields), "dim"))
                .isEqualTo(String.valueOf(LexiconRows.DEFAULT_PLACEHOLDER_DIM));
        for (String name : LexiconRows.LEXICON_ARRAY_FIELDS) {
            JsonNode field = named(fields, name);
            assertThat(field.path("type").asText()).as("%s 的类型", name).isEqualTo("Array");
            assertThat(fieldParam(field, "max_capacity"))
                    .isEqualTo(String.valueOf(LexiconRows.ARRAY_MAX_CAPACITY));
            assertThat(fieldParam(field, "max_length")).isEqualTo("512");
        }
        assertThat(data.path("indexes").toString()).contains("placeholder_idx").contains("L2");
    }

    @Test
    @Order(2)
    @DisplayName("A9/A10/A11：全量拉词表 —— 原文直通、零素材场景也有行、Array 已 unwrap")
    void readAllReturnsVerbatimLexicon() {
        ArrayNode rows = store.readAll(countArgs(GRAPH_ID));

        assertThat(rows).hasSize(3);
        ObjectNode byFuncId = indexByFuncId(rows);
        // A10：关键词 / 关键词组与文档原文逐字相同（未归一化、未去重、词组未拆）
        assertThat(JsonValues.stringList(byFuncId.get("F002").get("rp_recall_term_sets")))
                .containsExactly("药店、定点", "医保 定点 药店");
        assertThat(JsonValues.stringList(byFuncId.get("F001").get("rp_aliases")))
                .containsExactly("查卡号", "卡号是多少");
        assertThat(byFuncId.get("F001").path("desc").asText()).isEqualTo("查卡号");
        assertThat(byFuncId.get("F001").path("menu").asText()).isEqualTo("账户管理");
        assertThat(byFuncId.get("F001").path("scene_type").asText()).isEqualTo("QUERY");
        assertThat(byFuncId.get("F001").path("scene_index").isNumber()).isTrue();
        // A9：零素材场景在图库里没有 Scene 顶点，但词表里有行（有意的增强）
        JsonNode bare = byFuncId.get("F003");
        assertThat(bare).as("零素材场景仍产出词表行").isNotNull();
        assertThat(bare.path("title").asText()).isEqualTo("零素材功能");
        for (String field : LexiconRows.LEXICON_ARRAY_FIELDS) {
            assertThat(bare.get(field)).as("%s 缺席写空数组", field).isEmpty();
        }
        assertThat(bare.path("desc").asText()).isEmpty();
        // 投影里没有 graph_id 与占位向量
        List<String> keys = new ArrayList<>();
        rows.get(0).fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyElementsOf(LexiconRows.LEXICON_FIELDS);
    }

    @Test
    @Order(3)
    @DisplayName("A5：改一个关键词 ⇒ 同 pk 整行覆盖，行数不变、旧值不残留")
    void incrementalKeywordChange() {
        ObjectNode document = documentV2();
        ObjectNode result = store.sync(args(GRAPH_ID, document), null);

        assertThat(result.path("created").asBoolean()).isFalse();
        assertThat(result.path("expected").asInt()).isEqualTo(3);
        assertThat(result.path("remaining").asInt()).isEqualTo(3);
        assertThat(result.path("pruned").asInt()).isZero();

        ObjectNode byFuncId = indexByFuncId(store.readAll(countArgs(GRAPH_ID)));
        assertThat(JsonValues.stringList(byFuncId.get("F001").get("rp_recall_terms")))
                .as("新关键词已写入")
                .containsExactly("卡号", "卡片编号");
        assertThat(byFuncId.get("F001").path("desc").asText()).isEqualTo("查卡号（已更新）");
        assertThat(JsonValues.stringList(byFuncId.get("F001").get("rp_aliases")))
                .as("同一行的其它字段被整行覆盖，不会残留旧值")
                .containsExactly("查卡号", "卡号是多少");
    }

    @Test
    @Order(4)
    @DisplayName("A7：加一个场景 ⇒ expected +1，upsert 覆盖全量")
    void incrementalSceneAdded() {
        ObjectNode document = documentV3();
        ObjectNode result = store.sync(args(GRAPH_ID, document), null);

        assertThat(result.path("expected").asInt()).isEqualTo(4);
        assertThat(result.path("upserted").asInt()).isEqualTo(4);
        assertThat(result.path("pruned").asInt()).isZero();
        assertThat(result.path("remaining").asInt()).isEqualTo(4);
        assertThat(indexByFuncId(store.readAll(countArgs(GRAPH_ID))).has("F004")).isTrue();
    }

    @Test
    @Order(5)
    @DisplayName("A6：删一个场景 ⇒ pruned == 1，remaining == expected")
    void incrementalSceneRemoved() {
        ObjectNode document = documentV4();
        ObjectNode result = store.sync(args(GRAPH_ID, document), null);

        assertThat(result.path("expected").asInt()).isEqualTo(3);
        assertThat(result.path("pruned").asInt()).isEqualTo(1);
        assertThat(result.path("examined").asInt()).isEqualTo(4);
        assertThat(result.path("remaining").asInt()).isEqualTo(3);
        assertThat(indexByFuncId(store.readAll(countArgs(GRAPH_ID))).has("F004"))
                .as("被删场景的行已清掉").isFalse();
    }

    @Test
    @Order(6)
    @DisplayName("A8：同一文档重复部署 ⇒ pruned == 0、remaining 不变（幂等）")
    void repeatedDeployIsIdempotent() {
        ObjectNode document = documentV4();
        ObjectNode first = store.sync(args(GRAPH_ID, document), null);
        ObjectNode second = store.sync(args(GRAPH_ID, document), null);

        assertThat(first.path("pruned").asInt()).isZero();
        assertThat(second.path("pruned").asInt()).isZero();
        assertThat(second.path("remaining").asInt()).isEqualTo(first.path("remaining").asInt()).isEqualTo(3);
        assertThat(second.path("upserted").asInt()).isEqualTo(3);
        assertThat(Json.stringify(store.readAll(countArgs(GRAPH_ID))))
                .isEqualTo(Json.stringify(store.readAll(countArgs(GRAPH_ID))));
    }

    @Test
    @Order(7)
    @DisplayName("A14：一条 513 字节的关键词 ⇒ 抛错且库里行数不变（无半成品）")
    void overlongKeywordLeavesStoreUntouched() {
        double before = store.count(countArgs(GRAPH_ID));
        ObjectNode document = documentWithLongAlias();

        assertThatThrownBy(() -> store.sync(args(GRAPH_ID, document), null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_LEXICON_VALUE_TOO_LONG");
                    assertThat(error.getMessage()).contains("rp_aliases").contains("字节=513");
                });
        assertThat(store.count(countArgs(GRAPH_ID)))
                .as("校验在 build 阶段完成，库里保持上一版词表不变")
                .isEqualTo(before);
    }

    @Test
    @Order(8)
    @DisplayName("多图谱隔离：另一个 graph_id 的行不被本图谱的 prune 触碰（partition key）")
    void isolatesGraphIds() {
        ObjectNode other = DeployGolden.sceneDoc(nodes(DeployGolden.sceneNode("LEAF:other",
                DeployGolden.overrides("func_id", "G001", "title", "另一图谱的功能"))));
        ObjectNode synced = store.sync(args(OTHER_GRAPH_ID, other), null);
        assertThat(synced.path("expected").asInt()).isEqualTo(1);

        ObjectNode mine = store.sync(args(GRAPH_ID, documentV4()), null);
        assertThat(mine.path("examined").asInt()).as("listPks 的 filter 必带 graph_id").isEqualTo(3);
        assertThat(mine.path("pruned").asInt()).isZero();
        assertThat(store.count(countArgs(OTHER_GRAPH_ID))).isEqualTo(1d);
        assertThat(store.count(countArgs(GRAPH_ID))).isEqualTo(3d);
        assertThat(store.readAll(countArgs(OTHER_GRAPH_ID))).hasSize(1);
    }

    // ── 文档夹具：一条增量时间线 ──

    /** v1：两个有素材的场景 + 一个零素材场景（A9）。 */
    private static ObjectNode documentV1() {
        return DeployGolden.sceneDoc(nodes(
                DeployGolden.sceneNode("LEAF:a", null),
                node("LEAF:b", scene("QUERY", "医保定点药店查询",
                        new String[]{"定点药店"}, new String[]{"药店", "定点"},
                        new String[]{"药店、定点", "医保 定点 药店"}, new String[]{"充值"}),
                        "func_id", "F002", "title", "定点药店查询", "menu", "医保/药店"),
                node("LEAF:c", scene("DO", "", new String[]{}, new String[]{}, new String[]{}, new String[]{}),
                        "func_id", "F003", "title", "零素材功能", "menu", "")));
    }

    /** v2：只改 F001 的关键词与描述（A5）。 */
    private static ObjectNode documentV2() {
        ObjectNode document = documentV1();
        JsonNode node = document.path("nodes").get(0);
        ((ObjectNode) node.path("properties")).put("scenes", Json.write(scenes(
                scene("QUERY", "查卡号（已更新）",
                        new String[]{"查卡号", "卡号是多少"}, new String[]{"卡号", "卡片编号"},
                        new String[]{"查卡号"}, new String[]{"查余额"}))));
        return document;
    }

    /** v3：v2 + 一个新功能（A7）。 */
    private static ObjectNode documentV3() {
        ArrayNode nodes = (ArrayNode) documentV2().get("nodes");
        nodes.add(node("LEAF:d", scene("CHANGE", "修改预留手机号",
                new String[]{"改手机号"}, new String[]{"手机号"}, new String[]{"预留、手机号"}, new String[]{}),
                "func_id", "F004", "title", "修改预留手机号", "menu", "账户/安全"));
        return DeployGolden.sceneDoc(nodes);
    }

    /** v4：v3 去掉 F004（A6 / A8）。 */
    private static ObjectNode documentV4() {
        return documentV2();
    }

    /** 一条 513 字节的别名 ⇒ 触发 §3.5 的硬失败（A14）。 */
    private static ObjectNode documentWithLongAlias() {
        return DeployGolden.sceneDoc(nodes(node("LEAF:bad", scene("QUERY", "说明",
                new String[]{"a".repeat(LexiconRows.ARRAY_ELEMENT_MAX_LENGTH + 1)},
                new String[]{}, new String[]{}, new String[]{}), "func_id", "F001", "title", "脏数据")));
    }

    private static ObjectNode args(String graphId, ObjectNode document) {
        ObjectNode args = Json.obj();
        args.put("graphId", graphId);
        args.set("document", document);
        args.set("sceneMetaRows", TreeRows.buildSceneRows(document, graphId).rows());
        return args;
    }

    private static ObjectNode countArgs(String graphId) {
        ObjectNode args = Json.obj();
        args.put("graphId", graphId);
        return args;
    }

    private static JsonNode describe() {
        JsonNode described = store.client().describeCollection(collection);
        return JsonValues.truthy(described.get("data")) ? described.get("data") : described;
    }

    private static ObjectNode indexByFuncId(ArrayNode rows) {
        ObjectNode index = Json.obj();
        for (JsonNode row : rows) {
            index.set(row.path("func_id").asText(), (ObjectNode) row);
        }
        return index;
    }

    private static List<JsonNode> fields(JsonNode data) {
        List<JsonNode> fields = new ArrayList<>();
        data.path("fields").forEach(fields::add);
        return fields;
    }

    private static JsonNode named(List<JsonNode> fields, String name) {
        for (JsonNode field : fields) {
            if (name.equals(field.path("name").asText())) {
                return field;
            }
        }
        throw new AssertionError("describe 里没有字段 " + name);
    }

    private static JsonNode vectorField(List<JsonNode> fields) {
        return named(fields, LexiconRows.PLACEHOLDER_VECTOR_FIELD);
    }

    /** describe 的两种方言（{@code params:[{key,value}]} 与 {@code elementTypeParams:{…}}）都认。 */
    private static String fieldParam(JsonNode field, String key) {
        JsonNode params = field.path("params");
        if (params.isArray()) {
            for (JsonNode item : params) {
                if (key.equals(item.path("key").asText())) {
                    return item.path("value").asText();
                }
            }
            return "";
        }
        JsonNode direct = field.path("elementTypeParams").path(key);
        return direct.isMissingNode() || direct.isNull() ? "" : direct.asText();
    }

    private static ObjectNode node(String id, JsonNode scene, String... overrides) {
        ObjectNode properties = DeployGolden.overrides("scenes", Json.write(scenes(scene)));
        for (int index = 0; index + 1 < overrides.length; index += 2) {
            properties.put(overrides[index], overrides[index + 1]);
        }
        return DeployGolden.sceneNode(id, properties);
    }

    private static ObjectNode scene(String sceneType, String description,
                                    String[] aliases, String[] terms, String[] termSets, String[] negatives) {
        ObjectNode semantic = Json.obj();
        semantic.put("description", description);
        ObjectNode retrieval = Json.obj();
        retrieval.set("aliases", strings(aliases));
        retrieval.set("recallTerms", strings(terms));
        retrieval.set("recallTermSets", strings(termSets));
        retrieval.set("negativeExamples", strings(negatives));
        ObjectNode block = Json.obj();
        block.put("scene_type", sceneType);
        block.set("semantic_definition", semantic);
        block.set("retrieval_profile", retrieval);
        return block;
    }

    private static ArrayNode scenes(JsonNode... items) {
        ArrayNode list = Json.arr();
        for (JsonNode item : items) {
            list.add(item);
        }
        return list;
    }

    private static ArrayNode strings(String[] values) {
        ArrayNode list = Json.arr();
        for (String value : values) {
            list.add(value);
        }
        return list;
    }

    private static ArrayNode nodes(JsonNode... items) {
        ArrayNode list = Json.arr();
        for (JsonNode item : items) {
            list.add(item);
        }
        return list;
    }

    private static Map<String, String> env() {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        for (String key : new String[]{"MILVUS_DB", "MILVUS_TOKEN", "MILVUS_USER", "MILVUS_PASSWORD"}) {
            String value = System.getenv(key);
            if (value != null && !value.isEmpty()) {
                env.put(key, value);
            }
        }
        return env;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    /** 最小 JDK 传输实现：core 不依赖 server 的 {@code JdkHttpTransport}，联调用自带一个。 */
    private static final class JdkTransport implements HttpTransport {

        private final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        @Override
        public Result exchange(Request request) {
            HttpRequest.BodyPublisher publisher = request.body() == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(request.url()))
                    .timeout(Duration.ofMillis(Math.max(1_000L, request.timeoutMillis())))
                    .method(request.method(), publisher);
            request.headers().forEach(builder::header);
            try {
                HttpResponse<String> response = client.send(builder.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new Result(response.statusCode(), response.body());
            } catch (IOException failure) {
                throw new HttpTransportException(failure.getMessage(), failure, false);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new HttpTransportException("请求被中断", failure, true);
            }
        }
    }
}
