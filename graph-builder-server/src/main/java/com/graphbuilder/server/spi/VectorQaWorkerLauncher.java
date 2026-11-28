package com.graphbuilder.server.spi;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;

/**
 * vector-qa 计算子进程的启动器 SPI：替代 Node 版的
 * {@code spawn(process.execPath, [WORKER, taskDir, runId], {stdio: […,'ipc']})}
 * （{@code routes/vector-qa.js}，批次 V6）。
 *
 * <p>为什么要隔离（{@code docs/05-vector-qa-migration-plan.md} §4.4）：Node 侧「一次质检运行」
 * 是<b>一个独立进程</b>，而这件事在 Java 里没有唯一解——生产要 fork JVM（才能真杀掉、
 * 才能结构性地拿不到模型 Key），对拍与开发要进程内直调（沙箱里起不了子进程）。
 * 把它挡在这个接口后面，队列状态机（V7b 的 {@code VectorQaJobRegistry}）就只认
 * 「启动一次运行 → 收进度 → 等退出码 → 能取消」四件事，两种实现可以整体替换。
 *
 * <p><b>三处与 Node 的对位</b>：
 * <ol>
 *   <li><b>进度通道</b>：Node 用 fork 自带的 {@code 'ipc'} 通道，Java 没有对位物
 *       ⇒ 约定成<b>子进程 stdout 上的一行一条紧凑 JSON</b>
 *       （{@code {"type":"progress","done":n,"total":m}}，同样 500 ms 节流），
 *       由 {@link Listener} 逐条收；</li>
 *   <li><b>退出码</b>：{@code 0} 成功 / {@code 1} 任何异常 / {@code 2} 父进程消失
 *       （三个常量在 {@code com.graphbuilder.core.vectorqa.VectorQaWorkerMain} 上，
 *       本接口<b>不重复声明</b>，免得两处数字打架）；</li>
 *   <li><b>stderr</b>：只收<b>前 {@value #STDERR_CAPTURE_CHARS} 个字符</b>
 *       （Node 侧同一口径），因为父进程的兜底文案是
 *       「计算子进程异常退出（信号/退出码）：stderr 最后一行」。</li>
 * </ol>
 *
 * <p><b>终态归属不变</b>：{@code done} / {@code failed} 由 worker <b>自己</b>写
 * （{@code VectorQaWorker} 写 {@code done}，{@code VectorQaWorkerMain} 写 {@code failed}）；
 * 启动器<b>一个键都不写</b>，只把退出码与 stderr 交给调用方，由调用方（V7b 的
 * {@code finalizeRun}）在 worker 没写终态时补 {@code cancelled} 或那句兜底文案。
 *
 * @see com.graphbuilder.server.adapter.ForkedJvmVectorQaWorker
 * @see com.graphbuilder.server.adapter.InProcessVectorQaWorker
 */
public interface VectorQaWorkerLauncher {

    /** 取消时 SIGTERM 之后等多久才 SIGKILL（Node 的 {@code KILL_WAIT_MS}）。 */
    long KILL_WAIT_MILLIS = 5_000L;

    /** stderr 收集的字符上限（Node 侧 {@code stderrTail} 的 4096）。 */
    int STDERR_CAPTURE_CHARS = 4_096;

    /**
     * 启动一次运行。<b>不阻塞</b>：调用方拿 {@link Run} 去等退出码。
     *
     * @param taskDir  任务目录（{@code data/vector-qa/<taskId>}）
     * @param runId    运行 ID；运行记录必须已经由调用方写好（worker 只<b>改</b>不<b>建</b>）
     * @param listener 进度与终态消息的消费者；{@code null} 表示不关心
     * @throws java.io.UncheckedIOException 子进程起不来（可执行文件缺失 / fork 被拒）
     */
    Run launch(Path taskDir, String runId, Listener listener);

    /** 一条 IPC 消息（{@code {type:'progress'|'done'|'error', …}}）。 */
    interface Listener {

        void onMessage(JsonNode message);
    }

    /**
     * 一次已启动的运行。
     *
     * <p>实现方必须保证 {@link #cancel()} <b>幂等</b>且对已退出的进程是空操作
     * （Node 侧对已退出的 child 发 SIGTERM 同样什么都不发生）。
     */
    interface Run {

        /**
         * 阻塞到运行结束，返回退出码。
         *
         * @throws InterruptedException 等待被打断（调用方按「取消」处理）
         */
        int await() throws InterruptedException;

        /**
         * 阻塞到运行结束<b>或超时</b>；超时返回 {@code false}。
         *
         * <p>对位 Node 的 {@code waitFor(job.exited, KILL_WAIT_MS)}：删除任务时先 SIGTERM、
         * 等这么久、还没退再 SIGKILL（{@code routes/vector-qa.js:585}）。
         *
         * @throws InterruptedException 等待被打断
         */
        boolean awaitExited(long millis) throws InterruptedException;

        /**
         * 退出情况；<b>还没退出时返回 {@code null}</b>。
         *
         * <p>对位 Node 的 {@code child.on('close', (code, signal) => …)}：被信号结束时
         * {@code code} 是 {@code null}、{@code signal} 是信号名，于是兜底文案能写出
         * 「（SIGTERM）」而不是「（退出码 null）」。
         */
        Exit exit();

        /**
         * 只发 SIGTERM（{@code Process.destroy()}），<b>不等待</b>。
         *
         * <p>与 {@link #cancel()} 的分工：取消一个正在跑的运行只发 SIGTERM 就返回
         * （Node 的 {@code cancelTaskWork} 就是这么写的），升级成 SIGKILL 是
         * {@code deleteTaskFully} 的事 ⇒ 登记处需要<b>分开</b>的两个动作。
         */
        void terminate();

        /**
         * 只发 SIGKILL（{@code Process.destroyForcibly()}），<b>不等待</b>。
         *
         * <p>⚠ 进程内实现没有对位物（只能再 interrupt 一次），这是它不作为生产可选项的
         * 第三条理由，见 {@link com.graphbuilder.server.adapter.InProcessVectorQaWorker}。
         */
        void destroy();

        /**
         * 取消：SIGTERM（{@code Process.destroy()}）→ 等 {@value VectorQaWorkerLauncher#KILL_WAIT_MILLIS} ms →
         * SIGKILL（{@code destroyForcibly()}）。
         *
         * <p>⚠ 进程内实现<b>没有 SIGKILL 兜底</b>（只能 {@code Thread.interrupt()}，
         * 是协作式的），这是它不作为生产可选项交付的两条理由之一，
         * 见 {@link com.graphbuilder.server.adapter.InProcessVectorQaWorker}。
         */
        void cancel();

        /** 运行是否还在跑。 */
        boolean alive();

        /** 已收集到的 stderr 前 {@value VectorQaWorkerLauncher#STDERR_CAPTURE_CHARS} 个字符（没有就是空串）。 */
        String stderrTail();
    }

    /**
     * 一次退出的两面。{@code signal} 非空表示「被信号结束」，此时 {@code code} 是 {@code null}
     * （逐字对齐 Node 的 {@code close(code, signal)}：两者恰有一个非空）。
     */
    record Exit(Integer code, String signal) {

        /** 正常退出。 */
        public static Exit code(int value) {
            return new Exit(Integer.valueOf(value), null);
        }

        /** 被信号结束。 */
        public static Exit signal(String name) {
            return new Exit(null, name);
        }
    }
}
