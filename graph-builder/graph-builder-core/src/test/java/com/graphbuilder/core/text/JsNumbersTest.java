package com.graphbuilder.core.text;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JsNumbers} 与 V8 的对拍：{@code parity/nums.js} 在 Node 侧实跑产出的
 * {@code parity/jsnums-golden.tsv}（{@code kind \t value [\t param] \t expected}，3264 行）逐行比对。
 *
 * <p>做成<b>一个</b>用例收集全部差异再断言，而不是 3264 个参数化用例：这份 golden 的作用是
 * 「移植是否忠实」的一次性验收，失败时需要看到的是差异清单（哪几个方法、哪些值分叉），
 * 而不是 3264 行 surefire 噪音。方法级别的语义另在下面的显式用例里逐条钉住。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.9。
 */
class JsNumbersTest {

    private static final String RESOURCE = "/parity/jsnums-golden.tsv";

    @Test
    void matchesNodeGoldenForEveryRow() {
        List<String> mismatches = new ArrayList<>();
        int checked = 0;
        for (String line : golden()) {
            String[] columns = line.split("\t", -1);
            String kind = columns[0];
            checked += 1;
            String actual = switch (kind) {
                case "toString" -> JsNumbers.toString(parse(columns[1]));
                case "round" -> JsNumbers.toString(JsNumbers.round(parse(columns[1])));
                case "floor" -> JsNumbers.toString(JsNumbers.floor(parse(columns[1])));
                case "int32" -> Integer.toString(JsNumbers.toInt32(parse(columns[1])));
                case "toFixed" -> JsNumbers.toFixed(parse(columns[1]), Integer.parseInt(columns[2]));
                case "toPrecision" -> JsNumbers.toPrecision(parse(columns[1]), Integer.parseInt(columns[2]));
                case "toExponential" -> JsNumbers.toExponential(parse(columns[1]), Integer.parseInt(columns[2]));
                default -> throw new AssertionError("golden 里出现未知的 kind: " + kind);
            };
            String expected = columns[columns.length - 1];
            if (!expected.equals(actual)) {
                mismatches.add(kind + "(" + String.join(",", slice(columns, 1, columns.length - 1))
                        + ") expected <" + expected + "> but was <" + actual + ">");
            }
        }
        assertThat(checked).as("golden 行数应覆盖全部 3264 组").isEqualTo(3264);
        assertThat(mismatches)
                .as("与 Node 的 %d/%d 处数字语义分叉（前 40 条）", mismatches.size(), checked)
                .isEmpty();
    }

    // ── toString：最短往返 + 指数阈值 ──

    @ParameterizedTest
    @ValueSource(strings = {"0=0", "1e21=1e+21", "1e-7=1e-7", "1e-6=0.000001",
            "1234.5678=1234.5678", "12345678901=12345678901"})
    void toStringFollowsEcmaThresholds(String pair) {
        String[] halves = pair.split("=");
        assertThat(JsNumbers.toString(parse(halves[0]))).isEqualTo(halves[1]);
    }

    @Test
    void toStringOfNegativeZeroDropsTheSign() {
        assertThat(JsNumbers.toString(-0.0d)).isEqualTo("0");
    }

    @Test
    void toStringPicksTheShortestRoundTrippingDigits() {
        // JDK 17 的 Double.toString 对 1e23 会给 "1.0E23"（多一位），JS 是 "1e+23"
        assertThat(JsNumbers.toString(1e23)).isEqualTo("1e+23");
        assertThat(JsNumbers.toString(0.3333333333333333d)).isEqualTo("0.3333333333333333");
    }

    // ── toFixed：二进制精确值 + HALF_UP（远离零） ──

    @Test
    void toFixedRoundsTheBinaryValueNotTheDecimalLiteral() {
        assertThat(JsNumbers.toFixed(0.145d, 2)).isEqualTo("0.14");
        assertThat(JsNumbers.toFixed(2.675d, 2)).isEqualTo("2.67");
        assertThat(JsNumbers.toFixed(0.125d, 2)).isEqualTo("0.13");
        assertThat(JsNumbers.toFixed(-0.125d, 2)).isEqualTo("-0.13");
        assertThat(JsNumbers.toFixed(-2.5d, 0)).isEqualTo("-3");
    }

    @Test
    void toFixedKeepsNegativeZeroResultSignedAndFallsBackToStringBeyond1e21() {
        assertThat(JsNumbers.toFixed(-0.001d, 2)).isEqualTo("-0.00");
        assertThat(JsNumbers.toFixed(-0.0d, 2)).isEqualTo("0.00");
        assertThat(JsNumbers.toFixed(1e21, 2)).isEqualTo("1e+21");
        assertThat(JsNumbers.toFixed(-1e21, 2)).isEqualTo("-1e+21");
    }

    // ── toPrecision：三条分界（e ≤ −6 / e > p） ──

    @Test
    void toPrecisionSwitchesToExponentialOnBothBoundaries() {
        assertThat(JsNumbers.toPrecision(1e-6, 2)).isEqualTo("0.0000010");
        assertThat(JsNumbers.toPrecision(1e-7, 2)).isEqualTo("1.0e-7");
        assertThat(JsNumbers.toPrecision(1234d, 3)).isEqualTo("1.23e+3");
        assertThat(JsNumbers.toPrecision(123d, 5)).isEqualTo("123.00");
        assertThat(JsNumbers.toPrecision(1e21, 25)).isEqualTo("1000000000000000000000.000");
        assertThat(JsNumbers.toPrecision(1e21, 21)).isEqualTo("1.00000000000000000000e+21");
        assertThat(JsNumbers.toPrecision(0.0d, 1)).isEqualTo("0");
        assertThat(JsNumbers.toPrecision(-0.0d, 3)).isEqualTo("0.00");
    }

    // ── toExponential / round / ToInt32 ──

    @Test
    void toExponentialWritesTheExponentWithoutZeroPadding() {
        assertThat(JsNumbers.toExponential(1e-7, 5)).isEqualTo("1.00000e-7");
        assertThat(JsNumbers.toExponential(123.456d, 2)).isEqualTo("1.23e+2");
        assertThat(JsNumbers.toExponential(0.0d, 2)).isEqualTo("0.00e+0");
        assertThat(JsNumbers.toExponential(1e21, 0)).isEqualTo("1e+21");
    }

    @Test
    void roundIsFloorOfPlusHalfWithoutLongClamping() {
        assertThat(JsNumbers.round(2.5d)).isEqualTo(3d);
        assertThat(JsNumbers.round(-2.5d)).isEqualTo(-2d);
        assertThat(JsNumbers.round(1e21)).isEqualTo(1e21);
        assertThat(JsNumbers.round(Double.POSITIVE_INFINITY)).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(Double.isNaN(JsNumbers.round(Double.NaN))).isTrue();
    }

    @Test
    void toInt32WrapsInsteadOfClamping() {
        assertThat(JsNumbers.toInt32(1e21)).isEqualTo(-559939584);
        assertThat(JsNumbers.toInt32(-1e21)).isEqualTo(559939584);
        assertThat(JsNumbers.toInt32(2147483647.9d)).isEqualTo(2147483647);
        assertThat(JsNumbers.toInt32(-4294967297d)).isEqualTo(-1);
        assertThat(JsNumbers.toInt32(1e308)).isZero();
        assertThat(JsNumbers.toInt32(Double.NaN)).isZero();
        assertThat(JsNumbers.toInt32(Double.POSITIVE_INFINITY)).isZero();
    }

    @Test
    void toFixedNumberStillRoundsToANumberForRatioCallers() {
        assertThat(JsNumbers.toFixedNumber(0.145d, 2)).isEqualTo(0.14d);
        assertThat(Double.isNaN(JsNumbers.toFixedNumber(Double.NaN, 2))).isTrue();
    }

    // ── golden 装载 ──

    private static List<String> golden() {
        try (InputStream stream = JsNumbersTest.class.getResourceAsStream(RESOURCE)) {
            assertThat(stream)
                    .as("%s 应由 parity/nums.js 生成并提交到 test resources", RESOURCE)
                    .isNotNull();
            String body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>();
            for (String line : body.split("\n")) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
            return lines;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** JS 的 {@code String(v)} 是最短往返表示，可以直接 {@code parseDouble} 还原（含 {@code -0}）。 */
    private static double parse(String text) {
        return Double.parseDouble(text);
    }

    private static String[] slice(String[] columns, int from, int to) {
        String[] out = new String[to - from];
        System.arraycopy(columns, from, out, 0, to - from);
        return out;
    }
}
