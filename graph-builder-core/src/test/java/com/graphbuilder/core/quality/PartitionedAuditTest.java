package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.graphbuilder.core.quality.GraphAuditGolden.assertSegment;
import static com.graphbuilder.core.quality.GraphAuditGolden.chain;
import static com.graphbuilder.core.quality.GraphAuditGolden.edge;
import static com.graphbuilder.core.quality.GraphAuditGolden.multiBatchDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.plainDoc;
import static com.graphbuilder.core.quality.GraphAuditGolden.template;
import static com.graphbuilder.core.quality.GraphAuditGolden.wideDoc;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * L 段对拍：{@code runPartitionedAudit} 的编排（23 例）。
 *
 * <p>这一段没有「录制回放」，而是把两个非确定性来源逐个换成确定性等价物：
 * <ul>
 *   <li><b>模型</b>换成脚本化桩，按 prompt 内容派发（分批 prompt 认
 *       {@code 本提示是第 X/Y 批。}，全局 prompt 认 {@code 只做跨批一致性汇总审查}），
 *       于是回复与并发次序无关；</li>
 *   <li><b>退避</b>换成注入式 {@link PartitionedAudit.Sleeper}，「重试几次、每次睡多久」
 *       变成可比对的数组（生成器那边是把 {@code global.setTimeout} 换成「记下 ms 后立即触发」）。</li>
 * </ul>
 *
 * <p>并发方面：worker 之间的 {@code onBatch} 触发次序在 Node 里依赖微任务调度，golden 一律
 * <b>按 batchNo 排序后</b>记录；而 {@code onProgress} 的 {@code (done, total, step)} 三元组是
 * <b>完全确定</b>的——{@code completed++} 与字符串拼接之间没有 {@code await}，序号只会 1..total 递增，
 * 恒为 {@code [[0,N,'分批并行审查中'], [1,N,'已完成 1/N 批'], …, [N,N,'跨批一致性汇总中']]}，
 * 且最后一条在 global 调用<b>之后</b>发出（{@code progressSequenceConcurrencyOne} 与
 * {@code …Four} 逐字相同，就是这个意思）。Java 侧注入 {@code Runnable::run} 同步执行器复现同一序列，
 * 前提是「分批并行审查中」必须在<b>提交任务之前</b>发出。
 *
 * <p>钉得最紧的三条业务口径：
 * <ul>
 *   <li>{@code llm} 三态：全批 + 全局都成功才是 {@code ok}；有任何一路成功是 {@code partial}；
 *       全败时给出<b>第一条失败原因</b>（模型不可用于是 {@code 未配置 LLM API Key}）；</li>
 *   <li>批次重试<b>既重试抛错也重试解析失败</b>（{@code parse_error}），
 *       而全局那一路的 {@code callWithRetry} <b>只重试抛错</b>，解析失败直接记 {@code parse_error}；</li>
 *   <li>{@code nodes} 为空时<b>跳过全局汇总</b>（哪怕有边），零批零调用，端点仍返回
 *       {@code coverage:'batched'} 与 {@code llm:'ok'}。</li>
 * </ul>
 */
@DisplayName("分治编排：重试与退避序列 / 进度回调确定性 / llm 三态 / 跨批合并上限")
class PartitionedAuditTest {

    private static final String SECTION = "orchestrate";

    /** 生成器的 {@code batchNoOf}：从批头认批号，全局 prompt 认不出来（返回 null）。 */
    private static final Pattern BATCH_NO = Pattern.compile("本提示是第 (\\d+)/(\\d+) 批。");

    private static final String GLOBAL_MARKER = "只做跨批一致性汇总审查";

    @AfterAll
    static void guardSection() {
        GraphAuditGolden.assertSectionSize(SECTION);
        GraphAuditGolden.assertSectionCovered(SECTION);
    }

    /** 脚本化模型：{@code (prompt, 本次是第几次调用, 批号或 null) → 回复文本}，抛异常表示传输失败。 */
    private interface Plan {
        String call(String prompt, int callIndex, Integer batchNo);
    }

    /** 生成器的 {@code knobs}。 */
    private static final class Knobs {

        private Integer concurrency;
        private Integer retries;
        private GraphAudit.ContentIndex contentIndex;
        private boolean progressThrows;
        private boolean batchThrows;

        Knobs concurrency(int value) {
            this.concurrency = value;
            return this;
        }

        Knobs retries(int value) {
            this.retries = value;
            return this;
        }

        Knobs contentIndex(GraphAudit.ContentIndex value) {
            this.contentIndex = value;
            return this;
        }

        Knobs progressThrows(boolean value) {
            this.progressThrows = value;
            return this;
        }

        Knobs batchThrows(boolean value) {
            this.batchThrows = value;
            return this;
        }
    }

    private static Integer batchNoOf(String prompt) {
        Matcher matcher = BATCH_NO.matcher(prompt);
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    private static boolean isGlobalPrompt(String prompt) {
        return prompt.contains(GLOBAL_MARKER);
    }

    /** 生成器的 {@code finding(o)}：L 段只用到低危 other 与个别高危条目。 */
    private static ObjectNode finding(String severity, String category, List<String> nodeIds, String issue) {
        ObjectNode result = Json.obj();
        result.put("severity", severity);
        result.put("category", category);
        result.set("node_ids", GraphAuditGolden.textArray(nodeIds));
        result.set("edge_ids", Json.arr());
        result.put("issue", issue);
        result.put("suggestion", "s");
        return result;
    }

    private static ObjectNode plainFinding(String issue) {
        return finding("low", "other", List.of(), issue);
    }

    private static String replyFindings(JsonNode... findings) {
        // (Object[]) 显式转换：array 的形参是 Object...，直接传 JsonNode[] 会触发 non-varargs 编译告警
        return Json.stringify(GraphAuditGolden.array((Object[]) findings));
    }

    private static String ok() {
        return replyFindings(plainFinding("批内发现"));
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    /**
     * 跑一次分治审查并把「可确定的部分」全记下来，逐字对拍 golden。
     *
     * <p>{@code executor} 注入 {@code Runnable::run}：批与批之间严格顺序执行，于是
     * {@code callKinds} / {@code progress} / {@code sleeps} 三个序列都与 Node 的并发结果一致
     * （Node 侧 {@code kinds.push} 发生在 {@code await} 之前，注册序即调用序）。
     */
    private void run(String name, JsonNode document, Plan plan, Knobs knobs) {
        List<String> kinds = new ArrayList<>();
        List<Long> sleeps = new ArrayList<>();
        List<JsonNode> progress = new ArrayList<>();
        List<ObjectNode> batches = new ArrayList<>();

        PartitionedAudit.LlmCall callLlm = prompt -> {
            int index = kinds.size();
            Integer batchNo = batchNoOf(prompt);
            kinds.add(isGlobalPrompt(prompt) ? "global" : "batch:" + batchNo);
            return plan.call(prompt, index, batchNo);
        };
        PartitionedAudit.Options.Builder builder = PartitionedAudit.Options.builder()
                .sleeper(sleeps::add)
                .executor(Runnable::run)
                .onProgress(knobs.progressThrows
                        ? (done, total, step) -> {
                            throw new IllegalStateException("progress boom");
                        }
                        : (done, total, step) -> {
                            ArrayNode entry = Json.arr();
                            entry.add(done);
                            entry.add(total);
                            entry.add(step);
                            progress.add(entry);
                        })
                .onBatch(knobs.batchThrows
                        ? event -> {
                            throw new IllegalStateException("batch boom");
                        }
                        : event -> {
                            ObjectNode entry = Json.obj();
                            entry.put("batchNo", event.batchNo());
                            entry.put("batchTotal", event.batchTotal());
                            entry.put("ok", event.ok());
                            // Node 侧成功时 error 是 undefined，生成器折成 null（键仍在）
                            if (event.error() == null) {
                                entry.putNull("error");
                            } else {
                                entry.put("error", event.error());
                            }
                            entry.set("findings", event.findings());
                            batches.add(entry);
                        });
        if (knobs.concurrency != null) {
            builder.concurrency(knobs.concurrency);
        }
        if (knobs.retries != null) {
            builder.retries(knobs.retries);
        }
        if (knobs.contentIndex != null) {
            builder.contentIndex(knobs.contentIndex);
        }

        ObjectNode result = PartitionedAudit.run(document, template(), GraphAuditGolden.assetRulesFull(),
                callLlm, builder.build());

        // onBatch 的触发次序依赖调度，golden 一律按 batchNo 排序后记录
        batches.sort(Comparator.comparingInt(item -> item.get("batchNo").asInt()));

        ObjectNode record = Json.obj();
        record.put("llm", result.get("llm").asText());
        record.set("resultKeys", GraphAuditGolden.textArray(keysOf(result)));
        record.set("statsKeys", GraphAuditGolden.textArray(keysOf(result.get("stats"))));
        record.set("batchDetailKeys",
                GraphAuditGolden.textArray(keysOf(result.get("stats").get("batchDetail"))));
        record.set("stats", result.get("stats"));
        List<String> deterministicCategories = new ArrayList<>();
        result.get("deterministic").forEach(item -> deterministicCategories.add(item.get("category").asText()));
        record.set("deterministicCategories", GraphAuditGolden.textArray(deterministicCategories));
        record.set("merged", result.get("semantic"));
        ArrayNode progressArray = Json.arr();
        progress.forEach(progressArray::add);
        record.set("progress", progressArray);
        ArrayNode batchArray = Json.arr();
        batches.forEach(batchArray::add);
        record.set("batches", batchArray);
        ArrayNode sleepArray = Json.arr();
        sleeps.forEach(sleepArray::add);
        record.set("sleeps", sleepArray);
        record.set("callKinds", GraphAuditGolden.textArray(kinds));
        assertSegment(SECTION, name, Json.stringify(record));
    }

    /** 「一直成功」的模型。 */
    private static final Plan ALWAYS_OK = (prompt, index, batchNo) -> ok();

    @Test
    @DisplayName("全批成功：llm=ok，进度序列 0..N 后接「跨批一致性汇总中」")
    void allOk() {
        run("allBatchesOk", multiBatchDoc(20, 15), ALWAYS_OK, new Knobs().concurrency(2));
        run("singleBatchOk", chain(20), ALWAYS_OK, new Knobs());
    }

    @Test
    @DisplayName("批次重试：抛错与解析失败都重试，退避 1200/2400 逐次记入 sleeps")
    void batchRetries() {
        run("retryAfterThrowThenOk", multiBatchDoc(20, 15), (prompt, index, batchNo) -> {
            if (!isGlobalPrompt(prompt) && Integer.valueOf(1).equals(batchNo) && index == 0) {
                throw new IllegalStateException("网络抖动");
            }
            return ok();
        }, new Knobs().concurrency(1).retries(2));
        run("parseErrorRetriedThenFails", multiBatchDoc(20, 15), (prompt, index, batchNo) ->
                Integer.valueOf(1).equals(batchNo) ? "模型这一轮什么都没说" : ok(),
                new Knobs().concurrency(1).retries(2));
        run("retriesZeroNoBackoff", multiBatchDoc(20), (prompt, index, batchNo) -> {
            throw new IllegalStateException("一次就死");
        }, new Knobs().retries(0));
        run("defaultRetriesTwoBackoff", multiBatchDoc(20), (prompt, index, batchNo) -> {
            throw new IllegalStateException("一直死");
        }, new Knobs());
    }

    @Test
    @DisplayName("全败与部分失败：llm 落第一条失败原因；有一路成功则是 partial")
    void failures() {
        run("allBatchesThrowAndGlobalThrows", multiBatchDoc(20, 15), (prompt, index, batchNo) -> {
            throw new IllegalStateException("全线故障");
        }, new Knobs().concurrency(2).retries(0));
        run("partialFailure", multiBatchDoc(20, 15), (prompt, index, batchNo) -> {
            if (!isGlobalPrompt(prompt) && Integer.valueOf(2).equals(batchNo)) {
                throw new IllegalStateException("第二批挂了");
            }
            return ok();
        }, new Knobs().concurrency(2).retries(0));
    }

    @Test
    @DisplayName("全局那一路：解析失败不重试（直接 parse_error），抛错才退避重试")
    void globalPass() {
        run("globalParseError", multiBatchDoc(20, 15),
                (prompt, index, batchNo) -> isGlobalPrompt(prompt) ? "不是 JSON" : ok(),
                new Knobs().concurrency(2).retries(1));
        run("globalThrows", multiBatchDoc(20, 15), (prompt, index, batchNo) -> {
            if (isGlobalPrompt(prompt)) {
                throw new IllegalStateException("全局那一路挂了");
            }
            return ok();
        }, new Knobs().concurrency(2).retries(0));
        run("globalRetryBackoff", multiBatchDoc(20, 15), (prompt, index, batchNo) -> {
            if (isGlobalPrompt(prompt)) {
                if (index == 2) {
                    throw new IllegalStateException("第一次全局失败");
                }
                return replyFindings(finding("high", "other", List.of(), "全局发现"));
            }
            return ok();
        }, new Knobs().concurrency(2).retries(2));
    }

    @Test
    @DisplayName("nodes 为空即跳过全局汇总（有边也不跑）：零批零调用，llm 仍是 ok")
    void emptyNodesSkipGlobal() {
        run("emptyNodesSkipsGlobal", plainDoc(GraphAuditGolden.nodes()), ALWAYS_OK, new Knobs());
        run("emptyNodesWithEdgesStillSkipsGlobal",
                plainDoc(GraphAuditGolden.nodes(), GraphAuditGolden.array(edge("e1", "a", "b"))),
                ALWAYS_OK, new Knobs());
    }

    @Test
    @DisplayName("跨批合并：同样的发现只留一条；总量受 maxFindings=60 截断")
    void mergeAcrossBatches() {
        run("crossBatchDedup", multiBatchDoc(20, 15), (prompt, index, batchNo) -> replyFindings(
                finding("high", "semantic_overlap", List.of("n0", "n1"), "同一处语义重叠")),
                new Knobs().concurrency(2));
        run("mergeCapSixty", multiBatchDoc(20, 15, 12, 10, 9), (prompt, index, batchNo) -> {
            int base = isGlobalPrompt(prompt) ? 900 : index * 100;
            List<JsonNode> findings = new ArrayList<>();
            for (int offset = 0; offset < 15; offset += 1) {
                findings.add(plainFinding(
                        "发现编号" + String.format("%04d", base + offset) + "的一段足够长的独立问题描述"));
            }
            return replyFindings(findings.toArray(new JsonNode[0]));
        }, new Knobs().concurrency(3));
    }

    @Test
    @DisplayName("进度序列与并发度无关；concurrency=0 回落 4、超过批数则按批数起线程")
    void progressAndConcurrency() {
        run("progressSequenceConcurrencyOne", multiBatchDoc(20, 15, 12), ALWAYS_OK, new Knobs().concurrency(1));
        run("progressSequenceConcurrencyFour", multiBatchDoc(20, 15, 12), ALWAYS_OK, new Knobs().concurrency(4));
        run("concurrencyZeroFallsBackToFour", multiBatchDoc(20, 15, 12), ALWAYS_OK, new Knobs().concurrency(0));
        run("concurrencyLargerThanTotal", multiBatchDoc(20, 15), ALWAYS_OK, new Knobs().concurrency(9));
    }

    @Test
    @DisplayName("两个回调抛异常都被吞掉：进度推送失败不该让整轮审查作废")
    void callbacksThrow() {
        run("callbacksThrow", multiBatchDoc(20, 15), ALWAYS_OK,
                new Knobs().concurrency(2).progressThrows(true).batchThrows(true));
    }

    @Test
    @DisplayName("调用方已建好的内容索引全批复用；围栏回复照样解析；大图分批仍能跑完")
    void reuseAndShapes() {
        JsonNode sharedDoc = multiBatchDoc(20, 15);
        run("explicitContentIndexReused", sharedDoc, ALWAYS_OK,
                new Knobs().concurrency(2).contentIndex(GraphAudit.buildContentIndex(sharedDoc)));
        run("fencedBatchReplies", multiBatchDoc(20, 15), (prompt, index, batchNo) ->
                "```json\n" + replyFindings(plainFinding(isGlobalPrompt(prompt) ? "全局" : "批内")) + "\n```",
                new Knobs().concurrency(2));
        run("largeGraphPartitioning", wideDoc(GraphAudit.EDGE_CAP + 1), ALWAYS_OK, new Knobs().concurrency(2));
    }

    @Test
    @DisplayName("批号是从 prompt 文本里认出来的：这行文案本身就是分治编排的契约")
    void batchHeaderIsTheDispatchKey() {
        List<String> kinds = new ArrayList<>();
        PartitionedAudit.run(multiBatchDoc(20, 15), template(), GraphAuditGolden.assetRulesFull(), prompt -> {
            kinds.add(isGlobalPrompt(prompt) ? "global" : "batch:" + batchNoOf(prompt));
            return ok();
        }, PartitionedAudit.Options.builder().sleeper(millis -> {
        }).executor(Runnable::run).build());
        assertThat(kinds).containsExactly("batch:1", "batch:2", "global");
    }
}
