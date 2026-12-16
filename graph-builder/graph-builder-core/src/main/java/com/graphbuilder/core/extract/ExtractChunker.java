package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 长文分块 {@code chunkContent}，对应 {@code routes/org-graph.js:945}。
 *
 * <p>块长上限必须 ≤ {@code GraphExtractor._buildExtractionPrompt} 的单块读取上限（4000 字符），
 * 超限部分会被<b>静默截断</b>；默认 2400 留安全余量。三条切块规则按 Node 原样保留：
 * <ol>
 *   <li><b>段落边界优先</b>：空行分段，相邻段落用 {@code \n\n} 拼到接近 {@code maxLen}；</li>
 *   <li><b>表格 / 列表是原子单元</b>：{@code |} 开头的行与 {@code - * •} / {@code 1.} 开头的行
 *       各自聚成一段不拆，避免把一条数据行切成两半（行首的路径落在上一块、描述残段落在下一块，
 *       两侧都无法独立建关系）；</li>
 *   <li><b>超长段落硬切</b>：在 {@code [maxLen*0.5, maxLen]} 内找最近的句子边界
 *       （{@code 。.！？；;} 与换行），找不到再降级到逗号 / 顿号 / 空格；
 *       句子边界处切割时从边界继续（自然分界无需重叠），纯硬切时回退 {@code overlap} 步长保上下文。</li>
 * </ol>
 *
 * <p>{@code preferLineBreaks} 是<b>行边界优先</b>开关（CSV / 表格类内容用）：先于句子边界扫一遍
 * {@code \n}，让块边界对齐到行尾。
 *
 * <h2>为什么入参是 {@link JsonNode} 而不是原生类型</h2>
 * Node 的五个形参全部走 JS 的动态语义，golden 的 {@code stringMaxLen} / {@code floatMaxLen} /
 * {@code negativeOverlap} 三例专门钉住它们，任何一处「先转成 int」都会分叉：
 * <ul>
 *   <li>{@code maxLen || 2400} 是 <b>JS 真值判定</b>：{@code 0 / '' / null / NaN} 一律回落默认值，
 *       不是「0 就是 0」；</li>
 *   <li>{@code remaining[j]} 的 {@code j} 必须是<b>规范数组下标</b>才取到字符：{@code maxLen} 是
 *       {@code 40.7} 时游标恒为小数（{@code 40.7 → 39.7 → …}），一个字符都取不到，
 *       于是恒走「找不到边界 → 硬切 {@code maxLen}」这条降级路；</li>
 *   <li>{@code bestCut = j + 1}：{@code j} 是字符串时是<b>字符串拼接</b>（{@code '40' + 1 === '401'}），
 *       随后 {@code slice(0, '401')} 再按 {@code ToIntegerOrInfinity} 折回数字；</li>
 *   <li>{@code slice} 的两端都向零截断（{@code slice(0, 40.7)} 取 40 个字符），
 *       而 {@code prev.slice(-overlap)} 在 {@code overlap === 0} 时是 {@code slice(-0)} === {@code slice(0)}
 *       ——<b>整个 prev</b>，不是空串；{@code overlap < 0} 时是 {@code slice(|overlap|)}，从该下标到末尾；</li>
 *   <li>{@code blocks.length < maxBlocks} 按 double 比（{@code 3 < 3.2} 为真），
 *       末尾 {@code blocks.slice(0, maxBlocks)} 再截断兜底。</li>
 * </ul>
 * 因此内部一律以 {@code double} 做算术、以 {@link JsonNode} 保住「原本是字符串还是数字」这一位信息。
 *
 * <p>字符串下标与长度都是 <b>UTF-16 码元</b>（Java 的 {@code char} 与 JS 的 string index 同宽），
 * 于是代理对（emoji）会被从中间切开——Node 就是这个行为，golden 的 {@code unicodeAndSurrogate} 钉住。
 */
public final class ExtractChunker {

    /** Node: {@code maxLen = maxLen || 2400}。 */
    static final double DEFAULT_MAX_LEN = 2400d;
    /** Node: {@code overlap = overlap || 200}。 */
    static final double DEFAULT_OVERLAP = 200d;
    /** Node: {@code maxBlocks = maxBlocks || 10}。 */
    static final double DEFAULT_MAX_BLOCKS = 10d;

    /** 段落 / 块之间的连接符（Node 里写死 {@code '\n\n'}）。 */
    private static final String PARAGRAPH_JOIN = "\n\n";
    /** 表格 / 列表内部的行连接符。 */
    private static final String LINE_JOIN = "\n";

    /**
     * Node: {@code /^[-*•]|\d+[.)）]/}。<b>第二个分支没有 {@code ^} 锚</b>，
     * 所以「行内任何位置出现 {@code 数字 + . ) ）}」都会让整行被当成列表项——原样保留，
     * 用 {@link java.util.regex.Matcher#find()} 而不是 {@code matches()}。
     */
    private static final Pattern LIST_MARKER = Pattern.compile("^[-*\u2022]|\\d+[.)\uff09]");

    /** 句子边界字符集：{@code '。' '.' '！' '？' '；' ';' '\n'}（半角 {@code ! ?} <b>不</b>在内）。 */
    private static final Set<String> SENTENCE_BOUNDARIES =
            Set.of("\u3002", ".", "\uff01", "\uff1f", "\uff1b", ";", "\n");
    /** 降级边界字符集：{@code '，' ',' ' ' '、'}。 */
    private static final Set<String> SOFT_BOUNDARIES = Set.of("\uff0c", ",", " ", "\u3001");

    /** JS 的「规范数组下标」字符串：{@code 0} 或不含前导零的正整数。 */
    private static final Pattern CANONICAL_INDEX = Pattern.compile("^(?:0|[1-9][0-9]*)$");

    private ExtractChunker() {
    }

    /**
     * JS 保真版：五个入参都是原始 JS 值（{@code null} / {@code MissingNode} 表示 {@code undefined}）。
     *
     * @return 块列表；内容去空白后为空时返回空表（<b>不是</b>单块空串）
     */
    public static List<String> chunk(JsonNode content, JsonNode maxLen, JsonNode overlap,
                                     JsonNode maxBlocks, JsonNode preferLineBreaks) {
        return new Chunking(maxLen, overlap, maxBlocks, preferLineBreaks).run(text(content));
    }

    /**
     * 路由用的便捷重载（{@code routes/org-graph.js:2989} 的调用形态：
     * {@code chunkContent(content, 4000, 400, maxChunks, isTabular)}）。
     */
    public static List<String> chunk(String content, int maxLen, int overlap, int maxBlocks,
                                     boolean preferLineBreaks) {
        return chunk(content == null ? null : TextNode.valueOf(content),
                DoubleNode.valueOf(maxLen), DoubleNode.valueOf(overlap),
                DoubleNode.valueOf(maxBlocks), DoubleNode.valueOf(preferLineBreaks ? 1 : 0));
    }

    /** {@code String(content || '')}：假值一律先折成空串，再走 {@code String()}。 */
    private static String text(JsonNode content) {
        return JsonValues.jsString(JsonValues.truthy(content) ? content : TextNode.valueOf(""));
    }

    // ── JS 数值 / 下标 / slice 语义 ──

    /** {@code ToIntegerOrInfinity}：NaN → 0，±Infinity 原样，其余向零截断。 */
    static double toInteger(JsonNode value) {
        return toInteger(JsonValues.jsNumber(value));
    }

    /**
     * {@code ToIntegerOrInfinity} 的 double 版。<b>{@code slice} 的两端必须先过这里再做偏移运算</b>：
     * JS 是「先向零截断、再 {@code len + relativeStart}」，顺序颠倒会让 {@code slice(-5.9)}
     * 从「倒数第 5 个字符」变成「倒数第 6 个」（golden 的 {@code floatMaxLen} 专钉这一点）。
     */
    static double toInteger(double number) {
        if (Double.isNaN(number)) {
            return 0d;
        }
        if (Double.isInfinite(number)) {
            return number;
        }
        return number < 0 ? -Math.floor(-number) : Math.floor(number);
    }

    /** {@code String.prototype.slice(begin, end)}；{@code end} 传 {@link Double#POSITIVE_INFINITY} 表示省略。 */
    static String slice(String text, double begin, double end) {
        int length = text.length();
        int from = resolveIndex(toInteger(begin), length);
        int to = resolveIndex(toInteger(end), length);
        return to > from ? text.substring(from, to) : "";
    }

    private static int resolveIndex(double value, int length) {
        if (Double.isNaN(value)) {
            return 0;
        }
        if (value < 0) {
            double fromEnd = (double) length + value;
            return fromEnd <= 0d ? 0 : (int) Math.min(fromEnd, (double) length);
        }
        return value >= (double) length ? length : (int) value;
    }

    /** {@code Array.prototype.slice(begin, end)} 的块列表版（末尾的 {@code blocks.slice(0, maxBlocks)}）。 */
    private static List<String> sliceBlocks(List<String> blocks, double begin, double end) {
        int length = blocks.size();
        int from = resolveIndex(toInteger(begin), length);
        int to = resolveIndex(toInteger(end), length);
        return to > from ? new ArrayList<>(blocks.subList(from, to)) : new ArrayList<>();
    }

    /**
     * JS 的 {@code str[index]}：键先过 {@code ToPropertyKey}，只有「规范数组下标」才取到字符，
     * 其余（{@code 40.7} / {@code Infinity} / {@code '040'}）一律 {@code undefined}。
     */
    private static String charAtJs(String text, JsonNode index) {
        String key = JsonValues.jsString(index);
        if (key.length() > 9 || !CANONICAL_INDEX.matcher(key).matches()) {
            return null;
        }
        int at = Integer.parseInt(key);
        return at < text.length() ? String.valueOf(text.charAt(at)) : null;
    }

    /** {@code j + 1}：{@code j} 是字符串时做<b>字符串拼接</b>（{@code '40' + 1 === '401'}）。 */
    private static JsonNode increment(JsonNode cursor) {
        if (cursor.isTextual()) {
            return TextNode.valueOf(JsonValues.jsString(cursor) + "1");
        }
        return DoubleNode.valueOf(JsonValues.jsNumber(cursor) + 1d);
    }

    /** {@code j--}：一律走 {@code ToNumber}，于是字符串游标在第一次自减后就变成数字。 */
    private static JsonNode decrement(JsonNode cursor) {
        return DoubleNode.valueOf(JsonValues.jsNumber(cursor) - 1d);
    }

    /**
     * 一次分块的完整状态机（对应 Node 里 {@code chunkContent} 的三个闭包
     * {@code flush} / {@code pushHard} / {@code flushBuf}）。
     */
    private static final class Chunking {

        private final JsonNode maxLen;
        private final double numMaxLen;
        private final double numOverlap;
        private final JsonNode maxBlocks;
        private final double numMaxBlocks;
        private final boolean preferLineBreaks;

        private final List<String> blocks = new ArrayList<>();
        private String current = "";

        Chunking(JsonNode rawMaxLen, JsonNode rawOverlap, JsonNode rawMaxBlocks, JsonNode rawPreferLineBreaks) {
            this.maxLen = orDefault(rawMaxLen, DEFAULT_MAX_LEN);
            this.numMaxLen = JsonValues.jsNumber(this.maxLen);
            this.numOverlap = JsonValues.jsNumber(orDefault(rawOverlap, DEFAULT_OVERLAP));
            this.maxBlocks = orDefault(rawMaxBlocks, DEFAULT_MAX_BLOCKS);
            this.numMaxBlocks = JsonValues.jsNumber(this.maxBlocks);
            this.preferLineBreaks = JsonValues.truthy(rawPreferLineBreaks);
        }

        /** {@code value || fallback}。 */
        private static JsonNode orDefault(JsonNode value, double fallback) {
            return JsonValues.truthy(value) ? value : DoubleNode.valueOf(fallback);
        }

        List<String> run(String text) {
            if (JsonValues.jsTrim(text).isEmpty()) {
                return blocks;
            }
            List<String> paragraphs = splitParagraphs(text);
            if (paragraphs.isEmpty()) {
                // 整篇没有任何段落边界（例如全空白行被 trim 掉后只剩一份超长文本）：
                // 直接硬切并返回，**不**再走末尾的 slice(0, maxBlocks)——Node 就是这条 return
                pushHard(text);
                return blocks;
            }
            for (String paragraph : paragraphs) {
                if (blocks.size() >= numMaxBlocks) {
                    continue;
                }
                if (paragraph.length() > numMaxLen) {
                    flush();
                    pushHard(paragraph);
                    continue;
                }
                if (!current.isEmpty() && current.length() + paragraph.length() + 2 > numMaxLen) {
                    flush();
                    String previous = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
                    String tail = previous != null && previous.length() > numOverlap
                            ? slice(previous, -numOverlap, Double.POSITIVE_INFINITY)
                            : "";
                    current = !tail.isEmpty() && tail.length() + paragraph.length() + 2 <= numMaxLen
                            ? tail + PARAGRAPH_JOIN + paragraph
                            : paragraph;
                } else {
                    current = current.isEmpty() ? paragraph : current + PARAGRAPH_JOIN + paragraph;
                }
            }
            flush();
            List<String> capped = sliceBlocks(blocks, 0d, JsonValues.jsNumber(maxBlocks));
            blocks.clear();
            blocks.addAll(capped);
            return blocks;
        }

        /** {@code flush = () => { if (current.trim()) blocks.push(current.trim()); current = ''; }} */
        private void flush() {
            String trimmed = JsonValues.jsTrim(current);
            if (!trimmed.isEmpty()) {
                blocks.add(trimmed);
            }
            current = "";
        }

        /** 超长段落 / 表格硬切：行边界 → 句子边界 → 逗号降级 → 纯硬切 + overlap 回退。 */
        private void pushHard(String paragraph) {
            String remaining = paragraph;
            while (remaining.length() > numMaxLen && blocks.size() < numMaxBlocks) {
                double minCut = Math.floor(numMaxLen * 0.5);
                JsonNode bestCut = DoubleNode.valueOf(-1d);
                boolean foundBoundary = false;
                if (preferLineBreaks) {
                    JsonNode hit = scan(remaining, minCut, Set.of("\n"));
                    if (hit != null) {
                        bestCut = hit;
                        foundBoundary = true;
                    }
                }
                if (JsonValues.jsNumber(bestCut) < 0) {
                    JsonNode hit = scan(remaining, minCut, SENTENCE_BOUNDARIES);
                    if (hit != null) {
                        bestCut = hit;
                        foundBoundary = true;
                    } else {
                        hit = scan(remaining, minCut, SOFT_BOUNDARIES);
                        if (hit != null) {
                            bestCut = hit;
                            foundBoundary = true;
                        }
                    }
                }
                if (JsonValues.jsNumber(bestCut) < 0) {
                    bestCut = maxLen;
                }
                blocks.add(slice(remaining, 0d, JsonValues.jsNumber(bestCut)));
                double step = foundBoundary
                        ? JsonValues.jsNumber(bestCut)
                        : Math.max(1d, JsonValues.jsNumber(bestCut) - numOverlap);
                remaining = slice(remaining, step, Double.POSITIVE_INFINITY);
            }
            String trimmed = JsonValues.jsTrim(remaining);
            if (!trimmed.isEmpty() && blocks.size() < numMaxBlocks) {
                blocks.add(trimmed);
            }
        }

        /**
         * {@code for (j = maxLen; j >= minCut; j--)} 找最近（下标最大）的边界字符，
         * 命中时返回 {@code j + 1}（保住「{@code j} 是字符串时做拼接」这一位），否则 {@code null}。
         */
        private JsonNode scan(String remaining, double minCut, Set<String> boundaries) {
            JsonNode cursor = maxLen;
            while (JsonValues.jsNumber(cursor) >= minCut) {
                String character = charAtJs(remaining, cursor);
                if (character != null && boundaries.contains(character)) {
                    return increment(cursor);
                }
                cursor = decrement(cursor);
            }
            return null;
        }

        /**
         * 段落分割：空行分段；{@code |} 开头的表格行与列表行各自聚成一个 buffer 不拆；
         * 从表格 / 列表切回普通文本时先 flush，避免两种形态被拼进同一段。
         */
        private static List<String> splitParagraphs(String text) {
            List<String> paragraphs = new ArrayList<>();
            ParagraphBuffer buffer = new ParagraphBuffer(paragraphs);
            for (String line : text.split("\n", -1)) {
                String trimmed = JsonValues.jsTrim(line);
                if (!trimmed.isEmpty() && trimmed.charAt(0) == '|') {
                    buffer.flushUnlessIn(buffer.inTable);
                    buffer.inTable = true;
                    buffer.inList = false;
                    buffer.append(line);
                    continue;
                }
                if (LIST_MARKER.matcher(trimmed).find()) {
                    buffer.flushUnlessIn(buffer.inList);
                    buffer.inList = true;
                    buffer.inTable = false;
                    buffer.append(line);
                    continue;
                }
                if (trimmed.isEmpty()) {
                    buffer.flush();
                    buffer.inTable = false;
                    buffer.inList = false;
                    continue;
                }
                if (buffer.inTable || buffer.inList) {
                    buffer.flush();
                    buffer.inTable = false;
                    buffer.inList = false;
                }
                buffer.append(line);
            }
            buffer.flush();
            return paragraphs;
        }
    }

    /**
     * {@code chunkContent} 里的 {@code buffer} / {@code inTable} / {@code inList} 三个可变局部量。
     *
     * <p>Node 的 {@code flushBuf} 语义是「非空白才推段落，但<b>总是</b>清空 buffer」；
     * 而表格 / 列表分支的调用条件是 {@code !inTable && buffer.trim()}——<b>已经</b>在同类块里时
     * 连清空都不做，于是同类行会一直往同一个 buffer 里堆。{@link #flushUnlessIn} 复刻的就是这个区别。
     */
    private static final class ParagraphBuffer {

        private final List<String> paragraphs;
        private final StringBuilder text = new StringBuilder();
        private boolean inTable;
        private boolean inList;

        ParagraphBuffer(List<String> paragraphs) {
            this.paragraphs = paragraphs;
        }

        /** {@code buffer = buffer ? buffer + '\n' + line : line}（JS 的真值判定 = 非空串）。 */
        void append(String line) {
            if (text.length() > 0) {
                text.append(LINE_JOIN);
            }
            text.append(line);
        }

        void flush() {
            String trimmed = JsonValues.jsTrim(text.toString());
            if (!trimmed.isEmpty()) {
                paragraphs.add(trimmed);
            }
            text.setLength(0);
        }

        /** {@code if (!already && buffer.trim()) flushBuf()}。 */
        void flushUnlessIn(boolean already) {
            if (!already && !JsonValues.jsTrim(text.toString()).isEmpty()) {
                flush();
            }
        }
    }
}
