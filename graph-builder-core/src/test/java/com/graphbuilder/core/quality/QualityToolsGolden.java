package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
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
 * 批次 3B-1 的对拍夹具：装载 {@code parity/dump-qualitytools.js} 在 Node 版
 * {@code tools/graph-quality-tools.js} 上实跑产出的 golden（八段 273 例），
 * 并提供与之<b>逐一对应</b>的输入夹具。
 *
 * <p>模板夹具<b>不</b>在 Java 里重打一遍，而是直接读 golden 自带的 {@code template} 字段
 * （生成器写的是 {@code JSON.stringify(TEMPLATE)}），于是「Java 少写一个字段/写错一个 required」
 * 这类偏差不会被两侧的夹具差异互相掩盖。
 *
 * <p>八段全是纯函数：不碰时钟、随机数与文件系统，因此这批是<b>确定性对拍</b>而不是回放
 * （Phase 3 规划里「录制 LLM 响应 + fixture 回放」只适用于 3D 的抽取链路）。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.16。
 */
public final class QualityToolsGolden {

    /** 八段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.of(
            "placeholder", 35, "normalize", 60, "gaps", 34, "prompt", 15,
            "promptLineCounts", 15, "parseFill", 34, "applyFills", 46, "resolve", 34);

    private static final String RESOURCE = "/parity/qualitytools-golden.json";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;
    private static ObjectNode template;

    private QualityToolsGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = QualityToolsGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-qualitytools.js 生成并提交到 test resources", RESOURCE)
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

    /** 取一条 golden 的紧凑原文（golden 里存的就是 {@code JSON.stringify} 的结果）。 */
    public static String segment(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是字符串", section, name).isTrue();
        return node.asText();
    }

    /** 段守卫：用例数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
    }

    /** 对拍一条并登记「已覆盖」。golden 与实参都是 {@code JSON.stringify} 后的紧凑串。 */
    public static void assertSegment(String section, String name, String actual) {
        assertThat(actual).as("%s.%s", section, name).isEqualTo(segment(section, name));
        markCovered(section, name);
    }

    /** 登记一个不经 {@link #assertSegment} 走的用例（例如按 #104 手法双向登记的刻意偏离）。 */
    public static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 覆盖守卫：这几段 golden 的<b>每个</b>用例都必须被断言过。
     *
     * <p>双向的意义：新增 golden 用例而忘了在 Java 侧对拍会红；Java 侧删掉一个断言也会红。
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
        }
    }

    /** 读 golden 里 Node 侧抛出的错误（{@code {throws:{name,message}}}），用于双向登记。 */
    public static JsonNode thrown(String section, String name) {
        JsonNode record = Json.read(segment(section, name));
        JsonNode thrown = record.path("throws");
        assertThat(thrown.isObject()).as("golden.%s.%s 应记录 Node 抛出的错误", section, name).isTrue();
        markCovered(section, name);
        return thrown;
    }

    // ── 夹具（与 dump-qualitytools.js 的 TEMPLATE / node / edge / doc 同构）──

    /** golden 自带的模板原文：四种字段形态（有 label+type / 缺 label / 缺 type / 零字段）。 */
    public static ObjectNode template() {
        if (template == null) {
            JsonNode field = loadGolden().path("template");
            assertThat(field.isTextual()).as("golden.template 应是字符串").isTrue();
            template = Json.readObject(field.asText());
        }
        return template.deepCopy();
    }

    /** {@code properties} 字面量：偶数个实参，按 key/value 交替。 */
    public static ObjectNode props(Object... pairs) {
        ObjectNode result = Json.obj();
        for (int index = 0; index < pairs.length; index += 2) {
            result.set(String.valueOf(pairs[index]), value(pairs[index + 1]));
        }
        return result;
    }

    public static ArrayNode array(Object... items) {
        ArrayNode result = Json.arr();
        for (Object item : items) {
            result.add(value(item));
        }
        return result;
    }

    /** {@code node(id, type, properties, extra…)}：extra 按 key/value 交替追加到节点上。 */
    public static ObjectNode node(String id, String type, JsonNode properties, Object... extra) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        result.set("properties", properties == null ? Json.obj() : properties);
        applyPairs(result, extra);
        return result;
    }

    /** 没有 {@code properties} 键的节点（不是空对象，是<b>缺键</b>）。 */
    public static ObjectNode bareNode(String id, String type) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        return result;
    }

    /**
     * 生成器的 {@code edge(id, source, target, type)}：{@code type} 在键序里排<b>第二</b>，
     * 不能用 {@link #edge(String, String, String, Object...)} 的 extra 追加（那会把 type 排到末尾）。
     */
    public static ObjectNode typedEdge(String id, String source, String target, String type) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        result.put("source", source);
        result.put("target", target);
        result.set("properties", Json.obj());
        return result;
    }

    public static ObjectNode edge(String id, String source, String target, Object... extra) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", "has_child");
        result.put("source", source);
        result.put("target", target);
        result.set("properties", Json.obj());
        applyPairs(result, extra);
        return result;
    }

    /** {@code doc(nodes)}：edges 省略即空数组（与生成器的 {@code edges || []} 同口径）。 */
    public static ObjectNode doc(JsonNode nodes) {
        return doc(nodes, null);
    }

    public static ObjectNode doc(JsonNode nodes, JsonNode edges) {
        return doc(nodes, edges, new Object[0]);
    }

    /** {@code doc(nodes, edges, extra…)}。 */
    public static ObjectNode doc(JsonNode nodes, JsonNode edges, Object... extra) {
        ObjectNode result = Json.obj();
        result.put("document_id", "qt-doc");
        result.set("nodes", nodes == null ? Json.arr() : nodes);
        result.set("edges", edges == null ? Json.arr() : edges);
        applyPairs(result, extra);
        return result;
    }

    public static ArrayNode nodes(JsonNode... items) {
        ArrayNode result = Json.arr();
        for (JsonNode item : items) {
            result.add(item);
        }
        return result;
    }

    /** {@code {nodeId, field, value, evidence}} 的填充项；省略的键就是 JS 的 undefined。 */
    public static ObjectNode fill(Object... pairs) {
        ObjectNode result = Json.obj();
        applyPairs(result, pairs);
        return result;
    }

    private static void applyPairs(ObjectNode target, Object... pairs) {
        for (int index = 0; index < pairs.length; index += 2) {
            target.set(String.valueOf(pairs[index]), value(pairs[index + 1]));
        }
    }

    /**
     * Java 字面量 → JSON 节点。{@code null} 一律是 JSON {@code null}；要表达 JS 的
     * {@code undefined}（即「这个键不存在」）就不要把键传进来。
     */
    public static JsonNode value(Object raw) {
        if (raw == null) {
            return NullNode.getInstance();
        }
        if (raw instanceof JsonNode node) {
            return node;
        }
        if (raw instanceof String text) {
            return TextNode.valueOf(text);
        }
        if (raw instanceof Boolean flag) {
            return BooleanNode.valueOf(flag);
        }
        if (raw instanceof Double number) {
            return DoubleNode.valueOf(number);
        }
        if (raw instanceof Number number) {
            ObjectNode holder = Json.obj();
            Json.putNumber(holder, "value", number.doubleValue());
            return holder.get("value");
        }
        if (raw instanceof Object[] items) {
            return array(items);
        }
        throw new IllegalArgumentException("夹具不支持的类型：" + raw.getClass());
    }

    /** JS 的 {@code undefined} 哨兵：只在 A 段用来喂「键不存在」这一路。 */
    public static JsonNode undefined() {
        return null;
    }

    /** {@code NaN} / {@code Infinity} 这类进不了 JSON 字面量的数字。 */
    public static JsonNode specialNumber(double value) {
        return DoubleNode.valueOf(value);
    }

    /** 把一个布尔包成 golden 里的紧凑串（{@code "true"} / {@code "false"}）。 */
    public static String booleanSegment(boolean value) {
        return Json.stringify(BooleanNode.valueOf(value));
    }
}
