package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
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
 * {@code graph-builder.template.default-key}：注册资产时的第四种模板来源。
 *
 * <p>这是一处<b>刻意偏离 Node 的能力</b>，所以两侧都要钉：
 * <ul>
 *   <li><b>默认关闭时行为必须与 Node 逐字一致</b>——{@code routes/org-graph.js:3632} 在
 *       {@code templateKey / template / copyFrom} 三选一都缺时给 400
 *       {@code ORG_GRAPH_TEMPLATE_REQUIRED}，连错误文案都不能动
 *       （{@code OrgGraphServiceAssetTest.registerAssetRequiresTemplateSource} 钉状态码与码值，
 *       这里额外钉文案，因为它最容易在改兜底逻辑时被顺手改掉）；</li>
 *   <li><b>开启后不能静默降级</b>——key 拼错必须是 404 {@code TEMPLATE_NOT_FOUND}，
 *       而不是「悄悄不用模板」或「回落成别的模板」。这与配置装载一贯的「显式配的路径
 *       读不到就原样报错，不悄悄换成内置默认」是同一类考量。</li>
 * </ul>
 */
@DisplayName("注册资产的默认模板 key")
class DefaultTemplateKeyTest {

    private static final String TEMPLATE_KEY = "template.intent.v4";
    private static final String TEMPLATE_FILE = TEMPLATE_KEY + ".json";
    private static final String COPY_KEY = "template.copy";
    private static final String ASSET_ID = "demo-asset";

    @TempDir
    Path dataDir;

    // ── 默认关闭 ──

    @Test
    @DisplayName("default-key 为空（默认）：三选一缺失仍是 400 TEMPLATE_REQUIRED，文案逐字不变")
    void disabledByDefaultKeepsNodeContract() throws IOException {
        seedLibrary();
        OrgGraphService orgGraph = service("");

        assertThatThrownBy(() -> orgGraph.registerAsset(bodyWithoutTemplateSource()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_TEMPLATE_REQUIRED");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage())
                            .isEqualTo("注册资产需提供模板来源：templateKey / template / copyFrom 三选一");
                });
        // 失败发生在写盘之前 ⇒ 不该留下任何资产目录
        assertThat(library().resolve(TEMPLATE_FILE)).exists();
        assertThat(dataDir.resolve("graphs/org/custom/" + ASSET_ID)).doesNotExist();
    }

    // ── 开启后 ──

    @Test
    @DisplayName("配了 default-key：不给模板来源也能注册，落到资产私有模板且 starter_graph 置空")
    void defaultKeyIsUsedWhenNoSourceGiven() throws IOException {
        seedLibrary();
        OrgGraphService orgGraph = service(TEMPLATE_KEY);

        AssetDefinition asset = orgGraph.registerAsset(bodyWithoutTemplateSource());

        assertThat(asset.assetId()).isEqualTo(ASSET_ID);
        JsonNode template = orgGraph.assetStore().loadTemplate(asset);
        assertThat(template.path("template_id").asText()).isEqualTo("intent-graph-v4");
        assertThat(template.path("node_types").size()).isPositive();
        assertThat(template.path("edge_types").size()).isPositive();
        // prepareTemplate 的既有语义：新资产只继承 schema，不复制种子图
        assertThat(template.path("starter_graph").path("nodes")).isEmpty();
        assertThat(template.path("starter_graph").path("edges")).isEmpty();
        // 私有模板落盘，模板库那份原封不动（注册是「拷」不是「移」）
        assertThat(dataDir.resolve("graphs/org/custom/" + ASSET_ID + "/template.json")).exists();
        assertThat(library().resolve(TEMPLATE_FILE)).exists();
    }

    @Test
    @DisplayName("显式 templateKey 优先于 default-key")
    void explicitTemplateKeyWins() throws IOException {
        seedLibrary();
        seedLibraryCopy();
        OrgGraphService orgGraph = service(TEMPLATE_KEY);

        ObjectNode body = bodyWithoutTemplateSource();
        body.put("templateKey", COPY_KEY);
        AssetDefinition asset = orgGraph.registerAsset(body);

        assertThat(orgGraph.assetStore().loadTemplate(asset).path("name").asText())
                .isEqualTo("副本模板");
    }

    @Test
    @DisplayName("default-key 拼错：404 TEMPLATE_NOT_FOUND，不静默降级")
    void wrongDefaultKeyFailsLoudly() throws IOException {
        seedLibrary();
        OrgGraphService orgGraph = service("intent-graph-v4");

        assertThatThrownBy(() -> orgGraph.registerAsset(bodyWithoutTemplateSource()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_TEMPLATE_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                });
    }

    @Test
    @DisplayName("default-key 只影响「三选一都缺」这一条路，copyFrom 照常生效")
    void copyFromStillWorks() throws IOException {
        seedLibrary();
        OrgGraphService orgGraph = service(TEMPLATE_KEY);
        orgGraph.registerAsset(bodyWithoutTemplateSource());

        ObjectNode body = Json.obj();
        body.put("assetId", "second-asset");
        body.put("name", "复制来的");
        body.put("copyFrom", ASSET_ID);
        AssetDefinition copied = orgGraph.registerAsset(body);

        assertThat(copied.assetId()).isEqualTo("second-asset");
        assertThat(orgGraph.assetStore().loadTemplate(copied).path("template_id").asText())
                .isEqualTo("intent-graph-v4");
    }

    // ── 夹具 ──

    private OrgGraphService service(String defaultKey) {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        properties.getTemplate().setDefaultKey(defaultKey);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registryStore = new AssetRegistryStore(paths);
        AssetStore assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        QualityPipelineService quality = new QualityPipelineService(assetStore, null);
        return new OrgGraphService(registryStore, assetStore, quality, properties);
    }

    private static ObjectNode bodyWithoutTemplateSource() {
        ObjectNode body = Json.obj();
        body.put("assetId", ASSET_ID);
        body.put("name", "演示资产");
        body.put("description", "默认模板注册");
        return body;
    }

    private Path library() {
        return dataDir.resolve("graph-builder-templates");
    }

    private void seedLibrary() throws IOException {
        Files.createDirectories(library());
        try (InputStream in = DefaultTemplateKeyTest.class.getResourceAsStream("/fixtures/" + TEMPLATE_FILE)) {
            assertThat(in).as("测试夹具 /fixtures/%s 应在 classpath 上", TEMPLATE_FILE).isNotNull();
            Files.write(library().resolve(TEMPLATE_FILE), in.readAllBytes());
        }
    }

    /** 同一份模板改个 name 再放一份，用来区分「用了 default-key」还是「用了显式 templateKey」。 */
    private void seedLibraryCopy() throws IOException {
        ObjectNode template = (ObjectNode) Json.read(library().resolve(TEMPLATE_FILE));
        template.put("name", "副本模板");
        Files.writeString(library().resolve(COPY_KEY + ".json"),
                Json.writePretty(template), StandardCharsets.UTF_8);
    }
}
