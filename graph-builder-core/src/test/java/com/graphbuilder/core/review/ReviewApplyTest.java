package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.core.source.ApplyGolden;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审核应用 {@code applyReview}，逐段对齐 {@code parity/dump-apply.js} 的 D 段 golden
 * （Node 侧 {@code tools/review-apply.js}）。
 *
 * <p>会话与条目是<b>手工构造</b>的：真实会话的条目来自 enhance-proposals，但 apply 的分支覆盖
 * 需要「目标漂移 / 缺值 / 不支持字段」这些真实提议里不会同时出现的组合，所以按
 * {@code itemFromProposal} 的形状直接铺条目；形状本身由路由面的 {@code applySessionShape}
 * 段钉住（{@code ReviewApplyEndpointTest}）。
 *
 * <p>断言切片（{@link #assertRecord}）刻意<b>不</b>整体比对 {@code result}：{@code model} 与
 * {@code document} 两棵子树太大且已由 A/C 段各自钉死，这里只取它们参与 apply 语义的部分
 * （行内容、derived、非 has_child 边、节点数、review_log 长度），把注意力留在补丁结果本身。
 *
 * <p>两类值比对前归一（见 {@link ApplyGolden#normalize}）：{@code applyId}（时钟 + 随机尾串）
 * 与 {@code recheck.scanId}（同理）；{@code appliedAt} 两侧都由固定时钟产出，Java 侧走真实时钟，
 * 时间戳一并归一。
 */
@DisplayName("审核应用：源表补丁 / 语义边补丁 / 重投影 / 复检 / 审计日志")
class ReviewApplyTest {

    private static final ApplyGolden GOLDEN = new ApplyGolden();
    private static final ObjectNode TEMPLATE = GOLDEN.template();
    private static final ObjectNode CONFLICT = GOLDEN.conflict();
    private static final JsonNode DOCUMENT = GOLDEN.projectedConflict().get("document");
    private static final ObjectNode RELATIONS = GOLDEN.relations();
    private static final JsonNode RELATIONS_DOC = GOLDEN.project(RELATIONS).get("document");

    private static String segment(String name) {
        return ApplyGolden.segment("apply", name);
    }

    // ── ① 源表补丁：add / remove / replace / manual + 标量字段 ──

    @Test
    @DisplayName("列表字段四种动作（add 去重合并 / remove 按文本剔除 / replace 整体替换）+ 标量字段")
    void rowListOps() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-add", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["新增问法", "查余额"]}
                """));
        items.add(item("""
                {"proposalId": "pp-remove", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "proposed": ["转账"]}
                """));
        items.add(item("""
                {"proposalId": "pp-replace", "action": "replace", "field": "keywords",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["余额", "账户余额"]}
                """));
        items.add(item("""
                {"proposalId": "pp-manual", "action": "manual", "field": "description",
                 "target": {"kind": "row", "funcId": "10002"}, "decision": "edited",
                 "editedValue": "人工改写的描述"}
                """));
        items.add(item("""
                {"proposalId": "pp-scalar", "action": "replace", "field": "name",
                 "target": {"kind": "row", "funcId": "10003"}, "proposed": "转账汇款（新）"}
                """));
        run("rowListOps", session(items, null));
    }

    // ── ② 守卫：缺值 / 目标不存在 / 字段不支持 / 非 actionable 决策 ──

    @Test
    @DisplayName("守卫：manual 与 edited 未给值 → EDIT_VALUE_REQUIRED；行/字段缺失各有出口；未决策项不进 results")
    void rowGuards() {
        ArrayNode items = Json.arr();
        // editedValue: undefined —— JS 里是「键存在但值为 undefined」，Java 侧用「键不存在」表达
        items.add(itemWithoutEditedValue("""
                {"proposalId": "pp-manual-no-value", "action": "manual", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "decision": "edited"}
                """));
        items.add(itemWithoutEditedValue("""
                {"proposalId": "pp-edited-undefined", "action": "replace", "field": "description",
                 "target": {"kind": "row", "funcId": "10001"}, "decision": "edited"}
                """));
        items.add(item("""
                {"proposalId": "pp-row-missing", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "NOPE"}, "proposed": ["x"]}
                """));
        items.add(item("""
                {"proposalId": "pp-field-bad", "action": "add", "field": "notAField",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["x"]}
                """));
        items.add(item("""
                {"proposalId": "pp-pending", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "decision": "pending",
                 "proposed": ["不该被应用"]}
                """));
        items.add(item("""
                {"proposalId": "pp-rejected", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "decision": "rejected",
                 "proposed": ["也不该被应用"]}
                """));
        items.add(item("""
                {"proposalId": "pp-skipped", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "decision": "skipped",
                 "proposed": ["同上"]}
                """));
        run("rowGuards", session(items, null));
    }

    // ── ③ 前置值校验 ──

    @Test
    @DisplayName("前置值：漂移 → STALE_TARGET；已满足 → ALREADY_SATISFIED；无效果 → NO_EFFECT")
    void rowPreconditions() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-stale", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "current": ["早就不是这个值"],
                 "proposed": ["转账"]}
                """));
        items.add(item("""
                {"proposalId": "pp-satisfied", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "current": ["查余额", "怎么转账"],
                 "proposed": ["查余额"]}
                """));
        items.add(item("""
                {"proposalId": "pp-no-effect", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10002"}, "current": ["查余额"],
                 "proposed": ["查余额"]}
                """));
        items.add(item("""
                {"proposalId": "pp-current-null", "action": "add", "field": "termSets",
                 "target": {"kind": "row", "funcId": "10002"}, "current": null, "proposed": ["明细"]}
                """));
        items.add(item("""
                {"proposalId": "pp-current-empty", "action": "replace", "field": "description",
                 "target": {"kind": "row", "funcId": "10002"}, "current": "", "proposed": "新描述"}
                """));
        run("rowPreconditions", session(items, null));
    }

    @Test
    @DisplayName("同一「行+字段」被首次补丁触碰后，后续补丁不再校验前置值（E01 清理 + E02 扩写可叠加）")
    void rowTouchedChain() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-first", "action": "replace", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "current": ["查余额", "怎么转账"],
                 "proposed": ["查余额"]}
                """));
        items.add(item("""
                {"proposalId": "pp-second", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "current": ["早已漂移"],
                 "proposed": ["账户余额"]}
                """));
        run("rowTouchedChain", session(items, null));
    }

    @Test
    @DisplayName("options.strictCurrent=false：跳过前置值校验，漂移的目标也照改")
    void rowStrictCurrentFalse() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-stale", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "current": ["早就不是这个值"],
                 "proposed": ["转账"]}
                """));
        run("rowStrictCurrentFalse", session(items, null), CONFLICT, DOCUMENT,
                List.of(), List.of(), Json.read("{\"strictCurrent\": false}"));
    }

    // ── ④ 缺模型 / 缺文档 ──

    @Test
    @DisplayName("无源模型：row → MODEL_REQUIRED，reproject → MODEL_REQUIRED，edge 直接改文档")
    void noModel() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-row", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["x"]}
                """));
        items.add(item("""
                {"proposalId": "pp-reproject", "taskId": "E07", "task": "reproject",
                 "action": "reproject", "field": "", "target": {"kind": "document"}}
                """));
        items.add(item("""
                {"proposalId": "pp-edge", "taskId": "E03", "task": "same_relation", "action": "add",
                 "field": "", "target": {"kind": "edge", "sourceId": "LEAF:1", "targetId": "LEAF:2"},
                 "proposed": {"type": "confusable_with",
                              "properties": {"confusable_note": "无模型也要写说明"}}}
                """));
        run("noModel", session(items, null), null, DOCUMENT, List.of(), List.of(), null);
    }

    @Test
    @DisplayName("既无模型也无文档：edge 补丁 → DOCUMENT_REQUIRED，且不触发复检")
    void noModelNoDocument() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-edge", "taskId": "E03", "task": "same_relation", "action": "add",
                 "field": "", "target": {"kind": "edge"}, "proposed": {"source": "a", "target": "b"}}
                """));
        run("noModelNoDocument", session(items, null), null, null, List.of(), List.of(), null);
    }

    // ── ⑤ 语义边补丁 ──

    @Test
    @DisplayName("有源模型的边补丁：写回 sameIds/confusedIds + relationMeta，随后重投影生成边")
    void edgeWithModel() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-edge-conf", "taskId": "E04", "task": "confusable_relation",
                 "action": "add", "field": "", "proposed": {"type": "confusable_with",
                   "properties": {"confusable_note": "人工补充的说明", "status": "越界值应被裁掉"}}}
                """).set("target", edgeTarget(RELATIONS_DOC, "R2", "R4", "confusable_with")));
        items.add(item("""
                {"proposalId": "pp-edge-same", "taskId": "E03", "task": "same_relation",
                 "action": "add", "field": "",
                 "proposed": {"type": "same_as", "properties": {"confusable_note": "same_as 不带说明"}}}
                """).set("target", edgeTarget(RELATIONS_DOC, "R3", "R4", "same_as")));
        items.add(item("""
                {"proposalId": "pp-edge-dup", "taskId": "E03", "task": "same_relation",
                 "action": "add", "field": "", "proposed": {"type": "same_as"}}
                """).set("target", edgeTarget(RELATIONS_DOC, "R2", "R3", "same_as")));
        items.add(item("""
                {"proposalId": "pp-edge-remove", "taskId": "E03", "task": "same_relation",
                 "action": "remove", "field": "", "proposed": {"type": "same_as"}}
                """).set("target", edgeTarget(RELATIONS_DOC, "R2", "R3", "same_as")));
        items.add(item("""
                {"proposalId": "pp-edge-no-endpoint", "taskId": "E03", "task": "same_relation",
                 "action": "add", "field": "", "target": {"kind": "edge"},
                 "proposed": {"type": "same_as"}}
                """));
        // 端点行不存在：sourceId 是真实节点、targetFuncId 指向源表里没有的功能 ID
        ObjectNode rowMissing = item("""
                {"proposalId": "pp-edge-row-missing", "taskId": "E03", "task": "same_relation",
                 "action": "add", "field": "", "proposed": {"type": "same_as"}}
                """);
        ObjectNode rowMissingTarget = Json.obj();
        rowMissingTarget.put("kind", "edge");
        rowMissingTarget.put("sourceId", nodeIdOf(RELATIONS_DOC, "R2"));
        rowMissingTarget.put("targetId", "LEAF:nope");
        rowMissingTarget.put("sourceFuncId", "R2");
        rowMissingTarget.put("targetFuncId", "NOPE");
        rowMissing.set("target", rowMissingTarget);
        items.add(rowMissing);

        ObjectNode extra = Json.obj();
        extra.put("sourceDigest", RELATIONS.get("canonicalDigest").asText());
        run("edgeWithModel", session(items, extra), RELATIONS, RELATIONS_DOC, List.of(), List.of(), null);
    }

    @Test
    @DisplayName("无源模型的边补丁：直接追加文档边，id 走 sha1 兜底，反向重复边跳过")
    void edgeWithoutModel() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-dup", "taskId": "E03", "task": "same_relation", "action": "add",
                 "field": "", "target": {"kind": "edge"},
                 "proposed": {"type": "same_as", "source": "LEAF:b", "target": "LEAF:a"}}
                """));
        items.add(item("""
                {"proposalId": "pp-new", "taskId": "E04", "task": "confusable_relation", "action": "add",
                 "field": "", "target": {"kind": "edge"},
                 "proposed": {"type": "confusable_with", "source": "LEAF:a", "target": "LEAF:b",
                              "properties": {"confusable_note": "新说明"}}}
                """));
        items.add(item("""
                {"proposalId": "pp-explicit-id", "taskId": "E04", "task": "confusable_relation",
                 "action": "add", "field": "", "target": {"kind": "edge"},
                 "proposed": {"id": "edge:fixed", "type": "confusable_with",
                              "source": "LEAF:a", "target": "LEAF:b"}}
                """));
        ObjectNode extra = Json.obj();
        extra.put("sourceDigest", "");
        run("edgeWithoutModel", session(items, extra), null, bareDocument(), List.of(), List.of(), null);
    }

    // ── ⑥ 重投影 ──

    @Test
    @DisplayName("E07 单项重投影：summary.reprojected=true，文档被整体换新")
    void reprojectOnly() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-reproject", "taskId": "E07", "task": "reproject",
                 "action": "reproject", "field": "", "target": {"kind": "document"},
                 "ruleIds": ["R05"]}
                """));
        run("reprojectOnly", session(items, null));
    }

    @Test
    @DisplayName("options.reproject=false：E07 与 edge 补丁都 → REPROJECT_DISABLED，源表照改但不再投影")
    void reprojectDisabled() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-reproject", "taskId": "E07", "task": "reproject",
                 "action": "reproject", "field": "", "target": {"kind": "document"}}
                """));
        items.add(item("""
                {"proposalId": "pp-edge", "taskId": "E03", "task": "same_relation", "action": "add",
                 "field": "", "proposed": {"type": "same_as"}}
                """).set("target", edgeTarget(DOCUMENT, "10001", "10002", "same_as")));
        items.add(item("""
                {"proposalId": "pp-row", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["仍会改源表但不再投影"]}
                """));
        run("reprojectDisabled", session(items, null), CONFLICT, DOCUMENT,
                List.of(), List.of(), Json.read("{\"reproject\": false}"));
    }

    // ── ⑦ 不支持的目标 + 摘要漂移 ──

    @Test
    @DisplayName("document/scene 目标 + manual 动作：TARGET_UNSUPPORTED，理由里带 kind/action")
    void unsupportedTarget() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-doc-manual", "action": "manual", "field": "",
                 "target": {"kind": "document"}, "decision": "edited", "editedValue": {"x": 1}}
                """));
        items.add(item("""
                {"proposalId": "pp-scene", "action": "add", "field": "scenes",
                 "target": {"kind": "scene", "funcId": "10001", "sceneIndex": 0}, "proposed": ["x"]}
                """));
        run("unsupportedTarget", session(items, null));
    }

    @Test
    @DisplayName("会话 sourceDigest 与模型摘要不一致：只加告警，补丁照应用")
    void digestMismatch() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-applied-anyway", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["摘要漂移也要应用"]}
                """));
        ObjectNode extra = Json.obj();
        extra.put("sourceDigest", "sha256:deadbeef");
        run("digestMismatch", session(items, extra));
    }

    // ── ⑧ 复检 ──

    @Test
    @DisplayName("复检：R02 被清掉 → verified=true；无关改动 → verified=false 且 remaining 归因到 R04")
    void recheck() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-fix-r02", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "current": ["转账", "不要转账"],
                 "proposed": ["转账"], "ruleIds": ["R02"]}
                """));
        items.add(item("""
                {"proposalId": "pp-keep-r04", "action": "add", "field": "keywords",
                 "target": {"kind": "row", "funcId": "10002"}, "proposed": ["与规则无关的改动"],
                 "ruleIds": ["R04"]}
                """));
        run("recheck", session(items, null), CONFLICT, DOCUMENT, List.of("R99"), List.of(), null);
    }

    @Test
    @DisplayName("复检豁免：ignoreRuleIds 命中后该规则不再产出 finding，verified 随之翻真")
    void recheckIgnores() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-fix-r02", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "current": ["转账", "不要转账"],
                 "proposed": ["转账"], "ruleIds": ["R02"]}
                """));
        run("recheckIgnores", session(items, null), CONFLICT, DOCUMENT,
                List.of("R02", "R04"), List.of("finding-nope"), null);
    }

    // ── ⑨ 审计日志 ──

    @Test
    @DisplayName("metadata.review_log：已有 199 条 → 追加已决策项后按 200 截断（rejected 也进日志，skipped 不进）")
    void reviewLogCap() {
        ObjectNode document = ((ObjectNode) DOCUMENT).deepCopy();
        ArrayNode history = Json.arr();
        for (int index = 0; index < 199; index += 1) {
            ObjectNode entry = Json.obj();
            entry.put("at", "old-" + index);
            history.add(entry);
        }
        ((ObjectNode) document.get("metadata")).set("review_log", history);

        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-log-1", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001", "nodeId": "LEAF:x", "sceneIndex": 2},
                 "proposed": ["日志问法"]}
                """));
        items.add(item("""
                {"proposalId": "pp-log-2", "action": "remove", "field": "negatives",
                 "target": {"kind": "row", "funcId": "10003"}, "decision": "rejected",
                 "proposed": ["不进日志"]}
                """));
        items.add(item("""
                {"proposalId": "pp-log-3", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10002"}, "decision": "skipped",
                 "proposed": ["也不进日志"]}
                """));
        run("reviewLogCap", session(items, null), CONFLICT, document, List.of(), List.of(), null);
    }

    @Test
    @DisplayName("无文档：只改源表，不触发复检与 review_log，document 相关切片全为 null")
    void noDocument() {
        ArrayNode items = Json.arr();
        items.add(item("""
                {"proposalId": "pp-row", "action": "add", "field": "aliases",
                 "target": {"kind": "row", "funcId": "10001"}, "proposed": ["只有源表"]}
                """));
        run("noDocument", session(items, null), CONFLICT, null, List.of(), List.of(), null);
    }

    // ── ⑩ 入参守卫与常量 ──

    @Test
    @DisplayName("缺 session（或 session.items 不是数组）直接抛错，文案与 Node 逐字一致")
    void throwsWithoutSession() {
        assertThatThrownBy(() -> ReviewApply.applyReview(ReviewApply.Options.of(null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("applyReview 需要 session");
        assertThat(Json.write(TextNode.valueOf("applyReview 需要 session"))).isEqualTo(segment("throwsWithoutSession"));
    }

    @Test
    @DisplayName("SCHEMA_VERSION 与 Node 侧同值（写进审核会话与响应，跨版本共存时靠它兼容）")
    void schemaVersion() {
        assertThat(String.valueOf(ReviewApply.SCHEMA_VERSION)).isEqualTo(segment("schemaVersion"));
    }

    // ── 夹具与断言 ──

    /** dump 脚本的 {@code applyItem(overrides)}：默认值 + 覆盖（同键原位替换，新键追加到末尾）。 */
    private static ObjectNode item(String overrides) {
        ObjectNode base = Json.obj();
        base.put("proposalId", "pp-1");
        base.put("taskId", "E02");
        base.put("task", "negative_cleanup");
        base.put("title", "负例清理");
        base.put("layer", "source");
        base.put("action", "remove");
        base.put("field", "negatives");
        base.set("target", Json.read("{\"kind\": \"row\", \"funcId\": \"10003\"}"));
        base.set("ruleIds", Json.read("[\"R02\"]"));
        base.set("ruleCodes", Json.arr());
        base.putNull("current");
        base.putNull("proposed");
        base.put("source", "rule");
        base.put("confidence", 0.8);
        base.put("auto", true);
        base.put("evidence", "");
        base.set("problems", Json.arr());
        base.set("involvedFunctions", Json.arr());
        base.put("status", "proposed");
        base.put("decision", "accepted");
        base.putNull("editedValue");
        base.put("note", "");
        base.put("operator", "tester");
        base.put("decidedAt", ApplyGolden.FIXED_NOW);
        base.set("apply", Json.read(
                "{\"status\": \"pending\", \"reason\": \"\", \"appliedValue\": null,"
                        + " \"verified\": null, \"remaining\": []}"));
        Json.read(overrides).fields().forEachRemaining(entry -> base.set(entry.getKey(), entry.getValue()));
        return base;
    }

    /** JS 的 {@code editedValue: undefined}：键存在但值为 undefined，Java 侧等价为「键不存在」。 */
    private static ObjectNode itemWithoutEditedValue(String overrides) {
        ObjectNode base = item(overrides);
        base.remove("editedValue");
        return base;
    }

    /** dump 脚本的 {@code applySession(items, extra)}。 */
    private static ObjectNode session(ArrayNode items, ObjectNode extra) {
        ObjectNode byRule = Json.obj();
        byRule.put("R02", 2);
        byRule.put("R04", 1);
        ObjectNode baseline = Json.obj();
        baseline.set("byRule", byRule);
        ObjectNode session = Json.obj();
        session.put("schema", 1);
        session.put("reviewId", "rv-apply");
        session.put("assetId", "asset-a");
        session.put("createdAt", ApplyGolden.FIXED_NOW);
        session.put("updatedAt", ApplyGolden.FIXED_NOW);
        session.put("operator", "tester");
        session.put("scanId", "qs-apply");
        session.put("proposalId", "ep-apply");
        session.put("sourceDigest", CONFLICT.get("canonicalDigest").asText());
        session.put("semanticDigest", GraphProjector.semanticDigest(DOCUMENT));
        session.set("baseline", baseline);
        session.set("items", items);
        session.set("log", Json.arr());
        session.set("stats", ReviewStore.computeStats(items));
        if (extra != null) {
            extra.fields().forEachRemaining(entry -> session.set(entry.getKey(), entry.getValue()));
        }
        return session;
    }

    private static ObjectNode bareDocument() {
        return (ObjectNode) Json.read("""
                {
                  "document_id": "bare",
                  "nodes": [
                    {"id": "LEAF:a", "type": "LEAF", "properties": {"title": "甲"}},
                    {"id": "LEAF:b", "type": "LEAF", "properties": {"title": "乙"}}
                  ],
                  "edges": [{"id": "edge:same_as:existing", "type": "same_as",
                             "source": "LEAF:a", "target": "LEAF:b", "properties": {}}],
                  "metadata": {}
                }
                """);
    }

    private static String nodeIdOf(JsonNode document, String funcId) {
        for (JsonNode node : document.path("nodes")) {
            JsonNode properties = node.get("properties");
            if (properties != null && funcId.equals(properties.path("func_id").asText())) {
                return node.path("id").asText();
            }
        }
        return "";
    }

    private static ObjectNode edgeTarget(JsonNode document, String from, String to, String edgeType) {
        ObjectNode target = Json.obj();
        target.put("kind", "edge");
        target.put("sourceId", nodeIdOf(document, from));
        target.put("targetId", nodeIdOf(document, to));
        target.put("sourceFuncId", from);
        target.put("targetFuncId", to);
        target.put("edgeType", edgeType);
        return target;
    }

    /** {@code runApply(name, options)}：缺省模型 / 文档 / 模板与 dump 脚本一致。 */
    private static void run(String name, ObjectNode session) {
        run(name, session, CONFLICT, DOCUMENT, List.of(), List.of(), null);
    }

    private static void run(String name, ObjectNode session, JsonNode model, JsonNode document,
                            List<String> ignoreRuleIds, List<String> ignoreFindingIds, JsonNode options) {
        ObjectNode result = ReviewApply.applyReview(new ReviewApply.Options(
                session, model, document, TEMPLATE, ignoreRuleIds, ignoreFindingIds, false,
                null, null, options));
        assertRecord(name, result);
    }

    /** dump 脚本的 {@code record(name, result)}：只切与 apply 语义相关的字段（见类 Javadoc）。 */
    private static void assertRecord(String name, ObjectNode result) {
        ObjectNode shape = Json.obj();
        ArrayNode keys = Json.arr();
        result.fieldNames().forEachRemaining(keys::add);
        shape.set("keys", keys);
        for (String key : List.of("schema", "applyId", "reviewId", "appliedAt", "summary",
                "warnings", "applied", "recheck", "reviewLog")) {
            shape.set(key, result.get(key));
        }
        JsonNode session = result.get("session");
        shape.set("sessionStats", session.get("stats"));
        shape.set("sessionLog", session.get("log"));
        ArrayNode sessionApply = Json.arr();
        for (JsonNode entry : session.path("items")) {
            ObjectNode item = Json.obj();
            item.set("proposalId", entry.get("proposalId"));
            item.set("apply", entry.get("apply"));
            sessionApply.add(item);
        }
        shape.set("sessionApply", sessionApply);
        shape.set("sourceDigest", result.get("sourceDigest"));
        shape.set("semanticDigest", result.get("semanticDigest"));

        JsonNode model = result.get("model");
        if (JsonValues.truthy(model)) {
            shape.set("modelDigest", model.get("canonicalDigest"));
            ArrayNode modelRows = Json.arr();
            for (JsonNode row : model.path("rows")) {
                ObjectNode entry = Json.obj();
                for (String key : List.of("funcId", "name", "aliases", "negatives", "keywords",
                        "description", "sameIds", "confusedIds", "confusedNotes", "jumpParam")) {
                    copyIfPresent(row, entry, key);
                }
                modelRows.add(entry);
            }
            shape.set("modelRows", modelRows);
            shape.set("modelDerived", model.get("derived"));
        } else {
            shape.putNull("modelDigest");
            shape.putNull("modelRows");
            shape.putNull("modelDerived");
        }

        JsonNode document = result.get("document");
        if (JsonValues.truthy(document)) {
            shape.put("documentSemanticDigest", GraphProjector.semanticDigest(document));
            ArrayNode edges = Json.arr();
            for (JsonNode edge : document.path("edges")) {
                if ("has_child".equals(edge.path("type").asText())) {
                    continue;
                }
                ObjectNode entry = Json.obj();
                for (String key : List.of("id", "type", "source", "target", "properties")) {
                    copyIfPresent(edge, entry, key);
                }
                edges.add(entry);
            }
            shape.set("documentEdges", edges);
            shape.put("documentNodeCount", document.path("nodes").size());
            JsonNode reviewLog = document.path("metadata").get("review_log");
            if (JsonValues.isArray(reviewLog)) {
                shape.put("reviewLogLength", reviewLog.size());
            } else {
                shape.putNull("reviewLogLength");
            }
        } else {
            shape.putNull("documentSemanticDigest");
            shape.putNull("documentEdges");
            shape.putNull("documentNodeCount");
            shape.putNull("reviewLogLength");
        }

        assertThat(ApplyGolden.normalize(Json.write(shape)))
                .as("golden.apply.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    /** JS 对象字面量里取到 {@code undefined} 的键会被 JSON.stringify 整个丢掉，这里同口径。 */
    private static void copyIfPresent(JsonNode source, ObjectNode target, String key) {
        JsonNode value = source.get(key);
        if (value != null) {
            target.set(key, value);
        }
    }
}
