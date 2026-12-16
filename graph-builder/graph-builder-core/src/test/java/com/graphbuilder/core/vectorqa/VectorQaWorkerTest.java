package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 V6：M 段（{@code worker.js} 整文件 —— 计算子进程的「一次完整运行」）的
 * <b>52 例</b> golden 对拍 + <b>4 个 Java-only 方法</b>。
 *
 * <p>六个分组：M1 缺件与非法运行记录 18 例、M2 库内质检正常路径与输入变体 12 例、
 * M3 库外评测 6 例、M4 {@code intent.excludedIds} 6 例、M5 {@code matrixFile} 三值逻辑 3 例
 * （红线 #12 的最后一处）、M6 进度节流 7 例。
 *
 * <p><b>M 段与前二十一段的不同</b>：它拍的不是「一个纯函数的返回值」，而是
 * 「<b>盘上留下了什么 + IPC 发了什么 + 运行记录的键序</b>」三面的一次性快照
 * （生成器 {@code wkObserve}）。所以本类的主体是<b>现场重建</b>：真建任务目录、真写
 * {@code task.json} / {@code texts.json} / {@code vectors.f32} / 测试集 / 已存在的矩阵，
 * 真跑一次 {@link VectorQaWorker#main}，再把产物投影回 golden 的形状逐字比。
 *
 * <p><b>全声明式</b>：每例要铺哪几件（{@code args.files}）、语料是什么
 * （{@code texts} / {@code rows} / {@code ids} / {@code config} / {@code testsetRows} /
 * {@code testsetVectors} / {@code equivalence} / {@code matrixText}）、运行记录长什么样
 * （{@code run} 或 {@code rawRun} 的<b>逐字节原文</b>）、时钟怎么走（{@code clock}）、
 * IPC 通不通（{@code connected}）——全在 golden 的 {@code args} 里，Java 侧照它重建，
 * <b>不抄第二份语料</b>。生成器改了任何一件，这里的逐字对拍立刻红。
 *
 * <p><b>四个钉子的两侧映射</b>（生成器 {@code wkCall} 装了四个钉子，Java 用接缝对位）：
 * <ul>
 *   <li>{@code Object.defineProperty(process,'pid',{value:4242})} →
 *       {@link VectorQaWorker.Options#pid()}；</li>
 *   <li>{@code process.send} / {@code process.connected} → {@link VectorQaWorker.Options#channel()}
 *       （{@code connected:false} 那一例在 Java 侧就是 {@code channel == null}：Node 的守卫是
 *       「有 send <b>且</b> connected」两个析取项，Java 折成「没被 fork 就没有通道」，
 *       两侧都一条不发）；</li>
 *   <li>monkeypatch {@code store.writeJsonAtomic} → {@link VectorQaWorker.Options#onRunWrite()}
 *       （⚠ 运行记录是<b>原地改</b>的，收到的是 {@code deepCopy}，否则记下来的全是终态）；</li>
 *   <li>{@code FixedDate.now} 单独步进 → {@link VectorQaWorker.Options#millis()}
 *       （⚠ 与 store 的时钟<b>刻意分开</b>：{@code startedAt} / {@code finishedAt} 走
 *       {@code new Date().toISOString()}，恒钉在 {@link VectorQaGolden#FIXED_NOW}；
 *       只有节流那一句读 {@code Date.now()}，所以 {@code ticks} 恒等于进度回调次数）。</li>
 * </ul>
 *
 * <p><b>异常的两套口径</b>：M1 的 18 例走 {@link VectorQaGolden#assertThrows}——本域文案
 * （三个 {@code ERROR_*}）逐字比，JS 内建的 {@code TypeError}（给字符串挂属性 /
 * 读数组的 {@code params.libraryFields}）只比「抛了没有」；而 M3 的
 * {@code workerEvaluateThrowLeavesRunningRun} 是<b>观测型</b>用例，异常被折成
 * {@code threw:{name,message}} 记进产物（这样同一例里还能看到「抛之前写了什么」——
 * 盘上留着 {@code status:"running"} + {@code pid}），{@code name} 由 {@link #jsErrorName} 判定。
 *
 * <p><b>Java-only 的四个方法</b>：CLI 的退出码与 IPC 消息、水合器的往返、父死子亡的存活探针
 * （这三个 golden 拍不到，因为 Node 侧那半是<b>进程边界</b>），外加「等价组真的进了
 * {@code runChecks}」的<b>差分</b>断言——这一个 golden <b>拍得到却看不见</b>：观测面只比
 * 明细表的<b>行数</b>与<b>文件名</b>，而等价组改的是<b>行内容</b>（留一法的
 * {@code status} / {@code correctId}），见 {@link #equivalenceGroupsReachRunChecks}。
 */
@DisplayName("vector-qa M 段：worker.js 的计算子进程（52 例 golden 对拍 + Java-only 断言）")
class VectorQaWorkerTest {

    private static final String SECTION = "worker";

    /** M 段的用例数（与 {@link VectorQaGolden#CASE_COUNTS} 里的 {@code worker} 互为守卫）。 */
    private static final int CASE_COUNT = 52;

    /**
     * 生成器 M 段钉死的三个 ID 字面量与 PID。
     *
     * <p>写死它们不构成「夹具自证」：{@code TASK_ID} / {@code TASK_FILE_NAME} 那几件
     * 只出现在 {@code task.json} 的<b>内容</b>里，而观测面只看文件<b>名</b>（{@code files}）
     * 与 {@code config}；{@code TS_ID} 与 {@code PID} 则<b>直接进观测面}
     * （{@code files} 里的 {@code testsets/ts-….json}、快照里的 {@code pid:4242}）
     * ⇒ 生成器一改，逐字对拍立刻红。
     */
    private static final String TASK_ID = "vq-1793850544563-89f23f";

    private static final String TASK_FILE_NAME = "wk.xlsx";

    private static final String TASK_NAME = "M 段语料";

    private static final String TS_ID = "ts-1793850544563-89f23f";

    private static final String TS_FILE_NAME = "wk-testset.xlsx";

    private static final String TS_SHEET = "Sheet1";

    private static final long PID = 4242L;

    /** {@code args.files} 里「运行记录」那一件（Java-only 的失败终态用例只铺这一件）。 */
    private static final String KIND_RUN = "run";

    @TempDir
    Path tempDir;

    // ── 分组清单（六个分组恰好铺满 52 例；@AfterAll 双向守卫）──

    /** M1：缺件与非法运行记录（18 例，全是 {@code throws}）。 */
    private static final List<String> GROUP_M1 = List.of(
            "workerRunMissingThrows",
            "workerRunCorruptJsonThrows", "workerRunJsonNullThrows", "workerRunJsonZeroThrows",
            "workerRunJsonEmptyStringThrows", "workerRunJsonFalseThrows",
            "workerRunStringRecordThrows", "workerRunTrueRecordThrows",
            "workerRunNumberRecordThrows", "workerRunArrayRecordThrows",
            "workerTaskMissingThrows", "workerTextsMissingThrows",
            "workerVectorsMissingThrows", "workerVectorsIndexMissingThrows",
            "workerEvaluateTestsetMissingThrows", "workerEvaluateTestsetVectorsNullThrows",
            "workerEvaluateTestsetVectorsObjectThrows", "workerEvaluateTestsetIdNullThrows");

    /** M2：库内质检的正常路径与输入变体（12 例）。 */
    private static final List<String> GROUP_M2 = List.of(
            "workerCheckBaseline", "workerCheckFullRunRecord", "workerCheckRunningSnapshot",
            "workerCheckWithEquivalenceGroups", "workerCheckUseEquivalenceWithoutFile",
            "workerCheckEquivalenceWithoutGroupsKey", "workerCheckAggregateVote",
            "workerCheckTopKOne", "workerCheckMinQueriesZero", "workerCheckMinQueriesNull",
            "workerCheckDisconnectedSendsNothing", "workerCheckRerunKeepsKeyPosition");

    /** M3：库外评测（6 例，含「抛错发生在写完 running 之后」那一例）。 */
    private static final List<String> GROUP_M3 = List.of(
            "workerEvaluateBaseline", "workerEvaluateNoMatrixEvenWhenAbsent",
            "workerEvaluateWithEquivalenceGroups", "workerEvaluateSingleRow",
            "workerEvaluateRowsRoundTripFromDisk", "workerEvaluateThrowLeavesRunningRun");

    /** M4：{@code run.intent.excludedIds}（6 例）。 */
    private static final List<String> GROUP_M4 = List.of(
            "workerExcludedOneId", "workerExcludedUnknownIdStillSuppressesMatrix",
            "workerIntentEmptyObject", "workerIntentExcludedIdsEmpty",
            "workerIntentNullMeansNoExclusion", "workerExcludedIdsDeduplicated");

    /** M5：{@code matrixFile} 的三值逻辑（红线 #12 的最后一处，3 例）。 */
    private static final List<String> GROUP_M5 = List.of(
            "workerMatrixWrittenWhenAbsentAndNoExclusion", "workerMatrixSkippedWhenAlreadyExists",
            "workerMatrixSkippedWhenExcluded");

    /** M6：进度节流（7 例，{@code Date.now()} 单独步进）。 */
    private static final List<String> GROUP_M6 = List.of(
            "workerProgressPinnedClock", "workerProgressClockStep100", "workerProgressClockStep500",
            "workerProgressClockStep501", "workerProgressClockStep1", "workerProgressClockBackwards",
            "workerEvaluateProgressClockStep100");

    @Test
    @DisplayName("M1 缺件与非法运行记录：三句文案 + 四个假值字面量 + 真值非对象（18 例）")
    void missingFilesAndInvalidRunRecords() {
        GROUP_M1.forEach(this::assertWorkerThrows);
    }

    @Test
    @DisplayName("M2 库内质检：running → 十一张明细 + 矩阵 → done 的键序与产物（12 例）")
    void checkRuns() {
        GROUP_M2.forEach(this::assertWorkerCase);
    }

    @Test
    @DisplayName("M3 库外评测：三张表、从不生成矩阵、抛错时盘上留着 running（6 例）")
    void evaluateRuns() {
        GROUP_M3.forEach(this::assertWorkerCase);
    }

    @Test
    @DisplayName("M4 intent 排除：new Set 去重 + 排除不存在的 ID 照样压掉矩阵（6 例）")
    void intentExclusion() {
        GROUP_M4.forEach(this::assertWorkerCase);
    }

    @Test
    @DisplayName("M5 matrixFile 三值逻辑：只有「首次 + 未排除」才生成（3 例）")
    void matrixTriState() {
        GROUP_M5.forEach(this::assertWorkerCase);
    }

    @Test
    @DisplayName("M6 进度节流：严格 > 500 且 lastSent 只在真发时更新（7 例）")
    void progressThrottle() {
        GROUP_M6.forEach(this::assertWorkerCase);
    }

    @AfterAll
    static void sectionIsPartitionedAndCovered() {
        List<String> grouped = new ArrayList<>(GROUP_M1);
        grouped.addAll(GROUP_M2);
        grouped.addAll(GROUP_M3);
        grouped.addAll(GROUP_M4);
        grouped.addAll(GROUP_M5);
        grouped.addAll(GROUP_M6);
        assertThat(grouped).as("六个分组不重不漏").hasSize(CASE_COUNT).doesNotHaveDuplicates();
        assertThat(grouped)
                .as("分组清单与 golden.%s 的键集一致", SECTION)
                .containsExactlyInAnyOrderElementsOf(VectorQaGolden.names(SECTION));
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    // ── Java-only：golden 拍不到的那半（进程边界与水合器）──

    /**
     * <b>Java-only（四个场景）</b>：{@link VectorQaWorkerMain#run} 的退出码、IPC 消息与失败终态。
     *
     * <p>Node 侧这半是 {@code if (require.main === module)} 里的 {@code process.exit(0/1)}，
     * 生成器<b>拍不到</b>（一拍就真退出了）⇒ 按本仓的 Java-only 口径钉住。
     * {@link VectorQaWorkerMain#run} 刻意<b>返回退出码而不自己 exit</b>，就是为了这里能逐条断言。
     */
    @Test
    @DisplayName("Java-only：CLI 的用法守卫 / 成功 / 失败三面（退出码 + IPC 消息 + 失败终态）")
    void cliExitCodesAndMessages() {
        assertCliUsageGuard();
        assertCliUsageGuardOnBadRunId();
        assertCliDone();
        assertCliFailedWritesTerminalRun();
    }

    /**
     * <b>Java-only（11 条断言）</b>：三个水合器的往返与缺键兜底。
     *
     * <p>第三个水合器是 {@link VectorQaWorker#groupsOf}（{@code equivalence.groups}）。
     * ⚠ 它的<b>口径</b>只能在这里钉：golden 的观测面比的是明细表的<b>行数</b>，
     * 而等价组改的是<b>行内容</b>（端到端那一半见 {@link #equivalenceGroupsReachRunChecks}）。
     *
     * <p>{@code worker} 读的是<b>已落盘</b>的 {@code texts.json} 与 {@code run.params}，
     * 而且<b>不重新归一化</b>（{@code run.params} 是 {@code normalizeRunParams} 的产物）
     * ⇒ 生产路径上这两份恒为 {@code toJson()} 的全形状。golden 语料是<b>精简形状}
     * （{@code ids[]} 只有 {@code id/name/texts} 三键），拍不到全形状的往返，所以在这里钉。
     */
    @Test
    @DisplayName("Java-only：Extracted / RunParams / groupsOf / rowOf 四个水合器的往返与缺键兜底")
    void hydratorsRoundTrip() {
        VectorQaTexts.Extracted extracted = new VectorQaTexts.Extracted(
                List.of(new VectorQaTexts.IdRecord("A", "甲", 2,
                        List.of(new VectorQaTexts.TextItem("怎么开户", "query",
                                List.of("query"), List.of("问题"))),
                        countsOf("问题", 1, "答案", 1),
                        List.of(new VectorQaTexts.Placeholder("答案", "无")))),
                List.of(new VectorQaTexts.InvalidRow(3, "ID 为空")), 1);
        assertThat(VectorQaTexts.Extracted.fromJson(extracted.toJson()))
                .as("六键全形状的 Extracted 往返相等")
                .isEqualTo(extracted);
        assertThat(VectorQaTexts.Extracted.fromJson(Json.obj()))
                .as("缺键一律给零值而不是抛")
                .isEqualTo(new VectorQaTexts.Extracted(List.of(), List.of(), 0));
        assertThat(VectorQaTexts.Extracted.fromJson(null))
                .as("texts.json 读不回来时给空壳")
                .isEqualTo(new VectorQaTexts.Extracted(List.of(), List.of(), 0));

        VectorQaRunParams.RunParams withMinQueries = params(4);
        assertThat(VectorQaRunParams.RunParams.fromJson(withMinQueries.toJson()))
                .as("十五键全形状的 RunParams 往返相等（minQueries 有值）")
                .isEqualTo(withMinQueries);
        VectorQaRunParams.RunParams withoutMinQueries = params(null);
        assertThat(VectorQaRunParams.RunParams.fromJson(withoutMinQueries.toJson()))
                .as("minQueries 的三态：JSON null 水合回 Java null 而不是 0")
                .isEqualTo(withoutMinQueries);
        VectorQaRunParams.RunParams defaults = VectorQaRunParams.RunParams.fromJson(Json.obj());
        assertThat(defaults)
                .as("缺键给 normalizeRunParams 的同一套缺省值（三个列表现是空表）")
                .isEqualTo(new VectorQaRunParams.RunParams("max", 3, 5, List.of(), List.of(),
                        false, false, null, 8, List.of(), 50, 5, 50, 0.1, 0.05));
        assertThat(VectorQaRunParams.RunParams.fromJson(null))
                .as("texts.json / run.params 读不回来时同一套缺省值")
                .isEqualTo(defaults);

        assertThat(VectorQaWorker.groupsOf(null))
                .as("equivalence.json 读不回来 ⇒ 空表")
                .isEmpty();
        assertThat(VectorQaWorker.groupsOf(Json.obj().path("groups")))
                .as("groups 键缺席（MissingNode）⇒ 空表")
                .isEmpty();
        assertThat(VectorQaWorker.groupsOf(TextNode.valueOf("[[\"A\",\"G\"]]")))
                .as("groups 不是数组 ⇒ 空表（isArray 判据，不是「非 null 就当数组」）")
                .isEmpty();
        assertThat(VectorQaWorker.groupsOf(Json.read("[[],[\"A\",\"G\"],\"J\",[1,2]]")))
                .as("逐组 asText：字符串要脱掉引号、数字走 asText 而不是 toString；"
                        + "非数组的元素给一个空组（JsonNode.forEach 对非容器零次迭代）")
                .containsExactly(List.of(), List.of("A", "G"), List.of(), List.of("1", "2"));

        assertThat(VectorQaVectors.rowOf(null))
                .as("testsets/<id>.json 的 vectors 行是 null ⇒ 长度 0 的空向量"
                        + "（不是长度 1：维度守卫要报得准，靠的就是这个长度）")
                .isEmpty();
        assertThat(VectorQaVectors.rowOf(Json.read("[0.5, null, \"0.25\"]")))
                .as("逐分量 asDouble：JSON 的 null 折成 0.0、字符串数字折成它的值（与 JS 的 +v 同形）")
                .containsExactly(0.5, 0.0, 0.25);
        assertThat(VectorQaVectors.rowsOf(null))
                .as("vectors 键整个缺席 ⇒ 空表")
                .isEmpty();
        List<double[]> rows = VectorQaVectors.rowsOf(Json.read("[[1, 2], null, \"J\", [3]]"));
        assertThat(rows)
                .as("非数组元素<b>照样占一行</b>（forEach 不筛，长度全交给 rowOf）——"
                        + "跳过它们会让行号与 texts 的下标错位，而错位是静默的")
                .hasSize(4);
        assertThat(rows.get(0)).containsExactly(1.0, 2.0);
        assertThat(rows.get(1)).as("null 行 ⇒ 空行").isEmpty();
        assertThat(rows.get(2)).as("字符串行 size()==0 ⇒ 空行").isEmpty();
        assertThat(rows.get(3)).containsExactly(3.0);
    }

    /**
     * <b>Java-only（2 条断言）</b>：等价组<b>真的传进了</b> {@code runChecks}。
     *
     * <p>为什么 golden 拍不到：{@code equivalenceGroups} 在 Node 侧只影响
     * {@code groupOf(eqIndex, id)} 的两处用法——留一法把「等价 ID 里的同文副本」从候选里剔掉
     * （{@code checks.js:485}）、{@code buildPairs} 把「错的全在同一等价组里」判成不算冲突
     * （{@code checks.js:682}）。两处改的都是明细表的<b>行内容</b>
     * （{@code status} / {@code correctId} / {@code rank}），而行数与文件名一律不变
     * ⇒ 观测面的 {@code detailCounts} / {@code detailLines} / {@code detailFiles}
     * 三面<b>全都看不出来</b>。
     *
     * <p>所以这里用<b>差分</b>：同一份 C1 语料、同样 {@code useEquivalence:true}，
     * 一侧有 {@code equivalence.json}（两组 {@code [["A","G"],["J","K"]]}）、一侧没有
     * （走 {@code equivalence ? equivalence.groups : []} 的空表那一支）——这两例在 golden 里
     * 是 {@code workerCheckWithEquivalenceGroups} 与 {@code workerCheckUseEquivalenceWithoutFile}，
     * 它们的 {@code args} <b>只差 {@code files} 里那一件</b>
     * （已核对：{@code runId} / {@code ids} / {@code rows} / {@code config} / {@code run} 逐字相同）
     * ⇒ 明细表的字节只要有<b>任何一张</b>不同，就证明组真的进了 {@code runChecks}。
     * 反向验证的 {@code W07}（{@code groups} 恒空）/ {@code W08}（{@code isArray} 判据取反）/
     * {@code W09}（元素读 {@code toString} 带引号）三处存活变异由本方法与
     * {@link #hydratorsRoundTrip} 一起收口。
     */
    @Test
    @DisplayName("Java-only：同一份 C1 语料，带等价组 vs 不带 ⇒ 明细表的字节必须不同")
    void equivalenceGroupsReachRunChecks() {
        Map<String, byte[]> withGroups = detailsAfterRun("eqGroupsOn",
                VectorQaGolden.args(SECTION, "workerCheckWithEquivalenceGroups"));
        Map<String, byte[]> withoutGroups = detailsAfterRun("eqGroupsOff",
                VectorQaGolden.args(SECTION, "workerCheckUseEquivalenceWithoutFile"));
        assertThat(withGroups.keySet())
                .as("两侧都是同样那 11 张明细表（等价组不增减表、也不改行数）")
                .isEqualTo(withoutGroups.keySet());
        List<String> differing = withGroups.keySet().stream()
                .filter(name -> !Arrays.equals(withGroups.get(name), withoutGroups.get(name)))
                .sorted()
                .toList();
        assertThat(differing)
                .as("等价组必须真进 runChecks：至少一张明细表的字节因它而变")
                .isNotEmpty();
    }

    /** 铺现场 → 跑一次 {@code main} → 把 {@code runs/run-<runId>/} 下的明细表按文件名收成字节。 */
    private Map<String, byte[]> detailsAfterRun(String name, JsonNode args) {
        Path dir = caseDir(name);
        VectorQaStore store = VectorQaGolden.store(dir.getParent());
        layOut(dir, store, args);
        String runId = args.path("runId").asText();
        VectorQaWorker.main(dir, runId, new VectorQaWorker.Options(store, null,
                () -> VectorQaGolden.FIXED_MILLIS, () -> PID, null));
        Path detailDir = VectorQaStore.runDetailDir(dir, runId);
        List<String> names = new ArrayList<>();
        try (Stream<Path> entries = Files.list(detailDir)) {
            entries.forEach(entry -> names.add(entry.getFileName().toString()));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        names.sort(String::compareTo);
        Map<String, byte[]> collected = new LinkedHashMap<>();
        for (String fileName : names) {
            try {
                collected.put(fileName, Files.readAllBytes(detailDir.resolve(fileName)));
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return collected;
    }

    /**
     * <b>Java-only（9 条断言）</b>：父死子亡的身份抓取、存活探针与守护线程的形状。
     *
     * <p>Node 侧对位物是 {@code process.on('disconnect', () => process.exit(2))}，
     * golden 只能拍到<b>源码串</b>（{@code workerDisconnectSource}）拍不到行为
     * ⇒ 这里钉探针本身。⚠ <b>刻意不给</b> {@code startParentWatchdog} 喂一个死身份：
     * 那条路径的终点是 {@link Runtime#halt}，在测试 JVM 里调一次就把整个 surefire fork 带走。
     */
    @Test
    @DisplayName("Java-only：parentRefOf 不兜底 + parentAlive 的三种判死口径 + 守护线程是 daemon")
    void parentWatchdogProbe() {
        VectorQaWorkerMain.ParentRef self = VectorQaWorkerMain.ParentRef.of(ProcessHandle.current());
        assertThat(VectorQaWorkerMain.parentRefOf(Optional.empty()))
                .as("抓不到父进程（本进程就是 PID 1）⇒ 给 null，<b>不能兜成 PID 1</b>："
                        + "PID 1 恒活着，一兜底 parentAlive 就恒真、看门狗永不触发")
                .isNull();
        assertThat(VectorQaWorkerMain.parentRefOf(Optional.of(ProcessHandle.current())))
                .as("抓得到就把 PID 与启动瞬间一起带走（启动瞬间兼防 PID 复用）")
                .isEqualTo(self);
        assertThat(VectorQaWorkerMain.currentParent())
                .as("测试 JVM 是被 surefire fork 出来的 ⇒ 一定有父进程")
                .isNotNull();
        assertThat(VectorQaWorkerMain.parentAlive(self))
                .as("启动时抓住的身份：PID 在、活着、启动瞬间对得上")
                .isTrue();
        assertThat(VectorQaWorkerMain.parentAlive(null))
                .as("抓不到父进程（本进程就是 PID 1）⇒ 判死")
                .isFalse();
        assertThat(VectorQaWorkerMain.parentAlive(
                        new VectorQaWorkerMain.ParentRef(absentPid(), Optional.empty())))
                .as("PID 不存在 ⇒ 判死（否则「父死子亡」永不触发，孤儿就留下了）")
                .isFalse();
        assertThat(VectorQaWorkerMain.parentAlive(
                        new VectorQaWorkerMain.ParentRef(self.pid(), Optional.of(Instant.EPOCH))))
                .as("PID 还在但启动瞬间对不上 ⇒ 判死（PID 被复用）")
                .isFalse();
        Thread watchdog = VectorQaWorkerMain.startParentWatchdog(self, VectorQaWorkerMain.PARENT_POLL_MS);
        assertThat(watchdog.isDaemon())
                .as("守护线程：不能挡住 JVM 退出")
                .isTrue();
        assertThat(watchdog.getName()).isEqualTo("vector-qa-worker-parent-watchdog");
        watchdog.interrupt();
    }

    // ── 现场重建：只读 golden 的 args，不看生成器怎么跑的 ──

    /** 一条观测型用例：铺现场 → 跑一次 {@code main} → 投影成 golden 的形状 → 逐字对拍。 */
    private void assertWorkerCase(String name) {
        VectorQaGolden.assertCase(SECTION, name, observe(name));
    }

    /** 一条 {@code throws} 用例：铺现场 → 断言异常（本域文案逐字比、JS 内建只比「抛了没有」）。 */
    private void assertWorkerThrows(String name) {
        JsonNode args = VectorQaGolden.args(SECTION, name);
        Path dir = caseDir(name);
        VectorQaStore store = VectorQaGolden.store(dir.getParent());
        layOut(dir, store, args);
        String runId = args.path("runId").asText();
        VectorQaGolden.assertThrows(SECTION, name, () -> VectorQaWorker.main(dir, runId,
                new VectorQaWorker.Options(store, null, null, () -> PID, null)));
    }

    /**
     * 生成器 {@code wkObserve} 的 Java 对位：装好四个钉子跑一次 {@code main}，
     * 再把「IPC / 落盘序列 / 盘上产物」三面投影成<b>同一个键序</b>的对象。
     *
     * <p>⚠ 键序逐字复刻 {@code wkObserve}：{@code threw, messages, writes, runIsNull, runKeys,
     * status, startedAt, finishedAt, error, hasPid, pid, detailCounts, summaryKeys, detailFiles,
     * detailLines, matrixExists, matrixLines, matrixText, ticks, files[, run]}
     * （{@code run} 只在 {@code args.fullRun} 时追加在<b>最后</b>）。
     */
    private ObjectNode observe(String name) {
        JsonNode args = VectorQaGolden.args(SECTION, name);
        Path dir = caseDir(name);
        VectorQaStore store = VectorQaGolden.store(dir.getParent());
        layOut(dir, store, args);

        ArrayNode messages = Json.arr();
        ArrayNode writes = Json.arr();
        AtomicInteger ticks = new AtomicInteger();
        boolean connected = args.path("connected").asBoolean(false);
        boolean snapshotWrites = args.path("snapshotWrites").asBoolean(false);
        LongSupplier millis = () -> VectorQaGolden.FIXED_MILLIS + clockOffset(args, ticks.getAndIncrement());
        VectorQaWorker.Options options = new VectorQaWorker.Options(store,
                connected ? message -> messages.add(message.deepCopy()) : null,
                millis, () -> PID,
                (file, payload) -> writes.add(writeEntry(dir, file, payload, snapshotWrites)));

        ObjectNode threw = null;
        try {
            VectorQaWorker.main(dir, args.path("runId").asText(), options);
        } catch (RuntimeException error) {
            threw = threwOf(error);
        }

        String runId = args.path("runId").asText();
        JsonNode run = store.readJsonSafe(VectorQaStore.runFile(dir, runId));
        Path matrixFile = VectorQaStore.matrixFile(dir);
        List<String> listing = listing(dir);
        String detailPrefix = "runs/run-" + runId + "/";

        ObjectNode observation = Json.obj();
        observation.set("threw", threw == null ? NullNode.getInstance() : threw);
        observation.set("messages", messages);
        observation.set("writes", writes);
        observation.put("runIsNull", run == null);
        observation.set("runKeys", runKeysOf(run));
        observation.set("status", fieldOf(run, "status"));
        observation.set("startedAt", fieldOf(run, "startedAt"));
        observation.set("finishedAt", fieldOf(run, "finishedAt"));
        observation.set("error", errorOf(run));
        observation.set("hasPid", hasPidOf(run));
        observation.set("pid", pidOf(run));
        observation.set("detailCounts", detailCountsOf(run));
        observation.set("summaryKeys", summaryKeysOf(run));
        observation.set("detailFiles", strings(listing.stream().filter(
                entry -> entry.startsWith(detailPrefix)).toList()));
        observation.set("detailLines", detailLines(dir, runId));
        observation.put("matrixExists", Files.exists(matrixFile));
        observation.set("matrixLines", lineCount(matrixFile));
        observation.set("matrixText", matrixTextOf(args, matrixFile));
        observation.put("ticks", ticks.get());
        observation.set("files", strings(listing));
        if (args.path("fullRun").asBoolean(false)) {
            observation.set("run", run == null ? NullNode.getInstance() : run);
        }
        return observation;
    }

    /**
     * 生成器 {@code wkSetup} 的 Java 对位：按 {@code args.files} 的<b>顺序</b>把件铺进任务目录。
     *
     * <p>⚠ 顺序就是产物的一部分（{@code rawRun} 那一支要先 {@code mkdirSync} 再写原文，
     * 而 {@code vectorsNoIndex} 是先写 f32 再<b>删掉</b>索引）。
     */
    private void layOut(Path dir, VectorQaStore store, JsonNode args) {
        String runId = args.path("runId").asText();
        for (JsonNode kind : args.path("files")) {
            switch (kind.asText()) {
                case "task" -> store.writeJsonAtomic(VectorQaStore.taskFile(dir), taskRecord(args));
                case "texts" -> store.writeJsonAtomic(VectorQaStore.textsFile(dir), textsRecord(args));
                case "vectors" -> store.writeVectors(dir, args.path("dim").asInt(),
                        VectorQaGolden.texts(args), VectorQaGolden.rows(args));
                case "vectorsNoIndex" -> {
                    store.writeVectors(dir, args.path("dim").asInt(),
                            VectorQaGolden.texts(args), VectorQaGolden.rows(args));
                    delete(VectorQaStore.vectorsIndexFile(dir));
                }
                case "equivalence" -> store.writeJsonAtomic(VectorQaStore.equivalenceFile(dir),
                        args.get("equivalence"));
                case "testset" -> store.writeJsonAtomic(VectorQaStore.testsetFile(dir, TS_ID),
                        testsetRecord(args));
                case "matrix" -> writeText(VectorQaStore.matrixFile(dir), args.path("matrixText").asText());
                case "run" -> layOutRun(dir, store, args, runId);
                default -> throw new IllegalStateException("args.files 里出现了未知的件：" + kind.asText());
            }
        }
    }

    /** {@code rawRun} 走「先建目录再写<b>逐字节原文</b>」，否则走 {@code writeJsonAtomic}。 */
    private void layOutRun(Path dir, VectorQaStore store, JsonNode args, String runId) {
        Path runFile = VectorQaStore.runFile(dir, runId);
        if (args.has("rawRun")) {
            createDirectories(runFile.getParent());
            writeText(runFile, args.path("rawRun").asText());
            return;
        }
        store.writeJsonAtomic(runFile, args.get("run"));
    }

    /** {@code wkTaskRecord}：六个键的顺序也是产物（虽然观测面只看 {@code config}）。 */
    private ObjectNode taskRecord(JsonNode args) {
        ObjectNode task = Json.obj();
        task.put("taskId", TASK_ID);
        task.put("fileName", TASK_FILE_NAME);
        task.put("name", TASK_NAME);
        task.put("status", "ready");
        task.put("createdAt", VectorQaGolden.FIXED_NOW);
        task.set("config", args.get("config"));
        return task;
    }

    /** {@code texts.json}：语料是<b>精简形状</b>（{@code ids[]} 三键），{@code Extracted.fromJson} 缺键给零值。 */
    private ObjectNode textsRecord(JsonNode args) {
        ObjectNode texts = Json.obj();
        texts.set("ids", args.get("ids"));
        texts.putArray("invalidRows");
        texts.put("blankRows", 0);
        return texts;
    }

    /** {@code wkTestset}：{@code vectors} 可能是数组、{@code null}（还没向量化）或对象（都不是数组）。 */
    private ObjectNode testsetRecord(JsonNode args) {
        ObjectNode testset = Json.obj();
        testset.put("tsId", TS_ID);
        testset.put("fileName", TS_FILE_NAME);
        testset.put("sheet", TS_SHEET);
        testset.put("createdAt", VectorQaGolden.FIXED_NOW);
        testset.set("rows", args.get("testsetRows"));
        testset.putArray("warnings");
        testset.putNull("stats");
        JsonNode vectors = args.get("testsetVectors");
        testset.set("vectors", vectors == null ? NullNode.getInstance() : vectors);
        testset.putNull("embedding");
        return testset;
    }

    // ── 观测面的投影：逐个字段复刻 wkObserve 的 JS 语义 ──

    /** {@code writes[i]}：键序 {@code file / status / keys [/ snapshot]}（与生成器 {@code wkSpyWrites} 同形）。 */
    private static ObjectNode writeEntry(Path dir, Path file, JsonNode payload, boolean snapshot) {
        ObjectNode entry = Json.obj();
        entry.put("file", VectorQaGolden.rel(dir, file));
        if (JsonValues.isObject(payload)) {
            entry.set("status", payload.has("status")
                    ? payload.get("status") : TextNode.valueOf("@absent"));
            entry.set("keys", VectorQaGolden.keyOrder(payload));
        } else {
            entry.put("status", "@nonObject");
            entry.set("keys", NullNode.getInstance());
        }
        if (snapshot) {
            // run 记录是**原地改**的 ⇒ 必须深拷贝，否则记下来的全是终态
            entry.set("snapshot", payload == null ? NullNode.getInstance() : payload.deepCopy());
        }
        return entry;
    }

    /** {@code {name, message}}：{@code name} 由 {@link #jsErrorName} 判定。 */
    private static ObjectNode threwOf(Throwable error) {
        ObjectNode threw = Json.obj();
        threw.put("name", jsErrorName(error));
        threw.put("message", error.getMessage() == null ? "" : error.getMessage());
        return threw;
    }

    /**
     * JS 的 {@code error.name}。
     *
     * <p>判据是<b>文案</b>：Node 侧 {@code worker.js} 只抛 {@code new Error(<三句文案>)}
     * （⚠ 不是 {@code VectorQaError}，所以 M 段<b>零新增错误码</b>），命中这三句就是
     * {@code "Error"}；其余是 JVM 自己的异常（例如给非对象记录挂属性时 Node 抛
     * {@code TypeError}），照类名简写给出——本仓口径对 JS 内建错误只比「抛了没有」，
     * 所以这个值只在「Java 抛了一句 Node 不会抛的域内文案」时才影响判定。
     */
    private static String jsErrorName(Throwable error) {
        String message = error.getMessage();
        if (VectorQaWorker.ERROR_RUN_MISSING.equals(message)
                || VectorQaWorker.ERROR_TASK_INCOMPLETE.equals(message)
                || VectorQaWorker.ERROR_TESTSET_MISSING.equals(message)) {
            return "Error";
        }
        return error.getClass().getSimpleName();
    }

    /** {@code run && !Array.isArray(run) ? Object.keys(run) : null}。 */
    private static JsonNode runKeysOf(JsonNode run) {
        return run != null && JsonValues.truthy(run) && !run.isArray()
                ? VectorQaGolden.keyOrder(run) : NullNode.getInstance();
    }

    /** {@code run ? run[key] : null}（⚠ 是 JS 真值判断，不是「非 null」）。 */
    private static JsonNode fieldOf(JsonNode run, String key) {
        if (run == null || !JsonValues.truthy(run)) {
            return NullNode.getInstance();
        }
        return orNull(run.get(key));
    }

    /** {@code run ? (run.error === undefined ? '@absent' : run.error) : null}。 */
    private static JsonNode errorOf(JsonNode run) {
        if (run == null || !JsonValues.truthy(run)) {
            return NullNode.getInstance();
        }
        return run.has("error") ? orNull(run.get("error")) : TextNode.valueOf("@absent");
    }

    /** {@code run ? Object.prototype.hasOwnProperty.call(run, 'pid') : null}（三态：真 / 假 / null）。 */
    private static JsonNode hasPidOf(JsonNode run) {
        if (run == null || !JsonValues.truthy(run)) {
            return NullNode.getInstance();
        }
        return BooleanNode.valueOf(run.has("pid"));
    }

    /** {@code run && run.pid !== undefined ? run.pid : null}。 */
    private static JsonNode pidOf(JsonNode run) {
        if (run == null || !JsonValues.truthy(run) || !run.has("pid")) {
            return NullNode.getInstance();
        }
        return orNull(run.get("pid"));
    }

    /** {@code run ? (run.detailCounts === undefined ? null : run.detailCounts) : null}。 */
    private static JsonNode detailCountsOf(JsonNode run) {
        if (run == null || !JsonValues.truthy(run) || !run.has("detailCounts")) {
            return NullNode.getInstance();
        }
        return orNull(run.get("detailCounts"));
    }

    /** {@code run && run.summary ? Object.keys(run.summary) : null}（⚠ 又是 JS 真值）。 */
    private static JsonNode summaryKeysOf(JsonNode run) {
        if (run == null || !JsonValues.truthy(run) || !JsonValues.truthy(run.get("summary"))) {
            return NullNode.getInstance();
        }
        return VectorQaGolden.keyOrder(run.get("summary"));
    }

    /** {@code clock ? clock[Math.min(tick, clock.length - 1)] : 0}（⚠ 空数组在 Node 侧给 NaN，语料里没有）。 */
    private static long clockOffset(JsonNode args, int tick) {
        JsonNode clock = args.get("clock");
        if (clock == null || !clock.isArray() || clock.isEmpty()) {
            return 0L;
        }
        return clock.get(Math.min(tick, clock.size() - 1)).asLong();
    }

    /** {@code wkList}：目录下所有文件的相对 posix 路径，升序（JS 默认 {@code .sort()} = UTF-16 码元序）。 */
    private static List<String> listing(Path dir) {
        List<String> found = new ArrayList<>();
        try (Stream<Path> entries = Files.walk(dir)) {
            entries.filter(Files::isRegularFile)
                    .forEach(entry -> found.add(VectorQaGolden.rel(dir, entry)));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        found.sort(String::compareTo);
        return found;
    }

    /** {@code wkDetailLines}：键序 = 目录列举的升序，值 = 非空行数。 */
    private static ObjectNode detailLines(Path dir, String runId) {
        ObjectNode counts = Json.obj();
        Path detailDir = VectorQaStore.runDetailDir(dir, runId);
        if (!Files.isDirectory(detailDir)) {
            return counts;
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> entries = Files.list(detailDir)) {
            entries.forEach(entry -> names.add(entry.getFileName().toString()));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        names.sort(String::compareTo);
        for (String name : names) {
            String key = name.endsWith(".jsonl") ? name.substring(0, name.length() - ".jsonl".length()) : name;
            counts.set(key, lineCount(detailDir.resolve(name)));
        }
        return counts;
    }

    /** {@code wkLineCount}：按 {@code \n} 切开数非空行；读不出来给 {@code null}。 */
    private static JsonNode lineCount(Path file) {
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException error) {
            return NullNode.getInstance();
        }
        int count = 0;
        for (String line : text.split("\n", -1)) {
            if (!line.isEmpty()) {
                count++;
            }
        }
        return IntNode.valueOf(count);
    }

    /** {@code spec.matrixText !== undefined && existsSync(matrix) ? readFileSync(matrix) : null}。 */
    private static JsonNode matrixTextOf(JsonNode args, Path matrixFile) {
        if (!args.has("matrixText") || !Files.exists(matrixFile)) {
            return NullNode.getInstance();
        }
        try {
            return TextNode.valueOf(Files.readString(matrixFile));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode out = Json.arr();
        values.forEach(out::add);
        return out;
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isMissingNode() ? NullNode.getInstance() : value;
    }

    private Path caseDir(String name) {
        Path dir = tempDir.resolve(name);
        createDirectories(dir);
        return dir;
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void writeText(Path file, String text) {
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void delete(Path file) {
        try {
            Files.delete(file);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── Java-only 断言的夹具 ──

    /** 缺 {@code dir}：{@code if (!dir || …)} 的第一个析取项。 */
    private void assertCliUsageGuard() {
        ArrayNode messages = Json.arr();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit = VectorQaWorkerMain.run(new String[]{}, sink(buffer), messages::add);
        assertThat(exit).as("用法守卫 ⇒ 退出码 1").isEqualTo(1);
        assertThat(messages).as("只发一条 error 消息（还没开跑，没有进度）").hasSize(1);
        assertThat(Json.write(messages.get(0))).isEqualTo(Json.write(usageError()));
    }

    /** {@code dir} 有但 {@code runId} 过不了 {@code validSubId}：第二个析取项。 */
    private void assertCliUsageGuardOnBadRunId() {
        ArrayNode messages = Json.arr();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit = VectorQaWorkerMain.run(
                new String[]{caseDir("cliUsage").toString(), "../逃出去"}, sink(buffer), messages::add);
        assertThat(exit).as("非法 runId ⇒ 退出码 1").isEqualTo(1);
        assertThat(messages).hasSize(1);
        assertThat(Json.write(messages.get(0))).isEqualTo(Json.write(usageError()));
    }

    /** 成功：退出码 0 + 最后一条消息是 {@code {type:'done'}} + stderr 一个字都没有 + 终态删掉 pid。 */
    private void assertCliDone() {
        JsonNode args = VectorQaGolden.args(SECTION, "workerCheckBaseline");
        Path dir = caseDir("cliDone");
        VectorQaStore store = VectorQaGolden.store(dir.getParent());
        layOut(dir, store, args);
        String runId = args.path("runId").asText();
        ArrayNode messages = Json.arr();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit = VectorQaWorkerMain.run(new String[]{dir.toString(), runId}, sink(buffer), messages::add);
        ObjectNode done = Json.obj();
        done.put("type", "done");
        assertThat(exit).as("成功 ⇒ 退出码 0").isEqualTo(0);
        assertThat(messages).as("进度消息若干 + 最后一条 done").isNotEmpty();
        assertThat(Json.write(messages.get(messages.size() - 1))).isEqualTo(Json.write(done));
        assertThat(buffer.toString(StandardCharsets.UTF_8)).as("成功路径不写 stderr").isEmpty();
        JsonNode run = store.readJsonSafe(VectorQaStore.runFile(dir, runId));
        assertThat(run.path("status").asText()).isEqualTo("done");
        assertThat(run.has("pid")).as("终态删掉 pid 键（不是置 null）").isFalse();
    }

    /**
     * 失败：退出码 1 + {@code {type:'error',message}} + 栈进 stderr，
     * 而<b>失败终态是这一半补的</b>（{@code main} 抛在写完 running 之后 ⇒ 盘上留着 pid）。
     */
    private void assertCliFailedWritesTerminalRun() {
        ObjectNode args = (ObjectNode) VectorQaGolden.args(SECTION, "workerRunMissingThrows").deepCopy();
        args.set("files", strings(List.of(KIND_RUN)));
        Path dir = caseDir("cliFailed");
        VectorQaStore store = VectorQaGolden.store(dir.getParent());
        layOut(dir, store, args);
        String runId = args.path("runId").asText();
        ArrayNode messages = Json.arr();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit = VectorQaWorkerMain.run(new String[]{dir.toString(), runId}, sink(buffer), messages::add);
        ObjectNode expected = Json.obj();
        expected.put("type", "error");
        expected.put("message", "任务数据不完整（缺少 task.json / texts.json / 向量文件）");
        assertThat(exit).as("失败 ⇒ 退出码 1").isEqualTo(1);
        assertThat(Json.write(messages.get(messages.size() - 1))).isEqualTo(Json.write(expected));
        assertThat(buffer.toString(StandardCharsets.UTF_8))
                .as("console.error(e.stack || e.message) 的对位：栈进 stderr")
                .contains("任务数据不完整（缺少 task.json / texts.json / 向量文件）");
        JsonNode run = store.readJsonSafe(VectorQaStore.runFile(dir, runId));
        assertThat(run.path("status").asText()).isEqualTo("failed");
        assertThat(run.path("error").asText())
                .as("error 存的是 e.message 而不是 {code,message} 对象")
                .isEqualTo("任务数据不完整（缺少 task.json / texts.json / 向量文件）");
        assertThat(run.path("finishedAt").isNull()).as("失败终态补上 finishedAt").isFalse();
        assertThat(run.has("pid")).as("失败终态同样删掉 pid 键").isFalse();
    }

    /**
     * 用法守卫那条 IPC 消息的<b>字面量</b>期望值。
     *
     * <p>⚠ 刻意<b>不</b>写 {@code VectorQaWorkerMain.ERROR_USAGE} / {@code MESSAGE_ERROR}：
     * 拿被测常量当期望值等于自己给自己打分，把常量的字面量改掉测试照样绿
     * （反向验证里 {@code M01} 改用法文案、{@code M02} 改 {@code STATUS_FAILED}、
     * {@code M03} 把退出码 1 改成 2 三处存活变异就是这么来的，现已全部转红）。
     * 文案里的 {@code node tools/vector-qa/worker.js} 是<b>照抄 Node 的</b>——它是给人看的
     * 复现命令，golden 的 {@code workerUsageGuardSource} 钉着 Node 侧的同一行原文。
     */
    private static ObjectNode usageError() {
        ObjectNode message = Json.obj();
        message.put("type", "error");
        message.put("message", "用法：node tools/vector-qa/worker.js <任务目录> <运行ID>");
        return message;
    }

    private static PrintStream sink(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8);
    }

    private static Map<String, Integer> countsOf(String firstColumn, int firstKept,
                                                 String secondColumn, int secondKept) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(firstColumn, firstKept);
        counts.put(secondColumn, secondKept);
        return counts;
    }

    /** 一份十五键全形状的 {@code run.params}（{@code minQueries} 的三态由入参决定）。 */
    private static VectorQaRunParams.RunParams params(Integer minQueries) {
        return new VectorQaRunParams.RunParams("vote", 3, 5, List.of("答案"), List.of("问题"),
                true, false, minQueries, 8, List.of("答案"), 50, 5, 50, 0.1, 0.05);
    }

    /** 一个<b>确定不存在</b>的 PID（从高往低找第一个 {@code ProcessHandle.of} 给空的）。 */
    private static long absentPid() {
        for (long candidate = 999_999L; candidate > 2L; candidate--) {
            if (ProcessHandle.of(candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到一个不存在的 PID");
    }
}
