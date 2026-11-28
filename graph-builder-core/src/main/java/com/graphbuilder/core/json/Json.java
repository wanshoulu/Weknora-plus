package com.graphbuilder.core.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Jackson 门面：全局唯一的 ObjectMapper 与 JSON 工具方法。
 *
 * <p>对应 Node 侧的 {@code JSON.parse / JSON.stringify}。移植纪律：
 * <ul>
 *   <li>字段顺序必须保留（{@code LinkedHashMap}），否则草稿/版本文件与 Node 产物不一致；</li>
 *   <li>需要「同内容同串」的场景一律走 {@link #canonicalize(JsonNode)}（键排序），
 *       对应 graph-deploy-diff.js 的 canonicalize 与 org-graph.js 的 canonicalGraphValue；</li>
 *   <li>缩进写盘用两空格（{@code JSON.stringify(value, null, 2)} 的等价物）。</li>
 * </ul>
 */
public final class Json {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * 严格等价于 {@code JSON.stringify(value, null, 2)}。
     *
     * <p>三个必须显式设置的点：
     * <ul>
     *   <li>缩进用两空格（默认是 {@code DefaultIndenter.SYSTEM_LINEFEED_INSTANCE}）；</li>
     *   <li>键值分隔符用「冒号后一个空格」（Jackson 默认 {@code " : "}，JS 是 {@code ": "}）；</li>
     *   <li>空对象/空数组的分隔符置空（Jackson 默认是一个空格，会写出 {@code { }} / {@code [ ]}，
     *       JS 写 {@code {}} / {@code []}）。</li>
     * </ul>
     * 写盘文件要跟 Node 版逐字节一致，这里差一个空格就会让所有草稿/版本产生 diff。
     */
    private static final DefaultPrettyPrinter PRETTY = new DefaultPrettyPrinter(
            Separators.createDefaultInstance()
                    .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
                    .withObjectEmptySeparator("")
                    .withArrayEmptySeparator(""))
            .withObjectIndenter(new DefaultIndenter("  ", "\n"))
            .withArrayIndenter(new DefaultIndenter("  ", "\n"));

    private Json() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static ObjectNode obj() {
        return MAPPER.createObjectNode();
    }

    public static ArrayNode arr() {
        return MAPPER.createArrayNode();
    }

    /**
     * 写入一个浮点字段，整值时输出不带小数点的形式。
     *
     * <p>JS 的 {@code JSON.stringify(1.0)} 得到 {@code "1"}，而 Jackson 的
     * {@code DoubleNode} 会得到 {@code "1.0"}。凡是 Node 侧直接序列化数字的地方
     * （评分 metrics、部署差异的 changeRate 等）都必须走本方法，否则产物逐字节不一致。
     */
    public static ObjectNode putNumber(ObjectNode target, String field, double value) {
        if (Double.isFinite(value) && value == Math.rint(value) && Math.abs(value) < 9.0e15) {
            target.put(field, (long) value);
        } else {
            target.put(field, value);
        }
        return target;
    }

    /**
     * {@link #putNumber(ObjectNode, String, double)} 的数组版：往数组尾部追加一个数字。
     *
     * <p>向量库的 embedding 数组整份都要走这个口径——Milvus / Neo4j 两侧存的都是
     * 「整值不带小数点」的 JSON 数字，用 {@code DoubleNode} 会让 {@code 1} 变成 {@code 1.0}，
     * 与 Node 产物不一致（进而让 golden 逐字节比对失败）。
     */
    public static ArrayNode putNumber(ArrayNode target, double value) {
        if (Double.isFinite(value) && value == Math.rint(value) && Math.abs(value) < 9.0e15) {
            target.add((long) value);
        } else {
            target.add(value);
        }
        return target;
    }

    /**
     * 一个 double 的 <b>JSON 节点</b>，写出时与 {@code JSON.stringify(number)} 逐字符相同。
     *
     * <p>三条口径（少一条就会与 Node 分叉，台账 #222 / #229）：
     * <ul>
     *   <li>{@code NaN} 与 {@code ±Infinity} → {@code null}：{@code JSON.stringify} 就是这么写的，
     *       而且它们不是合法 JSON 字面量；</li>
     *   <li>整值且 {@code |v| < 9e15} → {@link LongNode}，于是 {@code 1.0} 写 {@code 1}、
     *       {@code -0.0} 写 {@code 0}（JS 丢符号位）；</li>
     *   <li>其余 → {@link JsNumberNode}，于是 {@code 1e21} 写 {@code 1e+21}、{@code 1e-7} 写 {@code 1e-7}
     *       而不是 Jackson 的 {@code 1.0E21} / {@code 1.0E-7}。</li>
     * </ul>
     *
     * <p>与 {@link #putNumber(ObjectNode, String, double)} 的分工：那个只能往对象/数组里<b>塞</b>，
     * 且对超量级退回 {@code Double.toString}；本方法返回<b>节点</b>，可以嵌进任意结构。
     *
     * @param value 原始数值
     * @return 与 JS 同字面量的数字节点（非有限值是 {@code NullNode}）
     */
    public static JsonNode jsNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return NullNode.getInstance();
        }
        if (value == Math.rint(value) && Math.abs(value) < 9.0e15) {
            return LongNode.valueOf((long) value);
        }
        return JsNumberNode.valueOf(value);
    }

    public static JsonNode read(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * 严格等价于 {@code JSON.parse(text)}：<b>空串与尾随内容都算失败</b>。
     *
     * <p>与 {@link #read} 的差别只在两处宽松度，而这两处都会把「模型回包坏了」静默变成
     * 「解析出了半个文档」：
     * <ul>
     *   <li>{@code readTree("")} 返回 {@code MissingNode} 而不抛（JS 是 SyntaxError）；</li>
     *   <li>{@code readTree("{\"a\":1} {\"b\":2}")} 只读第一个值就收工（JS 是 SyntaxError）。</li>
     * </ul>
     * 消费「不可信文本」的路径（LLM 回包、用户上传的 JSON）一律走本方法；
     * 读自己写出去的文件继续用 {@link #read}（那些文件是本仓库产的，严格性没有意义，
     * 而且 {@link #readIfExists} 还要靠 {@code null} 表达「文件坏了」）。
     *
     * @throws UncheckedIOException 文本为空、不是完整 JSON、或后面还有多余内容
     */
    public static JsonNode parseStrict(String text) {
        if (text == null) {
            throw new UncheckedIOException(new IOException("JSON 文本为 null"));
        }
        try (JsonParser parser = MAPPER.createParser(text)) {
            JsonNode node = MAPPER.readTree(parser);
            if (node == null || node.isMissingNode()) {
                throw new IOException("JSON 文本为空");
            }
            if (parser.nextToken() != null) {
                throw new IOException("JSON 文本在第一个值之后还有多余内容");
            }
            return node;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    public static ObjectNode readObject(String text) {
        JsonNode node = read(text);
        if (!(node instanceof ObjectNode object)) {
            throw new IllegalArgumentException("JSON 不是对象");
        }
        return object;
    }

    public static JsonNode read(Path file) {
        try {
            return MAPPER.readTree(Files.readAllBytes(file));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 文件不存在或内容损坏时返回 null，对应 Node 侧 try/catch 后返回 null 的读法。 */
    public static JsonNode readIfExists(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return MAPPER.readTree(Files.readAllBytes(file));
        } catch (IOException error) {
            return null;
        }
    }

    public static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 两空格缩进序列化，等价于 {@code JSON.stringify(value, null, 2)}。 */
    public static String writePretty(JsonNode node) {
        try {
            return MAPPER.writer(PRETTY).writeValueAsString(node);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    public static <T> T convert(JsonNode node, Class<T> type) {
        return MAPPER.convertValue(node, type);
    }

    /**
     * 严格等价于 {@code JSON.stringify(value)}：紧凑、<b>保留插入序</b>、数字走 JS 字面量。
     *
     * <p>与 {@link #write} 的差别只在数字：Jackson 会把 {@code DoubleNode(1.0)} 写成 {@code 1.0}，
     * 而 JS 写 {@code 1}。与 {@link #canonicalize} 的差别只在键序：canonicalize 排序，本方法不排。
     *
     * <p>需要它的场景是「把一段 JSON 嵌进字符串字段再落盘」——{@code source-excel.js} 的
     * {@code relation_meta} / {@code capability_meta} 扩展列就是 {@code JSON.stringify(meta)}，
     * 导出的单元格里必须与 Node 逐字符相同，否则「导出 → 导入」往返后摘要会漂移。
     */
    public static String stringify(JsonNode value) {
        StringBuilder builder = new StringBuilder();
        appendStringify(value, builder);
        return builder.toString();
    }

    private static void appendStringify(JsonNode value, StringBuilder out) {
        if (value == null || value.isNull()) {
            out.append("null");
            return;
        }
        if (value.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode item : value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendStringify(item, out);
            }
            out.append(']');
            return;
        }
        if (value.isObject()) {
            out.append('{');
            boolean first = true;
            Iterator<String> names = value.fieldNames();
            while (names.hasNext()) {
                String key = names.next();
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendString(key, out);
                out.append(':');
                appendStringify(value.get(key), out);
            }
            out.append('}');
            return;
        }
        if (value.isTextual()) {
            appendString(value.textValue(), out);
            return;
        }
        out.append(numberText(value));
    }

    /**
     * {@code JSON.stringify(text)} 的字符串特化：把一段文本转成 JSON 字符串字面量（含首尾引号与转义）。
     *
     * <p>Node 侧拼 filter / Gremlin 脚本时到处是 {@code JSON.stringify(String(x))}
     * （如 {@code milvus-client.js} 的 {@code `graph_id == ${JSON.stringify(graphId)}`}、
     * {@code hugegraph-client.js} 的 {@code quote()}）。转义规则必须与 JS 一致，
     * 否则拼出来的查询串在两边就不是同一条语句，对拍会直接错位。
     *
     * <p>{@code null} 按空串处理：调用方在 Node 侧总是先 {@code String(x)}，
     * 而 {@code String(null) === 'null'} 的场景在本仓库不存在（传入的都是已 trim 的字符串）。
     */
    public static String quote(String text) {
        StringBuilder builder = new StringBuilder();
        appendString(text == null ? "" : text, builder);
        return builder.toString();
    }

    /**
     * 规范化序列化：对象键按字典序排序，数组顺序保留，标量按 JSON 字面量输出。
     * 对应 graph-deploy-diff.js 的 {@code canonicalize}。
     */
    public static String canonicalize(JsonNode value) {
        StringBuilder builder = new StringBuilder();
        appendCanonical(value, builder);
        return builder.toString();
    }

    private static void appendCanonical(JsonNode value, StringBuilder out) {
        if (value == null || value.isNull()) {
            out.append("null");
            return;
        }
        if (value.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode item : value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendCanonical(item, out);
            }
            out.append(']');
            return;
        }
        if (value.isObject()) {
            List<String> keys = new ArrayList<>();
            value.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            out.append('{');
            boolean first = true;
            for (String key : keys) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendString(key, out);
                out.append(':');
                appendCanonical(value.get(key), out);
            }
            out.append('}');
            return;
        }
        if (value.isTextual()) {
            appendString(value.textValue(), out);
            return;
        }
        out.append(numberText(value));
    }

    /**
     * 数字的 JS 字面量写法。
     *
     * <p>JS 的 number 不分整型/浮点，{@code canonicalize} 走 {@code JSON.stringify}，
     * 因此 {@code 1.0} 输出 {@code "1"}；而 Jackson 的 {@code DoubleNode.asText()} 会给出
     * {@code "1.0"}。基线（从图库还原，数字常是整型）与目标（本地文档，可能写成 {@code 1.0}）
     * 一旦因此串不同，增量就会把整个节点判成变更。规则与
     * {@link com.graphbuilder.core.model.GraphDigests} 的标量归一保持一致。
     *
     * <p>未覆盖的极端量级（{@code >= 1e21} 或 {@code < 1e-6}，JS 会切到科学计数法）
     * 在图文档里不存在，这里沿用 {@code Double.toString}。
     *
     * <p>有限值的输出与 JS 的 {@code String(number)} 同口径，因此
     * {@link JsonValues#jsString} 也复用它（非有限值除外，见该方法）。
     */
    public static String numberText(JsonNode value) {
        if (value instanceof JsNumberNode jsNumber) {
            // 这类节点的字面量由 JsNumbers 算出，Double.toString 在 >=1e21 / <1e-6 上写法不同
            return jsNumber.jsText();
        }
        if (value.isIntegralNumber()) {
            return value.asText();
        }
        if (!value.isNumber()) {
            // 布尔等其余标量：asText 与 JS 字面量一致（true / false）
            return value.asText();
        }
        double number = value.doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) {
            // JSON.stringify(NaN / Infinity) === "null"
            return "null";
        }
        if (number == Math.rint(number) && Math.abs(number) < 9.0e15) {
            return Long.toString((long) number);
        }
        return Double.toString(number);
    }

    private static void appendString(String raw, StringBuilder out) {
        try {
            out.append(MAPPER.writeValueAsString(raw));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 键排序后的对象副本（递归），对应 org-graph.js 的 canonicalGraphValue。 */
    public static JsonNode sortedDeepCopy(JsonNode value) {
        if (value == null || value.isNull() || value.isValueNode()) {
            return value == null ? null : value.deepCopy();
        }
        if (value.isArray()) {
            ArrayNode copy = arr();
            for (JsonNode item : value) {
                copy.add(sortedDeepCopy(item));
            }
            return copy;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            sorted.put(entry.getKey(), sortedDeepCopy(entry.getValue()));
        }
        ObjectNode copy = obj();
        sorted.forEach(copy::set);
        return copy;
    }

    public static String sha256Hex(String value) {
        return digestHex("SHA-256", value);
    }

    public static String sha1Hex(String value) {
        return digestHex("SHA-1", value);
    }

    private static String digestHex(String algorithm, String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) {
                hex.append(Character.forDigit((item >> 4) & 0xF, 16));
                hex.append(Character.forDigit(item & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
