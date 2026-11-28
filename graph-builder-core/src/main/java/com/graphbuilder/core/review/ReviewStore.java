package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.text.JsCollations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 审核会话存储，移植自 {@code tools/review-store.js}。
 *
 * <p>定位：增强提议（{@code EnhanceProposals}）产出后进入人工审核，按「会话」持久化逐条决策。
 * <ul>
 *   <li>decide 阶段：记录 accept / reject / edit / skip，<b>不修改</b>源模型与图谱；</li>
 *   <li>apply 阶段：由 review-apply 读取决策并落地（本类不做业务应用，只负责把结果写回会话）。</li>
 * </ul>
 *
 * <p>存储位置 {@code <asset>/quality/reviews/<reviewId>.json}，原子写（临时文件 + rename），
 * 默认只保留最新一份。
 *
 * <p>治理约定：审核任务与质检结果一一对应，新提议生成即淘汰旧会话，磁盘上始终只有一份；
 * 未知 proposalId、manual 无值等无效决策只进 {@code ignored}，不中断整批（仅应用有效项）；
 * accept 携带 value 视为 edited（人工改写后仍可应用，阈值问题交给 apply 后复检）。
 *
 * <p>异常口径：入参守卫（缺 reviewsDir / 缺 reviewId / 缺 session）在 Node 侧是裸
 * {@code throw new Error(...)}，路由的统一 catch 走 {@code error.code || 'ORG_GRAPH_ERROR'}，
 * 于是 HTTP 面恒为 {@code 500 + ORG_GRAPH_ERROR + 原始文案}。这里对应抛
 * {@link IllegalStateException}（<b>不能</b>是带 code 的 {@code GraphBuilderException}，
 * 也不能是 {@code IllegalArgumentException}——后者会被翻译成 400 {@code ORG_GRAPH_BAD_REQUEST}）。
 * {@code POST /reviews/apply} 传 {@code reviewId: "  "} 时就是这条路径，见 apply-routes golden 的
 * {@code applyBlankReviewId} 场景。
 */
public final class ReviewStore {

    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_KEEP = 1;

    /** 只有这个形状的文件才算会话：临时文件（{@code .tmp}）与损坏文件都在过滤之外。 */
    public static final Pattern REVIEW_FILE = Pattern.compile("^rv-[A-Za-z0-9-]+\\.json$");

    private static final SecureRandom RANDOM = new SecureRandom();

    /** {@code computeStats} 的键序，同时充当「哪些 decision 值会被计数」的白名单。 */
    private static final List<String> STAT_KEYS = List.of("total", "pending", "accepted", "rejected",
            "edited", "skipped", "actionable", "manual", "applied", "failed");

    private ReviewStore() {
    }

    // ── 路径与 ID ──

    public static Path reviewDirFor(Path assetDir) {
        return assetDir.resolve("quality").resolve("reviews");
    }

    public static Path reviewFilePath(Path reviewsDir, String reviewId) {
        return reviewsDir.resolve(reviewId + ".json");
    }

    /** {@code 'rv-' + Date.now().toString(36) + '-' + crypto.randomBytes(3).toString('hex')}。 */
    public static String newReviewId() {
        return "rv-" + Long.toString(System.currentTimeMillis(), 36) + "-" + randomHex(3);
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        StringBuilder hex = new StringBuilder(bytes * 2);
        for (byte item : buffer) {
            hex.append(Character.forDigit((item >> 4) & 0xF, 16)).append(Character.forDigit(item & 0xF, 16));
        }
        return hex.toString();
    }

    // ── 统计与会话条目 ──

    /**
     * 汇总会话条目的决策分布。
     *
     * <p>Node 侧的自增条件是 {@code stats[decision] !== undefined}，也就是「decision 恰好是
     * stats 的某个键」，而不是「decision 属于五种合法决策」。因此 {@code decision: 'total'}
     * 会把 total 加一。这里用同一份键表做白名单以保持等价。
     *
     * <p>一处刻意不复刻的 JS 行为：{@code stats} 是对象字面量，继承 {@code Object.prototype}，
     * 于是 {@code decision: 'constructor'} 也满足 {@code !== undefined}，会把构造函数拼成字符串
     * 写回自身（原型污染形状）。Java 的 {@link LinkedHashMap} 没有继承键，这类输入按未知决策处理。
     */
    public static ObjectNode computeStats(JsonNode items) {
        Map<String, Integer> stats = new LinkedHashMap<>();
        STAT_KEYS.forEach(key -> stats.put(key, 0));
        stats.put("total", JsonValues.isArray(items) ? items.size() : 0);
        if (JsonValues.isArray(items)) {
            for (JsonNode item : items) {
                String decision = JsonValues.jsText(item.get("decision"));
                if (decision.isEmpty()) {
                    decision = "pending";
                }
                if (stats.containsKey(decision)) {
                    stats.merge(decision, 1, Integer::sum);
                }
                if ("accepted".equals(decision) || "edited".equals(decision)) {
                    stats.merge("actionable", 1, Integer::sum);
                }
                if ("manual".equals(JsonValues.jsText(item.get("action")))) {
                    stats.merge("manual", 1, Integer::sum);
                }
                JsonNode apply = item.get("apply");
                String status = JsonValues.jsText(apply == null ? null : apply.get("status"));
                if ("applied".equals(status)) {
                    stats.merge("applied", 1, Integer::sum);
                }
                if ("failed".equals(status)) {
                    stats.merge("failed", 1, Integer::sum);
                }
            }
        }
        ObjectNode node = Json.obj();
        stats.forEach(node::put);
        return node;
    }

    /**
     * 提议 → 会话条目。
     *
     * <p>键序与 Node 的对象字面量一致（26 键），其中 {@code rejected} 只在提议真的带
     * {@code rejected} 数组时才出现——JS 的 {@code clone(undefined)} 得到 undefined，
     * {@code JSON.stringify} 直接丢键，与写 {@code null} 不是同一份文件。
     */
    public static ObjectNode itemFromProposal(JsonNode proposal) {
        ObjectNode item = Json.obj();
        String status = JsonValues.jsText(proposal.get("status"));
        if (status.isEmpty()) {
            status = "proposed";
        }
        String decision = "skipped".equals(status) ? "skipped" : "pending";
        item.put("proposalId", JsonValues.asText(proposal.get("id")));
        item.put("taskId", JsonValues.asText(proposal.get("taskId")));
        item.put("task", JsonValues.asText(proposal.get("task")));
        item.put("title", JsonValues.asText(proposal.get("title")));
        item.put("layer", JsonValues.asText(proposal.get("layer")));
        item.put("action", JsonValues.asText(proposal.get("action")));
        // field 原样透传（可能缺失）：与 source / confidence 同理，缺失时 JS 侧整个键都不出现
        copyIfPresent(proposal, item, "field");
        item.set("target", cloneOr(proposal.get("target"), Json.obj()));
        item.set("ruleIds", cloneArrayOrEmpty(proposal.get("ruleIds")));
        item.set("ruleCodes", cloneArrayOrEmpty(proposal.get("ruleCodes")));
        item.set("current", cloneOrNull(proposal.get("current")));
        item.set("proposed", cloneOrNull(proposal.get("proposed")));
        copyIfPresent(proposal, item, "source");
        copyIfPresent(proposal, item, "confidence");
        // JS: proposal.auto !== false —— 只有显式 false 才算「不自动」，缺失/真值都算自动
        JsonNode auto = proposal.get("auto");
        item.put("auto", !(auto != null && auto.isBoolean() && !auto.booleanValue()));
        item.put("evidence", JsonValues.jsText(proposal.get("evidence")));
        item.set("problems", cloneArrayOrEmpty(proposal.get("problems")));
        item.set("involvedFunctions", cloneArrayOrEmpty(proposal.get("involvedFunctions")));
        JsonNode rejected = proposal.get("rejected");
        if (JsonValues.truthy(rejected)) {
            item.set("rejected", rejected.deepCopy());
        }
        item.put("status", status);
        item.put("decision", decision);
        item.putNull("editedValue");
        item.put("note", "skipped".equals(decision) ? "生成阶段无有效候选" : "");
        item.put("operator", "");
        item.put("decidedAt", "");
        item.set("apply", pendingApply());
        return item;
    }

    private static ObjectNode pendingApply() {
        ObjectNode apply = Json.obj();
        apply.put("status", "pending");
        apply.put("reason", "");
        apply.putNull("appliedValue");
        apply.putNull("verified");
        apply.set("remaining", Json.arr());
        return apply;
    }

    // ── 会话生命周期 ──

    /**
     * 创建审核会话并落盘（顺带按 {@code keep} 淘汰旧会话）。
     *
     * @param reviewsDir     会话目录；为空时按 {@code assetDir} 推导
     * @param assetDir       资产目录，{@code reviewsDir} 为空时使用
     * @param proposalReport 提议报告，必须带 {@code proposals} 数组
     * @param reviewId       显式会话 ID，空则生成
     * @param keep           保留份数，{@code null} 走 {@link #DEFAULT_KEEP}
     */
    public static ObjectNode createReview(Path reviewsDir, Path assetDir, JsonNode proposalReport,
                                          String assetId, String operator, String reviewId,
                                          JsonNode baseline, JsonNode keep) {
        Path dir = resolveDir(reviewsDir, assetDir, "createReview 需要 reviewsDir 或 assetDir");
        if (!JsonValues.isObject(proposalReport) || !JsonValues.isArray(proposalReport.get("proposals"))) {
            throw new IllegalStateException("createReview 需要 proposalReport.proposals");
        }
        String now = Timestamps.now();
        ArrayNode items = Json.arr();
        proposalReport.get("proposals").forEach(proposal -> items.add(itemFromProposal(proposal)));
        String resolvedOperator = operator == null || operator.trim().isEmpty() ? "local" : operator.trim();

        ObjectNode session = Json.obj();
        session.put("schema", SCHEMA_VERSION);
        String id = reviewId == null ? "" : reviewId.trim();
        session.put("reviewId", id.isEmpty() ? newReviewId() : id);
        String resolvedAsset = assetId == null ? "" : assetId.trim();
        if (resolvedAsset.isEmpty()) {
            resolvedAsset = JsonValues.jsText(proposalReport.get("assetId"));
        }
        session.put("assetId", resolvedAsset);
        session.put("createdAt", now);
        session.put("updatedAt", now);
        session.put("operator", resolvedOperator);
        session.put("scanId", JsonValues.jsText(proposalReport.get("scanId")));
        session.put("proposalId", JsonValues.jsText(proposalReport.get("proposalId")));
        session.put("sourceDigest", JsonValues.jsText(proposalReport.get("sourceDigest")));
        session.put("semanticDigest", JsonValues.jsText(proposalReport.get("semanticDigest")));
        if (JsonValues.truthy(baseline)) {
            session.set("baseline", baseline.deepCopy());
        } else {
            session.putNull("baseline");
        }
        session.set("items", items);
        ObjectNode created = Json.obj();
        created.put("at", now);
        created.put("action", "created");
        created.put("operator", resolvedOperator);
        created.put("proposals", items.size());
        ArrayNode log = Json.arr();
        log.add(created);
        session.set("log", log);
        session.set("stats", computeStats(items));

        saveReview(dir, null, session);
        pruneReviews(dir, null, keep);
        return session;
    }

    /** 读取会话；文件不存在返回 {@code null}（Node 侧同样返回 null，由路由转 404）。 */
    public static ObjectNode loadReview(Path reviewsDir, Path assetDir, String reviewId) {
        Path dir = resolveDir(reviewsDir, assetDir, "loadReview 需要 reviewsDir 与 reviewId");
        String id = reviewId == null ? "" : reviewId.trim();
        if (id.isEmpty()) {
            throw new IllegalStateException("loadReview 需要 reviewsDir 与 reviewId");
        }
        Path file = reviewFilePath(dir, id);
        if (!Files.exists(file)) {
            return null;
        }
        return readObject(file);
    }

    /** 写盘前恒定刷新 {@code updatedAt} 与 {@code stats}：调用方传进来的旧值一律不算数。 */
    public static ObjectNode saveReview(Path reviewsDir, Path assetDir, ObjectNode session) {
        Path dir = resolveDir(reviewsDir, assetDir, "saveReview 需要 reviewsDir 与 session");
        if (session == null || JsonValues.jsText(session.get("reviewId")).isEmpty()) {
            throw new IllegalStateException("saveReview 需要 reviewsDir 与 session");
        }
        session.put("updatedAt", Timestamps.now());
        session.set("stats", computeStats(session.get("items")));
        atomicWriteJson(reviewFilePath(dir, JsonValues.jsText(session.get("reviewId"))), session);
        return session;
    }

    /** 会话摘要列表，按 {@code updatedAt} 降序（{@code localeCompare} 口径）。 */
    public static List<ObjectNode> listReviews(Path reviewsDir, Path assetDir) {
        Path dir = reviewsDir != null ? reviewsDir : (assetDir == null ? null : reviewDirFor(assetDir));
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        List<ObjectNode> list = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> files = stream.filter(file -> REVIEW_FILE.matcher(file.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(file -> file.getFileName().toString()))
                    .toList();
            for (Path file : files) {
                ObjectNode session = readObjectOrNull(file);
                if (session == null) {
                    continue;
                }
                // 四个字段用「缺失即丢键」口径：JS 的对象字面量里 undefined 值不会留下键
                ObjectNode entry = Json.obj();
                copyIfPresent(session, entry, "reviewId");
                copyIfPresent(session, entry, "createdAt");
                copyIfPresent(session, entry, "updatedAt");
                copyIfPresent(session, entry, "scanId");
                entry.set("stats", JsonValues.isObject(session.get("stats"))
                        ? session.get("stats").deepCopy() : computeStats(session.get("items")));
                entry.put("bytes", size(file));
                list.add(entry);
            }
        } catch (IOException error) {
            return List.of();
        }
        // JS: sort((l, r) => String(r.updatedAt).localeCompare(String(l.updatedAt)))——降序
        list.sort((left, right) -> JsCollations.compare(
                JsonValues.jsString(right.get("updatedAt")), JsonValues.jsString(left.get("updatedAt"))));
        return list;
    }

    /** 最新一份会话（完整内容）；目录不存在或为空时返回 {@code null}。 */
    public static ObjectNode latestReview(Path reviewsDir, Path assetDir) {
        List<ObjectNode> list = listReviews(reviewsDir, assetDir);
        if (list.isEmpty()) {
            return null;
        }
        return loadReview(reviewsDir, assetDir, JsonValues.jsText(list.get(0).get("reviewId")));
    }

    /**
     * 只保留最新的 {@code keep} 份，返回删除数量。
     *
     * <p>{@code keep = Math.max(1, Number(opts.keep) || DEFAULT_KEEP)}：0 / 缺省 / 非数字都回落
     * 到默认值，因此「一份都不留」是表达不出来的——审核轨迹至少留最新一条。
     * 删除失败不阻塞（Node 侧同样吞掉异常）。
     */
    public static int pruneReviews(Path reviewsDir, Path assetDir, JsonNode keep) {
        Path dir = reviewsDir != null ? reviewsDir : (assetDir == null ? null : reviewDirFor(assetDir));
        int resolved = keepCount(keep);
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        List<ObjectNode> list = listReviews(dir, null);
        int removed = 0;
        for (int index = resolved; index < list.size(); index += 1) {
            try {
                // 只有真的删掉才计数：Node 侧 unlinkSync 抛 ENOENT 会被 catch 吞掉且不增加 removed
                if (Files.deleteIfExists(reviewFilePath(dir, JsonValues.jsText(list.get(index).get("reviewId"))))) {
                    removed += 1;
                }
            } catch (IOException error) {
                // 删除失败不阻塞：下次创建会话时会再试
            }
        }
        return removed;
    }

    private static int keepCount(JsonNode keep) {
        double configured = JsonValues.jsNumber(keep);
        double resolved = !Double.isNaN(configured) && configured != 0d ? configured : DEFAULT_KEEP;
        return (int) Math.max(1d, resolved);
    }

    // ── 决策与应用回写 ──

    /** {@code decideReview} 的返回值：归约后的会话 + 本轮决策统计。 */
    public record DecideResult(ObjectNode session, ObjectNode result) {
    }

    /**
     * 记录逐条决策（纯内存归约，可选落盘）。
     *
     * <p>与 Node 一致的四个细节：
     * <ul>
     *   <li>{@code action} 大小写不敏感（{@code toLowerCase}），{@code ACCEPT} 与 {@code accept} 等价；</li>
     *   <li>{@code value} 用「有没有这个键」判定（{@code hasOwnProperty}），不是「值真不真」；
     *       空串与 null 都算「没带值」；</li>
     *   <li>manual 条目缺值时先判 {@code MANUAL_REQUIRES_VALUE}，普通条目的 edit 缺值才判
     *       {@code EDIT_VALUE_REQUIRED}——顺序不能颠倒；</li>
     *   <li>只有真的改动了条目（{@code updated > 0}）才追加 log。</li>
     * </ul>
     *
     * @param save {@code false} 时只在内存里归约，不写盘
     */
    public static DecideResult decideReview(Path reviewsDir, Path assetDir, ObjectNode session,
                                            JsonNode decisions, String operator, boolean save) {
        if (!JsonValues.isObject(session) || !JsonValues.isArray(session.get("items"))) {
            throw new IllegalStateException("decideReview 需要 session");
        }
        ObjectNode copy = session.deepCopy();
        String resolvedOperator = operator == null || operator.trim().isEmpty()
                ? JsonValues.jsText(copy.get("operator")) : operator.trim();
        if (resolvedOperator.isEmpty()) {
            resolvedOperator = "local";
        }
        String at = Timestamps.now();

        Map<String, ObjectNode> itemById = new LinkedHashMap<>();
        copy.get("items").forEach(item ->
                itemById.put(JsonValues.jsText(item.get("proposalId")), (ObjectNode) item));

        int updated = 0;
        ArrayNode ignored = Json.arr();
        Map<String, Integer> byDecision = new LinkedHashMap<>();
        byDecision.put("accepted", 0);
        byDecision.put("rejected", 0);
        byDecision.put("edited", 0);
        byDecision.put("skipped", 0);

        List<JsonNode> entries = JsonValues.isArray(decisions) ? list(decisions) : List.of();
        for (int index = 0; index < entries.size(); index += 1) {
            JsonNode decision = entries.get(index);
            String proposalId = JsonValues.jsText(decision == null ? null : decision.get("proposalId"));
            String action = JsonValues.jsText(decision == null ? null : decision.get("action"))
                    .toLowerCase(Locale.ROOT);
            ObjectNode item = proposalId.isEmpty() ? null : itemById.get(proposalId);
            if (item == null) {
                ignored.add(ignoredEntry(index, proposalId, "PROPOSAL_NOT_FOUND"));
                continue;
            }
            boolean hasValueKey = decision.has("value");
            JsonNode value = hasValueKey ? decision.get("value") : null;
            boolean hasValue = hasValueKey && !value.isNull()
                    && !(value.isTextual() && value.textValue().trim().isEmpty());
            if ("accept".equals(action) || "edit".equals(action)) {
                if ("manual".equals(JsonValues.jsText(item.get("action"))) && !hasValue) {
                    ignored.add(ignoredEntry(index, proposalId, "MANUAL_REQUIRES_VALUE"));
                    continue;
                }
                if ("edit".equals(action) && !hasValue) {
                    ignored.add(ignoredEntry(index, proposalId, "EDIT_VALUE_REQUIRED"));
                    continue;
                }
                if (hasValue) {
                    item.set("editedValue", value.deepCopy());
                    item.put("decision", "edited");
                    byDecision.merge("edited", 1, Integer::sum);
                } else {
                    item.put("decision", "accepted");
                    byDecision.merge("accepted", 1, Integer::sum);
                }
            } else if ("reject".equals(action)) {
                item.put("decision", "rejected");
                byDecision.merge("rejected", 1, Integer::sum);
            } else if ("skip".equals(action)) {
                item.put("decision", "skipped");
                byDecision.merge("skipped", 1, Integer::sum);
            } else {
                ignored.add(ignoredEntry(index, proposalId, "ACTION_INVALID"));
                continue;
            }
            item.put("note", JsonValues.jsText(decision.get("note")));
            item.put("operator", resolvedOperator);
            item.put("decidedAt", at);
            item.set("apply", pendingApply());
            updated += 1;
        }

        copy.put("operator", resolvedOperator);
        copy.put("updatedAt", at);
        copy.set("stats", computeStats(copy.get("items")));
        if (updated > 0) {
            ObjectNode entry = Json.obj();
            entry.put("at", at);
            entry.put("action", "decide");
            entry.put("operator", resolvedOperator);
            entry.put("updated", updated);
            ObjectNode byDecisionNode = Json.obj();
            byDecision.forEach(byDecisionNode::put);
            entry.set("byDecision", byDecisionNode);
            // log 里只记 ignored 的条数，明细留在响应的 result.ignored 里
            entry.put("ignored", ignored.size());
            arrayField(copy).add(entry);
        }

        Path dir = reviewsDir != null ? reviewsDir : (assetDir == null ? null : reviewDirFor(assetDir));
        if (dir != null && save) {
            saveReview(dir, null, copy);
        }

        ObjectNode result = Json.obj();
        result.put("updated", updated);
        result.set("ignored", ignored);
        ObjectNode resultByDecision = Json.obj();
        byDecision.forEach(resultByDecision::put);
        result.set("byDecision", resultByDecision);
        return new DecideResult(copy, result);
    }

    /**
     * 把 apply 结果写回会话（不落盘；调用方决定是否 {@link #saveReview}）。
     *
     * <p>{@code status} 缺失时整个键不出现（JS 的 {@code {status: undefined}} 经
     * {@code JSON.stringify} 丢键），与写 {@code null} 不是同一份文件。
     */
    public static ObjectNode recordApplyResults(ObjectNode session, JsonNode appliedItems) {
        ObjectNode copy = session.deepCopy();
        Map<String, ObjectNode> byId = new LinkedHashMap<>();
        copy.get("items").forEach(item ->
                byId.put(JsonValues.jsText(item.get("proposalId")), (ObjectNode) item));
        List<JsonNode> results = JsonValues.isArray(appliedItems) ? list(appliedItems) : List.of();
        for (JsonNode result : results) {
            ObjectNode item = byId.get(JsonValues.jsText(result.get("proposalId")));
            if (item == null) {
                continue;
            }
            ObjectNode apply = Json.obj();
            copyIfPresent(result, apply, "status");
            apply.put("reason", JsonValues.jsText(result.get("reason")));
            apply.set("appliedValue", cloneOrNull(result.get("appliedValue")));
            JsonNode verified = result.get("verified");
            if (verified == null || verified.isMissingNode()) {
                apply.putNull("verified");
            } else {
                apply.set("verified", verified.deepCopy());
            }
            apply.set("remaining", result.has("remaining") && JsonValues.truthy(result.get("remaining"))
                    ? result.get("remaining").deepCopy() : Json.arr());
            item.set("apply", apply);
        }
        copy.put("updatedAt", Timestamps.now());
        copy.set("stats", computeStats(copy.get("items")));
        ObjectNode entry = Json.obj();
        entry.put("at", JsonValues.jsText(copy.get("updatedAt")));
        entry.put("action", "apply");
        entry.put("applied", countStatus(results, "applied"));
        entry.put("failed", countStatus(results, "failed"));
        entry.put("skipped", countStatus(results, "skipped"));
        arrayField(copy).add(entry);
        return copy;
    }

    // ── 小工具 ──

    private static int countStatus(List<JsonNode> results, String status) {
        int count = 0;
        for (JsonNode result : results) {
            if (status.equals(JsonValues.jsText(result.get("status")))) {
                count += 1;
            }
        }
        return count;
    }

    private static ObjectNode ignoredEntry(int index, String proposalId, String reason) {
        ObjectNode entry = Json.obj();
        entry.put("index", index);
        entry.put("proposalId", proposalId);
        entry.put("reason", reason);
        return entry;
    }

    private static ArrayNode arrayField(ObjectNode session) {
        JsonNode log = session.get("log");
        if (log instanceof ArrayNode array) {
            return array;
        }
        ArrayNode created = Json.arr();
        session.set("log", created);
        return created;
    }

    private static Path resolveDir(Path reviewsDir, Path assetDir, String message) {
        if (reviewsDir != null) {
            return reviewsDir;
        }
        if (assetDir != null) {
            return reviewDirFor(assetDir);
        }
        throw new IllegalStateException(message);
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        array.forEach(items::add);
        return items;
    }

    private static void copyIfPresent(JsonNode source, ObjectNode target, String key) {
        JsonNode value = source.get(key);
        if (value != null && !value.isMissingNode()) {
            target.set(key, value.deepCopy());
        }
    }

    /** JS: {@code clone(value === undefined ? null : value)}——缺失归一成 JSON null，其余深拷贝。 */
    private static JsonNode cloneOrNull(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value.deepCopy();
    }

    private static JsonNode cloneOr(JsonNode value, JsonNode fallback) {
        return JsonValues.truthy(value) ? value.deepCopy() : fallback;
    }

    /** JS: {@code Array.isArray(value) ? clone(value) : []}——非数组（含缺失）一律收敛成空数组。 */
    private static ArrayNode cloneArrayOrEmpty(JsonNode value) {
        return JsonValues.isArray(value) ? ((ArrayNode) value).deepCopy() : Json.arr();
    }

    private static ObjectNode readObject(Path file) {
        JsonNode node = Json.read(file);
        if (!(node instanceof ObjectNode session)) {
            throw new GraphBuilderException("ORG_GRAPH_REVIEW_CORRUPT",
                    "审核会话不是 JSON 对象：" + file.getFileName(), 500);
        }
        return session;
    }

    private static ObjectNode readObjectOrNull(Path file) {
        try {
            JsonNode node = Json.read(file);
            return node instanceof ObjectNode object ? object : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException error) {
            return 0L;
        }
    }

    private static void atomicWriteJson(Path file, JsonNode value) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.writePretty(value), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            throw new GraphBuilderException("ORG_GRAPH_REVIEW_WRITE_FAILED",
                    "审核会话写盘失败：" + error.getMessage(), 500);
        }
    }
}
