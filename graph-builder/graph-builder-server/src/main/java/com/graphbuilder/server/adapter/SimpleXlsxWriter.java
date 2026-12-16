package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.server.spi.XlsxWriter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 零依赖的 {@code .xlsx} 写出实现：JDK 的 {@link ZipOutputStream} + 手写最小 OOXML 部件。
 *
 * <p>为什么自己写而不是直接上 Apache POI：源表导出的输出是<b>单工作表、纯值、无样式</b>的
 * AOA，用得上 OOXML 的部分只有五个部件；而 POI 会连带引入 xmlbeans / commons-compress 等
 * 一串传递依赖（体积大、CVE 多、升级节奏受宿主约束，见 docs/00-migration-plan.md §2.2）。
 * 因此默认实现刻意只用 JDK，宿主若已有 POI，注册自己的 {@link XlsxWriter} Bean 就能覆盖。
 *
 * <p>与 SheetJS 写出的字节流<b>不逐字节相同</b>（ZIP 压缩级别、条目时间戳、是否用共享字符串表
 * 都不一样），因此对拍口径是「读回后的 AOA 一致」，见 docs/03-parity-testing.md §3.8。
 *
 * <p>三处实现选择：
 * <ul>
 *   <li>字符串一律用 {@code inlineStr} 而不是共享字符串表——省掉 {@code sharedStrings.xml}
 *       部件，且读回结果完全一致；</li>
 *   <li>空串也<b>显式写单元格</b>，不靠 {@code defval} 补——否则工作表的 {@code dimension}
 *       范围会缩水，读回时行尾的空列直接消失，与源表列数对不上；</li>
 *   <li>写 {@code dimension} 而不是让读方推断，兼容不自动重算范围的解析器。</li>
 * </ul>
 */
public class SimpleXlsxWriter implements XlsxWriter {

    private static final String XML_HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";

    private static final String RELATIONSHIPS_NS = "http://schemas.openxmlformats.org/package/2006/relationships";

    private static final String CONTENT_TYPES = XML_HEADER
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"" + RELATIONSHIPS_NS + "\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-"
            + "officedocument.spreadsheetml.sheet.main+xml\"/>"
            + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-"
            + "officedocument.spreadsheetml.worksheet+xml\"/>"
            + "</Types>";

    private static final String ROOT_RELS = XML_HEADER
            + "<Relationships xmlns=\"" + RELATIONSHIPS_NS + "\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/"
            + "relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
            + "</Relationships>";

    private static final String WORKBOOK_RELS = XML_HEADER
            + "<Relationships xmlns=\"" + RELATIONSHIPS_NS + "\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/"
            + "relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
            + "</Relationships>";

    @Override
    public byte[] write(JsonNode aoa, String sheetName) {
        String name = sheetName == null || sheetName.isEmpty() ? "Sheet1" : sheetName;
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(sink, StandardCharsets.UTF_8)) {
            put(zip, "[Content_Types].xml", CONTENT_TYPES);
            put(zip, "_rels/.rels", ROOT_RELS);
            put(zip, "xl/workbook.xml", workbook(name));
            put(zip, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS);
            put(zip, "xl/worksheets/sheet1.xml", sheet(aoa));
        } catch (IOException error) {
            throw new UncheckedIOException("写出 xlsx 失败", error);
        }
        return sink.toByteArray();
    }

    private static void put(ZipOutputStream zip, String entryName, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(entryName));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String workbook(String sheetName) {
        return XML_HEADER
                + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<sheets><sheet name=\"" + escape(sheetName) + "\" sheetId=\"1\" r:id=\"rId1\"/></sheets>"
                + "</workbook>";
    }

    private static String sheet(JsonNode aoa) {
        int rowCount = JsonValues.isArray(aoa) ? aoa.size() : 0;
        int columnCount = 0;
        for (int index = 0; index < rowCount; index += 1) {
            JsonNode row = aoa.get(index);
            if (JsonValues.isArray(row)) {
                columnCount = Math.max(columnCount, row.size());
            }
        }
        String dimension = rowCount == 0 || columnCount == 0 ? "A1" : "A1:" + cellRef(columnCount - 1, rowCount);

        StringBuilder xml = new StringBuilder(XML_HEADER)
                .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
                .append("<dimension ref=\"").append(dimension).append("\"/>")
                .append("<sheetData>");
        for (int rowIndex = 0; rowIndex < rowCount; rowIndex += 1) {
            JsonNode row = aoa.get(rowIndex);
            int number = rowIndex + 1;
            xml.append("<row r=\"").append(number).append("\">");
            if (JsonValues.isArray(row)) {
                for (int column = 0; column < row.size(); column += 1) {
                    appendCell(xml, cellRef(column, number), row.get(column));
                }
            }
            xml.append("</row>");
        }
        return xml.append("</sheetData></worksheet>").toString();
    }

    private static void appendCell(StringBuilder xml, String reference, JsonNode value) {
        if (value != null && value.isBoolean()) {
            xml.append("<c r=\"").append(reference).append("\" t=\"b\"><v>")
                    .append(value.booleanValue() ? 1 : 0).append("</v></c>");
            return;
        }
        if (value != null && value.isNumber() && !Double.isNaN(value.doubleValue())
                && !Double.isInfinite(value.doubleValue())) {
            xml.append("<c r=\"").append(reference).append("\"><v>")
                    .append(numberText(value)).append("</v></c>");
            return;
        }
        // null / undefined / 字符串统一走 inlineStr；空串也显式写出，保证读回时列数不缩水
        String text = value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value);
        xml.append("<c r=\"").append(reference).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                .append(escape(text)).append("</t></is></c>");
    }

    private static String numberText(JsonNode value) {
        if (value.isIntegralNumber()) {
            return value.bigIntegerValue().toString();
        }
        double number = value.doubleValue();
        return number == Math.rint(number) && Math.abs(number) < 1e15
                ? Long.toString((long) number) : Double.toString(number);
    }

    /** 0 基列号 + 1 基行号 → {@code A1} 式引用（列号按 26 进制展开，无零位）。 */
    static String cellRef(int column, int row) {
        StringBuilder letters = new StringBuilder();
        int index = column;
        while (index >= 0) {
            letters.insert(0, (char) ('A' + index % 26));
            index = index / 26 - 1;
        }
        return letters.append(row).toString();
    }

    /** XML 文本转义，并剔除 XML 1.0 不接受的控制字符（Excel 会直接拒收整份文件）。 */
    static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int index = 0; index < value.length(); index += 1) {
            char character = value.charAt(index);
            switch (character) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                default -> {
                    if (Character.isHighSurrogate(character)) {
                        if (index + 1 < value.length() && Character.isLowSurrogate(value.charAt(index + 1))) {
                            out.append(character).append(value.charAt(index + 1));
                            index += 1;
                        }
                    } else if (isXmlChar(character)) {
                        out.append(character);
                    }
                }
            }
        }
        return out.toString();
    }

    private static boolean isXmlChar(char character) {
        return character == 0x9 || character == 0xA || character == 0xD
                || (character >= 0x20 && character <= 0xD7FF)
                || (character >= 0xE000 && character <= 0xFFFD);
    }
}
