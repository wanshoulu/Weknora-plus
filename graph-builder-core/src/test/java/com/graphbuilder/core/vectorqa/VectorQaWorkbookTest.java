package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.keyOrder;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * workbook 段：{@code workbook} 22 例 —— {@code tools/vector-qa/workbook.js} 里
 * 与文件格式无关的两个纯函数 {@code summarizeSheets} / {@code getSheet}。
 *
 * <p>单独成段（而不是并进 C 段）有两个理由：① 它们对 xlsx 与 csv <b>共用</b>，V2b 的
 * {@code readWorkbook} 落地后直接复用这一段的对拍；② Java 侧的覆盖守卫是「一个测试类守一段」，
 * 混在一段里会让先跑完的类因为「另一类的用例还没覆盖」假红。
 *
 * <p>四处 JS 语义必须逐字照抄：
 * <ul>
 *   <li><b>产物没有 {@code rows} 键</b>，只有 {@code rowCount}——所以把摘要<b>喂回</b>
 *       {@code summarizeSheets} 会抛（{@code s.rows.length} 读不到），
 *       {@code summarizeSheetsWithoutRowsKeyThrows} 钉的就是这条。这不是理论问题：
 *       {@code task.json} 里存的 {@code sheets} 正是摘要形状，谁把它当完整表用谁就炸；</li>
 *   <li>{@code headers.filter(Boolean)} 吃掉空串表头（{@code readCsv} 把第 1 行
 *       {@code String(v).trim()} 之后，空白列就成了 {@code ''}）⇒ 摘要里的列数
 *       <b>可以少于</b>实际列数，V1b 的 {@code suggestConfig} 拿它做列名嗅探；</li>
 *   <li>{@code find(s => s.name === name)} 在两侧都是 {@code undefined} 时<b>成立</b>
 *       ⇒ 一张没有 {@code name} 键的表能被 {@code getSheet(wb, undefined)} 找到
 *       （{@code getSheetUndefinedNameMatchesUndefinedQuery}）；</li>
 *   <li>重名取<b>第一个</b>，找不到返回 {@code null} 而不是抛。</li>
 * </ul>
 */
@DisplayName("vector-qa 工作表 W：summarizeSheets 与 getSheet（22 例）")
class VectorQaWorkbookTest {

    private static final String SECTION = "workbook";

    private static final List<String> SUMMARIZE_CASES = List.of(
            "summarizeSheetsSingleSheet", "summarizeSheetsKeepsSheetOrder",
            "summarizeSheetsDropsFalsyHeaders", "summarizeSheetsEmptyList",
            "summarizeSheetsAllHeadersFalsy", "summarizeSheetsRaggedRowsCountedNotRead");

    private static final List<String> SUMMARIZE_THROW_CASES = List.of(
            "summarizeSheetsWithoutRowsKeyThrows", "summarizeSheetsNullWorkbookThrows",
            "summarizeSheetsMissingSheetsThrows");

    private static final List<String> GET_SHEET_CASES = List.of(
            "getSheetFindsFirst", "getSheetFindsSecond", "getSheetMissingNameIsNull",
            "getSheetEmptyStringNameIsNull", "getSheetNullQueryIsNull", "getSheetEmptyListIsNull");

    private static final List<String> GET_SHEET_THROW_CASES = List.of(
            "getSheetNullWorkbookThrows", "getSheetMissingSheetsThrows");

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    @Test
    @DisplayName("summarizeSheets：产物是 {name, headers: filter(Boolean), rowCount}，保持表序")
    void summarizeSheets() {
        for (String name : SUMMARIZE_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            ArrayNode summary = VectorQaWorkbook.summarizeSheets(VectorQaGolden.csvWorkbook(caseArgs));
            ObjectNode out = Json.obj();
            out.set("summary", summary);
            assertCase(SECTION, name, out);
        }
    }

    /** 摘要项的键序本身就是产物的一部分（前端按它渲染工作表选择器）。 */
    @Test
    @DisplayName("summarizeSheets：键序恒为 name → headers → rowCount")
    void summarizeSheetsKeyOrder() {
        String name = "summarizeSheetsKeyOrder";
        ArrayNode summary = VectorQaWorkbook.summarizeSheets(VectorQaGolden.csvWorkbook(args(SECTION, name)));
        ObjectNode out = Json.obj();
        out.set("keys", keyOrder(summary.get(0)));
        assertCase(SECTION, name, out);
    }

    /**
     * 表没有 {@code name} 键时，{@code name} 这个键<b>在</b>对象上（{@code Object.keys} 数得到）
     * 但<b>不进</b> JSON（{@code JSON.stringify} 丢掉 {@code undefined}）。
     *
     * <p>所以 golden 同时记了 {@code summary}（JSON 视角）与 {@code keys}（对象视角），
     * 两个视角的结论<b>故意相反</b>——只钉一边就会放走「Java 写成 {@code null}」
     * 与「Java 真的省掉字段」这两种错法。
     */
    @Test
    @DisplayName("summarizeSheets：无 name 键的表，JSON 里没有 name，但 Object.keys 里有")
    void summarizeSheetsNamelessSheet() {
        String name = "summarizeSheetsNamelessSheetDropsKeyFromJson";
        ArrayNode summary = VectorQaWorkbook.summarizeSheets(VectorQaGolden.csvWorkbook(args(SECTION, name)));
        ObjectNode out = Json.obj();
        out.set("summary", summary);
        out.set("keys", Json.read("[\"name\",\"headers\",\"rowCount\"]"));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("summarizeSheets：三种坏入参都抛（摘要形状喂回 / null / 没有 sheets 键）")
    void summarizeSheetsThrows() {
        for (String name : SUMMARIZE_THROW_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            VectorQaGolden.assertThrows(SECTION, name,
                    () -> VectorQaWorkbook.summarizeSheets(VectorQaGolden.csvWorkbook(caseArgs)));
        }
    }

    @Test
    @DisplayName("getSheet：按名精确匹配、重名取第一个、找不到返回 null")
    void getSheet() {
        for (String name : GET_SHEET_CASES) {
            assertCase(SECTION, name, getSheetResult(name));
        }
    }

    /** {@code find} 的「第一个」语义：光看返回值看不出来，得连下标一起记。 */
    @Test
    @DisplayName("getSheet：重名时返回第一个，且返回的就是清单里那个实例（indexOf 靠身份比）")
    void getSheetDuplicateNames() {
        String name = "getSheetDuplicateNamesPicksFirst";
        JsonNode caseArgs = args(SECTION, name);
        VectorQaWorkbook workbook = VectorQaGolden.csvWorkbook(caseArgs);
        VectorQaSheet found = VectorQaWorkbook.getSheet(workbook, VectorQaGolden.csvQuery(caseArgs));
        ObjectNode out = Json.obj();
        out.put("foundIndex", workbook.sheets().indexOf(found));
        out.set("headers", VectorQaGolden.strings(found.headers()));
        assertCase(SECTION, name, out);
    }

    /**
     * {@code s.name === name} 在两侧都是 {@code undefined} 时成立。
     *
     * <p>golden 的 {@code args.query} 是 JSON {@code null}，而生成器实际传的是 JS 的
     * {@code undefined}——两者在 JSON 里装不出区别（纪律 7），所以这里按
     * 「{@code null} ⇒ {@code undefined}」还原。
     */
    @Test
    @DisplayName("getSheet：没有 name 键的表能被 undefined 查询命中")
    void getSheetUndefinedName() {
        String name = "getSheetUndefinedNameMatchesUndefinedQuery";
        JsonNode caseArgs = args(SECTION, name);
        VectorQaWorkbook workbook = VectorQaGolden.csvWorkbook(caseArgs);
        VectorQaSheet found = VectorQaWorkbook.getSheet(workbook, VectorQaGolden.csvQuery(caseArgs));
        ObjectNode out = Json.obj();
        out.put("foundIndex", found == null ? -1 : workbook.sheets().indexOf(found));
        assertCase(SECTION, name, out);
    }

    @Test
    @DisplayName("getSheet：null 工作簿与缺 sheets 键都抛")
    void getSheetThrows() {
        for (String name : GET_SHEET_THROW_CASES) {
            JsonNode caseArgs = args(SECTION, name);
            VectorQaGolden.assertThrows(SECTION, name,
                    () -> VectorQaWorkbook.getSheet(VectorQaGolden.csvWorkbook(caseArgs),
                            VectorQaGolden.csvQuery(caseArgs)));
        }
    }

    /**
     * {@code readCsv} 的产物直接喂 {@code getSheet}：表名恒为 {@code Sheet1}，
     * 所以 workbook.js 里 {@code name || 'csv'} 的那条回落<b>永远取不到</b>
     * （按 {@code 'csv'} 查恒为 null）。这条跨了两个段，放在这里是因为它钉的是 getSheet。
     */
    @Test
    @DisplayName("getSheet × readCsv：按 Sheet1 查得到、按 'csv' 查恒为 null")
    void getSheetOnReadCsvResult() {
        String name = "getSheetOnReadCsvResult";
        JsonNode caseArgs = args(SECTION, name);
        VectorQaWorkbook workbook = VectorQaCsv.readCsvText(VectorQaGolden.csvText(caseArgs));
        ObjectNode out = Json.obj();
        out.put("sheetName", workbook.sheets().get(0).name());
        out.put("foundIndex", workbook.sheets().indexOf(VectorQaWorkbook.getSheet(workbook, "Sheet1")));
        out.put("csvFallbackIsNull", VectorQaWorkbook.getSheet(workbook, "csv") == null);
        assertCase(SECTION, name, out);
    }

    /**
     * 摘要喂不进 V1b 的抽取层——这是「摘要没有 rows 键」的<b>下游后果</b>，
     * golden 钉不住（Node 侧同样抛 TypeError，但抛点是 {@code extractTexts}），
     * 所以在这里单独钉一次：{@code rowsOrEmpty()} 给空表、{@code rows()} 给 null。
     */
    @Test
    @DisplayName("摘要形状的表：rowsOrEmpty() 是空表，rows() 是 null（喂抽取层会 NPE，与 Node 同位）")
    void summaryShapedSheetHasNoRows() {
        JsonNode spec = Json.read("{\"name\":\"S\",\"headers\":[\"功能ID\"],\"rowCount\":3}");
        VectorQaSheet sheet = VectorQaSheet.fromJson(spec);
        assertThat(sheet.rows()).isNull();
        assertThat(sheet.rowsOrEmpty()).isEmpty();
        assertThat(sheet.rowCount()).isEqualTo(3);
        assertThat(sheet.toJson().has("rows")).as("toJson 不该凭空写出 rows 键").isFalse();
        // 往返：toJson 再 fromJson 得到同样的形状（V2b 的 xlsx 通道要靠这条把表存进 task.json）
        VectorQaSheet roundTripped = VectorQaSheet.fromJson(sheet.toJson());
        assertThat(roundTripped.rows()).isNull();
        assertThat(roundTripped.headers()).containsExactly("功能ID");
        assertThat(Json.write(roundTripped.toJson())).isEqualTo(Json.write(sheet.toJson()));
    }

    /**
     * {@code sheets} 为 null 的工作簿（= Node 的 {@code {sheets: undefined}}）在 JSON 里
     * <b>没有 {@code sheets} 键</b>，而不是 {@code "sheets": null}。
     *
     * <p>golden 钉不住这一条：Node 侧没有任何导出会产出「sheets 缺失的工作簿」再把它序列化
     * （{@code readCsv} 恒给单表，{@code summarizeSheets} / {@code getSheet} 遇到它直接抛），
     * 但 Java 侧的 {@code toJson()} 是 C 段全部 {@code assertCase} 的<b>唯一出口</b>——
     * 「null 字段就是没有这个键」这条口径一旦破，整个 C 段的逐字对拍都会跟着错，
     * 所以在这里单独钉一次（反向验证第 46 条实测 RED）。
     */
    @Test
    @DisplayName("toJson：sheets 为 null 时整个键消失（与 summarizeSheets 对 name 的处理同一条口径）")
    void nullSheetsWorkbookOmitsKeyFromJson() {
        VectorQaWorkbook sheetless = new VectorQaWorkbook(null);
        assertThat(sheetless.sheets()).isNull();
        assertThat(sheetless.toJson().has("sheets")).as("不该凭空写出 sheets 键").isFalse();
        assertThat(Json.write(sheetless.toJson())).isEqualTo("{}");
        assertThat(sheetless).hasToString("VectorQaWorkbook{sheets=null}");

        VectorQaWorkbook single = VectorQaWorkbook.ofSingle(
                VectorQaSheet.of("Sheet1", List.of("a"), List.of(List.of(TextNode.valueOf("1")))));
        assertThat(Json.write(keyOrder(single.toJson()))).isEqualTo("[\"sheets\"]");
        assertThat(Json.write(single.toJson()))
                .isEqualTo("{\"sheets\":[{\"name\":\"Sheet1\",\"headers\":[\"a\"],\"rows\":[[\"1\"]]}]}");
    }

    private static ObjectNode getSheetResult(String name) {
        JsonNode caseArgs = args(SECTION, name);
        VectorQaWorkbook workbook = VectorQaGolden.csvWorkbook(caseArgs);
        VectorQaSheet found = VectorQaWorkbook.getSheet(workbook, VectorQaGolden.csvQuery(caseArgs));
        ObjectNode out = Json.obj();
        out.put("foundIndex", found == null ? -1 : workbook.sheets().indexOf(found));
        if (found == null) {
            out.putNull("foundKeys");
        } else {
            out.set("foundKeys", keyOrder(found.toJson()));
        }
        return out;
    }
}
