package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.jsNum;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.revivedArg;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.runParamsConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G0-② 段：{@code runparams} 的 56 例 —— {@code tools/vector-qa/checks.js} 的
 * {@code normalizeRunParams}（50 例）与 {@code splittableColumns}（5 例）。
 * 逐条口径见 {@link VectorQaRunParams} 的类注释。
 *
 * <p>{@code normalizeRunParams} 是「前端表单 → 运行参数」的唯一收口，所以这一段钉的
 * 全是<b>契约面</b>而不是算法：15 个键的<b>顺序</b>、每个键的<b>默认值</b>、
 * 五条<b>中文错误文案</b>与它们的<b>先后</b>。四处最容易被「顺手修正」的地方：
 * <ul>
 *   <li>{@code intIn} 与 {@code numIn} 对空值的处理<b>相反</b>——前者直接 {@code Number(v)}
 *       （{@code null} / {@code ''} 都是 <b>0</b>、{@code true} 是 <b>1</b>，真的参与范围判断），
 *       后者先把这三种折成 <b>NaN</b> ⇒ 恒回落默认值；</li>
 *   <li>越界是「<b>回落默认值</b>」不是「夹取到边界」，而 {@code minQueries} 的默认值
 *       <b>本身就是 {@code null}</b> ⇒ 传 {@code 1001} 会静默变成「不设下限」，用户收不到提示；</li>
 *   <li>{@code pick} 是 {@code columns.filter((c) => v.includes(c))} ⇒ 产物顺序恒为
 *       <b>配置里的字段顺序</b>，与前端勾选顺序无关（红线 #18）；非数组回<b>默认值</b>而不是空表；</li>
 *   <li>{@code excludeNonIntent = !!config.intentColumn && p.excludeNonIntent !== false}：
 *       没有意图列时<b>恒 false</b>（显式传 {@code true} 也没用），而 {@code !==} 是严格比较
 *       ⇒ {@code 0 !== false} 为<b>真</b>，传 {@code 0} 照样<b>开启</b>。</li>
 * </ul>
 *
 * <p>⚠ 入参里的 {@code -0} 走 {@link VectorQaGolden#NEG_ZERO} 哨兵：{@code numIn} 会
 * <b>原样返回 {@code -0}</b>（{@code -0 >= 0 && -0 <= 50} 为真），而 {@code JSON.stringify(-0)}
 * 是 {@code "0"} ⇒ 不记符号位这一例在 Java 侧压根复现不出来。
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：{@code Result.toJson()} /
 * {@code RunParams.toJson()} 的 API 形状（数字而非串、{@code -0.0} 写 {@code 0}、
 * {@code minQueries} 的 {@code null} 保持 {@code null}）、{@code PARAM_KEYS} 与
 * {@code toJson()} 的键序逐条相同、五条错误文案常量与产物里的串一致、
 * {@code splittableColumns} 的顺序恒为字段序、以及入参对象不被改动。
 */
@DisplayName("vector-qa 运行参数 G0-②：normalizeRunParams / splittableColumns（56 例 + 5 个 Java-only 断言）")
class VectorQaRunParamsTest {

    private static final String SECTION = "runparams";

    private static final int JAVA_ONLY = 5;

    /** {@code splittableColumns} 唯一一条 result 用例（另外四条钉「config 形状不对时抛」）。 */
    private static final String SPLITTABLE_OK = "splittableColumnsDefault";

    /** {@code splittableColumns} 的四条 throws 用例：Node 那边 {@code config.fields} 是 undefined ⇒ TypeError。 */
    private static final List<String> SPLITTABLE_THROWS = List.of(
            "splittableColumnsNone", "splittableColumnsEmptySeparators",
            "splittableColumnsMissingSeparators", "splittableColumnsKeepsFieldOrder");

    /** {@code normalizeRunParams} 的 51 条 result 用例。 */
    private static final List<String> NORMALIZE_CASES = List.of(
            "normalizeRunParamsDefaults", "normalizeRunParamsNullRaw", "normalizeRunParamsUndefinedRaw",
            "normalizeRunParamsStringRaw", "normalizeRunParamsNumberRaw", "normalizeRunParamsArrayRaw",
            "normalizeRunParamsParamKeyOrder", "normalizeRunParamsAggregateValid",
            "normalizeRunParamsAggregateTopkMean", "normalizeRunParamsAggregateInvalid",
            "normalizeRunParamsAggregateNonString", "normalizeRunParamsIntBoundaries",
            "normalizeRunParamsIntOutOfHighRange", "normalizeRunParamsIntOutOfLowRange",
            "normalizeRunParamsIntNonInteger", "normalizeRunParamsIntFromNull",
            "normalizeRunParamsIntFromBoolean", "normalizeRunParamsMinQueriesNullish",
            "normalizeRunParamsMinQueriesEmptyString", "normalizeRunParamsMinQueriesValue",
            "normalizeRunParamsMinQueriesOutOfRange", "normalizeRunParamsNumBoundaries",
            "normalizeRunParamsNumOutOfRange", "normalizeRunParamsNumNullBecomesDefault",
            "normalizeRunParamsNumFraction", "normalizeRunParamsNumNegativeZero",
            "normalizeRunParamsNumStringNumeric", "normalizeRunParamsNumStringGarbage",
            "normalizeRunParamsPickDefaults", "normalizeRunParamsPickFiltersByConfigOrder",
            "normalizeRunParamsPickNonArray", "normalizeRunParamsPickEmptyArray",
            "normalizeRunParamsQueryFieldsUnsplittable",
            "normalizeRunParamsQueryFieldsUnsplittableTwoColumns",
            "normalizeRunParamsUseEquivalenceCoercion",
            "normalizeRunParamsUseEquivalenceFalse", "normalizeRunParamsExcludeNonIntentNoIntentColumn",
            "normalizeRunParamsExcludeNonIntentDefault", "normalizeRunParamsExcludeNonIntentExplicitFalse",
            "normalizeRunParamsExcludeNonIntentExplicitTrue", "normalizeRunParamsExcludeNonIntentZero",
            "normalizeRunParamsErrorNoLibraryFields", "normalizeRunParamsErrorNoSplittable",
            "normalizeRunParamsErrorNoQueryFields", "normalizeRunParamsErrorGapOrder",
            "normalizeRunParamsErrorGapEqual", "normalizeRunParamsErrorOrderAllFour",
            "normalizeRunParamsEvaluateTypeEarlyReturn", "normalizeRunParamsEvaluateTypeNoLibraryError",
            "normalizeRunParamsUnknownTypeIsCheck", "normalizeRunParamsNoFieldsAtAll");

    /** 四字段缺省配置（与生成器的 {@code RP_FIELDS} 逐字对应），Java-only 断言用。 */
    private static final String DEFAULT_CONFIG_JSON = "{\"fields\":["
            + "{\"column\":\"标准问\",\"kind\":\"query\",\"separators\":[\"；\",\"\\n\"],\"inLibrary\":true,\"asQuery\":true},"
            + "{\"column\":\"相似问\",\"kind\":\"query\",\"separators\":[\"；\"],\"inLibrary\":true,\"asQuery\":true},"
            + "{\"column\":\"答案\",\"kind\":\"answer\",\"separators\":[],\"inLibrary\":true,\"asQuery\":false},"
            + "{\"column\":\"备注\",\"kind\":\"note\",\"separators\":[],\"inLibrary\":false,\"asQuery\":false}],"
            + "\"intentColumn\":\"\"}";

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    /**
     * 产物编码：{@code {paramKeys, params, errors}}，其中 {@code paramKeys} 是
     * {@code Object.keys(result.params)}（= Node 对象字面量的顺序），
     * {@code params} 里的<b>数字一律走 {@code jsnum} 串</b>（保 {@code -0}），
     * {@code minQueries} 的 {@code null} 保持 {@code null}。
     */
    private static ObjectNode encode(VectorQaRunParams.Result result) {
        ObjectNode params = paramsJsNum(result.params());
        ObjectNode out = Json.obj();
        out.set("paramKeys", keyOrder(params));
        out.set("params", params);
        ArrayNode errors = out.putArray("errors");
        result.errors().forEach(errors::add);
        return out;
    }

    private static ObjectNode paramsJsNum(VectorQaRunParams.RunParams params) {
        ObjectNode out = Json.obj();
        out.put("aggregate", params.aggregate());
        out.put("aggregateK", jsNum(params.aggregateK()));
        out.put("topK", jsNum(params.topK()));
        putColumns(out, "libraryFields", params.libraryFields());
        putColumns(out, "queryFields", params.queryFields());
        out.put("useEquivalence", params.useEquivalence());
        out.put("excludeNonIntent", params.excludeNonIntent());
        out.set("minQueries", params.minQueries() == null ? NullNode.getInstance()
                : TextNode.valueOf(jsNum(params.minQueries().doubleValue())));
        out.put("minTextLength", jsNum(params.minTextLength()));
        putColumns(out, "thinFields", params.thinFields());
        out.put("pairWrongRatePct", jsNum(params.pairWrongRatePct()));
        out.put("pairLowMarginPct", jsNum(params.pairLowMarginPct()));
        out.put("idLowAccuracyPct", jsNum(params.idLowAccuracyPct()));
        out.put("outlierStrongGap", jsNum(params.outlierStrongGap()));
        out.put("outlierMediumGap", jsNum(params.outlierMediumGap()));
        return out;
    }

    private static void putColumns(ObjectNode target, String field, List<String> columns) {
        ArrayNode array = target.putArray(field);
        columns.forEach(array::add);
    }

    private static VectorQaRunParams.Result normalize(String name) {
        JsonNode caseArgs = args(SECTION, name);
        JsonNode type = revivedArg(caseArgs, "type");
        return VectorQaRunParams.normalizeRunParams(revivedArg(caseArgs, "raw"),
                runParamsConfig(caseArgs), type.isMissingNode() || type.isNull() ? null : type.asText());
    }

    // ── splittableColumns ──

    @Test
    @DisplayName("splittableColumns：只有配了分隔符的字段能作列内留一法的查询，顺序恒为字段序")
    void splittableColumnsPicksConfiguredSeparators() {
        JsonNode caseArgs = args(SECTION, SPLITTABLE_OK);
        ArrayNode out = Json.arr();
        VectorQaRunParams.splittableColumns(runParamsConfig(caseArgs)).forEach(out::add);
        assertCase(SECTION, SPLITTABLE_OK, out);
    }

    @Test
    @DisplayName("splittableColumns：config 不是「带 fields 数组的对象」时抛（Node 是 TypeError）")
    void splittableColumnsRejectsBareFieldList() {
        for (String name : SPLITTABLE_THROWS) {
            JsonNode caseArgs = args(SECTION, name);
            assertThrows(SECTION, name, () -> VectorQaRunParams
                    .splittableColumns(runParamsConfig(caseArgs)));
        }
    }

    // ── normalizeRunParams ──

    @Test
    @DisplayName("normalizeRunParams：15 键的顺序、默认值、intIn/numIn 的空值差、pick 的配置序、四条错的先后")
    void normalizeRunParamsPinsContract() {
        for (String name : NORMALIZE_CASES) {
            assertCase(SECTION, name, encode(normalize(name)));
        }
    }

    // ── Java-only ──

    @Test
    @DisplayName("Java-only：PARAM_KEYS 与 RunParams.toJson() 的键序逐条相同（两处顺序互为守卫）")
    void paramKeysMatchJsonOrder() {
        VectorQaRunParams.RunParams params = normalize("normalizeRunParamsDefaults").params();
        assertThat(params.toJson().size()).isEqualTo(15);
        List<String> actual = new ArrayList<>();
        keyOrder(params.toJson()).forEach(key -> actual.add(key.asText()));
        assertThat(actual).as("toJson 的键序就是 PARAM_KEYS")
                .containsExactlyElementsOf(VectorQaRunParams.PARAM_KEYS);
    }

    @Test
    @DisplayName("Java-only：Result.toJson() 是 API 形状——数字而非串、-0.0 写 0、minQueries 的 null 保持 null")
    void resultJsonShape() {
        VectorQaRunParams.Result result = normalize("normalizeRunParamsDefaults");
        ObjectNode json = result.toJson();
        assertThat(Json.write(keyOrder(json))).isEqualTo("[\"params\",\"errors\"]");
        ObjectNode params = (ObjectNode) json.path("params");
        assertThat(params.path("aggregateK").isNumber()).as("API 侧是数字，不是 jsnum 串").isTrue();
        assertThat(params.path("aggregateK").asInt()).isEqualTo(3);
        assertThat(params.path("outlierMediumGap").asDouble()).isEqualTo(0.05d);
        assertThat(params.path("minQueries").isNull()).as("null 保持 null（不设下限）").isTrue();
        assertThat(params.path("libraryFields").isArray()).isTrue();
        assertThat(Json.write(json.path("errors"))).isEqualTo("[]");
    }

    @Test
    @DisplayName("Java-only：API 形状里 -0.0 写成 0（Json.jsNumber 的口径），而对拍侧靠 jsnum 保住符号位")
    void negativeZeroSerializesAsZeroInApiShape() {
        VectorQaRunParams.Result result = normalize("normalizeRunParamsNumNegativeZero");
        assertThat(VectorQaGolden.isNegativeZero(result.params().pairLowMarginPct()))
                .as("numIn 原样返回 -0 ⇒ 位模式必须是负零").isTrue();
        assertThat(VectorQaGolden.isNegativeZero(result.params().outlierMediumGap())).isTrue();
        assertThat(Json.write(result.toJson())).as("API 侧折成 0").contains("\"pairLowMarginPct\":0");
        assertThat(jsNum(result.params().pairLowMarginPct())).as("对拍侧保住符号位").isEqualTo("-0");
    }

    @Test
    @DisplayName("Java-only：五条错误文案常量与产物里的串逐字相同（前端按文案匹配，改一个字就断）")
    void errorMessagesAreTheContract() {
        assertThat(normalize("normalizeRunParamsErrorNoLibraryFields").errors())
                .contains(VectorQaRunParams.ERROR_NO_LIBRARY_FIELDS);
        assertThat(normalize("normalizeRunParamsErrorGapOrder").errors())
                .contains(VectorQaRunParams.ERROR_OUTLIER_GAP_ORDER);
        assertThat(normalize("normalizeRunParamsErrorNoSplittable").errors())
                .contains(VectorQaRunParams.ERROR_NO_SPLITTABLE);
        assertThat(normalize("normalizeRunParamsQueryFieldsUnsplittable").errors())
                .contains(VectorQaRunParams.ERROR_UNSPLITTABLE_QUERY_PREFIX + "答案");
        assertThat(normalize("normalizeRunParamsErrorNoQueryFields").errors())
                .contains(VectorQaRunParams.ERROR_NO_QUERY_FIELDS);
        assertThat(normalize("normalizeRunParamsErrorOrderAllFour").errors())
                .as("四条错全中时的顺序：候选库 → 差值分级 → 没有分隔符（后两条互斥，只出前者）")
                .containsExactly(VectorQaRunParams.ERROR_NO_LIBRARY_FIELDS,
                        VectorQaRunParams.ERROR_OUTLIER_GAP_ORDER,
                        VectorQaRunParams.ERROR_NO_SPLITTABLE);
    }

    @Test
    @DisplayName("Java-only：splittableColumns 与三个 pick 默认值都按配置字段序，且入参对象不被改动")
    void columnOrderFollowsConfigAndInputIsUntouched() {
        VectorQaConfig config = VectorQaConfig.normalize(Json.read(DEFAULT_CONFIG_JSON));
        assertThat(VectorQaRunParams.splittableColumns(config)).containsExactly("标准问", "相似问");
        ObjectNode raw = Json.obj();
        ArrayNode library = raw.putArray("libraryFields");
        library.add("备注");
        library.add("答案");
        library.add("不存在的列");
        String before = Json.write(raw);
        VectorQaRunParams.RunParams params =
                VectorQaRunParams.normalizeRunParams(raw, config, null).params();
        assertThat(params.libraryFields()).as("红线 #18：产物顺序是配置序，未知列被丢掉")
                .containsExactly("答案", "备注");
        assertThat(params.queryFields()).containsExactly("标准问", "相似问");
        assertThat(params.thinFields()).containsExactly("答案", "备注");
        assertThat(Json.write(raw)).as("入参对象不被改动").isEqualTo(before);
        assertThat(new ArrayList<>(VectorQaRunParams.splittableColumns(config))).hasSize(2);
    }
}
