package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsUtf8;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Node {@code tools/vector-qa/workbook.js} 的 {@code readCsv}——UTF-8 CSV（可带 BOM）
 * 解析成与 {@code readWorkbook} 同形的单表结构，测试集上传走这一条。
 *
 * <p><b>这不是「一个 CSV 解析器」，而是「SheetJS 在 {@code type:'string', raw:true} 下会怎么走」。</b>
 * workbook.js 自己只写了三行（剥 BOM、{@code XLSX.read(text, {type:'string', raw:true})}、
 * {@code sheet_to_json(ws, {header:1, defval:'', raw:false})}），真正的语义散在 xlsx.js 的四处，
 * 本类按调用顺序逐层复刻：
 * <ol>
 *   <li>{@code readSync} 的<b>首字节分发</b>（{@link #parse}）：{@code PK} 走 zip、{@code \t}+控制符走
 *       BIFF、{@code <} 走 {@code parse_xlml}、{@code \n \r 空格} 走 {@code read_plaintext}……
 *       只有兜底那支才是 CSV；</li>
 *   <li>{@code read_plaintext}（{@link #plaintext}）：跳过前导 {@code \n \r 空格}，
 *       撞到 {@code <} 就<b>从那里</b>转 {@code parse_xlml}（前导空白被丢掉），否则整串走 PRN；</li>
 *   <li>{@code parse_xlml} 的 opening 嗅探（{@link #xlml}）：前 1024 字符转小写、
 *       <b>抹掉 {@code "…"} 片段</b>，再比「{@code >} 的位置」与「{@code ,} / {@code ;} 的位置」
 *       ——{@code >} 更靠后就当 PRN（CSV），否则按 HTML / XLML 处理；</li>
 *   <li>{@code PRN.dsv_to_sheet_str}（{@link #dsv}）：{@code sep=} 前缀 → {@code guessSep} →
 *       逐格 {@code finish_cell} → range 生长 → 矩形化。</li>
 * </ol>
 *
 * <p>六条最容易移植错的口径（全部有 golden 用例逐字钉住，见 {@code 03-parity-testing.md} §3.28）：
 * <ul>
 *   <li><b>{@code raw:true} 让类型识别整段短路</b>：{@code finish_cell} 在
 *       {@code else if(o.raw)} 处直接落 {@code t:'s'}，所以数字 / 日期 / {@code TRUE} /
 *       {@code =公式} <b>一律是字符串</b>，{@code raw:false} 的 SSF 渲染压根不参与
 *       （⇒ 别把 2D-2 的 SSF 语料搬到这条通道上）；</li>
 *   <li><b>空格子不进表，由 {@code defval:''} 补</b>：{@code s.length === 0} 的格子是
 *       {@code t:'z'}，压根不写进 sheet 对象，但 range <b>照样生长</b> ⇒ 矩形化后是 {@code ''}。
 *       这条决定了「{@code "a,,c"} 与 {@code "a, ,c"} 不同」以及「{@code '""'} 是空格子」；</li>
 *   <li><b>引号只在格子开头才算引号</b>：{@code instr} 的翻转条件是
 *       {@code startcc === 0x22}（<b>格子</b>首字符），不是「当前在引号里」⇒
 *       {@code x"y"} 是字面量，{@code "a"b"c"} 也是；</li>
 *   <li><b>尾随换行不多出一行</b>：循环结束后补的那次 {@code finish_cell} 有条件
 *       {@code end - start > 0}，而 {@code 'a,b\n'} 收尾时 {@code start === end}；</li>
 *   <li><b>表头 trim、数据行不 trim</b>：{@code headers} 走 {@code String(v).trim()}
 *       （JS 空白集含 {@code U+FEFF} ⇒ 「双 BOM」那例的第二个 BOM 是被 trim 吃掉的，
 *       不是被 debom 吃掉的），{@code rows} 是 {@code aoa.slice(1)} 原样；</li>
 *   <li><b>嗅探窗口只有前 1024 字符</b>：{@code guessSep} 与 opening 都是
 *       {@code slice(0, 1024)}，第 1025 个字符之后的分隔符<b>不算票</b>。</li>
 * </ul>
 *
 * <p>⚠ 与 {@code core/text/CsvParser} 没有任何关系：那个是
 * {@code knowledge-builder-data-import.js} 的<b>严格</b>逗号解析（引号必须在字段开头、
 * 表头不许重复、脏数据直接判错），这里是 SheetJS 的<b>宽松</b>多分隔符解析（脏数据尽量读出点什么）。
 * 两者对同一份输入给出的结论可以完全相反，别互相替换。
 */
public final class VectorQaCsv {

    /**
     * SheetJS 的 {@code sheet_to_workbook} 给单表工作簿恒定用的名字。
     *
     * <p>⇒ workbook.js 里 {@code name || 'csv'} 的那条回落<b>永远取不到</b>
     * （golden 用例 {@code csv.getSheetOnReadCsvResult} 把「按 {@code 'csv'} 查是 null」钉住了）。
     */
    public static final String DEFAULT_SHEET_NAME = "Sheet1";

    /** {@code guessSep} 与 opening 嗅探共同的窗口宽度。 */
    static final int SNIFF_LIMIT = 1024;

    /**
     * {@code guess_seps} 的四个分隔符，<b>按 JS 对象整数键的升序遍历顺序</b>排
     * （9 → 44 → 59 → 124）。这个顺序是结果的一部分：计数打平时排序稳定性靠它兜底。
     */
    static final int[] SEPARATOR_CODES = {0x09, 0x2C, 0x3B, 0x7C};

    /** {@code guess_sep_weights} 的同序权重（逗号 3 &gt; 制表 2 &gt; 分号 1 &gt; 竖线 0）。 */
    static final int[] SEPARATOR_WEIGHTS = {2, 3, 1, 0};

    /** {@code parse_xlml} 判定 HTML 的七个标签前缀，顺序与 SheetJS 的数组一致。 */
    static final String[] HTML_TAGS = {"html", "table", "head", "meta", "script", "style", "div"};

    /** {@code html_to_workbook} 找表用的正则（{@code [\s\S]} ⇒ 跨行，{@code i} ⇒ 大小写无关）。 */
    private static final Pattern HTML_TABLE =
            Pattern.compile("<table[\\s\\S]*?>[\\s\\S]*?</table>", Pattern.CASE_INSENSITIVE);

    /** {@code DBF_SUPPORTED_VERSIONS}。 */
    private static final int[] DBF_VERSIONS = {0x02, 0x03, 0x30, 0x31, 0x83, 0x8B, 0x8C, 0xF5};

    /** CFB（老 xls）的八字节魔数。 */
    private static final int[] CFB_MAGIC = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1};

    /** {@code prn_to_sheet} 在进 DSV 之前先看的 SocialCalc 前缀。 */
    private static final String SOCIALCALC_PREFIX = "socialcalc:version:";

    /** Node 的 {@code html_to_workbook} 找不到表时的原文案，会被路由原样回给前端。 */
    static final String HTML_NO_TABLE_MESSAGE = "Invalid HTML: could not find <table>";

    /**
     * 「字节不够八位」的哨兵。<b>不能用 {@code -1}</b>：JS 的 {@code charCodeAt} 越界给
     * {@code NaN}，而 {@code NaN <= 12} 是<b>假</b>；Java 的 {@code -1 <= 12} 是<b>真</b>
     * ⇒ 短输入会被误判成 DBF。取 256 让所有 {@code <=} / {@code <} / {@code ==} 比较都落空。
     */
    private static final int MISSING_BYTE = 0x100;

    /** 同上，字符版的哨兵（{@code charCodeAt} 越界是 {@code NaN}，{@code NaN === 0x22} 为假）。 */
    private static final int MISSING_CHAR = -1;

    private VectorQaCsv() {
    }

    /**
     * {@code readCsv(buffer)}：Buffer 通道（路由上传走的就是这一条）。
     *
     * <p>解码用 {@link JsUtf8} 而不是 {@code new String(bytes, UTF_8)}：Node 的
     * {@code Buffer#toString('utf8')} 是 WHATWG 口径，对畸形字节的替换粒度与 JDK 不同
     * （代理区三字节 {@code ED A0 80} Node 给 3 个 U+FFFD、JDK 只给 1 个）。
     *
     * @param bytes UTF-8 字节；{@code null} / 空数组按空文本处理
     * @return 单表工作簿
     * @throws VectorQaTextFormatException 首字节分发落到未移植的格式分支
     */
    public static VectorQaWorkbook readCsv(byte[] bytes) {
        return parse(JsUtf8.decode(bytes));
    }

    /**
     * {@code readCsv(text)}：字符串通道。
     *
     * <p>{@code null} 折成空串，对应 Node 的 {@code String(buffer || '')} 对假值的处理
     * （golden 的 {@code readCsvNullInputCoercesToEmpty} / {@code readCsvFalsyNumberCoercesToEmpty}）。
     * 数字 / 数组 / 对象的强转是 Node 侧的死代码（路由永远传 Buffer），按纪律 8 不进 golden。
     *
     * @param text CSV 原文；{@code null} 视作空串
     * @return 单表工作簿
     * @throws VectorQaTextFormatException 首字节分发落到未移植的格式分支
     */
    public static VectorQaWorkbook readCsvText(String text) {
        return parse(text == null ? "" : text);
    }

    // ══════════════════════════ 第 1 层：readSync 的首字节分发 ══════════════════════════

    /**
     * {@code readSync} 的那个 {@code switch((n = firstbyte(d, o))[0])}。
     *
     * <p>⚠ 分发看的是 <b>{@code bstrify} 之后的字节</b>，也就是「文本重新按 UTF-8 编码」的头八字，
     * <b>不是</b>上传的原始字节：{@code readCsv} 先把 Buffer 解成字符串，{@code XLSX.read} 再把它
     * 编回去。所以一个非 ASCII 开头的文本，首字节永远落在 {@code 0xC2..0xF4}，
     * 那些 {@code 0xD0 / 0xFF / 0x89} 分支<b>不可达</b>；{@code 0xEF} 可达只是因为
     * 「双 BOM」剥掉一个还剩一个。
     */
    private static VectorQaWorkbook parse(String raw) {
        String text = !raw.isEmpty() && raw.charAt(0) == '\uFEFF' ? raw.substring(1) : raw;
        int[] head = firstEight(text.getBytes(StandardCharsets.UTF_8));
        switch (head[0]) {
            case 0x09:
                if (head[1] <= 0x08) {
                    throw reject("biff");
                }
                break;
            case 0x0A:
            case 0x0D:
            case 0x20:
                return plaintext(text);
            case 0x3C:
                return xlml(text);
            case 0x49:
                if (head[1] == 0x49 && head[2] == 0x2A && head[3] == 0x00) {
                    throw reject("tiff");
                }
                if (head[1] == 0x44) {
                    throw reject("wbId");
                }
                break;
            case 0x50:
                if (head[1] == 0x4B && head[2] < 0x09 && head[3] < 0x09) {
                    throw reject("zip");
                }
                return prn(text);
            case 0x54:
                if (head[1] == 0x41 && head[2] == 0x42 && head[3] == 0x4C) {
                    throw reject("dif");
                }
                return prn(text);
            case 0x7B:
                if (head[1] == 0x5C && head[2] == 0x72 && head[3] == 0x74) {
                    throw reject("rtf");
                }
                return prn(text);
            case 0xD0:
                if (Arrays.equals(head, CFB_MAGIC)) {
                    throw reject("cfb");
                }
                break;
            case 0xEF:
                return head[3] == 0x3C ? xlml(text) : prn(text);
            case 0xFF:
                if (head[1] == 0xFE) {
                    throw reject("utf16");
                }
                if (head[1] == 0x00 && head[2] == 0x02 && head[3] == 0x00) {
                    throw reject("lotus");
                }
                break;
            case 0x00:
                if (head[1] == 0x00 && ((head[2] >= 0x02 && head[3] == 0x00)
                        || (head[2] == 0x00 && (head[3] == 0x08 || head[3] == 0x09)))) {
                    throw reject("lotus");
                }
                break;
            case 0x03:
            case 0x83:
            case 0x8B:
            case 0x8C:
                throw reject("dbf");
            case 0x89:
                if (head[1] == 0x50 && head[2] == 0x4E && head[3] == 0x47) {
                    throw reject("png");
                }
                break;
            default:
                break;
        }
        if (isDbfVersion(head)) {
            throw reject("dbf");
        }
        return prn(text);
    }

    /** {@code read_plaintext}：跳前导 {@code \n \r 空格}，撞 {@code <} 就从那里转 {@code parse_xlml}。 */
    private static VectorQaWorkbook plaintext(String text) {
        int index = 0;
        while (index < text.length()) {
            char current = text.charAt(index);
            if (current == '\n' || current == '\r' || current == ' ') {
                index += 1;
                continue;
            }
            if (current == '<') {
                // ⚠ 是 slice(i)：被跳过的前导空白**真的丢了**（golden 的
                // readCsvLeadingNewlinesDroppedBeforeAngleSniff 钉的就是这条）
                return xlml(text.substring(index));
            }
            break;
        }
        return prn(text);
    }

    /**
     * {@code parse_xlml} 的 opening 嗅探：PRN（= CSV）／HTML／XLML 三分。
     *
     * <p>{@code (opening.indexOf(">") & 1023) > Math.min(indexOf(",") & 1023, indexOf(";") & 1023)}
     * 里的 {@code & 1023} 是把「找不到」的 {@code -1} 折成 {@code 1023}（因为
     * {@code -1 & 1023 === 1023}），于是「没有 {@code >}」恒大于任何真实位置 ⇒ 判成 PRN。
     * opening 只有 1024 字符，真实位置也就 {@code <= 1023}，{@code & 1023} 对它是恒等。
     */
    private static VectorQaWorkbook xlml(String text) {
        String opening = stripQuotedSpans(sniffWindow(text).toLowerCase(Locale.ROOT));
        int angle = opening.indexOf('>');
        int comma = opening.indexOf(',');
        int semi = opening.indexOf(';');
        if ((angle & 1023) > Math.min(comma & 1023, semi & 1023)) {
            return prn(text);
        }
        if (!opening.contains("<?xml")) {
            for (String tag : HTML_TAGS) {
                if (opening.contains("<" + tag)) {
                    return html(text);
                }
            }
        }
        throw reject("xlml");
    }

    /**
     * HTML 分支。Node 会用 {@code html_to_sheet} 真把表读出来，Java 侧<b>没有移植</b>这条通道
     * （那是另一个 HTML 表格解析器，且 {@code .csv} 里装 HTML 属于病态输入）。
     *
     * <p>两件事必须分开：找不到表时 Node <b>本来就抛</b>，文案逐字照抄即可
     * （{@code assertThrows} 对 {@code name === 'Error'} 的域内错误是<b>比文案</b>的）；
     * 找到表时 Node 成功、Java 拒绝 ⇒ 这是一处<b>已登记的行为分叉</b>，见台账 #226。
     */
    private static VectorQaWorkbook html(String text) {
        if (!HTML_TABLE.matcher(text).find()) {
            throw new VectorQaTextFormatException("html", HTML_NO_TABLE_MESSAGE);
        }
        throw reject("html");
    }

    /** {@code PRN.to_workbook}：SocialCalc 前缀先看一眼，然后就是 {@code dsv_to_sheet_str}。 */
    private static VectorQaWorkbook prn(String text) {
        if (text.startsWith(SOCIALCALC_PREFIX)) {
            throw reject("eth");
        }
        return toSheet(dsv(text));
    }

    // ══════════════════════════ 第 4 层：dsv_to_sheet_str ══════════════════════════

    /**
     * {@code dsv_to_sheet_str(str, {raw:true})} 的等价实现，直接产出矩形 AOA
     * （= {@code sheet_to_json(ws, {header:1, defval:''})} 的结果）。
     *
     * <p>中间的「稀疏 sheet 对象 + {@code !ref}」被跳过了：{@code raw:true} 下格子只有
     * 「字符串」与「不存在」两种状态，而 {@code defval:''} 又把「不存在」补成空串 ⇒
     * 稀疏表 + range 与「按 range 矩形化后的字符串矩阵」是同一个东西。
     */
    static List<List<String>> dsv(String text) {
        String body = text;
        char separator;
        if (body.startsWith("sep=")) {
            int fifth = charAt(body, 5);
            int sixth = charAt(body, 6);
            if (fifth == 0x0D && sixth == 0x0A) {
                separator = body.charAt(4);
                body = body.substring(7);
            } else if (fifth == 0x0D || fifth == 0x0A) {
                separator = body.charAt(4);
                body = body.substring(6);
            } else {
                // ⚠ 这一支**不切**字符串：'sep=;' 这种没有换行的会把 'sep=' 自己当成第一格
                separator = guessSep(sniffWindow(body));
            }
        } else {
            separator = guessSep(sniffWindow(body));
        }
        // ⚠ startcc 取自 CRLF 归一**之前**（SheetJS 就是这么写的）。两者只在「文本以 \r\n 开头」时
        // 不同，而 \r → \n 都不是引号 ⇒ 这条先后顺序**不可观察**；照抄只为不做无谓的偏离。
        int startCode = body.isEmpty() ? MISSING_CHAR : body.charAt(0);
        Cursor cursor = new Cursor(body.replace("\r\n", "\n"), separator, startCode);
        cursor.run();
        return cursor.rectangular();
    }

    /** {@code toSheet}：AOA → {@code { name:'Sheet1', headers: trim(第 1 行), rows: 其余 }}。 */
    private static VectorQaWorkbook toSheet(List<List<String>> aoa) {
        List<String> headers = new ArrayList<>();
        List<List<JsonNode>> rows = new ArrayList<>();
        if (!aoa.isEmpty()) {
            for (String cell : aoa.get(0)) {
                headers.add(JsonValues.jsTrim(cell));
            }
            for (int index = 1; index < aoa.size(); index += 1) {
                List<JsonNode> row = new ArrayList<>();
                for (String cell : aoa.get(index)) {
                    row.add(TextNode.valueOf(cell));
                }
                rows.add(row);
            }
        }
        return VectorQaWorkbook.ofSingle(VectorQaSheet.of(DEFAULT_SHEET_NAME, headers, rows));
    }

    /**
     * {@code guess_sep(str.slice(0, 1024))}。
     *
     * <p>算法：数引号外的四种分隔符 → 按<b>（计数，权重）升序</b>排 → 取<b>最后一个</b>。
     * 一个都没数到就退化成「按权重排」，于是恒选逗号。
     *
     * <p>⚠ 两处必须照抄：① 计数打平时比的是 {@code guess_sep_weights}（逗号 3 最大 ⇒ 赢），
     * 而排序是<b>升序</b>后 {@code pop()}，所以「权重大的排后面」正好等于「权重大的赢」；
     * ② 遍历顺序是 JS 对象整数键的升序（9 → 44 → 59 → 124），排序稳定 ⇒ 这个顺序在
     * 「计数与权重都打平」时（不可能，权重互异）才起作用，但仍按原序建表以免日后改错。
     *
     * @param window 已经 {@code slice(0, 1024)} 过的文本
     * @return 分隔符
     */
    static char guessSep(String window) {
        int[] counts = new int[SEPARATOR_CODES.length];
        boolean inQuotes = false;
        for (int index = 0; index < window.length(); index += 1) {
            char current = window.charAt(index);
            if (current == '"') {
                inQuotes = !inQuotes;
                continue;
            }
            if (inQuotes) {
                continue;
            }
            for (int slot = 0; slot < SEPARATOR_CODES.length; slot += 1) {
                if (current == SEPARATOR_CODES[slot]) {
                    counts[slot] += 1;
                    break;
                }
            }
        }
        List<int[]> ranked = new ArrayList<>();
        for (int slot = 0; slot < SEPARATOR_CODES.length; slot += 1) {
            if (counts[slot] > 0) {
                ranked.add(new int[] {counts[slot], slot});
            }
        }
        if (ranked.isEmpty()) {
            for (int slot = 0; slot < SEPARATOR_CODES.length; slot += 1) {
                ranked.add(new int[] {SEPARATOR_WEIGHTS[slot], slot});
            }
        }
        ranked.sort((left, right) -> left[0] != right[0]
                ? Integer.compare(left[0], right[0])
                : Integer.compare(SEPARATOR_WEIGHTS[left[1]], SEPARATOR_WEIGHTS[right[1]]));
        return (char) SEPARATOR_CODES[ranked.get(ranked.size() - 1)[1]];
    }

    /** {@code str.slice(0, 1024)}。 */
    private static String sniffWindow(String text) {
        return text.length() > SNIFF_LIMIT ? text.substring(0, SNIFF_LIMIT) : text;
    }

    /**
     * {@code opening.replace(/".*?"/g, "")}。
     *
     * <p>手写而不用 {@link Pattern}：JS 的 {@code .} 不匹配 {@code \n \r \u2028 \u2029} 这四个
     * 行终止符，而 Java 的 {@code .} 还额外把 {@code \u0085}（NEL）当行终止符 ⇒ 直接用正则会在
     * 含 NEL 的 opening 上分叉。非贪婪 + 全局的语义是「匹配失败就从下一个字符重试」，下面的
     * 「找不到闭合引号就原样吐出当前字符并前进一步」正是这个。
     */
    static String stripQuotedSpans(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int index = 0;
        while (index < text.length()) {
            if (text.charAt(index) == '"') {
                int close = index + 1;
                while (close < text.length()
                        && text.charAt(close) != '"'
                        && !isJsLineTerminator(text.charAt(close))) {
                    close += 1;
                }
                if (close < text.length() && text.charAt(close) == '"') {
                    index = close + 1;
                    continue;
                }
            }
            out.append(text.charAt(index));
            index += 1;
        }
        return out.toString();
    }

    /** JS 的四个行终止符（正则的 {@code .} 与 {@code ^ $} 都按这套算）。 */
    private static boolean isJsLineTerminator(char value) {
        return value == '\n' || value == '\r' || value == '\u2028' || value == '\u2029';
    }

    /** {@code firstbyte(d, o)}：头八个字节，不足补 {@link #MISSING_BYTE}。 */
    private static int[] firstEight(byte[] bytes) {
        int[] head = new int[8];
        Arrays.fill(head, MISSING_BYTE);
        for (int index = 0; index < Math.min(head.length, bytes.length); index += 1) {
            head[index] = bytes[index] & 0xFF;
        }
        return head;
    }

    /** {@code DBF_SUPPORTED_VERSIONS.indexOf(n[0]) > -1 && n[2] <= 12 && n[3] <= 31}。 */
    private static boolean isDbfVersion(int[] head) {
        for (int version : DBF_VERSIONS) {
            if (head[0] == version) {
                return head[2] <= 12 && head[3] <= 31;
            }
        }
        return false;
    }

    private static VectorQaTextFormatException reject(String branch) {
        return new VectorQaTextFormatException(branch,
                "上传的文件不是 CSV/TSV 文本（按内容它属于 " + branch + " 格式，这条通道没有移植）");
    }

    /** {@code charCodeAt}：越界给 {@link #MISSING_CHAR}（对应 JS 的 {@code NaN}）。 */
    private static int charAt(String text, int index) {
        return index < text.length() ? text.charAt(index) : MISSING_CHAR;
    }

    /**
     * {@code dsv_to_sheet_str} 的游标 + {@code finish_cell} 闭包。
     *
     * <p>写成类而不是一个长方法，是因为 {@code finish_cell} 在 JS 里是个读写六个外层变量的闭包，
     * 而且<b>循环结束后还会被再调一次</b>（用的是循环里最后一次留下的 {@code cc}）——
     * 用数组当「可变局部变量」传进去只会更难读。
     */
    private static final class Cursor {

        private final String text;
        private final int separatorCode;
        private final Map<Long, String> cells = new HashMap<>();

        private int start;
        private int row;
        private int column;
        private int maxRow;
        private int maxColumn;
        private int startCode;
        private int currentCode;
        private boolean inQuotes;

        Cursor(String text, char separator, int startCode) {
            this.text = text;
            this.separatorCode = separator;
            this.startCode = startCode;
        }

        /** {@code outer: for(;end < str.length;++end) switch(...)}；{@code sheetRows} 没设 ⇒ 不会 break。 */
        void run() {
            for (int end = 0; end < text.length(); end += 1) {
                currentCode = text.charAt(end);
                if (currentCode == '"') {
                    if (startCode == '"') {
                        inQuotes = !inQuotes;
                    }
                } else if (currentCode == separatorCode || currentCode == '\n' || currentCode == '\r') {
                    if (!inQuotes) {
                        finishCell(end);
                    }
                }
            }
            if (text.length() - start > 0) {
                finishCell(text.length());
            }
        }

        /**
         * {@code finish_cell()}。
         *
         * <p>四步：切出格子 → 剥引号 → 非空才写进表（{@code raw:true} 下恒为字符串）→
         * 推进游标并<b>无条件</b>让 range 生长（空格子也算，这就是「{@code 'a,,c'} 撑出三列」的来源）。
         */
        private void finishCell(int end) {
            String value = text.substring(start, end);
            if (!value.isEmpty() && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
                // ⚠ 单个 '"' 也满足首尾都是引号：JS 的 slice(1,-1) 给空串，Java 的 substring(1,0) 会抛
                value = value.length() >= 2 ? value.substring(1, value.length() - 1).replace("\"\"", "\"") : "";
            }
            if (!value.isEmpty()) {
                cells.put(cellKey(row, column), value);
            }
            start = end + 1;
            startCode = charAt(text, start);
            if (maxColumn < column) {
                maxColumn = column;
            }
            if (maxRow < row) {
                maxRow = row;
            }
            if (currentCode == separatorCode) {
                column += 1;
            } else {
                column = 0;
                row += 1;
            }
        }

        /** {@code !ref} 的矩形化 + {@code defval:''}；range 起点恒为 A1，所以至少是 1×1。 */
        List<List<String>> rectangular() {
            List<List<String>> aoa = new ArrayList<>();
            for (int rowIndex = 0; rowIndex <= maxRow; rowIndex += 1) {
                List<String> line = new ArrayList<>();
                for (int columnIndex = 0; columnIndex <= maxColumn; columnIndex += 1) {
                    String value = cells.get(cellKey(rowIndex, columnIndex));
                    line.add(value == null ? "" : value);
                }
                aoa.add(line);
            }
            return aoa;
        }

        private static Long cellKey(int row, int column) {
            return Long.valueOf(((long) row << 32) | (column & 0xFFFFFFFFL));
        }
    }
}
