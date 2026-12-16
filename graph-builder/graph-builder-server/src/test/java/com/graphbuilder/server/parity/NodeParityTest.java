package com.graphbuilder.server.parity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.deploy.GraphDeployDiff;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.core.quality.QualityScore;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.ValidationReport;
import com.graphbuilder.core.template.X6GraphTemplateValidator;
import com.graphbuilder.core.text.JsCollations;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.DataPaths;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双跑对拍（Node ↔ Java）：在**真实资产数据**上比对确定性计算结果。
 *
 * <p>golden 由 Node 版实现直接产出，不是手写期望值。生成器（原 {@code parity/dump-golden.js}）
 * 已随 Node 仓废弃一并删除，
 * {@code src/test/resources/parity/golden.json} 现在是<b>冻结</b>语料，不能再重刷：
 * <pre>
 * mvn -pl graph-builder-server test -Dtest=NodeParityTest \
 *     -Dgraphbuilder.parity.dataDir=/path/to/graph-builder/data
 * </pre>
 *
 * <p>数据目录解析顺序：{@code -Dgraphbuilder.parity.dataDir} → 从当前目录逐级向上找
 * {@code <ancestor>/graph-builder/data}（要求含 {@code graphs/org/custom}）。
 * 找不到时**跳过而非失败**：golden 依赖宿主机器上是否存在 Node 版数据，
 * 不应让没有该数据的 CI 直接红。跳过时会打印原因。
 *
 * <p>覆盖的是「不含 LLM、不含外部服务」的确定性面：语义摘要、排序口径、模板与图校验、
 * 部署差异、源模型规范化。含 LLM 的语义追加项（R01/R03/R04）不可复现，
 * 对拍方式见 docs/03-parity-testing.md §5。
 *
 * <p>⚠ golden 里的 {@code documentDigest} 与 {@code normalizedSha256} 两组期望值**已停用**
 * （台账 #221）：它们的输入含时钟（{@code metadata.generated_at} / {@code sourceFile.importedAt}），
 * 源表重导入一次就必然对不上，与被测代码无关；而生成器已删、冻结时的数据快照也不在仓里，
 * 期望值无法重算。两个字段仍留在 golden.json（冻结语料不手改），只是不再参与断言。
 */
@DisplayName("Node 双跑对拍（真实数据）")
class NodeParityTest {

    private static JsonNode golden;
    private static Path dataDir;

    @BeforeAll
    static void loadGolden() throws IOException {
        try (InputStream stream = NodeParityTest.class.getResourceAsStream("/parity/golden.json")) {
            assertThat(stream)
                    .as("parity/golden.json 应随仓提交在 test resources 下（生成器已删除，语料已冻结）")
                    .isNotNull();
            golden = Json.mapper().readTree(stream);
        }
        dataDir = resolveDataDir();
        Assumptions.assumeTrue(dataDir != null,
                "未找到 Node 版数据目录（用 -Dgraphbuilder.parity.dataDir=<path> 指定），跳过双跑对拍");
    }

    @Test
    @DisplayName("模板库清单：字段名 / 键序 / zh-CN 拼音排序逐字节一致")
    void templateLibraryMatchesNode() {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        List<ObjectNode> actual = new AssetRegistryStore(new DataPaths(properties)).listTemplateLibrary();

        assertThat(actual.stream().map(Json::write).toList())
                .containsExactlyElementsOf(serialized(golden.path("templateLibrary")));
    }

    @Test
    @DisplayName("模板校验报告：valid / 错误数 / 警告数 / 报告 JSON 的 sha256")
    void templateValidationMatchesNode() {
        for (JsonNode entry : golden.path("templates")) {
            Path file = dataDir.resolve(entry.path("path").asText());
            if (!Files.isRegularFile(file)) {
                continue;
            }
            JsonNode template = Json.read(file);
            ValidationReport report = X6GraphTemplateValidator.validateTemplate(template);
            String label = entry.path("path").asText();

            assertThat(report.valid()).as("%s valid", label).isEqualTo(entry.path("valid").asBoolean());
            assertThat(report.errorCount()).as("%s errorCount", label)
                    .isEqualTo(entry.path("errorCount").asInt());
            assertThat(report.getWarnings()).as("%s warnings", label)
                    .hasSize(entry.path("warningCount").asInt());
            assertThat(types(template.path("node_types"))).as("%s nodeTypes", label)
                    .isEqualTo(texts(entry.path("nodeTypes")));
            assertThat(types(template.path("edge_types"))).as("%s edgeTypes", label)
                    .isEqualTo(texts(entry.path("edgeTypes")));
            assertThat(reportSha256(report)).as("%s 报告序列化 sha256", label)
                    .isEqualTo(entry.path("reportSha256").asText());
        }
    }

    @Test
    @DisplayName("图文档：语义摘要 + 连通性指标 + id 排序口径")
    void documentDigestsMatchNode() {
        List<String> checked = new ArrayList<>();
        for (JsonNode entry : golden.path("documents")) {
            String label = entry.path("path").asText();
            Path file = dataDir.resolve(label);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            checked.add(label);
            JsonNode document = Json.read(file);

            assertThat(document.path("nodes").size()).as("%s nodeCount", label)
                    .isEqualTo(entry.path("nodeCount").asInt());
            assertThat(document.path("edges").size()).as("%s edgeCount", label)
                    .isEqualTo(entry.path("edgeCount").asInt());
            // 不比 documentDigest（台账 #221）：规范化只剔除 published_at / publish_note /
            // updated_at / sourceDigest，**留着 metadata.generated_at** ⇒ 每次重导入源表必红。
            // 语义面由下面两条钉住：draftContentDigest 剔掉整个 metadata，semanticDigest 只看载荷。
            assertThat(GraphDigests.draftContentDigest(document)).as("%s draftContentDigest", label)
                    .isEqualTo(entry.path("draftContentDigest").asText());
            assertThat(GraphProjector.semanticDigest(document)).as("%s semanticDigest", label)
                    .isEqualTo(entry.path("semanticDigest").asText());
            assertThat(Json.write(QualityScore.metricsJson(QualityScore.connectivityMetrics(document))))
                    .as("%s connectivityMetrics", label)
                    .isEqualTo(Json.write(entry.path("metrics")));
            // 排序口径：localeCompare vs 码位序在大小写混排 id 上会分叉，分叉即摘要分叉
            assertThat(orderSha256(document.path("nodes"))).as("%s 节点 id 排序口径", label)
                    .isEqualTo(entry.path("nodeIdOrderSha256").asText());
            assertThat(orderSha256(document.path("edges"))).as("%s 边 id 排序口径", label)
                    .isEqualTo(entry.path("edgeIdOrderSha256").asText());
        }
        assertThat(checked).as("至少应有一份真实文档参与对拍（否则本用例形同跳过）").isNotEmpty();
    }

    @Test
    @DisplayName("图校验（模板驱动第二关）：真实生产图 373 节点 / 372 边")
    void graphValidationMatchesNode() {
        for (JsonNode entry : golden.path("documents")) {
            JsonNode expected = entry.path("validation");
            JsonNode templatePath = entry.get("templatePath");
            if (expected.isMissingNode() || templatePath == null) {
                continue;
            }
            Path file = dataDir.resolve(entry.path("path").asText());
            Path templateFile = dataDir.resolve(templatePath.asText());
            if (!Files.isRegularFile(file) || !Files.isRegularFile(templateFile)) {
                continue;
            }
            String label = entry.path("path").asText();
            ValidationReport report =
                    X6GraphTemplateValidator.validateGraph(Json.read(templateFile), Json.read(file));

            assertThat(report.valid()).as("%s valid", label).isEqualTo(expected.path("valid").asBoolean());
            assertThat(report.errorCount()).as("%s errorCount", label)
                    .isEqualTo(expected.path("errorCount").asInt());
            assertThat(report.getWarnings()).as("%s warningCount", label)
                    .hasSize(expected.path("warningCount").asInt());
            // 两侧都按键排序后再比：Node 侧 histogram 是插入序，与 Java 的累加序未必相同
            assertThat(warningHistogram(report)).as("%s warningHistogram", label)
                    .isEqualTo(Json.write(Json.sortedDeepCopy(expected.path("warningHistogram"))));
            assertThat(reportSha256(report)).as("%s 报告序列化 sha256", label)
                    .isEqualTo(expected.path("reportSha256").asText());
        }
    }

    @Test
    @DisplayName("部署差异（空基线 → 全量新增）：summary 逐字节一致 + 首批业务键一致")
    void deployDiffMatchesNode() {
        for (JsonNode entry : golden.path("documents")) {
            Path file = dataDir.resolve(entry.path("path").asText());
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String label = entry.path("path").asText();
            ObjectNode diff = GraphDeployDiff.diffDocuments(null, Json.read(file), GraphDeployDiff.Options.none());

            // summary 里 changeRate/idDriftRate 必须是 1 / 0 而不是 1.0 / 0.0（JS 数字写法）
            assertThat(Json.write(diff.path("summary"))).as("%s deployDiff.summary", label)
                    .isEqualTo(Json.write(entry.path("deployDiffSummary")));
            assertThat(first(diff.path("nodes").path("added"))).as("%s 前 10 个节点业务键", label)
                    .isEqualTo(texts(entry.path("deployDiffFirstNodeKeys")));
            assertThat(first(diff.path("edges").path("added"))).as("%s 前 10 条边业务键", label)
                    .isEqualTo(texts(entry.path("deployDiffFirstEdgeKeys")));
        }
    }

    @Test
    @DisplayName("源模型：digest / pendingDigest / 行数")
    void sourceModelDigestsMatchNode() {
        for (JsonNode entry : golden.path("sourceModels")) {
            Path file = dataDir.resolve(entry.path("path").asText());
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String label = entry.path("path").asText();
            JsonNode model = Json.read(file);

            assertThat(SourceModel.digest(model)).as("%s digest", label)
                    .isEqualTo(entry.path("digest").asText());
            assertThat(SourceModel.pendingDigest(model)).as("%s pendingDigest", label)
                    .isEqualTo(entry.path("pendingDigest").asText());
            // 不比 normalizedSha256（台账 #221）：normalize 的产物带 sourceFile.importedAt，
            // 该值随每次导入刷新 ⇒ 哈希必然漂移。语义载荷由上面两条 digest 钉住：
            // 它们只覆盖 schema/columns/headers/rows/derived，不含任何时钟字段。
            JsonNode normalized = SourceModel.normalize(model);
            assertThat(normalized.path("rows").size()).as("%s rowCount", label)
                    .isEqualTo(entry.path("rowCount").asInt());
        }
    }

    // ── 工具 ──────────────────────────────────────────────────────────────────

    /** {@code -Dgraphbuilder.parity.dataDir} 优先；否则向上找含真实资产的 {@code graph-builder/data}。 */
    private static Path resolveDataDir() {
        String explicit = System.getProperty("graphbuilder.parity.dataDir");
        if (explicit != null && !explicit.isBlank()) {
            Path path = Paths.get(explicit).toAbsolutePath().normalize();
            return Files.isDirectory(path) ? path : null;
        }
        Path cursor = Paths.get("").toAbsolutePath().normalize();
        while (cursor != null) {
            Path candidate = cursor.resolve("graph-builder").resolve("data");
            // 只有 template 目录不算：要求存在资产目录，避免命中「不含数据的仓库副本」
            if (Files.isDirectory(candidate.resolve("graphs").resolve("org").resolve("custom"))) {
                return candidate;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static String reportSha256(ValidationReport report) {
        return Json.sha256Hex(Json.write(Json.mapper().valueToTree(report)));
    }

    /** 警告码直方图的规范化串（键排序），与 golden 的 {@code warningHistogram} 对齐。 */
    private static String warningHistogram(ValidationReport report) {
        ObjectNode histogram = Json.obj();
        report.getWarnings().forEach(issue -> {
            String code = issue.code();
            histogram.put(code, histogram.path(code).asInt(0) + 1);
        });
        return Json.write(Json.sortedDeepCopy(histogram));
    }

    /** 与 Node 的 {@code ids.sort((a,b)=>a.localeCompare(b))} 同口径后取 sha256。 */
    private static String orderSha256(JsonNode array) {
        List<String> ids = texts(array, "id");
        ids.sort(JsCollations.byRoot());
        return Json.sha256Hex(String.join("\n", ids));
    }

    private static List<String> first(JsonNode array) {
        List<String> values = texts(array);
        return values.size() > 10 ? values.subList(0, 10) : values;
    }

    private static List<String> types(JsonNode array) {
        return texts(array, "type");
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> values.add(item.asText()));
        }
        return values;
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> values.add(item.path(field).asText()));
        }
        return values;
    }

    private static List<String> serialized(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> values.add(Json.write(item)));
        }
        return values;
    }
}
