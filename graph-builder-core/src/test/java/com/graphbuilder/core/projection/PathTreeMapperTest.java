package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.SourceBuildGolden;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D 段：路径前缀建树 {@code IdTreeMapper.buildDocumentFromPathTree}（74 例）。
 *
 * <p>这是 {@link IdTreeMapper#buildDocumentFromIdTree} 的<b>降级兄弟</b>：源表没有「上级功能ID」
 * 外键、只有一列「功能菜单路径」时，按路径前缀切段建树。它是 {@code POST /extract}
 * 「ID 直连 → 路径前缀降级 → LLM 分块抽取」三级降级里的第二级（批次 3D-3）。
 *
 * <p>产物是一份完整的图文档（{@code document_id / document_version / asset_id / template_ref /
 * nodes / edges / metadata}）+ 一份 {@code stats}。golden 存的是<b>逐字产物</b>，因为这份文档
 * 会直接写进草稿、进审核、进部署——键序与数字形态都是契约。
 *
 * <p>与 ID 树的四处关键差别（都单独钉了用例）：
 * <ul>
 *   <li><b>节点 ID 的种子是<b>路径</b></b>：{@code TYPE:sha1(segments.join('/') + ':' + funcId)[:10]}，
 *       而 {@code has_child} 边的 ID <b>只由子路径决定</b>（不含父）；</li>
 *   <li><b>{@code stats.relations.unresolved} 与 {@code ambiguous} 恒为 0</b>：路径兜底解析是
 *       「整串 segments <b>精确</b>匹配」，不像 ID 树那样自根逐段下走，所以既没有「解析不到」
 *       也没有「匹配到多个」这两种出口（台账 #182）。<b>但键必须在</b>——形状是契约；</li>
 *   <li><b>{@code confidence} 有锚点 {@code 1} / 合成节点 {@code 0.9}</b>：Java 侧不能写三元
 *       {@code cond ? 1 : 0.9}，int 会被提升成 double 从而输出 {@code 1.0}；</li>
 *   <li><b>合成节点的 {@code provenance.rowNumber} 是 {@code null}</b>（不是 0、不是省略），
 *       {@code mode} 恒 {@code 'path-tree'}、{@code sourceChunk} 恒空串。</li>
 * </ul>
 */
@DisplayName("路径前缀建树：buildDocumentFromPathTree 的 74 个用例")
class PathTreeMapperTest {

    private static final String SECTION = "pathTree";

    @AfterAll
    static void guard() {
        SourceBuildGolden.assertSectionSize(SECTION);
        SourceBuildGolden.assertSectionCovered(SECTION);
    }

    private void assertCase(String name) {
        SourceBuildGolden.assertCase(SECTION, name,
                IdTreeMapper.buildDocumentFromPathTree(SourceBuildGolden.args(SECTION, name)));
    }

    private JsonNode result(String name) {
        return IdTreeMapper.buildDocumentFromPathTree(SourceBuildGolden.args(SECTION, name));
    }

    private JsonNode document(String name) {
        return result(name).path("document");
    }

    private JsonNode relations(String name) {
        return result(name).path("stats").path("relations");
    }

    /** 取某个用例里指定类型的第一个节点的 {@code properties}。 */
    private JsonNode propertiesOf(String name, String type) {
        for (JsonNode node : document(name).get("nodes")) {
            if (type.equals(node.path("type").asText())) {
                return node.get("properties");
            }
        }
        throw new AssertionError(name + " 里没有 " + type + " 节点");
    }

    @Test
    @DisplayName("入口守卫：columns 缺 idColumn / pathColumn 一律返回 {document:null, stats:{error:…}}")
    void columnsGuard() {
        List.of("columnsRequired", "columnsNull", "missingIdColumn", "missingPathColumn",
                "emptyColumnsObject", "optionsUndefined", "rowsMissing", "rowsEmpty")
                .forEach(this::assertCase);
        for (String name : List.of("columnsRequired", "columnsNull", "missingIdColumn",
                "missingPathColumn", "emptyColumnsObject", "optionsUndefined")) {
            assertThat(Json.write(result(name)))
                    .as("%s 的失败产物", name)
                    .isEqualTo("{\"document\":null,\"stats\":{\"error\":\"PATH_TREE_COLUMNS_REQUIRED\"}}");
        }
        // rows 缺失 / 为空不算失败：列映射合法就返回一份空文档
        assertThat(document("rowsMissing").get("nodes")).isEmpty();
        assertThat(result("rowsEmpty").path("stats").path("nodeCount").asInt()).isZero();
    }

    @Test
    @DisplayName("模板对齐：主标签字段的三级回落 title → name → fields[0].key → 'name'")
    void templateAlignment() {
        List.of("basicThreeLevel", "noTemplate", "templateOmitted", "templateMinimalFields",
                "templatePrimaryFallsBackToName", "templatePrimaryFallsBackToFirstField",
                "templatePrimaryFallsBackToNameWhenNoFields", "templateNodeTypesNotArray",
                "templateUndeclaredTypeUsesDefaultDeclared").forEach(this::assertCase);
        // 模板缺 node_types / node_types 不是数组都不抛：declaredByType 为空 ⇒ 只写默认字段集
        assertThat(document("templateNodeTypesNotArray").get("nodes")).isNotEmpty();
        assertThat(document("noTemplate").path("template_ref").isNull())
                .as("没有模板时 template_ref 是 null")
                .isTrue();
    }

    @Test
    @DisplayName("节点类型：无父是 ROOT、无子是 LEAF、深度 1 是 DOMAIN、更深是 CATEGORY")
    void nodeTypesByDepth() {
        List.of("nodeTypeDepthOneIsDomain", "intentLeafDefault").forEach(this::assertCase);
        assertThat(result("nodeTypeDepthOneIsDomain").path("stats").path("typeCounts"))
                .as("四级路径 甲/甲>乙/甲>乙>丙/甲>乙>丙>丁 各得一个类型")
                .isEqualTo(Json.read("{\"ROOT\":1,\"DOMAIN\":1,\"CATEGORY\":1,\"LEAF\":1}"));
    }

    @Test
    @DisplayName("意图判定：intent = !hasChildren || explicit === true ⇒ 叶子恒意图，显式列只管非叶子")
    void intentDecision() {
        List.of("intentExplicitTrueOnNonLeaf", "intentExplicitFalseOnLeafIsIgnored",
                "intentExplicitFalseOnNonLeaf", "intentSynthesizedNonLeafIsFalse").forEach(this::assertCase);
        // ⚠ 反直觉：叶子上写「否」被 !hasChildren 短路掉 ⇒ 仍算意图
        assertThat(result("intentExplicitFalseOnLeafIsIgnored").path("stats").path("intentCount").asInt())
                .as("叶子 + 显式「否」⇒ intentCount 仍是 1")
                .isEqualTo(1);
        // 显式「否」只在非叶子上生效：DOMAIN 甲>乙 不算，LEAF 甲>乙>丙 算
        assertThat(result("intentExplicitFalseOnNonLeaf").path("stats").path("intentCount").asInt())
                .as("非叶子 + 显式「否」⇒ 只有叶子计入")
                .isEqualTo(1);
        assertThat(result("intentExplicitTrueOnNonLeaf").path("stats").path("intentCount").asInt())
                .as("非叶子 + 显式「是」⇒ DOMAIN 与 LEAF 都计入")
                .isEqualTo(2);
        // 合成的非叶子（甲>乙）没有显式列 ⇒ 非意图；合成的叶子仍算意图
        assertThat(result("intentSynthesizedNonLeafIsFalse").path("stats").path("intentCount").asInt())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("ROOT 永不挂场景块：v4 模板给 DOMAIN/CATEGORY/LEAF 都声明了 scenes，唯独 ROOT 没有")
    void rootNeverGetsScenes() {
        assertCase("rootNeverGetsScenes");
        for (JsonNode node : document("rootNeverGetsScenes").get("nodes")) {
            if ("ROOT".equals(node.path("type").asText())) {
                assertThat(node.path("properties").has("scenes"))
                        .as("ROOT 节点的 properties 里不应有 scenes")
                        .isFalse();
            }
        }
        assertThat(result("rootNeverGetsScenes").path("stats").path("sceneCount").asInt())
                .as("只有那个 LEAF 挂了场景")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("场景块：scenes 是「单元素数组的 JSON 串」，sceneType 靠名称推断，bindings 只在有能力码时出现")
    void sceneBlocks() {
        List.of("scenesRequireTemplateDeclaration", "sceneIsJsonStringOfSingleElementArray",
                "sceneTypeInference", "sceneStillEmittedForExplicitlyFalseLeaf",
                "sceneOmittedForNonIntentNonLeaf", "sceneBindingsOnlyWhenCapability").forEach(this::assertCase);
        JsonNode scenes = null;
        for (JsonNode node : document("sceneIsJsonStringOfSingleElementArray").get("nodes")) {
            if (node.path("properties").has("scenes")) {
                scenes = node.get("properties").get("scenes");
            }
        }
        assertThat(scenes).as("存在带场景块的节点").isNotNull();
        assertThat(scenes.isTextual()).as("scenes 是字符串，不是数组（前端再 JSON.parse）").isTrue();
        JsonNode parsed = Json.read(scenes.asText());
        assertThat(parsed).as("解析出来是单元素数组").hasSize(1);
        assertThat(parsed.get(0).path("scene_type").asText()).as("sceneType 由功能名推断").isEqualTo("QUERY");
        assertThat(parsed.get(0).path("_inferred"))
                .as("_inferred 记下哪些字段是推断出来的")
                .isEqualTo(Json.read("[\"scene_type\"]"));
        assertThat(parsed.get(0).path("execution_binding").path("apiOrWorkflowId").asText())
                .as("能力码进 execution_binding").isEqualTo("CAP001");
        // 六个功能名各推断出一种 scene_type，六个叶子都挂上场景
        assertThat(result("sceneTypeInference").path("stats").path("sceneCount").asInt()).isEqualTo(6);
        // ⚠ 没有模板 ⇒ declaredByType 为空 ⇒ 默认声明集不含 scenes ⇒ 意图行也建不出场景块
        assertThat(result("scenesRequireTemplateDeclaration").path("stats").path("intentCount").asInt())
                .as("intentCount 照计").isEqualTo(1);
        assertThat(result("scenesRequireTemplateDeclaration").path("stats").path("sceneCount").asInt())
                .as("sceneCount 为 0").isZero();
        // 叶子上写「否」照样挂场景（叶子恒意图）
        assertThat(result("sceneStillEmittedForExplicitlyFalseLeaf").path("stats").path("sceneCount").asInt())
                .isEqualTo(1);
        // 真正省略的是「非叶子 + 显式否」：同表里 LEAF 挂、DOMAIN 不挂
        assertThat(result("sceneOmittedForNonIntentNonLeaf").path("stats").path("sceneCount").asInt())
                .isEqualTo(1);
        for (JsonNode node : document("sceneOmittedForNonIntentNonLeaf").get("nodes")) {
            assertThat(node.path("properties").has("scenes"))
                    .as("%s 是否挂场景", node.path("type").asText())
                    .isEqualTo("LEAF".equals(node.path("type").asText()));
        }
        // bindings 只在能力码非空时出现：C1 无能力码 ⇒ 场景里没有 bindings 键
        List<Boolean> hasBindings = new ArrayList<>();
        for (JsonNode node : document("sceneBindingsOnlyWhenCapability").get("nodes")) {
            JsonNode value = node.path("properties").path("scenes");
            if (value.isTextual()) {
                hasBindings.add(Json.read(value.asText()).get(0).has("bindings"));
            }
        }
        assertThat(hasBindings).as("两个意图叶子：无能力码的不挂 bindings，有能力码的挂")
                .containsExactly(false, true);
    }

    @Test
    @DisplayName("能力注册表：落在 metadata.v4ResourceRegistries.capabilities，停用词不登记")
    void capabilityRegistry() {
        List.of("capabilityRegistry", "capabilityRegistryTitleFromNodeName",
                "capabilitySourceFallsBackToDefaultColumn", "capabilityStopwordsDoNotRegister",
                "capabilitySemicolonIsNotASeparator", "capabilityReferencedByUsesRawCellId")
                .forEach(this::assertCase);
        JsonNode registry = document("capabilitySourceFallsBackToDefaultColumn")
                .path("metadata").path("v4ResourceRegistries");
        assertThat(registry.path("capabilities")).hasSize(1);
        assertThat(registry.path("faqs")).as("faqs / policies 恒在，即使是空数组").isEmpty();
        assertThat(registry.path("policies")).isEmpty();
        List<String> keys = new ArrayList<>();
        registry.path("capabilities").get(0).fieldNames().forEachRemaining(keys::add);
        assertThat(keys).as("⚠ source 排在 kind 之后、referencedBy 之前")
                .containsExactly("id", "title", "kind", "source", "referencedBy");
        assertThat(registry.path("capabilities").get(0).path("source").asText())
                .as("source = 'source-table:' + (columns.capabilityColumn || '业务功能ID')")
                .isEqualTo("source-table:业务功能ID");
        // referencedBy 推的是**行的原始 funcId**（node.funcId 只在 ID 合法时才被赋值），
        // 且 title 取**首次**引用该码的节点名；同一个码被两行引用 ⇒ 去重后只登记一次、referencedBy 收两个
        JsonNode deduped = document("capabilityRegistry").path("metadata")
                .path("v4ResourceRegistries").path("capabilities");
        assertThat(deduped).as("CAP1 被两行引用但只登记一次，CAP2 只被第二行引用").hasSize(2);
        assertThat(deduped.get(0).get("id").asText()).isEqualTo("CAP1");
        assertThat(deduped.get(0).get("referencedBy"))
                .as("referencedBy 按行序收集原始 funcId")
                .isEqualTo(Json.read("[\"K1\",\"K2\"]"));
        assertThat(deduped.get(0).get("title").asText()).as("title 取首次引用该码的节点名").isEqualTo("乙");
        // 停用词（无 / - / n/a）被 filterCapRefs 滤掉，只剩 CAP1 登记
        JsonNode stopped = document("capabilityStopwordsDoNotRegister")
                .path("metadata").path("v4ResourceRegistries").path("capabilities");
        assertThat(stopped).as("四个码里只有 CAP1 活下来").hasSize(1);
        assertThat(stopped.get(0).get("id").asText()).isEqualTo("CAP1");
        assertThat(result("capabilityStopwordsDoNotRegister").path("stats").path("capabilityCount").asInt())
                .as("capabilityCount 只数登记成功的").isEqualTo(1);
        // ⚠ 能力码走 splitComma（不像 keywords 那族走分号）⇒ '无;-' 是**一个** token，
        // 既不等于停用词 '无' 也不等于 '-'，于是整串被登记
        assertThat(document("capabilitySemicolonIsNotASeparator")
                .path("metadata").path("v4ResourceRegistries").path("capabilities").get(0).get("id").asText())
                .as("分号不是能力码的分隔符")
                .isEqualTo("无;-");
        // ⚠ referencedBy 推的是 record.funcId（**原始单元格值**）而不是 node.funcId：
        // ID 非法时 node.funcId 停在 ''（锚点判定没过），record.funcId 仍是那个非法串
        assertThat(document("capabilityReferencedByUsesRawCellId")
                .path("metadata").path("v4ResourceRegistries").path("capabilities").get(0).get("referencedBy"))
                .as("非法 ID 原样进 referencedBy")
                .isEqualTo(Json.read("[\"bad id\"]"));
    }

    @Test
    @DisplayName("节点 ID / confidence / has_child 边：种子是路径，锚点行 1、合成节点 0.9")
    void nodeIdsConfidenceAndEdges() {
        List.of("nodeIdAndConfidence", "nodeIdUsesFuncIdAnchor", "invalidFuncIdDoesNotAnchor",
                "hasChildEdges").forEach(this::assertCase);
        for (JsonNode node : document("nodeIdAndConfidence").get("nodes")) {
            JsonNode confidence = node.get("confidence");
            boolean synthesized = node.path("provenance").path("rowNumber").isNull();
            assertThat(confidence.isIntegralNumber() || confidence.isDouble())
                    .as("confidence 是数字").isTrue();
            if (synthesized) {
                assertThat(confidence.asDouble()).as("合成节点 confidence").isEqualTo(0.9D);
            } else {
                assertThat(confidence.asDouble()).as("有锚点行 confidence").isEqualTo(1.0D);
            }
        }
        // ⚠ 数字形态：有锚点的 confidence 必须写成 `1`，不是 `1.0`（Node 的 JSON.stringify 口径）
        assertThat(Json.write(document("nodeIdAndConfidence")))
                .as("整值 confidence 不带小数点")
                .contains("\"confidence\":1,")
                .contains("\"confidence\":0.9");
        // has_child 边的 ID 只由**子**路径决定：同一个父亲下的两条边 ID 不同
        List<String> edgeIds = new ArrayList<>();
        document("hasChildEdges").get("edges")
                .forEach(edge -> edgeIds.add(edge.get("id").asText()));
        assertThat(edgeIds).as("边 ID 互不相同").doesNotHaveDuplicates();
        assertThat(edgeIds).allSatisfy(id -> assertThat(id).startsWith("edge:has_child:"));
    }

    @Test
    @DisplayName("语义关系边：same_as / confusable_with 的双向去重、自环计数、说明与可解析目标数对齐")
    void semanticRelations() {
        List.of("relationSameAsById", "relationSameAsByPath", "relationUndirectedPairDeduped",
                "relationSelfLoopCounted", "relationUnresolvedCounted", "relationConfusableWithNote",
                "relationConfusableNoteAlignedByCellOrder", "relationNoteUnmatched",
                "relationNoteUnmatchedWithOneResolved", "relationSameTargetDedupedPerRow",
                "relationConfusableSameTargetDeduped", "relationBranchRequiresColumns",
                "relationPathResolutionUsesFullSegmentMatch", "relationPathFallbackRequiresExactMatch")
                .forEach(this::assertCase);
        // ⚠ 台账 #182：路径树的 unresolved / ambiguous **恒为 0**（精确匹配 ⇒ 没有这两种出口），
        // 但键必须在——stats.relations 的六键形状是契约
        assertThat(relations("relationUnresolvedCounted").path("unresolved").asInt())
                .as("解析不到的目标不计 unresolved").isZero();
        assertThat(relations("relationNoteUnmatched").path("ambiguous").asInt()).isZero();
        // 自环计入 selfLoop，不建边
        assertThat(relations("relationSelfLoopCounted").path("selfLoop").asInt()).isEqualTo(1);
        assertThat(relations("relationSelfLoopCounted").path("same_as").asInt()).isZero();
        // 说明条数 > 可解析目标数 ⇒ 差额计入 noteUnmatched（比的是「去重之前」的目标数）
        assertThat(relations("relationNoteUnmatched").path("noteUnmatched").asInt()).isEqualTo(3);
        assertThat(relations("relationNoteUnmatchedWithOneResolved").path("noteUnmatched").asInt())
                .as("三条说明对一个可解析目标 ⇒ 差额 2")
                .isEqualTo(2);
        // 路径兜底是「整串 segments 精确匹配」，不是自根逐段下走：
        // '甲>不存在' 的首段 '甲' 确实是个节点，但整串匹配不到 ⇒ 不建边
        assertThat(relations("relationPathFallbackRequiresExactMatch").path("same_as").asInt())
                .as("整串匹配不到 ⇒ 不退回首段")
                .isZero();
        assertThat(document("relationPathFallbackRequiresExactMatch").get("edges"))
                .as("只剩两条 has_child")
                .hasSize(2);
        // 四个关系列一个都没声明 ⇒ 整段跳过，即使 record 里有值也建不出边
        assertThat(relations("relationBranchRequiresColumns").path("same_as").asInt()).isZero();
        assertThat(document("relationBranchRequiresColumns").get("edges"))
                .as("只剩 has_child 边")
                .allSatisfy(edge -> assertThat(edge.get("type").asText()).isEqualTo("has_child"));
    }

    @Test
    @DisplayName("relations 六键的键序与「unresolved / ambiguous 恒 0」是全局不变量（扫全部 66 例）")
    void relationsShapeIsInvariant() {
        for (String name : SourceBuildGolden.names(SECTION)) {
            JsonNode relations = relations(name);
            if (relations.isMissingNode()) {
                continue; // 列映射守卫那几例没有 stats.relations
            }
            List<String> keys = new ArrayList<>();
            relations.fieldNames().forEachRemaining(keys::add);
            assertThat(keys).as("%s 的 relations 键序", name)
                    .containsExactly("same_as", "confusable_with", "unresolved", "selfLoop",
                            "ambiguous", "noteUnmatched");
            assertThat(relations.path("unresolved").asInt()).as("%s 的 unresolved", name).isZero();
            assertThat(relations.path("ambiguous").asInt()).as("%s 的 ambiguous", name).isZero();
        }
    }

    @Test
    @DisplayName("skippedRows 的两个来源：路径为空、同一路径多行（保留首行）")
    void skippedRows() {
        List.of("skippedRowsEmptyPath", "skippedRowsDuplicatePath").forEach(this::assertCase);
        assertThat(result("skippedRowsEmptyPath").path("stats").path("skippedRows").asInt()).isEqualTo(1);
        assertThat(result("skippedRowsDuplicatePath").path("stats").path("skippedRows").asInt()).isEqualTo(1);
        assertThat(document("skippedRowsDuplicatePath").get("nodes"))
                .as("重复路径只留一个节点").hasSize(2);
    }

    @Test
    @DisplayName("文档身份：document_id = 'path-tree:' + sha1(fileName + ':' + 节点数)[:10] ⇒ 与节点数绑定")
    void documentIdentity() {
        List.of("documentIdDependsOnNodeCount", "documentIdSameFileDifferentRows", "fileNameDefault",
                "fileNameCoerced", "sheetNameDefaultEmpty").forEach(this::assertCase);
        String oneNode = document("documentIdDependsOnNodeCount").get("document_id").asText();
        String twoNodes = document("documentIdSameFileDifferentRows").get("document_id").asText();
        assertThat(oneNode).as("document_id 的形状").matches("path-tree:[0-9a-f]{10}");
        assertThat(twoNodes).as("同一个 fileName、节点数不同 ⇒ document_id 不同")
                .isNotEqualTo(oneNode);
        // fileName 缺省回落 'path-tree-source'，非字符串走 text() 强制成串
        assertThat(document("fileNameDefault").path("metadata").path("sourceFileName").asText())
                .isEqualTo("path-tree-source");
        assertThat(document("fileNameCoerced").path("metadata").path("sourceFileName").asText())
                .as("数字 fileName 被 text() 成 '123'")
                .isEqualTo("123");
        assertThat(document("sheetNameDefaultEmpty").path("metadata").path("sheetName").asText()).isEmpty();
    }

    @Test
    @DisplayName("asset_id 与 template_ref：asset_id 取 template_id 否则 'path-tree'；模板缺 id/version 时 template_ref 是 {}")
    void assetIdAndTemplateRef() {
        List.of("assetIdFromTemplate", "assetIdFallbackPathTree", "templateRefShape",
                "templateRefKeysFromTemplateEvenWhenMissing").forEach(this::assertCase);
        assertThat(document("assetIdFromTemplate").get("asset_id").asText())
                .isEqualTo("intent-graph-v4");
        assertThat(document("assetIdFallbackPathTree").get("asset_id").asText()).isEqualTo("path-tree");
        assertThat(document("assetIdFallbackPathTree").path("template_ref").isNull()).isTrue();
        assertThat(Json.write(document("templateRefShape").get("template_ref")))
                .as("template_ref 的两键").isEqualTo("{\"template_id\":\"tpl\",\"template_version\":\"9.9.9\"}");
        // ⚠ 模板存在但缺 id/version ⇒ 两个 undefined 键被 JSON.stringify 丢掉，产物是 {}（不是 null）
        assertThat(Json.write(document("templateRefKeysFromTemplateEvenWhenMissing").get("template_ref")))
                .as("template 存在但缺 id/version")
                .isEqualTo("{}");
    }

    @Test
    @DisplayName("stats 九键的键序、typeCounts 的插入序、provenance 形状、按需落键的三组属性")
    void statsProvenanceAndProperties() {
        List.of("statsTypeCountsInsertionOrder", "provenanceShape", "menuAndScopeIn",
                "descriptionOmittedWhenEmpty", "descriptionEmittedWhenPresent",
                "navigationTermsOmittedWhenEmpty", "navigationTermsEmittedWhenPresent",
                "funcIdOmittedForSynthesized", "fullRun").forEach(this::assertCase);
        List<String> statKeys = new ArrayList<>();
        result("statsTypeCountsInsertionOrder").path("stats").fieldNames().forEachRemaining(statKeys::add);
        assertThat(statKeys).as("⚠ stats 的九键必须按 Node 字面量顺序一次写齐")
                .containsExactly("nodeCount", "edgeCount", "skippedRows", "synthesizedNodes",
                        "typeCounts", "intentCount", "sceneCount", "capabilityCount", "relations");
        List<String> typeKeys = new ArrayList<>();
        result("statsTypeCountsInsertionOrder").path("stats").path("typeCounts")
                .fieldNames().forEachRemaining(typeKeys::add);
        assertThat(typeKeys).as("typeCounts 按 pathOrder 首次出现序，不是按字母序")
                .containsExactly("LEAF", "DOMAIN", "ROOT");
        // provenance：合成节点 rowNumber 是 null、mode 恒 path-tree、sourceChunk 恒空串
        JsonNode synthesized = null;
        JsonNode anchored = null;
        for (JsonNode node : document("provenanceShape").get("nodes")) {
            if (node.path("provenance").path("rowNumber").isNull()) {
                synthesized = node.get("provenance");
            } else {
                anchored = node.get("provenance");
            }
        }
        assertThat(anchored).as("存在有锚点的节点").isNotNull();
        assertThat(anchored.path("mode").asText()).isEqualTo("path-tree");
        assertThat(anchored.path("sourceChunk").asText()).isEmpty();
        assertThat(anchored.path("source").asText()).isEqualTo("tabular");
        if (synthesized != null) {
            assertThat(synthesized.path("rowNumber").isNull()).as("合成节点 rowNumber 是 null").isTrue();
            assertThat(synthesized.path("mode").asText()).isEqualTo("path-tree");
        }
        // menu = segments.join('>')，scope_in = 祖先名（根节点是 []）
        JsonNode menuNode = document("menuAndScopeIn").get("nodes").get(0);
        assertThat(menuNode.path("properties").path("menu").asText()).isEqualTo("甲>乙>丙");
        // description / navigation_terms 都是「模板声明了该键」+「值非空」双条件才落键
        assertThat(propertiesOf("descriptionOmittedWhenEmpty", "LEAF").has("description"))
                .as("全空白的描述不落键").isFalse();
        assertThat(propertiesOf("descriptionEmittedWhenPresent", "LEAF").path("description").asText())
                .as("非空描述落键").isEqualTo("查询账户余额");
        assertThat(propertiesOf("navigationTermsOmittedWhenEmpty", "LEAF").has("navigation_terms"))
                .as("空关键词不落 navigation_terms").isFalse();
        assertThat(propertiesOf("navigationTermsEmittedWhenPresent", "LEAF").path("navigation_terms"))
                .as("关键词按分号拆成数组")
                .isEqualTo(Json.read("[\"余额\",\"可用余额\"]"));
        // ⚠ func_id 的落键条件是 `declared.has('func_id') && node.funcId`——看的是**ID 非空**，
        // 不是「有没有源表行」。这一例三个节点都有/没有行的组合恰好都缺 ID：
        // 叶子那行只给了路径、没给功能ID，两个中间节点是合成的 ⇒ 三个都没有 func_id
        assertThat(document("funcIdOmittedForSynthesized").get("nodes"))
                .as("没有合法功能ID 的节点一律不落 func_id")
                .allSatisfy(node -> assertThat(node.path("properties").has("func_id")).isFalse());
        // 正面：给了合法功能ID 的行才落 func_id（provenanceShape 的 P1）
        assertThat(document("provenanceShape").get("nodes").get(0).path("properties").path("func_id").asText())
                .as("有锚点的节点落 func_id")
                .isEqualTo("P1");
    }
}
