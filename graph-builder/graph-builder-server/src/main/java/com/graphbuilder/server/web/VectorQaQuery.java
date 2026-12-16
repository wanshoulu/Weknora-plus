package com.graphbuilder.server.web;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@code application/x-www-form-urlencoded} 查询串的<b>容错</b>解析（批次 V7）。
 *
 * <p>对位 WHATWG 的 {@code url.searchParams}，两条路由直接依赖的口径：
 * <ol>
 *   <li><b>保序 + 保重复</b>：{@code filtersOf} 用的是 {@code [...url.searchParams]}
 *       （{@code routes/vector-qa.js:776}），同一个 {@code f.kind} 出现两次就是两条筛选，
 *       而且顺序参与 {@code eq.every} 的求值 ⇒ 这里用 {@code List} 而不是 {@code Map}；</li>
 *   <li><b>坏百分号序列原样保留</b>：{@code %zz} 不抛（WHATWG 的解码器把不成对的 {@code %}
 *       当普通字符），于是「查询里带垃圾」不会变成 500。</li>
 * </ol>
 *
 * <p>{@code +} 一律还原成空格；键值按<b>第一个</b> {@code =} 切开，没有 {@code =} 时值是空串
 * （{@code ?page=} 给的是 {@code ""} 而不是 {@code null}——{@code intParam} 对这两者的处理
 * 恰好相同，但 {@code filtersOf} 的 {@code [k, v]} 会把它当空串比）。
 */
public final class VectorQaQuery {

    /** 一条 {@code key=value}（都已解码）。 */
    public record Entry(String key, String value) {
    }

    private static final VectorQaQuery EMPTY = new VectorQaQuery(List.of());

    private final List<Entry> entries;

    private VectorQaQuery(List<Entry> entries) {
        this.entries = entries;
    }

    public static VectorQaQuery empty() {
        return EMPTY;
    }

    /** {@code null} / 空串 → 零条。 */
    public static VectorQaQuery parse(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return EMPTY;
        }
        String query = rawQuery.startsWith("?") ? rawQuery.substring(1) : rawQuery;
        if (query.isEmpty()) {
            return EMPTY;
        }
        List<Entry> parsed = new ArrayList<>();
        for (String pair : query.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int cut = pair.indexOf('=');
            String key = cut < 0 ? pair : pair.substring(0, cut);
            String value = cut < 0 ? "" : pair.substring(cut + 1);
            parsed.add(new Entry(decode(key), decode(value)));
        }
        return new VectorQaQuery(Collections.unmodifiableList(parsed));
    }

    /** {@code searchParams.get(name)}：第一个同名值，没有就是 {@code null}。 */
    public String get(String name) {
        for (Entry entry : entries) {
            if (entry.key().equals(name)) {
                return entry.value();
            }
        }
        return null;
    }

    public boolean has(String name) {
        return get(name) != null;
    }

    /** {@code [...searchParams]}：全部条目，<b>保序保重复</b>。 */
    public List<Entry> entries() {
        return entries;
    }

    /**
     * WHATWG 的 {@code application/x-www-form-urlencoded} 解码：
     * {@code +} → 空格，成对的 {@code %XX} → 那个字节，最后整体按 UTF-8 解
     * （非法字节序列折成 U+FFFD，与浏览器同口径）。
     */
    static String decode(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length());
        for (int index = 0; index < text.length(); index += 1) {
            char current = text.charAt(index);
            if (current == '+') {
                bytes.write(' ');
            } else if (current == '%' && index + 2 < text.length()) {
                int value = hex(text.charAt(index + 1), text.charAt(index + 2));
                if (value < 0) {
                    writeUtf8(bytes, "%");
                } else {
                    bytes.write(value);
                    index += 2;
                }
            } else {
                writeUtf8(bytes, String.valueOf(current));
            }
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeUtf8(ByteArrayOutputStream out, String text) {
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        out.write(encoded, 0, encoded.length);
    }

    private static int hex(char high, char low) {
        int upper = Character.digit(high, 16);
        int lower = Character.digit(low, 16);
        return upper < 0 || lower < 0 ? -1 : upper * 16 + lower;
    }
}
