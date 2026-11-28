package com.graphbuilder.core.json;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * JS 对象<b>自有属性键</b>的枚举顺序（ECMAScript {@code OrdinaryOwnPropertyKeys}）。
 *
 * <p>规则只有两条，但足以让「照抄插入序」的 Java 实现分叉：
 * <ol>
 *   <li><b>数组索引键</b>（{@link #isArrayIndex}）先出，按<b>数值升序</b>；</li>
 *   <li>其余字符串键按<b>插入序</b>出。</li>
 * </ol>
 * 于是 {@code Object.keys({备注:1, 2024:1, 0:1, 10:1})} 是
 * {@code ["0","10","2024","备注"]}——三个数字键被提到最前并按数值排（{@code 10} 在 {@code 2024} 之前，
 * 是<b>数值</b>序不是字典序），而 {@code 备注} 留在后面。
 *
 * <p>为什么本工程需要它：{@code JSON.stringify} 按这个顺序写出键，而 Jackson 的 {@code ObjectNode}
 * 一律保<b>插入序</b> ⇒ 两侧键序必然分叉（台账 #236 立的生成器纪律 12 是「把这类对象记成有序数组」，
 * 但产物最终仍要以对象形状回到 API 上，所以 Java 侧也要能算出同一个顺序）。
 *
 * <p>⚠ 键集来自<b>用户数据</b>时这条规则是活的，不是理论问题：批次 V3b-2 的
 * {@code textChecks} 有两处这样的对象——{@code summary.fieldMissing} 的键是<b>表格列名</b>、
 * {@code summary.textCountByKind} 的键是 {@code config.fields[].kind}。电子表格里叫 {@code 0} /
 * {@code 10} / {@code 2024} 的列（数字表头）与叫 {@code 0} 的类型都完全可能。
 * golden 的 {@code fieldMissingSummaryKeyOrderIntegerLikeColumns} 与
 * {@code histogramByKindIntegerLikeKindReordered} 两例专门钉这件事。
 *
 * <p>⚠ 反过来，<b>数组</b>不受这条规则影响：同一个产物里 {@code summary.thin.fields}
 * 保 config 序 {@code ["备注","2024","0","10"]}，而 {@code summary.fieldMissing} 的键序是
 * {@code ["0","10","2024","备注","答案"]} ⇒ 两种顺序并存，不能互相推导。
 *
 * @see Json#canonicalize(com.fasterxml.jackson.databind.JsonNode)
 */
public final class JsObjectKeys {

    /**
     * 数组索引的上界：{@code 2^32 - 2}。
     *
     * <p>{@code 4294967295}（= {@code 2^32 - 1}）<b>不是</b>数组索引（规范刻意排除它），
     * 再往上也不是。
     */
    public static final long MAX_ARRAY_INDEX = 4_294_967_294L;

    private JsObjectKeys() {
    }

    /**
     * 该字符串是否是 JS 的<b>数组索引</b>：{@code ToString(ToUint32(P)) === P} 且
     * {@code ToUint32(P) !== 2^32 - 1}。
     *
     * <p>等价于「全数字、无前导零（{@code "0"} 本身除外）、数值 ≤ {@link #MAX_ARRAY_INDEX}」。
     * 于是 {@code "0"} / {@code "10"} / {@code "4294967294"} 是，
     * 而 {@code "01"} / {@code "1.0"} / {@code "-1"} / {@code " 1"} / {@code "1 "} /
     * {@code "4294967295"} / {@code ""} 都不是。
     */
    public static boolean isArrayIndex(String key) {
        if (key == null || key.isEmpty() || key.length() > 10) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char unit = key.charAt(i);
            if (unit < '0' || unit > '9') {
                return false;
            }
        }
        if (key.length() > 1 && key.charAt(0) == '0') {
            return false;
        }
        return Long.parseLong(key) <= MAX_ARRAY_INDEX;
    }

    /**
     * 按 JS 的键序重排一批<b>插入序</b>的键（顺带去重，与「同一个键只能有一个属性」一致）。
     *
     * @param insertionOrder 插入序的键；{@code null} 当空表处理
     */
    public static List<String> order(Collection<String> insertionOrder) {
        TreeMap<Long, String> indices = new TreeMap<>();
        LinkedHashSet<String> rest = new LinkedHashSet<>();
        if (insertionOrder != null) {
            for (String key : insertionOrder) {
                if (isArrayIndex(key)) {
                    indices.put(Long.parseLong(key), key);
                } else {
                    rest.add(key);
                }
            }
        }
        List<String> ordered = new ArrayList<>(indices.size() + rest.size());
        ordered.addAll(indices.values());
        ordered.addAll(rest);
        return ordered;
    }

    /**
     * 把一个按插入序建的 {@code Map} 重排成 JS 键序的 {@link LinkedHashMap}
     * （值按<b>引用</b>搬过去，不复制）。
     *
     * <p>返回 {@code LinkedHashMap} 而不是 {@code TreeMap}：调用方拿到的必须是一个
     * 「迭代序即产物序」的表，好直接灌进 {@code ObjectNode}。
     */
    public static <V> Map<String, V> order(Map<String, V> insertionOrdered) {
        LinkedHashMap<String, V> ordered = new LinkedHashMap<>();
        if (insertionOrdered == null) {
            return ordered;
        }
        for (String key : order(insertionOrdered.keySet())) {
            ordered.put(key, insertionOrdered.get(key));
        }
        return ordered;
    }
}
