package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A6 段：{@code jsonl} 7 例 —— 质检明细文件的行式 JSON。
 *
 * <p>三条口径：
 * <ul>
 *   <li><b>行序 = 键序 = 紧凑</b>：{@code rows.map(JSON.stringify).join('\n')}，一行一个对象、
 *       无缩进、末尾<b>恰好一个</b>换行；空表写出的是 <b>0 字节</b>而不是一个换行
 *       （{@code emptyRowsWritesZeroBytes}）；</li>
 *   <li><b>读时跳过空行</b>（{@code split('\n').filter(Boolean)}），所以「文件存在但为空」
 *       得到<b>空列表</b>，而「文件不存在」得到 {@code null} —— 这两者在路由层分别对应
 *       「跑完了但没有命中」与「这一项还没跑」，混了就会让前端少显示一个检查项
 *       （{@code readEmptyFileIsEmptyList} vs {@code readMissingFileIsNull}）；</li>
 *   <li><b>坏行是硬错</b>：{@code JSON.parse} 抛 SyntaxError，Java 侧是
 *       {@link java.io.UncheckedIOException}（{@link Json#parseStrict}），文案天然不同
 *       ⇒ 按夹具口径只比「抛了没有」。</li>
 * </ul>
 */
@DisplayName("vector-qa 存储层 A6：JSONL 明细（7 例）")
class VectorQaJsonlTest {

    private static final String SECTION = "jsonl";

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

    private static List<JsonNode> rows(JsonNode args, String field) {
        List<JsonNode> rows = new ArrayList<>();
        args.path(field).forEach(rows::add);
        return rows;
    }

    private static ArrayNode array(List<JsonNode> rows) {
        ArrayNode out = Json.arr();
        rows.forEach(out::add);
        return out;
    }

    @Test
    @DisplayName("写：空表 0 字节、单行带一个尾换行、多行保持键序与紧凑")
    void writeShapes() throws IOException {
        JsonNode empty = args(SECTION, "emptyRowsWritesZeroBytes");
        Path emptyDir = sandbox("empty");
        Path emptyFile = emptyDir.resolve("nearest.jsonl");
        VectorQaGolden.store(emptyDir).writeJsonl(emptyFile, rows(empty, "rows"));
        ObjectNode emptyOut = Json.obj();
        emptyOut.put("bytes", Files.size(emptyFile));
        emptyOut.put("text", Files.readString(emptyFile));
        emptyOut.set("readBack", array(VectorQaGolden.store(emptyDir).readJsonl(emptyFile)));
        assertCase(SECTION, "emptyRowsWritesZeroBytes", emptyOut);

        JsonNode single = args(SECTION, "singleRowHasTrailingNewline");
        Path singleDir = sandbox("single");
        Path singleFile = singleDir.resolve("nearest.jsonl");
        VectorQaGolden.store(singleDir).writeJsonl(singleFile, rows(single, "rows"));
        ObjectNode singleOut = Json.obj();
        singleOut.put("text", Files.readString(singleFile));
        singleOut.set("readBack", array(VectorQaGolden.store(singleDir).readJsonl(singleFile)));
        assertCase(SECTION, "singleRowHasTrailingNewline", singleOut);

        JsonNode ordered = args(SECTION, "keepsKeyOrderAndCompactness");
        Path orderedDir = sandbox("order");
        Path orderedFile = orderedDir.resolve("nearest.jsonl");
        VectorQaGolden.store(orderedDir).writeJsonl(orderedFile, rows(ordered, "rows"));
        ObjectNode orderedOut = Json.obj();
        orderedOut.put("text", Files.readString(orderedFile));
        orderedOut.set("readBack", array(VectorQaGolden.store(orderedDir).readJsonl(orderedFile)));
        assertCase(SECTION, "keepsKeyOrderAndCompactness", orderedOut);
    }

    @Test
    @DisplayName("读：跳过空行；文件不存在是 null；空文件是空列表（两者语义不同）")
    void readShapes() throws IOException {
        JsonNode blanks = args(SECTION, "readSkipsBlankLines");
        Path blankDir = sandbox("blank");
        Path blankFile = blankDir.resolve("x.jsonl");
        Files.writeString(blankFile, blanks.path("text").asText(), StandardCharsets.UTF_8);
        ObjectNode blankOut = Json.obj();
        blankOut.set("rows", array(VectorQaGolden.store(blankDir).readJsonl(blankFile)));
        assertCase(SECTION, "readSkipsBlankLines", blankOut);

        Path missingDir = sandbox("missing");
        ObjectNode missingOut = Json.obj();
        List<JsonNode> missing = VectorQaGolden.store(missingDir)
                .readJsonl(missingDir.resolve(args(SECTION, "readMissingFileIsNull").path("file").asText()));
        assertThat(missing).as("文件不存在 ⇒ null（不是空列表）").isNull();
        missingOut.putNull("result");
        assertCase(SECTION, "readMissingFileIsNull", missingOut);

        JsonNode emptyArgs = args(SECTION, "readEmptyFileIsEmptyList");
        Path emptyDir = sandbox("empty-file");
        Path emptyFile = emptyDir.resolve("x.jsonl");
        Files.writeString(emptyFile, emptyArgs.path("text").asText(), StandardCharsets.UTF_8);
        List<JsonNode> parsed = VectorQaGolden.store(emptyDir).readJsonl(emptyFile);
        ObjectNode emptyOut = Json.obj();
        emptyOut.set("rows", array(parsed));
        emptyOut.put("isArray", parsed != null);
        assertCase(SECTION, "readEmptyFileIsEmptyList", emptyOut);
    }

    @Test
    @DisplayName("坏行是硬错：Node 抛 SyntaxError，Java 抛 UncheckedIOException（只比抛没抛）")
    void corruptLineThrows() throws IOException {
        JsonNode args = args(SECTION, "readCorruptLineThrows");
        Path dir = sandbox("corrupt");
        Path file = dir.resolve("x.jsonl");
        Files.writeString(file, args.path("text").asText(), StandardCharsets.UTF_8);
        assertThrows(SECTION, "readCorruptLineThrows", () -> VectorQaGolden.store(dir).readJsonl(file));
        // 纯函数入口同样是硬错（render/parse 是路由层直接调的那两个）
        assertThat(VectorQaJsonl.parse("{\"a\":1}\n\n{\"b\":2}\n")).hasSize(2);
        assertThat(VectorQaJsonl.parse("")).isEmpty();
        assertThat(VectorQaJsonl.render(List.of())).isEmpty();
    }
}
