package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 关停面（批次 V8b）：{@link VectorQaMaintenance} 的 shutdown hook 与
 * {@link VectorQaJobRegistry#cancelAllInFlight()}，也就是 {@code docs/05} §4.4
 * 「父死子亡」的<b>父进程那一半</b>。
 *
 * <p><b>为什么这些断言不进 golden</b>：Node 侧<b>没有这一半</b>——Node 的 fork 子进程在父进程
 * 消失时靠 {@code process.on('disconnect')} 自己退，父进程什么代码都不用写；Java 的子进程
 * <b>会活下来</b>，所以这一段是 Java-only 的新增面（纪律同 {@code VectorQaWorkerLauncherTest}：
 * 进程边界各自用本语言的测试钉）。⚠ 因此本类<b>一条语料都不动</b>，三份 golden 的 md5 不受影响。
 *
 * <p><b>四条要钉住的性质</b>：
 * <ol>
 *   <li>hook 真的<b>注册进 JVM</b>、重复 {@code start()} <b>只装一次</b>、{@code stop()} 真的<b>摘掉</b>
 *       （不摘就是每个 Spring 上下文漏一个钩子）；</li>
 *   <li>hook 体<b>真的会取消</b>在跑的运行——用 {@link Thread#run()} 直接跑 hook 的
 *       {@code Runnable}，不必真退一个 JVM；</li>
 *   <li>取消序列是 <b>SIGTERM → 等 {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms → SIGKILL</b>
 *       （无视 SIGTERM 的子进程也杀得掉），且<b>等到盘上终态落定</b>才返回；</li>
 *   <li>排队的作业<b>立刻</b>写 {@code cancelled}、且<b>永远不会被启动</b>；
 *       向量化作业只置标志（协作式，没有 SIGKILL 可用）；</li>
 *   <li>hook 那一路与 {@code destroyMethod} 那一路<b>撞在一起时也只取消一次</b>——⚠ <b>两种交错都要钉</b>
 *       （批次 V8f）：<b>顺序</b>那种靠「第一路收完之后队列已空」，<b>同一毫秒并发</b>那种（= 真机
 *       {@code SIGTERM} 的实际形态）只能靠 {@code cancelAllInFlight()} 里的<b>逐 job 认领</b>；
 *       <b>不</b>靠「只取消一次」的一次性闸门（闸门会漏掉两路之间新排进来的作业）。
 *       而 {@code stop()} → {@code start()} 之后 hook 必须<b>重新装上</b>。</li>
 *   <li>后到的那一路必须<b>等到先到那一路把那行日志写完</b>才返回（批次 V8h）——真机上
 *       {@code stop()} 一返回，Spring 的 {@code SpringApplicationShutdownHook} 接着就会
 *       {@code LoggerContext.stop()}，那之后再写的日志<b>落不了盘</b>（stdout 里 0 行）。
 *       ⚠ 钉的是<b>顺序</b>性质（「{@code stop()} 返回的那一刻那一行已经在盘上」），
 *       不是「最终有没有那一行」——后者照不到这个 bug。</li>
 * </ol>
 *
 * <p>⚠ 期望值一律写<b>字面量</b>（{@code "cancelled"} / {@code "已取消"} / 那行中文日志），
 * 不引被测常量——V6 立的字面量纪律：引常量的话，常量被改错时期望值会跟着一起错。
 */
@DisplayName("vector-qa 关停面：shutdown hook 装/摘 + 取消在跑作业（SIGTERM → 5s → SIGKILL）")
class VectorQaMaintenanceTest {

    private static final long FIXED_MILLIS = 1_794_478_000_000L;

    /** {@code stop()} 里那段等待的量级（= {@code KILL_WAIT_MILLIS}），只用来给 latch 一个宽裕的上限。 */
    private static final long WAIT_MILLIS = 10_000L;

    private VectorQaStore store;
    private RecordingLauncher launcher;
    private BlockingEmbedding embedding;
    private CollectingLogs logs;
    private VectorQaJobRegistry registry;
    private VectorQaMaintenance maintenance;

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("tasks");
        Files.createDirectories(root);
        store = new VectorQaStore(root, () -> FIXED_MILLIS, tickingRandom());
        launcher = new RecordingLauncher();
        embedding = new BlockingEmbedding();
        logs = new CollectingLogs();
        registry = new VectorQaJobRegistry(store, embedding, launcher, logs);
        maintenance = new VectorQaMaintenance(registry);
    }

    @AfterEach
    void tearDown() {
        embedding.release();
        maintenance.stop();
        registry.awaitIdle(WAIT_MILLIS);
    }

    @Test
    @DisplayName("start() 把 hook 真的注册进 JVM、重复 start 只装一次；stop() 真的摘掉")
    void startInstallsTheHookOnceAndStopRemovesIt() {
        maintenance.start();
        Thread hook = maintenance.shutdownHook();
        assertThat(hook).as("initMethod=\"start\" 之后 hook 已装").isNotNull();
        assertThat(hook.getName()).isEqualTo("vector-qa-shutdown");
        assertThat(hook.isDaemon()).as("hook 不是守护线程：JVM 要等它跑完才退").isFalse();

        maintenance.start();
        assertThat(maintenance.shutdownHook()).as("重复 start() 只装一次").isSameAs(hook);

        assertThat(Runtime.getRuntime().removeShutdownHook(hook))
                .as("真的注册进了 JVM（不是只记在字段上）").isTrue();
        // 上一步已经把它摘了，重新装回去，好让 stop() 走「摘一个在册的 hook」这条路
        Runtime.getRuntime().addShutdownHook(hook);
        maintenance.stop();
        assertThat(maintenance.shutdownHook()).as("stop() 之后字段清空").isNull();
        assertThat(Runtime.getRuntime().removeShutdownHook(hook))
                .as("stop() 真的把它从 JVM 摘掉了").isFalse();
        assertThat(maintenance.scheduled()).as("定时器也关了").isFalse();
    }

    @Test
    @DisplayName("hook 体自己就会取消在跑的运行（不必真退一个 JVM）")
    void hookBodyCancelsTheRunningChild() throws Exception {
        String taskId = newTask();
        String runId = startRun(taskId);
        maintenance.start();

        maintenance.shutdownHook().run();

        assertThat(launcher.signals).containsExactly("SIGTERM");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 1 个");
    }

    @Test
    @DisplayName("stop() 取消在跑的运行：SIGTERM 就退 ⇒ 只发一发，且等到盘上 cancelled 落定才返回")
    void stopCancelsTheRunningChildWithSigterm() {
        String taskId = newTask();
        String runId = startRun(taskId);

        maintenance.stop();

        assertThat(launcher.signals).containsExactly("SIGTERM");
        JsonNode run = runFile(taskId, runId);
        assertThat(run.path("status").asText()).isEqualTo("cancelled");
        assertThat(run.path("error").asText()).isEqualTo("已取消");
        assertThat(run.has("finishedAt")).as("终态三件套之一").isTrue();
        assertThat(run.has("pid")).as("pid 键必须消失").isFalse();
        assertThat(registry.state().path("runActive").asBoolean()).isFalse();
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 1 个");
    }

    @Test
    @DisplayName("stop() 对无视 SIGTERM 的子进程升级 SIGKILL（等满 5 s 才升级）")
    void stopEscalatesToSigkillWhenSigtermIsIgnored() {
        launcher.ignoreSigterm = true;
        String taskId = newTask();
        String runId = startRun(taskId);
        long startedAt = System.nanoTime();

        maintenance.stop();

        assertThat(launcher.signals).containsExactly("SIGTERM", "SIGKILL");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt))
                .as("SIGKILL 之前必须等满 KILL_WAIT_MILLIS，否则「无视 SIGTERM」这一支照不到")
                .isGreaterThanOrEqualTo(VectorQaJobRegistry.KILL_WAIT_MILLIS);
    }

    @Test
    @DisplayName("stop() 把排队中的运行立刻写成 cancelled，且永远不会启动它们（跨任务也要一个不漏）")
    void stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem() {
        // 两个**不同**的任务：队列是全局串行的，于是第一个活跃、第二个排队。
        // ⚠ 刻意不写成同一个任务的两条运行——那样「按 taskId 逐个取消」退化成只跑一轮，
        // 少收一个 taskId 的变异体就照不到了
        String firstTask = newTask();
        String secondTask = newTask();
        String active = startRun(firstTask);
        String queued = startRun(secondTask);
        assertThat(launcher.launches).as("队列串行单并发：只启动了第一个").containsExactly(active);

        maintenance.stop();

        assertThat(launcher.launches).as("排队的作业不会被顺手启动").containsExactly(active);
        assertThat(runStatus(firstTask, active)).isEqualTo("cancelled");
        assertThat(runStatus(secondTask, queued)).isEqualTo("cancelled");
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 2 个");
    }

    @Test
    @DisplayName("取消活跃运行**不许**把排队那条顺手拉起来：取消对 pumpRuns 是原子的（批次 V8g）")
    void cancellingTheActiveRunMustNotPumpTheQueuedOne() {
        // ⚠ 这一颗钉的是 cancelAllInFlight() 的**原子性**（V8f 收尾时实测到的那次 flake 就是它）：
        //   取消活跃运行会让 waiter 线程走 finishRun → runActive = null → pumpRuns()，
        //   于是**排队那条被提起来、还真启动了子进程**；若按 taskId 逐个取消的第二轮
        //   恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 一发 terminate 都发不出去
        //   ⇒ 关停期间白起一个子进程（真机上就是孤儿，靠 worker 的父 PID 看门狗才自退），
        //   而盘上那条运行**永远停在 queued**（要等下次启动的 StartupReconciler 收敛成 interrupted）。
        //   把 terminate() 拖慢 400 ms ⇒ 那个「几微秒」的窗口变成必然命中，两种实现都确定性可判。
        launcher.signalDelayMillis = 400;
        String firstTask = newTask();
        String secondTask = newTask();
        String active = startRun(firstTask);
        String queued = startRun(secondTask);
        assertThat(launcher.launches).as("队列串行单并发：只启动了第一个").containsExactly(active);

        maintenance.stop();

        assertThat(launcher.launches).as("排队那条不许被「顺手拉起来」").containsExactly(active);
        assertThat(launcher.signals).as("只对活跃那条发一发 SIGTERM").containsExactly("SIGTERM");
        assertThat(runStatus(firstTask, active)).isEqualTo("cancelled");
        assertThat(runStatus(secondTask, queued))
                .as("排队那条当场落终态，不留给下次启动去 reconcile").isEqualTo("cancelled");
        assertThat(registry.state().path("runActive").asBoolean()).as("活跃位已清").isFalse();
        assertThat(registry.state().path("runQueue").asInt()).as("队列已空").isZero();
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 2 个");
    }

    @Test
    @DisplayName("stop() 也取消在跑的向量化作业：只置标志（协作式，本进程线程没有 SIGKILL 可用）")
    void stopCancelsAnInFlightEmbeddingJob() throws Exception {
        String taskId = newTaskWithTexts();
        registry.enqueueEmbed(VectorQaJobRegistry.EmbedJob.KIND_TASK, taskId, null);
        assertThat(embedding.entered.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
                .as("向量化作业已经进到端口调用里").isTrue();

        maintenance.stop();

        VectorQaJobRegistry.EmbedJob job =
                registry.findEmbedJob(taskId, VectorQaJobRegistry.EmbedJob.KIND_TASK, null);
        assertThat(job).isNotNull();
        assertThat(job.cancelled()).as("标志已置 ⇒ 下一个批次边界自己收尾").isTrue();
        assertThat(registry.state().path("embedActive").asBoolean())
                .as("不打断线程：作业仍挂在活跃位上，直到它自己醒来").isTrue();
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 1 个");
    }

    @Test
    @DisplayName("两路并发时**向量化**作业也只算一次（认领挂在 job 上，对 embed 与 run 是同一套）")
    void racingPathsClaimAnInFlightEmbeddingJobOnlyOnce() throws Exception {
        // ⚠ 认领互斥若只做在**运行**那一侧，向量化作业仍会被两路各数一次：
        //   `cancelTaskWork` 对活跃向量化也只置 `cancelled` 标志、**不清** `embedActive`
        //   （清它是那个阻塞在端口调用里的线程自己的事）⇒ 与 `runActive` 是**同一个形状**。
        //   向量化没有 SIGKILL 可用、关停面也**不等**它 ⇒ 这一颗跑得快（不必吃那 5 s）。
        // ⚠ `start()` 刻意放在造任务**之前**：`reconcileAll()` 会对每个在册任务跑一遍恢复，
        //   先 start 再造任务 ⇒ 它看到的是空数据根、一行日志都不打，`containsExactly` 才干净。
        maintenance.start();
        Thread hook = maintenance.shutdownHook();
        assertThat(hook).as("hook 已装（两路之一）").isNotNull();
        String taskId = newTaskWithTexts();
        registry.enqueueEmbed(VectorQaJobRegistry.EmbedJob.KIND_TASK, taskId, null);
        assertThat(embedding.entered.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
                .as("向量化作业已经进到端口调用里").isTrue();

        CyclicBarrier together = new CyclicBarrier(2);
        Thread hookPath = new Thread(() -> {
            awaitTogether(together);
            hook.run();
        }, "vector-qa-shutdown");
        Thread destroyPath = new Thread(() -> {
            awaitTogether(together);
            maintenance.stop();
        }, "SpringApplicationShutdownHook");
        hookPath.start();
        destroyPath.start();
        hookPath.join(WAIT_MILLIS);
        destroyPath.join(WAIT_MILLIS);
        assertThat(hookPath.isAlive()).as("hook 那一路跑完了").isFalse();
        assertThat(destroyPath.isAlive()).as("destroyMethod 那一路跑完了").isFalse();

        assertThat(logs.lines())
                .as("向量化那一侧也只打一行——两路并发不是各数一次")
                .containsExactly("[vector-qa] 关停：已取消在跑/排队作业 1 个");
        VectorQaJobRegistry.EmbedJob job =
                registry.findEmbedJob(taskId, VectorQaJobRegistry.EmbedJob.KIND_TASK, null);
        assertThat(job).isNotNull();
        assertThat(job.cancelled()).as("标志已置 ⇒ 下一个批次边界自己收尾").isTrue();
    }

    @Test
    @DisplayName("hook 与 destroyMethod **先后**撞在一起也只取消一次（顺序交错：第二路发现没作业了）")
    void hookAndDestroyPathDoNotCancelTwice() {
        String taskId = newTask();
        String runId = startRun(taskId);
        maintenance.start();

        maintenance.shutdownHook().run();
        maintenance.stop();

        // ⚠ 这一颗钉的是**顺序**交错：第一路跑完（子进程已退、waiter 已清 runActive）之后第二路才进来
        // ⇒ 一无所获。⚠ 它**照不到真机那个交错**（两条路径同一毫秒并发，runActive 还挂着）
        // ⇒ 那一面由下面 racingCancelOnlyOnce 那颗钉（批次 V8f 之前正是这里漏了）。
        // 这里**没有**「只取消一次」的一次性闸门，加了反而会漏掉两路之间新排进来的作业（见类注释）
        assertThat(launcher.signals).as("两路撞车也只发一发 SIGTERM").containsExactly("SIGTERM");
        assertThat(logs.lines()).containsExactly("[vector-qa] 关停：已取消在跑/排队作业 1 个");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("hook 与 destroyMethod **同一毫秒并发**（= 真机 SIGTERM 的形态）也只取消一次：靠逐 job 认领")
    void hookAndDestroyPathRacingCancelOnlyOnce() throws Exception {
        // ⚠ 这一颗钉的是**真机那个交错**（批次 V8f）：宿主机 SIGTERM 下两条关停路径同一毫秒进来，
        //   各打了一行「已取消在跑/排队作业 1 个」（线程名分别是 [tor-qa-shutdown] 与 [ionShutdownHook]）。
        // 让子进程**无视 SIGTERM** ⇒ runActive 会一直挂着（清它是 waiter 线程在子进程退出**之后**的事）
        // ⇒ 后到的那一路**必然**还看得见这个作业 ⇒ 上面那颗顺序交错照不到的这一面被钉死。
        launcher.ignoreSigterm = true;
        String taskId = newTask();
        String runId = startRun(taskId);
        maintenance.start();
        Thread hook = maintenance.shutdownHook();
        assertThat(hook).as("hook 已装（两路之一）").isNotNull();

        CyclicBarrier together = new CyclicBarrier(2);
        // 线程名照宿主机日志里那两条截断后的样子取，读日志时一眼认得出是谁
        Thread hookPath = new Thread(() -> {
            awaitTogether(together);
            hook.run();
        }, "vector-qa-shutdown");
        Thread destroyPath = new Thread(() -> {
            awaitTogether(together);
            maintenance.stop();
        }, "SpringApplicationShutdownHook");
        hookPath.start();
        destroyPath.start();
        hookPath.join(WAIT_MILLIS);
        destroyPath.join(WAIT_MILLIS);
        assertThat(hookPath.isAlive()).as("hook 那一路跑完了").isFalse();
        assertThat(destroyPath.isAlive()).as("destroyMethod 那一路跑完了").isFalse();

        assertThat(launcher.signals)
                .as("两路并发也只发一发 SIGTERM、只升级一发 SIGKILL（认领互斥，不是各来一遍）")
                .containsExactly("SIGTERM", "SIGKILL");
        assertThat(logs.lines())
                .as("日志**只打一行**——真机上这里曾是同一毫秒的两行，手册 §5.1 的判据是「一行」")
                .containsExactly("[vector-qa] 关停：已取消在跑/排队作业 1 个");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
        assertThat(registry.state().path("runActive").asBoolean()).as("活跃位已清").isFalse();
    }

    @Test
    @DisplayName("后到那一路必须**等到那行日志写完**才返回（批次 V8h）：否则 logback 已被 Spring 停掉、日志落不了盘")
    void theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten() throws Exception {
        // ⚠ 这一颗钉的是**真机 §5.1 的 0 行**（批次 V8h）：Spring 的 SpringApplicationShutdownHook
        //   是**三步顺序**——① 关上下文（里面就有 destroyMethod=stop）② … ③ LoggerContext.stop()
        //   （logging.register-shutdown-hook 缺省 true ⇒ logback 的 teardown 挂在这第三步）。
        //   V8f 的逐 job 认领让 hook 那一路**几乎总是先抢到**作业，于是 stop() 认领不到 ⇒ 毫秒级返回
        //   ⇒ context.close() 立刻走完 ⇒ logback 先死；而 hook 那一路要等满 KILL_WAIT 才写日志
        //   ⇒ 那行写进**死 appender**（探针实测：logSink.info 确实被调用了，stdout 里却 0 行）。
        // 钉法（同 V8g 的「延时旋钮」）：给日志出口加 logDelayMillis，把「已进到 info() 里、
        //   但那一行还没写完」这个原本几微秒的窗口放大成必然命中，然后断 **stop() 返回的那一刻**
        //   那一行已经在盘上。⚠ 断言必须是这个**顺序**性质：只断「最终有那一行」的话，
        //   没有 join 也一样绿（hook 线程迟早会写完）⇒ 照不到本 bug。
        String taskId = newTask();
        String runId = startRun(taskId);
        maintenance.start();
        Thread hook = maintenance.shutdownHook();
        assertThat(hook).as("hook 已装（这一颗里它是**先到**的那一路）").isNotNull();

        logs.logDelayMillis = 400;
        Thread hookPath = new Thread(hook::run, "vector-qa-shutdown");
        hookPath.start();
        assertThat(logs.enteredShutdownLine.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
                .as("hook 那一路已经进到日志语句里（但还没写完）").isTrue();

        maintenance.stop();

        assertThat(logs.lines())
                .as("stop() 返回时那一行必须**已经写完**——真机上 stop() 一返回 Spring 就去停 logback 了")
                .containsExactly("[vector-qa] 关停：已取消在跑/排队作业 1 个");
        hookPath.join(WAIT_MILLIS);
        assertThat(hookPath.isAlive()).as("hook 那一路也跑完了").isFalse();
        assertThat(launcher.signals).as("仍只发一发 SIGTERM（逐 job 认领没被这一轮弄松）")
                .containsExactly("SIGTERM");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("stop() 之后再 start()：hook 重新装上，取消照样有效（上下文重启不失效）")
    void startAfterStopReinstallsHookAndReArmsCancel() {
        maintenance.start();
        maintenance.stop();
        assertThat(maintenance.shutdownHook()).isNull();

        maintenance.start();
        assertThat(maintenance.shutdownHook()).as("hook 重新装上").isNotNull();
        String taskId = newTask();
        String runId = startRun(taskId);

        maintenance.stop();

        assertThat(launcher.signals).as("上一轮取消过，不许把这一轮吃掉").containsExactly("SIGTERM");
        assertThat(runStatus(taskId, runId)).isEqualTo("cancelled");
        assertThat(logs.lines()).contains("[vector-qa] 关停：已取消在跑/排队作业 1 个");
    }

    @Test
    @DisplayName("没有作业时 stop() 一声不响，且重复调用是空操作（未 start 直接 stop 也不抛）")
    void stopWithoutJobsIsSilentAndIdempotent() {
        maintenance.stop();
        maintenance.stop();
        assertThat(logs.lines()).isEmpty();

        maintenance.start();
        assertThat(maintenance.scheduled()).isTrue();
        maintenance.stop();
        maintenance.stop();
        assertThat(maintenance.scheduled()).isFalse();
        assertThat(maintenance.shutdownHook()).isNull();
        assertThat(logs.lines()).as("reconcileAll + prune 在空数据根上不打日志").isEmpty();
    }

    // ── 夹具 ──

    /** 两路同时放闸；{@link CyclicBarrier#await(long, TimeUnit)} 的受检异常在这里折成断言失败。 */
    private static void awaitTogether(CyclicBarrier barrier) {
        try {
            barrier.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException | TimeoutException | BrokenBarrierException error) {
            throw new AssertionError("两条关停路径没能同时放闸：" + error, error);
        }
    }

    /** 13 位时间戳钉死、随机字节 ticking ⇒ 连着的两个 ID 不会撞车。 */
    private static Supplier<byte[]> tickingRandom() {
        AtomicInteger tick = new AtomicInteger();
        return () -> new byte[]{(byte) 0xab, (byte) 0xab, (byte) (0xab ^ (tick.incrementAndGet() & 0xff))};
    }

    private String newTask() {
        String taskId = store.newId("vq-");
        ObjectNode task = Json.obj();
        task.put("taskId", taskId);
        task.put("status", "ready");
        store.writeTask(task);
        return taskId;
    }

    /** 向量化那一例要有 {@code texts.json}，否则作业会在读文件那一步就失败掉。 */
    private String newTaskWithTexts() throws Exception {
        String taskId = newTask();
        Path texts = VectorQaStore.textsFile(store.taskDir(taskId));
        Files.createDirectories(texts.getParent());
        Files.writeString(texts, "{\"ids\":[{\"id\":\"A\",\"name\":\"甲\","
                + "\"texts\":[{\"text\":\"怎么开户\",\"kind\":\"query\"}]}],"
                + "\"invalidRows\":[],\"blankRows\":0}");
        return taskId;
    }

    private String startRun(String taskId) {
        ObjectNode task = store.readTask(taskId);
        VectorQaJobRegistry.StartedRun started = registry.startRun(task,
                new VectorQaJobRegistry.RunSpec("checks", Json.obj(), null, null));
        return started.runId();
    }

    private JsonNode runFile(String taskId, String runId) {
        return store.readJsonSafe(VectorQaStore.runFile(store.taskDir(taskId), runId));
    }

    private String runStatus(String taskId, String runId) {
        JsonNode run = runFile(taskId, runId);
        return run == null ? null : run.path("status").asText();
    }

    /**
     * 收日志的出口（{@code CollectingLogs} 的最小版：只留原文，不做对拍侧的擦除）。
     *
     * <p>两个旋钮（批次 V8h，同 {@code RecordingLauncher.signalDelayMillis} 一族）：
     * {@link #enteredShutdownLine} 让主线程能确定性地知道「另一路<b>已经进到</b>那行日志里」，
     * {@link #logDelayMillis} 把「进了 info() 但还没写完」放大成一个必然命中的窗口
     * ——真机上这个窗口就是「等满 KILL_WAIT 才写」的那 5–10 s。
     */
    private static final class CollectingLogs implements VectorQaLogSink {

        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch enteredShutdownLine = new CountDownLatch(1);
        private volatile long logDelayMillis;

        @Override
        public void info(String message) {
            if (message.contains("关停")) {
                enteredShutdownLine.countDown();
            }
            long delay = logDelayMillis;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            lines.add(message);
        }

        @Override
        public void error(String message) {
            lines.add(message);
        }

        List<String> lines() {
            synchronized (lines) {
                return List.copyOf(lines);
            }
        }
    }

    /**
     * 可编排的假启动器：记下每一发信号，按 {@link #ignoreSigterm} 决定
     * 「SIGTERM 就退」还是「无视 SIGTERM、只有 SIGKILL 才退」。
     */
    private static final class RecordingLauncher implements VectorQaWorkerLauncher {

        private final List<String> launches = Collections.synchronizedList(new ArrayList<>());
        private final List<String> signals = Collections.synchronizedList(new ArrayList<>());
        private volatile boolean ignoreSigterm;
        /** 发完信号后**卡在调用方线程里**这么久：把「waiter 抢先推进队列」那个窗口放大成必然命中。 */
        private volatile long signalDelayMillis;

        @Override
        public Run launch(Path taskDir, String runId, Listener listener) {
            launches.add(runId);
            return new FakeRun();
        }

        private final class FakeRun implements Run {

            private final CountDownLatch exited = new CountDownLatch(1);
            private volatile String signal;

            @Override
            public int await() throws InterruptedException {
                exited.await();
                return 0;
            }

            @Override
            public boolean awaitExited(long millis) throws InterruptedException {
                return exited.await(millis, TimeUnit.MILLISECONDS);
            }

            @Override
            public Exit exit() {
                return exited.getCount() == 0 ? Exit.signal(signal) : null;
            }

            @Override
            public void terminate() {
                record("SIGTERM", false);
            }

            @Override
            public void destroy() {
                record("SIGKILL", true);
            }

            @Override
            public void cancel() {
                terminate();
                try {
                    if (!awaitExited(KILL_WAIT_MILLIS)) {
                        destroy();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    destroy();
                }
            }

            @Override
            public boolean alive() {
                return exited.getCount() > 0;
            }

            @Override
            public String stderrTail() {
                return "";
            }

            private void record(String name, boolean forcible) {
                signals.add(name);
                if (forcible || !ignoreSigterm) {
                    signal = name;
                    exited.countDown();
                }
                long delay = signalDelayMillis;
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    /** 永远阻塞在第一次 {@code embedTexts} 上的假端口（对位 golden 里的 {@code hang}）。 */
    private static final class BlockingEmbedding implements VectorQaEmbeddingPort {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);

        void release() {
            done.countDown();
        }

        /** ⚠ {@code enabled} 必须为真：{@code embedAll} 的第一道守卫就是它，否则永远走不到 {@code embedTexts}。 */
        @Override
        public ObjectNode embeddingStatus() {
            ObjectNode status = Json.obj();
            status.put("enabled", true);
            status.put("model", "qwen3-embedding-4b");
            status.put("dim", 3);
            return status;
        }

        @Override
        public ArrayNode embedTexts(List<String> texts, String cache, ObjectNode stats) {
            entered.countDown();
            try {
                done.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            ArrayNode vectors = Json.arr();
            for (int i = 0; i < texts.size(); i++) {
                ArrayNode row = vectors.addArray();
                row.add(0.1d);
                row.add(0.2d);
                row.add(0.3d);
            }
            return vectors;
        }

        @Override
        public ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector) {
            return Json.obj();
        }
    }
}
