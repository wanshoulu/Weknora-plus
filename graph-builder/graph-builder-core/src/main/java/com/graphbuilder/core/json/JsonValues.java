package com.graphbuilder.core.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JS 动态类型语义的 Java 等价实现。
 *
 * <p>x6-graph-template-validator.js 的正确性完全建立在一组极细的判定函数上
 * （{@code isMissing / isMeaningful / isFilled / text / strictDate / validUrl}），
 * 移植时任何一处放宽都会让校验结果与 Node 侧分叉。本类是这些判定的唯一实现，
 * 其它模块一律复用，禁止就地重写。
 *
 * <p>类型映射约定：JS 的 {@code undefined} 与 {@code null} 在 Java 侧统一表现为
 * {@code null} 或 Jackson 的 {@code MissingNode / NullNode}。
 */
public final class JsonValues {

    private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern DECIMAL_LITERAL =
            Pattern.compile("^(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?$");
    private static final Pattern RADIX_LITERAL =
            Pattern.compile("^0[xX][0-9a-fA-F]+$|^0[oO][0-7]+$|^0[bB][01]+$");

    private JsonValues() {
    }

    /** JS: {@code Boolean(value) && typeof value === 'object' && !Array.isArray(value)} */
    public static boolean isObject(JsonNode value) {
        return value != null && value.isObject();
    }

    public static boolean isArray(JsonNode value) {
        return value != null && value.isArray();
    }

    /** JS: {@code Object.prototype.hasOwnProperty.call(object, key)} */
    public static boolean has(JsonNode object, String key) {
        return object != null && object.isObject() && object.has(key);
    }

    /**
     * JS: {@code typeof value === 'string' && value.trim() !== ''}。
     * 注意：非字符串（含数字、布尔）一律 false，不做隐式转换。
     */
    public static boolean text(JsonNode value) {
        return value != null && value.isTextual() && !jsTrim(value.textValue()).isEmpty();
    }

    /** 取字符串值，非字符串或 null 返回空串（对应 tools 里普遍的 {@code text()} 归一）。 */
    public static String asText(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        return value.asText();
    }

    /**
     * 取字符串并 trim，非字符串返回空串。
     *
     * <p>⚠ trim 走 {@link #jsTrim(String)} 而不是 {@link String#trim()}：JS 的 {@code trim()} 吃的是
     * ECMA-262 的 WhiteSpace + LineTerminator（含 {@code U+00A0} NBSP、{@code U+2028} LS、
     * {@code U+2029} PS、{@code U+FEFF} BOM、{@code U+3000}），但<b>不吃</b> {@code U+0000}–{@code U+0008}
     * 这类控制符；{@code String.trim()} 恰好相反（只吃 {@code <= U+0020}）。判据同 {@link #jsText}
     * （台账 #177），两者共用一套空白集才不会出现「同一个脏值在两个助手下结论不同」。
     */
    public static String trimmed(JsonNode value) {
        return jsTrim(asText(value));
    }

    /** 取字段并 trim，等价于 {@code text(obj[key])} 的取值版本。 */
    public static String trimmedField(JsonNode object, String key) {
        return trimmed(object == null ? null : object.get(key));
    }

    /**
     * JS: {@code value === undefined || value === null ? '' : String(value).trim()}——
     * {@code tools/} 下几乎每个模块都自带一份的 {@code text()} 归一。
     *
     * <p>与 {@link #trimmed(JsonNode)} 的差别只在对象与数组上：{@code String({})} 是
     * {@code "[object Object]"}、{@code String([1,2])} 是 {@code "1,2"}，而 {@code asText}
     * 对这两种节点都返回空串。取值口径必须一致的场景（拼进哈希、写进 evidence 文案）
     * 一律走本方法。
     *
     * <p>⚠ 这里的 trim 必须走 {@link #jsTrim(String)}，不能用 {@link String#trim()}：
     * 后者只吃 {@code <= U+0020}，而 JS 的 {@code trim()} 吃的是 ECMA-262 的
     * WhiteSpace + LineTerminator，额外包含 {@code U+00A0}(NBSP)、{@code U+2028}(LS)、
     * {@code U+2029}(PS)、{@code U+FEFF}(BOM)、{@code U+3000} 等。差一个字符就会让
     * 「功能ID 尾部带 BOM」这类脏数据在两侧走出不同的 {@code rowStatus}（台账 #177）。
     */
    public static String jsText(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : jsTrim(jsString(value));
    }

    /**
     * JS 对象自有键的枚举顺序（{@code Object.keys} / {@code for...in} / 展开运算符都遵循它）。
     *
     * <p>「数组索引样式」的键——规范数字串且落在 {@code [0, 2^32-1)}——按<b>数值升序</b>排在最前，
     * 其余键才按插入序。{@code Object.create(null)} 建的索引同样是普通对象，逃不掉这条规则。
     *
     * <p>这不是学究式的细节：{@code enhance-proposals.groupByFuncId} 用 funcId 建索引，
     * 而 funcId 恰好就是 {@code "10001"} 这样的数字串。于是「finding 出现顺序」与
     * 「遍历顺序」无关，LLM 批次里节点列表的排列、{@code maxLlmTargets} 裁掉的是哪几个目标，
     * 全部由数值升序决定。Java 侧用 {@link java.util.LinkedHashMap} 直接遍历就会静默分叉。
     *
     * @param insertionOrder 键的插入序（可含重复，重复项只保留首次出现的位置）
     */
    public static List<String> jsObjectKeys(Iterable<String> insertionOrder) {
        List<String> plain = new ArrayList<>();
        List<String> indexed = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String key : insertionOrder) {
            if (!seen.add(key)) {
                continue;
            }
            if (isArrayIndexKey(key)) {
                indexed.add(key);
            } else {
                plain.add(key);
            }
        }
        indexed.sort(Comparator.comparingLong(Long::parseLong));
        List<String> ordered = new ArrayList<>(indexed.size() + plain.size());
        ordered.addAll(indexed);
        ordered.addAll(plain);
        return ordered;
    }

    /** 是否为 JS 的数组索引键：能整串解析成 {@code [0, 2^32-1)} 内的整数，且写法本身已是最简形式。 */
    private static boolean isArrayIndexKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 10) {
            return false;
        }
        for (int index = 0; index < key.length(); index += 1) {
            if (!Character.isDigit(key.charAt(index))) {
                return false;
            }
        }
        long value = Long.parseLong(key);
        return value < 4294967295L && String.valueOf(value).equals(key);
    }

    /** JS: {@code value === undefined || value === null || value === ''}（空串不 trim）。 */
    public static boolean isMissing(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return true;
        }
        return value.isTextual() && value.textValue().isEmpty();
    }

    /** JS: {@code !isMissing(value) && (!Array.isArray(value) || value.length > 0)} */
    public static boolean isMeaningful(JsonNode value) {
        if (isMissing(value)) {
            return false;
        }
        return !value.isArray() || value.size() > 0;
    }

    /** JS: {@code typeof value === 'string' ? text(value) : isMeaningful(value)} */
    public static boolean isFilled(JsonNode value) {
        if (value != null && value.isTextual()) {
            return text(value);
        }
        return isMeaningful(value);
    }

    /** JS: {@code typeof value === 'boolean'} */
    public static boolean isBoolean(JsonNode value) {
        return value != null && value.isBoolean();
    }

    public static boolean booleanValue(JsonNode value) {
        return value != null && value.isBoolean() && value.booleanValue();
    }

    /** JS: {@code typeof value === 'number' && Number.isFinite(value)} */
    public static boolean isFiniteNumber(JsonNode value) {
        if (value == null || !value.isNumber()) {
            return false;
        }
        double number = value.doubleValue();
        return !Double.isNaN(number) && !Double.isInfinite(number);
    }

    public static double doubleValue(JsonNode value, double fallback) {
        return isFiniteNumber(value) ? value.doubleValue() : fallback;
    }

    /** JS: {@code /^\d{4}-\d{2}-\d{2}$/} + 真实日历日校验（Date.UTC 回读比对）。 */
    public static boolean strictDate(JsonNode value) {
        if (value == null || !value.isTextual()) {
            return false;
        }
        String raw = value.textValue();
        if (!DATE_PATTERN.matcher(raw).matches()) {
            return false;
        }
        try {
            LocalDate.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE);
            return true;
        } catch (DateTimeParseException error) {
            return false;
        }
    }

    /**
     * JS: 非空、无首尾空白（{@code value.trim() === value}）、可解析且协议为 http/https。
     */
    public static boolean validUrl(JsonNode value) {
        if (value == null || !value.isTextual()) {
            return false;
        }
        String raw = value.textValue();
        if (raw.trim().isEmpty() || !raw.trim().equals(raw)) {
            return false;
        }
        try {
            URI uri = new URI(raw);
            String scheme = uri.getScheme();
            return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        } catch (URISyntaxException error) {
            return false;
        }
    }

    /** JS: {@code Array.isArray(value) && value.every(item => typeof item === 'string' && item.trim())} */
    public static boolean isTextArray(JsonNode value) {
        if (!isArray(value)) {
            return false;
        }
        for (JsonNode item : value) {
            if (!text(item)) {
                return false;
            }
        }
        return true;
    }

    public static List<String> stringList(JsonNode value) {
        List<String> result = new ArrayList<>();
        if (isArray(value)) {
            for (JsonNode item : value) {
                result.add(asText(item));
            }
        }
        return result;
    }

    public static ArrayNode asArray(JsonNode value) {
        return isArray(value) ? (ArrayNode) value : null;
    }

    public static ObjectNode asObject(JsonNode value) {
        return isObject(value) ? (ObjectNode) value : null;
    }

    /** 取字段并确保为对象；不存在时按 {@code create} 决定新建还是返回 null。 */
    public static ObjectNode objectField(ObjectNode parent, String key, boolean create) {
        JsonNode existing = parent.get(key);
        if (isObject(existing)) {
            return (ObjectNode) existing;
        }
        if (create) {
            ObjectNode created = Json.obj();
            parent.set(key, created);
            return created;
        }
        return null;
    }

    /** 取字段并确保为数组；不存在（或类型不对）时按 {@code create} 决定新建还是返回 null。 */
    public static ArrayNode arrayField(ObjectNode parent, String key, boolean create) {
        JsonNode existing = parent.get(key);
        if (isArray(existing)) {
            return (ArrayNode) existing;
        }
        if (create) {
            ArrayNode created = Json.arr();
            parent.set(key, created);
            return created;
        }
        return null;
    }

    /** JS: {@code value === undefined ? fallback : value} 的对象版。 */
    public static JsonNode orObject(JsonNode value) {
        return isObject(value) ? value : Json.obj();
    }

    /** JS: {@code Boolean(value)}——{@code null / undefined / '' / 0 / NaN / false} 为假；空数组与空对象为真。 */
    public static boolean truthy(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return false;
        }
        if (value.isTextual()) {
            return !value.textValue().isEmpty();
        }
        if (value.isNumber()) {
            double number = value.doubleValue();
            return number != 0 && !Double.isNaN(number);
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        return true;
    }

    /**
     * JS: {@code String(value)}。
     *
     * <p>三处用途都必须走本方法，否则会与 Node 分叉：对象属性键的隐式转换
     * （{@code counts[undefined]} 的键是字面量 {@code "undefined"} 而不是空串）、
     * {@code Array.prototype.join} 的元素转换（数组展开成逗号串、对象成 {@code [object Object]}）、
     * 以及 {@code String(body.name)} 这类显式转换（JSON {@code null} 得到 {@code "null"}）。
     */
    public static String jsString(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        if (value.isNull()) {
            return "null";
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isNumber()) {
            double number = value.doubleValue();
            if (Double.isNaN(number)) {
                return "NaN";
            }
            if (Double.isInfinite(number)) {
                return number > 0 ? "Infinity" : "-Infinity";
            }
            return Json.numberText(value);
        }
        if (value.isBoolean()) {
            return value.booleanValue() ? "true" : "false";
        }
        if (value.isArray()) {
            StringBuilder builder = new StringBuilder();
            for (JsonNode item : value) {
                if (builder.length() > 0) {
                    builder.append(',');
                }
                // join 对 null / undefined 元素输出空串，与 String(null) 不同
                builder.append(item == null || item.isNull() || item.isMissingNode() ? "" : jsString(item));
            }
            return builder.toString();
        }
        return "[object Object]";
    }

    /**
     * JS: {@code Number(value)}。
     *
     * <p>与 {@link #jsString} 的差别在于三个「反直觉」的空值口径，用错任何一处都会让
     * LLM 回包里的序号锚定到错误的判定项上：{@code Number(null) === 0}（不是 NaN）、
     * {@code Number(undefined) === NaN}、{@code Number([]) === 0}、{@code Number('') === 0}。
     * 数组与对象先走 {@code String()} 再按数字字面量解析，因此 {@code [3]} → 3 而
     * {@code [1,2]} → NaN（逗号不是合法数字字面量）。
     *
     * @return 解析失败时为 {@link Double#NaN}，调用方用 {@code Number.isInteger} 的等价判定过滤
     */
    public static double jsNumber(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return Double.NaN;
        }
        if (value.isNull()) {
            return 0d;
        }
        if (value.isBoolean()) {
            return value.booleanValue() ? 1d : 0d;
        }
        if (value.isNumber()) {
            return value.doubleValue();
        }
        return parseNumericLiteral(jsString(value));
    }

    /** JS: {@code Number.isInteger(value)}（NaN 与 ±Infinity 一律 false）。 */
    public static boolean isJsInteger(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value) && value == Math.rint(value);
    }

    /**
     * JS 的数字字面量解析：两侧允许 JS 空白，十进制之外还认 {@code 0x / 0o / 0b} 前缀，
     * 空串为 0，其余无法整串消费的输入都是 NaN。
     *
     * <p>不能直接借 {@link Double#parseDouble}：它额外接受 {@code "1d" / "1f"} 这类 Java 后缀，
     * 也接受 {@code "0x1p3"} 形式的十六进制浮点，两者在 JS 里都是 NaN。
     */
    private static double parseNumericLiteral(String raw) {
        String text = jsTrim(raw);
        if (text.isEmpty()) {
            return 0d;
        }
        int cursor = 0;
        boolean negative = false;
        char sign = text.charAt(0);
        if (sign == '+' || sign == '-') {
            negative = sign == '-';
            cursor = 1;
        }
        String body = text.substring(cursor);
        if (body.equals("Infinity")) {
            return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if (RADIX_LITERAL.matcher(body).matches()) {
            int radix = switch (Character.toLowerCase(body.charAt(1))) {
                case 'x' -> 16;
                case 'o' -> 8;
                default -> 2;
            };
            try {
                long parsed = Long.parseLong(body.substring(2), radix);
                return negative ? -parsed : parsed;
            } catch (NumberFormatException error) {
                return Double.NaN;
            }
        }
        if (!DECIMAL_LITERAL.matcher(body).matches()) {
            return Double.NaN;
        }
        double parsed = Double.parseDouble(body);
        return negative ? -parsed : parsed;
    }

    /**
     * JS 的 {@code String.prototype.trim()}：字符集是 ECMA-262 的 WhiteSpace + LineTerminator，
     * 比 {@link String#trim()}（只认 &lt;= U+0020）与 {@link Character#isWhitespace}
     * （多认 U+001C-U+001F、不认 U+00A0/U+202F/U+FEFF）都不同。
     *
     * <p>{@code tools/} 下几乎每个模块都自带一份 {@code text()} 归一，Java 侧统一走这里，
     * 免得同一条口径在多个类里各写一遍而彼此漂移（见 docs/03-parity-testing.md 台账 #148）。
     * U+200B 零宽空格<b>不</b>在集合内，两侧都不剥。
     */
    public static String jsTrim(String text) {
        if (text == null) {
            return "";
        }
        int start = 0;
        int end = text.length();
        while (start < end && JS_TRIM_SPACES.indexOf(text.charAt(start)) >= 0) {
            start += 1;
        }
        while (end > start && JS_TRIM_SPACES.indexOf(text.charAt(end - 1)) >= 0) {
            end -= 1;
        }
        return start == 0 && end == text.length() ? text : text.substring(start, end);
    }

    /** JS 的 {@code \s}（= {@code String.prototype.trim()} 的字符集）。 */
    private static final String JS_TRIM_SPACES =
            "\t\n\u000b\f\r \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a"
                    + "\u2028\u2029\u202f\u205f\u3000\ufeff";

    /** JS 的空白集合比 {@link Character#isWhitespace} 宽：含不换行空格与 BOM。 */
    /**
     * JS: {@code parseInt(text, 10) || fallback}。
     *
     * <p>跳过前导空白与可选正负号，读到第一个非 ASCII 数字字符为止（{@code "12px"} → 12）；
     * 无有效数字（NaN）与结果为 0 时都落到 {@code fallback}——查询参数里的 {@code limit=0}
     * 因此回到默认值而不是取 0 条。溢出按 JS 的 ±Infinity 处理，收敛到 int 边界。
     */
    public static int parseIntOr(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        int length = text.length();
        int index = 0;
        while (index < length && isJsWhitespace(text.charAt(index))) {
            index += 1;
        }
        boolean negative = false;
        if (index < length && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
            negative = text.charAt(index) == '-';
            index += 1;
        }
        int start = index;
        while (index < length && text.charAt(index) >= '0' && text.charAt(index) <= '9') {
            index += 1;
        }
        if (start == index) {
            return fallback;
        }
        long number;
        try {
            number = Long.parseLong(text.substring(start, index));
        } catch (NumberFormatException error) {
            return negative ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        }
        if (number == 0) {
            return fallback;
        }
        if (negative) {
            return number > Integer.MAX_VALUE ? Integer.MIN_VALUE : (int) -number;
        }
        return number > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) number;
    }

    /** JS 的空白集合比 {@link Character#isWhitespace} 宽：含不换行空格与 BOM。 */
    /**
     * ECMA-262 的 WhiteSpace + LineTerminator，即 {@code String.prototype.trim()} 与
     * {@code parseInt} 跳过前导空白时用的那套字符集，与 {@link #JS_TRIM_SPACES} 是<b>同一个来源</b>。
     *
     * <p>⚠ 不能用 {@code Character.isWhitespace(c) || Character.isSpaceChar(c)} 拼：前者额外把
     * {@code U+001C}–{@code U+001F}（FS/GS/RS/US）算成空白，而 JS 不算 ⇒
     * {@code parseInt("\u001c12", 10)} 在 V8 是 NaN、在 Java 会得到 12，
     * {@code Number("\u001c12")} 同理（NaN vs 12）。这两个字符集只在这一点上不同，
     * 但它是<b>可观测</b>的（查询参数里的脏控制符会让分页与数字字段走出不同分支）。
     *
     * <p>⚠ 公开是为了让 vector-qa 侧按 JS 语义切分「分隔符类」（{@code /[；;，,、\s]+/}）时
     * 复用<b>同一份</b>字符集：另抄一份宽窄不同的空白表必然漂移（台账 #148 已吃过一次亏）。
     */
    public static boolean isJsWhitespace(char character) {
        return JS_TRIM_SPACES.indexOf(character) >= 0;
    }
}
