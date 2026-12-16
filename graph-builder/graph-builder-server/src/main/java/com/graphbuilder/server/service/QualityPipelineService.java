package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.quality.QualityFinding;
import com.graphbuilder.core.quality.QualityIgnores;
import com.graphbuilder.core.quality.QualityRules;
import com.graphbuilder.core.quality.QualityScan;
import com.graphbuilder.core.quality.EnhanceProposals;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.core.quality.QualitySemantic;
import com.graphbuilder.core.review.ReviewApply;
import com.graphbuilder.core.review.ReviewStore;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.TemplateDrivenGraphValidator;
import com.graphbuilder.core.template.ValidationReport;
import com.graphbuilder.core.template.X6GraphTemplateValidator;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 质量流水线：扫描 → 豁免 → 门禁 → 审核。
 *
 * <p>与 Node 侧 {@code qualityScanGate / buildReleaseGate / quality/scan} 同口径：
 * 发布门禁两关必须同时通过（资产骨架校验 + X6 模板校验），质检 error 硬阻断、warning 仅提醒。
 */
@Service
public class QualityPipelineService {

    /** 门禁摘要里 TOP 规则条数上限（Node: {@code QUALITY_GATE_TOP_RULES}）。 */
    private static final int QUALITY_GATE_TOP_RULES = 5;

    /** Node 的 {@code createLogger('org-graph')}：质检流水线与路由层共用同一个模块名。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    private final AssetStore assetStore;
    private final LlmClient llmClient;
    private final EnhanceTaskRegistry enhanceTasks;

    public QualityPipelineService(AssetStore assetStore, LlmClient llmClient) {
        this.assetStore = assetStore;
        this.llmClient = llmClient;
        this.enhanceTasks = newEnhanceTaskRegistry();
    }

    /** 增强提议异步任务表（N07）。做成可覆盖的工厂方法，测试才能注入假时钟与直接执行的线程池。 */
    protected EnhanceTaskRegistry newEnhanceTaskRegistry() {
        return new EnhanceTaskRegistry();
    }

    public EnhanceTaskRegistry enhanceTasks() {
        return enhanceTasks;
    }

    /** 资产删除时清掉它在内存里的提议任务，避免删完之后轮询还能取到结果。 */
    public int clearEnhanceTasks(String assetId) {
        return enhanceTasks.clearForAsset(assetId);
    }

    /**
     * 解析质检上下文（唯一入口）：{@code /quality/scan}、{@code /release-gate}、发布三处共用。
     *
     * <p>源模型优先级与 Node 侧 {@code resolveQualityContext} 一致：
     * 调用方自带快照（{@code request}）→ 草稿源表（{@code draft}）→ 暂存源表（{@code staged}）。
     * 暂存源表只在两种情况下收编：文档 {@code metadata.sourceDigest} 与暂存模型摘要相同，
     * 或暂存记录的 {@code documentDigest} 与本次文档内容摘要相同。无条件优先暂存会拿
     * 上一次自动建图的残留源表比对当前草稿，稳定误报 G02「源表已修改但图谱未重建」。
     *
     * <p>{@code allowDerived}：质检面板 / 增强 / 应用三处允许「按文档反推」（历史资产没有源表也能
     *   直接进流水线）；<b>发布门禁不允许</b>——用反推出来的源表做摘要比对是自证式的，必然误报 G02。
     *   derived 时 {@code modelDerived=true}，评分不统计源表层，且 {@code applyReview} 的复检要
     *   {@code skipDigestCheck=true}（同理，反推模型的摘要与文档天然一致，比对没有意义）。
     *
     * <p>TODO(phase-2): 版本快照源表这条来源。
     */
    public QualityContext resolveContext(AssetDefinition asset, JsonNode document, JsonNode requestModel) {
        return resolveContext(asset, document, requestModel, true);
    }

    /**
     * @param allowDerived 无源表时是否允许按文档反推（Node: {@code opts.allowDerived !== false}）
     */
    public QualityContext resolveContext(AssetDefinition asset, JsonNode document, JsonNode requestModel,
                                         boolean allowDerived) {
        if (JsonValues.isObject(requestModel)) {
            return new QualityContext(SourceModel.normalize(requestModel), "request", false);
        }
        ObjectNode model = draftModel(asset);
        String modelSource = model == null ? null : "draft";
        String boundDigest = JsonValues.asText(document == null ? null : document.path("metadata").get("sourceDigest"));
        if (!boundDigest.isEmpty()
                && (model == null || !boundDigest.equals(JsonValues.asText(model.get("canonicalDigest"))))) {
            try {
                ObjectNode stagedModel = stagedModel(asset);
                if (stagedModel != null
                        && boundDigest.equals(JsonValues.asText(stagedModel.get("canonicalDigest")))) {
                    model = stagedModel;
                    modelSource = "staged";
                }
            } catch (RuntimeException error) {
                LOG.debug("暂存源模型不可用，沿用草稿源表", AppLog.fields()
                        .put("asset", asset.assetId())
                        .error("error", error)
                        .build());
            }
        }
        if (model == null && document != null) {
            try {
                ObjectNode staged = assetStore.readStagedSourceModel(asset);
                String stagedDigest = JsonValues.asText(staged == null ? null : staged.get("documentDigest"));
                if (!stagedDigest.isEmpty() && stagedDigest.equals(GraphDigests.draftContentDigest(document))) {
                    model = stagedModel(asset);
                    modelSource = model == null ? null : "staged";
                }
            } catch (RuntimeException error) {
                LOG.debug("暂存源模型不可用，按无源模型处理", AppLog.fields()
                        .put("asset", asset.assetId())
                        .error("error", error)
                        .build());
            }
        }
        if (model == null && document != null && allowDerived) {
            ObjectNode derivedOptions = Json.obj();
            derivedOptions.put("origin", "graph-backfill");
            model = SourceModel.fromGraphDocument(document, derivedOptions);
            modelSource = "derived";
        }
        return model == null ? QualityContext.none()
                : new QualityContext(model, modelSource, "derived".equals(modelSource));
    }

    private ObjectNode draftModel(AssetDefinition asset) {
        ObjectNode model = assetStore.readDraftSourceModel(asset);
        return model == null ? null : SourceModel.normalize(model);
    }

    private ObjectNode stagedModel(AssetDefinition asset) {
        ObjectNode staged = assetStore.readStagedSourceModel(asset);
        return staged != null && JsonValues.isObject(staged.get("model"))
                ? SourceModel.normalize(staged.get("model")) : null;
    }

    /**
     * 执行一次扫描（含豁免过滤与评分）。
     * {@code filters} 支持 {@code layer / severity / ruleId} 三个键（值可为字符串或数组）。
     */
    public QualityScan.Result scan(AssetDefinition asset, JsonNode document, JsonNode model,
                                   String modelSource, JsonNode filters) {
        return scan(asset, document, model, modelSource, false, false, filters);
    }

    /**
     * @param modelDerived    源模型是否按文档反推（此时源表层不计分）
     * @param skipDigestCheck 跳过 G02「文档绑定摘要 vs 源表摘要」漂移校验。反推得到的源表摘要
     *   是自证式的，Node 侧恒跳过（{@code ctx.modelDerived || opts.skipDigestCheck}），这里同样合并
     */
    public QualityScan.Result scan(AssetDefinition asset, JsonNode document, JsonNode model, String modelSource,
                                   boolean modelDerived, boolean skipDigestCheck, JsonNode filters) {
        JsonNode template = loadTemplateOrNull(asset);
        List<String> ignoreRuleIds = QualityIgnores.activeRuleIds(asset.storageDir(), Instant.now());
        List<String> ignoreFindingIds = QualityIgnores.activeFindingIds(asset.storageDir(), Instant.now());
        // 只对草稿做质检（已发布版本是不可变快照）：scope 恒为 draft，与 Node 的 ctx.scope 一致
        QualityScan.Options options = new QualityScan.Options(model, document, template, asset.assetId(),
                "draft", null, null, modelSource, modelDerived, modelDerived || skipDigestCheck,
                ignoreRuleIds, ignoreFindingIds, null);
        QualityScan.Result result = QualityScan.scan(options);
        if (!JsonValues.isObject(filters)) {
            return result;
        }
        ObjectNode filtered = QualityScan.filterReport(result.report(),
                filterList(filters.get("severity")), filterList(filters.get("ruleId")),
                filterList(filters.get("layer")));
        return new QualityScan.Result(filtered, result.findings());
    }

    /** 缓存命中时报告体末尾会多一个 {@code cacheHit} 键，位置差异由 Node 的 {@code Object.assign} 决定。 */
    private record CachedScan(ObjectNode report, List<QualityFinding> findings, boolean cacheHit) {
    }

    /**
     * 执行（或复用缓存的）确定性质量扫描，对应 Node 的 {@code scanQualityCached}。
     *
     * <p>缓存只保存 report 本体；LLM 语义由调用方在缓存之外追加，分数不会被改写。
     * 取出时一律深拷贝：Node 侧 {@code Object.assign({}, cached, ...)} 天然产出新对象，
     * Java 侧若把缓存里的 ObjectNode 直接交出去，下游 {@code put/set} 会就地污染缓存条目。
     *
     * @param llm 只影响缓存键（是否把语义项算进这一份报告），不影响本次扫描内容
     */
    private CachedScan scanCached(AssetDefinition asset, JsonNode document, QualityContext context,
                                  boolean llm, boolean skipDigestCheck) {
        JsonNode template = loadTemplateOrNull(asset);
        ObjectNode ignores = QualityIgnores.load(asset.storageDir());
        String key = qualityCacheKey(asset, document, context, template, ignores, llm, skipDigestCheck);
        QualityScan.Result cached = QualityScanCache.get(key);
        if (cached != null) {
            ObjectNode report = cached.report().deepCopy();
            report.put("cacheHit", true);
            return new CachedScan(report, cached.findings(), true);
        }
        List<String> ignoreRuleIds = QualityIgnores.activeRuleIds(asset.storageDir(), Instant.now());
        List<String> ignoreFindingIds = QualityIgnores.activeFindingIds(asset.storageDir(), Instant.now());
        // 只对草稿做质检（已发布版本是不可变快照）：scope 恒为 draft，与 Node 的 ctx.scope 一致
        QualityScan.Result result = QualityScan.scan(new QualityScan.Options(context.model(), document, template,
                asset.assetId(), "draft", null, null, context.modelSource(), context.modelDerived(),
                context.modelDerived() || skipDigestCheck, ignoreRuleIds, ignoreFindingIds, null));
        QualityScanCache.set(key, result, null);
        return new CachedScan(result.report().deepCopy(), result.findings(), false);
    }

    /**
     * 缓存键：任一输入变化即失效（只对草稿质检，无 scope/version 维度）。
     *
     * <p>与 Node 的 {@code qualityCacheKey} 相比多带一个 {@code skipDigestCheck} 维度，这是刻意的：
     * Node 的键里没有它，于是「发布门禁（不跳过摘要比对）」先跑过一次之后，
     * 「审批复核（跳过摘要比对，因为源表用的是提交时固化的快照）」会命中同一份缓存，
     * 把一条自证式的 G02 漂移误报带进发布审批。缓存键不是对外契约，这里按更严的口径拆开。
     */
    private String qualityCacheKey(AssetDefinition asset, JsonNode document, QualityContext context,
                                   JsonNode template, JsonNode ignores, boolean llm, boolean skipDigestCheck) {
        ObjectNode templateNode = JsonValues.asObject(template);
        String templateId = templateNode == null ? "" : JsonValues.asText(templateNode.get("template_id"));
        String templateVersion =
                templateNode == null ? "" : JsonValues.asText(templateNode.get("template_version"));
        String modelSource = context.modelSource();
        return String.join("|",
                asset.assetId(),
                document == null ? "nodoc" : GraphDigests.documentDigest(document),
                context.model() == null ? "nomodel" : JsonValues.asText(context.model().get("canonicalDigest")),
                modelSource == null || modelSource.isEmpty() ? "none" : modelSource,
                templateId + "@" + templateVersion,
                QualityRules.SCORE_VERSION,
                ignores == null ? "" : JsonValues.asText(ignores.get("updatedAt")),
                llm ? "llm" : "det",
                skipDigestCheck ? "skipdigest" : "digest");
    }

    /** 语义质检的注入点：测试可覆盖以塞进假模型调用，生产走 {@link LlmClient}。 */
    protected QualitySemantic.Options semanticOptions(AssetDefinition asset) {
        return new QualitySemantic.Options(asset.storageDir(), llmClient);
    }

    private static List<String> filterList(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        if (value.isArray()) {
            value.forEach(item -> values.add(JsonValues.asText(item)));
        } else {
            values.add(JsonValues.asText(value));
        }
        return values;
    }

    /** 门禁用的质检结果：blocker（error）/ warning / summary / score。 */
    public ObjectNode qualityScanGate(AssetDefinition asset, JsonNode document, JsonNode model) {
        return qualityScanGate(asset, document, model, false);
    }

    /**
     * @param skipDigestCheck 审批通过时传 {@code true}：复核对象是提交时固化的不可变快照，
     *   源表用请求自带的快照配对；草稿源表此时可能已推进，不跳过会把合法快照误判成摘要漂移。
     */
    public ObjectNode qualityScanGate(AssetDefinition asset, JsonNode document, JsonNode model,
                                      boolean skipDigestCheck) {
        if (document == null || !JsonValues.isArray(document.get("nodes"))
                || document.get("nodes").isEmpty()) {
            return null;
        }
        QualityContext context = null;
        QualityScan.Result result;
        try {
            context = resolveContext(asset, document, model, false);
            CachedScan cached = scanCached(asset, document, context, false, skipDigestCheck);
            result = new QualityScan.Result(cached.report(), cached.findings());
        } catch (RuntimeException error) {
            ObjectNode unavailable = Json.obj();
            unavailable.putNull("summary");
            unavailable.putNull("score");
            unavailable.putNull("blocker");
            ObjectNode warning = Json.obj();
            warning.put("code", "QUALITY_SCAN_UNAVAILABLE");
            warning.put("severity", "warning");
            warning.put("count", 1);
            warning.put("message", "质量扫描执行失败，本次未做质检门禁：" + error.getMessage());
            warning.put("action", "quality");
            unavailable.set("warning", warning);
            return unavailable;
        }

        ObjectNode report = result.report();
        int errorCount = 0;
        int warningCount = 0;
        for (JsonNode finding : report.path("findings")) {
            String severity = JsonValues.asText(finding.get("severity"));
            if ("error".equals(severity)) {
                errorCount += 1;
            } else if ("warning".equals(severity)) {
                warningCount += 1;
            }
        }
        ArrayNode topRules = topIssueRules(report.path("findings"));

        ObjectNode summary = Json.obj();
        summary.put("scanId", JsonValues.asText(report.get("scanId")));
        summary.put("generatedAt", JsonValues.asText(report.get("generatedAt")));
        summary.put("errorCount", report.path("summary").path("errorCount").asInt(0));
        summary.put("warningCount", report.path("summary").path("warningCount").asInt(0));
        summary.put("infoCount", report.path("summary").path("infoCount").asInt(0));
        // Node 侧读的是 report.summary.ruleCounts，而扫描报告只在 filterReport 后才有顶层 ruleCounts：
        // 该键恒为 undefined，JSON.stringify 会整键丢弃，这里同样不写，避免多出 null/MissingNode
        JsonNode ruleCounts = report.path("summary").get("ruleCounts");
        if (ruleCounts != null && !ruleCounts.isMissingNode()) {
            summary.set("ruleCounts", ruleCounts.deepCopy());
        }
        summary.set("topErrors", topRules);
        String modelSource = JsonValues.asText(report.get("modelSource"));
        if (modelSource.isEmpty() && context != null) {
            modelSource = context.modelSource();
        }
        summary.put("modelSource", modelSource.isEmpty() ? "none" : modelSource);

        ObjectNode gate = Json.obj();
        gate.set("summary", summary);
        gate.set("score", report.get("score") == null ? null : report.get("score").deepCopy());
        if (errorCount > 0) {
            ObjectNode blocker = Json.obj();
            blocker.put("code", "QUALITY_SCAN_ERROR");
            blocker.put("severity", "blocker");
            blocker.put("count", errorCount);
            blocker.set("topRules", topRules);
            List<String> labels = new ArrayList<>();
            topRules.forEach(item -> labels.add(item.get("rule").textValue() + "×" + item.get("count").intValue()));
            blocker.put("message", "质检发现 " + errorCount + " 条 error（" + String.join("、", labels) + "）");
            blocker.put("action", "quality");
            gate.set("blocker", blocker);
        } else {
            gate.putNull("blocker");
        }
        if (warningCount > 0) {
            ObjectNode warning = Json.obj();
            warning.put("code", "QUALITY_SCAN_WARNING");
            warning.put("severity", "warning");
            warning.put("count", warningCount);
            warning.put("message", "质检另有 " + warningCount + " 条 warning（不阻断发布）");
            warning.put("action", "quality");
            gate.set("warning", warning);
        } else {
            gate.putNull("warning");
        }
        return gate;
    }

    /** 门禁清单（发布前预检与强制点共用）。 */
    public ObjectNode buildReleaseGate(AssetDefinition asset, JsonNode document) {
        ArrayNode blockers = Json.arr();
        ArrayNode warnings = Json.arr();
        ObjectNode quality = qualityScanGate(asset, document, null);
        if (quality != null) {
            if (JsonValues.isObject(quality.get("blocker"))) {
                blockers.add(quality.get("blocker"));
            }
            if (JsonValues.isObject(quality.get("warning"))) {
                warnings.add(quality.get("warning"));
            }
        }

        ValidationReport assetCheck = null;
        ValidationReport templateCheck = null;
        try {
            JsonNode template = assetStore.loadTemplate(asset);
            assetCheck = TemplateDrivenGraphValidator.validate(document, template);
            templateCheck = X6GraphTemplateValidator.validateGraph(template, document);
        } catch (RuntimeException error) {
            ObjectNode blocker = Json.obj();
            blocker.put("code", "TEMPLATE_UNAVAILABLE");
            blocker.put("severity", "blocker");
            blocker.put("count", 1);
            blocker.put("message", error.getMessage());
            blocker.put("action", "quality");
            blockers.add(blocker);
        }
        if (assetCheck != null && !assetCheck.valid()) {
            blockers.add(validationBlocker("ASSET_VALIDATION_FAILED", assetCheck.errorCount(), "资产校验未通过"));
        }
        if (templateCheck != null && !templateCheck.valid()) {
            blockers.add(validationBlocker("TEMPLATE_VALIDATION_FAILED", templateCheck.errorCount(), "模板校验未通过"));
        }

        ObjectNode gate = Json.obj();
        gate.put("passed", blockers.isEmpty());
        gate.put("checkedAt", Timestamps.now());
        gate.set("blockers", blockers);
        gate.set("warnings", warnings);
        // 与 /quality/scan 同源：摘要 + 评分（预览弹框与门禁共用同一口径）
        if (quality != null && JsonValues.isObject(quality.get("summary"))) {
            ObjectNode summary = ((ObjectNode) quality.get("summary")).deepCopy();
            summary.set("score", quality.get("score") == null ? null : quality.get("score").deepCopy());
            gate.set("quality", summary);
        } else {
            gate.putNull("quality");
        }
        return gate;
    }

    /**
     * 门禁 TOP 规则：{@code rule} 为「ruleId + 空格 + 标题（无标题时用 code）」，
     * 按条数倒序、同数保持首次出现顺序（{@code List#sort} 与 JS {@code Array#sort} 同为稳定排序），
     * 最多 {@value #QUALITY_GATE_TOP_RULES} 条。前端把该串直接显示在发布拦截弹框里。
     */
    private static ArrayNode topIssueRules(JsonNode findings) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (JsonNode finding : findings) {
            if (!"error".equals(JsonValues.asText(finding.get("severity")))) {
                continue;
            }
            String title = JsonValues.asText(finding.get("title"));
            String label = JsonValues.asText(finding.get("ruleId")) + " "
                    + (title.isEmpty() ? JsonValues.asText(finding.get("code")) : title);
            counts.merge(label, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> ordered = new ArrayList<>(counts.entrySet());
        ordered.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        ArrayNode result = Json.arr();
        for (Map.Entry<String, Integer> entry : ordered.subList(0, Math.min(ordered.size(), QUALITY_GATE_TOP_RULES))) {
            ObjectNode item = Json.obj();
            item.put("rule", entry.getKey());
            item.put("count", entry.getValue());
            result.add(item);
        }
        return result;
    }

    private ObjectNode validationBlocker(String code, int count, String label) {
        ObjectNode blocker = Json.obj();
        blocker.put("code", code);
        blocker.put("severity", "blocker");
        blocker.put("count", count);
        blocker.put("message", label + "（" + count + " 项）");
        blocker.put("action", "quality");
        return blocker;
    }

    /** 发布被门禁拦下时抛出的异常，响应体带 blockers 明细。 */
    public static void throwReleaseGate(ArrayNode blockers) {
        ObjectNode details = Json.obj();
        details.set("blockers", blockers);
        throw new GraphBuilderException("ORG_GRAPH_RELEASE_GATE_BLOCKED",
                "发布门禁未通过（" + blockers.size() + " 项阻断）", 409).withDetails(details);
    }

    /** GET /quality/ignores 的响应体：{@code {assetId, store, active, activeRuleIds, activeFindingIds}}。 */
    public ObjectNode listIgnores(AssetDefinition asset) {
        ObjectNode active = QualityIgnores.listActive(asset.storageDir(), Instant.now());
        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.set("store", QualityIgnores.load(asset.storageDir()));
        result.set("active", active);
        result.set("activeRuleIds", active.get("ruleIds").deepCopy());
        result.set("activeFindingIds", active.get("findingIds").deepCopy());
        return result;
    }

    /** POST /quality/ignores 的响应体：{@code {action, kind, entry, store, active, activeRuleIds, activeFindingIds}}。 */
    public ObjectNode updateIgnores(AssetDefinition asset, ObjectNode body) {
        String action = JsonValues.trimmedField(body, "action");
        if (action.isEmpty()) {
            action = "add";
        }
        String kind = "finding".equals(JsonValues.trimmedField(body, "kind")) ? "finding" : "rule";
        boolean removing = "remove".equals(action);
        QualityIgnores.IgnoreResult result = switch (kind + ":" + (removing ? "remove" : "add")) {
            case "rule:add" -> QualityIgnores.addRuleIgnore(asset.storageDir(), body);
            case "rule:remove" -> QualityIgnores.removeRuleIgnore(asset.storageDir(), body);
            case "finding:add" -> QualityIgnores.addFindingIgnore(asset.storageDir(), body);
            default -> QualityIgnores.removeFindingIgnore(asset.storageDir(), body);
        };
        ObjectNode active = QualityIgnores.listActive(asset.storageDir(), Instant.now());
        ObjectNode response = Json.obj();
        response.put("action", removing ? "removed" : "added");
        response.put("kind", kind);
        response.set("entry", result.entry());
        response.set("store", result.store());
        response.set("active", active);
        response.set("activeRuleIds", active.get("ruleIds").deepCopy());
        response.set("activeFindingIds", active.get("findingIds").deepCopy());
        return response;
    }

    /**
     * POST /quality/scan 的响应体（不含 {@code {success,data}} 外壳）。
     *
     * <p>与 Node 侧一致：报告体 + LLM 语义追加项 + 服务端分页（offset/limit，默认 500、上限 2000）
     * + filters 回显 + 规则清单 + 豁免存储 + 源表来源标注 + 缓存命中标记 + 语义规则执行状态。
     *
     * <p>{@code cacheHit} 的键位随命中与否变化，这不是笔误而是 {@code Object.assign} 的直接后果：
     * 命中时 {@code scanQualityCached} 已把 {@code cacheHit} 追加到报告体末尾（{@code changes} 之后），
     * 后面再 {@code put} 只是原位覆盖；未命中时报告体没有这个键，才落到响应的最后。
     * 落盘的 {@code latest.json} 同样会带上它。
     */
    public ObjectNode scanEndpoint(AssetDefinition asset, ObjectNode body) {
        rejectVersionScope(body);
        // 只有带 nodes 数组的文档才算「调用方自带文档」，否则回落当前草稿（与 Node 的 ctx.document 一致）
        JsonNode document = JsonValues.isArray(body.path("document").get("nodes"))
                ? body.get("document")
                : assetStore.loadDraft(asset);
        QualityContext context = resolveContext(asset, document, body.get("model"));
        if (context.model() == null && document == null) {
            throw new GraphBuilderException(ErrorCodes.QUALITY_NO_DATA, "没有可质检的源模型或图谱", 404);
        }
        JsonNode llmFlag = body.get("llm");
        boolean llm = !JsonValues.isBoolean(llmFlag) || llmFlag.booleanValue();

        AppLogger.Timer qualityTimer = LOG.timer();
        CachedScan cached = scanCached(asset, document, context, llm, false);
        // LLM 语义规则（源表层 R01–R04）：随质检自动执行，全部 warning 不阻断，按 digest 缓存结果
        QualitySemantic.Result semantic = null;
        ObjectNode merged = cached.report();
        if (context.model() != null && llm) {
            semantic = QualitySemantic.run(context.model(), semanticOptions(asset));
            merged = QualityScan.appendFindings(new QualityScan.Result(merged, cached.findings()),
                    semantic.findings()).report();
        }

        ObjectNode filters = JsonValues.isObject(body.get("filters"))
                ? (ObjectNode) body.get("filters") : Json.obj();
        // 质检结果落盘：只认「全量扫描」（首屏/刷新/手动重扫），翻页与筛选不重复写盘
        if (!JsonValues.truthy(body.get("offset")) && !hasFilter(filters)) {
            try {
                ObjectNode meta = Json.obj();
                meta.put("documentDigest", document == null ? "" : GraphDigests.documentDigest(document));
                meta.put("modelSource", context.modelSource());
                meta.put("modelDerived", context.modelDerived());
                assetStore.saveScanReport(asset, merged, meta);
            } catch (RuntimeException error) {
                LOG.warn("质检结果落盘失败（不阻塞返回）",
                        AppLog.fields().error("error", error).build());
            }
        }

        List<JsonNode> findings = new ArrayList<>();
        merged.path("findings").forEach(findings::add);
        findings = filterFindings(findings, filters);

        int total = findings.size();
        int offset = Math.max(body.path("offset").asInt(0), 0);
        int limit = Math.min(Math.max(body.path("limit").asInt(500), 1), 2000);
        List<JsonNode> page = offset >= total ? List.of()
                : findings.subList(offset, Math.min(offset + limit, total));
        int consumed = offset + page.size();
        // 只认「全量扫描」（首屏/刷新/手动重扫）：翻页与筛选是同一份结果的切片，不必各记一行
        if (!JsonValues.truthy(body.get("offset")) && !hasFilter(filters)) {
            qualityTimer.info("质量扫描完成", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("modelSource", context.modelSource())
                    .put("llm", llm)
                    .put("semanticFindings", (long) (semantic == null ? 0 : semantic.findings().size()))
                    // Node 写的是 semantic.status，而 run() 的返回值里根本没有这个顶层键
                    // ⇒ 跑过语义规则时该键的值是 undefined，被 JSON.stringify 整个丢掉
                    .putIfPresent("semanticStatus", semantic == null ? "skipped" : null)
                    .put("findings", (long) total)
                    .build());
        }

        ArrayNode pageNode = Json.arr();
        page.forEach(pageNode::add);
        merged.set("findings", pageNode);
        merged.put("totalFindings", total);
        merged.put("returned", page.size());
        merged.put("offset", offset);
        merged.put("limit", limit);
        merged.put("hasMore", consumed < total);
        if (consumed < total) {
            merged.put("nextOffset", consumed);
        } else {
            merged.putNull("nextOffset");
        }
        merged.set("filters", filters.deepCopy());
        merged.set("rules", Json.mapper().valueToTree(QualityRules.listRules(null, null, null, false)));
        merged.set("ignoreStore", QualityIgnores.load(asset.storageDir()));
        // 源表来源与缓存命中：前端据此提示「源表来源 / 是否走反推」
        merged.put("modelSource", context.modelSource());
        merged.put("modelDerived", context.modelDerived());
        merged.put("cacheHit", cached.cacheHit());
        if (semantic == null) {
            merged.putNull("semantic");
        } else {
            ObjectNode semanticNode = Json.obj();
            semanticNode.put("llmAvailable", semantic.llmAvailable());
            semanticNode.put("promptVersion", semantic.promptVersion());
            semanticNode.set("rules", semantic.rulesJson());
            merged.set("semantic", semanticNode);
        }
        return merged;
    }

    /**
     * {@code Object.keys(filters).some(...)}：值为 undefined / null / 空串 / 空数组时不算筛选。
     * 其余任何值（含 {@code 0}、{@code false}、空对象）都会让本次扫描跳过落盘。
     */
    private static boolean hasFilter(ObjectNode filters) {
        Iterator<Map.Entry<String, JsonNode>> fields = filters.fields();
        while (fields.hasNext()) {
            JsonNode value = fields.next().getValue();
            if (value == null || value.isNull() || value.isMissingNode()) {
                continue;
            }
            if (value.isTextual() && value.textValue().isEmpty()) {
                continue;
            }
            if (value.isArray() && value.isEmpty()) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static List<JsonNode> filterFindings(List<JsonNode> findings, ObjectNode filters) {
        List<JsonNode> result = findings;
        result = filterBy(result, filters.get("layer"), finding -> JsonValues.asText(finding.get("layer")));
        result = filterBy(result, filters.get("severity"), finding -> JsonValues.asText(finding.get("severity")));
        result = filterBy(result, filters.get("ruleId"), finding -> JsonValues.asText(finding.get("ruleId")));
        String keyword = JsonValues.asText(filters.get("keyword")).toLowerCase();
        if (!keyword.isEmpty()) {
            result = result.stream()
                    .filter(finding -> (JsonValues.asText(finding.get("title")) + " "
                            + JsonValues.asText(finding.get("message")) + " "
                            + JsonValues.asText(finding.get("code"))).toLowerCase().contains(keyword))
                    .toList();
        }
        return result;
    }

    private static List<JsonNode> filterBy(List<JsonNode> findings, JsonNode filter,
                                           java.util.function.Function<JsonNode, String> valueOf) {
        if (filter == null || filter.isNull()
                || (filter.isTextual() && filter.textValue().isEmpty())
                || (filter.isArray() && filter.isEmpty())) {
            return findings;
        }
        List<String> allowed = new ArrayList<>();
        if (filter.isArray()) {
            filter.forEach(item -> allowed.add(JsonValues.asText(item)));
        } else {
            allowed.add(JsonValues.asText(filter));
        }
        return findings.stream().filter(finding -> allowed.contains(valueOf.apply(finding))).toList();
    }

    // ── 增强提议（N07）与审核工作台（批次 2B-1）──

    /**
     * 提议生成主体：同步路由与异步任务共用，对应 Node 的 {@code runEnhanceProposals}。
     *
     * <p>四步串起来的顺序不能换，因为落盘与审核会话都吃「筛选之后」的报告，而响应里的
     * {@code scan} 块吃「语义追加之前」的报告：
     * <ol>
     *   <li>确定性扫描（<b>不走缓存</b>——提议要的是当下这一份，缓存命中会把上一次的结论
     *       带进提议与审核会话）；</li>
     *   <li>有源表时追加 LLM 语义项，并把未筛选的完整口径落盘 {@code scans/latest.json}；</li>
     *   <li>按 {@code body.filters} 的 severity / ruleId 收窄生成范围；</li>
     *   <li>{@code propose} → 落盘 {@code proposals/<id>.json} → {@code createReview}
     *       落盘 {@code reviews/<id>.json}。</li>
     * </ol>
     *
     * <p>两处照抄 Node 的「不精确」：扫描时不传 {@code modelSource} 与 {@code modelDerived}
     * （于是报告里的 {@code modelSource} 恒退化成 {@code draft}/{@code none}、源表层计分恒不跳过），
     * 真实的来源标注由落盘 meta 覆盖回去。这两处都不影响响应体，但影响 {@code latest.json}
     * 里报告自带的 {@code modelDerived}，所以不能自作主张补齐。
     *
     * @param notify 进度回调，可为 null（同步路由就不给）
     */
    public ObjectNode runEnhanceProposals(AssetDefinition asset, ObjectNode body, JsonNode document,
                                          QualityContext context, EnhanceProposals.ProgressListener notify) {
        EnhanceProposals.ProgressListener listener = notify == null ? progress -> {
        } : notify;
        listener.onProgress(enhanceProgress(2, "scan", "正在执行质检"));

        QualityScan.Result scanResult = scan(asset, document, context.model(), null, false,
                context.modelDerived(), null);
        ObjectNode scanReport = scanResult.report();
        ObjectNode reportBase = scanReport;
        if (context.model() != null) {
            listener.onProgress(enhanceProgress(6, "semantic", "正在执行 LLM 语义质检"));
            QualitySemantic.Result semantic = QualitySemantic.run(context.model(), semanticOptions(asset));
            reportBase = QualityScan.appendFindings(new QualityScan.Result(scanReport, scanResult.findings()),
                    semantic.findings()).report();
        }

        // 质检结果随提议一起落盘（未筛选的完整口径），与提议/审核任务保持同一份
        try {
            ObjectNode meta = Json.obj();
            meta.put("documentDigest", document == null ? "" : GraphDigests.documentDigest(document));
            meta.put("modelSource", context.modelSource());
            meta.put("modelDerived", context.modelDerived());
            assetStore.saveScanReport(asset, reportBase, meta);
        } catch (RuntimeException error) {
            LOG.warn("质检结果落盘失败（不阻塞提议生成）",
                    AppLog.fields().error("error", error).build());
        }

        // 生成范围：只针对选定的严重度 / 规则类型（两个维度任一非空即算收窄）
        ObjectNode filters = JsonValues.isObject(body.get("filters")) ? (ObjectNode) body.get("filters") : null;
        boolean scoped = filters != null
                && (isNonEmptyArray(filters.get("severity")) || isNonEmptyArray(filters.get("ruleId")));
        if (scoped) {
            reportBase = QualityScan.filterReport(reportBase, filterList(filters.get("severity")),
                    filterList(filters.get("ruleId")), filterList(filters.get("layer")));
        }

        listener.onProgress(enhanceProgress(8, "proposals", "正在生成增强提议"));
        ObjectNode report = EnhanceProposals.propose(new EnhanceProposals.Options(
                context.model(), document, loadTemplateOrNull(asset), reportBase, asset.assetId(),
                enhanceLlm(), jsOptions(body.get("options")), null, null,
                inner -> listener.onProgress(mappedProgress(inner))));

        try {
            assetStore.saveProposalReport(asset, report);
        } catch (RuntimeException error) {
            LOG.warn("提议报告落盘失败（不阻塞返回）",
                    AppLog.fields().error("error", error).build());
        }

        ObjectNode baseline = Json.obj();
        copyIfPresent(reportBase, baseline, "scanId");
        copyIfPresent(reportBase.path("summary"), baseline, "byRule");
        copyIfPresent(reportBase.path("summary"), baseline, "findingCount");
        ObjectNode session = ReviewStore.createReview(assetStore.reviewsDir(asset), null, report,
                asset.assetId(), jsOperator(body), null, baseline, null);

        ObjectNode response = Json.obj();
        response.put("proposalId", JsonValues.jsText(report.get("proposalId")));
        response.put("reviewId", JsonValues.jsText(session.get("reviewId")));
        response.set("llm", report.get("llm").deepCopy());
        response.set("summary", report.get("summary").deepCopy());
        response.set("proposals", report.get("proposals").deepCopy());
        if (scoped) {
            response.set("filters", filters.deepCopy());
        } else {
            response.putNull("filters");
        }
        response.set("findings", copyOf(reportBase.path("summary").get("findingCount")));
        // scan 块刻意取「语义追加之前」那份：前端用它显示本次提议对应的原始扫描口径
        ObjectNode scan = Json.obj();
        copyIfPresent(scanReport, scan, "scanId");
        copyIfPresent(scanReport, scan, "generatedAt");
        copyIfPresent(scanReport, scan, "summary");
        copyIfPresent(scanReport, scan, "sourceDigest");
        copyIfPresent(scanReport, scan, "semanticDigest");
        response.set("scan", scan);
        ObjectNode sessionNode = Json.obj();
        sessionNode.put("reviewId", JsonValues.jsText(session.get("reviewId")));
        sessionNode.set("stats", session.get("stats").deepCopy());
        response.set("session", sessionNode);
        return response;
    }

    /**
     * {@code POST /enhance/proposals}：同步返回提议，或 {@code body.async} 为真时登记任务后立即返回。
     *
     * <p>异步分支的存在理由与 Node 一致：LLM 提议耗时长，同步等会撞上网关的长连接超时，
     * 所以 POST 只回 {@code {taskId, status:'running'}}，前端轮询 {@code /enhance/proposals/task}。
     */
    public ObjectNode enhanceEndpoint(AssetDefinition asset, ObjectNode body) {
        rejectVersionScope(body);
        JsonNode document = JsonValues.isArray(body.path("document").get("nodes"))
                ? body.get("document")
                : assetStore.loadDraft(asset);
        QualityContext context = resolveContext(asset, document, body.get("model"));
        if (context.model() == null && document == null) {
            throw new GraphBuilderException(ErrorCodes.QUALITY_NO_DATA, "没有可增强的源模型或图谱", 404);
        }
        if (!JsonValues.truthy(body.get("async"))) {
            return runEnhanceProposals(asset, body, document, context, null);
        }
        String taskId = enhanceTasks.create(asset.assetId());
        enhanceTasks.submit(taskId, () -> {
            try {
                return runEnhanceProposals(asset, body, document, context,
                        progress -> enhanceTasks.recordProgress(taskId, progress));
            } catch (RuntimeException error) {
                // Node 侧从 console.error 降成了 warn：任务失败由 failEnhanceTask 落进任务表，
                // 前端轮询就能看到，日志这行只是排障线索
                LOG.warn("异步提议生成失败", AppLog.fields().error("error", error).build());
                throw error;
            }
        });
        ObjectNode started = Json.obj();
        started.put("taskId", taskId);
        started.put("status", "running");
        return started;
    }

    /** {@code GET /enhance/proposals/task}：轮询任务。taskId 不 trim（空白 ID 直接 404）。 */
    public ObjectNode enhanceTask(String taskId) {
        String id = taskId == null ? "" : taskId;
        if (id.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.TASK_ID_REQUIRED, "缺少 taskId 参数", 400);
        }
        ObjectNode task = enhanceTasks.poll(id);
        if (task == null) {
            throw new GraphBuilderException(ErrorCodes.TASK_NOT_FOUND, "任务不存在或已过期：" + id, 404);
        }
        return task;
    }

    /** {@code GET /reviews}：该资产的审核会话清单（按 updatedAt 倒序）。 */
    public ObjectNode listReviews(AssetDefinition asset) {
        ObjectNode response = Json.obj();
        response.put("asset", asset.assetId());
        ArrayNode reviews = Json.arr();
        ReviewStore.listReviews(assetStore.reviewsDir(asset), null).forEach(reviews::add);
        response.set("reviews", reviews);
        return response;
    }

    /** {@code GET /review-session}：单个审核会话全文（含 items 与 log）。 */
    public ObjectNode reviewSession(AssetDefinition asset, String reviewId) {
        String id = reviewId == null ? "" : reviewId;
        if (id.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_ID_REQUIRED, "缺少 reviewId 参数", 400);
        }
        ObjectNode session = ReviewStore.loadReview(assetStore.reviewsDir(asset), null, id);
        if (session == null) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_NOT_FOUND, "审核会话不存在：" + id, 404);
        }
        return session;
    }

    /**
     * {@code POST /reviews/decide}：批量决策并落盘。
     *
     * <p>{@code decisions} 不是数组时按空数组处理（Node 的 {@code Array.isArray(...) ? ... : []}），
     * 于是「没带 decisions」与「带了一坨非法值」都返回 200 + 零改动，而不是 400。
     */
    public ObjectNode reviewDecide(AssetDefinition asset, ObjectNode body) {
        // Node: String(body.reviewId || '')——先做 || 兜底再转字符串，所以缺字段得到空串而不是 "undefined"
        String reviewId = JsonValues.truthy(body.get("reviewId"))
                ? JsonValues.jsString(body.get("reviewId")) : "";
        if (reviewId.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_ID_REQUIRED, "缺少 reviewId 字段", 400);
        }
        Path reviewsDir = assetStore.reviewsDir(asset);
        ObjectNode session = ReviewStore.loadReview(reviewsDir, null, reviewId);
        if (session == null) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_NOT_FOUND, "审核会话不存在：" + reviewId, 404);
        }
        JsonNode decisions = JsonValues.isArray(body.get("decisions")) ? body.get("decisions") : Json.arr();
        ReviewStore.DecideResult decided =
                ReviewStore.decideReview(reviewsDir, null, session, decisions, jsOperator(body), true);

        ObjectNode response = Json.obj();
        response.put("reviewId", reviewId);
        response.set("session", decided.session());
        response.set("updated", copyOf(decided.result().get("updated")));
        response.set("ignored", copyOf(decided.result().get("ignored")));
        response.set("byDecision", copyOf(decided.result().get("byDecision")));
        response.set("stats", copyOf(decided.session().get("stats")));
        return response;
    }

    /**
     * {@code POST /reviews/apply}：把审核决策落地到源表与图谱，可选写回草稿。
     *
     * <p>四步与 Node 路由严格同序，顺序本身就是契约：
     * <ol>
     *   <li>{@code reviewId} 缺失 → 400；会话读不到 → 404；</li>
     *   <li>带 {@code decisions} 时先 {@code decideReview(save:true)} 落盘，再应用——
     *       于是「决策 + 应用」一次请求内完成，会话文件里留下的是决策后的状态；</li>
     *   <li>{@code loadQualityContext}：{@code scope=version} 的 400 发生在<b>会话校验之后</b>，
     *       所以「会话不存在 + scope=version」报的是 404 而不是 400；</li>
     *   <li>{@code applyReview} → 满足保存条件时加锁写草稿与会话。</li>
     * </ol>
     *
     * <p>三处 JS 语义照抄：
     * <ul>
     *   <li>{@code body.save !== false}：只有<b>字面量 false</b> 关闭保存，缺省 / null / 0 都算开启；</li>
     *   <li>{@code !!result.document}：无文档（纯源表补丁）时 {@code saved=false}，
     *       即使一条补丁都没应用（{@code actionable=0}）只要有文档就<b>照样写盘</b>——
     *       Node 的判定只看 document，不看 summary；</li>
     *   <li>{@code saveDraft} 会就地改写 {@code result.document}（补 metadata.status /
     *       updated_at / 默认名、合并 review_log），响应里的 {@code document} 必须是<b>改写后</b>的
     *       那一份，所以响应体在锁内、保存之后才组装。</li>
     * </ul>
     *
     * <p>两种响应的键序差一个 {@code modelDigest}（仅 {@code saved=false} 分支有），
     * 这是 Node 两个对象字面量的原样差异，不是笔误——前端按 key 取值不受影响，
     * 但对拍要求逐字节一致，故这里也分两条路径写。
     */
    public ObjectNode applyEndpoint(AssetDefinition asset, ObjectNode body) {
        String reviewId = JsonValues.truthy(body.get("reviewId"))
                ? JsonValues.jsString(body.get("reviewId")) : "";
        if (reviewId.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_ID_REQUIRED, "缺少 reviewId 字段", 400);
        }
        Path reviewsDir = assetStore.reviewsDir(asset);
        ObjectNode session = ReviewStore.loadReview(reviewsDir, null, reviewId);
        if (session == null) {
            throw new GraphBuilderException(ErrorCodes.REVIEW_NOT_FOUND, "审核会话不存在：" + reviewId, 404);
        }
        if (isNonEmptyArray(body.get("decisions"))) {
            session = ReviewStore.decideReview(reviewsDir, null, session, body.get("decisions"),
                    jsOperator(body), true).session();
        }
        rejectVersionScope(body);
        JsonNode document = JsonValues.isArray(body.path("document").get("nodes"))
                ? body.get("document")
                : assetStore.loadDraft(asset);
        QualityContext context = resolveContext(asset, document, body.get("model"));
        ObjectNode result = ReviewApply.applyReview(new ReviewApply.Options(
                session, context.model(), document, loadTemplateOrNull(asset),
                QualityIgnores.activeRuleIds(asset.storageDir(), Instant.now()),
                QualityIgnores.activeFindingIds(asset.storageDir(), Instant.now()),
                context.modelDerived(), null, null, null));

        ObjectNode savedDocument = JsonValues.asObject(result.get("document"));
        boolean save = !isJsFalse(body.get("save")) && savedDocument != null;
        if (save) {
            return assetStore.withLock(asset.assetId(), () -> {
                assetStore.saveDraft(asset, savedDocument, new AssetStore.SaveOptions(
                        true, false, JsonValues.asObject(result.get("model"))));
                ReviewStore.saveReview(reviewsDir, null, (ObjectNode) result.get("session"));
                return applyResponse(true, reviewId, result);
            });
        }
        return applyResponse(false, reviewId, result);
    }

    /** 两种响应共用的键序；{@code saved=false} 时在 {@code document} 之后多插一个 {@code modelDigest}。 */
    private static ObjectNode applyResponse(boolean saved, String reviewId, ObjectNode result) {
        ObjectNode response = Json.obj();
        response.put("saved", saved);
        response.put("reviewId", reviewId);
        response.set("summary", copyOf(result.get("summary")));
        response.set("warnings", copyOf(result.get("warnings")));
        response.set("applied", copyOf(result.get("applied")));
        response.set("recheck", copyOf(result.get("recheck")));
        JsonNode session = result.get("session");
        response.set("sessionStats", copyOf(session.get("stats")));
        response.set("items", copyOf(session.get("items")));
        response.set("document", copyOf(result.get("document")));
        if (!saved) {
            JsonNode model = result.get("model");
            response.put("modelDigest", JsonValues.truthy(model)
                    ? JsonValues.asText(model.get("canonicalDigest")) : "");
        }
        response.set("sourceDigest", copyOf(result.get("sourceDigest")));
        response.set("semanticDigest", copyOf(result.get("semanticDigest")));
        return response;
    }

    /** Node: {@code value !== false}——只有布尔字面量 false 成立，缺省 / null / 0 都不算。 */
    private static boolean isJsFalse(JsonNode value) {
        return value != null && value.isBoolean() && !value.booleanValue();
    }

    /** 提议生成的模型调用注入点：无可用路由时返回 null，提议退化成纯规则产物。 */
    protected EnhanceProposals.LlmCall enhanceLlm() {
        if (llmClient == null || llmClient.route() == null) {
            return null;
        }
        // Node: callLLMJson(prompt, system, { maxTokens: 12000 })——提议要吐整棵子树，额度比默认值大
        return (taskId, prompt, system) -> llmClient.chat(prompt, system, new LlmClient.Options(12000, 0, 0));
    }

    /** {@code {percent, phase, taskId: null, task: '', done: 0, total: 0, message}}：流水线自己的三段进度。 */
    private static ObjectNode enhanceProgress(int percent, String phase, String message) {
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

    /**
     * 把 {@code propose} 内部的任务级百分比映射到 8%–99% 区间，其余键原样透出。
     *
     * <p>对应 Node 的 {@code Object.assign({}, progress, {percent})}：键序由原对象决定，
     * {@code percent} 原位覆盖（本来就在首位），所以映射后不会多出或挪动键。
     */
    private static ObjectNode mappedProgress(ObjectNode inner) {
        // Node: Number(progress.percent) || 0——NaN（缺键或非数字）先归零再夹到 [0, 100]
        double raw = JsonValues.jsNumber(inner.get("percent"));
        double percent = Math.min(Math.max(Double.isNaN(raw) ? 0d : raw, 0d), 100d);
        ObjectNode mapped = inner.deepCopy();
        mapped.put("percent", (int) Math.min(99L, Math.round(8 + percent * 0.91)));
        return mapped;
    }

    /**
     * {@code loadQualityContext} 的第一道闸：{@code if (opts.scope === 'version') fail(...)}。
     *
     * <p>Node 是**严格相等且不 trim**，所以 {@code scope:" version"} 会落回草稿分支正常质检，
     * 而不是 400。这里此前用 {@code JsonValues.trimmedField}，等于替 Node 多做了一次 trim；
     * `/quality/scan` 与 `/enhance/proposals` 共用 {@code loadQualityContext}，两处一并收敛。
     * 与 {@code /review-state} 的 scope 判定同口径（见 {@code OrgGraphServiceReviewStateTest}）。
     */
    private static void rejectVersionScope(ObjectNode body) {
        JsonNode scope = body == null ? null : body.get("scope");
        if (scope != null && scope.isTextual() && "version".equals(scope.textValue())) {
            throw new GraphBuilderException(ErrorCodes.QUALITY_DRAFT_ONLY,
                    "质检与增强只针对草稿：已发布版本请先「回滚为草稿」（覆盖草稿）再处理", 400);
        }
    }

    /**
     * Node 路由里的 {@code body.operator || 'local'}。
     *
     * <p>这个兜底<b>必须</b>在路由层做，不能交给 {@code ReviewStore}：{@code decideReview} 自己的
     * 缺省是 {@code text(opts.operator) || session.operator || 'local'}，也就是「没传就沿用会话上
     * 一次的操作人」。Node 的路由永远传一个非空串，于是「上一次的操作人」这条分支从路由面上
     * 根本走不到——张三决策完，李四不带 operator 再点一次，会话上的 operator 会变成 local。
     */
    private static String jsOperator(ObjectNode body) {
        return JsonValues.truthy(body.get("operator")) ? JsonValues.jsString(body.get("operator")) : "local";
    }

    /** Node: {@code Array.isArray(value) && value.length}。 */
    private static boolean isNonEmptyArray(JsonNode value) {
        return JsonValues.isArray(value) && !value.isEmpty();
    }

    /** Node: {@code Object.assign({}, body.options || {})}——假值归空对象，且必须交出去一份副本。 */
    private static JsonNode jsOptions(JsonNode value) {
        return JsonValues.truthy(value) ? value.deepCopy() : Json.obj();
    }

    /**
     * JS 的「值为 undefined 时整个键都不出现」：{@code JSON.stringify} 会丢掉这类键，
     * 而 Jackson 的 {@code set(key, null)} 会写成 {@code null}。两者对前端不是一回事。
     */
    private static void copyIfPresent(JsonNode source, ObjectNode target, String key) {
        JsonNode value = source == null ? null : source.get(key);
        if (value != null && !value.isMissingNode()) {
            target.set(key, value.deepCopy());
        }
    }

    private static JsonNode copyOf(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value.deepCopy();
    }

    private JsonNode loadTemplateOrNull(AssetDefinition asset) {
        try {
            return assetStore.loadTemplate(asset);
        } catch (GraphBuilderException error) {
            // 模板不可用时按裸树质检：不阻断，但必须留痕，否则「质检 0 条」会被误读成没问题
            LOG.warn("资产模板不可用，质检按裸树执行", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
            return null;
        }
    }
}
