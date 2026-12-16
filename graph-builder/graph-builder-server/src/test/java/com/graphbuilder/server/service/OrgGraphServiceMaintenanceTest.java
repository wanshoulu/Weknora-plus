package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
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
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 资产维护端点：元数据更新、资产删除、active 回滚、放弃草稿、删除历史版本（Phase 1.5），
 * 外加回滚为草稿 {@code POST /assets/:id/versions/:v/to-draft}（Phase 1 端点，同一份夹具）。
 *
 * <p>夹具目录树与 Node 对拍沙箱铺的那份逐字节一致，所有 golden（响应体、注册表记录、
 * manifest 形状、删除后残留的文件清单）都是 Node 版路由在同一份夹具上的实跑输出，
 * 生成方式见 docs/03-parity-testing.md §3.4。审计条目里的 {@code at} 由
 * {@code Timestamps.now()} 产生，Node 侧对拍时把时钟钉在固定值，这里只校验形状。
 *
 * <p>五条最容易被移植漏掉的语义：
 * <ol>
 *   <li>{@code PATCH} 的 {@code String(body.name)} 强转：JSON {@code null} 落成字面量 {@code "null"}；</li>
 *   <li>{@code DELETE /draft} 只删草稿文件，源表快照 / 暂存 / 历史全部保留，质量产物三类 {@code *.json} 清空；</li>
 *   <li>{@code DELETE /versions/:v} 只删 {@code <v>.json}，随版本的源表快照与质检报告保留；</li>
 *   <li>失败分支（active 版本、版本不存在、名称为空）在写盘**之前**抛出，manifest 不留痕；</li>
 *   <li>{@code rollbacks} 在删除版本时总会被写回，原本缺失的键因此被补成空数组；</li>
 *   <li>回滚为草稿要连带还原随版本固化的源表快照、作废旧质检产物，且**不写** {@code rollbacks}
 *       （那份记录只属于 {@code PUT active}）。</li>
 * </ol>
 */
@DisplayName("资产维护：PATCH/DELETE 资产 · PUT active · DELETE 草稿/版本 · 回滚为草稿")
class OrgGraphServiceMaintenanceTest {

    private static final String ISO_INSTANT = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$";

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
    }

    // ── PATCH /assets/{id} ──

    @Test
    @DisplayName("PATCH：改 name 与 description，注册表其它字段与其它资产原样不动")
    void patchUpdatesNameAndDescription() {
        ObjectNode body = Json.obj();
        body.put("name", "改名后");
        body.put("description", "新描述");

        ObjectNode result = orgGraph.updateAsset("asset-a", body);

        assertThat(Json.write(result)).isEqualTo("{\"assetId\":\"asset-a\",\"updated\":true}");
        assertThat(Json.write(recordOf("asset-a")))
                .isEqualTo("{\"assetId\":\"asset-a\",\"name\":\"改名后\",\"description\":\"新描述\","
                        + "\"createdAt\":\"2026-01-01T00:00:00.000Z\"}");
        assertThat(recordOf("asset-b").get("name").asText()).isEqualTo("乙资产");
    }

    @Test
    @DisplayName("PATCH：name 走 String().trim()，description 不 trim；未传的字段保持原值")
    void patchTrimsNameOnly() {
        ObjectNode body = Json.obj();
        body.put("name", "  带空格的名称  ");

        orgGraph.updateAsset("asset-a", body);
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("带空格的名称");
        assertThat(recordOf("asset-a").get("description").asText()).isEqualTo("全新资产");

        ObjectNode descriptionOnly = Json.obj();
        descriptionOnly.put("description", "  保留空格  ");
        orgGraph.updateAsset("asset-a", descriptionOnly);
        assertThat(recordOf("asset-a").get("description").asText()).isEqualTo("  保留空格  ");
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("带空格的名称");
    }

    @Test
    @DisplayName("PATCH：JS 的 String() 强转——null 落成 \"null\"、12.50 落成 \"12.5\"")
    void patchCoercesNonStringValues() {
        orgGraph.updateAsset("asset-a", Json.readObject("{\"name\":null}"));
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("null");

        orgGraph.updateAsset("asset-a", Json.readObject("{\"name\":12.50}"));
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("12.5");

        orgGraph.updateAsset("asset-a", Json.readObject("{\"name\":true,\"description\":[\"a\",\"b\"]}"));
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("true");
        assertThat(recordOf("asset-a").get("description").asText()).isEqualTo("a,b");
    }

    @Test
    @DisplayName("PATCH：空白名称 400 ASSET_NAME_EMPTY，且校验先于写入（注册表不留痕）")
    void patchRejectsBlankName() {
        assertThatThrownBy(() -> orgGraph.updateAsset("asset-a", Json.readObject("{\"name\":\"   \"}")))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NAME_EMPTY");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("名称不能为空");
                });
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("甲资产");
        // 空串 description 合法（Node 只对 name 做非空校验）
        orgGraph.updateAsset("asset-a", Json.readObject("{\"description\":\"\"}"));
        assertThat(recordOf("asset-a").get("description").asText()).isEmpty();
    }

    @Test
    @DisplayName("PATCH：空 body / 无 body 都算「不传字段」，返回 updated:true 且注册表不变；未知字段忽略")
    void patchWithoutFieldsIsNoop() {
        String before = Json.write(registryStore.loadRegistry());

        assertThat(Json.write(orgGraph.updateAsset("asset-a", Json.obj())))
                .isEqualTo("{\"assetId\":\"asset-a\",\"updated\":true}");
        assertThat(Json.write(orgGraph.updateAsset("asset-a", null)))
                .isEqualTo("{\"assetId\":\"asset-a\",\"updated\":true}");
        orgGraph.updateAsset("asset-b", Json.readObject("{\"name\":\"新名\",\"unknownField\":\"x\"}"));

        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("甲资产");
        assertThat(recordOf("asset-b").get("name").asText()).isEqualTo("新名");
        assertThat(recordOf("asset-b").has("unknownField")).isFalse();
        assertThat(Json.write(registryStore.loadRegistry())).isNotEqualTo(before);
    }

    @Test
    @DisplayName("PATCH：资产不存在 404 ASSET_NOT_FOUND；严格解析不回落默认资产")
    void patchUnknownAssetFails() {
        assertThatThrownBy(() -> orgGraph.updateAsset("nope", Json.readObject("{\"name\":\"x\"}")))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("图谱资产不存在：nope");
                });
        assertThatThrownBy(() -> orgGraph.updateAsset("  ", Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND"));
        assertThat(recordOf("asset-a").get("name").asText()).isEqualTo("甲资产");
    }

    // ── DELETE /assets/{id} ──

    @Test
    @DisplayName("DELETE 资产：摘注册表记录 + 递归删存储目录，别的资产一个文件都不动")
    void deleteAssetRemovesRecordAndStorage() {
        ObjectNode result = orgGraph.deleteAsset("asset-a");

        assertThat(Json.write(result)).isEqualTo("{\"assetId\":\"asset-a\",\"deleted\":true}");
        assertThat(registryStore.records()).hasSize(2);
        assertThat(registryStore.records().stream().map(record -> record.get("assetId").asText()).toList())
                .containsExactly("asset-b", "asset-c");
        assertThat(Files.exists(paths.assetStorageDir("asset-a"))).isFalse();
        assertThat(treeOf("asset-b")).containsExactly(
                "drafts/org-graph-draft.json",
                "org-graph-manifest.json",
                "org-graph-v1.json",
                "org-graph-v1.source.json",
                "org-graph-v2.json",
                "org-graph-v3.json",
                "org-graph-v3.source.json",
                "quality/org-graph-v1.quality.json");
        // 删除后该资产不可再解析
        assertThatThrownBy(() -> orgGraph.deleteAsset("asset-a"))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND"));
    }

    @Test
    @DisplayName("DELETE 资产：注册表被人工塞进越界 assetId 时拒绝递归删除（400 ASSET_ID_INVALID）")
    void deleteAssetRefusesToEscapeStorageRoot() throws IOException {
        ObjectNode registry = registryStore.loadRegistry();
        ((ArrayNode) registry.get("assets")).add(record("../../../escape", "越界", "", "2026-01-09T00:00:00.000Z"));
        registryStore.saveRegistry(registry);

        assertThatThrownBy(() -> orgGraph.deleteAsset("../../../escape"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_ID_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
        assertThat(Files.isDirectory(paths.orgStorageDir())).isTrue();
        assertThat(treeOf("asset-a")).isNotEmpty();
    }

    // ── PUT /assets/{id}/active ──

    @Test
    @DisplayName("PUT active：切指针 + 追加 rollbacks + 审计 rollback，版本文件一个不动")
    void setActiveVersionSwitchesPointer() {
        ObjectNode result = orgGraph.setActiveVersion("asset-b", Json.readObject("{\"version\":\"org-graph-v3\"}"));

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-b\",\"activeVersion\":\"org-graph-v3\","
                        + "\"previous\":\"org-graph-v2\"}");
        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("active_version").asText()).isEqualTo("org-graph-v3");
        assertThat(manifest.get("versions")).hasSize(3);
        assertThat(manifest.get("rollbacks")).hasSize(2);
        ObjectNode rollback = (ObjectNode) manifest.get("rollbacks").get(1);
        assertThat(fieldOrder(rollback)).containsExactly("from", "to", "at");
        assertThat(rollback.get("from").asText()).isEqualTo("org-graph-v2");
        assertThat(rollback.get("to").asText()).isEqualTo("org-graph-v3");
        assertThat(rollback.get("at").asText()).matches(ISO_INSTANT);
        ObjectNode audit = (ObjectNode) manifest.get("auditLog").get(0);
        assertThat(fieldOrder(audit)).containsExactly("at", "action", "from", "to");
        assertThat(audit.get("action").asText()).isEqualTo("rollback");
        assertThat(treeOf("asset-b")).hasSize(8);
    }

    @Test
    @DisplayName("PUT active：原 active 为 null 时 previous 与 rollbacks.from 都是 JSON null")
    void setActiveFromNullWritesNullPrevious() throws IOException {
        write(paths.manifest("asset-a"), Json.read("""
                {"asset_id":"asset-a","active_version":null,"versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json",
                   "published_at":"2026-09-01T01:00:00.000Z","note":"初版","stats":{"nodes":7,"edges":4}}]}"""));
        write(paths.versionFile("asset-a", "org-graph-v1"), Json.read(fixture("content.v1.json")));

        ObjectNode result = orgGraph.setActiveVersion("asset-a", Json.readObject("{\"version\":\"org-graph-v1\"}"));

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-a\",\"activeVersion\":\"org-graph-v1\",\"previous\":null}");
        ObjectNode manifest = manifestOf("asset-a");
        assertThat(manifest.get("rollbacks").get(0).get("from").isNull()).isTrue();
        assertThat(manifest.get("auditLog").get(0).get("from").isNull()).isTrue();
    }

    @Test
    @DisplayName("PUT active：已是 active 报 400、版本不存在报 404，manifest 都不留痕")
    void setActiveVersionRejectsBadTargets() {
        assertThatThrownBy(() -> orgGraph.setActiveVersion("asset-b", Json.readObject("{\"version\":\"org-graph-v2\"}")))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_ALREADY_ACTIVE");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("该版本已是 active：org-graph-v2");
                });
        assertThatThrownBy(() -> orgGraph.setActiveVersion("asset-b", Json.readObject("{\"version\":\"org-graph-v9\"}")))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("版本不存在：org-graph-v9");
                });
        // 缺省与 null 都归一成空串，随后在版本查找里 404（文案末尾为空）
        assertThatThrownBy(() -> orgGraph.setActiveVersion("asset-b", Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.getMessage()).isEqualTo("版本不存在：");
                });
        assertThatThrownBy(() -> orgGraph.setActiveVersion("asset-b", Json.readObject("{\"version\":null}")))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND"));

        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("active_version").asText()).isEqualTo("org-graph-v2");
        assertThat(manifest.get("rollbacks")).hasSize(1);
        assertThat(manifest.has("auditLog")).isTrue();
        assertThat(manifest.get("auditLog")).isEmpty();
    }

    @Test
    @DisplayName("PUT active：manifest 原本没有 rollbacks 键时按需补出（Node 的 rollbacks || []）")
    void setActiveCreatesRollbacksWhenMissing() {
        ObjectNode result = orgGraph.setActiveVersion("asset-c", Json.readObject("{\"version\":\"org-graph-v1\"}"));

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-c\",\"activeVersion\":\"org-graph-v1\","
                        + "\"previous\":\"org-graph-v2\"}");
        ObjectNode manifest = manifestOf("asset-c");
        assertThat(fieldOrder(manifest)).containsExactly("asset_id", "active_version", "versions",
                "rollbacks", "auditLog");
        assertThat(manifest.get("rollbacks")).hasSize(1);
    }

    // ── DELETE /assets/{id}/draft ──

    @Test
    @DisplayName("DELETE 草稿：草稿与三类质量产物消失，源表快照 / 暂存 / 历史 / 非 json 文件保留")
    void discardDraftClearsQualityArtifactsOnly() {
        ObjectNode result = orgGraph.discardDraft("asset-a");

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-a\",\"discarded\":true,\"hadDraft\":true}");
        assertThat(treeOf("asset-a")).containsExactly(
                "drafts/history/draft-2026-01-01T00-00-00-000Z-abcd-7n.json",
                "drafts/source-model.json",
                "drafts/source-model.staged.json",
                "org-graph-manifest.json",
                "quality/scans/keep.txt");
        ObjectNode audit = (ObjectNode) manifestOf("asset-a").get("auditLog").get(1);
        assertThat(fieldOrder(audit)).containsExactly("at", "action");
        assertThat(audit.get("action").asText()).isEqualTo("discard_draft");
        assertThat(audit.get("at").asText()).matches(ISO_INSTANT);
    }

    @Test
    @DisplayName("DELETE 草稿：幂等——第二次 hadDraft=false 且不再追加审计")
    void discardDraftIsIdempotent() {
        assertThat(orgGraph.discardDraft("asset-a").get("hadDraft").asBoolean()).isTrue();
        ObjectNode second = orgGraph.discardDraft("asset-a");

        assertThat(Json.write(second))
                .isEqualTo("{\"assetId\":\"asset-a\",\"discarded\":true,\"hadDraft\":false}");
        assertThat(manifestOf("asset-a").get("auditLog")).hasSize(2);
    }

    @Test
    @DisplayName("DELETE 草稿：本来就没草稿时不碰 manifest（连 auditLog 键都不补）")
    void discardDraftWithoutDraftLeavesManifestAlone() {
        ObjectNode result = orgGraph.discardDraft("asset-c");

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-c\",\"discarded\":true,\"hadDraft\":false}");
        ObjectNode manifest = manifestOf("asset-c");
        assertThat(manifest.has("auditLog")).isFalse();
        assertThat(fieldOrder(manifest)).containsExactly("asset_id", "active_version", "versions");
        assertThat(treeOf("asset-c")).containsExactly("org-graph-manifest.json", "org-graph-v1.json",
                "org-graph-v2.json");
    }

    // ── DELETE /assets/{id}/versions/{version} ──

    @Test
    @DisplayName("DELETE 版本：条目与 <v>.json 删除，随版本的源表快照与质检报告保留")
    void deleteVersionRemovesEntryAndFileOnly() {
        ObjectNode result = orgGraph.deleteVersion("asset-b", "org-graph-v3");

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-b\",\"version\":\"org-graph-v3\",\"deleted\":true,"
                        + "\"remaining\":2}");
        assertThat(treeOf("asset-b")).containsExactly(
                "drafts/org-graph-draft.json",
                "org-graph-manifest.json",
                "org-graph-v1.json",
                "org-graph-v1.source.json",
                "org-graph-v2.json",
                "org-graph-v3.source.json",
                "quality/org-graph-v1.quality.json");
        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("versions")).hasSize(2);
        // 回滚记录没有指向 v3 的，原样保留
        assertThat(manifest.get("rollbacks")).hasSize(1);
        ObjectNode audit = (ObjectNode) manifest.get("auditLog").get(0);
        assertThat(fieldOrder(audit)).containsExactly("at", "action", "version");
        assertThat(audit.get("action").asText()).isEqualTo("delete_version");
        assertThat(audit.get("version").asText()).isEqualTo("org-graph-v3");
    }

    @Test
    @DisplayName("DELETE 版本：指向该版本的回滚记录一并剪掉，避免 UI 给出失效的回滚目标")
    void deleteVersionPrunesRollbacks() {
        ObjectNode result = orgGraph.deleteVersion("asset-b", "org-graph-v1");

        assertThat(result.get("remaining").asInt()).isEqualTo(2);
        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("rollbacks")).isEmpty();
        assertThat(Files.exists(paths.versionFile("asset-b", "org-graph-v1"))).isFalse();
        assertThat(Files.exists(paths.versionFile("asset-b", "org-graph-v2"))).isTrue();
    }

    @Test
    @DisplayName("DELETE 版本：manifest 缺 rollbacks/auditLog 键时两个键都被补出来（Node 的 || [] 语义）")
    void deleteVersionBackfillsMissingManifestKeys() {
        ObjectNode result = orgGraph.deleteVersion("asset-c", "org-graph-v1");

        assertThat(Json.write(result))
                .isEqualTo("{\"assetId\":\"asset-c\",\"version\":\"org-graph-v1\",\"deleted\":true,"
                        + "\"remaining\":1}");
        ObjectNode manifest = manifestOf("asset-c");
        assertThat(fieldOrder(manifest)).containsExactly("asset_id", "active_version", "versions",
                "rollbacks", "auditLog");
        assertThat(manifest.get("rollbacks")).isEmpty();
        assertThat(manifest.get("auditLog").get(0).get("action").asText()).isEqualTo("delete_version");
    }

    @Test
    @DisplayName("DELETE 版本：active 版本 400 VERSION_ACTIVE、版本不存在 404，manifest 与文件都不动")
    void deleteVersionRejectsActiveAndUnknown() {
        assertThatThrownBy(() -> orgGraph.deleteVersion("asset-b", "org-graph-v2"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_ACTIVE");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage())
                            .isEqualTo("active 版本不可删除，请先切换 active 到其他版本");
                });
        assertThatThrownBy(() -> orgGraph.deleteVersion("asset-b", "org-graph-v9"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                });

        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("versions")).hasSize(3);
        assertThat(manifest.get("rollbacks")).hasSize(1);
        assertThat(manifest.get("auditLog")).isEmpty();
        assertThat(treeOf("asset-b")).hasSize(8);
    }

    // ── POST /assets/{id}/versions/{v}/to-draft：回滚为草稿 ──

    @Test
    @DisplayName("回滚为草稿：响应体 {assetId,version,saved,stats,sourceModel}，源表摘要取自版本快照")
    void rollbackReturnsVersionSourceModelSummary() {
        ObjectNode result = orgGraph.rollbackVersionToDraft("asset-b", "org-graph-v1");

        assertThat(fieldOrder(result))
                .containsExactly("assetId", "version", "saved", "stats", "sourceModel");
        assertThat(Json.write(result.get("stats"))).isEqualTo("{\"nodes\":7,\"edges\":4}");
        assertThat(result.get("saved").booleanValue()).isTrue();

        ObjectNode summary = (ObjectNode) result.get("sourceModel");
        assertThat(fieldOrder(summary)).containsExactly("schema", "digest", "pendingDigest", "origin",
                "rows", "headers", "columns", "file", "pending");
        assertThat(summary.get("schema").intValue()).isEqualTo(2);
        assertThat(summary.get("digest").asText())
                .isEqualTo("sha256:877e6c9ae86ba6bc0df06257b75d0dbc9253c5a06498906545acfe07447c8b07");
        assertThat(summary.get("pendingDigest").asText())
                .isEqualTo("sha256:f66d6f6fe7fea5d9d9bd5b0cc715790bd4b4a2a03316cfc4c17b1b353b3be594");
        assertThat(summary.get("origin").asText()).isEqualTo("import");
        assertThat(summary.get("rows").intValue()).isZero();
        assertThat(summary.get("headers").intValue()).isEqualTo(1);
        assertThat(summary.get("columns").get("funcId").asText()).isEqualTo("功能ID");
        assertThat(summary.get("pending").intValue()).isZero();
        assertThat(fieldOrder(summary.get("file"))).containsExactly("name", "sheet", "importedAt");
        assertThat(summary.get("file").get("importedAt").asText()).matches(ISO_INSTANT);
    }

    @Test
    @DisplayName("回滚为草稿：旧草稿进历史、版本源表落成草稿源表（assetId 在最后）、质检产物作废")
    void rollbackRewritesDraftAndClearsQualityArtifacts() throws IOException {
        write(paths.qualityDir("asset-b", "scans").resolve("latest.json"),
                Json.readObject("{\"schema\":1,\"findings\":[]}"));
        writeRaw(paths.qualityDir("asset-b", "scans").resolve("keep.txt"), "not-json");

        orgGraph.rollbackVersionToDraft("asset-b", "org-graph-v1");

        AssetDefinition asset = registryStore.resolveStrict("asset-b");
        ObjectNode draft = assetStore.loadDraft(asset);
        assertThat(draft.get("nodes")).hasSize(7);
        assertThat(draft.get("edges")).hasSize(4);
        // metadata 由 saveDraft 统一补齐，没有 rolled_back_from 这种自造字段
        assertThat(fieldOrder(draft.get("metadata")))
                .containsExactly("name", "status", "updated_at", "sourceDigest");
        assertThat(draft.get("metadata").get("status").asText()).isEqualTo("draft");
        assertThat(draft.get("metadata").get("sourceDigest").asText())
                .isEqualTo("sha256:877e6c9ae86ba6bc0df06257b75d0dbc9253c5a06498906545acfe07447c8b07");

        ObjectNode draftModel = assetStore.readDraftSourceModel(asset);
        assertThat(fieldOrder(draftModel)).endsWith("canonicalDigest", "pendingDigest", "assetId");
        assertThat(draftModel.get("assetId").asText()).isEqualTo("asset-b");

        // 旧草稿（v2，5 条边）进历史；归档名带随机串，只校验形状
        assertThat(treeOf("asset-b")).hasSize(11);
        assertThat(treeOf("asset-b")).anyMatch(item -> item.matches(
                "drafts/history/draft-\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{3}-[a-z0-9]{4}-7n\\.json"));

        // 质量产物：三类目录下的 *.json 清空，非 JSON 文件与版本级质检报告保留
        assertThat(Files.exists(paths.qualityDir("asset-b", "scans").resolve("latest.json"))).isFalse();
        assertThat(Files.exists(paths.qualityDir("asset-b", "scans").resolve("keep.txt"))).isTrue();
        assertThat(Files.exists(paths.qualityDir("asset-b", "").resolve("org-graph-v1.quality.json"))).isTrue();

        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("rollbacks")).hasSize(1);
        assertThat(manifest.get("rollbacks").get(0).get("to").asText()).isEqualTo("org-graph-v2");
        assertThat(manifest.get("auditLog")).hasSize(1);
        ObjectNode entry = (ObjectNode) manifest.get("auditLog").get(0);
        assertThat(fieldOrder(entry)).containsExactly("at", "action", "version", "from");
        assertThat(entry.get("action").asText()).isEqualTo("rollback_to_draft");
        assertThat(entry.get("version").asText()).isEqualTo("org-graph-v1");
        assertThat(entry.get("from").asText()).isEqualTo("org-graph-v2");
        assertThat(entry.get("at").asText()).matches(ISO_INSTANT);
    }

    @Test
    @DisplayName("回滚为草稿：版本无源表快照时 sourceModel 为 null，补出 auditLog 但不补 rollbacks")
    void rollbackWithoutSourceSnapshot() {
        ObjectNode result = orgGraph.rollbackVersionToDraft("asset-c", "org-graph-v2");

        assertThat(Json.write(result)).isEqualTo("{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
                + "\"saved\":true,\"stats\":{\"nodes\":7,\"edges\":5},\"sourceModel\":null}");

        ObjectNode manifest = manifestOf("asset-c");
        assertThat(fieldOrder(manifest)).containsExactly("asset_id", "active_version", "versions", "auditLog");
        assertThat(manifest.has("rollbacks")).isFalse();
        assertThat(Json.write(manifest.get("auditLog").get(0))).isEqualTo(
                "{\"at\":\"" + manifest.get("auditLog").get(0).get("at").asText() + "\","
                + "\"action\":\"rollback_to_draft\",\"version\":\"org-graph-v2\",\"from\":\"org-graph-v2\"}");

        assertThat(treeOf("asset-c")).containsExactly("drafts/org-graph-draft.json",
                "org-graph-manifest.json", "org-graph-v1.json", "org-graph-v2.json");
        ObjectNode draft = assetStore.loadDraft(registryStore.resolveStrict("asset-c"));
        assertThat(fieldOrder(draft.get("metadata"))).containsExactly("name", "status", "updated_at");
    }

    @Test
    @DisplayName("回滚为草稿：版本名非法 400、版本不在版本链 404、资产不存在 404，manifest 与草稿都不动")
    void rollbackRejectsBadVersionAndUnknownAsset() {
        assertThatThrownBy(() -> orgGraph.rollbackVersionToDraft("asset-b", "org-graph-vv1"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("版本名非法：org-graph-vv1");
                });
        assertThatThrownBy(() -> orgGraph.rollbackVersionToDraft("asset-b", "org-graph-v9"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("版本不存在：org-graph-v9");
                });
        assertThatThrownBy(() -> orgGraph.rollbackVersionToDraft("nope", "org-graph-v1"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                });

        ObjectNode manifest = manifestOf("asset-b");
        assertThat(manifest.get("auditLog")).isEmpty();
        assertThat(manifest.get("rollbacks")).hasSize(1);
        assertThat(treeOf("asset-b")).hasSize(8);
        assertThat(assetStore.loadDraft(registryStore.resolveStrict("asset-b")).get("edges")).hasSize(5);
    }

    // ── 夹具（与 /tmp 下 Node 对拍沙箱铺的目录树逐字节一致）──

    private void buildFixtureTree() throws IOException {
        ObjectNode registry = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(record("asset-a", "甲资产", "全新资产", "2026-01-01T00:00:00.000Z"));
        assets.add(record("asset-b", "乙资产", "已发布三版", "2026-01-02T00:00:00.000Z"));
        assets.add(record("asset-c", "丙资产", "内容检索夹具", "2026-01-03T00:00:00.000Z"));
        registry.set("assets", assets);
        registry.set("builtinMeta", Json.obj());
        registryStore.saveRegistry(registry);

        // asset-a：无已发布版本 + 有草稿 + 三类质量产物（含一个非 .json 文件）
        write(paths.manifest("asset-a"), Json.read("""
                {"asset_id":"asset-a","active_version":null,"versions":[],
                 "auditLog":[{"at":"2026-02-01T00:00:00.000Z","action":"publish"}]}"""));
        write(paths.draft("asset-a"), Json.read(fixture("content.v1.json")));
        write(paths.draftSourceModel("asset-a"), Json.readObject("{\"schema\":1,\"headers\":[\"功能ID\"],\"rows\":[]}"));
        write(paths.stagedSourceModel("asset-a"), Json.read("""
                {"documentDigest":"sha256:x","stagedAt":"2026-02-02T00:00:00.000Z","model":{}}"""));
        write(paths.draftHistoryDir("asset-a").resolve("draft-2026-01-01T00-00-00-000Z-abcd-7n.json"),
                Json.read(fixture("content.v1.json")));
        write(paths.qualityDir("asset-a", "scans").resolve("latest.json"), Json.readObject("{\"schema\":1,\"findings\":[]}"));
        write(paths.qualityDir("asset-a", "proposals").resolve("prop-1.json"), Json.readObject("{\"proposalId\":\"prop-1\"}"));
        write(paths.qualityDir("asset-a", "reviews").resolve("sess-1.json"), Json.readObject("{\"sessionId\":\"sess-1\"}"));
        writeRaw(paths.qualityDir("asset-a", "scans").resolve("keep.txt"), "not-json");

        // asset-b：三版已发布，active=v2，v1/v3 可删；随版本快照与质检报告用于验证删除范围
        write(paths.manifest("asset-b"), Json.read("""
                {"asset_id":"asset-b","active_version":"org-graph-v2","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json",
                   "published_at":"2026-09-01T01:00:00.000Z","note":"初版","stats":{"nodes":7,"edges":4}},
                  {"version":"org-graph-v2","file":"org-graph-v2.json",
                   "published_at":"2026-09-02T02:00:00.000Z","note":"第二版","stats":{"nodes":7,"edges":5}},
                  {"version":"org-graph-v3","file":"org-graph-v3.json",
                   "published_at":"2026-09-03T03:00:00.000Z","note":"第三版","stats":{"nodes":7,"edges":5}}],
                 "rollbacks":[{"from":"org-graph-v1","to":"org-graph-v2","at":"2026-09-02T05:00:00.000Z"}],
                 "auditLog":[]}"""));
        write(paths.versionFile("asset-b", "org-graph-v1"), Json.read(fixture("content.v1.json")));
        write(paths.versionFile("asset-b", "org-graph-v2"), Json.read(fixture("content.v2.json")));
        write(paths.versionFile("asset-b", "org-graph-v3"), Json.read(fixture("content.v2.json")));
        write(paths.versionSourceModel("asset-b", "org-graph-v1"),
                Json.readObject("{\"schema\":1,\"headers\":[\"功能ID\"],\"rows\":[]}"));
        write(paths.versionSourceModel("asset-b", "org-graph-v3"),
                Json.readObject("{\"schema\":1,\"headers\":[\"功能ID\"],\"rows\":[]}"));
        write(paths.qualityDir("asset-b", "").resolve("org-graph-v1.quality.json"),
                Json.readObject("{\"schema\":1,\"version\":\"org-graph-v1\"}"));
        write(paths.draft("asset-b"), Json.read(fixture("content.v2.json")));

        // asset-c：manifest 刻意不带 rollbacks / auditLog 键，用于验证按需补写
        write(paths.manifest("asset-c"), Json.read("""
                {"asset_id":"asset-c","active_version":"org-graph-v2","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json",
                   "published_at":"2026-09-01T01:00:00.000Z","note":"初版","stats":{"nodes":7,"edges":4}},
                  {"version":"org-graph-v2","file":"org-graph-v2.json",
                   "published_at":"2026-09-02T02:00:00.000Z","note":"第二版","stats":{"nodes":7,"edges":5}}]}"""));
        write(paths.versionFile("asset-c", "org-graph-v1"), Json.read(fixture("content.v1.json")));
        write(paths.versionFile("asset-c", "org-graph-v2"), Json.read(fixture("content.v2.json")));
    }

    private static ObjectNode record(String assetId, String name, String description, String createdAt) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", name);
        record.put("description", description);
        record.put("createdAt", createdAt);
        return record;
    }

    private ObjectNode recordOf(String assetId) {
        return registryStore.records().stream()
                .filter(record -> assetId.equals(record.get("assetId").asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("注册表里没有 " + assetId));
    }

    private ObjectNode manifestOf(String assetId) {
        return assetStore.loadManifest(registryStore.resolveStrict(assetId));
    }

    /** 资产目录下残留文件的相对路径清单（升序），对应 Node 对拍脚本的 treeOf。 */
    private List<String> treeOf(String assetId) {
        Path root = paths.assetStorageDir(assetId);
        if (!Files.exists(root)) {
            return List.of();
        }
        List<String> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .forEach(files::add);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        return files;
    }

    private static List<String> fieldOrder(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private void write(Path file, JsonNode value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(value), StandardCharsets.UTF_8);
    }

    private void writeRaw(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static String fixture(String name) throws IOException {
        try (InputStream stream = OrgGraphServiceMaintenanceTest.class.getResourceAsStream("/fixtures/" + name)) {
            assertThat(stream).as("夹具 %s 应在测试 classpath 上", name).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
