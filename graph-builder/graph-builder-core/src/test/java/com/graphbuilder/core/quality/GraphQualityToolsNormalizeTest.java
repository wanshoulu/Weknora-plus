package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.quality.QualityToolsGolden.value;

/**
 * {@code normalizeNodeName} 对拍：60 个场景全部取自 {@code parity/dump-qualitytools.js} B 段。
 *
 * <p>这是「确定性实体消解」的判定键，归一化差一个字符就会让两个本该合并的节点各留一份
 * （或反过来把不该合的合掉）。四条规则的执行顺序也是契约：
 * 全角折半 → 空白折叠 → trim → 剥尾部软标点 → trim → 小写。
 *
 * <p>尾标点集合<b>刻意不含闭合括号</b>：于是 {@code （新版）！} 折半剥尾后是 {@code (新版)}，
 * 与 {@code （新版）} 落到同一个键上；而 {@code 张三(新版)} 与 {@code 张三} 是<b>两个</b>实体。
 *
 * <p>与 {@link QualityScan#normalizeTerm} 不是一回事：那个把标点<b>全部</b>删掉，
 * 于是 {@code 张。三} 会变成 {@code 张三}；本类只剥尾部，{@code 张。三} 原样保留。
 */
@DisplayName("名称归一：全角折半 / 尾标点剥离 / 空白折叠 / 小写化")
class GraphQualityToolsNormalizeTest {

    private static final String SECTION = "normalize";

    private static void matchesText(String name, String raw) {
        QualityToolsGolden.assertSegment(SECTION, name,
                Json.quote(GraphQualityTools.normalizeNodeName(raw)));
    }

    private static void matchesNode(String name, JsonNode raw) {
        QualityToolsGolden.assertSegment(SECTION, name,
                Json.quote(GraphQualityTools.normalizeNodeName(raw)));
    }

    @AfterAll
    static void guardSection() {
        QualityToolsGolden.assertSectionSize(SECTION);
        QualityToolsGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("非字符串入参：走 String(raw == null ? '' : raw)，null/undefined 得空串")
    void nonStringInputs() {
        matchesNode("nullValue", NullNode.getInstance());
        matchesNode("undefinedValue", null);
        matchesText("emptyString", "");
        matchesNode("number", value(123));
        matchesNode("floatNumber", DoubleNode.valueOf(1.5d));
        matchesNode("booleanTrue", value(true));
    }

    @Test
    @DisplayName("大小写与全角：ASCII 折小写，U+FF01–U+FF5E 整体减 0xFEE0")
    void caseAndFullwidthFolding() {
        matchesText("plainChinese", "张三");
        matchesText("asciiUpper", "ABC");
        matchesText("asciiMixed", "AbC");
        matchesText("fullwidthAlpha", "ＡＢＣ");
        matchesText("fullwidthDigits", "１２３");
        matchesText("fullwidthParen", "（新版）");
        matchesText("fullwidthParenTrailingBang", "（新版）！");
        matchesText("fullwidthHyphenTrailing", "ＡＢＣ－");
        matchesText("mixedFullwidthAndPunct", "  ＡＢＣ－１２３。  ");
    }

    @Test
    @DisplayName("空白：U+3000 先转空格，连续空白折叠成一个，首尾 trim")
    void whitespaceCollapse() {
        matchesText("ideographicSpace", "张\u3000三");
        matchesText("ideographicSpaceOnly", "\u3000");
        matchesText("innerSpacesCollapsed", "张    三");
        matchesText("leadingTrailingSpaces", "  张三  ");
        matchesText("tabAndNewline", "\t张三\n");
    }

    @Test
    @DisplayName("尾标点逐个剥离：中英文句号/逗号/分号/冒号/叹问号/波浪号/下划线/连字符/间隔号")
    void trailingPunctuation() {
        matchesText("trailingPeriodCn", "张三。");
        matchesText("trailingPeriodFull", "张三．");
        matchesText("trailingPeriodAscii", "张三.");
        matchesText("trailingDun", "张三、");
        matchesText("trailingCommaCn", "张三，");
        matchesText("trailingCommaAscii", "张三,");
        matchesText("trailingSemiCn", "张三；");
        matchesText("trailingSemiAscii", "张三;");
        matchesText("trailingColonCn", "张三：");
        matchesText("trailingColonAscii", "张三:");
        matchesText("trailingBangCn", "张三！");
        matchesText("trailingBangAscii", "张三!");
        matchesText("trailingQuestionCn", "张三？");
        matchesText("trailingQuestionAscii", "张三?");
        matchesText("trailingTildeCn", "张三～");
        matchesText("trailingTildeAscii", "张三~");
        matchesText("trailingUnderscore", "张三_");
        matchesText("trailingHyphen", "张三-");
        matchesText("trailingMiddleDot", "张三·");
        matchesText("trailingBullet", "张三•");
        matchesText("trailingMixedRun", "张三。！_ \t");
    }

    @Test
    @DisplayName("剥完就是空串：纯标点归一到空，于是这类节点不参与消解")
    void punctuationOnly() {
        matchesText("onlyPunctuation", "。");
        matchesText("onlyPunctuationAscii", "...");
    }

    @Test
    @DisplayName("内部与首部标点保留、闭合括号不算尾标点")
    void punctuationKept() {
        matchesText("innerPunctuationKept", "张。三");
        matchesText("leadingPunctuationKept", "。张三");
        matchesText("closingParenKept", "张三(新版)");
        matchesText("dashInsideName", "a-b");
    }

    @Test
    @DisplayName("代理对与非空白零宽字符：emoji 原样保留，'0' 归一后仍是真值串")
    void surrogatesAndFalsyLooking() {
        matchesText("emoji", "张三😀");
        matchesText("emojiOnly", "😀");
        matchesText("zeroWidthName", "0");
        matchesText("longName", "a".repeat(300));
    }

    @Test
    @DisplayName("JS 宽空白集：U+00A0 / U+2009 / U+2028 / U+FEFF 都折叠或 trim，U+200B 不算空白")
    void javaWideWhitespace() {
        matchesText("nbspInner", "张\u00a0三");
        matchesText("nbspTrailing", "张三\u00a0");
        matchesText("nbspLeading", "\u00a0张三");
        matchesText("bomLeading", "\ufeff张三");
        matchesText("thinSpaceInner", "张\u2009三");
        matchesText("lineSeparatorInner", "张\u2028三");
        matchesText("ideographicSpaceTrailingPunct", "张三。\u3000");
        matchesText("zeroWidthSpaceInner", "张\u200b三");
        matchesText("zeroWidthSpaceTrailing", "张三\u200b");
    }
}
