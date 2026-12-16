package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.function.LongSupplier;

/**
 * 计算子进程的 CLI 入口，对应 {@code tools/vector-qa/worker.js} 的
 * {@code if (require.main === module)} 那一块（批次 V6）。
 *
 * <p>用法（由 {@code ForkedJvmVectorQaWorker} 启动，启动前<b>不传任何模型 Key</b>）：
 * <pre>{@code java -cp graph-builder-server-1.0.0.jar \
 *      -Dloader.main=com.graphbuilder.core.vectorqa.VectorQaWorkerMain \
 *      org.springframework.boot.loader.launch.PropertiesLauncher <任务目录> <运行ID>}</pre>
 *
 * <p><b>三条进程边界的口径</b>（与 Node 逐条对位）：
 * <ol>
 *   <li><b>退出码</b>：成功 {@value #EXIT_OK}、任何异常 {@value #EXIT_FAILED}、
 *       父进程消失 {@value #EXIT_DISCONNECTED}。Node 是 {@code process.exit(0/1)} 与
 *       {@code process.on('disconnect', () => process.exit(2))}；</li>
 *   <li><b>失败时尽力写终态</b>：{@code status='failed'} + {@code error=<message>} +
 *       {@code finishedAt} + {@code delete pid}，而<b>内层的失败一律静默</b>
 *       （Node 的 {@code catch {} } 空块）⇒ 由父进程按退出码兜底。⚠ {@code error} 存的是
 *       {@code e.message} 而<b>不是</b> {@code {code,message}} 对象——那是
 *       {@code routes/vector-qa.js} 的 embedding 任务用的形状，两者不同；</li>
 *   <li><b>IPC 走 stdout 的一行 JSON</b>：Node 用 fork 的 {@code 'ipc'} 通道
 *       （{@code stdio: ['ignore','ignore','pipe','ipc']}），Java 的 {@link ProcessBuilder}
 *       没有对位物 ⇒ 消息改成 {@code stdout} 上的一行紧凑 JSON，日志仍走 {@code stderr}。
 *       ⚠ 因此子进程<b>绝对不能往 stdout 写别的东西</b>（一行日志就会让父进程的消息解析炸掉）。</li>
 * </ol>
 *
 * <p><b>父死子亡</b>：Node 靠 IPC 断开事件；Java 靠一个守护线程每
 * {@value #PARENT_POLL_MS} ms 查一次父进程还在不在，不在就 {@link Runtime#halt}
 * （⚠ 用 {@code halt} 而不是 {@code exit}：跑 shutdown hook 会让「不留孤儿」这件事
 * 取决于 hook 自己有没有卡住）。
 *
 * <p>⚠ 父进程的身份证（{@link ParentRef} = PID + 启动瞬间）必须在<b>启动时一次性抓住</b>：
 * 父进程一死，本进程立刻被 reparent 到 PID 1，事后再问 {@code ProcessHandle.current().parent()}
 * 拿到的是 <b>init</b>（恒活着）而不是空 ⇒ 守护线程永远不触发，孤儿就这么留下了。
 * 带上 {@code startInstant} 是为了防 <b>PID 复用</b>：父死后 PID 被别的进程占了，
 * 只比 PID 会误判成「父还活着」。父进程侧另有 {@code addShutdownHook} → SIGTERM → 5 s →
 * SIGKILL 的双保险（批次 V8b 起<b>已装</b>，落点是 server 侧的 {@code VectorQaMaintenance}：
 * hook 体调 {@code VectorQaJobRegistry.cancelAllInFlight()}），两侧口径记在
 * {@code docs/05-vector-qa-migration-plan.md} §4.4。<b>刻意不装 shutdown hook 去补写终态</b>——
 * Node 收到 {@code SIGTERM} 时同样不写，终态由父进程的 {@code finalizeRun} 按退出码补，
 * 两侧必须同口径，否则「取消一次运行」会写出两份互相打架的终态。
 *
 * <p>⚠ {@link #ERROR_USAGE} 的文案里写着 {@code node tools/vector-qa/worker.js}：那是 Node 侧
 * 的字面量，<b>照抄不改</b>（它经 {@code send({type:'error'})} 与 {@code stderr} 出去，
 * 属于已冻结的错误文案面）。Java 的 CLI 打印同一句是刻意的：这条路径只有父进程拼错参数才会走到，
 * 而父进程两版是同一份路由代码。
 */
public final class VectorQaWorkerMain {

    /** {@code '用法：node tools/vector-qa/worker.js <任务目录> <运行ID>'}（逐字照抄 Node）。 */
    public static final String ERROR_USAGE = "用法：node tools/vector-qa/worker.js <任务目录> <运行ID>";

    /** 失败终态的 {@code status}（成功终态 {@code 'done'} 由 {@link VectorQaWorker} 写）。 */
    public static final String STATUS_FAILED = "failed";

    /** {@code send({type:'done'})} 的 {@code type}。 */
    public static final String MESSAGE_DONE = "done";

    /** {@code send({type:'error', message})} 的 {@code type}。 */
    public static final String MESSAGE_ERROR = "error";

    public static final int EXIT_OK = 0;

    public static final int EXIT_FAILED = 1;

    public static final int EXIT_DISCONNECTED = 2;

    /** 父进程存活轮询间隔（毫秒）。 */
    public static final long PARENT_POLL_MS = 1000L;

    private VectorQaWorkerMain() {
    }

    /** 进程入口：装上父死子亡的守护线程，跑完按退出码退。 */
    public static void main(String[] args) {
        ParentRef parent = currentParent();
        if (parent != null) {
            startParentWatchdog(parent, PARENT_POLL_MS);
        }
        System.exit(run(args, System.err, stdoutChannel()));
    }

    /** {@link #run(String[], PrintStream, VectorQaWorker.Channel, VectorQaStore, LongSupplier, LongSupplier)} 的生产缺省版。 */
    public static int run(String[] args, PrintStream stderr, VectorQaWorker.Channel channel) {
        return run(args, stderr, channel, storeFor(argAt(args, 0)), null, null);
    }

    /**
     * CLI 主体。返回退出码而<b>不</b>自己 {@code System.exit}（{@link #main} 才退），
     * 于是测试能在同一个 JVM 里逐条断言退出码、stderr 与 IPC 消息。
     *
     * @param store  任务目录读写（时钟从它来）
     * @param millis {@code Date.now()} 的接缝，只给进度节流用；{@code null} 走 {@code store.now()}
     * @param pid    {@code process.pid}；{@code null} 走 {@code ProcessHandle.current().pid()}
     */
    public static int run(String[] args, PrintStream stderr, VectorQaWorker.Channel channel,
                          VectorQaStore store, LongSupplier millis, LongSupplier pid) {
        VectorQaWorker.Options opts = new VectorQaWorker.Options(store, channel, millis, pid, null);
        String dir = argAt(args, 0);
        String runId = argAt(args, 1);
        try {
            // `if (!dir || !store.validSubId(runId))`：空串与缺参都是 JS 假值
            if (dir == null || dir.isEmpty() || !VectorQaIds.validSubId(runId)) {
                throw new IllegalStateException(ERROR_USAGE);
            }
            VectorQaWorker.main(Path.of(dir), runId, opts);
            VectorQaWorker.send(channel, doneMessage());
            return EXIT_OK;
        } catch (RuntimeException | LinkageError error) {
            writeFailed(dir, runId, error, opts);
            VectorQaWorker.send(channel, errorMessage(error));
            printStack(stderr, error);
            return EXIT_FAILED;
        }
    }

    /** {@code send({type:'done'})}。 */
    public static ObjectNode doneMessage() {
        ObjectNode message = Json.obj();
        message.put("type", MESSAGE_DONE);
        return message;
    }

    /** {@code send({type:'error', message: e.message})}：两个键的顺序也是契约。 */
    public static ObjectNode errorMessage(Throwable error) {
        ObjectNode message = Json.obj();
        message.put("type", MESSAGE_ERROR);
        message.put("message", messageOf(error));
        return message;
    }

    /** {@code e.message}：{@code null} 时退回类名（JS 的 {@code new Error().message} 是空串，不是 null）。 */
    static String messageOf(Throwable error) {
        String message = error.getMessage();
        if (message != null) {
            return message;
        }
        return error.getClass().getName();
    }

    /**
     * {@code catch} 里那个「尽力写失败终态」的内层 {@code try}。
     *
     * <p>⚠ 任何异常都<b>静默</b>：Node 侧那个内层 {@code catch} 是<b>空块</b>，注释写的是
     * 「写失败状态也失败时，由父进程按退出码标记」。这里同样一个字都不打——
     * 最典型的触发方式是 {@code dir} 缺参（{@code Path.of(null)} 直接 NPE）。
     */
    static void writeFailed(String dir, String runId, Throwable error, VectorQaWorker.Options opts) {
        try {
            Path runFile = VectorQaStore.runFile(Path.of(dir), runId);
            JsonNode run = opts.store().readJsonSafe(runFile);
            if (JsonValues.truthy(run) && run.isObject()) {
                ObjectNode record = (ObjectNode) run;
                record.put("status", STATUS_FAILED);
                record.put("error", messageOf(error));
                record.put("finishedAt", opts.store().nowIso());
                record.remove("pid");
                opts.store().writeJsonAtomic(runFile, record);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 写失败状态也失败时，由父进程按退出码标记
        }
    }

    /** {@code console.error(e.stack || e.message)}。 */
    static void printStack(PrintStream stderr, Throwable error) {
        StackTraceElement[] stack = error.getStackTrace();
        if (stack == null || stack.length == 0) {
            stderr.println(messageOf(error));
            return;
        }
        error.printStackTrace(stderr);
    }

    /** IPC 通道的生产实现：一行紧凑 JSON 写 stdout 并立刻 flush。 */
    static VectorQaWorker.Channel stdoutChannel() {
        return message -> {
            synchronized (System.out) {
                System.out.println(Json.write(message));
                System.out.flush();
            }
        };
    }

    static String argAt(String[] args, int index) {
        return args == null || index >= args.length ? null : args[index];
    }

    static VectorQaStore storeFor(String dir) {
        return VectorQaWorker.defaultStore(Path.of(dir == null || dir.isEmpty() ? "." : dir));
    }

    /**
     * 父进程的身份证：PID + 启动瞬间。
     *
     * <p>两个字段都必须<b>在子进程启动时</b>从 {@code ProcessHandle.current().parent()} 抓下来
     * （理由见类注释）。{@code startedAt} 是 {@link java.util.Optional}：JVM 拿不到启动时间时
     * （权限受限的容器）退化成「只比 PID」，此时宁可漏判 PID 复用也不误杀正在跑的作业。
     */
    public record ParentRef(long pid, java.util.Optional<java.time.Instant> startedAt) {

        static ParentRef of(ProcessHandle handle) {
            return new ParentRef(handle.pid(), handle.info().startInstant());
        }
    }

    /** 启动时抓一次父进程身份；抓不到（本进程就是 PID 1）给 {@code null}。 */
    public static ParentRef currentParent() {
        return parentRefOf(ProcessHandle.current().parent());
    }

    /**
     * {@link #currentParent()} 的纯函数那一半（golden 拍不到进程边界，只能这么单测）。
     *
     * <p>⚠ 抓不到父进程时<b>必须给 {@code null}</b>，绝不能兜成 PID 1：{@link #parentAlive}
     * 对 {@code null} 直接判死，而 PID 1 恒活着 ⇒ 一兜底，父死子亡的看门狗就<b>永不触发</b>。
     */
    static ParentRef parentRefOf(java.util.Optional<ProcessHandle> handle) {
        return handle.map(ParentRef::of).orElse(null);
    }

    /**
     * 父死子亡的守护线程：每 {@code pollMillis} 毫秒查一次父进程，查不到就
     * {@link Runtime#halt}（退出码 {@value #EXIT_DISCONNECTED}，对齐 Node 的
     * {@code process.on('disconnect', () => process.exit(2))}）。
     *
     * <p>线程是 <b>daemon</b>，不挡正常退出；被打断就直接返回（测试用它收尾）。
     */
    static Thread startParentWatchdog(ParentRef parent, long pollMillis) {
        Thread thread = new Thread(() -> {
            while (parentAlive(parent)) {
                try {
                    Thread.sleep(pollMillis);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
            Runtime.getRuntime().halt(EXIT_DISCONNECTED);
        }, "vector-qa-worker-parent-watchdog");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** 父进程还在不在：PID 查得到、活着、且启动瞬间没变（变了说明 PID 被复用了）。 */
    static boolean parentAlive(ParentRef parent) {
        if (parent == null) {
            return false;
        }
        return ProcessHandle.of(parent.pid())
                .filter(ProcessHandle::isAlive)
                .filter(handle -> startedAtMatches(handle, parent.startedAt()))
                .isPresent();
    }

    private static boolean startedAtMatches(ProcessHandle handle,
                                            java.util.Optional<java.time.Instant> expected) {
        if (expected.isEmpty()) {
            return true;
        }
        java.util.Optional<java.time.Instant> actual = handle.info().startInstant();
        return actual.isEmpty() || actual.equals(expected);
    }
}
