package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.review.NodeReview;
import com.graphbuilder.core.review.NodeReviewText;
import com.graphbuilder.server.store.AssetDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 逐节点 / 逐边 AI 字段审核 {@code POST /api/graph-builder/tools/node-review}，
 * 对应 {@code routes/graph-builder-tools.js:95} 的 {@code handleNodeReview}。
 *
 * <p><b>这是全工程第二个「专有外壳」端点</b>（另一个是 {@code /healthz}）：成功体是裸 {@code {items, generatedAt}}、
 * 失败体是裸 {@code {error:"一句话"}}，都<b>不套</b> {@code {success,data}}、也<b>没有</b>
 * {@code error.code}——前端 {@code GraphDisplayView} 直接 {@code fetch} 这个端点并读
 * {@code json.items}，套壳会让它拿到 undefined。于是本服务<b>必须自己吃掉所有异常</b>：
 * 任何逃逸到 {@code GlobalExceptionHandler} 的 {@link GraphBuilderException} 都会被翻成
 * 标准外壳，形状就错了。
 *
 * <p>状态码口径（golden 的 C 段 73 例逐条钉住）：
 * <ul>
 *   <li><b>400</b> 请求体不是合法 JSON（{@code 请求体解析失败：<解析器文案>}）/
 *       {@code String(element.id || '')} 为空；</li>
 *   <li><b>404</b> {@code assetId} 非空但资产不存在——注意 Node 这里是
 *       {@code e.statusCode || 404}，于是「资产解析失败」的原始状态码（可能是 400
 *       {@code ASSET_REQUIRED}）会原样透传；</li>
 *   <li><b>502</b> 模型调用抛错（{@code AI 审核服务调用失败：<message>}，message 为假值时是
 *       {@code 未知错误}）或回包剥壳后仍解析不出 JSON（{@code AI 审核结果解析失败}）。</li>
 * </ul>
 *
 * <p><b>两处刻意不调模型</b>：{@code fieldLines} 为空（{@code data} 只有 {@code raw}、
 * 或压根没有可审核字段）时直接 200 + 空 {@code items}——省一次出网，也让前端
 * 「没有字段可审」与「模型说没问题」在响应上不可区分（Node 同样如此）。
 *
 * <p>模型选项恒为 {@code {maxTokens: 12000}}，{@code temperature} / {@code timeoutMillis}
 * 传 0 表示走 {@link LlmClient} 的默认值（0.2 / 300s）——Node 的第三参里根本没有这两个键。
 */
@Service
public class NodeReviewService {

    /**
     * 端点结果：状态码 + <b>最终响应体</b>（不再经 {@code Api.ok} 包装）。
     * 控制器的唯一职责是把它连同 {@code application/json; charset=utf-8} 一起写出去。
     */
    public record Result(int status, ObjectNode body) {
    }

    /** Node 的 {@code cleaned.slice(0, 200)}：解析失败时留在日志里的输出片段长度。 */
    private static final int OUTPUT_SNIPPET_CHARS = 200;

    /** Node 的 {@code createLogger('graph-builder-tools')}：这个路由面自成一套，不与 org-graph 混。 */
    private static final AppLogger LOG = AppLog.createLogger("graph-builder-tools");

    /** {@code assetId || null}：空串折成 null，于是这个键整个不写。 */
    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** Node 的第一个 replace：{@link NodeReviewText#FENCE_JSON}，{@code i} 折成 CASE_INSENSITIVE。 */
    private static final Pattern FENCE_JSON =
            Pattern.compile(NodeReviewText.FENCE_JSON, Pattern.CASE_INSENSITIVE);
    /** Node 的第二个 replace：{@link NodeReviewText#FENCE}，无 {@code i} ⇒ 大小写敏感。 */
    private static final Pattern FENCE = Pattern.compile(NodeReviewText.FENCE);

    private final OrgGraphService orgGraph;
    private final LlmClient llmClient;
    private final Clock clock;

    @Autowired
    public NodeReviewService(OrgGraphService orgGraph, LlmClient llmClient) {
        this(orgGraph, llmClient, Clock.systemUTC());
    }

    /**
     * <p>两个构造器 ⇒ Spring 认不出该用哪个，于是生产构造器上标了 {@link Autowired}。
     *
     * @param clock {@code generatedAt} 的时间源。对拍时传
     *              {@code Clock.fixed(Instant.parse(golden.fixedNow), ZoneOffset.UTC)}，
     *              于是时间戳可以逐字比对而不必擦成哨兵
     */
    public NodeReviewService(OrgGraphService orgGraph, LlmClient llmClient, Clock clock) {
        this.orgGraph = orgGraph;
        this.llmClient = llmClient;
        this.clock = clock;
    }

    /**
     * @param rawBody 请求体原文（{@code null} 或空串对应 Node 的「没有 body」⇒ 折成 {@code {}}）。
     *                <b>不受 {@code BodyLimitFilter} 约束</b>：那个过滤器只拦 {@code /api/org-graph/}，
     *                而 Node 侧 {@code graph-builder-tools.js} 的本地 {@code parseBody} 也没有上限
     */
    public Result handle(String rawBody) {
        return handle(rawBody, null);
    }

    /**
     * @param requestId {@code X-Request-Id}，由 {@code RequestLogFilter} 挂进请求上下文后经控制器传下来。
     *                  为 {@code null} 时整键不写——与 Node 的 {@code req.requestId === undefined}
     *                  被 {@code JSON.stringify} 丢掉同义。
     */
    public Result handle(String rawBody, String requestId) {
        JsonNode body;
        try {
            body = rawBody == null || rawBody.isEmpty() ? Json.obj() : Json.parseStrict(rawBody);
        } catch (RuntimeException error) {
            return new Result(400, errorBody(NodeReviewText.ERROR_BODY_PARSE + messageOf(error)));
        }

        NodeReview.Request request = NodeReview.readRequest(body);
        if (request.elementId().isEmpty()) {
            return new Result(400, errorBody(NodeReviewText.ERROR_ID_REQUIRED));
        }

        String fieldLines = NodeReview.fieldLines(request.data(), request.fieldKeys());
        if (fieldLines.isEmpty()) {
            return new Result(200, ok(Json.arr(), generatedAt()));
        }

        // 资产模板字段定义：必填 / 枚举 / 说明，供模型判定「必填缺失 / 枚举非法」。
        // assetId 非法直接按 Node 的 e.statusCode || 404 出门，不再静默忽略。
        String templateSpec = "";
        if (!request.assetId().isEmpty()) {
            try {
                AssetDefinition asset = orgGraph.resolve(request.assetId());
                // 模板缺失或损坏 ⇒ readIfExists 返回 null ⇒ templateFieldSpec 返回空串，
                // 与 Node 内层 try/catch 的 return '' 同一条路径（不阻断审核）
                templateSpec = NodeReview.templateFieldSpec(
                        Json.readIfExists(asset.templatePath()), request.kind(), request.element());
            } catch (RuntimeException error) {
                return new Result(statusOf(error), errorBody(error.getMessage()));
            }
        }

        String contextLine = NodeReview.contextLine(request.kind(), request.elementId(),
                request.data(), request.groupKey(), request.element());
        String prompt = NodeReview.buildPrompt(request.kind(), contextLine, templateSpec, fieldLines);

        AppLogger.Timer llmTimer = LOG.timer();
        String llmRaw;
        try {
            llmRaw = chat(prompt);
        } catch (RuntimeException error) {
            String message = error.getMessage();
            llmTimer.error("节点 AI 审核：LLM 调用失败", AppLog.fields()
                    .putIfPresent("requestId", requestId)
                    .put("asset", emptyToNull(request.assetId()))
                    .put("kind", request.kind())
                    .put("elementId", request.elementId())
                    .error("error", error)
                    .build());
            return new Result(502, errorBody(NodeReviewText.ERROR_LLM_FAILED
                    + (message == null || message.isEmpty() ? NodeReviewText.ERROR_UNKNOWN : message)));
        }

        String cleaned = stripFences(llmRaw);
        JsonNode parsed;
        try {
            parsed = Json.parseStrict(cleaned);
        } catch (RuntimeException error) {
            // 输出非法时保留前 200 字片段，便于判断是截断、思考内容混入还是模型改动
            llmTimer.warn("节点 AI 审核：结果 JSON 解析失败", AppLog.fields()
                    .put("asset", emptyToNull(request.assetId()))
                    .put("kind", request.kind())
                    .put("elementId", request.elementId())
                    .put("outputLength", (long) (llmRaw == null ? "" : llmRaw).length())
                    .put("outputSnippet", cleaned.substring(0, Math.min(cleaned.length(), OUTPUT_SNIPPET_CHARS)))
                    .error("error", error)
                    .build());
            return new Result(502, errorBody(NodeReviewText.ERROR_REVIEWS_PARSE));
        }
        llmTimer.info("节点 AI 审核完成", AppLog.fields()
                .put("asset", emptyToNull(request.assetId()))
                .put("kind", request.kind())
                .put("elementId", request.elementId())
                .put("reviews", (long) (JsonValues.isArray(parsed.get("reviews"))
                        ? parsed.get("reviews").size() : 0))
                .build());

        ArrayNode items = NodeReview.items(parsed, request.data(), request.elementId());
        return new Result(200, ok(items, generatedAt()));
    }

    /**
     * Node 的 {@code String(llmRaw || '')} 后面接两个全局 {@code replace}（正则源见
     * {@link NodeReviewText#FENCE_JSON} / {@link NodeReviewText#FENCE}）再接 {@code trim()}。
     *
     * <p>两个 replace <b>依次</b>执行且都是全局的，所以「先剥 {@code ```json} 再剥剩下的
     * {@code ```}」与「一次性匹配 {@code ```(?:json)?}」不等价：前者会把正文里任何位置的
     * 三反引号连同其后的空白一起吃掉。照抄前者。
     */
    private static String stripFences(String raw) {
        String text = raw == null ? "" : raw;
        return JsonValues.jsTrim(FENCE.matcher(FENCE_JSON.matcher(text).replaceAll("")).replaceAll(""));
    }

    /**
     * {@code callLLMJson(prompt, systemPrompt, { maxTokens: 12000 })}。
     *
     * <p><b>不在这里预判路由</b>：Node 的 {@code callLLMJson} 是进了函数体才
     * {@code getLLMRoute()} 并抛「未配置 LLM API Key」，Java 的两个 {@link LlmClient}
     * 实现也在 {@code chat} 内部抛同一个异常 ⇒「调用发生过、然后失败」两侧一致，
     * 于是这里折成 502 而不是 503（Node 同样是 502：外层 catch 写死了状态码）。
     */
    private String chat(String prompt) {
        if (llmClient == null) {
            throw new GraphBuilderException(ErrorCodes.LLM_UNAVAILABLE, "未配置 LLM API Key", 503);
        }
        return llmClient.chat(prompt, NodeReviewText.SYSTEM_PROMPT,
                new LlmClient.Options(NodeReviewText.MAX_TOKENS, 0d, 0L));
    }

    /** Node 的 {@code e.statusCode || 404}——statusCode 为 0（假值）时同样回落 404。 */
    private static int statusOf(RuntimeException error) {
        if (error instanceof GraphBuilderException typed && typed.statusCode() != 0) {
            return typed.statusCode();
        }
        return 404;
    }

    private static ObjectNode ok(ArrayNode items, String generatedAt) {
        ObjectNode body = Json.obj();
        body.set("items", items);
        body.put("generatedAt", generatedAt);
        return body;
    }

    /**
     * {@code {error: message}}。message 为 {@code null} 时<b>整个键不出现</b>——
     * {@code JSON.stringify({error: undefined})} 是 {@code "{}"}，不是 {@code {"error":null}}。
     */
    private static ObjectNode errorBody(String message) {
        ObjectNode body = Json.obj();
        if (message != null) {
            body.put("error", message);
        }
        return body;
    }

    /** 异常文案；{@code null} 折成空串（JS 的字符串拼接把 undefined 变成 "undefined"，但这里两侧都不可达）。 */
    private static String messageOf(RuntimeException error) {
        return error.getMessage() == null ? "" : error.getMessage();
    }

    private String generatedAt() {
        return Timestamps.iso(Instant.now(clock));
    }
}
