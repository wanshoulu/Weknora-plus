package com.graphbuilder.server.adapter;

import com.graphbuilder.core.vectorqa.VectorQaWorkerMain;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link VectorQaWorkerLauncher} 的<b>进程内</b>实现：不 fork，直接在一个线程里调
 * {@link VectorQaWorkerMain#run}（批次 V6）。
 *
 * <p><b>只作对拍夹具与开发期便利，不作为生产可选项交付</b>（§7.1 纪律 3：子进程不进 golden，
 * 两侧都直调 worker 主体）。有两处无法接受的退化：
 * <ol>
 *   <li><b>「计算不调模型」从结构性保证退化成约定</b>：{@link ForkedJvmVectorQaWorker} 是靠
 *       「子进程环境里根本没有那八个 Key」保证的，本实现与宿主共用同一个 JVM 与同一份环境
 *       ⇒ 只能靠「worker 代码路径不注入 {@code LlmClient} / {@code EmbeddingClient}」
 *       加一条断言测试兜住；</li>
 *   <li><b>取消退化为协作式</b>：{@link #cancel()} 只能 {@code Thread.interrupt()}，
 *       <b>没有 SIGKILL 兜底</b> ⇒ 死循环的作业杀不掉，任务会一直挂在 {@code deleting}。</li>
 * </ol>
 *
 * <p><b>刻意复用 {@code VectorQaWorkerMain.run} 而不是直接调 {@code VectorQaWorker.main}</b>：
 * 失败终态（{@code status:'failed'} + {@code error} + {@code finishedAt} + 删掉 {@code pid}）
 * 是 CLI 那一半补的，绕过它就等于让两种启动器写出<b>不同的盘上终态</b>——
 * 那样对拍就只覆盖了「顺利跑完」那半边。退出码也照 {@code run} 的返回值给，
 * 与 fork 版同一套 0 / 1（本实现<b>永远不会给 2</b>：没有父进程可死）。
 */
public final class InProcessVectorQaWorker implements VectorQaWorkerLauncher {

    private static final int UNKNOWN_EXIT_CODE = -1;

    @Override
    public Run launch(Path taskDir, String runId, Listener listener) {
        ForkedJvmVectorQaWorker.StderrCapture stderr = new ForkedJvmVectorQaWorker.StderrCapture();
        AtomicInteger exitCode = new AtomicInteger(UNKNOWN_EXIT_CODE);
        CountDownLatch finished = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            try {
                exitCode.set(VectorQaWorkerMain.run(new String[]{String.valueOf(taskDir), runId},
                        captureSink(stderr), listener == null ? message -> { } : listener::onMessage));
            } finally {
                finished.countDown();
            }
        }, "vector-qa-worker-in-process");
        thread.start();
        return new InProcess(thread, finished, exitCode, stderr);
    }

    /** 把 {@code console.error} 那一半接进 {@link ForkedJvmVectorQaWorker.StderrCapture}（同样截 4096）。 */
    private static PrintStream captureSink(ForkedJvmVectorQaWorker.StderrCapture stderr) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] bytes, int offset, int length) {
                stderr.append(new String(bytes, offset, length, StandardCharsets.UTF_8));
            }
        };
        try {
            return new PrintStream(buffer, true, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException error) {
            throw new IllegalStateException(error);
        }
    }

    /** 一次进程内运行。 */
    private static final class InProcess implements Run {

        private final Thread thread;
        private final CountDownLatch finished;
        private final AtomicInteger exitCode;
        private final ForkedJvmVectorQaWorker.StderrCapture stderr;

        InProcess(Thread thread, CountDownLatch finished, AtomicInteger exitCode,
                  ForkedJvmVectorQaWorker.StderrCapture stderr) {
            this.thread = thread;
            this.finished = finished;
            this.exitCode = exitCode;
            this.stderr = stderr;
        }

        @Override
        public int await() throws InterruptedException {
            finished.await();
            return exitCode.get();
        }

        @Override
        public boolean awaitExited(long millis) throws InterruptedException {
            return finished.await(millis, TimeUnit.MILLISECONDS);
        }

        @Override
        public Exit exit() {
            return finished.getCount() == 0 ? Exit.code(exitCode.get()) : null;
        }

        /** ⚠ 协作式：只发 interrupt，<b>没有</b> SIGKILL 兜底（见类注释第 ② 条）。 */
        @Override
        public void terminate() {
            thread.interrupt();
        }

        /** ⚠ 与 {@link #terminate()} 同一个动作：线程杀不掉（见类注释第 ② 条）。 */
        @Override
        public void destroy() {
            thread.interrupt();
        }

        @Override
        public void cancel() {
            terminate();
        }

        /**
         * ⚠ 判据是 {@code finished} 闩而<b>不是</b> {@code thread.isAlive()}（批次 V8 修掉的一处竞态）：
         * 闩在 worker 主体的 {@code finally} 里落下，而线程本身要再过一会儿才真正终止
         * ⇒ 用 {@code isAlive()} 的话，{@link #await()} 已经带着退出码返回了、{@link #exit()} 也非
         * {@code null} 了，{@code alive()} 却还可能答 {@code true}。fork 版没有这个窗口
         * （{@code Process.waitFor()} 返回即 {@code isAlive() == false}）⇒ 三个方法必须挂在
         * <b>同一个</b>栅栏上，这里统一用闩。
         */
        @Override
        public boolean alive() {
            return finished.getCount() > 0;
        }

        @Override
        public String stderrTail() {
            return stderr.text();
        }
    }
}
