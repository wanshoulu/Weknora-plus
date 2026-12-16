package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 测试用的 xlsx 读回器：字节 → {@code [{name, aoa}]}，形状对齐 Node 侧 {@code readBackAoa}。
 *
 * <p>存在理由是「导出到底写对没有」。SheetJS 与 {@code SimpleXlsxWriter} 写出的 ZIP 容器
 * 不可能逐字节相同（压缩级别、条目时间戳、是否用共享字符串表都不同），所以对拍口径只能是
 * <b>读回后的 AOA 一致</b>——golden 里存的就是这个（{@code binary.sheets}），
 * {@code bufferBytes} / {@code bufferSha256} 只供人工排查。
 *
 * <p>刻意只用 JDK（{@code java.util.zip} + DOM）：读回器若依赖被测的写出器，
 * 「写错 → 读也错 → 比对通过」就成了自证。
 *
 * <p>public 是因为两处要用：{@code SourceModelExportEndpointTest}（对拍 golden 的读回 AOA）与
 * {@code SimpleXlsxWriterTest}（写出器自身的往返校验）。
 */
public final class XlsxProbe {

    private XlsxProbe() {
    }

    /** 读回工作簿：按 {@code workbook.xml} 里的表序返回每张表的名字与 AOA。 */
    public static ArrayNode read(byte[] content) {
        Map<String, byte[]> entries = unzip(content);
        ArrayNode sheets = Json.arr();
        Document workbook = parse(entries.get("xl/workbook.xml"));
        Map<String, String> targets = relationships(entries.get("xl/_rels/workbook.xml.rels"));
        if (workbook == null) {
            return sheets;
        }
        NodeList declared = workbook.getElementsByTagName("sheet");
        for (int index = 0; index < declared.getLength(); index += 1) {
            Element element = (Element) declared.item(index);
            String relationshipId = attribute(element, "r:id");
            String target = targets.get(relationshipId);
            byte[] bytes = target == null ? null : entries.get(normalize(target));
            ObjectNode sheet = Json.obj();
            sheet.put("name", attribute(element, "name"));
            sheet.set("aoa", bytes == null ? Json.arr() : cells(parse(bytes)));
            sheets.add(sheet);
        }
        return sheets;
    }

    private static Map<String, byte[]> unzip(byte[] content) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            byte[] chunk = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                int read;
                while ((read = zip.read(chunk)) != -1) {
                    sink.write(chunk, 0, read);
                }
                entries.put(entry.getName(), sink.toByteArray());
            }
        } catch (IOException error) {
            throw new UncheckedIOException("xlsx 不是合法的 ZIP 容器", error);
        }
        return entries;
    }

    /** {@code Target} 是相对 {@code xl/} 的路径（{@code worksheets/sheet1.xml}），补成条目全名。 */
    private static String normalize(String target) {
        if (target.startsWith("/")) {
            return target.substring(1);
        }
        return target.startsWith("xl/") ? target : "xl/" + target;
    }

    private static Map<String, String> relationships(byte[] content) {
        Map<String, String> targets = new LinkedHashMap<>();
        Document document = parse(content);
        if (document == null) {
            return targets;
        }
        NodeList items = document.getElementsByTagName("Relationship");
        for (int index = 0; index < items.getLength(); index += 1) {
            Element element = (Element) items.item(index);
            targets.put(attribute(element, "Id"), attribute(element, "Target"));
        }
        return targets;
    }

    private static Document parse(byte[] content) {
        if (content == null) {
            return null;
        }
        try (InputStream stream = new ByteArrayInputStream(content)) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 写出器只产生我们自己的部件，但读的是外部字节：关掉一切外部实体解析
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            factory.setXIncludeAware(false);
            return factory.newDocumentBuilder().parse(stream);
        } catch (Exception error) {
            throw new IllegalStateException("xlsx 部件解析失败", error);
        }
    }

    /** 按 {@code r="C5"} 的列号落位，缺格补空串——与 {@code sheet_to_json(header:1, defval:'')} 同口径。 */
    private static ArrayNode cells(Document sheet) {
        ArrayNode aoa = Json.arr();
        NodeList rows = sheet.getElementsByTagName("row");
        for (int rowIndex = 0; rowIndex < rows.getLength(); rowIndex += 1) {
            Element row = (Element) rows.item(rowIndex);
            NodeList cells = row.getElementsByTagName("c");
            int width = 0;
            Map<Integer, String> values = new LinkedHashMap<>();
            for (int index = 0; index < cells.getLength(); index += 1) {
                Element cell = (Element) cells.item(index);
                int column = columnOf(attribute(cell, "r"));
                values.put(column, text(cell));
                width = Math.max(width, column + 1);
            }
            ArrayNode line = Json.arr();
            for (int column = 0; column < width; column += 1) {
                line.add(values.getOrDefault(column, ""));
            }
            aoa.add(line);
        }
        return aoa;
    }

    private static String text(Element cell) {
        String type = attribute(cell, "t");
        NodeList nodes = "inlineStr".equals(type) ? cell.getElementsByTagName("t") : cell.getElementsByTagName("v");
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent();
    }

    private static int columnOf(String reference) {
        int column = 0;
        for (int index = 0; index < reference.length(); index += 1) {
            char character = reference.charAt(index);
            if (character < 'A' || character > 'Z') {
                break;
            }
            column = column * 26 + (character - 'A' + 1);
        }
        return Math.max(0, column - 1);
    }

    private static String attribute(Element element, String name) {
        String value = element.getAttribute(name);
        return value == null ? "" : value;
    }
}
