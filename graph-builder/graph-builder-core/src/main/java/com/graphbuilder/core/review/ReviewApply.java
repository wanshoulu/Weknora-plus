package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.core.quality.EnhanceProposals;
import com.graphbuilder.core.quality.QualityScan;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.EdgeProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 审核应用（review-apply）—— decide 之后的落地阶段，移植自 {@code tools/review-apply.js}。
 *
 * <p>两阶段：decide 由 {@link ReviewStore} 记录 accept / reject / edit / skip（不触碰数据），
 * apply 由本类把 accepted / edited 项落到 SourceModel / GraphDocument。
 *
 * <p>落地顺序（保证场景补丁不被投影覆盖）：源表补丁 → 语义边补丁 → 全量重投影 → 复检。
 *
 * <p>「仅应用有效项」：目标不存在 / 前置值已漂移 → {@code failed(STALE_TARGET)}，继续处理其余项；
 * manual 未给值 → {@code skipped(MANUAL_REQUIRES_VALUE)}；同一目标+字段的后续补丁不再重复校验
 * 前置值（支持 E01 清理 + E02 扩写叠加）。人工改写（edited）允许绕过阈值直接应用；应用后统一复检，
 * 仍不满足的规则继续上报。
 *
 * <p>三处 JS 语义必须照抄，否则会与 Node 版分叉：
 * <ul>
 *   <li>{@code effectiveValue(item) === undefined} 只认「键不存在」——会话条目里的
 *       {@code editedValue: null} 是**有值**（null），不触发 {@code EDIT_VALUE_REQUIRED}；
 *       而 manual 的取值检查是 {@code undefined || null} 两者都算缺值；</li>
 *   <li>{@code sameValue} 走 {@code JSON.stringify(stableValue(x))}，而
 *       {@code JSON.stringify(undefined)} 的结果是 undefined 而不是字符串——两个 undefined
 *       相等，undefined 与 null 不相等；</li>
 *   <li>结果项里 {@code proposalId / taskId / task / field} 是**原值透传**：JS 的
 *       {@code {field: undefined}} 经 JSON.stringify 会整个丢键，Java 侧对应「不 put」，
 *       而不是写 null（写 null 会多出一个键）。</li>
 * </ul>
 */
public final class ReviewApply {

    public static final int SCHEMA_VERSION = 1;

    /** 源表里按列表语义打补丁的字段（add / remove / replace 都作用在数组上）。 */
    private static final Set<String> SOURCE_ARRAY_FIELDS = Set.of(
            "aliases", "negatives", "keywords", "termSets", "capabilityRefs",
            "sameIds", "samePaths", "confusedIds", "confusedPaths");

    /** 源表里按标量语义打补丁的字段（一律写成字符串）。 */
    private static final Set<String> SOURCE_SCALAR_FIELDS =
            Set.of("description", "name", "level", "path", "parentId", "jumpParam");

    /** 复检结果里每条 remaining 最多留 5 条。 */
    private static final int REMAINING_LIMIT = 5;

    /** 文档审计日志的保留条数（超出按尾部截断）。 */
    private static final int REVIEW_LOG_KEEP = 200;

    private ReviewApply() {
    }

    /**
     * @param session           审核会话（{@link ReviewStore}）
     * @param model             SourceModel（可选；有 row 补丁或 reproject 时必需）
     * @param document          GraphDocument（可选）
     * @param template          模板（可选，决定边属性白名单）
     * @param ignoreRuleIds     质检豁免（复检与正式扫描同口径）
     * @param ignoreFindingIds  同上
     * @param skipDigestCheck   源模型由文档反推而来时置 true（复检不做自证式摘要比对）
     * @param appliedAt         显式应用时间，空则取当前时钟
     * @param applyId           显式应用 ID，空则按 {@code 'ap-' + base36 + '-' + 随机串} 生成
     * @param options           {@code {strictCurrent=true, reproject=true}}
     */
    public record Options(JsonNode session, JsonNode model, JsonNode document, JsonNode template,
                          List<String> ignoreRuleIds, List<String> ignoreFindingIds, boolean skipDigestCheck,
                          String appliedAt, String applyId, JsonNode options) {

        public static Options of(JsonNode session, JsonNode model, JsonNode document, JsonNode template) {
            return new Options(session, model, document, template, List.of(), List.of(), false,
                    null, null, null);
        }
    }

    /** 一次列表补丁的写入结果。 */
    private record Written(boolean changed, JsonNode appliedValue) {
    }

    /** 边补丁解析结果（对应 Node 的 edgePatchOf）。 */
    private record EdgePatch(ObjectNode value, String sourceNodeId, String targetNodeId, String type,
                             String from, String to) {
    }

    /**
     * 应用审核决策。
     *
     * @return {@code {schema, applyId, reviewId, appliedAt, summary, warnings, applied, reviewLog,
     *          session, model, document, sourceDigest, semanticDigest, recheck}}
     */
    public static ObjectNode applyReview(Options options) {
        Options opts = options == null ? Options.of(null, null, null, null) : options;
        if (opts.session() == null || !JsonValues.isArray(opts.session().get("items"))) {
            throw new IllegalArgumentException("applyReview 需要 session");
        }
        ObjectNode session = ((ObjectNode) opts.session()).deepCopy();
        JsonNode applyOptions = JsonValues.orObject(opts.options());
        boolean strictCurrent = !isFalse(applyOptions.get("strictCurrent"));
        boolean allowReproject = !isFalse(applyOptions.get("reproject"));
        JsonNode template = JsonValues.truthy(opts.template()) ? opts.template() : null;
        List<String> ignoreRuleIds = opts.ignoreRuleIds() == null ? List.of() : opts.ignoreRuleIds();
        List<String> ignoreFindingIds = opts.ignoreFindingIds() == null ? List.of() : opts.ignoreFindingIds();
        String appliedAt = opts.appliedAt() == null || opts.appliedAt().trim().isEmpty()
                ? Timestamps.now() : opts.appliedAt().trim();

        ObjectNode model = JsonValues.truthy(opts.model()) ? SourceModel.normalize(opts.model()) : null;
        JsonNode document = JsonValues.truthy(opts.document()) ? opts.document().deepCopy() : null;
        boolean sourceChanged = false;
        boolean reprojected = false;
        ArrayNode warnings = Json.arr();
        if (JsonValues.truthy(session.get("sourceDigest")) && model != null
                && !JsonValues.asText(session.get("sourceDigest"))
                        .equals(JsonValues.asText(model.get("canonicalDigest")))) {
            warnings.add("SESSION_SOURCE_DIGEST_MISMATCH");
        }

        List<JsonNode> items = array(session.get("items"));
        List<JsonNode> actionable = new ArrayList<>();
        for (JsonNode item : items) {
            String decision = JsonValues.asText(item.get("decision"));
            if ("accepted".equals(decision) || "edited".equals(decision)) {
                actionable.add(item);
            }
        }
        ArrayNode results = Json.arr();
        Set<String> touched = new LinkedHashSet<>();
        Map<String, Map<String, EdgeProperties.FieldDefinition>> edgeFieldIndex =
                EdgeProperties.buildFieldIndex(template);

        // ① 源表补丁
        for (JsonNode item : actionable) {
            if (!"row".equals(text(targetOf(item).get("kind")))) {
                continue;
            }
            if (model == null) {
                results.add(fail(item, "MODEL_REQUIRED", ""));
                continue;
            }
            if ("edited".equals(JsonValues.asText(item.get("decision"))) && isUndefined(effectiveValue(item))) {
                results.add(fail(item, "EDIT_VALUE_REQUIRED", ""));
                continue;
            }
            ObjectNode outcome = applySourceItem(item, model, strictCurrent, touched);
            results.add(outcome);
            if ("applied".equals(JsonValues.asText(outcome.get("status")))) {
                sourceChanged = true;
            }
        }

        // ①b 语义边补丁（E03 / E04）：写回源模型后由重投影生成边，避免与关系漂移冲突
        for (JsonNode item : actionable) {
            if (!"edge".equals(text(targetOf(item).get("kind")))) {
                continue;
            }
            if (model == null && !JsonValues.truthy(document)) {
                results.add(fail(item, "DOCUMENT_REQUIRED", ""));
                continue;
            }
            if (model != null && !allowReproject) {
                results.add(skip(item, "REPROJECT_DISABLED", ""));
                continue;
            }
            if ("edited".equals(JsonValues.asText(item.get("decision"))) && isUndefined(effectiveValue(item))) {
                results.add(fail(item, "EDIT_VALUE_REQUIRED", ""));
                continue;
            }
            ObjectNode outcome = applyEdgeItem(item, document, model, touched, edgeFieldIndex);
            results.add(outcome);
            if (model != null && "applied".equals(JsonValues.asText(outcome.get("status")))) {
                sourceChanged = true;
            }
        }
        if (sourceChanged && model != null) {
            model = SourceModel.normalize(model);
        }

        // ② 重投影（E07 或源表补丁导致）
        List<JsonNode> reprojectItems = new ArrayList<>();
        for (JsonNode item : actionable) {
            if ("reproject".equals(JsonValues.asText(item.get("action")))) {
                reprojectItems.add(item);
            }
        }
        if (!reprojectItems.isEmpty() || sourceChanged) {
            if (model == null) {
                for (JsonNode item : reprojectItems) {
                    results.add(fail(item, "MODEL_REQUIRED", ""));
                }
            } else if (!allowReproject) {
                for (JsonNode item : reprojectItems) {
                    results.add(skip(item, "REPROJECT_DISABLED", ""));
                }
            } else {
                JsonNode sourceFile = model.get("sourceFile");
                ObjectNode projectOptions = Json.obj();
                projectOptions.set("template", template == null ? NullNode.getInstance() : template);
                projectOptions.set("previousDocument", document == null ? NullNode.getInstance() : document);
                projectOptions.set("fileName", sourceFile == null ? NullNode.getInstance() : sourceFile.get("name"));
                projectOptions.set("sheetName", sourceFile == null ? NullNode.getInstance() : sourceFile.get("sheet"));
                ObjectNode projected = GraphProjector.project(model, projectOptions);
                if (!JsonValues.truthy(projected.get("document"))) {
                    String detail = String.join("；", textList(projected.get("warnings")));
                    for (JsonNode item : reprojectItems) {
                        results.add(fail(item, "PROJECTION_FAILED", detail));
                    }
                } else {
                    document = projected.get("document");
                    reprojected = true;
                    for (JsonNode item : reprojectItems) {
                        results.add(success(item, NullNode.getInstance()));
                    }
                }
            }
        }

        // ③ 未支持目标（如 document + manual）
        for (JsonNode item : actionable) {
            if ("reproject".equals(JsonValues.asText(item.get("action")))) {
                continue;
            }
            String kind = text(targetOf(item).get("kind"));
            if ("row".equals(kind) || "edge".equals(kind)) {
                continue;
            }
            results.add(fail(item, "TARGET_UNSUPPORTED",
                    "暂不支持的补丁目标：" + JsonValues.jsString(targetOf(item).get("kind"))
                            + "/" + JsonValues.jsString(item.get("action"))));
        }

        // ④ 复检：applied 项按「规则归因 + 目标」找回剩余问题，判定是否真的修好了
        JsonNode recheck = null;
        if (JsonValues.truthy(document)) {
            QualityScan.Result scan = QualityScan.scan(new QualityScan.Options(model, document, template,
                    JsonValues.asText(session.get("assetId")), "draft", null, null, null, false,
                    opts.skipDigestCheck(), ignoreRuleIds, ignoreFindingIds, null));
            recheck = scan.report();
            List<JsonNode> findings = array(recheck.get("findings"));
            for (JsonNode raw : results) {
                ObjectNode result = (ObjectNode) raw;
                if (!"applied".equals(JsonValues.asText(result.get("status")))) {
                    continue;
                }
                JsonNode item = itemById(items, JsonValues.jsText(result.get("proposalId")));
                if (item == null) {
                    continue;
                }
                List<JsonNode> remaining = new ArrayList<>();
                for (JsonNode finding : findings) {
                    if (findingMatchesItem(finding, item)) {
                        remaining.add(finding);
                    }
                }
                result.put("verified", remaining.isEmpty());
                ArrayNode limited = Json.arr();
                for (JsonNode finding : remaining.subList(0, Math.min(REMAINING_LIMIT, remaining.size()))) {
                    ObjectNode entry = Json.obj();
                    entry.set("ruleId", finding.get("ruleId"));
                    entry.set("code", finding.get("code"));
                    entry.set("message", finding.get("message"));
                    entry.set("target", finding.get("target"));
                    limited.add(entry);
                }
                result.set("remaining", limited);
            }
        }

        ObjectNode summary = Json.obj();
        summary.put("total", items.size());
        summary.put("actionable", actionable.size());
        summary.put("applied", countStatus(results, "applied"));
        summary.put("failed", countStatus(results, "failed"));
        summary.put("skipped", countStatus(results, "skipped"));
        int verified = 0;
        for (JsonNode result : results) {
            JsonNode flag = result.get("verified");
            if (flag != null && flag.isBoolean() && flag.booleanValue()) {
                verified += 1;
            }
        }
        summary.put("verified", verified);
        summary.put("reprojected", reprojected);

        ObjectNode recheckSummary = null;
        if (recheck != null) {
            JsonNode before = session.path("baseline").get("byRule");
            JsonNode after = recheck.path("summary").get("byRule");
            recheckSummary = Json.obj();
            recheckSummary.set("scanId", recheck.get("scanId"));
            recheckSummary.set("summary", recheck.get("summary"));
            recheckSummary.set("resolvedByRule", ruleCounts(before, after, true));
            recheckSummary.set("addedByRule", ruleCounts(before, after, false));
        }

        ObjectNode recorded = ReviewStore.recordApplyResults(session, results);
        String applyId = opts.applyId() == null || opts.applyId().trim().isEmpty()
                ? "ap-" + Long.toString(System.currentTimeMillis(), 36) + "-" + EnhanceProposals.randomSuffix()
                : opts.applyId().trim();
        // 审计日志：本次已决策项追加到文档 metadata.review_log（保留最近 200 条）
        ArrayNode reviewLog = reviewLogEntries(recorded, applyId, appliedAt);
        if (JsonValues.truthy(document) && reviewLog.size() > 0) {
            ObjectNode metadata = JsonValues.objectField((ObjectNode) document, "metadata", true);
            ArrayNode history = JsonValues.isArray(metadata.get("review_log"))
                    ? ((ArrayNode) metadata.get("review_log")).deepCopy() : Json.arr();
            reviewLog.forEach(history::add);
            ArrayNode trimmed = Json.arr();
            for (int index = Math.max(0, history.size() - REVIEW_LOG_KEEP); index < history.size(); index += 1) {
                trimmed.add(history.get(index));
            }
            metadata.set("review_log", trimmed);
        }

        ObjectNode result = Json.obj();
        result.put("schema", SCHEMA_VERSION);
        result.put("applyId", applyId);
        copyRaw(session, result, "reviewId");
        result.put("appliedAt", appliedAt);
        result.set("summary", summary);
        result.set("warnings", warnings);
        result.set("applied", results);
        result.set("reviewLog", reviewLog);
        result.set("session", recorded);
        result.set("model", model == null ? NullNode.getInstance() : model);
        result.set("document", document == null ? NullNode.getInstance() : document);
        result.put("sourceDigest", model != null ? JsonValues.asText(model.get("canonicalDigest"))
                : orEmpty(session.get("sourceDigest")));
        result.put("semanticDigest", JsonValues.truthy(document) ? GraphProjector.semanticDigest(document)
                : orEmpty(session.get("semanticDigest")));
        result.set("recheck", recheckSummary == null ? NullNode.getInstance() : recheckSummary);
        return result;
    }

    // ── 源表补丁 ──

    private static ObjectNode applySourceItem(JsonNode item, ObjectNode model, boolean strictCurrent,
                                              Set<String> touched) {
        String funcId = text(targetOf(item).get("funcId"));
        ObjectNode row = findRow(model, funcId);
        if (row == null) {
            return fail(item, "ROW_NOT_FOUND", "源表中找不到功能ID：" + funcId);
        }
        String field = text(item.get("field"));
        if (!SOURCE_ARRAY_FIELDS.contains(field) && !SOURCE_SCALAR_FIELDS.contains(field)) {
            return fail(item, "FIELD_UNSUPPORTED", "源表不支持的字段：" + field);
        }
        String action = JsonValues.asText(item.get("action"));
        String op = "manual".equals(action) ? "replace" : action;
        JsonNode value = effectiveValue(item);
        if ("manual".equals(action) && (isUndefined(value) || value.isNull())) {
            return skip(item, "MANUAL_REQUIRES_VALUE", "");
        }
        String key = "row|" + funcId + "|" + field;
        if (strictCurrent && !touched.contains(key) && hasPrecondition(item.get("current"))) {
            JsonNode current = row.get(field);
            if (!sameValue(current, item.get("current"))) {
                JsonNode desired = SOURCE_ARRAY_FIELDS.contains(field)
                        ? listOp(current, op, value)
                        : TextNode.valueOf(isUndefined(value) ? "" : JsonValues.jsString(value));
                if (sameValue(current, desired)) {
                    return skip(item, "ALREADY_SATISFIED", "");
                }
                return fail(item, "STALE_TARGET", "源表当前值已与审核基线不一致");
            }
        }
        Written written = writeSourceField(row, field, op, value);
        if (written == null) {
            return fail(item, "FIELD_UNSUPPORTED", "");
        }
        touched.add(key);
        if (!written.changed()) {
            return skip(item, "NO_EFFECT", "");
        }
        return success(item, written.appliedValue());
    }

    private static Written writeSourceField(ObjectNode row, String field, String op, JsonNode value) {
        if (SOURCE_ARRAY_FIELDS.contains(field)) {
            ArrayNode before = JsonValues.isArray(row.get(field))
                    ? ((ArrayNode) row.get(field)).deepCopy() : Json.arr();
            ArrayNode after = listOp(before, op, value);
            row.set(field, after);
            return new Written(!sameValue(before, after), after);
        }
        if (SOURCE_SCALAR_FIELDS.contains(field)) {
            JsonNode before = row.get(field);
            String after = isUndefined(value) || value.isNull() ? "" : JsonValues.jsString(value);
            row.put(field, after);
            return new Written(!text(before).equals(text(TextNode.valueOf(after))), TextNode.valueOf(after));
        }
        return null;
    }

    /** {@code add} 去重合并、{@code remove} 按文本剔除、{@code replace} 整体换成去重后的新值。 */
    private static ArrayNode listOp(JsonNode list, String op, JsonNode value) {
        List<JsonNode> current = new ArrayList<>(array(list));
        List<String> values = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            for (JsonNode item : value) {
                String entry = text(item);
                if (!entry.isEmpty()) {
                    values.add(entry);
                }
            }
        } else if (!isUndefined(value) && !value.isNull()) {
            String entry = text(value);
            if (!entry.isEmpty()) {
                values.add(entry);
            }
        }
        ArrayNode result = Json.arr();
        if ("add".equals(op)) {
            List<JsonNode> merged = new ArrayList<>(current);
            values.forEach(entry -> merged.add(TextNode.valueOf(entry)));
            uniqueList(merged).forEach(result::add);
            return result;
        }
        if ("remove".equals(op)) {
            for (JsonNode item : current) {
                if (!values.contains(text(item))) {
                    result.add(item.deepCopy());
                }
            }
            return result;
        }
        if ("replace".equals(op)) {
            List<JsonNode> replaced = new ArrayList<>();
            values.forEach(entry -> replaced.add(TextNode.valueOf(entry)));
            uniqueList(replaced).forEach(result::add);
            return result;
        }
        current.forEach(item -> result.add(item.deepCopy()));
        return result;
    }

    /** 去重 + 去空，元素统一按文本落地（源表的列表字段只承载字符串）。 */
    private static List<String> uniqueList(List<JsonNode> list) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> result = new ArrayList<>();
        for (JsonNode item : list) {
            String value = text(item);
            if (!value.isEmpty() && seen.add(value)) {
                result.add(value);
            }
        }
        return result;
    }

    /** 前置值是否存在：undefined / null 视为「没有前置值」，空串同样视为没有。 */
    private static boolean hasPrecondition(JsonNode current) {
        if (isUndefined(current) || current.isNull()) {
            return false;
        }
        if (current.isTextual()) {
            return !current.textValue().isEmpty();
        }
        return true;
    }

    // ── 语义边补丁（E03 同义关系 / E04 易混淆关系）──

    private static EdgePatch edgePatchOf(JsonNode item, JsonNode document) {
        JsonNode target = targetOf(item);
        ObjectNode value = JsonValues.isObject(effectiveValue(item))
                ? (ObjectNode) effectiveValue(item) : Json.obj();
        String sourceNodeId = firstNonEmpty(text(value.get("source")), text(target.get("sourceId")));
        String targetNodeId = firstNonEmpty(text(value.get("target")), text(target.get("targetId")));
        String type = firstNonEmpty(text(value.get("type")), text(target.get("edgeType")), "confusable_with");
        Map<String, JsonNode> nodeById = new LinkedHashMap<>();
        for (JsonNode node : array(document == null ? null : document.get("nodes"))) {
            if (node != null && JsonValues.truthy(node.get("id"))) {
                nodeById.put(JsonValues.jsString(node.get("id")), node);
            }
        }
        return new EdgePatch(value, sourceNodeId, targetNodeId, type,
                funcOf(nodeById, sourceNodeId, text(target.get("sourceFuncId"))),
                funcOf(nodeById, targetNodeId, text(target.get("targetFuncId"))));
    }

    private static String funcOf(Map<String, JsonNode> nodeById, String nodeId, String fallback) {
        return !fallback.isEmpty() ? fallback : text(funcIdOfNode(nodeById.get(nodeId)));
    }

    private static JsonNode funcIdOfNode(JsonNode node) {
        return node == null ? null : node.path("properties").get("func_id");
    }

    /**
     * 语义边新增：有源模型时写回 confusedIds/sameIds（双向）+ derived.relationMeta，随后全量重投影生成边；
     * 无源模型时直接向文档追加边。
     *
     * <p>属性口径：写入前统一过 edge-properties 白名单（same_as 恒空，其他类型只留模板声明字段），
     * 保证「采纳时写进去的」与「重投影后投影器写出来的」完全一致，不再出现属性在半路丢失。
     */
    private static ObjectNode applyEdgeItem(JsonNode item, JsonNode document, ObjectNode model,
                                            Set<String> touched,
                                            Map<String, Map<String, EdgeProperties.FieldDefinition>> fieldIndex) {
        String action = JsonValues.asText(item.get("action"));
        String op = "manual".equals(action) ? "add" : action;
        if (!"add".equals(op)) {
            return fail(item, "ACTION_UNSUPPORTED", "语义边补丁仅支持新增：" + JsonValues.jsString(item.get("action")));
        }
        if ("edited".equals(JsonValues.asText(item.get("decision"))) && isUndefined(effectiveValue(item))) {
            return fail(item, "EDIT_VALUE_REQUIRED", "");
        }
        EdgePatch info = edgePatchOf(item, document);
        if (info.sourceNodeId().isEmpty() || info.targetNodeId().isEmpty()) {
            return fail(item, "VALUE_INVALID", "缺少边端点");
        }
        if (model == null && !JsonValues.truthy(document)) {
            return fail(item, "DOCUMENT_REQUIRED", "");
        }
        ObjectNode costProps = EdgeProperties.sanitizeEdgeProperties(TextNode.valueOf(info.type()),
                JsonValues.orObject(info.value().get("properties")), fieldIndex);
        String key = "edge|" + info.sourceNodeId() + "|" + info.targetNodeId();
        if (model != null) {
            if (info.from().isEmpty() || info.to().isEmpty()) {
                return fail(item, "EDGE_ENDPOINT_UNRESOLVED", "边端点缺少功能ID");
            }
            ObjectNode rowA = findRow(model, info.from());
            ObjectNode rowB = findRow(model, info.to());
            if (rowA == null || rowB == null) {
                return fail(item, "ROW_NOT_FOUND", "源表中找不到边端点：" + info.from() + " / " + info.to());
            }
            String field = "same_as".equals(info.type()) ? "sameIds" : "confusedIds";
            ArrayNode listA = (ArrayNode) rowA.get(field);
            ArrayNode listB = (ArrayNode) rowB.get(field);
            boolean hasB = containsText(listA, info.to());
            boolean hasA = containsText(listB, info.from());
            if (hasB && hasA) {
                return skip(item, "ALREADY_SATISFIED", "");
            }
            if (!hasB) {
                listA.add(info.to());
            }
            if (!hasA) {
                listB.add(info.from());
            }
            // 说明性内容只有 confusable_note 一个落点（derived.relationMeta.note）；
            // same_as 已被白名单裁成空对象，这里自然不会写
            String note = text(costProps.get("confusable_note"));
            if (!note.isEmpty()) {
                ObjectNode derived = JsonValues.objectField(model, "derived", true);
                ObjectNode relationMeta = JsonValues.objectField(derived, "relationMeta", true);
                ObjectNode meta = Json.obj();
                meta.put("type", info.type());
                meta.put("note", note);
                meta.put("source", "llm");
                relationMeta.set(info.from() + ">" + info.to(), meta);
            }
            touched.add(key);
            ObjectNode applied = Json.obj();
            applied.put("type", info.type());
            applied.put("source", info.from());
            applied.put("target", info.to());
            return success(item, applied);
        }
        ObjectNode documentObject = (ObjectNode) document;
        ArrayNode edges = JsonValues.isArray(documentObject.get("edges"))
                ? (ArrayNode) documentObject.get("edges") : Json.arr();
        documentObject.set("edges", edges);
        for (JsonNode raw : edges) {
            if (raw == null || !info.type().equals(JsonValues.asText(raw.get("type")))) {
                continue;
            }
            String source = JsonValues.asText(raw.get("source"));
            String target = JsonValues.asText(raw.get("target"));
            if ((source.equals(info.sourceNodeId()) && target.equals(info.targetNodeId()))
                    || (source.equals(info.targetNodeId()) && target.equals(info.sourceNodeId()))) {
                return skip(item, "ALREADY_SATISFIED", "");
            }
        }
        ObjectNode edge = info.value().deepCopy();
        String edgeId = firstNonEmpty(text(info.value().get("id")),
                "edge:" + info.type() + ":"
                        + Json.sha1Hex(info.sourceNodeId() + ">" + info.targetNodeId()).substring(0, 10));
        edge.put("id", edgeId);
        edge.put("type", info.type());
        edge.put("source", info.sourceNodeId());
        edge.put("target", info.targetNodeId());
        edge.set("properties", costProps);
        for (JsonNode candidate : edges) {
            if (candidate != null && edgeId.equals(JsonValues.asText(candidate.get("id")))) {
                return skip(item, "ALREADY_SATISFIED", "");
            }
        }
        edges.add(edge);
        touched.add(key);
        return success(item, edge);
    }

    // ── 复检 ──

    private static boolean findingMatchesItem(JsonNode finding, JsonNode item) {
        if (!JsonValues.isObject(finding) || !JsonValues.isObject(item)) {
            return false;
        }
        JsonNode ruleIds = item.get("ruleIds");
        if (!JsonValues.isArray(ruleIds)) {
            return false;
        }
        boolean claimed = false;
        for (JsonNode ruleId : ruleIds) {
            if (Objects.equals(ruleId, finding.get("ruleId"))) {
                claimed = true;
                break;
            }
        }
        if (!claimed) {
            return false;
        }
        JsonNode findingTarget = JsonValues.orObject(finding.get("target"));
        JsonNode itemTarget = JsonValues.orObject(item.get("target"));
        if (JsonValues.truthy(itemTarget.get("nodeId")) || JsonValues.truthy(findingTarget.get("nodeId"))) {
            if (!JsonValues.truthy(itemTarget.get("nodeId")) || !JsonValues.truthy(findingTarget.get("nodeId"))) {
                return false;
            }
            return Objects.equals(itemTarget.get("nodeId"), findingTarget.get("nodeId"));
        }
        if (JsonValues.truthy(itemTarget.get("funcId")) || JsonValues.truthy(findingTarget.get("funcId"))) {
            if (!JsonValues.truthy(itemTarget.get("funcId")) || !JsonValues.truthy(findingTarget.get("funcId"))) {
                return false;
            }
            return Objects.equals(itemTarget.get("funcId"), findingTarget.get("funcId"));
        }
        // 文档级提议（如 E07 重投影）：按规则归因匹配
        return true;
    }

    /** {@code resolved}：基线比复检多出来的条数；{@code added}：复检比基线多出来的条数。 */
    private static ObjectNode ruleCounts(JsonNode before, JsonNode after, boolean resolved) {
        ObjectNode result = Json.obj();
        JsonNode from = resolved ? before : after;
        JsonNode to = resolved ? after : before;
        if (!JsonValues.isObject(from)) {
            return result;
        }
        from.fields().forEachRemaining(entry -> {
            int delta = countOf(from, entry.getKey()) - countOf(JsonValues.isObject(to) ? to : Json.obj(), entry.getKey());
            if (delta > 0) {
                result.put(entry.getKey(), delta);
            }
        });
        return result;
    }

    private static int countOf(JsonNode byRule, String ruleId) {
        JsonNode value = byRule == null ? null : byRule.get(ruleId);
        return JsonValues.isFiniteNumber(value) ? (int) JsonValues.doubleValue(value, 0) : 0;
    }

    /**
     * 本次应用产生的审核日志（写入 GraphDocument.metadata.review_log，供审计导出）。
     * 只记录已有决策的项，pending 项不产生日志。
     */
    private static ArrayNode reviewLogEntries(ObjectNode session, String applyId, String appliedAt) {
        ArrayNode entries = Json.arr();
        for (JsonNode item : array(session.get("items"))) {
            String decision = text(item.get("decision"));
            if (decision.isEmpty() || "pending".equals(decision) || "skipped".equals(decision)) {
                continue;
            }
            JsonNode target = targetOf(item);
            JsonNode apply = item.get("apply");
            JsonNode appliedValue = apply != null && !isUndefined(apply.get("appliedValue"))
                    && !apply.get("appliedValue").isNull()
                    ? apply.get("appliedValue")
                    : ("edited".equals(decision) ? item.get("editedValue") : item.get("proposed"));
            ObjectNode entry = Json.obj();
            entry.put("reviewId", text(session.get("reviewId")));
            entry.put("applyId", applyId);
            entry.put("at", firstNonEmpty(text(item.get("decidedAt")), appliedAt));
            entry.put("action", decision);
            entry.put("proposalId", text(item.get("proposalId")));
            entry.put("task", text(item.get("task")));
            entry.put("field", text(item.get("field")));
            entry.put("nodeId", text(firstTruthy(target.get("nodeId"), target.get("funcId"), target.get("sourceId"))));
            JsonNode sceneIndex = target.get("sceneIndex");
            if (isUndefined(sceneIndex) || sceneIndex.isNull()) {
                entry.putNull("sceneIndex");
            } else {
                Json.putNumber(entry, "sceneIndex", JsonValues.jsNumber(sceneIndex));
            }
            if (isUndefined(appliedValue) || appliedValue.isNull()) {
                entry.put("value", "");
            } else {
                entry.set("value", appliedValue.deepCopy());
            }
            JsonNode current = item.get("current");
            if (isUndefined(current) || current.isNull()) {
                entry.put("previous", "");
            } else {
                entry.set("previous", current.deepCopy());
            }
            entry.put("operator", firstNonEmpty(text(item.get("operator")), text(session.get("operator")), "local"));
            entry.put("applyStatus", apply == null ? "" : text(apply.get("status")));
            entries.add(entry);
        }
        return entries;
    }

    // ── 结果项 ──

    private static ObjectNode fail(JsonNode item, String reason, String detail) {
        return outcome(item, "failed", reason, detail, NullNode.getInstance());
    }

    private static ObjectNode skip(JsonNode item, String reason, String detail) {
        return outcome(item, "skipped", reason, detail, NullNode.getInstance());
    }

    private static ObjectNode success(JsonNode item, JsonNode appliedValue) {
        return outcome(item, "applied", "", "", appliedValue);
    }

    private static ObjectNode outcome(JsonNode item, String status, String reason, String detail,
                                      JsonNode appliedValue) {
        ObjectNode result = Json.obj();
        copyRaw(item, result, "proposalId");
        copyRaw(item, result, "taskId");
        copyRaw(item, result, "task");
        result.put("status", status);
        result.put("reason", reason);
        result.put("detail", detail);
        copyRaw(item, result, "field");
        result.set("target", JsonValues.isObject(item.get("target")) ? item.get("target").deepCopy() : Json.obj());
        result.set("appliedValue", isUndefined(appliedValue) ? NullNode.getInstance() : appliedValue.deepCopy());
        result.putNull("verified");
        result.set("remaining", Json.arr());
        return result;
    }

    /** JS 的 {@code {key: item[key]}}：值为 undefined 时整个键不出现（不是写 null）。 */
    private static void copyRaw(JsonNode source, ObjectNode target, String key) {
        JsonNode value = source.get(key);
        if (isUndefined(value)) {
            return;
        }
        target.set(key, value.deepCopy());
    }

    // ── 小工具 ──

    private static JsonNode targetOf(JsonNode item) {
        return JsonValues.isObject(item.get("target")) ? item.get("target") : Json.obj();
    }

    /** {@code decision === 'edited' ? item.editedValue : item.proposed}（可能返回 null 表示 undefined）。 */
    private static JsonNode effectiveValue(JsonNode item) {
        return "edited".equals(JsonValues.asText(item.get("decision")))
                ? item.get("editedValue") : item.get("proposed");
    }

    private static ObjectNode findRow(JsonNode model, String funcId) {
        for (JsonNode row : array(model.get("rows"))) {
            if (JsonValues.isObject(row) && funcId.equals(JsonValues.asText(row.get("funcId")))) {
                return (ObjectNode) row;
            }
        }
        return null;
    }

    private static boolean containsText(ArrayNode list, String value) {
        for (JsonNode item : list) {
            if (value.equals(text(item))) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode itemById(List<JsonNode> items, String proposalId) {
        for (JsonNode item : items) {
            if (proposalId.equals(JsonValues.jsText(item.get("proposalId")))) {
                return item;
            }
        }
        return null;
    }

    private static int countStatus(ArrayNode results, String status) {
        int count = 0;
        for (JsonNode result : results) {
            if (status.equals(JsonValues.asText(result.get("status")))) {
                count += 1;
            }
        }
        return count;
    }

    /** {@code JSON.stringify(stableValue(left)) === JSON.stringify(stableValue(right))}。 */
    private static boolean sameValue(JsonNode left, JsonNode right) {
        return Objects.equals(stringify(left), stringify(right));
    }

    /** {@code JSON.stringify(undefined)} 的结果是 undefined 而不是字符串，这里用 Java 的 null 表示。 */
    private static String stringify(JsonNode value) {
        if (isUndefined(value)) {
            return null;
        }
        return Json.write(SourceModel.stableValue(value));
    }

    private static boolean isUndefined(JsonNode value) {
        return value == null || value.isMissingNode();
    }

    private static boolean isFalse(JsonNode value) {
        return value != null && value.isBoolean() && !value.booleanValue();
    }

    private static String text(JsonNode value) {
        return JsonValues.jsText(value);
    }

    private static String orEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.asText(value) : "";
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static JsonNode firstTruthy(JsonNode... values) {
        for (JsonNode value : values) {
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return NullNode.getInstance();
    }

    private static List<String> textList(JsonNode value) {
        List<String> result = new ArrayList<>();
        for (JsonNode item : array(value)) {
            result.add(text(item));
        }
        return result;
    }

    private static List<JsonNode> array(JsonNode value) {
        List<JsonNode> result = new ArrayList<>();
        if (JsonValues.isArray(value)) {
            value.forEach(result::add);
        }
        return result;
    }
}
