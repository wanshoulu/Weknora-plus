package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C 段：源模型校验 {@code SourceModel.validate}（20 例）——四类错误 + 一类告警。
 *
 * <p>这是「源表能不能建图」的唯一判据：{@code POST /extract} 与 {@code POST /reviews/apply}
 * 都拿它的 {@code valid} 决定要不要继续，前端拿 {@code errors} / {@code warnings} 逐条高亮行。
 * 规则的<b>文案</b>与<b>键序</b>都是契约（前端按 {@code rule} 分支、按 {@code row} 定位），
 * 所以 golden 存的是逐字产物。
 *
 * <p>五条必须钉住的口径：
 * <ul>
 *   <li><b>先 {@code normalize} 再校验</b>：{@code raw} 里的字段不算行字段，缺失字段一律补默认
 *       ⇒ 只给 {@code {funcId:'A1'}} 也会因为补出来的空 {@code name} 报
 *       {@code SEM_NAME_MISSING}（{@code normalizeAppliedFirst}）；</li>
 *   <li><b>{@code rowStatus === 'synthesized'} 的行整体跳过</b>——路径前缀合成的中间节点
 *       本来就没有源表行，不参与校验（{@code synthesizedSkipped}）。而 {@code generated_id}
 *       <b>不</b>跳过：它是一行真实数据，只是 ID 被换掉了（{@code generatedIdStatusIsChecked}）；</li>
 *   <li><b>{@code SCHEMA_ID_MISSING} 命中即 {@code return}</b>：同一行的其余检查全跳过，
 *       而且它的 finding <b>没有 {@code funcId} 键</b>——只有 {@code rule, row, message} 三键，
 *       其余四类都是 {@code rule, row, funcId, message} 四键（台账 #181）；</li>
 *   <li><b>非法 ID 也进去重索引</b>：{@code seen[funcId] = true} 在 ID 格式检查<b>之后无条件</b>执行，
 *       于是两行同为 {@code 'bad id'} 会同时得到 INVALID 与 DUP（{@code invalidAndDuplicateStack}）；</li>
 *   <li><b>{@code valid} 只看 {@code errors}</b>：告警不影响它（{@code validFlagTrueOnlyWhenNoErrors}）。</li>
 * </ul>
 */
@DisplayName("源模型校验：validate 的 20 个用例")
class SourceModelValidateTest {

    private static final String SECTION = "validate";

    @AfterAll
    static void guard() {
        SourceBuildGolden.assertSectionSize(SECTION);
        SourceBuildGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        SourceBuildGolden.assertCase(SECTION, name,
                SourceModel.validate(SourceBuildGolden.args(SECTION, name)));
    }

    private JsonNode findings(String name, String field) {
        return SourceModel.validate(SourceBuildGolden.args(SECTION, name)).get(field);
    }

    @Test
    @DisplayName("干净模型：空 / null / undefined / 无行 / rows 不是数组，都是 valid=true 且两个数组为空")
    void cleanModels() {
        List.of("emptyModel", "nullModel", "undefinedModel", "emptyRows", "validRows", "rowsNotArray")
                .forEach(this::assertCase);
        for (String name : List.of("emptyModel", "nullModel", "rowsNotArray")) {
            assertThat(Json.write(SourceModel.validate(SourceBuildGolden.args(SECTION, name))))
                    .as("validate.%s 的产物形状", name)
                    .isEqualTo("{\"valid\":true,\"errors\":[],\"warnings\":[]}");
        }
    }

    @Test
    @DisplayName("rowStatus 的取舍：synthesized 整体跳过，generated_id 照样校验")
    void synthesizedRowsAreSkipped() {
        List.of("synthesizedSkipped", "generatedIdStatusIsChecked").forEach(this::assertCase);
        assertThat(findings("synthesizedSkipped", "errors"))
                .as("合成行没有 funcId 也不报 SCHEMA_ID_MISSING")
                .isEmpty();
        assertThat(findings("generatedIdStatusIsChecked", "errors").get(0).get("rule").asText())
                .as("generated_id 行仍然被校验")
                .isEqualTo("SCHEMA_ID_MISSING");
    }

    @Test
    @DisplayName("四类错误各自的 finding 形状与文案")
    void errorRules() {
        List.of("missingIdError", "missingIdFindingKeyOrder", "invalidIdError",
                "duplicateIdError", "duplicateIdThreeTimes").forEach(this::assertCase);
        // ⚠ 台账 #181：SCHEMA_ID_MISSING 只有三键（没有 funcId），其余四类是四键
        List<String> missingKeys = new ArrayList<>();
        findings("missingIdError", "errors").get(0).fieldNames().forEachRemaining(missingKeys::add);
        assertThat(missingKeys).as("SCHEMA_ID_MISSING 的键序")
                .containsExactly("rule", "row", "message");
        for (String name : List.of("invalidIdError", "duplicateIdError")) {
            List<String> keys = new ArrayList<>();
            findings(name, "errors").get(0).fieldNames().forEachRemaining(keys::add);
            assertThat(keys).as("%s 的键序", name)
                    .containsExactly("rule", "row", "funcId", "message");
        }
        // 同一个 ID 出现三次 ⇒ 首次不报，后两次各报一条（顺序 = 行序）
        assertThat(findings("duplicateIdThreeTimes", "errors")).hasSize(2);
    }

    @Test
    @DisplayName("同一行内的检查顺序：INVALID → DUP → (告警) NAME_MISSING → PARENT_SELF")
    void perRowCheckOrder() {
        List.of("invalidAndDuplicateStack", "findingKeyOrder").forEach(this::assertCase);
        // 非法 ID 也进去重索引 ⇒ 两行 'bad id' 得到 INVALID, INVALID, DUP 三条
        List<String> stacked = new ArrayList<>();
        findings("invalidAndDuplicateStack", "errors")
                .forEach(item -> stacked.add(item.get("rule").asText() + "@" + item.get("row").asInt()));
        assertThat(stacked).as("invalidAndDuplicateStack 的错误序")
                .containsExactly("SCHEMA_ID_INVALID@2", "SCHEMA_ID_INVALID@3", "STRUCT_DUP_ID@3");
        // 一行之上可以同时落 INVALID(errors) + NAME_MISSING(warnings) + PARENT_SELF(errors)
        List<String> rules = new ArrayList<>();
        findings("findingKeyOrder", "errors").forEach(item -> rules.add(item.get("rule").asText()));
        assertThat(rules).as("findingKeyOrder 的 errors 序")
                .containsExactly("SCHEMA_ID_INVALID", "STRUCT_PARENT_SELF");
        assertThat(findings("findingKeyOrder", "warnings").get(0).get("rule").asText())
                .isEqualTo("SEM_NAME_MISSING");
    }

    @Test
    @DisplayName("SCHEMA_ID_MISSING 命中即 return：同一行的 name / parentId 检查全跳过")
    void missingIdShortCircuitsRow() {
        // 这一行同时缺 funcId、缺 name、parentId 也是空 —— 只报一条 SCHEMA_ID_MISSING
        assertThat(findings("missingIdFindingKeyOrder", "errors"))
                .as("一行只出一条 finding")
                .hasSize(1);
        assertThat(findings("missingIdFindingKeyOrder", "warnings"))
                .as("name 为空本该告警，但被 return 跳过了")
                .isEmpty();
    }

    @Test
    @DisplayName("告警与父自环：valid 只由 errors 决定；PARENT_SELF 与该行的告警并存")
    void warningsAndParentSelf() {
        List.of("nameMissingIsWarning", "parentSelfError", "parentSelfWithOtherErrors")
                .forEach(this::assertCase);
        assertThat(SourceModel.validate(SourceBuildGolden.args(SECTION, "nameMissingIsWarning"))
                .get("valid").booleanValue())
                .as("只有告警 ⇒ valid 仍是 true")
                .isTrue();
        // 跨行的顺序 = 行序：第 2 行的 PARENT_SELF 排在第 3 行的 SCHEMA_ID_MISSING 之前
        List<String> across = new ArrayList<>();
        findings("parentSelfWithOtherErrors", "errors")
                .forEach(item -> across.add(item.get("rule").asText() + "@" + item.get("row").asInt()));
        assertThat(across).containsExactly("STRUCT_PARENT_SELF@2", "SCHEMA_ID_MISSING@3");
    }

    @Test
    @DisplayName("validate 先跑 normalize：raw 里的字段不算行字段，缺失字段补默认后照样被告警")
    void normalizeRunsFirst() {
        List.of("normalizeAppliedFirst", "validFlagTrueOnlyWhenNoErrors").forEach(this::assertCase);
        // 入参只给了 {funcId:'A1'}，normalize 补出空 name ⇒ SEM_NAME_MISSING
        JsonNode warnings = findings("normalizeAppliedFirst", "warnings");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).get("funcId").asText()).isEqualTo("A1");
        assertThat(warnings.get(0).get("row").asInt()).as("补出来的 rowNumber = index + 2").isEqualTo(2);
    }
}
