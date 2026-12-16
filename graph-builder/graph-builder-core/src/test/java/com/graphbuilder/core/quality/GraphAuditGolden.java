package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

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
 * 批次 3B-2 的对拍夹具：装载 {@code parity/dump-graphaudit.js} 在 Node 版
 * {@code tools/graph-audit.js} 上实跑产出的 golden（十二段 247 例），并提供与之<b>逐一对应</b>的输入夹具。
 *
 * <p>模板夹具<b>不</b>在 Java 里重打一遍，而是直接读 golden 自带的 {@code template} /
 * {@code minimalTemplate} 字段（生成器写的是 {@code JSON.stringify(...)}），于是「Java 少写一个字段」
 * 这类偏差不会被两侧的夹具差异互相掩盖。图谱夹具（{@link #makeDoc} / {@link #chain} / {@link #wideDoc}）
 * 与生成器里的同名函数<b>逐字段同构</b>，包括 {@code properties.scenes} 的嵌套结构与键序。
 *
 * <p>A–K 段全是纯函数，属确定性对拍；L 段（{@code runPartitionedAudit}）把模型换成脚本化桩、
 * 把退避换成注入式 sleeper，于是「重试几次、每次睡多久」也变成可比对的数组——
 * 这不是回放录制，而是把非确定性来源逐个替换成确定性的等价物。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.17。
 */
public final class GraphAuditGolden {

    /** 十二段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final Map<String, Integer> CASE_COUNTS = Map.ofEntries(
            Map.entry("limits", 2), Map.entry("assetRules", 14), Map.entry("contentIndex", 13),
            Map.entry("deterministic", 41), Map.entry("preamble", 14), Map.entry("lines", 19),
            Map.entry("prompt", 13), Map.entry("partition", 32), Map.entry("partitionPrompt", 16),
            Map.entry("merge", 23), Map.entry("parse", 37), Map.entry("orchestrate", 23));

    /** 超过此行数的 prompt 只比对「行数 + 头 20 行 + 尾 5 行」（与生成器的 {@code promptRecord} 同规则）。 */
    public static final int PROMPT_FULL_LIMIT = 150;

    private static final String RESOURCE = "/parity/graphaudit-golden.json";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;
    private static ObjectNode template;
    private static ObjectNode minimalTemplate;

    private GraphAuditGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = GraphAuditGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-graphaudit.js 生成并提交到 test resources", RESOURCE)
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

    // ── 模板 ──

    /** golden 自带的模板原文：字段形态覆盖「有 label+type+required」「缺 label」「缺 type」「零字段」「带 options」。 */
    public static ObjectNode template() {
        if (template == null) {
            template = Json.readObject(loadGolden().path("template").asText());
        }
        return template.deepCopy();
    }

    /** golden 自带的极简模板：无 label / 无 fields / 无 source_types，钉各处 {@code || ''} 回落。 */
    public static ObjectNode minimalTemplate() {
        if (minimalTemplate == null) {
            minimalTemplate = Json.readObject(loadGolden().path("minimalTemplate").asText());
        }
        return minimalTemplate.deepCopy();
    }

    /**
     * golden 里 {@code assetRulesFull} 的等价物：由 {@link AssetRules} 现场从 {@link #template()} 派生。
     *
     * <p>这里<b>刻意不</b>写死期望值——生成器用的是 Node 的 {@code deriveEntityTypes}，
     * Java 用的是 {@link AssetRules}，两者各自产出、再由 {@code preamble} 与 {@code prompt}
     * 两段逐字对拍，于是「派生逻辑写错」会直接体现在 prompt 文本上。
     */
    public static ObjectNode assetRulesFull() {
        return AssetRules.of(template());
    }

    // ── prompt 记录（与生成器的 promptRecord 同规则） ──

    public static String promptRecord(String text) {
        List<String> lines = splitLines(text);
        ObjectNode record = Json.obj();
        record.put("lines", lines.size());
        if (lines.size() <= PROMPT_FULL_LIMIT) {
            record.put("full", text);
        } else {
            record.put("head", String.join("\n", lines.subList(0, 20)));
            record.put("tail", String.join("\n", lines.subList(lines.size() - 5, lines.size())));
        }
        return Json.stringify(record);
    }

    /** JS 的 {@code text.split('\n')}：保留末尾空串。 */
    public static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (true) {
            int hit = text.indexOf('\n', start);
            if (hit < 0) {
                lines.add(text.substring(start));
                return lines;
            }
            lines.add(text.substring(start, hit));
            start = hit + 1;
        }
    }

    public static String joinLines(List<String> lines) {
        return String.join("\n", lines);
    }

    /** 从整段 prompt 里挑出以某个前缀开头的行（生成器用同一手法截取要点行）。 */
    public static String linesStartingWith(String text, String... prefixes) {
        ArrayNode picked = Json.arr();
        for (String line : splitLines(text)) {
            for (String prefix : prefixes) {
                if (line.startsWith(prefix)) {
                    picked.add(line);
                    break;
                }
            }
        }
        return Json.stringify(picked);
    }

    // ── 图谱夹具（与 dump-graphaudit.js 的 node / edge / plainDoc / makeDoc / chain / wideDoc 同构） ──

    /** {@code properties} 字面量：偶数个实参，按 key/value 交替。 */
    public static ObjectNode props(Object... pairs) {
        ObjectNode result = Json.obj();
        for (int index = 0; index < pairs.length; index += 2) {
            result.set(String.valueOf(pairs[index]), value(pairs[index + 1]));
        }
        return result;
    }

    /** {@code node(id, type, properties, extra…)}：{@code properties} 传 null 表示<b>缺键</b>。 */
    public static ObjectNode node(String id, String type, JsonNode properties, Object... extra) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        if (properties != null) {
            result.set("properties", properties);
        }
        applyPairs(result, extra);
        return result;
    }

    /** {@code edge(id, source, target, type, properties)}：type 在键序里排第二，properties 恒为对象。 */
    public static ObjectNode edge(String id, String source, String target) {
        return edge(id, source, target, "has_child");
    }

    public static ObjectNode edge(String id, String source, String target, String type) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        result.put("source", source);
        result.put("target", target);
        result.set("properties", Json.obj());
        return result;
    }

    /** 没有 {@code properties} 键的边（{@link #wideDoc} 用这个形状）。 */
    public static ObjectNode bareEdge(String id, String type, String source, String target) {
        ObjectNode result = Json.obj();
        result.put("id", id);
        result.put("type", type);
        result.put("source", source);
        result.put("target", target);
        return result;
    }

    public static ArrayNode nodes(JsonNode... items) {
        ArrayNode result = Json.arr();
        for (JsonNode item : items) {
            result.add(item);
        }
        return result;
    }

    public static ObjectNode plainDoc(JsonNode nodes) {
        return plainDoc(nodes, Json.arr());
    }

    public static ObjectNode plainDoc(JsonNode nodes, JsonNode edges) {
        ObjectNode result = Json.obj();
        result.set("nodes", nodes == null ? Json.arr() : nodes);
        result.set("edges", edges == null ? Json.arr() : edges);
        return result;
    }

    /** 一个叶子意图的语义；未设置的字段按生成器的 {@code leaf.x || []} / {@code || ''} 回落。 */
    public static final class Leaf {

        private final String funcId;
        private String title;
        private boolean titleSet;
        private String description = "";
        private List<String> aliases = List.of();
        private List<String> negatives = List.of();
        private List<String> keywords = List.of();
        private List<String> termSets = List.of();
        private String type = "LEAF";

        private Leaf(String funcId) {
            this.funcId = funcId;
        }

        public Leaf title(String value) {
            this.title = value;
            this.titleSet = true;
            return this;
        }

        public Leaf description(String value) {
            this.description = value;
            return this;
        }

        public Leaf aliases(String... values) {
            this.aliases = List.of(values);
            return this;
        }

        public Leaf negatives(String... values) {
            this.negatives = List.of(values);
            return this;
        }

        public Leaf keywords(String... values) {
            this.keywords = List.of(values);
            return this;
        }

        public Leaf termSets(String... values) {
            this.termSets = List.of(values);
            return this;
        }

        public Leaf type(String value) {
            this.type = value;
            return this;
        }

        String funcId() {
            return funcId;
        }
    }

    public static Leaf leaf(String funcId) {
        return new Leaf(funcId);
    }

    /**
     * {@code chain(20).nodes.concat(chain(15, 'm'))} 的<b>原样</b>复刻：生成器这里把整份文档对象
     * 当成一个元素 concat 进去了（{@code Array.prototype.concat} 只对数组实参展开），于是 nodes 的
     * 最后一项是「没有 {@code id} 的对象」。这个夹具事故被 golden 如实记下，并且<b>值得保留</b>：
     * 它是唯一让 {@code partitionGraph} 边分派处那句「悬挂端点 → return」真正走到的用例
     * （其余场景下该分支被连通片 BFS 的崩溃挡在前面，是死代码），顺带覆盖了「节点缺 id」。
     */
    public static ObjectNode concatQuirkDoc(int firstChain, int secondChain, String secondPrefix) {
        ObjectNode first = chain(firstChain);
        ObjectNode second = chain(secondChain, secondPrefix);
        ArrayNode docNodes = Json.arr();
        first.get("nodes").forEach(docNodes::add);
        docNodes.add(second);
        ArrayNode docEdges = Json.arr();
        first.get("edges").forEach(docEdges::add);
        second.get("edges").forEach(docEdges::add);
        return plainDoc(docNodes, docEdges);
    }

    /**
     * 与生成器的 {@code makeDoc(leaves)} 逐字段同构：ROOT → DOMAIN → LEAF，
     * 叶子语义全部写在 {@code properties.scenes}（与投影器的真实形态一致）。
     */
    public static ObjectNode makeDoc(Leaf... leaves) {
        ArrayNode docNodes = Json.arr();
        docNodes.add(node("ROOT:r", "ROOT",
                props("title", "根", "func_id", "00000000", "node_role", "root")));
        docNodes.add(node("DOMAIN:d", "DOMAIN",
                props("title", "账户", "func_id", "01000000", "node_role", "domain", "scope_in", array("账户"))));
        ArrayNode docEdges = Json.arr();
        docEdges.add(edge("e-root", "ROOT:r", "DOMAIN:d"));
        for (int index = 0; index < leaves.length; index += 1) {
            Leaf leaf = leaves[index];
            String nodeId = "LEAF:" + leaf.funcId();
            String title = leaf.titleSet ? leaf.title : "功能" + index;
            ObjectNode semantic = Json.obj();
            semantic.put("intentType", "QUERY");
            semantic.put("userGoal", title);
            semantic.put("description", leaf.description);
            ObjectNode retrieval = Json.obj();
            retrieval.set("aliases", textArray(leaf.aliases));
            retrieval.set("recallTerms", textArray(leaf.keywords));
            retrieval.set("recallTermSets", textArray(leaf.termSets));
            retrieval.set("negativeExamples", textArray(leaf.negatives));
            ObjectNode scene = Json.obj();
            scene.put("scene_type", "QUERY");
            scene.set("semantic_definition", semantic);
            scene.set("retrieval_profile", retrieval);
            ArrayNode scenes = Json.arr();
            scenes.add(scene);
            docNodes.add(node(nodeId, leaf.type, props(
                    "title", title, "func_id", leaf.funcId(), "node_role", "leaf",
                    "scope_in", array("账户"), "scenes", Json.stringify(scenes))));
            docEdges.add(edge("e-" + leaf.funcId(), "DOMAIN:d", nodeId));
        }
        return plainDoc(docNodes, docEdges);
    }

    /** 单连通长链：最容易触发碎批的形状（Node 侧的回归热点）。 */
    public static ObjectNode chain(int size) {
        return chain(size, "n");
    }

    public static ObjectNode chain(int size, String prefix) {
        ArrayNode chainNodes = Json.arr();
        ArrayNode chainEdges = Json.arr();
        for (int index = 0; index < size; index += 1) {
            chainNodes.add(node(prefix + index, "LEAF", props("title", "节点" + index)));
        }
        for (int index = 0; index < size - 1; index += 1) {
            chainEdges.add(edge("e" + prefix + index, prefix + index, prefix + (index + 1)));
        }
        return plainDoc(chainNodes, chainEdges);
    }

    /**
     * 少量节点 + 大量平行边：用 1001 条边而不是 1001 个节点越过 {@code edgeCap}，
     * prompt 与 golden 都小一个量级。
     */
    public static ObjectNode wideDoc(int edgeCount) {
        return wideDoc(edgeCount, 2);
    }

    public static ObjectNode wideDoc(int edgeCount, int nodeCount) {
        ArrayNode wideNodes = Json.arr();
        wideNodes.add(node("a", "ROOT", props("title", "甲", "func_id", "00000000")));
        for (int index = 1; index < nodeCount; index += 1) {
            wideNodes.add(node("b" + index, "DOMAIN", props("title", "乙" + index, "func_id", "0100000" + index)));
        }
        ArrayNode wideEdges = Json.arr();
        for (int index = 0; index < edgeCount; index += 1) {
            wideEdges.add(bareEdge("e" + index, "has_child", "a", "b" + (1 + (index % (nodeCount - 1)))));
        }
        return plainDoc(wideNodes, wideEdges);
    }

    /** 多个中等连通片（每片 > {@code smallComponentMax} 且 ≤ {@code partitionNodeCap}）→ 每片一批。 */
    public static ObjectNode multiBatchDoc(int... sizes) {
        ArrayNode docNodes = Json.arr();
        ArrayNode docEdges = Json.arr();
        for (int index = 0; index < sizes.length; index += 1) {
            ObjectNode part = chain(sizes[index], index == 0 ? "n" : "c" + index + "_");
            part.get("nodes").forEach(docNodes::add);
            part.get("edges").forEach(docEdges::add);
        }
        return plainDoc(docNodes, docEdges);
    }

    /** 与 {@code partitionGraph} 内部同构的邻接表（只为给 {@code splitComponent} 造入参）。 */
    public static AuditPartition.Adjacency adjacency(JsonNode document) {
        return AuditPartition.adjacency(document);
    }

    /** golden 的 {@code indexRecord}：模型来源、行数、内容节点、funcId 表与逐节点内容。 */
    public static String indexRecord(GraphAudit.ContentIndex index, String... ids) {
        ObjectNode record = Json.obj();
        record.put("modelSource", index.modelSource());
        record.put("rowCount", index.rowCount());
        record.set("contentNodeIds", textArray(index.contentNodeIds()));
        record.set("funcIdOf", index.funcIdOfJson());
        // Object.fromEntries(ids.map(...)) 建的是**普通对象**，纯数字 id 同样被 V8 提前并按数值排序
        Map<String, JsonNode> content = new LinkedHashMap<>();
        Map<String, JsonNode> hasContent = new LinkedHashMap<>();
        for (String id : ids) {
            content.put(id, index.contentOf(id).toJson());
            hasContent.put(id, BooleanNode.valueOf(index.hasContent(id)));
        }
        record.set("content", jsOrdered(content));
        record.set("hasContent", jsOrdered(hasContent));
        return Json.stringify(record);
    }

    /** 按 V8 的对象键序（数组索引键提前且数值升序，其余保持插入序）重排一个映射。 */
    private static ObjectNode jsOrdered(Map<String, JsonNode> entries) {
        ObjectNode result = Json.obj();
        for (String key : JsonValues.jsObjectKeys(entries.keySet())) {
            result.set(key, entries.get(key));
        }
        return result;
    }

    /**
     * golden 的 {@code partitionFull}：连节点 id 与边 id 一起记。
     *
     * <p>id 记的是<b>原值</b>而不是 {@code String(id)}：JS 的 {@code JSON.stringify} 会把数组里的
     * {@code undefined} 元素写成 {@code null}，于是「节点没有 id」在 golden 里是 {@code [null]}
     * （见 {@code partition.twoMediumComponents}）。
     */
    public static String partitionFull(List<AuditPartition.Partition> partitions) {
        ArrayNode result = Json.arr();
        for (AuditPartition.Partition partition : partitions) {
            ObjectNode record = Json.obj();
            record.put("index", partition.index());
            ArrayNode nodeIds = Json.arr();
            partition.nodes().forEach(item -> nodeIds.add(rawId(item)));
            record.set("nodeIds", nodeIds);
            ArrayNode internalEdgeIds = Json.arr();
            partition.internalEdges().forEach(item -> internalEdgeIds.add(rawId(item)));
            record.set("internalEdgeIds", internalEdgeIds);
            ArrayNode external = Json.arr();
            partition.externalEdges().forEach(item -> external.add(item.toJson()));
            record.set("externalEdges", external);
            result.add(record);
        }
        return Json.stringify(result);
    }

    /** {@code JSON.stringify} 口径下的 {@code item.id}：键缺失（JS 的 undefined）折成 JSON null。 */
    private static JsonNode rawId(JsonNode item) {
        JsonNode id = item.get("id");
        return id == null || id.isMissingNode() ? NullNode.getInstance() : id.deepCopy();
    }

    /** golden 的 {@code partitionSummary}：只记形状（大规模切分的逐条 id 会让 golden 涨到 MB 级）。 */
    public static String partitionSummary(List<AuditPartition.Partition> partitions) {
        ObjectNode record = Json.obj();
        record.put("count", partitions.size());
        record.set("sizes", intArray(partitions.stream().map(item -> item.nodes().size()).toList()));
        record.set("internalCounts",
                intArray(partitions.stream().map(item -> item.internalEdges().size()).toList()));
        record.set("externalCounts",
                intArray(partitions.stream().map(item -> item.externalEdges().size()).toList()));
        record.put("singles", partitions.stream().filter(item -> item.nodes().size() == 1).count());
        return Json.stringify(record);
    }

    /** golden 的 {@code invariants}：节点不重不漏、边守恒（批内边 + 跨批边/2 === 总边数）。 */
    public static String invariants(JsonNode document, List<AuditPartition.Partition> partitions) {
        List<String> ids = new ArrayList<>();
        int internal = 0;
        int external = 0;
        for (AuditPartition.Partition partition : partitions) {
            partition.nodes().forEach(item -> ids.add(JsonValues.jsString(item.get("id"))));
            internal += partition.internalEdges().size();
            external += partition.externalEdges().size();
        }
        ObjectNode record = Json.obj();
        record.put("nodesCovered", ids.size() == GraphAudit.nodesOf(document).size());
        record.put("nodesUnique", new LinkedHashSet<>(ids).size() == ids.size());
        record.put("edgesConserved", internal + external / 2.0 == GraphAudit.edgesOf(document).size());
        record.put("internal", internal);
        record.put("external", external);
        return Json.stringify(record);
    }

    // ── 小工具 ──

    public static ArrayNode textArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    public static ArrayNode array(Object... items) {
        ArrayNode result = Json.arr();
        for (Object item : items) {
            result.add(value(item));
        }
        return result;
    }

    private static ArrayNode intArray(List<Integer> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    private static void applyPairs(ObjectNode target, Object... pairs) {
        for (int index = 0; index < pairs.length; index += 2) {
            target.set(String.valueOf(pairs[index]), value(pairs[index + 1]));
        }
    }

    /** Java 字面量 → JSON 节点；{@code null} 是 JSON {@code null}，要表达 undefined 就别把键传进来。 */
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
        if (raw instanceof Integer number) {
            return IntNode.valueOf(number);
        }
        if (raw instanceof Double number) {
            return DoubleNode.valueOf(number);
        }
        throw new IllegalArgumentException("unsupported fixture value: " + raw.getClass());
    }
}
