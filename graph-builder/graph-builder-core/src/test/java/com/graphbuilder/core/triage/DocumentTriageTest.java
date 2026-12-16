package com.graphbuilder.core.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.DocParseGolden;
import org.junit.jupiter.api.DisplayName;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文档分诊对拍：42 段确定性画像/匹配/裁决取自 {@code parity/dump-docparse.js} D 段，
 * 13 段相关性回包解析取自 E 段，golden 由 Node 版 {@code routes/org-graph.js} 的
 * {@code buildDocumentProfile} / {@code matchHeadersToTemplate} / {@code triageRecommendation}
 * / {@code assessCorpusRelevance} 实跑产出（假 LLM）。
 *
 * <p>分诊的存在理由是成本：一次全量抽取是几十次 LLM 串行调用，而「这份文档根本不该抽」
 * 在抽取之前就能零成本判定。因此这批测试钉的是<b>裁决边界</b>——50 字符、乱码率 0.2、
 * 匹配度 0.5、相关性置信 0.6/0.85，以及各条理由的入队顺序（tabular 先入队、lowRelevance
 * 后入队，但裁决优先级相反）。
 */
@DisplayName("文档分诊：画像 / 表头匹配 / 裁决矩阵 / 相关性回包解析")
class DocumentTriageTest {

    private static final String DEFAULT_TEXT =
            "功能名称与业务说明的语料样本，" + "内容".repeat(60);

    private final ObjectNode template = DocParseGolden.template();

    // ── golden 比对助手 ──

    private static String compact(JsonNode node) {
        return node == null ? "null" : Json.write(node);
    }

    /** 字段名序列（键序是响应契约的一部分，必须显式断言）。 */
    private static List<String> names(JsonNode node) {
        List<String> result = new ArrayList<>();
        node.fieldNames().forEachRemaining(result::add);
        return result;
    }

    private static ObjectNode baseProfile() {
        ObjectNode profile = Json.obj();
        profile.put("chars", 5000);
        profile.put("lines", 100);
        Json.putNumber(profile, "emptyLineRatio", 0.1);
        Json.putNumber(profile, "garbledRatio", 0);
        Json.putNumber(profile, "tableLikeRatio", 0.2);
        profile.put("sample", "x");
        return profile;
    }

    private static ObjectNode sheet(String name, double score, int matched, int total) {
        ObjectNode match = Json.obj();
        Json.putNumber(match, "score", score);
        match.put("matchedCount", matched);
        match.put("headerCount", total);
        match.set("matched", Json.arr());
        ObjectNode entry = Json.obj();
        entry.put("name", name);
        entry.set("headers", Json.arr());
        entry.put("rows", 10);
        entry.set("match", match);
        return entry;
    }

    private static ObjectNode plainSheet(String name, int rows) {
        ObjectNode entry = Json.obj();
        entry.put("name", name);
        entry.set("headers", Json.arr());
        entry.put("rows", rows);
        entry.putNull("match");
        return entry;
    }

    private static ArrayNode structure(ObjectNode... sheets) {
        ArrayNode array = Json.arr();
        for (ObjectNode sheet : sheets) {
            array.add(sheet);
        }
        return array;
    }

    private static ObjectNode relevance(Boolean relevant, Double confidence, String reasons, String contentTypes) {
        ObjectNode node = Json.obj();
        if (relevant == null) {
            node.putNull("relevant");
        } else {
            node.put("relevant", relevant);
        }
        if (confidence == null) {
            node.putNull("confidence");
        } else {
            Json.putNumber(node, "confidence", confidence);
        }
        node.put("reasons", reasons);
        node.put("contentTypes", contentTypes);
        return node;
    }

    private static ArrayNode headers(String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            if (value == null) {
                array.addNull();
            } else {
                array.add(value);
            }
        }
        return array;
    }

    // ── 确定性画像 ──

    @Test
    @DisplayName("画像：字符/行数、空行率、乱码率、表格相似度与三段样本切片")
    void profiles() {
        profileMatches("profileEmpty", "");
        profileMatches("profileShort", "太短");
        StringBuilder plain = new StringBuilder();
        for (int index = 0; index < 12; index += 1) {
            if (index > 0) {
                plain.append('\n');
            }
            plain.append("第 ").append(index + 1).append(" 行普通中文说明文字");
        }
        profileMatches("profilePlain", plain.toString());
        profileMatches("profileGarbled", "正常行\n\uFFFD\uFFFD\uFFFD 乱码行\n另一条正常行\n\uFFFD 又一条乱码");
        profileMatches("profileTableLike", "功能ID,功能名称,说明,备注\n10001,余额查询,查余额,无\n10002\t明细查询\na|b|c");
        profileMatches("profileEmptyLines", "第一行\n\n\n\n第二行");
        profileMatches("profileLongSample", "A".repeat(600) + "\n" + "B".repeat(600) + "\n" + "C".repeat(600));
        profileMatches("profileExactly800", "X".repeat(800));
        profileMatches("profile801", "Y".repeat(801));
    }

    private void profileMatches(String name, String text) {
        assertThat(Json.write(DocumentTriage.buildProfile(text)))
                .as("triage.%s", name)
                .isEqualTo(DocParseGolden.segment("triage", name));
    }

    @Test
    @DisplayName("画像边界：800 字符是分水岭（超过才拼中段与尾段样本）")
    void profileSampleBoundary() {
        assertThat(DocumentTriage.buildProfile("X".repeat(800)).get("sample").asText())
                .isEqualTo("X".repeat(800));
        String sample = DocumentTriage.buildProfile("Y".repeat(801)).get("sample").asText();
        assertThat(sample.split("\n…\n")).hasSize(3);
    }

    // ── 表头匹配 ──

    @Test
    @DisplayName("表头匹配：精确命中优先于包含命中，空表头跳过但仍计入分母")
    void headerMatching() {
        matchMatches("matchNull", null);
        matchMatches("matchEmpty", Json.arr());
        matchMatchesRaw("matchNotArray", com.fasterxml.jackson.databind.node.TextNode.valueOf("功能名称"));
        matchMatches("matchExactLabel", headers("功能名称", "业务功能说明/描述"));
        matchMatches("matchExactKey", headers("title", "func_id"));
        matchMatches("matchPartialHeaderInLabel", headers("功能名", "业务功能说明"));
        matchMatches("matchPartialLabelInHeader", headers("功能名称（必填）", "node_role"));
        matchMatches("matchTooShort", headers("功", "x"));
        matchMatches("matchNoHit", headers("完全无关的列", "另一列"));
        matchMatches("matchFalsyHeader", headers("", "功能名称", null));
        matchMatches("matchMixed", headers("功能ID", "功能名称", "易混淆的功能id", "无关列"));
    }

    private void matchMatches(String name, JsonNode headerList) {
        assertThat(compact(DocumentTriage.matchHeaders(headerList, template)))
                .as("triage.%s", name)
                .isEqualTo(DocParseGolden.segment("triage", name));
    }

    private void matchMatchesRaw(String name, JsonNode notAnArray) {
        assertThat(compact(DocumentTriage.matchHeaders(notAnArray, template)))
                .as("triage.%s", name)
                .isEqualTo(DocParseGolden.segment("triage", name));
    }

    // ── 裁决矩阵 ──

    @Test
    @DisplayName("硬拒优先：内容过短 / 乱码超标 / 高置信无关，都压过表格建议")
    void rejectionWins() {
        recommendMatches("recRejectShort", withChars(49), null, null);
        recommendMatches("recRejectGarbled", withGarbled(0.21), null, null);
        recommendMatches("recRejectGarbledBoundary", withGarbled(0.2), null, null);
        recommendMatches("recIrrelevant", baseProfile(), null, relevance(false, 0.85, "是代码", "代码"));
        recommendMatches("recIrrelevantAbove", baseProfile(), null, relevance(false, 0.95, "是闲聊", "闲聊"));
        recommendMatches("recIrrelevantBeatsTabular", baseProfile(), structure(sheet("功能树", 0.8, 8, 10)),
                relevance(false, 0.9, "无关", "无关内容"));
        recommendMatches("recGarbledBeatsIrrelevant", withGarbled(0.5), null,
                relevance(false, 0.99, "x", "y"));
    }

    @Test
    @DisplayName("低相关警告与表格建议：0.6 / 0.5 两条阈值线，以及 tabular 理由先入队的顺序")
    void softModes() {
        recommendMatches("recLowRelevance", baseProfile(), null, relevance(false, 0.6, "主题偏离", "产品介绍"));
        recommendMatches("recLowRelevanceBelow", baseProfile(), null, relevance(false, 0.59, "主题偏离", "产品介绍"));
        recommendMatches("recLowRelevanceNoConfidence", baseProfile(), null, relevance(false, null, "x", ""));
        recommendMatches("recLowRelevanceBeatsTabular", baseProfile(), structure(sheet("功能树", 0.8, 8, 10)),
                relevance(false, 0.7, "偏离", "产品介绍"));
        recommendMatches("recSuggestTabular", baseProfile(), structure(sheet("功能树", 0.5, 3, 6)), null);
        recommendMatches("recSuggestTabularBelow", baseProfile(), structure(sheet("功能树", 0.499, 3, 6)), null);
    }

    @Test
    @DisplayName("best sheet 归约：没有 match 的区段既不当选也不顶掉已选中的 best")
    void bestSheetReduction() {
        recommendMatches("recBestSheetWins", baseProfile(),
                structure(sheet("表一", 0.3, 1, 5), sheet("功能树", 0.9, 9, 10), sheet("表三", 0.6, 3, 5)), null);
        recommendMatches("recBestSheetNullMatch", baseProfile(),
                structure(plainSheet("表一", 1), sheet("功能树", 0.7, 7, 10)), null);
    }

    @Test
    @DisplayName("放行：无结构 / 空结构 / 相关为真（追加相关理由）/ 相关为 null（fail-open）")
    void extractMode() {
        recommendMatches("recExtractNoStructure", baseProfile(), null, null);
        recommendMatches("recExtractEmptyStructure", baseProfile(), Json.arr(), null);
        recommendMatches("recRelevantTrue", baseProfile(), null, relevance(true, 0.9, "主题一致", "意图清单"));
        recommendMatches("recRelevantTrueNoContentTypes", baseProfile(), null, relevance(true, 0.9, "主题一致", ""));
        recommendMatches("recRelevantNull", baseProfile(), null, relevance(null, null, "服务不可用", ""));
        recommendMatches("recTabularPlusRelevant", baseProfile(), structure(sheet("功能树", 0.6, 6, 10)),
                relevance(true, 0.8, "相关", "意图清单"));
    }

    @Test
    @DisplayName("文案里的百分比走 Math.round：0.6667 → 67%")
    void roundingPercent() {
        recommendMatches("recRoundingPercent", baseProfile(), structure(sheet("功能树", 0.6667, 2, 3)),
                relevance(false, 0.6667, "r", "c"));
    }

    private static ObjectNode withChars(int chars) {
        ObjectNode profile = baseProfile();
        profile.put("chars", chars);
        return profile;
    }

    private static ObjectNode withGarbled(double garbledRatio) {
        ObjectNode profile = baseProfile();
        Json.putNumber(profile, "garbledRatio", garbledRatio);
        return profile;
    }

    private void recommendMatches(String name, ObjectNode profile, JsonNode structure, ObjectNode relevance) {
        assertThat(Json.write(DocumentTriage.recommendation(profile, structure, relevance)))
                .as("triage.%s", name)
                .isEqualTo(DocParseGolden.segment("triage", name));
    }

    // ── 相关性回包解析 ──

    @Test
    @DisplayName("回包剥壳：```json 围栏 / 裸 JSON / 前后夹散文都能取到对象")
    void relevanceParsing() {
        relevanceMatches("relFenced",
                "```json\n{\"relevant\": true, \"confidence\": 0.9, \"reasons\": \"主题一致\", \"content_types\": \"意图清单\"}\n```");
        relevanceMatches("relBare",
                "{\"relevant\": false, \"confidence\": 0.95, \"reasons\": \"是代码\", \"content_types\": \"代码\"}");
        relevanceMatches("relProse",
                "好的，结论如下：{\"relevant\": true, \"confidence\": 0.5, \"reasons\": \"部分相关\", \"content_types\": \"混合\"} 以上。");
    }

    @Test
    @DisplayName("置信度夹到 [0,1]；类型不对一律退化 null（不做隐式转换）")
    void relevanceClampingAndTypes() {
        relevanceMatches("relClampHigh", "{\"relevant\": true, \"confidence\": 5, \"reasons\": \"x\", \"content_types\": \"y\"}");
        relevanceMatches("relClampLow", "{\"relevant\": true, \"confidence\": -3, \"reasons\": \"x\", \"content_types\": \"y\"}");
        relevanceMatches("relWrongTypes",
                "{\"relevant\": \"yes\", \"confidence\": \"0.7\", \"reasons\": 123, \"content_types\": [\"a\"]}");
        relevanceMatches("relMissingKeys", "{}");
    }

    @Test
    @DisplayName("解析失败与数组回包都落到空对象：数组不是 null，属性访问得到 undefined")
    void relevanceGarbage() {
        relevanceMatches("relGarbage", "模型跑偏了，没有 JSON");
        relevanceMatches("relArray", "[1,2,3]");
        relevanceMatches("relLongText", "{\"relevant\": true, \"confidence\": 0.8, \"reasons\": \""
                + "长".repeat(300) + "\", \"content_types\": \"" + "类".repeat(100) + "\"}");
    }

    @Test
    @DisplayName("LLM 不可用：fail-open，relevant 保持 null 由画像规则兜底，绝不判成无关")
    void relevanceUnavailable() {
        ObjectNode golden = (ObjectNode) Json.read(DocParseGolden.segment("relevance", "relFailed"));
        assertThat(Json.write(DocumentTriage.relevanceUnavailable())).isEqualTo(Json.write(golden.get("relevance")));
        assertThat(golden.get("calls").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("画像已必然 reject 时跳过 LLM：relevance 为 null、零次调用、不发 prompt")
    void doomedSkipsLlm() {
        for (String name : new String[]{"relDoomedShort", "relDoomedGarbled"}) {
            ObjectNode golden = (ObjectNode) Json.read(DocParseGolden.segment("relevance", name));
            assertThat(golden.get("calls").asInt()).as("%s.calls", name).isZero();
            assertThat(golden.get("relevance").isNull()).as("%s.relevance", name).isTrue();
            assertThat(golden.get("prompt").isNull()).as("%s.prompt", name).isTrue();
        }
        ObjectNode shortProfile = DocumentTriage.buildProfile("短");
        ObjectNode garbledProfile = DocumentTriage.buildProfile("\uFFFD\uFFFD\uFFFD 乱码\n".repeat(20));
        assertThat(DocumentTriage.isDoomed(shortProfile)).isTrue();
        assertThat(DocumentTriage.isDoomed(garbledProfile)).isTrue();
        assertThat(DocumentTriage.isDoomed(DocumentTriage.buildProfile(DEFAULT_TEXT))).isFalse();
    }

    /** 一次相关性评估的完整产物：prompt / system / maxTokens / 归一后的 relevance，逐项对齐 golden。 */
    private void relevanceMatches(String name, String reply) {
        ObjectNode golden = (ObjectNode) Json.read(DocParseGolden.segment("relevance", name));
        String sample = DocumentTriage.buildProfile(DEFAULT_TEXT).get("sample").asText();
        assertThat(DocumentTriage.relevancePrompt(sample, template))
                .as("relevance.%s.prompt", name)
                .isEqualTo(golden.get("prompt").asText());
        assertThat(DocumentTriage.RELEVANCE_SYSTEM).isEqualTo(golden.get("system").asText());
        assertThat(DocumentTriage.RELEVANCE_MAX_TOKENS).isEqualTo(golden.get("maxTokens").asInt());
        assertThat(golden.get("calls").asInt()).isEqualTo(1);
        // 解析不出对象时 Node 走 `parseLLMJson(out) || {}`——空对象归一后各字段是 null/''，
        // 与「LLM 调用失败」的 fail-open 文案是两条不同分支，不可混用
        JsonNode parsed = DocumentTriage.parseLlmJson(reply);
        ObjectNode normalized = DocumentTriage.normalizeRelevance(
                parsed == null || parsed.isNull() ? Json.obj() : parsed);
        assertThat(Json.write(normalized))
                .as("relevance.%s.relevance", name)
                .isEqualTo(Json.write(golden.get("relevance")));
    }

    // ── 组合：结构整形 / 成本计划 / 完整分诊 ──

    @Test
    @DisplayName("结构整形：name 走真值判定，headers 非数组退化空数组，rows 非数字归零")
    void structureShaping() {
        ArrayNode sheets = Json.arr();
        ObjectNode first = Json.obj();
        first.putNull("name");
        first.put("headers", "x");
        first.put("rows", "3");
        sheets.add(first);
        sheets.add(Json.obj());
        ArrayNode structure = DocumentTriage.structure(sheets, template);
        assertThat(structure).hasSize(2);
        assertThat(structure.get(0).get("name").asText()).isEmpty();
        assertThat(structure.get(0).get("headers")).isEmpty();
        // Node: Number('3') || 0 → 3。数字字符串会被 Number() 收下，只有 NaN 才归零
        assertThat(structure.get(0).get("rows").asInt()).isEqualTo(3);
        assertThat(names(structure.get(1))).containsExactly("name", "headers", "rows", "match");
        assertThat(DocumentTriage.structure(Json.arr(), template)).isNull();
        assertThat(DocumentTriage.structure(null, template)).isNull();
    }

    @Test
    @DisplayName("成本计划：blocks 上限 80，键序是 blocks → estSeconds → llmCalls")
    void costPlan() {
        ObjectNode plan = DocumentTriage.plan(4400);
        assertThat(Json.write(plan)).isEqualTo("{\"blocks\":3,\"estSeconds\":24,\"llmCalls\":3}");
        assertThat(DocumentTriage.plan(0).get("blocks").asInt()).isEqualTo(1);
        assertThat(DocumentTriage.plan(2200 * 200).get("blocks").asInt()).isEqualTo(80);
        assertThat(DocumentTriage.plan(2200 * 200).get("estSeconds").asInt()).isEqualTo(640);
    }

    @Test
    @DisplayName("完整分诊：ID 树表命中时 idTree 键排在 reasons 之后，suggest_tabular 下 ID 树理由插到首位")
    void triageComposition() {
        ArrayNode idTreeSheets = Json.arr();
        ObjectNode sheet = Json.obj();
        sheet.put("name", "功能树");
        sheet.set("headers", headers("功能ID", "功能名称", "上级功能ID", "业务功能说明/描述"));
        sheet.put("rows", 9);
        idTreeSheets.add(sheet);

        ObjectNode triage = DocumentTriage.triage(DEFAULT_TEXT, template, idTreeSheets,
                relevance(true, 0.9, "主题一致", "意图清单"));
        assertThat(names(triage))
                .containsExactly("profile", "structure", "relevance", "plan", "recommendation");
        ObjectNode recommendation = (ObjectNode) triage.get("recommendation");
        assertThat(names(recommendation)).containsExactly("mode", "reasons", "idTree");
        assertThat(recommendation.get("mode").asText()).isEqualTo("suggest_tabular");
        assertThat(recommendation.get("idTree").get("sheet").asText()).isEqualTo("功能树");
        assertThat(recommendation.get("reasons").get(0).asText()).contains("含功能ID/菜单ID 外键列");

        ObjectNode rejected = DocumentTriage.triage("短", template, idTreeSheets, null);
        assertThat(rejected.get("relevance").isNull()).isTrue();
        assertThat(rejected.get("recommendation").has("idTree")).isFalse();
        assertThat(rejected.get("recommendation").get("mode").asText()).isEqualTo("reject");
    }

    @Test
    @DisplayName("ID 树识别要求行数 ≥2；表名为空时理由文案回落字面量「表格」")
    void idTreeNeedsRows() {
        ArrayNode sheets = Json.arr();
        ObjectNode sheet = Json.obj();
        sheet.put("name", "");
        sheet.set("headers", headers("功能ID", "上级功能ID"));
        sheet.put("rows", 1);
        sheets.add(sheet);
        ObjectNode triage = DocumentTriage.triage(DEFAULT_TEXT, template, sheets, null);
        assertThat(triage.get("recommendation").has("idTree")).isFalse();

        // 行数够 → 命中 ID 树。这两列表头本身就是模板字段，匹配度 1.0 已触发 suggest_tabular，
        // 于是 ID 树理由被 unshift 到 reasons 首位（ID join 零歧义，优先于按名称解析的通用映射）
        sheet.put("rows", 2);
        ObjectNode withRows = DocumentTriage.triage(DEFAULT_TEXT, template, sheets, null);
        ObjectNode recommendation = (ObjectNode) withRows.get("recommendation");
        assertThat(recommendation.get("idTree").get("sheet").asText()).isEmpty();
        assertThat(recommendation.get("mode").asText()).isEqualTo("suggest_tabular");
        assertThat(recommendation.get("reasons").get(0).asText()).contains("「表格」含功能ID/菜单ID 外键列");
    }
}
