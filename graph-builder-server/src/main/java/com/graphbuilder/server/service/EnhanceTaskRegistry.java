package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

/**
 * 增强提议异步任务表（N07）：{@code POST /enhance/proposals?async} 立即返回 taskId，前端轮询结果。
 *
 * <p>移植自 {@code routes/org-graph.js} 的 {@code enhanceTasks} Map 与
 * {@code createEnhanceTask / finishEnhanceTask / failEnhanceTask / getEnhanceTask} 四个函数。
 * Node 侧是模块级单例 + 事件循环单线程，因此「读改」天然原子；Java 侧提议生成跑在后台线程、
 * 轮询跑在请求线程，全部方法都收在同一个监视器上，等价于 Node 的单线程语义。
 *
 * <p>三处与 Node 的实现差别都不改变可观察行为：
 * <ul>
 *   <li>Node 每次 {@code Date.now()} 都真的取一次时钟（taskId / createdAt / updatedAt 三次），
 *       Java 在一次调用内只取一次——毫秒级差值不参与任何判定；</li>
 *   <li>Node 用 {@code Map.forEach} 边遍历边 delete，Java 用 {@link Iterator#remove()}；</li>
 *   <li>Node 的进度回调直接改 task 字段，Java 走 {@link #recordProgress}（同样只在 running 时生效，
 *       同样顺带刷新 {@code updatedAt} 当心跳，避免长任务被 TTL 清掉）。</li>
 * </ul>
 *
 * <p>刻意不是 Spring bean：Node 侧也是模块级状态，生命周期跟着进程走。后台线程是 daemon，
 * 不会挡住 JVM 退出；测试可以注入直接执行的 {@link Executor} 与假时钟。
 */
public class EnhanceTaskRegistry {

    /** Node: {@code ENHANCE_TASK_TTL_MS}，超过这个时长没有心跳的任务视为过期。 */
    public static final long TASK_TTL_MILLIS = 30 * 60 * 1000L;

    /** Node: {@code (error && error.code) || 'ORG_GRAPH_ENHANCE_FAILED'}。 */
    private static final String FAILED_CODE = "ORG_GRAPH_ENHANCE_FAILED";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private final LongSupplier clock;
    private final Executor executor;

    public EnhanceTaskRegistry() {
        this(System::currentTimeMillis, defaultExecutor());
    }

    public EnhanceTaskRegistry(LongSupplier clock, Executor executor) {
        this.clock = clock;
        this.executor = executor;
    }

    private static Executor defaultExecutor() {
        return Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "org-graph-enhance");
            thread.setDaemon(true);
            return thread;
        });
    }

    // ── 生命周期 ──

    /** {@code createEnhanceTask(assetId)}：先清理过期任务，再登记一条 running。 */
    public synchronized String create(String assetId) {
        long now = clock.getAsLong();
        prune(now);
        Task task = new Task("ep-" + Long.toString(now, 36) + "-" + randomHex(3), assetId, now);
        task.progress = progress(1, "prepare", "正在准备质检与增强素材");
        tasks.put(task.taskId, task);
        return task.taskId;
    }

    /**
     * 提交后台执行：正常返回走 {@link #finish}，抛异常走 {@link #fail}。
     *
     * <p>对应 Node 的 {@code Promise.resolve().then(...).then(finish).catch(fail)}。
     * 这里捕获 {@link Throwable} 而不是 {@link Exception}，因为 Node 的 {@code .catch} 对
     * 任何拒绝原因都会兜住；漏掉 {@link Error} 会让任务永远停在 running，前端轮询到天荒地老。
     */
    public void submit(String taskId, Callable<ObjectNode> job) {
        executor.execute(() -> {
            try {
                finish(taskId, job.call());
            } catch (Throwable error) {
                fail(taskId, error);
            }
        });
    }

    /** {@code finishEnhanceTask(taskId, result)}：任务已不存在时静默返回（Node 同）。 */
    public synchronized void finish(String taskId, JsonNode result) {
        Task task = tasks.get(taskId);
        if (task == null) {
            return;
        }
        task.status = "done";
        task.result = result;
        task.progress = progress(100, "done", "增强提议生成完成");
        task.updatedAt = clock.getAsLong();
    }

    /** {@code failEnhanceTask(taskId, error)}：进度原样保留，只写 status 与 error。 */
    public synchronized void fail(String taskId, Throwable error) {
        Task task = tasks.get(taskId);
        if (task == null) {
            return;
        }
        task.status = "failed";
        ObjectNode failure = Json.obj();
        failure.put("code", error instanceof GraphBuilderException typed && typed.code() != null
                ? typed.code() : FAILED_CODE);
        failure.put("message", message(error));
        task.error = failure;
        task.updatedAt = clock.getAsLong();
    }

    /**
     * 进度回调（Node 里内联在路由的 {@code onProgress} 中）。
     *
     * <p>只在 running 时生效：任务已完成/失败后到达的进度必须被丢弃，否则前端会看到
     * 「done 但进度条停在 42%」。同时刷新 {@code updatedAt}，这就是长任务的心跳。
     */
    public synchronized void recordProgress(String taskId, ObjectNode progress) {
        Task task = tasks.get(taskId);
        if (task == null || !"running".equals(task.status)) {
            return;
        }
        task.progress = progress == null ? null : progress.deepCopy();
        task.updatedAt = clock.getAsLong();
    }

    /** 资产删除时清掉它的任务，避免删完之后轮询还能取到结果（Node 内联在 DELETE 分支里）。 */
    public synchronized int clearForAsset(String assetId) {
        int removed = 0;
        Iterator<Task> iterator = tasks.values().iterator();
        while (iterator.hasNext()) {
            Task task = iterator.next();
            if (task.assetId == null ? assetId == null : task.assetId.equals(assetId)) {
                iterator.remove();
                removed += 1;
            }
        }
        return removed;
    }

    // ── 查询 ──

    /**
     * {@code getEnhanceTask(taskId)} + 路由的响应体拼装，任务不存在（或已过期）返回 null。
     *
     * <p>响应键序照抄 Node：{@code taskId, status, assetId, elapsedMs, progress, result, error}。
     * {@code elapsedMs} 是「轮询时刻 - 创建时刻」，Node 在路由里现算，所以这里也在锁内取时钟。
     */
    public synchronized ObjectNode poll(String taskId) {
        long now = clock.getAsLong();
        prune(now);
        Task task = tasks.get(taskId);
        if (task == null) {
            return null;
        }
        ObjectNode body = Json.obj();
        body.put("taskId", task.taskId);
        body.put("status", task.status);
        body.put("assetId", task.assetId);
        body.put("elapsedMs", now - task.createdAt);
        if (task.progress == null) {
            body.putNull("progress");
        } else {
            body.set("progress", task.progress.deepCopy());
        }
        if (task.result == null) {
            body.putNull("result");
        } else {
            body.set("result", task.result.deepCopy());
        }
        if (task.error == null) {
            body.putNull("error");
        } else {
            body.set("error", task.error.deepCopy());
        }
        return body;
    }

    /** 当前在表里的任务数（含尚未过期的）；仅供测试与运维观测。 */
    public synchronized int size() {
        return tasks.size();
    }

    /** {@code pruneEnhanceTasks(now)}：严格大于 TTL 才算过期。 */
    private void prune(long now) {
        Iterator<Task> iterator = tasks.values().iterator();
        while (iterator.hasNext()) {
            if (now - iterator.next().updatedAt > TASK_TTL_MILLIS) {
                iterator.remove();
            }
        }
    }

    /**
     * Node: {@code (error && error.message) || String(error)}。
     *
     * <p>没有 message 的异常（例如裸抛的 {@code new IllegalStateException()}）在 JS 里会退化成
     * {@code String(error)}，也就是构造器名；Java 的 {@code toString()} 给的是「类全名」，
     * 形状一致但字符串不同。这是不可复现的差异——真实链路上抛出的都是带 message 的
     * {@link GraphBuilderException}，走不到这个分支。
     */
    private static String message(Throwable error) {
        if (error == null) {
            return "";
        }
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.toString() : message;
    }

    /** {@code {percent, phase, taskId: null, task: '', done: 0, total: 0, message}}。 */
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

    /** {@code crypto.randomBytes(3).toString('hex')}。 */
    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        StringBuilder hex = new StringBuilder(bytes * 2);
        for (byte item : buffer) {
            hex.append(Character.forDigit((item >> 4) & 0xF, 16)).append(Character.forDigit(item & 0xF, 16));
        }
        return hex.toString();
    }

    /** 任务记录。字段全部由外层监视器保护，不做自身的线程安全。 */
    private static final class Task {

        private final String taskId;
        private final String assetId;
        private final long createdAt;

        private String status = "running";
        private long updatedAt;
        private ObjectNode progress;
        private JsonNode result;
        private ObjectNode error;

        private Task(String taskId, String assetId, long createdAt) {
            this.taskId = taskId;
            this.assetId = assetId;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
        }
    }
}
