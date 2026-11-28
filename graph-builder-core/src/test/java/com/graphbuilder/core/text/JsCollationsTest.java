package com.graphbuilder.core.text;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code localeCompare} 语义对拍。期望值全部由 Node 侧实测产出：
 * <pre>
 * node -e 'console.log([...ids].sort((a,b)=>a.localeCompare(b)))'
 * </pre>
 *
 * <p>本类是「排序口径」的看门狗：真实图谱的节点 id 同时存在大写前缀
 * （{@code ROOT:/DOMAIN:/CATEGORY:/LEAF:}）与小写前缀（{@code n-leaf}、{@code root.yk1fl5}），
 * 码位序与 ICU 字母序**不一致**（实测 380 个真实 id 中有 6 个位置错位）。
 * 排序错 → {@code GraphProjector.semanticDigest} 错 → 增量扫描缓存永久失效 + 部署误判全量。
 *
 * <p>zh-CN 部分用一份 65 条语料（真实模板名形态 + 多音字 + 生僻字 + 全角/其它脚本 + 纯标点）
 * 与 Node 的 {@code Intl.Collator('zh-CN')} 做过 2080 组两两比对：
 * 裸 JDK zh {@code Collator} 一致率 64.86%，加上 {@link JsCollations#compareChinese} 的
 * 脚本档位重排后 93.75%，且**跨档比较零分歧**。残余 6.25% 全部落在同一档内部，
 * 是 JDK 随 CLDR 提供的排序数据与 ICU 的差异，不带拼音表无法消除：
 * <ul>
 *   <li>多音字主读不同：{@code 曾} ICU=céng / JDK=zēng，{@code 长} ICU=zhǎng / JDK=cháng；</li>
 *   <li>生僻字：{@code 龥}（ICU 按 yù 排在「余额查询」附近，JDK 落到扩展区末尾）；</li>
 *   <li>纯标点/数字串之间的相对序，以及全角 Latin、带音标 Latin 的细序。</li>
 * </ul>
 * 因此下面的断言只钉**跨档关系**与**已验证一致的整表排序**，不钉同档内的多音字顺序。
 */
class JsCollationsTest {

    /** 取自 {@code data/graphs/} 的真实节点 id 形态。 */
    private static final List<String> REAL_NODE_IDS = List.of(
            "ROOT:6934105ad5", "n-leaf", "LEAF:b1b16491e4", "root.yk1fl5", "CATEGORY:8a91c656d3");

    @Test
    @DisplayName("root 排序：与 localeCompare 一致，大小写字母按字母序而非码位序")
    void rootCollationMatchesLocaleCompare() {
        List<String> sorted = sortedBy(JsCollations.byRoot());
        assertThat(sorted).containsExactly(
                "CATEGORY:8a91c656d3", "LEAF:b1b16491e4", "n-leaf", "ROOT:6934105ad5", "root.yk1fl5");
    }

    @Test
    @DisplayName("码位序会给出不同结果 —— 说明本对拍用例确实有约束力")
    void codePointOrderDiffers() {
        List<String> codePoint = new ArrayList<>(REAL_NODE_IDS);
        codePoint.sort(Comparator.naturalOrder());

        assertThat(codePoint).containsExactly(
                "CATEGORY:8a91c656d3", "LEAF:b1b16491e4", "ROOT:6934105ad5", "n-leaf", "root.yk1fl5");
        assertThat(codePoint).isNotEqualTo(sortedBy(JsCollations.byRoot()));
    }

    @Test
    @DisplayName("同前缀大小写一致时两种口径同序（finding id / ruleId 属于此类，无需换排序器）")
    void asciiSameShapeIsStableAcrossBothOrders() {
        List<String> findingIds = List.of("qf-9a1c0f3e7b2d4a61", "qf-0b2d4a619a1c0f3e", "qf-4a610b2d9a1c0f3e");
        assertThat(findingIds.stream().sorted(JsCollations.byRoot()).toList())
                .isEqualTo(findingIds.stream().sorted().toList())
                .containsExactly("qf-0b2d4a619a1c0f3e", "qf-4a610b2d9a1c0f3e", "qf-9a1c0f3e7b2d4a61");

        List<String> ruleIds = List.of("R02", "G01", "R01", "G02");
        assertThat(ruleIds.stream().sorted(JsCollations.byRoot()).toList())
                .isEqualTo(ruleIds.stream().sorted().toList())
                .containsExactly("G01", "G02", "R01", "R02");
    }

    @Test
    @DisplayName("zh-CN 排序：中文按拼音，Latin 排在汉字之后（模板库列表顺序）")
    void chineseCollationSortsByPinyin() {
        List<String> input = List.of("转账", "Account", "余额查询", "开户", "账单", "演示模板");
        List<String> names = new ArrayList<>(input);
        names.sort(JsCollations.byChinese());

        // node -e '["转账","Account","余额查询","开户","账单","演示模板"].sort((a,b)=>a.localeCompare(b,"zh-CN"))'
        assertThat(names).containsExactly("开户", "演示模板", "余额查询", "账单", "转账", "Account");
        // 码位序是 [Account, 余额查询, 开户, 演示模板, 账单, 转账]，与拼音序完全不同
        assertThat(names).isNotEqualTo(input.stream().sorted().toList());
    }

    @Test
    @DisplayName("zh-CN 排序：真实模板名形态（汉字 + 版本号 + 全角括号）与 Node 整表一致")
    void chineseCollationMatchesNodeOnTemplateNames() {
        List<String> names = new ArrayList<>(List.of(
                "意图图谱模板 V4.1（功能节点×场景）", "Account", "客户图谱模板", "zulu", "演示", "123", "开户"));
        names.sort(JsCollations.byChinese());

        // node -e '[...].sort(new Intl.Collator("zh-CN").compare)'
        assertThat(names).containsExactly("123", "开户", "客户图谱模板", "演示",
                "意图图谱模板 V4.1（功能节点×场景）", "Account", "zulu");

        List<String> mixed = new ArrayList<>(List.of(
                "开a", "意图图谱模板", "a开", "开A户", "客户图谱模板"));
        mixed.sort(JsCollations.byChinese());
        assertThat(mixed).containsExactly("开a", "开A户", "客户图谱模板", "意图图谱模板", "a开");
    }

    @Test
    @DisplayName("zh-CN 脚本档位：标点/数字 < 汉字 < 字母；档位只看首码位，串内 Latin 不外推")
    void chineseCollationReordersScriptsLikeIcu() {
        // 档位边界（ICU 把 Latin 重排到汉字之后，JDK 的 CLDR 表没有这次重排）
        assertThat(JsCollations.compareChinese("9", "开户")).isNegative();
        assertThat(JsCollations.compareChinese("，开户", "开户")).isNegative();
        assertThat(JsCollations.compareChinese("Account", "1月")).isPositive();
        assertThat(JsCollations.compareChinese("开户", "Account")).isNegative();

        // 档位只由首码位决定：开a 仍按 kāi 参与汉字档比较，不会因为第二位是 Latin 就被推到 yì 之后
        assertThat(JsCollations.compareChinese("开a", "意图图谱模板")).isNegative();
        // 反过来 a开 首位是 Latin，整串落到字母档
        assertThat(JsCollations.compareChinese("a开", "开a")).isPositive();

        // 同档内的常规细序
        assertThat(JsCollations.compareChinese("开户", "开户行")).isNegative();
        assertThat(JsCollations.compareChinese("开a", "开a户")).isNegative();
        assertThat(JsCollations.compareChinese("开A户", "开a户")).isPositive();
    }

    @Test
    @DisplayName("compare 与 Comparator 口径一致，可安全用于 sort / TreeSet")
    void compareAgreesWithComparator() {
        assertThat(JsCollations.compare("LEAF:b1b16491e4", "n-leaf")).isNegative();
        assertThat(JsCollations.compare("n-leaf", "LEAF:b1b16491e4")).isPositive();
        assertThat(JsCollations.compare("ROOT:6934105ad5", "ROOT:6934105ad5")).isZero();
        assertThat(JsCollations.compareChinese("开户", "余额查询")).isNegative();
    }

    private List<String> sortedBy(Comparator<String> comparator) {
        List<String> sorted = new ArrayList<>(REAL_NODE_IDS);
        sorted.sort(comparator);
        return sorted;
    }
}
