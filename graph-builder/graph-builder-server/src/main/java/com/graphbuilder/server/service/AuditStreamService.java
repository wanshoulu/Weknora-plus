package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.quality.AssetRules;
import com.graphbuilder.core.quality.AuditPrompt;
import com.graphbuilder.core.quality.GraphAudit;
import com.graphbuilder.core.quality.PartitionedAudit;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * SSE 流式审核，对应 Node 侧 {@code routes/org-graph.js:2367} 的 {@code handleAuditStream}
 * （批次 3E-2）。事件契约与前端 {@code streamAuditGraph} / {@code AuditStreamEvent} 对齐。
 *
 * <p><b>当前唯一的审核外壳</b>：确定性规则、内容索引、prompt 组装、
 * 分治编排、回包解析全部复用 {@link GraphAudit} / {@link AuditPrompt} / {@link PartitionedAudit}，
 * 这一层只负责把结果<b>切成事件序列推出去</b>。
 * 外壳约定一共五条：
 * <ul>
 *   <li><b>HTTP 状态码恒 200</b>：{@code res.writeHead(200, …)} 在校验之前就发出了，
 *       此后任何失败都只能靠事件表达，改不了状态码；</li>
 *   <li><b>校验顺序</b>：document 优先（asset → template → document）；</li>
 *   <li><b>缺 document 不抛异常</b>，而是推一个 {@code {type:"error"}} 事件后 {@code end()}；</li>
 *   <li><b>资产 / 模板失败 ⇒ 零事件断流</b>：{@code resolveAsset} 与 {@code loadTemplate} 都在
 *       {@code try} 之外，抛出后冒到 {@code routes/org-graph.js:2436} 的外层 {@code .catch}，
 *       那边只 {@code console.error} + {@code res.end()} ⇒ 客户端拿到 200 + 头 + <b>空 body</b>；</li>
 *   <li><b>模型不可用是 {@code warning} 事件而不是 502/503</b>，且两条路径的
 *       {@code warning} 与 {@code merged} 的<b>先后次序不同</b>（见下）。</li>
 * </ul>
 *
 * <p><b>事件序列即契约</b>（golden 逐帧比字节）：
 * <pre>
 * 小图  coverage=full   ：progress(0/1) → findings(batch 1) → merged → [warning] → done
 * 小图  模型抛错        ：progress(0/1) → warning → merged → done          ← warning 在 merged **之前**
 * 小图  回包解析失败    ：progress(0/1) → findings → merged → warning → done ← warning 在 merged **之后**
 * 大图  coverage=batched：progress(0/1) → [findings(batch 0)] → (progress | findings(batch n))* → merged → [warning] → done
 * </pre>
 * 两条 {@code warning} 的相对位置不一样不是笔误，是 Node 原文如此（小图的解析失败分支把
 * {@code warning} 写在 {@code merged} 之后，catch 分支写在之前），前端两种次序都要能吃。
 *
 * <p><b>fail-open，与 {@code /audit} 同族</b>：模型那一路挂了也要把确定性发现交出去，
 * 所以既不像 {@code /fill-gaps} 那样 503、也不像 {@code node-review} 那样 502。
 * 大图路径的失败细节走 {@code warning} 文案（{@code 部分批次审查失败：第N批(原因)、…}）。
 *
 * <p>{@code onBatch} 的门禁是 {@code r.ok && r.findings.length} ⇒ <b>空批不推帧</b>；
 * {@code findings(batch 0)} 的门禁是 {@code deterministic.length} ⇒ <b>零确定性发现时不推帧</b>。
 * 这两道门禁都是「有没有这一帧」的差别，前端按帧到达顺序渲染，多一帧空 findings 会闪一个空面板。
 */
@Service
public class AuditStreamService {

    /** Node 的 {@code createLogger('org-graph')}：流式审核是 org-graph 路由面的一部分。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    /** {@code buildContentIndex} 之后、分支之前推的那一帧（文案是 Node 原文，此时规则其实还没跑）。 */
    static final String STEP_START = "规则检查完成，启动语义审查…";
    static final String ERROR_NO_DOCUMENT = "缺少图谱文档";
    static final String WARNING_SEMANTIC_PARSE_FAILED = "AI 语义输出解析失败，本次结果不含语义发现";
    static final String WARNING_BATCH_PREFIX = "部分批次审查失败";
    static final String WARNING_BATCH_SUFFIX = "，结果仅含成功批次";
    static final String LLM_UNAVAILABLE_MESSAGE = "未配置 LLM API Key";
    static final String COVERAGE_FULL = "full";
    static final String COVERAGE_BATCHED = "batched";

    /** SSE 事件出口。生产实现写 {@code HttpServletResponse} 并 flush；对拍实现收进 {@code List}。 */
    @FunctionalInterface
    public interface EventSink {
        void accept(ObjectNode event);
    }

    private final OrgGraphService orgGraph;
    private final AssetStore assetStore;
    private final LlmClient llmClient;

    public AuditStreamService(OrgGraphService orgGraph, AssetStore assetStore, LlmClient llmClient) {
        this.orgGraph = orgGraph;
        this.assetStore = assetStore;
        this.llmClient = llmClient;
    }

    /**
     * 把一次流式审核的全部事件推进 {@code sink}。
     *
     * <p><b>本方法不抛异常</b>：Node 的 {@code handleAuditStream} 由 {@code :2436} 的外层
     * {@code .catch} 兜底（{@code console.error} + {@code res.end()}），所以「资产不存在」
     * 「模板缺失」「模板损坏」「大图里有悬挂边」这四类失败在流上表现为<b>已经写出去的帧之后
     * 直接断流</b>，而不是一个 error 事件。Java 侧照抄：记日志、返回，由控制器收尾。
     *
     * @param partitionOptions 分治路径的编排参数；{@code sleeper} / {@code executor} 可注入，
     *                         对拍时传「同步执行器 + 不退避的 sleeper」，生产走默认值
     */
    public void stream(JsonNode body, EventSink sink, PartitionedAudit.Options partitionOptions) {
        JsonNode document = body == null ? null : body.get("document");
        if (!JsonValues.truthy(document) || !JsonValues.isArray(document.get("nodes"))) {
            sink.accept(messageEvent("error", ERROR_NO_DOCUMENT));
            return;
        }
        AssetDefinition asset;
        JsonNode template;
        GraphAudit.ContentIndex contentIndex;
        try {
            asset = resolveAsset(body);
            template = assetStore.loadTemplate(asset);
            // 内容索引建一次全流程复用：确定性规则与各批 prompt 共用同一份
            contentIndex = GraphAudit.buildContentIndex(document);
        } catch (RuntimeException error) {
            logAborted(error);
            return;
        }
        // 质检判定依据 = 模板 schema 全量 + 资产业务规则 + 实体/关系领域语义
        ObjectNode assetRules = AssetRules.of(template);
        sink.accept(progressEvent(0, 1, STEP_START));
        try {
            if (GraphAudit.needsPartitionedAudit(document)) {
                streamBatched(document, template, assetRules, contentIndex, sink, partitionOptions);
            } else {
                streamFull(document, template, assetRules, contentIndex, sink);
            }
        } catch (RuntimeException error) {
            logAborted(error);
        }
    }

    public void stream(JsonNode body, EventSink sink) {
        stream(body, sink, PartitionedAudit.Options.defaults());
    }

    /** 小图：单次全量审查（{@code coverage:'full'}）。 */
    private void streamFull(JsonNode document, JsonNode template, ObjectNode assetRules,
                            GraphAudit.ContentIndex contentIndex, EventSink sink) {
        ArrayNode deterministic = GraphAudit.deterministicAudit(document, template,
                GraphAudit.AuditOptions.withContentIndex(contentIndex));
        Integer nodes = jsLength(document.get("nodes"));
        Integer edges = jsLength(document.get("edges"));
        try {
            String prompt = AuditPrompt.buildAuditPrompt(document, template, deterministic, assetRules,
                    AuditPrompt.PromptOptions.withContentIndex(contentIndex));
            ArrayNode parsed = GraphAudit.parseAuditResponse(callLlm(prompt));
            // 解析失败（parsed == null）时 semantic 是空数组，但 warning 必须补发：
            // 「模型输出没解析出来」与「模型说没问题」在前端是两件事
            ArrayNode semantic = parsed == null ? Json.arr() : parsed;
            sink.accept(findingsEvent(deterministic, semantic, 1));
            sink.accept(mergedEvent(deterministic, semantic));
            if (parsed == null) {
                sink.accept(messageEvent("warning", WARNING_SEMANTIC_PARSE_FAILED));
            }
            sink.accept(doneEvent(nodes, edges, deterministic.size(), semantic.size(), 1, COVERAGE_FULL));
        } catch (RuntimeException error) {
            sink.accept(messageEvent("warning", "LLM 不可用：" + jsErrorText(error)));
            sink.accept(mergedEvent(deterministic, Json.arr()));
            sink.accept(doneEvent(nodes, edges, deterministic.size(), 0, 1, COVERAGE_FULL));
        }
    }

    /** 大图：先推一次确定性发现（batch 0），再分治并行逐批推语义发现（{@code coverage:'batched'}）。 */
    private void streamBatched(JsonNode document, JsonNode template, ObjectNode assetRules,
                               GraphAudit.ContentIndex contentIndex, EventSink sink,
                               PartitionedAudit.Options partitionOptions) {
        ArrayNode deterministic = GraphAudit.deterministicAudit(document, template,
                GraphAudit.AuditOptions.withContentIndex(contentIndex));
        if (deterministic.size() > 0) {
            sink.accept(findingsEvent(deterministic, Json.arr(), 0));
        }
        PartitionedAudit.Options options = PartitionedAudit.Options.builder()
                .contentIndex(contentIndex)
                .onProgress((current, total, step) -> sink.accept(progressEvent(current, total, step)))
                .onBatch(event -> {
                    if (event.ok() && event.findings() != null && event.findings().size() > 0) {
                        sink.accept(findingsEvent(Json.arr(), event.findings(), event.batchNo()));
                    }
                })
                .sleeper(partitionOptions.sleeper())
                .executor(partitionOptions.executor())
                .build();
        ObjectNode result = PartitionedAudit.run(document, template, assetRules, this::callLlm, options);
        ArrayNode merged = orEmptyArray(result.get("deterministic"));
        ArrayNode semantic = orEmptyArray(result.get("semantic"));
        sink.accept(mergedEvent(merged, semantic));
        String llm = result.path("llm").asText("");
        if (!"ok".equals(llm)) {
            sink.accept(messageEvent("warning", WARNING_BATCH_PREFIX + batchFailureDetail(result, llm)
                    + WARNING_BATCH_SUFFIX));
        }
        JsonNode stats = result.get("stats");
        sink.accept(doneEvent(intOrNull(stats, "nodes"), intOrNull(stats, "edges"),
                intOrZero(stats, "deterministic"), semantic.size(),
                intOrZero(stats, "batches"), COVERAGE_BATCHED));
    }

    /**
     * {@code detail ? '：' + detail : '（' + result.llm + '）'}——有失败批次就逐批列原因，
     * 一批都没失败（只有跨批汇总那一路挂了）就退化成 {@code llm} 的三态串。
     */
    private static String batchFailureDetail(ObjectNode result, String llm) {
        JsonNode failed = result.path("stats").path("batchDetail").get("failedBatches");
        List<String> parts = new ArrayList<>();
        if (JsonValues.isArray(failed)) {
            for (JsonNode batch : failed) {
                parts.add("第" + JsonValues.jsString(batch.get("batch")) + "批("
                        + JsonValues.jsString(batch.get("error")) + ")");
            }
        }
        return parts.isEmpty() ? "（" + llm + "）" : "：" + String.join("、", parts);
    }

    /**
     * Node 的 {@code resolveAsset(body.asset)}，含两处容易踩的口径：
     * <ul>
     *   <li>只有 {@code undefined} / {@code null} / {@code ''} 三种值回落到默认资产，
     *       <b>{@code '   '}（纯空白）不回落</b>，会原样进注册表查找然后 404；</li>
     *   <li>{@code r.assetId === assetId} 是<b>严格比较</b> ⇒ 数字 {@code 12} 永远匹配不上。
     *       这里<b>不把非字符串折成字符串</b>：折了以后，注册表里真有一个 id 叫 {@code "12"}
     *       的资产时 Java 会解析成功而 Node 404，属于静默分叉。</li>
     * </ul>
     * 流式端点<b>不读查询参数</b> {@code asset}（Node 只取 {@code body.asset}），
     * 与 {@code /audit} 的 {@code body.asset || queryAsset} 刻意不同。
     */
    private AssetDefinition resolveAsset(JsonNode body) {
        JsonNode value = body.get("asset");
        if (value == null || value.isMissingNode() || value.isNull()
                || (value.isTextual() && value.asText().isEmpty())) {
            return orgGraph.resolve(null);
        }
        if (!value.isTextual()) {
            throw new GraphBuilderException(ErrorCodes.ASSET_NOT_FOUND,
                    "图谱资产不存在：" + JsonValues.jsString(value), 404);
        }
        return orgGraph.resolve(value.asText());
    }

    /**
     * {@code (prompt) => callLLMJson(prompt, auditSystem)}，与内核的模型调用同口径：
     * <b>不在这里预判路由</b>，让「调用发生过、然后失败」这件事两侧一致
     * （分治路径因此会留下 {@code (retries + 1) * 批数} 次调用记录，而不是 0 次）。
     */
    private String callLlm(String prompt) {
        if (llmClient == null) {
            throw new GraphBuilderException(ErrorCodes.LLM_UNAVAILABLE, LLM_UNAVAILABLE_MESSAGE, 503);
        }
        return llmClient.chat(prompt, GraphAudit.AUDIT_SYSTEM_PROMPT, LlmClient.Options.defaults());
    }

    /** Node 的 {@code :2436} 外层 {@code .catch}：只记一行日志，流就地断掉。 */
    private static void logAborted(RuntimeException error) {
        LOG.error("audit-stream 流式审核失败", error);
    }

    /**
     * {@code (e && e.message) || e} 再字符串拼接：message 为空串时落到 {@code e} 本身，
     * 而 {@code String(new Error(''))} 是 {@code 'Error'}（{@code Error.prototype.toString}
     * 在 message 为空时只给 name）。golden 的 {@code smallLlmThrowsEmptyMessage} 钉的就是这条
     * —— 拼出来是 {@code LLM 不可用：Error}，不是 {@code LLM 不可用：}。
     */
    static String jsErrorText(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "Error" : message;
    }

    /**
     * {@code (value || []).length}：假值 → 0、数组 → 元素数、字符串 → UTF-16 码元数
     * （Java 的 {@code String.length()} 与 JS 的 {@code .length} 同为码元计数）、
     * 其它真值 → {@code undefined}（返回 {@code null}，调用方据此<b>整个丢掉这个键</b>，
     * 与 {@code JSON.stringify} 丢 undefined 同口径）。
     *
     * <p>{@code undefined} 那一支在流上<b>不可观测</b>：{@code edges} 是真值非数组时
     * {@code deterministicAudit} 先抛 {@code edges.forEach is not a function}，压根到不了
     * {@code done}。照抄是为了不在核心里留一条「Java 折成 0、Node 是 undefined」的暗礁。
     */
    static Integer jsLength(JsonNode value) {
        if (!JsonValues.truthy(value)) {
            return 0;
        }
        if (JsonValues.isArray(value)) {
            return value.size();
        }
        if (value.isTextual()) {
            return value.asText().length();
        }
        return null;
    }

    private static ArrayNode orEmptyArray(JsonNode value) {
        return JsonValues.isArray(value) ? (ArrayNode) value : Json.arr();
    }

    private static Integer intOrNull(JsonNode stats, String field) {
        JsonNode value = stats == null ? null : stats.get(field);
        return value == null || !value.isNumber() ? null : value.asInt();
    }

    private static int intOrZero(JsonNode stats, String field) {
        Integer value = intOrNull(stats, field);
        return value == null ? 0 : value;
    }

    // ── 事件构造：键序即契约（Json.stringify 按插入序写，前端不依赖键序但 golden 逐字比） ──

    private static ObjectNode messageEvent(String type, String message) {
        ObjectNode event = Json.obj();
        event.put("type", type);
        event.put("message", message);
        return event;
    }

    private static ObjectNode progressEvent(int current, int total, String step) {
        ObjectNode event = Json.obj();
        event.put("type", "progress");
        event.put("current", current);
        event.put("total", total);
        event.put("step", step);
        return event;
    }

    private static ObjectNode findingsEvent(JsonNode deterministic, JsonNode semantic, int batch) {
        ObjectNode event = Json.obj();
        event.put("type", "findings");
        event.set("deterministic", deterministic);
        event.set("semantic", semantic);
        event.put("batch", batch);
        return event;
    }

    private static ObjectNode mergedEvent(JsonNode deterministic, JsonNode semantic) {
        ObjectNode event = Json.obj();
        event.put("type", "merged");
        event.set("deterministic", deterministic);
        event.set("semantic", semantic);
        return event;
    }

    private static ObjectNode doneEvent(Integer nodes, Integer edges, int deterministic,
                                        int semantic, int batches, String coverage) {
        ObjectNode summary = Json.obj();
        if (nodes != null) {
            summary.put("nodes", nodes.intValue());
        }
        if (edges != null) {
            summary.put("edges", edges.intValue());
        }
        summary.put("deterministic", deterministic);
        summary.put("semantic", semantic);
        summary.put("batches", batches);
        summary.put("coverage", coverage);
        ObjectNode event = Json.obj();
        event.put("type", "done");
        event.set("summary", summary);
        return event;
    }
}
