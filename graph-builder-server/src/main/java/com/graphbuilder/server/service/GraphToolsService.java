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
import com.graphbuilder.core.quality.GraphQualityTools;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 建图输入链路上两个「轻量」端点：{@code POST /resolve-entities}（确定性实体消解）与
 * {@code POST /fill-gaps}（原文取证补缺口），对应 {@code routes/org-graph.js:3079} 与 {@code :3156}。
 *
 * <p>两者的分工刻意不对称，这也是它们能放在同一个服务里的原因：
 * <ul>
 *   <li>{@code /resolve-entities} <b>零模型调用</b>——纯 {@link GraphQualityTools} 计算，
 *       因此模板缺失/损坏被<b>吞掉</b>（Node 的 {@code try { loadTemplate } catch {}}），
 *       退化成「只按节点自身名称合并」，仍然 200；</li>
 *   <li>{@code /fill-gaps} <b>依赖模板也依赖模型</b>——模板缺失/损坏直接 500
 *       {@code ORG_GRAPH_TEMPLATE_MISSING}（没有 schema 就无从判断哪些字段该填），
 *       模型未配置则 503 {@code ORG_GRAPH_LLM_UNAVAILABLE}。</li>
 * </ul>
 *
 * <p><b>校验顺序是契约</b>：document → asset → template → LLM 路由。所以「document 缺失」
 * 永远先于「asset 不存在」报出来（golden 的 {@code *DocumentCheckedBeforeAsset} 两例钉的就是这个），
 * 而 {@code /fill-gaps} 在<b>没有缺口时压根不调模型</b>——即使模型未配置也已经先 503 了，
 * 于是「无缺口 + 无模型」仍然是 503 而不是 200。
 *
 * <p>模型调用不传 options（Node 的 {@code callLLMJson(prompt, system)} 同样不传），
 * 于是 maxTokens / temperature / timeout 全部走 {@link LlmClient} 的默认值
 * （8192 / 0.2 / 300s），这里显式写 {@link LlmClient.Options#defaults()} 表达同一件事。
 * 模型抛错时<b>原样向上传播</b>（不 fail-open）：填充是写路径，静默降级会让用户以为补全成功了。
 */
@Service
public class GraphToolsService {

    /** Node 的 {@code createLogger('org-graph')}：/fill-gaps 是 org-graph 路由面的一部分。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    private final OrgGraphService orgGraph;
    private final AssetStore assetStore;
    private final LlmClient llmClient;

    public GraphToolsService(OrgGraphService orgGraph, AssetStore assetStore, LlmClient llmClient) {
        this.orgGraph = orgGraph;
        this.assetStore = assetStore;
        this.llmClient = llmClient;
    }

    // ── POST /resolve-entities ──

    /**
     * 确定性实体消解：名称归一（全角/空白/尾标点）后同类型重复合并，零模型调用。
     *
     * @param assetId 请求体 {@code asset} 或查询参数 {@code asset}（控制器已按 body 优先合并）
     * @return {@code {document, merges, stats, warnings}}
     */
    public ObjectNode resolveEntities(ObjectNode body, String assetId) {
        JsonNode document = requireDocument(body, "缺少 document 字段（图文档）");
        AssetDefinition asset = orgGraph.resolve(assetId);
        JsonNode template = null;
        try {
            template = assetStore.loadTemplate(asset);
        } catch (RuntimeException error) {
            // Node: catch (error) { /* 模板不可用时仅按节点自身名称合并 */ }
            // 吞掉之后 template 为 null，resolveDuplicateNodes 会跳过「模板外类型」这项检查
        }
        return GraphQualityTools.resolveDuplicateNodes(document, template);
    }

    // ── POST /fill-gaps ──

    /**
     * 原文取证补缺口：占位符/空必填 → 让模型只从 {@code sourceText} 里取证填值，
     * 再过一遍白名单（节点存在 + 字段在模板声明 + 当前值是占位 + 新值非空）。
     *
     * @return {@code {document, fills, rejected, warnings, stats}}
     */
    public ObjectNode fillGaps(ObjectNode body, String assetId) {
        JsonNode document = requireDocument(body, "缺少 document 字段");
        AssetDefinition asset = orgGraph.resolve(assetId);
        JsonNode template = assetStore.loadTemplate(asset);
        if (llmClient == null || llmClient.route() == null) {
            throw new GraphBuilderException(ErrorCodes.LLM_UNAVAILABLE, "未配置 LLM API Key", 503);
        }

        ArrayNode gaps = GraphQualityTools.collectFillGaps(document, template, GraphQualityTools.DEFAULT_GAP_CAP);
        // 模板外类型的节点识别不出缺口——显式告警而不是静默返回「没有缺口」
        List<String> unknownTypeNodes = unknownTypeNodes(document, template);
        ArrayNode warnings = unknownTypeWarnings(unknownTypeNodes);

        ObjectNode data = Json.obj();
        if (gaps.isEmpty()) {
            data.set("document", document);
            data.set("fills", Json.arr());
            data.set("rejected", Json.arr());
            data.set("warnings", warnings);
            data.set("stats", stats(0, 0, 0));
            return data;
        }

        String prompt = GraphQualityTools.buildFillPrompt(gaps, template, body.get("sourceText"));
        AppLogger.Timer fillTimer = LOG.timer();
        String reply = llmClient.chat(prompt, GraphQualityTools.FILL_SYSTEM_PROMPT,
                LlmClient.Options.defaults());
        ArrayNode fills = GraphQualityTools.parseFillResponse(reply);
        ObjectNode result = GraphQualityTools.applyFills(document, fills, template);
        ArrayNode applied = (ArrayNode) result.get("applied");
        ArrayNode rejected = (ArrayNode) result.get("rejected");
        fillTimer.info("原文取证填充完成", AppLog.fields()
                .put("asset", asset.assetId())
                .put("gaps", (long) gaps.size())
                .put("filled", (long) applied.size())
                .put("rejected", (long) rejected.size())
                .put("unknownTypeNodes", (long) unknownTypeNodes.size())
                .build());

        data.set("document", result.get("document"));
        data.set("fills", applied);
        data.set("rejected", rejected);
        data.set("warnings", warnings);
        data.set("stats", stats(gaps.size(), applied.size(), rejected.size()));
        return data;
    }

    // ── 共用 ──

    /** Node: {@code if (!document || !Array.isArray(document.nodes)) fail(…)}；两个端点的文案不同。 */
    private static JsonNode requireDocument(ObjectNode body, String message) {
        JsonNode document = body == null ? null : body.get("document");
        if (!JsonValues.truthy(document) || !JsonValues.isArray(document.get("nodes"))) {
            throw new GraphBuilderException(ErrorCodes.DOCUMENT_REQUIRED, message, 400);
        }
        return document;
    }

    /**
     * {@code <n> 个节点类型（<去重 join ", ">）不在当前模板中，无法识别其缺失字段；建议先校对节点类型再填充}。
     *
     * <p>{@code n} 是<b>节点数</b>而不是类型数，类型清单去重后保插入序——与
     * {@link GraphQualityTools#resolveDuplicateNodes} 的告警是<b>两条不同文案</b>
     * （那条说「未参与消解」），不能复用。
     */
    private static List<String> unknownTypeNodes(JsonNode document, JsonNode template) {
        JsonNode nodeTypes = template == null ? null : template.get("node_types");
        List<String> unknownTypes = new ArrayList<>();
        JsonNode nodes = document.get("nodes");
        if (JsonValues.isArray(nodes)) {
            for (JsonNode node : nodes) {
                if (node == null || !JsonValues.truthy(node.get("type"))) {
                    continue;
                }
                JsonNode type = node.get("type");
                if (!declaredIn(nodeTypes, type)) {
                    unknownTypes.add(JsonValues.jsString(type));
                }
            }
        }
        return unknownTypes;
    }

    private static ArrayNode unknownTypeWarnings(List<String> unknownTypes) {
        ArrayNode warnings = Json.arr();
        if (!unknownTypes.isEmpty()) {
            Set<String> distinct = new LinkedHashSet<>(unknownTypes);
            warnings.add(unknownTypes.size() + " 个节点类型（" + String.join(", ", distinct)
                    + "）不在当前模板中，无法识别其缺失字段；建议先校对节点类型再填充");
        }
        return warnings;
    }

    /** {@code (template.node_types || []).some(t => t.type === n.type)}。 */
    private static boolean declaredIn(JsonNode nodeTypes, JsonNode type) {
        if (!JsonValues.isArray(nodeTypes)) {
            return false;
        }
        for (JsonNode nodeType : nodeTypes) {
            JsonNode declared = nodeType == null ? null : nodeType.get("type");
            if (declared != null && declared.equals(type)) {
                return true;
            }
        }
        return false;
    }

    private static ObjectNode stats(int gaps, int filled, int rejected) {
        ObjectNode stats = Json.obj();
        stats.put("gaps", gaps);
        stats.put("filled", filled);
        stats.put("rejected", rejected);
        return stats;
    }
}
