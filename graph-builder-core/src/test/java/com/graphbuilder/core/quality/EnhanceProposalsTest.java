package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增强提议生成单测，逐段对齐 {@code parity/dump-enhance.js} 的 B / C 段 golden
 * （Node 侧 {@code tools/enhance-proposals.js}）。
 *
 * <p>覆盖方式是「合成 finding 注入」而不是靠构造源表把规则点着：{@code propose} 的契约本就是
 * 接收 {@code report.findings} 并按 {@code code + values.mode} 分派任务，注入 finding 才能让
 * E01–E07 七类任务各自被精确覆盖。真实扫描驱动的端到端保真由 {@code realConflict*} /
 * {@code realAlign*} 两组用例守住。
 *
 * <p>两处刻意不做逐字节比对的字段：
 * <ul>
 *   <li>{@code scanId}——两侧都是 {@code 'qs-' + Date.now().toString(36) + '-' + 随机串}，
 *       依赖真实时钟与随机数，比对前先归一；</li>
 *   <li>缺省 {@code proposalId}——同理，只校验形状不校验值。</li>
 * </ul>
 */
@DisplayName("增强提议：任务分派 / 七类生成器 / 守卫 / 限流 / 合并归因 / 进度")
class EnhanceProposalsTest {

    private static final EnhanceGolden GOLDEN = new EnhanceGolden();

    private static final Pattern SCAN_ID = Pattern.compile("\"qs-[0-9a-z]+-[0-9a-z]{1,6}\"");

    private static String segment(String name) {
        return EnhanceGolden.segment("propose", name);
    }

    // ── B 段：任务注册表与分派 ──

    @Test
    @DisplayName("TASKS 注册表：七条任务的编号、名称、层级、策略与规则认领全部对齐")
    void taskRegistry() {
        ArrayNode ids = Json.arr();
        EnhanceProposals.TASKS.forEach(task -> ids.add(task.id()));
        assertThat(Json.write(ids)).isEqualTo(EnhanceGolden.segment("tasks", "ids"));

        ArrayNode shape = Json.arr();
        EnhanceProposals.TASKS.forEach(task -> shape.add(task.toJson()));
        assertThat(Json.write(shape)).isEqualTo(EnhanceGolden.segment("tasks", "shape"));

        assertThat(EnhanceProposals.PROPOSAL_SCHEMA)
                .isEqualTo(EnhanceGolden.root().path("tasks").path("schema").asInt());
    }

    @Test
    @DisplayName("RULE_TASKS 按 rule.code 索引（不是 rule.id），条目顺序即 TASKS 声明顺序")
    void ruleTasksIndex() {
        // golden 侧把 code 排了序，这里同样排序后再比，避免把「键序」误当成契约
        TreeMap<String, JsonNode> sorted = new TreeMap<>();
        EnhanceProposals.RULE_TASKS.forEach((code, claimed) -> {
            ArrayNode node = Json.arr();
            claimed.forEach(item -> {
                ObjectNode entry = Json.obj();
                entry.put("mode", item.mode());
                entry.put("task", item.task().id());
                node.add(entry);
            });
            sorted.put(code, node);
        });
        ObjectNode node = Json.obj();
        sorted.forEach(node::set);
        assertThat(Json.write(node)).isEqualTo(EnhanceGolden.segment("tasks", "ruleTasks"));
    }

    @Test
    @DisplayName("tasksForFinding：mode 会 trim 但不做大小写归一，未注册 code 返回空")
    void tasksForFinding() {
        ObjectNode node = Json.obj();
        record Case(String key, String code, String mode) {
        }
        List<Case> cases = List.of(
                new Case("SOURCE_DESC_PROFILE_MISMATCH|", "SOURCE_DESC_PROFILE_MISMATCH", null),
                new Case("RECALL_NEGATIVE_ALIAS_CONFLICT|", "RECALL_NEGATIVE_ALIAS_CONFLICT", ""),
                new Case("RECALL_NEGATIVE_ALIAS_CONFLICT|exact", "RECALL_NEGATIVE_ALIAS_CONFLICT", "exact"),
                new Case("CROSS_DESC_CONFLICT|exact", "CROSS_DESC_CONFLICT", "exact"),
                new Case("CROSS_DESC_CONFLICT|semantic", "CROSS_DESC_CONFLICT", "semantic"),
                new Case("CROSS_ALIAS_CONFLICT|exact", "CROSS_ALIAS_CONFLICT", "exact"),
                new Case("CROSS_ALIAS_CONFLICT|semantic", "CROSS_ALIAS_CONFLICT", "semantic"),
                new Case("GRAPH_STRUCTURAL_DEFECT|", "GRAPH_STRUCTURAL_DEFECT", null),
                new Case("GRAPH_TEMPLATE_SCHEMA|", "GRAPH_TEMPLATE_SCHEMA", null),
                new Case("NOPE|exact", "NOPE", "exact"),
                // mode 不做大小写归一：'EXACT' 命中不到 exact 任务
                new Case("CROSS_ALIAS_CONFLICT|EXACT", "CROSS_ALIAS_CONFLICT", "EXACT"),
                // mode 前后空白会被 trim 掉
                new Case("CROSS_ALIAS_CONFLICT| exact ", "CROSS_ALIAS_CONFLICT", " exact "));
        for (Case item : cases) {
            ArrayNode matched = Json.arr();
            EnhanceProposals.tasksForFinding(item.code(), item.mode()).forEach(task -> matched.add(task.id()));
            node.set(item.key(), matched);
        }
        assertThat(Json.write(node)).isEqualTo(EnhanceGolden.segment("tasks", "tasksForFinding"));
    }

    // ── C 段：E01 召回素材对齐 ──

    @Test
    @DisplayName("E01：有 LLM 时别名与词组各出一条 replace，无 LLM 记 LLM_UNAVAILABLE 且不产提议")
    void e01RecallAlign() {
        JsonNode report = EnhanceGolden.syntheticReport(GOLDEN.r01());
        assertThat(write(run("e01WithLlm", report, EnhanceGolden.fakeLlm(null), null)))
                .isEqualTo(segment("e01WithLlm"));
        assertThat(write(run("e01NoLlm", report, null, null)))
                .isEqualTo(segment("e01NoLlm"));
    }

    @Test
    @DisplayName("E01 守卫：空候选 / 未改动 / 回包 func_id 对不上，都归并成一条 skipped 并带 rejected 明细")
    void e01Guards() {
        JsonNode report = EnhanceGolden.syntheticReport(GOLDEN.r01());
        assertThat(write(run("e01GuardEmpty", report, EnhanceGolden.llmReply("E01",
                "{\"nodes\":[{\"func_id\":\"10001\",\"aliases\":[],\"termSets\":[]}]}"), null)))
                .isEqualTo(segment("e01GuardEmpty"));
        assertThat(write(run("e01GuardUnchanged", report, EnhanceGolden.llmReply("E01",
                "{\"nodes\":[{\"func_id\":\"10001\",\"aliases\":[\"查余额\"],\"termSets\":[\"余额查询\"]}]}"), null)))
                .isEqualTo(segment("e01GuardUnchanged"));
        assertThat(write(run("e01ReplyMissesFuncId", report, EnhanceGolden.llmReply("E01",
                "{\"nodes\":[{\"func_id\":\"99999\",\"aliases\":[\"别的说法\"]}]}"), null)))
                .isEqualTo(segment("e01ReplyMissesFuncId"));
    }

    // ── C 段：E02 负例清理 ──

    @Test
    @DisplayName("E02：exact 自动移除（confidence 0.95），semantic 转人工，空 conflicts 不产提议")
    void e02NegativeCleanup() {
        assertThat(write(run("e02ExactAndSemantic",
                EnhanceGolden.syntheticReport(GOLDEN.r02()), null, null)))
                .isEqualTo(segment("e02ExactAndSemantic"));
    }

    // ── C 段：E03 / E04 / E05 关系与裁决 ──

    @Test
    @DisplayName("E03：R03 exact 与 R04 exact 命中同一对功能时合并成一条 same_as，并带 E05 裁决提议")
    void e03MergesRules() {
        JsonNode report = EnhanceGolden.syntheticReport(List.of(GOLDEN.r03Exact(), GOLDEN.r04Exact()));
        assertThat(write(run("e03MergedWithE05", report, null, null)))
                .isEqualTo(segment("e03MergedWithE05"));
        assertThat(write(run("e03SingleRule",
                EnhanceGolden.syntheticReport(List.of(GOLDEN.r03Exact())), null, null)))
                .isEqualTo(segment("e03SingleRule"));
    }

    @Test
    @DisplayName("E03 关系已存在：图里已有 same_as 边、或源表已声明 sameIds，都不再提议")
    void e03SkipsExistingRelation() {
        JsonNode report = EnhanceGolden.syntheticReport(List.of(GOLDEN.r03Exact()));
        ObjectNode document = GOLDEN.taskDocument();
        ObjectNode extra = Json.obj();
        extra.put("id", "edge:same_as:x");
        extra.put("type", "same_as");
        extra.put("source", "n-10001");
        extra.put("target", "n-10002");
        ((ArrayNode) document.get("edges")).add(extra);
        assertThat(write(run("e03RelationExistsInGraph", GOLDEN.taskModel(), document, report, null, null, null)))
                .isEqualTo(segment("e03RelationExistsInGraph"));

        // 源表 sameIds 已声明（另一条判定路径）
        ObjectNode declared = GOLDEN.taskModel();
        declared.get("rows").forEach(row -> {
            if ("10001".equals(row.get("funcId").asText())) {
                ((ArrayNode) row.get("sameIds")).add("10002");
            }
        });
        assertThat(write(run("e03RelationDeclaredInModel", declared, GOLDEN.taskDocument(), report, null, null, null)))
                .isEqualTo(segment("e03RelationDeclaredInModel"));
    }

    @Test
    @DisplayName("E03 缺图节点：suggestRelation 两端节点查不到就返回，但 E05 仍照常出人工提议")
    void e03WithoutDocument() {
        JsonNode report = EnhanceGolden.syntheticReport(List.of(GOLDEN.r03Exact(), GOLDEN.r04Exact()));
        assertThat(write(run("e03NoDocument", GOLDEN.taskModel(), null, report, null, null, null)))
                .isEqualTo(segment("e03NoDocument"));
    }

    @Test
    @DisplayName("E04 + E06：无 LLM 时 E06 退化为人工；有 LLM 时按守卫结果出 replace 或 skipped")
    void e04AndE06() {
        JsonNode report = EnhanceGolden.syntheticReport(List.of(GOLDEN.r04Semantic()));
        assertThat(write(run("e04AndE06NoLlm", report, null, null)))
                .isEqualTo(segment("e04AndE06NoLlm"));
        assertThat(write(run("e06WithLlm", report, EnhanceGolden.llmReply("E06",
                "{\"nodes\":[{\"func_id\":\"10001\",\"aliases\":[\"账户余额\",\"可用余额\"]}]}"), null)))
                .isEqualTo(segment("e06WithLlm"));
        // 优化后的别名仍与对方功能撞车 → CONFLICTS_WITH_OTHER
        assertThat(write(run("e06ConflictsWithOther", report, EnhanceGolden.llmReply("E06",
                "{\"nodes\":[{\"func_id\":\"10001\",\"aliases\":[\"转账\"]}]}"), null)))
                .isEqualTo(segment("e06ConflictsWithOther"));
        assertThat(write(run("e06LlmFailing", report, (taskId, prompt, system) -> {
            throw new IllegalStateException("LLM_TIMEOUT");
        }, null))).isEqualTo(segment("e06LlmFailing"));
    }

    // ── C 段：E07 全量重投影 ──

    @Test
    @DisplayName("E07：G02 汇总成一条文档级重投影；G01 无增强任务，落进 uncoveredByRule")
    void e07Reproject() {
        assertThat(write(run("e07Reproject",
                EnhanceGolden.syntheticReport(GOLDEN.graphFindings()), null, null)))
                .isEqualTo(segment("e07Reproject"));
    }

    // ── C 段：分组顺序与限流 ──

    @Test
    @DisplayName("groupByFuncId 走 JS 对象键序：数字型 funcId 按数值升序，与 finding 出现顺序无关")
    void groupOrderFollowsJsObjectKeys() {
        List<ObjectNode> calls = new ArrayList<>();
        EnhanceProposals.propose(options("batchOrder", GOLDEN.taskModel(), GOLDEN.taskDocument(),
                EnhanceGolden.syntheticReport(GOLDEN.unorderedR01()), EnhanceGolden.fakeLlm(calls), null, null));
        // 取 prompt 尾部三行（节点列表），逐个 context 的 func_id 就是遍历顺序
        ArrayNode node = Json.arr();
        for (ObjectNode call : calls) {
            String[] lines = call.get("prompt").asText().split("\n", -1);
            ArrayNode tail = Json.arr();
            for (int index = lines.length - 3; index < lines.length; index += 1) {
                tail.add(lines[index]);
            }
            node.add(tail);
        }
        assertThat(Json.write(node)).isEqualTo(segment("batchOrder"));
    }

    @Test
    @DisplayName("maxLlmTargets：缺省 / 0 / 非数字 / 负数都视为不限，正数才裁并把差额记进 skipped")
    void maxLlmTargets() {
        JsonNode report = EnhanceGolden.syntheticReport(GOLDEN.unorderedR01());
        assertThat(summaryOf("limitOmitted", report, null)).isEqualTo(segment("limitOmitted"));
        assertThat(summaryOf("limitZero", report, number(0))).isEqualTo(segment("limitZero"));
        assertThat(summaryOf("limitOne", report, number(1))).isEqualTo(segment("limitOne"));
        assertThat(summaryOf("limitJunk", report, Json.obj().put("v", "abc").get("v")))
                .isEqualTo(segment("limitJunk"));
        assertThat(summaryOf("limitNegative", report, number(-3))).isEqualTo(segment("limitNegative"));
    }

    private String summaryOf(String name, JsonNode report, JsonNode maxLlmTargets) {
        ObjectNode options = Json.obj();
        if (maxLlmTargets != null) {
            options.set("maxLlmTargets", maxLlmTargets);
        }
        ObjectNode result = EnhanceProposals.propose(options(name, GOLDEN.taskModel(), GOLDEN.taskDocument(),
                report, EnhanceGolden.llmReply("E01", "{\"nodes\":[]}"), options, null));
        return write(result.get("summary"));
    }

    // ── C 段：全量 / 进度 / 稳定性 ──

    @Test
    @DisplayName("全量：七类任务同时命中，产出九条提议，键序与合并归因逐字节对齐")
    void fullReport() {
        List<ObjectNode> calls = new ArrayList<>();
        ObjectNode report = runFull("full", calls);
        assertThat(write(report)).isEqualTo(segment("full"));

        ArrayNode callsNode = Json.arr();
        calls.forEach(callsNode::add);
        assertThat(Json.write(callsNode)).isEqualTo(segment("fullLlmCalls"));
    }

    @Test
    @DisplayName("进度回调：任务级按 index/taskCount 推进，批次级在任务区间内按比例细分，上限 99")
    void progressSequence() {
        List<ObjectNode> progress = new ArrayList<>();
        EnhanceProposals.propose(options("progress", GOLDEN.taskModel(), GOLDEN.taskDocument(),
                EnhanceGolden.syntheticReport(GOLDEN.fullFindings()), EnhanceGolden.fakeLlm(null), null,
                progress::add));
        ArrayNode node = Json.arr();
        progress.forEach(node::add);
        assertThat(Json.write(node)).isEqualTo(segment("progress"));
    }

    @Test
    @DisplayName("稳定性：同输入两次跑出的提议 ID 序列完全一致（哈希只覆盖目标与候选值）")
    void stableIds() {
        List<String> first = idsOf(runFull("full", null));
        List<String> second = idsOf(runFull("full", null));
        boolean stable = String.join(",", first).equals(String.join(",", second));
        assertThat(Json.write(BooleanNode.valueOf(stable))).isEqualTo(segment("stableIds"));
    }

    @Test
    @DisplayName("缺省 proposalId 走时钟 + 随机数分支：值不可复现，只校验形状")
    void defaultProposalIdShape() {
        ObjectNode report = EnhanceProposals.propose(new EnhanceProposals.Options(
                GOLDEN.taskModel(), GOLDEN.taskDocument(), GOLDEN.template(),
                EnhanceGolden.syntheticReport(GOLDEN.fullFindings()), "asset-a",
                EnhanceGolden.fakeLlm(null), null, null, null, null));
        // golden 侧钉的是 Node 固定时钟下的 'ep-mw64gxd7-i'；Java 用真实时钟，故只比对格式
        assertThat(EnhanceGolden.segment("propose", "defaultIds")).isEqualTo("\"ep-mw64gxd7-i\"");
        assertThat(report.get("proposalId").asText()).matches("ep-[0-9a-z]+-[0-9a-z]{1,6}");
        assertThat(report.get("generatedAt").asText()).isNotEmpty();
    }

    private ObjectNode runFull(String name, List<ObjectNode> calls) {
        return run(name, EnhanceGolden.syntheticReport(GOLDEN.fullFindings()), EnhanceGolden.fakeLlm(calls), null);
    }

    private static List<String> idsOf(ObjectNode report) {
        List<String> ids = new ArrayList<>();
        report.get("proposals").forEach(proposal -> ids.add(proposal.get("id").asText()));
        return ids;
    }

    // ── C 段：边界 ──

    @Test
    @DisplayName("边界：空模型 / 无模型无文档 / 空 findings 都不炸，且键的存在性与 Node 一致")
    void emptyInputs() {
        // 无模型无文档时 report 回落到内部空对象，它没有 scanId / semanticDigest，
        // 于是这两个键在输出里整个不出现——与写空串不是同一份 JSON
        ObjectNode nothing = EnhanceProposals.propose(new EnhanceProposals.Options(
                null, null, GOLDEN.template(), null, "asset-a", null, null,
                "ep-fixed-nothing", EnhanceGolden.FIXED_NOW, null));
        assertThat(write(nothing)).isEqualTo(segment("noModelNoDocument"));
        assertThat(nothing.has("scanId")).isFalse();
        assertThat(nothing.has("semanticDigest")).isFalse();

        ObjectNode emptyModel = EnhanceProposals.propose(new EnhanceProposals.Options(
                GOLDEN.emptyModel(), null, GOLDEN.template(), null, "asset-a", null, null,
                "ep-fixed-empty", EnhanceGolden.FIXED_NOW, null));
        assertThat(normalize(write(emptyModel))).isEqualTo(normalize(segment("emptyModel")));

        assertThat(write(run("emptyFindings", EnhanceGolden.syntheticReport(List.of()), null, null)))
                .isEqualTo(segment("emptyFindings"));
    }

    @Test
    @DisplayName("LLM 回包畸形：剥壳后仍不是 JSON，两次重试后记 LLM_FAILED 并把原因截进 detail")
    void garbageLlmReply() {
        ObjectNode report = EnhanceProposals.propose(options("garbage", GOLDEN.taskModel(),
                GOLDEN.taskDocument(), EnhanceGolden.syntheticReport(GOLDEN.r01()),
                (taskId, prompt, system) -> "这不是 JSON", null, null));
        assertThat(write(report.get("summary"))).isEqualTo(segment("garbageLlm"));
    }

    // ── C 段：真实扫描驱动的端到端保真 ──

    @Test
    @DisplayName("真实扫描：conflictModel 点着 R02 exact ×2 与 R04 exact ×1，提议形态与 Node 一致")
    void realScanConflictModel() {
        QualityScan.Result scan = scan(GOLDEN.conflictModel());
        ObjectNode codes = Json.obj();
        codes.put("findingCount", scan.report().path("summary").path("findingCount").asInt());
        codes.set("byRule", scan.report().path("summary").path("byRule").deepCopy());
        ArrayNode list = Json.arr();
        scan.report().path("findings").forEach(finding -> list.add(finding.get("code").asText()
                + "|" + finding.path("values").path("mode").asText("")));
        codes.set("codes", list);
        assertThat(Json.write(codes)).isEqualTo(segment("scanFindings"));

        JsonNode report = scan.report();
        assertThat(normalize(write(run("realConflictNoLlm", GOLDEN.conflictModel(), null, report, null, null, null))))
                .isEqualTo(normalize(segment("realConflictNoLlm")));

        List<ObjectNode> calls = new ArrayList<>();
        String actual = write(run("realConflictWithLlm", GOLDEN.conflictModel(), null, report,
                EnhanceGolden.fakeLlm(calls), null, null));
        assertThat(normalize(actual)).isEqualTo(normalize(segment("realConflictWithLlm")));
        ArrayNode callsNode = Json.arr();
        calls.forEach(callsNode::add);
        assertThat(Json.write(callsNode)).isEqualTo(segment("realConflictLlmCalls"));
    }

    @Test
    @DisplayName("真实扫描：R01 是纯 LLM 规则，确定性扫描产不出 finding，空报告不炸")
    void realScanAlignModel() {
        QualityScan.Result scan = scan(GOLDEN.alignModel());
        ArrayNode codes = Json.arr();
        scan.report().path("findings").forEach(finding -> codes.add(finding.get("code").asText()
                + "|" + finding.path("values").path("mode").asText("")));
        assertThat(Json.write(codes)).isEqualTo(segment("alignScanCodes"));
        ObjectNode report = run("realAlignNoLlm", GOLDEN.alignModel(), null, scan.report(), null, null, null);
        assertThat(normalize(write(report))).isEqualTo(normalize(segment("realAlignNoLlm")));
    }

    // ── 注册表双向校验 ──

    @Test
    @DisplayName("双向校验生效：TASKS 与 quality-rules 的 enhance 声明互为约束")
    void registryCrossValidation() {
        // 正向：每个任务引用的规则都已注册、层级一致、且规则侧声明了同名任务
        for (EnhanceProposals.Task task : EnhanceProposals.TASKS) {
            for (EnhanceProposals.RuleRef ref : task.rules()) {
                QualityRule rule = QualityRules.ruleForId(ref.id());
                assertThat(rule).as("任务 %s 引用的规则 %s", task.id(), ref.id()).isNotNull();
                assertThat(rule.layer()).isEqualTo(task.layer());
                assertThat(QualityRules.enhancersOf(rule))
                        .as("规则 %s 应声明任务 %s（mode=%s）", ref.id(), task.task(), ref.normalizedMode())
                        .anySatisfy(trigger -> {
                            assertThat(trigger.task()).isEqualTo(task.task());
                            assertThat(trigger.mode()).isEqualTo(ref.normalizedMode());
                        });
            }
        }
        // 反向：注册表里每条增强提示都被某个任务认领
        for (QualityRule rule : QualityRules.RULES) {
            for (EnhanceTrigger trigger : QualityRules.enhancersOf(rule)) {
                List<EnhanceProposals.RuleTask> claimed =
                        EnhanceProposals.RULE_TASKS.getOrDefault(rule.code(), List.of());
                assertThat(claimed)
                        .as("规则 %s 的增强提示 %s 应被认领", rule.id(), trigger.task())
                        .anySatisfy(item -> {
                            assertThat(item.task().task()).isEqualTo(trigger.task());
                            assertThat(item.mode()).isEqualTo(trigger.mode());
                        });
            }
        }
    }

    // ── 夹具与断言小工具 ──

    private QualityScan.Result scan(JsonNode model) {
        return QualityScan.scan(new QualityScan.Options(model, null, GOLDEN.template(), "asset-a",
                null, null, null, null, false, false, List.of(), List.of(), null));
    }

    private ObjectNode run(String name, JsonNode report, EnhanceProposals.LlmCall llm, JsonNode options) {
        return run(name, GOLDEN.taskModel(), GOLDEN.taskDocument(), report, llm, options, null);
    }

    private ObjectNode run(String name, JsonNode model, JsonNode document, JsonNode report,
                           EnhanceProposals.LlmCall llm, JsonNode options,
                           EnhanceProposals.ProgressListener progress) {
        return EnhanceProposals.propose(options(name, model, document, report, llm, options, progress));
    }

    private EnhanceProposals.Options options(String name, JsonNode model, JsonNode document, JsonNode report,
                                             EnhanceProposals.LlmCall llm, JsonNode options,
                                             EnhanceProposals.ProgressListener progress) {
        return new EnhanceProposals.Options(model, document, GOLDEN.template(), report, "asset-a", llm,
                options, "ep-fixed-" + name, EnhanceGolden.FIXED_NOW, progress);
    }

    private static JsonNode number(int value) {
        return Json.obj().put("v", value).get("v");
    }

    private static String write(JsonNode node) {
        return Json.write(node);
    }

    /** scanId 依赖真实时钟与随机数，比对前两侧一起归一。 */
    private static String normalize(String json) {
        return SCAN_ID.matcher(json).replaceAll("\"<scan-id>\"");
    }
}
