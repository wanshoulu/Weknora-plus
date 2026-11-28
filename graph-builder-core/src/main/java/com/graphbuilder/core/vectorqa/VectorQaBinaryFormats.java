package com.graphbuilder.core.vectorqa;

import java.util.Arrays;

/**
 * SheetJS {@code readSync} 的<b>首字节分发</b>，作用在<b>原始字节</b>上——批次 V2b 的
 * {@code readWorkbook} 通道用（{@code XLSX.read(buffer, {type:'buffer'})}）。
 *
 * <p>⚠ 与 {@link VectorQaCsv} 里那份分发的<b>唯一</b>区别是「看的是哪一串字节」，
 * 而这一个区别会让可达分支集完全不同：
 * <table border="1">
 *   <caption>两条通道的首字节来源</caption>
 *   <tr><th>通道</th><th>{@code o.type}</th><th>{@code firstbyte} 读到的是</th></tr>
 *   <tr><td>{@code readCsv}</td><td>{@code 'string'}</td>
 *       <td>{@code bstrify(text)} 之后的字节 ⇒ 非 ASCII 开头恒落 {@code 0xC2..0xF4}，
 *           {@code 0xD0 / 0xFF / 0x89} 三支<b>不可达</b></td></tr>
 *   <tr><td>{@code readWorkbook}</td><td>{@code 'buffer'}</td>
 *       <td>{@code case 'buffer': return [f[0],…,f[7]]} ⇒ <b>原始字节</b>，全部分支都可达</td></tr>
 * </table>
 *
 * <p>本类只回答「落到哪个分支」，不做解析。三个分支（{@link #ZIP} / {@link #CFB} / {@link #BIFF}）
 * 由 server 侧的 {@code WorkbookReader} 转交 Apache POI；其余分支一律
 * {@link VectorQaTextFormatException}，因为 SheetJS 在那里会回落到 DSV / HTML / XLML / UTF-16
 * 并<b>成功返回</b>（带类型猜测），Java 侧刻意没有移植那几条通道——
 * {@code routes/vector-qa.js} 的 {@code parseTable} 在调 {@code readWorkbook} 之前就用
 * {@code XLSX_MAGIC}（{@code 50 4B 03 04}）把非 zip 字节挡掉了，所以它们在 Java 侧是不可达代码。
 * 这是一组<b>已测量的分叉</b>（台账 #230），golden 的 B3 组照实记了 Node 的产物。
 *
 * @see VectorQaTextFormatException
 */
public final class VectorQaBinaryFormats {

    /** {@code 50 4B <09 <09} → {@code read_zip}：xlsx / xlsm / xlsb / ods，POI 能读其中的 xlsx。 */
    public static final String ZIP = "zip";

    /** {@code D0 CF 11 E0 A1 B1 1A E1} → {@code read_cfb}：老 .xls（BIFF8 装在 CFB 容器里）。 */
    public static final String CFB = "cfb";

    /** 首字节 {@code 09} 且次字节 {@code <= 08} → {@code parse_xlscfb}：裸 BIFF 流。 */
    public static final String BIFF = "biff";

    /** {@code 3C}（或 {@code EF BB BF 3C}）→ {@code parse_xlml}：XML SpreadsheetML，或 HTML 表。 */
    public static final String XLML = "xlml";

    /** {@code 49 49 2A 00} → SheetJS 直接抛 {@code TIFF Image File is not a spreadsheet}。 */
    public static final String TIFF = "tiff";

    /** {@code 49 44} → {@code read_wb_ID}：SYLK，失败时 SheetJS 自己回落 PRN。 */
    public static final String WB_ID = "wbId";

    /** {@code 54 41 42 4C} → {@code DIF.to_workbook}。 */
    public static final String DIF = "dif";

    /** {@code 7B 5C 72 74} → {@code RTF.to_workbook}。 */
    public static final String RTF = "rtf";

    /** {@code FF FE} → {@code read_utf16}：UTF-16LE 文本，解码后同样走 DSV。 */
    public static final String UTF16 = "utf16";

    /** {@code FF 00 02 00} 或 {@code 00 00 …} → {@code WK_.to_workbook}：Lotus WK1/WK3。 */
    public static final String LOTUS = "lotus";

    /** {@code 03 / 83 / 8B / 8C} 或 {@code DBF_SUPPORTED_VERSIONS} 命中 → {@code DBF.to_workbook}。 */
    public static final String DBF = "dbf";

    /** {@code 89 50 4E 47} → SheetJS 直接抛 {@code PNG Image File is not a spreadsheet}。 */
    public static final String PNG = "png";

    /** {@code 0A / 0D / 20} 开头 → {@code read_plaintext_raw}：跳前导空白后重新分发。 */
    public static final String PLAINTEXT = "plaintext";

    /** 以上都不是 → {@code read_prn}：把字节当 DSV/PRN 文本读，并且<b>带类型猜测</b>。 */
    public static final String PRN = "prn";

    /** {@code DBF_SUPPORTED_VERSIONS}。 */
    private static final int[] DBF_VERSIONS = {0x02, 0x03, 0x30, 0x31, 0x83, 0x8B, 0x8C, 0xF5};

    /** CFB（老 xls）的八字节魔数。 */
    private static final int[] CFB_MAGIC = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1};

    /**
     * 「字节不够八位」的哨兵，与 {@link VectorQaCsv} 同口径。<b>不能用 {@code -1}</b>：
     * JS 的 {@code f[i]} 越界给 {@code undefined}，而 {@code undefined <= 8} 是<b>假</b>；
     * Java 的 {@code -1 <= 8} 是<b>真</b> ⇒ 短输入会被误判成 BIFF。取 256 让所有比较都落空。
     */
    private static final int MISSING_BYTE = 0x100;

    private VectorQaBinaryFormats() {
    }

    /**
     * {@code switch((n = firstbyte(d, o))[0])} 的逐条移植。
     *
     * @param bytes 原始字节；{@code null} 按空数组处理（Node 侧 {@code null} 会在 {@code firstbyte}
     *              里抛 TypeError，Java 由调用方对位成 NPE）
     * @return 上面那些常量之一；<b>永远不返回 {@code null}</b>
     */
    public static String labelOf(byte[] bytes) {
        int[] head = firstEight(bytes == null ? new byte[0] : bytes);
        switch (head[0]) {
            case 0xD0:
                if (Arrays.equals(head, CFB_MAGIC)) {
                    return CFB;
                }
                break;
            case 0x09:
                if (head[1] <= 0x08) {
                    return BIFF;
                }
                break;
            case 0x3C:
                return XLML;
            case 0x49:
                if (head[1] == 0x49 && head[2] == 0x2A && head[3] == 0x00) {
                    return TIFF;
                }
                if (head[1] == 0x44) {
                    return WB_ID;
                }
                break;
            case 0x54:
                if (head[1] == 0x41 && head[2] == 0x42 && head[3] == 0x4C) {
                    return DIF;
                }
                break;
            case 0x50:
                return head[1] == 0x4B && head[2] < 0x09 && head[3] < 0x09 ? ZIP : PRN;
            case 0xEF:
                return head[3] == 0x3C ? XLML : PRN;
            case 0xFF:
                if (head[1] == 0xFE) {
                    return UTF16;
                }
                if (head[1] == 0x00 && head[2] == 0x02 && head[3] == 0x00) {
                    return LOTUS;
                }
                break;
            case 0x00:
                if (head[1] == 0x00
                        && ((head[2] >= 0x02 && head[3] == 0x00)
                        || (head[2] == 0x00 && (head[3] == 0x08 || head[3] == 0x09)))) {
                    return LOTUS;
                }
                break;
            case 0x03:
            case 0x83:
            case 0x8B:
            case 0x8C:
                return DBF;
            case 0x7B:
                if (head[1] == 0x5C && head[2] == 0x72 && head[3] == 0x74) {
                    return RTF;
                }
                break;
            case 0x0A:
            case 0x0D:
            case 0x20:
                return PLAINTEXT;
            case 0x89:
                if (head[1] == 0x50 && head[2] == 0x4E && head[3] == 0x47) {
                    return PNG;
                }
                break;
            default:
                break;
        }
        return isDbfVersion(head) ? DBF : PRN;
    }

    /**
     * 该分支是不是「POI 能接手」的那三个。
     *
     * <p>{@code zip} 里其实混着 xlsb / ods（POI 也能读，但 SheetJS 与本工程的语料都不产它们），
     * 所以这里只按分支回答，不按具体容器格式回答——容器不对时 POI 自己会抛，
     * 与 Node 抛 {@code Could not find workbook} 同位。
     */
    public static boolean isPoiReadable(String label) {
        return ZIP.equals(label) || CFB.equals(label) || BIFF.equals(label);
    }

    /** {@code firstbyte} 的 {@code case 'buffer'}：头八个字节，不足补 {@link #MISSING_BYTE}。 */
    private static int[] firstEight(byte[] bytes) {
        int[] head = new int[8];
        Arrays.fill(head, MISSING_BYTE);
        for (int index = 0; index < Math.min(head.length, bytes.length); index += 1) {
            head[index] = bytes[index] & 0xFF;
        }
        return head;
    }

    /** {@code DBF_SUPPORTED_VERSIONS.indexOf(n[0]) > -1 && n[2] <= 12 && n[3] <= 31}。 */
    private static boolean isDbfVersion(int[] head) {
        for (int version : DBF_VERSIONS) {
            if (head[0] == version) {
                return head[2] <= 12 && head[3] <= 31;
            }
        }
        return false;
    }
}
