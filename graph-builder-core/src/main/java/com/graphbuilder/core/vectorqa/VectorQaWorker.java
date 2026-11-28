package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 计算子进程的主体：读任务目录 → 跑库内质检或库外评测 → 写明细与终态。
 * 移植自 {@code tools/vector-qa/worker.js} 的 {@code main(dir, runId)}（105 行整文件，批次 V6）。
 *
 * <p>Node 侧这个文件是<b>子进程入口</b>（{@code require.main === module} 那一块负责解析 argv、
 * 写失败终态、定退出码），Java 把它拆成两半：本类是<b>纯计算的那一半</b>（可注入、可对拍），
 * CLI 那一半在 {@link VectorQaWorkerMain}（进程边界、退出码、父死子亡）。
 *
 * <p><b>不调用任何模型接口</b>：向量早就在 {@code vectors.f32} 里了，本类只做纯计算与文件 IO
 * （Node 侧启动子进程前还会清空所有模型 Key，见 {@code routes/vector-qa.js} 的
 * {@code CLEARED_KEYS}；Java 的 fork 实现同样不传 Key，见 {@code ForkedJvmVectorQaWorker}）。
 *
 * <p><b>六处「照抄才对」的口径</b>（每处都有 M 段 golden 用例钉着，改动即红）：
 * <ol>
 *   <li><b>先写 {@code running} 再算</b>：{@code status} / {@code startedAt} / {@code pid}
 *       三个键在计算<b>之前</b>就落盘（父进程靠轮询这个文件显示进度、靠 {@code pid} 发
 *       {@code SIGTERM}）⇒ 顺序不能调。{@code pid} 是<b>追加</b>的新键，落在
 *       {@code error} 之后（{@code workerRunningRunKeyOrder}）；</li>
 *   <li><b>终态删掉 {@code pid} 而不是置 null</b>：{@code delete run.pid} ⇒ 键<b>消失</b>。
 *       而 {@code error} 是<b>置 null</b>（键恒在）。两者在 JSON 里长得完全不一样，
 *       前端与父进程都按「有没有这个键」判断「还在不在跑」（{@code workerDoneRunKeyOrder}）；</li>
 *   <li><b>{@code summary} / {@code detailCounts} 的键序在 {@code pid} 被删之后才定下来</b>：
 *       赋值发生在 {@code delete} 之前 ⇒ 它们排在原 11 个键的后面，而 {@code pid} 从中间被抽走
 *       ⇒ 终态键序是 {@code …error, summary, detailCounts}（不是按字母序、也不是按赋值序）；</li>
 *   <li><b>{@code matrixFile} 是三值逻辑（红线 #12 的最后一处）</b>：
 *       {@code fs.existsSync(matrixFile) || excluded.size ? null : matrixFile}
 *       ⇒「矩阵已存在」与「排除了任何 ID」都<b>不</b>生成矩阵，只有「首次 + 未排除」才生成。
 *       两个析取项<b>有序</b>但结果对称，所以必须靠语料分别钉（{@code workerMatrix*} 三例）；</li>
 *   <li><b>进度节流是严格 {@code >} 且 {@code lastSent} 只在真发时更新</b>：
 *       {@code done === total || now - lastSent > 500}。恰好 500ms <b>不发</b>；
 *       被节流吃掉的那些回调<b>不会</b>把 {@code lastSent} 推后（{@code lastSent = now} 在
 *       {@code if} 里面）⇒ 连发多条时会形成「每 500ms 一条」而不是「每 501ms 一条」的节奏
 *       （{@code workerProgress*} 六例）；</li>
 *   <li><b>{@code detailCounts} 的键序 = {@code result.details} 的键序</b>：
 *       {@code Object.entries(...).forEach} 顺着 details 的插入序走，所以十一张表（库内质检）
 *       或三张表（库外评测）的<b>名字与顺序都是产物</b>，且与写盘的先后一致
 *       （{@code workerCheckDetailCounts} / {@code workerEvaluateDetailCounts}）。</li>
 * </ol>
 *
 * <p><b>与 Node 的两处实现差异</b>：① Node 的 {@code send} 有两重守卫
 * （{@code typeof process.send === 'function' && process.connected}），Java 折成
 * 「{@link Options#channel()} 是 {@code null} 就不发」——没被 fork 就没有通道，语义等价；
 * ② 运行记录读回来<b>不是对象</b>时（比如文件里是个 JSON 数组），Node 会带着它一路跑下去
 * （给数组挂属性，{@code JSON.stringify} 又照不出来），Java 直接抛
 * {@link IllegalStateException}：这条路径生产上到不了（{@code startRun} 恒写对象），
 * 而「静默地什么都不记」比抛更难查。
 */
public final class VectorQaWorker {

    /** {@code '运行记录不存在'}（{@code !run} ⇒ 走 JS 真值：JSON 的 null / 0 / "" / false 都算）。 */
    public static final String ERROR_RUN_MISSING = "运行记录不存在";

    /** {@code '任务数据不完整（缺少 task.json / texts.json / 向量文件）'}。 */
    public static final String ERROR_TASK_INCOMPLETE = "任务数据不完整（缺少 task.json / texts.json / 向量文件）";

    /** {@code '测试集不存在或尚未向量化'}（{@code !ts || !Array.isArray(ts.vectors)}）。 */
    public static final String ERROR_TESTSET_MISSING = "测试集不存在或尚未向量化";

    /** {@code run.type === 'evaluate'} 的那个字符串。 */
    public static final String TYPE_EVALUATE = "evaluate";

    /** {@code status} 的四个取值里，本类会写的两个。 */
    public static final String STATUS_RUNNING = "running";

    /** 终态。失败终态由 {@link VectorQaWorkerMain} 写（{@code 'failed'}）。 */
    public static final String STATUS_DONE = "done";

    /** 进度节流窗口（毫秒）。⚠ Node 是严格 {@code >}，恰好等于窗口不发。 */
    public static final long PROGRESS_THROTTLE_MS = 500L;

    /** 进度消息的 {@code type}。 */
    public static final String MESSAGE_PROGRESS = "progress";

    private VectorQaWorker() {
    }

    /**
     * {@code send(msg)} 的对位：往父进程发一条 IPC 消息。
     *
     * <p>Node 侧是 {@code process.send}（fork 出来的 {@code 'ipc'} 通道）；Java 的 fork 实现
     * 把它落成<b>子进程 stdout 上的一行 JSON</b>（见 {@code ForkedJvmVectorQaWorker}），
     * 进程内实现直接回调监听器。
     */
    public interface Channel {

        void send(JsonNode message);
    }

    /**
     * {@code store.writeJsonAtomic(runFile, run)} 的<b>快照</b>观察者。
     *
     * <p>⚠ 只为对拍可见性存在：Node 侧同一份序列靠 monkeypatch {@code store.writeJsonAtomic}
     * 拿到（生成器 {@code wkSpyWrites}）。生产调用方一律传 {@code null}。
     * 收到的是 {@code deepCopy}，因为运行记录是<b>原地改</b>的（传引用只会看到终态）。
     */
    public interface RunWriteObserver {

        void onWrite(Path file, JsonNode payload);
    }

    /**
     * 可注入的四个接缝。
     *
     * @param store      任务目录读写（时钟从它来：{@code startedAt} / {@code finishedAt}）
     * @param channel    IPC 通道；{@code null} = 没被 fork（{@code send} 变空操作）
     * @param millis     {@code Date.now()} 的接缝，<b>只给进度节流用</b>；{@code null} 时用
     *                   {@code store.now()}。⚠ 与 {@code store} 的时钟<b>刻意分开</b>：
     *                   Node 侧 {@code Date.now()} 走 {@code FixedDate.now()}、
     *                   {@code new Date().toISOString()} 走构造器钉死的 {@code FIXED_NOW}，
     *                   生成器要单独推进前者才能拍到节流边界
     * @param pid        {@code process.pid}；{@code null} 时用 {@code ProcessHandle.current().pid()}
     * @param onRunWrite 运行记录落盘的快照观察者；{@code null} = 不观察
     */
    public record Options(VectorQaStore store, Channel channel, LongSupplier millis,
                          LongSupplier pid, RunWriteObserver onRunWrite) {

        public Options {
            if (store == null) {
                throw new NullPointerException("store");
            }
            if (millis == null) {
                millis = store::now;
            }
            if (pid == null) {
                pid = VectorQaWorker::currentPid;
            }
        }

        /** 只给 store，其余走生产缺省。 */
        public static Options of(VectorQaStore store) {
            return new Options(store, null, null, null, null);
        }
    }

    /** {@code process.pid}。 */
    static long currentPid() {
        return ProcessHandle.current().pid();
    }

    /** {@code main(dir, runId)}：接缝全走生产缺省（root 取 {@code dir} 的父目录）。 */
    public static void main(Path dir, String runId) {
        main(dir, runId, Options.of(defaultStore(dir)));
    }

    /**
     * {@code main(dir, runId)}。
     *
     * @throws IllegalStateException    运行记录缺失 / 任务数据不完整 / 测试集未向量化 /
     *                                  运行记录不是对象（文案与 Node 逐字相同，见三个
     *                                  {@code ERROR_*} 常量）
     * @throws UncheckedIOException     明细目录建不出来或落盘失败
     */
    public static void main(Path dir, String runId, Options opts) {
        VectorQaStore store = opts.store();
        Path runFile = VectorQaStore.runFile(dir, runId);
        JsonNode runNode = store.readJsonSafe(runFile);
        // `if (!run)`：JS 真值 ⇒ JSON 的 null / 0 / "" / false 都算「不存在」
        if (!JsonValues.truthy(runNode)) {
            throw new IllegalStateException(ERROR_RUN_MISSING);
        }
        if (!runNode.isObject()) {
            throw new IllegalStateException("运行记录不是对象");
        }
        ObjectNode run = (ObjectNode) runNode;
        JsonNode task = store.readJsonSafe(VectorQaStore.taskFile(dir));
        JsonNode extractedNode = store.readJsonSafe(VectorQaStore.textsFile(dir));
        VectorQaVectors.Vectors vectors = store.readVectors(dir);
        if (task == null || extractedNode == null || vectors == null) {
            throw new IllegalStateException(ERROR_TASK_INCOMPLETE);
        }
        JsonNode equivalence = store.readJsonSafe(VectorQaStore.equivalenceFile(dir));
        List<List<String>> groups = equivalence == null
                ? List.of() : groupsOf(equivalence.path("groups"));

        // ── 先写 running（父进程靠轮询这个文件显示进度、靠 pid 发 SIGTERM）──
        run.put("status", STATUS_RUNNING);
        run.put("startedAt", store.nowIso());
        run.put("pid", opts.pid().getAsLong());
        writeRun(store, runFile, run, opts);

        Set<String> excluded = excludedOf(run.get("intent"));
        VectorQaDataset dataset = VectorQaDataset.build(
                VectorQaTexts.withoutIds(VectorQaTexts.Extracted.fromJson(extractedNode), excluded),
                vectors);
        VectorQaRunParams.RunParams params = VectorQaRunParams.RunParams.fromJson(run.get("params"));
        long[] lastSent = {0L};
        VectorQaChecks.ProgressListener onProgress = (done, total) -> {
            long now = opts.millis().getAsLong();
            if (done == total || now - lastSent[0] > PROGRESS_THROTTLE_MS) {
                lastSent[0] = now;
                send(opts.channel(), progressMessage(done, total));
            }
        };

        ObjectNode result = TYPE_EVALUATE.equals(run.path("type").asText())
                ? runEvaluate(dir, run, store, dataset, params, groups, excluded, onProgress).toJson()
                : runChecks(dir, task, dataset, params, groups, excluded, onProgress).toJson();

        Path detailDir = VectorQaStore.runDetailDir(dir, runId);
        try {
            Files.createDirectories(detailDir);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        ObjectNode details = (ObjectNode) result.get("details");
        ObjectNode detailCounts = Json.obj();
        details.fields().forEachRemaining(entry -> {
            List<JsonNode> rows = new ArrayList<>();
            entry.getValue().forEach(rows::add);
            store.writeJsonl(VectorQaStore.runDetailFile(dir, runId, entry.getKey()), rows);
            detailCounts.put(entry.getKey(), rows.size());
        });

        // ── 终态：delete run.pid（键消失）而 error 置 null（键恒在）──
        run.put("status", STATUS_DONE);
        run.set("summary", result.get("summary"));
        run.set("detailCounts", detailCounts);
        run.put("finishedAt", store.nowIso());
        run.putNull("error");
        run.remove("pid");
        writeRun(store, runFile, run, opts);
    }

    /** {@code run.type === 'evaluate'} 那一支。 */
    private static VectorQaEvaluate.EvalResult runEvaluate(
            Path dir, ObjectNode run, VectorQaStore store, VectorQaDataset dataset,
            VectorQaRunParams.RunParams params, List<List<String>> groups, Set<String> excluded,
            VectorQaChecks.ProgressListener onProgress) {
        Path testsetFile = VectorQaStore.testsetFile(dir, JsonValues.jsString(run.get("testsetId")));
        JsonNode testset = store.readJsonSafe(testsetFile);
        if (testset == null || !testset.path("vectors").isArray()) {
            throw new IllegalStateException(ERROR_TESTSET_MISSING);
        }
        List<VectorQaEvaluate.TestRow> rows = new ArrayList<>();
        testset.path("rows").forEach(item -> rows.add(VectorQaEvaluate.TestRow.fromJson(item)));
        return VectorQaEvaluate.runEvaluate(dataset, params, rows,
                VectorQaVectors.rowsOf(testset.path("vectors")),
                new VectorQaEvaluate.Opts(groups, new ArrayList<>(excluded), onProgress));
    }

    /** {@code else} 那一支：库内质检（⚠ {@code matrixFile} 的三值逻辑是红线 #12 的最后一处）。 */
    private static VectorQaChecks.Result runChecks(
            Path dir, JsonNode task, VectorQaDataset dataset, VectorQaRunParams.RunParams params,
            List<List<String>> groups, Set<String> excluded,
            VectorQaChecks.ProgressListener onProgress) {
        Path matrixFile = VectorQaStore.matrixFile(dir);
        boolean suppress = Files.exists(matrixFile) || !excluded.isEmpty();
        return VectorQaChecks.runChecks(dataset, VectorQaConfig.normalize(task.path("config")),
                params, new VectorQaChecks.Opts(groups, suppress ? null : matrixFile, onProgress));
    }

    /** {@code {type:'progress', done, total}}：三个键的<b>顺序</b>也是契约。 */
    public static ObjectNode progressMessage(int done, int total) {
        ObjectNode message = Json.obj();
        message.put("type", MESSAGE_PROGRESS);
        message.put("done", done);
        message.put("total", total);
        return message;
    }

    /** {@code send(msg)}：没有通道就是空操作（= Node 的 {@code typeof process.send !== 'function'}）。 */
    static void send(Channel channel, JsonNode message) {
        if (channel != null) {
            channel.send(message);
        }
    }

    private static void writeRun(VectorQaStore store, Path runFile, ObjectNode run, Options opts) {
        store.writeJsonAtomic(runFile, run);
        if (opts.onRunWrite() != null) {
            opts.onRunWrite().onWrite(runFile, run.deepCopy());
        }
    }

    /** {@code new Set(run.intent ? run.intent.excludedIds : [])}。 */
    static Set<String> excludedOf(JsonNode intent) {
        Set<String> excluded = new LinkedHashSet<>();
        if (JsonValues.truthy(intent)) {
            intent.path("excludedIds").forEach(item -> excluded.add(item.asText()));
        }
        return excluded;
    }

    /** {@code equivalence ? equivalence.groups : []}；{@code groups} 缺席或不是数组都给空表。 */
    static List<List<String>> groupsOf(JsonNode groups) {
        List<List<String>> parsed = new ArrayList<>();
        if (groups == null || !groups.isArray()) {
            return List.of();
        }
        groups.forEach(group -> {
            List<String> ids = new ArrayList<>();
            group.forEach(id -> ids.add(id.asText()));
            parsed.add(List.copyOf(ids));
        });
        return List.copyOf(parsed);
    }

    /** {@code main(dir, runId)} 的缺省 store：root 取 {@code dir} 的父目录（= 任务根）。 */
    static VectorQaStore defaultStore(Path dir) {
        Path absolute = dir.toAbsolutePath();
        Path parent = absolute.getParent();
        return new VectorQaStore(parent == null ? absolute : parent);
    }
}
