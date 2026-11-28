package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增强提议异步任务表（N07）：注册 / 进度心跳 / 完成 / 失败 / TTL 淘汰 / 按资产清理。
 *
 * <p>Node 侧是 {@code routes/org-graph.js} 里的模块级 {@code enhanceTasks} Map，事件循环单线程，
 * 所以「读改」天然原子；Java 侧任务跑在后台线程、轮询跑在请求线程，注册表把所有方法收在同一个
 * 监视器上。这里用假时钟把 TTL 边界钉死——真实时钟下 30 分钟的过期分支根本测不到。
 *
 * <p>{@code elapsedMs} 与 {@code createdAt/updatedAt} 都来自注入的时钟，因此「进度心跳刷新
 * updatedAt，长任务不被 TTL 清掉」这条 Node 注释里的语义可以逐毫秒验证。
 */
@DisplayName("增强提议任务表：生命周期、TTL 淘汰与响应体形状")
class EnhanceTaskRegistryTest {

    private static final long ORIGIN = 1_794_211_750_123L;

    private final AtomicLong clock = new AtomicLong(ORIGIN);
    private final List<Runnable> queued = new ArrayList<>();
    private EnhanceTaskRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new EnhanceTaskRegistry(clock::get, queued::add);
    }

    @Test
    @DisplayName("create：taskId 形状 ep-<base36>-<6位hex>，初值 running + prepare 进度")
    void createRegistersRunningTask() {
        String taskId = registry.create("asset-a");

        assertThat(taskId).matches("^ep-[0-9a-z]+-[0-9a-f]{6}$");
        assertThat(registry.size()).isEqualTo(1);
        // 响应体键序照抄 Node 路由：taskId, status, assetId, elapsedMs, progress, result, error
        assertThat(Json.write(registry.poll(taskId))).isEqualTo("""
                {"taskId":"%s","status":"running","assetId":"asset-a","elapsedMs":0,\
                "progress":{"percent":1,"phase":"prepare","taskId":null,"task":"","done":0,"total":0,\
                "message":"正在准备质检与增强素材"},"result":null,"error":null}""".formatted(taskId));
    }

    @Test
    @DisplayName("recordProgress：进度原样透出，elapsedMs 随时钟推进，返回体是副本")
    void recordProgressUpdatesBody() {
        String taskId = registry.create("asset-a");

        clock.addAndGet(1500);
        registry.recordProgress(taskId, progress(8, "proposals", "正在生成增强提议"));

        ObjectNode body = registry.poll(taskId);
        assertThat(body.get("elapsedMs").asLong()).isEqualTo(1500);
        assertThat(Json.write(body.get("progress"))).isEqualTo("""
                {"percent":8,"phase":"proposals","taskId":null,"task":"","done":0,"total":0,\
                "message":"正在生成增强提议"}""");

        // 交出去的是深拷贝：调用方改返回值不能污染表里的任务
        body.put("status", "hacked");
        ((ObjectNode) body.get("progress")).put("percent", -1);
        assertThat(registry.poll(taskId).get("status").asText()).isEqualTo("running");
        assertThat(registry.poll(taskId).path("progress").path("percent").asInt()).isEqualTo(8);
    }

    @Test
    @DisplayName("finish：status=done + 100% 完成进度 + result；未知 taskId 静默返回")
    void finishStoresResult() {
        String taskId = registry.create("asset-a");

        ObjectNode result = Json.obj().put("proposalId", "ep-x");
        registry.finish(taskId, result);
        registry.finish("ep-unknown", result);

        ObjectNode body = registry.poll(taskId);
        assertThat(body.get("status").asText()).isEqualTo("done");
        assertThat(Json.write(body.get("progress"))).isEqualTo("""
                {"percent":100,"phase":"done","taskId":null,"task":"","done":0,"total":0,\
                "message":"增强提议生成完成"}""");
        assertThat(Json.write(body.get("result"))).isEqualTo("{\"proposalId\":\"ep-x\"}");
        assertThat(body.get("error").isNull()).isTrue();
    }

    @Test
    @DisplayName("fail：带 code 的异常原样透出，其余归 ORG_GRAPH_ENHANCE_FAILED；进度保留")
    void failRecordsCodeAndMessage() {
        String coded = registry.create("asset-a");
        String plain = registry.create("asset-b");
        String messageless = registry.create("asset-c");

        registry.fail(coded, new GraphBuilderException("ORG_GRAPH_QUALITY_NO_DATA", "没有可增强的源模型或图谱", 404));
        registry.fail(plain, new IllegalStateException("模型网关超时"));
        registry.fail(messageless, new IllegalStateException());

        assertThat(Json.write(registry.poll(coded).get("error")))
                .isEqualTo("{\"code\":\"ORG_GRAPH_QUALITY_NO_DATA\",\"message\":\"没有可增强的源模型或图谱\"}");
        assertThat(Json.write(registry.poll(plain).get("error")))
                .isEqualTo("{\"code\":\"ORG_GRAPH_ENHANCE_FAILED\",\"message\":\"模型网关超时\"}");
        // JS 的 (error.message) || String(error)：没有 message 时退化成异常自身的字符串形态
        assertThat(registry.poll(messageless).path("error").path("message").asText())
                .isEqualTo("java.lang.IllegalStateException");
        assertThat(registry.poll(coded).get("status").asText()).isEqualTo("failed");
        // 失败不改进度：前端要把「停在哪一步」连同错误一起显示出来
        assertThat(registry.poll(coded).path("progress").path("phase").asText()).isEqualTo("prepare");
    }

    @Test
    @DisplayName("完成/失败之后到达的进度一律丢弃：不会出现 done 却停在 42% 的状态")
    void progressAfterTerminalStateIsDropped() {
        String taskId = registry.create("asset-a");
        registry.recordProgress(taskId, progress(42, "proposals", "生成中"));
        registry.finish(taskId, Json.obj());

        registry.recordProgress(taskId, progress(99, "proposals", "迟到的进度"));

        assertThat(registry.poll(taskId).path("progress").path("percent").asInt()).isEqualTo(100);
    }

    @Test
    @DisplayName("TTL：超过 30 分钟没有心跳即淘汰；进度心跳把 updatedAt 顶上去就能续命")
    void ttlPrunesStaleTasksButProgressKeepsThemAlive() {
        String stale = registry.create("asset-a");
        String alive = registry.create("asset-a");

        clock.addAndGet(EnhanceTaskRegistry.TASK_TTL_MILLIS);
        // 恰好等于 TTL 不算过期（Node 的判定是 stamp - updatedAt > TTL）
        registry.recordProgress(alive, progress(50, "proposals", "生成中"));
        assertThat(registry.poll(stale)).isNotNull();

        clock.addAndGet(1);
        assertThat(registry.poll(stale)).as("超过 TTL 且无心跳").isNull();
        assertThat(registry.poll(alive)).as("心跳把 updatedAt 顶到刚才，仍未过期").isNotNull();
        assertThat(registry.size()).isEqualTo(1);

        clock.addAndGet(EnhanceTaskRegistry.TASK_TTL_MILLIS + 1);
        assertThat(registry.poll(alive)).isNull();
        assertThat(registry.size()).isZero();
    }

    @Test
    @DisplayName("clearForAsset：只清这个资产的任务，返回清理条数（资产删除时用）")
    void clearForAssetRemovesOnlyItsOwnTasks() {
        registry.create("asset-a");
        registry.create("asset-a");
        String other = registry.create("asset-b");

        assertThat(registry.clearForAsset("asset-a")).isEqualTo(2);
        assertThat(registry.size()).isEqualTo(1);
        assertThat(registry.poll(other)).isNotNull();
        assertThat(registry.clearForAsset("asset-a")).isZero();
    }

    @Test
    @DisplayName("submit：正常返回走 finish，抛异常走 fail（含 Error，任务不会永远停在 running）")
    void submitFinishesOrFails() throws InterruptedException {
        EnhanceTaskRegistry live = new EnhanceTaskRegistry(clock::get, runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            thread.start();
        });
        CountDownLatch done = new CountDownLatch(2);
        AtomicReference<String> ok = new AtomicReference<>();
        AtomicReference<String> bad = new AtomicReference<>();

        ok.set(live.create("asset-a"));
        bad.set(live.create("asset-a"));
        live.submit(ok.get(), () -> {
            done.countDown();
            return Json.obj().put("proposalId", "ep-ok");
        });
        live.submit(bad.get(), () -> {
            done.countDown();
            throw new GraphBuilderException("ORG_GRAPH_TEMPLATE_MISSING", "图谱模板缺失", 404);
        });

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        for (int attempt = 0; attempt < 500; attempt += 1) {
            boolean finished = "done".equals(live.poll(ok.get()).path("status").asText())
                    && "failed".equals(live.poll(bad.get()).path("status").asText());
            if (finished) {
                break;
            }
            Thread.sleep(10);
        }
        assertThat(live.poll(ok.get()).path("status").asText()).isEqualTo("done");
        assertThat(live.poll(ok.get()).path("result").path("proposalId").asText()).isEqualTo("ep-ok");
        assertThat(live.poll(bad.get()).path("status").asText()).isEqualTo("failed");
        assertThat(live.poll(bad.get()).path("error").path("code").asText()).isEqualTo("ORG_GRAPH_TEMPLATE_MISSING");
    }

    @Test
    @DisplayName("排队的任务在 submit 之后才执行：注册表本身不决定并发策略")
    void submitUsesInjectedExecutor() {
        String taskId = registry.create("asset-a");

        registry.submit(taskId, () -> Json.obj().put("proposalId", "ep-queued"));
        assertThat(queued).hasSize(1);
        assertThat(registry.poll(taskId).get("status").asText()).isEqualTo("running");

        queued.get(0).run();
        assertThat(registry.poll(taskId).get("status").asText()).isEqualTo("done");
    }

    private static ObjectNode progress(int percent, String phase, String message) {
        ObjectNode node = Json.obj();
        node.put("percent", percent);
        node.put("phase", phase);
        node.putNull("taskId");
        node.put("task", "");
        node.put("done", 0);
        node.put("total", 0);
        node.put("message", message);
        return node;
    }
}
