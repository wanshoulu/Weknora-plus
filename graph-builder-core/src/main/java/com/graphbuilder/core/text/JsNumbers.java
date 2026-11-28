package com.graphbuilder.core.text;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * JS 数字语义的等价实现：{@code Number.prototype.toString/toFixed/toPrecision/toExponential}、
 * {@code Math.round}、以及 {@code |0}（ToInt32）。
 *
 * <p>为什么必须自己写而不能直接用 JDK 的对应物：
 *
 * <ul>
 *   <li><b>{@code Double.toString} 在 JDK 17 上不保证最短表示</b>（Ryu 风格的最短往返算法到
 *       JDK 19 才落地），而 JS 的 {@code Number::toString} 恰恰定义为「最短能往返的十进制」。
 *       {@code SheetJsFormat} 的 General 列直接依赖它，多一位小数就是可观测的契约分叉。</li>
 *   <li><b>{@code (int) double} 是饱和截断，不是 ToInt32。</b>JS 的 {@code v|0} 对超范围值
 *       按 2^32 取模回绕（{@code 1e21|0 === -559939584}），Java 的窄化转换会钳到
 *       {@code Integer.MAX_VALUE}。SSF 用 {@code (v|0) === v} 判整数，钳位会让判定整体失效。</li>
 *   <li><b>{@code Math.round} 溢出时钳到 long。</b>Java 版返回 {@code Long.MAX_VALUE}，
 *       JS 版原样返回 {@code 1e21}。</li>
 *   <li><b>舍入基于二进制精确值，不是最短十进制表示。</b>{@code (0.145).toFixed(2)} 在 V8 里是
 *       {@code "0.14"}——因为 {@code 0.145} 的实际值是 {@code 0.14499999999999999...}。
 *       Java 侧若用 {@code BigDecimal.valueOf(0.145)}（等价于 {@code new BigDecimal("0.145")}）
 *       会得到 {@code 0.15}，与 Node 分叉。必须用 {@code new BigDecimal(double)} 取精确值。</li>
 *   <li><b>平局一律远离零</b>（ECMA 的措辞是「取较大的 n」，而 n 作用于 {@code |x|}）：
 *       {@code (0.125).toFixed(2)} 是 {@code "0.13"}、{@code (-0.125).toFixed(2)} 是 {@code "-0.13"}，
 *       即 {@code RoundingMode.HALF_UP} 而不是 {@code HALF_EVEN}。</li>
 * </ul>
 *
 * <p>这些方法的结果会直接进响应体（比率、评分）或进 xlsx 单元格的显示值，
 * 差一位就是「同一份数据在 Node 版与 Java 版之间产生 diff」。
 */
public final class JsNumbers {

    /** ToInt32 的模数与半值。 */
    private static final BigInteger TWO_32 = BigInteger.ONE.shiftLeft(32);
    private static final long TWO_31 = 2147483648L;

    /** 双精度的最短往返表示最多 17 位有效数字。 */
    private static final int SHORTEST_MAX_DIGITS = 17;

    private JsNumbers() {
    }

    /**
     * 对应 {@code Number(value.toFixed(digits))}。
     *
     * <p>非有限值原样返回：JS 的 {@code NaN.toFixed(3)} 是字符串 {@code "NaN"}，
     * {@code Number("NaN")} 又是 {@code NaN}，绕一圈等于没变；序列化时
     * {@code Json.numberText} 会按 {@code JSON.stringify} 的口径写成 {@code null}。
     */
    public static double toFixedNumber(double value, int digits) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return value;
        }
        return new BigDecimal(value).setScale(digits, RoundingMode.HALF_UP).doubleValue();
    }

    // ── ECMA Number::toString ──

    /**
     * 对应 {@code String(value)} / {@code value.toString(10)}。
     *
     * <p>算法照 ECMA-262 的 {@code Number::toString}：先求「最短能往返的十进制」
     * {@code s × 10^(n−k)}（{@code k} 为 {@code s} 的长度且尽可能小），再按 {@code k}/{@code n}
     * 的四种区间决定定点还是指数写法。指数阈值是 {@code n > 21} 或 {@code n ≤ −6}，
     * 所以 {@code String(0.000001)} 是 {@code "0.000001"} 而 {@code String(1e-7)} 是 {@code "1e-7"}。
     *
     * <p>{@code -0} 输出 {@code "0"}（无负号），与 JS 一致。
     */
    public static String toString(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Double.POSITIVE_INFINITY) {
            return "Infinity";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Infinity";
        }
        if (value == 0.0d) {
            return "0";
        }
        Decimal decimal = shortest(Math.abs(value));
        return (value < 0 ? "-" : "") + plain(decimal.digits, decimal.n);
    }

    /**
     * 按 ECMA 的五分支拼出无符号十进制串。
     *
     * @param digits 最短往返有效数字（无前导/尾随零，长度 {@code k ≥ 1}）
     * @param n      小数点位置：值等于 {@code digits × 10^(n−k)}
     */
    private static String plain(String digits, int n) {
        int k = digits.length();
        if (k <= n && n <= 21) {
            return digits + zeros(n - k);
        }
        if (n >= 1 && n <= 21) {
            return digits.substring(0, n) + "." + digits.substring(n);
        }
        if (n > -6 && n <= 0) {
            return "0." + zeros(-n) + digits;
        }
        if (k == 1) {
            return digits + "e" + signedExponent(n - 1);
        }
        return digits.charAt(0) + "." + digits.substring(1) + "e" + signedExponent(n - 1);
    }

    /**
     * 求最短往返十进制表示。
     *
     * <p>做法是从 1 位有效数字开始逐位加宽，用 {@code %.<d-1>e} 取「精确值 + HALF_UP」的
     * d 位十进制，直到它能 {@code parseDouble} 回原值为止——这个 d 就是 ECMA 要求的最小 k。
     * 之所以不用 {@code Double.toString} 起步：JDK 17 的实现可能给出多于最短的位数，
     * 直接采信就会与 Node 分叉。
     */
    private static Decimal shortest(double abs) {
        for (int digits = 1; digits <= SHORTEST_MAX_DIGITS; digits += 1) {
            Rounded candidate = roundSignificant(abs, digits);
            if (reconstruct(candidate) == abs) {
                return new Decimal(candidate.digits(), candidate.e());
            }
        }
        throw new IllegalStateException("no round-trip decimal representation for " + abs);
    }

    // ── Number.prototype.toFixed ──

    /**
     * 对应 {@code value.toFixed(digits)}，返回<b>字符串</b>（不是 {@link #toFixedNumber}）。
     *
     * <p>{@code |value| ≥ 1e21} 时 ECMA 直接退回 {@code ToString(x)}，所以
     * {@code (1e21).toFixed(2)} 是 {@code "1e+21"} 而不是 23 位定点串。
     * 负号按「先取绝对值再四舍五入、最后补符号」处理，于是 {@code (-0.001).toFixed(2)}
     * 是 {@code "-0.00"}——{@code BigDecimal} 没有负零，必须自己带符号。
     */
    public static String toFixed(double value, int digits) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Double.POSITIVE_INFINITY) {
            return "Infinity";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Infinity";
        }
        String sign = value < 0 ? "-" : "";
        double abs = Math.abs(value);
        if (abs >= 1e21) {
            return sign + toString(abs);
        }
        return sign + new BigDecimal(abs).setScale(digits, RoundingMode.HALF_UP).toPlainString();
    }

    // ── Number.prototype.toPrecision ──

    /**
     * 对应 {@code value.toPrecision(precision)}。
     *
     * <p>定点/指数的分界有三条（{@code e} 是十进制指数，值等于 {@code 0.digits × 10^e}）：
     * {@code e ≤ −6}、{@code e > precision}，其余走定点。第二条容易被忽略但确实存在：
     * {@code (1234).toPrecision(3)} 是 {@code "1.23e+3"}，而 {@code (123).toPrecision(5)}
     * 是 {@code "123.00"}。上限不是 21——{@code (1e21).toPrecision(25)} 会输出 25 位定点串。
     */
    public static String toPrecision(double value, int precision) {
        if (precision < 1 || precision > 100) {
            throw new IllegalArgumentException("toPrecision() argument must be between 1 and 100");
        }
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Double.POSITIVE_INFINITY) {
            return "Infinity";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Infinity";
        }
        String sign = value < 0 ? "-" : "";
        double abs = Math.abs(value);
        if (abs == 0.0d) {
            return sign + (precision == 1 ? "0" : "0." + zeros(precision - 1));
        }
        Rounded rounded = roundSignificant(abs, precision);
        String digits = rounded.digits();
        int e = rounded.e();
        if (e <= -6 || e > precision) {
            String body = precision == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            return sign + body + "e" + signedExponent(e - 1);
        }
        if (e <= 0) {
            return sign + "0." + zeros(-e) + digits;
        }
        if (e < precision) {
            return sign + digits.substring(0, e) + "." + digits.substring(e);
        }
        return sign + digits + zeros(e - precision);
    }

    // ── Number.prototype.toExponential ──

    /**
     * 对应 {@code value.toExponential(digits)}。
     *
     * <p>指数部分只保留必要位数：JDK 的 {@code %.2e} 会写 {@code e-07}，JS 写 {@code e-7}，
     * 所以取到指数后重新拼。尾数位数与舍入口径（精确值 + HALF_UP）恰好与 JDK 一致，可直接沿用。
     */
    public static String toExponential(double value, int digits) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Double.POSITIVE_INFINITY) {
            return "Infinity";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Infinity";
        }
        String sign = value < 0 ? "-" : "";
        double abs = Math.abs(value);
        if (abs == 0.0d) {
            return sign + (digits == 0 ? "0" : "0." + zeros(digits)) + "e+0";
        }
        Rounded rounded = roundSignificant(abs, digits + 1);
        String body = rounded.digits();
        String mantissa = digits == 0 ? body : body.charAt(0) + "." + body.substring(1);
        return sign + mantissa + "e" + signedExponent(rounded.e() - 1);
    }

    // ── Math.round / Math.floor / ToInt32 ──

    /**
     * 对应 {@code Math.round(value)}，即 {@code floor(x + 0.5)}。
     *
     * <p>三处与 Java 的 {@code Math.round} 不同：返回 {@code double} 而不是 {@code long}
     * （{@code Math.round(1e21)} 是 {@code 1e21}，Java 会钳到 {@code Long.MAX_VALUE}）；
     * 结果为 0 且入参为负时返回 {@code -0}（{@code Math.round(-0.5) === -0}，字符串化后不可见，
     * 保留只是为了 {@code Object.is} 级别的严格）；以及<b>整数入参原样返回</b>。
     *
     * <p>最后一条不是冗余优化：ECMA 要求「已是整数则返回自身」，而 {@code floor(x + 0.5)} 在
     * {@code x + 0.5} 不可精确表示时会跑偏——{@code Math.round(9007199254740991)}（2^53−1）
     * 按 {@code x + 0.5} 算是 {@code 9007199254740992}，V8 给的是 {@code 9007199254740991}。
     */
    public static double round(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || Math.floor(value) == value) {
            return value;
        }
        double result = Math.floor(value + 0.5d);
        return result == 0.0d && value < 0 ? -0.0d : result;
    }

    /** 对应 {@code Math.floor(value)}：语义与 JDK 一致，单独留一个入口便于对拍。 */
    public static double floor(double value) {
        return Math.floor(value);
    }

    /**
     * 对应 {@code value | 0}（ECMA ToInt32）。
     *
     * <p>{@code NaN}/±{@code Infinity} → 0；否则向零截断后按 2^32 取模、再映射到
     * {@code [−2^31, 2^31)}。超范围值是<b>回绕</b>不是钳位，这一点 SSF 的
     * {@code (v|0) === v} 整数判定与 {@code write_num} 的分派都依赖。
     *
     * <p>截断后的整数可能远超 {@code long}（{@code 1e308} 就是），所以走 {@code BigInteger}；
     * 落在 int 范围内的常见情形走快速路径，避免为每个单元格造大数对象。
     */
    public static int toInt32(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value == 0.0d) {
            return 0;
        }
        if (value > -2147483649.0d && value < 2147483648.0d) {
            return (int) value;
        }
        long modulo = new BigDecimal(value).toBigInteger().mod(TWO_32).longValue();
        return (int) (modulo >= TWO_31 ? modulo - 2 * TWO_31 : modulo);
    }

    // ── 内部工具 ──

    /**
     * 按<b>二进制精确值</b>把 {@code abs} 舍入到 {@code digits} 位有效数字。
     *
     * <p>不能用 {@code String.format("%.<n>e", abs)}：JDK 的浮点格式化基于最短十进制表示而非
     * {@code double} 的精确值，于是 {@code 0.145} 被当成字面量 {@code 0.145} 舍入成 {@code 0.15}，
     * 而 V8 的 {@code (0.145).toPrecision(2)} 是 {@code "0.14"}（精确值是 {@code 0.14499999...}）。
     * {@code new BigDecimal(double)} 取到的才是精确值。
     *
     * <p>{@code MathContext} 在有效位数<b>够用</b>时会原样返回（{@code round(1.5, 5)} 精度仍是 2），
     * 所以这里补尾随零到恰好 {@code digits} 位，并同步抬高标度——ECMA 要求输出恒为
     * {@code precision} 位有效数字（{@code (1.5).toPrecision(5)} 是 {@code "1.5000"}）。
     *
     * @return {@code digits} 与十进制指数 {@code e}，满足 {@code abs ≈ digits × 10^(e − digits.length())}
     */
    private static Rounded roundSignificant(double abs, int digits) {
        BigDecimal rounded = new BigDecimal(abs).round(new MathContext(digits, RoundingMode.HALF_UP));
        String body = rounded.unscaledValue().abs().toString();
        int scale = rounded.scale();
        while (body.length() < digits) {
            body = body + "0";
            scale += 1;
        }
        return new Rounded(body, body.length() - scale);
    }

    /** 把 {@link #roundSignificant} 的结果还原成 {@code double}，用于最短表示的往返校验。 */
    private static double reconstruct(Rounded rounded) {
        return Double.parseDouble(rounded.digits() + "e" + (rounded.e() - rounded.digits().length()));
    }

    private static String signedExponent(int value) {
        return value < 0 ? "-" + (-value) : "+" + value;
    }

    /** {@code '0'.repeat(count)} 的等价物（{@code count ≤ 0} 时返回空串）。 */
    static String zeros(int count) {
        return count <= 0 ? "" : "0".repeat(count);
    }

    /** 最短往返表示：值等于 {@code digits × 10^(n − digits.length())}。 */
    private record Decimal(String digits, int n) {
    }

    /** 定长有效数字表示：值等于 {@code digits × 10^(e − digits.length())}，{@code digits.length()} 恒为请求位数。 */
    private record Rounded(String digits, int e) {
    }
}
