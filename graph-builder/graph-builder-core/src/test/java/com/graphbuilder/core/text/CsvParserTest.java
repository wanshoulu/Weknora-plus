package com.graphbuilder.core.text;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.DocParseGolden;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CSV 严格解析对拍：22 个场景全部取自 {@code parity/dump-docparse.js} A 段，
 * golden 由 Node 版 {@code tools/knowledge-builder-data-import.js} 的 {@code parseCsv} 实跑产出。
 *
 * <p>「严格」是这个解析器的立身之本：它服务的是 ID 直连建树（零 LLM 的确定性通道），
 * 一旦把错列的表悄悄解析成「看起来对」的记录，建出来的功能树会静默错位，比直接报错难查得多。
 * 所以引号位置、列数、表头唯一性这些一律硬失败，错误码统一 {@code DATA_PARSE_INVALID}。
 */
@DisplayName("CSV 严格解析：引号 / 换行 / BOM / 表头校验与错误文案")
class CsvParserTest {

    /** 与 dump 脚本的 {@code csv(name, input)} 同构：成功记 {@code {ok,records}}，失败记 {@code {ok,code,message}}。 */
    private static String outcome(String input) {
        ObjectNode result = Json.obj();
        try {
            result.put("ok", true);
            result.set("records", CsvParser.parse(input));
        } catch (RuntimeException error) {
            result.put("ok", false);
            if (error instanceof GraphBuilderException business) {
                result.put("code", business.code());
            } else {
                result.putNull("code");
            }
            result.put("message", error.getMessage());
        }
        return Json.write(result);
    }

    private static void matchesGolden(String name, String input) {
        assertThat(outcome(input))
                .as("csv.%s", name)
                .isEqualTo(DocParseGolden.segment("csv", name));
    }

    @Test
    @DisplayName("常规形状：基础 / 引号内逗号 / 转义引号 / BOM / CRLF / 裸 CR / 表头 trim")
    void acceptedShapes() {
        matchesGolden("basic", "功能ID,功能名称\n10001,余额查询\n10002,明细查询");
        matchesGolden("quotedComma", "功能ID,说明\n10001,\"查询余额，含可用余额\"\n10002,普通");
        matchesGolden("escapedQuote", "功能ID,说明\n10001,\"他说\"\"你好\"\"\"\n10002,x");
        matchesGolden("bom", "\uFEFF功能ID,功能名称\n10001,余额查询");
        matchesGolden("crlf", "功能ID,功能名称\r\n10001,余额查询\r\n10002,明细查询\r\n");
        matchesGolden("bareCr", "功能ID,功能名称\r10001,余额查询");
        matchesGolden("headersTrimmed", "  功能ID ,\t功能名称\t\n10001,余额查询");
    }

    @Test
    @DisplayName("边界形状：尾换行可有可无 / 空单元格 / 只有表头 / 单元格内换行")
    void boundaryShapes() {
        matchesGolden("trailingNewline", "功能ID,功能名称\n10001,余额查询\n");
        matchesGolden("noTrailingNewline", "功能ID,功能名称\n10001,余额查询");
        matchesGolden("emptyCells", "a,b,c\n1,,3\n,,");
        matchesGolden("headerOnly", "功能ID,功能名称");
        matchesGolden("quotedNewlineInCell", "功能ID,说明\n10001,\"第一行\n第二行\"\n10002,x");
    }

    @Test
    @DisplayName("表头校验：空文本 / 空表头列 / 重复表头")
    void headerValidation() {
        matchesGolden("emptyText", "");
        matchesGolden("blankHeaderCell", "功能ID,\n10001,x");
        matchesGolden("duplicateHeader", "功能ID,功能ID\n10001,10002");
    }

    @Test
    @DisplayName("列数校验：少了与多了都硬失败，行号按 1 起算且含表头行")
    void columnCountValidation() {
        matchesGolden("columnMismatch", "功能ID,功能名称\n10001");
        matchesGolden("columnMismatchExtra", "功能ID,功能名称\n10001,余额查询,多余");
    }

    @Test
    @DisplayName("引号纪律：必须包裹完整字段、必须闭合、闭合后只能跟分隔符")
    void quoteDiscipline() {
        matchesGolden("unclosedQuote", "功能ID,说明\n10001,\"没闭合");
        matchesGolden("quoteMidField", "功能ID,说明\n10001,ab\"cd\"\n10002,x");
        matchesGolden("garbageAfterQuote", "功能ID,说明\n10001,\"闭合\"尾巴\n10002,x");
        matchesGolden("quoteOpensNonEmpty", "功能ID,说明\n10001,x\"y\"\n10002,z");
    }

    @Test
    @DisplayName("非文本入参：Node 的 typeof 检查，Java 侧用 null 表达")
    void notString() {
        ObjectNode result = Json.obj();
        try {
            CsvParser.parse(null);
            result.put("ok", true);
        } catch (RuntimeException error) {
            result.put("ok", false);
            result.put("code", ((GraphBuilderException) error).code());
            result.put("message", error.getMessage());
        }
        assertThat(Json.write(result)).isEqualTo(DocParseGolden.segment("csv", "notString"));
    }

    @Test
    @DisplayName("isParseInvalid 只认 DATA_PARSE_INVALID，供区段解析的丢末行重试判定")
    void parseInvalidDetection() {
        GraphBuilderException parseInvalid =
                new GraphBuilderException(ErrorCodes.DATA_PARSE_INVALID, "CSV 表头不能为空", 400);
        assertThat(CsvParser.isParseInvalid(parseInvalid)).isTrue();
        assertThat(CsvParser.isParseInvalid(new GraphBuilderException(ErrorCodes.PARSE_EMPTY, "别的码", 400)))
                .isFalse();
        assertThat(CsvParser.isParseInvalid(new IllegalStateException("不是业务异常"))).isFalse();
    }
}
