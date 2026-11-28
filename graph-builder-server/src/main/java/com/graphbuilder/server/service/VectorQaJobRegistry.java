package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaEmbed;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaException;
import com.graphbuilder.core.vectorqa.VectorQaIds;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.core.vectorqa.VectorQaTexts;
import com.graphbuilder.core.vectorqa.VectorQaVectors;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * vector-qa 的<b>进程内作业登记处</b>：两条全局串行队列 + 取消 / 删除 / 过期清理 / 重启恢复
 * （{@code routes/vector-qa.js:139–630}，批次 V7）。
 *
 * <p>Node 把这些状态挂在<b>模块级变量</b>上（{@code embedQueue} / {@code embedActive} /
 * {@code runQueue} / {@code runActive} / {@code deleting}），于是生成器每例都要
 * {@code delete require.cache[ROUTE]} 才不串味；Java 侧对位物就是「一个实例一份状态」
 * ⇒ 对拍时<b>每例新建一个登记处</b>，语义完全一致（{@code VectorQaRoutesGolden}）。
 *
 * <p><b>四条与 Node 逐字对齐的口径</b>：
 * <ol>
 *   <li><b>队列用 {@link ArrayList} 而不是 {@code ExecutorService}</b>：{@code position}
 *       的定义是「{@code embedQueue.indexOf(job) + 1}」（{@code :157}），而线程池的内部队列
 *       既取不到 index 也拿不到「正在执行的那个」⇒ 只能自己存；</li>
 *   <li><b>串行 = 同时最多 1 个</b>（§8.3）：{@code pumpEmbed} / {@code pumpRuns} 的第一句
 *       都是「有活跃作业就返回」，作业结束后在 {@code finally} 里再 pump 一次；</li>
 *   <li><b>取消分两半</b>：排队中的作业<b>立刻</b>写终态（{@code markEmbedCancelled} /
 *       {@code markRunCancelled}），正在执行的<b>只置标志</b>（向量化靠 {@code shouldCancel}
 *       在下一段停、子进程靠 SIGTERM），终态由 {@code finalizeRun} 在退出时补；</li>
 *   <li><b>删除要等子进程真死</b>：{@code deleteTaskFully} = {@code deleting.add} → 取消 →
 *       等 {@value VectorQaWorkerLauncher#KILL_WAIT_MILLIS} ms → SIGKILL → 再等这么久 →
 *       删目录 → {@code finally deleting.delete}。{@code deleting} 里的任务
 *       {@code loadTask} 一律当<b>不存在</b>（404），{@code isBusy} 一律当<b>忙</b>
 *       （于是过期清理跳过它）。</li>
 * </ol>
 *
 * <p><b>两处 Java 特有的接缝</b>（都是「Node 单线程 vs Java 多线程」的直接后果，
 * 台账 §3.39）：
 * <ul>
 *   <li>{@code RunJob.started}：Node 的 {@code close} 事件恒在<b>后一个 tick</b>，
 *       所以 {@code pumpRuns} 里那句「把 task.json 的摘要改成 running」一定先落盘；
 *       Java 的子进程可能<b>立刻</b>退出（对拍里 {@code {code:1}} 那例就是），
 *       不排队就会把 {@code finalizeRun} 写好的 {@code failed} 又盖回 {@code running}
 *       ⇒ 退出处理线程必须先等这道闸；</li>
 *   <li>{@code awaitEmbedStart}：Node 的 {@code runTaskEmbedding} 是 async 函数，
 *       <b>同步前缀</b>（含第一次 {@code service.embedTexts} 调用）跑在 HTTP 请求线程上，
 *       于是响应发出时那条调用记录<b>必然已存在</b>；Java 的作业在工作线程上，
 *       构造时置 {@code true} 就让 {@code pumpEmbed} 等一次
 *       {@link #firstEmbedRequestIssued()}（对拍用），生产置 {@code false}
 *       ⇒ 请求立刻返回，与 Node 的「不等向量化跑完」一致。</li>
 * </ul>
 */
public final class VectorQaJobRegistry {

    /** {@code KILL_WAIT_MS}（{@code routes/vector-qa.js:31}）。 */
    public static final long KILL_WAIT_MILLIS = VectorQaWorkerLauncher.KILL_WAIT_MILLIS;

    /** 等「作业已开始」的上限；正常路径是毫秒级，超时只意味着对拍会红（不会挂死）。 */
    public static final long START_WAIT_MILLIS = 30_000L;

    /** {@code CLEARED_KEYS} 的八个键名（Java 侧是<b>根本不透传</b>，这张表只为可断言）。 */
    public static final List<String> CLEARED_KEYS =
            com.graphbuilder.server.adapter.ForkedJvmVectorQaWorker.CLEARED_KEYS;

    private final VectorQaStore store;
    private final VectorQaEmbeddingPort embedding;
    private final VectorQaWorkerLauncher launcher;
    private final VectorQaLogSink logSink;
    private final boolean awaitEmbedStart;

    private final Object lock = new Object();
    private final ArrayList<EmbedJob> embedQueue = new ArrayList<>();
    private final ArrayList<RunJob> runQueue = new ArrayList<>();
    private final Set<String> deleting = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile EmbedJob embedActive;
    private volatile RunJob runActive;

    public VectorQaJobRegistry(VectorQaStore store, VectorQaEmbeddingPort embedding,
                               VectorQaWorkerLauncher launcher, VectorQaLogSink logSink) {
        this(store, embedding, launcher, logSink, false);
    }

    public VectorQaJobRegistry(VectorQaStore store, VectorQaEmbeddingPort embedding,
                               VectorQaWorkerLauncher launcher, VectorQaLogSink logSink,
                               boolean awaitEmbedStart) {
        this.store = store;
        this.embedding = embedding;
        this.launcher = launcher;
        this.logSink = logSink == null ? VectorQaLogSink.SYSTEM : logSink;
        this.awaitEmbedStart = awaitEmbedStart;
    }

    public VectorQaStore store() {
        return store;
    }

    public VectorQaLogSink logSink() {
        return logSink;
    }

    // ── 作业对象 ──

    /** 一个向量化作业（{@code kind} 是 {@code "task"} 或 {@code "testset"}）。 */
    public static final class EmbedJob {

        /** {@code 'task'}。 */
        public static final String KIND_TASK = "task";

        /** {@code 'testset'}。 */
        public static final String KIND_TESTSET = "testset";

        public final String kind;
        public final String taskId;
        public final String tsId;
        volatile boolean cancelled;
        volatile boolean deleted;
        /** 关停面的「认领」标志（{@link #cancelAllInFlight()}，批次 V8f）：谁先认领谁收，另一路返回 0。 */
        volatile boolean shutdownClaimed;
        volatile ObjectNode progress;
        final CountDownLatch startLatch = new CountDownLatch(1);

        EmbedJob(String kind, String taskId, String tsId) {
            this.kind = kind;
            this.taskId = taskId;
            this.tsId = tsId;
        }

        public String kind() {
            return kind;
        }

        public String taskId() {
            return taskId;
        }

        public String tsId() {
            return tsId;
        }

        public boolean cancelled() {
            return cancelled;
        }

        public ObjectNode progress() {
            return progress;
        }
    }

    /** 一个质检 / 库外评测作业（对应一个子进程）。 */
    public static final class RunJob {

        public final String taskId;
        public final String runId;
        volatile boolean cancelled;
        volatile boolean deleted;
        /** 关停面的「认领」标志（{@link #cancelAllInFlight()}，批次 V8f）：谁先认领谁收，另一路返回 0。 */
        volatile boolean shutdownClaimed;
        volatile boolean finished;
        volatile ObjectNode progress;
        volatile VectorQaWorkerLauncher.Run child;
        /** {@code job.exited}：{@code deleteTaskFully} 要等它。 */
        final CountDownLatch exited = new CountDownLatch(1);
        /** 「task.json 的摘要已改成 running」这道闸（见类注释）。 */
        final CountDownLatch started = new CountDownLatch(1);

        RunJob(String taskId, String runId) {
            this.taskId = taskId;
            this.runId = runId;
        }

        public String taskId() {
            return taskId;
        }

        public String runId() {
            return runId;
        }

        public boolean cancelled() {
            return cancelled;
        }

        public boolean finished() {
            return finished;
        }

        public ObjectNode progress() {
            return progress;
        }
    }

    // ── 作业查询（:141–:176）──

    /** {@code findEmbedJob(taskId, kind, tsId)}。 */
    public EmbedJob findEmbedJob(String taskId, String kind, String tsId) {
        synchronized (lock) {
            for (EmbedJob job : allEmbedJobs()) {
                if (job.taskId.equals(taskId) && job.kind.equals(kind)
                        && (!EmbedJob.KIND_TESTSET.equals(kind) || eq(job.tsId, tsId))) {
                    return job;
                }
            }
            return null;
        }
    }

    /** {@code findRunJob(taskId, runId)}。 */
    public RunJob findRunJob(String taskId, String runId) {
        synchronized (lock) {
            for (RunJob job : allRunJobs()) {
                if (job.taskId.equals(taskId) && job.runId.equals(runId)) {
                    return job;
                }
            }
            return null;
        }
    }

    /** {@code isBusy(taskId)}：正在删 / 有向量化作业 / 有质检作业。 */
    public boolean isBusy(String taskId) {
        synchronized (lock) {
            if (deleting.contains(taskId)) {
                return true;
            }
            for (EmbedJob job : allEmbedJobs()) {
                if (job.taskId.equals(taskId)) {
                    return true;
                }
            }
            for (RunJob job : allRunJobs()) {
                if (job.taskId.equals(taskId)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** {@code embedPosition(job)}：活跃的是 0，排队的是下标 + 1。 */
    public int embedPosition(EmbedJob job) {
        synchronized (lock) {
            return job == embedActive ? 0 : embedQueue.indexOf(job) + 1;
        }
    }

    /** {@code runPosition(job)}。 */
    public int runPosition(RunJob job) {
        synchronized (lock) {
            return job == runActive ? 0 : runQueue.indexOf(job) + 1;
        }
    }

    /**
     * {@code activityOf(taskId)}：任务详情里那个 {@code activity} 三面。
     *
     * <p>⚠ 两侧的<b>形状不同</b>：{@code embedding} / {@code testsets} 把 {@code progress}
     * <b>摊平</b>进同一个对象（{@code {...describe(j)}}），{@code runs} 把 {@code progress}
     * 留成<b>嵌套</b>的一键（{@code {runId, queued, position, cancelling, progress}}）。
     */
    public ObjectNode activityOf(String taskId) {
        synchronized (lock) {
            List<EmbedJob> embeds = new ArrayList<>();
            for (EmbedJob job : allEmbedJobs()) {
                if (job.taskId.equals(taskId)) {
                    embeds.add(job);
                }
            }
            ObjectNode out = Json.obj();
            EmbedJob task = null;
            for (EmbedJob job : embeds) {
                if (EmbedJob.KIND_TASK.equals(job.kind)) {
                    task = job;
                    break;
                }
            }
            out.set("embedding", task == null ? NullNode.getInstance() : describeEmbed(task));
            ArrayNode testsets = out.putArray("testsets");
            for (EmbedJob job : embeds) {
                if (EmbedJob.KIND_TESTSET.equals(job.kind)) {
                    ObjectNode entry = Json.obj();
                    entry.put("tsId", job.tsId);
                    entry.setAll(describeEmbed(job));
                    testsets.add(entry);
                }
            }
            ArrayNode runs = out.putArray("runs");
            for (RunJob job : allRunJobs()) {
                if (job.taskId.equals(taskId)) {
                    ObjectNode entry = Json.obj();
                    entry.put("runId", job.runId);
                    entry.put("queued", job != runActive);
                    entry.put("position", job == runActive ? 0 : runQueue.indexOf(job) + 1);
                    entry.put("cancelling", job.cancelled);
                    entry.set("progress", job.progress == null ? NullNode.getInstance() : job.progress);
                    runs.add(entry);
                }
            }
            return out;
        }
    }

    /** {@code describe(j)}：{@code {queued, position, cancelling, ...(j.progress || {})}}。 */
    private ObjectNode describeEmbed(EmbedJob job) {
        ObjectNode out = Json.obj();
        out.put("queued", job != embedActive);
        out.put("position", job == embedActive ? 0 : embedQueue.indexOf(job) + 1);
        out.put("cancelling", job.cancelled);
        if (job.progress != null) {
            out.setAll(job.progress);
        }
        return out;
    }

    /** {@code [embedActive, ...embedQueue]}（<b>不含</b> null：JS 那个 {@code j &&} 的过滤）。 */
    private List<EmbedJob> allEmbedJobs() {
        List<EmbedJob> all = new ArrayList<>(embedQueue.size() + 1);
        if (embedActive != null) {
            all.add(embedActive);
        }
        all.addAll(embedQueue);
        return all;
    }

    private List<RunJob> allRunJobs() {
        List<RunJob> all = new ArrayList<>(runQueue.size() + 1);
        if (runActive != null) {
            all.add(runActive);
        }
        all.addAll(runQueue);
        return all;
    }

    /** {@code module.exports._state()}：对拍读的四面。 */
    public ObjectNode state() {
        synchronized (lock) {
            ObjectNode out = Json.obj();
            out.put("embedQueue", embedQueue.size());
            out.put("embedActive", embedActive != null);
            out.put("runQueue", runQueue.size());
            out.put("runActive", runActive != null);
            return out;
        }
    }

    /** {@code deleting.has(taskId)}。 */
    public boolean isDeleting(String taskId) {
        return deleting.contains(taskId);
    }

    // ── 任务读写（:180–:196）──

    /** {@code updateTask(taskId, fn)}：任务已删除时返回 {@code null}（<b>不</b>重建目录）。 */
    public ObjectNode updateTask(String taskId, Consumer<ObjectNode> body) {
        ObjectNode task = store.readTask(taskId);
        if (task == null) {
            return null;
        }
        body.accept(task);
        store.writeTask(task);
        return task;
    }

    /** {@code updateTestset(taskId, tsId, fn)}。 */
    public ObjectNode updateTestset(String taskId, String tsId, Consumer<ObjectNode> body) {
        return updateTask(taskId, task -> {
            JsonNode testsets = task.get("testsets");
            if (testsets instanceof ArrayNode array) {
                for (JsonNode item : array) {
                    if (item instanceof ObjectNode summary && eq(text(summary.get("tsId")), tsId)) {
                        body.accept(summary);
                        return;
                    }
                }
            }
        });
    }

    /** {@code syncRun(taskId, run)}：task.json 的 runs 摘要以运行文件为准同步。 */
    public ObjectNode syncRun(String taskId, JsonNode run) {
        return updateTask(taskId, task -> {
            ArrayNode runs = runsOf(task);
            int index = -1;
            for (int i = 0; i < runs.size(); i++) {
                if (eq(text(runs.get(i).get("runId")), text(run.get("runId")))) {
                    index = i;
                    break;
                }
            }
            ObjectNode summary = VectorQaService.runSummaryOf(run);
            if (index < 0) {
                runs.add(summary);
            } else {
                runs.set(index, summary);
            }
        });
    }

    /** {@code t.runs = t.runs || []}（就地补，保住键位）。 */
    private static ArrayNode runsOf(ObjectNode task) {
        JsonNode runs = task.get("runs");
        if (runs instanceof ArrayNode array) {
            return array;
        }
        ArrayNode created = Json.arr();
        task.set("runs", created);
        return created;
    }

    // ── 重启恢复（:238–:266）──

    /**
     * {@code reconcileTask(task)}：状态是「进行中」但进程内没有对应作业 ⇒ 服务重启过，
     * 改成 {@code interrupted}（§8.3）。三条各有一句<b>自己的</b>文案，逐字照抄。
     *
     * <p>⚠ 三处 {@code status} 比较一律走 null 安全的 {@link #eq(String, String)}：Node 读的是
     * {@code r.status !== 'queued'}，摘要里<b>没有</b> {@code status} 键时 {@code undefined !== 'queued'}
     * 成立 ⇒ 整条跳过。Java 的 {@link #text(JsonNode)} 对缺席键给 {@code null}，
     * 直接 {@code status.equals(…)} 会 NPE 并把 {@code GET /tasks} 整个折成 500
     * （L 段的 {@code tasksListItemCarriesPreviewAndEmbeddingAndCounts} 就铺了这种没有
     * {@code status} 的运行摘要）。{@code finalizeRun} 里那句同理。
     */
    public ObjectNode reconcileTask(ObjectNode task) {
        if (task == null) {
            return null;
        }
        String id = text(task.get("taskId"));
        boolean changed = false;
        if ("embedding".equals(text(task.get("status"))) && findEmbedJob(id, EmbedJob.KIND_TASK, null) == null) {
            task.put("status", "interrupted");
            ObjectNode error = Json.obj();
            error.put("code", "VECTOR_QA_INTERRUPTED");
            error.put("message", "向量化过程中服务重启了，可以从断点重试");
            task.set("error", error);
            JsonNode embedding = task.get("embedding");
            if (embedding instanceof ObjectNode object) {
                object.put("error", error.path("message").asText());
            }
            changed = true;
        }
        JsonNode testsets = task.get("testsets");
        if (testsets instanceof ArrayNode array) {
            for (JsonNode item : array) {
                if (!(item instanceof ObjectNode summary)) {
                    continue;
                }
                if ("embedding".equals(text(summary.get("status")))
                        && findEmbedJob(id, EmbedJob.KIND_TESTSET, text(summary.get("tsId"))) == null) {
                    summary.put("status", "interrupted");
                    summary.put("error", "查询向量化过程中服务重启了，请重新上传测试集");
                    changed = true;
                }
            }
        }
        JsonNode runsNode = task.get("runs");
        if (runsNode instanceof ArrayNode runs) {
            for (int i = 0; i < runs.size(); i++) {
                JsonNode item = runs.get(i);
                if (!(item instanceof ObjectNode summary)) {
                    continue;
                }
                String status = text(summary.get("status"));
                String runId = text(summary.get("runId"));
                if ((!eq(status, "queued") && !eq(status, "running"))
                        || findRunJob(id, runId) != null) {
                    continue;
                }
                Path file = VectorQaStore.runFile(store.taskDir(id), runId);
                JsonNode read = store.readJsonSafe(file);
                ObjectNode run = read instanceof ObjectNode object ? object : null;
                if (run != null) {
                    String runStatus = text(run.get("status"));
                    if (eq(runStatus, "queued") || eq(runStatus, "running")) {
                        run.put("status", "interrupted");
                        run.put("error", "质检过程中服务重启了，请重新发起");
                        run.put("finishedAt", store.nowIso());
                        run.remove("pid");
                        store.writeJsonAtomic(file, run);
                    }
                }
                if (run != null) {
                    runs.set(i, VectorQaService.runSummaryOf(run));
                } else {
                    ObjectNode interrupted = summary.deepCopy();
                    interrupted.put("status", "interrupted");
                    runs.set(i, interrupted);
                }
                changed = true;
            }
        }
        if (changed) {
            store.writeTask(task);
        }
        return task;
    }

    // ── 向量化队列（:364–:440）──

    /** {@code enqueueEmbed(job)}：入队 + 立刻 pump，返回 {@code embedPosition(job)}。 */
    public int enqueueEmbed(String kind, String taskId, String tsId) {
        EmbedJob job = new EmbedJob(kind, taskId, tsId);
        synchronized (lock) {
            embedQueue.add(job);
        }
        pumpEmbed();
        return embedPosition(job);
    }

    private void pumpEmbed() {
        EmbedJob job;
        synchronized (lock) {
            if (embedActive != null || embedQueue.isEmpty()) {
                return;
            }
            job = embedQueue.remove(0);
            embedActive = job;
        }
        EmbedJob started = job;
        Thread worker = new Thread(() -> {
            try {
                if (EmbedJob.KIND_TASK.equals(started.kind)) {
                    runTaskEmbedding(started);
                } else {
                    runTestsetEmbedding(started);
                }
            } catch (RuntimeException error) {
                logSink.error("[vector-qa] 向量化作业异常 " + VectorQaLogSink.stackTraceOf(error));
            } finally {
                synchronized (lock) {
                    embedActive = null;
                }
                started.startLatch.countDown();
                pumpEmbed();
            }
        }, "vector-qa-embed-" + started.taskId);
        worker.setDaemon(true);
        worker.start();
        if (awaitEmbedStart) {
            await(started.startLatch, START_WAIT_MILLIS);
        }
    }

    /**
     * 「作业已发出第一次向量请求」的通知口。
     *
     * <p>对拍时由假 {@link VectorQaEmbeddingPort} 在<b>记下调用之后</b>调用，于是
     * {@code pumpEmbed} 里那次等待能保证「响应发出时调用记录已存在」——这正是 Node
     * 单线程天然具备的 happens-before（见类注释）。生产侧无人调用、也不等待。
     */
    public void firstEmbedRequestIssued() {
        EmbedJob job = embedActive;
        if (job != null) {
            job.startLatch.countDown();
        }
    }

    /** {@code runTaskEmbedding(job)}（{:377}）。 */
    private void runTaskEmbedding(EmbedJob job) {
        Path dir = store.taskDir(job.taskId);
        String startedAt = store.nowIso();
        updateTask(job.taskId, task -> {
            ObjectNode merged = task.get("embedding") instanceof ObjectNode object
                    ? object.deepCopy() : Json.obj();
            merged.put("startedAt", startedAt);
            task.set("embedding", merged);
        });
        try {
            JsonNode extracted = store.readJsonSafe(VectorQaStore.textsFile(dir));
            if (extracted == null) {
                throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                        "缺少文本抽取结果，请重新确认字段配置", 409);
            }
            List<String> texts = VectorQaTexts.uniqueTexts(VectorQaTexts.Extracted.fromJson(extracted));
            job.progress = embedProgress(0, texts.size(), 0d, 0d);
            VectorQaEmbed.Result result = new VectorQaEmbed(store).embedAll(
                    new VectorQaEmbed.Request(texts, VectorQaStore.partialDir(dir), embedding,
                            null, progress -> job.progress = progress, cancelledOf(job)));
            if (job.cancelled) {
                throw VectorQaRouteException.fail(VectorQaException.CODE_CANCELLED,
                        VectorQaException.MSG_CANCELLED, 409);
            }
            ArrayNode rows = Json.arr();
            for (JsonNode row : result.rows()) {
                rows.add(row == null ? NullNode.getInstance() : row);
            }
            store.writeVectors(dir, (int) result.meta().path("actualDim").asDouble(), texts,
                    VectorQaVectors.rowsOf(rows));
            VectorQaStore.deleteRecursively(VectorQaStore.partialDir(dir));
            updateTask(job.taskId, task -> {
                task.put("status", "ready");
                task.putNull("error");
                ObjectNode merged = result.meta().deepCopy();
                merged.put("startedAt", startedAt);
                merged.put("finishedAt", store.nowIso());
                merged.putNull("error");
                task.set("embedding", merged);
            });
        } catch (RuntimeException error) {
            if (job.deleted) {
                return;
            }
            ObjectNode progress = job.progress;
            String message = error.getMessage();
            String code = errorCodeOf(error);
            JsonNode consistency = error instanceof VectorQaException vector ? vector.consistency() : null;
            updateTask(job.taskId, task -> {
                task.put("status", "failed");
                ObjectNode failure = Json.obj();
                failure.put("code", code);
                failure.put("message", message);
                task.set("error", failure);
                ObjectNode merged = task.get("embedding") instanceof ObjectNode object
                        ? object.deepCopy() : Json.obj();
                merged.put("startedAt", startedAt);
                merged.put("finishedAt", store.nowIso());
                merged.put("error", message);
                merged.put("done", number(progress, "done"));
                merged.put("uniqueTexts", number(progress, "total"));
                merged.put("cacheHits", number(progress, "cacheHits"));
                merged.put("fetched", number(progress, "fetched"));
                merged.set("consistency", consistency == null ? NullNode.getInstance() : consistency);
                task.set("embedding", merged);
            });
        }
    }

    /** {@code runTestsetEmbedding(job)}（{:419}）。 */
    private void runTestsetEmbedding(EmbedJob job) {
        Path dir = store.taskDir(job.taskId);
        Path file = VectorQaStore.testsetFile(dir, job.tsId);
        try {
            JsonNode ts = store.readJsonSafe(file);
            JsonNode index = store.readJsonSafe(VectorQaStore.vectorsIndexFile(dir));
            if (ts == null || index == null) {
                throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                        "测试集或任务向量不存在", 409);
            }
            List<String> texts = new ArrayList<>();
            JsonNode rows = ts.get("rows");
            if (rows instanceof ArrayNode array) {
                for (JsonNode row : array) {
                    texts.add(row.get("query") == null ? null : row.get("query").asText());
                }
            }
            ObjectNode initial = Json.obj();
            initial.put("done", 0);
            initial.put("total", texts.size());
            job.progress = initial;
            VectorQaEmbed.Result result = new VectorQaEmbed(store).embedQueries(
                    new VectorQaEmbed.QueryRequest(texts, embedding, index.get("dim"), cancelledOf(job)));
            if (job.cancelled) {
                throw VectorQaRouteException.fail(VectorQaException.CODE_CANCELLED,
                        VectorQaException.MSG_CANCELLED, 409);
            }
            ObjectNode done = Json.obj();
            done.put("done", texts.size());
            done.put("total", texts.size());
            job.progress = done;
            ArrayNode vectors = Json.arr();
            for (JsonNode row : result.rows()) {
                vectors.add(row == null ? NullNode.getInstance() : row);
            }
            ((ObjectNode) ts).set("vectors", vectors);
            ObjectNode embeddingSummary = result.meta().deepCopy();
            embeddingSummary.put("finishedAt", store.nowIso());
            ((ObjectNode) ts).set("embedding", embeddingSummary);
            store.writeJsonAtomic(file, ts);
            updateTestset(job.taskId, job.tsId, summary -> {
                summary.put("status", "ready");
                summary.putNull("error");
                summary.set("embedding", embeddingSummary);
            });
        } catch (RuntimeException error) {
            if (job.deleted) {
                return;
            }
            String message = error.getMessage();
            String code = errorCodeOf(error);
            updateTestset(job.taskId, job.tsId, summary -> {
                summary.put("status", "failed");
                summary.put("error", message);
                summary.put("errorCode", code);
            });
        }
    }

    private static BooleanSupplier cancelledOf(EmbedJob job) {
        return () -> job.cancelled;
    }

    /** {@code job.progress = {done, total, cacheHits, fetched}}（runTaskEmbedding 自己置的那份）。 */
    private static ObjectNode embedProgress(int done, int total, double cacheHits, double fetched) {
        ObjectNode progress = Json.obj();
        progress.put("done", done);
        progress.put("total", total);
        progress.put("cacheHits", cacheHits);
        progress.put("fetched", fetched);
        return progress;
    }

    private static double number(ObjectNode progress, String key) {
        return progress == null ? 0d : progress.path(key).asDouble(0d);
    }

    /** {@code e.code || 'VECTOR_QA_EMBED_FAILED'}。 */
    private static String errorCodeOf(Throwable error) {
        VectorQaRouteException.Known known = VectorQaRouteException.knownOf(error);
        return known == null || known.code() == null
                ? VectorQaException.CODE_EMBED_FAILED : known.code();
    }

    // ── 质检子进程队列（:444–:514）──

    /** 一次运行的入参（{@code startRun} 的第二个形参）。 */
    public record RunSpec(String type, JsonNode params, String testsetId, JsonNode intent) {
    }

    /** {@code startRun(task, {type, params, testsetId, intent})} 的产物三面。 */
    public record StartedRun(String runId, String status, int position) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("runId", runId);
            out.put("status", status);
            out.put("position", position);
            return out;
        }
    }

    /** {@code startRun}（{:446}）：写运行文件 → 同步摘要 → 入队 → pump。 */
    public StartedRun startRun(ObjectNode task, RunSpec spec) {
        String taskId = text(task.get("taskId"));
        String runId = store.newId("");
        ObjectNode run = Json.obj();
        run.put("runId", runId);
        run.put("type", spec.type());
        run.put("testsetId", spec.testsetId());
        run.put("status", "queued");
        run.set("params", spec.params());
        run.set("equivalence", spec.params().path("useEquivalence").asBoolean(false)
                ? VectorQaService.equivalenceSnapshotOf(store, task, spec.intent())
                : NullNode.getInstance());
        run.set("intent", spec.intent() == null ? NullNode.getInstance() : spec.intent());
        run.put("createdAt", store.nowIso());
        run.putNull("startedAt");
        run.putNull("finishedAt");
        run.putNull("error");
        store.writeJsonAtomic(VectorQaStore.runFile(store.taskDir(taskId), runId), run);
        syncRun(taskId, run);
        RunJob job = new RunJob(taskId, runId);
        synchronized (lock) {
            runQueue.add(job);
        }
        pumpRuns();
        return new StartedRun(runId, job == runActive ? "running" : "queued", runPosition(job));
    }

    private void pumpRuns() {
        RunJob job;
        synchronized (lock) {
            if (runActive != null || runQueue.isEmpty()) {
                return;
            }
            job = runQueue.remove(0);
            runActive = job;
        }
        RunJob current = job;
        VectorQaWorkerLauncher.Run child;
        try {
            child = launcher.launch(store.taskDir(current.taskId), current.runId,
                    message -> onWorkerMessage(current, message));
        } catch (RuntimeException error) {
            // spawn 同步抛：Node 是 finish(null, null, e) 后**直接 return**（不写 running）
            current.started.countDown();
            finishRun(current, null, null, error.getMessage());
            return;
        }
        current.child = child;
        Thread waiter = new Thread(() -> {
            await(current.started, START_WAIT_MILLIS);
            VectorQaWorkerLauncher.Exit exit = null;
            try {
                child.await();
                exit = child.exit();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            Integer code = exit == null ? null : exit.code();
            String signal = exit == null ? null : exit.signal();
            finishRun(current, code, signal, child.stderrTail());
        }, "vector-qa-run-" + current.runId);
        waiter.setDaemon(true);
        waiter.start();
        updateTask(current.taskId, task -> {
            JsonNode runs = task.get("runs");
            if (runs instanceof ArrayNode array) {
                for (JsonNode item : array) {
                    if (item instanceof ObjectNode summary
                            && eq(text(summary.get("runId")), current.runId)) {
                        summary.put("status", "running");
                        summary.put("startedAt", store.nowIso());
                        return;
                    }
                }
            }
        });
        current.started.countDown();
    }

    /** {@code job.child.on('message')}：只认 {@code type === 'progress'}，且只取两键。 */
    private void onWorkerMessage(RunJob job, JsonNode message) {
        if (message != null && "progress".equals(text(message.get("type")))) {
            ObjectNode progress = Json.obj();
            progress.set("done", message.get("done") == null ? NullNode.getInstance() : message.get("done"));
            progress.set("total", message.get("total") == null ? NullNode.getInstance() : message.get("total"));
            job.progress = progress;
        }
    }

    /** {@code pumpRuns} 里那个 {@code finish(code, signal, spawnError)}。 */
    private void finishRun(RunJob job, Integer code, String signal, String detail) {
        if (job.finished) {
            return;
        }
        job.finished = true;
        try {
            finalizeRun(job, code, signal, detail);
        } catch (RuntimeException error) {
            logSink.error("[vector-qa] 结束运行记录失败 " + VectorQaLogSink.stackTraceOf(error));
        }
        synchronized (lock) {
            runActive = null;
        }
        job.exited.countDown();
        pumpRuns();
    }

    /**
     * {@code finalizeRun(job, code, signal, detail)}（{:502}）：worker 已写出 {@code done} /
     * {@code failed} 时<b>以它为准</b>；否则按取消或异常退出补终态，并 {@code delete run.pid}。
     */
    void finalizeRun(RunJob job, Integer code, String signal, String detail) {
        if (job.deleted) {
            return;
        }
        Path file = VectorQaStore.runFile(store.taskDir(job.taskId), job.runId);
        JsonNode read = store.readJsonSafe(file);
        if (!(read instanceof ObjectNode run)) {
            return;
        }
        String status = text(run.get("status"));
        if (!eq(status, "done") && !eq(status, "failed")) {
            String lastLine = lastLineOf(detail);
            run.put("status", job.cancelled ? "cancelled" : "failed");
            run.put("error", job.cancelled ? VectorQaException.MSG_CANCELLED
                    : "计算子进程异常退出（" + (signal != null ? signal : "退出码 " + code) + "）"
                            + (lastLine.isEmpty() ? "" : "：" + lastLine));
            run.put("finishedAt", store.nowIso());
            run.remove("pid");
            store.writeJsonAtomic(file, run);
        }
        syncRun(job.taskId, run);
    }

    /** {@code String(detail || '').trim().split('\n').pop()}。 */
    static String lastLineOf(String detail) {
        String trimmed = detail == null ? "" : detail.trim();
        String[] lines = trimmed.split("\n", -1);
        return lines[lines.length - 1];
    }

    // ── 取消与删除（:520–:600）──

    /** {@code cancelTaskWork} 的产物（也就是 {@code POST /cancel} 的响应体）。 */
    public record CancelResult(boolean embedding, int testsets, int runs) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("embedding", embedding);
            out.put("testsets", testsets);
            out.put("runs", runs);
            return out;
        }
    }

    /**
     * {@code cancelTaskWork(taskId, deleted)}（{:552}）。
     *
     * <p>⚠ <b>四段的顺序与两种处理的差别</b>都是契约：排队中的向量化作业 → 活跃的向量化作业
     * → 排队中的运行 → 活跃的运行（只有这一段发 SIGTERM）。排队中的<b>立刻</b>写终态，
     * 活跃的<b>只置标志</b>；{@code deleted} 为真时一段都不写（目录马上要删）。
     */
    public CancelResult cancelTaskWork(String taskId, boolean deleted) {
        boolean embeddingCancelled = false;
        int testsets = 0;
        int runs = 0;
        List<EmbedJob> queuedEmbeds = new ArrayList<>();
        RunJob activeRun = null;
        List<RunJob> queuedRuns = new ArrayList<>();
        EmbedJob activeEmbed = null;
        synchronized (lock) {
            for (int i = embedQueue.size() - 1; i >= 0; i--) {
                EmbedJob job = embedQueue.get(i);
                if (!job.taskId.equals(taskId)) {
                    continue;
                }
                embedQueue.remove(i);
                job.cancelled = true;
                job.deleted = deleted;
                queuedEmbeds.add(job);
            }
            if (embedActive != null && embedActive.taskId.equals(taskId)) {
                embedActive.cancelled = true;
                embedActive.deleted = deleted;
                activeEmbed = embedActive;
            }
            for (int i = runQueue.size() - 1; i >= 0; i--) {
                RunJob job = runQueue.get(i);
                if (!job.taskId.equals(taskId)) {
                    continue;
                }
                runQueue.remove(i);
                job.cancelled = true;
                job.deleted = deleted;
                queuedRuns.add(job);
            }
            if (runActive != null && runActive.taskId.equals(taskId)) {
                runActive.cancelled = true;
                runActive.deleted = deleted;
                activeRun = runActive;
            }
        }
        for (EmbedJob job : queuedEmbeds) {
            if (!deleted) {
                markEmbedCancelled(job);
            }
            if (EmbedJob.KIND_TASK.equals(job.kind)) {
                embeddingCancelled = true;
            } else {
                testsets++;
            }
        }
        if (activeEmbed != null) {
            if (EmbedJob.KIND_TASK.equals(activeEmbed.kind)) {
                embeddingCancelled = true;
            } else {
                testsets++;
            }
        }
        for (RunJob job : queuedRuns) {
            if (!deleted) {
                markRunCancelled(job);
            }
            runs++;
        }
        if (activeRun != null) {
            VectorQaWorkerLauncher.Run child = activeRun.child;
            if (child != null) {
                child.terminate();
            }
            runs++;
        }
        return new CancelResult(embeddingCancelled, testsets, runs);
    }

    /** {@code markEmbedCancelled(job)}（{:522}）。 */
    void markEmbedCancelled(EmbedJob job) {
        if (EmbedJob.KIND_TASK.equals(job.kind)) {
            updateTask(job.taskId, task -> {
                task.put("status", "failed");
                ObjectNode error = Json.obj();
                error.put("code", VectorQaException.CODE_CANCELLED);
                error.put("message", VectorQaException.MSG_CANCELLED);
                task.set("error", error);
                ObjectNode merged = task.get("embedding") instanceof ObjectNode object
                        ? object.deepCopy() : Json.obj();
                merged.put("finishedAt", store.nowIso());
                merged.put("error", VectorQaException.MSG_CANCELLED);
                task.set("embedding", merged);
            });
        } else {
            updateTestset(job.taskId, job.tsId, summary -> {
                summary.put("status", "failed");
                summary.put("error", VectorQaException.MSG_CANCELLED);
                summary.put("errorCode", VectorQaException.CODE_CANCELLED);
            });
        }
    }

    /** {@code markRunCancelled(job)}（{:534}）。 */
    void markRunCancelled(RunJob job) {
        Path file = VectorQaStore.runFile(store.taskDir(job.taskId), job.runId);
        JsonNode read = store.readJsonSafe(file);
        if (!(read instanceof ObjectNode run)) {
            return;
        }
        run.put("status", "cancelled");
        run.put("error", VectorQaException.MSG_CANCELLED);
        run.put("finishedAt", store.nowIso());
        store.writeJsonAtomic(file, run);
        syncRun(job.taskId, run);
    }

    /**
     * {@code deleteTaskFully(taskId)}（{:589}）：先取消（停后续批次、结束子进程并<b>等它退出</b>），
     * 再删整个任务目录。SIGTERM 之后 {@value VectorQaWorkerLauncher#KILL_WAIT_MILLIS} ms 没退
     * 就升级 SIGKILL，再等这么久。
     */
    public void deleteTaskFully(String taskId) {
        deleting.add(taskId);
        try {
            RunJob active;
            synchronized (lock) {
                active = runActive != null && runActive.taskId.equals(taskId) ? runActive : null;
            }
            cancelTaskWork(taskId, true);
            if (active != null && !active.finished) {
                await(active.exited, KILL_WAIT_MILLIS);
                VectorQaWorkerLauncher.Run child = active.child;
                if (!active.finished && child != null) {
                    child.destroy();
                    await(active.exited, KILL_WAIT_MILLIS);
                }
            }
            store.deleteTask(taskId);
        } finally {
            deleting.remove(taskId);
        }
    }

    /**
     * 关停面：取消<b>所有</b>在跑与排队的作业（{@code docs/05-vector-qa-migration-plan.md} §4.4
     * 「父死子亡」的<b>父进程那一半</b>，批次 V8b）。
     *
     * <p>Node 侧<b>没有对位物</b>：Node 的父进程一死，fork 出来的计算子进程靠
     * {@code process.on('disconnect')} 自己退；Java 的 fork 子进程<b>不会</b>因为父 JVM 退出而消失
     * ⇒ 这一半必须由父进程主动补上（另一半是 worker 自己轮询父 PID，见
     * {@code com.graphbuilder.core.vectorqa.VectorQaWorkerMain} 的 {@code ParentRef}）。
     *
     * <p><b>三步，全部复用既有路径，不新造状态机</b>：
     * <ol>
     *   <li>按 {@code taskId} 逐个调 {@link #cancelTaskWork(String, boolean)}（{@code deleted=false}）：
     *       排队的作业<b>立刻</b>写终态（运行 → {@code cancelled}；向量化 → {@code failed} + 取消文案），
     *       活跃的运行只置标志、并发一发 SIGTERM；</li>
     *   <li>等活跃的运行 {@value #KILL_WAIT_MILLIS} ms；</li>
     *   <li>还没退就升级 SIGKILL，再等这么久——与 {@link #deleteTaskFully(String)} <b>同一套序列</b>，
     *       只是<b>不删目录</b>（关停不是删任务）。</li>
     * </ol>
     *
     * <p>⚠ 第 2、3 步的<b>等待是有意义的</b>：子进程一退，{@code pumpRuns} 里那个 waiter 线程就会跑
     * {@link #finalizeRun}，把 {@code cancelled} 终态<b>落到盘上</b>。不等的话 JVM 说退就退，
     * 盘上会停在 {@code status:"running"}，要等下次启动的 {@link #reconcileAll()} 才收敛
     * （这正是 V7 交付时留下的那条遗留）。
     *
     * <p>⚠ 判据一律挂在 {@code exited} <b>闩</b>上，<b>不能</b>挂 {@code finished} 标志
     * （与批次 V8 修掉的 {@code InProcessVectorQaWorker.alive()} 同一类竞态）：
     * {@code finishRun} 是<b>先</b>置 {@code finished = true}、<b>再</b>写终态、<b>最后</b>才落闩
     * ⇒ 子进程「一发 SIGTERM 就退」时，waiter 线程可能在 {@code cancelTaskWork} 返回之前就把标志置上，
     * 于是「看标志决定要不要等」会<b>整段跳过等待</b>，方法在终态落盘之前就返回。
     * {@link #deleteTaskFully(String)} 里那个同款写法照不到这个竞态，是因为它传的
     * {@code deleted=true} 让 {@link #finalizeRun} 一进来就 return（根本没有盘上终态要等）。
     *
     * <p>向量化作业<b>不需要</b>等：它跑在本进程的守护线程（{@code vector-qa-embed-*}）上，
     * 置了 {@code cancelled} 标志就会在下一个批次边界自己收尾，JVM 退出时随进程一起消失
     * ——没有「孤儿」可言，也没有 SIGKILL 可用。
     *
     * <p>⚠ <b>并发认领</b>（批次 V8f 的真机 bug）：{@link VectorQaMaintenance} 有<b>两条</b>关停路径
     * （JVM shutdown hook 与 Spring 的 {@code destroyMethod}），真机 {@code SIGTERM} 下它们
     * <b>同一毫秒并发</b>进来。而 {@link #cancelTaskWork(String, boolean)} 对<b>活跃</b>运行只置
     * {@code cancelled} 标志、<b>不清</b> {@code runActive}（清它是 waiter 线程在子进程退出之后的事）
     * ⇒ 两路<b>都</b>数到同一个作业、各返回 1、各打一行「已取消在跑/排队作业 1 个」，
     * 还各发一发 {@code terminate()}、各等一轮 {@value #KILL_WAIT_MILLIS} ms
     * （宿主机 §5.1 实测到的「同一毫秒两行、线程名分别是 tor-qa-shutdown 与 ionShutdownHook」就是这个）。
     * 所以这里在 {@code lock} 里给每个 job 打一次<b>认领标志</b>：认领到的才取消、才等、才计数，
     * 没认领到的<b>立刻返回 0</b>（于是调用方 {@code cancelled > 0} 那个判定让日志只打一行）。
     *
     * <p>⚠ 这<b>不是</b>「只取消一次」的一次性闸门，所以<b>没有</b>闸门那个洞：认领挂在
     * <b>job 对象</b>上、不挂在方法上 ⇒ 两路之间<b>新排进来</b>的作业是新的 job、标志天然是
     * {@code false}，后到的那一路照样会认领并取消它；{@code stop()} → {@code start()} 之后
     * 再起的新作业同理。唯一还会双计数的窄口是「<b>同一个</b> {@code taskId} 在两路之间又排进一个
     * <b>新</b>作业」——那时确实又多取消了一个作业，多打一行是<b>据实</b>的。
     *
     * <p>⚠ 认领只在<b>半途抛异常</b>时回滚（{@link #releaseClaims}）：认领了却没真取消 ⇒
     * 得把机会还给另一路，否则双保险就少了一重。
     *
     * <p>⚠ 认领与取消在<b>同一次持锁</b>里做完（批次 V8g）：取消对 {@code pumpRuns()} 必须是
     * <b>原子</b>的，否则「取消活跃运行 → waiter 清 {@code runActive} → 队列把下一条提起来并启动」
     * 会插进两轮 {@link #cancelTaskWork(String, boolean)} 之间 ⇒ 关停期间白起一个子进程，
     * 而它在 {@code job.child} 赋值前被看到时连一发 {@code terminate()} 都收不到
     * ⇒ 盘上那条运行停在 {@code queued}。Node 单线程天然原子，Java 得自己拿锁补上。
     *
     * @return 被取消的作业数（向量化 + 运行，排队与活跃都算）；供关停日志与测试断言。
     *         <b>没认领到任何 job 时返回 0</b>（并发的第二路就是这个）
     */
    public int cancelAllInFlight() {
        List<EmbedJob> claimedEmbeds = new ArrayList<>();
        List<RunJob> claimedRuns = new ArrayList<>();
        RunJob active = null;
        int cancelled = 0;
        try {
            // ⚠ 认领与取消必须在**同一次持锁**里做完（批次 V8g 的真机 flake）：取消活跃运行会让
            // waiter 线程走 finishRun → runActive = null → pumpRuns()，于是**排队那条被提起来、
            // 还真启动了子进程**；而按 taskId 逐个取消的第二轮若恰好在 job.child 还没赋值那一刻
            // 看到它 ⇒ 一发 terminate 都发不出去 ⇒ 关停期间白起一个子进程（真机上就是孤儿，
            // 只能靠 worker 的父 PID 看门狗自退），盘上那条运行则**永远停在 queued**
            // （要等下次启动的 StartupReconciler 收敛成 interrupted）。
            // 持锁做完 ⇒ waiter 卡在 finishRun 的 synchronized(lock) 上，pumpRuns 只会看到**已清空**的队列。
            // ⚠ lock 可重入（cancelTaskWork 自己也要它），且这一段里没有任何「等闩 / 等子进程」的动作
            // ⇒ 不会自锁；真要等子进程退出的那一段（下面的 await）**刻意留在锁外**。
            synchronized (lock) {
                for (EmbedJob job : allEmbedJobs()) {
                    if (!job.shutdownClaimed) {
                        job.shutdownClaimed = true;
                        claimedEmbeds.add(job);
                    }
                }
                for (RunJob job : allRunJobs()) {
                    if (!job.shutdownClaimed) {
                        job.shutdownClaimed = true;
                        claimedRuns.add(job);
                        if (job == runActive) {
                            // 只等**本轮真认领到**的那个活跃运行：没认领到就不等，交给认领到的那一路
                            active = job;
                        }
                    }
                }
                Set<String> taskIds = new LinkedHashSet<>();
                for (EmbedJob job : claimedEmbeds) {
                    taskIds.add(job.taskId);
                }
                for (RunJob job : claimedRuns) {
                    taskIds.add(job.taskId);
                }
                for (String taskId : taskIds) {
                    CancelResult result = cancelTaskWork(taskId, false);
                    cancelled += (result.embedding() ? 1 : 0) + result.testsets() + result.runs();
                }
            }
        } catch (RuntimeException error) {
            releaseClaims(claimedEmbeds, claimedRuns);
            throw error;
        }
        if (active != null && !await(active.exited, KILL_WAIT_MILLIS)) {
            // 等不满就是「无视 SIGTERM」⇒ 升级 SIGKILL，再等一轮（同 deleteTaskFully）
            VectorQaWorkerLauncher.Run child = active.child;
            if (child != null) {
                child.destroy();
                await(active.exited, KILL_WAIT_MILLIS);
            }
        }
        return cancelled;
    }

    /**
     * 把这一路的「认领」还回去——<b>只</b>在 {@link #cancelAllInFlight()} 半途抛异常时用：
     * 认领了却没真取消 ⇒ 另一路（{@link VectorQaMaintenance} 的 hook / {@code destroyMethod}
     * 双保险）还得有机会收。⚠ 正常路径<b>不</b>回滚，所以它<b>不是</b>「只取消一次」的闸门；
     * 新排进来的作业是<b>新的 job 对象</b>、标志天然是 {@code false} ⇒ 照样会被后到那一路认领。
     */
    private void releaseClaims(List<EmbedJob> embeds, List<RunJob> runs) {
        synchronized (lock) {
            for (EmbedJob job : embeds) {
                job.shutdownClaimed = false;
            }
            for (RunJob job : runs) {
                job.shutdownClaimed = false;
            }
        }
    }

    // ── 过期清理（:606–:620）──

    /** {@code prune()}（{:606}）：删掉到期的任务目录，删了就打一行中文日志。 */
    public List<String> prune() {
        try {
            List<String> removed = store.pruneExpiredTasks(store.now(), this::isBusy);
            if (!removed.isEmpty()) {
                logSink.info("[vector-qa] 已清理过期任务 " + removed.size() + " 个："
                        + String.join(", ", removed));
            }
            return removed;
        } catch (RuntimeException error) {
            logSink.error("[vector-qa] 过期清理失败 " + VectorQaLogSink.stackTraceOf(error));
            return List.of();
        }
    }

    /** {@code startVectorQaMaintenance} 的前半（恢复状态 + 一次清理）；定时器在 {@code VectorQaMaintenance}。 */
    public void reconcileAll() {
        for (String id : store.listTaskIds()) {
            try {
                reconcileTask(store.readTask(id));
            } catch (RuntimeException error) {
                logSink.error("[vector-qa] 恢复任务状态失败 " + id + ": " + error.getMessage());
            }
        }
        prune();
    }

    /** 对拍用：等两个队列都空（{@code rtSettle}）。{@code true} = 排空了。 */
    public boolean awaitIdle(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            ObjectNode state = state();
            if (!state.path("embedActive").asBoolean() && state.path("embedQueue").asInt() == 0
                    && !state.path("runActive").asBoolean() && state.path("runQueue").asInt() == 0) {
                return true;
            }
            try {
                Thread.sleep(2L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** {@code GET /tasks/:id} 与 {@code GET …/runs/:runId} 都要读运行文件。 */
    public JsonNode readRunFile(String taskId, String runId) {
        return store.readJsonSafe(VectorQaStore.runFile(store.taskDir(taskId), runId));
    }

    /** {@code loadRun}：子 ID 合法且不是 {@code ts-} 前缀才读文件。 */
    public JsonNode loadRunFile(String taskId, String runId) {
        boolean valid = VectorQaIds.validSubId(runId) && !runId.startsWith("ts-");
        return valid ? readRunFile(taskId, runId) : null;
    }

    /** {@code GET /tasks/:id/matrix} 要的文件大小；不存在时 {@code null}。 */
    public Long matrixSize(String taskId) {
        Path file = VectorQaStore.matrixFile(store.taskDir(taskId));
        try {
            return Files.size(file);
        } catch (java.io.IOException error) {
            return null;
        }
    }

    public Path matrixFile(String taskId) {
        return VectorQaStore.matrixFile(store.taskDir(taskId));
    }

    // ── 小工具 ──

    private static boolean await(CountDownLatch latch, long millis) {
        try {
            return latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean eq(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String text(JsonNode value) {
        return value == null || value.isNull() ? null : value.asText();
    }
}
