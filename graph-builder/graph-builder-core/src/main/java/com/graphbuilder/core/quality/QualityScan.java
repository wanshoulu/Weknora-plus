package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.ValidationReport;
import com.graphbuilder.core.template.X6GraphTemplateValidator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 质量扫描引擎（纯函数，零 IO）—— 两层质检：源表 + 图谱。
 *
 * <p>移植自 {@code tools/quality-scan.js}。确定性部分在本类，LLM 语义部分
 * （R01 与 R02/R03/R04 的语义追加项）由 {@code QualitySemantic} 产出后经
 * {@link #appendFindings} 合并，语义项 {@code origin='semantic'} 不参与计分。
 *
 * <pre>
 * source  R02 负例与别名重复 / R03 描述跨功能重复 / R04 别名跨功能重复
 * graph   G01 模板 schema / G02 结构缺陷（自环、未挂树、场景解析失败、层级环与跳级、摘要不一致）
 * </pre>
 *
 * <p>输出 finding 统一形态，ruleId/severity/subject/enhance/suggestion 全部取自
 * {@link QualityRules} 注册表，扫描器不得自行决定严重度。
 */
public final class QualityScan {

    public static final int SCAN_SCHEMA = 1;

    private static final Map<String, Integer> SEVERITY_ORDER = Map.of("error", 0, "warning", 1, "info", 2);
    private static final Map<String, Integer> LAYER_ORDER = Map.of("source", 0, "graph", 1);
    private static final Pattern PATH_INDEX = Pattern.compile("graph\\.(nodes|edges)\\[(\\d+)]");
    private static final Pattern PUNCT =
            Pattern.compile("[\\s,.!?;:'\"()\\[\\]{}<>，。！？；：、“”‘’（）【】《》]");

    private QualityScan() {
    }

    // ── 入参与结果 ──

    /** 增量重扫上下文：{@code previous} 为上一轮报告，{@code changedFuncIds} 为本次变更的功能号。 */
    public record Incremental(ObjectNode previous, List<String> changedFuncIds) {
    }

    /**
     * 扫描入参，对应 Node 侧 {@code scan(options)}。
     *
     * @param model           SourceModel（可选）
     * @param document        GraphDocument（可选）
     * @param template        模板（可选，用于图谱 schema 与类型校验）
     * @param skipDigestCheck 源模型按文档反推而来时置 true（此时摘要比对是自证的，必然误报）
     */
    public record Options(JsonNode model, JsonNode document, JsonNode template, String assetId, String scope,
                          String generatedAt, String scanId, String modelSource, boolean modelDerived,
                          boolean skipDigestCheck, List<String> ignoreRuleIds, List<String> ignoreFindingIds,
                          Incremental incremental) {

        public static Options of(JsonNode model, JsonNode document, JsonNode template) {
            return new Options(model, document, template, null, null, null, null, null, false, false,
                    List.of(), List.of(), null);
        }
    }

    /** 扫描结果：{@code report} 为可直接下发的报告体，{@code findings} 为强类型副本。 */
    public record Result(ObjectNode report, List<QualityFinding> findings) {

        public JsonNode score() {
            return report.get("score");
        }

        public int errorCount() {
            return report.path("summary").path("errorCount").asInt(0);
        }

        public int warningCount() {
            return report.path("summary").path("warningCount").asInt(0);
        }
    }

    // ── 扫描编排 ──

    public static Result scan(Options options) {
        Options opts = options == null ? Options.of(null, null, null) : options;
        ObjectNode model = opts.model() == null ? null : SourceModel.normalize(opts.model());
        JsonNode document = opts.document();
        JsonNode template = opts.template();

        Incremental incremental = null;
        Set<String> changed = null;
        if (opts.incremental() != null && opts.incremental().previous() != null) {
            List<String> changedIds = opts.incremental().changedFuncIds() == null
                    ? List.of() : opts.incremental().changedFuncIds();
            incremental = new Incremental(opts.incremental().previous(), changedIds);
            // JS: new Set(changedFuncIds.map(String))
            Set<String> changedFuncIds = new LinkedHashSet<>();
            for (String id : changedIds) {
                changedFuncIds.add(String.valueOf(id));
            }
            changed = changedFuncIds;
        }
        Emitter emitter = new Emitter(changed);

        SourceContext sourceContext = null;
        if (model != null) {
            sourceContext = buildSourceContext(model);
            scanSource(sourceContext, emitter);
        }
        if (document != null) {
            scanGraph(document, template, emitter);
        }
        if (document != null && model != null && sourceContext != null && !opts.skipDigestCheck()) {
            scanDigest(sourceContext, document, emitter);
        }

        MergedFindings merged = mergeIncremental(emitter.findings, incremental, changed);
        List<QualityFinding> allFindings = sortFindings(merged.findings());

        // 质量豁免：规则级优先，其次单条 finding；豁免只影响活动清单与计数，不改源数据
        Set<String> ignoreRuleIds = trimmedSet(opts.ignoreRuleIds());
        Set<String> ignoreFindingIds = trimmedSet(opts.ignoreFindingIds());
        List<QualityFinding> kept = new ArrayList<>();
        List<QualityFinding> ruleIgnored = new ArrayList<>();
        List<QualityFinding> findingIgnored = new ArrayList<>();
        for (QualityFinding finding : allFindings) {
            if (ignoreRuleIds.contains(finding.ruleId())) {
                ruleIgnored.add(finding);
            } else if (ignoreFindingIds.contains(finding.id())) {
                findingIgnored.add(finding);
            } else {
                kept.add(finding);
            }
        }
        // 指纹失配（目标已变化或问题已修复）：豁免不再生效，但保留记录供 UI 提示
        Set<String> presentIds = new HashSet<>();
        allFindings.forEach(finding -> presentIds.add(finding.id()));
        List<String> staleFindingIds = new ArrayList<>();
        for (String id : ignoreFindingIds) {
            if (!presentIds.contains(id)) {
                staleFindingIds.add(id);
            }
        }

        ObjectNode summary = summarize(kept);
        summary.put("ignoredCount", ruleIgnored.size() + findingIgnored.size());
        ObjectNode ignoredByRule = Json.obj();
        for (QualityFinding finding : ruleIgnored) {
            int current = ignoredByRule.path(finding.ruleId()).asInt(0);
            ignoredByRule.put(finding.ruleId(), current + 1);
        }
        summary.set("ignoredByRule", ignoredByRule);
        summary.put("findingIgnoredCount", findingIgnored.size());

        String generatedAt = trim(opts.generatedAt());
        if (generatedAt.isEmpty()) {
            generatedAt = Timestamps.now();
        }
        String scanId = trim(opts.scanId());
        if (scanId.isEmpty()) {
            scanId = "qs-" + Long.toString(System.currentTimeMillis(), 36) + "-" + randomSuffix();
        }

        ObjectNode layers = Json.obj();
        layers.set("source", layerReport("source", kept, model == null, "NO_SOURCE_MODEL"));
        layers.set("graph", layerReport("graph", kept, document == null, "NO_DOCUMENT"));

        // 评分只基于确定性扫描结果；LLM 语义项由 appendFindings 追加后不重算分数。
        // 源模型为「图反推」时不统计源表层（finding 仍展示，但召回/语义维度标记未评估）。
        ConnectivityMetrics metrics = document == null ? null : QualityScore.connectivityMetrics(document);
        QualityScore.Result score = QualityScore.score(new QualityScore.Input(kept, QualityRules.RULES, metrics,
                layers.get("source").get("skipped").booleanValue() || opts.modelDerived(),
                layers.get("graph").get("skipped").booleanValue()));

        ObjectNode report = Json.obj();
        report.put("schema", SCAN_SCHEMA);
        report.put("scanId", scanId);
        String assetId = trim(opts.assetId());
        if (assetId.isEmpty() && model != null) {
            assetId = JsonValues.trimmedField(model, "assetId");
        }
        report.put("assetId", assetId);
        report.put("scope", resolveScope(opts.scope(), document));
        report.put("generatedAt", generatedAt);
        report.put("sourceDigest", model == null ? "" : JsonValues.asText(model.get("canonicalDigest")));
        // 源表来源：request / draft / staged / version / derived / none
        String modelSource = trim(opts.modelSource());
        report.put("modelSource", modelSource.isEmpty() ? (model != null ? "draft" : "none") : modelSource);
        report.put("modelDerived", opts.modelDerived());
        report.put("pendingDigest", model == null ? "" : JsonValues.asText(model.get("pendingDigest")));
        report.put("semanticDigest", document == null ? "" : GraphProjector.semanticDigest(document));

        ObjectNode incrementalNode = Json.obj();
        incrementalNode.put("enabled", incremental != null);
        incrementalNode.put("changed", changed == null ? 0 : changed.size());
        incrementalNode.put("reused", merged.reused());
        report.set("incremental", incrementalNode);

        report.set("layers", layers);
        report.set("summary", summary);
        ArrayNode findingsNode = Json.arr();
        kept.forEach(finding -> findingsNode.add(finding.toJson()));
        report.set("findings", findingsNode);
        report.set("metrics", metrics == null ? null : QualityScore.metricsJson(metrics));
        report.set("score", score == null ? null : score.json());

        ObjectNode ignores = Json.obj();
        ignores.set("ruleIds", toArray(ignoreRuleIds));
        ignores.set("findingIds", toArray(ignoreFindingIds));
        ignores.put("ignoredCount", summary.get("ignoredCount").intValue());
        ignores.set("ignoredByRule", ignoredByRule);
        ignores.put("findingIgnoredCount", findingIgnored.size());
        ignores.set("staleFindingIds", toArray(staleFindingIds));
        report.set("ignores", ignores);

        report.set("changes", merged.changes());
        return new Result(report, kept);
    }

    /**
     * 将外部 finding（如 LLM 语义规则产物）合并进既有报告：
     * 去重 → 豁免过滤 → 重排 → 重算 summary / layers / stale 豁免。
     */
    public static Result appendFindings(Result base, List<QualityFinding> extra) {
        if (extra == null || extra.isEmpty() || base == null) {
            return base;
        }
        ObjectNode report = base.report().deepCopy();
        List<QualityFinding> merged = new ArrayList<>(base.findings());
        Set<String> seen = new HashSet<>();
        merged.forEach(finding -> seen.add(finding.id()));
        for (QualityFinding finding : extra) {
            if (finding == null || finding.id() == null || finding.id().isEmpty()
                    || !seen.add(finding.id())) {
                continue;
            }
            // 外部追加结果（如 LLM 语义）默认标记为 semantic：不参与计分，且 origin 键落在最后
            merged.add(finding.withOriginAppended("semantic"));
        }
        List<QualityFinding> sorted = sortFindings(merged);

        Set<String> ignoreRuleIds = new LinkedHashSet<>();
        report.path("ignores").path("ruleIds").forEach(node -> ignoreRuleIds.add(JsonValues.asText(node)));
        Set<String> ignoreFindingIds = new LinkedHashSet<>();
        report.path("ignores").path("findingIds").forEach(node -> ignoreFindingIds.add(JsonValues.asText(node)));

        List<QualityFinding> kept = new ArrayList<>();
        Map<String, Integer> ignoredByRule = new LinkedHashMap<>();
        int findingIgnoredCount = 0;
        for (QualityFinding finding : sorted) {
            if (ignoreRuleIds.contains(finding.ruleId())) {
                ignoredByRule.merge(finding.ruleId(), 1, Integer::sum);
            } else if (ignoreFindingIds.contains(finding.id())) {
                findingIgnoredCount += 1;
            } else {
                kept.add(finding);
            }
        }
        ObjectNode summary = summarize(kept);
        summary.put("ignoredCount", ignoredByRule.values().stream().mapToInt(Integer::intValue).sum()
                + findingIgnoredCount);
        ObjectNode ignoredByRuleNode = Json.obj();
        ignoredByRule.forEach(ignoredByRuleNode::put);
        summary.set("ignoredByRule", ignoredByRuleNode);
        summary.put("findingIgnoredCount", findingIgnoredCount);

        ArrayNode findingsNode = Json.arr();
        kept.forEach(finding -> findingsNode.add(finding.toJson()));
        report.set("findings", findingsNode);
        report.set("summary", summary);
        report.set("layers", layersOf(report.get("layers"), kept));

        Set<String> presentIds = new HashSet<>();
        sorted.forEach(finding -> presentIds.add(finding.id()));
        List<String> stale = new ArrayList<>();
        for (String id : ignoreFindingIds) {
            if (!presentIds.contains(id)) {
                stale.add(id);
            }
        }
        ObjectNode ignores = JsonValues.asObject(report.get("ignores"));
        if (ignores != null) {
            ignores.set("staleFindingIds", toArray(stale));
            ignores.put("ignoredCount", summary.get("ignoredCount").intValue());
            ignores.set("ignoredByRule", ignoredByRuleNode);
            ignores.put("findingIgnoredCount", findingIgnoredCount);
        }
        return new Result(report, kept);
    }

    /** 列表页分页前的过滤：severity / ruleId / layer 三个维度，任一命中即保留。 */
    public static ObjectNode filterReport(ObjectNode report, List<String> severities, List<String> ruleIds,
                                         List<String> layers) {
        List<String> severity = asFilterList(severities);
        List<String> ruleId = asFilterList(ruleIds);
        List<String> layer = asFilterList(layers);
        if (severity == null && ruleId == null && layer == null) {
            return report;
        }
        List<QualityFinding> findings = new ArrayList<>();
        ArrayNode filtered = Json.arr();
        for (JsonNode node : report.path("findings")) {
            String nodeSeverity = JsonValues.asText(node.get("severity"));
            String nodeRuleId = JsonValues.asText(node.get("ruleId"));
            String nodeLayer = JsonValues.asText(node.get("layer"));
            if (severity != null && !severity.contains(nodeSeverity)) {
                continue;
            }
            if (ruleId != null && !ruleId.contains(nodeRuleId)) {
                continue;
            }
            if (layer != null && !layer.contains(nodeLayer)) {
                continue;
            }
            filtered.add(node.deepCopy());
            findings.add(findingView(node, nodeSeverity, nodeRuleId, nodeLayer));
        }
        ObjectNode copy = report.deepCopy();
        copy.set("findings", filtered);
        ObjectNode summary = summarize(findings);
        JsonNode previous = report.path("summary");
        summary.put("ignoredCount", previous.path("ignoredCount").asInt(0));
        summary.set("ignoredByRule", previous.has("ignoredByRule")
                ? previous.get("ignoredByRule").deepCopy() : Json.obj());
        summary.put("findingIgnoredCount", previous.path("findingIgnoredCount").asInt(0));
        copy.set("summary", summary);
        copy.set("layers", layersOfJson(report.get("layers"), filtered));
        return copy;
    }

    // ── 源表层 ──

    /** 源表行视图（只保留召回素材与描述所需字段）。 */
    public record SourceRecord(Integer rowNumber, String funcId, String name, String description,
                               List<String> aliases, List<String> negatives,
                               List<String> sameIds, List<String> confusedIds) {
    }

    private record SourceContext(ObjectNode model, List<SourceRecord> records, Set<String> declaredPairs) {
    }

    private static SourceContext buildSourceContext(ObjectNode model) {
        List<SourceRecord> records = new ArrayList<>();
        for (JsonNode row : model.path("rows")) {
            if (!SourceModel.isRenderable(row)) {
                continue;
            }
            records.add(new SourceRecord(
                    row.hasNonNull("rowNumber") ? row.get("rowNumber").intValue() : null,
                    JsonValues.asText(row.get("funcId")),
                    JsonValues.asText(row.get("name")),
                    JsonValues.asText(row.get("description")),
                    JsonValues.stringList(row.get("aliases")),
                    JsonValues.stringList(row.get("negatives")),
                    JsonValues.stringList(row.get("sameIds")),
                    JsonValues.stringList(row.get("confusedIds"))));
        }
        return new SourceContext(model, records, buildDeclaredPairs(records));
    }

    /**
     * 已声明关系对索引（无向，键为 "A|B" 且双向登记）。
     * 源表若已通过「相同功能的功能ID」或「易混淆功能的功能ID」声明 A 与 B 的关系，
     * 说明业务已确认二者的关联语义，R03/R04 应消减不报。
     */
    private static Set<String> buildDeclaredPairs(List<SourceRecord> records) {
        Set<String> pairs = new HashSet<>();
        for (SourceRecord record : records) {
            record.sameIds().forEach(other -> link(pairs, record.funcId(), other));
            record.confusedIds().forEach(other -> link(pairs, record.funcId(), other));
        }
        return pairs;
    }

    private static void link(Set<String> pairs, String left, String right) {
        String first = left == null ? "" : left.trim();
        String second = right == null ? "" : right.trim();
        if (first.isEmpty() || second.isEmpty() || first.equals(second)) {
            return;
        }
        pairs.add(first + "|" + second);
        pairs.add(second + "|" + first);
    }

    private static boolean isDeclaredPair(SourceContext context, String funcIdA, String funcIdB) {
        String left = funcIdA == null ? "" : funcIdA.trim();
        String right = funcIdB == null ? "" : funcIdB.trim();
        if (left.isEmpty() || right.isEmpty()) {
            return false;
        }
        return context.declaredPairs().contains(left + "|" + right);
    }

    /** 归一化：去空白、全角转半角、小写、去首尾标点，用于「重复」判定。 */
    public static String normalizeTerm(String value) {
        String raw = value == null ? "" : value.trim();
        StringBuilder half = new StringBuilder(raw.length());
        for (int index = 0; index < raw.length(); index += 1) {
            char character = raw.charAt(index);
            if (character >= '\uFF01' && character <= '\uFF5E') {
                half.append((char) (character - 0xFEE0));
            } else if (character == '\u3000') {
                half.append(' ');
            } else {
                half.append(character);
            }
        }
        String normalized = half.toString().trim().toLowerCase();
        normalized = PUNCT.matcher(normalized).replaceAll("");
        return normalized;
    }

    private static void scanSource(SourceContext context, Emitter emitter) {
        // R02 负例与别名重复（确定性部分；语义等价由 QualitySemantic 补充）
        for (SourceRecord record : context.records()) {
            Map<String, String> aliasMap = new LinkedHashMap<>();
            for (String alias : record.aliases()) {
                String key = normalizeTerm(alias);
                if (!key.isEmpty()) {
                    aliasMap.putIfAbsent(key, alias.trim());
                }
            }
            List<ObjectNode> conflicts = new ArrayList<>();
            List<String> conflictKeys = new ArrayList<>();
            for (String negative : record.negatives()) {
                String key = normalizeTerm(negative);
                if (key.isEmpty() || !aliasMap.containsKey(key)) {
                    continue;
                }
                ObjectNode conflict = Json.obj();
                conflict.put("negative", negative.trim());
                conflict.put("alias", aliasMap.get(key));
                conflicts.add(conflict);
                conflictKeys.add(normalizeTerm(negative.trim()));
            }
            if (conflicts.isEmpty()) {
                continue;
            }
            ArrayNode values = Json.arr();
            conflicts.forEach(values::add);
            ObjectNode extraValues = Json.obj();
            extraValues.put("mode", "exact");
            extraValues.set("conflicts", values);
            List<String> names = conflicts.stream().map(item -> item.get("negative").textValue()).toList();
            emitter.emit("RECALL_NEGATIVE_ALIAS_CONFLICT", rowTarget(record),
                    "负例与别名重复：" + String.join("、", names),
                    new Extra().discriminator("exact:" + String.join("|", conflictKeys)).values(extraValues));
        }

        // R03 描述跨功能重复（确定性部分；语义相似由 QualitySemantic 补充）
        Map<String, SourceRecord> descOwner = new LinkedHashMap<>();
        for (SourceRecord record : context.records()) {
            String key = normalizeTerm(record.description());
            if (key.isEmpty()) {
                continue;
            }
            SourceRecord owner = descOwner.get(key);
            if (owner == null) {
                descOwner.put(key, record);
                continue;
            }
            // 消减：已声明关系的两个功能共用描述属预期，不再报冲突
            if (isDeclaredPair(context, record.funcId(), owner.funcId())) {
                continue;
            }
            ObjectNode values = Json.obj();
            values.put("mode", "exact");
            values.put("otherFuncId", owner.funcId());
            values.put("otherName", owner.name() == null ? "" : owner.name());
            emitter.emit("CROSS_DESC_CONFLICT", rowTarget(record),
                    "功能描述与「" + displayName(owner) + "」完全相同",
                    new Extra().discriminator("exact:" + owner.funcId()).values(values));
        }

        // R04 别名跨功能重复（确定性部分；语义冲突由 QualitySemantic 补充）
        Map<String, List<AliasClaim>> aliasOwner = new LinkedHashMap<>();
        for (SourceRecord record : context.records()) {
            for (String alias : record.aliases()) {
                String key = normalizeTerm(alias);
                if (key.isEmpty()) {
                    continue;
                }
                List<AliasClaim> claims = aliasOwner.computeIfAbsent(key, ignored -> new ArrayList<>());
                boolean exists = claims.stream().anyMatch(claim -> claim.record() == record);
                if (!exists) {
                    claims.add(new AliasClaim(record, alias.trim()));
                }
            }
        }
        for (Map.Entry<String, List<AliasClaim>> entry : aliasOwner.entrySet()) {
            List<AliasClaim> owners = entry.getValue();
            if (owners.size() < 2) {
                continue;
            }
            // 消减：先剔除「已声明关系」的认领方；剔除后只剩 1 个（或 0 个）则本条消解
            AliasClaim first = owners.get(0);
            List<AliasClaim> pending = new ArrayList<>();
            for (AliasClaim claim : owners.subList(1, owners.size())) {
                if (!isDeclaredPair(context, first.record().funcId(), claim.record().funcId())) {
                    pending.add(claim);
                }
            }
            if (pending.isEmpty()) {
                continue;
            }
            ArrayNode others = Json.arr();
            for (AliasClaim claim : pending) {
                ObjectNode other = Json.obj();
                other.put("funcId", claim.record().funcId());
                other.put("name", claim.record().name() == null ? "" : claim.record().name());
                other.put("alias", claim.alias());
                others.add(other);
            }
            ObjectNode values = Json.obj();
            values.put("mode", "exact");
            values.put("alias", first.alias());
            // 只列出未声明关系的对方，指引人工裁决真正的歧义方
            values.set("others", others);
            values.put("declaredCount", owners.size() - 1 - pending.size());
            List<String> names = owners.stream().map(claim -> displayName(claim.record())).toList();
            emitter.emit("CROSS_ALIAS_CONFLICT", rowTarget(first.record()),
                    "问法「" + first.alias() + "」同时被 " + owners.size() + " 个功能认领："
                            + String.join("、", names),
                    new Extra().discriminator("exact:" + entry.getKey()).values(values));
        }
    }

    private record AliasClaim(SourceRecord record, String alias) {
    }

    private static String displayName(SourceRecord record) {
        return record.name() == null || record.name().isEmpty() ? record.funcId() : record.name();
    }

    private static Map<String, Object> rowTarget(SourceRecord record) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("kind", "row");
        target.put("funcId", record.funcId() == null ? "" : record.funcId().trim());
        target.put("rowNumber", record.rowNumber());
        target.put("nodeTitle", record.name() == null ? "" : record.name().trim());
        return target;
    }

    // ── 图谱层 ──

    private static void scanGraph(JsonNode document, JsonNode template, Emitter emitter) {
        if (document == null || !JsonValues.isArray(document.get("nodes"))
                || !JsonValues.isArray(document.get("edges"))) {
            return;
        }
        List<JsonNode> nodes = items(document.get("nodes"));
        List<JsonNode> edges = items(document.get("edges"));

        // G02 自环边
        for (JsonNode edge : edges) {
            if (!JsonValues.isObject(edge)) {
                continue;
            }
            String source = JsonValues.asText(edge.get("source"));
            String target = JsonValues.asText(edge.get("target"));
            if (!source.isEmpty() && source.equals(target)) {
                Map<String, Object> target_ = new LinkedHashMap<>();
                target_.put("kind", "edge");
                target_.put("edgeId", JsonValues.asText(edge.get("id")));
                target_.put("funcId", "");
                emitter.emit("GRAPH_STRUCTURAL_DEFECT", target_,
                        "边「" + JsonValues.asText(edge.get("id")) + "」两端为同一节点（自环）",
                        new Extra().discriminator("self-loop"));
            }
        }

        // G01 模板字段级校验（类型/枚举/必填）
        if (template != null) {
            try {
                ValidationReport check = X6GraphTemplateValidator.validateGraph(template, document);
                check.getErrors().stream().limit(50).forEach(issue ->
                        emitter.emit("GRAPH_TEMPLATE_SCHEMA", targetFromPath(issue.path(), nodes, edges),
                                (issue.code() == null || issue.code().isEmpty() ? "" : issue.code() + "：")
                                        + trim(issue.message()),
                                new Extra().discriminator(trim(issue.path()) + "|" + trim(issue.code()))));
            } catch (RuntimeException error) {
                emitter.emit("GRAPH_TEMPLATE_SCHEMA", QualityFinding.target("document"),
                        "模板校验无法执行：" + error.getMessage(), new Extra().discriminator("template"));
            }
        }

        // G02 节点未挂到树上（从 ROOT 沿 has_child 不可达，含完全孤立节点）
        List<JsonNode> roots = nodes.stream()
                .filter(node -> JsonValues.isObject(node) && "ROOT".equals(JsonValues.asText(node.get("type"))))
                .toList();
        if (!roots.isEmpty()) {
            Map<String, List<String>> childrenByNode = new LinkedHashMap<>();
            for (JsonNode edge : edges) {
                if (!JsonValues.isObject(edge) || !"has_child".equals(JsonValues.asText(edge.get("type")))) {
                    continue;
                }
                String source = JsonValues.asText(edge.get("source"));
                String target = JsonValues.asText(edge.get("target"));
                if (source.isEmpty() || target.isEmpty()) {
                    continue;
                }
                childrenByNode.computeIfAbsent(source, ignored -> new ArrayList<>()).add(target);
            }
            Set<String> reachable = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            for (JsonNode root : roots) {
                String id = JsonValues.asText(root.get("id"));
                if (id.isEmpty()) {
                    continue;
                }
                reachable.add(id);
                queue.add(id);
            }
            while (!queue.isEmpty()) {
                String current = queue.poll();
                for (String childId : childrenByNode.getOrDefault(current, List.of())) {
                    if (reachable.contains(childId)) {
                        continue;
                    }
                    reachable.add(childId);
                    queue.add(childId);
                }
            }
            for (JsonNode node : nodes) {
                if (!JsonValues.isObject(node)) {
                    continue;
                }
                String id = JsonValues.asText(node.get("id"));
                if (id.isEmpty() || "ROOT".equals(JsonValues.asText(node.get("type"))) || reachable.contains(id)) {
                    continue;
                }
                emitter.emit("GRAPH_STRUCTURAL_DEFECT", nodeTarget(node),
                        "从 ROOT 沿 has_child 无法到达该节点", new Extra().discriminator("disconnected"));
            }
        }

        // G02 场景块无法解析
        for (JsonNode node : nodes) {
            if (!JsonValues.isObject(node) || parseScenes(node)) {
                continue;
            }
            Map<String, Object> target = nodeTarget(node);
            target.put("nodeTitle", nodeTitle(node));
            emitter.emit("GRAPH_STRUCTURAL_DEFECT", target,
                    "properties.scenes 不是合法 JSON 数组", new Extra().discriminator("scene-parse"));
        }

        scanHierarchyEdges(nodes, edges, emitter);
    }

    /**
     * G02 层级边结构检查（has_child 专项）：环检测 + 单父约束。
     *
     * <p>与「从 ROOT 可达性」互补：环挂在 ROOT 可达路径上时 BFS 会正常穿过，可达性检查抓不到；
     * 单父约束也不在可达性语义内（多父仍可从 ROOT 到达）。
     */
    private static void scanHierarchyEdges(List<JsonNode> nodes, List<JsonNode> edges, Emitter emitter) {
        Map<String, JsonNode> nodeById = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            String id = JsonValues.isObject(node) ? JsonValues.asText(node.get("id")) : "";
            if (!id.isEmpty()) {
                nodeById.put(id, node);
            }
        }
        Map<String, List<String>> childrenOf = new LinkedHashMap<>();
        Map<String, List<String>> parentsOf = new LinkedHashMap<>();
        for (JsonNode edge : edges) {
            if (!JsonValues.isObject(edge) || !"has_child".equals(JsonValues.asText(edge.get("type")))) {
                continue;
            }
            String source = JsonValues.asText(edge.get("source"));
            String target = JsonValues.asText(edge.get("target"));
            if (source.isEmpty() || target.isEmpty()) {
                continue;
            }
            childrenOf.computeIfAbsent(source, ignored -> new ArrayList<>()).add(target);
            parentsOf.computeIfAbsent(target, ignored -> new ArrayList<>()).add(source);
        }

        // ① 环检测：has_child 三色标记 DFS，回边即成环
        Map<String, Integer> color = new HashMap<>();
        Set<String> reportedCycles = new HashSet<>();
        for (JsonNode node : nodes) {
            String id = JsonValues.isObject(node) ? JsonValues.asText(node.get("id")) : "";
            if (id.isEmpty()) {
                continue;
            }
            color.putIfAbsent(id, 0);
            if (color.get(id) == 0) {
                visitCycle(id, childrenOf, nodeById, color, reportedCycles, emitter);
            }
        }

        // ② 单父约束：多父且互为祖先 = 跳级边（骨架被平铺），报错；
        //    多父但彼此非祖先 = 横向多父（同名功能跨分支复用），与 graph-extractor 口径一致不报。
        for (Map.Entry<String, List<String>> entry : parentsOf.entrySet()) {
            String targetId = entry.getKey();
            List<String> parents = new ArrayList<>(new LinkedHashSet<>(entry.getValue()));
            if (parents.size() < 2) {
                continue;
            }
            boolean skipLevel = false;
            for (String parentId : parents) {
                for (String otherId : parents) {
                    if (!otherId.equals(parentId) && ancestorsOf(otherId, parentsOf).contains(parentId)) {
                        skipLevel = true;
                        break;
                    }
                }
                if (skipLevel) {
                    break;
                }
            }
            if (!skipLevel) {
                continue;
            }
            List<String> labels = new ArrayList<>();
            parents.forEach(parentId -> labels.add(titleOf(parentId, nodeById)));
            List<String> sorted = new ArrayList<>(parents);
            sorted.sort(Comparator.naturalOrder());
            emitter.emit("GRAPH_STRUCTURAL_DEFECT", nodeTarget(nodeById.get(targetId)),
                    "has_child 存在多父且互为祖先（跳级边）：" + titleOf(targetId, nodeById)
                            + " ← " + String.join(" / ", labels),
                    new Extra().discriminator("multi-parent|" + String.join("|", sorted) + ">" + targetId));
        }
    }

    private static void visitCycle(String startId, Map<String, List<String>> childrenOf,
                                   Map<String, JsonNode> nodeById, Map<String, Integer> color,
                                   Set<String> reportedCycles, Emitter emitter) {
        Deque<Frame> stack = new ArrayDeque<>();
        List<Frame> ordered = new ArrayList<>();
        Frame start = new Frame(startId);
        stack.push(start);
        ordered.add(start);
        color.put(startId, 1);
        while (!stack.isEmpty()) {
            Frame frame = stack.peek();
            List<String> children = childrenOf.getOrDefault(frame.id, List.of());
            if (frame.next >= children.size()) {
                color.put(frame.id, 2);
                stack.pop();
                ordered.remove(ordered.size() - 1);
                continue;
            }
            String childId = children.get(frame.next);
            frame.next += 1;
            Integer childColor = color.get(childId);
            if (childColor != null && childColor == 1) {
                // 回边：从 childId 到栈顶即环体，按节点集合归一避免同一环重复上报
                int startIndex = -1;
                for (int index = 0; index < ordered.size(); index += 1) {
                    if (ordered.get(index).id.equals(childId)) {
                        startIndex = index;
                        break;
                    }
                }
                List<String> cycleIds = new ArrayList<>();
                for (int index = Math.max(startIndex, 0); index < ordered.size(); index += 1) {
                    cycleIds.add(ordered.get(index).id);
                }
                List<String> signatureParts = new ArrayList<>(cycleIds);
                signatureParts.sort(Comparator.naturalOrder());
                String signature = String.join("|", signatureParts);
                if (reportedCycles.add(signature)) {
                    List<String> labels = new ArrayList<>();
                    cycleIds.forEach(id -> labels.add(titleOf(id, nodeById)));
                    labels.add(titleOf(childId, nodeById));
                    emitter.emit("GRAPH_STRUCTURAL_DEFECT", nodeTarget(nodeById.get(childId)),
                            "has_child 存在环：" + String.join(" → ", labels),
                            new Extra().discriminator("cycle|" + signature));
                }
                continue;
            }
            if (childColor == null || childColor == 0) {
                color.put(childId, 1);
                Frame child = new Frame(childId);
                stack.push(child);
                ordered.add(child);
            }
        }
    }

    private static final class Frame {
        private final String id;
        private int next;

        private Frame(String id) {
            this.id = id;
        }
    }

    private static Set<String> ancestorsOf(String nodeId, Map<String, List<String>> parentsOf) {
        Set<String> seen = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(parentsOf.getOrDefault(nodeId, List.of()));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!seen.add(current)) {
                continue;
            }
            queue.addAll(parentsOf.getOrDefault(current, List.of()));
        }
        return seen;
    }

    private static String titleOf(String id, Map<String, JsonNode> nodeById) {
        JsonNode node = nodeById.get(id);
        if (node == null) {
            return id;
        }
        String title = nodeTitle(node);
        return title.isEmpty() ? id : title;
    }

    /** G02 文档摘要一致性：源表已修改但图谱未重建。 */
    private static void scanDigest(SourceContext context, JsonNode document, Emitter emitter) {
        if (!JsonValues.isArray(document.get("nodes"))) {
            return;
        }
        String bound = JsonValues.trimmedField(document.path("metadata"), "sourceDigest");
        String current = JsonValues.asText(context.model().get("canonicalDigest"));
        if (!bound.isEmpty() && !bound.equals(current)) {
            emitter.emit("GRAPH_STRUCTURAL_DEFECT", QualityFinding.target("document"),
                    "文档绑定摘要与当前源模型不一致（源表已修改但图谱未重建）",
                    new Extra().discriminator("digest"));
        }
    }

    private static Map<String, Object> targetFromPath(String path, List<JsonNode> nodes, List<JsonNode> edges) {
        Matcher matcher = PATH_INDEX.matcher(path == null ? "" : path);
        if (matcher.find()) {
            int index = Integer.parseInt(matcher.group(2));
            if ("nodes".equals(matcher.group(1)) && index < nodes.size()) {
                Map<String, Object> target = new LinkedHashMap<>();
                target.put("kind", "node");
                target.put("nodeId", JsonValues.asText(nodes.get(index).get("id")));
                target.put("funcId", funcIdOf(nodes.get(index)));
                return target;
            }
            if ("edges".equals(matcher.group(1)) && index < edges.size()) {
                Map<String, Object> target = new LinkedHashMap<>();
                target.put("kind", "edge");
                target.put("edgeId", JsonValues.asText(edges.get(index).get("id")));
                target.put("funcId", "");
                return target;
            }
        }
        return QualityFinding.target("document");
    }

    private static Map<String, Object> nodeTarget(JsonNode node) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("kind", "node");
        target.put("nodeId", node == null ? "" : JsonValues.asText(node.get("id")));
        target.put("funcId", funcIdOf(node));
        return target;
    }

    private static String funcIdOf(JsonNode node) {
        return node == null ? "" : JsonValues.trimmedField(node.path("properties"), "func_id");
    }

    private static String nodeTitle(JsonNode node) {
        if (node == null) {
            return "";
        }
        JsonNode properties = node.path("properties");
        String title = JsonValues.trimmedField(properties, "title");
        if (!title.isEmpty()) {
            return title;
        }
        String name = JsonValues.trimmedField(properties, "name");
        return name.isEmpty() ? JsonValues.asText(node.get("id")).trim() : name;
    }

    /** properties.scenes 是否为合法 JSON 数组（缺省视为合法的空数组）。 */
    private static boolean parseScenes(JsonNode node) {
        JsonNode raw = node.path("properties").get("scenes");
        if (raw == null || raw.isNull() || (raw.isTextual() && raw.textValue().isEmpty())) {
            return true;
        }
        if (raw.isArray()) {
            return true;
        }
        try {
            return Json.read(String.valueOf(raw.isTextual() ? raw.textValue() : raw.asText())).isArray();
        } catch (RuntimeException error) {
            return false;
        }
    }

    // ── emitter ──

    /** emit 的可选附加项：discriminator / values / title / suggestion / vars。 */
    public static final class Extra {
        private String discriminator;
        private ObjectNode values;
        private String title;
        private String suggestion;
        private Map<String, String> vars = Map.of();

        public Extra discriminator(String value) {
            this.discriminator = value;
            return this;
        }

        public Extra values(ObjectNode value) {
            this.values = value;
            return this;
        }

        public Extra title(String value) {
            this.title = value;
            return this;
        }

        public Extra suggestion(String value) {
            this.suggestion = value;
            return this;
        }

        public Extra vars(Map<String, String> value) {
            this.vars = value == null ? Map.of() : value;
            return this;
        }
    }

    private static final class Emitter {
        private final List<QualityFinding> findings = new ArrayList<>();
        private final Set<String> seen = new HashSet<>();
        private final Set<String> changed;

        private Emitter(Set<String> changed) {
            this.changed = changed;
        }

        private void emit(String code, Map<String, Object> rawTarget, String message, Extra extra) {
            QualityRule rule = QualityRules.ruleForCode(code);
            if (rule == null) {
                throw new IllegalStateException("质量扫描产生了未注册规则：" + code);
            }
            if (!rule.enabled()) {
                return;
            }
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("kind", "document");
            if (rawTarget != null) {
                target.putAll(rawTarget);
            }
            Object funcId = target.get("funcId");
            String funcIdText = funcId == null ? "" : String.valueOf(funcId).trim();
            if (changed != null && !"always".equals(rule.rescan()) && !funcIdText.isEmpty()
                    && !changed.contains(funcIdText)) {
                return;
            }
            Extra safe = extra == null ? new Extra() : extra;
            String discriminator = safe.discriminator == null ? "" : safe.discriminator;
            String id = QualityFinding.fingerprint(rule.id(), target, discriminator);
            if (!seen.add(id)) {
                return;
            }
            String mode = safe.values == null ? "" : JsonValues.trimmedField(safe.values, "mode");
            EnhanceTrigger trigger = QualityRules.enhanceFor(rule, mode);
            String title = trim(safe.title);
            String text = trim(message);
            String suggestion = trim(safe.suggestion);
            if (suggestion.isEmpty() && trigger != null) {
                suggestion = trigger.suggestion();
            }
            if (suggestion.isEmpty()) {
                suggestion = QualityRules.fillSuggestion(rule, safe.vars);
            }
            findings.add(new QualityFinding(id, rule, "deterministic",
                    title.isEmpty() ? rule.title() : title,
                    text.isEmpty() ? rule.description() : text,
                    suggestion, target, safe.values, trigger));
        }
    }

    // ── 汇总 / 排序 / 增量 ──

    private static ObjectNode summarize(List<QualityFinding> findings) {
        ObjectNode byLayer = Json.obj();
        byLayer.put("source", 0);
        byLayer.put("graph", 0);
        ObjectNode byCategory = Json.obj();
        ObjectNode byRule = Json.obj();
        ObjectNode summary = Json.obj();
        summary.put("findingCount", findings.size());
        summary.put("errorCount", 0);
        summary.put("warningCount", 0);
        summary.put("infoCount", 0);
        summary.put("enhancedCount", 0);
        summary.set("byLayer", byLayer);
        summary.set("byCategory", byCategory);
        summary.set("byRule", byRule);
        for (QualityFinding finding : findings) {
            String countKey = finding.severity() + "Count";
            if (summary.has(countKey)) {
                summary.put(countKey, summary.get(countKey).intValue() + 1);
            }
            byLayer.put(finding.layer(), byLayer.path(finding.layer()).asInt(0) + 1);
            byCategory.put(finding.category(), byCategory.path(finding.category()).asInt(0) + 1);
            byRule.put(finding.ruleId(), byRule.path(finding.ruleId()).asInt(0) + 1);
            if (finding.enhance() != null) {
                summary.put("enhancedCount", summary.get("enhancedCount").intValue() + 1);
            }
        }
        return summary;
    }

    private static List<QualityFinding> sortFindings(List<QualityFinding> findings) {
        List<QualityFinding> sorted = new ArrayList<>(findings);
        sorted.sort(Comparator
                .comparingInt((QualityFinding finding) -> LAYER_ORDER.getOrDefault(finding.layer(), 0))
                .thenComparingInt(finding -> SEVERITY_ORDER.getOrDefault(finding.severity(), 0))
                .thenComparing(QualityFinding::ruleId)
                .thenComparing(QualityFinding::id));
        return sorted;
    }

    private record MergedFindings(List<QualityFinding> findings, int reused, ObjectNode changes) {
    }

    private static MergedFindings mergeIncremental(List<QualityFinding> fresh, Incremental incremental,
                                                   Set<String> changed) {
        if (incremental == null) {
            return new MergedFindings(fresh, 0, null);
        }
        List<JsonNode> previousFindings = items(incremental.previous().get("findings"));
        Set<String> previousIds = new HashSet<>();
        previousFindings.forEach(node -> {
            String id = JsonValues.asText(node.get("id"));
            if (!id.isEmpty()) {
                previousIds.add(id);
            }
        });
        List<QualityFinding> merged = new ArrayList<>();
        Set<String> mergedIds = new HashSet<>();
        List<ObjectNode> mergedJson = new ArrayList<>();
        for (QualityFinding finding : fresh) {
            QualityFinding stamped = finding.withStatus(previousIds.contains(finding.id()) ? "persisted" : "new");
            ObjectNode node = finding.toJson();
            node.put("status", previousIds.contains(finding.id()) ? "persisted" : "new");
            merged.add(stamped);
            mergedJson.add(node);
            mergedIds.add(finding.id());
        }
        int reused = 0;
        for (JsonNode node : previousFindings) {
            String id = JsonValues.asText(node.get("id"));
            if (id.isEmpty() || mergedIds.contains(id)) {
                continue;
            }
            if ("always".equals(JsonValues.asText(node.get("rescan")))) {
                continue;
            }
            String funcId = JsonValues.asText(node.path("target").get("funcId"));
            if (funcId.isEmpty() || (changed != null && changed.contains(funcId))) {
                continue;
            }
            ObjectNode copy = node.deepCopy();
            copy.put("status", "reused");
            merged.add(findingView(copy, JsonValues.asText(copy.get("severity")),
                    JsonValues.asText(copy.get("ruleId")), JsonValues.asText(copy.get("layer"))).withStatus("reused"));
            mergedJson.add(copy);
            mergedIds.add(id);
            reused += 1;
        }

        ArrayNode added = Json.arr();
        ArrayNode resolved = Json.arr();
        int persisted = 0;
        for (ObjectNode node : mergedJson) {
            if (previousIds.contains(JsonValues.asText(node.get("id")))) {
                persisted += 1;
            } else {
                added.add(reference(node));
            }
        }
        for (JsonNode node : previousFindings) {
            String id = JsonValues.asText(node.get("id"));
            if (!id.isEmpty() && !mergedIds.contains(id)) {
                resolved.add(reference(node));
            }
        }
        ObjectNode changes = Json.obj();
        changes.set("added", added);
        changes.set("resolved", resolved);
        changes.put("persisted", persisted);
        changes.put("reused", reused);
        return new MergedFindings(merged, reused, changes);
    }

    private static ObjectNode reference(JsonNode finding) {
        ObjectNode node = Json.obj();
        node.set("id", finding.get("id"));
        node.set("ruleId", finding.get("ruleId"));
        node.set("code", finding.get("code"));
        node.set("severity", finding.get("severity"));
        node.set("message", finding.get("message"));
        node.set("target", finding.get("target"));
        return node;
    }

    private static QualityFinding findingView(JsonNode node, String severity, String ruleId, String layer) {
        QualityRule rule = QualityRules.ruleForId(ruleId);
        Map<String, Object> target = new LinkedHashMap<>();
        node.path("target").fields().forEachRemaining(entry -> target.put(entry.getKey(), entry.getValue()));
        return new QualityFinding(JsonValues.asText(node.get("id")),
                rule == null ? fallbackRule(ruleId, severity, layer) : rule,
                JsonValues.asText(node.get("origin")),
                JsonValues.asText(node.get("title")),
                JsonValues.asText(node.get("message")),
                JsonValues.asText(node.get("suggestion")),
                target, node.get("values"), null);
    }

    private static QualityRule fallbackRule(String ruleId, String severity, String layer) {
        return new QualityRule(ruleId, ruleId, layer, "structure", severity, "deterministic", "structure",
                true, "error".equals(severity), ScoreSpec.of("structure", 3, 10, true), ruleId, ruleId,
                "document", "always", List.of(), "");
    }

    private static ObjectNode layerReport(String layer, List<QualityFinding> findings, boolean skipped,
                                          String reason) {
        ObjectNode report = Json.obj();
        report.put("skipped", skipped);
        report.put("findingCount", 0);
        report.put("errorCount", 0);
        report.put("warningCount", 0);
        report.put("infoCount", 0);
        report.set("ruleCounts", Json.obj());
        if (reason != null && !reason.isEmpty()) {
            report.put("reason", reason);
        }
        ObjectNode ruleCounts = (ObjectNode) report.get("ruleCounts");
        for (QualityFinding finding : findings) {
            if (!layer.equals(finding.layer())) {
                continue;
            }
            report.put("findingCount", report.get("findingCount").intValue() + 1);
            String countKey = finding.severity() + "Count";
            if (report.has(countKey)) {
                report.put(countKey, report.get(countKey).intValue() + 1);
            }
            ruleCounts.put(finding.ruleId(), ruleCounts.path(finding.ruleId()).asInt(0) + 1);
        }
        return report;
    }

    private static ObjectNode layersOf(JsonNode baseLayers, List<QualityFinding> findings) {
        ObjectNode layers = Json.obj();
        layers.set("source", layerReport("source", findings,
                baseLayers != null && baseLayers.path("source").path("skipped").asBoolean(false),
                "NO_SOURCE_MODEL"));
        layers.set("graph", layerReport("graph", findings,
                baseLayers != null && baseLayers.path("graph").path("skipped").asBoolean(false),
                "NO_DOCUMENT"));
        return layers;
    }

    private static ObjectNode layersOfJson(JsonNode baseLayers, ArrayNode findings) {
        ObjectNode layers = Json.obj();
        layers.set("source", layerReportJson("source", findings,
                baseLayers != null && baseLayers.path("source").path("skipped").asBoolean(false),
                "NO_SOURCE_MODEL"));
        layers.set("graph", layerReportJson("graph", findings,
                baseLayers != null && baseLayers.path("graph").path("skipped").asBoolean(false),
                "NO_DOCUMENT"));
        return layers;
    }

    private static ObjectNode layerReportJson(String layer, ArrayNode findings, boolean skipped, String reason) {
        ObjectNode report = Json.obj();
        report.put("skipped", skipped);
        report.put("findingCount", 0);
        report.put("errorCount", 0);
        report.put("warningCount", 0);
        report.put("infoCount", 0);
        report.set("ruleCounts", Json.obj());
        if (reason != null && !reason.isEmpty()) {
            report.put("reason", reason);
        }
        ObjectNode ruleCounts = (ObjectNode) report.get("ruleCounts");
        for (JsonNode finding : findings) {
            if (!layer.equals(JsonValues.asText(finding.get("layer")))) {
                continue;
            }
            report.put("findingCount", report.get("findingCount").intValue() + 1);
            String countKey = JsonValues.asText(finding.get("severity")) + "Count";
            if (report.has(countKey)) {
                report.put(countKey, report.get(countKey).intValue() + 1);
            }
            String ruleId = JsonValues.asText(finding.get("ruleId"));
            ruleCounts.put(ruleId, ruleCounts.path(ruleId).asInt(0) + 1);
        }
        return report;
    }

    // ── 小工具 ──

    private static String resolveScope(String scope, JsonNode document) {
        String trimmed = trim(scope);
        if (!trimmed.isEmpty()) {
            return trimmed;
        }
        boolean published = document != null
                && "published".equals(JsonValues.asText(document.path("metadata").get("status")));
        return published ? "version" : "draft";
    }

    private static Set<String> trimmedSet(List<String> values) {
        Set<String> result = new LinkedHashSet<>();
        if (values != null) {
            values.forEach(value -> {
                String trimmed = trim(value);
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            });
        }
        return result;
    }

    private static List<String> asFilterList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<String> list = new ArrayList<>();
        values.forEach(value -> {
            String trimmed = trim(value);
            if (!trimmed.isEmpty()) {
                list.add(trimmed);
            }
        });
        return list.isEmpty() ? null : list;
    }

    private static ArrayNode toArray(Iterable<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static List<JsonNode> items(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(list::add);
        }
        return list;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String randomSuffix() {
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder builder = new StringBuilder(6);
        for (int index = 0; index < 6; index += 1) {
            builder.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    /** finding 指纹，暴露给豁免模块与测试（对应 Node 侧导出的 fingerprint）。 */
    public static String fingerprint(String ruleId, Map<String, Object> target, String discriminator) {
        return QualityFinding.fingerprint(ruleId, target, discriminator);
    }
}
