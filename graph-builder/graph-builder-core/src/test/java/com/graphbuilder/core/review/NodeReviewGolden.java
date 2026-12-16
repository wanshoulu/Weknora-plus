package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3E-1 的 core 侧对拍夹具：装载 {@code parity/dump-nodereview.js} A 段在 Node 版
 * {@code routes/graph-builder-tools.js} 上实跑产出的 golden（{@code buildFieldLines} 29 例）。
 *
 * <p><b>入参不</b>在 Java 里重打一遍，而是读 golden 自带的 {@code data} / {@code fieldKeys}
 * （生成器写的是 {@code JSON.stringify(...)}，undefined 用 {@link #UNDEF} 哨兵），
 * 于是「Java 少喂一个形态」这类偏差不会被两侧的夹具差异互相掩盖。
 * 这批用例的关键就在形态上：{@code data} 依次是对象 / {@code null} / undefined / 字符串 /
 * 数组 / 数字 / 布尔，而 {@code Object.keys} 对后四种的口径完全不同
 * （字符串与数组的键是<b>下标</b>，数字与布尔是空表）。
 *
 * <p>B 段（{@code buildTemplateFieldSpec}）与 C 段（路由）在 server 模块的
 * {@code NodeReviewRoutes} 里对拍——它们要读盘解析资产，core 拿不到 {@code DataPaths}。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.23。
 */
public final class NodeReviewGolden {

    /** A 段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.of("fieldLines", 29);

    /** 生成器给 JS {@code undefined} 用的哨兵（JSON 表达不出 undefined）。 */
    public static final String UNDEF = "__undef__";

    private static final String RESOURCE = "/parity/nodereview-golden.json";
    private static final Set<String> COVERED = new LinkedHashSet<>();

    private static JsonNode golden;

    private NodeReviewGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = NodeReviewGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-nodereview.js 生成并提交到 test resources", RESOURCE)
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

    /** golden 钉住的 {@code new Date().toISOString()}（{@code generatedAt} 用同一个固定时钟）。 */
    public static String fixedNow() {
        return loadGolden().path("fixedNow").asText();
    }

    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /** 一条 A 段用例的完整记录（入参 + 期望输出都在里面）。 */
    public static JsonNode record(String name) {
        JsonNode node = section("fieldLines").path(name);
        assertThat(node.isObject()).as("golden.fieldLines.%s 应存在", name).isTrue();
        return node;
    }

    public static List<String> names() {
        List<String> names = new ArrayList<>();
        section("fieldLines").fieldNames().forEachRemaining(names::add);
        return names;
    }

    /**
     * 用例记录里的 {@code data} / {@code fieldKeys} 字段 → 实参。
     *
     * <p>{@link #UNDEF} 还原成 {@link MissingNode}（JS 的 undefined），其余按
     * {@code JSON.stringify} 的反操作解一层——存的是<b>原值</b>，
     * 于是 {@code 42} 解出数字节点、{@code "abc"} 解出字符串节点、{@code null} 解出 NullNode。
     */
    public static JsonNode arg(JsonNode record, String key) {
        JsonNode raw = record.get(key);
        assertThat(raw).as("golden 用例应带 %s 字段", key).isNotNull();
        assertThat(raw.isTextual()).as("golden 的 %s 应是 JSON.stringify 后的字符串", key).isTrue();
        return UNDEF.equals(raw.asText()) ? MissingNode.getInstance() : undefToNull(Json.read(raw.asText()));
    }

    /**
     * 把生成器的 {@link #UNDEF} 哨兵还原成 {@link NullNode}。
     *
     * <p>{@code JSON.stringify} 会丢掉值为 {@code undefined} 的<b>键</b>，而 {@code Object.keys}
     * 不会——于是 {@code {name: undefined}} 必须靠哨兵才能把键位带过 JSON 这道关。
     * 还原成 null 而不是 MissingNode 是安全的：这个端点上两者的每一条口径都相同
     * （{@code Object.keys} 都保留键、{@code (raw === undefined || raw === null) ? '' : …}
     * 都折成空串、{@code truthy} 都为假），而 NullNode 能安全地参与序列化。
     */
    private static JsonNode undefToNull(JsonNode node) {
        if (node.isTextual()) {
            return UNDEF.equals(node.asText()) ? NullNode.getInstance() : node;
        }
        if (node.isArray()) {
            ArrayNode array = Json.arr();
            node.forEach(item -> array.add(undefToNull(item)));
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = Json.obj();
            node.fields().forEachRemaining(entry -> object.set(entry.getKey(), undefToNull(entry.getValue())));
            return object;
        }
        return node;
    }

    // ── 守卫 ──

    /** 段守卫：用例数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize() {
        assertThat(section("fieldLines").size())
                .as("golden.fieldLines 的用例数应与 caseCounts 一致")
                .isEqualTo((int) loadGolden().path("caseCounts").path("fieldLines").asDouble())
                .isEqualTo(CASE_COUNTS.get("fieldLines"));
    }

    public static void markCovered(String name) {
        COVERED.add(name);
    }

    /**
     * 覆盖守卫（双向）：golden 的<b>每个</b>用例都必须被断言过，Java 侧也不能断言
     * golden 里没有的名字。新增 golden 用例而忘了对拍会红；删掉一个断言也会红。
     */
    public static void assertSectionCovered() {
        List<String> missing = new ArrayList<>();
        section("fieldLines").fieldNames().forEachRemaining(name -> {
            if (!COVERED.contains(name)) {
                missing.add(name);
            }
        });
        assertThat(missing).as("golden.fieldLines 里有未对拍的用例").isEmpty();
        List<String> unknown = new ArrayList<>();
        COVERED.forEach(name -> {
            if (!section("fieldLines").has(name)) {
                unknown.add(name);
            }
        });
        assertThat(unknown).as("Java 侧断言了 golden 里不存在的用例").isEmpty();
    }
}
