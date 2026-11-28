package com.graphbuilder.core.text;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SheetJS {@code ssf.js}（打包进 {@code xlsx/xlsx.js} 的 238–1200 行）的忠实移植：
 * 把单元格的<b>原始值</b>按<b>数字格式串</b>渲染成显示文本。
 *
 * <p>为什么必须移植而不是用 POI 的 {@code DataFormatter}：对拍口径是「零 diff」，而两者在
 * 1558 组（41 种格式 × 38 个值）语料上有 <b>629 组（40.4%）</b>不一致，且没有任何一种格式是全对的。
 * 分歧来自舍入口径与边界处理，不是能靠参数调平的：
 *
 * <ul>
 *   <li>{@code #,##0.00} + {@code 0.145} → SSF {@code "0.14"}（二进制精确值 + 半上取整），POI {@code "0.15"}；</li>
 *   <li>日期格式 + 负值 → SSF 输出<b>空串</b>（{@code eval_fmt} 的 {@code if(v < 0) return ""}），POI 给 1970 附近的日期；</li>
 *   <li>{@code m/d/yy} + {@code 0} → SSF {@code "1/0/00"}（存在「1 月 0 日」），POI {@code "12/31/99"}；</li>
 *   <li>{@code General} + {@code 1/3} → SSF {@code "0.333333333"}（9 位，{@code toPrecision(10+V)}），POI 给 10 位；</li>
 *   <li>{@code [h]:mm:ss} + {@code 1234.5678} → SSF {@code "29629:37:38"}，POI {@code "29629:37:37"}（秒的进位口径）；</li>
 *   <li>{@code # ?/?} / {@code #,##0.00_)} 之类的补位空格，POI 一律不补。</li>
 * </ul>
 *
 * <p>移植纪律：<b>逐行照抄，不「顺手修正」</b>。SSF 里有大量看着像 bug 的行为其实是契约
 * （{@code if(txt=="ID") txt='"ID"'} 同级别的怪癖），改一处就会在 golden 上炸出一片。
 * 验收语料是 {@code parity/ssf-golden.tsv}（{@code parity/ssf.js} 在 Node 侧调
 * {@code XLSX.SSF.format} 实跑产出，8855 行 = 72 种格式串 + 83 个内建 fmtid × 53 个值），
 * 见 {@code SheetJsFormatTest}。
 *
 * <p>不实现的部分：{@code b2}（Hijri 历）按 SheetJS 的 {@code SSF_fix_hijri} 原样移植，
 * 但其中 {@code date < 60} 的比较在 JS 里是 Date 与数字比（走 {@code getTime()}），
 * 这里按 UTC 午夜还原，跨时区可能有 1 天差异——{@code B2} 格式在真实语料中不出现。
 */
public final class SheetJsFormat {

    /** JS {@code Math.LOG10E} 的精确双精度值。 */
    private static final double LOG10E = 0.4342944819032518d;

    /** {@code pad0r} 的分界：{@code Math.pow(2, 32)}。 */
    private static final double P2_32 = 4294967296.0d;

    private static final String[][] DAYS = {
            {"Sun", "Sunday"}, {"Mon", "Monday"}, {"Tue", "Tuesday"}, {"Wed", "Wednesday"},
            {"Thu", "Thursday"}, {"Fri", "Friday"}, {"Sat", "Saturday"}};

    private static final String[][] MONTHS = {
            {"J", "Jan", "January"}, {"F", "Feb", "February"}, {"M", "Mar", "March"},
            {"A", "Apr", "April"}, {"M", "May", "May"}, {"J", "Jun", "June"},
            {"J", "Jul", "July"}, {"A", "Aug", "August"}, {"S", "Sep", "September"},
            {"O", "Oct", "October"}, {"N", "Nov", "November"}, {"D", "Dec", "December"}};

    /** 单元格错误码 → 文本，对应 {@code BErr}。 */
    private static final Map<Integer, String> BERR = new HashMap<>();

    /** 内建格式表，对应 {@code table_fmt}。 */
    private static final Map<Integer, String> TABLE_FMT = new HashMap<>();

    /** 内建 id 的隐式格式串，对应 {@code SSFImplicit}（{@code safe_format} 会把它 load 进 {@code table_fmt}）。 */
    private static final Map<Integer, String> IMPLICIT = new HashMap<>();

    /** 「这个 id 其实等同于那个 id」的映射，对应 {@code SSF_default_map}。 */
    private static final Map<Integer, Integer> DEFAULT_MAP = new HashMap<>();

    /** 会计/货币类的无等价内建格式，对应 {@code SSF_default_str}。 */
    private static final Map<Integer, String> DEFAULT_STR = new HashMap<>();

    static {
        BERR.put(0x00, "#NULL!");
        BERR.put(0x07, "#DIV/0!");
        BERR.put(0x0F, "#VALUE!");
        BERR.put(0x17, "#REF!");
        BERR.put(0x1D, "#NAME?");
        BERR.put(0x24, "#NUM!");
        BERR.put(0x2A, "#N/A");
        BERR.put(0x2B, "#GETTING_DATA");
        BERR.put(0xFF, "#WTF?");

        // 以下四张表由 parity/tables.js 从 node_modules/xlsx/xlsx.js 里 dump 出来后机械生成，
        // 不要手抄——SSFImplicit 与 SSF_default_str 的转义规则不同（前者是单引号串，
        // '\(' 会塌成 '('；后者是 '\\(' 保留反斜杠），肉眼比对必然出错。
        // 重算方式见 docs/03-parity-testing.md §3.9。
        TABLE_FMT.put(0, "General");
        TABLE_FMT.put(1, "0");
        TABLE_FMT.put(2, "0.00");
        TABLE_FMT.put(3, "#,##0");
        TABLE_FMT.put(4, "#,##0.00");
        TABLE_FMT.put(9, "0%");
        TABLE_FMT.put(10, "0.00%");
        TABLE_FMT.put(11, "0.00E+00");
        TABLE_FMT.put(12, "# ?/?");
        TABLE_FMT.put(13, "# ??/??");
        TABLE_FMT.put(14, "m/d/yy");
        TABLE_FMT.put(15, "d-mmm-yy");
        TABLE_FMT.put(16, "d-mmm");
        TABLE_FMT.put(17, "mmm-yy");
        TABLE_FMT.put(18, "h:mm AM/PM");
        TABLE_FMT.put(19, "h:mm:ss AM/PM");
        TABLE_FMT.put(20, "h:mm");
        TABLE_FMT.put(21, "h:mm:ss");
        TABLE_FMT.put(22, "m/d/yy h:mm");
        TABLE_FMT.put(37, "#,##0 ;(#,##0)");
        TABLE_FMT.put(38, "#,##0 ;[Red](#,##0)");
        TABLE_FMT.put(39, "#,##0.00;(#,##0.00)");
        TABLE_FMT.put(40, "#,##0.00;[Red](#,##0.00)");
        TABLE_FMT.put(45, "mm:ss");
        TABLE_FMT.put(46, "[h]:mm:ss");
        TABLE_FMT.put(47, "mmss.0");
        TABLE_FMT.put(48, "##0.0E+0");
        TABLE_FMT.put(49, "@");
        TABLE_FMT.put(56, "\"上午/下午 \"hh\"時\"mm\"分\"ss\"秒 \"");

        IMPLICIT.put(5, "\"$\"#,##0_);\\(\"$\"#,##0\\)");
        IMPLICIT.put(6, "\"$\"#,##0_);[Red]\\(\"$\"#,##0\\)");
        IMPLICIT.put(7, "\"$\"#,##0.00_);\\(\"$\"#,##0.00\\)");
        IMPLICIT.put(8, "\"$\"#,##0.00_);[Red]\\(\"$\"#,##0.00\\)");
        IMPLICIT.put(23, "General");
        IMPLICIT.put(24, "General");
        IMPLICIT.put(25, "General");
        IMPLICIT.put(26, "General");
        IMPLICIT.put(27, "m/d/yy");
        IMPLICIT.put(28, "m/d/yy");
        IMPLICIT.put(29, "m/d/yy");
        IMPLICIT.put(30, "m/d/yy");
        IMPLICIT.put(31, "m/d/yy");
        IMPLICIT.put(32, "h:mm:ss");
        IMPLICIT.put(33, "h:mm:ss");
        IMPLICIT.put(34, "h:mm:ss");
        IMPLICIT.put(35, "h:mm:ss");
        IMPLICIT.put(36, "m/d/yy");
        IMPLICIT.put(41, "_(* #,##0_);_(* (#,##0);_(* \"-\"_);_(@_)");
        IMPLICIT.put(42, "_(\"$\"* #,##0_);_(\"$\"* (#,##0);_(\"$\"* \"-\"_);_(@_)");
        IMPLICIT.put(43, "_(* #,##0.00_);_(* (#,##0.00);_(* \"-\"??_);_(@_)");
        IMPLICIT.put(44, "_(\"$\"* #,##0.00_);_(\"$\"* (#,##0.00);_(\"$\"* \"-\"??_);_(@_)");
        IMPLICIT.put(50, "m/d/yy");
        IMPLICIT.put(51, "m/d/yy");
        IMPLICIT.put(52, "m/d/yy");
        IMPLICIT.put(53, "m/d/yy");
        IMPLICIT.put(54, "m/d/yy");
        IMPLICIT.put(55, "m/d/yy");
        IMPLICIT.put(56, "m/d/yy");
        IMPLICIT.put(57, "m/d/yy");
        IMPLICIT.put(58, "m/d/yy");
        IMPLICIT.put(59, "0");
        IMPLICIT.put(60, "0.00");
        IMPLICIT.put(61, "#,##0");
        IMPLICIT.put(62, "#,##0.00");
        IMPLICIT.put(63, "\"$\"#,##0_);\\(\"$\"#,##0\\)");
        IMPLICIT.put(64, "\"$\"#,##0_);[Red]\\(\"$\"#,##0\\)");
        IMPLICIT.put(65, "\"$\"#,##0.00_);\\(\"$\"#,##0.00\\)");
        IMPLICIT.put(66, "\"$\"#,##0.00_);[Red]\\(\"$\"#,##0.00\\)");
        IMPLICIT.put(67, "0%");
        IMPLICIT.put(68, "0.00%");
        IMPLICIT.put(69, "# ?/?");
        IMPLICIT.put(70, "# ??/??");
        IMPLICIT.put(71, "m/d/yy");
        IMPLICIT.put(72, "m/d/yy");
        IMPLICIT.put(73, "d-mmm-yy");
        IMPLICIT.put(74, "d-mmm");
        IMPLICIT.put(75, "mmm-yy");
        IMPLICIT.put(76, "h:mm");
        IMPLICIT.put(77, "h:mm:ss");
        IMPLICIT.put(78, "m/d/yy h:mm");
        IMPLICIT.put(79, "mm:ss");
        IMPLICIT.put(80, "[h]:mm:ss");
        IMPLICIT.put(81, "mmss.0");

        DEFAULT_MAP.put(5, 37);
        DEFAULT_MAP.put(6, 38);
        DEFAULT_MAP.put(7, 39);
        DEFAULT_MAP.put(8, 40);
        DEFAULT_MAP.put(23, 0);
        DEFAULT_MAP.put(24, 0);
        DEFAULT_MAP.put(25, 0);
        DEFAULT_MAP.put(26, 0);
        DEFAULT_MAP.put(27, 14);
        DEFAULT_MAP.put(28, 14);
        DEFAULT_MAP.put(29, 14);
        DEFAULT_MAP.put(30, 14);
        DEFAULT_MAP.put(31, 14);
        DEFAULT_MAP.put(50, 14);
        DEFAULT_MAP.put(51, 14);
        DEFAULT_MAP.put(52, 14);
        DEFAULT_MAP.put(53, 14);
        DEFAULT_MAP.put(54, 14);
        DEFAULT_MAP.put(55, 14);
        DEFAULT_MAP.put(56, 14);
        DEFAULT_MAP.put(57, 14);
        DEFAULT_MAP.put(58, 14);
        DEFAULT_MAP.put(59, 1);
        DEFAULT_MAP.put(60, 2);
        DEFAULT_MAP.put(61, 3);
        DEFAULT_MAP.put(62, 4);
        DEFAULT_MAP.put(67, 9);
        DEFAULT_MAP.put(68, 10);
        DEFAULT_MAP.put(69, 12);
        DEFAULT_MAP.put(70, 13);
        DEFAULT_MAP.put(71, 14);
        DEFAULT_MAP.put(72, 14);
        DEFAULT_MAP.put(73, 15);
        DEFAULT_MAP.put(74, 16);
        DEFAULT_MAP.put(75, 17);
        DEFAULT_MAP.put(76, 20);
        DEFAULT_MAP.put(77, 21);
        DEFAULT_MAP.put(78, 22);
        DEFAULT_MAP.put(79, 45);
        DEFAULT_MAP.put(80, 46);
        DEFAULT_MAP.put(81, 47);
        DEFAULT_MAP.put(82, 0);

        DEFAULT_STR.put(5, "\"$\"#,##0_);\\(\"$\"#,##0\\)");
        DEFAULT_STR.put(6, "\"$\"#,##0_);[Red]\\(\"$\"#,##0\\)");
        DEFAULT_STR.put(7, "\"$\"#,##0.00_);\\(\"$\"#,##0.00\\)");
        DEFAULT_STR.put(8, "\"$\"#,##0.00_);[Red]\\(\"$\"#,##0.00\\)");
        DEFAULT_STR.put(41, "_(* #,##0_);_(* \\(#,##0\\);_(* \"-\"_);_(@_)");
        DEFAULT_STR.put(42, "_(\"$\"* #,##0_);_(\"$\"* \\(#,##0\\);_(\"$\"* \"-\"_);_(@_)");
        DEFAULT_STR.put(43, "_(* #,##0.00_);_(* \\(#,##0.00\\);_(* \"-\"??_);_(@_)");
        DEFAULT_STR.put(44, "_(\"$\"* #,##0.00_);_(\"$\"* \\(#,##0.00\\);_(\"$\"* \"-\"??_);_(@_)");
        DEFAULT_STR.put(63, "\"$\"#,##0_);\\(\"$\"#,##0\\)");
        DEFAULT_STR.put(64, "\"$\"#,##0_);[Red]\\(\"$\"#,##0\\)");
        DEFAULT_STR.put(65, "\"$\"#,##0.00_);\\(\"$\"#,##0.00\\)");
        DEFAULT_STR.put(66, "\"$\"#,##0.00_);[Red]\\(\"$\"#,##0.00\\)");
    }

    private SheetJsFormat() {
    }

    // ══════════════════════════ 对外入口 ══════════════════════════

    /**
     * 内建格式表查询（对应 {@code table_fmt[fmtid]}），未登记返回 {@code null}。
     *
     * <p>暴露给 server 侧的 xlsx 适配器：POI 的内建格式表与 SheetJS 的<b>不完全一致</b>
     * （例如 id 47，POI 是 {@code "mm:ss.0"} 而 SheetJS 是 {@code "mmss.0"}），
     * 所以「文件没有显式声明 numFmt」时必须以本表为准。
     */
    public static String tableFormat(int fmtid) {
        return TABLE_FMT.get(fmtid);
    }

    /**
     * 错误码 → OOXML 错误字面量（{@code BErr[code]}），未登记的码返回 {@code null}。
     *
     * <p>暴露给 server 侧的 xlsx 适配器：POI 的 {@code FormulaError} 枚举<b>不含</b>
     * {@code #GETTING_DATA}（0x2B），{@code XSSFCell.getErrorCellValue()} 遇到它会直接抛
     * {@code IllegalArgumentException}，而 SheetJS 认这个码。BIFF（{@code .xls}）通道只能拿到
     * 字节码，因此需要本表把它翻回字符串。
     */
    public static String errorText(int code) {
        return BERR.get(code);
    }

    /**
     * 对应 {@code safe_format} 计算 {@code cell.w} 的那一段（默认 opts：{@code cellText !== false}、
     * {@code cellNF} 未设、{@code WTF} 未设）。
     *
     * <p>三条分支的顺序是契约：
     * <ul>
     *   <li>错误单元格直接给错误文本（{@code #DIV/0!} 等），不走格式串；</li>
     *   <li>{@code fmtid === 0}（General）走 {@link #generalNum}，比 {@code SSF_format(0, v)} 少一层
     *       {@code choose_fmt}，整数直接 {@code v.toString(10)}；</li>
     *   <li>其余走 {@link #format(String, Object, boolean)}。</li>
     * </ul>
     *
     * <p>SSF 抛异常时（{@code unsupported format}）Node 侧被 {@code safe_format} 的 try/catch 吞掉，
     * {@code cell.w} 留空，随后 {@code format_cell} 退到 {@code safe_format_cell} → General，
     * 这里照抄这层退避。
     *
     * @param type         SheetJS 的单元格类型：{@code 'n'} 数值 / {@code 's'} 文本 / {@code 'b'} 布尔 /
     *                     {@code 'e'} 错误 / {@code 'z'} 空
     * @param value        {@code 'n'} 传 {@link Double}，{@code 's'} 传 {@link String}，
     *                     {@code 'b'} 传 {@link Boolean}，{@code 'e'} 传错误码 {@link Integer}
     * @param fmtid        样式里的 numFmtId
     * @param formatString 样式里的格式串；文件未声明时传 {@code null}，由本类的内建表兜底
     */
    public static String safeFormat(char type, Object value, int fmtid, String formatString, boolean date1904) {
        try {
            if (type == 'e') {
                int code = value instanceof Number number ? number.intValue() : 0;
                String text = errorText(code);
                return text == null ? String.valueOf(code) : text;
            }
            if (fmtid == 0) {
                if (type == 'n') {
                    double number = asDouble(value);
                    return JsNumbers.toInt32(number) == number
                            ? Integer.toString(JsNumbers.toInt32(number))
                            : generalNum(number);
                }
                return general(value);
            }
            return format(resolveFormat(fmtid, formatString), value, date1904);
        } catch (RuntimeException error) {
            return general(value);
        }
    }

    /**
     * 解析出 {@code table_fmt[fmtid]} 的等价物。
     *
     * <p>xlsx 读取器会把文件里声明的 numFmt 按 id 注册进 {@code table_fmt}（{@code SSF_load}），
     * 所以「文件声明了」时以 {@code formatString} 为准；没声明时才用 SheetJS 的内建表，
     * 内建表也没有则退到 {@code SSFImplicit}，最后才是 {@code "General"}——
     * 这条链与 {@code safe_format} 的 {@code SSF_load(SSFImplicit[fmtid] || "General", fmtid)} 一致。
     */
    private static String resolveFormat(int fmtid, String formatString) {
        if (formatString != null && !formatString.isEmpty()) {
            return formatString;
        }
        String table = TABLE_FMT.get(fmtid);
        if (table != null) {
            return table;
        }
        String implicit = IMPLICIT.get(fmtid);
        return implicit == null ? "General" : implicit;
    }

    /** 按<b>格式串</b>渲染，对应 {@code SSF_format(sfmt, v, o)}（{@code o} 只用到 {@code date1904}）。 */
    public static String format(String format, Object value, boolean date1904) {
        String sfmt = format == null ? "" : format;
        if (isGeneral(sfmt, 0)) {
            return general(value);
        }
        Chosen chosen = chooseFmt(sfmt, value);
        if (isGeneral(chosen.format(), 0)) {
            return general(value);
        }
        Object v = value;
        if (Boolean.TRUE.equals(v)) {
            v = "TRUE";
        } else if (Boolean.FALSE.equals(v)) {
            v = "FALSE";
        } else if (v == null || "".equals(v)) {
            return "";
        }
        return evalFmt(chosen.format(), v, date1904, chosen.flen());
    }

    /**
     * 按<b>内建 id</b>渲染，对应 {@code SSF_format(fmtid, v, o)} 的 number 分支。
     *
     * <p>解析链是 {@code table_fmt → table_fmt[SSF_default_map[id]] → SSF_default_str[id] → "General"}。
     * 注意这条链<b>不含 {@code SSFImplicit}</b>——那是 {@code safe_format} 在调用前预先
     * {@code SSF_load} 进 {@code table_fmt} 的，见 {@link #safeFormat}。两者对 id 5~8 / 32~36
     * 的解析结果不同（{@code SSF_format(5)} 走 {@code default_map} 到 id 37 的
     * {@code "#,##0 ;(#,##0)"}，而 xlsx 读取路径拿到的是带 {@code $} 的会计格式），
     * 分不清就会在货币列上整片错。
     */
    public static String format(int fmtid, Object value, boolean date1904) {
        String sfmt = TABLE_FMT.get(fmtid);
        if (sfmt == null) {
            Integer mapped = DEFAULT_MAP.get(fmtid);
            if (mapped != null) {
                sfmt = TABLE_FMT.get(mapped);
            }
        }
        if (sfmt == null) {
            sfmt = DEFAULT_STR.get(fmtid);
        }
        if (sfmt == null) {
            sfmt = "General";
        }
        return format(sfmt, value, date1904);
    }

    /**
     * {@code safe_format} 走的 id → 格式串解析（{@code table_fmt → SSFImplicit → "General"}），
     * 供测试直接校验这张表的移植是否与 Node 一致。
     */
    static String implicitFormat(int fmtid) {
        String table = TABLE_FMT.get(fmtid);
        if (table != null) {
            return table;
        }
        String implicit = IMPLICIT.get(fmtid);
        return implicit == null ? "General" : implicit;
    }

    /** 对应 {@code SSF_isgeneral(s, i)}：逐字符 {@code |32} 比对 "general"，大小写不敏感。 */
    public static boolean isGeneral(String s, int i) {
        return s.length() >= 7 + i
                && (codeAt(s, i) | 32) == 103
                && (codeAt(s, i + 1) | 32) == 101
                && (codeAt(s, i + 2) | 32) == 110
                && (codeAt(s, i + 3) | 32) == 101
                && (codeAt(s, i + 4) | 32) == 114
                && (codeAt(s, i + 5) | 32) == 97
                && (codeAt(s, i + 6) | 32) == 108;
    }

    /** 对应 {@code SSF_general(v)}：文本原样、布尔 TRUE/FALSE、数字走整数或 {@link #generalNum}。 */
    public static String general(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Boolean flag) {
            return flag ? "TRUE" : "FALSE";
        }
        if (value instanceof Number) {
            double number = asDouble(value);
            return JsNumbers.toInt32(number) == number
                    ? Integer.toString(JsNumbers.toInt32(number))
                    : generalNum(number);
        }
        throw new IllegalStateException("unsupported value in General format: " + value);
    }

    /** 对应 {@code SSF_general_num(v)}：General 列下数字的「最多 11 字符」渲染。 */
    public static String generalNum(double v) {
        double exponent = Math.floor(Math.log(Math.abs(v)) * LOG10E);
        String o;
        if (exponent >= -4 && exponent <= -1) {
            o = JsNumbers.toPrecision(v, (int) (10 + exponent));
        } else if (Math.abs(exponent) <= 9) {
            o = smallExp(v);
        } else if (exponent == 10) {
            o = substr(JsNumbers.toFixed(v, 10), 0, 12);
        } else {
            o = largeExp(v);
        }
        return stripDecimal(normalizeExp(o.toUpperCase(Locale.ROOT)));
    }

    // ══════════════════════════ General 的数字分支 ══════════════════════════

    /** 对应 {@code SSF_strip_decimal}：去掉小数部分的尾随零（全零则连小数点一起去掉）。 */
    private static String stripDecimal(String o) {
        if (!o.contains(".")) {
            return o;
        }
        Matcher matcher = STRIP_DECIMAL.matcher(o);
        if (!matcher.find()) {
            return o;
        }
        return o.substring(0, matcher.start()) + group(matcher, 1) + o.substring(matcher.end());
    }

    /** 对应 {@code SSF_normalize_exp}：General 的指数写法恒为 2 位指数且裁掉尾数尾随零。 */
    private static String normalizeExp(String o) {
        if (!o.contains("E")) {
            return o;
        }
        Matcher first = NORMALIZE_EXP_MANTISSA.matcher(o);
        if (first.find()) {
            o = o.substring(0, first.start()) + group(first, 1) + "E" + o.substring(first.end());
        }
        Matcher second = NORMALIZE_EXP_DIGITS.matcher(o);
        if (second.find()) {
            // JS 的替换串是 "$10$2"——只有两个分组，所以 $10 是 group1 + 字面量 "0"
            o = o.substring(0, second.start()) + group(second, 1) + "0" + group(second, 2)
                    + o.substring(second.end());
        }
        return o;
    }

    /** 对应 {@code SSF_small_exp}：指数在 [−9, 9] 区间。 */
    private static String smallExp(double v) {
        int width = v < 0 ? 12 : 11;
        String o = stripDecimal(JsNumbers.toFixed(v, 12));
        if (o.length() <= width) {
            return o;
        }
        o = JsNumbers.toPrecision(v, 10);
        if (o.length() <= width) {
            return o;
        }
        return JsNumbers.toExponential(v, 5);
    }

    /** 对应 {@code SSF_large_exp}：指数 ≥ 11 或 ≤ −10。 */
    private static String largeExp(double v) {
        String o = stripDecimal(JsNumbers.toFixed(v, 11));
        return o.length() > (v < 0 ? 12 : 11) || o.equals("0") || o.equals("-0")
                ? JsNumbers.toPrecision(v, 6)
                : o;
    }

    // ══════════════════════════ 日期序列号 ══════════════════════════

    /** {@code SSF_parse_date_code} 的返回值：{@code {D,T,u,y,m,d,H,M,S,q}}。 */
    private static final class DateCode {
        private double d;
        private double t;
        private double u;
        private double y;
        private double m;
        private double day;
        private double h;
        private double min;
        private double s;
        private double q;
    }

    /**
     * 对应 {@code SSF_parse_date_code(v, opts, b2)}。
     *
     * <p>几处必须照抄的怪癖：
     * <ul>
     *   <li>序列号 {@code > 2958465}（9999-12-31）或 {@code < 0} 直接返回 {@code null}，
     *       于是「日期格式 + 负值」在 {@code eval_fmt} 里渲染成<b>空串</b>而不是 1970 附近的日期；</li>
     *   <li>{@code date === 60} 映射到<b>不存在的 1900-02-29</b>（Excel 的闰年 bug 被当成契约保留）；</li>
     *   <li>{@code date === 0} 映射到「1900 年 1 月 <b>0</b> 日」，{@code m/d/yy} + 0 渲染成 {@code 1/0/00}；</li>
     *   <li>{@code date > 60} 先自减一天，跳过上面那个假闰日；</li>
     *   <li>{@code date < 60} 时星期要再偏移 6 天（1900 年初的星期对齐）。</li>
     * </ul>
     */
    private static DateCode parseDateCode(double v, boolean date1904, boolean b2) {
        if (v > 2958465 || v < 0) {
            return null;
        }
        double date = JsNumbers.toInt32(v);
        double time = Math.floor(86400 * (v - date));
        double dow = 0;
        DateCode out = new DateCode();
        out.d = date;
        out.t = time;
        out.u = 86400 * (v - date) - time;
        if (Math.abs(out.u) < 1e-6) {
            out.u = 0;
        }
        if (date1904) {
            date += 1462;
        }
        if (out.u > 0.9999) {
            out.u = 0;
            time += 1;
            if (time == 86400) {
                out.t = 0;
                time = 0;
                date += 1;
                out.d += 1;
            }
        }
        double[] ymd;
        if (date == 60) {
            ymd = b2 ? new double[]{1317, 10, 29} : new double[]{1900, 2, 29};
            dow = 3;
        } else if (date == 0) {
            ymd = b2 ? new double[]{1317, 8, 29} : new double[]{1900, 1, 0};
            dow = 6;
        } else {
            if (date > 60) {
                date -= 1;
            }
            LocalDate local = LocalDate.of(1900, 1, 1).plusDays((long) date - 1);
            ymd = new double[]{local.getYear(), local.getMonthValue(), local.getDayOfMonth()};
            dow = local.getDayOfWeek() == DayOfWeek.SUNDAY ? 0 : local.getDayOfWeek().getValue();
            if (date < 60) {
                dow = (dow + 6) % 7;
            }
            if (b2) {
                // SSF_fix_hijri：年份减 581，星期按 Date.getTime() < 60 决定是否再偏移 6 天。
                // JS 里那是 Date 与数字比较（走 getTime()），1970 之前的日期恒为真；这里按 UTC 午夜还原。
                ymd[0] -= 581;
                long epochMillis = local.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
                dow = epochMillis < 60 ? ((int) dow + 6) % 7 : dow;
            }
        }
        out.y = ymd[0];
        out.m = ymd[1];
        out.day = ymd[2];
        out.s = time % 60;
        time = Math.floor(time / 60);
        out.min = time % 60;
        time = Math.floor(time / 60);
        out.h = time;
        out.q = dow;
        return out;
    }

    // ══════════════════════════ SSF_write_date ══════════════════════════

    /**
     * 对应 {@code SSF_write_date(type, fmt, val, ss0)}。
     *
     * @param type token 类型的首字符码（{@code 'y'}=121、{@code 'm'}=109、{@code 'd'}=100、
     *             {@code 'h'}=104、{@code 'H'}=72、{@code 'M'}=77、{@code 's'}=115、{@code 'Z'}=90、
     *             {@code 'e'}=101、{@code 'b'}=98）
     * @param fmt  该 token 的原文（长度决定 1~2 位数字 / 3 位缩写 / 5 位单字母 / 全称）
     * @param ss0  格式里出现过的最长「秒的小数位」个数，决定秒的进位口径
     */
    private static String writeDate(int type, String fmt, DateCode val, int ss0) {
        String o = "";
        double ss = 0;
        double tt = 0;
        double y = val.y;
        double out = 0;
        int outl = 0;
        switch (type) {
            case 98:
                y = val.y + 543;
                // fall through：佛历年份之后走 'y' 的逻辑
            case 121:
                if (fmt.length() == 1 || fmt.length() == 2) {
                    out = y % 100;
                    outl = 2;
                } else {
                    out = y % 10000;
                    outl = 4;
                }
                break;
            case 109:
                switch (fmt.length()) {
                    case 1:
                    case 2:
                        out = val.m;
                        outl = fmt.length();
                        break;
                    case 3:
                        return MONTHS[(int) val.m - 1][1];
                    case 5:
                        return MONTHS[(int) val.m - 1][0];
                    default:
                        return MONTHS[(int) val.m - 1][2];
                }
                break;
            case 100:
                switch (fmt.length()) {
                    case 1:
                    case 2:
                        out = val.day;
                        outl = fmt.length();
                        break;
                    case 3:
                        return DAYS[(int) val.q][0];
                    default:
                        return DAYS[(int) val.q][1];
                }
                break;
            case 104:
                if (fmt.length() != 1 && fmt.length() != 2) {
                    throw new IllegalStateException("bad hour format: " + fmt);
                }
                out = 1 + (val.h + 11) % 12;
                outl = fmt.length();
                break;
            case 72:
                if (fmt.length() != 1 && fmt.length() != 2) {
                    throw new IllegalStateException("bad hour format: " + fmt);
                }
                out = val.h;
                outl = fmt.length();
                break;
            case 77:
                if (fmt.length() != 1 && fmt.length() != 2) {
                    throw new IllegalStateException("bad minute format: " + fmt);
                }
                out = val.min;
                outl = fmt.length();
                break;
            case 115:
                if (!fmt.equals("s") && !fmt.equals("ss") && !fmt.equals(".0")
                        && !fmt.equals(".00") && !fmt.equals(".000")) {
                    throw new IllegalStateException("bad second format: " + fmt);
                }
                if (val.u == 0 && (fmt.equals("s") || fmt.equals("ss"))) {
                    return pad0(val.s, fmt.length());
                }
                if (ss0 >= 2) {
                    tt = ss0 == 3 ? 1000 : 100;
                } else {
                    tt = ss0 == 1 ? 10 : 1;
                }
                ss = JsNumbers.round(tt * (val.s + val.u));
                if (ss >= 60 * tt) {
                    ss = 0;
                }
                if (fmt.equals("s")) {
                    return ss == 0 ? "0" : JsNumbers.toString(ss / tt);
                }
                o = pad0(ss, 2 + ss0);
                if (fmt.equals("ss")) {
                    return substr(o, 0, 2);
                }
                return "." + substr(o, 2, fmt.length() - 1);
            case 90:
                switch (fmt) {
                    case "[h]":
                    case "[hh]":
                        out = val.d * 24 + val.h;
                        break;
                    case "[m]":
                    case "[mm]":
                        out = (val.d * 24 + val.h) * 60 + val.min;
                        break;
                    case "[s]":
                    case "[ss]":
                        out = ((val.d * 24 + val.h) * 60 + val.min) * 60 + JsNumbers.round(val.s + val.u);
                        break;
                    default:
                        throw new IllegalStateException("bad abstime format: " + fmt);
                }
                outl = fmt.length() == 3 ? 1 : 2;
                break;
            case 101:
                out = y;
                outl = 1;
                break;
            default:
                break;
        }
        return outl > 0 ? pad0(out, outl) : "";
    }

    // ══════════════════════════ 字符串/补位工具（SSF 的私有函数） ══════════════════════════

    /** 对应 {@code fill(c, l)}：重复 {@code c} 直到长度 ≥ {@code l}（{@code l ≤ 0} 时为空串）。 */
    private static String fill(String c, int l) {
        StringBuilder o = new StringBuilder();
        while (o.length() < l) {
            o.append(c);
        }
        return o.toString();
    }

    private static String pad0(String t, int d) {
        return t.length() >= d ? t : fill("0", d - t.length()) + t;
    }

    private static String pad0(double v, int d) {
        return pad0(JsNumbers.toString(v), d);
    }

    private static String pad_(double v, int d) {
        String t = JsNumbers.toString(v);
        return t.length() >= d ? t : fill(" ", d - t.length()) + t;
    }

    private static String rpad_(double v, int d) {
        String t = JsNumbers.toString(v);
        return t.length() >= d ? t : t + fill(" ", d - t.length());
    }

    private static String pad0r1(double v, int d) {
        return pad0(JsNumbers.toString(JsNumbers.round(v)), d);
    }

    /**
     * 对应 {@code pad0r(v, d)}。
     *
     * <p>超过 ±2^32 时先 {@code Math.round} 再字符串化（避免大数走 {@code toString} 的指数写法），
     * 否则 round 之后按整数字符串化。两条路径的结果对整数值一致，差别只在极大数的表示。
     */
    private static String pad0r(double v, int d) {
        if (v > P2_32 || v < -P2_32) {
            return pad0r1(v, d);
        }
        return pad0(JsNumbers.toString(JsNumbers.round(v)), d);
    }

    /** 对应 {@code _strrev(x)}。 */
    private static String strrev(String x) {
        return new StringBuilder(x).reverse().toString();
    }

    /** 对应 {@code commaify(s)}：每 3 位插一个逗号（余数留在最前面）。 */
    private static String commaify(String s) {
        int w = 3;
        if (s.length() <= w) {
            return s;
        }
        int j = s.length() % w;
        StringBuilder o = new StringBuilder(substr(s, 0, j));
        for (; j != s.length(); j += w) {
            if (o.length() > 0) {
                o.append(",");
            }
            o.append(substr(s, j, w));
        }
        return o.toString();
    }

    /**
     * 对应 {@code hashq(str)}：{@code #} 删掉、{@code ?} 换成空格、{@code 0} 保留、其余原样。
     *
     * <p>这是 SSF 里「占位符 → 补位空格」的统一实现，{@code # ?/?} 输出
     * {@code "0    "}（带尾随空格）就是它产生的。
     */
    private static String hashq(String str) {
        StringBuilder o = new StringBuilder();
        for (int i = 0; i < str.length(); i += 1) {
            char cc = str.charAt(i);
            switch (cc) {
                case '#' -> {
                }
                case '?' -> o.append(' ');
                case '0' -> o.append('0');
                default -> o.append(cc);
            }
        }
        return o.toString();
    }

    /** 对应 {@code rnd(val, d)}：{@code "" + (Math.round(val * 10^d) / 10^d)}。 */
    private static String rnd(double val, int d) {
        double dd = Math.pow(10, d);
        return JsNumbers.toString(JsNumbers.round(val * dd) / dd);
    }

    /** 对应 {@code dec(val, d)}：小数部分按 d 位取整；位数溢出时返回 0。 */
    private static double dec(double val, int d) {
        double frac = val - Math.floor(val);
        double dd = Math.pow(10, d);
        if (d < JsNumbers.toString(JsNumbers.round(frac * dd)).length()) {
            return 0;
        }
        return JsNumbers.round(frac * dd);
    }

    /** 对应 {@code carry(val, d)}：小数部分按 d 位取整会溢出时返回 1（整数部分要进位）。 */
    private static int carry(double val, int d) {
        return d < JsNumbers.toString(JsNumbers.round((val - Math.floor(val)) * Math.pow(10, d))).length() ? 1 : 0;
    }

    /** 对应 {@code flr(val)}：32 位范围内用 {@code |0} 截断（负数向下），否则用 {@code Math.floor}。 */
    private static String flr(double val) {
        if (val < 2147483647 && val > -2147483648) {
            return val >= 0
                    ? Integer.toString(JsNumbers.toInt32(val))
                    : Integer.toString(JsNumbers.toInt32(val - 1));
        }
        return JsNumbers.toString(Math.floor(val));
    }

    /** 对应 {@code SSF_frac(x, D, mixed)}：连分数逼近，返回 {@code [q, P, Q]}。 */
    private static double[] frac(double x, double upper, boolean mixed) {
        double sgn = x < 0 ? -1 : 1;
        double b = x * sgn;
        double p2 = 0;
        double p1 = 1;
        double p = 0;
        double q2 = 1;
        double q1 = 0;
        double q = 0;
        double a = Math.floor(b);
        while (q1 < upper) {
            a = Math.floor(b);
            p = a * p1 + p2;
            q = a * q1 + q2;
            if (b - a < 0.00000005) {
                break;
            }
            b = 1 / (b - a);
            p2 = p1;
            p1 = p;
            q2 = q1;
            q1 = q;
        }
        if (q > upper) {
            if (q1 > upper) {
                q = q2;
                p = p2;
            } else {
                q = q1;
                p = p1;
            }
        }
        if (!mixed) {
            return new double[]{0, sgn * p, q};
        }
        double quotient = Math.floor(sgn * p / q);
        return new double[]{quotient, sgn * p - quotient * q, q};
    }

    // ══════════════════════════ write_num 家族 ══════════════════════════

    /** 对应 {@code write_num(type, fmt, val)}：整数走 int 版，其余走 flt 版（两者的取整口径不同）。 */
    private static String writeNum(String type, String fmt, double val) {
        return JsNumbers.toInt32(val) == val ? writeNumInt(type, fmt, val) : writeNumFlt(type, fmt, val);
    }

    /** 对应 {@code write_num_pct}：按 {@code %} 个数放大 {@code 100^n}。 */
    private static String writeNumPct(String type, String fmt, double val) {
        String sfmt = remove(fmt, PERCENT);
        int mul = fmt.length() - sfmt.length();
        return writeNum(type, sfmt, val * Math.pow(10, 2 * mul)) + fill("%", mul);
    }

    /** 对应 {@code write_num_cm}：格式串尾部的逗号表示「除以 1000 的幂」（千分位缩放）。 */
    private static String writeNumCm(String type, String fmt, double val) {
        int idx = fmt.length() - 1;
        while (codeAt(fmt, idx - 1) == 44) {
            idx -= 1;
        }
        return writeNum(type, substr(fmt, 0, idx), val / Math.pow(10, 3 * (fmt.length() - idx)));
    }

    /**
     * 对应 {@code write_num_exp}。
     *
     * <p>{@code ^#+0.0E\+0$} 那一支是 Excel 的「工程计数法」（指数按 3 的倍数对齐），
     * 逻辑与常规的 {@code toExponential(idx)} 完全不同，必须整段照抄，包括
     * {@code while(o.substr(0,2) === "0.")} 的补位循环。
     */
    private static String writeNumExp(String fmt, double val) {
        return writeNumExp(fmt, val, false);
    }

    /**
     * 对应 {@code write_num_exp2}：整数分支用的变体，与 {@link #writeNumExp} 只差两处——
     * 「有没有指数」判的是 {@code /[Ee]/} 而不是 {@code indexOf("e")}，且<b>没有</b>
     * {@code while(o.substr(0,2) === "0.")} 的补位循环。两处都是原样照抄，不做统一。
     */
    private static String writeNumExp2(String fmt, double val) {
        return writeNumExp(fmt, val, true);
    }

    private static String writeNumExp(String fmt, double val, boolean intVariant) {
        int idx = fmt.indexOf("E") - fmt.indexOf(".") - 1;
        String o;
        if (find(fmt, EXP_SPECIAL)) {
            if (val == 0) {
                return "0.0E+0";
            }
            if (val < 0) {
                return "-" + writeNumExp(fmt, -val);
            }
            int period = fmt.indexOf(".");
            if (period == -1) {
                period = fmt.indexOf('E');
            }
            double ee = Math.floor(Math.log(val) * LOG10E) % period;
            if (ee < 0) {
                ee += period;
            }
            final int eeFixed = (int) ee;
            final int periodFixed = period;
            o = JsNumbers.toPrecision(val / Math.pow(10, ee), idx + 1 + (period + (int) ee) % period);
            boolean missingExponent = intVariant ? !(o.contains("E") || o.contains("e")) : !o.contains("e");
            if (missingExponent) {
                double fakee = Math.floor(Math.log(val) * LOG10E);
                if (!o.contains(".")) {
                    o = o.charAt(0) + "." + substr(o, 1) + "E+" + (int) (fakee - o.length() + ee);
                } else {
                    o += "E+" + (int) (fakee - ee);
                }
                if (!intVariant) {
                    while (substr(o, 0, 2).equals("0.")) {
                        o = o.charAt(0) + substr(o, 2, periodFixed) + "." + substr(o, 2 + periodFixed);
                        o = replaceFirst(o, LEADING_ZEROS_DIGIT, m -> m.group(1));
                        o = replaceFirst(o, LEADING_ZEROS_DOT, m -> "0.");
                    }
                }
                o = replaceFirst(o, PLUS_MINUS, m -> "-");
            }
            o = replaceFirst(o, EXP_MANTISSA, m -> m.group(1) + m.group(2)
                    + substr(m.group(3), 0, (periodFixed + eeFixed) % periodFixed)
                    + "." + substr(m.group(3), eeFixed) + "E");
        } else {
            o = JsNumbers.toExponential(val, idx);
        }
        if (find(fmt, EXP_PLUS_00) && find(o, EXP_LOW_SINGLE_DIGIT)) {
            o = substr(o, 0, o.length() - 1) + "0" + o.charAt(o.length() - 1);
        }
        if (find(fmt, EXP_UPPER_MINUS) && find(o, EXP_LOWER_PLUS)) {
            o = replaceFirst(o, EXP_LOWER_PLUS, m -> "e");
        }
        return replaceFirstLiteral(o, "e", "E");
    }

    /** 对应 {@code write_num_f1}：{@code # ?/?} 之类的「整数 + 分数」写法。 */
    private static String writeNumF1(Matcher r, double aval, String sign) {
        int den = (int) Long.parseLong(r.group(4));
        double rr = JsNumbers.round(aval * den);
        double base = Math.floor(rr / den);
        double myn = rr - base * den;
        return sign + (base == 0 ? "" : JsNumbers.toString(base)) + " "
                + (myn == 0
                ? fill(" ", r.group(1).length() + 1 + r.group(4).length())
                : pad_(myn, r.group(1).length()) + r.group(2) + "/" + r.group(3)
                + pad0((double) den, r.group(4).length()));
    }

    /** 对应 {@code write_num_f2}：整数分支下分数位一律补空格（值已经是整数，没有分数部分）。 */
    private static String writeNumF2(Matcher r, double aval, String sign) {
        return sign + (aval == 0 ? "" : JsNumbers.toString(aval))
                + fill(" ", r.group(1).length() + 2 + r.group(4).length());
    }

    /** 对应 {@code write_num_flt}：非整数值的全部格式分支。 */
    private static String writeNumFlt(String type, String fmt, double val) {
        if (codeAt(fmt, 0) == 40 && !find(fmt, CLOSEPAREN)) {
            String ffmt = remove(remove(remove(fmt, PAREN_SPACE_OPEN), SPACE_PAREN_CLOSE), PAREN_CLOSE);
            if (val >= 0) {
                return writeNumFlt("n", ffmt, val);
            }
            return "(" + writeNumFlt("n", ffmt, -val) + ")";
        }
        if (codeAt(fmt, fmt.length() - 1) == 44) {
            return writeNumCm(type, fmt, val);
        }
        if (fmt.indexOf('%') != -1) {
            return writeNumPct(type, fmt, val);
        }
        if (fmt.indexOf('E') != -1) {
            return writeNumExp(fmt, val);
        }
        if (codeAt(fmt, 0) == 36) {
            return "$" + writeNumFlt(type, substr(fmt, ch(fmt, 1).equals(" ") ? 2 : 1), val);
        }
        double aval = Math.abs(val);
        String sign = val < 0 ? "-" : "";
        if (find(fmt, RE_ZERO_ZERO_PLUS)) {
            return sign + pad0r(aval, fmt.length());
        }
        if (find(fmt, RE_HASH_QUESTION_ONLY)) {
            String o = pad0r(val, 0);
            if (o.equals("0")) {
                o = "";
            }
            return o.length() > fmt.length() ? o : hashq(substr(fmt, 0, fmt.length() - o.length())) + o;
        }
        Matcher r = match(fmt, FRAC1);
        if (r != null) {
            return writeNumF1(r, aval, sign);
        }
        if (find(fmt, RE_HASH_PLUS_ZERO)) {
            return sign + pad0r(aval, fmt.length() - fmt.indexOf("0"));
        }
        r = match(fmt, DEC1);
        if (r != null) {
            String hq = hashq(r.group(1));
            String o = replaceFirst(rnd(val, r.group(1).length()), NO_DOT_ONLY, m -> m.group(1) + "." + hq);
            o = replaceFirst(o, DOT_AT_END, m -> "." + hq);
            o = replaceFirst(o, DOT_DIGITS_AT_END, m -> "." + m.group(1)
                    + fill("0", hq.length() - m.group(1).length()));
            return fmt.indexOf("0.") != -1 ? o : replaceFirst(o, LEADING_ZERO_DOT, m -> ".");
        }
        fmt = replaceFirst(fmt, LEADING_HASHES, m -> m.group(1));
        r = match(fmt, RE_ZEROS_DOT_HASHES);
        if (r != null) {
            String zeros = r.group(1);
            String o = rnd(aval, r.group(2).length());
            o = replaceFirst(o, DOT_TRAILING_ZEROS, m -> "." + m.group(1));
            o = replaceFirst(o, SIGNED_DIGITS_ONLY, m -> m.group(1) + ".");
            o = replaceFirst(o, LEADING_ZERO_DOT, m -> zeros.isEmpty() ? "." : "0.");
            return sign + o;
        }
        if (find(fmt, RE_HASHES_COMMA_ZERO)) {
            return sign + commaify(pad0r(aval, 0));
        }
        r = match(fmt, RE_COMMA_DECIMAL);
        if (r != null) {
            int digits = r.group(1).length();
            return val < 0
                    ? "-" + writeNumFlt(type, fmt, -val)
                    : commaify(JsNumbers.toString(Math.floor(val) + carry(val, digits)))
                    + "." + pad0(dec(val, digits), digits);
        }
        if (find(fmt, RE_MULTI_COMMA)) {
            return writeNumFlt(type, remove(fmt, RE_MULTI_COMMA_PREFIX), val);
        }
        if (find(fmt, RE_DASH_GROUPS)) {
            String o = strrev(writeNumFlt(type, remove(fmt, BACKSLASH_OR_DASH), val));
            String base = strrev(remove(fmt, BACKSLASH));
            int[] cursor = {0};
            return strrev(replaceEach(base, ZERO_OR_HASH, m -> {
                if (cursor[0] < o.length()) {
                    return String.valueOf(o.charAt(cursor[0]++));
                }
                return m.group().equals("0") ? "0" : "";
            }));
        }
        if (find(fmt, PHONE)) {
            String o = writeNumFlt(type, "##########", val);
            return "(" + substr(o, 0, 3) + ") " + substr(o, 3, 3) + "-" + substr(o, 6);
        }
        r = match(fmt, RE_FRACTION_PLAIN);
        if (r != null) {
            int ri = Math.min(r.group(4).length(), 7);
            double[] ff = frac(aval, Math.pow(10, ri) - 1, false);
            String oa = writeNum("n", r.group(1), ff[1]);
            if (ch(oa, oa.length() - 1).equals(" ")) {
                oa = substr(oa, 0, oa.length() - 1) + "0";
            }
            String o = sign + oa + r.group(2) + "/" + r.group(3);
            oa = rpad_(ff[2], ri);
            if (oa.length() < r.group(4).length()) {
                oa = hashq(substr(r.group(4), r.group(4).length() - oa.length())) + oa;
            }
            return o + oa;
        }
        r = match(fmt, RE_FRACTION_MIXED);
        if (r != null) {
            int ri = Math.min(Math.max(r.group(1).length(), r.group(4).length()), 7);
            double[] ff = frac(aval, Math.pow(10, ri) - 1, true);
            String head = ff[0] != 0 ? JsNumbers.toString(ff[0]) : (ff[1] != 0 ? "" : "0");
            String tail = ff[1] != 0
                    ? pad_(ff[1], ri) + r.group(2) + "/" + r.group(3) + rpad_(ff[2], ri)
                    : fill(" ", 2 * ri + 1 + r.group(2).length() + r.group(3).length());
            return sign + head + " " + tail;
        }
        if (find(fmt, RE_NUMBER_ONLY)) {
            String o = pad0r(val, 0);
            if (fmt.length() <= o.length()) {
                return o;
            }
            return hashq(substr(fmt, 0, fmt.length() - o.length())) + o;
        }
        r = match(fmt, RE_PLACEHOLDER_DOT_PLACEHOLDER);
        if (r != null) {
            String o = replaceFirst(JsNumbers.toFixed(val, Math.min(r.group(2).length(), 10)),
                    NON_ZERO_THEN_ZEROS, m -> m.group(1));
            int ri = o.indexOf(".");
            int lres = fmt.indexOf(".") - ri;
            int rres = fmt.length() - o.length() - lres;
            return hashq(substr(fmt, 0, lres) + o + substr(fmt, fmt.length() - rres));
        }
        r = match(fmt, RE_DOUBLE_ZERO_COMMA);
        if (r != null) {
            double ri = dec(val, r.group(1).length());
            if (val < 0) {
                return "-" + writeNumFlt(type, fmt, -val);
            }
            String o = replaceFirst(commaify(flr(val)), EXACT_THOUSANDS, m -> "0" + m.group());
            o = replaceFirst(o, DIGITS_ONLY, m -> "00,"
                    + (m.group().length() < 3 ? pad0(0d, 3 - m.group().length()) : "") + m.group());
            return o + "." + pad0(ri, r.group(1).length());
        }
        switch (fmt) {
            case "###,##0.00":
                return writeNumFlt(type, "#,##0.00", val);
            case "###,###":
            case "##,###":
            case "#,###": {
                String x = commaify(pad0r(aval, 0));
                return x.equals("0") ? "" : sign + x;
            }
            case "###,###.00":
                return replaceFirst(writeNumFlt(type, "###,##0.00", val), LEADING_ZERO_DOT, m -> ".");
            case "#,###.00":
                return replaceFirst(writeNumFlt(type, "#,##0.00", val), LEADING_ZERO_DOT, m -> ".");
            default:
                break;
        }
        throw new IllegalStateException("unsupported format |" + fmt + "|");
    }

    /** 对应 {@code write_num_int}：整数值分支，与 flt 版同构但取整口径换成 {@code ""+val}。 */
    private static String writeNumInt(String type, String fmt, double val) {
        if (codeAt(fmt, 0) == 40 && !find(fmt, CLOSEPAREN)) {
            String ffmt = remove(remove(remove(fmt, PAREN_SPACE_OPEN), SPACE_PAREN_CLOSE), PAREN_CLOSE);
            if (val >= 0) {
                return writeNumInt("n", ffmt, val);
            }
            return "(" + writeNumInt("n", ffmt, -val) + ")";
        }
        if (codeAt(fmt, fmt.length() - 1) == 44) {
            return writeNumCm(type, fmt, val);
        }
        if (fmt.indexOf('%') != -1) {
            return writeNumPct(type, fmt, val);
        }
        if (fmt.indexOf('E') != -1) {
            return writeNumExp2(fmt, val);
        }
        if (codeAt(fmt, 0) == 36) {
            return "$" + writeNumInt(type, substr(fmt, ch(fmt, 1).equals(" ") ? 2 : 1), val);
        }
        double aval = Math.abs(val);
        String sign = val < 0 ? "-" : "";
        String whole = JsNumbers.toString(val);
        String wholeAbs = JsNumbers.toString(aval);
        if (find(fmt, RE_ZERO_ZERO_PLUS)) {
            return sign + pad0(aval, fmt.length());
        }
        if (find(fmt, RE_HASH_QUESTION_ONLY)) {
            String o = val == 0 ? "" : whole;
            return o.length() > fmt.length() ? o : hashq(substr(fmt, 0, fmt.length() - o.length())) + o;
        }
        Matcher r = match(fmt, FRAC1);
        if (r != null) {
            return writeNumF2(r, aval, sign);
        }
        if (find(fmt, RE_HASH_PLUS_ZERO)) {
            return sign + pad0(aval, fmt.length() - fmt.indexOf("0"));
        }
        r = match(fmt, DEC1);
        if (r != null) {
            String hq = hashq(r.group(1));
            String o = replaceFirst(whole, NO_DOT_ONLY, m -> m.group(1) + "." + hq);
            o = replaceFirst(o, DOT_AT_END, m -> "." + hq);
            o = replaceFirst(o, DOT_DIGITS_AT_END, m -> "." + m.group(1)
                    + fill("0", hq.length() - m.group(1).length()));
            return fmt.indexOf("0.") != -1 ? o : replaceFirst(o, LEADING_ZERO_DOT, m -> ".");
        }
        fmt = replaceFirst(fmt, LEADING_HASHES, m -> m.group(1));
        r = match(fmt, RE_ZEROS_DOT_HASHES);
        if (r != null) {
            String zeros = r.group(1);
            String o = replaceFirst(wholeAbs, DOT_TRAILING_ZEROS, m -> "." + m.group(1));
            o = replaceFirst(o, SIGNED_DIGITS_ONLY, m -> m.group(1) + ".");
            o = replaceFirst(o, LEADING_ZERO_DOT, m -> zeros.isEmpty() ? "." : "0.");
            return sign + o;
        }
        if (find(fmt, RE_HASHES_COMMA_ZERO)) {
            return sign + commaify(wholeAbs);
        }
        r = match(fmt, RE_COMMA_DECIMAL);
        if (r != null) {
            return val < 0
                    ? "-" + writeNumInt(type, fmt, -val)
                    : commaify(whole) + "." + fill("0", r.group(1).length());
        }
        if (find(fmt, RE_MULTI_COMMA)) {
            return writeNumInt(type, remove(fmt, RE_MULTI_COMMA_PREFIX), val);
        }
        if (find(fmt, RE_DASH_GROUPS)) {
            String o = strrev(writeNumInt(type, remove(fmt, BACKSLASH_OR_DASH), val));
            String base = strrev(remove(fmt, BACKSLASH));
            int[] cursor = {0};
            return strrev(replaceEach(base, ZERO_OR_HASH, m -> {
                if (cursor[0] < o.length()) {
                    return String.valueOf(o.charAt(cursor[0]++));
                }
                return m.group().equals("0") ? "0" : "";
            }));
        }
        if (find(fmt, PHONE)) {
            String o = writeNumInt(type, "##########", val);
            return "(" + substr(o, 0, 3) + ") " + substr(o, 3, 3) + "-" + substr(o, 6);
        }
        r = match(fmt, RE_FRACTION_PLAIN);
        if (r != null) {
            int ri = Math.min(r.group(4).length(), 7);
            double[] ff = frac(aval, Math.pow(10, ri) - 1, false);
            String oa = writeNum("n", r.group(1), ff[1]);
            if (ch(oa, oa.length() - 1).equals(" ")) {
                oa = substr(oa, 0, oa.length() - 1) + "0";
            }
            String o = sign + oa + r.group(2) + "/" + r.group(3);
            oa = rpad_(ff[2], ri);
            if (oa.length() < r.group(4).length()) {
                oa = hashq(substr(r.group(4), r.group(4).length() - oa.length())) + oa;
            }
            return o + oa;
        }
        r = match(fmt, RE_FRACTION_MIXED);
        if (r != null) {
            int ri = Math.min(Math.max(r.group(1).length(), r.group(4).length()), 7);
            double[] ff = frac(aval, Math.pow(10, ri) - 1, true);
            String head = ff[0] != 0 ? JsNumbers.toString(ff[0]) : (ff[1] != 0 ? "" : "0");
            String tail = ff[1] != 0
                    ? pad_(ff[1], ri) + r.group(2) + "/" + r.group(3) + rpad_(ff[2], ri)
                    : fill(" ", 2 * ri + 1 + r.group(2).length() + r.group(3).length());
            return sign + head + " " + tail;
        }
        if (find(fmt, RE_NUMBER_ONLY)) {
            if (fmt.length() <= whole.length()) {
                return whole;
            }
            return hashq(substr(fmt, 0, fmt.length() - whole.length())) + whole;
        }
        r = match(fmt, RE_PLACEHOLDER_DOT_PLACEHOLDER_INT);
        if (r != null) {
            String o = replaceFirst(JsNumbers.toFixed(val, Math.min(r.group(2).length(), 10)),
                    NON_ZERO_THEN_ZEROS, m -> m.group(1));
            int ri = o.indexOf(".");
            int lres = fmt.indexOf(".") - ri;
            int rres = fmt.length() - o.length() - lres;
            return hashq(substr(fmt, 0, lres) + o + substr(fmt, fmt.length() - rres));
        }
        r = match(fmt, RE_DOUBLE_ZERO_COMMA);
        if (r != null) {
            if (val < 0) {
                return "-" + writeNumInt(type, fmt, -val);
            }
            String o = replaceFirst(commaify(whole), EXACT_THOUSANDS, m -> "0" + m.group());
            o = replaceFirst(o, DIGITS_ONLY, m -> "00,"
                    + (m.group().length() < 3 ? pad0(0d, 3 - m.group().length()) : "") + m.group());
            return o + "." + pad0(0d, r.group(1).length());
        }
        switch (fmt) {
            case "###,###":
            case "##,###":
            case "#,###": {
                String x = commaify(wholeAbs);
                return x.equals("0") ? "" : sign + x;
            }
            default:
                if (find(fmt, RE_DOT_TAIL)) {
                    int last = fmt.lastIndexOf(".");
                    return writeNumInt(type, fmt.substring(0, last), val) + hashq(fmt.substring(last));
                }
        }
        throw new IllegalStateException("unsupported format |" + fmt + "|");
    }

    // ══════════════════════════ 格式串分段与日期判定 ══════════════════════════

    /**
     * 对应 {@code SSF_split_fmt}：按 {@code ;} 切段，跳过引号内以及 {@code _ * \} 的下一个字符。
     *
     * @throws IllegalStateException 引号未闭合（Node 侧同样 throw，被 {@code safe_format} 吞掉后退到 General）
     */
    private static List<String> splitFmt(String fmt) {
        List<String> out = new ArrayList<>();
        boolean inString = false;
        int j = 0;
        for (int i = 0; i < fmt.length(); i += 1) {
            switch (fmt.charAt(i)) {
                case 34 -> inString = !inString;
                case 95, 42, 92 -> i += 1;
                case 59 -> {
                    out.add(substr(fmt, j, i - j));
                    j = i + 1;
                }
                default -> {
                }
            }
        }
        out.add(substr(fmt, j));
        if (inString) {
            throw new IllegalStateException("Format |" + fmt + "| unterminated string ");
        }
        return out;
    }

    /**
     * 对应 {@code fmt_is_date}：判断格式串里是否含日期/时间部件。
     *
     * <p>只在 {@code eval_fmt} 的 {@code [$...]} 分支里被用到（决定货币符号要不要输出），
     * 但整段字符机必须照抄——它会跳过引号字面量、{@code \} 转义与 {@code 0#?.,E+-%} 数字段，
     * 少跳一类就会把 {@code "$"#,##0.00} 误判成日期格式。
     */
    private static boolean fmtIsDate(String fmt) {
        int i = 0;
        String c;
        while (i < fmt.length()) {
            c = ch(fmt, i);
            switch (c) {
                case "G" -> {
                    if (isGeneral(fmt, i)) {
                        i += 6;
                    }
                    i += 1;
                }
                case "\"" -> {
                    while (true) {
                        i += 1;
                        if (i >= fmt.length() || codeAt(fmt, i) == 34) {
                            break;
                        }
                    }
                    i += 1;
                }
                case "\\" -> i += 2;
                case "_" -> i += 2;
                case "@" -> i += 1;
                case "B", "b" -> {
                    if (ch(fmt, i + 1).equals("1") || ch(fmt, i + 1).equals("2")) {
                        return true;
                    }
                    return true;
                }
                case "M", "D", "Y", "H", "S", "E", "m", "d", "y", "h", "s", "e", "g" -> {
                    return true;
                }
                case "A", "a", "上" -> {
                    if (substr(fmt, i, 3).toUpperCase(Locale.ROOT).equals("A/P")) {
                        return true;
                    }
                    if (substr(fmt, i, 5).toUpperCase(Locale.ROOT).equals("AM/PM")) {
                        return true;
                    }
                    if (substr(fmt, i, 5).toUpperCase(Locale.ROOT).equals("上午/下午")) {
                        return true;
                    }
                    i += 1;
                }
                case "[" -> {
                    String o = c;
                    while (true) {
                        String current = ch(fmt, i);
                        i += 1;
                        if (current.equals("]") || i >= fmt.length()) {
                            break;
                        }
                        o += ch(fmt, i);
                    }
                    if (find(o, ABSTIME)) {
                        return true;
                    }
                }
                case ".", "0", "#" -> {
                    while (i < fmt.length()) {
                        i += 1;
                        c = ch(fmt, i);
                        boolean inSet = "0#?.,E+-%".indexOf(c) > -1;
                        boolean dashEscape = c.equals("\\") && ch(fmt, i + 1).equals("-")
                                && "0#".indexOf(ch(fmt, i + 2)) > -1;
                        if (!inSet && !dashEscape) {
                            break;
                        }
                    }
                }
                case "?" -> {
                    while (true) {
                        i += 1;
                        if (!ch(fmt, i).equals(c)) {
                            break;
                        }
                    }
                }
                case "*" -> {
                    i += 1;
                    if (ch(fmt, i).equals(" ") || ch(fmt, i).equals("*")) {
                        i += 1;
                    }
                }
                case "(", ")" -> i += 1;
                case "1", "2", "3", "4", "5", "6", "7", "8", "9" -> {
                    while (i < fmt.length()) {
                        i += 1;
                        if ("0123456789".indexOf(ch(fmt, i)) < 0) {
                            break;
                        }
                    }
                }
                default -> i += 1;
            }
        }
        return false;
    }

    // ══════════════════════════ choose_fmt / chkcond ══════════════════════════

    /** {@code choose_fmt} 的返回值：{@code [flen, 选中的段]}。 */
    private record Chosen(int flen, String format) {
    }

    /**
     * 对应 {@code choose_fmt(f, v)}：把多段格式串按值的正负零、以及条件段 {@code [>100]} 选中一段。
     *
     * <p>几处必须照抄：非数字值一律走末段或 {@code "@"}（flen 恒为 4）；末段含 {@code @} 时
     * {@code flen} 会先减一（影响后面负号的处理）；超过 4 段直接 throw。
     */
    private static Chosen chooseFmt(String f, Object v) {
        List<String> sections = splitFmt(f);
        int l = sections.size();
        int lat = sections.get(l - 1).indexOf("@");
        if (l < 4 && lat > -1) {
            l -= 1;
        }
        if (sections.size() > 4) {
            throw new IllegalStateException("cannot find right format for |" + String.join("|", sections) + "|");
        }
        if (!(v instanceof Double)) {
            return new Chosen(4, sections.size() == 4 || lat > -1 ? sections.get(sections.size() - 1) : "@");
        }
        double number = (Double) v;
        List<String> fmt = sections;
        int count = sections.size();
        if (count == 1) {
            String only = sections.get(0);
            fmt = lat > -1
                    ? List.of("General", "General", "General", only)
                    : List.of(only, only, only, "@");
        } else if (count == 2) {
            String first = sections.get(0);
            String second = sections.get(1);
            fmt = lat > -1 ? List.of(first, first, first, second) : List.of(first, second, first, "@");
        } else if (count == 3) {
            String first = sections.get(0);
            String second = sections.get(1);
            String third = sections.get(2);
            fmt = lat > -1 ? List.of(first, second, first, third) : List.of(first, second, third, "@");
        }
        String ff = number > 0 ? fmt.get(0) : number < 0 ? fmt.get(1) : fmt.get(2);
        if (fmt.get(0).indexOf("[") == -1 && fmt.get(1).indexOf("[") == -1) {
            return new Chosen(l, ff);
        }
        if (find(fmt.get(0), COND_BRACKET) || find(fmt.get(1), COND_BRACKET)) {
            Matcher m1 = match(fmt.get(0), CFREGEX2);
            Matcher m2 = match(fmt.get(1), CFREGEX2);
            if (chkcond(number, m1)) {
                return new Chosen(l, fmt.get(0));
            }
            if (chkcond(number, m2)) {
                return new Chosen(l, fmt.get(1));
            }
            return new Chosen(l, fmt.get(m1 != null && m2 != null ? 2 : 1));
        }
        return new Chosen(l, ff);
    }

    /** 对应 {@code chkcond(v, rr)}：条件段 {@code [=0]} / {@code [>=100]} / {@code [<>5]} 的判定。 */
    private static boolean chkcond(double v, Matcher rr) {
        if (rr == null) {
            return false;
        }
        double thresh = Double.parseDouble(rr.group(2));
        return switch (rr.group(1)) {
            case "=" -> v == thresh;
            case ">" -> v > thresh;
            case "<" -> v < thresh;
            case "<>" -> v != thresh;
            case ">=" -> v >= thresh;
            case "<=" -> v <= thresh;
            default -> false;
        };
    }

    // ══════════════════════════ eval_fmt ══════════════════════════

    /** {@code eval_fmt} 里的一个 token：{@code {t, v}}。{@code t} 为 {@code ";"} 表示已被合并吃掉。 */
    private static final class Token {
        private String t;
        private String v;

        private Token(String t, String v) {
            this.t = t;
            this.v = v;
        }
    }

    /**
     * 对应 {@code eval_fmt(fmt, v, opts, flen)}：SSF 的主渲染函数，分四步——
     * ① 把格式串切成 token；② 反向扫描确定日期粒度 {@code bt} 与秒的小数位 {@code ss0}；
     * ③ 按 {@code bt} 做时间进位；④ 逐 token 求值（日期字段走 {@link #writeDate}，
     * 数字字段先合并成 {@code nstr} 再 {@link #writeNum}，最后把结果按小数点位置摊回各 token）。
     *
     * <p>第 ④ 步的「摊回」是 SSF 最难读也最容易写错的部分：无小数点时从右往左按 token 长度切，
     * 有小数点时以小数点对齐分两趟切。这里逐行照抄，包括 {@code jj} 的初值、{@code lasti} 的补头
     * 逻辑、以及 {@code myv < 0} 时 {@code ostr.substr(1)} 去负号并把 {@code -} 挪到首个字面 token。
     *
     * <p>两条「返回空串」的分支也是契约：<b>负值 + 日期格式</b>（{@code v < 0}）与
     * <b>序列号超出 0..2958465</b>（{@code parse_date_code} 返回 null）。
     *
     * @param flen {@code choose_fmt} 选出的段数，决定负数是否取绝对值渲染
     */
    private static String evalFmt(String fmt, Object value, boolean date1904, int flen) {
        List<Token> out = new ArrayList<>();
        double number = numeric(value);
        int i = 0;
        String lst = "t";
        DateCode dt = null;
        String hr = "H";

        // ── ① Tokenize ──
        while (i < fmt.length()) {
            String c = ch(fmt, i);
            switch (c) {
                case "G":
                    if (!isGeneral(fmt, i)) {
                        throw new IllegalStateException("unrecognized character " + c + " in " + fmt);
                    }
                    out.add(new Token("G", "General"));
                    i += 7;
                    break;
                case "\"": {
                    StringBuilder literal = new StringBuilder();
                    while (true) {
                        i += 1;
                        if (i >= fmt.length() || fmt.charAt(i) == '"') {
                            break;
                        }
                        literal.append(fmt.charAt(i));
                    }
                    out.add(new Token("t", literal.toString()));
                    i += 1;
                    break;
                }
                case "\\": {
                    String w = ch(fmt, i + 1);
                    out.add(new Token(w.equals("(") || w.equals(")") ? w : "t", w));
                    i += 2;
                    break;
                }
                case "_":
                    out.add(new Token("t", " "));
                    i += 2;
                    break;
                case "@":
                    out.add(new Token("T", stringValue(value)));
                    i += 1;
                    break;
                case "B":
                case "b":
                    if (ch(fmt, i + 1).equals("1") || ch(fmt, i + 1).equals("2")) {
                        if (dt == null) {
                            dt = parseDateCode(number, date1904, ch(fmt, i + 1).equals("2"));
                            if (dt == null) {
                                return "";
                            }
                        }
                        out.add(new Token("X", substr(fmt, i, 2)));
                        lst = c;
                        i += 2;
                        break;
                    }
                    c = c.toLowerCase(Locale.ROOT);
                    // fall through：裸 'b' 与 M/D/Y/H/S/E 走同一条日期分支
                case "M":
                case "D":
                case "Y":
                case "H":
                case "S":
                case "E":
                    c = c.toLowerCase(Locale.ROOT);
                    // fall through
                case "m":
                case "d":
                case "y":
                case "h":
                case "s":
                case "e":
                case "g":
                    if (number < 0) {
                        return "";
                    }
                    if (dt == null) {
                        dt = parseDateCode(number, date1904, false);
                        if (dt == null) {
                            return "";
                        }
                    }
                    String run = c;
                    while (true) {
                        i += 1;
                        if (i >= fmt.length() || !ch(fmt, i).toLowerCase(Locale.ROOT).equals(c)) {
                            break;
                        }
                        run += c;
                    }
                    if (c.equals("m") && lst.toLowerCase(Locale.ROOT).equals("h")) {
                        c = "M";
                    }
                    if (c.equals("h")) {
                        c = hr;
                    }
                    out.add(new Token(c, run));
                    lst = c;
                    break;
                case "A":
                case "a":
                case "上": {
                    Token q = new Token(c, c);
                    if (dt == null) {
                        dt = parseDateCode(number, date1904, false);
                    }
                    if (substr(fmt, i, 3).toUpperCase(Locale.ROOT).equals("A/P")) {
                        if (dt != null) {
                            q.v = dt.h >= 12 ? "P" : "A";
                        }
                        q.t = "T";
                        hr = "h";
                        i += 3;
                    } else if (substr(fmt, i, 5).toUpperCase(Locale.ROOT).equals("AM/PM")) {
                        if (dt != null) {
                            q.v = dt.h >= 12 ? "PM" : "AM";
                        }
                        q.t = "T";
                        i += 5;
                        hr = "h";
                    } else if (substr(fmt, i, 5).toUpperCase(Locale.ROOT).equals("上午/下午")) {
                        if (dt != null) {
                            q.v = dt.h >= 12 ? "下午" : "上午";
                        }
                        q.t = "T";
                        i += 5;
                        hr = "h";
                    } else {
                        q.t = "t";
                        i += 1;
                    }
                    if (dt == null && q.t.equals("T")) {
                        return "";
                    }
                    out.add(q);
                    lst = c;
                    break;
                }
                case "[": {
                    String block = c;
                    while (true) {
                        String current = ch(fmt, i);
                        i += 1;
                        if (current.equals("]") || i >= fmt.length()) {
                            break;
                        }
                        block += ch(fmt, i);
                    }
                    if (!substr(block, -1).equals("]")) {
                        throw new IllegalStateException("unterminated \"[\" block: |" + block + "|");
                    }
                    if (find(block, ABSTIME)) {
                        if (dt == null) {
                            dt = parseDateCode(number, date1904, false);
                            if (dt == null) {
                                return "";
                            }
                        }
                        out.add(new Token("Z", block.toLowerCase(Locale.ROOT)));
                        lst = ch(block, 1);
                    } else if (block.indexOf("$") > -1) {
                        Matcher dollar = DOLLAR.matcher(block);
                        String captured = dollar.find() ? group(dollar, 1) : "";
                        if (!fmtIsDate(fmt)) {
                            out.add(new Token("t", captured.isEmpty() ? "$" : captured));
                        }
                    }
                    break;
                }
                case ".":
                    if (dt != null) {
                        String seconds = c;
                        while (true) {
                            i += 1;
                            if (i >= fmt.length() || !ch(fmt, i).equals("0")) {
                                break;
                            }
                            seconds += "0";
                        }
                        out.add(new Token("s", seconds));
                        break;
                    }
                    // fall through：非日期上下文里 '.' 是数字段的一部分
                case "0":
                case "#": {
                    String digits = c;
                    while (true) {
                        i += 1;
                        if (i >= fmt.length()) {
                            break;
                        }
                        String cc = ch(fmt, i);
                        if ("0#?.,E+-%".indexOf(cc) < 0) {
                            break;
                        }
                        digits += cc;
                    }
                    out.add(new Token("n", digits));
                    break;
                }
                case "?": {
                    String question = c;
                    while (true) {
                        i += 1;
                        if (!ch(fmt, i).equals(c)) {
                            break;
                        }
                        question += c;
                    }
                    out.add(new Token(c, question));
                    lst = c;
                    break;
                }
                case "*":
                    i += 1;
                    if (ch(fmt, i).equals(" ") || ch(fmt, i).equals("*")) {
                        i += 1;
                    }
                    break;
                case "(":
                case ")":
                    out.add(new Token(flen == 1 ? "t" : c, c));
                    i += 1;
                    break;
                case "1":
                case "2":
                case "3":
                case "4":
                case "5":
                case "6":
                case "7":
                case "8":
                case "9": {
                    String digits = c;
                    while (i < fmt.length()) {
                        i += 1;
                        String cc = ch(fmt, i);
                        if ("0123456789".indexOf(cc) < 0) {
                            break;
                        }
                        digits += cc;
                    }
                    out.add(new Token("D", digits));
                    break;
                }
                case " ":
                    out.add(new Token(c, c));
                    i += 1;
                    break;
                case "$":
                    out.add(new Token("t", "$"));
                    i += 1;
                    break;
                default:
                    if (",$-+/():!^&'~{}<>=€acfijklopqrtuvwxzP".indexOf(c) < 0) {
                        throw new IllegalStateException("unrecognized character " + c + " in " + fmt);
                    }
                    out.add(new Token("t", c));
                    i += 1;
                    break;
            }
        }

        // ── ② 反向扫描日期/时间部件，定出 bt 与 ss0 ──
        int bt = 0;
        int ss0 = 0;
        lst = "t";
        for (i = out.size() - 1; i >= 0; i -= 1) {
            Token token = out.get(i);
            switch (token.t) {
                case "h":
                case "H":
                    token.t = hr;
                    lst = "h";
                    if (bt < 1) {
                        bt = 1;
                    }
                    break;
                case "s": {
                    Matcher zeros = SECOND_ZEROS.matcher(token.v);
                    if (zeros.find()) {
                        ss0 = Math.max(ss0, zeros.group().length() - 1);
                    }
                    if (bt < 3) {
                        bt = 3;
                    }
                    // fall through
                }
                case "d":
                case "y":
                case "M":
                case "e":
                    lst = token.t;
                    break;
                case "m":
                    if (lst.equals("s")) {
                        token.t = "M";
                        if (bt < 2) {
                            bt = 2;
                        }
                    }
                    break;
                case "Z":
                    if (bt < 1 && find(token.v, HAS_H)) {
                        bt = 1;
                    }
                    if (bt < 2 && find(token.v, HAS_M)) {
                        bt = 2;
                    }
                    if (bt < 3 && find(token.v, HAS_S)) {
                        bt = 3;
                    }
                    break;
                default:
                    break;
            }
        }

        // ── ③ 时间进位（粒度越粗，进位越靠前） ──
        if (dt != null && bt == 1) {
            if (dt.u >= 0.5) {
                dt.u = 0;
                dt.s += 1;
            }
            if (dt.s >= 60) {
                dt.s = 0;
                dt.min += 1;
            }
            if (dt.min >= 60) {
                dt.min = 0;
                dt.h += 1;
            }
        } else if (dt != null && bt == 2) {
            if (dt.u >= 0.5) {
                dt.u = 0;
                dt.s += 1;
            }
            if (dt.s >= 60) {
                dt.s = 0;
                dt.min += 1;
            }
        }

        // ── ④ 逐 token 求值 ──
        String nstr = "";
        int jj;
        for (i = 0; i < out.size(); i += 1) {
            Token token = out.get(i);
            switch (token.t) {
                case "t":
                case "T":
                case " ":
                case "D":
                    break;
                case "X":
                    token.v = "";
                    token.t = ";";
                    break;
                case "d":
                case "m":
                case "y":
                case "h":
                case "H":
                case "M":
                case "s":
                case "e":
                case "b":
                case "Z":
                    token.v = writeDate(token.t.charAt(0), token.v, dt, ss0);
                    token.t = "t";
                    break;
                case "n":
                case "?":
                    jj = i + 1;
                    while (at(out, jj) != null && merges(out, i, jj)) {
                        token.v += at(out, jj).v;
                        out.set(jj, new Token(";", ""));
                        jj += 1;
                    }
                    nstr += token.v;
                    i = jj - 1;
                    break;
                case "G":
                    token.t = "t";
                    token.v = general(value);
                    break;
                default:
                    break;
            }
        }

        String vv = "";
        double myv;
        if (!nstr.isEmpty()) {
            String ostr;
            if (codeAt(nstr, 0) == 40) {
                myv = number < 0 && codeAt(nstr, 0) == 45 ? -number : number;
                ostr = writeNum("n", nstr, myv);
            } else {
                myv = number < 0 && flen > 1 ? -number : number;
                ostr = writeNum("n", nstr, myv);
                if (myv < 0 && !out.isEmpty() && out.get(0).t.equals("t")) {
                    ostr = substr(ostr, 1);
                    out.get(0).v = "-" + out.get(0).v;
                }
            }
            jj = ostr.length() - 1;
            int decpt = out.size();
            for (i = 0; i < out.size(); i += 1) {
                Token token = out.get(i);
                if (!token.t.equals("t") && token.v.indexOf(".") > -1) {
                    decpt = i;
                    break;
                }
            }
            int lasti = out.size();
            if (decpt == out.size() && !ostr.contains("E")) {
                for (i = out.size() - 1; i >= 0; i -= 1) {
                    Token token = at(out, i);
                    if (token == null || "n?".indexOf(token.t) < 0) {
                        continue;
                    }
                    int length = token.v.length();
                    if (jj >= length - 1) {
                        jj -= length;
                        token.v = substr(ostr, jj + 1, length);
                    } else if (jj < 0) {
                        token.v = "";
                    } else {
                        token.v = substr(ostr, 0, jj + 1);
                        jj = -1;
                    }
                    token.t = "t";
                    lasti = i;
                }
                if (jj >= 0 && lasti < out.size()) {
                    out.get(lasti).v = substr(ostr, 0, jj + 1) + out.get(lasti).v;
                }
            } else if (decpt != out.size() && !ostr.contains("E")) {
                jj = ostr.indexOf(".") - 1;
                for (i = decpt; i >= 0; i -= 1) {
                    Token token = at(out, i);
                    if (token == null || "n?".indexOf(token.t) < 0) {
                        continue;
                    }
                    int j = token.v.indexOf(".") > -1 && i == decpt ? token.v.indexOf(".") - 1 : token.v.length() - 1;
                    vv = substr(token.v, j + 1);
                    for (; j >= 0; j -= 1) {
                        if (jj >= 0 && (token.v.charAt(j) == '0' || token.v.charAt(j) == '#')) {
                            vv = ostr.charAt(jj) + vv;
                            jj -= 1;
                        }
                    }
                    token.v = vv;
                    token.t = "t";
                    lasti = i;
                }
                if (jj >= 0 && lasti < out.size()) {
                    out.get(lasti).v = substr(ostr, 0, jj + 1) + out.get(lasti).v;
                }
                jj = ostr.indexOf(".") + 1;
                for (i = decpt; i < out.size(); i += 1) {
                    Token token = at(out, i);
                    if (token == null || ("n?(".indexOf(token.t) < 0 && i != decpt)) {
                        continue;
                    }
                    int j = token.v.indexOf(".") > -1 && i == decpt ? token.v.indexOf(".") + 1 : 0;
                    vv = substr(token.v, 0, j);
                    for (; j < token.v.length(); j += 1) {
                        if (jj < ostr.length()) {
                            vv += ostr.charAt(jj);
                            jj += 1;
                        }
                    }
                    token.v = vv;
                    token.t = "t";
                    lasti = i;
                }
            }
        }
        for (i = 0; i < out.size(); i += 1) {
            Token token = out.get(i);
            if ("n?".indexOf(token.t) > -1) {
                myv = flen > 1 && number < 0 && i > 0 && out.get(i - 1).v.equals("-") ? -number : number;
                token.v = writeNum(token.t, token.v, myv);
                token.t = "t";
            }
        }
        StringBuilder retval = new StringBuilder();
        for (Token token : out) {
            retval.append(token.v);
        }
        return retval.toString();
    }

    /** {@code eval_fmt} 合并循环的条件：把 {@code ?}、{@code D}、分数写法的分隔符等并进数字 token。 */
    private static boolean merges(List<Token> out, int i, int jj) {
        Token current = out.get(jj);
        Token next = at(out, jj + 1);
        String c = current.t;
        if (c.equals("?") || c.equals("D")) {
            return true;
        }
        if ((c.equals(" ") || c.equals("t")) && next != null
                && (next.t.equals("?") || (next.t.equals("t") && next.v.equals("/")))) {
            return true;
        }
        if (out.get(i).t.equals("(") && (c.equals(" ") || c.equals("n") || c.equals(")"))) {
            return true;
        }
        return c.equals("t") && (current.v.equals("/")
                || (current.v.equals(" ") && next != null && next.t.equals("?")));
    }

    private static Token at(List<Token> out, int index) {
        return index >= 0 && index < out.size() ? out.get(index) : null;
    }

    // ══════════════════════════ JS 字符串/正则语义的等价工具 ══════════════════════════

    /**
     * 对应 {@code s.charCodeAt(i)}；越界返回 −1。
     *
     * <p>JS 越界返回 {@code NaN}，而 {@code NaN == 44} 为假——用 −1 复刻这个「任何比较都不成立」的效果。
     */
    private static int codeAt(String s, int i) {
        return i >= 0 && i < s.length() ? s.charAt(i) : -1;
    }

    /** 对应 {@code s.charAt(i)}；越界返回<b>空串</b>（JS 的 charAt 不抛异常，这点被 SSF 大量依赖）。 */
    private static String ch(String s, int i) {
        return i >= 0 && i < s.length() ? String.valueOf(s.charAt(i)) : "";
    }

    /**
     * 对应 {@code s.substr(start)}。
     *
     * <p>与 {@code substring} 的差别必须保留：{@code start} 为负时从尾部倒数，
     * {@code start} 越界时返回空串而不是抛异常。SSF 的 {@code o.slice(-1)}、
     * {@code fmt.substr(fmt.length - rres)} 都依赖这个宽松语义。
     */
    private static String substr(String s, int start) {
        int length = s.length();
        int from = start < 0 ? Math.max(0, length + start) : Math.min(start, length);
        return s.substring(from);
    }

    /** 对应 {@code s.substr(start, count)}；{@code count ≤ 0} 或起点越界时返回空串。 */
    private static String substr(String s, int start, int count) {
        int length = s.length();
        int from = start < 0 ? Math.max(0, length + start) : Math.min(start, length);
        if (count <= 0) {
            return "";
        }
        return s.substring(from, Math.min(length, from + count));
    }

    /** 对应 {@code re.test(s)} / {@code s.match(re) != null}（无 {@code /g}，找首个匹配即可）。 */
    private static boolean find(String input, Pattern pattern) {
        return pattern.matcher(input).find();
    }

    /** 对应 {@code s.match(re)}：命中返回已定位到首个匹配的 {@link Matcher}，否则 {@code null}。 */
    private static Matcher match(String input, Pattern pattern) {
        Matcher matcher = pattern.matcher(input);
        return matcher.find() ? matcher : null;
    }

    /** 取分组；JS 里未参与的分组是 {@code undefined}，这里统一成空串（SSF 的替换串都按空串处理）。 */
    private static String group(Matcher matcher, int index) {
        String captured = matcher.group(index);
        return captured == null ? "" : captured;
    }

    /** 对应 {@code s.replace(re, "")}（带 {@code /g}）。 */
    private static String remove(String input, Pattern pattern) {
        return pattern.matcher(input).replaceAll("");
    }

    /** 对应 {@code s.replace(re, fn)}（不带 {@code /g}，只替换首个匹配）。 */
    private static String replaceFirst(String input, Pattern pattern,
                                       java.util.function.Function<Matcher, String> replacement) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) {
            return input;
        }
        return input.substring(0, matcher.start()) + replacement.apply(matcher) + input.substring(matcher.end());
    }

    /** 对应 {@code s.replace(re, fn)}（带 {@code /g}）；回调可有状态，SSF 的 {@code ri++} 就靠这个。 */
    private static String replaceEach(String input, Pattern pattern,
                                      java.util.function.Function<Matcher, String> replacement) {
        Matcher matcher = pattern.matcher(input);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            out.append(input, last, matcher.start()).append(replacement.apply(matcher));
            last = matcher.end();
        }
        out.append(input, last, input.length());
        return out.toString();
    }

    /** 对应 {@code s.replace("e", "E")}——参数是<b>字符串</b>而非正则，只替换首个。 */
    private static String replaceFirstLiteral(String input, String target, String replacement) {
        int at = input.indexOf(target);
        return at < 0 ? input : input.substring(0, at) + replacement + input.substring(at + target.length());
    }

    /** 取数值：{@code Double} 直接用，其余按 JS 的关系运算强制转换口径处理。 */
    private static double asDouble(Object value) {
        if (value instanceof Double number) {
            return number;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return numeric(value);
    }

    /**
     * JS 关系运算（{@code v < 0}）里的 ToNumber：数字原样、布尔 0/1、空串与纯空白 0、其余 NaN。
     *
     * <p>NaN 参与任何比较都为假，正好复刻 JS 里「文本单元格配日期格式」不会走进负值分支的行为。
     */
    private static double numeric(Object value) {
        if (value instanceof Double number) {
            return number;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return 0;
            }
            try {
                return Double.parseDouble(trimmed);
            } catch (NumberFormatException error) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    /** JS 的字符串拼接（{@code retval += out[i].v}）对各类值的强制转换口径。 */
    private static String stringValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Double number) {
            return JsNumbers.toString(number);
        }
        if (value instanceof Boolean flag) {
            return flag ? "true" : "false";
        }
        return String.valueOf(value);
    }

    // ══════════════════════════ SSF 用到的正则（Java 用 \z 复刻 JS 的 $ 语义） ══════════════════════════

    private static final Pattern STRIP_DECIMAL = Pattern.compile("(?:\\.0*|(\\.\\d*[1-9])0+)\\z");
    private static final Pattern NORMALIZE_EXP_MANTISSA = Pattern.compile("(?:\\.0*|(\\.\\d*[1-9])0+)[Ee]");
    private static final Pattern NORMALIZE_EXP_DIGITS = Pattern.compile("(E[+-])(\\d)\\z");
    private static final Pattern PERCENT = Pattern.compile("%");

    private static final Pattern EXP_SPECIAL = Pattern.compile("^#+0\\.0E\\+0\\z");
    private static final Pattern EXP_MANTISSA = Pattern.compile("^([+-]?)(\\d*)\\.(\\d*)[Ee]");
    private static final Pattern EXP_PLUS_00 = Pattern.compile("E\\+00\\z");
    private static final Pattern EXP_LOW_SINGLE_DIGIT = Pattern.compile("e[+-]\\d\\z");
    private static final Pattern EXP_UPPER_MINUS = Pattern.compile("E\\-");
    private static final Pattern EXP_LOWER_PLUS = Pattern.compile("e\\+");
    private static final Pattern LEADING_ZEROS_DIGIT = Pattern.compile("^0+([1-9])");
    private static final Pattern LEADING_ZEROS_DOT = Pattern.compile("^0+\\.");
    private static final Pattern PLUS_MINUS = Pattern.compile("\\+-");

    private static final Pattern PAREN_SPACE_OPEN = Pattern.compile("\\( *");
    private static final Pattern SPACE_PAREN_CLOSE = Pattern.compile(" \\)");
    private static final Pattern PAREN_CLOSE = Pattern.compile("\\)");
    private static final Pattern CLOSEPAREN = Pattern.compile("\\).*[0#]");
    private static final Pattern PHONE = Pattern.compile("\\(###\\) ###\\\\?-####");
    private static final Pattern FRAC1 = Pattern.compile("# (\\?+)( ?)/( ?)(\\d+)");
    private static final Pattern DEC1 = Pattern.compile("^#*0*\\.([0#]+)");

    private static final Pattern RE_ZERO_ZERO_PLUS = Pattern.compile("^00+\\z");
    private static final Pattern RE_HASH_QUESTION_ONLY = Pattern.compile("^[#?]+\\z");
    private static final Pattern RE_HASH_PLUS_ZERO = Pattern.compile("^#+0+\\z");
    private static final Pattern RE_ZEROS_DOT_HASHES = Pattern.compile("^(0*)\\.(#*)\\z");
    private static final Pattern RE_HASHES_COMMA_ZERO = Pattern.compile("^#{1,3},##0(\\.?)\\z");
    private static final Pattern RE_COMMA_DECIMAL = Pattern.compile("^#,##0\\.([#0]*0)\\z");
    private static final Pattern RE_MULTI_COMMA = Pattern.compile("^#,#*,#0");
    private static final Pattern RE_MULTI_COMMA_PREFIX = Pattern.compile("^#,#*,");
    private static final Pattern RE_DASH_GROUPS = Pattern.compile("^([0#]+)(\\\\?-([0#]+))+\\z");
    private static final Pattern RE_FRACTION_PLAIN = Pattern.compile("^([#0?]+)( ?)/( ?)([#0?]+)");
    private static final Pattern RE_FRACTION_MIXED = Pattern.compile("^# ([#0?]+)( ?)/( ?)([#0?]+)");
    private static final Pattern RE_NUMBER_ONLY = Pattern.compile("^[#0?]+\\z");
    private static final Pattern RE_PLACEHOLDER_DOT_PLACEHOLDER = Pattern.compile("^([#0?]+)\\.([#0]+)\\z");
    private static final Pattern RE_PLACEHOLDER_DOT_PLACEHOLDER_INT = Pattern.compile("^([#0]+)\\.([#0]+)\\z");
    private static final Pattern RE_DOUBLE_ZERO_COMMA = Pattern.compile("^00,000\\.([#0]*0)\\z");
    private static final Pattern RE_DOT_TAIL = Pattern.compile("\\.[0#?]*\\z");

    private static final Pattern NO_DOT_ONLY = Pattern.compile("^([^.]+)\\z");
    private static final Pattern DOT_AT_END = Pattern.compile("\\.\\z");
    private static final Pattern DOT_DIGITS_AT_END = Pattern.compile("\\.(\\d*)\\z");
    private static final Pattern DOT_TRAILING_ZEROS = Pattern.compile("\\.(\\d*[1-9])0*\\z");
    private static final Pattern SIGNED_DIGITS_ONLY = Pattern.compile("^(-?\\d*)\\z");
    private static final Pattern LEADING_ZERO_DOT = Pattern.compile("^0\\.");
    private static final Pattern LEADING_HASHES = Pattern.compile("^#+([0.])");
    private static final Pattern EXACT_THOUSANDS = Pattern.compile("^\\d,\\d{3}\\z");
    private static final Pattern DIGITS_ONLY = Pattern.compile("^\\d*\\z");
    private static final Pattern BACKSLASH_OR_DASH = Pattern.compile("[\\\\-]");
    private static final Pattern BACKSLASH = Pattern.compile("\\\\");
    private static final Pattern ZERO_OR_HASH = Pattern.compile("[0#]");
    private static final Pattern NON_ZERO_THEN_ZEROS = Pattern.compile("([^0])0+\\z");

    private static final Pattern ABSTIME = Pattern.compile("\\[[HhMmSs\u0E0A\u0E19\u0E17]*\\]");
    private static final Pattern CFREGEX2 = Pattern.compile("\\[(=|>[=]?|<[>=]?)(-?\\d+(?:\\.\\d*)?)\\]");
    private static final Pattern COND_BRACKET = Pattern.compile("\\[[=<>]");
    private static final Pattern DOLLAR = Pattern.compile("\\$([^-\\[\\]]*)");
    private static final Pattern SECOND_ZEROS = Pattern.compile("\\.0+\\z");
    private static final Pattern HAS_H = Pattern.compile("[Hh]");
    private static final Pattern HAS_M = Pattern.compile("[Mm]");
    private static final Pattern HAS_S = Pattern.compile("[Ss]");
}
