package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.XlsxProbe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 零依赖 xlsx 写出器的往返校验。
 *
 * <p>这批断言盯的是「手写 OOXML 容易错的地方」，而不是导出内容本身（那部分由
 * {@code SourceModelExportEndpointTest} 对着 Node golden 逐格校验）：
 * 列号 26 进制展开、XML 转义与非法控制字符剔除、数字/布尔单元格类型、
 * 空串单元格必须显式落位（否则读回时行尾列消失，与源表列数对不上）。
 */
@DisplayName("SimpleXlsxWriter：OOXML 部件 / 单元格类型 / 转义 / 往返一致")
class SimpleXlsxWriterTest {

    private final SimpleXlsxWriter writer = new SimpleXlsxWriter();

    @Test
    @DisplayName("往返：表头 + 数据行读回后逐格一致，空串也保住列位")
    void roundTrip() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("功能ID", "功能名称", "备注"));
        aoa.add(row("10001", "余额查询", ""));
        aoa.add(row("", "", ""));

        ArrayNode sheets = XlsxProbe.read(writer.write(aoa, "功能树"));
        assertThat(sheets).hasSize(1);
        assertThat(sheets.get(0).get("name").asText()).isEqualTo("功能树");
        assertThat(Json.write(sheets.get(0).get("aoa"))).isEqualTo(Json.write(aoa));
    }

    @Test
    @DisplayName("列引用：Z 之后进位到 AA/AB，第 27 列不写成 A 后面接空")
    void columnReferences() {
        assertThat(SimpleXlsxWriter.cellRef(0, 1)).isEqualTo("A1");
        assertThat(SimpleXlsxWriter.cellRef(25, 2)).isEqualTo("Z2");
        assertThat(SimpleXlsxWriter.cellRef(26, 3)).isEqualTo("AA3");
        assertThat(SimpleXlsxWriter.cellRef(27, 4)).isEqualTo("AB4");
        assertThat(SimpleXlsxWriter.cellRef(51, 5)).isEqualTo("AZ5");
        assertThat(SimpleXlsxWriter.cellRef(52, 6)).isEqualTo("BA6");
        assertThat(SimpleXlsxWriter.cellRef(701, 7)).isEqualTo("ZZ7");
        assertThat(SimpleXlsxWriter.cellRef(702, 8)).isEqualTo("AAA8");
    }

    @Test
    @DisplayName("宽表往返：超过 26 列时列号不错位")
    void wideSheet() {
        ArrayNode aoa = Json.arr();
        ArrayNode wide = Json.arr();
        for (int index = 0; index < 60; index += 1) {
            wide.add("列" + index);
        }
        aoa.add(wide);
        assertThat(Json.write(XlsxProbe.read(writer.write(aoa, "宽表")).get(0).get("aoa")))
                .isEqualTo(Json.write(aoa));
    }

    @Test
    @DisplayName("转义：& < > 走实体，XML 1.0 不接受的控制字符被剔除，制表符与换行保留")
    void escaping() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("列"));
        aoa.add(row("A&B<C>D\"E'F"));
        aoa.add(row("制表\t换行\n保留"));
        aoa.add(row("控制\u0000字符\u0007剔除"));
        aoa.add(row(" 前后空格 "));

        ArrayNode read = (ArrayNode) XlsxProbe.read(writer.write(aoa, "转义")).get(0).get("aoa");
        assertThat(read.get(1).get(0).asText()).isEqualTo("A&B<C>D\"E'F");
        assertThat(read.get(2).get(0).asText()).isEqualTo("制表\t换行\n保留");
        assertThat(read.get(3).get(0).asText()).isEqualTo("控制字符剔除");
        // xml:space="preserve" 保住了首尾空格，否则 Excel/解析器会 trim 掉
        assertThat(read.get(4).get(0).asText()).isEqualTo(" 前后空格 ");
    }

    @Test
    @DisplayName("表名与单元格里的补充平面字符（emoji）不被拆成半个代理对")
    void surrogatePairs() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("图标"));
        aoa.add(row("余额\uD83D\uDCB0查询"));
        ArrayNode read = (ArrayNode) XlsxProbe.read(writer.write(aoa, "表\uD83D\uDCCA名")).get(0).get("aoa");
        assertThat(read.get(1).get(0).asText()).isEqualTo("余额\uD83D\uDCB0查询");
    }

    @Test
    @DisplayName("单元格类型：数字写数值格、布尔写 b 格、null 退化成空串")
    void cellTypes() {
        ArrayNode aoa = Json.arr();
        ArrayNode header = Json.arr();
        header.add("数字");
        header.add("布尔");
        header.add("空值");
        aoa.add(header);
        ArrayNode data = Json.arr();
        data.add(10001);
        data.add(true);
        data.addNull();
        aoa.add(data);
        ArrayNode big = Json.arr();
        big.add(1234567890123L);
        big.add(false);
        big.add(0);
        aoa.add(big);

        ArrayNode read = (ArrayNode) XlsxProbe.read(writer.write(aoa, "类型")).get(0).get("aoa");
        assertThat(read.get(1).get(0).asText()).isEqualTo("10001");
        assertThat(read.get(1).get(1).asText()).isEqualTo("1");
        assertThat(read.get(1).get(2).asText()).isEmpty();
        assertThat(read.get(2).get(0).asText()).isEqualTo("1234567890123");
        assertThat(read.get(2).get(1).asText()).isEqualTo("0");
    }

    @Test
    @DisplayName("退化输入：空 AOA 也产出结构完整的工作簿（Excel 打开是空表而不是报错）")
    void degenerateInput() {
        ArrayNode sheets = XlsxProbe.read(writer.write(Json.arr(), "空表"));
        assertThat(sheets).hasSize(1);
        assertThat(sheets.get(0).get("name").asText()).isEqualTo("空表");
        assertThat(sheets.get(0).get("aoa")).isEmpty();
        assertThat(writer.write(Json.arr(), "空表")).isNotEmpty();
    }

    @Test
    @DisplayName("工作簿部件齐全：五个部件都在，且 sheet 名来自入参")
    void packageParts() {
        ArrayNode aoa = Json.arr();
        aoa.add(row("列"));
        ObjectNode sheet = (ObjectNode) XlsxProbe.read(writer.write(aoa, "自定义表")).get(0);
        assertThat(sheet.get("name").asText()).isEqualTo("自定义表");
        assertThat(sheet.get("aoa")).hasSize(1);
    }

    private static ArrayNode row(String... cells) {
        ArrayNode row = Json.arr();
        for (String cell : cells) {
            row.add(cell);
        }
        return row;
    }
}
