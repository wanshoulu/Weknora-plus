package com.graphbuilder.core.json;

import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JS 动态类型语义的等价实现：{@code Boolean(v)} / {@code String(v)} / {@code parseInt(s, 10) || d}。
 *
 * <p>这三条是查询参数与响应形状的地基：{@code limit=0} 要回到默认值、缺失的 {@code type}
 * 要落成键 {@code "undefined"}、{@code String(null)} 要得到 {@code "null"}。任何一处放宽都会让
 * Java 与 Node 的响应逐字节分叉，因此单独钉死。
 */
@DisplayName("JsonValues：JS 真值 / 字符串化 / parseInt 语义")
class JsonValuesTest {

    @Test
    @DisplayName("parseIntOr：NaN 与 0 都落到 fallback（limit=0 因此回到 50 而不是取 0 条）")
    void parseIntOrFallsBackOnNaNAndZero() {
        assertThat(JsonValues.parseIntOr(null, 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("abc", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("0", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("0x10", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("50", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("-5", 0)).isEqualTo(-5);
    }

    @Test
    @DisplayName("parseIntOr：读到第一个非 ASCII 数字即停（2px → 2、1e3 → 1、阿拉伯数字不认）")
    void parseIntOrStopsAtFirstNonDigit() {
        assertThat(JsonValues.parseIntOr("2px", 0)).isEqualTo(2);
        assertThat(JsonValues.parseIntOr("1e3", 0)).isEqualTo(1);
        assertThat(JsonValues.parseIntOr("  12  ", 0)).isEqualTo(12);
        assertThat(JsonValues.parseIntOr("\u00a0 7", 0)).isEqualTo(7);
        assertThat(JsonValues.parseIntOr("+7", 0)).isEqualTo(7);
        // Character.isDigit 会认这些字符，JS 的 parseInt(radix 10) 只认 ASCII 0-9
        assertThat(JsonValues.parseIntOr("١٢", 9)).isEqualTo(9);
    }

    @Test
    @DisplayName("parseIntOr：溢出按 JS 的 ±Infinity 收敛到 int 边界")
    void parseIntOrClampsOverflow() {
        assertThat(JsonValues.parseIntOr("99999999999999999999", 0)).isEqualTo(Integer.MAX_VALUE);
        assertThat(JsonValues.parseIntOr("-99999999999999999999", 0)).isEqualTo(Integer.MIN_VALUE);
        assertThat(JsonValues.parseIntOr("9223372036854775807", 0)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    @DisplayName("truthy：null/undefined/''/0/NaN/false 为假，空数组与空对象为真")
    void truthyMatchesJsBoolean() {
        assertThat(JsonValues.truthy(null)).isFalse();
        assertThat(JsonValues.truthy(MissingNode.getInstance())).isFalse();
        assertThat(JsonValues.truthy(NullNode.getInstance())).isFalse();
        assertThat(JsonValues.truthy(Json.mapper().getNodeFactory().textNode(""))).isFalse();
        assertThat(JsonValues.truthy(IntNode.valueOf(0))).isFalse();
        assertThat(JsonValues.truthy(DoubleNode.valueOf(Double.NaN))).isFalse();
        assertThat(JsonValues.truthy(Json.mapper().getNodeFactory().booleanNode(false))).isFalse();

        assertThat(JsonValues.truthy(Json.mapper().getNodeFactory().textNode("a"))).isTrue();
        assertThat(JsonValues.truthy(IntNode.valueOf(-1))).isTrue();
        assertThat(JsonValues.truthy(Json.mapper().getNodeFactory().booleanNode(true))).isTrue();
        assertThat(JsonValues.truthy(Json.arr())).isTrue();
        assertThat(JsonValues.truthy(Json.obj())).isTrue();
    }

    @Test
    @DisplayName("jsString：对象属性键的隐式转换（缺失 type 落成键 \"undefined\"，与 Node 的 typeCounts 一致）")
    void jsStringCoercesLikeJs() {
        assertThat(JsonValues.jsString(null)).isEqualTo("undefined");
        assertThat(JsonValues.jsString(MissingNode.getInstance())).isEqualTo("undefined");
        assertThat(JsonValues.jsString(NullNode.getInstance())).isEqualTo("null");
        assertThat(JsonValues.jsString(IntNode.valueOf(5))).isEqualTo("5");
        // JS 的 number 不分整浮：String(1.0) === "1"，String(12.50) === "12.5"
        assertThat(JsonValues.jsString(DoubleNode.valueOf(1.0))).isEqualTo("1");
        assertThat(JsonValues.jsString(DoubleNode.valueOf(12.5))).isEqualTo("12.5");
        assertThat(JsonValues.jsString(DoubleNode.valueOf(Double.NaN))).isEqualTo("NaN");
        assertThat(JsonValues.jsString(DoubleNode.valueOf(Double.POSITIVE_INFINITY))).isEqualTo("Infinity");
        assertThat(JsonValues.jsString(Json.mapper().getNodeFactory().booleanNode(true))).isEqualTo("true");
        assertThat(JsonValues.jsString(Json.obj())).isEqualTo("[object Object]");
    }

    @Test
    @DisplayName("jsString：数组走 join 语义（逗号分隔，null 元素输出空串）")
    void jsStringJoinsArrays() {
        var factory = Json.mapper().getNodeFactory();
        assertThat(JsonValues.jsString(Json.read("[\"数组\",\"属性\"]"))).isEqualTo("数组,属性");
        assertThat(JsonValues.jsString(Json.read("[1,[2,3],{\"a\":1}]"))).isEqualTo("1,2,3,[object Object]");
        assertThat(JsonValues.jsString(Json.read("[]"))).isEqualTo("");
        assertThat(JsonValues.jsString(Json.read("[\"a\",null,\"b\"]"))).isEqualTo("a,,b");
        assertThat(JsonValues.jsString(factory.textNode("原文"))).isEqualTo("原文");
    }

    @Test
    @DisplayName("jsNumber：Number() 的空值口径（null→0、undefined→NaN、[]→0、''→0）")
    void jsNumberCoercesLikeJs() {
        assertThat(JsonValues.jsNumber(null)).isNaN();
        assertThat(JsonValues.jsNumber(MissingNode.getInstance())).isNaN();
        assertThat(JsonValues.jsNumber(NullNode.getInstance())).isZero();
        assertThat(JsonValues.jsNumber(IntNode.valueOf(7))).isEqualTo(7d);
        assertThat(JsonValues.jsNumber(DoubleNode.valueOf(1.5))).isEqualTo(1.5d);
        assertThat(JsonValues.jsNumber(Json.mapper().getNodeFactory().booleanNode(true))).isEqualTo(1d);
        assertThat(JsonValues.jsNumber(Json.mapper().getNodeFactory().booleanNode(false))).isZero();

        var factory = Json.mapper().getNodeFactory();
        assertThat(JsonValues.jsNumber(factory.textNode("12"))).isEqualTo(12d);
        assertThat(JsonValues.jsNumber(factory.textNode(" 1e3 "))).isEqualTo(1000d);
        assertThat(JsonValues.jsNumber(factory.textNode(""))).isZero();
        assertThat(JsonValues.jsNumber(factory.textNode("0x10"))).isEqualTo(16d);
        assertThat(JsonValues.jsNumber(factory.textNode("-0o17"))).isEqualTo(-15d);
        assertThat(JsonValues.jsNumber(factory.textNode("Infinity"))).isInfinite();
        // JS 里这些都是 NaN：尾随垃圾、Java 专属后缀、多元素数组、对象
        assertThat(JsonValues.jsNumber(factory.textNode("12px"))).isNaN();
        assertThat(JsonValues.jsNumber(factory.textNode("1d"))).isNaN();
        assertThat(JsonValues.jsNumber(factory.textNode("1,2"))).isNaN();
        assertThat(JsonValues.jsNumber(Json.obj())).isNaN();
        // 数组先走 String()：[] → "" → 0，[3] → "3" → 3，[1,2] → "1,2" → NaN
        assertThat(JsonValues.jsNumber(Json.read("[]"))).isZero();
        assertThat(JsonValues.jsNumber(Json.read("[3]"))).isEqualTo(3d);
        assertThat(JsonValues.jsNumber(Json.read("[1,2]"))).isNaN();
    }

    @Test
    @DisplayName("isJsInteger：Number.isInteger 的等价判定（NaN / ±Infinity 一律 false）")
    void isJsIntegerMatchesNumberIsInteger() {
        assertThat(JsonValues.isJsInteger(4d)).isTrue();
        assertThat(JsonValues.isJsInteger(-0d)).isTrue();
        assertThat(JsonValues.isJsInteger(4.0d)).isTrue();
        assertThat(JsonValues.isJsInteger(1e300)).isTrue();
        assertThat(JsonValues.isJsInteger(4.5)).isFalse();
        assertThat(JsonValues.isJsInteger(Double.NaN)).isFalse();
        assertThat(JsonValues.isJsInteger(Double.POSITIVE_INFINITY)).isFalse();
    }

    @Test
    @DisplayName("trimmed / text：走 JS 的 trim 字符集（NBSP / LS / BOM / U+3000 剥掉，C0 控制符与 U+200B 不剥）")
    void trimmedUsesJsTrimCharacterSet() {
        var factory = Json.mapper().getNodeFactory();

        assertThat(JsonValues.trimmed(factory.textNode("\u00a0x\u2028"))).isEqualTo("x");
        assertThat(JsonValues.trimmed(factory.textNode("\ufeffx\u3000"))).isEqualTo("x");
        assertThat(JsonValues.trimmed(factory.textNode("\u000bx\u000c"))).isEqualTo("x");
        // C0 控制符不在 JS 的空白集里，而 String.trim() 会剥掉 ⇒ 这两条正是要把差异拉开
        assertThat(JsonValues.trimmed(factory.textNode("\u0001x\u001f"))).isEqualTo("\u0001x\u001f");
        // U+200B 零宽空格两侧都不剥
        assertThat(JsonValues.trimmed(factory.textNode("\u200bx\u200b"))).isEqualTo("\u200bx\u200b");
        assertThat(JsonValues.trimmed(NullNode.getInstance())).isEmpty();
        assertThat(JsonValues.trimmedField(Json.obj().put("k", "  v  "), "k")).isEqualTo("v");

        assertThat(JsonValues.text(factory.textNode("\u00a0"))).as("NBSP 剥完是空串 ⇒ 假值").isFalse();
        assertThat(JsonValues.text(factory.textNode("\u0001"))).as("C0 控制符不剥 ⇒ 真值").isTrue();
    }

    @Test
    @DisplayName("U+001C–U+001F 不是 JS 空白：parseInt 与 Number 都落回 NaN（Character.isWhitespace 会算错）")
    void controlSeparatorsAreNotJsWhitespace() {
        var factory = Json.mapper().getNodeFactory();

        assertThat(JsonValues.parseIntOr("\u001c12", 50)).isEqualTo(50);
        assertThat(JsonValues.parseIntOr("\u00a012", 50)).as("NBSP 是 JS 空白 ⇒ 照常解析").isEqualTo(12);
        assertThat(JsonValues.jsNumber(factory.textNode("\u001c12"))).isNaN();
        assertThat(JsonValues.jsNumber(factory.textNode("\u001c"))).isNaN();
        assertThat(JsonValues.jsNumber(factory.textNode("\u00a012"))).isEqualTo(12d);
    }
}
