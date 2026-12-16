package com.graphbuilder.core.text;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 严格 CSV 解析，对应 {@code tools/knowledge-builder-data-import.js} 的 {@code parseCsv}。
 *
 * <p>「严格」是刻意的：它不是「尽量读出点什么」，而是把四类脏数据判成硬错误——引号未闭合、
 * 引号没有包裹完整字段、闭合引号后紧跟非分隔符、表头为空/重复、行列数与表头不齐。
 * 唯一的调用方 {@code IdTreeMapper.parseTabularSections} 依赖这些错误来区分
 * 「这段文本是表格」与「这段文本是散文」：散文用宽松解析会读出一堆单列垃圾行，
 * 然后被当成源表喂给建树器，产出一棵只有 {@code func_id} 没有名称的图。
 *
 * <p>与「随便找个 CSV 库」的三点差别，都是 Node 侧的既有契约：
 * <ul>
 *   <li><b>只认逗号</b>，不支持分号/制表符自动嗅探；</li>
 *   <li><b>引号只能出现在字段开头</b>——{@code ab"cd"} 是错误而不是字面量 {@code ab"cd"}，
 *       {@code "闭合"尾巴} 同样是错误。这条让「Excel 另存为 CSV 时的嵌入式引号」显式失败，
 *       而不是静默产出错位的列；</li>
 *   <li><b>返回的是「表头 → 单元格」的对象数组</b>，键序即表头顺序（Node 用
 *       {@code Object.defineProperty} 逐个定义，保证 {@code Object.keys(records[0])} 就是表头）。</li>
 * </ul>
 *
 * <p>行分隔同时接受 {@code \n}、{@code \r} 与 {@code \r\n}；单独的 {@code \r}（老 Mac 换行）
 * 也算一行。BOM（{@code \uFEFF}）在开头被剥掉，否则第一个表头会带上不可见前缀而与别名表对不上。
 *
 * <p>错误码沿用 Node 的 {@code DATA_PARSE_INVALID}（<b>没有</b> {@code ORG_GRAPH_} 前缀，
 * 它属于数据导入域而不是图谱路由域）。
 */
public final class CsvParser {

    private CsvParser() {
    }

    /**
     * @param text CSV 原文；{@code null} 按 Node 的 {@code typeof text !== 'string'} 判错
     * @return 记录数组，每项是「表头 → 单元格文本」的 {@link ObjectNode}，键序与表头一致
     * @throws GraphBuilderException 码恒为 {@link ErrorCodes#DATA_PARSE_INVALID}
     */
    public static ArrayNode parse(String text) {
        if (text == null) {
            throw invalid("CSV 内容必须是文本");
        }
        String source = !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;

        List<List<String>> records = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean closedQuote = false;

        for (int index = 0; index < source.length(); index += 1) {
            char character = source.charAt(index);
            if (quoted) {
                if (character == '"') {
                    if (index + 1 < source.length() && source.charAt(index + 1) == '"') {
                        cell.append('"');
                        index += 1;
                    } else {
                        quoted = false;
                        closedQuote = true;
                    }
                } else {
                    cell.append(character);
                }
                continue;
            }
            if (closedQuote && character != ',' && character != '\r' && character != '\n') {
                throw invalid("CSV 引号字段结束后只能跟随分隔符");
            }
            if (character == '"') {
                if (cell.length() > 0) {
                    throw invalid("CSV 引号只能包裹完整字段");
                }
                quoted = true;
                closedQuote = false;
            } else if (character == ',') {
                row.add(cell.toString());
                cell.setLength(0);
                closedQuote = false;
            } else if (character == '\r' || character == '\n') {
                if (character == '\r' && index + 1 < source.length() && source.charAt(index + 1) == '\n') {
                    index += 1;
                }
                row.add(cell.toString());
                records.add(row);
                row = new ArrayList<>();
                cell.setLength(0);
                closedQuote = false;
            } else {
                cell.append(character);
            }
        }
        if (quoted) {
            throw invalid("CSV 存在未闭合的引号");
        }
        // Node: cell !== '' || row.length > 0 || records.length === 0
        // 第三个条件保证「空串」也会产出一行——随后被表头非空校验拦下，报「CSV 表头不能为空」
        if (cell.length() > 0 || !row.isEmpty() || records.isEmpty()) {
            row.add(cell.toString());
            records.add(row);
        }

        List<String> headers = new ArrayList<>();
        for (String header : records.remove(0)) {
            headers.add(header.trim());
        }
        if (headers.isEmpty() || headers.contains("")) {
            throw invalid("CSV 表头不能为空");
        }
        Set<String> unique = new LinkedHashSet<>(headers);
        if (unique.size() != headers.size()) {
            throw invalid("CSV 表头必须唯一");
        }

        ArrayNode result = Json.arr();
        for (int rowIndex = 0; rowIndex < records.size(); rowIndex += 1) {
            List<String> values = records.get(rowIndex);
            if (values.size() != headers.size()) {
                throw invalid("CSV 第 " + (rowIndex + 2) + " 行列数与表头不一致");
            }
            ObjectNode record = Json.obj();
            for (int columnIndex = 0; columnIndex < headers.size(); columnIndex += 1) {
                record.put(headers.get(columnIndex), values.get(columnIndex));
            }
            result.add(record);
        }
        return result;
    }

    /**
     * 解析失败的错误码与文案，供调用方在 {@code catch} 里区分「本段不是表格」与其它异常。
     * {@code parseTabularSections} 的末行截断重试就靠它。
     */
    public static boolean isParseInvalid(RuntimeException error) {
        return error instanceof GraphBuilderException exception
                && ErrorCodes.DATA_PARSE_INVALID.equals(exception.code());
    }

    private static GraphBuilderException invalid(String message) {
        return new GraphBuilderException(ErrorCodes.DATA_PARSE_INVALID, message, 400);
    }
}
