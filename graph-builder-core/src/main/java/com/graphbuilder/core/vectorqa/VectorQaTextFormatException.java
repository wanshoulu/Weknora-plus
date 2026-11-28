package com.graphbuilder.core.vectorqa;

/**
 * 「这段文本不是 SheetJS 的 DSV 通道能吃的东西」——批次 V2a 的唯一出口异常。
 *
 * <p>Node 侧 {@code XLSX.read(text, {type:'string'})} 会按<b>首字节</b>把输入分发给十几个格式解析器
 * （zip / CFB / BIFF / DIF / RTF / DBF / Lotus / UTF-16 / HTML / XLML）。vector-qa 的
 * {@code readCsv} 只该走 DSV 那一条，但 SheetJS 的分发是无条件的 ⇒ 一个改名成 {@code .csv}
 * 的 xlsx 会被当成 zip 打开，一段以 {@code <div>} 开头的文本会直接抛
 * {@code Invalid HTML: could not find <table>}。
 *
 * <p>Java 侧的取舍（详见 {@code 03-parity-testing.md} §3.28 与台账 #225）：
 * <ul>
 *   <li><b>DSV / PRN / read_plaintext / parse_xlml 的 PRN 分支</b>：逐字移植，产物与 Node 相同；</li>
 *   <li><b>HTML 分支且找不到 table 标签</b>：照抄 Node 的文案抛出——这条文案会经路由
 *       直接回给前端，改一个字就是对拍漂移；</li>
 *   <li><b>其余二进制/标记语言分支</b>：抛本异常，{@link #branch()} 带上 SheetJS 的分支名。
 *       V2b 会把 zip / CFB 两支改成转交 POI 的 {@code WorkbookReader}（那正是 Node 的实际行为），
 *       其余分支保持拒绝。</li>
 * </ul>
 */
public final class VectorQaTextFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String branch;

    /**
     * @param branch  SheetJS 的分支名（{@code html} / {@code xlml} / {@code zip} / {@code cfb} /
     *                {@code biff} / {@code dif} / {@code rtf} / {@code dbf} / {@code lotus} /
     *                {@code utf16} / {@code png} / {@code tiff} / {@code wbId} / {@code eth}）
     * @param message 给用户的文案；HTML 那支必须与 Node 逐字相同
     */
    public VectorQaTextFormatException(String branch, String message) {
        super(message);
        this.branch = branch;
    }

    /** SheetJS 首字节分发落到的分支名，供路由决定「转交 POI」还是「按上传格式错误回 400」。 */
    public String branch() {
        return branch;
    }
}
