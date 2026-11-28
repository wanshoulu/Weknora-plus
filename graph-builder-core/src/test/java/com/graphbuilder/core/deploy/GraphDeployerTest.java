package com.graphbuilder.core.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.deploy.DeployerGolden.Harness;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code tools/graph-deployer.js} 的对拍（批次 2C-2c）：B 段 {@code resolveDeployDocument}
 * 15 例 + C 段 {@code deployGraph} 编排 44 例。
 *
 * <p>golden 由 {@code parity/dump-deployer.js} 在 Node 版实现上实跑产出，两份产物的比对口径
 * 都是 {@code JSON.stringify}（{@link Json#stringify}）——它保留插入序、数字走 JS 字面量，
 * 因此「键序」与「300 还是 300.0」这类差异都会被抓住。
 *
 * <p>用例名与 golden 一一对应，一个都不许少：{@link DeployerGolden#assertSectionCovered} 在
 * {@code @AfterAll} 里逐段核对，漏掉的用例会直接报出来。
 */
@DisplayName("graph-deployer：版本解析 + 部署编排（golden 对拍）")
class GraphDeployerTest {

    @AfterAll
    static void coverage() {
        DeployerGolden.assertSectionCovered("resolve", "orchestrate");
    }

    // ── B 段：resolveDeployDocument ──

    @Test
    @DisplayName("resolveDeployDocument：active/draft/显式版本三种来源，以及五种畸形资产目录")
    void resolveDeployDocument(@TempDir Path workDir) {
        DeployerGolden.assertSectionSize("resolve", DeployerGolden.RESOLVE_CASES);
        DeployerGolden.seed(workDir);
        Path dataDir = workDir.resolve("data");
        for (String name : caseNames("resolve")) {
            ObjectNode golden = DeployerGolden.resolveCase(name);
            ObjectNode opts = (ObjectNode) Json.read(golden.get("opts").asText());
            String assetId = opts.hasNonNull("assetId") ? opts.get("assetId").asText() : null;
            String source = opts.has("source") && !opts.get("source").isNull()
                    ? JsonValues.jsString(opts.get("source")) : null;

            ObjectNode record = Json.obj();
            record.put("opts", golden.get("opts").asText());
            try {
                GraphDeployer.ResolvedDocument resolved =
                        GraphDeployer.resolveDeployDocument(dataDir, assetId, source);
                record.put("ok", true);
                record.put("value", Json.stringify(resolveValue(resolved)));
            } catch (RuntimeException failure) {
                record.put("ok", false);
                record.put("error", DeployerGolden.scrub(messageOf(failure), workDir));
            }
            assertThat(Json.stringify(record))
                    .as("resolve.%s", name)
                    .isEqualTo(Json.stringify(golden));
            DeployerGolden.markCovered("resolve", name);
        }
    }

    /** dump 脚本的 {@code record.value}：{@code {source, version, tag, nodeIds}}。 */
    private static ObjectNode resolveValue(GraphDeployer.ResolvedDocument resolved) {
        ObjectNode value = Json.obj();
        value.put("source", resolved.source());
        value.put("version", resolved.version() == null ? "<undefined>" : resolved.version());
        JsonNode document = resolved.document();
        JsonNode tag = JsonValues.truthy(document) ? document.get("tag") : null;
        if (document != null && document.isNull()) {
            value.putNull("tag");
        } else if (tag != null && !tag.isMissingNode()) {
            value.set("tag", tag);
        }
        ArrayNode nodeIds = Json.arr();
        JsonNode nodes = JsonValues.truthy(document) ? document.get("nodes") : null;
        if (JsonValues.isArray(nodes)) {
            for (JsonNode node : nodes) {
                JsonNode id = node.get("id");
                if (id == null || id.isMissingNode()) {
                    nodeIds.addNull();
                } else {
                    nodeIds.add(id);
                }
            }
        }
        value.set("nodeIds", nodeIds);
        return value;
    }

    // ── C 段：deployGraph 编排 ──

    @Test
    @DisplayName("deployGraph：全量单目标 / 双目标 / 逐目标失败隔离 / 错误体回落")
    void orchestrateHappyAndFailures(@TempDir Path workDir) {
        assertOrchestrate(workDir, "fullSingleTarget", "fullTwoTargets", "secondTargetFails",
                "errorBodyFallback", "errorBare");
    }

    @Test
    @DisplayName("deployGraph：graphId 的四种回落与两种缺失报错")
    void orchestrateGraphId(@TempDir Path workDir) {
        assertOrchestrate(workDir, "noGraphId", "blankGraphId", "graphIdFromAssetId", "graphIdPadded");
    }

    @Test
    @DisplayName("deployGraph：targets 过滤（空 / 缺失 / 全 falsy / 只有 graph.url 的扩展目标）")
    void orchestrateTargets(@TempDir Path workDir) {
        assertOrchestrate(workDir, "noTargets", "targetsUndefined", "targetsAllFalsy", "targetGraphUrl");
    }

    @Test
    @DisplayName("deployGraph：batch 归一（默认 300、非正数与坏值回落、超大值照透）")
    void orchestrateBatch(@TempDir Path workDir) {
        assertOrchestrate(workDir, "batchDefault", "batchZero", "batchNegative", "batchBad", "batchBig");
    }

    @Test
    @DisplayName("deployGraph：素材与向量化（无素材直接抛、部分失败 / 全失败都中止导入）")
    void orchestrateVectorize(@TempDir Path workDir) {
        assertOrchestrate(workDir, "noMaterials", "vectorizePartialFail", "vectorizeAllFail");
    }

    @Test
    @DisplayName("deployGraph：steps 开关（vectors/tree/sceneMeta 的默认值与强制值）")
    void orchestrateSteps(@TempDir Path workDir) {
        assertOrchestrate(workDir, "stepsVectorsFalse", "stepsTreeFalse", "stepsSceneMetaForced",
                "stepsSceneMetaOff", "stepsAllFalse");
    }

    @Test
    @DisplayName("deployGraph：增量模式（无基线回落全量、mode 大小写、逐目标基线与素材）")
    void orchestrateIncremental(@TempDir Path workDir) {
        assertOrchestrate(workDir, "incrementalNoBaseline", "incrementalModeBad", "incrementalWithBaseline",
                "incrementalBaseSources", "incrementalBaseMaterials");
    }

    @Test
    @DisplayName("deployGraph：clean 透传与 summary.backend 的三种来源")
    void orchestrateCleanAndSummary(@TempDir Path workDir) {
        assertOrchestrate(workDir, "cleanFalse", "cleanTrue", "summaryBackendFallback",
                "summaryBackendKept", "summaryBackendFromTarget");
    }

    @Test
    @DisplayName("deployGraph：未知后端 / 未知向量库 / 版本文件解析 / 模板缺失 / 进度回调")
    void orchestrateResolution(@TempDir Path workDir) {
        assertOrchestrate(workDir, "unknownBackend", "unknownVectorStore", "resolveDocumentActive",
                "resolveDocumentDraft", "resolveDocumentMissing", "noTemplate", "progressNotFunction",
                "embeddedProgress");
    }

    // ── 内部 ──

    private void assertOrchestrate(Path workDir, String... names) {
        DeployerGolden.assertSectionSize("orchestrate", DeployerGolden.ORCHESTRATE_CASES);
        for (String name : names) {
            ObjectNode golden = DeployerGolden.orchestrateCase(name);
            Harness harness = DeployerGolden.harness(workDir);
            applySetup(harness, name);
            ObjectNode actual = harness.run(name);
            assertThat(Json.stringify(actual))
                    .as("orchestrate.%s", name)
                    .isEqualTo(Json.stringify(golden));
            DeployerGolden.markCovered("orchestrate", name);
        }
    }

    /** dump 脚本里那几个带 {@code setup} 的用例：换掉 backendScript / embedScript。 */
    private static void applySetup(Harness harness, String name) {
        switch (name) {
            case "secondTargetFails" -> harness.backendScript((request, index) ->
                    "remote".equals(targetId(request))
                            ? DeployerGolden.ScriptOutcome.ofFailure(DeployerGolden.failureWithSummary(
                                    "Neo4j 写入失败",
                                    Json.read("{\"backend\":\"neo4j\",\"partial\":true}")))
                            : null);
            case "errorBodyFallback" -> harness.backendScript((request, index) ->
                    DeployerGolden.ScriptOutcome.ofFailure(DeployerGolden.failureWithBody(
                            "带 body 的错误", Json.read("{\"code\":\"X\",\"message\":\"y\"}"))));
            case "errorBare" -> harness.backendScript((request, index) ->
                    DeployerGolden.ScriptOutcome.ofFailure(DeployerGolden.bareFailure("裸错误")));
            case "summaryBackendFallback" -> harness.backendScript((request, index) ->
                    DeployerGolden.ScriptOutcome.ofSummary((ObjectNode) Json.read("{\"written\":1}")));
            case "summaryBackendKept" -> harness.backendScript((request, index) ->
                    DeployerGolden.ScriptOutcome.ofSummary(
                            (ObjectNode) Json.read("{\"backend\":\"custom-id\",\"written\":1}")));
            case "summaryBackendFromTarget" -> harness.backendScript((request, index) ->
                    DeployerGolden.ScriptOutcome.ofSummary((ObjectNode) Json.read("{\"written\":1}")));
            case "vectorizePartialFail" -> harness.embedScript(texts -> vectors(texts,
                    index -> index == 2 ? "[]" : "[1,2,3]"));
            case "vectorizeAllFail" -> harness.embedScript(texts -> vectors(texts, index -> "null"));
            case "embeddedProgress" -> harness.embedScript(texts -> vectors(texts,
                    index -> "[" + (index + 1) + ",0.5]"));
            default -> {
                // 其余用例用默认脚本（connecting → done + 固定 summary + 默认向量）
            }
        }
    }

    private static JsonNode vectors(List<String> texts, java.util.function.IntFunction<String> perIndex) {
        ArrayNode vectors = Json.arr();
        for (int index = 0; index < texts.size(); index += 1) {
            vectors.add(Json.read(perIndex.apply(index)));
        }
        return vectors;
    }

    private static String targetId(com.graphbuilder.core.backend.DeployRequest request) {
        JsonNode target = request.target();
        return JsonValues.truthy(target) ? JsonValues.jsString(target.get("id")) : "";
    }

    private static List<String> caseNames(String section) {
        List<String> names = new ArrayList<>();
        DeployerGolden.section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String messageOf(Throwable failure) {
        String message = failure.getMessage();
        return message == null ? String.valueOf(failure) : message;
    }
}
