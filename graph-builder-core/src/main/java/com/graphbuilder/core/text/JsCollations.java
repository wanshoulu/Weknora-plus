package com.graphbuilder.core.text;

import java.text.Collator;
import java.util.Comparator;
import java.util.Locale;

/**
 * JS {@code String#localeCompare} 的 Java 等价实现。
 *
 * <p>为什么不能直接用 {@code String#compareTo}：{@code compareTo} 是 UTF-16 码位序，
 * {@code localeCompare} 走 ICU/CLDR 语言排序，两者在两类数据上必然分叉——
 * <ul>
 *   <li><b>大小写混排</b>：{@code "ROOT:x".localeCompare("leaf:y") === 1}（按字母 l &lt; r），
 *       而 {@code compareTo} 是 {@code -1}（大写 82 &lt; 小写 108）。图谱节点 id 恰好是
 *       {@code ROOT:/DOMAIN:/CATEGORY:/LEAF:} 前缀 + 小写十六进制哈希，两种口径**顺序不同**；</li>
 *   <li><b>中文</b>：{@code localeCompare(x, 'zh-CN')} 按拼音排序，{@code compareTo} 按码位
 *       （近似 Unicode 笔画/部首区块序）。模板名、资产名都是中文，直接影响列表展示顺序。
 *       更隐蔽的是 ICU 的 zh 排序把 <b>Latin 重排到汉字之后</b>（{@code '开户'.localeCompare('Account','zh-CN') === -1}），
 *       而 JDK 随 CLDR 提供的 zh {@link Collator} 沿用 root 的「Latin 在汉字前」，
 *       直接用会让 {@code Account} 这类英文名插到中文模板名前面——见 {@link #compareChinese}。</li>
 * </ul>
 *
 * <p>排序一旦分叉，最严重的后果不是「列表顺序变了」，而是**摘要变了**：
 * {@code GraphProjector.semanticDigest} 先按 id 排序再 sha256，与 Node 侧算出的值不一致
 * 就会让增量扫描的缓存永久失效、并触发部署侧的「假全量变更」。
 *
 * <p>Node 侧的四处 {@code localeCompare} 与本类的对应关系：
 * <table border="1">
 *   <caption>localeCompare 对照</caption>
 *   <tr><th>Node</th><th>Java</th></tr>
 *   <tr><td>{@code graph-projector.js} 按 {@code id} 排序</td><td>{@link #byRoot()}</td></tr>
 *   <tr><td>{@code org-graph.js} 模板库按 {@code name} 排序（显式 {@code 'zh-CN'}）</td><td>{@link #byChinese()}</td></tr>
 *   <tr><td>{@code quality-scan.js} 按 {@code ruleId} / {@code id} 排序</td>
 *       <td>纯 ASCII 且同前缀，{@code compareTo} 与 {@code localeCompare} 同序，无需换</td></tr>
 *   <tr><td>{@code review-store.js} 按 {@code updatedAt} 倒序</td>
 *       <td>同格式 ISO 时间戳，首个差异位必是数字，两种口径同序，无需换</td></tr>
 * </table>
 *
 * <p>{@link Collator} 不是线程安全的，因此按线程缓存。中文排序数据由 CLDR 提供：
 * JDK 9+ 默认随 {@code java.base} 加载；若宿主用 {@code --limit-modules} 排除了
 * {@code jdk.localedata}，{@link #byChinese()} 会退化到与 {@link #byRoot()} 相近的顺序，
 * 此时中文模板名列表顺序可能与 Node 版不同（功能不受影响）。
 */
public final class JsCollations {

    private static final Locale CHINESE = Locale.forLanguageTag("zh-CN");

    private static final ThreadLocal<Collator> ROOT =
            ThreadLocal.withInitial(() -> Collator.getInstance(Locale.ROOT));
    private static final ThreadLocal<Collator> CHINESE_COLLATOR =
            ThreadLocal.withInitial(() -> Collator.getInstance(CHINESE));

    private JsCollations() {
    }

    /** JS: {@code left.localeCompare(right)}（ICU root：大小写不敏感优先，数字在字母前）。 */
    public static int compare(String left, String right) {
        return ROOT.get().compare(left, right);
    }

    /**
     * JS: {@code left.localeCompare(right, 'zh-CN')}——中文按拼音，且 <b>Latin 排在汉字之后</b>。
     *
     * <p>ICU 的 zh 排序在 root 序基础上把脚本档位重排成三档（实测）：
     * <pre>
     * 标点/数字/空白/符号（0） &lt; 汉字（1，档内按拼音） &lt; 字母 Latin/Greek/Cyrillic/全角（2）
     * </pre>
     * JDK 随 CLDR 提供的 zh {@link Collator} 中间那档是对的（拼音），但档位仍是 root 序
     * （Latin 在汉字之前），直接用会让 {@code Account} 这类英文名插到中文模板名前面。
     *
     * <p>这里按<b>首个码位</b>的档位分档，同档内完全交给 {@link Collator}——不能改成逐码位比较档位序列，
     * 那样会让 {@code 开a} 因为第二位是 Latin 就被推到 {@code 意图图谱} 之后，
     * 而 ICU 是按一级权重（拼音）在第一位就分出 {@code kāi < yì} 的。
     *
     * <p>已知残差：JDK 与 ICU 的多音字主读不同（实测 {@code 曾} ICU=céng / JDK=zēng，
     * {@code 长} ICU=zhǎng / JDK=cháng），以及生僻字（{@code 龥}）与全角 Latin 的细序。
     * 这属于 JDK CLDR 数据本身的差异，只能靠自带拼音表消除，不在移植范围内；
     * 影响面是模板名列表里**首字为多音字**的相对位置，功能不受影响。
     */
    public static int compareChinese(String left, String right) {
        int byScript = Integer.compare(scriptRank(firstCodePoint(left)), scriptRank(firstCodePoint(right)));
        return byScript != 0 ? byScript : CHINESE_COLLATOR.get().compare(left, right);
    }

    private static int firstCodePoint(String value) {
        return value.isEmpty() ? -1 : value.codePointAt(0);
    }

    /** 汉字 1；其它字母（Latin/Greek/Cyrillic/全角字母…）2；标点、数字、空白、符号与空串 0。 */
    private static int scriptRank(int codePoint) {
        if (codePoint < 0) {
            return 0;
        }
        if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
            return 1;
        }
        return Character.isLetter(codePoint) ? 2 : 0;
    }

    public static Comparator<String> byRoot() {
        return JsCollations::compare;
    }

    public static Comparator<String> byChinese() {
        return JsCollations::compareChinese;
    }
}
