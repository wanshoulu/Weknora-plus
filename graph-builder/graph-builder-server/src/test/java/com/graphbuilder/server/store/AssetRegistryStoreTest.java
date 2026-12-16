package com.graphbuilder.server.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模板库清单的契约测试。
 *
 * <p>{@code GET /api/org-graph/templates} 的每一项都会被
 * {@code web/src/pages/GraphManagement/RegisterAssetModal.tsx} 直接取字段
 * （{@code templateId / version / nodeTypeCount / edgeTypeCount / error}），
 * 因此字段名、键序、排序口径都必须与 Node 侧 {@code listTemplateLibrary} 一致。
 * 下面的 golden 串由 Node 实现在同一组 fixture 上跑出：
 * <pre>
 * node -e '…复刻 routes/org-graph.js listTemplateLibrary…'
 * </pre>
 */
class AssetRegistryStoreTest {

    private static final String GOLDEN = """
            {"key":"a","file":"a.JSON","templateId":"t-kai","name":"开户","version":"","description":"","nodeTypeCount":0,"edgeTypeCount":0,"defaultLayout":""}
            {"key":"t1","file":"t1.json","templateId":"demo-graph-v1","name":"演示模板","version":"2.0.0","description":"用于对拍的最小模板","nodeTypeCount":2,"edgeTypeCount":1,"defaultLayout":"dagre"}
            {"key":"b","file":"b.json","templateId":"t-yu","name":"余额查询","version":"","description":"","nodeTypeCount":1,"edgeTypeCount":0,"defaultLayout":""}
            {"key":"c","file":"c.json","templateId":"t-zhang","name":"账单","version":"","description":"","nodeTypeCount":0,"edgeTypeCount":0,"defaultLayout":""}
            {"key":"d","file":"d.json","templateId":"t-zhuan","name":"转账","version":"","description":"","nodeTypeCount":0,"edgeTypeCount":0,"defaultLayout":""}
            {"key":"e","file":"e.json","templateId":"t-en","name":"Account","version":"","description":"","nodeTypeCount":0,"edgeTypeCount":0,"defaultLayout":""}
            {"key":"broken","file":"broken.json","error":"模板解析失败"}""";

    @TempDir
    Path dataDir;

    @Test
    @DisplayName("字段名/键序/zh-CN 拼音排序与 Node 逐字节一致；坏文件保留并标 error")
    void listsTemplateLibraryWithNodeContract() throws IOException {
        writeTemplate("t1.json", "{\"template_id\":\"demo-graph-v1\",\"name\":\"演示模板\","
                + "\"template_version\":\"2.0.0\",\"description\":\"用于对拍的最小模板\","
                + "\"node_types\":[{\"type\":\"ROOT\",\"fields\":[]},{\"type\":\"LEAF\",\"fields\":[]}],"
                + "\"edge_types\":[{\"type\":\"has_child\"}],\"layout\":{\"default_layout\":\"dagre\"}}");
        writeTemplate("broken.json", "{oops not json");
        writeTemplate("a.JSON", "{\"name\":\"开户\",\"template_id\":\"t-kai\",\"node_types\":[],\"edge_types\":[]}");
        writeTemplate("b.json", "{\"name\":\"余额查询\",\"template_id\":\"t-yu\","
                + "\"node_types\":[{\"type\":\"LEAF\",\"fields\":[]}],\"edge_types\":[]}");
        writeTemplate("c.json", "{\"name\":\"账单\",\"template_id\":\"t-zhang\",\"node_types\":[],\"edge_types\":[]}");
        // layout 存在但无 default_layout → 回落空串（对应 Node 的 (tpl.layout && tpl.layout.default_layout) || ''）
        writeTemplate("d.json", "{\"template_id\":\"t-zhuan\",\"name\":\"转账\","
                + "\"node_types\":[],\"edge_types\":[],\"layout\":{}}");
        writeTemplate("e.json", "{\"name\":\"Account\",\"template_id\":\"t-en\",\"node_types\":[],\"edge_types\":[]}");
        // 后缀大小写不敏感（/\\.json$/i）；非 .json 文件不进清单
        writeTemplate("notjson.txt", "{\"name\":\"ignored\"}");

        List<ObjectNode> templates = store().listTemplateLibrary();

        assertThat(templates.stream().map(Json::write).toList())
                .containsExactlyElementsOf(Arrays.stream(GOLDEN.split("\n")).toList());
    }

    @Test
    @DisplayName("模板目录不存在时返回空清单，而不是抛错")
    void missingTemplateDirYieldsEmptyList() {
        assertThat(store().listTemplateLibrary()).isEmpty();
    }

    @Test
    @DisplayName("字段回落顺序：name → template_id → key（与 Node 的 || 链一致）")
    void fallsBackToTemplateIdThenKey() throws IOException {
        writeTemplate("only-id.json", "{\"template_id\":\"t-only\",\"node_types\":[],\"edge_types\":[]}");
        writeTemplate("empty.json", "{\"node_types\":[],\"edge_types\":[]}");

        List<ObjectNode> templates = store().listTemplateLibrary();

        assertThat(templates).hasSize(2);
        // 缺 name 时两个条目的排序键分别是 template_id 与 key
        assertThat(templates.get(0).get("name").asText()).isEqualTo("empty");
        assertThat(templates.get(0).get("templateId").asText()).isEqualTo("empty");
        assertThat(templates.get(1).get("name").asText()).isEqualTo("t-only");
        assertThat(templates.get(1).get("templateId").asText()).isEqualTo("t-only");
    }

    private AssetRegistryStore store() {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        return new AssetRegistryStore(new DataPaths(properties));
    }

    private void writeTemplate(String fileName, String content) throws IOException {
        Path dir = dataDir.resolve("graph-builder-templates");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(fileName), content, StandardCharsets.UTF_8);
    }
}
