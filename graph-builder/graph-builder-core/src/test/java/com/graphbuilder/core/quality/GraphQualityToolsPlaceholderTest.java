package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.quality.QualityToolsGolden.props;
import static com.graphbuilder.core.quality.QualityToolsGolden.value;

/**
 * {@code isPlaceholderValue} 的真值表对拍：35 个场景全部取自 {@code parity/dump-qualitytools.js} A 段，
 * golden 由 Node 版 {@code tools/graph-quality-tools.js} 实跑产出。
 *
 * <p>这张表决定「哪些值会被 LLM 填充覆盖」，所以两类误判都致命：
 * <ul>
 *   <li>把 {@code 0} / {@code false} 判成占位符 → 合法业务值被模型改写；</li>
 *   <li>把 {@code 待补充了} 这种「包含占位词」的串判成占位符 → 真实内容被清空。
 *       判定是 {@code trim + toLowerCase} 后的<b>全等</b>，不是子串包含。</li>
 * </ul>
 *
 * <p>后 6 例钉的是<b>空白口径</b>：JS 的 {@code String.prototype.trim()} 认 U+00A0 / U+3000 /
 * U+FEFF，Java 的 {@code String.trim()} 不认，直接用后者会让「值是一个不换行空格」在两侧
 * 一边判占位、一边判有值（台账 #148）。U+200B 零宽空格两侧都<b>不</b>算空白。
 */
@DisplayName("占位符判定：nullish / 空白 / 占位词全等 / 数组 / 数字布尔对象")
class GraphQualityToolsPlaceholderTest {

    private static final String SECTION = "placeholder";

    private static void matches(String name, JsonNode input) {
        QualityToolsGolden.assertSegment(SECTION, name,
                QualityToolsGolden.booleanSegment(GraphQualityTools.isPlaceholderValue(input)));
    }

    @AfterAll
    static void guardSection() {
        QualityToolsGolden.assertSectionSize(SECTION);
        QualityToolsGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("nullish 与空串：undefined / null / 空串 / 纯空白都算占位")
    void nullishAndBlank() {
        matches("undefinedValue", null);
        matches("nullValue", NullNode.getInstance());
        matches("emptyString", value(""));
        matches("blankString", value("   "));
    }

    @Test
    @DisplayName("五个占位词：大小写不敏感、允许首尾空白，但必须全等")
    void placeholderTokens() {
        matches("tokenDaibuChong", value("待补充"));
        matches("tokenDaibuChongPadded", value("  待补充  "));
        matches("tokenDaiding", value("待定"));
        matches("tokenTodoLower", value("todo"));
        matches("tokenTodoUpper", value("TODO"));
        matches("tokenTodoMixed", value("ToDo"));
        matches("tokenTbdMixed", value("TbD"));
        matches("tokenZhanwei", value("占位"));
        matches("tokenZhanweiUpper", value("占位 "));
    }

    @Test
    @DisplayName("不是占位：包含占位词的长串 / 前缀串 / 英文句子")
    void notPlaceholderText() {
        matches("tokenSubstring", value("待补充了"));
        matches("tokenPrefixed", value("请待补充"));
        matches("tokenEnglishSentence", value("todo: fill me"));
    }

    @Test
    @DisplayName("数字与布尔一律非占位：0 / -0 / false 都是合法业务值")
    void numbersAndBooleans() {
        matches("zero", value(0));
        matches("one", value(1));
        matches("negativeZero", DoubleNode.valueOf(-0.0d));
        matches("falseValue", value(false));
        matches("trueValue", value(true));
        matches("nanValue", DoubleNode.valueOf(Double.NaN));
        matches("infinityValue", DoubleNode.valueOf(Double.POSITIVE_INFINITY));
    }

    @Test
    @DisplayName("数组只看长度、对象一律非占位：[] 是占位而 {} 不是")
    void arraysAndObjects() {
        matches("emptyArray", QualityToolsGolden.array());
        matches("singleItemArray", QualityToolsGolden.array(""));
        matches("nonEmptyArray", QualityToolsGolden.array("a"));
        matches("emptyObject", props());
        matches("plainObject", props("a", 1));
        matches("arrayLikeObject", props("0", "a", "length", 1));
    }

    @Test
    @DisplayName("空白口径：JS 的 trim() 认 U+00A0 / U+3000 / U+FEFF，但不认 U+200B")
    void javaWideWhitespace() {
        matches("nbspOnly", value("\u00a0"));
        matches("ideographicSpaceOnly", value("\u3000"));
        matches("bomOnly", value("\ufeff"));
        matches("tokenWrappedInNbsp", value("\u00a0todo\u00a0"));
        matches("tokenWrappedInIdeographicSpace", value("\u3000待定\u3000"));
        matches("zeroWidthSpaceOnly", value("\u200b"));
    }
}
