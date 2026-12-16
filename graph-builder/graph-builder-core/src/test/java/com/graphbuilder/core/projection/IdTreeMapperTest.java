package com.graphbuilder.core.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.source.ApplyGolden;
import com.graphbuilder.core.source.SourceModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ID 树确定性映射，逐段对齐 {@code parity/dump-apply.js} 的 B 段 golden
 * （Node 侧 {@code tools/id-tree-mapper.js}）。
 *
 * <p>这是整条链路里最容易分叉的一环：节点 id 是 {@code <TYPE>:<sha1(功能ID)[0..10]>}，
 * 边 id 又分两套口径（has_child 用节点 id 拼、语义关系边用功能 ID 拼）。任何一处哈希输入或
 * 拼接顺序不同，产出的文档 id / 边 id 全变，历史草稿与 review_status 继承会整体失效。
 *
 * <p>输入一律走 {@link SourceModel#toRows} 的行化产物（而不是手搓表格行），保证「行化 → 建树」
 * 与真实投影链路同构；列名别名段则反过来验证映射器只认 {@code columns} 映射、不依赖列名文本。
 */
@DisplayName("ID 树映射：buildDocumentFromIdTree / 列检测 / 场景类型推断")
class IdTreeMapperTest {

    private static final ApplyGolden GOLDEN = new ApplyGolden();

    private static String segment(String name) {
        return ApplyGolden.segment("idTree", name);
    }

    private static void assertSegment(String name, JsonNode actual) {
        assertThat(ApplyGolden.normalize(Json.write(actual)))
                .as("golden.idTree.%s", name)
                .isEqualTo(ApplyGolden.normalize(segment(name)));
    }

    /** dump 脚本里的 {@code idTree(name, model, extra)}：行化 → 建树，模板缺省给真实模板。 */
    private static ObjectNode idTree(String name, ObjectNode model) {
        return idTree(name, model, null);
    }

    private static ObjectNode idTree(String name, ObjectNode model, ObjectNode extra) {
        ObjectNode prepared = GOLDEN.prepared(model);
        ObjectNode options = Json.obj();
        options.set("rows", prepared.get("rows"));
        options.set("columns", prepared.get("columns"));
        options.set("template", GOLDEN.template());
        options.put("fileName", name + ".xlsx");
        options.put("sheetName", "Sheet1");
        if (extra != null) {
            extra.fields().forEachRemaining(entry -> options.set(entry.getKey(), entry.getValue()));
        }
        return IdTreeMapper.buildDocumentFromIdTree(options);
    }

    // ── 建树主干 ──

    @Test
    @DisplayName("conflict 表：ROOT/DOMAIN/LEAF 类型判定 + has_child 边 + 场景与能力块")
    void conflict() {
        assertSegment("conflict", idTree("conflict", GOLDEN.conflict()));
    }

    @Test
    @DisplayName("relations 表：same_as / confusable_with 语义边（ID 优先、路径兜底、歧义与悬空引用各自出口）")
    void relations() {
        assertSegment("relations", idTree("relations", GOLDEN.relations()));
    }

    @Test
    @DisplayName("capabilities 表：能力注册表、跳转参数与显式意图标记")
    void capabilities() {
        assertSegment("capabilities", idTree("capabilities", GOLDEN.capabilities()));
    }

    @Test
    @DisplayName("dirty 表：重复 ID / 非法 ID / 孤儿父级 / 多根都进 stats，不抛异常")
    void dirty() {
        assertSegment("dirty", idTree("dirty", GOLDEN.dirty()));
    }

    @Test
    @DisplayName("无模板：字段不做「模板声明集」裁剪，兜底字段集生效")
    void noTemplate() {
        ObjectNode extra = Json.obj();
        extra.putNull("template");
        assertSegment("noTemplate", idTree("noTemplate", GOLDEN.conflict(), extra));
    }

    @Test
    @DisplayName("缺 parentIdColumn：直接返回 ID_TREE_COLUMNS_REQUIRED，document 为 null")
    void missingColumns() {
        ObjectNode columns = Json.obj();
        columns.put("idColumn", "功能ID");
        ObjectNode extra = Json.obj();
        extra.set("columns", columns);
        assertSegment("missingColumns", idTree("missingColumns", GOLDEN.conflict(), extra));
    }

    @Test
    @DisplayName("空行集：产出空文档而不是 null（stats 里各计数为 0）")
    void noRows() {
        assertSegment("noRows", idTree("noRows", SourceModel.normalize(ApplyGolden.model(Json.arr()))));
    }

    @Test
    @DisplayName("列名换成历史别名（菜单ID / pid）：映射器只认 columns 映射，节点与边 id 不变")
    void aliasColumns() {
        ObjectNode prepared = GOLDEN.prepared(GOLDEN.conflict());
        ObjectNode columns = ((ObjectNode) prepared.get("columns")).deepCopy();
        columns.put("idColumn", "菜单ID");
        columns.put("parentIdColumn", "pid");
        String idColumn = prepared.get("columns").get("idColumn").asText();
        String parentIdColumn = prepared.get("columns").get("parentIdColumn").asText();
        ArrayNode rows = Json.arr();
        for (JsonNode row : prepared.get("rows")) {
            ObjectNode next = ((ObjectNode) row).deepCopy();
            next.set("菜单ID", row.get(idColumn));
            next.set("pid", row.get(parentIdColumn));
            rows.add(next);
        }
        ObjectNode options = Json.obj();
        options.set("rows", rows);
        options.set("columns", columns);
        options.set("template", GOLDEN.template());
        options.put("fileName", "alias.xlsx");
        assertSegment("aliasColumns", IdTreeMapper.buildDocumentFromIdTree(options));
    }

    @Test
    @DisplayName("关系列名不存在（而不是值为空）：不触发语义边分支——判定看列不看值")
    void withoutRelationColumns() {
        ObjectNode columns = ((ObjectNode) GOLDEN.prepared(GOLDEN.conflict()).get("columns")).deepCopy();
        columns.remove("sameIdColumn");
        columns.remove("samePathColumn");
        columns.remove("confusedIdColumn");
        columns.remove("confusedPathColumn");
        ObjectNode options = Json.obj();
        options.set("rows", GOLDEN.prepared(GOLDEN.relations()).get("rows"));
        options.set("columns", columns);
        options.set("template", GOLDEN.template());
        options.put("fileName", "norel.xlsx");
        assertSegment("withoutRelationColumns", IdTreeMapper.buildDocumentFromIdTree(options));
    }

    // ── 列检测 ──

    @Test
    @DisplayName("detectIdTreeColumns：剥「★人工必填」标记、父列配对优先、未命中列落 null（键仍保留）")
    void detectIdTreeColumns() {
        ArrayNode headers = Json.arr();
        headers.add("功能ID★人工必填");
        headers.add("上级功能ID");
        headers.add("功能名称");
        headers.add("功能菜单路径");
        headers.add("业务功能的关键词组");
        headers.add("易混淆关系说明");
        assertSegment("detectIdTreeColumns", orNull(IdTreeMapper.detectIdTreeColumns(headers)));
    }

    @Test
    @DisplayName("detectIdTreeColumns：没有父列时返回 null（由调用方回退到路径树或 LLM 路径）")
    void detectIdTreeColumnsNoParent() {
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        assertSegment("detectIdTreeColumnsNoParent", orNull(IdTreeMapper.detectIdTreeColumns(headers)));
    }

    @Test
    @DisplayName("detectPathTreeColumns：ID 列 + 路径列成对即可降级，parentIdColumn 显式为 null")
    void detectPathTreeColumns() {
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能菜单路径");
        headers.add("功能名称");
        assertSegment("detectPathTreeColumns", orNull(IdTreeMapper.detectPathTreeColumns(headers)));
    }

    @Test
    @DisplayName("inferSceneType：查询类词优先于 DO（「转账查询」判 QUERY），缺省 QUERY")
    void inferSceneType() {
        ArrayNode result = Json.arr();
        for (String name : new String[]{"余额查询", "转账查询", "解约信用卡", "修改手机号",
                "办理定期存款", "年费说明", "怎么开户", "随手记", ""}) {
            result.add(name + "=" + IdTreeMapper.inferSceneType(name));
        }
        assertSegment("inferSceneType", result);
    }

    private static JsonNode orNull(ObjectNode value) {
        return value == null ? NullNode.getInstance() : value;
    }
}
