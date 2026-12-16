package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code buildFieldLines} 与 Node 的逐字对拍（golden A 段 29 例），外加两条
 * golden <b>表达不出来</b>的 JS 语义。
 *
 * <p>这个函数看着只是「把 map 拼成几行文本」，实际有三处会让 prompt 悄悄变形的口径：
 * <ul>
 *   <li>{@code Object.keys(data || {})} 对<b>非对象</b> {@code data} 的键是下标
 *       （{@code 'abc'} → {@code 0/1/2}），于是「data 被上游写成了字符串」会让模型
 *       逐字符审核，而不是报错——两侧必须同样「不报错」；</li>
 *   <li>数组值走 {@code join(', ')}（对象元素成 {@code [object Object]}），
 *       而对象值走 {@code JSON.stringify}（数字用 JS 字面量）；</li>
 *   <li>{@code raw} 只在<b>回落分支</b>被排除：显式传 {@code fieldKeys:['raw']} 时它照样进 prompt。</li>
 * </ul>
 */
@DisplayName("node-review：buildFieldLines 对拍（golden A 段）")
class NodeReviewFieldLinesTest {

    @Test
    @DisplayName("golden A 段 29 例逐字对齐 Node 的 buildFieldLines")
    void fieldLinesMatchNodeGolden() {
        NodeReviewGolden.assertSectionSize();
        for (String name : NodeReviewGolden.names()) {
            JsonNode record = NodeReviewGolden.record(name);
            String actual = NodeReview.fieldLines(
                    NodeReviewGolden.arg(record, "data"),
                    NodeReviewGolden.arg(record, "fieldKeys"));
            assertThat(actual)
                    .as("fieldLines.%s（data=%s fieldKeys=%s）", name,
                            record.path("data").asText(), record.path("fieldKeys").asText())
                    .isEqualTo(record.path("result").asText());
            NodeReviewGolden.markCovered(name);
        }
        NodeReviewGolden.assertSectionCovered();
    }

    /**
     * golden 表达不出来的一条：JS 对象把「数组索引样式」的键<b>规范化</b>到最前且数值升序，
     * 于是 {@code { z:'1', 2:'b', a:'3', 1:'a' }} 这个字面量在 V8 里的插入序<b>已经是</b>
     * {@code 1,2,z,a}——生成器写出的 JSON 也就带不出「敌意插入序」。
     *
     * <p>Jackson 的 {@code ObjectNode} 用 {@code LinkedHashMap}，插入序是<b>原样保留</b>的，
     * 所以这条只能在这里手工构造：{@code z,2,a,1} 进去，出来仍必须是 {@code 1,2,z,a}。
     * 少了 {@link com.graphbuilder.core.json.JsonValues#jsObjectKeys} 的规范化，
     * 上游用非规范序拼出的 {@code data} 会让 prompt 行序与 Node 分叉，而 golden 一片绿。
     */
    @Test
    @DisplayName("数组索引样式的键无论插入序都排在最前且数值升序")
    void integerLikeKeysAreCanonicalizedRegardlessOfInsertionOrder() {
        ObjectNode data = Json.obj();
        data.put("z", "1");
        data.put("2", "b");
        data.put("a", "3");
        data.put("1", "a");
        assertThat(NodeReview.fieldLines(data, Json.arr()))
                .isEqualTo(NodeReviewGolden.record("integerLikeKeysCanonicalized").path("result").asText())
                .isEqualTo("- 1：a\n- 2：b\n- z：1\n- a：3");
    }

    /**
     * 刻意比 Node 宽松的一处（docs/03-parity-testing.md §7.20 #206）：模板的
     * {@code node_types} / {@code edge_types} 是<b>真值但不是数组</b>时，Node 会在
     * {@code types.find(...)} 上抛 TypeError，而 {@code handleNodeReview} 外层那个
     * {@code try/catch} 正好把它接成 {@code 404 {error:"types.find is not a function"}}。
     *
     * <p>Java 折成空串（模板小节整个从 prompt 里消失、审核继续）。理由：这条只在有人
     * 手改磁盘上的 template.json 时才可达（注册通道的 {@code validateTemplateShape}
     * 要求 {@code node_types} 是非空数组），而 Node 那边泄露的是 V8 的内部文案——
     * 逐字复刻它既不可能也没有意义。这里把它钉住，免得后来的重构悄悄改成抛异常。
     */
    @Test
    @DisplayName("模板的 *_types 不是数组时折成空串（Node 会 404 泄露 V8 文案）")
    void nonArrayTypeListDegradesToEmptySpec() {
        JsonNode template = Json.read("{\"node_types\":\"oops\",\"edge_types\":7}");
        JsonNode element = Json.read("{\"kind\":\"node\",\"id\":\"n1\",\"data\":{\"nodeType\":\"INTENT\"}}");
        assertThat(NodeReview.templateFieldSpec(template, "node", element)).isEmpty();
        assertThat(NodeReview.templateFieldSpec(template, "edge", element)).isEmpty();
        assertThat(NodeReview.templateFieldSpec(Json.read("[]"), "node", element)).isEmpty();
        assertThat(NodeReview.templateFieldSpec(Json.read("\"text\""), "node", element)).isEmpty();
        assertThat(NodeReview.templateFieldSpec(null, "node", element)).isEmpty();
    }
}
