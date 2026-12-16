package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审核工作台 {@code POST /api/org-graph/review-state}：两关校验 + 待审汇总。
 *
 * <p>夹具目录树与 {@code parity/dump-review-state.js} 在 Node 沙箱里铺的那份逐资产对应，
 * 全部 golden 都是 Node 版真实路由（{@code routes/org-graph.js} 的 handleOrgGraphRequest）
 * 在同一份数据上的实跑输出，生成方式见 docs/03-parity-testing.md §3.5。响应里的
 * {@code checkedAt} 由 {@code Timestamps.now()} 产生，Node 对拍时把时钟钉在
 * {@link #FIXED_NOW}，因此这里只校验它的形状，比对整串前先归一化。
 *
 * <p>六条最容易被移植漏掉的语义：
 * <ol>
 *   <li>{@code document.nodes} 是数组就走 {@code scope="edit"}，**即使** body 同时给了
 *       {@code scope:"version"} 与 {@code version}——此时 version 原样保留在响应里；</li>
 *   <li>{@code scope} 判定是严格相等且不 trim，{@code " version"} 落回 draft 分支；</li>
 *   <li>{@code version} 走 {@code String(body.version || '')}，{@code "" / 0 / false / null}
 *       都归空串，空串再回落 {@code manifest.active_version}，仍然为空才 404；</li>
 *   <li>模板缺失/损坏**不报错**，两关校验都退化成「valid 且零问题」的空结果；</li>
 *   <li>{@code documentMeta} 四个字段是 JS 真值判定：假值归空串，真值原样透出（含数字与对象）；</li>
 *   <li>两关校验的问题形状不同——骨架关（{@code GEN_*}）只有 {@code {code,message}}，
 *       模板关才带 {@code path}；{@code errors} 各截断到 50 条，{@code warnings} 只给计数。</li>
 * </ol>
 */
@DisplayName("审核工作台：POST /review-state 的两关校验与待审汇总")
class OrgGraphServiceReviewStateTest {

    /** Node 对拍时钉住的时钟（parity/dump-review-state.js 的 FIXED_NOW）。 */
    private static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String ISO_INSTANT = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$";

    /** 模板关对夹具文档的唯一判定：ROOT 节点上的 scope_in 没在 Schema 里声明（另有 1 条告警）。 */
    private static final String TEMPLATE_CHECK =
            "{\"valid\":false,\"errorCount\":1,\"warningCount\":1,\"errors\":[{\"code\":\"PROPERTY_NOT_IN_SCHEMA\","
                    + "\"message\":\"属性未在 Schema 中声明：scope_in\",\"path\":\"graph.nodes[0].properties.scope_in\"}]}";

    /** 骨架关对夹具文档零判定：单 ROOT 节点、无边，id/type 齐全且类型属于模板。 */
    private static final String ASSET_CHECK_CLEAN =
            "{\"valid\":true,\"errorCount\":0,\"warningCount\":0,\"errors\":[]}";

    /** versionDoc("二")：asset-b 的草稿与 org-graph-v2 内容一致，asset-c 的草稿也是它。 */
    private static final String DRAFT_V2 = "sha256:f82495a8e710f7e92bbbf1c14c1bcfb4e7898045104959507053317badab1d94";

    /** versionDoc("一")：两个资产的 org-graph-v1。 */
    private static final String VERSION_V1 = "sha256:85a434ee69e3fd18c904d5caf480545a60ef282733c0f1b63c54cddb67b1950e";

    // ── ① scope 判定：document.nodes 是数组 → edit，且 version 原样保留 ──

    /** Node: {@code {scope:'version',version:'org-graph-v2',document:versionDoc('编辑中')}}。 */
    private static final String EDIT_DOCUMENT = """
            {"assetId":"asset-b","scope":"edit","version":"org-graph-v2","checkedAt":"%s",\
            "documentFingerprint":"sha256:a2fb2b9c96235ce26a55f6db2809fa3fcc52efc20c41bf4d39375f29b7710335",\
            "documentMeta":{"name":"","sourceFileName":"","publishedAt":"","status":""},"reviewLog":[],\
            "validation":{"asset":%s,"template":%s}}""";

    /** Node: 同上但 document 就是 v2 的正文 → 摘要与草稿一致，version 仍是请求里给的 v1。 */
    private static final String EDIT_KEEPING_REQUEST_VERSION = """
            {"assetId":"asset-b","scope":"edit","version":"org-graph-v1","checkedAt":"%s",\
            "documentFingerprint":"%s","documentMeta":{"name":"","sourceFileName":"","publishedAt":"","status":""},\
            "reviewLog":[],"validation":{"asset":%s,"template":%s}}""";

    @TempDir
    Path dataDir;

    private DataPaths paths;
    private AssetRegistryStore registryStore;
    private OrgGraphService orgGraph;

    @BeforeEach
    void setUp() throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        registryStore = new AssetRegistryStore(paths);
        AssetStore assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        orgGraph = new OrgGraphService(registryStore, assetStore, quality, properties);
        buildFixtureTree();
        // Node 的 org-graph.js 在 require 时自跑一次 reconcileManifests()；asset-e 的
        // 「manifest 指向已删除版本」要靠它才会退化成「无已发布版本」
        registryStore.reconcileManifests(assetStore);
    }

    @Test
    @DisplayName("传 document → scope=edit：即使同时给了 scope:version 与 version，version 也原样保留")
    void documentWinsOverScopeAndVersion() {
        ObjectNode body = Json.obj();
        body.put("asset", "asset-b");
        body.put("scope", "version");
        body.put("version", "org-graph-v2");
        body.set("document", versionDoc("编辑中"));

        assertThat(normalized(orgGraph.reviewState("asset-b", body)))
                .isEqualTo(EDIT_DOCUMENT.formatted(FIXED_NOW, ASSET_CHECK_CLEAN, TEMPLATE_CHECK));

        // document.nodes 不是数组 → 不算「传了文档」，回落草稿分支
        ObjectNode withoutNodes = Json.obj();
        withoutNodes.put("asset", "asset-b");
        ObjectNode document = Json.obj();
        document.put("document_id", "x");
        withoutNodes.set("document", document);
        assertThat(orgGraph.reviewState("asset-b", withoutNodes).get("scope").asText()).isEqualTo("draft");

        ObjectNode nodesNotArray = Json.obj();
        ObjectNode badDocument = Json.obj();
        badDocument.put("nodes", "n1");
        nodesNotArray.set("document", badDocument);
        assertThat(orgGraph.reviewState("asset-b", nodesNotArray).get("scope").asText()).isEqualTo("draft");

        // scope=version + 合法 document：判定成 edit，但请求里的 version 不回退也不清空
        ObjectNode keeping = Json.obj();
        keeping.put("scope", "version");
        keeping.put("version", "org-graph-v1");
        keeping.set("document", versionDoc("二"));
        assertThat(normalized(orgGraph.reviewState("asset-b", keeping)))
                .isEqualTo(EDIT_KEEPING_REQUEST_VERSION.formatted(FIXED_NOW, DRAFT_V2,
                        ASSET_CHECK_CLEAN, TEMPLATE_CHECK));
    }

    // ── ② 默认分支：读草稿 ──

    /** Node: asset-b 缺省 body（草稿内容 == org-graph-v2）。 */
    private static final String DRAFT_STATE = """
            {"assetId":"%s","scope":"draft","version":null,"checkedAt":"%s","documentFingerprint":"%s",\
            "documentMeta":{"name":"","sourceFileName":"","publishedAt":"","status":""},"reviewLog":[],\
            "validation":{"asset":%s,"template":%s}}""";

    @Test
    @DisplayName("不传 document → scope=draft 读磁盘草稿；scope 严格相等，' version' 不 trim 仍走草稿")
    void draftIsTheDefaultScope() {
        String golden = DRAFT_STATE.formatted("asset-b", FIXED_NOW, DRAFT_V2, ASSET_CHECK_CLEAN, TEMPLATE_CHECK);

        // body 给 asset
        ObjectNode withAsset = Json.obj();
        withAsset.put("asset", "asset-b");
        assertThat(normalized(orgGraph.reviewState("asset-b", withAsset))).isEqualTo(golden);
        // 空 body：asset 只从 query 来（控制器已解析，服务层直接收 assetId）
        assertThat(normalized(orgGraph.reviewState("asset-b", Json.obj()))).isEqualTo(golden);

        // 显式 scope:'draft'
        ObjectNode explicit = Json.obj();
        explicit.put("scope", "draft");
        String assetC = DRAFT_STATE.formatted("asset-c", FIXED_NOW, DRAFT_V2, ASSET_CHECK_CLEAN, TEMPLATE_CHECK);
        assertThat(normalized(orgGraph.reviewState("asset-c", explicit))).isEqualTo(assetC);

        // body.scope === 'version' 是严格相等：带前导空格的 ' version' 落回草稿分支
        ObjectNode notTrimmed = Json.obj();
        notTrimmed.put("scope", " version");
        assertThat(normalized(orgGraph.reviewState("asset-c", notTrimmed))).isEqualTo(assetC);

        // 缺省 asset → 注册表第一个资产（asset-a 只有模板，没有草稿）
        assertThatThrownBy(() -> orgGraph.reviewState(null, Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, OrgGraphServiceReviewStateTest::assertDraftMissing);
    }

    @Test
    @DisplayName("无草稿 → 404 DRAFT_MISSING；模板缺失的资产同样先卡在草稿上")
    void draftMissingIs404() {
        assertThatThrownBy(() -> orgGraph.reviewState("asset-a", Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, OrgGraphServiceReviewStateTest::assertDraftMissing);
        // asset-x 注册了但没有模板：草稿判定先于模板加载，因此报的还是草稿缺失
        assertThatThrownBy(() -> orgGraph.reviewState("asset-x", Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, OrgGraphServiceReviewStateTest::assertDraftMissing);
    }

    // ── ③ scope=version：显式版本 → manifest.active_version → 404 ──

    /** Node: {@code {scope:'version',version:'org-graph-v1'}}（asset-b）。 */
    private static final String VERSION_STATE = """
            {"assetId":"%s","scope":"version","version":"%s","checkedAt":"%s","documentFingerprint":"%s",\
            "documentMeta":{"name":"","sourceFileName":"","publishedAt":"","status":""},"reviewLog":[],\
            "validation":{"asset":%s,"template":%s}}""";

    @Test
    @DisplayName("scope=version：显式版本优先，空串/0 等假值回落 manifest.active_version")
    void versionScopeResolvesExplicitThenActive() {
        ObjectNode explicit = Json.obj();
        explicit.put("scope", "version");
        explicit.put("version", "org-graph-v1");
        assertThat(normalized(orgGraph.reviewState("asset-b", explicit)))
                .isEqualTo(VERSION_STATE.formatted("asset-b", "org-graph-v1", FIXED_NOW, VERSION_V1,
                        ASSET_CHECK_CLEAN, TEMPLATE_CHECK));

        // 不给 version → 回落 active_version（asset-b 是 v2，内容与草稿相同）
        ObjectNode fallback = Json.obj();
        fallback.put("scope", "version");
        assertThat(normalized(orgGraph.reviewState("asset-b", fallback)))
                .isEqualTo(VERSION_STATE.formatted("asset-b", "org-graph-v2", FIXED_NOW, DRAFT_V2,
                        ASSET_CHECK_CLEAN, TEMPLATE_CHECK));

        // String(body.version || '')：空串与 0 都是假值，一样回落（asset-c 的 active 是 v1）
        String assetC = VERSION_STATE.formatted("asset-c", "org-graph-v1", FIXED_NOW, VERSION_V1,
                ASSET_CHECK_CLEAN, TEMPLATE_CHECK);
        ObjectNode empty = Json.obj();
        empty.put("scope", "version");
        empty.put("version", "");
        assertThat(normalized(orgGraph.reviewState("asset-c", empty))).isEqualTo(assetC);

        ObjectNode zero = Json.obj();
        zero.put("scope", "version");
        zero.put("version", 0);
        assertThat(normalized(orgGraph.reviewState("asset-c", zero))).isEqualTo(assetC);
    }

    @Test
    @DisplayName("scope=version 失败面：无已发布版本 404、版本名非法 400、版本文件缺失 404")
    void versionScopeFailures() {
        // asset-a 只有模板，manifest 里没有 active_version
        ObjectNode none = Json.obj();
        none.put("scope", "version");
        assertThatThrownBy(() -> orgGraph.reviewState("asset-a", none))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("该资产还没有已发布版本");
                });

        // asset-e 的 active_version 指向已删除文件，启动校准后同样退化成「无已发布版本」
        assertThatThrownBy(() -> orgGraph.reviewState("asset-e", none.deepCopy()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.getMessage()).isEqualTo("该资产还没有已发布版本");
                });

        // 版本名白名单 ^org-graph-v\d+$ 先于文件存在性：非法名 400，越界名也走同一关（防目录穿越）
        ObjectNode badName = Json.obj();
        badName.put("scope", "version");
        badName.put("version", "org-graph-vX");
        assertThatThrownBy(() -> orgGraph.reviewState("asset-b", badName))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("版本名非法：org-graph-vX");
                });

        ObjectNode traversal = Json.obj();
        traversal.put("scope", "version");
        traversal.put("version", "../../graph-assets-registry");
        assertThatThrownBy(() -> orgGraph.reviewState("asset-b", traversal))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("版本名非法：../../graph-assets-registry");
                });

        // 名字合法但文件不存在 → 404，消息换成「版本不存在」
        ObjectNode missingFile = Json.obj();
        missingFile.put("scope", "version");
        missingFile.put("version", "org-graph-v9");
        assertThatThrownBy(() -> orgGraph.reviewState("asset-b", missingFile))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("版本不存在：org-graph-v9");
                });
    }

    // ── ④ 模板不可用：两关校验退化成空结果，端点仍然 200 ──

    @Test
    @DisplayName("模板缺失/损坏不报错：两关校验都退化成 {valid:true,零问题}，端点仍 200")
    void templateUnavailableYieldsEmptyChecks() {
        String empty = "{\"valid\":true,\"errorCount\":0,\"warningCount\":0,\"errors\":[]}";

        // asset-x：注册了但没有 template.json
        ObjectNode noTemplate = Json.obj();
        noTemplate.set("document", versionDoc("裸树"));
        ObjectNode bare = orgGraph.reviewState("asset-x", noTemplate);
        assertThat(bare.get("scope").asText()).isEqualTo("edit");
        assertThat(bare.get("documentFingerprint").asText())
                .isEqualTo("sha256:27f6a335c7c52453a2df2426c595dfaeca805fb28d3b57b18421b95050808233");
        assertThat(Json.write(bare.get("validation").get("asset"))).isEqualTo(empty);
        assertThat(Json.write(bare.get("validation").get("template"))).isEqualTo(empty);

        // asset-d：template.json 是 "{oops"，JSON 解析失败同样落进 catch
        ObjectNode corrupt = Json.obj();
        corrupt.set("document", versionDoc("坏模板"));
        ObjectNode broken = orgGraph.reviewState("asset-d", corrupt);
        assertThat(Json.write(broken.get("validation"))).isEqualTo("{\"asset\":" + empty + ",\"template\":" + empty + "}");
        assertThat(broken.get("documentFingerprint").asText())
                .isEqualTo("sha256:a63003400b717b1da215bbf5f3bd5e4cd75cfbfe93d32b5cb638dd6ef3a19598");
    }

    // ── ⑤ documentMeta / reviewLog：JS 真值判定 ──

    @Test
    @DisplayName("documentMeta 四字段走 JS 真值：假值归空串，真值原样透出（含数字与对象）")
    void documentMetaFollowsJsTruthiness() {
        // 无 metadata（夹具文档本身就没有）→ 四字段全空串、reviewLog 空数组
        ObjectNode plain = Json.obj();
        plain.set("document", versionDoc("二"));
        ObjectNode bare = orgGraph.reviewState("asset-b", plain);
        assertThat(Json.write(bare.get("documentMeta")))
                .isEqualTo("{\"name\":\"\",\"sourceFileName\":\"\",\"publishedAt\":\"\",\"status\":\"\"}");
        assertThat(Json.write(bare.get("reviewLog"))).isEqualTo("[]");
        assertThat(bare.get("documentFingerprint").asText()).isEqualTo(DRAFT_V2);

        // 四个字段齐全 + 一条审核记录
        ObjectNode full = Json.obj();
        full.set("document", withMetadata(versionDoc("带元数据"), metadata -> {
            metadata.put("name", "审核夹具");
            metadata.put("sourceFileName", "a.xlsx");
            metadata.put("published_at", "2026-09-02T02:00:00.000Z");
            metadata.put("status", "review");
            ArrayNode log = Json.arr();
            ObjectNode entry = Json.obj();
            entry.put("at", "2026-09-02T02:00:00.000Z");
            entry.put("action", "submit");
            log.add(entry);
            metadata.set("review_log", log);
        }));
        ObjectNode fullState = orgGraph.reviewState("asset-b", full);
        assertThat(Json.write(fullState.get("documentMeta"))).isEqualTo(
                "{\"name\":\"审核夹具\",\"sourceFileName\":\"a.xlsx\","
                        + "\"publishedAt\":\"2026-09-02T02:00:00.000Z\",\"status\":\"review\"}");
        assertThat(Json.write(fullState.get("reviewLog")))
                .isEqualTo("[{\"at\":\"2026-09-02T02:00:00.000Z\",\"action\":\"submit\"}]");
        assertThat(fullState.get("documentFingerprint").asText())
                .isEqualTo("sha256:15cf335e4046706bf8bd1b935772eb71b417ce6f915c7a6b947dbaa86b5a430a");

        // 全是假值：'' / null / 0 / false 一律归空串；review_log 不是数组时给空数组
        ObjectNode falsy = Json.obj();
        falsy.set("document", withMetadata(versionDoc("假值元数据"), metadata -> {
            metadata.put("name", "");
            metadata.putNull("sourceFileName");
            metadata.put("published_at", 0);
            metadata.put("status", false);
            metadata.put("review_log", "nope");
        }));
        ObjectNode falsyState = orgGraph.reviewState("asset-b", falsy);
        assertThat(Json.write(falsyState.get("documentMeta")))
                .isEqualTo("{\"name\":\"\",\"sourceFileName\":\"\",\"publishedAt\":\"\",\"status\":\"\"}");
        assertThat(Json.write(falsyState.get("reviewLog"))).isEqualTo("[]");
        assertThat(falsyState.get("documentFingerprint").asText())
                .isEqualTo("sha256:5acde1a3634b57445b58b09a96b0fbdb946facd4c56880832ff0a0189017ae03");

        // 真值原样透出：数字与对象都不做 String() 强转；review_log 是空数组时保留空数组
        ObjectNode nonString = Json.obj();
        nonString.set("document", withMetadata(versionDoc("非字符串元数据"), metadata -> {
            metadata.put("name", 12.5);
            ObjectNode status = Json.obj();
            status.put("code", 7);
            metadata.set("status", status);
            metadata.set("review_log", Json.arr());
        }));
        ObjectNode nonStringState = orgGraph.reviewState("asset-b", nonString);
        assertThat(Json.write(nonStringState.get("documentMeta")))
                .isEqualTo("{\"name\":12.5,\"sourceFileName\":\"\",\"publishedAt\":\"\",\"status\":{\"code\":7}}");
        assertThat(nonStringState.get("documentFingerprint").asText())
                .isEqualTo("sha256:aa6465e6b4ee6efe2a9180a2abf5347abf1b9a06036981bb2e9d7ca93b2480ad");

        // metadata 是 JSON null：doc.metadata && … 短路，四字段全空串
        ObjectNode nullMetadata = Json.obj();
        ObjectNode document = versionDoc("空元数据");
        document.putNull("metadata");
        nullMetadata.set("document", document);
        ObjectNode nullState = orgGraph.reviewState("asset-b", nullMetadata);
        assertThat(Json.write(nullState.get("documentMeta")))
                .isEqualTo("{\"name\":\"\",\"sourceFileName\":\"\",\"publishedAt\":\"\",\"status\":\"\"}");
        assertThat(nullState.get("documentFingerprint").asText())
                .isEqualTo("sha256:f0a90d7d8bda6aafe46aacbf69c0fc73a686f45905eab5a44eb019eacbd1fbce");
    }

    // ── ⑥ 两关校验汇总 ──

    @Test
    @DisplayName("校验汇总：两关分开给，骨架关的问题不带 path，errors 截断到 50 条")
    void validationSummaryCarriesBothGates() {
        JsonNode broken = Json.read("""
                {"document_id":"broken","nodes":[
                  {"id":"n1","type":"ROOT","properties":{"title":"根","func_id":"00000","node_role":"root","scope_in":"x"}},
                  {"id":"n2","type":"NOT_A_TYPE","properties":{}},
                  {"id":"n3","type":"LEAF","properties":{}}],
                 "edges":[{"id":"e1","source":"n1","target":"n404","type":"has_child"}]}""");
        ObjectNode body = Json.obj();
        body.set("document", broken);

        ObjectNode state = orgGraph.reviewState("asset-b", body);

        assertThat(state.get("scope").asText()).isEqualTo("edit");
        assertThat(state.get("documentFingerprint").asText())
                .isEqualTo("sha256:a441d6f87cb4ab65097616c75b336d2781a785065ec0810405071660351ae190");
        assertThat(keys(state)).containsExactly("assetId", "scope", "version", "checkedAt",
                "documentFingerprint", "documentMeta", "reviewLog", "validation");

        ObjectNode validation = (ObjectNode) state.get("validation");
        assertThat(keys(validation)).containsExactly("asset", "template");
        // 骨架关：2 条错误、0 条告警，问题对象只有 {code,message}——Node 的这个校验器不产出 path
        assertThat(Json.write(validation.get("asset"))).isEqualTo("""
                {"valid":false,"errorCount":2,"warningCount":0,"errors":[\
                {"code":"GEN_NODE_UNKNOWN_TYPE","message":"nodes[1]: 未知节点类型 NOT_A_TYPE"},\
                {"code":"GEN_EDGE_ENDPOINT_MISSING","message":"edges[0]: 端点不存在 n1 → n404"}]}""");
        // 模板关：7 条错误、2 条告警，每条都带 path；告警只给计数不给内容
        assertThat(Json.write(validation.get("template"))).isEqualTo("""
                {"valid":false,"errorCount":7,"warningCount":2,"errors":[\
                {"code":"PROPERTY_NOT_IN_SCHEMA","message":"属性未在 Schema 中声明：scope_in","path":"graph.nodes[0].properties.scope_in"},\
                {"code":"NODE_TYPE_UNKNOWN","message":"未知节点类型","path":"graph.nodes[1].type"},\
                {"code":"FIELD_REQUIRED","message":"必填字段缺失：title","path":"graph.nodes[2].properties.title"},\
                {"code":"FIELD_REQUIRED","message":"必填字段缺失：node_role","path":"graph.nodes[2].properties.node_role"},\
                {"code":"FIELD_REQUIRED","message":"必填字段缺失：scope_in","path":"graph.nodes[2].properties.scope_in"},\
                {"code":"ORPHAN_EDGE","message":"关系端点不存在","path":"graph.edges[0]"},\
                {"code":"EDGE_PROPERTIES_INVALID","message":"关系 properties 必须是对象","path":"graph.edges[0].properties"}]}""");
        assertThat(validation.get("asset").get("errors")).hasSizeLessThanOrEqualTo(50);
        assertThat(validation.get("template").get("errors")).hasSizeLessThanOrEqualTo(50);
    }

    @Test
    @DisplayName("documentFingerprint == graphDocumentDigest(document)：易变键被剔除，但空 metadata 仍参与摘要")
    void fingerprintIsTheDocumentDigest() {
        ObjectNode body = Json.obj();
        ObjectNode document = versionDoc("二");
        body.set("document", document);
        ObjectNode state = orgGraph.reviewState("asset-b", body);

        assertThat(state.get("documentFingerprint").asText()).isEqualTo(GraphDigests.documentDigest(document));
        assertThat(state.get("documentFingerprint").asText()).isEqualTo(DRAFT_V2);

        // published_at / updated_at / publish_note / sourceDigest 在规范化时被剔除，因此这两份文档
        // 摘要相同；但**剔除后剩下的空 metadata 对象本身仍是一个键**，与「完全没有 metadata」不等价，
        // 所以两者都比 DRAFT_V2 多出一层 → 摘要变了。这条口径由 Node 实跑钉住（parity 场景
        // fingerprintVolatileOnly / fingerprintNoMetadata / fingerprintPublishNoteOnly）。
        String volatileOnly = "sha256:f982022a09a3a3678604c0c969377c63e7445e8c48dad1b6e06dbf726303b354";
        ObjectNode stamped = Json.obj();
        stamped.set("document", withMetadata(versionDoc("二"), metadata -> {
            metadata.put("updated_at", "2026-11-07T00:00:00.000Z");
            metadata.put("published_at", "2026-11-07T00:00:00.000Z");
        }));
        assertThat(orgGraph.reviewState("asset-b", stamped).get("documentFingerprint").asText())
                .isEqualTo(volatileOnly);

        ObjectNode noted = Json.obj();
        noted.set("document", withMetadata(versionDoc("二"), metadata -> {
            metadata.put("publish_note", "备注");
            metadata.put("sourceDigest", "sha256:x");
        }));
        assertThat(orgGraph.reviewState("asset-b", noted).get("documentFingerprint").asText())
                .isEqualTo(volatileOnly);
    }

    @Test
    @DisplayName("资产不存在 → 404 ASSET_NOT_FOUND，校验一步都不跑")
    void unknownAssetIs404() {
        assertThatThrownBy(() -> orgGraph.reviewState("nope", Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("图谱资产不存在：nope");
                });
    }

    // ── 夹具 ──

    private static void assertDraftMissing(GraphBuilderException error) {
        assertThat(error.code()).isEqualTo("ORG_GRAPH_DRAFT_MISSING");
        assertThat(error.statusCode()).isEqualTo(404);
        assertThat(error.getMessage()).isEqualTo("没有可读取的草稿");
    }

    /** 把 checkedAt 换成 Node 对拍钉住的固定时钟，其余部分逐字节比对。 */
    private static String normalized(ObjectNode state) {
        assertThat(state.get("checkedAt").asText()).matches(ISO_INSTANT);
        ObjectNode copy = state.deepCopy();
        copy.put("checkedAt", FIXED_NOW);
        return Json.write(copy);
    }

    private static ObjectNode withMetadata(ObjectNode document, Consumer<ObjectNode> fill) {
        ObjectNode metadata = Json.obj();
        fill.accept(metadata);
        document.set("metadata", metadata);
        return document;
    }

    private void buildFixtureTree() throws IOException {
        String template = templateFixture();
        writeTemplate("asset-a", template);
        writeTemplate("asset-f", template);

        // asset-b：两版已发布，active=v2，草稿内容与 v2 一致
        writeTemplate("asset-b", template);
        writeJson(paths.versionFile("asset-b", "org-graph-v1"), versionDoc("一"));
        writeJson(paths.versionFile("asset-b", "org-graph-v2"), versionDoc("二"));
        writeJson(paths.draft("asset-b"), versionDoc("二"));
        writeJson(paths.manifest("asset-b"), manifest("asset-b", "org-graph-v2",
                versionEntry("org-graph-v1", "2026-09-01T01:00:00.000Z"),
                versionEntry("org-graph-v2", "2026-09-02T02:00:00.000Z")));

        // asset-c：active=v1，草稿已改动（内容 == asset-b 的 v2）
        writeTemplate("asset-c", template);
        writeJson(paths.versionFile("asset-c", "org-graph-v1"), versionDoc("一"));
        writeJson(paths.draft("asset-c"), versionDoc("二"));
        writeJson(paths.manifest("asset-c"), manifest("asset-c", "org-graph-v1",
                versionEntry("org-graph-v1", "2026-09-01T01:00:00.000Z")));

        // asset-d：模板损坏 → loadTemplate 抛错，review-state 吞掉后退化成空校验
        Files.createDirectories(paths.assetStorageDir("asset-d"));
        Files.writeString(paths.assetTemplate("asset-d"), "{oops", StandardCharsets.UTF_8);

        // asset-e：manifest 指向已删除的版本文件 → 启动校准后 active_version 归 null
        writeTemplate("asset-e", template);
        writeJson(paths.manifest("asset-e"), manifest("asset-e", "org-graph-v9",
                versionEntry("org-graph-v9", "2026-09-03T03:00:00.000Z")));

        // asset-x：注册了但没有模板

        ObjectNode registry = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(record("asset-a", "甲资产", "全新资产", "2026-01-01T00:00:00.000Z"));
        assets.add(record("asset-b", "乙资产", "已发布两版", "2026-01-02T00:00:00.000Z"));
        assets.add(record("asset-c", "丙资产", "草稿待发布", "2026-01-03T00:00:00.000Z"));
        assets.add(record("asset-d", "坏资产", "模板损坏", "2026-01-04T00:00:00.000Z"));
        assets.add(record("asset-e", "戊资产", "manifest 指向缺失版本", "2026-01-05T00:00:00.000Z"));
        assets.add(record("asset-f", "", "", "2026-01-06T00:00:00.000Z"));
        assets.add(record("asset-x", "发布夹具", "", "2026-01-07T00:00:00.000Z"));
        registry.set("assets", assets);
        registry.set("builtinMeta", Json.obj());
        registryStore.saveRegistry(registry);
    }

    private void writeTemplate(String assetId, String template) throws IOException {
        Files.createDirectories(paths.assetStorageDir(assetId));
        Files.writeString(paths.assetTemplate(assetId), template, StandardCharsets.UTF_8);
    }

    private void writeJson(Path file, JsonNode value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(value), StandardCharsets.UTF_8);
    }

    private static String templateFixture() throws IOException {
        try (InputStream stream = OrgGraphServiceReviewStateTest.class
                .getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("模板 fixture 应在测试 classpath 上").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ObjectNode record(String assetId, String name, String description, String createdAt) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", name);
        record.put("description", description);
        record.put("createdAt", createdAt);
        return record;
    }

    /** 单 ROOT 节点、无 edges、**刻意不带 metadata**：审核面板的默认待审对象。 */
    private static ObjectNode versionDoc(String title) {
        ObjectNode document = Json.obj();
        document.put("document_id", "fixture");
        ObjectNode node = Json.obj();
        node.put("id", "n1");
        node.put("type", "ROOT");
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", "00000");
        properties.put("node_role", "root");
        properties.put("scope_in", "x");
        node.set("properties", properties);
        ArrayNode nodes = Json.arr();
        nodes.add(node);
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        return document;
    }

    private static ObjectNode manifest(String assetId, String active, ObjectNode... versions) {
        ObjectNode manifest = Json.obj();
        manifest.put("asset_id", assetId);
        manifest.put("active_version", active);
        ArrayNode array = Json.arr();
        array.addAll(Arrays.asList(versions));
        manifest.set("versions", array);
        return manifest;
    }

    private static ObjectNode versionEntry(String version, String publishedAt) {
        ObjectNode entry = Json.obj();
        entry.put("version", version);
        entry.put("file", version + ".json");
        entry.put("published_at", publishedAt);
        ObjectNode stats = Json.obj();
        stats.put("nodes", 1);
        stats.put("edges", 0);
        entry.set("stats", stats);
        return entry;
    }

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }
}
