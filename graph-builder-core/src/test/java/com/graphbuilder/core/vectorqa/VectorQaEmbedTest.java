package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 V5：E 段（{@code embed.js} 的分段向量化 / 断点续跑 / 维度校验 / 缓存一致性抽检）
 * 的 <b>79 例</b> golden 对拍 + <b>2 条 Java-only 断言</b>。
 *
 * <p>六个分组：E0 导出面与常量 5 例、E2 {@code embedAll} 正常路径 8 例、E3 断点续跑 <b>18</b> 例、
 * E4 错误与取消 17 例、E5 一致性抽检 <b>14</b> 例、E6 {@code embedQueries} 17 例。
 * ⚠ 交付时是 73 例（E3 13 / E5 13）；反向验证第一轮的 17 条存活变异里有 6 条是语料缺口，
 * 补 6 例后全部转红（见 {@link VectorQaGolden} 的 E 段说明）。
 *
 * <p><b>全声明式</b>：每条用例的入参（假服务的分段脚本、断点文件的<b>逐字节内容</b>、
 * 取消计数器的触发点）都在 golden 的 {@code args} 里，Java 侧照它重建现场 ⇒
 * 生成器改了用例，这里不可能「照旧绿」。断点文件尤其如此：{@code seed[i].raw} 是生成器
 * 用<b>真的</b> {@code segmentHash} 算出来的紧凑 JSON，Java 原样落盘、<b>不重算 hash}
 * （重算就等于「用被测实现去造夹具」，自证）。
 *
 * <p><b>三处两侧的映射约定</b>：
 * <ul>
 *   <li><b>取消</b>：JS 的 {@code typeof shouldCancel === 'function'} 守卫，Java 用
 *       {@code shouldCancel == null} 表达。所以 {@code args.cancelTruthy}（语料里传的是
 *       字符串 {@code 'yes'}）在 Java 侧就是 {@code null} ⇒ 两侧都「永不取消」，
 *       {@code cancelCalls} 都是 0；</li>
 *   <li><b>错误</b>：{@link VectorQaException} 对应 JS 的 {@code VectorQaError}，
 *       {@code name} 恒 {@code "Error"}、{@code Object.keys(err)} 恒
 *       {@code [code, statusCode]}（挂了抽检详情时多一个 {@code consistency}）；
 *       而 {@code embedAllNullRowThrowsTypeError} 那例 Node 抛的是 <b>JS 内建 TypeError}
 *       ⇒ Java 是 {@link NullPointerException}，按本仓口径只比「抛了没有 + {@code name} +
 *       own-enumerable 键集」，{@code string} / {@code message} 两个字段<b>两侧都剥掉再比}
 *       （见 {@link #assertEmbedCase}）；</li>
 *   <li><b>数字</b>：产物里的数字一律经 {@link #numToStr}（= JS 的 {@code String(number)}，
 *       红线 #7），入参里的向量字面量经 {@link VectorQaGolden#component}（{@code jsnum} 口径，
 *       保 {@code -0}）解回 double。</li>
 * </ul>
 */
@DisplayName("vector-qa E 段：embed.js 的分段向量化 / 断点续跑 / 维度校验 / 抽检（79 例 golden 对拍）")
class VectorQaEmbedTest {

    private static final String SECTION = "embed";

    /** E 段的用例数（与 {@link VectorQaGolden#CASE_COUNTS} 里的 {@code embed} 互为守卫）。 */
    private static final int CASE_COUNT = 79;

    @TempDir
    Path tempDir;

    // ── E0：导出面与常量（5 例）──

    @Test
    @DisplayName("E0 导出面：五个公开成员 + segFile 是包内私有 + VectorQaException 的形状")
    void exportSurfaceAndConstants() throws Exception {
        assertExportSurface();
        assertErrorShape();
        assertSegmentHashSeparators();
        assertSegmentHashCollisions();
        assertSegFilePadding();
        assertSegmentHashNullSemantics();
    }

    /**
     * <b>Java-only（不进 golden，2 条断言算 1 个方法）</b>：{@link VectorQaEmbed#segmentHash}
     * 的两个空值口径。
     *
     * <p>语料里拍不到它们——生成器的 {@code HASH_INPUTS} 全是真值，而 Node 侧真要传
     * {@code null} 进 {@code model} 或 {@code texts}，产物会带 {@code undefined}，
     * 直接撞上纪律 13 的 {@code assertNoUndefined}。所以这两条按本仓的 Java-only 口径钉住：
     * <ul>
     *   <li>{@code model} 为 {@code null} ⇒ JS 的 {@code model + '\u0000'} 把 {@code null}
     *       折成字面量 {@code "null"}（<b>不是</b> {@code "undefined"}），Java 的字符串拼接同形；</li>
     *   <li>{@code texts} 里有 {@code null} ⇒ {@code Array.prototype.join} 把 {@code null} /
     *       {@code undefined} 元素折成<b>空串</b>（{@code ['a', null].join('|')} 是 {@code "a|"}）。</li>
     * </ul>
     * 反向验证的 A03（把 {@code null} 兜成 {@code "undefined"}）与它的两个替代变异体都由这两条钉住。
     */
    private void assertSegmentHashNullSemantics() {
        assertThat(VectorQaEmbed.segmentHash(null, List.of()))
                .as("model 为 null 时按 JS 折成字面量 null")
                .isEqualTo(VectorQaEmbed.segmentHash("null", List.of()))
                .isNotEqualTo(VectorQaEmbed.segmentHash("undefined", List.of()));
        assertThat(VectorQaEmbed.segmentHash("m", java.util.Arrays.asList("a", null)))
                .as("texts 里的 null 按 Array.prototype.join 折成空串")
                .isEqualTo(VectorQaEmbed.segmentHash("m", List.of("a", "")))
                .isNotEqualTo(VectorQaEmbed.segmentHash("m", List.of("a")));
    }

    private void assertExportSurface() throws Exception {
        String name = "embedExportSurface";
        ObjectNode actual = Json.obj();
        String[] exported = {"SEGMENT_SIZE", "VectorQaError", "segmentHash", "embedAll", "embedQueries"};
        ArrayNode exportedNode = Json.arr();
        ArrayNode typesNode = Json.arr();
        for (String member : exported) {
            if (publicMember(member)) {
                exportedNode.add(member);
            }
            typesNode.add(jsTypeOf(member));
        }
        actual.set("exported", exportedNode);
        ArrayNode privateOnly = Json.arr();
        // Node 的 segFile 不在 module.exports 里；Java 用「不给 public」表达同一件事
        if (packagePrivateMember("segFile")) {
            privateOnly.add("segFile");
        }
        actual.set("privateOnly", privateOnly);
        Json.putNumber(actual, "exportCount", exportedNode.size());
        actual.set("exportTypes", typesNode);
        Json.putNumber(actual, "segmentSize", VectorQaEmbed.SEGMENT_SIZE);
        assertEmbedCase(name, actual);
    }

    private static boolean publicMember(String member) throws Exception {
        if ("VectorQaError".equals(member)) {
            return Modifier.isPublic(VectorQaException.class.getModifiers());
        }
        if ("SEGMENT_SIZE".equals(member)) {
            Field field = VectorQaEmbed.class.getField("SEGMENT_SIZE");
            return Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers());
        }
        Method method = VectorQaEmbed.class.getMethod(member, parameterTypesOf(member));
        return Modifier.isPublic(method.getModifiers());
    }

    private static boolean packagePrivateMember(String member) {
        for (Method method : VectorQaEmbed.class.getDeclaredMethods()) {
            if (method.getName().equals(member)) {
                int modifiers = method.getModifiers();
                return Modifier.isStatic(modifiers) && !Modifier.isPublic(modifiers)
                        && !Modifier.isPrivate(modifiers);
            }
        }
        return false;
    }

    private static Class<?>[] parameterTypesOf(String member) {
        return switch (member) {
            case "segmentHash" -> new Class<?>[]{String.class, List.class};
            case "embedAll" -> new Class<?>[]{VectorQaEmbed.Request.class};
            case "embedQueries" -> new Class<?>[]{VectorQaEmbed.QueryRequest.class};
            default -> new Class<?>[]{};
        };
    }

    /** JS 的 {@code typeof}：常量是 {@code number}，类与函数都是 {@code function}。 */
    private static String jsTypeOf(String member) {
        return "SEGMENT_SIZE".equals(member) ? "number" : "function";
    }

    private void assertErrorShape() {
        String name = "embedErrorShape";
        JsonNode args = VectorQaGolden.args(SECTION, name);
        ArrayNode actual = Json.arr();
        for (JsonNode spec : args.path("inputs")) {
            String code = spec.get(0).asText();
            String message = spec.get(1).asText();
            JsonNode statusSpec = spec.size() > 2 ? spec.get(2) : null;
            boolean explicitUndefined = statusSpec != null
                    && statusSpec.isTextual() && VectorQaGolden.UNDEF.equals(statusSpec.asText());
            VectorQaException error = statusSpec == null || explicitUndefined
                    ? new VectorQaException(code, message)
                    : new VectorQaException(code, message, statusSpec.asInt());
            VectorQaException withConsistency = new VectorQaException("C7", "m7",
                    VectorQaException.STATUS_SERVER);
            ObjectNode consistency = Json.obj();
            consistency.put("ok", false);
            withConsistency.withConsistency(consistency);

            ObjectNode entry = Json.obj();
            ArrayNode ownKeys = Json.arr();
            error.ownKeys().forEach(ownKeys::add);
            entry.set("ownKeys", ownKeys);
            entry.put("string", error.jsString());
            entry.put("name", error.jsName());
            entry.put("code", error.code());
            Json.putNumber(entry, "statusCode", error.statusCode());
            entry.put("message", error.getMessage());
            entry.put("isError", true);
            entry.put("isVectorQaError", true);
            entry.put("hasStack", error.getStackTrace() != null);
            ArrayNode withKeys = Json.arr();
            withConsistency.ownKeys().forEach(withKeys::add);
            entry.set("withConsistencyKeys", withKeys);
            // 生成器那侧整个产物过了 emNums ⇒ statusCode 也是字符串，这里同样过一遍
            actual.add(numToStr(entry));
        }
        assertEmbedCase(name, actual);
    }

    private void assertSegmentHashSeparators() {
        String name = "embedSegmentHashSeparators";
        JsonNode args = VectorQaGolden.args(SECTION, name);
        ArrayNode actual = Json.arr();
        for (JsonNode input : args.path("inputs")) {
            String hash = VectorQaEmbed.segmentHash(input.path("model").asText(),
                    textList(input.path("texts")));
            ObjectNode entry = Json.obj();
            entry.put("hash", hash);
            Json.putNumber(entry, "length", hash.length());
            actual.add(entry);
        }
        assertEmbedCase(name, actual);
    }

    private void assertSegmentHashCollisions() {
        String name = "embedSegmentHashCollidesAcrossSeparator";
        JsonNode args = VectorQaGolden.args(SECTION, name);
        List<JsonNode> pairs = new ArrayList<>();
        args.path("inputs").forEach(pairs::add);
        ObjectNode actual = Json.obj();
        actual.put("sohCollision", collides(pairs.get(0)));
        actual.put("nulCollision", collides(pairs.get(1)));
        actual.put("reflexive", collides(pairs.get(2)));
        assertEmbedCase(name, actual);
    }

    private static boolean collides(JsonNode pair) {
        return VectorQaEmbed.segmentHash(pair.path("a").path("model").asText(),
                textList(pair.path("a").path("texts")))
                .equals(VectorQaEmbed.segmentHash(pair.path("b").path("model").asText(),
                        textList(pair.path("b").path("texts"))));
    }

    private void assertSegFilePadding() {
        String name = "embedSegFilePadding";
        JsonNode args = VectorQaGolden.args(SECTION, name);
        String partialDir = args.path("partialDir").asText();
        ArrayNode actual = Json.arr();
        for (JsonNode raw : args.path("ks")) {
            long index = Long.parseLong(raw.asText());
            ObjectNode entry = Json.obj();
            entry.put("k", JsNumbers.toString((double) index));
            entry.put("name", VectorQaEmbed.segName(index));
            entry.put("joined", partialDir + "/" + VectorQaEmbed.segName(index));
            actual.add(entry);
        }
        assertEmbedCase(name, actual);
    }

    private static List<String> textList(JsonNode node) {
        List<String> texts = new ArrayList<>();
        node.forEach(item -> texts.add(item.asText()));
        return texts;
    }

    // ── 分组清单（五个分组 + E0 恰好铺满 79 例；@AfterAll 双向守卫）──

    /** E0：导出面与常量（{@link #exportSurfaceAndConstants()} 一个方法里五例连拍）。 */
    private static final List<String> GROUP_E0 = List.of(
            "embedExportSurface", "embedErrorShape", "embedSegmentHashSeparators",
            "embedSegmentHashCollidesAcrossSeparator", "embedSegFilePadding");

    /** E2：{@code embedAll} 正常路径。 */
    private static final List<String> GROUP_E2 = List.of(
            "embedAllSingleSegmentFresh", "embedAllSegmentationUsesSegmentSize",
            "embedAllProgressEventSequence", "embedAllWithoutProgressCallback",
            "embedAllEmptyTexts", "embedAllCreatesNestedPartialDir",
            "embedAllSegFileByteLayout", "embedAllMetaKeyOrder");

    /**
     * E3：断点续跑（1 命中 + <b>13</b> 种不命中 + 段基址 + 统计聚合 + 老文件兼容 + 连跑两趟）。
     *
     * <p>后 5 条（{@code …MissOnHashCase} 起）是反向验证补的语料，只加不改。
     */
    private static final List<String> GROUP_E3 = List.of(
            "embedAllResumeHitSkipsService",
            "embedAllResumeMissOnHash", "embedAllResumeMissOnModel",
            "embedAllResumeMissOnVectorsNotArray", "embedAllResumeMissOnVectorsLength",
            "embedAllResumeMissOnVectorsMissing", "embedAllResumeMissOnNullFile",
            "embedAllResumeMissOnArrayFile", "embedAllResumeMissOnCorruptFile",
            "embedAllResumeMissOnEmptyFile",
            "embedAllResumeMissOnHashCase", "embedAllResumeMissOnModelTypeCoercion",
            "embedAllResumeMissOnVectorsLonger", "embedAllResumeMissOnVectorsObjectSameSize",
            "embedAllResumeHitRowsCarrySegmentBase",
            "embedAllResumeAggregatesStatsAcrossSegments",
            "embedAllResumeToleratesMissingStatKeys",
            "embedAllSecondRunFullyResumed");

    /** E4：错误与取消（未启用 / 三个取消点 / 调用次数 / 取回失败 / 维度 / TypeError / 撑长）。 */
    private static final List<String> GROUP_E4 = List.of(
            "embedAllDisabledThrows",
            "embedAllCancelBeforeFirstSegment", "embedAllCancelAfterFetch",
            "embedAllCancelBeforeSecondSegment", "embedAllCancelCallSites",
            "embedAllCancelBeforeConsistency", "embedAllShouldCancelNonFunctionIsIgnored",
            "embedAllEmbedFailedOnEmptyVector", "embedAllEmbedFailedOnNonArrayVector",
            "embedAllEmbedFailedOnUndefinedVector", "embedAllEmbedFailedOnZeroLengthFirst",
            "embedAllEmbedFailedReportsThirdSegment",
            "embedAllDimMismatchAcrossRows", "embedAllDimMismatchInsertionOrder",
            "embedAllDimMismatchAgainstConfig", "embedAllNullRowThrowsTypeError",
            "embedAllExtraVectorsExtendRows");

    /** E5：缓存一致性抽检（末一条 {@code …RoundedIntegralInMessage} 是反向验证补的语料）。 */
    private static final List<String> GROUP_E5 = List.of(
            "embedConsistencySamplesFirstHitOnly", "embedConsistencyOkShape",
            "embedConsistencyNotOkThrows", "embedConsistencyRoundedIntegralInMessage",
            "embedConsistencyReasonAbsent", "embedConsistencyReasonNull",
            "embedConsistencyReasonEmpty", "embedConsistencyReasonZero",
            "embedConsistencyReasonFalse",
            "embedConsistencyOkTruthyString", "embedConsistencyOkFalsyZero",
            "embedConsistencyNullWithoutHits", "embedConsistencyCacheHitsWithoutHitIndexes",
            "embedConsistencyRoundedIsTemplateNumber");

    /** E6：{@code embedQueries}。 */
    private static final List<String> GROUP_E6 = List.of(
            "embedQueriesHappyPath", "embedQueriesDisabledThrows", "embedQueriesConfigDimGuard",
            "embedQueriesConfigDimGuardSkippedWhenModelEmpty",
            "embedQueriesConfigDimGuardSkippedWhenExpectedDimZero",
            "embedQueriesConfigDimGuardSkippedWhenExpectedDimUndefined",
            "embedQueriesConfigDimGuardSkippedWhenExpectedDimNull",
            "embedQueriesFixedSegmentSize", "embedQueriesRowDimGuard",
            "embedQueriesNonArrayVectorIsDimMismatch", "embedQueriesEmptyTexts",
            "embedQueriesCancelNeverReachesSecondCheck", "embedQueriesCancelFirstSegment",
            "embedQueriesShouldCancelNonFunctionIsIgnored", "embedQueriesStatsAccumulate",
            "embedQueriesWritesNothingToDisk", "embedQueriesMetaKeyOrder");

    /** 两条「产物太大 ⇒ 生成器折成占位串」的用例，Java 侧要补同样的投影。 */
    private static final String QUERIES_FIXED_SEGMENT = "embedQueriesFixedSegmentSize";
    private static final String QUERIES_STATS = "embedQueriesStatsAccumulate";
    private static final String SECOND_RUN = "embedAllSecondRunFullyResumed";

    @Test
    @DisplayName("E2 embedAll 正常路径：分段 / 进度事件序列 / meta 十键键序 / 断点文件字节（8 例）")
    void embedAllNormalPath() {
        for (String name : GROUP_E2) {
            assertEmbedCase(name, runEmbedAll(name, null));
        }
    }

    @Test
    @DisplayName("E3 断点续跑：五项连乘判据的 1 命中 + 13 种不命中 + 段基址 + 连跑两趟（18 例）")
    void embedAllResume() {
        for (String name : GROUP_E3) {
            if (SECOND_RUN.equals(name)) {
                assertEmbedCase(name, runTwiceInSameDir(name));
            } else {
                assertEmbedCase(name, runEmbedAll(name, null));
            }
        }
    }

    @Test
    @DisplayName("E4 错误与取消：三个取消点 + shouldCancel 调用次数 + 取回失败 + 维度守卫（17 例）")
    void embedAllErrorsAndCancellation() {
        for (String name : GROUP_E4) {
            assertEmbedCase(name, runEmbedAll(name, null));
        }
    }

    @Test
    @DisplayName("E5 缓存一致性抽检：只抽 hitRows[0]、只发一次、consistency 恒五键（14 例）")
    void embedConsistencySampling() {
        for (String name : GROUP_E5) {
            assertEmbedCase(name, runEmbedAll(name, null));
        }
    }

    @Test
    @DisplayName("E6 embedQueries：恒按 SEGMENT_SIZE 分段、两道维度守卫、不写盘、meta 四键（17 例）")
    void embedQueries() {
        for (String name : GROUP_E6) {
            if (QUERIES_FIXED_SEGMENT.equals(name) || QUERIES_STATS.equals(name)) {
                assertEmbedCase(name, runEmbedQueriesWithCallProjection(name));
            } else {
                assertEmbedCase(name, runEmbedQueries(name));
            }
        }
    }

    @AfterAll
    static void sectionIsPartitionedAndCovered() {
        List<String> grouped = new ArrayList<>(GROUP_E0);
        grouped.addAll(GROUP_E2);
        grouped.addAll(GROUP_E3);
        grouped.addAll(GROUP_E4);
        grouped.addAll(GROUP_E5);
        grouped.addAll(GROUP_E6);
        assertThat(grouped).as("五个分组不重不漏").hasSize(CASE_COUNT).doesNotHaveDuplicates();
        assertThat(grouped)
                .as("分组清单与 golden.%s 的键集一致", SECTION)
                .containsExactlyInAnyOrderElementsOf(VectorQaGolden.names(SECTION));
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    // ── 现场重建：只读 golden 的 args，不看生成器怎么跑的 ──

    /**
     * 跑一条 {@code embedAll} 并投影成 golden 的形状
     * {@code {outcome, calls, cancelCalls, progress, partial, dirNames}}。
     *
     * @param reuseDir 非 null 时复用它（「连跑两趟」那例），否则按用例名开一个新沙箱目录
     */
    private ObjectNode runEmbedAll(String name, Path reuseDir) {
        JsonNode args = VectorQaGolden.args(SECTION, name);
        Path dir = reuseDir != null ? reuseDir : caseDir(name);
        Path partialDir = resolveUnder(dir, args.path("partialDir").asText());
        seedPartial(partialDir, args.path("seed"));
        FakePort port = new FakePort(args);
        ArrayNode progress = Json.arr();
        AtomicInteger cancelCalls = new AtomicInteger();
        Consumer<ObjectNode> onProgress = args.path("onProgress").asBoolean(false)
                ? event -> {
                    ObjectNode entry = Json.obj();
                    entry.set("keys", VectorQaGolden.keyOrder(event));
                    entry.set("event", event.deepCopy());
                    progress.add(entry);
                }
                : null;
        VectorQaStore store = VectorQaGolden.store(dir);
        VectorQaEmbed embed = new VectorQaEmbed(store);
        VectorQaEmbed.Request request = new VectorQaEmbed.Request(textList(args.path("texts")),
                partialDir, port, segmentSizeOf(args), onProgress, cancelProbe(args, cancelCalls));

        ObjectNode projection = Json.obj();
        projection.set("outcome", attempt(() -> embed.embedAll(request)));
        projection.set("calls", port.calls);
        Json.putNumber(projection, "cancelCalls", cancelCalls.get());
        projection.set("progress", progress);
        projection.set("partial", dumpPartial(store, partialDir));
        projection.set("dirNames", VectorQaGolden.sortedListing(dir));
        return (ObjectNode) numToStr(projection);
    }

    /** 跑一条 {@code embedQueries}，投影 {@code {outcome, calls, cancelCalls, dirNames}}。 */
    private ObjectNode runEmbedQueries(String name) {
        JsonNode args = VectorQaGolden.args(SECTION, name);
        Path dir = caseDir(name);
        FakePort port = new FakePort(args);
        AtomicInteger cancelCalls = new AtomicInteger();
        VectorQaEmbed embed = new VectorQaEmbed(VectorQaGolden.store(dir));
        VectorQaEmbed.QueryRequest request = new VectorQaEmbed.QueryRequest(
                textList(args.path("texts")), port, revivedExpectedDim(args),
                cancelProbe(args, cancelCalls));

        ObjectNode projection = Json.obj();
        projection.set("outcome", attempt(() -> embed.embedQueries(request)));
        projection.set("calls", port.calls);
        Json.putNumber(projection, "cancelCalls", cancelCalls.get());
        projection.set("dirNames", VectorQaGolden.sortedListing(dir));
        return (ObjectNode) numToStr(projection);
    }

    /**
     * 两条大产物用例的额外投影：生成器把 {@code rows} / {@code rowIsNull} 折成占位串，
     * 另在**产物末尾**追加调用面的摘要（键序即 {@code emProjectQueries} 之后的赋值序）。
     */
    private ObjectNode runEmbedQueriesWithCallProjection(String name) {
        JsonNode args = VectorQaGolden.args(SECTION, name);
        ObjectNode projection = runEmbedQueries(name);
        ArrayNode embedCalls = Json.arr();
        for (JsonNode call : projection.path("calls")) {
            if ("embed".equals(call.path("op").asText())) {
                embedCalls.add(call);
            }
        }
        boolean withHead = QUERIES_FIXED_SEGMENT.equals(name);
        if (withHead) {
            projection.put("callCount", JsNumbers.toString((double) embedCalls.size()));
        }
        ArrayNode callSizes = Json.arr();
        embedCalls.forEach(call -> callSizes.add(JsNumbers.toString((double) call.path("texts").size())));
        projection.set("callSizes", callSizes);
        ObjectNode value = (ObjectNode) projection.path("outcome").path("value");
        if (withHead) {
            ArrayNode firstTexts = Json.arr();
            embedCalls.forEach(call -> firstTexts.add(call.path("texts").get(0).asText()));
            projection.set("callFirstTexts", firstTexts);
            ArrayNode rowsHead = Json.arr();
            rowsHead.add(value.path("rows").get(0));
            rowsHead.add(value.path("rows").get(1));
            projection.set("rowsHead", rowsHead);
            projection.put("rowsLength", value.path("rowsLength").asText());
        }
        int total = args.path("texts").size();
        value.put("rows", "<" + total + " 行省略>");
        value.put("rowIsNull", "<" + total + " 项省略>");
        return projection;
    }

    /** 「同一个断点目录连跑两趟」：产物是 {@code {first, second, sameRows, samePartial}}。 */
    private ObjectNode runTwiceInSameDir(String name) {
        Path dir = caseDir(name);
        ObjectNode first = runEmbedAll(name, dir);
        ObjectNode second = runEmbedAll(name, dir);
        ObjectNode projection = Json.obj();
        projection.set("first", first);
        projection.set("second", second);
        projection.put("sameRows", Json.write(first.path("outcome").path("value").path("rows"))
                .equals(Json.write(second.path("outcome").path("value").path("rows"))));
        projection.put("samePartial", Json.write(first.path("partial"))
                .equals(Json.write(second.path("partial"))));
        return projection;
    }

    /** {@code emAttempt}：成功给 {@code {threw:false,value}}，失败给 {@code {threw:true,error}}。 */
    private ObjectNode attempt(Supplier<VectorQaEmbed.Result> body) {
        ObjectNode outcome = Json.obj();
        try {
            VectorQaEmbed.Result result = body.get();
            outcome.put("threw", false);
            ObjectNode value = Json.obj();
            ArrayNode resultKeys = Json.arr();
            resultKeys.add("rows");
            resultKeys.add("meta");
            value.set("resultKeys", resultKeys);
            Json.putNumber(value, "rowsLength", result.rows().size());
            ArrayNode rows = Json.arr();
            ArrayNode rowIsNull = Json.arr();
            for (JsonNode row : result.rows()) {
                if (JsonValues.isArray(row)) {
                    ArrayNode vector = Json.arr();
                    row.forEach(item -> Json.putNumber(vector, JsonValues.jsNumber(item)));
                    rows.add(vector);
                } else {
                    rows.add(row == null ? NullNode.getInstance() : row);
                }
                rowIsNull.add(row == null || row.isNull());
            }
            value.set("rows", rows);
            value.set("rowIsNull", rowIsNull);
            value.set("metaKeys", VectorQaGolden.keyOrder(result.meta()));
            value.set("meta", result.meta());
            outcome.set("value", value);
        } catch (RuntimeException error) {
            outcome.put("threw", true);
            outcome.set("error", errorShape(error));
        }
        return outcome;
    }

    /** {@code emErr}：键序 {@code name/ownKeys/string/code/statusCode/message/consistency/isVectorQaError/isError}。 */
    private ObjectNode errorShape(Throwable error) {
        ObjectNode shape = Json.obj();
        VectorQaException domain = error instanceof VectorQaException cast ? cast : null;
        String message = error.getMessage() == null ? "" : error.getMessage();
        shape.put("name", jsNameOf(error));
        ArrayNode ownKeys = Json.arr();
        if (domain != null) {
            domain.ownKeys().forEach(ownKeys::add);
        }
        shape.set("ownKeys", ownKeys);
        shape.put("string", shape.path("name").asText() + (message.isEmpty() ? "" : ": " + message));
        if (domain != null) {
            shape.put("code", domain.code());
            Json.putNumber(shape, "statusCode", domain.statusCode());
        } else {
            shape.put("code", VectorQaGolden.UNDEF);
            shape.put("statusCode", VectorQaGolden.UNDEF);
        }
        shape.put("message", message);
        if (domain != null && domain.consistency() != null) {
            shape.set("consistency", domain.consistency());
        } else {
            shape.put("consistency", VectorQaGolden.UNDEF);
        }
        shape.put("isVectorQaError", domain != null);
        shape.put("isError", true);
        return shape;
    }

    /**
     * JS 的 {@code error.name}：{@code VectorQaError} 继承 {@code Error.prototype.name} ⇒
     * {@code "Error"}；而在 {@code null} 上取 {@code .length} 抛的是内建 {@code TypeError}。
     */
    private static String jsNameOf(Throwable error) {
        if (error instanceof VectorQaException domain) {
            return domain.jsName();
        }
        return error instanceof NullPointerException ? "TypeError" : "Error";
    }

    /** {@code emDump}：断点目录的文件名（排序）+ **原始字节** + 解析结果。 */
    private ObjectNode dumpPartial(VectorQaStore store, Path dir) {
        ObjectNode dump = Json.obj();
        if (!Files.exists(dir)) {
            dump.put("exists", false);
            dump.set("names", Json.arr());
            dump.set("files", Json.arr());
            return dump;
        }
        ArrayNode names = VectorQaGolden.sortedListing(dir);
        dump.put("exists", true);
        dump.set("names", names);
        ArrayNode files = Json.arr();
        for (JsonNode nameNode : names) {
            String fileName = nameNode.asText();
            Path file = dir.resolve(fileName);
            ObjectNode entry = Json.obj();
            entry.put("name", fileName);
            try {
                entry.put("raw", Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            if (fileName.endsWith(".json")) {
                JsonNode parsed = store.readJsonSafe(file);
                entry.set("parsed", parsed == null ? NullNode.getInstance() : numToStr(parsed));
            } else {
                entry.putNull("parsed");
            }
            files.add(entry);
        }
        dump.set("files", files);
        return dump;
    }

    /** {@code emSeed}：把 args 里的 {@code raw} **逐字节**落盘（坏 JSON 那几例要的正是这个）。 */
    private static void seedPartial(Path partialDir, JsonNode seed) {
        if (seed == null || !seed.isArray() || seed.isEmpty()) {
            return;
        }
        try {
            Files.createDirectories(partialDir);
            for (JsonNode item : seed) {
                Files.writeString(partialDir.resolve(item.path("name").asText()),
                        item.path("raw").asText(), StandardCharsets.UTF_8);
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 每条用例一个空沙箱目录（对应生成器的 {@code sandbox(label)}）。 */
    private Path caseDir(String name) {
        Path dir = tempDir.resolve(name);
        try {
            Files.createDirectories(dir);
            return dir;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code path.join(dir, ...spec.split('/'))}。 */
    private static Path resolveUnder(Path dir, String spec) {
        Path resolved = dir;
        for (String part : spec.split("/")) {
            if (!part.isEmpty()) {
                resolved = resolved.resolve(part);
            }
        }
        return resolved;
    }

    /** {@code args.segmentSize}：哨兵 {@code @undefined} → {@code null}（= 用 SEGMENT_SIZE）。 */
    private static Integer segmentSizeOf(JsonNode args) {
        JsonNode node = args.get("segmentSize");
        if (node == null || !node.isNumber()) {
            return null;
        }
        return (int) node.doubleValue();
    }

    /**
     * {@code args.expectedDim}：哨兵 {@code @undefined} → Java {@code null}；JSON 的 {@code null}
     * 原样留着（{@link VectorQaEmbed} 靠 {@code JsonNode} 承接这个三分）。
     */
    private static JsonNode revivedExpectedDim(JsonNode args) {
        JsonNode node = args.get("expectedDim");
        if (node == null || (node.isTextual() && VectorQaGolden.UNDEF.equals(node.asText()))) {
            return null;
        }
        return node;
    }

    /**
     * {@code emCancel}：{@code cancelTruthy}（传的是字符串）⇒ Java 侧就是 {@code null}
     * （JS 的 {@code typeof !== 'function'} 守卫），计数器恒 0；{@code cancelAt} 是
     * 「第几次调用起返回 true」的 1-based 序号。
     */
    private static BooleanSupplier cancelProbe(JsonNode args, AtomicInteger counter) {
        if (args.has("cancelTruthy")) {
            return null;
        }
        JsonNode at = args.get("cancelAt");
        if (at == null || !at.isNumber()) {
            return null;
        }
        int threshold = (int) at.doubleValue();
        return () -> counter.incrementAndGet() >= threshold;
    }

    // ── 假 embedding 服务（对应生成器的 emFake）──

    /**
     * 按 golden 的 {@code args} 重建的假服务：{@code status} 是缺省状态被 {@code args.status}
     * 覆盖后的结果（覆盖用 {@code set} ⇒ 与 JS 的 {@code Object.assign} 同样保住键序），
     * {@code batches} 是**按调用次序**的脚本，{@code verify} 是抽检的返回。
     *
     * <p>调用日志一并记进 {@link #calls}，于是「抽检只发一次」「断点命中不发请求」这类
     * **次数**契约也是可对拍的。
     */
    private static final class FakePort implements VectorQaEmbeddingPort {

        /** 生成器里的 {@code EM_STATUS}（键序即契约）。 */
        private static final String DEFAULT_MODEL = "qwen3-embedding-4b";

        private final ObjectNode status;
        private final JsonNode batches;
        private final ObjectNode verify;
        private final ArrayNode calls = Json.arr();

        FakePort(JsonNode args) {
            ObjectNode base = Json.obj();
            base.put("enabled", true);
            base.put("model", DEFAULT_MODEL);
            Json.putNumber(base, "dim", 3d);
            Json.putNumber(base, "cached", 7d);
            base.put("provider", "qwen");
            JsonNode overrides = args.get("status");
            if (overrides != null && overrides.isObject()) {
                overrides.fields().forEachRemaining(entry -> base.set(entry.getKey(), entry.getValue()));
            }
            this.status = base;
            this.batches = args.path("batches");
            this.verify = verifyOf(args.get("verify"));
        }

        /** {@code spec.verify === undefined ? EM_VERIFY_OK : spec.verify}（原样拷贝，键序不动）。 */
        private static ObjectNode verifyOf(JsonNode spec) {
            ObjectNode node = Json.obj();
            if (spec == null || !spec.isObject()) {
                node.put("ok", true);
                Json.putNumber(node, "similarity", 1d);
                Json.putNumber(node, "rounded", 1d);
                node.putNull("reason");
                return node;
            }
            spec.fields().forEachRemaining(entry -> node.set(entry.getKey(), entry.getValue()));
            return node;
        }

        @Override
        public ObjectNode embeddingStatus() {
            ObjectNode call = Json.obj();
            call.put("op", "status");
            calls.add(call);
            return status;
        }

        @Override
        public ArrayNode embedTexts(List<String> texts, String cache, ObjectNode stats) {
            int index = embedCallCount();
            ObjectNode call = Json.obj();
            call.put("op", "embed");
            Json.putNumber(call, "index", index);
            ArrayNode textsNode = Json.arr();
            texts.forEach(textsNode::add);
            call.set("texts", textsNode);
            call.put("cache", cache);
            ArrayNode optionKeys = Json.arr();
            optionKeys.add("cache");
            optionKeys.add("stats");
            call.set("optionKeys", optionKeys);
            call.put("statsType", stats == null ? "undefined" : "object");
            calls.add(call);

            JsonNode batch = index < batches.size() ? batches.get(index) : null;
            if (batch == null) {
                throw new IllegalStateException("fake: 第 " + (index + 1) + " 次 embedTexts 没有脚本");
            }
            if (stats != null) {
                // Object.assign(options.stats, { cacheHits, fetched, hitIndexes })
                Json.putNumber(stats, "cacheHits", truthyNumber(batch.get("cacheHits")));
                Json.putNumber(stats, "fetched", truthyNumber(batch.get("fetched")));
                JsonNode hitIndexes = batch.get("hitIndexes");
                stats.set("hitIndexes", JsonValues.truthy(hitIndexes) ? hitIndexes : Json.arr());
            }
            return reviveVectors(batch.get("vectors"));
        }

        @Override
        public ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector) {
            ObjectNode call = Json.obj();
            call.put("op", "verify");
            call.put("text", text == null ? VectorQaGolden.UNDEF : text);
            boolean isArray = JsonValues.isArray(expectedVector);
            call.put("vectorIsArray", isArray);
            if (isArray) {
                ArrayNode encoded = Json.arr();
                expectedVector.forEach(item -> encoded.add(JsNumbers.toString(JsonValues.jsNumber(item))));
                call.set("vector", encoded);
            } else {
                // JS 的 String(vector)：越界拿到的是 undefined，null 与 undefined 措辞不同
                call.put("vector", expectedVector == null ? "undefined" : JsonValues.jsString(expectedVector));
            }
            calls.add(call);
            return verify;
        }

        private int embedCallCount() {
            int count = 0;
            for (JsonNode call : calls) {
                if ("embed".equals(call.path("op").asText())) {
                    count++;
                }
            }
            return count;
        }

        /**
         * 把 args 里的向量字面量解回 double 数组：{@code inNums} 串走
         * {@link VectorQaGolden#component}（保 {@code -0} / {@code NaN}），哨兵
         * {@code @undefined} 与 JSON 的 {@code null} 在 Java 侧同形（都是 {@link NullNode}）。
         */
        private static ArrayNode reviveVectors(JsonNode vectors) {
            ArrayNode out = Json.arr();
            if (vectors == null || !vectors.isArray()) {
                return out;
            }
            for (JsonNode row : vectors) {
                if (row.isTextual() && VectorQaGolden.UNDEF.equals(row.asText())) {
                    out.add(NullNode.getInstance());
                } else if (row.isArray()) {
                    ArrayNode vector = Json.arr();
                    row.forEach(item -> Json.putNumber(vector, VectorQaGolden.component(item)));
                    out.add(vector);
                } else {
                    out.add(row);
                }
            }
            return out;
        }
    }

    /** {@code x || 0}（{@code emFake} 回填 stats 时的兜底）。 */
    private static double truthyNumber(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsNumber(value) : 0d;
    }

    // ── 编码与断言 ──

    /**
     * {@code emNums}：产物里的数字一律换成 JS 的 {@code String(number)}（红线 #7），
     * 深走、**保住键序**，字符串与布尔原样。
     */
    private static JsonNode numToStr(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return NullNode.getInstance();
        }
        if (value.isNumber()) {
            return TextNode.valueOf(JsNumbers.toString(value.doubleValue()));
        }
        if (value.isArray()) {
            ArrayNode out = Json.arr();
            value.forEach(item -> out.add(numToStr(item)));
            return out;
        }
        if (value.isObject()) {
            ObjectNode out = Json.obj();
            value.fields().forEachRemaining(entry -> out.set(entry.getKey(), numToStr(entry.getValue())));
            return out;
        }
        return value;
    }

    /**
     * JS 内建错误（{@code isVectorQaError: false}）的 {@code string} / {@code message} 两侧都剥掉：
     * 那两句是运行库措辞（V8 与 JVM 各说各话），本仓口径只比「抛了没有 + {@code name} +
     * own-enumerable 键集」。域内错误的文案<b>照样逐字比</b>。
     */
    private static void stripBuiltinErrorText(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return;
        }
        if (expected.isObject() && actual.isObject()) {
            if (expected.has("isVectorQaError") && !expected.path("isVectorQaError").asBoolean(false)) {
                ((ObjectNode) expected).remove("string");
                ((ObjectNode) expected).remove("message");
                ((ObjectNode) actual).remove("string");
                ((ObjectNode) actual).remove("message");
            }
            Iterator<String> keys = expected.fieldNames();
            while (keys.hasNext()) {
                String key = keys.next();
                stripBuiltinErrorText(expected.get(key), actual.get(key));
            }
            return;
        }
        if (expected.isArray() && actual.isArray() && expected.size() == actual.size()) {
            for (int index = 0; index < expected.size(); index++) {
                stripBuiltinErrorText(expected.get(index), actual.get(index));
            }
        }
    }

    /** 一条 E 段用例的逐字对拍（两侧都过同一个序列化器 ⇒ 归一是对称的）。 */
    private void assertEmbedCase(String name, JsonNode actual) {
        JsonNode expected = Json.read(VectorQaGolden.expected(SECTION, name));
        JsonNode actualNode = Json.read(Json.write(actual));
        stripBuiltinErrorText(expected, actualNode);
        assertThat(Json.write(actualNode))
                .as("golden.%s.%s：产物逐字对拍", SECTION, name)
                .isEqualTo(Json.write(expected));
        VectorQaGolden.markCovered(SECTION, name);
    }
}
