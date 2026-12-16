package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3D-1b 的对拍夹具：装载 {@code parity/dump-sourcebuild.js} 在 Node 版
 * {@code tools/source-model.js} 与 {@code tools/id-tree-mapper.js} 上实跑产出的 golden
 * （A {@code fromRows} 60 例 / B {@code fromPathRows} 36 例 / C {@code validate} 20 例 /
 * D {@code pathTree} 74 例 / E {@code normalize} 28 例，合计 218 例）。
 *
 * <p>E 段是<b>直接</b>打 {@code normalize} 本体的：A/B/C/D 四个函数各自返回一个新的对象字面量，
 * 从不把 {@code opts.pending} 传下去，于是 {@code normalize} 里「pending 已存在时<b>不补</b>
 * {@code schema} / {@code batchId}」这条口径在 A/B/C/D 里不可观察。而它是要紧的：草稿源模型是
 * <b>落盘后再 normalize</b> 的，pending 多两个键 ⇒ {@code pendingDigest} 变 ⇒
 * {@code review-apply} 误判 {@code sourceChanged}。
 *
 * <p><b>全声明式</b>（沿用批次 3D-1a 的口径）：每条用例把<b>入参</b>一起记在 {@code args} 里
 * （{@code JSON.stringify} 后的紧凑串），Java 侧直接把 {@code args} 解析出来喂给被测方法，
 * 不另备一份输入夹具 ⇒ 生成器改了用例，Java 侧不可能「照旧绿」。
 *
 * <p>{@link #TEMPLATE_SENTINEL}：{@code args.template} 等于这个哨兵时，表示「仓库真实 v4 模板」
 * （35KB，不逐用例复制进 golden）。Java 侧在解析完 {@code args} 之后把它换成
 * {@code fixtures/template.intent.v4.json} 的内容——与 Node 侧读的是同一份字节。
 *
 * <p>{@link #normalize(String)}：Node 侧的时钟被钉在 {@link #FIXED_NOW}，Java 侧走真实时钟
 * （{@link com.graphbuilder.core.json.Timestamps#now()}），所以 {@code sourceFile.importedAt}
 * 与 {@code generatedAt} 注定不同，两侧同做归一后再比。「显式传入的时间戳」会被一起吃掉，
 * 那两条（{@code fromRows.importedAtExplicit} / {@code fromPathRows.importedAtExplicit}）
 * 由 {@link #assertCaseRaw} 逐字比原值。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.21。
 */
public final class SourceBuildGolden {

    /** 五段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.of(
            "fromRows", 60, "fromPathRows", 36, "validate", 20, "pathTree", 74, "normalize", 28);

    /** 生成器把 Node 的 {@code Date} 钉成的固定时刻。 */
    public static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    /** {@code args.template} 里代表「仓库真实 v4 模板」的哨兵串。 */
    public static final String TEMPLATE_SENTINEL = "@template:v4";

    private static final String RESOURCE = "/parity/sourcebuild-golden.json";
    private static final String TEMPLATE_RESOURCE = "/fixtures/template.intent.v4.json";

    /** JS {@code new Date().toISOString()} 的固定形状（恒 3 位毫秒）。 */
    private static final Pattern ISO_TIMESTAMP =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;
    private static ObjectNode template;

    private SourceBuildGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = SourceBuildGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-sourcebuild.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /** 一条用例的完整记录（{@code args} + {@code result}，Java 侧不再另备一份输入）。 */
    public static JsonNode record(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    public static List<String> names(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    /**
     * 用例的入参（已把模板哨兵换成真实模板）。
     *
     * <p>本批 218 例<b>零个 {@code throws}</b>：{@code fromRows} / {@code fromPathRows} /
     * {@code validate} / {@code buildDocumentFromPathTree} 对任何入参都不抛，
     * {@code options === undefined} 与 {@code null} 一律回落成 {@code {}}
     * （生成器对两者存的都是 {@code "null"}，解析出来是 {@link com.fasterxml.jackson.databind.node.NullNode}）。
     */
    public static JsonNode args(String section, String name) {
        JsonNode raw = record(section, name).get("args");
        assertThat(raw).as("golden.%s.%s 缺 args 字段", section, name).isNotNull();
        JsonNode parsed = Json.read(raw.asText());
        if (parsed.isObject() && parsed.path("template").isTextual()
                && TEMPLATE_SENTINEL.equals(parsed.path("template").asText())) {
            ((ObjectNode) parsed).set("template", template());
        }
        return parsed;
    }

    /** 用例的期望输出（{@code JSON.stringify} 后的紧凑串）。 */
    public static String expected(String section, String name) {
        JsonNode result = record(section, name).get("result");
        assertThat(result).as("golden.%s.%s 缺 result 字段（本批不应有 throws 用例）", section, name)
                .isNotNull();
        assertThat(record(section, name).has("throws"))
                .as("golden.%s.%s 是 throws 用例，Java 侧需单独断言", section, name)
                .isFalse();
        return result.asText();
    }

    public static ObjectNode template() {
        if (template == null) {
            try (InputStream stream = SourceBuildGolden.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
                assertThat(stream).as("%s 应存在于 test resources", TEMPLATE_RESOURCE).isNotNull();
                template = (ObjectNode) Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return template.deepCopy();
    }

    /**
     * 比对前归一：ISO 时间戳（{@code importedAt} / {@code generatedAt}）。
     *
     * <p>两侧同做，否则会退化成「比时钟」而不是「比语义」。
     */
    public static String normalize(String json) {
        return ISO_TIMESTAMP.matcher(json).replaceAll("\"<ts>\"");
    }

    // ── 断言入口 ──

    /** 时钟字段归一后逐字全比，并把该用例记进覆盖表。 */
    public static void assertCase(String section, String name, JsonNode actual) {
        assertThat(normalize(Json.write(actual)))
                .as("golden.%s.%s：产物逐字对拍（时钟归一）", section, name)
                .isEqualTo(normalize(expected(section, name)));
        markCovered(section, name);
    }

    /**
     * <b>不归一</b>的逐字全比：给「时间戳是显式传入的」那几例用
     * （{@code fromRows/fromPathRows.importedAtExplicit}、{@code normalize.sourceFileImportedAtExplicit}、
     * {@code normalize.idempotentOnFullModel}）。
     *
     * <p>比 {@link #assertCase} 更严：连时钟字段也要逐字相同，于是能证明
     * {@code opts.importedAt || new Date().toISOString()} / {@code Object.assign(默认, 源)}
     * 走的是「源覆盖默认」那一支，而不是被 {@link com.graphbuilder.core.json.Timestamps#now()} 顶掉。
     */
    public static void assertCaseRaw(String section, String name, JsonNode actual) {
        assertThat(Json.write(actual))
                .as("golden.%s.%s：产物逐字对拍（时钟字段也是原值，不归一）", section, name)
                .isEqualTo(expected(section, name));
        markCovered(section, name);
    }

    // ── golden 顶层的全局量（都是 {@code JSON.stringify} 后的紧凑串）──

    /** 顶层全局量的紧凑原文，如 {@code columnKeys} / {@code defaultColumns} / {@code detectPathTreeColumns}。 */
    public static String compact(String key) {
        JsonNode node = loadGolden().path(key);
        assertThat(node.isTextual()).as("golden.%s 应是字符串", key).isTrue();
        return node.asText();
    }

    public static JsonNode value(String key) {
        return Json.read(compact(key));
    }

    public static List<String> stringList(String key) {
        List<String> values = new ArrayList<>();
        value(key).forEach(item -> values.add(item.asText()));
        return values;
    }

    /** 顶层的裸标量（{@code schemaVersion} 是数字，{@code fixedNow} / {@code idFormatSource} 是串）。 */
    public static String scalar(String key) {
        JsonNode node = loadGolden().path(key);
        assertThat(node.isValueNode()).as("golden.%s 应是标量", key).isTrue();
        return node.isTextual() ? node.asText() : Json.numberText(node);
    }

    // ── 守卫 ──

    /** 段守卫：键数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
    }

    /** 全局守卫：{@code caseCounts.total} 必须等于五段之和，且与夹具写死的总数一致。 */
    public static void assertTotal() {
        int sum = CASE_COUNTS.values().stream().mapToInt(Integer::intValue).sum();
        assertThat((int) loadGolden().path("caseCounts").path("total").asDouble())
                .as("golden.caseCounts.total 应是五段之和")
                .isEqualTo(sum)
                .isEqualTo(218);
        assertThat(loadGolden().path("fixedNow").asText()).isEqualTo(FIXED_NOW);
        assertThat(loadGolden().path("templateSentinel").asText()).isEqualTo(TEMPLATE_SENTINEL);
    }

    public static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 覆盖守卫（双向）：golden 的每个键都必须被断言过，Java 侧也不能断言 golden 里没有的名字。
     * 新增 golden 用例而忘了对拍会红；删掉一个断言也会红。
     */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = COVERED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
            List<String> unknown = new ArrayList<>();
            seen.forEach(name -> {
                if (!section(section).has(name)) {
                    unknown.add(name);
                }
            });
            assertThat(unknown).as("Java 侧断言了 golden.%s 里不存在的用例", section).isEmpty();
        }
    }
}
