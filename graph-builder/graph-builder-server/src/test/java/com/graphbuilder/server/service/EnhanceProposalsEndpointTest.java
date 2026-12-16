package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.server.web.Api;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/enhance/proposals} 与 {@code GET /enhance/proposals/task} 的响应契约，
 * 逐场景对齐 {@code parity/dump-enhance.js} E 段在 Node 版真实路由上的实跑输出。
 *
 * <p>路由面刻意<b>不接模型</b>（Node 对拍时清掉了全部 LLM 环境变量），于是 {@code llm} 恒为
 * {@code {available:false,calls:0,failed:0}}、提议全部来自确定性规则。带模型的提议生成面
 * （E01–E07 七类任务、批次切分、失败降级）由 core 的 {@code EnhanceProposalsTest} 用假适配器
 * 覆盖——两边的分工见 docs/03-parity-testing.md §3.6。
 *
 * <p>异步分支的 {@code taskImmediate} 在 Node 侧是「微任务刚好推进到语义质检那一步」的快照。
 * Java 用线程池跑，同样的时序靠 {@link PausableRegistry} 复现：后台线程写下 semantic 进度后
 * 停在闩上，测试线程读到这份进度再放行，于是两侧都停在 percent=6。
 *
 * <p>已知差异（docs/01-module-mapping.md §6）：Node 的 {@code loadQualityContext} 允许
 * {@code modelSource=derived}（按文档反推源表），Java 尚未移植，回落 {@code none}；
 * 夹具里 asset-a 有草稿源表，走不到这条分支。
 */
@DisplayName("增强提议路由：POST /enhance/proposals 同步与异步 + 任务轮询")
class EnhanceProposalsEndpointTest {

    /** 与 Node 的固定时钟同一时刻：异步任务的 {@code elapsedMs} 因此恒为 0（golden 里就是 0）。 */
    private static final long FIXED_MILLIS = Instant.parse(EnhanceRoutes.FIXED_NOW).toEpochMilli();

    /** 提议跑完后资产目录里的三份质量产物（Node 的 {@code after.tree}）。 */
    private static final List<String> QUALITY_TREE = List.of(
            "proposals/ep-PROPOSAL.json", "reviews/rv-REVIEW.json", "scans/latest.json");

    @TempDir
    Path dataDir;

    private EnhanceRoutes.Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = EnhanceRoutes.harness(dataDir);
    }

    // ── 同步分支 ──

    @Test
    @DisplayName("同步生成：响应键序、提议清单、扫描块与会话摘要与 Node 路由逐字段一致")
    void proposalsSync() {
        ObjectNode data = post(body("asset-a"));

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("proposalsSync"));
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a"))).isEqualTo(QUALITY_TREE);
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a")))
                .isEqualTo(EnhanceRoutes.goldenTree("proposalsSync"));
    }

    @Test
    @DisplayName("外壳仍是 {success,data}：与 golden 记录的 envelopeKeys 同序")
    void envelopeMatchesGolden() {
        ObjectNode envelope = Api.ok(post(body("asset-a")));

        JsonNode envelopeKeys = Json.read(EnhanceRoutes.scenario("proposalsSync").get("envelopeKeys").asText());
        assertThat(envelope.get("success").booleanValue()).isTrue();
        assertThat(keysOf(envelope)).isEqualTo(textsOf(envelopeKeys));
        assertThat(EnhanceRoutes.normalized(envelope.get("data")))
                .isEqualTo(EnhanceRoutes.goldenData("proposalsSync"));
    }

    @Test
    @DisplayName("body 自带 document.nodes 时用它替代草稿（内容与草稿一致 → 结果也一致）")
    void proposalsWithDocument() {
        ObjectNode body = body("asset-a");
        body.set("document", EnhanceRoutes.versionDoc("手机银行"));

        ObjectNode data = post(body);

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("proposalsWithDocument"));
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a")))
                .isEqualTo(EnhanceRoutes.goldenTree("proposalsWithDocument"));
    }

    @Test
    @DisplayName("filters.severity + ruleId 任一非空数组即收窄生成范围，并原样回显 filters")
    void proposalsScopedFilters() {
        ObjectNode body = body("asset-a");
        ObjectNode filters = Json.obj();
        filters.set("severity", array("error"));
        filters.set("ruleId", array("R02"));
        body.set("filters", filters);

        ObjectNode data = post(body);

        // 夹具里唯一的 error 是 G01（模板 schema），与 ruleId=R02 求交为空 → 零提议
        assertThat(data.get("findings").asInt()).isZero();
        assertThat(data.get("proposals")).isEmpty();
        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("proposalsScopedFilters"));
    }

    @Test
    @DisplayName("body.operator 进会话，body.options 进提议生成（maxLlmTargets）")
    void proposalsWithOperator() {
        ObjectNode body = body("asset-a");
        body.put("operator", "王五");
        ObjectNode options = Json.obj();
        options.put("maxLlmTargets", 1);
        body.set("options", options);

        ObjectNode data = post(body);

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("proposalsWithOperator"));
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a")))
                .isEqualTo(EnhanceRoutes.goldenTree("proposalsWithOperator"));
    }

    @Test
    @DisplayName("质检与提议都落盘：scans/latest.json 带完整口径，reviews/*.json 的 bytes 是真实文件长度")
    void persistsScanAndProposalArtifacts() throws IOException {
        ObjectNode data = post(body("asset-a"));

        Path quality = qualityDir("asset-a");
        assertThat(EnhanceRoutes.tree(quality)).isEqualTo(QUALITY_TREE);
        ObjectNode latest = (ObjectNode) Json.read(quality.resolve("scans").resolve("latest.json"));
        // 落盘的是「未筛选」的完整口径，且 meta 把真实的 modelSource 覆盖回报告体
        assertThat(latest.get("modelSource").asText()).isEqualTo("draft");
        assertThat(latest.get("modelDerived").booleanValue()).isFalse();
        assertThat(latest.path("summary").path("findingCount").asInt()).isEqualTo(data.get("findings").asInt());
        assertThat(latest.has("savedAt")).isTrue();

        Path proposal = quality.resolve("proposals").resolve(data.get("proposalId").asText() + ".json");
        assertThat(proposal).exists();
        // 提议报告刻意不带 savedAt（它自己有 generatedAt），多盖一个时间戳会让两版实现产生 diff
        assertThat(((ObjectNode) Json.read(proposal)).has("savedAt")).isFalse();
    }

    // ── 错误面 ──

    @Test
    @DisplayName("scope=version → 400 QUALITY_DRAFT_ONLY：已发布版本要先回滚成草稿")
    void proposalsVersionScope() {
        ObjectNode body = body("asset-a");
        body.put("scope", "version");
        body.put("version", "org-graph-v1");

        assertGoldenError("proposalsVersionScope", () -> post(body));
        // golden 的 after.tree 带着前序场景写下的三份产物（Node 是顺序录制的）；这里每个用例都是
        // 干净的临时目录，所以断言更有价值的那一面：400 分支一份产物都不写
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a"))).isNull();

        // 判定是 === 且不 trim（Node: if (opts.scope === 'version')）：带空格的 " version"
        // 落回草稿分支，version 字段被 resolveQualityContext 整个忽略，结果与缺省 body 完全一致
        body.put("scope", " version");
        assertThat(EnhanceRoutes.normalized(post(body))).isEqualTo(EnhanceRoutes.goldenData("proposalsSync"));
    }

    @Test
    @DisplayName("既没有源表也没有草稿 → 404 QUALITY_NO_DATA，文案是「没有可增强的…」")
    void proposalsNoData() {
        // 与 /quality/scan 的「没有可质检的源模型或图谱」刻意不同，前端按文案区分入口
        assertGoldenError("proposalsNoData", () -> post(body("asset-b")));
    }

    @Test
    @DisplayName("资产不存在 → 404 ASSET_NOT_FOUND（在解析资产阶段就失败，不进提议流程）")
    void proposalsUnknownAsset() {
        assertGoldenError("proposalsUnknownAsset", () -> post(body("nope")));
    }

    // ── 异步分支（N07）──

    @Test
    @DisplayName("async=true：POST 立刻回 {taskId,status:running}，进度停在语义质检，完成后带全量结果")
    void proposalsAsyncThenPoll() throws Exception {
        AtomicReference<PausableRegistry> reference = new AtomicReference<>();
        EnhanceRoutes.Harness async = EnhanceRoutes.harness(dataDir, (store, llm) -> {
            PausableRegistry registry = new PausableRegistry();
            reference.set(registry);
            return new QualityPipelineService(store, llm) {
                @Override
                protected EnhanceTaskRegistry newEnhanceTaskRegistry() {
                    return registry;
                }
            };
        });
        PausableRegistry registry = reference.get();

        ObjectNode body = body("asset-a");
        body.put("async", true);
        ObjectNode started = async.quality().enhanceEndpoint(async.orgGraph().resolve("asset-a"), body);
        assertThat(EnhanceRoutes.normalized(started)).isEqualTo(EnhanceRoutes.goldenData("proposalsAsync"));
        String taskId = started.get("taskId").asText();

        // 后台线程写完 percent=6 的语义进度后停在闩上，此刻轮询拿到的就是 Node 的那份快照
        assertThat(registry.reachedSemantic.await(30, TimeUnit.SECONDS))
                .as("异步任务应推进到语义质检阶段").isTrue();
        assertThat(EnhanceRoutes.normalized(async.quality().enhanceTask(taskId)))
                .isEqualTo(EnhanceRoutes.goldenData("taskImmediate"));

        registry.release.countDown();
        assertThat(EnhanceRoutes.normalized(awaitDone(async.quality(), taskId)))
                .isEqualTo(EnhanceRoutes.goldenData("taskDone"));
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a"))).isEqualTo(QUALITY_TREE);
    }

    @Test
    @DisplayName("轮询错误面：缺 taskId → 400，空白与未知 taskId → 404 且原样回显（不 trim）")
    void taskErrors() {
        assertGoldenError("taskMissingId", () -> harness.quality().enhanceTask(null));
        assertGoldenError("taskBlankId", () -> harness.quality().enhanceTask(" "));
        assertGoldenError("taskUnknown", () -> harness.quality().enhanceTask("ep-nope"));
    }

    // ── 夹具与断言助手 ──

    private static ObjectNode body(String asset) {
        ObjectNode body = Json.obj();
        body.put("asset", asset);
        return body;
    }

    /** 与控制器同口径：body.asset 优先，资产解析失败在进服务层之前就抛 404。 */
    private ObjectNode post(ObjectNode body) {
        return harness.quality().enhanceEndpoint(
                harness.orgGraph().resolve(JsonValues.trimmedField(body, "asset")), body);
    }

    private Path qualityDir(String assetId) {
        return EnhanceRoutes.qualityDir(harness.paths(), assetId);
    }

    private static ObjectNode awaitDone(QualityPipelineService quality, String taskId) throws InterruptedException {
        for (int attempt = 0; attempt < 600; attempt += 1) {
            ObjectNode task = quality.enhanceTask(taskId);
            if (!"running".equals(task.path("status").asText())) {
                return task;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("异步提议任务未在超时内结束：" + taskId);
    }

    /** 把 golden 里记录的 {@code {status, error:{code,message}}} 一次性核对完。 */
    /** golden 里 {@code error} 存的是 {@code JSON.stringify} 的串，比对前先解析回对象。 */
    private static void assertGoldenError(String scenario, ThrowingCallable call) {
        ObjectNode golden = EnhanceRoutes.scenario(scenario);
        JsonNode expected = Json.read(golden.get("error").asText());
        assertThatThrownBy(call).isInstanceOfSatisfying(GraphBuilderException.class, error -> {
            assertThat(error.statusCode()).as("%s status", scenario).isEqualTo(golden.get("status").asInt());
            assertThat(error.code()).as("%s code", scenario).isEqualTo(expected.path("code").asText());
            assertThat(error.getMessage()).as("%s message", scenario)
                    .isEqualTo(expected.path("message").asText());
        });
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> textsOf(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }

    private static ArrayNode array(String... values) {
        ArrayNode node = Json.arr();
        for (String value : values) {
            node.add(value);
        }
        return node;
    }

    /**
     * 可暂停的任务表：在「语义质检」那一步挡住后台线程，让轮询能读到确定性的中间态。
     *
     * <p>等待动作刻意放在 {@code super.recordProgress} <b>之外</b>：注册表的所有方法共用一个
     * 监视器，若在持有锁时等闩，测试线程的 {@code poll} 就永远拿不到锁。
     */
    private static final class PausableRegistry extends EnhanceTaskRegistry {

        private final CountDownLatch reachedSemantic = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private PausableRegistry() {
            super(() -> FIXED_MILLIS, runnable -> {
                Thread thread = new Thread(runnable, "enhance-test");
                thread.setDaemon(true);
                thread.start();
            });
        }

        @Override
        public void recordProgress(String taskId, ObjectNode progress) {
            super.recordProgress(taskId, progress);
            if (!"semantic".equals(JsonValues.jsText(progress.get("phase")))) {
                return;
            }
            reachedSemantic.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("测试未在超时内放行异步任务");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        }
    }
}
