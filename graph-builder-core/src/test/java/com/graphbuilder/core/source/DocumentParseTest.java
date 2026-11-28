package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 文档解析确定性部分的单测：扩展名识别、文本通道清洗、工作表整形、响应体拼装。
 *
 * <p>这四件事都不依赖任何二进制解析库，因此放在 core；docx / pdf / xlsx 的字节解码按
 * docs/00-migration-plan.md §2.2 隔离在 server 模块的 {@code DocumentTextExtractor} SPI 后面。
 * 端到端形状（含错误码与状态码）由 {@code ParseDocumentEndpointTest} 对着路由面 golden 校验。
 */
@DisplayName("文档解析：扩展名 / 文本清洗 / 工作表整形 / 响应体拼装")
class DocumentParseTest {

    @Test
    @DisplayName("扩展名对齐 path.extname：无扩展名、点文件、尾点、尾斜杠都要分清")
    void extensionDetection() {
        assertThat(DocumentParse.extensionOf("a.txt")).isEqualTo("txt");
        assertThat(DocumentParse.extensionOf("A.TXT")).isEqualTo("txt");
        assertThat(DocumentParse.extensionOf("档案.XLSX")).isEqualTo("xlsx");
        assertThat(DocumentParse.extensionOf("a.b.c")).isEqualTo("c");
        assertThat(DocumentParse.extensionOf("a..txt")).isEqualTo("txt");
        assertThat(DocumentParse.extensionOf("tar.gz")).isEqualTo("gz");
        // 无扩展名与「点文件」都返回空串——否则 README 会被误判成需要二进制解析
        assertThat(DocumentParse.extensionOf("README")).isEmpty();
        assertThat(DocumentParse.extensionOf(".bashrc")).isEmpty();
        assertThat(DocumentParse.extensionOf("dir.d/file")).isEmpty();
        assertThat(DocumentParse.extensionOf("")).isEmpty();
        assertThat(DocumentParse.extensionOf(null)).isEmpty();
        assertThat(DocumentParse.extensionOf("   ")).isEmpty();
        // path.extname 的三条尾点边界
        assertThat(DocumentParse.extensionOf("index.")).isEmpty();
        assertThat(DocumentParse.extensionOf("..")).isEmpty();
        assertThat(DocumentParse.extensionOf("...")).isEmpty();
        assertThat(DocumentParse.extensionOf("/a.txt/")).isEqualTo("txt");
    }

    @Test
    @DisplayName("文本清洗：剥标签、去控制字符（保留 \\t \\n \\r）、压缩连续空行、trim")
    void textCleaning() {
        assertThat(DocumentParse.cleanTextContent("<p>标题</p><script>x</script>正文<br/>换行"))
                .isEqualTo("标题x正文换行");
        assertThat(DocumentParse.cleanTextContent("a\u0000b\u0007c\u001Fd\u007Fe\tf\n\u000B\u000Cg"))
                .isEqualTo("abcde\tf\ng");
        assertThat(DocumentParse.cleanTextContent("一\n\n\n\n\n二\n\n\n三")).isEqualTo("一\n\n二\n\n三");
        assertThat(DocumentParse.cleanTextContent("<p></p><br/>")).isEmpty();
        assertThat(DocumentParse.cleanTextContent("   前后   ")).isEqualTo("前后");
        assertThat(DocumentParse.cleanTextContent("a\rb\nc")).isEqualTo("a\rb\nc");
        assertThat(DocumentParse.cleanTextContent(null)).isEmpty();
    }

    @Test
    @DisplayName("工作表整形：表头 trim 后去空列，rows 报真实行数，data 限行限长并标记截断")
    void sheetShaping() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("  功能ID ", "", "功能名称"));
        aoa.add(row("10001", "", "余额查询"));
        aoa.add(row("10002", "", "明细查询"));
        ObjectNode sheet = DocumentParse.sheetEntry("功能树", aoa);

        List<String> names = new ArrayList<>();
        sheet.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("name", "headers", "rows", "data", "dataTruncated");
        assertThat(sheet.get("name").asText()).isEqualTo("功能树");
        // 空表头列被丢掉，但数据列仍按原列号取值（表头是「取哪几列」，不是「重排」）
        assertThat(Json.write(sheet.get("headers"))).isEqualTo("[\"功能ID\",\"功能名称\"]");
        assertThat(sheet.get("rows").asInt()).isEqualTo(2);
        assertThat(sheet.get("dataTruncated").asBoolean()).isFalse();
        assertThat(Json.write(sheet.get("data")))
                .isEqualTo("[[\"10001\",\"\",\"余额查询\"],[\"10002\",\"\",\"明细查询\"]]");
    }

    @Test
    @DisplayName("工作表整形：非数字单元格走 String()，超长单元格截到 500 字符")
    void sheetCellCoercion() {
        ArrayNode aoa = Json.arr();
        ArrayNode header = Json.arr();
        header.add("编号");
        header.add("长文本");
        aoa.add(header);
        ArrayNode dataRow = Json.arr();
        dataRow.add(10001);
        dataRow.add("长".repeat(600));
        aoa.add(dataRow);
        ObjectNode sheet = DocumentParse.sheetEntry("表", aoa);
        ArrayNode firstRow = (ArrayNode) sheet.get("data").get(0);
        assertThat(firstRow.get(0).asText()).isEqualTo("10001");
        assertThat(firstRow.get(1).asText()).hasSize(DocumentParse.TABULAR_CELL_MAX_CHARS);
    }

    @Test
    @DisplayName("工作表整形：超过 2000 行只带前 2000 行，rows 仍报真实行数并置 dataTruncated")
    void sheetRowCap() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("编号"));
        for (int index = 0; index < DocumentParse.TABULAR_SHEET_MAX_ROWS + 5; index += 1) {
            aoa.add(row(String.valueOf(index)));
        }
        ObjectNode sheet = DocumentParse.sheetEntry("大表", aoa);
        assertThat(sheet.get("rows").asInt()).isEqualTo(DocumentParse.TABULAR_SHEET_MAX_ROWS + 5);
        assertThat(sheet.get("data")).hasSize(DocumentParse.TABULAR_SHEET_MAX_ROWS);
        assertThat(sheet.get("dataTruncated").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("工作表整形：空表与缺参数不炸，headers/data 退化成空数组")
    void sheetDegenerate() {
        ObjectNode empty = DocumentParse.sheetEntry("空", Json.arr());
        assertThat(empty.get("headers")).isEmpty();
        assertThat(empty.get("rows").asInt()).isZero();
        assertThat(empty.get("data")).isEmpty();
        assertThat(empty.get("dataTruncated").asBoolean()).isFalse();
        assertThat(DocumentParse.sheetEntry(null, null).get("name").asText()).isEmpty();
    }

    @Test
    @DisplayName("响应体：键序固定，totalLength 记截断前长度，preview 取前 300 字符")
    void assembleShape() {
        ObjectNode result = DocumentParse.assemble("a.txt", "text", "第一行\n第二行", null);
        List<String> names = new ArrayList<>();
        result.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly(
                "fileName", "format", "totalLength", "truncated", "maxChars", "sheets", "text", "preview");
        assertThat(result.get("totalLength").asInt()).isEqualTo(7);
        assertThat(result.get("truncated").asBoolean()).isFalse();
        assertThat(result.get("maxChars").asInt()).isEqualTo(DocumentParse.MAX_CHARS);
        assertThat(result.get("sheets").isNull()).isTrue();
        assertThat(result.get("text").asText()).isEqualTo("第一行\n第二行");
        assertThat(result.get("preview").asText()).isEqualTo("第一行\n第二行");
        assertThat(result.get("preview").asText()).isEqualTo(result.get("text").asText());
    }

    @Test
    @DisplayName("preview 上限 300 字符")
    void previewCap() {
        ObjectNode result = DocumentParse.assemble("long.txt", "text", "A".repeat(1000), null);
        assertThat(result.get("preview").asText()).hasSize(300);
        assertThat(result.get("text").asText()).hasSize(1000);
    }

    @Test
    @DisplayName("截断：超过 19 万字符才截，且 xlsx/xls 永不截断（ID 直连建树要全量行）")
    void truncation() {
        ObjectNode truncated = DocumentParse.assemble("long.txt", "text",
                "A".repeat(DocumentParse.MAX_CHARS + 1), null);
        assertThat(truncated.get("truncated").asBoolean()).isTrue();
        assertThat(truncated.get("totalLength").asInt()).isEqualTo(DocumentParse.MAX_CHARS + 1);
        assertThat(truncated.get("text").asText()).hasSize(DocumentParse.MAX_CHARS);

        ObjectNode boundary = DocumentParse.assemble("long.txt", "text",
                "A".repeat(DocumentParse.MAX_CHARS), null);
        assertThat(boundary.get("truncated").asBoolean()).isFalse();

        String spreadsheet = "B".repeat(DocumentParse.MAX_CHARS + 1);
        assertThat(DocumentParse.assemble("a.xlsx", "xlsx", spreadsheet, Json.arr()).get("truncated").asBoolean())
                .isFalse();
        assertThat(DocumentParse.assemble("a.xlsx", "xlsx", spreadsheet, Json.arr()).get("text").asText())
                .hasSize(DocumentParse.MAX_CHARS + 1);
        assertThat(DocumentParse.assemble("a.xls", "xls", spreadsheet, Json.arr()).get("truncated").asBoolean())
                .isFalse();
        // docx / pdf 是 LLM 抽取通道，照常截断
        assertThat(DocumentParse.assemble("a.docx", "docx", spreadsheet, null).get("truncated").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("解析后无文本：422 PARSE_NO_TEXT（扫描件/空文档），空白串也算")
    void noTextAfterParse() {
        assertThatThrownBy(() -> DocumentParse.assemble("a.pdf", "pdf", "   \n ", null))
                .isInstanceOf(GraphBuilderException.class)
                .satisfies(error -> {
                    GraphBuilderException failure = (GraphBuilderException) error;
                    assertThat(failure.code()).isEqualTo(ErrorCodes.PARSE_NO_TEXT);
                    assertThat(failure.statusCode()).isEqualTo(422);
                    assertThat(failure.getMessage()).isEqualTo("文档解析后无可提取文本（可能是扫描件/空文档）");
                });
        assertThatThrownBy(() -> DocumentParse.assemble("a.pdf", "pdf", "", null))
                .isInstanceOf(GraphBuilderException.class);
    }

    private static ArrayNode row(String... cells) {
        ArrayNode row = Json.arr();
        for (String cell : cells) {
            row.add(cell);
        }
        return row;
    }
}
