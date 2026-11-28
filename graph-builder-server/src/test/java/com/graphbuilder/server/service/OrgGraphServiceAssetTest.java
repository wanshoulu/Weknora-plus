package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 资产注册表读侧：{@code resolveAsset / listAssets / graphDocumentDigest} 与发布申请入口。
 *
 * <p>与 Node 侧 {@code tests/org-graph-asset.test.js} 与
 * {@code tests/org-graph-draft-history.test.js}（发布治理部分）同源。
 *
 * <p>{@link #ASSETS_GOLDEN} 是 Node 版 {@code listAssets()} 在同一份夹具目录树上的实跑输出：
 * 字段名、键序、{@code draftPublished} 判定、{@code graphId} 口径都逐字节对齐。
 * 内置资产已全部下线，列表范围恒等于注册表；坏模板/缺模板的资产**跳过而不是让列表 500**。
 * 生成方式见 docs/03-parity-testing.md §3。
 */
@DisplayName("资产读侧：resolve / listAssets / 摘要 / 发布申请")
class OrgGraphServiceAssetTest {

    /** Node 版 listAssets() 实跑输出：asset-d（模板损坏）与 asset-x（模板缺失）被跳过。 */
    private static final String ASSETS_GOLDEN = """
            {"assetId":"asset-a","name":"甲资产","name_en":"Intent Graph Template V4.1 (Function Node x Scene)","description":"全新资产","builtin":false,"createdAt":"2026-01-01T00:00:00.000Z","templateId":"intent-graph-v4","templateVersion":"1.0.0","nodeTypes":["ROOT","DOMAIN","CATEGORY","LEAF"],"edgeTypes":["has_child","same_as","confusable_with","related_to"],"hasPublished":false,"versionCount":0,"latestPublishedAt":null,"activeVersion":null,"activeStats":null,"hasDraft":false,"draftPublished":false,"graphId":null}
            {"assetId":"asset-b","name":"乙资产","name_en":"Intent Graph Template V4.1 (Function Node x Scene)","description":"已发布两版","builtin":false,"createdAt":"2026-01-02T00:00:00.000Z","templateId":"intent-graph-v4","templateVersion":"1.0.0","nodeTypes":["ROOT","DOMAIN","CATEGORY","LEAF"],"edgeTypes":["has_child","same_as","confusable_with","related_to"],"hasPublished":true,"versionCount":2,"latestPublishedAt":"2026-09-02T02:00:00.000Z","activeVersion":"org-graph-v2","activeStats":{"nodes":1,"edges":0},"hasDraft":true,"draftPublished":true,"graphId":"org/custom/asset-b/org-graph-v2"}
            {"assetId":"asset-c","name":"丙资产","name_en":"Intent Graph Template V4.1 (Function Node x Scene)","description":"草稿待发布","builtin":false,"createdAt":"2026-01-03T00:00:00.000Z","templateId":"intent-graph-v4","templateVersion":"1.0.0","nodeTypes":["ROOT","DOMAIN","CATEGORY","LEAF"],"edgeTypes":["has_child","same_as","confusable_with","related_to"],"hasPublished":true,"versionCount":1,"latestPublishedAt":"2026-09-01T01:00:00.000Z","activeVersion":"org-graph-v1","activeStats":{"nodes":1,"edges":0},"hasDraft":true,"draftPublished":false,"graphId":"org/custom/asset-c/org-graph-v1"}
            {"assetId":"asset-e","name":"戊资产","name_en":"Intent Graph Template V4.1 (Function Node x Scene)","description":"manifest 指向缺失版本","builtin":false,"createdAt":"2026-01-05T00:00:00.000Z","templateId":"intent-graph-v4","templateVersion":"1.0.0","nodeTypes":["ROOT","DOMAIN","CATEGORY","LEAF"],"edgeTypes":["has_child","same_as","confusable_with","related_to"],"hasPublished":false,"versionCount":0,"latestPublishedAt":null,"activeVersion":null,"activeStats":null,"hasDraft":false,"draftPublished":false,"graphId":null}
            {"assetId":"asset-f","name":"意图图谱模板 V4.1（功能节点×场景）","name_en":"Intent Graph Template V4.1 (Function Node x Scene)","description":"","builtin":false,"createdAt":"2026-01-06T00:00:00.000Z","templateId":"intent-graph-v4","templateVersion":"1.0.0","nodeTypes":["ROOT","DOMAIN","CATEGORY","LEAF"],"edgeTypes":["has_child","same_as","confusable_with","related_to"],"hasPublished":false,"versionCount":0,"latestPublishedAt":null,"activeVersion":null,"activeStats":null,"hasDraft":false,"draftPublished":false,"graphId":null}""";

    /** Node: {@code graphDocumentDigest()} 对该夹具文档算出的稳定摘要。 */
    private static final String DOCUMENT_DIGEST =
            "sha256:27487724a66f3fed25f7d65068f7819ef60661a8b66edd4609591481c12487cb";

    /** Node: {@code normalize({schema:1,columns:{},headers:['功能ID'],rows:[{funcId:'f1',…}]})}.canonicalDigest */
    private static final String MODEL_DIGEST =
            "sha256:f9bd91bea9ac5f1d6dad6c661e2884a1383339dc09ac6e42438d7d4e95ea97f1";

    @TempDir
    Path dataDir;

    private DataPaths paths;
    private AssetRegistryStore registryStore;
    private AssetStore assetStore;
    private OrgGraphService orgGraph;

    @BeforeEach
    void setUp() throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        registryStore = new AssetRegistryStore(paths);
        assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        orgGraph = new OrgGraphService(registryStore, assetStore, quality, properties);
        buildFixtureTree();
        // 生产路径由 StartupReconciler 在启动时校准 manifest；单测显式跑一次，与 Node 的启动迁移同口径
        registryStore.reconcileManifests(assetStore);
    }

    @Test
    @DisplayName("listAssets：字段名/键序/取值与 Node 逐字节一致，坏资产跳过不 500")
    void listAssetsMatchesNodeGolden() {
        List<ObjectNode> assets = orgGraph.listAssets();

        assertThat(assets).hasSize(5);
        assertThat(assets.stream().map(Json::write).toList())
                .containsExactlyElementsOf(Arrays.stream(ASSETS_GOLDEN.split("\n")).toList());
        // 注册表 7 条：asset-d（模板损坏）与 asset-x（模板缺失）被逐资产容错跳过
        assertThat(registryStore.records()).hasSize(7);
    }

    @Test
    @DisplayName("resolveAsset 默认分支 = 注册表第一个资产，四条派生路径与 Node 同布局")
    void resolveDefaultsToFirstRegistryAsset() {
        AssetDefinition asset = orgGraph.resolve(null);

        assertThat(asset.assetId()).isEqualTo("asset-a");
        assertThat(relative(asset.storageDir())).isEqualTo("graphs/org/custom/asset-a");
        assertThat(relative(asset.manifestPath()))
                .isEqualTo("graphs/org/custom/asset-a/org-graph-manifest.json");
        assertThat(relative(asset.draftPath()))
                .isEqualTo("graphs/org/custom/asset-a/drafts/org-graph-draft.json");
        assertThat(relative(asset.templatePath())).isEqualTo("graphs/org/custom/asset-a/template.json");
        assertThat(orgGraph.resolve("").assetId()).as("只有空串回落默认资产").isEqualTo("asset-a");
        assertThat(orgGraph.resolve("asset-c").assetId()).isEqualTo("asset-c");
    }

    @Test
    @DisplayName("不存在的资产 404 ASSET_NOT_FOUND；注册表为空时 400 ASSET_REQUIRED")
    void resolveUnknownAssetFails() {
        assertThatThrownBy(() -> orgGraph.resolve("no-such-asset"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("图谱资产不存在：no-such-asset");
                });

        // 台账 #213 已收口：Node 的 resolveAsset 不 trim ⇒ 纯空白串是真值、原样进注册表严格查找 ⇒ 404，
        // 且错误文案里保留原样空白（'图谱资产不存在：' + '  '）。早先 Java 会 trim 后回落 asset-a，
        // 让调用方拿到**别的资产**的数据
        assertThatThrownBy(() -> orgGraph.resolve("  "))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("图谱资产不存在：  ");
                });

        registryStore.saveRegistry(emptyRegistry());
        assertThatThrownBy(() -> orgGraph.resolve(null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_REQUIRED");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
    }

    @Test
    @DisplayName("graphDocumentDigest：忽略 published_at/updated_at、键序无关、格式 sha256:<64hex>")
    void documentDigestIgnoresVolatileMetadataAndKeyOrder() {
        ObjectNode first = Json.obj();
        ObjectNode firstMetadata = Json.obj();
        firstMetadata.put("updated_at", "2026-09-08T10:00:00Z");
        firstMetadata.put("published_at", "2026-09-08T10:01:00Z");
        firstMetadata.put("owner", "team-a");
        first.set("metadata", firstMetadata);
        first.set("nodes", singleNode("n1", "INTENT", "name", "查余额", "priority", 1));
        first.set("edges", Json.arr());

        // 同一份内容：键序打乱 + 时间戳变化
        ObjectNode second = Json.obj();
        second.set("edges", Json.arr());
        ObjectNode secondNode = Json.obj();
        ObjectNode secondProperties = Json.obj();
        secondProperties.put("priority", 1);
        secondProperties.put("name", "查余额");
        secondNode.set("properties", secondProperties);
        secondNode.put("type", "INTENT");
        secondNode.put("id", "n1");
        ArrayNode secondNodes = Json.arr();
        secondNodes.add(secondNode);
        second.set("nodes", secondNodes);
        ObjectNode secondMetadata = Json.obj();
        secondMetadata.put("owner", "team-a");
        secondMetadata.put("published_at", "2026-09-08T11:01:00Z");
        secondMetadata.put("updated_at", "2026-09-08T11:00:00Z");
        second.set("metadata", secondMetadata);

        assertThat(GraphDigests.documentDigest(first)).matches("^sha256:[a-f0-9]{64}$");
        assertThat(GraphDigests.documentDigest(first)).isEqualTo(DOCUMENT_DIGEST);
        assertThat(GraphDigests.documentDigest(second)).isEqualTo(DOCUMENT_DIGEST);
        // publish_note / sourceDigest 同样不参与摘要：发布与保存不应改变内容判定
        firstMetadata.put("publish_note", "备注");
        firstMetadata.put("sourceDigest", "sha256:whatever");
        assertThat(GraphDigests.documentDigest(first)).isEqualTo(DOCUMENT_DIGEST);
    }

    @Test
    @DisplayName("createPublishRequest：固化快照 + 挂入 manifest + 审计 publish_requested")
    void createPublishRequestFixesSnapshotAndAudits() throws IOException {
        AssetDefinition asset = orgGraph.resolve("asset-x");
        ObjectNode document = Json.obj();
        document.put("document_id", "t");
        document.set("nodes", singleNode("n1", "ROOT", "title", "根", null, null));
        document.set("edges", Json.arr());

        ObjectNode result = orgGraph.createPublishRequest(asset, document, "审批测试");

        assertThat(result.get("pendingApproval").asBoolean()).isTrue();
        assertThat(result.get("assetId").asText()).isEqualTo("asset-x");
        assertThat(keys(result)).containsExactly("assetId", "request", "pendingApproval");
        ObjectNode request = (ObjectNode) result.get("request");
        assertThat(request.get("status").asText()).isEqualTo("pending");
        assertThat(request.get("note").asText()).isEqualTo("审批测试");
        assertThat(request.get("id").asText()).matches("^pr-[a-z0-9]+-[A-Za-z0-9]{6}$");
        assertThat(keys(request))
                .containsExactly("id", "status", "note", "snapshotFile", "stats", "source", "createdAt");
        assertThat(request.get("snapshotFile").asText())
                .isEqualTo("publish-requests/" + request.get("id").asText() + ".json");
        assertThat(Json.write(request.get("stats"))).isEqualTo("{\"nodes\":1,\"edges\":0}");
        assertThat(request.get("source").isNull()).isTrue();
        assertThat(Files.exists(asset.storageDir().resolve(request.get("snapshotFile").asText()))).isTrue();

        ObjectNode manifest = assetStore.loadManifest(asset);
        assertThat(manifest.get("publishRequests")).hasSize(1);
        assertThat(manifest.get("publishRequests").get(0)).isEqualTo(request);
        // 无模板资产：manifest 骨架的 asset_id 回落到固定字面量（与 Node 一致）
        assertThat(manifest.get("asset_id").asText()).isEqualTo("graph-asset");
        ArrayNode auditLog = (ArrayNode) manifest.get("auditLog");
        assertThat(auditLog).hasSize(1);
        assertThat(auditLog.get(0).get("action").asText()).isEqualTo("publish_requested");
        assertThat(auditLog.get(0).get("requestId").asText()).isEqualTo(request.get("id").asText());
        assertThat(keys(auditLog.get(0))).containsExactly("at", "action", "requestId", "stats", "note");
    }

    @Test
    @DisplayName("createPublishRequest：非法文档 400 DOCUMENT_INVALID（document=null 也不能 NPE）")
    void createPublishRequestRejectsInvalidDocument() {
        AssetDefinition asset = orgGraph.resolve("asset-x");
        ObjectNode broken = Json.obj();
        broken.put("nodes", "nope");

        assertThatThrownBy(() -> orgGraph.createPublishRequest(asset, broken, ""))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DOCUMENT_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
        assertThatThrownBy(() -> orgGraph.createPublishRequest(asset, null, ""))
                .isInstanceOfSatisfying(GraphBuilderException.class, error ->
                        assertThat(error.code()).isEqualTo("ORG_GRAPH_DOCUMENT_INVALID"));
    }

    @Test
    @DisplayName("loadRequestSourceModel：按请求里的相对路径读回源表快照，无快照返回 null")
    void loadRequestSourceModelReadsSnapshot() throws IOException {
        AssetDefinition asset = orgGraph.resolve("asset-x");
        Files.createDirectories(asset.storageDir().resolve("publish-requests"));
        Files.writeString(asset.storageDir().resolve("publish-requests").resolve("pr-x.source.json"),
                Json.writePretty(sourceModelFixture()), StandardCharsets.UTF_8);
        ObjectNode request = Json.obj();
        ObjectNode source = Json.obj();
        source.put("file", "publish-requests/pr-x.source.json");
        request.set("source", source);

        ObjectNode loaded = orgGraph.loadRequestSourceModel(asset, request);

        assertThat(loaded).isNotNull();
        assertThat(loaded.get("canonicalDigest").asText()).isEqualTo(MODEL_DIGEST);
        assertThat(orgGraph.loadRequestSourceModel(asset, Json.obj())).isNull();
        assertThat(orgGraph.loadRequestSourceModel(asset, null)).isNull();
    }

    @Test
    @DisplayName("registerAsset：模板来源三选一缺失时 400 TEMPLATE_REQUIRED")
    void registerAssetRequiresTemplateSource() {
        assertThatThrownBy(() -> orgGraph.registerAsset(Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_TEMPLATE_REQUIRED");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
    }

    // ── 夹具 ──

    private String relative(Path path) {
        return dataDir.toAbsolutePath().normalize().relativize(path).toString().replace('\\', '/');
    }

    private void buildFixtureTree() throws IOException {
        String template = templateFixture();
        writeTemplate("asset-a", template);
        writeTemplate("asset-f", template);

        // asset-b：两版已发布，active=v2，草稿内容与 v2 一致 → draftPublished=true
        writeTemplate("asset-b", template);
        writeJson(paths.versionFile("asset-b", "org-graph-v1"), versionDoc("一"));
        writeJson(paths.versionFile("asset-b", "org-graph-v2"), versionDoc("二"));
        writeJson(paths.draft("asset-b"), versionDoc("二"));
        writeJson(paths.manifest("asset-b"), manifest("asset-b", "org-graph-v2",
                versionEntry("org-graph-v1", "2026-09-01T01:00:00.000Z"),
                versionEntry("org-graph-v2", "2026-09-02T02:00:00.000Z")));

        // asset-c：active=v1，草稿已改动 → draftPublished=false
        writeTemplate("asset-c", template);
        writeJson(paths.versionFile("asset-c", "org-graph-v1"), versionDoc("一"));
        writeJson(paths.draft("asset-c"), versionDoc("二"));
        writeJson(paths.manifest("asset-c"), manifest("asset-c", "org-graph-v1",
                versionEntry("org-graph-v1", "2026-09-01T01:00:00.000Z")));

        // asset-d：模板损坏 → 整个资产被跳过（列表不 500）
        Files.createDirectories(paths.assetStorageDir("asset-d"));
        Files.writeString(paths.assetTemplate("asset-d"), "{oops", StandardCharsets.UTF_8);

        // asset-e：manifest 指向已删除的版本文件且 active 失效 → 启动校准后按「无已发布版本」展示
        writeTemplate("asset-e", template);
        writeJson(paths.manifest("asset-e"), manifest("asset-e", "org-graph-v9",
                versionEntry("org-graph-v9", "2026-09-03T03:00:00.000Z")));

        // asset-x：注册了但没有模板 → listAssets 跳过，发布申请走「无模板裸树质检」路径

        ObjectNode registry = emptyRegistry();
        ArrayNode assets = (ArrayNode) registry.get("assets");
        assets.add(record("asset-a", "甲资产", "全新资产", "2026-01-01T00:00:00.000Z"));
        assets.add(record("asset-b", "乙资产", "已发布两版", "2026-01-02T00:00:00.000Z"));
        assets.add(record("asset-c", "丙资产", "草稿待发布", "2026-01-03T00:00:00.000Z"));
        assets.add(record("asset-d", "坏资产", "模板损坏", "2026-01-04T00:00:00.000Z"));
        assets.add(record("asset-e", "戊资产", "manifest 指向缺失版本", "2026-01-05T00:00:00.000Z"));
        // name 留空：验证 name → template.name → assetId 的回落链
        assets.add(record("asset-f", "", "", "2026-01-06T00:00:00.000Z"));
        assets.add(record("asset-x", "发布夹具", "", "2026-01-07T00:00:00.000Z"));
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
        try (InputStream stream = OrgGraphServiceAssetTest.class
                .getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("模板 fixture 应在测试 classpath 上").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ObjectNode emptyRegistry() {
        ObjectNode registry = Json.obj();
        registry.set("assets", Json.arr());
        registry.set("builtinMeta", Json.obj());
        return registry;
    }

    private static ObjectNode record(String assetId, String name, String description, String createdAt) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", name);
        record.put("description", description);
        record.put("createdAt", createdAt);
        return record;
    }

    private static ObjectNode versionDoc(String title) {
        ObjectNode document = Json.obj();
        document.put("document_id", "fixture");
        ArrayNode nodeArray = Json.arr();
        ObjectNode node = Json.obj();
        node.put("id", "n1");
        node.put("type", "ROOT");
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", "00000");
        properties.put("node_role", "root");
        properties.put("scope_in", "x");
        node.set("properties", properties);
        nodeArray.add(node);
        document.set("nodes", nodeArray);
        document.set("edges", Json.arr());
        return document;
    }

    /** 单节点数组：{@code extraKey} 为 null 时只写 {@code primaryKey}。 */
    private static ArrayNode singleNode(String id, String type, String primaryKey, String primaryValue,
                                        String extraKey, Integer extraValue) {
        ArrayNode nodeArray = Json.arr();
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        ObjectNode properties = Json.obj();
        properties.put(primaryKey, primaryValue);
        if (extraKey != null) {
            properties.put(extraKey, extraValue);
        }
        node.set("properties", properties);
        nodeArray.add(node);
        return nodeArray;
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

    private static ObjectNode sourceModelFixture() {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        model.set("columns", Json.obj());
        ObjectNode row = Json.obj();
        row.put("funcId", "f1");
        row.put("name", "功能1");
        row.put("parentId", "");
        row.put("rowStatus", "valid");
        ArrayNode rows = Json.arr();
        rows.add(row);
        model.set("rows", rows);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        model.set("headers", headers);
        return model;
    }

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }
}
