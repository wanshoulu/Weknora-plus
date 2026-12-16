package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.backend.DeployGolden;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.backend.TreeRows;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import com.graphbuilder.core.vector.VectorStoreGolden.Handler;
import com.graphbuilder.core.vector.VectorStoreGolden.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import static com.graphbuilder.core.vector.VectorStoreGolden.ok;
import static com.graphbuilder.core.vector.VectorStoreGolden.okData;
import static com.graphbuilder.core.vector.VectorStoreGolden.router;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 词表存储层的单测（docs/07-milvus-keyword-recall.md §10.1 的 L7 ~ L12 / L17 + §5.2 的同步算法）。
 *
 * <p>每个写库用例都比「发出的 REST 子路径序列 + 请求体」：词表这条链路的错误不会立刻暴露，
 * 而是等下一次 {@code ensure} 才发现 schema 对不上、或等检索侧拉词表才发现少了一列，
 * 排查成本极高，所以请求形状必须逐个钉住。
 *
 * <p>建表载荷与实体键序这两段<b>对服务端的冻结契约</b>另走 golden（{@code lexiconSchema} 段），
 * 重算方式见 {@link LexiconGolden} 类注释。
 */
@DisplayName("Milvus 词表存储：建表载荷 / ensure 校验 / sync 全量增量 / readAll unwrap / 门禁")
class MilvusLexiconStoreTest {

    private static final String URL = "http://mv:19530";
    private static final String BASE_COLLECTION = "graph_scene_text";
    private static final String COLLECTION = "graph_scene_text_lexicon";
    private static final String GRAPH_ID = DeployGolden.GRAPH_ID;
    private static final LongConsumer NO_SLEEP = millis -> {
    };

    @AfterAll
    static void allCasesCovered() {
        LexiconGolden.assertSectionCovered("lexiconSchema");
        LexiconGolden.flushDump();
    }

    // ══════════════ L7：建表载荷 ══════════════

    @Test
    @DisplayName("L7：buildLexiconCollectionSchema 的载荷逐字节钉住（max_length / dim 都是字符串）")
    void buildsCreatePayload() {
        ObjectNode defaults = Json.obj();
        defaults.put("collectionName", COLLECTION);
        LexiconGolden.assertCase("lexiconSchema", "default",
                MilvusClient.buildLexiconCollectionSchema(defaults));

        ObjectNode dimOverride = Json.obj();
        dimOverride.put("collectionName", COLLECTION);
        Json.putNumber(dimOverride, "dim", 8);
        LexiconGolden.assertCase("lexiconSchema", "dimOverride",
                MilvusClient.buildLexiconCollectionSchema(dimOverride));

        ObjectNode partitions = Json.obj();
        partitions.put("collectionName", COLLECTION);
        Json.putNumber(partitions, "numPartitions", 32);
        LexiconGolden.assertCase("lexiconSchema", "numPartitionsOverride",
                MilvusClient.buildLexiconCollectionSchema(partitions));

        // 关键不变式（golden 之外的直白断言，改 schema 时最先炸的就是这几条）
        JsonNode payload = MilvusClient.buildLexiconCollectionSchema(defaults);
        ArrayNode fields = (ArrayNode) payload.path("schema").path("fields");
        assertThat(fields).hasSize(14);
        List<String> names = new ArrayList<>();
        for (JsonNode field : fields) {
            names.add(field.path("fieldName").asText());
        }
        assertThat(names).containsExactlyElementsOf(LexiconRows.LEXICON_ENTITY_FIELDS);
        assertThat(payload.path("schema").path("autoID").asBoolean()).isFalse();
        assertThat(payload.path("schema").path("enableDynamicField").asBoolean()).isFalse();
        assertThat(fields.get(0).path("isPrimary").asBoolean()).isTrue();
        assertThat(fields.get(1).path("isPartitionKey").asBoolean()).isTrue();
        assertThat(fields.get(3).path("dataType").asText()).isEqualTo("Int32");
        for (int index = 9; index <= 12; index++) {
            assertThat(fields.get(index).path("dataType").asText()).as("rp_* 的类型").isEqualTo("Array");
            assertThat(fields.get(index).path("elementDataType").asText()).isEqualTo("VarChar");
            assertThat(fields.get(index).path("elementTypeParams").path("max_capacity").asText())
                    .isEqualTo(String.valueOf(LexiconRows.ARRAY_MAX_CAPACITY));
            assertThat(fields.get(index).path("elementTypeParams").path("max_length").asText())
                    .isEqualTo(String.valueOf(LexiconRows.ARRAY_ELEMENT_MAX_LENGTH));
        }
        assertThat(fields.get(13).path("elementTypeParams").path("dim").asText())
                .isEqualTo(String.valueOf(LexiconRows.DEFAULT_PLACEHOLDER_DIM));
        assertThat(payload.path("indexParams")).hasSize(1);
        assertThat(payload.path("indexParams").get(0).path("indexName").asText())
                .isEqualTo(LexiconRows.PLACEHOLDER_INDEX_NAME);
        assertThat(payload.path("indexParams").get(0).path("metricType").asText())
                .isEqualTo(LexiconRows.PLACEHOLDER_METRIC);
        assertThat(payload.path("indexParams").get(0).path("params").path("index_type").asText())
                .isEqualTo(LexiconRows.PLACEHOLDER_INDEX_TYPE);
        assertThat(payload.path("params").path("numPartitions").asInt()).isEqualTo(16);
        assertThat(payload.path("schema").path("fields").toString())
                .as("占位向量之外不建任何索引")
                .doesNotContain("INVERTED");
    }

    // ══════════════ ensure ══════════════

    @Test
    @DisplayName("ensure：collection 不存在则按 golden 载荷建表，随后 load 到就绪")
    void ensureCreatesCollection() {
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of());

        ObjectNode result = store.ensure(null);

        assertThat(result.path("provider").asText()).isEqualTo(MilvusLexiconStore.PROVIDER);
        assertThat(result.path("collection").asText()).isEqualTo(COLLECTION);
        assertThat(result.path("created").asBoolean()).isTrue();
        assertThat(result.path("dim").asInt()).isEqualTo(LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        assertThat(result.path("loadState").asText()).isEqualTo("LoadStateLoaded");
        assertThat(paths(transport)).containsExactly("collections/list", "collections/create",
                "collections/get_load_state");
        JsonNode createBody = body(transport, "collections/create");
        assertThat(createBody.path("collectionName").asText()).isEqualTo(COLLECTION);
        assertThat(createBody.path("schema").path("fields")).hasSize(14);
    }

    @Test
    @DisplayName("ensure：collection 已存在且 schema 相符 ⇒ 不建表（幂等），只补一次 load")
    void ensureReusesExistingCollection() {
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4")));
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of());

        ObjectNode result = store.ensure(null);

        assertThat(result.path("created").asBoolean()).isFalse();
        assertThat(paths(transport)).containsExactly("collections/list", "collections/describe",
                "collections/get_load_state");
    }

    @Test
    @DisplayName("L8：已存在的 collection 少一个字段 ⇒ MILVUS_SCHEMA_MISMATCH，不自愈")
    void ensureRejectsSchemaDrift() {
        List<String> drifted = new ArrayList<>(LexiconRows.LEXICON_ENTITY_FIELDS);
        drifted.remove("menu");
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(drifted, true, "4")));
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of());

        assertThatThrownBy(() -> store.ensure(null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_SCHEMA_MISMATCH");
                    assertThat(error.getMessage()).contains(COLLECTION).contains("menu");
                    assertThat(error.body().path("missing").toString()).contains("menu");
                });
        assertThat(paths(transport)).doesNotContain("collections/create");
    }

    @Test
    @DisplayName("ensure：既有 collection 的 rp_* max_capacity 小于本版 ⇒ MILVUS_SCHEMA_MISMATCH，不静默重建")
    void ensureRejectsSmallArrayCapacity() {
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4", 128)));
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of());

        assertThatThrownBy(() -> store.ensure(null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_SCHEMA_MISMATCH");
                    assertThat(error.getMessage()).contains("max_capacity=128");
                    assertThat(error.body().path("actualCapacity").asInt()).isEqualTo(128);
                    assertThat(error.body().path("requiredCapacity").asInt())
                            .isEqualTo(LexiconRows.ARRAY_MAX_CAPACITY);
                });
        assertThat(paths(transport)).doesNotContain("collections/create", "collections/drop");
    }

    @Test
    @DisplayName("ensure：graph_id 不是 partition key ⇒ MILVUS_PARTITION_KEY_MISSING（多图谱隔离靠它）")
    void ensureRejectsMissingPartitionKey() {
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, false, "4")));
        FakeTransport transport = new FakeTransport(router(routes));

        assertThatThrownBy(() -> store(transport, Map.of()).ensure(null))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("MILVUS_PARTITION_KEY_MISSING"));
    }

    @Test
    @DisplayName("ensure：占位向量维度不符 ⇒ MILVUS_DIM_MISMATCH（改维度就得重写全部行）")
    void ensureRejectsDimMismatch() {
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "8")));
        FakeTransport transport = new FakeTransport(router(routes));

        assertThatThrownBy(() -> store(transport, Map.of()).ensure(null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_DIM_MISMATCH");
                    assertThat(error.body().path("actualDim").asInt()).isEqualTo(8);
                    assertThat(error.body().path("targetDim").asInt()).isEqualTo(4);
                });
    }

    @Test
    @DisplayName("ensure：并发建表时 create 失败但复查发现已存在 ⇒ 吞掉失败继续（与 MilvusStore 同范式）")
    void ensureSurvivesConcurrentCreate() {
        AtomicInteger listed = new AtomicInteger();
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) ->
                listed.getAndIncrement() == 0 ? okData(Json.arr()) : okData(names(COLLECTION)));
        routes.put("collections/create", (url, request, index) ->
                Outcome.text(500, "{\"message\":\"already exists\"}"));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4")));
        FakeTransport transport = new FakeTransport(router(routes));

        ObjectNode result = store(transport, Map.of()).ensure(null);

        assertThat(result.path("created").asBoolean()).isFalse();
        assertThat(listed.get()).isEqualTo(2);
    }

    // ══════════════ sync：全量 upsert + prune + 自校验 ══════════════

    @Test
    @DisplayName("A3：全量同步 ⇒ 建表 / upsert 全量 / prune 空 / count 自校验通过")
    void syncsAllRows() {
        ObjectNode document = twoSceneDocument();
        AtomicInteger queried = new AtomicInteger();
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        routes.put("entities/query", (url, request, index) -> queried.getAndIncrement() == 0
                ? okData(pkRows(existingPks(document)))
                : okData(countRow(2)));
        FakeTransport transport = new FakeTransport(router(routes));
        RecordingProgress progress = new RecordingProgress();
        MilvusLexiconStore store = store(transport, Map.of());

        ObjectNode result = store.sync(syncArgs(GRAPH_ID, document), progress);

        assertThat(result.path("provider").asText()).isEqualTo(MilvusLexiconStore.PROVIDER);
        assertThat(result.path("collection").asText()).isEqualTo(COLLECTION);
        assertThat(result.path("created").asBoolean()).isTrue();
        assertThat(result.path("dim").asInt()).isEqualTo(LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        assertThat(result.path("expected").asInt()).isEqualTo(2);
        assertThat(result.path("upserted").asInt()).isEqualTo(2);
        assertThat(result.path("batches").asInt()).isEqualTo(1);
        assertThat(result.path("effectiveBatch").asInt()).isEqualTo(100);
        assertThat(result.path("pruned").asInt()).isZero();
        assertThat(result.path("examined").asInt()).isEqualTo(2);
        assertThat(result.path("remaining").asInt()).isEqualTo(2);
        assertThat(paths(transport)).containsExactly("collections/list", "collections/create",
                "collections/get_load_state", "entities/upsert", "entities/query", "entities/query");

        JsonNode upsert = body(transport, "entities/upsert");
        assertThat(upsert.path("collectionName").asText()).isEqualTo(COLLECTION);
        assertThat(upsert.path("data")).hasSize(2);
        JsonNode first = upsert.path("data").get(0);
        List<String> keys = new ArrayList<>();
        first.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).as("漏字段是静默的（2.6.0 实测），只能在写入侧保证 14 个键齐全")
                .containsExactlyElementsOf(LexiconRows.LEXICON_ENTITY_FIELDS);
        assertThat(first.path("graph_id").asText()).isEqualTo(GRAPH_ID);
        assertThat(first.path("placeholder_vector")).hasSize(LexiconRows.DEFAULT_PLACEHOLDER_DIM);

        // listPks 的 filter 必须带 partition key；count 必须 Strong 一致性
        assertThat(body(transport, "entities/query", 0).path("filter").asText())
                .isEqualTo("graph_id == " + Json.quote(GRAPH_ID));
        assertThat(body(transport, "entities/query", 0).path("consistencyLevel").asText()).isEqualTo("Strong");
        assertThat(body(transport, "entities/query", 1).path("outputFields").toString()).contains("count(*)");
        assertThat(progress.events).hasSize(1);
        assertThat(progress.events.get(0).path("done").asInt()).isEqualTo(2);
        assertThat(progress.events.get(0).path("total").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("L9：库里有 3 个 pk、本轮期望 2 个 ⇒ 只删差集那 1 个")
    void prunesOnlyStaleRows() {
        ObjectNode document = twoSceneDocument();
        List<String> expected = existingPks(document);
        String stale = GRAPH_ID + ":scene:F999:0";
        List<String> inStore = new ArrayList<>(expected);
        inStore.add(stale);
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4")));
        AtomicInteger queried = new AtomicInteger();
        routes.put("entities/query", (url, request, index) -> queried.getAndIncrement() == 0
                ? okData(pkRows(inStore))
                : okData(countRow(2)));
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of());

        ObjectNode result = store.sync(syncArgs(GRAPH_ID, document), null);

        assertThat(result.path("pruned").asInt()).isEqualTo(1);
        assertThat(result.path("examined").asInt()).isEqualTo(3);
        assertThat(result.path("remaining").asInt()).isEqualTo(2);
        assertThat(body(transport, "entities/delete").path("filter").asText())
                .isEqualTo("pk in [" + Json.quote(stale) + "]");
        assertThat(paths(transport)).containsExactly("collections/list", "collections/describe",
                "collections/get_load_state", "entities/upsert", "entities/query", "entities/delete",
                "entities/query");
    }

    @Test
    @DisplayName("L10：写完 count ≠ 期望 ⇒ MILVUS_LEXICON_MISMATCH（绝不静默）")
    void failsOnCountMismatch() {
        ObjectNode document = twoSceneDocument();
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        AtomicInteger queried = new AtomicInteger();
        routes.put("entities/query", (url, request, index) -> queried.getAndIncrement() == 0
                ? okData(pkRows(existingPks(document)))
                : okData(countRow(1)));
        FakeTransport transport = new FakeTransport(router(routes));

        assertThatThrownBy(() -> store(transport, Map.of()).sync(syncArgs(GRAPH_ID, document), null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_LEXICON_MISMATCH");
                    assertThat(error.getMessage()).contains("期望=2").contains("实际=1");
                    assertThat(error.body().path("collection").asText()).isEqualTo(COLLECTION);
                });
    }

    @Test
    @DisplayName("L5：字段超长 ⇒ 抛错且一个写请求都不发（库里保持上一版词表不变）")
    void rejectsOverlongValueBeforeAnyWrite() {
        ObjectNode document = DeployGolden.sceneDoc(nodes(DeployGolden.sceneNode("LEAF:long",
                DeployGolden.overrides("title", "字".repeat(171)))));
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(names(COLLECTION)));
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4")));
        FakeTransport transport = new FakeTransport(router(routes));

        assertThatThrownBy(() -> store(transport, Map.of()).sync(syncArgs(GRAPH_ID, document), null))
                .isInstanceOfSatisfying(RemoteServiceException.class, error -> {
                    assertThat(error.code()).isEqualTo("MILVUS_LEXICON_VALUE_TOO_LONG");
                    assertThat(error.body().path("field").asText()).isEqualTo("title");
                    assertThat(error.body().path("bytes").asInt()).isEqualTo(513);
                });
        assertThat(paths(transport))
                .as("校验在 build 阶段完成，upsert / delete 一个都不发")
                .noneMatch(path -> path.startsWith("entities/"));
    }

    @Test
    @DisplayName("L12：首批 408 ⇒ 批大小减半、用更小的批重试同一起点，并透 downshift 进度")
    void halvesBatchOn408() {
        ObjectNode document = DeployGolden.sceneDoc(nodes(DeployGolden.sceneNode("LEAF:multi",
                DeployGolden.overrides("scenes", DeployGolden.scenesText("multiScene")))));
        AtomicInteger upserts = new AtomicInteger();
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        routes.put("entities/upsert", (url, request, index) ->
                upserts.getAndIncrement() == 0 ? Outcome.text(408, "Request Timeout") : ok());
        routes.put("entities/query", (url, request, index) -> {
            JsonNode body = Json.read(request.body());
            return body.path("outputFields").get(0).asText().equals("count(*)")
                    ? okData(countRow(3))
                    : okData(pkRows(List.of()));
        });
        FakeTransport transport = new FakeTransport(router(routes));
        RecordingProgress progress = new RecordingProgress();
        MilvusLexiconStore store = store(transport, Map.of());
        ObjectNode args = syncArgs(GRAPH_ID, document);
        Json.putNumber(args, "batch", 2);

        ObjectNode result = store.sync(args, progress);

        assertThat(result.path("expected").asInt()).isEqualTo(3);
        assertThat(result.path("upserted").asInt()).isEqualTo(3);
        assertThat(result.path("batches").asInt()).isEqualTo(3);
        assertThat(result.path("effectiveBatch").asInt()).isEqualTo(1);
        assertThat(upserts.get()).as("1 次失败 + 3 次单行成功").isEqualTo(4);
        assertThat(progress.events).hasSize(4);
        assertThat(progress.events.get(0).path("extra").path("downshift").asInt()).isEqualTo(1);
        assertThat(progress.events.get(0).path("done").asInt()).isZero();
        assertThat(progress.events.get(3).path("done").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("无 document 且无 sceneMetaRows ⇒ skipped=no-document，既不写也不 prune（零 HTTP）")
    void skipsWithoutDocument() {
        FakeTransport transport = new FakeTransport(router(baseRoutes()));
        ObjectNode args = Json.obj();
        args.put("graphId", GRAPH_ID);

        ObjectNode result = store(transport, Map.of()).sync(args, null);

        assertThat(result.path("skipped").asText()).isEqualTo("no-document");
        assertThat(result.path("provider").asText()).isEqualTo(MilvusLexiconStore.PROVIDER);
        assertThat(transport.callCount()).isZero();
    }

    @Test
    @DisplayName("缺 graphId ⇒ MILVUS_GRAPH_ID_REQUIRED（filter 必须带 partition key）")
    void requiresGraphId() {
        FakeTransport transport = new FakeTransport(router(baseRoutes()));
        MilvusLexiconStore store = store(transport, Map.of());

        assertThatThrownBy(() -> store.sync(Json.obj(), null))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("MILVUS_GRAPH_ID_REQUIRED"));
        assertThatThrownBy(() -> store.count(Json.obj()))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("MILVUS_GRAPH_ID_REQUIRED"));
        assertThatThrownBy(() -> store.readAll(Json.obj()))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isEqualTo("MILVUS_GRAPH_ID_REQUIRED"));
    }

    @Test
    @DisplayName("batch 上限钳在 500（词表行比 SceneText 重，缺省 100 而不是 500）")
    void clampsUpsertBatch() {
        ObjectNode document = twoSceneDocument();
        Map<String, Handler> routes = baseRoutes();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        routes.put("entities/query", (url, request, index) -> {
            JsonNode body = Json.read(request.body());
            return body.path("outputFields").get(0).asText().equals("count(*)")
                    ? okData(countRow(2))
                    : okData(pkRows(existingPks(document)));
        });
        FakeTransport transport = new FakeTransport(router(routes));
        MilvusLexiconStore store = store(transport, Map.of("MILVUS_UPSERT_BATCH", "5000"));
        ObjectNode args = syncArgs(GRAPH_ID, document);
        Json.putNumber(args, "batch", 5000);

        ObjectNode result = store.sync(args, null);

        assertThat(result.path("effectiveBatch").asInt()).isEqualTo(500);
    }

    // ══════════════ readAll / unwrap ══════════════

    @Test
    @DisplayName("L17：readAll 把 Array 字段的嵌套 proto-JSON unwrap 成纯数组，标量原样")
    void readAllUnwrapsArrayFields() {
        ArrayNode rows = Json.arr();
        rows.add(protoRow());
        Map<String, Handler> routes = baseRoutes();
        routes.put("entities/query", (url, request, index) -> okData(rows));
        FakeTransport transport = new FakeTransport(router(routes));

        ArrayNode all = store(transport, Map.of()).readAll(readArgs());

        assertThat(all).hasSize(1);
        JsonNode row = all.get(0);
        assertThat(JsonValues.stringList(row.get("rp_aliases"))).containsExactly("药店、定点", "医保 定点 药店");
        assertThat(row.get("rp_recall_terms")).as("Data:null ⇒ 空数组").isEmpty();
        assertThat(JsonValues.stringList(row.get("rp_recall_term_sets"))).containsExactly("已是纯数组");
        assertThat(row.get("rp_negative_examples")).as("内层 data 为空 ⇒ 空数组").isEmpty();
        assertThat(row.path("title").asText()).isEqualTo("退款管理");
        assertThat(row.path("func_id").asText()).isEqualTo("F001");
        assertThat(row.path("menu").asText()).as("空串标量不受 unwrap 影响").isEmpty();
        assertThat(row.path("scene_index").asInt()).isZero();
        assertThat(row.path("scene_index").isNumber()).as("序号保持数字类型，检索侧要按它排序").isTrue();
        List<String> keys = new ArrayList<>();
        row.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyElementsOf(LexiconRows.LEXICON_FIELDS);

        JsonNode query = body(transport, "entities/query");
        assertThat(query.path("filter").asText()).isEqualTo("graph_id == " + Json.quote(GRAPH_ID));
        assertThat(query.path("consistencyLevel").asText()).isEqualTo("Strong");
        assertThat(query.path("limit").asInt()).isEqualTo(1000);
        assertThat(query.path("offset").asInt()).isZero();
        List<String> projected = new ArrayList<>();
        query.path("outputFields").forEach(field -> projected.add(field.asText()));
        assertThat(projected).containsExactlyElementsOf(LexiconRows.LEXICON_FIELDS);
        assertThat(projected).as("占位向量与 partition key 都不投影")
                .doesNotContain(LexiconRows.PLACEHOLDER_VECTOR_FIELD, "graph_id");
    }

    @Test
    @DisplayName("readAll：整页满时用 offset 翻页，去重后不重复计入")
    void readAllPages() {
        ArrayNode page1 = Json.arr();
        page1.add(protoRow());
        ObjectNode second = protoRow();
        second.put("pk", GRAPH_ID + ":scene:F002:0");
        page1.add(second);
        ArrayNode page2 = Json.arr();
        page2.add(second);
        AtomicInteger queried = new AtomicInteger();
        Map<String, Handler> routes = baseRoutes();
        routes.put("entities/query", (url, request, index) ->
                okData(queried.getAndIncrement() == 0 ? page1 : page2));
        FakeTransport transport = new FakeTransport(router(routes));
        ObjectNode args = readArgs();
        Json.putNumber(args, "pageSize", 2);

        ArrayNode all = store(transport, Map.of()).readAll(args);

        assertThat(all).hasSize(2);
        assertThat(queried.get()).as("第二页只有 1 行 < limit ⇒ 停止翻页").isEqualTo(2);
        assertThat(body(transport, "entities/query", 1).path("offset").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("L17：unwrapArray 的三种输入形态（proto-JSON / Data:null / 已是纯数组）")
    void unwrapArrayShapes() {
        assertThat(JsonValues.stringList(MilvusLexiconStore.unwrapArray(
                Json.read("{\"Data\":{\"StringData\":{\"data\":[\"a\",\"b\"]}}}")))).containsExactly("a", "b");
        assertThat(MilvusLexiconStore.unwrapArray(Json.read("{\"Data\":null}"))).isEmpty();
        assertThat(JsonValues.stringList(MilvusLexiconStore.unwrapArray(Json.read("[\"a\"]")))).containsExactly("a");
        assertThat(MilvusLexiconStore.unwrapArray(null)).isEmpty();
        assertThat(MilvusLexiconStore.unwrapArray(TextNode.valueOf("不是数组也不是对象"))).isEmpty();
        assertThat(JsonValues.stringList(MilvusLexiconStore.unwrapArray(
                Json.read("{\"Data\":{\"LongData\":{\"data\":[1,2]}}}")))).containsExactly("1", "2");
        assertThat(JsonValues.stringList(MilvusLexiconStore.unwrapArray(
                Json.read("{\"Data\":[\"直接是数组\"]}")))).containsExactly("直接是数组");
        assertThat(MilvusLexiconStore.unwrapArray(Json.read("{\"Data\":{}}"))).isEmpty();
    }

    // ══════════════ L11：门禁与配置 ══════════════

    @Test
    @DisplayName("L11：provider != milvus，或宿主自定义了 milvus 实现 ⇒ resolveLexiconStore 返回 null 且零 HTTP")
    void gatesLexiconStoreResolution() {
        FakeTransport transport = new FakeTransport(router(baseRoutes()));

        VectorStores nativeStores = new VectorStores(transport, Map.of());
        assertThat(nativeStores.resolveLexiconStore(target("neo4j-native"))).isNull();
        assertThat(nativeStores.resolveLexiconStore(target(null))).as("provider 缺省 = neo4j-native").isNull();
        assertThat(nativeStores.resolveLexiconStore(null)).isNull();

        VectorStores customStores = new VectorStores(transport, Map.of());
        customStores.registerVectorStore("milvus", new FakeAnnStore());
        assertThat(customStores.resolveLexiconStore(target("milvus")))
                .as("自定义实现指向的未必是 Milvus，词表不能盲写")
                .isNull();

        assertThat(transport.callCount()).as("门禁在发任何请求之前").isZero();

        MilvusLexiconStore resolved = nativeStores.resolveLexiconStore(target("milvus"));
        assertThat(resolved).isNotNull();
        assertThat(resolved.collection()).isEqualTo(COLLECTION);
        assertThat(resolved.dim()).isEqualTo(LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        assertThat(transport.callCount()).as("解析只构造对象，不发请求").isZero();
    }

    @Test
    @DisplayName("命名与配置：派生 <collection>_lexicon，显式值 > 环境变量 > 派生名（U-5）")
    void resolvesCollectionAndDim() {
        assertThat(MilvusLexiconStore.deriveCollection(BASE_COLLECTION)).isEqualTo(COLLECTION);
        assertThat(MilvusLexiconStore.deriveCollection("")).isEqualTo(COLLECTION);
        assertThat(MilvusLexiconStore.deriveCollection(null)).isEqualTo(COLLECTION);

        FakeTransport transport = new FakeTransport(router(baseRoutes()));
        // 显式 target.vector.lexiconCollection 优先
        ObjectNode explicit = target("milvus");
        ((ObjectNode) explicit.get("vector")).put("lexiconCollection", "custom_lexicon");
        assertThat(MilvusLexiconStore.fromTarget(explicit, Map.of(), transport, clock(), NO_SLEEP).collection())
                .isEqualTo("custom_lexicon");
        // 其次环境变量
        assertThat(MilvusLexiconStore.fromTarget(target("milvus"),
                Map.of("MILVUS_LEXICON_COLLECTION", "env_lexicon", "MILVUS_LEXICON_DIM", "8"),
                transport, clock(), NO_SLEEP).collection()).isEqualTo("env_lexicon");
        assertThat(MilvusLexiconStore.fromTarget(target("milvus"),
                Map.of("MILVUS_LEXICON_DIM", "8"), transport, clock(), NO_SLEEP).dim()).isEqualTo(8d);
        // 最后派生：target.vector.collection 优先，其次 MILVUS_COLLECTION，都没有则 graph_scene_text
        assertThat(MilvusLexiconStore.fromTarget(target("milvus"),
                Map.of("MILVUS_COLLECTION", "scene_v2"), transport, clock(), NO_SLEEP).collection())
                .as("target.vector.collection 显式在场时压过环境变量")
                .isEqualTo(COLLECTION);
        assertThat(MilvusLexiconStore.fromTarget(bareTarget("milvus"),
                Map.of("MILVUS_COLLECTION", "scene_v2"), transport, clock(), NO_SLEEP).collection())
                .isEqualTo("scene_v2_lexicon");
        assertThat(MilvusLexiconStore.fromTarget(bareTarget("milvus"), Map.of(),
                transport, clock(), NO_SLEEP).collection()).isEqualTo(COLLECTION);
        // 连接信息与 dbName 复用 target.vector.*（R4：不新增任何 HugeGraph 相关配置）
        MilvusLexiconStore reused = MilvusLexiconStore.fromTarget(target("milvus"), Map.of(),
                transport, clock(), NO_SLEEP);
        assertThat(reused.dbName()).isEqualTo("graphdb");
        assertThat(reused.client().url()).isEqualTo(URL);
        assertThat(transport.callCount()).isZero();
    }

    // ══════════════ 夹具 ══════════════

    /** 进度记录器：{@code {done, total, batches, extra}}，与部署事件体同形。 */
    private static final class RecordingProgress implements VectorProgress {

        private final ArrayNode events = Json.arr();

        @Override
        public void onProgress(double done, double total, double batches, JsonNode extra) {
            ObjectNode event = Json.obj();
            Json.putNumber(event, "done", done);
            Json.putNumber(event, "total", total);
            Json.putNumber(event, "batches", batches);
            event.set("extra", extra == null ? Json.mapper().getNodeFactory().nullNode() : extra);
            events.add(event);
        }
    }

    /** {@code VectorStore} 的最小实现，只为验证「宿主自定义 milvus 时词表让路」。 */
    private static final class FakeAnnStore implements VectorStore {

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

    private static LongSupplier clock() {
        AtomicLong millis = new AtomicLong(1_700_000_000_000L);
        return millis::getAndIncrement;
    }

    /** 词表 collection 之外的路由都要显式给：漏一个就会返回空对象，用例假绿。 */
    private static Map<String, Handler> baseRoutes() {
        Map<String, Handler> routes = new LinkedHashMap<>();
        routes.put("collections/list", (url, request, index) -> okData(Json.arr()));
        routes.put("collections/create", (url, request, index) -> ok());
        routes.put("collections/describe", (url, request, index) ->
                Outcome.json(describePayload(LexiconRows.LEXICON_ENTITY_FIELDS, true, "4")));
        routes.put("collections/load", (url, request, index) -> ok());
        routes.put("collections/get_load_state", (url, request, index) -> okData(TextNode.valueOf("LoadStateLoaded")));
        routes.put("entities/upsert", (url, request, index) -> ok());
        routes.put("entities/delete", (url, request, index) -> ok());
        routes.put("entities/query", (url, request, index) -> okData(Json.arr()));
        return routes;
    }

    private static MilvusLexiconStore store(FakeTransport transport, Map<String, String> env) {
        ObjectNode options = Json.obj();
        options.put("url", URL);
        options.put("collection", COLLECTION);
        return MilvusLexiconStore.create(options, env, transport, clock(), NO_SLEEP);
    }

    private static ObjectNode target(String provider) {
        ObjectNode vector = Json.obj();
        if (provider != null) {
            vector.put("provider", provider);
        }
        vector.put("url", URL);
        vector.put("collection", BASE_COLLECTION);
        vector.put("dbName", "graphdb");
        ObjectNode target = Json.obj();
        target.put("id", "hg-remote");
        target.put("backend", "hugegraph");
        target.set("vector", vector);
        return target;
    }

    /** 只带 provider 与 url 的目标：collection 全部走派生 / 环境变量（验证兜底链）。 */
    private static ObjectNode bareTarget(String provider) {
        ObjectNode vector = Json.obj();
        vector.put("provider", provider);
        vector.put("url", URL);
        ObjectNode target = Json.obj();
        target.put("id", "hg-remote");
        target.set("vector", vector);
        return target;
    }

    private static ObjectNode describePayload(List<String> names, boolean partitionKey, String dim) {
        return describePayload(names, partitionKey, dim, LexiconRows.ARRAY_MAX_CAPACITY);
    }

    private static ObjectNode describePayload(List<String> names, boolean partitionKey, String dim,
                                             int arrayCapacity) {
        ObjectNode body = Json.obj();
        body.put("code", 0);
        ObjectNode data = Json.obj();
        data.put("collectionName", COLLECTION);
        ArrayNode fields = Json.arr();
        for (String name : names) {
            ObjectNode field = Json.obj();
            field.put("name", name);
            if (LexiconRows.PLACEHOLDER_VECTOR_FIELD.equals(name)) {
                field.put("type", "FloatVector");
                ArrayNode params = Json.arr();
                ObjectNode dimParam = Json.obj();
                dimParam.put("key", "dim");
                dimParam.put("value", dim);
                params.add(dimParam);
                field.set("params", params);
            } else if ("scene_index".equals(name)) {
                field.put("type", "Int32");
            } else if (name.startsWith("rp_")) {
                field.put("type", "Array");
                field.put("elementDataType", "VarChar");
                ObjectNode params = Json.obj();
                params.put("max_capacity", String.valueOf(arrayCapacity));
                params.put("max_length", String.valueOf(LexiconRows.ARRAY_ELEMENT_MAX_LENGTH));
                field.set("elementTypeParams", params);
            } else {
                field.put("type", "VarChar");
                if ("graph_id".equals(name)) {
                    field.put("partitionKey", partitionKey);
                }
            }
            fields.add(field);
        }
        data.set("fields", fields);
        body.set("data", data);
        return body;
    }

    private static ObjectNode syncArgs(String graphId, ObjectNode document) {
        ObjectNode args = Json.obj();
        args.put("graphId", graphId);
        args.set("document", document);
        args.set("sceneMetaRows", TreeRows.buildSceneRows(document, graphId).rows());
        return args;
    }

    private static ObjectNode readArgs() {
        ObjectNode args = Json.obj();
        args.put("graphId", GRAPH_ID);
        return args;
    }

    private static ObjectNode twoSceneDocument() {
        return DeployGolden.sceneDoc(nodes(
                DeployGolden.sceneNode("LEAF:a", null),
                DeployGolden.sceneNode("LEAF:b",
                        DeployGolden.overrides("func_id", "F002", "title", "跨行转账"))));
    }

    private static ArrayNode nodes(JsonNode... items) {
        ArrayNode list = Json.arr();
        for (JsonNode item : items) {
            list.add(item);
        }
        return list;
    }

    private static List<String> existingPks(ObjectNode document) {
        List<String> pks = new ArrayList<>();
        for (JsonNode row : TreeRows.buildSceneRows(document, GRAPH_ID).rows()) {
            pks.add(row.path("sceneId").asText());
        }
        return pks;
    }

    private static ArrayNode names(String... values) {
        ArrayNode list = Json.arr();
        for (String value : values) {
            list.add(value);
        }
        return list;
    }

    private static ArrayNode pkRows(List<String> pks) {
        ArrayNode rows = Json.arr();
        for (String pk : pks) {
            ObjectNode row = Json.obj();
            row.put("pk", pk);
            rows.add(row);
        }
        return rows;
    }

    private static ArrayNode countRow(double count) {
        ObjectNode row = Json.obj();
        Json.putNumber(row, "count(*)", count);
        ArrayNode rows = Json.arr();
        rows.add(row);
        return rows;
    }

    /** 一行「服务端真实形态」的 query 结果：Array 字段是嵌套 proto-JSON，标量是纯值（§7.3 实测）。 */
    private static ObjectNode protoRow() {
        ObjectNode row = Json.obj();
        row.put("pk", GRAPH_ID + ":scene:F001:0");
        row.put("leaf_ref", GRAPH_ID + ":leaf:F001");
        Json.putNumber(row, "scene_index", 0);
        row.put("title", "退款管理");
        row.put("func_id", "F001");
        row.put("menu", "");
        row.put("scene_type", "QUERY");
        row.put("desc", "支持退款");
        row.set("rp_aliases", Json.read("{\"Data\":{\"StringData\":{\"data\":[\"药店、定点\",\"医保 定点 药店\"]}}}"));
        row.set("rp_recall_terms", Json.read("{\"Data\":null}"));
        row.set("rp_recall_term_sets", Json.read("[\"已是纯数组\"]"));
        row.set("rp_negative_examples", Json.read("{\"Data\":{\"StringData\":{\"data\":[]}}}"));
        return row;
    }

    private static List<String> paths(FakeTransport transport) {
        List<String> paths = new ArrayList<>();
        for (JsonNode call : transport.storeCallsJson()) {
            paths.add(call.path("path").asText());
        }
        return paths;
    }

    private static JsonNode body(FakeTransport transport, String path) {
        return body(transport, path, 0);
    }

    private static JsonNode body(FakeTransport transport, String path, int occurrence) {
        int seen = -1;
        for (JsonNode call : transport.storeCallsJson()) {
            if (path.equals(call.path("path").asText()) && ++seen == occurrence) {
                return call.get("body");
            }
        }
        throw new AssertionError("没有发出 " + path + " 请求（第 " + occurrence + " 次）");
    }
}
