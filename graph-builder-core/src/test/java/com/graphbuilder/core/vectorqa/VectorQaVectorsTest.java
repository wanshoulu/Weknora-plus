package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.rows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.texts;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A5 段：{@code vectors} 7 例 —— f32 小端的写盘与读回。
 *
 * <p>四条必须钉住的口径：
 * <ul>
 *   <li><b>小端 + 单精度</b>：{@code Buffer.writeFloatLE} 与
 *       {@link java.nio.ByteOrder#LITTLE_ENDIAN} 的 {@code putFloat} 逐字节相同，
 *       {@code writeReadRoundtrip} 直接比整份文件的 sha256 与前 24 字节的十六进制；</li>
 *   <li><b>窄化发生在写盘那一刻</b>：{@code 0.1} 落盘再读回是
 *       {@code 0.10000000149011612}，与原值<b>不</b>相等（{@code f32NarrowingRoundsToNearest}）。
 *       相似度阈值是按这个精度调的，谁要是把 float 改成 double 存，这条就红；</li>
 *   <li><b>{@code -0} / {@code NaN} / {@code Infinity} 都要活着过一趟</b>：负零的符号位、
 *       NaN 的载荷、以及超过 float 上限的值（{@code 3.4028235e38} 会被夹到
 *       {@code 3.4028234663852886e+38}）都是真实语料里出现过的（余弦相似度算出来的
 *       {@code -0}、缺失向量的占位）。这三个值 <b>JSON 装不下</b>
 *       （{@code JSON.stringify} 分别给 {@code 0} / {@code null} / {@code null}），
 *       所以 golden 的 {@code args} 里把它们写成字符串、{@code result} 里用
 *       {@code String(v)}（= {@link JsNumbers#toString}）；</li>
 *   <li><b>索引缺失 = 尚未向量化</b>：{@code readVectors} 返回 {@code null} 而<b>不是</b>抛
 *       （{@code readVectorsMissingIndexIsNull}），调用方据此决定要不要触发向量化；
 *       而索引在、字节数对不上则是<b>硬错</b>（{@code readVectorsLengthMismatchThrows}）。</li>
 * </ul>
 */
@DisplayName("vector-qa 存储层 A5：f32 小端向量文件（7 例）")
class VectorQaVectorsTest {

    private static final String SECTION = "vectors";

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    @TempDir
    Path tempDir;

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    private Path sandbox(String label) throws IOException {
        Path dir = tempDir.resolve(label);
        Files.createDirectories(dir);
        return dir;
    }

    private static String hex(byte[] bytes, int length) {
        StringBuilder out = new StringBuilder(length * 2);
        for (int index = 0; index < length; index++) {
            int unsigned = bytes[index] & 0xFF;
            out.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0F]);
        }
        return out.toString();
    }

    /** {@code Array.from(float32Array, (v) => String(v))}：JS 与 Java 都是 ECMA 最短往返表示。 */
    private static ArrayNode jsStrings(float[] data) {
        ArrayNode out = Json.arr();
        for (float value : data) {
            out.add(JsNumbers.toString(value));
        }
        return out;
    }

    private static ArrayNode keyOrder(JsonNode node) {
        ArrayNode out = Json.arr();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    private static void write(Path dir, JsonNode args) {
        VectorQaGolden.store(dir).writeVectors(dir, args.path("dim").asInt(), texts(args), rows(args));
    }

    @Test
    @DisplayName("写读往返：整份字节的 sha256 + 前 24 字节十六进制 + 索引键序 + 解回的每个分量")
    void writeReadRoundtrip() throws IOException {
        JsonNode args = args(SECTION, "writeReadRoundtrip");
        Path dir = sandbox("roundtrip");
        write(dir, args);
        byte[] bytes = Files.readAllBytes(VectorQaStore.vectorsFile(dir));
        String indexJson = Files.readString(VectorQaStore.vectorsIndexFile(dir));
        VectorQaVectors.Vectors back = VectorQaGolden.store(dir).readVectors(dir);

        ObjectNode out = Json.obj();
        out.put("byteLength", bytes.length);
        out.put("sha256", VectorQaIds.sha256Hex(bytes));
        out.put("hexFirst24", hex(bytes, 24));
        out.put("indexJson", indexJson);
        out.set("indexKeyOrder", keyOrder(Json.read(indexJson)));
        ObjectNode roundtrip = Json.obj();
        roundtrip.put("dim", back.dim());
        roundtrip.put("count", back.count());
        ArrayNode items = Json.arr();
        back.texts().forEach(items::add);
        roundtrip.set("texts", items);
        roundtrip.set("data", jsStrings(back.data()));
        out.set("roundtrip", roundtrip);
        assertCase(SECTION, "writeReadRoundtrip", out);

        // 维度 × 行数 × 4 字节，且 data 长度恒为 dim * count（行主序）
        assertThat(bytes).hasSize(back.dim() * back.count() * VectorQaVectors.BYTES_PER_COMPONENT);
        assertThat(back.data()).hasSize(back.dim() * back.count());
        // -0 的符号位必须保住：第 2 行第 1 个分量是 -0.0f（1/(-0.0f) == -Infinity）
        assertThat(1.0d / back.data()[back.dim()]).as("-0 的符号位").isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(Float.isNaN(back.data()[2 * back.dim()])).as("NaN 原样保留").isTrue();
        assertThat(back.data()[2 * back.dim() + 1]).as("Infinity 原样保留").isEqualTo(Float.POSITIVE_INFINITY);
    }

    @Test
    @DisplayName("空文本集：0 字节的 vectors.f32 + count=0 的索引，读回是空 data")
    void emptyTexts() throws IOException {
        JsonNode args = args(SECTION, "emptyTextsWritesZeroBytes");
        Path dir = sandbox("empty");
        write(dir, args);
        VectorQaVectors.Vectors back = VectorQaGolden.store(dir).readVectors(dir);

        ObjectNode out = Json.obj();
        out.put("byteLength", Files.size(VectorQaStore.vectorsFile(dir)));
        out.put("indexJson", Files.readString(VectorQaStore.vectorsIndexFile(dir)));
        ObjectNode roundtrip = Json.obj();
        roundtrip.put("dim", back.dim());
        roundtrip.put("count", back.count());
        roundtrip.put("dataLength", back.data().length);
        out.set("roundtrip", roundtrip);
        assertCase(SECTION, "emptyTextsWritesZeroBytes", out);
        assertThat(back.data()).isEmpty();
    }

    @Test
    @DisplayName("维度校验：行长度不符 / 行是 null，文案是「第 N 行向量维度 X ≠ D」（N 从 0 起）")
    void dimensionChecks() throws IOException {
        JsonNode mismatch = args(SECTION, "dimMismatchThrows");
        Path mismatchDir = sandbox("dim");
        assertThrows(SECTION, "dimMismatchThrows",
                () -> write(mismatchDir, mismatch));
        assertThat(Files.exists(VectorQaStore.vectorsFile(mismatchDir)))
                .as("校验在写盘之前 ⇒ 目录里不留半截向量文件")
                .isFalse();

        JsonNode nullRow = args(SECTION, "nullRowThrows");
        Path nullDir = sandbox("null-row");
        assertThrows(SECTION, "nullRowThrows", () -> write(nullDir, nullRow));
        assertThat(rows(nullRow).get(0)).as("args 里那一行确实是 null").isNull();
    }

    @Test
    @DisplayName("读回：索引缺失返回 null；索引与字节数不符则抛「向量文件长度与索引不一致」")
    void readVectorsGuards() throws IOException {
        Path missing = sandbox("no-index");
        ObjectNode out = Json.obj();
        out.putNull("result");
        assertThat(VectorQaGolden.store(missing).readVectors(missing)).isNull();
        assertCase(SECTION, "readVectorsMissingIndexIsNull", out);

        JsonNode args = args(SECTION, "readVectorsLengthMismatchThrows");
        Path dir = sandbox("length-mismatch");
        ObjectNode written = Json.obj();
        written.put("dim", args.path("dim").asInt());
        ArrayNode items = Json.arr().add("a");
        written.set("texts", items);
        ArrayNode row = Json.arr().add(1).add(2).add(3).add(4);
        ArrayNode matrix = Json.arr().add(row);
        written.set("rows", matrix);
        write(dir, written);
        // 手工把索引改成 count=2（文件里只有 1 行）：模拟「维度改过」与「半截文件」
        ObjectNode tampered = Json.obj();
        tampered.put("dim", args.path("dim").asInt());
        tampered.put("count", args.path("count").asInt());
        tampered.set("texts", Json.arr().add("a").add("b"));
        Files.writeString(VectorQaStore.vectorsIndexFile(dir), Json.write(tampered));
        assertThrows(SECTION, "readVectorsLengthMismatchThrows",
                () -> VectorQaGolden.store(dir).readVectors(dir));
    }

    @Test
    @DisplayName("窄化：0.1 落盘再读回是 0.10000000149011612，与原值不相等")
    void f32Narrowing() throws IOException {
        JsonNode args = args(SECTION, "f32NarrowingRoundsToNearest");
        Path dir = sandbox("narrow");
        ObjectNode written = Json.obj();
        written.put("dim", 1);
        written.set("texts", Json.arr().add("a"));
        written.set("rows", Json.arr().add(Json.arr().add(args.path("value").doubleValue())));
        write(dir, written);
        VectorQaVectors.Vectors back = VectorQaGolden.store(dir).readVectors(dir);

        ObjectNode out = Json.obj();
        Json.putNumber(out, "asDouble", back.data()[0]);
        out.put("equalsOriginal", (double) back.data()[0] == args.path("value").doubleValue());
        assertCase(SECTION, "f32NarrowingRoundsToNearest", out);
        assertThat(out.get("equalsOriginal").booleanValue())
                .as("单精度存不下 0.1 ⇒ 相似度阈值必须按 f32 的误差留余量")
                .isFalse();
    }

    @Test
    @DisplayName("索引的形状：{dim, count, texts} 三键、键序固定、紧凑无尾换行")
    void indexShape() {
        ObjectNode index = VectorQaVectors.index(1024, List.of("开户网点查询", "查看卡号"));
        assertThat(Json.write(index))
                .isEqualTo("{\"dim\":1024,\"count\":2,\"texts\":[\"开户网点查询\",\"查看卡号\"]}");
        assertThat(VectorQaVectors.index(4, null).get("count").asInt()).as("texts 为 null 时 count=0").isZero();
    }
}
