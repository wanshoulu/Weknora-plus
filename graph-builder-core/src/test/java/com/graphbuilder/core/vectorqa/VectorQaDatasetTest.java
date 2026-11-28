package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.dataset;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.isNegativeZero;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.numStrings;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.vectors;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F1 段：{@code buildDataset} 13 例 —— {@code tools/vector-qa/checks.js} 数值核的<b>入口</b>。
 *
 * <p>这一类钉的是「float32 读入 → float64 归一化」这条链上的每一处 JS 特有行为，
 * 逐条见 {@link VectorQaDataset} 的类注释。四条最值得单说的：
 * <ul>
 *   <li><b>{@code buildDatasetFloat32WidenedToFloat64}</b>：{@code 1e-45} 是 float32 的最小
 *       次正规数，Java 若把累加写成 {@code float * float} 会得到 {@code 0} ⇒ 整行被判
 *       「范数为 0」抛错，而 Node 归一化后是 {@code 1}。<b>一条用例同时钉住「不抛」与「值是 1」</b>；</li>
 *   <li><b>{@code buildDatasetDuplicateVectorTextLastRowWins}</b>：{@code new Map(texts.map(...))}
 *       在重名时留<b>大</b>行号。正常语料不会有重名，但语义一旦被改成「首个胜出」，
 *       下游 {@code row} 就错、余弦全错，所以照样对拍；</li>
 *   <li><b>{@code buildDatasetZeroDimThrowsEvenWhenLengthMatches}</b>：{@code !dim} 在
 *       {@code data.length !== M * dim} <b>之前</b>短路，所以 {@code dim = 0} 且长度恰好也是
 *       0（{@code 0 === 0 * 0}）时<b>仍然抛</b>，文案是「0 ≠ 0 × 0」。把两个条件的次序换掉，
 *       这一例就从「抛」变成「返回一个空数据集」；</li>
 *   <li><b>两处「范数为 0」文案不可合并</b>：{@code buildDataset} 的带出问题的文本
 *       （{@code 向量范数为 0：全零向量}），{@link VectorQaMaths#normalizeVector} 的不带
 *       （{@code 向量范数为 0}）。golden 里两条<b>都</b>是逐字比对的域内错误。</li>
 * </ul>
 *
 * <p>另含 {@value #JAVA_ONLY} 个 <b>Java-only 断言</b>：golden 比的是「产物字面量」，
 * 而 Java 侧新引入的封装（不可变视图、{@code Item.toJson()} 的数字类型、{@code names()}
 * 的插入序）在 Node 那边没有对应物，只能自己钉。
 */
@DisplayName("vector-qa 数值核 F1：buildDataset（13 例 + 6 个 Java-only 断言）")
class VectorQaDatasetTest {

    private static final String SECTION = "maths";

    /** 本类负责的前缀：F1 的 13 例全部以 {@code buildDataset} 开头（F2–F9 归 {@code VectorQaMathsTest}）。 */
    private static final String[] PREFIXES = {"buildDataset"};

    private static final int COVERED_COUNT = 13;

    private static final int JAVA_ONLY = 6;

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertPrefixCovered(SECTION, COVERED_COUNT, PREFIXES);
    }

    /** 生成器的 {@code normsOf(ds, dim)}：钉「归一化确实做了」，也钉「累加序是从左到右」。 */
    private static double[] normsOf(VectorQaDataset ds) {
        double[] norms = new double[ds.m()];
        for (int r = 0; r < ds.m(); r++) {
            double sum = 0;
            for (int d = 0; d < ds.dim(); d++) {
                double value = ds.u()[r * ds.dim() + d];
                sum += value * value;
            }
            norms[r] = Math.sqrt(sum);
        }
        return norms;
    }

    /** {@code Array.from(ds.names.entries())} → 二元组数组（{@code Map} 的遍历序 = 插入序）。 */
    private static ArrayNode namesEntries(VectorQaDataset ds) {
        ArrayNode out = Json.arr();
        ds.names().forEach((id, name) -> {
            ArrayNode pair = Json.arr();
            pair.add(id);
            pair.add(name);
            out.add(pair);
        });
        return out;
    }

    /** {@code ds.items.map((it) => [it.idx, it.id, it.row])}。 */
    private static ArrayNode itemTriples(VectorQaDataset ds) {
        ArrayNode out = Json.arr();
        ds.items().forEach(item -> {
            ArrayNode triple = Json.arr();
            triple.add(item.idx());
            triple.add(item.id());
            triple.add(item.row());
            out.add(triple);
        });
        return out;
    }

    private static ArrayNode itemObjects(VectorQaDataset ds) {
        ArrayNode out = Json.arr();
        ds.items().forEach(item -> out.add(item.toJson()));
        return out;
    }

    // ── 13 例 golden 对拍 ──

    @Test
    @DisplayName("基本形状：dim / M / U 长度 / U 的每个分量 / 每行范数 / records 的 ID / names 的条目序")
    void buildDatasetBasicShape() {
        String name = "buildDatasetBasicShape";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("dim", ds.dim());
        out.put("M", ds.m());
        out.put("uLength", ds.u().length);
        out.set("u", numStrings(ds.u()));
        out.set("norms", numStrings(normsOf(ds)));
        ArrayNode recordIds = Json.arr();
        ds.records().forEach(record -> recordIds.add(record.id()));
        out.set("recordIds", recordIds);
        out.set("names", namesEntries(ds));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("条目携带文本元数据：items 的完整形状 + itemKeys 的键序（idx…row 八个键）")
    void buildDatasetItemsCarryTextMetadata() {
        String name = "buildDatasetItemsCarryTextMetadata";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.set("items", itemObjects(ds));
        out.set("itemKeys", keyOrder(ds.items().get(0).toJson()));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("红线 #2：data 是 float32（0.1 的真值 0.10000000149011612），但 n 与 U 都在 double 里算")
    void buildDatasetFloat32WidenedToFloat64() {
        String name = "buildDatasetFloat32WidenedToFloat64";
        JsonNode caseArgs = args(SECTION, name);
        VectorQaDataset ds = dataset(caseArgs);
        ObjectNode out = Json.obj();
        out.put("float32OfPointOne", JsNumbers.toString((double) vectors(caseArgs).data()[0]));
        out.set("u", numStrings(ds.u()));
        out.put("subnormalKept", JsNumbers.toString(ds.u()[1]));
        out.set("norms", numStrings(normsOf(ds)));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("跨 ID 的相同文本各算一个条目但共用一行向量（rowOf 是 text → row）")
    void buildDatasetSharedTextAcrossIdsReusesRow() {
        String name = "buildDatasetSharedTextAcrossIdsReusesRow";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("M", ds.m());
        out.set("items", itemTriples(ds));
        out.set("names", namesEntries(ds));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("去重表里重名文本：后者覆盖前者（new Map(texts.map((t, r) => [t, r]))）")
    void buildDatasetDuplicateVectorTextLastRowWins() {
        String name = "buildDatasetDuplicateVectorTextLastRowWins";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("M", ds.m());
        out.put("row", ds.items().get(0).row());
        out.set("u", numStrings(ds.u()));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("rec.name 缺失 ⇒ items[].name 与 names 都是空串（rec.name || ''）")
    void buildDatasetNameFallbackToEmpty() {
        String name = "buildDatasetNameFallbackToEmpty";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("itemName", ds.items().get(0).name());
        out.set("names", namesEntries(ds));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("ids 与 texts 都空、dim 非 0 ⇒ 合法：U 长度 0、items 空、names 空、records 空")
    void buildDatasetEmptyIdsAndTexts() {
        String name = "buildDatasetEmptyIdsAndTexts";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.put("dim", ds.dim());
        out.put("M", ds.m());
        out.put("uLength", ds.u().length);
        out.put("items", ds.items().size());
        out.set("names", namesEntries(ds));
        out.put("recordCount", ds.records().size());
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("红线 #7：float32 的 -0 除以正范数还是 -0 ⇒ U[0] 内部是负零，产物里写成 \"0\"")
    void buildDatasetNegativeZeroComponentStaysNegativeZero() {
        String name = "buildDatasetNegativeZeroComponentStaysNegativeZero";
        VectorQaDataset ds = dataset(args(SECTION, name));
        ObjectNode out = Json.obj();
        out.set("u", numStrings(ds.u()));
        out.put("uZeroIsNegative", isNegativeZero(ds.u()[0]));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("data.length ≠ M × dim ⇒ 文案里三个数都要对（2 ≠ 1 × 3）")
    void buildDatasetLengthMismatchThrows() {
        String name = "buildDatasetLengthMismatchThrows";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> dataset(caseArgs));
    }

    @Test
    @DisplayName("!dim 先短路 ⇒ 长度恰好也是 0 时照样抛，文案是「0 ≠ 0 × 0」")
    void buildDatasetZeroDimThrowsEvenWhenLengthMatches() {
        String name = "buildDatasetZeroDimThrowsEvenWhenLengthMatches";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> dataset(caseArgs));
    }

    @Test
    @DisplayName("全零行 ⇒ 向量范数为 0：<text>（文案带出问题的文本）")
    void buildDatasetZeroNormThrows() {
        String name = "buildDatasetZeroNormThrows";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> dataset(caseArgs));
    }

    @Test
    @DisplayName("红线 #3：判据是 !(n > 0) 而不是 n === 0 ⇒ 含 NaN 的行与全零行走同一条")
    void buildDatasetNaNNormThrows() {
        String name = "buildDatasetNaNNormThrows";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> dataset(caseArgs));
    }

    @Test
    @DisplayName("条目文本不在去重表里 ⇒ 文本缺少向量：<text>")
    void buildDatasetMissingTextVectorThrows() {
        String name = "buildDatasetMissingTextVectorThrows";
        JsonNode caseArgs = args(SECTION, name);
        assertThrows(SECTION, name, () -> dataset(caseArgs));
    }

    // ── Java-only 断言（Node 那边没有对应物）──

    @Test
    @DisplayName("Java-only：三个集合访问器都是不可变视图，u() 恒是同一个扁平数组（qOff 寻址靠它）")
    void javaOnlyViewsAreUnmodifiableAndBufferIsShared() {
        VectorQaDataset ds = dataset(args(SECTION, "buildDatasetBasicShape"));
        assertThatThrownBy(() -> ds.items().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ds.records().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ds.names().put("C", "丙")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(ds.u()).isSameAs(ds.u());
        assertThat(ds.u()).hasSize(ds.m() * ds.dim());
    }

    @Test
    @DisplayName("Java-only：Item.toJson() 的 idx 与 row 是 JSON 数字而不是串，八个键齐全且有序")
    void javaOnlyItemJsonUsesNumbersForIndexes() {
        VectorQaDataset ds = dataset(args(SECTION, "buildDatasetItemsCarryTextMetadata"));
        ObjectNode json = ds.items().get(2).toJson();
        assertThat(json.path("idx").isNumber()).isTrue();
        assertThat(json.path("row").isNumber()).isTrue();
        assertThat(Json.write(keyOrder(json)))
                .isEqualTo("[\"idx\",\"id\",\"name\",\"text\",\"kind\",\"kinds\",\"fields\",\"row\"]");
        assertThat(json.path("kinds").isArray()).isTrue();
        assertThat(json.path("fields").isArray()).isTrue();
    }

    @Test
    @DisplayName("Java-only：归一化后每行的范数是 1（在 double 的舍入误差内），且不是靠夹取得来的")
    void javaOnlyEveryRowHasUnitNorm() {
        VectorQaDataset ds = dataset(args(SECTION, "buildDatasetBasicShape"));
        for (double norm : normsOf(ds)) {
            assertThat(Math.abs(norm - 1.0d)).isLessThan(1.0e-15d);
        }
        assertThat(ds.u()[2]).as("第三个分量归一化后仍带符号").isGreaterThan(0.96d);
    }

    @Test
    @DisplayName("Java-only：names 的 Map 在同 ID 重复时保「首次插入的位置 + 最后一次的名」（JS Map 同口径）")
    void javaOnlyNamesKeepFirstPositionAndLastValueOnDuplicateId() {
        JsonNode caseArgs = args(SECTION, "buildDatasetBasicShape");
        ObjectNode withDuplicate = caseArgs.deepCopy();
        ArrayNode ids = (ArrayNode) withDuplicate.get("ids");
        ObjectNode again = ids.get(0).deepCopy();
        again.put("name", "甲改");
        ids.add(again);
        VectorQaDataset ds = dataset(withDuplicate);
        assertThat(ds.names()).containsExactly(Map.entry("A", "甲改"), Map.entry("B", "乙"));
        assertThat(ds.items()).hasSize(5);
    }

    @Test
    @DisplayName("Java-only：float32 的次正规数在 data 里逐位保留（没有被 flush 成 0）")
    void javaOnlySubnormalFloat32SurvivesNarrowing() {
        JsonNode caseArgs = args(SECTION, "buildDatasetFloat32WidenedToFloat64");
        float[] data = vectors(caseArgs).data();
        assertThat(data).hasSize(2);
        assertThat(Float.floatToRawIntBits(data[1])).isEqualTo(Float.floatToRawIntBits(Float.MIN_VALUE));
        assertThat((double) data[0]).isEqualTo(Double.parseDouble("0.10000000149011612"));
    }

    @Test
    @DisplayName("Java-only：三条域内文案逐字钉住，且都是 IllegalStateException（本域的既有约定）")
    void javaOnlyErrorMessagesAndTypes() {
        assertThatThrownBy(() -> dataset(args(SECTION, "buildDatasetLengthMismatchThrows")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("向量数据长度不一致：2 ≠ 1 × 3");
        assertThatThrownBy(() -> dataset(args(SECTION, "buildDatasetZeroNormThrows")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("向量范数为 0：全零向量");
        assertThatThrownBy(() -> dataset(args(SECTION, "buildDatasetMissingTextVectorThrows")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("文本缺少向量：没有向量的文本");
    }
}
