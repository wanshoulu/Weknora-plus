package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 3D-1a 的对拍夹具：装载 {@code parity/dump-extract.js} 在 Node 版 {@code routes/org-graph.js}
 * 上实跑产出的 core 子集（A {@code chunk} 57 例 / B {@code digest} 24 键）。
 *
 * <p>这七个函数<b>本来就在 Node 侧的 {@code module.exports} 里</b>（抽取链路要跨模块复用），
 * 所以生成器不需要「追加导出」那套手法；A/B 两段是纯函数，连沙箱都不用起。
 *
 * <p>{@link #UNDEF} 是生成器给 JS {@code undefined} 用的哨兵（JSON 表达不出 undefined）：
 * {@code chunkContent} 的五个形参与 {@code buildExtractDigest} 的四个形参<b>每一个</b>都可能是它
 * （{@code defaultsApplied} 就是「只给一个实参」那条）。Java 侧统一还原成 {@link MissingNode}，
 * 于是「少传一个参数」与「显式传 undefined」在两侧都是同一件事。
 *
 * <p>B 段有 3 个<b>不是用例</b>的键（{@code pipeCollisionSame} / {@code maxChunksSensitive} /
 * {@code chunkModeSensitive}）：生成器把「摘要对某个入参敏不敏感」这三条结论直接写成了布尔串，
 * 它们同样进覆盖守卫，由 {@code ExtractDigestTest} 显式断言。
 */
public final class ExtractGolden {

    /** 两段的键数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.of("chunk", 57, "digest", 24);

    /** B 段里那三个「结论型」键（不是用例，是生成器直接算好的布尔）。 */
    public static final Set<String> DIGEST_FLAGS =
            Set.of("pipeCollisionSame", "maxChunksSensitive", "chunkModeSensitive");

    /** 生成器给 JS {@code undefined} 用的哨兵。 */
    public static final String UNDEF = "__undef__";

    private static final String RESOURCE = "/parity/extract-golden.json";
    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private ExtractGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = ExtractGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-extract.js 生成并提交到 test resources", RESOURCE)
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

    /** 一条用例的完整记录（入参 + 期望输出都写在里面，Java 侧不再另备一份输入）。 */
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
     * 用例记录里的一个形参 → 实参节点。
     *
     * <p>golden 存的是<b>原值</b>：{@code 40} 就是 JSON 数字、{@code "40"} 就是 JSON 字符串、
     * {@code 40.7} 就是小数、{@code null} 就是 null、{@link #UNDEF} 还原成 undefined。
     * {@code chunkContent} 与 {@code buildExtractDigest} 收 {@link JsonNode} 而不是原生类型，
     * 就是为了保住这一位「原本是字符串还是数字」的信息（见 {@code ExtractChunker} 类注释）。
     */
    public static JsonNode arg(JsonNode record, String field) {
        JsonNode raw = record.get(field);
        assertThat(raw).as("golden 用例缺 %s 字段", field).isNotNull();
        if (raw.isTextual() && UNDEF.equals(raw.asText())) {
            return MissingNode.getInstance();
        }
        return raw;
    }

    /** golden 里 {@code blocks} / {@code lengths} 存的是 {@code JSON.stringify} 后的紧凑串。 */
    public static List<String> stringList(String compactJson) {
        List<String> values = new ArrayList<>();
        Json.read(compactJson).forEach(item -> values.add(item.asText()));
        return values;
    }

    public static List<Integer> intList(String compactJson) {
        List<Integer> values = new ArrayList<>();
        Json.read(compactJson).forEach(item -> values.add((int) item.asDouble()));
        return values;
    }

    /** golden 里的布尔结论存的是 {@code "true"} / {@code "false"} 字符串。 */
    public static boolean flag(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是布尔串", section, name).isTrue();
        return Boolean.parseBoolean(node.asText());
    }

    // ── 守卫 ──

    /** 段守卫：键数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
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
