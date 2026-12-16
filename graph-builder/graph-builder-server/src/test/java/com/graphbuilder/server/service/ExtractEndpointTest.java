package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.ExtractRoutes.ExtractHarness;
import com.graphbuilder.server.service.ExtractRoutes.ExtractOutcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F 段：{@code POST /api/org-graph/extract}（96 例，批次 3D-3）。
 *
 * <p>整段在<b>一个</b> harness 里按 golden 的 {@code extractSteps} 顺序跑完——Node 侧生成器也是
 * 在同一个进程里顺序跑：进度表是模块级 Map（跨用例累积），暂存源模型落在资产目录里。
 * 每例的 {@code prepare} 都以 {@code rmCache} 开头（清掉<b>所有</b>资产的 cache 目录），
 * 这条隐式前置如实记进 golden，Java 侧只是解释器。
 *
 * <h2>每例比十一件事</h2>
 * {@code status} / {@code envelopeKeys} / {@code payload}（逐字）/ {@code isoCount} /
 * {@code dataKeys} / {@code routeCalls} / {@code ctor} / {@code invocations} /
 * {@code cacheAfter} / {@code progressAfter} / {@code logs}。
 * {@code logs} 里只有 <b>error 级</b>（Node 的生成器只打桩 {@code console.error}），
 * 且两侧都先过 {@link ExtractRoutes#eraseVolatile}——时间戳 / stack / durationMs 都不可移植。
 * 后五项来自两份桩：{@link ExtractRoutes.ScriptedLlm}（只数 {@code getLLMRoute()} 的调用次数）
 * 与 {@link ExtractRoutes.ScriptedEngines}（记构造入参 + docs + opts + hook 触发序）。
 *
 * <h2>三条通道与四处反直觉</h2>
 * <ul>
 *   <li><b>次序即契约</b>：ID 直连 → 路径前缀降级 → LLM。前两条<b>零 LLM</b>，
 *       于是「未配模型」只在第三条才 503（{@code llmRouteMissingAfterIdTreeStillSucceeds}
 *       钉住 {@code routeCalls:0}）；</li>
 *   <li><b>摘要键 ≠ 缓存目录</b>：{@code buildExtractDigest} 用请求里的<b>原始 asset 值</b>
 *       （缺省是空串），{@code readExtractCheckpoint} / {@code pruneExtractCache} 用
 *       <b>解析后的资产目录</b>——所以 {@code cacheAfter} 必须遍历全部资产；</li>
 *   <li><b>{@code gleaning !== false} 是严格比较</b>：只有字面量 {@code false} 关掉二次扫描，
 *       {@code 0} / {@code ''} / {@code null} / {@code 'false'} 全算开启；</li>
 *   <li><b>两条通道返回不同的 {@code data} 键序</b>：零模型通道多
 *       {@code document} / {@code mode} / {@code sourceModel} / {@code validation} 四键，
 *       {@code entities} / {@code relations} 恒为空数组（只为兼容旧消费方）。</li>
 * </ul>
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.20。
 */
@DisplayName("分块抽取：POST /extract 的 96 个用例")
class ExtractEndpointTest {

    @TempDir
    static Path workDir;

    @AfterAll
    static void guard() {
        ExtractRoutes.assertSectionSize("extract");
        ExtractRoutes.assertSectionCovered("extract");
    }

    @Test
    @DisplayName("96 例的响应体 / 桩记录 / 盘上快照 / 进度 / 日志与 golden 逐字一致")
    void everyExtractCaseMatchesGolden() throws IOException {
        ExtractHarness harness = ExtractRoutes.extractHarness(workDir);
        List<String> executed = new ArrayList<>();
        for (String name : ExtractRoutes.names("extract")) {
            executed.add(name);
            JsonNode scenario = ExtractRoutes.record("extract", name);
            ExtractOutcome outcome = ExtractRoutes.callExtract(harness, name);
            assertThat(outcome.status()).as("extract.%s：HTTP 状态码", name)
                    .isEqualTo(scenario.path("status").asInt());
            assertThat(Json.write(outcome.envelopeKeys())).as("extract.%s：外壳键序", name)
                    .isEqualTo(scenario.path("envelopeKeys").asText());
            assertThat(Json.write(outcome.payload())).as("extract.%s：响应体逐字", name)
                    .isEqualTo(scenario.path("payload").asText());
            assertThat(outcome.isoCount()).as("extract.%s：ISO 时间戳处数", name)
                    .isEqualTo(scenario.path("isoCount").asInt());
            assertThat(Json.write(outcome.dataKeys())).as("extract.%s：data 键序", name)
                    .isEqualTo(scenario.path("dataKeys").asText());
            assertThat(outcome.routeCalls()).as("extract.%s：getLLMRoute 调用次数", name)
                    .isEqualTo(scenario.path("routeCalls").asInt());
            assertThat(Json.write(outcome.ctor())).as("extract.%s：GraphExtractor 构造入参", name)
                    .isEqualTo(scenario.path("ctor").asText());
            assertThat(Json.write(outcome.invocations()))
                    .as("extract.%s：extractFromDocsResumable 的 docs / opts / hook 序", name)
                    .isEqualTo(scenario.path("invocations").asText());
            assertThat(Json.write(outcome.cacheAfter())).as("extract.%s：抽取后的缓存目录快照", name)
                    .isEqualTo(scenario.path("cacheAfter").asText());
            assertThat(Json.write(outcome.progressAfter())).as("extract.%s：进度表回读", name)
                    .isEqualTo(scenario.path("progressAfter").asText());
            assertThat(Json.write(outcome.logs())).as("extract.%s：error 级日志逐条对拍", name)
                    .isEqualTo(Json.write(ExtractRoutes.expectedLogs(scenario)));
            ExtractRoutes.markCovered("extract", name);
        }
        ExtractRoutes.assertStepOrder("extract", executed);
    }
}
