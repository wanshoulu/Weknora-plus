package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Details;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Distribution;
import com.graphbuilder.core.vectorqa.VectorQaChecks.DuplicatesSummary;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Histogram;
import com.graphbuilder.core.vectorqa.VectorQaChecks.LooByIdRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.LooColumn;
import com.graphbuilder.core.vectorqa.VectorQaChecks.NearestRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.NearestSummary;
import com.graphbuilder.core.vectorqa.VectorQaChecks.OutlierRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.OutliersSummary;
import com.graphbuilder.core.vectorqa.VectorQaChecks.PairsBlock;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Result;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Scale;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Summary;
import com.graphbuilder.core.vectorqa.VectorQaChecks.Coverage;
import com.graphbuilder.core.vectorqa.VectorQaChecks.CoverageRow;
import com.graphbuilder.core.vectorqa.VectorQaChecks.DuplicateRow;
import com.graphbuilder.core.vectorqa.VectorQaRunParams.RunParams;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G 段：{@code checks} 的 32 例 —— {@code tools/vector-qa/checks.js} 的
 * {@code runChecks}（:371–:658，288 行）、{@code openMatrixWriter}（:347–:361，<b>模块私有</b>）
 * 与 {@code SEVERITIES} / {@code SEVERITY_LABELS}（:47–:48）。逐条口径见
 * {@link VectorQaChecks#runChecks} 与 {@link VectorQaMatrixWriter} 的注释。
 *
 * <p>这一段是 {@code POST /tasks/:id/run} 与「质检报告」页的<b>全部</b>数据源：
 * {@code summary} 八个键直接进响应、{@code details} 十一张表直接进 CSV 导出与前端表格
 * ⇒ 与 H 段同一条纪律，<b>产物一律不编码</b>，{@code toJson()} 交给
 * {@link VectorQaGolden#assertCase} 逐字比。
 *
 * <p><b>入参还原缝</b>（三处，都留在本类本地、不进 {@link VectorQaGolden}）：
 * <ul>
 *   <li><b>三件套现场归一</b>：golden 记的是<b>原始</b> {@code config} 与 {@code raw}，
 *       两侧各自跑 {@link VectorQaConfig#normalize} 与
 *       {@link VectorQaRunParams#normalizeRunParams}（分别由 D 段 68 例与 G0-② 56 例钉死）
 *       ⇒ 「缺省 topK 5」「缺省 outlierStrongGap 0.1」这些是<b>顺带</b>被钉住的；</li>
 *   <li><b>数据集</b>走 F 段那条现成的缝 {@link VectorQaGolden#dataset}
 *       （{@code rows} 是 float32 精确值的字面量 ⇒ 两侧还原出逐位相同的 float32）；</li>
 *   <li><b>矩阵用例的缺省条目表</b>：生成器的 {@code MW_ITEMS} 没进 args
 *       ⇒ 本类的 {@link #MW_DEFAULT_ITEMS} 是它的镜像（三个条目 A / B / C）。</li>
 * </ul>
 *
 * <p><b>投影</b>：32 例里只有 5 例记全量（综合语料 / 双查询列 / 空集 / 单条目 /
 * 夹具补强语料 C2），其余 18 例记 {@code pick}（点路径取值）或 {@code keys}（点路径取键序）
 * 的投影，
 * 2 例记自定义投影（进度序列、矩阵接线）。解析器是 {@link JsonPaths}，
 * 与生成器那个 {@code resolve} 同语义。
 *
 * <p><b>近似分支（红线 #18 / {@code docs/05} §12 R3）在这一批第一次真跑</b>：
 * 三千万对的阈值造不出真语料，生成器改用「把 {@code EXACT_PAIR_LIMIT} 换成 3 的
 * {@code checks.js} 副本」，Java 侧走 {@code runChecks} 的五参重载。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：三档文案表不可变、两参重载与
 * {@code Opts.EMPTY} 等价、阈值缝真的能翻 {@code method}、BOM 只出现一次、
 * {@code close} 之后再写要抛、{@code abort} 幂等、{@code csvCell} 的五种转义、
 * <b>进度回调抛错时矩阵必须被 abort</b>（正文件不落地、tmp 也删掉）、
 * 矩阵开在不存在的目录里要抛 {@code UncheckedIOException}、
 * 十四个 record 的键数、无回调时不 NPE、{@code details.loo} 的按列分段性质、
 * 以及 <b>{@code evaluated == 0} 时 {@code rate} 是 null 而不是 NaN</b>
 * （golden 逐字比分不出这两者：{@code JSON.stringify(NaN)} 与 {@code Json.jsNumber(NaN)}
 * 都折成 {@code null} ⇒ 只能钉在对象层）。
 */
@DisplayName("vector-qa 库内质检 G 段：runChecks / openMatrixWriter / SEVERITIES"
        + "（32 例 + 13 个 Java-only 断言）")
class VectorQaChecksRunTest {

    private static final String SECTION = "checks";

    private static final int JAVA_ONLY = 13;

    /** G1 常量面：1 条。 */
    private static final List<String> CONSTANT_CASES = List.of("severitiesConstant");

    /** G2 openMatrixWriter：6 条。 */
    private static final List<String> MATRIX_CASES = List.of(
            "matrixWriterHeaderOnly", "matrixWriterRowsSixDecimals",
            "matrixWriterNegativeZeroAndTiny", "matrixWriterCsvEscapes",
            "matrixWriterCloseRenames", "matrixWriterAbortRemovesTmp");

    /** G3 runChecks 的全量产物：5 条。 */
    private static final List<String> FULL_CASES = List.of(
            "runChecksComprehensive", "runChecksTwoQueryColumns",
            "runChecksEmptyDataset", "runChecksSingleItem", "runChecksFixtureGapCorpus");

    /** G4 的 {@code pick} 投影：17 条。 */
    private static final List<String> PICK_CASES = List.of(
            "runChecksScaleAndText", "runChecksDistributionExact",
            "runChecksDistributionApproximate", "runChecksNearestCombos",
            "runChecksOutlierSeverities", "runChecksOutlierLooWrongTriState",
            "runChecksDuplicates", "runChecksLooColumns",
            "runChecksLooColumnsWithMinQueries", "runChecksLooByIdColumnPrefix",
            "runChecksPairsWiring", "runChecksEquivalenceCopies", "runChecksEquivalenceOff",
            "runChecksIntraMedianNull", "runChecksExactPairLimitBoundary",
            "runChecksSameIdEqualScores", "runChecksSeverityAtThreshold");

    /** G4 的 {@code keys} 投影：1 条。 */
    private static final List<String> KEYS_CASES = List.of("runChecksDetailsTableOrder");

    /** G4 的自定义投影：2 条（各自一个 {@code @Test}）。 */
    private static final List<String> CUSTOM_CASES =
            List.of("runChecksProgressSequence", "runChecksMatrixWiring");

    /** 生成器 {@code MW_ITEMS} 的镜像（见类注释的第三条缝）。 */
    private static final List<String[]> MW_DEFAULT_ITEMS =
            List.of(new String[] {"A", "怎么开户"}, new String[] {"B", "如何办理"},
                    new String[] {"C", "怎么销户"});

    @TempDir
    static Path tempDir;

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    // ── G1 常量 ──

    @Test
    @DisplayName("G1 SEVERITIES 的顺序就是 summary.outliers 三个计数键的键序，文案由前端直接渲染")
    void severitiesConstantMatchesGolden() {
        for (String name : CONSTANT_CASES) {
            ObjectNode out = Json.obj();
            ArrayNode severities = out.putArray("severities");
            VectorQaChecks.SEVERITIES.forEach(severities::add);
            ObjectNode labels = out.putObject("severityLabels");
            VectorQaChecks.SEVERITY_LABELS.forEach(labels::put);
            ArrayNode order = out.putArray("labelKeyOrder");
            VectorQaChecks.SEVERITY_LABELS.keySet().forEach(order::add);
            assertCase(SECTION, name, out);
        }
    }

    // ── G2 openMatrixWriter ──

    @Test
    @DisplayName("G2 openMatrixWriter：BOM 只在开头、行尾恒 CRLF、前两行是「ID + 原文」表头、"
            + "相似度恒 toFixed(6)（-0 不带负号而 -1e-9 带）、csvCell 只转义 [\",\\n\\r]")
    void matrixWriterMatchesGolden() {
        for (String name : MATRIX_CASES) {
            assertCase(SECTION, name, writeMatrix(name));
        }
    }

    // ── G3 全量 ──

    @Test
    @DisplayName("G3 runChecks 的全量产物：综合语料（tie 与 miss 并存、离群三档齐活、"
            + "looWrong 三态齐活）/ 双查询列（7 个组合、按列分段）/ 空集 / 单条目 /"
            + "夹具补强语料 C2（重复文本去重、idCount 降序、below_min 边界、零条目记录）")
    void runChecksFullMatchesGolden() {
        for (String name : FULL_CASES) {
            assertCase(SECTION, name, run(name).result().toJson());
        }
    }

    // ── G4 投影 ──

    @Test
    @DisplayName("G4 pick 投影：scale 按去重行数、精确与近似两条分布通道、最近邻的 rate 为 null、"
            + "离群分级用 round4 之后的 gap、重复文本按 idCount 降序、looColumns 的 17 键、"
            + "覆盖四分类、looById 的 column 前缀、summary.pairs 的 ids 在最前、等价组开关的两面、"
            + "intra.median 为 null 时折成 0、exactPairLimit 恰等于 interCount 仍走精确、"
            + "同 ID 等分候选保留先扫到的、gap 恰等于 outlierStrongGap 判 strong")
    void runChecksPickMatchesGolden() {
        for (String name : PICK_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name,
                    JsonPaths.pick(run(name).result().toJson(), caseArgs.get("pick")));
        }
    }

    @Test
    @DisplayName("G4 keys 投影：summary 八键与 details 十一键的顶层键序就是前端契约")
    void runChecksKeysMatchesGolden() {
        for (String name : KEYS_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            assertCase(SECTION, name,
                    JsonPaths.keys(run(name).result().toJson(), caseArgs.get("keys")));
        }
    }

    @Test
    @DisplayName("G4 进度回调：onProgress(i + 1, N) 每个条目一次、含最后一个")
    void progressSequenceMatchesGolden() {
        String name = "runChecksProgressSequence";
        Run run = run(name);
        ObjectNode out = Json.obj();
        ArrayNode calls = out.putArray("calls");
        for (int[] call : run.progress()) {
            ArrayNode one = calls.addArray();
            one.add(call[0]);
            one.add(call[1]);
        }
        out.put("count", run.progress().size());
        int[] last = run.progress().get(run.progress().size() - 1);
        ArrayNode lastNode = out.putArray("last");
        lastNode.add(last[0]);
        lastNode.add(last[1]);
        out.set("summaryKeys", VectorQaGolden.keyOrder(run.result().toJson().get("summary")));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("G4 矩阵接线：opts.matrixFile 只影响落盘、不影响任何统计量")
    void matrixWiringMatchesGolden() {
        String name = "runChecksMatrixWiring";
        Run run = run(name);
        ObjectNode out = Json.obj();
        out.set("scale", JsonPaths.resolve(run.result().toJson(), "summary.scale"));
        out.set("matrix", matrixState(run.matrixFile()));
        assertCase(SECTION, name, out);
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only 1：三档文案表不可变，且顺序与文案与 SEVERITIES 一致")
    void severitiesAreImmutableAndOrdered() {
        assertThat(VectorQaChecks.SEVERITIES)
                .containsExactly(VectorQaChecks.SEVERITY_STRONG, VectorQaChecks.SEVERITY_MEDIUM,
                        VectorQaChecks.SEVERITY_MILD);
        assertThat(VectorQaChecks.SEVERITY_LABELS.keySet())
                .containsExactlyElementsOf(VectorQaChecks.SEVERITIES);
        assertThatThrownBy(() -> VectorQaChecks.SEVERITY_LABELS.put("strong", "很严重"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> VectorQaChecks.SEVERITIES.set(0, "mild"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(VectorQaChecks.SEVERITY_LABELS.get(VectorQaChecks.SEVERITY_STRONG)).isEqualTo("明显");
    }

    @Test
    @DisplayName("Java-only 2：两参重载 == Opts.EMPTY == 显式传 EXACT_PAIR_LIMIT（三份产物逐字相同）")
    void overloadsAreEquivalent() {
        JsonNode caseArgs = args(SECTION, "runChecksComprehensive");
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = params(caseArgs, config);
        String viaTwo = Json.write(VectorQaChecks.runChecks(dataset, config, params).toJson());
        String viaEmpty = Json.write(
                VectorQaChecks.runChecks(dataset, config, params, VectorQaChecks.Opts.EMPTY).toJson());
        String viaLimit = Json.write(VectorQaChecks.runChecks(dataset, config, params,
                VectorQaChecks.Opts.EMPTY, VectorQaMaths.EXACT_PAIR_LIMIT).toJson());
        assertThat(viaEmpty).isEqualTo(viaTwo);
        assertThat(viaLimit).isEqualTo(viaTwo);
        assertThat(VectorQaChecks.Opts.EMPTY.equivalenceGroups()).isNull();
        assertThat(VectorQaChecks.Opts.EMPTY.matrixFile()).isNull();
        assertThat(VectorQaChecks.Opts.EMPTY.onProgress()).isNull();
    }

    @Test
    @DisplayName("Java-only 3：阈值缝真的能翻通道——0 走 histogram-1e-4 且多 approximate 键，"
            + "Long.MAX_VALUE 走 exact 且没有该键")
    void exactPairLimitSeamSwitchesMethod() {
        JsonNode caseArgs = args(SECTION, "runChecksComprehensive");
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = params(caseArgs, config);
        ObjectNode approximate = VectorQaChecks
                .runChecks(dataset, config, params, VectorQaChecks.Opts.EMPTY, 0L)
                .toJson();
        ObjectNode exact = VectorQaChecks
                .runChecks(dataset, config, params, VectorQaChecks.Opts.EMPTY, Long.MAX_VALUE)
                .toJson();
        assertThat(approximate.at("/summary/distribution/method").asText())
                .isEqualTo(VectorQaChecks.METHOD_HISTOGRAM);
        assertThat(approximate.at("/summary/distribution/inter/approximate").asBoolean()).isTrue();
        assertThat(exact.at("/summary/distribution/method").asText())
                .isEqualTo(VectorQaChecks.METHOD_EXACT);
        assertThat(exact.at("/summary/distribution/inter").has("approximate")).isFalse();
        // 两个分支都要算的三个量：直方图与「高于同 ID 中位数的对数」逐格相同
        assertThat(approximate.at("/summary/distribution/interAboveIntraMedian").asInt())
                .isEqualTo(exact.at("/summary/distribution/interAboveIntraMedian").asInt());
        assertThat(approximate.at("/summary/distribution/histogram/inter"))
                .isEqualTo(exact.at("/summary/distribution/histogram/inter"));
        assertThat(approximate.at("/summary/distribution/histogram/intra"))
                .isEqualTo(exact.at("/summary/distribution/histogram/intra"));
    }

    @Test
    @DisplayName("Java-only 4：BOM 在整份矩阵里只出现一次（表头第一格之前）")
    void matrixBomAppearsOnce() {
        Path file = tempDir.resolve("bom-once.csv");
        VectorQaMatrixWriter writer = VectorQaMatrixWriter.open(file, items(MW_DEFAULT_ITEMS));
        writer.row(items(MW_DEFAULT_ITEMS).get(0), new double[] {1d, 0.5d, -0.25d});
        writer.close();
        String text = read(file);
        assertThat(text.indexOf('\uFEFF')).isZero();
        assertThat(text.chars().filter(ch -> ch == '\uFEFF').count()).isEqualTo(1L);
        assertThat(text.split("\r\n", -1)).hasSize(4);
    }

    @Test
    @DisplayName("Java-only 5：close 之后再写行要抛 IllegalStateException（句柄已交出去）")
    void matrixRowAfterCloseThrows() {
        Path file = tempDir.resolve("after-close.csv");
        VectorQaMatrixWriter writer = VectorQaMatrixWriter.open(file, items(MW_DEFAULT_ITEMS));
        writer.close();
        assertThat(file).exists();
        assertThatThrownBy(() -> writer.row(items(MW_DEFAULT_ITEMS).get(0), new double[] {1d}))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(writer::close).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Java-only 6：abort 幂等——连着调两次都不抛，正文件始终不落地")
    void matrixAbortIsIdempotent() {
        Path file = tempDir.resolve("abort-twice.csv");
        VectorQaMatrixWriter writer = VectorQaMatrixWriter.open(file, items(MW_DEFAULT_ITEMS));
        assertThat(tmpOf(file)).exists();
        writer.abort();
        writer.abort();
        assertThat(file).doesNotExist();
        assertThat(tmpOf(file)).doesNotExist();
    }

    @Test
    @DisplayName("Java-only 7：csvCell 的五种转义（普通串、逗号、引号翻倍、换行、空串不加引号）")
    void csvCellEscaping() {
        assertThat(VectorQaCsvExport.csvCell("怎么开户")).isEqualTo("怎么开户");
        assertThat(VectorQaCsvExport.csvCell("含,逗号")).isEqualTo("\"含,逗号\"");
        assertThat(VectorQaCsvExport.csvCell("a\"b")).isEqualTo("\"a\"\"b\"");
        assertThat(VectorQaCsvExport.csvCell("两\n行")).isEqualTo("\"两\n行\"");
        assertThat(VectorQaCsvExport.csvCell("")).isEmpty();
        assertThat(VectorQaCsvExport.csvCell(null)).isEmpty();
    }

    @Test
    @DisplayName("Java-only 8：进度回调抛错 ⇒ 矩阵被 abort（正文件不落地、tmp 也删掉）且原异常照抛")
    void progressFailureAbortsMatrix() {
        JsonNode caseArgs = args(SECTION, "runChecksComprehensive");
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = params(caseArgs, config);
        Path file = tempDir.resolve("abort-on-throw.csv");
        IllegalStateException boom = new IllegalStateException("进度回调炸了");
        VectorQaChecks.Opts opts = new VectorQaChecks.Opts(null, file, (done, total) -> {
            throw boom;
        });
        assertThatThrownBy(() -> VectorQaChecks.runChecks(dataset, config, params, opts))
                .isSameAs(boom);
        assertThat(file).doesNotExist();
        assertThat(tmpOf(file)).doesNotExist();
    }

    @Test
    @DisplayName("Java-only 9：矩阵开在不存在的目录里 ⇒ UncheckedIOException，且不留半截文件")
    void matrixOpenInMissingDirectoryThrows() {
        Path missing = tempDir.resolve("no-such-dir").resolve("matrix.csv");
        assertThatThrownBy(() -> VectorQaMatrixWriter.open(missing, items(MW_DEFAULT_ITEMS)))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(missing).doesNotExist();
        assertThat(tmpOf(missing)).doesNotExist();
    }

    @Test
    @DisplayName("Java-only 10：十四个 record 的键数（展开语法的位置就是键的位置）")
    void recordKeyCounts() {
        ObjectNode full = run("runChecksComprehensive").result().toJson();
        assertThat(VectorQaGolden.keyOrder(full)).hasSize(2);
        assertThat(VectorQaGolden.keyOrder(full.get("summary"))).hasSize(8);
        assertThat(VectorQaGolden.keyOrder(full.get("details"))).hasSize(11);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/scale"))).hasSize(7);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/distribution"))).hasSize(5);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/distribution/histogram"))).hasSize(4);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/nearest/0"))).hasSize(8);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/duplicates"))).hasSize(2);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/looColumns/0"))).hasSize(17);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/looColumns/0/coverage"))).hasSize(6);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/pairs"))).hasSize(11);
        assertThat(VectorQaGolden.keyOrder(full.at("/summary/outliers"))).hasSize(8);
        assertThat(VectorQaGolden.keyOrder(full.at("/details/nearest/0"))).hasSize(14);
        assertThat(VectorQaGolden.keyOrder(full.at("/details/duplicates/0"))).hasSize(5);
        assertThat(VectorQaGolden.keyOrder(full.at("/details/outliers/0"))).hasSize(14);
        assertThat(VectorQaGolden.keyOrder(full.at("/details/coverage/0"))).hasSize(8);
        assertThat(VectorQaGolden.keyOrder(full.at("/details/looById/0")).get(0).asText())
                .isEqualTo("column");
        // 记录类型本身也钉一遍：键数变了 record 就得跟着改
        assertThat(Summary.class.getRecordComponents()).hasSize(8);
        assertThat(Details.class.getRecordComponents()).hasSize(11);
        assertThat(Scale.class.getRecordComponents()).hasSize(7);
        assertThat(Distribution.class.getRecordComponents()).hasSize(5);
        assertThat(Histogram.class.getRecordComponents()).hasSize(4);
        assertThat(NearestSummary.class.getRecordComponents()).hasSize(8);
        assertThat(DuplicatesSummary.class.getRecordComponents()).hasSize(2);
        assertThat(LooColumn.class.getRecordComponents()).hasSize(7);
        assertThat(PairsBlock.class.getRecordComponents()).hasSize(2);
        assertThat(OutliersSummary.class.getRecordComponents()).hasSize(6);
        assertThat(NearestRow.class.getRecordComponents()).hasSize(14);
        assertThat(OutlierRow.class.getRecordComponents()).hasSize(14);
        assertThat(DuplicateRow.class.getRecordComponents()).hasSize(5);
        assertThat(CoverageRow.class.getRecordComponents()).hasSize(8);
        assertThat(Coverage.class.getRecordComponents()).hasSize(6);
        assertThat(LooByIdRow.class.getRecordComponents()).hasSize(2);
        assertThat(Result.class.getRecordComponents()).hasSize(2);
    }

    @Test
    @DisplayName("Java-only 11：不给回调也不 NPE（Opts.EMPTY 的三个键全是 null）")
    void missingOptsAreFine() {
        JsonNode caseArgs = args(SECTION, "runChecksSingleItem");
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        Result result = VectorQaChecks.runChecks(dataset, config,
                params(caseArgs, config), new VectorQaChecks.Opts(null, null, null));
        assertThat(result.summary().scale().items()).isEqualTo(1);
        assertThat(result.details().outliers()).isEmpty();
    }

    @Test
    @DisplayName("Java-only 12：details.loo 恒按查询列分段（同一列的行相邻、列序 == queryFields 序）")
    void detailsLooIsColumnSegmented() {
        ObjectNode full = run("runChecksTwoQueryColumns").result().toJson();
        List<String> columns = new ArrayList<>();
        for (JsonNode row : full.at("/details/loo")) {
            String column = row.get("column").asText();
            if (columns.isEmpty() || !columns.get(columns.size() - 1).equals(column)) {
                columns.add(column);
            }
        }
        assertThat(columns).containsExactly("问题", "追问");
        List<String> summaryColumns = new ArrayList<>();
        for (JsonNode column : full.at("/summary/looColumns")) {
            summaryColumns.add(column.get("column").asText());
        }
        assertThat(summaryColumns).containsExactly("问题", "追问");
        assertThat(full.at("/summary/nearest")).hasSize(7);
    }

    @Test
    @DisplayName("Java-only 13：evaluated == 0 时 rate 是 null 而不是 NaN（golden 的 JSON 编码"
            + "分不出这两者，只能钉对象层）")
    void rateIsNullWhenNothingEvaluated() {
        List<NearestSummary> empty = run("runChecksEmptyDataset").result().summary().nearest();
        assertThat(empty).isNotEmpty();
        for (NearestSummary row : empty) {
            assertThat(row.evaluated()).isZero();
            assertThat(row.rate()).isNull();
        }
        int withRate = 0;
        for (NearestSummary row : run("runChecksComprehensive").result().summary().nearest()) {
            if (row.rate() != null) {
                withRate++;
                assertThat(row.rate().isNaN()).isFalse();
                assertThat(row.rate().isInfinite()).isFalse();
            }
        }
        assertThat(withRate).isPositive();
    }

    // ── 入参还原 ──

    /** 一次 runChecks 的产物 + 两个副作用（进度序列、矩阵路径）。 */
    private record Run(Result result, List<int[]> progress, Path matrixFile) {
    }

    private static RunParams params(JsonNode caseArgs, VectorQaConfig config) {
        return VectorQaRunParams
                .normalizeRunParams(VectorQaGolden.revivedArg(caseArgs, "raw"), config, "check")
                .params();
    }

    private static Run run(String name) {
        JsonNode caseArgs = args(SECTION, name);
        VectorQaDataset dataset = VectorQaGolden.dataset(caseArgs);
        VectorQaConfig config = VectorQaGolden.runParamsConfig(caseArgs);
        RunParams params = params(caseArgs, config);
        List<List<String>> groups = caseArgs.has("groups")
                ? VectorQaGolden.equivalenceGroups(caseArgs) : null;
        List<int[]> progress = new ArrayList<>();
        boolean wantProgress = caseArgs.path("progress").asBoolean(false);
        Path matrixFile = caseArgs.path("matrix").asBoolean(false)
                ? tempDir.resolve(name + "-matrix.csv") : null;
        VectorQaChecks.Opts opts = new VectorQaChecks.Opts(groups, matrixFile,
                wantProgress ? (done, total) -> progress.add(new int[] {done, total}) : null);
        long limit = caseArgs.has("exactPairLimit") ? caseArgs.get("exactPairLimit").asLong()
                : VectorQaMaths.EXACT_PAIR_LIMIT;
        return new Run(VectorQaChecks.runChecks(dataset, config, params, opts, limit), progress,
                matrixFile);
    }

    private static ObjectNode writeMatrix(String name) {
        JsonNode caseArgs = args(SECTION, name);
        List<String[]> entries = new ArrayList<>();
        if (caseArgs.has("items")) {
            for (JsonNode entry : caseArgs.get("items")) {
                entries.add(new String[] {entry.get(0).asText(), entry.get(1).asText()});
            }
        } else {
            entries.addAll(MW_DEFAULT_ITEMS);
        }
        List<VectorQaDataset.Item> items = items(entries);
        Path file = tempDir.resolve(name + ".csv");
        VectorQaMatrixWriter writer = VectorQaMatrixWriter.open(file, items);
        JsonNode rows = caseArgs.get("rows");
        for (int index = 0; index < rows.size(); index++) {
            JsonNode row = rows.get(index);
            double[] sims = new double[row.size()];
            for (int column = 0; column < sims.length; column++) {
                sims[column] = Double.parseDouble(row.get(column).asText());
            }
            writer.row(items.get(index), sims);
        }
        if ("abort".equals(caseArgs.path("mode").asText("close"))) {
            writer.abort();
        } else {
            writer.close();
        }
        return matrixState(file);
    }

    /** {@code matrixState}：正文件内容 + 两个存在性（键序与生成器一致）。 */
    private static ObjectNode matrixState(Path file) {
        ObjectNode out = Json.obj();
        out.put("bytes", Files.exists(file) ? read(file) : null);
        out.put("finalExists", Files.exists(file));
        out.put("tmpExists", Files.exists(tmpOf(file)));
        return out;
    }

    private static List<VectorQaDataset.Item> items(List<String[]> entries) {
        List<VectorQaDataset.Item> items = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            items.add(new VectorQaDataset.Item(index, entries.get(index)[0], "",
                    entries.get(index)[1], "", List.of(), List.of(), index));
        }
        return items;
    }

    private static Path tmpOf(Path file) {
        return file.resolveSibling(file.getFileName() + ".tmp");
    }

    private static String read(Path file) {
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
