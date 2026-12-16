package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 词表 golden 夹具：装载 {@code parity/milvus-lexicon-golden.json} 并逐用例对拍。
 *
 * <p>与 {@link VectorStoreGolden} 的分工：那边钉的是「Node 实现 → Java 移植」的等价性
 * （golden 由 {@code parity/dump-vectorstore.js} 在 Node 侧实跑产出）；词表 collection 是
 * <b>Java 侧新增能力、没有 Node 对应物</b>，因此这份 golden 钉的是「建表载荷与实体键序
 * 这两个<b>对服务端的冻结契约</b>不被无意改动」——载荷错一个字节，服务端建出来的 schema
 * 就与 docs/07 §3.6 不同，而下一次 {@code ensure} 才会以 {@code MILVUS_SCHEMA_MISMATCH} 暴露。
 *
 * <p><b>重算方式</b>（改了 schema 或字段映射后必须重跑并<b>逐字复核 diff</b>）：
 * <pre>
 * mvn -pl graph-builder-core test -Dtest='LexiconRowsTest,MilvusLexiconStoreTest' \
 *     -DlexiconGoldenDump=graph-builder-core/src/test/resources/parity/milvus-lexicon-golden.json
 * </pre>
 * 给了 {@code -DlexiconGoldenDump} 就只记录不比对，{@code @AfterAll} 时把全量写回该路径。
 */
public final class LexiconGolden {

    private static final String RESOURCE = "/parity/milvus-lexicon-golden.json";

    private static final String DUMP_PROPERTY = "lexiconGoldenDump";

    private static final Map<String, Map<String, JsonNode>> DUMPED = new LinkedHashMap<>();

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private LexiconGolden() {
    }

    private static boolean dumping() {
        String path = System.getProperty(DUMP_PROPERTY);
        return path != null && !path.isBlank();
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = LexiconGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应存在（重算方式见 LexiconGolden 类注释）", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /** 一段 golden（如 {@code lexiconSchema}）。 */
    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /**
     * 整体对拍一个用例，并登记「已覆盖」。
     *
     * <p>用 {@link Json#stringify} 而不是 {@link Json#write}：两侧浮点字面量口径要一致
     * （{@code scene_index} 与占位向量都走 {@code Json.putNumber} 的整值形态）。
     */
    public static void assertCase(String section, String name, JsonNode actual) {
        if (dumping()) {
            DUMPED.computeIfAbsent(section, key -> new LinkedHashMap<>()).put(name, actual);
            return;
        }
        assertThat(Json.stringify(actual))
                .as("%s.%s", section, name)
                .isEqualTo(Json.stringify(section(section).path(name)));
        markCovered(section, name);
    }

    /** 执行 action，把结果按 {@code {result}} / {@code {error}} 形状写进载荷（键序固定为先 result/error）。 */
    public static ObjectNode outcome(Supplier<JsonNode> action) {
        ObjectNode payload = Json.obj();
        try {
            JsonNode value = action.get();
            payload.set("result", value == null ? Json.mapper().getNodeFactory().nullNode() : value);
        } catch (RuntimeException error) {
            payload.set("error", VectorStoreGolden.shapeError(error));
        }
        return payload;
    }

    public static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 段守卫：用例数与 golden 自带的 {@code caseCounts} 一致，且每个用例都被断言过。
     *
     * <p>两条都得查：前者防「golden 里少了一段」，后者防「测试里少写了一个 assertCase」——
     * 少写用例时两边都还是绿的（{@link VectorStoreGolden} 的同型坑）。
     */
    public static void assertSectionCovered(String... sections) {
        if (dumping()) {
            return;
        }
        for (String section : sections) {
            int expected = loadGolden().path("caseCounts").path(section).asInt(-1);
            assertThat(section(section).size())
                    .as("golden.%s 的用例数应与 caseCounts 一致", section)
                    .isEqualTo(expected);
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!COVERED.getOrDefault(section, Set.of()).contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
        }
    }

    /**
     * dump 模式的收尾：把本轮记录到的用例<b>合并</b>进目标文件（连同 {@code caseCounts}）。
     *
     * <p>合并而不是覆盖：两个测试类各自只产出自己那几段，只跑其中一个类时不能把另一段抹掉。
     * 每个测试类在 {@code @AfterAll} 里调一次（本类不是测试类，JUnit 不会自动触发）。
     */
    public static void flushDump() {
        if (!dumping() || DUMPED.isEmpty()) {
            return;
        }
        Path target = Path.of(System.getProperty(DUMP_PROPERTY));
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            ObjectNode root = Files.exists(target)
                    ? (ObjectNode) Json.mapper().readTree(Files.readString(target, StandardCharsets.UTF_8))
                    : Json.obj();
            DUMPED.forEach((section, cases) -> root.set(section, Json.mapper().valueToTree(cases)));
            ObjectNode counts = root.get("caseCounts") instanceof ObjectNode existing
                    ? existing : Json.obj();
            DUMPED.forEach((section, cases) -> counts.put(section, cases.size()));
            root.set("caseCounts", counts);
            // caseCounts 提到首键：与既有 golden 的可读性口径一致（先看段规模再看内容）
            ObjectNode ordered = Json.obj();
            ordered.set("caseCounts", counts);
            root.fields().forEachRemaining(entry -> {
                if (!"caseCounts".equals(entry.getKey())) {
                    ordered.set(entry.getKey(), entry.getValue());
                }
            });
            Files.writeString(target, Json.writePretty(ordered) + System.lineSeparator(), StandardCharsets.UTF_8);
            DUMPED.clear();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
