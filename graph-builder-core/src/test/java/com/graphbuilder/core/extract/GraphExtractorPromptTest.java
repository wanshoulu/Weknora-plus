package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * D 段：两段 prompt 组装（11 例）——{@code _extractionSystemPrompt} / {@code _buildExtractionPrompt}。
 *
 * <p>这两段文案是<b>唯一会直接改变模型输出分布的东西</b>，而且 3D-2b 的「录制 + 回放」
 * 只能保证「同样的 prompt 得到同样的录制响应」——prompt 本身漂了一个字，
 * 录制的响应就与线上不再对应。所以文案在这里<b>逐字</b>对拍（golden 存的是完整字符串）。
 *
 * <p>golden 钉住的几处口径：
 * <ul>
 *   <li><b>类型清单来自 {@code Object.keys(entityTypes)}</b>，逐项拼
 *       {@code - 类型: desc (例: examples)}；实体表用 {@code examples}（复数）、
 *       关系表用 {@code example}（<b>单数</b>）——v4 派生表里两者都是空串 ⇒ prompt 里出现
 *       {@code (例: )}，这个「看起来像 bug 的空括号」也是契约；</li>
 *   <li><b>单块内容截断 4000 字符</b>（{@code d.content.slice(0, 4000)}），超出部分静默丢弃——
 *       {@code ExtractChunker} 的块长必须 ≤ 它，否则块尾内容永远进不了 prompt；</li>
 *   <li><b>上下文实体清单最多 50 行</b>，循环条件是
 *       {@code i < contextEntities.length && lines.length < 50}，计数的是<b>已产出的行数</b>
 *       ⇒ 按 {@code name::type} 去重时<b>重复项不占额度</b>；</li>
 *   <li><b>文档头格式</b>是 {@code --- Document N (id): title ---}，块之间用空行分隔；</li>
 *   <li><b>补捞（glean）提示追加在末尾</b>，第一趟没有。</li>
 * </ul>
 */
@DisplayName("GraphExtractor D 段：两段 prompt 组装的 11 个用例")
class GraphExtractorPromptTest {

    private static final String SECTION = "prompt";

    @AfterAll
    static void guard() {
        GraphExtractorGolden.assertSectionSize(SECTION);
        GraphExtractorGolden.assertSectionCovered(SECTION);
    }

    /**
     * 解释器：按 {@code args.op} 分派。
     *
     * <p>⚠ 两例记的是<b>派生形状</b>而不是整段文案：{@code buildContentTruncatedAt4000}
     * 记 {@code {length, xCount}}（4100 个 {@code x} 的块进 prompt 后剩几个），
     * {@code buildDocumentHeaderFormat} 记「按空行切分后倒数第 3 段」。
     * 整段文案已由 {@code buildFirstPassDefaultSchema} 等例逐字钉住，
     * 这两例只需要把「截断上限」与「块头格式」单独拎出来，红了才知道是哪一条口径动了。
     *
     * <p>⚠ {@code split('\n\n')} 用 JS 语义（<b>保留尾部空段</b>）⇒ Java 侧必须给 {@code -1} 限定。
     */
    private void assertCase(String name) {
        ObjectNode args = GraphExtractorGolden.args(SECTION, name);
        GraphExtractorGolden.Run run = GraphExtractorGolden.run(SECTION, name);
        GraphExtractor extractor = run.extractor();
        JsonNode out;
        if ("extractionSystemPrompt".equals(args.path("op").asText())) {
            out = GraphExtractorGolden.text(extractor.extractionSystemPrompt());
        } else {
            String prompt = extractor.buildExtractionPrompt(
                    GraphExtractorGolden.batch(args),
                    args.path("isGlean").asBoolean(false),
                    args.get("contextEntities"));
            out = switch (name) {
                case "buildContentTruncatedAt4000" -> truncatedShape(prompt);
                case "buildDocumentHeaderFormat" -> GraphExtractorGolden.text(headerBlock(prompt));
                default -> GraphExtractorGolden.text(prompt);
            };
        }
        GraphExtractorGolden.assertCase(SECTION, name, GraphExtractorGolden.state(out), run.logs());
    }

    private static ObjectNode truncatedShape(String prompt) {
        ObjectNode shape = Json.obj();
        shape.put("length", prompt.length());
        int count = 0;
        for (int index = 0; index < prompt.length(); index += 1) {
            if (prompt.charAt(index) == 'x') {
                count += 1;
            }
        }
        shape.put("xCount", count);
        return shape;
    }

    private static String headerBlock(String prompt) {
        List<String> blocks = GraphExtractorGolden.jsSplit(prompt, GraphExtractorGolden.blankLine());
        return blocks.get(blocks.size() - 3);
    }

    @Test
    @DisplayName("system prompt 是常量：与 schema 无关，默认表与 v4 派生表产出同一段文案")
    void systemPromptIsConstant() {
        List.of("systemPromptDefault", "systemPromptIsConstant").forEach(this::assertCase);
    }

    @Test
    @DisplayName("第一趟 user prompt：类型清单逐字、glean 提示追加在末尾、v4 表照样逐字")
    void firstPassPrompt() {
        List.of("buildFirstPassDefaultSchema", "buildGleanHintAppended", "buildV4SchemaTypeLists")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("上下文实体清单：按 name::type 去重、上限 50 行、空数组不出提示、缺 type 也能成行")
    void contextEntityList() {
        List.of("buildWithContextEntities", "buildContextCappedAt50", "buildContextEmptyArrayNoHint",
                "buildContextEntityMissingType").forEach(this::assertCase);
    }

    @Test
    @DisplayName("派生形状：单块内容截断在 4000 字符，文档头是 --- Document N (id): title ---")
    void derivedShapes() {
        List.of("buildContentTruncatedAt4000", "buildDocumentHeaderFormat").forEach(this::assertCase);
    }
}
