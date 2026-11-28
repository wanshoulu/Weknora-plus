package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源模型归一化与摘要。摘要参与「源表是否变更」的判定，
 * 因此稳定性（同内容同串）与敏感性（内容变了串必须变）都要钉死。
 * 与 Node 侧 {@code tests/source-model.test.js} 同源。
 */
class SourceModelTest {

    private static JsonNode row(String json) {
        return Json.read(json);
    }

    @Test
    @DisplayName("normalize 补齐 schema/origin/sourceFile/columns/headers/rows/derived/pending 与两个摘要")
    void normalizeFillsEverySection() {
        ObjectNode model = SourceModel.normalize(Json.obj());

        assertThat(model.get("schema").asInt()).isEqualTo(SourceModel.SCHEMA_VERSION);
        assertThat(model.get("origin").asText()).isEqualTo("import");
        assertThat(model.path("sourceFile").get("name").asText()).isEmpty();
        assertThat(model.path("sourceFile").get("sheet").asText()).isEmpty();
        assertThat(model.path("sourceFile").get("importedAt").asText()).isNotEmpty();
        assertThat(model.get("columns")).hasSize(SourceModel.COLUMN_KEYS.size());
        assertThat(model.path("columns").get("funcId").asText()).isEqualTo("功能ID");
        assertThat(model.get("headers")).isEmpty();
        assertThat(model.get("rows")).isEmpty();
        assertThat(model.path("derived").get("sceneType")).isNotNull();
        assertThat(model.path("derived").get("relationMeta")).isNotNull();
        assertThat(model.path("derived").get("capabilityMeta")).isNotNull();
        assertThat(model.path("pending").get("schema").asInt()).isEqualTo(1);
        assertThat(model.path("pending").get("batchId").asText()).isEmpty();
        assertThat(model.path("pending").get("items")).isEmpty();
        assertThat(model.get("canonicalDigest").asText()).startsWith("sha256:");
        assertThat(model.get("pendingDigest").asText()).startsWith("sha256:");
    }

    @Test
    @DisplayName("列名映射顺序即 COLUMN_KEYS 顺序（导出 Excel 依赖它）")
    void columnKeyOrderIsStable() {
        assertThat(SourceModel.COLUMN_KEYS).containsExactly(
                "funcId", "parentId", "name", "path", "description", "keywords", "termSets", "aliases",
                "negatives", "capability", "jumpParams", "intentFlag", "level", "sameId", "samePath",
                "confusedId", "confusedPath", "confusedNote");
    }

    @Test
    @DisplayName("摘要稳定：importedAt 每次不同，但 canonicalDigest 不受影响")
    void digestIsStableAcrossNormalization() {
        ObjectNode first = SourceModel.normalize(Json.obj());
        ObjectNode second = SourceModel.normalize(Json.obj());

        assertThat(first.get("canonicalDigest").asText()).isEqualTo(second.get("canonicalDigest").asText());
        assertThat(first.get("pendingDigest").asText()).isEqualTo(second.get("pendingDigest").asText());
    }

    @Test
    @DisplayName("规范化序列化对键序不敏感（stableStringify 是摘要的底座）")
    void stableStringifyIgnoresKeyOrder() {
        assertThat(SourceModel.stableStringify(Json.read("{\"b\":1,\"a\":{\"y\":2,\"x\":3}}")))
                .isEqualTo(SourceModel.stableStringify(Json.read("{\"a\":{\"x\":3,\"y\":2},\"b\":1}")));
        // 数组顺序是语义的一部分，不能排序
        assertThat(SourceModel.stableStringify(Json.read("{\"a\":[1,2]}")))
                .isNotEqualTo(SourceModel.stableStringify(Json.read("{\"a\":[2,1]}")));
    }

    @Test
    @DisplayName("canonicalPayload 只取 schema/columns/headers/rows/derived 五段")
    void canonicalPayloadHasFixedSections() {
        ObjectNode payload = SourceModel.canonicalPayload(
                SourceModel.normalize(Json.read("{\"rows\":[{\"funcId\":\"F1\"}]}")));

        assertThat(payload).hasSize(5);
        assertThat(payload.get("schema").asInt()).isEqualTo(SourceModel.SCHEMA_VERSION);
        assertThat(payload.get("rows")).hasSize(1);
        assertThat(payload.has("sourceFile")).isFalse();
        assertThat(payload.has("canonicalDigest")).isFalse();
    }

    @Test
    @DisplayName("摘要对内容敏感：改一个单元格就换摘要")
    void digestChangesWithContent() {
        String base = "{\"rows\":[{\"funcId\":\"F001\",\"name\":\"余额查询\"}]}";
        String changed = "{\"rows\":[{\"funcId\":\"F001\",\"name\":\"余额查询（新）\"}]}";

        assertThat(SourceModel.normalize(Json.read(base)).get("canonicalDigest").asText())
                .isNotEqualTo(SourceModel.normalize(Json.read(changed)).get("canonicalDigest").asText());
    }

    @Test
    @DisplayName("raw 里的已知列不参与摘要、未知列参与（未知列不被静默丢弃）")
    void digestStripsKnownRawColumnsOnly() {
        ObjectNode withKnownRaw = SourceModel.normalize(Json.read(
                "{\"rows\":[{\"funcId\":\"F1\",\"raw\":{\"功能ID\":\"F1\"}}]}"));
        ObjectNode withoutRaw = SourceModel.normalize(Json.read("{\"rows\":[{\"funcId\":\"F1\"}]}"));
        ObjectNode withUnknownRaw = SourceModel.normalize(Json.read(
                "{\"rows\":[{\"funcId\":\"F1\",\"raw\":{\"备注\":\"临时\"}}]}"));

        assertThat(withKnownRaw.get("canonicalDigest").asText())
                .isEqualTo(withoutRaw.get("canonicalDigest").asText());
        assertThat(withUnknownRaw.get("canonicalDigest").asText())
                .isNotEqualTo(withoutRaw.get("canonicalDigest").asText());
    }

    @Test
    @DisplayName("行归一化：rowNumber 缺省为 index+2，rowStatus 缺省 valid，intentFlag 缺省 null")
    void normalizeRowAppliesDefaults() {
        ObjectNode row = SourceModel.normalizeRow(Json.read("{\"funcId\":\"F001\"}"), 0);

        assertThat(row.get("rowNumber").asInt()).isEqualTo(2);
        assertThat(row.get("rowStatus").asText()).isEqualTo("valid");
        assertThat(row.get("intentFlag").isNull()).isTrue();
        assertThat(row.get("aliases")).isEmpty();
        assertThat(row.get("raw")).isEmpty();
        assertThat(SourceModel.normalizeRow(Json.read("{\"rowNumber\":17}"), 0).get("rowNumber").asInt())
                .isEqualTo(17);
    }

    @Test
    @DisplayName("分隔口径：分号类切关联问法，逗号类只给能力码用，且刻意不互相兜底")
    void splitRulesMatchNodeSemantics() {
        assertThat(SourceModel.splitSemicolon(row("\"问余额;查余额；还有余额\"")))
                .containsExactly("问余额", "查余额", "还有余额");
        // 问句里的逗号不切分：这是「不按逗号兜底」的语义保证
        assertThat(SourceModel.splitSemicolon(row("\"我想查余额，可以吗\"")))
                .containsExactly("我想查余额，可以吗");
        assertThat(SourceModel.splitComma(row("\"CAP1,CAP2、CAP3\"")))
                .containsExactly("CAP1", "CAP2", "CAP3");
        assertThat(SourceModel.splitMultiRef(row("\"F1、F2;F3\""))).containsExactly("F1", "F2", "F3");
        assertThat(SourceModel.splitConfusedNotes(row("\"甲;乙\\n丙；\""))).containsExactly("甲", "乙", "丙");
        assertThat(SourceModel.splitSemicolon(row("\"\""))).isEmpty();
    }

    @Test
    @DisplayName("能力码停用词过滤：无/暂无/N/A 之类不进 capabilityRefs")
    void capabilityStopwordsAreFiltered() {
        ObjectNode row = SourceModel.normalizeRow(Json.read(
                "{\"capabilityRefs\":[\"CAP1\",\"无\",\"N/A\",\"-\",\"CAP2\"]}"), 0);

        assertThat(row.get("capabilityRefs")).hasSize(2);
        assertThat(row.path("capabilityRefs").get(0).asText()).isEqualTo("CAP1");
        assertThat(row.path("capabilityRefs").get(1).asText()).isEqualTo("CAP2");
    }

    @Test
    @DisplayName("意图标记解析与回写：是/y/1 → true，否/no/0 → false，其它 → null")
    void intentFlagRoundTrip() {
        assertThat(SourceModel.parseIntentFlag(row("\"是\""))).isTrue();
        assertThat(SourceModel.parseIntentFlag(row("\"YES\""))).isTrue();
        assertThat(SourceModel.parseIntentFlag(row("\"1\""))).isTrue();
        assertThat(SourceModel.parseIntentFlag(row("\"否\""))).isFalse();
        assertThat(SourceModel.parseIntentFlag(row("\"0\""))).isFalse();
        assertThat(SourceModel.parseIntentFlag(row("\"也许\""))).isNull();
        assertThat(SourceModel.parseIntentFlag(row("\"\""))).isNull();
        assertThat(SourceModel.intentFlagText(Boolean.TRUE)).isEqualTo("是");
        assertThat(SourceModel.intentFlagText(Boolean.FALSE)).isEqualTo("否");
        assertThat(SourceModel.intentFlagText(null)).isEmpty();
    }

    @Test
    @DisplayName("自动功能号：__sm_ + sha1 前 12 位，同种子稳定")
    void generatedFuncIdIsDeterministic() {
        assertThat(SourceModel.generatedFuncId("余额查询"))
                .isEqualTo(SourceModel.generatedFuncId("余额查询"))
                .matches("^__sm_[0-9a-f]{12}$");
        assertThat(SourceModel.generatedFuncId("转账")).isNotEqualTo(SourceModel.generatedFuncId("余额查询"));
    }

    @Test
    @DisplayName("可渲染行状态只有 valid / synthesized / generated_id")
    void renderableStatusIsWhitelisted() {
        assertThat(SourceModel.isRenderable(row("{\"rowStatus\":\"valid\"}"))).isTrue();
        assertThat(SourceModel.isRenderable(row("{\"rowStatus\":\"synthesized\"}"))).isTrue();
        assertThat(SourceModel.isRenderable(row("{\"rowStatus\":\"generated_id\"}"))).isTrue();
        assertThat(SourceModel.isRenderable(row("{\"rowStatus\":\"skipped\"}"))).isFalse();
        assertThat(SourceModel.isRenderable(row("{}"))).isFalse();
        assertThat(SourceModel.isRenderable(null)).isFalse();
    }

    @Test
    @DisplayName("ID 格式约束：1~32 位字母数字下划线连字符")
    void idFormatPatternMatchesNode() {
        assertThat(SourceModel.ID_FORMAT.matcher("F001").matches()).isTrue();
        assertThat(SourceModel.ID_FORMAT.matcher("f-1_2").matches()).isTrue();
        assertThat(SourceModel.ID_FORMAT.matcher("功能1").matches()).isFalse();
        assertThat(SourceModel.ID_FORMAT.matcher("").matches()).isFalse();
    }

    @Test
    @DisplayName("text() 归一：null / 非字符串 → 空串，字符串 trim")
    void textNormalizesLikeJs() {
        assertThat(SourceModel.text(null)).isEmpty();
        assertThat(SourceModel.text(Json.obj().putNull("x").get("x"))).isEmpty();
        assertThat(SourceModel.text(row("\"  余额查询  \""))).isEqualTo("余额查询");
        assertThat(SourceModel.text(row("42"))).isEqualTo("42");
    }
}
