package com.graphbuilder.core.projection;

import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.DocParseGolden;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 表格区段切分对拍：17 个场景取自 {@code parity/dump-docparse.js} B 段，golden 由 Node 版
 * {@code tools/id-tree-mapper.js} 的 {@code parseTabularSections} 实跑产出。
 *
 * <p>这个函数存在的唯一理由是「一张 xlsx 被拍平成一段文本之后还能不能拆回多张表」。
 * {@code POST /parse-document} 把每张表写成 {@code ## Sheet: <名>} + CSV，
 * {@code POST /extract} 再按同一标记切回去。因此标记的正则形状、以及「切回去之后 CSV 解析
 * 失败要不要丢末行重试」这两条必须与 Node 完全一致——重试是给「文本被长度上限截断，
 * 末行停在引号中间」兜底的，没有它整张表会被静默丢弃。
 */
@DisplayName("表格区段切分：Sheet 标记识别 / 坏区段丢弃 / 截断末行重试")
class IdTreeMapperSectionsTest {

    private static void matchesGolden(String name, String content) {
        assertThat(Json.write(IdTreeMapper.parseTabularSections(content)))
                .as("sections.%s", name)
                .isEqualTo(DocParseGolden.segment("sections", name));
    }

    @Test
    @DisplayName("多表与无标记：标记前散行自成一段（name 为空串）")
    void markersAndPlain() {
        matchesGolden("twoSheets", "## Sheet: 功能树\n功能ID,功能名称\n10001,余额查询\n\n"
                + "## Sheet: 关系\n功能ID,相同功能id\n10001,10002");
        matchesGolden("plainNoMarker", "功能ID,功能名称\n10001,余额查询");
        matchesGolden("leadingPlainThenMarker", "这是说明文字\n第二行\n## Sheet: 表一\n功能ID,功能名称\n10001,余额查询");
    }

    @Test
    @DisplayName("标记形状：冒号后空白可选、首尾空白吃掉、必须整行匹配")
    void markerShapes() {
        matchesGolden("markerNoSpace", "## Sheet:功能树\n功能ID,功能名称\n10001,余额查询");
        matchesGolden("markerTrailingSpaces", "## Sheet: \t功能树 \t\n功能ID,功能名称\n10001,余额查询");
        matchesGolden("markerNotAtLineStart", "x ## Sheet: 功能树\n功能ID,功能名称\n10001,余额查询");
    }

    @Test
    @DisplayName("空输入：空串 / 纯空白 / null 一律得到空数组")
    void emptyInputs() {
        matchesGolden("empty", "");
        matchesGolden("blank", "   \n\n  ");
        matchesGolden("nullish", null);
    }

    @Test
    @DisplayName("坏区段丢弃：空表、无表头、表头重复、列数不齐、只有标记行")
    void brokenSectionsDropped() {
        matchesGolden("blankSectionDropped", "## Sheet: 空表\n\n\n## Sheet: 功能树\n功能ID,功能名称\n10001,余额查询");
        matchesGolden("noHeaderSectionDropped", "## Sheet: 只有数据\n10001,余额查询");
        matchesGolden("duplicateHeaderSection", "## Sheet: 坏表头\n功能ID,功能ID\n10001,10002");
        matchesGolden("columnMismatchSection", "## Sheet: 列数不齐\n功能ID,功能名称\n10001");
        matchesGolden("sheetNameOnly", "## Sheet: 功能树");
    }

    @Test
    @DisplayName("截断容错：末行停在引号中间时丢掉末行重试一次；整段都坏才丢弃")
    void truncatedTailRetry() {
        matchesGolden("truncatedLastRow", "## Sheet: 功能树\n功能ID,说明\n10001,\"完整行\"\n10002,\"被截断的引号");
        matchesGolden("truncatedAllRows", "## Sheet: 功能树\n功能ID,说明\n10001,\"从头就坏");
    }

    @Test
    @DisplayName("CRLF 区段：行分隔与标记匹配都要吃 \\r")
    void crlfSections() {
        matchesGolden("crlfSections", "## Sheet: 功能树\r\n功能ID,功能名称\r\n10001,余额查询\r\n");
        assertThat(Json.read(DocParseGolden.segment("sections", "crlfSections")).get(0).get("name").asText())
                .isEqualTo("功能树");
    }
}
