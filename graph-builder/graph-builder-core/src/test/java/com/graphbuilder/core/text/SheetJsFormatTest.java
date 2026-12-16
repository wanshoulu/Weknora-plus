package com.graphbuilder.core.text;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SheetJsFormat}（SheetJS SSF 移植）与 Node 侧 {@code XLSX.SSF.format} 的对拍：
 * {@code parity/ssf.js} 实跑产出的 {@code parity/ssf-golden.tsv}
 * （{@code kind \t key \t value \t expected}，9295 行 = 86 种格式串 × 55 个值 + 83 个内建 fmtid × 55 个值）逐行比对。
 *
 * <p>{@code kind} 两值分别对应 {@code SSF_format} 的两条入口：{@code str} 走格式串、
 * {@code id} 走内建 id（会经过 {@code table_fmt → SSFImplicit → "General"} 的解析链）。
 * 两条都要覆盖，因为 xlsx 读取器实际用的是 id 路径，而 id 路径多一层查表。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.9。
 */
class SheetJsFormatTest {

    private static final String RESOURCE = "/parity/ssf-golden.tsv";
    private static final int GOLDEN_ROWS = 9295;

    @Test
    void matchesNodeGoldenForEveryRow() {
        List<String> mismatches = new ArrayList<>();
        int checked = 0;
        for (String line : golden()) {
            String[] columns = line.split("\t", -1);
            checked += 1;
            String kind = columns[0];
            String key = columns[1];
            double value = Double.parseDouble(columns[2]);
            String expected = columns[3];
            String actual = kind.equals("str")
                    ? SheetJsFormat.format(key, value, false)
                    : SheetJsFormat.format(Integer.parseInt(key), value, false);
            if (!expected.equals(actual)) {
                mismatches.add(kind + " |" + key + "| " + columns[2]
                        + " expected <" + expected + "> but was <" + actual + ">");
            }
        }
        assertThat(checked).as("golden 行数应覆盖全部 %d 组", GOLDEN_ROWS).isEqualTo(GOLDEN_ROWS);
        assertThat(mismatches)
                .as("与 Node SSF 的 %d/%d 处分叉（前若干条）", mismatches.size(), checked)
                .isEmpty();
    }

    // ── 关键分歧点：这些正是 POI DataFormatter 会算错的地方，单独钉住避免回归 ──

    @Test
    void generalRendersTheNineDigitPrecisionForm() {
        assertThat(SheetJsFormat.generalNum(1 / 3d)).isEqualTo("0.333333333");
        assertThat(SheetJsFormat.generalNum(2 / 3d)).isEqualTo("0.666666667");
        assertThat(SheetJsFormat.general(1234.0d)).isEqualTo("1234");
        assertThat(SheetJsFormat.general(1e21)).isEqualTo("1E+21");
        assertThat(SheetJsFormat.general("文本")).isEqualTo("文本");
        assertThat(SheetJsFormat.general(Boolean.TRUE)).isEqualTo("TRUE");
    }

    @Test
    void roundingFollowsTheBinaryValueNotTheDecimalLiteral() {
        assertThat(SheetJsFormat.format("#,##0.00", 0.145d, false)).isEqualTo("0.14");
        // 0.00 走的是 rnd()：Math.round(2.675 * 100)/100，而 2.675*100 在 IEEE754 下正好是 267.5
        // → 268/100 = 2.68。与 (2.675).toFixed(2) === "2.67" 不是同一条路径，别混。
        assertThat(SheetJsFormat.format("0.00", 2.675d, false)).isEqualTo("2.68");
    }

    @Test
    void dateFormatsReturnEmptyForNegativeAndOutOfRangeSerials() {
        assertThat(SheetJsFormat.format("m/d/yy", -45000d, false)).isEmpty();
        assertThat(SheetJsFormat.format("yyyy-mm-dd", 2958466d, false)).isEmpty();
    }

    @Test
    void dateFormatsKeepTheExcelLeapDayAndDayZeroQuirks() {
        assertThat(SheetJsFormat.format("m/d/yy", 0d, false)).isEqualTo("1/0/00");
        assertThat(SheetJsFormat.format("m/d/yy", 60d, false)).isEqualTo("2/29/00");
        assertThat(SheetJsFormat.format("d-mmm-yy", 45000d, false)).isEqualTo("15-Mar-23");
    }

    @Test
    void absoluteTimeAndSecondCarryMatchNode() {
        assertThat(SheetJsFormat.format("[h]:mm:ss", 1234.5678d, false)).isEqualTo("29629:37:38");
        assertThat(SheetJsFormat.format("[s]", 1d, false)).isEqualTo("86400");
    }

    @Test
    void placeholderPaddingKeepsTrailingSpaces() {
        assertThat(SheetJsFormat.format("# ?/?", 0d, false)).isEqualTo("0    ");
        assertThat(SheetJsFormat.format("#,##0.00_)", 0d, false)).isEqualTo("0.00 ");
    }

    @Test
    void multiSectionFormatsPickBySignAndCondition() {
        assertThat(SheetJsFormat.format("#,##0.00;(#,##0.00)", -1234.5d, false)).isEqualTo("(1,234.50)");
        assertThat(SheetJsFormat.format("[>100]\"big\";[<=100]\"small\"", 150d, false)).isEqualTo("big");
        assertThat(SheetJsFormat.format("[>100]\"big\";[<=100]\"small\"", 50d, false)).isEqualTo("small");
        assertThat(SheetJsFormat.format("@-@", "x", false)).isEqualTo("x-x");
    }

    @Test
    void builtinIdsResolveThroughTheSheetJsTable() {
        assertThat(SheetJsFormat.format(0, 1234.5d, false)).isEqualTo("1234.5");
        assertThat(SheetJsFormat.format(14, 45000d, false)).isEqualTo("3/15/23");
        // id 47 的 table_fmt 是 "mmss.0"（POI 的内建表是 "mm:ss.0"，两者不同，见 tableFormat 的 javadoc）
        assertThat(SheetJsFormat.format(47, 61.5d, false)).isEqualTo("0000.0");
    }

    // ── 四张内建表的结构化对拍（防手抄转义错误） ──

    /**
     * {@code table_fmt} 与 {@code SSFImplicit} 两张表逐条与 {@code parity/tables.js} 从
     * {@code xlsx.js} dump 出的 golden 比对（{@code SSF_default_map} / {@code SSF_default_str}
     * 不单独比，它们被 {@link #matchesNodeGoldenForEveryRow} 的 83 个内建 id × 55 个值全覆盖）。
     *
     * <p>单独立一个用例是因为这两张表<b>只能靠肉眼抄</b>，而它们的转义规则互不相同：
     * {@code SSF_default_str[41]} 是 {@code _(* \(#,##0\)}（保留反斜杠），
     * {@code SSFImplicit[41]} 却是 {@code _(* (#,##0)}（单引号串里 {@code \(} 塌成 {@code (}）。
     * 抄错一个反斜杠，会计格式的整列都会多出一对括号，而 {@link #matchesNodeGoldenForEveryRow}
     * 只覆盖 id 解析链，抓不到 {@code SSFImplicit} 的错误。
     */
    @Test
    void builtinTablesMatchTheNodeDump() {
        List<String> mismatches = new ArrayList<>();
        int checked = 0;
        for (String line : tableGolden()) {
            String[] columns = line.split("\t", 3);
            checked += 1;
            int id = Integer.parseInt(columns[1]);
            String expected = unescape(columns[2]);
            String actual = switch (columns[0]) {
                case "table" -> SheetJsFormat.tableFormat(id);
                case "implicit" -> SheetJsFormat.implicitFormat(id);
                default -> throw new AssertionError("golden 里出现未知的表: " + columns[0]);
            };
            if (!expected.equals(actual)) {
                mismatches.add(columns[0] + "[" + id + "] expected <" + expected + "> but was <" + actual + ">");
            }
        }
        assertThat(checked).as("两张表共 82 条").isEqualTo(82);
        assertThat(mismatches).as("内建表与 Node 的分叉").isEmpty();
    }

    /**
     * {@code table_fmt} 优先于 {@code SSFImplicit}：{@code safe_format} 只在
     * {@code table_fmt[fmtid] == null} 时才 load 隐式表。
     *
     * <p>id 56 是唯一同时出现在两张表里的（{@code table_fmt} 是中文的 {@code "上午/下午 "hh"時"…}，
     * {@code SSFImplicit} 是 {@code m/d/yy}），所以上面的逐条对拍把它排除在 implicit 之外，
     * 这里单独钉住优先级——搞反了中文 Excel 的时间列会整列变成美式日期。
     *
     * <p>顺带钉住一个容易看错的点：{@code "上午/下午 "} 在<b>引号里</b>，所以它走字面量分支，
     * 不会像裸 {@code 上午/下午} 那样把 {@code hr} 切成 12 小时制——{@code hh} 仍按 24 小时渲染。
     */
    @Test
    void tableFormatWinsOverImplicitForId56() {
        assertThat(SheetJsFormat.implicitFormat(56)).isEqualTo(SheetJsFormat.tableFormat(56));
        assertThat(SheetJsFormat.format(56, 45000.625d, false)).isEqualTo("上午/下午 15時00分00秒 ");
    }

    private static List<String> tableGolden() {
        return readLines("/parity/ssf-table-golden.tsv");
    }

    /** 还原 {@code parity/tables.js} 的转义（{@code \\} / {@code \t} / {@code \n}），保证 TSV 一行一条。 */
    private static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i += 1) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                char next = text.charAt(i + 1);
                out.append(switch (next) {
                    case '\\' -> '\\';
                    case 't' -> '\t';
                    case 'n' -> '\n';
                    default -> next;
                });
                i += 1;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static List<String> golden() {
        return readLines(RESOURCE);
    }

    private static List<String> readLines(String resource) {
        try (InputStream stream = SheetJsFormatTest.class.getResourceAsStream(resource)) {
            assertThat(stream)
                    .as("%s 应由 parity/*.js 生成并提交到 test resources", resource)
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
}
