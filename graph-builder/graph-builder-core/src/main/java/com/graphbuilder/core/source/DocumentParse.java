package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.regex.Pattern;

/**
 * 服务端文档解析的<b>确定性</b>部分，对应 {@code routes/org-graph.js} 的
 * {@code cleanTextContent} 与 {@code parseDocumentToText} 的收尾段。
 *
 * <p>本类刻意不含任何二进制解码：docx / pdf / xlsx 的字节解析按 docs/00-migration-plan.md §2.2
 * 隔离在 server 模块的 {@code DocumentTextExtractor} SPI 后面（宿主的 Apache POI / PDFBox 提供实现），
 * core 只负责三件与库无关的事：算扩展名、清洗文本通道、把结果拼成响应体。
 *
 * <p>{@link #sheetEntry} 也放在 core：工作表 → {@code {name,headers,rows,data,dataTruncated}}
 * 的整形规则是 API 契约的一部分（前端材料库按它做表格映射），不该由每个适配器各写一遍。
 */
public final class DocumentParse {

    /**
     * 解析文本上限。必须与 {@code /extract} 的分块容量匹配（maxChunks 上限 80 块 × 2400 字
     * ≈ 19.2 万字符），否则会「解析出全量、抽取时静默丢尾」。
     */
    public static final int MAX_CHARS = 190000;

    /** 行数据随 {@code sheets} 返回的上限（材料库解析后供前端预览）。 */
    public static final int TABULAR_SHEET_MAX_ROWS = 2000;

    public static final int TABULAR_CELL_MAX_CHARS = 500;

    private static final int PREVIEW_CHARS = 300;

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]*>");
    private static final Pattern THREE_NEWLINES = Pattern.compile("\\n{3,}");

    private DocumentParse() {
    }

    /**
     * {@code path.extname(fileName || '').toLowerCase().replace('.','')}。
     *
     * <p>{@code path.extname} 的规则比「最后一个点之后」细，四条边界都得对上，否则
     * {@code README}（无扩展名）会被误判成需要二进制解析：
     * <ul>
     *   <li>尾部斜杠先剥掉再取 basename（{@code "/a.txt/"} → {@code ".txt"}）；</li>
     *   <li>点号在 basename 首位 → 空（{@code ".bashrc"} 是隐藏文件，不是扩展名）；</li>
     *   <li>点号在末位 → 只返回 {@code "."}（{@code "index."}），但整个 basename 恰好是
     *       {@code ".."} 时返回空；</li>
     *   <li>没有点 → 空。</li>
     * </ul>
     * JS 的 {@code String.replace('.','')} 只替换<b>第一个</b>点号，而 extname 非空时必然以点开头，
     * 所以等价于去掉前导点。
     */
    public static String extensionOf(String fileName) {
        String value = fileName == null ? "" : fileName;
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end -= 1;
        }
        String base = value.substring(Math.max(0, value.lastIndexOf('/', end - 1) + 1), end);
        int dot = base.lastIndexOf('.');
        String extension;
        if (dot < 0 || dot == 0) {
            extension = "";
        } else if (dot == base.length() - 1) {
            extension = "..".equals(base) ? "" : ".";
        } else {
            extension = base.substring(dot);
        }
        extension = extension.toLowerCase();
        return extension.startsWith(".") ? extension.substring(1) : extension;
    }

    /**
     * 文本通道清洗：剥 HTML 标签 → 去控制字符 → 三个以上连续换行压成两个 → trim。
     *
     * <p>控制字符集合是 {@code [\x00-\x08\x0B\x0C\x0E-\x1F\x7F]}——<b>刻意保留</b>
     * {@code \t}（0x09）、{@code \n}（0x0A）与 {@code \r}（0x0D）：制表符是表格文本的列分隔，
     * 删掉它会让 {@code DocumentTriage.buildProfile} 的表格相似度失真。
     */
    public static String cleanTextContent(String text) {
        if (text == null) {
            return "";
        }
        String stripped = HTML_TAG.matcher(text).replaceAll("");
        StringBuilder builder = new StringBuilder(stripped.length());
        for (int index = 0; index < stripped.length(); index += 1) {
            char character = stripped.charAt(index);
            boolean control = (character >= 0x00 && character <= 0x08)
                    || character == 0x0B || character == 0x0C
                    || (character >= 0x0E && character <= 0x1F)
                    || character == 0x7F;
            if (!control) {
                builder.append(character);
            }
        }
        return THREE_NEWLINES.matcher(builder.toString()).replaceAll("\n\n").trim();
    }

    /**
     * 一张工作表的响应形状，供各二进制适配器复用。
     *
     * <p>两处上限都是 API 契约：{@code rows} 报<b>真实</b>行数（截断前），{@code data} 只带前
     * {@link #TABULAR_SHEET_MAX_ROWS} 行、单元格截到 {@link #TABULAR_CELL_MAX_CHARS} 字符，
     * 超限时 {@code dataTruncated} 置真——前端靠这个标记提示「表格过大，仅预览部分行」。
     *
     * <p>表头用逐列取值而不是把整表转 CSV 再按逗号切：引号内含逗号的单元格会把 CSV 拆错列。
     *
     * @param aoa {@code sheet_to_json(ws, {header:1, defval:''})} 的等价物，首行是表头
     */
    public static ObjectNode sheetEntry(String name, JsonNode aoa) {
        ArrayNode matrix = JsonValues.isArray(aoa) ? (ArrayNode) aoa : Json.arr();
        ArrayNode headers = Json.arr();
        if (matrix.size() > 0 && JsonValues.isArray(matrix.get(0))) {
            for (JsonNode cell : matrix.get(0)) {
                String header = JsonValues.jsString(cell).trim();
                if (!header.isEmpty()) {
                    headers.add(header);
                }
            }
        }
        ArrayNode data = Json.arr();
        int last = Math.min(matrix.size(), 1 + TABULAR_SHEET_MAX_ROWS);
        for (int rowIndex = 1; rowIndex < last; rowIndex += 1) {
            ArrayNode cells = Json.arr();
            if (JsonValues.isArray(matrix.get(rowIndex))) {
                for (JsonNode cell : matrix.get(rowIndex)) {
                    String text = JsonValues.jsString(cell);
                    cells.add(text.length() > TABULAR_CELL_MAX_CHARS
                            ? text.substring(0, TABULAR_CELL_MAX_CHARS) : text);
                }
            }
            data.add(cells);
        }
        ObjectNode sheet = Json.obj();
        sheet.put("name", name == null ? "" : name);
        sheet.set("headers", headers);
        sheet.put("rows", Math.max(0, matrix.size() - 1));
        sheet.set("data", data);
        sheet.put("dataTruncated", matrix.size() - 1 > TABULAR_SHEET_MAX_ROWS);
        return sheet;
    }

    /**
     * 拼出 {@code POST /parse-document} 的响应体，对应 {@code parseDocumentToText} 的收尾段。
     *
     * <p>{@code totalLength} 记的是<b>截断前</b>的长度，前端据此提示「文档过大已截断」。
     *
     * <p>截断只对 LLM 抽取通道生效（docx / pdf 的纯文本）；<b>xlsx / xls 不截断</b>——
     * ID 直连建树零 LLM，需要全量行，截断既丢行又会把末行切在 scenes JSON 的引号中间，
     * 导致 {@code CsvParser} 整段作废，ID 直连检测空转退化成几十块 LLM 串行抽取。
     *
     * @param sheets 二进制表格通道的 {@link #sheetEntry} 列表；文本通道传 null（响应里保留键、值为 null）
     * @throws GraphBuilderException 清洗后无文本时抛 422 {@code ORG_GRAPH_PARSE_NO_TEXT}
     */
    public static ObjectNode assemble(String fileName, String format, String text, JsonNode sheets) {
        String content = text == null ? "" : text;
        int totalLength = content.length();
        boolean truncated = totalLength > MAX_CHARS && !"xlsx".equals(format) && !"xls".equals(format);
        if (truncated) {
            content = content.substring(0, MAX_CHARS);
        }
        if (content.trim().isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.PARSE_NO_TEXT,
                    "文档解析后无可提取文本（可能是扫描件/空文档）", 422);
        }
        ObjectNode result = Json.obj();
        result.put("fileName", fileName == null ? "" : fileName);
        result.put("format", format == null ? "text" : format);
        result.put("totalLength", totalLength);
        result.put("truncated", truncated);
        result.put("maxChars", MAX_CHARS);
        if (sheets == null) {
            result.putNull("sheets");
        } else {
            result.set("sheets", sheets.deepCopy());
        }
        result.put("text", content);
        result.put("preview", content.substring(0, Math.min(PREVIEW_CHARS, content.length())));
        return result;
    }
}
