package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLM 语义质检引擎单测，逐条对齐 Node 的 {@code tests/quality-semantic.test.js}，
 * 并把「采集哪些判定项、digest 怎么算、prompt 怎么拼、模型结论怎么映射成 finding、
 * 缓存文件长什么样」这些确定性环节全部钉在 golden 上。
 *
 * <p>golden 由 {@code parity/dump-semantic.js} 在 Node 版实现上实跑产出（假 LLM + 固定时钟），
 * 重算方式见 docs/03-parity-testing.md §3。模型输出本身不可复现，因此这里注入
 * {@link QualitySemantic.LlmCall} 而不是真实网关，测试全程不联网。
 */
@DisplayName("LLM 语义质检：判定项采集 / digest / prompt / finding 映射 / 缓存与降级")
class QualitySemanticTest {

    private static final String DIGEST_R01 = "f7d30774ab618d002e1027afaa0144a00a00d68d";
    private static final String DIGEST_R02 = "a8d74e3b280a287d513a50571a853060fe956c06";
    private static final String DIGEST_R03 = "b1dc35eaa3f685e6beb2c5cfaffa8e8bcf7eb2d0";
    private static final String DIGEST_R04 = "b4c87a70e054ddfe86d37b226adefb8e4d652058";

    private static final String ITEMS_R01 = "[{\"funcId\":\"10001\",\"rowNumber\":3,\"name\":\"余额查询\","
            + "\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"],\"keywords\":[\"余额\"],"
            + "\"termSets\":[\"余额查询\"]},{\"funcId\":\"10002\",\"rowNumber\":4,\"name\":\"明细查询\","
            + "\"description\":\"查询交易明细\",\"aliases\":[\"查明细\"],\"keywords\":[],\"termSets\":[]}]";
    private static final String ITEMS_R02 = "[{\"funcId\":\"10001\",\"rowNumber\":3,\"name\":\"余额查询\","
            + "\"aliases\":[\"查余额\"],\"negatives\":[\"怎么转账\"]}]";
    private static final String ITEMS_R03 = "[{\"key\":\"10001->10002\",\"a\":{\"funcId\":\"10001\","
            + "\"rowNumber\":3,\"name\":\"余额查询\",\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"]},"
            + "\"b\":{\"funcId\":\"10002\",\"name\":\"明细查询\",\"description\":\"查询交易明细\","
            + "\"aliases\":[\"查明细\"]}},{\"key\":\"10001->10003\",\"a\":{\"funcId\":\"10001\",\"rowNumber\":3,"
            + "\"name\":\"余额查询\",\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"]},"
            + "\"b\":{\"funcId\":\"10003\",\"name\":\"转账汇款\",\"description\":\"\",\"aliases\":[]}},"
            + "{\"key\":\"10002->10003\",\"a\":{\"funcId\":\"10002\",\"rowNumber\":4,\"name\":\"明细查询\","
            + "\"description\":\"查询交易明细\",\"aliases\":[\"查明细\"]},\"b\":{\"funcId\":\"10003\","
            + "\"name\":\"转账汇款\",\"description\":\"\",\"aliases\":[]}}]";

    private static final String PROMPT_R01 = "逐条判断功能描述（description）与同一功能的别名/关键词/词组是否语义明显冲突。\n"
            + "只报告明显冲突（例如描述是查余额、别名却全是转账），不报告措辞差异、覆盖不全、数量多少。\n"
            + "reason 只描述冲突本身，不要包含功能ID或功能名称（系统会自动标注目标功能）。\n"
            + "输出：{\"issues\":[{\"index\":序号,\"reason\":\"冲突原因\",\"suggestion\":\"统一口径的建议\"}]}；"
            + "没有问题输出 {\"issues\":[]}。\n"
            + "\n待判定项（JSON，index 为序号）：\n"
            + "[{\"index\":0,\"funcId\":\"10001\",\"rowNumber\":3,\"name\":\"余额查询\","
            + "\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"],\"keywords\":[\"余额\"],"
            + "\"termSets\":[\"余额查询\"]},{\"index\":1,\"funcId\":\"10002\",\"rowNumber\":4,"
            + "\"name\":\"明细查询\",\"description\":\"查询交易明细\",\"aliases\":[\"查明细\"],\"keywords\":[],"
            + "\"termSets\":[]}]";
    private static final String PROMPT_R03_HEAD = "下面每一对银行手机APP功能，判断两者的描述（description）"
            + "是否语义高度相似或指向同一用户目标（用户无法据此区分）。\n"
            + "只报告明显相似或同一目标的情况，不报告同属一个业务域的泛泛相似。\n"
            + "reason 只描述冲突本身，不要重复功能ID或功能名称（系统会自动标注这一对功能）。\n"
            + "输出：{\"issues\":[{\"index\":序号,\"conflict\":true,\"reason\":\"相似原因\","
            + "\"suggestion\":\"如何区分或合并\"}]}；没有问题输出 {\"issues\":[]}。\n"
            + "\n待判定项（JSON，index 为序号）：\n";

    private static final String FINDING_R01 = "{\"id\":\"qf-49466cb1dd4552b5\",\"ruleId\":\"R01\","
            + "\"code\":\"SOURCE_DESC_PROFILE_MISMATCH\",\"layer\":\"source\",\"category\":\"semantic\","
            + "\"severity\":\"warning\",\"engine\":\"llm\",\"subject\":\"description\",\"blocking\":false,"
            + "\"title\":\"描述与别名/词组语义不一致\",\"message\":\"明细查询（10002）：描述与别名冲突\","
            + "\"suggestion\":\"统一口径\",\"target\":{\"kind\":\"row\",\"funcId\":\"10002\",\"rowNumber\":4,"
            + "\"nodeTitle\":\"明细查询\"},\"enhance\":{\"task\":\"recall_align\",\"label\":\"召回素材对齐\","
            + "\"field\":\"aliases\",\"auto\":true,\"mode\":\"\","
            + "\"suggestion\":\"描述视为人工确认的权威口径：对齐别名与词组，删除或改写与描述冲突的说法。\"},"
            + "\"rescan\":\"always\"}";
    private static final String FINDING_R02 = "{\"id\":\"qf-ca67e91a28a3ff90\",\"ruleId\":\"R02\","
            + "\"code\":\"RECALL_NEGATIVE_ALIAS_CONFLICT\",\"layer\":\"source\",\"category\":\"recall\","
            + "\"severity\":\"warning\",\"engine\":\"mixed\",\"subject\":\"negatives\",\"blocking\":false,"
            + "\"title\":\"负例与别名重复或语义冲突\",\"message\":\"余额查询（10001）：负例与别名语义等价\","
            + "\"suggestion\":\"保留别名\",\"target\":{\"kind\":\"row\",\"funcId\":\"10001\",\"rowNumber\":3,"
            + "\"nodeTitle\":\"余额查询\"},\"values\":{\"mode\":\"semantic\",\"conflicts\":[{\"negative\":\"怎么转账\","
            + "\"alias\":\"查余额\"}]},\"enhance\":{\"task\":\"negative_cleanup\",\"label\":\"清理负例\","
            + "\"field\":\"negatives\",\"auto\":true,\"mode\":\"\",\"suggestion\":\"\"},\"rescan\":\"always\"}";
    private static final String FINDING_R03 = "{\"id\":\"qf-dead481cf95fc642\",\"ruleId\":\"R03\","
            + "\"code\":\"CROSS_DESC_CONFLICT\",\"layer\":\"source\",\"category\":\"semantic\","
            + "\"severity\":\"warning\",\"engine\":\"mixed\",\"subject\":\"description\",\"blocking\":false,"
            + "\"title\":\"描述跨功能重复或语义冲突\",\"message\":\"余额查询（10001） 与 明细查询（10002）：两者高度相似\","
            + "\"suggestion\":\"按边界区分\",\"target\":{\"kind\":\"row\",\"funcId\":\"10001\",\"rowNumber\":3,"
            + "\"nodeTitle\":\"余额查询\"},\"values\":{\"mode\":\"semantic\",\"otherFuncId\":\"10002\","
            + "\"otherName\":\"明细查询\"},\"enhance\":{\"task\":\"confusable_relation\",\"label\":\"易混淆关系\","
            + "\"field\":\"edge\",\"auto\":false,\"mode\":\"semantic\","
            + "\"suggestion\":\"语义高度相似：建议建立易混淆（confusable_with）关系以澄清功能边界。\"},"
            + "\"rescan\":\"always\"}";
    private static final String FINDING_R04 = "{\"id\":\"qf-fe7b0d061c5522e1\",\"ruleId\":\"R04\","
            + "\"code\":\"CROSS_ALIAS_CONFLICT\",\"layer\":\"source\",\"category\":\"recall\","
            + "\"severity\":\"warning\",\"engine\":\"mixed\",\"subject\":\"aliases\",\"blocking\":false,"
            + "\"title\":\"别名跨功能重复或语义冲突\",\"message\":\"余额查询（10001） 与 明细查询（10002）：别名互相抢占\","
            + "\"suggestion\":\"按边界区分\",\"target\":{\"kind\":\"row\",\"funcId\":\"10001\",\"rowNumber\":3,"
            + "\"nodeTitle\":\"余额查询\"},\"values\":{\"mode\":\"semantic\",\"otherFuncId\":\"10002\","
            + "\"otherName\":\"明细查询\"},\"enhance\":{\"task\":\"alias_refine\",\"label\":\"别名优化\","
            + "\"field\":\"aliases\",\"auto\":true,\"mode\":\"semantic\","
            + "\"suggestion\":\"别名高度相似：改写为有区分度的说法，并建立易混淆（confusable_with）关系。\"},"
            + "\"rescan\":\"always\"}";

    private static final String RULES_RAN_EMPTY = "[{\"ruleId\":\"R01\",\"status\":\"ran\",\"count\":0,"
            + "\"digest\":\"" + DIGEST_R01 + "\",\"truncated\":false,\"error\":null},"
            + "{\"ruleId\":\"R02\",\"status\":\"ran\",\"count\":0,\"digest\":\"" + DIGEST_R02 + "\","
            + "\"truncated\":false,\"error\":null},{\"ruleId\":\"R03\",\"status\":\"ran\",\"count\":0,"
            + "\"digest\":\"" + DIGEST_R03 + "\",\"truncated\":false,\"error\":null},"
            + "{\"ruleId\":\"R04\",\"status\":\"ran\",\"count\":0,\"digest\":\"" + DIGEST_R04 + "\","
            + "\"truncated\":false,\"error\":null}]";

    private static final String CACHE_FILE_R01 = "{\"promptVersion\":\"v4\",\"ruleId\":\"R01\",\"digest\":\""
            + DIGEST_R01 + "\",\"createdAt\":\"2026-11-07T08:09:10.123Z\",\"findings\":[]}";

    private static final String MERGED_SUMMARY = "{\"findingCount\":4,\"errorCount\":0,\"warningCount\":4,"
            + "\"infoCount\":0,\"enhancedCount\":4,\"byLayer\":{\"source\":4,\"graph\":0},"
            + "\"byCategory\":{\"semantic\":2,\"recall\":2},\"byRule\":{\"R01\":1,\"R02\":1,\"R03\":1,\"R04\":1},"
            + "\"ignoredCount\":0,\"ignoredByRule\":{},\"findingIgnoredCount\":0}";
    private static final String MERGED_LAYERS_SOURCE = "{\"skipped\":false,\"findingCount\":4,\"errorCount\":0,"
            + "\"warningCount\":4,\"infoCount\":0,\"ruleCounts\":{\"R01\":1,\"R02\":1,\"R03\":1,\"R04\":1},"
            + "\"reason\":\"NO_SOURCE_MODEL\"}";

    private static final Map<String, String> ISSUE_REPLY = Map.of(
            "R01", "```json\n{\"issues\":[{\"index\":1,\"reason\":\"描述与别名冲突\",\"suggestion\":\"统一口径\"}]}\n```",
            "R02", "{\"issues\":[{\"index\":0,\"conflicts\":[{\"negative\":\"怎么转账\",\"alias\":\"查余额\","
                    + "\"reason\":\"语义等价\"}],\"reason\":\"负例与别名语义等价\",\"suggestion\":\"保留别名\"}]}",
            "R03", "{\"issues\":[{\"index\":0,\"conflict\":true,\"reason\":\"两者高度相似\","
                    + "\"suggestion\":\"按边界区分\"}]}",
            "R04", "{\"issues\":[{\"index\":0,\"conflict\":true,\"reason\":\"别名互相抢占\","
                    + "\"suggestion\":\"按边界区分\"}]}");

    @TempDir
    Path storageDir;

    @Test
    @DisplayName("常量与采集范围：R01 只取有描述的行，R02 只取别名与负例都非空的行")
    void collectsItemsPerRule() {
        assertThat(QualitySemantic.PROMPT_VERSION).isEqualTo("v4");
        assertThat(QualitySemantic.SEMANTIC_RULE_IDS).containsExactly("R01", "R02", "R03", "R04");

        ObjectNode model = sourceFixture();
        assertThat(funcIds(QualitySemantic.collectItems(model, "R01"))).containsExactly("10001", "10002");
        assertThat(funcIds(QualitySemantic.collectItems(model, "R02"))).containsExactly("10001");

        List<ObjectNode> pairs = QualitySemantic.collectItems(model, "R03");
        assertThat(pairs).hasSize(3);
        assertThat(pairs.stream().map(item -> item.get("key").asText()).toList())
                .containsExactly("10001->10002", "10001->10003", "10002->10003");
        assertThat(pairs.get(0).path("a").get("funcId").asText()).isEqualTo("10001");
        assertThat(pairs.get(0).path("b").get("funcId").asText()).isEqualTo("10002");
        assertThat(QualitySemantic.collectItems(model, "R04")).hasSize(3);
        assertThat(QualitySemantic.collectItems(model, "G02")).isEmpty();
        assertThat(QualitySemantic.collectItems(null, "R01")).isEmpty();
        assertThat(QualitySemantic.collectItems(Json.obj(), "R01")).isEmpty();
    }

    @Test
    @DisplayName("判定项的紧凑 JSON 与 digest 与 Node 逐字节一致（键序是摘要的一部分）")
    void itemsAndDigestsMatchNodeGolden() {
        ObjectNode model = sourceFixture();
        assertThat(write(QualitySemantic.collectItems(model, "R01"))).isEqualTo(ITEMS_R01);
        assertThat(write(QualitySemantic.collectItems(model, "R02"))).isEqualTo(ITEMS_R02);
        assertThat(write(QualitySemantic.collectItems(model, "R03"))).isEqualTo(ITEMS_R03);
        // R04 与 R03 采集同一批候选对，只是 prompt 判定的是别名而不是描述
        assertThat(write(QualitySemantic.collectItems(model, "R04"))).isEqualTo(ITEMS_R03);

        assertThat(QualitySemantic.digestOf("R01", array(QualitySemantic.collectItems(model, "R01"))))
                .isEqualTo(DIGEST_R01);
        assertThat(QualitySemantic.digestOf("R02", array(QualitySemantic.collectItems(model, "R02"))))
                .isEqualTo(DIGEST_R02);
        assertThat(QualitySemantic.digestOf("R03", array(QualitySemantic.collectItems(model, "R03"))))
                .isEqualTo(DIGEST_R03);
        assertThat(QualitySemantic.digestOf("R04", array(QualitySemantic.collectItems(model, "R04"))))
                .isEqualTo(DIGEST_R04);
    }

    @Test
    @DisplayName("成对判定最多 60 对：12 个兄弟共 66 对，按稳定顺序截断")
    void siblingPairsAreCapped() {
        ArrayNode rows = Json.arr();
        rows.add(modelRow(1, "00000", "", "手机银行"));
        for (int index = 0; index < 12; index += 1) {
            ObjectNode row = modelRow(index + 2, "1100" + index, "00000", "功能" + index);
            row.put("description", "描述" + index);
            rows.add(row);
        }
        ObjectNode model = Json.obj();
        model.set("rows", rows);

        assertThat(QualitySemantic.collectItems(model, "R03")).hasSize(60);
    }

    @Test
    @DisplayName("prompt 全文：规则说明 + 分隔语 + 显式下发 index 的判定项")
    void promptCarriesExplicitIndex() {
        // QualitySemantic 按规则并发（4 线程池），回调在池线程上跑 ⇒ 收集容器必须线程安全，
        // 否则 HashMap 的并发 put 会偶发丢条目（这条用例的 flake 根因）
        Map<String, String> prompts = new ConcurrentHashMap<>();
        List<String> systems = Collections.synchronizedList(new ArrayList<>());
        QualitySemantic.run(sourceFixture(), new QualitySemantic.Options(storageDir,
                (ruleId, prompt, system) -> {
                    prompts.put(ruleId, prompt);
                    systems.add(system);
                    return "{\"issues\":[]}";
                }, null));

        assertThat(prompts.get("R01")).isEqualTo(PROMPT_R01);
        assertThat(prompts.get("R03")).isEqualTo(PROMPT_R03_HEAD + ITEMS_R03_WITH_INDEX);
        assertThat(prompts).hasSize(4);
        assertThat(systems).containsOnly(QualitySemantic.SYSTEM);
        assertThat(QualitySemantic.SYSTEM)
                .isEqualTo("你是银行手机银行意图图谱质检专家。输出严格 JSON，不输出任何解释。");
    }

    private static final String ITEMS_R03_WITH_INDEX = "[{\"index\":0,\"key\":\"10001->10002\","
            + "\"a\":{\"funcId\":\"10001\",\"rowNumber\":3,\"name\":\"余额查询\","
            + "\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"]},\"b\":{\"funcId\":\"10002\","
            + "\"name\":\"明细查询\",\"description\":\"查询交易明细\",\"aliases\":[\"查明细\"]}},"
            + "{\"index\":1,\"key\":\"10001->10003\",\"a\":{\"funcId\":\"10001\",\"rowNumber\":3,"
            + "\"name\":\"余额查询\",\"description\":\"查询账户余额\",\"aliases\":[\"查余额\"]},"
            + "\"b\":{\"funcId\":\"10003\",\"name\":\"转账汇款\",\"description\":\"\",\"aliases\":[]}},"
            + "{\"index\":2,\"key\":\"10002->10003\",\"a\":{\"funcId\":\"10002\",\"rowNumber\":4,"
            + "\"name\":\"明细查询\",\"description\":\"查询交易明细\",\"aliases\":[\"查明细\"]},"
            + "\"b\":{\"funcId\":\"10003\",\"name\":\"转账汇款\",\"description\":\"\",\"aliases\":[]}}]";

    @Test
    @DisplayName("四条规则各回一条 issue：finding 的键序、values、enhance 与文案全部对齐 golden")
    void mapsIssuesToFindings() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) ->
                        ISSUE_REPLY.getOrDefault(ruleId, "{\"issues\":[]}"), null));

        assertThat(result.findings()).hasSize(4);
        assertThat(write(result.findings().get(0))).isEqualTo(FINDING_R01);
        assertThat(write(result.findings().get(1))).isEqualTo(FINDING_R02);
        assertThat(write(result.findings().get(2))).isEqualTo(FINDING_R03);
        assertThat(write(result.findings().get(3))).isEqualTo(FINDING_R04);
        // 语义 finding 一律 warning 且不阻断发布
        result.findings().forEach(finding -> {
            assertThat(finding.severity()).isEqualTo("warning");
            assertThat(finding.blocking()).isFalse();
        });
        assertThat(result.rules()).hasSize(4);
        assertThat(result.rules().get(0).status()).isEqualTo("ran");
        assertThat(result.rules().get(0).count()).isEqualTo(1);
        assertThat(result.llmAvailable()).isTrue();
        assertThat(result.promptVersion()).isEqualTo("v4");
    }

    @Test
    @DisplayName("成对规则 conflict:false 与缺少 conflicts 的 R02 issue 不产出 finding")
    void rejectsNonConflictingIssues() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> switch (ruleId) {
                    case "R02" -> "{\"issues\":[{\"index\":0,\"reason\":\"缺少 conflicts\"}]}";
                    case "R03", "R04" -> "{\"issues\":[{\"index\":0,\"conflict\":false,\"reason\":\"不算冲突\"}]}";
                    default -> "{\"issues\":[]}";
                }, null));

        assertThat(result.findings()).isEmpty();
        assertThat(result.rules().stream().map(rule -> rule.ruleId() + ":" + rule.status()).toList())
                .containsExactly("R01:ran", "R02:ran", "R03:ran", "R04:ran");
    }

    @Test
    @DisplayName("序号越界、非整数、重复 index 一律跳过；index:null 按 Number(null)===0 锚到第一项")
    void indexCoercionFollowsJsNumberSemantics() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> {
                    if (!"R01".equals(ruleId)) {
                        return "{\"issues\":[]}";
                    }
                    return "{\"issues\":["
                            + "{\"index\":9,\"reason\":\"越界\"},"
                            + "{\"index\":\"1\",\"reason\":\"字符串序号\"},"
                            + "{\"index\":1,\"reason\":\"重复序号\"},"
                            + "{\"index\":0.5,\"reason\":\"非整数\"},"
                            + "{\"index\":null,\"reason\":\"null 归零\"},"
                            + "{\"reason\":\"缺 index 视为 undefined\"}]}";
                }, null));

        // "1" 与 null 都落到合法序号：先到的 1 占位，null→0 命中第一项；9 / 0.5 / undefined 被丢弃
        assertThat(result.findings()).hasSize(2);
        assertThat(result.findings().get(0).message()).isEqualTo("明细查询（10002）：字符串序号");
        assertThat(result.findings().get(1).message()).isEqualTo("余额查询（10001）：null 归零");
    }

    @Test
    @DisplayName("空回复：四条规则 ran 且 0 finding，缓存文件按两空格缩进落盘")
    void writesCacheFilesForEmptyReplies() throws IOException {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> "{\"issues\":[]}", null));

        assertThat(result.findings()).isEmpty();
        assertThat(Json.write(result.rulesJson())).isEqualTo(RULES_RAN_EMPTY);

        List<String> names;
        try (Stream<Path> stream = Files.list(cacheDir())) {
            names = stream.map(path -> path.getFileName().toString()).sorted().toList();
        }
        assertThat(names).containsExactly(
                "R01-" + DIGEST_R01 + ".json",
                "R02-" + DIGEST_R02 + ".json",
                "R03-" + DIGEST_R03 + ".json",
                "R04-" + DIGEST_R04 + ".json");

        String raw = Files.readString(cacheDir().resolve("R01-" + DIGEST_R01 + ".json"));
        assertThat(raw).startsWith("{\n  \"promptVersion\": \"v4\",");
        ObjectNode entry = (ObjectNode) Json.read(raw);
        assertThat(keys(entry)).containsExactly("promptVersion", "ruleId", "digest", "createdAt", "findings");
        assertThat(entry.get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
        // createdAt 依赖真实时钟，钉住它之后整份文件与 Node golden 逐字节一致
        entry.put("createdAt", "2026-11-07T08:09:10.123Z");
        assertThat(Json.write(entry)).isEqualTo(CACHE_FILE_R01);
    }

    @Test
    @DisplayName("相同输入第二次命中 digest 缓存，不再调用模型")
    void secondRunHitsDigestCache() {
        AtomicInteger calls = new AtomicInteger();
        QualitySemantic.LlmCall counting = (ruleId, prompt, system) -> {
            calls.incrementAndGet();
            return "{\"issues\":[]}";
        };
        QualitySemantic.Result first = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, counting, null));
        assertThat(calls.get()).isEqualTo(4);
        assertThat(first.rules()).allSatisfy(rule -> assertThat(rule.status()).isEqualTo("ran"));

        QualitySemantic.Result second = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> {
                    throw new IllegalStateException("不应调用");
                }, null));
        assertThat(second.rules()).allSatisfy(rule -> assertThat(rule.status()).isEqualTo("cached"));
        assertThat(second.rules().stream().map(QualitySemantic.RuleOutcome::digest).toList())
                .containsExactly(DIGEST_R01, DIGEST_R02, DIGEST_R03, DIGEST_R04);
        assertThat(Json.write(second.toJson())).isEqualTo("{\"findings\":[],\"rules\":"
                + RULES_RAN_EMPTY.replace("\"ran\"", "\"cached\"")
                + ",\"llmAvailable\":true,\"promptVersion\":\"v4\"}");
    }

    @Test
    @DisplayName("缓存命中时回放的是文件里的原样 finding（origin 仍由 appendFindings 追加）")
    void cacheReplayKeepsFindingShape() {
        QualitySemantic.run(sourceFixture(), new QualitySemantic.Options(storageDir,
                (ruleId, prompt, system) -> ISSUE_REPLY.getOrDefault(ruleId, "{\"issues\":[]}"), null));
        QualitySemantic.Result replayed = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> {
                    throw new IllegalStateException("不应调用");
                }, null));

        assertThat(replayed.findings()).hasSize(4);
        assertThat(write(replayed.findings().get(0))).isEqualTo(FINDING_R01);
        assertThat(write(replayed.findings().get(2))).isEqualTo(FINDING_R03);
    }

    @Test
    @DisplayName("模型失败降级为 failed，error 取异常 code，不产出 finding")
    void modelFailureDegradesToFailed() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> {
                    throw new com.graphbuilder.core.error.GraphBuilderException("LLM_TIMEOUT", "超时", 504);
                }, null));

        assertThat(result.findings()).isEmpty();
        assertThat(result.rules()).allSatisfy(rule -> {
            assertThat(rule.status()).isEqualTo("failed");
            assertThat(rule.error()).isEqualTo("LLM_TIMEOUT");
            assertThat(rule.count()).isZero();
        });
        assertThat(Json.write(result.rulesJson())).isEqualTo(RULES_RAN_EMPTY
                .replace("\"ran\"", "\"failed\"")
                .replace("\"count\":0", "\"count\":0")
                .replace("\"error\":null", "\"error\":\"LLM_TIMEOUT\""));
    }

    @Test
    @DisplayName("模型跑偏（回包里没有 JSON）时按空结论处理，仍然写缓存")
    void garbageReplyIsTreatedAsEmpty() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> "模型跑偏了，没有 JSON", null));

        assertThat(result.findings()).isEmpty();
        assertThat(Json.write(result.rulesJson())).isEqualTo(RULES_RAN_EMPTY);
        assertThat(Files.exists(cacheDir().resolve("R01-" + DIGEST_R01 + ".json"))).isTrue();
    }

    @Test
    @DisplayName("既没有注入调用也没有可用模型路由时降级为 skipped / LLM_UNAVAILABLE")
    void missingLlmRouteSkipsRules() {
        QualitySemantic.Result result = QualitySemantic.run(sourceFixture(),
                new QualitySemantic.Options(storageDir, null));

        assertThat(result.findings()).isEmpty();
        assertThat(result.llmAvailable()).isFalse();
        assertThat(result.rules()).allSatisfy(rule -> {
            assertThat(rule.status()).isEqualTo("skipped");
            assertThat(rule.error()).isEqualTo("LLM_UNAVAILABLE");
        });
        assertThat(Json.write(result.rulesJson())).isEqualTo(RULES_RAN_EMPTY
                .replace("\"ran\"", "\"skipped\"")
                .replace("\"error\":null", "\"error\":\"LLM_UNAVAILABLE\""));
    }

    @Test
    @DisplayName("无 model 时返回空结果（兼容直接传 document），rules 为空数组")
    void missingModelShortCircuits() {
        QualitySemantic.LlmCall boom = (ruleId, prompt, system) -> {
            throw new IllegalStateException("不应调用");
        };
        // Node 侧入参是 { model }，取不到 model 就整体短路；Java 侧直接传 model，null 即等价
        assertThat(Json.write(QualitySemantic.run(null, new QualitySemantic.Options(storageDir, boom, null)).toJson()))
                .isEqualTo("{\"findings\":[],\"rules\":[],\"llmAvailable\":true,\"promptVersion\":\"v4\"}");
        assertThat(QualitySemantic.run(null, new QualitySemantic.Options(storageDir, null)).llmAvailable())
                .isFalse();

        // model 是个空对象（没有 rows）时不算「无 model」：四条规则各判一次 empty
        assertThat(QualitySemantic.run(Json.obj(), new QualitySemantic.Options(storageDir, boom, null)).rules())
                .allSatisfy(rule -> assertThat(rule.status()).isEqualTo("empty"));
    }

    @Test
    @DisplayName("无判定项的规则直接 empty（digest 为空串），不占用模型调用")
    void rulesWithoutItemsAreEmpty() {
        ObjectNode model = Json.obj();
        ArrayNode rows = Json.arr();
        // 只有名称，没有描述/别名/负例：R01–R04 全都采不到判定项
        rows.add(modelRow(1, "10001", "", "余额查询"));
        model.set("rows", rows);

        QualitySemantic.Result result = QualitySemantic.run(model,
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) -> {
                    throw new IllegalStateException("不应调用");
                }, null));

        assertThat(Json.write(result.rulesJson())).isEqualTo("[{\"ruleId\":\"R01\",\"status\":\"empty\","
                + "\"count\":0,\"digest\":\"\",\"truncated\":false,\"error\":null},"
                + "{\"ruleId\":\"R02\",\"status\":\"empty\",\"count\":0,\"digest\":\"\",\"truncated\":false,"
                + "\"error\":null},{\"ruleId\":\"R03\",\"status\":\"empty\",\"count\":0,\"digest\":\"\","
                + "\"truncated\":false,\"error\":null},{\"ruleId\":\"R04\",\"status\":\"empty\",\"count\":0,"
                + "\"digest\":\"\",\"truncated\":false,\"error\":null}]");
        assertThat(result.findings()).isEmpty();
    }

    @Test
    @DisplayName("parseJsonLoose：剥 markdown 代码块、截取首尾花括号、坏 JSON 返回 null")
    void parsesModelRepliesLoosely() {
        assertThat(Json.write(QualitySemantic.parseJsonLoose("```json\n{\"issues\":[]}\n```")))
                .isEqualTo("{\"issues\":[]}");
        assertThat(Json.write(QualitySemantic.parseJsonLoose("```\n{\"issues\":[]}\n```")))
                .isEqualTo("{\"issues\":[]}");
        assertThat(Json.write(QualitySemantic.parseJsonLoose("结论如下：{\"issues\":[]} 以上")))
                .isEqualTo("{\"issues\":[]}");
        assertThat(QualitySemantic.parseJsonLoose("没有 JSON")).isNull();
        assertThat(QualitySemantic.parseJsonLoose("")).isNull();
        assertThat(QualitySemantic.parseJsonLoose(null)).isNull();
        assertThat(QualitySemantic.parseJsonLoose("{坏掉的")).isNull();
        assertThat(QualitySemantic.parseJsonLoose("}{")).isNull();
    }

    @Test
    @DisplayName("appendFindings：语义 finding 并入报告，origin 追加在最后并重算 summary/layers")
    void appendsSemanticFindingsToReport() {
        ObjectNode model = sourceFixture();
        QualityScan.Result base = QualityScan.scan(QualityScan.Options.of(model, null, null));
        assertThat(base.findings()).isEmpty();

        QualitySemantic.Result semantic = QualitySemantic.run(model,
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) ->
                        ISSUE_REPLY.getOrDefault(ruleId, "{\"issues\":[]}"), null));
        QualityScan.Result merged = QualityScan.appendFindings(base, semantic.findings());

        assertThat(merged.findings()).hasSize(4);
        // origin 是 appendFindings 用 Object.assign 追加的，因此落在 rescan 之后而不是 subject 之后
        merged.findings().forEach(finding -> {
            assertThat(write(finding)).endsWith("\"rescan\":\"always\",\"origin\":\"semantic\"}");
            assertThat(finding.origin()).isEqualTo("semantic");
        });
        assertThat(write(merged.findings().get(0))).isEqualTo(FINDING_R01
                .replace("\"rescan\":\"always\"}", "\"rescan\":\"always\",\"origin\":\"semantic\"}"));
        assertThat(Json.write(merged.report().get("summary"))).isEqualTo(MERGED_SUMMARY);
        assertThat(Json.write(merged.report().path("layers").get("source"))).isEqualTo(MERGED_LAYERS_SOURCE);
        // 语义项不参与计分：分数与合并前一致
        assertThat(Json.write(merged.report().get("score"))).isEqualTo(Json.write(base.report().get("score")));
    }

    @Test
    @DisplayName("appendFindings：规则级豁免同样作用于语义追加项")
    void ruleIgnoresApplyToSemanticFindings() {
        ObjectNode model = sourceFixture();
        QualityScan.Result base = QualityScan.scan(QualityScan.Options.of(model, null, null));
        QualitySemantic.Result semantic = QualitySemantic.run(model,
                new QualitySemantic.Options(storageDir, (ruleId, prompt, system) ->
                        ISSUE_REPLY.getOrDefault(ruleId, "{\"issues\":[]}"), null));

        ObjectNode ignoredReport = base.report().deepCopy();
        ObjectNode ignores = (ObjectNode) ignoredReport.get("ignores");
        ignores.set("ruleIds", Json.mapper().valueToTree(List.of("R01")));
        QualityScan.Result filtered = QualityScan.appendFindings(
                new QualityScan.Result(ignoredReport, base.findings()), semantic.findings());

        assertThat(filtered.findings().stream().map(QualityFinding::ruleId).toList())
                .containsExactly("R02", "R03", "R04");
        assertThat(Json.write(filtered.report().path("summary").get("ignoredByRule")))
                .isEqualTo("{\"R01\":1}");
    }

    @Test
    @DisplayName("判定项里的长文本按 160 码元截断并补省略号，rowStatus 不可渲染的行不进候选")
    void clipsLongTextAndSkipsNonRenderableRows() {
        ObjectNode row = modelRow(2, "10001", "", "余额查询");
        row.put("description", "长".repeat(200));
        row.put("rowStatus", "conflict");
        ObjectNode model = Json.obj();
        ArrayNode rows = Json.arr();
        rows.add(row);
        model.set("rows", rows);
        assertThat(QualitySemantic.collectItems(model, "R01")).isEmpty();

        row.put("rowStatus", "synthesized");
        List<ObjectNode> items = QualitySemantic.collectItems(model, "R01");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("description").asText()).hasSize(161).endsWith("…");

        // rowStatus 缺失时同样可渲染（Node: !row.rowStatus || RENDERABLE_STATUS.has(...)）
        ((ObjectNode) row).remove("rowStatus");
        assertThat(QualitySemantic.collectItems(model, "R01")).hasSize(1);
    }

    // ── 夹具 ──

    /** 与 Node 的 {@code sourceFixture()} 同一份：10001/10002/10003 为同父兄弟。 */
    private static ObjectNode sourceFixture() {
        ArrayNode rows = Json.arr();
        rows.add(modelRow(1, "00000", "", "手机银行"));
        rows.add(modelRow(2, "10000", "00000", "账户"));

        ObjectNode balance = modelRow(3, "10001", "10000", "余额查询");
        balance.put("description", "查询账户余额");
        balance.set("aliases", texts("查余额"));
        balance.set("negatives", texts("怎么转账"));
        balance.set("keywords", texts("余额"));
        balance.set("termSets", texts("余额查询"));
        rows.add(balance);

        ObjectNode detail = modelRow(4, "10002", "10000", "明细查询");
        detail.put("description", "查询交易明细");
        detail.set("aliases", texts("查明细"));
        rows.add(detail);

        rows.add(modelRow(5, "10003", "10000", "转账汇款"));

        ObjectNode model = Json.obj();
        model.put("assetId", "semantic-fixture");
        model.set("rows", rows);
        return model;
    }

    private static ObjectNode modelRow(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("description", "");
        row.set("keywords", Json.arr());
        row.set("termSets", Json.arr());
        row.set("aliases", Json.arr());
        row.set("negatives", Json.arr());
        row.put("rowStatus", "valid");
        return row;
    }

    private static ArrayNode texts(String... values) {
        ArrayNode node = Json.arr();
        for (String value : values) {
            node.add(value);
        }
        return node;
    }

    private static ArrayNode array(List<ObjectNode> items) {
        ArrayNode node = Json.arr();
        items.forEach(node::add);
        return node;
    }

    private static String write(List<ObjectNode> items) {
        return Json.write(array(items));
    }

    private static String write(QualityFinding finding) {
        return Json.write(finding.toJson());
    }

    private Path cacheDir() {
        return storageDir.resolve("quality").resolve("llm-cache");
    }

    private static List<String> funcIds(List<ObjectNode> items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("funcId").asText()));
        return ids;
    }

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }

}
