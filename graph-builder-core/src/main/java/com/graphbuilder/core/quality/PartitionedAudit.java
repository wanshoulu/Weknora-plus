package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 大图分治并行审查编排，对应 {@code tools/graph-audit.js:1039} 的 {@code runPartitionedAudit}：
 * 确定性检查（全图一次）→ 连通片分批 → 有界并发逐批调模型（传输失败与解析失败都重试）→
 * 全局跨批一致性审查 → 合并去重。
 *
 * <p><b>三处「不静默」是契约</b>：
 * <ul>
 *   <li>解析失败<b>不等于</b>无发现——批次记 {@code ok:false, error:"parse_error"}，
 *       并进 {@code stats.batchDetail.failedBatches}；</li>
 *   <li>部分批次失败时 {@code llm} 是 {@code "partial"} 而不是 {@code "ok"}；</li>
 *   <li>全部失败时 {@code llm} 是<b>第一个失败批次的错误串</b>（不是 {@code "unavailable"}），
 *       让前端能直接把原因贴给用户。</li>
 * </ul>
 *
 * <p><b>并发与可测性</b>：{@link Options#executor()} 与 {@link Options#sleeper()} 都可注入。
 * 生产路径自建一个 {@code min(concurrency, total)} 线程的池、退避走 {@link Thread#sleep}；
 * 对拍路径传 {@code Runnable::run}（同步顺序执行）与「记录毫秒数」的假 sleeper，
 * 于是退避序列变成可比对的数组。Node 侧的 {@code setTimeout(r, 1200 * (attempt + 1))}
 * 同样被 golden 生成器换成假定时器记成序列。
 *
 * <p><b>回调次序</b>：{@code onProgress} 的 {@code (done, total, step)} 三元组是确定的
 * ——Node 的 {@code completed++} 与字符串拼接之间没有 {@code await}，所以序号只会是 1..total 递增；
 * {@code onBatch} 的触发次序则依赖微任务调度，golden 一律按 batchNo 排序后记录。
 * 两个回调抛出的异常都被吞掉（进度推送失败不该让整轮审查作废）。
 */
public final class PartitionedAudit {

    /** 每次退避的基数毫秒：第 n 次重试前睡 {@code 1200 * n}。 */
    private static final long BACKOFF_BASE_MILLIS = 1200L;

    private PartitionedAudit() {
    }

    /** {@code callLLM(prompt) → String}，由调用方注入（无状态客户端可安全并发）。 */
    @FunctionalInterface
    public interface LlmCall {
        String call(String prompt);
    }

    /** 退避睡眠；对拍时换成「记录毫秒数」。 */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis);
    }

    /** SSE 进度推送：{@code onProgress(done, total, step)}。 */
    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(int done, int total, String step);
    }

    /** 逐批完成推送：{@code onBatch({batchNo, batchTotal, findings, ok, error})}。 */
    @FunctionalInterface
    public interface BatchListener {
        void onBatch(BatchEvent event);
    }

    /**
     * 单批结果。{@code error} 在成功时为 {@code null}（Node 侧是 {@code undefined}，
     * {@code JSON.stringify} 会把这个键丢掉）。
     */
    public record BatchEvent(int batchNo, int batchTotal, JsonNode findings, boolean ok, String error) {

        public ObjectNode toJson() {
            ObjectNode result = Json.obj();
            result.put("batchNo", batchNo);
            result.put("batchTotal", batchTotal);
            result.set("findings", findings);
            result.put("ok", ok);
            if (error != null) {
                result.put("error", error);
            }
            return result;
        }
    }

    /** {@code runPartitionedAudit} 的 opts。 */
    public record Options(Integer concurrency, Integer retries, GraphAudit.ContentIndex contentIndex,
                          JsonNode model, ProgressListener onProgress, BatchListener onBatch,
                          Sleeper sleeper, Executor executor) {

        public static Builder builder() {
            return new Builder();
        }

        public static Options defaults() {
            return builder().build();
        }

        public static final class Builder {

            private Integer concurrency;
            private Integer retries;
            private GraphAudit.ContentIndex contentIndex;
            private JsonNode model;
            private ProgressListener onProgress;
            private BatchListener onBatch;
            private Sleeper sleeper;
            private Executor executor;

            public Builder concurrency(int value) {
                this.concurrency = value;
                return this;
            }

            public Builder retries(int value) {
                this.retries = value;
                return this;
            }

            public Builder contentIndex(GraphAudit.ContentIndex value) {
                this.contentIndex = value;
                return this;
            }

            public Builder model(JsonNode value) {
                this.model = value;
                return this;
            }

            public Builder onProgress(ProgressListener value) {
                this.onProgress = value;
                return this;
            }

            public Builder onBatch(BatchListener value) {
                this.onBatch = value;
                return this;
            }

            public Builder sleeper(Sleeper value) {
                this.sleeper = value;
                return this;
            }

            public Builder executor(Executor value) {
                this.executor = value;
                return this;
            }

            public Options build() {
                return new Options(concurrency, retries, contentIndex, model,
                        onProgress, onBatch, sleeper, executor);
            }
        }
    }

    /**
     * @return {@code {deterministic, semantic, stats, llm}}；{@code llm} 是
     *         {@code "ok"} / {@code "partial"} / 错误串
     */
    public static ObjectNode run(JsonNode document, JsonNode template, JsonNode assetRules,
                                 LlmCall callLlm, Options options) {
        Options opts = options == null ? Options.defaults() : options;
        int concurrency = Math.max(1, opts.concurrency() == null || opts.concurrency() == 0
                ? GraphAudit.AUDIT_CONCURRENCY : opts.concurrency());
        int retries = opts.retries() == null ? 2 : opts.retries();
        Sleeper sleeper = opts.sleeper() == null ? PartitionedAudit::threadSleep : opts.sleeper();
        List<JsonNode> nodes = GraphAudit.nodesOf(document);
        List<JsonNode> edges = GraphAudit.edgesOf(document);
        // 内容索引建一次全批复用：逐批重建会重复反推源表
        GraphAudit.ContentIndex index = opts.contentIndex() != null
                ? opts.contentIndex()
                : GraphAudit.buildContentIndex(document, opts.model());
        ArrayNode deterministic =
                GraphAudit.deterministicAudit(document, template, GraphAudit.AuditOptions.withContentIndex(index));
        List<String> preamble = AuditPrompt.auditPreambleLines(template, assetRules, deterministic);
        List<String> focus = AuditPrompt.auditFocusLines();
        List<AuditPartition.Partition> parts = AuditPartition.partitionGraph(document);
        int total = parts.size();
        List<ObjectNode> results = new ArrayList<>();
        for (int slot = 0; slot < total; slot += 1) {
            results.add(null);
        }
        AtomicInteger completed = new AtomicInteger();

        if (total > 0) {
            reportProgress(opts, completed.get(), total, "分批并行审查中");
        }
        Executor executor = opts.executor();
        ExecutorService owned = null;
        if (executor == null && total > 0) {
            owned = Executors.newFixedThreadPool(Math.max(1, Math.min(concurrency, total)));
            executor = owned;
        }
        try {
            if (executor != null) {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int slot = 0; slot < total; slot += 1) {
                    final int batch = slot;
                    futures.add(CompletableFuture.runAsync(() -> auditOneBatch(batch, total, parts.get(batch),
                            preamble, focus, nodes.size(), edges.size(), index, callLlm, retries, sleeper,
                            opts, results, completed), executor));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            }
        } finally {
            if (owned != null) {
                owned.shutdown();
            }
        }

        // 汇总层：跨批一致性单独一次审查（全图节点清单）
        ObjectNode globalResult = globalResult(Json.arr(), true, "");
        if (!nodes.isEmpty()) {
            try {
                ArrayNode parsed = GraphAudit.parseAuditResponse(
                        callWithRetry(callLlm, AuditPrompt.buildGlobalAuditPrompt(document, null), retries, sleeper));
                globalResult = parsed != null
                        ? globalResult(parsed, true, "")
                        : globalResult(Json.arr(), false, "parse_error");
            } catch (RuntimeException error) {
                globalResult = globalResult(Json.arr(), false, messageOf(error));
            }
        }

        if (total > 0) {
            reportProgress(opts, completed.get(), total, "跨批一致性汇总中");
        }
        List<ArrayNode> groups = new ArrayList<>();
        for (ObjectNode result : results) {
            groups.add((ArrayNode) result.get("findings"));
        }
        groups.add((ArrayNode) globalResult.get("findings"));
        ArrayNode merged = GraphAudit.mergeAuditFindings(groups);

        int okBatches = 0;
        ArrayNode failedBatches = Json.arr();
        for (int slot = 0; slot < results.size(); slot += 1) {
            ObjectNode result = results.get(slot);
            if (result.get("ok").booleanValue()) {
                okBatches += 1;
                continue;
            }
            ObjectNode failure = Json.obj();
            failure.put("batch", slot + 1);
            failure.put("error", JsonValues.asText(result.get("error")));
            failedBatches.add(failure);
        }
        boolean globalOk = globalResult.get("ok").booleanValue();
        boolean anyOk = okBatches > 0 || globalOk;
        String llm;
        if (okBatches == total && globalOk) {
            llm = "ok";
        } else if (anyOk) {
            llm = "partial";
        } else if (failedBatches.size() > 0) {
            llm = failedBatches.get(0).get("error").asText();
        } else {
            String globalError = globalResult.get("error").asText();
            llm = globalError.isEmpty() ? "unavailable" : globalError;
        }

        ObjectNode stats = Json.obj();
        stats.put("nodes", nodes.size());
        stats.put("edges", edges.size());
        stats.put("deterministic", deterministic.size());
        // coverage 语义对齐前端：full=单次全量；batched=分批并行（全量覆盖，无采样盲区）
        stats.put("coverage", "batched");
        stats.put("auditedNodes", nodes.size());
        stats.put("auditedEdges", edges.size());
        stats.put("batches", total);
        ObjectNode batchDetail = Json.obj();
        batchDetail.put("ok", okBatches);
        batchDetail.put("failed", failedBatches.size());
        batchDetail.set("failedBatches", failedBatches);
        String globalPass = globalOk ? "ok" : globalResult.get("error").asText();
        batchDetail.put("globalPass", globalPass.isEmpty() ? "failed" : globalPass);
        stats.set("batchDetail", batchDetail);

        ObjectNode result = Json.obj();
        result.set("deterministic", deterministic);
        result.set("semantic", merged);
        result.set("stats", stats);
        result.put("llm", llm);
        return result;
    }

    /** 一批的完整生命周期：建 prompt → 重试循环 → 记结果 → onBatch → onProgress。 */
    private static void auditOneBatch(int batch, int total, AuditPartition.Partition partition,
                                      List<String> preamble, List<String> focus, int totalNodes, int totalEdges,
                                      GraphAudit.ContentIndex index, LlmCall callLlm, int retries, Sleeper sleeper,
                                      Options opts, List<ObjectNode> results, AtomicInteger completed) {
        String prompt = AuditPrompt.buildPartitionAuditPrompt(partition, preamble, focus,
                new AuditPrompt.BatchInfo(batch + 1, total, totalNodes, totalEdges, index));
        // 传输失败与输出解析失败都重试（模型非确定性，重试可恢复大多数 parse_error）
        boolean settled = false;
        String lastError = "";
        ArrayNode findings = Json.arr();
        for (int attempt = 0; attempt <= retries && !settled; attempt += 1) {
            try {
                ArrayNode parsed = GraphAudit.parseAuditResponse(callLlm.call(prompt));
                if (parsed != null) {
                    findings = parsed;
                    settled = true;
                    break;
                }
                lastError = "parse_error";
            } catch (RuntimeException error) {
                lastError = messageOf(error);
            }
            if (attempt < retries) {
                sleeper.sleep(BACKOFF_BASE_MILLIS * (attempt + 1));
            }
        }
        ObjectNode result = Json.obj();
        result.set("findings", findings);
        result.put("ok", settled);
        if (!settled) {
            result.put("error", lastError);
        }
        synchronized (results) {
            results.set(batch, result);
        }
        int done = completed.incrementAndGet();
        if (opts.onBatch() != null) {
            try {
                opts.onBatch().onBatch(new BatchEvent(batch + 1, total, findings, settled,
                        settled ? null : lastError));
            } catch (RuntimeException ignored) {
                // 回调异常不阻断审查
            }
        }
        reportProgress(opts, done, total, "已完成 " + done + "/" + total + " 批");
    }

    /** 全局那一路的重试<b>只针对抛错</b>：解析失败直接记 {@code parse_error}，不再重试。 */
    private static String callWithRetry(LlmCall callLlm, String prompt, int retries, Sleeper sleeper) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retries; attempt += 1) {
            try {
                return callLlm.call(prompt);
            } catch (RuntimeException error) {
                last = error;
                if (attempt < retries) {
                    sleeper.sleep(BACKOFF_BASE_MILLIS * (attempt + 1));
                }
            }
        }
        throw last;
    }

    private static void reportProgress(Options opts, int done, int total, String step) {
        if (opts.onProgress() == null) {
            return;
        }
        try {
            opts.onProgress().onProgress(done, total, step);
        } catch (RuntimeException ignored) {
            // 进度回调异常不阻断审查
        }
    }

    private static ObjectNode globalResult(JsonNode findings, boolean ok, String error) {
        ObjectNode result = Json.obj();
        result.set("findings", findings);
        result.put("ok", ok);
        result.put("error", error);
        return result;
    }

    /** {@code String((e && e.message) || e)}：message 为空串时回落到异常自身的字符串形式。 */
    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? String.valueOf(error) : message;
    }

    private static void threadSleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
