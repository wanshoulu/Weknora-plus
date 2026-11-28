package com.graphbuilder.server.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.server.config.GraphBuilderProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 草稿保存 / 归档 / 历史 / 覆盖防线，与 Node 侧 {@code tests/org-graph-draft-history.test.js} 同源。
 *
 * <p>覆盖防线是 2026-09-18「intent-graph 草稿被小图覆盖」事故的兜底：新草稿规模骤减
 * （不足原稿一半且原稿 ≥10 节点）时默认拒绝；旧稿**先归档再报错**，因此任何被拦内容都可恢复。
 *
 * <p>期望值取自 Node 实现实跑（{@code saveDraft / loadDraft / listDraftHistory}），
 * 其中 {@link #MODEL_DIGEST} 是 {@code tools/source-model.js normalize()} 对该源表夹具算出的规范摘要。
 */
@DisplayName("草稿存储：归档 / 历史 / 覆盖防线")
class AssetStoreDraftTest {

    private static final String MODEL_DIGEST =
            "sha256:f9bd91bea9ac5f1d6dad6c661e2884a1383339dc09ac6e42438d7d4e95ea97f1";

    private static final String ASSET_ID = "draft-fixture";

    @TempDir
    Path dataDir;

    private GraphBuilderProperties properties;
    private DataPaths paths;
    private AssetStore store;
    private AssetDefinition asset;

    @BeforeEach
    void setUp() {
        properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        store = new AssetStore(paths, properties);
        ObjectNode record = Json.obj();
        record.put("assetId", ASSET_ID);
        record.put("name", "草稿夹具");
        asset = new AssetDefinition(ASSET_ID, "草稿夹具", "", "2026-01-01T00:00:00.000Z",
                paths.assetStorageDir(ASSET_ID), paths.manifest(ASSET_ID), paths.draft(ASSET_ID),
                paths.assetTemplate(ASSET_ID), record);
    }

    @Test
    @DisplayName("首次保存不产生历史；内容变化覆盖时归档旧稿")
    void firstSaveHasNoHistoryAndChangedContentArchivesPreviousDraft() {
        store.saveDraft(asset, doc(20, "v1"), AssetStore.SaveOptions.defaults());
        assertThat(store.listDraftHistory(asset)).isEmpty();

        store.saveDraft(asset, doc(22, "v2"), AssetStore.SaveOptions.defaults());

        ArrayNode history = store.listDraftHistory(asset);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("nodes").asInt()).isEqualTo(20);
        assertThat(draftNodeCount()).isEqualTo(22);
    }

    @Test
    @DisplayName("覆盖防线：新稿 < 原稿一半且原稿 ≥10 节点时拒绝，原稿完好且已归档")
    void shrinkGuardRejectsHalvingSaveButKeepsArchive() {
        store.saveDraft(asset, doc(30, "big"), AssetStore.SaveOptions.defaults());

        assertThatThrownBy(() -> store.saveDraft(asset, doc(8, "small"), AssetStore.SaveOptions.defaults()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DRAFT_SHRINK_GUARD");
                    assertThat(error.statusCode()).isEqualTo(409);
                });

        assertThat(draftNodeCount()).isEqualTo(30);
        ArrayNode history = store.listDraftHistory(asset);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("nodes").asInt()).isEqualTo(30);
    }

    @Test
    @DisplayName("force=true 放行骤减覆盖（手动保存），旧稿归档可回退")
    void forceBypassesShrinkGuardAndKeepsArchive() {
        store.saveDraft(asset, doc(30, "big"), AssetStore.SaveOptions.defaults());

        store.saveDraft(asset, doc(8, "small"), new AssetStore.SaveOptions(true, false, null));

        assertThat(draftNodeCount()).isEqualTo(8);
        ArrayNode history = store.listDraftHistory(asset);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("nodes").asInt()).isEqualTo(30);
    }

    @Test
    @DisplayName("小草稿之间的正常覆盖不触发防线；内容相同（忽略 metadata）不归档")
    void smallBaselineSkipsGuardAndIdenticalContentSkipsArchive() {
        store.saveDraft(asset, doc(5, "a"), AssetStore.SaveOptions.defaults());
        store.saveDraft(asset, doc(2, "b"), AssetStore.SaveOptions.defaults());
        assertThat(draftNodeCount()).isEqualTo(2);

        int before = store.listDraftHistory(asset).size();
        store.saveDraft(asset, doc(2, "b"), AssetStore.SaveOptions.defaults());

        assertThat(store.listDraftHistory(asset)).hasSize(before);
    }

    @Test
    @DisplayName("skipArchive=true 覆盖草稿但不归档（恢复历史草稿走这条路径）")
    void skipArchiveOverwritesWithoutHistory() {
        store.saveDraft(asset, doc(20, "v1"), AssetStore.SaveOptions.defaults());

        store.saveDraft(asset, doc(3, "restored"), new AssetStore.SaveOptions(true, true, null));

        assertThat(draftNodeCount()).isEqualTo(3);
        assertThat(store.listDraftHistory(asset)).isEmpty();
    }

    @Test
    @DisplayName("历史倒序 + 规模/大小字段 + 保留上限 10 份，.source.json 成对裁剪不留孤儿")
    void historyIsReverseChronologicalCappedAndPrunesSourceSnapshots() throws IOException {
        // 落一份草稿源模型：archiveDraft 会把它作为 .source.json 伴生快照一起归档
        Files.createDirectories(paths.assetStorageDir(ASSET_ID).resolve("drafts"));
        Files.writeString(paths.draftSourceModel(ASSET_ID), Json.writePretty(sourceModelFixture()),
                StandardCharsets.UTF_8);

        store.saveDraft(asset, doc(12, "base"), AssetStore.SaveOptions.defaults());
        for (int index = 0; index < 35; index += 1) {
            // 交错变化内容 + force 放行：每轮都触发归档
            store.saveDraft(asset, doc(12 + (index % 7) + 1, "v" + index),
                    new AssetStore.SaveOptions(true, false, null));
        }

        int keep = properties.getDraftHistoryKeep();
        ArrayNode history = store.listDraftHistory(asset);
        assertThat(history).hasSize(keep);
        List<String> files = new ArrayList<>();
        for (JsonNode item : history) {
            files.add(item.get("file").asText());
            assertThat(item.get("nodes").asInt()).isPositive();
            assertThat(item.get("edges").asInt()).isZero();
            assertThat(item.get("bytes").asLong()).isPositive();
            assertThat(AssetStore.DRAFT_HISTORY_FILE_RE.matcher(item.get("file").asText()).matches()).isTrue();
            assertThat(Instant.parse(item.get("savedAt").asText()).toEpochMilli()).isPositive();
            assertThat(iteratorToList(item.fieldNames())).containsExactly("file", "savedAt", "nodes", "edges", "bytes");
        }
        assertThat(files).isSortedAccordingTo(Comparator.<String>reverseOrder());

        try (var stream = Files.list(paths.draftHistoryDir(ASSET_ID))) {
            List<String> onDisk = stream.map(path -> path.getFileName().toString()).sorted().toList();
            assertThat(onDisk).hasSize(keep * 2);
            assertThat(onDisk.stream().filter(name -> name.endsWith(".source.json")).count()).isEqualTo(keep);
        }
    }

    @Test
    @DisplayName("saveDraft 返回落盘后的 sourceDigest 与 updatedAt，与磁盘文档和入参文档一致")
    void saveWithSourceModelReturnsDigestMatchingDisk() {
        ObjectNode document = doc(12, "v1");

        AssetStore.SaveResult result = store.saveDraft(asset, document,
                new AssetStore.SaveOptions(false, false, sourceModelFixture()));

        assertThat(result.sourceDigest()).matches("^sha256:[0-9a-f]{64}$").isEqualTo(MODEL_DIGEST);
        assertThat(result.updatedAt()).isNotEmpty();
        ObjectNode onDisk = store.loadDraft(asset);
        assertThat(onDisk.path("metadata").get("sourceDigest").asText()).isEqualTo(result.sourceDigest());
        assertThat(onDisk.path("metadata").get("updated_at").asText()).isEqualTo(result.updatedAt());
        // 入参文档被就地改写：调用方（前端内存文档）据此写回，避免带着旧摘要去质检误报 G02
        assertThat(document.path("metadata").get("sourceDigest").asText()).isEqualTo(result.sourceDigest());
        assertThat(Json.write(result.toJson())).isEqualTo("{\"sourceDigest\":\"" + MODEL_DIGEST
                + "\",\"updatedAt\":\"" + result.updatedAt() + "\"}");
        // 源模型转正落盘，暂存被清理
        assertThat(store.readDraftSourceModel(asset).get("canonicalDigest").asText()).isEqualTo(MODEL_DIGEST);
        assertThat(store.readStagedSourceModel(asset)).isNull();
    }

    @Test
    @DisplayName("saveDraft 无源模型时回传空摘要且不伪造值")
    void saveWithoutSourceModelReturnsEmptyDigest() {
        ObjectNode document = doc(10, "v");

        AssetStore.SaveResult result = store.saveDraft(asset, document, AssetStore.SaveOptions.defaults());

        assertThat(result.sourceDigest()).isEmpty();
        assertThat(result.updatedAt()).isNotEmpty();
        assertThat(document.path("metadata").has("sourceDigest")).isFalse();
        assertThat(store.loadDraft(asset).path("metadata").has("sourceDigest")).isFalse();
        // metadata 键序与 Node 一致：name → status → updated_at
        assertThat(iteratorToList(document.path("metadata").fieldNames()))
                .containsExactly("name", "status", "updated_at");
        assertThat(document.path("metadata").get("status").asText()).isEqualTo("draft");
        assertThat(document.path("metadata").get("name").asText())
                .isEqualTo("草稿夹具 - " + result.updatedAt().substring(0, 10));
    }

    @Test
    @DisplayName("暂存源模型与文档内容摘要匹配时直接转正，并清理暂存文件")
    void stagedSourceModelIsPromotedWhenDocumentDigestMatches() {
        ObjectNode document = doc(4, "staged");
        store.writeStagedSourceModel(asset, sourceModelFixture(), GraphDigests.draftContentDigest(document));

        AssetStore.SaveResult result = store.saveDraft(asset, document, AssetStore.SaveOptions.defaults());

        assertThat(result.sourceDigest()).isEqualTo(MODEL_DIGEST);
        assertThat(Files.exists(paths.stagedSourceModel(ASSET_ID))).isFalse();
    }

    @Test
    @DisplayName("缺 nodes/edges 数组的文档拒绝保存（400 DRAFT_INVALID）")
    void rejectsDocumentWithoutNodeAndEdgeArrays() {
        ObjectNode broken = Json.obj();
        broken.put("document_id", "bad");
        broken.put("nodes", "nope");

        assertThatThrownBy(() -> store.saveDraft(asset, broken, AssetStore.SaveOptions.defaults()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DRAFT_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
        assertThatThrownBy(() -> store.saveDraft(asset, null, AssetStore.SaveOptions.defaults()))
                .isInstanceOf(GraphBuilderException.class);
    }

    @Test
    @DisplayName("历史文件名校验：非法名 400、不存在 404（挡住 ../ 越权读取）")
    void loadDraftHistoryFileValidatesName() {
        store.saveDraft(asset, doc(6, "v1"), AssetStore.SaveOptions.defaults());
        store.saveDraft(asset, doc(7, "v2"), AssetStore.SaveOptions.defaults());
        String file = store.listDraftHistory(asset).get(0).get("file").asText();

        assertThat(store.loadDraftHistoryFile(asset, file).get("document_id").asText()).isEqualTo("v1");
        assertThatThrownBy(() -> store.loadDraftHistoryFile(asset, "../../../../etc/passwd"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DRAFT_HISTORY_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
        assertThatThrownBy(() -> store.loadDraftHistoryFile(asset, "draft-2026-01-01-00-00-00-000-abcd-1n.json"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DRAFT_HISTORY_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                });
    }

    @Test
    @DisplayName("manifest 损坏时不按空 manifest 继续：先备份现场再报 500")
    void corruptManifestIsBackedUpAndReported() throws IOException {
        Files.createDirectories(asset.storageDir());
        Files.writeString(asset.manifestPath(), "{oops not json", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> store.loadManifest(asset))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_MANIFEST_CORRUPT");
                    assertThat(error.statusCode()).isEqualTo(500);
                });

        try (var stream = Files.list(asset.storageDir())) {
            assertThat(stream.map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith("org-graph-manifest.json.corrupt-"))
                    .count()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("审计日志追加式写入，上限 500 条（超出丢最旧）")
    void appendAuditKeepsLastFiveHundredEntries() {
        ObjectNode manifest = store.loadManifest(asset);

        for (int index = 0; index < 505; index += 1) {
            ObjectNode detail = Json.obj();
            detail.put("index", index);
            store.appendAudit(manifest, "test", detail);
        }

        ArrayNode auditLog = (ArrayNode) manifest.get("auditLog");
        assertThat(auditLog).hasSize(500);
        assertThat(auditLog.get(0).get("index").asInt()).isEqualTo(5);
        assertThat(auditLog.get(499).get("index").asInt()).isEqualTo(504);
        assertThat(iteratorToList(auditLog.get(499).fieldNames())).containsExactly("at", "action", "index");
    }

    @Test
    @DisplayName("版本号推进：只认 org-graph-v{N}，非法名忽略")
    void nextVersionNumberIgnoresMalformedEntries() {
        ObjectNode manifest = Json.obj();
        ArrayNode versions = Json.arr();
        versions.add(version("org-graph-v1"));
        versions.add(version("org-graph-v7"));
        versions.add(version("weird"));
        manifest.set("versions", versions);

        assertThat(store.nextVersionNumber(manifest)).isEqualTo(8);
        assertThat(store.validVersionName("org-graph-v12")).isTrue();
        assertThat(store.validVersionName("org-graph-vX")).isFalse();
        assertThat(store.validVersionName(null)).isFalse();
    }

    private int draftNodeCount() {
        return store.loadDraft(asset).get("nodes").size();
    }

    private static List<String> iteratorToList(java.util.Iterator<String> iterator) {
        List<String> values = new ArrayList<>();
        iterator.forEachRemaining(values::add);
        return values;
    }

    private static ObjectNode version(String name) {
        ObjectNode entry = Json.obj();
        entry.put("version", name);
        return entry;
    }

    private static ObjectNode doc(int nodes, String tag) {
        ObjectNode document = Json.obj();
        document.put("document_id", tag);
        ArrayNode nodeArray = Json.arr();
        for (int index = 0; index < nodes; index += 1) {
            ObjectNode node = Json.obj();
            node.put("id", "n" + index);
            node.put("type", "T");
            ObjectNode properties = Json.obj();
            properties.put("name", "node" + index);
            node.set("properties", properties);
            nodeArray.add(node);
        }
        document.set("nodes", nodeArray);
        document.set("edges", Json.arr());
        return document;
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
}
