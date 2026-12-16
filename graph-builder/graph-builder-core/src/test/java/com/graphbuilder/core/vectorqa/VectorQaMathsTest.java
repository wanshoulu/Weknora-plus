package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.component;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.dataset;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.isNegativeZero;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.numStrings;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.outNum;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.quantiles;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.statsNode;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.strings;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.values;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * F2–F9 段：{@code maths} 的 42 例 —— {@code tools/vector-qa/checks.js} 的九个纯数值函数
 * 与两个常量。红线 #4–#9 全部落在这一个类里，逐条口径见 {@link VectorQaMaths} 的类注释。
 *
 * <p>五处「十进制直觉会算错、但必须照抄」的地方，每处都有一例专门钉住：
 * <ul>
 *   <li>{@code quantile([1..8], 0.05)} 是 {@code 1.3500000000000001} 而不是 {@code 1.35}
 *       ——{@code 7 * 0.05} 在 double 里就是 {@code 0.35000000000000003}，<b>不许抹平</b>；</li>
 *   <li>{@code round4(0.00015)} 是 {@code 0.0001} 而不是 {@code 0.0002}
 *       ——{@code 0.00015 * 10000} 是 {@code 1.4999999999999998}；</li>
 *   <li>{@code histogramIndex(-0.98)} 是 <b>1</b> 而不是 0——{@code (v + 1) / 0.02} 是
 *       {@code 1.0000000000000009}，而 {@code HIST_BIN = 0.02} 不是精确二进制数；</li>
 *   <li>近似直方图对单值 {@code 0.2} 给出的分位数是 {@code 0.19999999999999996}
 *       ——{@code at(q)} 返回的是<b>箱下沿</b> {@code b / 10000 - 1}，不是原值；</li>
 *   <li>{@code -0} 在<b>产物</b>里一律写成 {@code "0"}（{@code String(-0)}），
 *       但在<b>内部</b>保留符号位——所以 {@code round4NegativeZeroKeepsSignInternally}
 *       与 {@code describeValuesNegativeZeroSortsBeforePositiveZero} 都同时钉
 *       「串是 0」与「位模式是负零」两件事。</li>
 * </ul>
 *
 * <p>⚠ {@code cosineOfRows} / {@code makeFineHistogram} / {@code histogramIndex} 在 Node 侧是
 * <b>模块私有</b>的（{@code checksExportsSurface} 那例钉的就是这件事），生成器靠
 * 「复制文件 + 追加导出 + require 副本」拍到它们；Java 侧它们只能是 {@code public}
 * （没有模块私有这一层），约定是<b>只有 {@code VectorQaDataset} 与后续的
 * {@code VectorQaChecks} 调用</b>。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：API 形状（{@code Stats.toJson()}
 * 的数字类型与 {@code NaN} → {@code null}）、{@code HIST_BINS} 是算出来的、夹取对 NaN 透传、
 * {@code Arrays.sort} 与 TypedArray 全序逐条相同、{@code JsNumbers.round} 与 JDK
 * {@code Math.round} 的分歧、{@code describeValues} 不改入参。
 */
@DisplayName("vector-qa 数值核 F2–F9：cosine / quantile / describe / histogram / round4（42 例 + 8 个 Java-only 断言）")
class VectorQaMathsTest {

    private static final String SECTION = "maths";

    /** 本类负责的前缀：F2–F9 的 42 例（F1 的 {@code buildDataset*} 13 例归 {@code VectorQaDatasetTest}）。 */
    private static final String[] PREFIXES = {
            "cosine", "normalize", "quantile", "describe", "fineHistogram", "histogramIndex", "round4", "checks"};

    private static final int COVERED_COUNT = 42;

    private static final int JAVA_ONLY = 8;

    /** {@code recordQuantile} 那六例（入参已升序，两侧都<b>不</b>再排一次）。 */
    private static final List<String> QUANTILE_TABLES = List.of(
            "quantileEmptyReturnsNull", "quantileSingleElementEveryQIsThatElement",
            "quantileTwoElementInterpolation", "quantileExactIndexNeedsNoInterpolation",
            "quantileFloatPositionRounding", "quantileEndpoints");

    /** {@code describeSorted} 那三例「喂进去的不是升序 / 均值靠累加序」的用例。 */
    private static final List<String> DESCRIBE_SORTED_VALUES = List.of(
            "describeSortedDoesNotSortInput", "describeSortedMeanAccumulatesLeftToRight",
            "describeSortedNegativeZeroMinSerializesAsZero");

    /** {@code describeValues} 的三例（第四例 {@code describeValuesEmpty} 与 -0 那例单独写）。 */
    private static final List<String> DESCRIBE_VALUES_CASES = List.of(
            "describeValuesSortsNumericallyNotLexically", "describeValuesNaNGoesLast", "describeValuesEmpty");

    /** {@code recordFine} 那八例。 */
    private static final List<String> FINE_CASES = List.of(
            "fineHistogramEmptyDescribesWithoutApproximateKey", "fineHistogramDescribeMarksApproximate",
            "fineHistogramQuantileComesFromBinIndex", "fineHistogramAboveRangeValueDroppedFromBins",
            "fineHistogramBelowRangeValueDroppedFromBins", "fineHistogramMeanMinMaxTrackOutOfRangeValues",
            "fineHistogramBinIndexRoundsHalfUp", "fineHistogramDuplicateValuesAccumulateInOneBin");

    /** {@code module.exports} 里的条目：两格缩进 + 标识符 + 可选逗号。 */
    private static final Pattern EXPORT_ENTRY = Pattern.compile("(?m)^ {2}([A-Za-z_$][A-Za-z0-9_$]*),?$");

    /** 生成器 {@code checksExportsSurface} 里那两个写死的清单（顺序也照抄）。 */
    private static final List<String> PUBLIC_ONES = List.of("buildDataset", "cosineToRows", "normalizeVector",
            "quantile", "describeSorted", "describeValues", "round4");
    private static final List<String> PRIVATE_ONES = List.of("cosineOfRows", "makeFineHistogram", "histogramIndex");

    /** 分布统计量的八个键序（{@code DESCRIBE_KEYS}），{@code approximate} 排在最后且可有可无。 */
    private static final String DESCRIBE_KEYS_JSON =
            "[\"count\",\"min\",\"p5\",\"p10\",\"median\",\"p95\",\"max\",\"mean\"]";

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertPrefixCovered(SECTION, COVERED_COUNT, PREFIXES);
    }

    /** {@code args.q} → 外部查询向量（{@code inNums} 编码，{@code -0} / {@code NaN} 都能还原）。 */
    private static double[] query(JsonNode caseArgs) {
        JsonNode node = caseArgs.path("q");
        double[] out = new double[node.size()];
        for (int index = 0; index < out.length; index++) {
            out[index] = component(node.get(index));
        }
        return out;
    }

    /** 生成器的 {@code jsnum}：{@code -0} 写成 {@code "-0"}（产物那一侧才丢符号位）。 */
    private static String jsNum(double value) {
        return isNegativeZero(value) ? "-0" : JsNumbers.toString(value);
    }

    private static double[] toRows(VectorQaDataset ds, double[] q, int qOff) {
        double[] buffer = new double[ds.m()];
        VectorQaMaths.cosineToRows(ds, q, qOff, buffer);
        return buffer;
    }

    // ── F2 cosineToRows / cosineOfRows（红线 #4）──

    @Test
    @DisplayName("cosineToRows 写进调用方的缓冲区，并返回同一个引用（identical 为真）")
    void cosineToRowsWritesIntoCallerBuffer() {
        String name = "cosineToRowsWritesIntoCallerBuffer";
        VectorQaDataset ds = dataset(args(SECTION, name));
        double[] buffer = new double[ds.m()];
        double[] returned = VectorQaMaths.cosineToRows(ds, ds.u(), 0, buffer);
        ObjectNode out = Json.obj();
        out.put("identical", returned == buffer);
        out.set("out", numStrings(buffer));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("qOff 选中 U 里的第几行做查询向量（q 就是 ds.U 本身）")
    void cosineToRowsQueryOffsetSelectsRow() {
        String name = "cosineToRowsQueryOffsetSelectsRow";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("qOff", ds.dim());
        out.set("out", numStrings(toRows(ds, ds.u(), ds.dim())));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("外部查询向量不归一化 ⇒ 点积可远超 1，正好触发两个方向的夹取（红线 #4）")
    void cosineToRowsWithExternalQuery() {
        for (String name : List.of("cosineToRowsExternalQueryIsNotNormalized",
                "cosineToRowsClampsAboveOne", "cosineToRowsClampsBelowMinusOne")) {
            JsonNode caseArgs = args(SECTION, name);
            VectorQaDataset ds = dataset(caseArgs);
            double[] buffer = toRows(ds, query(caseArgs), caseArgs.path("qOff").asInt(0));
            ObjectNode out = Json.obj();
            if (name.endsWith("IsNotNormalized")) {
                out.set("out", numStrings(buffer));
            } else {
                out.put("clamped", JsNumbers.toString(buffer[1]));
                out.put("unclamped", JsNumbers.toString(buffer[0]));
            }
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("cosineOfRows：自点积不四舍五入也不向上夹、对称、共用行恒为 1")
    void cosineOfRows() {
        String self = "cosineOfRowsSelfIsExactlyOne";
        VectorQaDataset selfDs = dataset(args(SECTION, self));
        ObjectNode selfOut = Json.obj();
        selfOut.put("self0", JsNumbers.toString(VectorQaMaths.cosineOfRows(selfDs, 0, 0)));
        selfOut.put("self1", JsNumbers.toString(VectorQaMaths.cosineOfRows(selfDs, 1, 1)));
        assertCase(SECTION, self, selfOut);

        String symmetric = "cosineOfRowsSymmetricAndMatchesCosineToRows";
        VectorQaDataset pairDs = dataset(args(SECTION, symmetric));
        ObjectNode pairOut = Json.obj();
        pairOut.put("r0r1", JsNumbers.toString(VectorQaMaths.cosineOfRows(pairDs, 0, 1)));
        pairOut.put("r1r0", JsNumbers.toString(VectorQaMaths.cosineOfRows(pairDs, 1, 0)));
        pairOut.put("viaToRows", JsNumbers.toString(toRows(pairDs, pairDs.u(), 0)[1]));
        assertCase(SECTION, symmetric, pairOut);

        String shared = "cosineOfRowsSharedRowIsExactlyOne";
        VectorQaDataset sharedDs = dataset(args(SECTION, shared));
        ObjectNode sharedOut = Json.obj();
        ArrayNode itemRows = Json.arr();
        sharedDs.items().forEach(item -> itemRows.add(item.row()));
        sharedOut.set("itemRows", itemRows);
        sharedOut.put("cosine", JsNumbers.toString(VectorQaMaths.cosineOfRows(sharedDs,
                sharedDs.items().get(0).row(), sharedDs.items().get(1).row())));
        assertCase(SECTION, shared, sharedOut);
    }

    // ── F3 normalizeVector ──

    @Test
    @DisplayName("normalizeVector：TypedArray 与普通数组同一条路，-0 内部保号、产物写 \"0\"")
    void normalizeVector() {
        for (String name : List.of("normalizeVectorFromFloat64Array", "normalizeVectorFromPlainArray")) {
            ObjectNode out = Json.obj();
            out.set("out", numStrings(VectorQaMaths.normalizeVector(values(args(SECTION, name)))));
            assertCase(SECTION, name, out);
        }
        String signed = "normalizeVectorNegativeZeroStaysNegativeZero";
        double[] unit = VectorQaMaths.normalizeVector(values(args(SECTION, signed)));
        ObjectNode out = Json.obj();
        out.set("out", numStrings(unit));
        out.put("firstIsNegativeZero", isNegativeZero(unit[0]));
        assertCase(SECTION, signed, out);
    }

    @Test
    @DisplayName("normalizeVector：全零与含 NaN 都抛，文案**不带**文本（与 buildDataset 那条不同）")
    void normalizeVectorThrows() {
        for (String name : List.of("normalizeVectorZeroNormThrows", "normalizeVectorNaNNormThrows")) {
            double[] input = values(args(SECTION, name));
            assertThrows(SECTION, name, () -> VectorQaMaths.normalizeVector(input));
        }
    }

    // ── F4 quantile（红线 #5）──

    @Test
    @DisplayName("quantile 六张表：空集恒 null、单元素与 q 无关、整数位置不插值、pos 的浮点误差不抹平")
    void quantileTables() {
        for (String name : QUANTILE_TABLES) {
            JsonNode caseArgs = args(SECTION, name);
            double[] sorted = values(caseArgs);
            ArrayNode out = Json.arr();
            for (double q : quantiles(caseArgs)) {
                ArrayNode pair = Json.arr();
                pair.add(Json.jsNumber(q));
                pair.add(outNum(VectorQaMaths.quantile(sorted, q)));
                out.add(pair);
            }
            assertCase(SECTION, name, out);
        }
    }

    @Test
    @DisplayName("quantile 不排序：名字里的 sorted 是前置条件不是承诺，喂未排序数组就按位置取")
    void quantileDoesNotSortItsInput() {
        String name = "quantileDoesNotSortItsInput";
        JsonNode caseArgs = args(SECTION, name);
        ObjectNode out = Json.obj();
        out.put("median", JsNumbers.toString(
                VectorQaMaths.quantile(values(caseArgs), quantiles(caseArgs).get(0))));
        assertCase(SECTION, name, out);
    }

    // ── F5 describeSorted / describeValues（红线 #6）──

    @Test
    @DisplayName("describeSorted 的空集形状：count 是 0（数字）而其余七项是 null，且没有 approximate 键")
    void describeSortedShape() {
        String empty = "describeSortedEmptyHasCountZeroAndNulls";
        VectorQaMaths.Stats stats = VectorQaMaths.describeSorted(values(args(SECTION, empty)));
        ObjectNode out = Json.obj();
        out.set("keys", keyOrder(stats.toJson()));
        out.set("stats", statsNode(stats));
        assertCase(SECTION, empty, out);

        String keyOrder = "describeSortedKeyOrder";
        ObjectNode keysOnly = Json.obj();
        keysOnly.set("keys", keyOrder(VectorQaMaths.describeSorted(values(args(SECTION, keyOrder))).toJson()));
        assertCase(SECTION, keyOrder, keysOnly);
    }

    @Test
    @DisplayName("describeSorted 不排序、均值靠从左到右累加、min 的 -0 序列化成 0")
    void describeSortedOnGivenOrder() {
        for (String name : DESCRIBE_SORTED_VALUES) {
            assertCase(SECTION, name, statsNode(VectorQaMaths.describeSorted(values(args(SECTION, name)))));
        }
    }

    @Test
    @DisplayName("describeValues：数值序而非字典序、NaN 排最后、空集与 describeSorted 同形")
    void describeValues() {
        for (String name : DESCRIBE_VALUES_CASES) {
            assertCase(SECTION, name, statsNode(VectorQaMaths.describeValues(values(args(SECTION, name)))));
        }
    }

    @Test
    @DisplayName("TypedArray 的 SortCompare 显式规定 -0 排在 +0 之前 ⇒ 与 Arrays.sort(double[]) 同口径")
    void describeValuesNegativeZeroSortsBeforePositiveZero() {
        String name = "describeValuesNegativeZeroSortsBeforePositiveZero";
        double[] input = values(args(SECTION, name));
        double[] sorted = input.clone();
        Arrays.sort(sorted);
        ObjectNode out = Json.obj();
        out.set("sorted", numStrings(sorted));
        ArrayNode flags = Json.arr();
        for (double value : sorted) {
            flags.add(isNegativeZero(value));
        }
        out.set("negativeZeroFlags", flags);
        out.set("stats", statsNode(VectorQaMaths.describeValues(input)));
        assertCase(SECTION, name, out);
    }

    // ── F6 makeFineHistogram（私有；红线 #8 的近似分支）──

    @Test
    @DisplayName("近似直方图八例：越界箱号被静默丢弃、at(q) 返回箱下沿、空集那一支没有 approximate 键")
    void fineHistogram() {
        for (String name : FINE_CASES) {
            VectorQaMaths.FineHistogram histogram = VectorQaMaths.makeFineHistogram();
            for (double value : values(args(SECTION, name))) {
                histogram.add(value);
            }
            assertCase(SECTION, name, statsNode(histogram.describe()));
        }
    }

    // ── F7 histogramIndex（私有；红线 #9）──

    @Test
    @DisplayName("分布图箱号表：夹到 [0, HIST_BINS - 1]，-0.98 落在 1（0.02 不是精确二进制数），NaN 一路传成 NaN")
    void histogramIndexBinTable() {
        String name = "histogramIndexBinTable";
        JsonNode caseArgs = args(SECTION, name);
        assertThat(caseArgs.path("histBin").asText())
                .as("args 里记的 HIST_BIN 应与 Java 侧同一个值").isEqualTo(JsNumbers.toString(VectorQaMaths.HIST_BIN));
        assertThat(caseArgs.path("bins").asInt()).isEqualTo(VectorQaMaths.HIST_BINS);
        ArrayNode out = Json.arr();
        for (JsonNode item : caseArgs.path("values")) {
            double value = component(item);
            ArrayNode pair = Json.arr();
            pair.add(jsNum(value));
            pair.add(JsNumbers.toString(VectorQaMaths.histogramIndex(value)));
            out.add(pair);
        }
        assertCase(SECTION, name, out);
    }

    // ── F8 round4（红线 #7）──

    @Test
    @DisplayName("round4 十七行表：null/undefined 原样 null、0.00015 → 0.0001、NaN 与 ±Infinity 透传、1e21 走 JS 字面量")
    void round4Table() {
        String name = "round4Table";
        ArrayNode out = Json.arr();
        for (JsonNode item : args(SECTION, name).path("values")) {
            Double value = null;
            JsonNode input;
            if (item.isNull()) {
                input = NullNode.getInstance();
            } else if (item.isTextual() && "undefined".equals(item.asText())) {
                input = item;
            } else {
                value = component(item);
                input = item.isTextual() ? item : TextNode.valueOf(jsNum(value));
            }
            ArrayNode pair = Json.arr();
            pair.add(input);
            pair.add(outNum(VectorQaMaths.round4(value)));
            out.add(pair);
        }
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("round4(-0) 与 round4(-0.00005) 内部都保留符号位，产物里都写成 \"0\"")
    void round4NegativeZeroKeepsSignInternally() {
        String name = "round4NegativeZeroKeepsSignInternally";
        double[] input = values(args(SECTION, name));
        Double ofNegativeZero = VectorQaMaths.round4(input[0]);
        Double ofTinyNegative = VectorQaMaths.round4(input[1]);
        ObjectNode out = Json.obj();
        out.put("ofNegativeZero", JsNumbers.toString(ofNegativeZero));
        out.put("ofNegativeZeroIsNegative", isNegativeZero(ofNegativeZero));
        out.put("ofTinyNegative", JsNumbers.toString(ofTinyNegative));
        out.put("ofTinyNegativeIsNegative", isNegativeZero(ofTinyNegative));
        assertCase(SECTION, name, out);
    }

    // ── F9 常量与导出面 ──

    @Test
    @DisplayName("两个常量 + 派生量：EXACT_PAIR_LIMIT / HIST_BIN / HIST_BINS / FINE_BINS / 0 的箱号")
    void checksConstants() {
        String name = "checksConstants";
        args(SECTION, name);
        ObjectNode out = Json.obj();
        out.put("exactPairLimit", VectorQaMaths.EXACT_PAIR_LIMIT);
        out.put("histBin", JsNumbers.toString(VectorQaMaths.HIST_BIN));
        out.put("histBins", VectorQaMaths.HIST_BINS);
        out.put("fineBins", VectorQaMaths.FINE_BINS);
        out.put("fineBinIndexOfZero", (int) JsNumbers.round((0.0d + 1) * VectorQaMaths.FINE_SCALE));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("导出面：32 个公开导出（清单从机械抽取串里解析），三个私有函数不在其中")
    void checksExportsSurface() {
        String name = "checksExportsSurface";
        args(SECTION, name);
        List<String> keys = exportNames();
        ObjectNode out = Json.obj();
        out.put("count", keys.size());
        out.set("keys", strings(keys));
        out.set("publicOnes", strings(filterByMembership(PUBLIC_ONES, keys, true)));
        out.set("privateOnes", strings(filterByMembership(PRIVATE_ONES, keys, false)));
        assertCase(SECTION, name, out);
    }

    /** 从 {@code CHECKS_EXPORTS_SOURCE} 解析出导出名（Node 一改导出面，这里跟着变）。 */
    private static List<String> exportNames() {
        List<String> keys = new ArrayList<>();
        Matcher matcher = EXPORT_ENTRY.matcher(VectorQaGolden.CHECKS_EXPORTS_SOURCE);
        while (matcher.find()) {
            keys.add(matcher.group(1));
        }
        return keys;
    }

    /** {@code candidates.filter((n) => keys.includes(n) === shouldBeMember)}，保 candidates 的序。 */
    private static List<String> filterByMembership(List<String> candidates, List<String> keys, boolean shouldBeMember) {
        List<String> out = new ArrayList<>();
        for (String candidate : candidates) {
            if (keys.contains(candidate) == shouldBeMember) {
                out.add(candidate);
            }
        }
        return out;
    }

    // ── Java-only 断言（Node 那边没有对应物）──

    @Test
    @DisplayName("Java-only：Stats.toJson() 是 API 形状——数字而非串、NaN/Infinity 折成 null、-0.0 写 0、键序与对拍形状一致")
    void javaOnlyStatsToJsonIsApiShape() {
        VectorQaMaths.Stats exact = VectorQaMaths.describeSorted(new double[]{-0.0d, 1.0d, 2.0d});
        assertThat(Json.write(keyOrder(exact.toJson()))).isEqualTo(DESCRIBE_KEYS_JSON);
        assertThat(Json.write(exact.toJson()))
                .as("min 的 -0.0 写成 0；p95 = 1 + (2 - 1) * (1.9 - 1) 恰好是可最短表示的 1.9")
                .isEqualTo("{\"count\":3,\"min\":0,\"p5\":0.1,\"p10\":0.2,\"median\":1,"
                        + "\"p95\":1.9,\"max\":2,\"mean\":1}");
        assertThat(exact.toJson().path("min").isNumber()).isTrue();
        assertThat(exact.approximate()).isNull();

        VectorQaMaths.FineHistogram histogram = VectorQaMaths.makeFineHistogram();
        histogram.add(Double.NaN);
        VectorQaMaths.Stats withNaN = histogram.describe();
        assertThat(withNaN.toJson().path("mean").isNull()).as("NaN → null（JSON 装不下）").isTrue();
        assertThat(Json.write(keyOrder(withNaN.toJson())))
                .isEqualTo("[\"count\",\"min\",\"p5\",\"p10\",\"median\",\"p95\",\"max\",\"mean\",\"approximate\"]");
        assertThat(withNaN.toJson().path("approximate").asBoolean()).isTrue();
        assertThat(VectorQaMaths.Stats.empty().count()).isZero();
    }

    @Test
    @DisplayName("Java-only：HIST_BINS 是由 HIST_BIN 算出来的（0.02 不是精确二进制数），箱号恒夹在 [0, 99]")
    void javaOnlyHistBinsIsDerived() {
        assertThat(VectorQaMaths.HIST_BINS).isEqualTo((int) JsNumbers.round(2.0d / VectorQaMaths.HIST_BIN));
        assertThat(VectorQaMaths.HIST_BINS).isEqualTo(100);
        for (double value : new double[]{-1.0e9d, 1.0e9d, -1.0d, 1.0d}) {
            double bin = VectorQaMaths.histogramIndex(value);
            assertThat(bin).isBetween(0.0d, (double) VectorQaMaths.HIST_BINS - 1);
        }
    }

    @Test
    @DisplayName("Java-only：夹取对 NaN 透传（两个比较都为假），既不折成 1 也不折成 -1 或 0")
    void javaOnlyClampPassesNaNThrough() {
        VectorQaDataset ds = dataset(args(SECTION, "cosineToRowsWritesIntoCallerBuffer"));
        double[] q = new double[ds.dim()];
        Arrays.fill(q, Double.NaN);
        double[] buffer = toRows(ds, q, 0);
        assertThat(Double.isNaN(buffer[0])).isTrue();
        assertThat(JsNumbers.toString(buffer[0])).isEqualTo("NaN");
    }

    @Test
    @DisplayName("Java-only：Arrays.sort(double[]) 的全序与 Float64Array.prototype.sort 逐条相同（-0 在 +0 前、NaN 最后）")
    void javaOnlyArraysSortMatchesTypedArrayOrder() {
        double[] mixed = {Double.NaN, 0.0d, 1.5d, -0.0d, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, -1.5d, Double.NaN};
        Arrays.sort(mixed);
        assertThat(mixed[0]).isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(mixed[1]).isEqualTo(-1.5d);
        assertThat(isNegativeZero(mixed[2])).as("-0.0 排在 +0.0 之前").isTrue();
        assertThat(mixed[3]).isZero();
        assertThat(isNegativeZero(mixed[3])).isFalse();
        assertThat(mixed[4]).isEqualTo(1.5d);
        assertThat(mixed[5]).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(Double.isNaN(mixed[6])).isTrue();
        assertThat(Double.isNaN(mixed[7])).isTrue();
    }

    @Test
    @DisplayName("Java-only：JsNumbers.round 与 JDK Math.round 在 NaN / Infinity / -0.5 上分歧（round4 必须走前者）")
    void javaOnlyJsRoundDiffersFromJdkRound() {
        assertThat(Double.isNaN(JsNumbers.round(Double.NaN))).isTrue();
        assertThat(Math.round(Double.NaN)).as("JDK 把 NaN 折成 0 ⇒ 不能用").isZero();
        assertThat(JsNumbers.round(Double.POSITIVE_INFINITY)).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(Math.round(Double.POSITIVE_INFINITY)).isEqualTo(Long.MAX_VALUE);
        assertThat(isNegativeZero(JsNumbers.round(-0.5d))).isTrue();
        assertThat(JsNumbers.round(0.5d)).isEqualTo(1.0d);
        assertThat(JsNumbers.round(-0.6d)).isEqualTo(-1.0d);
    }

    @Test
    @DisplayName("Java-only：round4 的 null 透传与「近似直方图箱号是半数向 +∞」两条边界")
    void javaOnlyRound4NullAndHalfUpBins() {
        assertThat(VectorQaMaths.round4(null)).isNull();
        assertThat(VectorQaMaths.round4(0.0d)).isZero();
        assertThat(isNegativeZero(VectorQaMaths.round4(-0.0d))).as("-0 的符号位在内部保留").isTrue();
        assertThat(JsNumbers.round((0.12345d + 1) * VectorQaMaths.FINE_SCALE)).isEqualTo(11235.0d);
        assertThat(JsNumbers.round((-0.12345d + 1) * VectorQaMaths.FINE_SCALE)).isEqualTo(8766.0d);
        assertThat(Math.round(11234.5d)).as("JDK 在正数上同为半数向 +∞，分歧只在非有限值").isEqualTo(11235L);
    }

    @Test
    @DisplayName("Java-only：describeValues 克隆后排序，不改调用方的数组；describeSorted 同样不改")
    void javaOnlyDescribeDoesNotMutateInput() {
        double[] input = {10.0d, 9.0d, 2.0d, 1.0d};
        VectorQaMaths.describeValues(input);
        assertThat(input).containsExactly(10.0d, 9.0d, 2.0d, 1.0d);
        VectorQaMaths.describeSorted(input);
        assertThat(input).containsExactly(10.0d, 9.0d, 2.0d, 1.0d);
    }

    @Test
    @DisplayName("Java-only：cosineToRows 不重新分配缓冲区、长度与 ds.m() 一致，且 q 可以就是 ds.u()")
    void javaOnlyCosineToRowsReusesBuffer() {
        VectorQaDataset ds = dataset(args(SECTION, "cosineToRowsWritesIntoCallerBuffer"));
        double[] buffer = new double[ds.m()];
        Arrays.fill(buffer, 123.0d);
        double[] returned = VectorQaMaths.cosineToRows(ds, ds.u(), 0, buffer);
        assertThat(returned).isSameAs(buffer).hasSize(ds.m());
        assertThat(buffer[0]).isEqualTo(VectorQaMaths.cosineOfRows(ds, 0, 0));
    }
}
