package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2B-1 的对拍夹具：装载 {@code parity/dump-enhance.js} 在 Node 版实现上实跑产出的 golden，
 * 并提供与之<b>逐一对应</b>的输入夹具（源表、图谱文档、合成 finding、假 LLM）。
 *
 * <p>做成 public 是因为 {@code com.graphbuilder.core.review.ReviewStoreTest} 也要用同一套输入
 * 跑一遍 {@link EnhanceProposals#propose}，再把产物喂给 review-store——这条链路本身就是
 * Node 侧 {@code runEnhanceProposals} 的顺序，拆开测会漏掉「提议形态变化导致会话条目变化」的回归。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.6。
 */
public final class EnhanceGolden {

    public static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String RESOURCE = "/parity/enhance-golden.json";

    private static JsonNode golden;

    private final ObjectNode template;

    public EnhanceGolden() {
        template = loadFixture();
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = EnhanceGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-enhance.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /** 取一段 golden 的紧凑原文（golden 里存的就是 {@code JSON.stringify} 的结果）。 */
    public static String segment(String group, String name) {
        JsonNode node = loadGolden().path(group).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是字符串", group, name).isTrue();
        return node.asText();
    }

    public static JsonNode root() {
        return loadGolden();
    }

    public static String llmReply(String taskId) {
        return loadGolden().path("llmReplies").path(taskId).asText();
    }

    public ObjectNode template() {
        return template.deepCopy();
    }

    private static ObjectNode loadFixture() {
        try (InputStream stream = EnhanceGolden.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── 源表与文档夹具（与 dump-enhance.js 的 taskModel / taskDocument 同构）──

    private static ObjectNode row(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("path", "");
        row.put("description", "");
        row.set("keywords", Json.arr());
        row.set("termSets", Json.arr());
        row.set("aliases", Json.arr());
        row.set("negatives", Json.arr());
        row.set("capabilityRefs", Json.arr());
        row.set("sameIds", Json.arr());
        row.set("samePaths", Json.arr());
        row.set("confusedIds", Json.arr());
        row.set("confusedPaths", Json.arr());
        row.put("jumpParam", "");
        row.putNull("intentFlag");
        row.put("level", "");
        row.put("rowStatus", "valid");
        return row;
    }

    private static ObjectNode model(ArrayNode rows) {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        headers.add("上级功能ID");
        model.set("headers", headers);
        model.set("rows", rows);
        return model;
    }

    private static void fill(ObjectNode row, String path, String description, String aliases,
                             String termSets, String negatives, Boolean intentFlag) {
        row.put("path", path);
        row.put("description", description);
        row.set("aliases", textArray(aliases));
        row.set("termSets", textArray(termSets));
        row.set("negatives", textArray(negatives));
        if (intentFlag != null) {
            row.put("intentFlag", intentFlag);
        }
    }

    private static ArrayNode textArray(String csv) {
        ArrayNode node = Json.arr();
        if (csv != null && !csv.isEmpty()) {
            for (String item : csv.split(",")) {
                node.add(item);
            }
        }
        return node;
    }

    /** 四行源表：E03/E04/E05/E06 都要求「源表行 + 图节点」两端都能按 funcId 查到。 */
    public ObjectNode taskModel() {
        ArrayNode rows = Json.arr();
        rows.add(row(1, "00000", "", "手机银行"));
        ObjectNode balance = row(2, "10001", "00000", "余额查询");
        fill(balance, "手机银行>账户>余额查询", "查询账户余额", "查余额", "余额查询", "不要转账", null);
        rows.add(balance);
        ObjectNode detail = row(3, "10002", "00000", "明细查询");
        fill(detail, "手机银行>账户>明细查询", "查询交易明细", "查明细", null, "查明细", null);
        rows.add(detail);
        ObjectNode transfer = row(4, "10003", "00000", "转账汇款");
        fill(transfer, "手机银行>账户>转账汇款", "办理转账", "转账", null, null, null);
        rows.add(transfer);
        return model(rows);
    }

    public ObjectNode taskDocument() {
        ObjectNode document = Json.obj();
        document.put("document_id", "fixture");
        ArrayNode nodes = Json.arr();
        nodes.add(node("n-root", "ROOT", "00000", "手机银行", "root"));
        nodes.add(node("n-10001", "LEAF", "10001", "余额查询", "leaf"));
        nodes.add(node("n-10002", "LEAF", "10002", "明细查询", "leaf"));
        nodes.add(node("n-10003", "LEAF", "10003", "转账汇款", "leaf"));
        document.set("nodes", nodes);
        ArrayNode edges = Json.arr();
        edges.add(edge("edge:has_child:root", "has_child", "n-root", "n-10001"));
        document.set("edges", edges);
        return document;
    }

    private static ObjectNode node(String id, String type, String funcId, String title, String role) {
        ObjectNode node = Json.obj();
        node.put("id", id);
        node.put("type", type);
        ObjectNode properties = Json.obj();
        properties.put("func_id", funcId);
        properties.put("title", title);
        properties.put("node_role", role);
        node.set("properties", properties);
        return node;
    }

    private static ObjectNode edge(String id, String type, String source, String target) {
        ObjectNode edge = Json.obj();
        edge.put("id", id);
        edge.put("type", type);
        edge.put("source", source);
        edge.put("target", target);
        return edge;
    }

    /** 与 dump-enhance.js 的 conflictModel 同构：真实扫描能同时点着 R02 exact 与 R04 exact。 */
    public ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        rows.add(row(1, "00000", "", "手机银行"));
        rows.add(row(2, "10000", "00000", "账户"));
        ObjectNode balance = row(3, "10001", "10000", "余额查询");
        fill(balance, "手机银行>账户>余额查询", "查询账户余额", "查余额,怎么转账", "余额查询", "怎么转账", true);
        balance.set("keywords", textArray("余额"));
        rows.add(balance);
        ObjectNode detail = row(4, "10002", "10000", "明细查询");
        fill(detail, "", "查询交易明细", "查余额", null, null, true);
        rows.add(detail);
        ObjectNode transfer = row(5, "10003", "10000", "转账汇款");
        fill(transfer, "", "办理转账", "转账", null, "转账,不要转账", true);
        rows.add(transfer);
        return model(rows);
    }

    /** 空源表（{@code buildModel([])}）：仍会触发一次真实扫描，用于校验 scanId 等派生键。 */
    public ObjectNode emptyModel() {
        return model(Json.arr());
    }

    /** 与 dump-enhance.js 的 alignModel 同构：R01 是纯 LLM 规则，确定性扫描产不出 finding。 */
    public ObjectNode alignModel() {
        ArrayNode rows = Json.arr();
        rows.add(row(1, "00000", "", "手机银行"));
        ObjectNode balance = row(2, "10001", "00000", "余额查询");
        fill(balance, "", "查询账户余额", "查余额,转账", "余额查询", null, true);
        rows.add(balance);
        return model(rows);
    }

    // ── 合成 finding ──

    private static final Map<String, String> RULE_CODE = new LinkedHashMap<>();

    static {
        RULE_CODE.put("R01", "SOURCE_DESC_PROFILE_MISMATCH");
        RULE_CODE.put("R02", "RECALL_NEGATIVE_ALIAS_CONFLICT");
        RULE_CODE.put("R03", "CROSS_DESC_CONFLICT");
        RULE_CODE.put("R04", "CROSS_ALIAS_CONFLICT");
        RULE_CODE.put("G01", "GRAPH_TEMPLATE_SCHEMA");
        RULE_CODE.put("G02", "GRAPH_STRUCTURAL_DEFECT");
    }

    /**
     * 合成 finding。形态与 quality-scan / quality-semantic 的真实产物对齐；
     * {@code values} 传 null 时整个键不出现（R01 的真实形态就是没有 values）。
     */
    public static ObjectNode finding(String ruleId, String funcId, JsonNode values, String message) {
        boolean graph = ruleId.charAt(0) == 'G';
        ObjectNode target = Json.obj();
        if (graph) {
            target.put("kind", "node");
            target.put("nodeId", "n-" + funcId);
            target.put("funcId", funcId);
        } else {
            target.put("kind", "row");
            target.put("funcId", funcId);
            target.putNull("rowNumber");
        }
        return finding(ruleId, funcId, values, message, target);
    }

    public static ObjectNode finding(String ruleId, String funcId, JsonNode values, String message,
                                     ObjectNode target) {
        boolean graph = ruleId.charAt(0) == 'G';
        String code = RULE_CODE.get(ruleId);
        ObjectNode finding = Json.obj();
        finding.put("id", "qf-" + ruleId + "-" + funcId);
        finding.put("ruleId", ruleId);
        finding.put("code", code);
        finding.put("layer", graph ? "graph" : "source");
        finding.put("category", graph ? "structure" : "semantic");
        finding.put("severity", graph ? "error" : "warning");
        finding.put("engine", graph ? "rule" : "mixed");
        finding.put("subject", graph ? "document" : "description");
        finding.put("origin", "deterministic");
        finding.put("blocking", graph);
        finding.put("title", code);
        finding.put("message", message == null ? code : message);
        finding.put("suggestion", "");
        finding.set("target", target);
        if (values != null) {
            finding.set("values", values);
        }
        finding.putNull("enhance");
        finding.put("rescan", "always");
        return finding;
    }

    /** propose 只读 {@code report.findings / scanId / semanticDigest}，其余键给固定值便于对拍。 */
    public static ObjectNode syntheticReport(List<JsonNode> findings) {
        ObjectNode report = Json.obj();
        report.put("schema", 1);
        report.put("scanId", "scan-synthetic");
        report.put("generatedAt", FIXED_NOW);
        report.put("assetId", "asset-a");
        report.put("sourceDigest", "src-synthetic");
        report.put("semanticDigest", "sem-synthetic");
        ArrayNode list = Json.arr();
        findings.forEach(list::add);
        report.set("findings", list);
        ObjectNode summary = Json.obj();
        summary.put("findingCount", findings.size());
        summary.set("byRule", Json.obj());
        report.set("summary", summary);
        report.set("layers", Json.obj());
        return report;
    }

    public static ObjectNode values(String mode, String otherFuncId, String otherName) {
        ObjectNode node = Json.obj();
        node.put("mode", mode);
        node.put("otherFuncId", otherFuncId);
        node.put("otherName", otherName);
        return node;
    }

    public static ObjectNode conflictValues(String negative, String alias) {
        ObjectNode conflict = Json.obj();
        conflict.put("negative", negative);
        conflict.put("alias", alias);
        ArrayNode conflicts = Json.arr();
        conflicts.add(conflict);
        ObjectNode node = Json.obj();
        node.put("mode", alias == null ? "semantic" : "exact");
        node.set("conflicts", conflicts);
        return node;
    }

    public static ObjectNode semanticConflictValues(String negative, String alias) {
        ObjectNode node = conflictValues(negative, alias);
        node.put("mode", "semantic");
        return node;
    }

    public static ObjectNode emptyConflictValues() {
        ObjectNode node = Json.obj();
        node.put("mode", "exact");
        node.set("conflicts", Json.arr());
        return node;
    }

    public static ObjectNode aliasConflictValues(String alias, String otherFuncId, String otherName) {
        ObjectNode other = Json.obj();
        other.put("funcId", otherFuncId);
        other.put("name", otherName);
        other.put("alias", alias);
        ArrayNode others = Json.arr();
        others.add(other);
        ObjectNode node = Json.obj();
        node.put("mode", "exact");
        node.put("alias", alias);
        node.set("others", others);
        node.put("declaredCount", 0);
        return node;
    }

    // ── 各场景的 finding 组合（与 dump-enhance.js 的 C 段一一对应）──

    public List<JsonNode> r01() {
        return List.of(finding("R01", "10001", null, "余额查询：描述是查余额，别名却含转账"));
    }

    public List<JsonNode> r02() {
        return List.of(
                finding("R02", "10002", conflictValues("查明细", "查明细"), "明细查询：负例与别名完全相同"),
                finding("R02", "10003", semanticConflictValues("别转账", "转账"), "转账汇款：负例与别名语义等价"),
                // conflicts 为空数组 → exact 分支进去但 remove 列表为空，不产提议
                finding("R02", "10001", emptyConflictValues(), "余额查询：负例冲突已消解"));
    }

    public ObjectNode r03Exact() {
        return finding("R03", "10001", values("exact", "10002", "明细查询"), "功能描述与「明细查询」完全相同");
    }

    public ObjectNode r04Exact() {
        return finding("R04", "10001", aliasConflictValues("查余额", "10002", "明细查询"),
                "问法「查余额」同时被 2 个功能认领：余额查询、明细查询");
    }

    public ObjectNode r04Semantic() {
        return finding("R04", "10001", values("semantic", "10003", "转账汇款"),
                "余额查询 与 转账汇款：别名语义高度相似");
    }

    public List<JsonNode> graphFindings() {
        ObjectNode documentTarget = Json.obj();
        documentTarget.put("kind", "document");
        return List.of(
                finding("G02", "10001", null, "节点未挂树：n-10001"),
                finding("G02", "10002", null, "源表已修改但图谱未重建"),
                finding("G01", "", null, "模板 schema 校验失败", documentTarget));
    }

    /** 七类任务同时命中：D 段的审核会话就用这份报告。 */
    public List<JsonNode> fullFindings() {
        List<JsonNode> findings = new ArrayList<>(r01());
        findings.addAll(r02());
        findings.add(r03Exact());
        findings.add(r04Exact());
        findings.add(r04Semantic());
        findings.addAll(graphFindings());
        return findings;
    }

    /** 乱序的三个 R01 目标：钉住 {@code groupByFuncId} 的 JS 对象键序（数字键按数值升序）。 */
    public List<JsonNode> unorderedR01() {
        return List.of(
                finding("R01", "10003", null, "10003：描述与别名语义冲突"),
                finding("R01", "10001", null, "10001：描述与别名语义冲突"),
                finding("R01", "10002", null, "10002：描述与别名语义冲突"));
    }

    // ── 假 LLM ──

    /**
     * 与 dump-enhance.js 的 fakeLlm 同构：按 taskId 回固定包，未登记的任务按失败处理。
     *
     * <p>{@code calls} 收的是 {@code {task, system, prompt}} 三键对象，与 golden 里
     * {@code fullLlmCalls} / {@code realConflictLlmCalls} 的形状一致——prompt 原文逐字入档，
     * 这是 E01 / E06 那四段中文提示词最容易在移植中走样的地方。
     */
    public static EnhanceProposals.LlmCall fakeLlm(List<ObjectNode> calls) {
        return (taskId, prompt, system) -> {
            if (calls != null) {
                ObjectNode call = Json.obj();
                call.put("task", taskId);
                call.put("system", system);
                call.put("prompt", prompt);
                calls.add(call);
            }
            JsonNode reply = loadGolden().path("llmReplies").path(taskId);
            if (reply.isMissingNode() || reply.isNull()) {
                throw new IllegalStateException("LLM_FAILED");
            }
            return "```json\n" + reply.asText() + "\n```";
        };
    }

    /** 一次性 LLM：只认指定 taskId，其余任务按失败处理。 */
    public static EnhanceProposals.LlmCall llmReply(String taskId, String payload) {
        return (requested, prompt, system) -> {
            if (!requested.equals(taskId)) {
                throw new IllegalStateException("LLM_FAILED");
            }
            return "```json\n" + payload + "\n```";
        };
    }
}
