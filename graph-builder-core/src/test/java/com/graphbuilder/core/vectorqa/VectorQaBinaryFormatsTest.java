package com.graphbuilder.core.vectorqa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Java-only：SheetJS {@code readSync} 的<b>首字节分发表</b>（{@code node_modules/xlsx/xlsx.js}
 * 的 {@code switch((n = firstbyte(d, o))[0])}，第 23706 行起）逐条钉死。
 *
 * <p>为什么这一组不进 golden：{@code labelOf} 是<b>中间量</b>，golden 记的是
 * {@code readWorkbook} 的<b>最终产物</b>，而 B 段的夹具全是真 xlsx / xls（首字节恒
 * {@code 50 4B 03 04} 或 {@code D0 CF 11 E0 …}）⇒ 十四个分支里只有两个可达。
 * 要让其余十三个分支都进 golden，就得给每个分支造一份「SheetJS 认得、POI 认不得」的字节，
 * 而那十三条的产物是 SheetJS 另外几个解析器（DIF / RTF / WK1 / DBF / SYLK）的输出，
 * 移植它们既超出本批范围、又与 {@code routes/vector-qa.js} 的 {@code XLSX_MAGIC} 前置矛盾
 * （台账 #230）。所以这里改用 Java-only 表驱动，期望值<b>机械镜像</b>自 Node 的那个
 * {@code switch}（判断条件一字未改，只把 {@code return <parser>(…)} 换成 {@code return '<label>'}），
 * 并且用真 {@code XLSX.read} 复核过四条关键分支：
 * <ul>
 *   <li>{@code 50 4B 09 09 …} → 真的落 {@code read_prn}，产物
 *       {@code [["PK\t\ta","b"],["c","d"]]}（不是 zip！）；</li>
 *   <li>{@code 49 49 2A 00} → 真的抛 {@code TIFF Image File is not a spreadsheet}；</li>
 *   <li>{@code 89 50 4E 47} → 真的抛 {@code PNG Image File is not a spreadsheet}；</li>
 *   <li>{@code 09}（只有一个字节）→ 真的落 {@code read_prn}，证明 {@code n[1]} 是
 *       {@code undefined} 而 {@code undefined <= 8} 为<b>假</b>（{@code MISSING_BYTE} 取
 *       {@code 0x100} 而不是 {@code -1} 的全部理由）。</li>
 * </ul>
 *
 * <p>⚠ 这一组是反向验证第 20 / 21 / 22 条（{@code zip} 判定丢掉 {@code n[2]<9 && n[3]<9}、
 * {@code 0xEF} 支一律判 XLML、{@code firstEight} 不做 {@code & 0xFF}）的<b>唯一</b>看守：
 * B 段的夹具字节碰不到这三处。#224 三分法里属 ⓐ（产物根本没进 golden）。
 *
 * <p>与 {@link VectorQaCsv} 里那份分发的关系见 {@link VectorQaBinaryFormats} 的类注释：
 * 判断条件相同，<b>喂进去的字节不同</b>（{@code 'buffer'} 是原始字节，{@code 'string'}
 * 是 {@code bstrify} 之后的），所以可达分支集不同。
 */
@DisplayName("vector-qa：SheetJS 首字节分发表（Java-only，14 个分支）")
class VectorQaBinaryFormatsTest {

    /** 期望值镜像自 xlsx.js:23706 的 switch；键是「哪一段字节」，值是分支名。 */
    private static final Map<String, Object[]> TABLE = table();

    private static Map<String, Object[]> table() {
        Map<String, Object[]> cases = new LinkedHashMap<>();
        cases.put("zip", new Object[] {VectorQaBinaryFormats.ZIP,
                bytes(0x50, 0x4B, 0x03, 0x04, 0x0A, 0x00, 0x00, 0x00)});
        cases.put("zipEmptyArchive", new Object[] {VectorQaBinaryFormats.ZIP,
                bytes(0x50, 0x4B, 0x05, 0x06, 0x00, 0x00, 0x00, 0x00)});
        cases.put("cfb", new Object[] {VectorQaBinaryFormats.CFB,
                bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)});
        cases.put("biff", new Object[] {VectorQaBinaryFormats.BIFF,
                bytes(0x09, 0x08, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00)});
        cases.put("biffOldest", new Object[] {VectorQaBinaryFormats.BIFF,
                bytes(0x09, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00)});
        cases.put("xlml", new Object[] {VectorQaBinaryFormats.XLML,
                bytes(0x3C, 0x3F, 0x78, 0x6D, 0x6C, 0x00, 0x00, 0x00)});
        cases.put("xlmlBehindBom", new Object[] {VectorQaBinaryFormats.XLML,
                bytes(0xEF, 0xBB, 0xBF, 0x3C, 0x74, 0x61, 0x62, 0x00)});
        cases.put("tiff", new Object[] {VectorQaBinaryFormats.TIFF,
                bytes(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00)});
        cases.put("wbId", new Object[] {VectorQaBinaryFormats.WB_ID,
                bytes(0x49, 0x44, 0x0A, 0x30, 0x3B, 0x00, 0x00, 0x00)});
        cases.put("dif", new Object[] {VectorQaBinaryFormats.DIF,
                bytes(0x54, 0x41, 0x42, 0x4C, 0x0A, 0x00, 0x00, 0x00)});
        cases.put("rtf", new Object[] {VectorQaBinaryFormats.RTF,
                bytes(0x7B, 0x5C, 0x72, 0x74, 0x66, 0x31, 0x00, 0x00)});
        cases.put("utf16", new Object[] {VectorQaBinaryFormats.UTF16,
                bytes(0xFF, 0xFE, 0x61, 0x00, 0x2C, 0x00, 0x62, 0x00)});
        cases.put("lotusFromFf", new Object[] {VectorQaBinaryFormats.LOTUS,
                bytes(0xFF, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00)});
        cases.put("lotusFrom00", new Object[] {VectorQaBinaryFormats.LOTUS,
                bytes(0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00)});
        cases.put("lotusBiff3", new Object[] {VectorQaBinaryFormats.LOTUS,
                bytes(0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00)});
        cases.put("lotusBiff4", new Object[] {VectorQaBinaryFormats.LOTUS,
                bytes(0x00, 0x00, 0x00, 0x09, 0x00, 0x00, 0x00, 0x00)});
        cases.put("dbfFromSwitch", new Object[] {VectorQaBinaryFormats.DBF,
                bytes(0x03, 0x00, 0x00, 0x00)});
        cases.put("dbfVersions83", new Object[] {VectorQaBinaryFormats.DBF,
                bytes(0x83, 0x00, 0x00, 0x00)});
        cases.put("dbfVersionsF5", new Object[] {VectorQaBinaryFormats.DBF,
                bytes(0xF5, 0x00, 0x01, 0x01)});
        cases.put("png", new Object[] {VectorQaBinaryFormats.PNG,
                bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)});
        cases.put("plaintextSpace", new Object[] {VectorQaBinaryFormats.PLAINTEXT,
                bytes(0x20, 0x61, 0x2C, 0x62)});
        cases.put("plaintextLf", new Object[] {VectorQaBinaryFormats.PLAINTEXT,
                bytes(0x0A, 0x61, 0x2C, 0x62)});
        cases.put("plaintextCr", new Object[] {VectorQaBinaryFormats.PLAINTEXT,
                bytes(0x0D, 0x61, 0x2C, 0x62)});
        cases.put("prnAsciiCsv", new Object[] {VectorQaBinaryFormats.PRN,
                bytes(0x61, 0x2C, 0x62, 0x0A)});
        cases.put("prnEmpty", new Object[] {VectorQaBinaryFormats.PRN, bytes()});
        return cases;
    }

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int index = 0; index < values.length; index += 1) {
            out[index] = (byte) values[index];
        }
        return out;
    }

    @Test
    @DisplayName("十四个分支：每一支都要有可达的字节，且只落在自己那一支")
    void labelTableMatchesSheetJsFirstByte() {
        TABLE.forEach((name, spec) ->
                assertThat(VectorQaBinaryFormats.labelOf((byte[]) spec[1]))
                        .as("%s（%s）", name, spec[0])
                        .isEqualTo(spec[0]));
        assertThat(TABLE.values().stream().map(spec -> spec[0]).distinct())
                .as("十四个分支常量互不相同")
                .hasSize(14);
    }

    /**
     * 反向验证第 20 条的看守：Node 的 {@code case 0x50} 是
     * {@code (n[1] === 0x4B && n[2] < 0x09 && n[3] < 0x09) ? read_zip : read_prn}——
     * 后两个上界<b>不是</b>装饰：ZIP 的第三个字节是「解压方式」、第四个是「通用标志位」，
     * SheetJS 用 {@code <9} 当粗糙的合理性检查。少了它，任何以 {@code PK} 开头的文本
     * （实测 {@code 50 4B 09 09 61 2C 62 0A …} → {@code [["PK\t\ta","b"],["c","d"]]}）
     * 都会被误判成 zip 交给 POI，而 Node 那边是<b>成功</b>解析成 DSV 的。
     */
    @Test
    @DisplayName("zip 支要求 n[2] 与 n[3] 都 <9；否则落 prn（DSV）")
    void zipBranchRequiresLowVersionBytes() {
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x50, 0x4B, 0x09, 0x09, 0x61, 0x2C, 0x62, 0x0A)))
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x50, 0x4B, 0x03, 0x0A, 0x61, 0x2C, 0x62, 0x0A)))
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x50, 0x4C, 0x03, 0x04, 0x0A, 0x00, 0x00, 0x00)))
                .as("PK 的第二个字节不对也不是 zip")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x50, 0x4B, 0x08, 0x08)))
                .as("上界是开区间：8 仍算 zip")
                .isEqualTo(VectorQaBinaryFormats.ZIP);
    }

    /**
     * {@code MISSING_BYTE} 取 {@code 0x100} 而不是 {@code -1} 的全部理由：JS 越界给
     * {@code undefined}，而 {@code undefined <= 8} 与 {@code undefined === 0x3C} 都是<b>假</b>；
     * Java 的 {@code -1 <= 8} 是<b>真</b> ⇒ 短输入会被误判成 BIFF。
     * 实测 {@code XLSX.read(Buffer.from([9]), {type:'buffer'})} 落的是 {@code read_prn}。
     */
    @Test
    @DisplayName("字节不够八位时，缺位不参与任何比较（哨兵 0x100）")
    void missingBytesNeverSatisfyComparisons() {
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x09)))
                .as("[09] 不是 biff：n[1] 缺位，undefined <= 8 为假")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x50, 0x4B)))
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0xEF)))
                .as("BOM 只有首字节时 n[3] 缺位 ⇒ 不是 xlml")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes()))
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(null))
                .as("null 按空数组处理（Node 那边是 firstbyte 里读 null[0] 抛 TypeError）")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A)))
                .as("CFB 魔数差最后一个字节就不是 cfb")
                .isEqualTo(VectorQaBinaryFormats.PRN);
    }

    /**
     * switch 落空后的兜底是
     * {@code DBF_SUPPORTED_VERSIONS.indexOf(n[0]) > -1 && n[2] <= 12 && n[3] <= 31}：
     * 第 3 字节是「月」、第 4 字节是「日」，所以这是一条<b>日历合理性</b>检查，
     * 不能只看版本号。
     */
    @Test
    @DisplayName("DBF 兜底还要求 n[2] <= 12 且 n[3] <= 31（月与日的合理性）")
    void dbfFallbackChecksMonthAndDay() {
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x02, 0x00, 0x01, 0x01)))
                .isEqualTo(VectorQaBinaryFormats.DBF);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x02, 0x00, 0x0D, 0x20)))
                .as("月 13 不合法")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x02, 0x00, 0x0C, 0x1F)))
                .as("两条上界都是闭区间：12 月 31 日仍算 dbf")
                .isEqualTo(VectorQaBinaryFormats.DBF);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x02, 0x00, 0x0C, 0x20)))
                .as("日 32 不合法")
                .isEqualTo(VectorQaBinaryFormats.PRN);
        assertThat(VectorQaBinaryFormats.labelOf(bytes(0x01, 0x00, 0x01, 0x01)))
                .as("0x01 不在 DBF_SUPPORTED_VERSIONS 里")
                .isEqualTo(VectorQaBinaryFormats.PRN);
    }

    @Test
    @DisplayName("isPoiReadable 正好是 zip / cfb / biff 三支，其余十一支一律 false")
    void poiReadableIsExactlyTheThreeContainerBranches() {
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.ZIP)).isTrue();
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.CFB)).isTrue();
        assertThat(VectorQaBinaryFormats.isPoiReadable(VectorQaBinaryFormats.BIFF)).isTrue();
        for (String label : new String[] {
                VectorQaBinaryFormats.XLML, VectorQaBinaryFormats.TIFF,
                VectorQaBinaryFormats.WB_ID, VectorQaBinaryFormats.DIF,
                VectorQaBinaryFormats.RTF, VectorQaBinaryFormats.UTF16,
                VectorQaBinaryFormats.LOTUS, VectorQaBinaryFormats.DBF,
                VectorQaBinaryFormats.PNG, VectorQaBinaryFormats.PLAINTEXT,
                VectorQaBinaryFormats.PRN}) {
            assertThat(VectorQaBinaryFormats.isPoiReadable(label)).as(label).isFalse();
        }
    }

    /** {@code labelOf} 的契约是「<b>永远不返回 null</b>」——穷举 256 个首字节 × 4 种长度。 */
    @Test
    @DisplayName("穷举 256 个首字节：labelOf 永不返回 null，且 isPoiReadable 永不抛")
    void labelIsNeverNullForAnyFirstByte() {
        for (int first = 0; first < 256; first += 1) {
            for (int length = 0; length <= 4; length += 1) {
                byte[] bytes = new byte[length];
                if (length > 0) {
                    bytes[0] = (byte) first;
                }
                for (int index = 1; index < length; index += 1) {
                    bytes[index] = (byte) (index * 37 + first);
                }
                String label = VectorQaBinaryFormats.labelOf(bytes);
                assertThat(label).as("首字节 0x%02X 长度 %d", first, length).isNotNull();
                assertThat(VectorQaBinaryFormats.isPoiReadable(label)).isNotNull();
            }
        }
    }
}
