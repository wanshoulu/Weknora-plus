package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 内容哈希：把「一个内容单元写进库里的业务字段」压缩成定长摘要，供增量 diff 与闭合校验共用。
 *
 * <p>移植自 {@code tools/graph-backend/content-hash.js}（上游 commit {@code f07499e}）。设计约束：
 * <ol>
 *   <li>归一化口径必须与写入口径一致（写库前 {@code rows.js} 已 trim 字符串）；</li>
 *   <li>两库类型差异（Neo4j Integer / HugeGraph INT、布尔返回形态）由 {@link #normalize} 吸收；</li>
 *   <li>归一化或字段白名单变更时必须升 {@link #HASH_VERSION}，否则新旧摘要不可比。</li>
 * </ol>
 *
 * <p>本类只做纯计算：不读库、不依赖 registry，便于单测。
 *
 * <p>Node 侧的 {@code Map<id, hash>} 在 Java 侧一律用 {@link ObjectNode} 承载（与
 * {@link ContentCheck} 同一套手法）：Jackson 的对象节点就是插入有序的 {@code LinkedHashMap}，
 * 与 JS {@code Map} 的迭代序一致，而 {@link Comparison} 的差异清单顺序正依赖它。
 * JS 的 {@code undefined} 字段值统一落成 {@code NullNode}——{@link #normalize} 对两者都返回空串，
 * 且键本身仍要在（{@code Object.keys} 含值为 {@code undefined} 的键），语义完全等价。
 */
public final class ContentHash {

    /** 摘要口径版本：归一化规则或字段白名单变更时必须升位，否则新旧摘要不可比。 */
    public static final String HASH_VERSION = "v1";

    /** 数组元素分隔符（Node 侧 {@code join} 用的 U+0001）。 */
    private static final char ARRAY_SEPARATOR = '\u0001';

    /** 对象键值对分隔符（Node 侧 {@code join} 用的 U+0002）。 */
    private static final char OBJECT_SEPARATOR = '\u0002';

    private ContentHash() {
    }

    /**
     * 值归一。约定（逐条对应 Node 侧注释）：
     * <ul>
     *   <li>{@code null} / {@code undefined} → {@code ""}；</li>
     *   <li>数字 → {@code String(Number(v))}，吸收 Integer / INT 差异；非有限数（NaN/±∞）→ {@code ""}；</li>
     *   <li>布尔 → {@code "true"} / {@code "false"}；</li>
     *   <li>数组保持顺序（库内有序列表），空数组 join 后天然为 {@code ""}；</li>
     *   <li>对象按键排序拼接，空对象天然为 {@code ""}；</li>
     *   <li>字符串不 trim、不做 Unicode 归一（写库前已 trim）。</li>
     * </ul>
     */
    public static String normalize(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isNumber()) {
            double number = value.doubleValue();
            return Double.isFinite(number) ? JsonValues.jsString(value) : "";
        }
        if (value.isBoolean()) {
            return value.booleanValue() ? "true" : "false";
        }
        if (value.isArray()) {
            StringBuilder out = new StringBuilder();
            boolean first = true;
            for (JsonNode item : value) {
                if (!first) {
                    out.append(ARRAY_SEPARATOR);
                }
                first = false;
                out.append(normalize(item));
            }
            return out.toString();
        }
        if (value.isObject()) {
            List<String> keys = sortedKeys(value);
            StringBuilder out = new StringBuilder();
            boolean first = true;
            for (String key : keys) {
                if (!first) {
                    out.append(OBJECT_SEPARATOR);
                }
                first = false;
                out.append(key).append('=').append(normalize(value.get(key)));
            }
            return out.toString();
        }
        return JsonValues.jsString(value);
    }

    /**
     * 单条内容单元哈希（16 位十六进制，64 bit）。
     *
     * <p>7337 条规模下碰撞概率可忽略；只用于「是否一致」判断，不作为安全摘要。
     */
    public static String recordHash(JsonNode fields) {
        List<String> keys = sortedKeys(fields);
        StringBuilder body = new StringBuilder();
        for (String key : keys) {
            if (body.length() > 0) {
                body.append('\n');
            }
            body.append(key).append('=').append(normalize(fields.get(key)));
        }
        return Json.sha256Hex(HASH_VERSION + "\n" + body).substring(0, 16);
    }

    /**
     * 聚合摘要（32 位）：跨库 / 跨轮次快速比较整批内容是否一致。
     *
     * @param hashMap id → 单条哈希（{@link ObjectNode}，对应 Node 的 {@code Map} 或普通对象）
     */
    public static String digestOf(JsonNode hashMap) {
        List<String[]> entries = entriesOf(hashMap);
        entries.sort((left, right) -> left[0].compareTo(right[0]));
        StringBuilder body = new StringBuilder();
        for (String[] entry : entries) {
            if (body.length() > 0) {
                body.append('\n');
            }
            body.append(entry[0]).append(':').append(entry[1]);
        }
        return Json.sha256Hex(HASH_VERSION + "\n" + body).substring(0, 32);
    }

    /**
     * 批量比对两组哈希，返回可读差异清单。
     *
     * <p>{@code missing}：期望有、实际没有；{@code extra}：实际多出来的；
     * {@code mismatched}：两边都有但哈希不同。三者都按各自来源的迭代序输出。
     */
    public static Comparison compareHashes(JsonNode expected, JsonNode actual) {
        ObjectNode exp = index(entriesOf(expected));
        ObjectNode act = index(entriesOf(actual));
        ArrayNode missing = Json.arr();
        ArrayNode mismatched = Json.arr();
        for (String id : keys(exp)) {
            if (!act.has(id)) {
                missing.add(id);
            } else if (!JsonValues.jsString(act.get(id)).equals(JsonValues.jsString(exp.get(id)))) {
                mismatched.add(id);
            }
        }
        ArrayNode extra = Json.arr();
        for (String id : keys(act)) {
            if (!exp.has(id)) {
                extra.add(id);
            }
        }
        return new Comparison(missing, extra, mismatched,
                missing.isEmpty() && extra.isEmpty() && mismatched.isEmpty());
    }

    /**
     * {@link #compareHashes} 的产物。
     *
     * @param missing    期望有、实际没有的 id（期望侧迭代序）
     * @param extra      实际多出来的 id（实际侧迭代序）
     * @param mismatched 两边都有但哈希不同的 id（期望侧迭代序）
     * @param ok         三个清单都为空
     */
    public record Comparison(ArrayNode missing, ArrayNode extra, ArrayNode mismatched, boolean ok) {

        /** Node 的返回对象字面量形状（键序即 {@code {missing, extra, mismatched, ok}}）。 */
        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.set("missing", missing.deepCopy());
            node.set("extra", extra.deepCopy());
            node.set("mismatched", mismatched.deepCopy());
            node.put("ok", ok);
            return node;
        }
    }

    /** {@code Object.keys(fields || {}).sort()}：非对象一律按空对象处理。 */
    private static List<String> sortedKeys(JsonNode value) {
        List<String> keys = keys(value);
        Collections.sort(keys);
        return keys;
    }

    /** {@code Object.keys}（含值为 undefined 的键，遵循 JS 的键枚举序）。 */
    private static List<String> keys(JsonNode value) {
        List<String> keys = new ArrayList<>();
        if (value == null || !value.isObject()) {
            return keys;
        }
        List<String> insertion = new ArrayList<>();
        value.fieldNames().forEachRemaining(insertion::add);
        return JsonValues.jsObjectKeys(insertion);
    }

    /** 归一成 {@code [id, hash]} 条目：调用方可能传 {@code Map}（Java 侧统一是对象节点）。 */
    private static List<String[]> entriesOf(JsonNode hashMap) {
        List<String[]> entries = new ArrayList<>();
        for (String id : keys(hashMap)) {
            entries.add(new String[]{id, JsonValues.jsString(hashMap.get(id))});
        }
        return entries;
    }

    private static ObjectNode index(List<String[]> entries) {
        ObjectNode node = Json.obj();
        for (String[] entry : entries) {
            node.put(entry[0], entry[1]);
        }
        return node;
    }
}
