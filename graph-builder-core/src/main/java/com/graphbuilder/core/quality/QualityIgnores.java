package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 质量豁免：规则级 + 单条 finding 级。
 *
 * <p>移植自 {@code tools/quality-ignores.js}。存储于 {@code <asset>/quality/ignores.json}：
 * {@code entries} 为当前生效的豁免，{@code audit} 为追加式审计流水。
 * 豁免只影响「活动 finding / 门禁阻断」，不修改规则注册表与源数据；撤销即恢复，历史留在 audit。
 */
public final class QualityIgnores {

    public static final int SCHEMA = 2;
    public static final String FILE_NAME = "ignores.json";
    public static final String ACTION_RULE_ADD = "ignore.rule.added";
    public static final String ACTION_RULE_REMOVE = "ignore.rule.removed";
    public static final String ACTION_FINDING_ADD = "ignore.finding.added";
    public static final String ACTION_FINDING_REMOVE = "ignore.finding.removed";

    private static final List<String> ACTIONS =
            List.of(ACTION_RULE_ADD, ACTION_RULE_REMOVE, ACTION_FINDING_ADD, ACTION_FINDING_REMOVE);

    /** finding 指纹格式：qf-&lt;sha1 前 16 位&gt;（QualityFinding.fingerprint）。 */
    private static final Pattern FINDING_ID_RE = Pattern.compile("^qf-[0-9a-f]{16}$");

    private static final List<String> TARGET_KEYS =
            List.of("kind", "funcId", "nodeId", "edgeId", "rowNumber", "column", "sceneIndex", "field");

    private QualityIgnores() {
    }

    public static Path storePath(Path storageDir) {
        return storageDir.resolve("quality").resolve(FILE_NAME);
    }

    public static ObjectNode emptyStore() {
        ObjectNode store = Json.obj();
        store.put("schema", SCHEMA);
        store.put("updatedAt", "");
        store.set("entries", Json.arr());
        store.set("audit", Json.arr());
        return store;
    }

    public static ObjectNode load(Path storageDir) {
        JsonNode raw = Json.readIfExists(storePath(storageDir));
        return normalize(raw);
    }

    public static ObjectNode save(Path storageDir, ObjectNode store) {
        ObjectNode normalized = normalize(store);
        normalized.put("updatedAt", Timestamps.now());
        Path file = storePath(storageDir);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.writePretty(normalized));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return normalized;
    }

    /** 结构化清单（含是否到期），供前端一次渲染规则级 / 单条两个页签。 */
    public static ObjectNode listActive(Path storageDir, Instant now) {
        long stamp = stampOf(now);
        ObjectNode store = load(storageDir);
        ArrayNode entries = Json.arr();
        ArrayNode ruleIds = Json.arr();
        ArrayNode findingIds = Json.arr();
        for (JsonNode entry : store.get("entries")) {
            ObjectNode copy = ((ObjectNode) entry).deepCopy();
            boolean active = isActive(copy, stamp);
            copy.put("active", active);
            entries.add(copy);
            if (!active) {
                continue;
            }
            if ("rule".equals(JsonValues.asText(copy.get("kind")))) {
                ruleIds.add(JsonValues.asText(copy.get("ruleId")));
            } else if ("finding".equals(JsonValues.asText(copy.get("kind")))) {
                findingIds.add(JsonValues.asText(copy.get("findingId")));
            }
        }
        ObjectNode result = Json.obj();
        result.set("ruleIds", ruleIds);
        result.set("findingIds", findingIds);
        result.set("entries", entries);
        return result;
    }

    public static List<String> activeRuleIds(Path storageDir, Instant now) {
        return collectIds(storageDir, now, "rule", "ruleId");
    }

    public static List<String> activeFindingIds(Path storageDir, Instant now) {
        return collectIds(storageDir, now, "finding", "findingId");
    }

    /** 写操作结果：{@code store} 为归一化后的完整存储，{@code entry} 为本次新增/撤销的条目。 */
    public record IgnoreResult(ObjectNode store, ObjectNode entry) {
    }

    private static List<String> collectIds(Path storageDir, Instant now, String kind, String field) {
        long stamp = stampOf(now);
        List<String> ids = new ArrayList<>();
        for (JsonNode entry : load(storageDir).get("entries")) {
            if (kind.equals(JsonValues.asText(entry.get("kind"))) && isActive(entry, stamp)) {
                ids.add(JsonValues.asText(entry.get(field)));
            }
        }
        return ids;
    }

    /** 新增规则级豁免（重复规则拒绝；原因必填；到期时间可选）。 */
    public static IgnoreResult addRuleIgnore(Path storageDir, ObjectNode input) {
        String ruleId = JsonValues.trimmedField(input, "ruleId").toUpperCase();
        QualityRule rule = QualityRules.ruleForId(ruleId);
        if (rule == null) {
            throw fail("QUALITY_IGNORE_RULE_UNKNOWN", "规则不存在：" + (ruleId.isEmpty() ? "(空)" : ruleId));
        }
        String reason = JsonValues.trimmedField(input, "reason");
        requireReason(reason, "规则级");
        String expiresAt = normalizeTime(input.get("expiresAt"));
        ObjectNode store = load(storageDir);
        if (containsEntry(store, "rule", "ruleId", rule.id())) {
            throw fail("QUALITY_IGNORE_DUPLICATE", "该规则已豁免：" + rule.id());
        }
        String at = Timestamps.now();
        ObjectNode entry = Json.obj();
        entry.put("kind", "rule");
        entry.put("ruleId", rule.id());
        entry.put("code", rule.code());
        applyBase(entry, input, reason, at, expiresAt);
        appendEntry(store, entry);
        ObjectNode audit = Json.obj();
        audit.put("at", at);
        audit.put("action", ACTION_RULE_ADD);
        audit.put("kind", "rule");
        audit.put("ruleId", rule.id());
        audit.put("code", rule.code());
        audit.put("reason", reason);
        audit.put("note", JsonValues.trimmedField(input, "note"));
        audit.put("operator", JsonValues.asText(entry.get("operator")));
        putOrNull(audit, "expiresAt", expiresAt);
        appendAudit(store, audit);
        return new IgnoreResult(save(storageDir, store), entry);
    }

    /** 撤销规则级豁免（未命中报错；撤销动作同样进审计）。 */
    public static IgnoreResult removeRuleIgnore(Path storageDir, ObjectNode input) {
        String ruleId = JsonValues.trimmedField(input, "ruleId").toUpperCase();
        ObjectNode store = load(storageDir);
        ObjectNode entry = removeEntry(store, "rule", "ruleId", ruleId);
        if (entry == null) {
            throw fail("QUALITY_IGNORE_NOT_FOUND", "该规则不在豁免清单中：" + (ruleId.isEmpty() ? "(空)" : ruleId));
        }
        ObjectNode audit = Json.obj();
        audit.put("at", Timestamps.now());
        audit.put("action", ACTION_RULE_REMOVE);
        audit.put("kind", "rule");
        audit.put("ruleId", JsonValues.asText(entry.get("ruleId")));
        audit.put("code", JsonValues.asText(entry.get("code")));
        audit.put("reason", JsonValues.trimmedField(input, "reason"));
        audit.put("note", JsonValues.trimmedField(input, "note"));
        audit.put("operator", operatorOf(input));
        audit.set("expiresAt", entry.get("expiresAt"));
        appendAudit(store, audit);
        return new IgnoreResult(save(storageDir, store), entry);
    }

    /** 新增单条 finding 豁免（按指纹命中；重复拒绝；原因必填；到期时间可选）。 */
    public static IgnoreResult addFindingIgnore(Path storageDir, ObjectNode input) {
        String findingId = JsonValues.trimmedField(input, "findingId").toLowerCase();
        if (!FINDING_ID_RE.matcher(findingId).matches()) {
            throw fail("QUALITY_IGNORE_FINDING_INVALID",
                    "finding 指纹格式非法：" + (findingId.isEmpty() ? "(空)" : findingId));
        }
        String ruleId = JsonValues.trimmedField(input, "ruleId").toUpperCase();
        QualityRule rule = QualityRules.ruleForId(ruleId);
        if (rule == null) {
            throw fail("QUALITY_IGNORE_RULE_UNKNOWN", "规则不存在：" + (ruleId.isEmpty() ? "(空)" : ruleId));
        }
        String reason = JsonValues.trimmedField(input, "reason");
        requireReason(reason, "单条 finding");
        String expiresAt = normalizeTime(input.get("expiresAt"));
        ObjectNode store = load(storageDir);
        if (containsEntry(store, "finding", "findingId", findingId)) {
            throw fail("QUALITY_IGNORE_DUPLICATE", "该 finding 已豁免：" + findingId);
        }
        String at = Timestamps.now();
        ObjectNode entry = Json.obj();
        entry.put("kind", "finding");
        entry.put("findingId", findingId);
        entry.put("ruleId", rule.id());
        entry.put("code", rule.code());
        entry.set("target", normalizeTarget(input.get("target")));
        entry.put("message", JsonValues.trimmedField(input, "message"));
        applyBase(entry, input, reason, at, expiresAt);
        appendEntry(store, entry);
        ObjectNode audit = Json.obj();
        audit.put("at", at);
        audit.put("action", ACTION_FINDING_ADD);
        audit.put("kind", "finding");
        audit.put("findingId", findingId);
        audit.put("ruleId", rule.id());
        audit.put("code", rule.code());
        audit.set("target", entry.get("target"));
        audit.put("message", JsonValues.asText(entry.get("message")));
        audit.put("reason", reason);
        audit.put("note", JsonValues.trimmedField(input, "note"));
        audit.put("operator", JsonValues.asText(entry.get("operator")));
        putOrNull(audit, "expiresAt", expiresAt);
        appendAudit(store, audit);
        return new IgnoreResult(save(storageDir, store), entry);
    }

    /** 撤销单条 finding 豁免。 */
    public static IgnoreResult removeFindingIgnore(Path storageDir, ObjectNode input) {
        String findingId = JsonValues.trimmedField(input, "findingId").toLowerCase();
        ObjectNode store = load(storageDir);
        ObjectNode entry = removeEntry(store, "finding", "findingId", findingId);
        if (entry == null) {
            throw fail("QUALITY_IGNORE_NOT_FOUND",
                    "该 finding 不在豁免清单中：" + (findingId.isEmpty() ? "(空)" : findingId));
        }
        ObjectNode audit = Json.obj();
        audit.put("at", Timestamps.now());
        audit.put("action", ACTION_FINDING_REMOVE);
        audit.put("kind", "finding");
        audit.put("findingId", findingId);
        audit.put("ruleId", JsonValues.asText(entry.get("ruleId")));
        audit.put("code", JsonValues.asText(entry.get("code")));
        audit.set("target", entry.get("target"));
        audit.put("message", JsonValues.asText(entry.get("message")));
        audit.put("reason", JsonValues.trimmedField(input, "reason"));
        audit.put("note", JsonValues.trimmedField(input, "note"));
        audit.put("operator", operatorOf(input));
        audit.set("expiresAt", entry.get("expiresAt"));
        appendAudit(store, audit);
        return new IgnoreResult(save(storageDir, store), entry);
    }

    // ── 内部工具 ──

    private static void applyBase(ObjectNode entry, ObjectNode input, String reason, String createdAt,
                                  String expiresAt) {
        entry.put("reason", reason);
        entry.put("note", JsonValues.trimmedField(input, "note"));
        entry.put("operator", operatorOf(input));
        entry.put("createdAt", createdAt);
        putOrNull(entry, "expiresAt", expiresAt);
    }

    private static String operatorOf(ObjectNode input) {
        String operator = JsonValues.trimmedField(input, "operator");
        return operator.isEmpty() ? "匿名" : operator;
    }

    private static void putOrNull(ObjectNode target, String key, String value) {
        if (value == null) {
            target.putNull(key);
        } else {
            target.put(key, value);
        }
    }

    private static void requireReason(String reason, String kindLabel) {
        if (reason == null || reason.isEmpty()) {
            throw fail("QUALITY_IGNORE_REASON_REQUIRED", kindLabel + "豁免必须填写原因");
        }
    }

    private static GraphBuilderException fail(String code, String message) {
        return new GraphBuilderException(code, message, 400);
    }

    private static boolean containsEntry(ObjectNode store, String kind, String field, String value) {
        for (JsonNode entry : store.get("entries")) {
            if (kind.equals(JsonValues.asText(entry.get("kind")))
                    && value.equals(JsonValues.asText(entry.get(field)))) {
                return true;
            }
        }
        return false;
    }

    private static void appendEntry(ObjectNode store, ObjectNode entry) {
        ((ArrayNode) store.get("entries")).add(entry);
    }

    private static void appendAudit(ObjectNode store, ObjectNode audit) {
        ((ArrayNode) store.get("audit")).add(audit);
    }

    private static ObjectNode removeEntry(ObjectNode store, String kind, String field, String value) {
        ArrayNode entries = (ArrayNode) store.get("entries");
        for (int index = 0; index < entries.size(); index += 1) {
            JsonNode entry = entries.get(index);
            if (kind.equals(JsonValues.asText(entry.get("kind")))
                    && value.equals(JsonValues.asText(entry.get(field)))) {
                entries.remove(index);
                return (ObjectNode) entry;
            }
        }
        return null;
    }

    /** 目标定位快照：只保留指纹涉及字段，避免把整份 properties 写进豁免文件。 */
    private static JsonNode normalizeTarget(JsonNode target) {
        if (!JsonValues.isObject(target)) {
            return null;
        }
        ObjectNode result = Json.obj();
        for (String key : TARGET_KEYS) {
            JsonNode value = target.get(key);
            if (value == null || value.isNull() || (value.isTextual() && value.textValue().isEmpty())) {
                continue;
            }
            result.set(key, value);
        }
        return result.isEmpty() ? null : result;
    }

    private static long stampOf(Instant now) {
        return now == null ? System.currentTimeMillis() : now.toEpochMilli();
    }

    private static boolean isActive(JsonNode entry, long stamp) {
        JsonNode expiresAt = entry.get("expiresAt");
        if (expiresAt == null || expiresAt.isNull() || JsonValues.asText(expiresAt).isEmpty()) {
            return true;
        }
        // 解析不了等价于 JS 的 Date.parse → NaN，而 NaN > stamp 为 false：按「已过期」处理，
        // 不能让坏数据把豁免变成永久生效
        Instant expires = Timestamps.parse(JsonValues.asText(expiresAt));
        return expires != null && expires.toEpochMilli() > stamp;
    }

    /**
     * 到期时间归一：空 → null（永不过期）；可解析 → ISO 串；不可解析 → 抛
     * {@code QUALITY_IGNORE_EXPIRES_INVALID}，对应 Node 侧 undefined / null 的双语义。
     */
    private static String normalizeTime(JsonNode value) {
        String raw = JsonValues.asText(value).trim();
        if (raw.isEmpty()) {
            return null;
        }
        Instant parsed = Timestamps.parse(raw);
        if (parsed == null) {
            throw fail("QUALITY_IGNORE_EXPIRES_INVALID", "豁免到期时间格式非法：" + raw);
        }
        return Timestamps.iso(parsed);
    }

    /** 读入即归一：坏文件按空存储处理（与 Node 侧 catch → emptyStore 一致）。 */
    private static ObjectNode normalize(JsonNode store) {
        ObjectNode result = Json.obj();
        result.put("schema", SCHEMA);
        result.put("updatedAt", store == null ? "" : JsonValues.trimmedField(store, "updatedAt"));
        ArrayNode entries = Json.arr();
        ArrayNode audit = Json.arr();
        if (store != null && JsonValues.isArray(store.get("entries"))) {
            for (JsonNode entry : store.get("entries")) {
                ObjectNode normalized = normalizeEntry(entry);
                if (normalized != null) {
                    entries.add(normalized);
                }
            }
        }
        if (store != null && JsonValues.isArray(store.get("audit"))) {
            for (JsonNode item : store.get("audit")) {
                ObjectNode normalized = normalizeAudit(item);
                if (normalized != null) {
                    audit.add(normalized);
                }
            }
        }
        result.set("entries", entries);
        result.set("audit", audit);
        return result;
    }

    private static ObjectNode normalizeEntry(JsonNode entry) {
        if (!JsonValues.isObject(entry)) {
            return null;
        }
        ObjectNode result = Json.obj();
        if ("finding".equals(JsonValues.trimmedField(entry, "kind"))) {
            String findingId = JsonValues.trimmedField(entry, "findingId").toLowerCase();
            if (findingId.isEmpty()) {
                return null;
            }
            result.put("kind", "finding");
            result.put("findingId", findingId);
            result.put("ruleId", JsonValues.trimmedField(entry, "ruleId").toUpperCase());
            result.put("code", JsonValues.trimmedField(entry, "code"));
            result.set("target", normalizeTarget(entry.get("target")));
            result.put("message", JsonValues.trimmedField(entry, "message"));
        } else {
            String ruleId = JsonValues.trimmedField(entry, "ruleId").toUpperCase();
            if (ruleId.isEmpty()) {
                return null;
            }
            result.put("kind", "rule");
            result.put("ruleId", ruleId);
            result.put("code", JsonValues.trimmedField(entry, "code"));
        }
        result.put("reason", JsonValues.trimmedField(entry, "reason"));
        result.put("note", JsonValues.trimmedField(entry, "note"));
        String operator = JsonValues.trimmedField(entry, "operator");
        result.put("operator", operator.isEmpty() ? "匿名" : operator);
        result.put("createdAt", JsonValues.trimmedField(entry, "createdAt"));
        String expiresAt = JsonValues.trimmedField(entry, "expiresAt");
        putOrNull(result, "expiresAt", expiresAt.isEmpty() ? null : expiresAt);
        return result;
    }

    private static ObjectNode normalizeAudit(JsonNode item) {
        if (!JsonValues.isObject(item)) {
            return null;
        }
        String action = JsonValues.trimmedField(item, "action");
        if (!ACTIONS.contains(action)) {
            return null;
        }
        boolean finding = ACTION_FINDING_ADD.equals(action) || ACTION_FINDING_REMOVE.equals(action);
        ObjectNode result = Json.obj();
        result.put("at", JsonValues.trimmedField(item, "at"));
        result.put("action", action);
        result.put("kind", finding ? "finding" : "rule");
        result.put("ruleId", JsonValues.trimmedField(item, "ruleId").toUpperCase());
        result.put("findingId", finding ? JsonValues.trimmedField(item, "findingId").toLowerCase() : "");
        result.put("code", JsonValues.trimmedField(item, "code"));
        result.set("target", finding ? normalizeTarget(item.get("target")) : null);
        result.put("message", finding ? JsonValues.trimmedField(item, "message") : "");
        result.put("reason", JsonValues.trimmedField(item, "reason"));
        result.put("note", JsonValues.trimmedField(item, "note"));
        String operator = JsonValues.trimmedField(item, "operator");
        result.put("operator", operator.isEmpty() ? "匿名" : operator);
        String expiresAt = JsonValues.trimmedField(item, "expiresAt");
        putOrNull(result, "expiresAt", expiresAt.isEmpty() ? null : expiresAt);
        return result;
    }
}
