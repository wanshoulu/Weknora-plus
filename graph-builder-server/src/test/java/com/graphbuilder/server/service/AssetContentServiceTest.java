package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.query.ContentQuery;
import com.graphbuilder.core.query.VersionDiff;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内容浏览三端点的**装配层**契约：资产解析 → 定版 → 载入版本文档 → 交给 core 计算。
 *
 * <p>检索与比对本身的逐字节 golden 在 core 侧的 {@code ContentQueryTest} / {@code VersionDiffTest}；
 * 这里钉的是 Node 路由独有的那层语义：{@code version} 缺省取 {@code active_version}、
 * 两者皆空报 404、{@code diff} 的 {@code from} 无缺省、以及各条错误码与文案。
 * 全部错误分支的 status/code/message 均来自 Node 版路由在同一份夹具上的实跑输出
 * （驱动方式见 docs/03-parity-testing.md §3.4）。
 */
@DisplayName("内容浏览：/assets/{id}/{content,entities,diff} 的定版与错误分支")
class AssetContentServiceTest {

    private static final String ASSET = "asset-c";
    private static final String V1 = "org-graph-v1";
    private static final String V2 = "org-graph-v2";

    @TempDir
    Path dataDir;

    private DataPaths paths;
    private AssetRegistryStore registryStore;
    private AssetStore assetStore;
    private AssetContentService content;

    @BeforeEach
    void setUp() throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        registryStore = new AssetRegistryStore(paths);
        assetStore = new AssetStore(paths, properties);
        content = new AssetContentService(registryStore, assetStore);
        buildFixtureTree();
    }

    @Test
    @DisplayName("content：version 缺省取 active_version，assetId/version 原样回显，计算交给 core")
    void contentDefaultsToActiveVersion() throws IOException {
        ObjectNode result = content.content(ASSET, null, null, null, null, null);

        assertThat(result.get("assetId").asText()).isEqualTo(ASSET);
        assertThat(result.get("version").asText()).isEqualTo(V2);
        assertThat(result.get("total").asInt()).isEqualTo(7);
        assertThat(Json.write(result)).isEqualTo(Json.write(
                ContentQuery.content(ASSET, V2, Json.read(fixture("content.v2.json")), ContentQuery.Options.none())));
    }

    @Test
    @DisplayName("content：显式 version 优先于 active；空串按缺省处理（JS 的 || 语义）")
    void contentHonoursExplicitVersion() throws IOException {
        assertThat(content.content(ASSET, V1, null, null, null, null).get("version").asText()).isEqualTo(V1);
        assertThat(content.content(ASSET, "", null, null, null, null).get("version").asText()).isEqualTo(V2);
        // v1 独有「跨行转账 API 说明」，v2 已删除
        assertThat(content.content(ASSET, V1, "跨行转账", null, null, null).get("matched").asInt()).isEqualTo(1);
        assertThat(content.content(ASSET, V2, "跨行转账", null, null, null).get("matched").asInt()).isZero();
    }

    @Test
    @DisplayName("content：查询参数原样透传给 core（limit=2px → 2 条、offset 越界 → 空页）")
    void contentPassesQueryParamsThrough() {
        assertThat(content.content(ASSET, null, null, null, "2px", null).get("nodes").size()).isEqualTo(2);
        assertThat(content.content(ASSET, null, null, null, null, "100").get("nodes").size()).isZero();
        assertThat(content.content(ASSET, null, null, null, null, "100").get("matched").asInt()).isEqualTo(7);
        assertThat(content.content(ASSET, null, null, null, "0", null).get("limit").asInt()).isEqualTo(50);
    }

    @Test
    @DisplayName("entity：容器已完成 URL 解码，传解码后的 id 即可命中（ROOT:aaa111）")
    void entityResolvesDecodedNodeId() {
        ObjectNode result = content.entity(ASSET, "ROOT:aaa111", null);

        assertThat(result.get("degree").asInt()).isEqualTo(2);
        assertThat(result.get("neighbors").size()).isEqualTo(2);
        assertThat(result.get("node").get("x").asInt()).isEqualTo(99);
    }

    @Test
    @DisplayName("diff：to 缺省取 active，from 无缺省；计算结果与 core 一致")
    void diffDefaultsToActiveVersion() throws IOException {
        ObjectNode withDefault = content.diff(ASSET, V1, null);
        ObjectNode explicit = content.diff(ASSET, V1, V2);

        assertThat(withDefault.get("to").asText()).isEqualTo(V2);
        assertThat(Json.write(withDefault)).isEqualTo(Json.write(explicit));
        assertThat(Json.write(explicit)).isEqualTo(Json.write(VersionDiff.diff(ASSET, V1, V2,
                Json.read(fixture("content.v1.json")), Json.read(fixture("content.v2.json")))));
        assertThat(explicit.path("summary").path("nodes").get("changed").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("无已发布版本：content/entity 报 404 NO_PUBLISHED_VERSION，diff 先报 400 DIFF_PARAMS")
    void assetWithoutPublishedVersionFails() {
        // asset-a 的 manifest：active_version=null、versions=[]
        assertThatThrownBy(() -> content.content("asset-a", null, null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_NO_PUBLISHED_VERSION");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("该资产还没有已发布版本：asset-a");
                });
        assertThatThrownBy(() -> content.entity("asset-a", "ROOT:aaa111", null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_NO_PUBLISHED_VERSION"));
        // Node 侧 to 为空时 400 先于 404（diff-no-active 实跑为 400 DIFF_PARAMS）
        assertThatThrownBy(() -> content.diff("asset-a", V1, null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DIFF_PARAMS");
                    assertThat(error.statusCode()).isEqualTo(400);
                });
    }

    @Test
    @DisplayName("diff 参数校验：from 缺失或为空串一律 400 DIFF_PARAMS，先于版本不存在的 404")
    void diffRequiresFromAndTo() {
        assertThatThrownBy(() -> content.diff(ASSET, null, V2))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_DIFF_PARAMS");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("缺少 from/to 版本参数");
                });
        assertThatThrownBy(() -> content.diff(ASSET, "", V2))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_DIFF_PARAMS"));
        // 两个都缺 → 仍是 400，不会因为 to 回落 active 而变成「from 缺失」以外的错误
        assertThatThrownBy(() -> content.diff(ASSET, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_DIFF_PARAMS"));
    }

    @Test
    @DisplayName("版本名非法 400 VERSION_INVALID、文件缺失 404 VERSION_NOT_FOUND（含路径穿越）")
    void versionValidationMatchesNode() {
        assertThatThrownBy(() -> content.content(ASSET, "org-graph-vX", null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("版本名非法：org-graph-vX");
                });
        assertThatThrownBy(() -> content.content(ASSET, "org-graph-v9", null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                });
        // 穿越串过不了版本名正则，读不到 data 目录以外的任何文件
        assertThatThrownBy(() -> content.content(ASSET, "../../registry", null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID"));
        assertThatThrownBy(() -> content.diff(ASSET, V1, "org-graph-vX"))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_VERSION_INVALID"));
    }

    @Test
    @DisplayName("实体不存在 404 ENTITY_NOT_FOUND；资产不存在 404 ASSET_NOT_FOUND（严格解析不回落默认资产）")
    void unknownEntityAndAssetFail() {
        assertThatThrownBy(() -> content.entity(ASSET, "NOPE", null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ENTITY_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("实体不存在：NOPE");
                });
        assertThatThrownBy(() -> content.content("nope", null, null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("图谱资产不存在：nope");
                });
        // 严格解析：空 id / 空白 id 都不回落到注册表第一个资产，直接 404
        assertThatThrownBy(() -> content.content("", null, null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND"));
        assertThatThrownBy(() -> content.content("  ", null, null, null, null, null))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_ASSET_NOT_FOUND"));
    }

    // ── 夹具（与 /tmp 下 Node 对拍沙箱铺的目录树逐字节一致）──

    private void buildFixtureTree() throws IOException {
        ObjectNode registry = Json.obj();
        registry.set("assets", Json.arr());
        registry.set("builtinMeta", Json.obj());
        ArrayNode assets = (ArrayNode) registry.get("assets");
        assets.add(record("asset-a", "甲资产", "全新资产", "2026-01-01T00:00:00.000Z"));
        assets.add(record("asset-c", "丙资产", "内容检索夹具", "2026-01-03T00:00:00.000Z"));
        registryStore.saveRegistry(registry);

        write(paths.manifest("asset-a"), Json.read("""
                {"asset_id":"asset-a","active_version":null,"versions":[]}"""));

        write(paths.manifest(ASSET), Json.read("""
                {"asset_id":"asset-c","active_version":"org-graph-v2","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json",
                   "published_at":"2026-09-01T01:00:00.000Z","note":"初版","stats":{"nodes":7,"edges":4}},
                  {"version":"org-graph-v2","file":"org-graph-v2.json",
                   "published_at":"2026-09-02T02:00:00.000Z","note":"第二版","stats":{"nodes":7,"edges":5}}]}"""));
        write(paths.versionFile(ASSET, V1), Json.read(fixture("content.v1.json")));
        write(paths.versionFile(ASSET, V2), Json.read(fixture("content.v2.json")));
    }

    private static ObjectNode record(String assetId, String name, String description, String createdAt) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", name);
        record.put("description", description);
        record.put("createdAt", createdAt);
        return record;
    }

    private void write(Path file, JsonNode value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(value), StandardCharsets.UTF_8);
    }

    private static String fixture(String name) throws IOException {
        try (InputStream stream = AssetContentServiceTest.class.getResourceAsStream("/fixtures/" + name)) {
            assertThat(stream).as("夹具 %s 应在测试 classpath 上", name).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
