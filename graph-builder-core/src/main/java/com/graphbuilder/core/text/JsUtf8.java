package com.graphbuilder.core.text;

/**
 * Node 的 {@code Buffer#toString('utf8')}（= WHATWG「UTF-8 decode」）口径的 UTF-8 解码器。
 *
 * <p><b>为什么不能直接用 {@code new String(bytes, UTF_8)}</b>：两者对<b>畸形字节</b>的替换粒度不同。
 * JDK 的解码器把整个非法序列折成<b>一个</b> U+FFFD，而 WHATWG 算法是「逐字节重试」——
 * 一旦当前字节落不进续字节区间就立刻吐一个 U+FFFD，然后<b>把这个字节重新当首字节再走一遍</b>。
 * 实测差异（批次 V2a 的 golden 用例 {@code csv.readCsvSurrogateSequenceBecomesThreeReplacements}）：
 *
 * <table border="1">
 *   <caption>畸形字节的替换个数</caption>
 *   <tr><th>输入字节</th><th>Node / WHATWG</th><th>JDK {@code new String}</th></tr>
 *   <tr><td>{@code 61 FF 62 0A}</td><td>1 个 U+FFFD</td><td>1 个（相同）</td></tr>
 *   <tr><td>{@code E5 9F 0A}</td><td>1 个 U+FFFD</td><td>1 个（相同）</td></tr>
 *   <tr><td>{@code C0 AF 0A}</td><td>2 个 U+FFFD</td><td>2 个（相同）</td></tr>
 *   <tr><td>{@code ED A0 80 0A}</td><td><b>3 个</b> U+FFFD</td><td><b>1 个</b>（分叉）</td></tr>
 * </table>
 *
 * <p>第三行为什么差这么多：{@code ED} 的续字节上界是 {@code 9F}（挡住 UTF-16 代理区），
 * {@code A0} 落不进 [{@code 80}, {@code 9F}] ⇒ 吐一个 U+FFFD 并把 {@code A0} 退回重放；
 * {@code A0} 自己不是合法首字节 ⇒ 再吐一个；{@code 80} 是孤立续字节 ⇒ 第三个。
 * JDK 则把 {@code ED A0 80} 当成一个不可解码的三字节序列，一次吐完。
 *
 * <p>编码方向不需要对称实现：{@code bstrify} 的 {@code utf8write} 与 JDK 的
 * {@code getBytes(UTF_8)} 对<b>合法</b>文本产物一致，而畸形输入在解码阶段就已经变成 U+FFFD 了。
 */
public final class JsUtf8 {

    /** 续字节区间在解码过程中的当前下界（{@code E0}/{@code F0} 会抬高它，{@code ED}/{@code F4} 会压低它）。 */
    private static final int DEFAULT_LOWER = 0x80;

    /** 续字节区间的当前上界。 */
    private static final int DEFAULT_UPPER = 0xBF;

    private JsUtf8() {
    }

    /**
     * WHATWG「UTF-8 decode」：畸形字节一律替换成 U+FFFD，且不吞掉后面本来合法的字节。
     *
     * @param bytes UTF-8 字节；{@code null} 视作空数组
     * @return 解码后的文本
     */
    public static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(bytes.length);
        int codePoint = 0;
        int bytesSeen = 0;
        int bytesNeeded = 0;
        int lower = DEFAULT_LOWER;
        int upper = DEFAULT_UPPER;
        int index = 0;
        while (index < bytes.length) {
            int current = bytes[index] & 0xFF;
            if (bytesNeeded == 0) {
                if (current <= 0x7F) {
                    out.append((char) current);
                    index += 1;
                    continue;
                }
                if (current >= 0xC2 && current <= 0xDF) {
                    bytesNeeded = 1;
                    codePoint = current & 0x1F;
                } else if (current >= 0xE0 && current <= 0xEF) {
                    lower = current == 0xE0 ? 0xA0 : DEFAULT_LOWER;
                    upper = current == 0xED ? 0x9F : DEFAULT_UPPER;
                    bytesNeeded = 2;
                    codePoint = current & 0x0F;
                } else if (current >= 0xF0 && current <= 0xF4) {
                    lower = current == 0xF0 ? 0x90 : DEFAULT_LOWER;
                    upper = current == 0xF4 ? 0x8F : DEFAULT_UPPER;
                    bytesNeeded = 3;
                    codePoint = current & 0x07;
                } else {
                    // C0 / C1 / F5..FF：不是合法首字节。⚠ 这一支**不重放**当前字节——
                // WHATWG 只在「续字节落不进区间」时才把字节退回重放

                    out.append('\uFFFD');
                    index += 1;
                    continue;
                }
                index += 1;
                continue;
            }
            if (current < lower || current > upper) {
                codePoint = 0;
                bytesNeeded = 0;
                bytesSeen = 0;
                lower = DEFAULT_LOWER;
                upper = DEFAULT_UPPER;
                out.append('\uFFFD');
                continue;
            }
            lower = DEFAULT_LOWER;
            upper = DEFAULT_UPPER;
            codePoint = (codePoint << 6) | (current & 0x3F);
            bytesSeen += 1;
            index += 1;
            if (bytesSeen == bytesNeeded) {
                appendCodePoint(out, codePoint);
                bytesSeen = 0;
                bytesNeeded = 0;
                codePoint = 0;
            }
        }
        if (bytesNeeded != 0) {
            out.append('\uFFFD');
        }
        return out.toString();
    }

    /** astral 平面按 UTF-16 代理对写进 {@link StringBuilder}，与 JS 字符串的内部表示一致。 */
    private static void appendCodePoint(StringBuilder out, int codePoint) {
        if (codePoint <= 0xFFFF) {
            out.append((char) codePoint);
            return;
        }
        out.appendCodePoint(codePoint);
    }
}
