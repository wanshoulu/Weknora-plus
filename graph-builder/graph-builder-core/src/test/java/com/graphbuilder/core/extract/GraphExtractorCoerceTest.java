package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * B 段：条目归一与截断抢救（37 例）——{@code _coerceEntity} / {@code _coerceRelation} /
 * {@code _salvageObjects}。
 *
 * <p>LLM 回包的每个条目都要过这两个 coerce：类型串经 {@code _matchType} 落进 schema、
 * {@code description} 截到 200、{@code confidence} 夹到 [0,1]、{@code menu} 拆成
 * {@code fields.scope_in}（≤8 段）+ {@code fields.menu}（≤120 字符）。
 * 这里是「LLM 的自由文本」与「图谱的强 schema」之间唯一的收口，
 * 键序与默认值的任何漂移都会一路传到草稿文件、部署产物与 {@code pendingDigest}。
 *
 * <p>golden 钉住的几处 JS 怪癖：
 * <ul>
 *   <li><b>{@code confidence = Math.min(1, Math.max(0, e.confidence || 0.7))}</b>：
 *       {@code 0} 是假值 ⇒ 回落 0.7；{@code 'abc'} ⇒ NaN ⇒ {@code JSON.stringify} 写成
 *       <b>{@code null}</b>（所以产物比对必须走 {@code Json.stringify}，{@code Json.write}
 *       会写出非标准的 {@code NaN}）；</li>
 *   <li><b>{@code menu.indexOf('>') > 0}</b>：以 {@code >} 开头时<b>不</b>建 {@code fields}，
 *       且 {@code fields} 只在切出 ≥2 段时才出现；</li>
 *   <li><b>键序即契约</b>：实体是 {@code name,type,description,sourceDoc,sourceChunk,confidence[,fields]}，
 *       关系是 {@code source,type,target,sourceDoc,confidence}——与路径补边 push 的
 *       {@code source,target,type,…} <b>顺序不同</b>；</li>
 *   <li><b>类型不匹配返回 {@code null}</b>（由 {@code _parseExtractionResult} 计进
 *       {@code discardedTypeItems}），而 {@code item} 本身是 {@code null} 时也返回 {@code null}
 *       ——两者在 JSON 里都是 {@code null}，但走的是不同支路；</li>
 *   <li><b>{@code _salvageObjects} 是手写括号扫描</b>：只收<b>顶层深度 1</b> 的闭合对象，
 *       字符串里的 {@code {} } 与转义引号不算边界，嵌套对象<b>不</b>单独收集。</li>
 * </ul>
 */
@DisplayName("GraphExtractor B 段：条目归一与截断抢救的 38 个用例")
class GraphExtractorCoerceTest {

    private static final String SECTION = "coerce";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：按 {@code args.op} 分派。
     *
     * <p>⚠ 两例 {@code *KeyOrder} 的产物是 {@code Object.keys(…)} 而不是对象本身——
     * Jackson 的 {@code ObjectNode} 保插入序，但「键序对不对」这件事只有把键名单独拉出来比才看得清，
     * 所以生成器为它俩单独记了形状。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        GraphExtractor extractor = run.extractor();
        List<JsonNode> batch = GraphExtractorGolden.batch(args);
        JsonNode out;
        switch (args.path("op").asText()) {
            case "coerceEntity" -> {
                ObjectNode entity = extractor.coerceEntity(args.get("e"), batch);
                out = "entityKeyOrder".equals(name) ? GraphExtractorGolden.keys(entity) : entity;
            }
            case "coerceRelation" -> {
                ObjectNode relation = extractor.coerceRelation(args.get("r"), batch);
                out = "relationKeyOrder".equals(name) ? GraphExtractorGolden.keys(relation) : relation;
            }
            case "salvageObjects" -> out = GraphExtractorGolden.arrayOf(extractor.salvageObjects(
                    args.path("jsonStr").asText(), args.path("typeKey").asText()));
            default -> throw new AssertionError("未知的 op: " + args.path("op").asText());
        }
        GraphExtractorGolden.assertCase(SECTION, name, GraphExtractorGolden.state(out), run.logs());
    }

    @Test
    @DisplayName("实体基线：name 走 jsTrim、description 截到 200、缺省回落空串")
    void entityBasics() {
        List.of("entityMinimal", "entityTrimsName", "entityDescriptionTruncatedTo200",
                "entityDescriptionOmittedBecomesEmpty").forEach(this::assertCase);
    }

    @Test
    @DisplayName("sourceDoc：显式值透传，缺省回落批次首个 doc 的 id，空批次得空串")
    void entitySourceDoc() {
        List.of("entitySourceDocFallsBackToBatchHead", "entitySourceDocEmptyBatch",
                "entitySourceDocExplicitKept").forEach(this::assertCase);
    }

    @Test
    @DisplayName("confidence 夹取：默认 0.7、上下越界夹到 [0,1]、0 是假值回落、NaN 序列化成 null")
    void entityConfidence() {
        List.of("entityConfidenceDefault", "entityConfidenceClampedHigh", "entityConfidenceClampedLow",
                "entityConfidenceZeroFallsBack", "entityConfidenceNaNBecomesNull").forEach(this::assertCase);
    }

    @Test
    @DisplayName("类型守卫与键序：未知类型返回 null、条目为 null 返回 null、六键固定序")
    void entityTypeGuardAndKeyOrder() {
        List.of("entityUnknownTypeDropped", "entityNullReturnsNull", "entityKeyOrder")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("menu → fields：indexOf >0 才拆、单段不建 fields、去空段、menu 真截 120、scope_in 截 8")
    void entityMenuFields() {
        List.of("entityMenuTwoSegments", "entityMenuSingleSegmentNoFields",
                "entityMenuLeadingDelimiterIgnored", "entityMenuLeadingDelimiterWithTwoSegments",
                "entityMenuTruncatedTo120",
                "entityMenuSegmentsTrimmedAndEmptyDropped", "entityMenuScopeInCappedAt8",
                "entityMenuNonStringCoerced").forEach(this::assertCase);
    }

    @Test
    @DisplayName("关系归一：五键固定序、未知类型 / null 返回 null、confidence 夹取、常量 schema 也生效")
    void relationCoercion() {
        List.of("relationMinimal", "relationKeyOrder", "relationUnknownTypeDropped",
                "relationNullReturnsNull", "relationConfidenceClamped", "relationDefaultSchema")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("截断抢救：手写括号扫描只收顶层闭合对象，字符串内的括号与转义引号不算边界")
    void salvageObjects() {
        List.of("salvageTwoClosedObjects", "salvageShapeFilterEntities", "salvageShapeFilterRelations",
                "salvageIgnoresArrays", "salvageBracesInsideString", "salvageEscapedQuoteInsideString",
                "salvageNestedObjectNotCollected", "salvageEmpty", "salvageUnbalancedClose")
                .forEach(this::assertCase);
    }
}
