package com.graphbuilder.core.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.NumericNode;
import com.graphbuilder.core.text.JsNumbers;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * 以 <b>JS 字面量</b>写出的浮点节点：{@code 1e21} → {@code 1e+21}、{@code 1e-7} → {@code 1e-7}、
 * {@code 0.1+0.2} → {@code 0.30000000000000004}。
 *
 * <p>为什么不能直接用 Jackson 的 {@code DoubleNode}：{@code DoubleNode} 写出的是
 * {@code Double.toString}，于是 {@code 1e21} 变成 {@code 1.0E21}、{@code 1e-7} 变成 {@code 1.0E-7}、
 * {@code -0.0} 变成 {@code -0.0}——三处都不是合法 JSON 之外的差别，而是<b>与 Node 产物逐字节不同</b>。
 * {@code Json.putNumber} 只能救「整值不带小数点」那一种（它退回 {@code Double.toString} 的量级与
 * {@code DoubleNode} 一样），所以凡是<b>原始数值要原样进 JSON</b> 的地方都得用本节点。
 *
 * <p>第一个真实用户是批次 V2b 的 {@code readWorkbook}：SheetJS 在 {@code raw} 默认 {@code true} 时
 * 把 xlsx 单元格的数值<b>原样</b>塞进 AOA，于是工作簿里写着的 {@code 1e21} 会以 {@code 1e+21}
 * 出现在 {@code JSON.stringify} 的产物里（台账 #222 的同一条口径，只是这次要的是节点而不是字符串）。
 * 之后 V3a 的数值面（余弦分数、分位数、直方图）也走这里。
 *
 * <p>⚠ 不表示 {@code NaN} / {@code ±Infinity}：{@code JSON.stringify} 把它们写成 {@code null}，
 * 所以 {@link Json#jsNumber(double)} 对非有限值直接返回 {@code NullNode}，本类只装有限值。
 *
 * @see Json#jsNumber(double)
 * @see Json#numberText(com.fasterxml.jackson.databind.JsonNode)
 */
public final class JsNumberNode extends NumericNode {

    private static final long serialVersionUID = 1L;

    private final double value;

    private JsNumberNode(double value) {
        this.value = value;
    }

    /** 造一个节点。整值（{@code |v| < 9e15}）请走 {@link Json#jsNumber(double)}，那边会给 {@code LongNode}。 */
    public static JsNumberNode valueOf(double value) {
        return new JsNumberNode(value);
    }

    /** JS 的字面量写法，也就是本节点在 JSON 里的样子。 */
    public String jsText() {
        return JsNumbers.toString(value);
    }

    @Override
    public void serialize(JsonGenerator generator, SerializerProvider provider) throws IOException {
        // writeNumber(double) 会走 Double.toString ⇒ 必须写原始文本
        generator.writeRawValue(jsText());
    }

    @Override
    public String asText() {
        return jsText();
    }

    @Override
    public JsonToken asToken() {
        return JsonToken.VALUE_NUMBER_FLOAT;
    }

    @Override
    public JsonParser.NumberType numberType() {
        return JsonParser.NumberType.DOUBLE;
    }

    @Override
    public Number numberValue() {
        return value;
    }

    @Override
    public short shortValue() {
        return (short) value;
    }

    @Override
    public int intValue() {
        return (int) value;
    }

    @Override
    public long longValue() {
        return (long) value;
    }

    @Override
    public float floatValue() {
        return (float) value;
    }

    @Override
    public double doubleValue() {
        return value;
    }

    @Override
    public BigDecimal decimalValue() {
        return BigDecimal.valueOf(value);
    }

    @Override
    public BigInteger bigIntegerValue() {
        return BigDecimal.valueOf(value).toBigInteger();
    }

    @Override
    public boolean canConvertToInt() {
        return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
    }

    @Override
    public boolean canConvertToLong() {
        return value >= Long.MIN_VALUE && value <= Long.MAX_VALUE;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof JsNumberNode that)) {
            return false;
        }
        return Double.compare(value, that.value) == 0;
    }

    @Override
    public int hashCode() {
        long bits = Double.doubleToLongBits(value);
        return (int) (bits ^ (bits >>> 32));
    }
}
