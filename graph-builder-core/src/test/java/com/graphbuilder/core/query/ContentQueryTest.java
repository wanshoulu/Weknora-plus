package com.graphbuilder.core.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内容级查询：{@code GET /assets/:id/content} 与 {@code /entities/:nodeId} 的纯函数部分。
 *
 * <p>夹具 {@code fixtures/content.v1.json} / {@code content.v2.json} 与
 * {@code graph-builder-server} 那份逐字节相同，golden 是 Node 版路由在同一份夹具上的实跑输出
 * （驱动方式见 docs/03-parity-testing.md §3.4）。夹具刻意塞了这些边界：
 * 缺 {@code type} 的节点、重复 id、{@code properties} 里全为假值的四个检索字段、
 * 数组/对象型属性、自环边、中英混排关键字。
 */
@DisplayName("内容查询：检索 / 分页 / 类型分布 / 单实体详情")
class ContentQueryTest {

    private static final String ASSET = "asset-c";
    private static final String V1 = "org-graph-v1";
    private static final String V2 = "org-graph-v2";

    /** Node: GET /assets/asset-c/content（无参 → active=v2，limit 缺省 50）。 */
    private static final String CONTENT_DEFAULT = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"total\":7,\"matched\":7,\"typeCounts\":{\"ROOT\":2,\"LEAF\":3,\"undefined\":1,\"SCENE\":1},"
            + "\"nodes\":[{\"id\":\"ROOT:aaa111\",\"type\":\"ROOT\",\"properties\":{\"name\":\"根节点\","
            + "\"title\":\"Root\",\"node_role\":\"root\"}},{\"id\":\"LEAF:bbb222\",\"type\":\"LEAF\","
            + "\"properties\":{\"name\":\"查询余额 API v2\",\"label\":\"余额\",\"priority\":3}},"
            + "{\"id\":\"LEAF:ddd444\",\"properties\":{\"name\":\"无类型节点\"}},{\"id\":\"LEAF:eee555\","
            + "\"type\":\"LEAF\",\"properties\":{\"name\":\"\",\"title\":null,\"label\":0,\"description\":false}},"
            + "{\"id\":\"ROOT:aaa111\",\"type\":\"ROOT\",\"properties\":{\"name\":\"重复ID后写\"}},"
            + "{\"id\":\"LEAF:fff666\",\"type\":\"SCENE\",\"properties\":{\"name\":[\"数组\",\"属性\"],"
            + "\"title\":{\"k\":\"v\"}}},{\"id\":\"LEAF:ggg777\",\"type\":\"LEAF\",\"properties\":"
            + "{\"name\":\"新增节点\",\"priority\":1}}],\"offset\":0,\"limit\":50}";

    /** Node: ?q=api —— 大小写不敏感，命中面含 properties.description。 */
    private static final String CONTENT_Q_API = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"total\":7,\"matched\":1,\"typeCounts\":{\"ROOT\":2,\"LEAF\":3,\"undefined\":1,\"SCENE\":1},"
            + "\"nodes\":[{\"id\":\"LEAF:bbb222\",\"type\":\"LEAF\",\"properties\":{\"name\":\"查询余额 API v2\","
            + "\"label\":\"余额\",\"priority\":3}}],\"offset\":0,\"limit\":50}";

    /** Node: ?type=LEAF&limit=2&offset=1 —— 类型过滤先于分页，matched 是过滤后的全量。 */
    private static final String CONTENT_TYPE_PAGE = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"total\":7,\"matched\":3,\"typeCounts\":{\"ROOT\":2,\"LEAF\":3,\"undefined\":1,\"SCENE\":1},"
            + "\"nodes\":[{\"id\":\"LEAF:eee555\",\"type\":\"LEAF\",\"properties\":{\"name\":\"\",\"title\":null,"
            + "\"label\":0,\"description\":false}},{\"id\":\"LEAF:ggg777\",\"type\":\"LEAF\",\"properties\":"
            + "{\"name\":\"新增节点\",\"priority\":1}}],\"offset\":1,\"limit\":2}";

    /** Node: ?limit=-5 —— slice(0, -5) 从尾部倒数，7 条里取前 2 条。 */
    private static final String CONTENT_NEGATIVE_LIMIT = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"total\":7,\"matched\":7,\"typeCounts\":{\"ROOT\":2,\"LEAF\":3,\"undefined\":1,\"SCENE\":1},"
            + "\"nodes\":[{\"id\":\"ROOT:aaa111\",\"type\":\"ROOT\",\"properties\":{\"name\":\"根节点\","
            + "\"title\":\"Root\",\"node_role\":\"root\"}},{\"id\":\"LEAF:bbb222\",\"type\":\"LEAF\","
            + "\"properties\":{\"name\":\"查询余额 API v2\",\"label\":\"余额\",\"priority\":3}}],"
            + "\"offset\":0,\"limit\":-5}";

    /** Node: GET /assets/asset-c/entities/ROOT:aaa111（重复 id 取首个，自环外的两个方向都算邻居）。 */
    private static final String ENTITY_ROOT = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"node\":{\"id\":\"ROOT:aaa111\",\"type\":\"ROOT\",\"x\":99,\"y\":77,\"properties\":"
            + "{\"name\":\"根节点\",\"title\":\"Root\",\"node_role\":\"root\"}},\"degree\":2,"
            + "\"edges\":[{\"id\":\"e1\",\"type\":\"has_child\",\"source\":\"ROOT:aaa111\","
            + "\"target\":\"LEAF:bbb222\",\"properties\":{\"weight\":1}},{\"id\":\"e5\",\"type\":\"same_as\","
            + "\"source\":\"LEAF:fff666\",\"target\":\"ROOT:aaa111\"}],\"neighbors\":[{\"id\":\"LEAF:bbb222\","
            + "\"type\":\"LEAF\",\"properties\":{\"name\":\"查询余额 API v2\",\"label\":\"余额\",\"priority\":3}},"
            + "{\"id\":\"LEAF:fff666\",\"type\":\"SCENE\",\"properties\":{\"name\":[\"数组\",\"属性\"],"
            + "\"title\":{\"k\":\"v\"}}}]}";

    /** Node: GET /assets/asset-c/entities/LEAF:ddd444（自环边：degree=1，但自己不算自己的邻居）。 */
    private static final String ENTITY_SELF_LOOP = "{\"assetId\":\"asset-c\",\"version\":\"org-graph-v2\","
            + "\"node\":{\"id\":\"LEAF:ddd444\",\"properties\":{\"name\":\"无类型节点\"}},\"degree\":1,"
            + "\"edges\":[{\"id\":\"e3\",\"type\":\"has_child\",\"source\":\"LEAF:ddd444\","
            + "\"target\":\"LEAF:ddd444\",\"properties\":{}}],\"neighbors\":[]}";

    @Test
    @DisplayName("content：无参默认（limit 50 / offset 0）与 Node 逐字节一致，缺 type 的节点落成键 undefined")
    void contentDefaultMatchesNodeGolden() throws IOException {
        ObjectNode result = ContentQuery.content(ASSET, V2, document("content.v2.json"), ContentQuery.Options.none());

        assertThat(Json.write(result)).isEqualTo(CONTENT_DEFAULT);
    }

    @Test
    @DisplayName("content：关键字大小写不敏感，命中面是 [id,name,title,label,description] 的拼接")
    void contentKeywordIsCaseInsensitive() throws IOException {
        JsonNode document = document("content.v2.json");

        assertThat(Json.write(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options("api", null, null, null)))).isEqualTo(CONTENT_Q_API);
        assertThat(Json.write(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options("API", null, null, null)))).isEqualTo(CONTENT_Q_API);
        // v2 已删掉「跨行转账 API 说明」那条，中文关键字在 v1 上才命中 description
        assertThat(ContentQuery.content(ASSET, V1, document("content.v1.json"),
                new ContentQuery.Options("跨行转账", null, null, null)).get("matched").asInt()).isEqualTo(1);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options("转账", null, null, null)).get("matched").asInt()).isZero();
    }

    @Test
    @DisplayName("content：四个检索字段全为假值时只剩 id 参与匹配（filter(Boolean) 不会多出空格）")
    void contentSkipsFalsySearchFields() throws IOException {
        JsonNode document = document("content.v2.json");

        // LEAF:eee555 的 name='' / title=null / label=0 / description=false 全被 filter(Boolean) 丢掉
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options("leaf:eee555", null, null, null)).get("matched").asInt()).isEqualTo(1);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options("  ", null, null, null)).get("matched").asInt()).isEqualTo(7);
    }

    @Test
    @DisplayName("content：type 过滤是严格比较 + 服务端分页，matched 与 nodes 分别统计")
    void contentFiltersByTypeAndPaginates() throws IOException {
        JsonNode document = document("content.v2.json");

        assertThat(Json.write(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, "LEAF", "2", "1")))).isEqualTo(CONTENT_TYPE_PAGE);
        // 数字型 type 不等于同形字符串：SCENE 只有一条
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, "SCENE", null, null)).get("matched").asInt()).isEqualTo(1);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, "不存在的类型", null, null)).get("matched").asInt()).isZero();
    }

    @Test
    @DisplayName("content：limit/offset 走 JS 的 parseInt(x)||默认 与 Array#slice 语义")
    void contentParsesPagingLikeJs() throws IOException {
        JsonNode document = document("content.v2.json");

        // parseInt('0') || 50 → 50；parseInt('abc') || 50 → 50
        assertThat(Json.write(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "0", null)))).isEqualTo(CONTENT_DEFAULT);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "abc", "-3")).get("limit").asInt()).isEqualTo(50);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "abc", "-3")).get("offset").asInt()).isZero();
        // parseInt('2px') → 2；上限 200
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "2px", null)).get("nodes").size()).isEqualTo(2);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "9999", null)).get("limit").asInt()).isEqualTo(200);
        // 负 limit → slice(0, -5) 取前 2 条；offset 越界 → 空页但 matched 仍是全量
        assertThat(Json.write(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, "-5", null)))).isEqualTo(CONTENT_NEGATIVE_LIMIT);
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, null, "100")).get("nodes").size()).isZero();
        assertThat(ContentQuery.content(ASSET, V2, document,
                new ContentQuery.Options(null, null, null, "100")).get("matched").asInt()).isEqualTo(7);
    }

    @Test
    @DisplayName("entity：重复 id 取首个匹配，出边与入边都计入 degree")
    void entityMatchesNodeGolden() throws IOException {
        ObjectNode result = ContentQuery.entity(ASSET, V2, document("content.v2.json"), "ROOT:aaa111");

        assertThat(Json.write(result)).isEqualTo(ENTITY_ROOT);
        assertThat(result.get("node").get("x").asInt()).isEqualTo(99);
    }

    @Test
    @DisplayName("entity：自环边不把自己算成邻居；邻居按文档顺序、重复 id 各出一条")
    void entityHandlesSelfLoopAndDuplicateNeighbors() throws IOException {
        JsonNode document = document("content.v2.json");

        assertThat(Json.write(ContentQuery.entity(ASSET, V2, document, "LEAF:ddd444"))).isEqualTo(ENTITY_SELF_LOOP);
        // LEAF:fff666 → ROOT:aaa111 只有一条边，但 ROOT:aaa111 在文档里出现两次，两条都进 neighbors
        assertThat(ContentQuery.entity(ASSET, V2, document, "LEAF:fff666").get("neighbors")).hasSize(2);
    }

    @Test
    @DisplayName("entity：实体不存在报 404 ORG_GRAPH_ENTITY_NOT_FOUND")
    void entityNotFoundFails() throws IOException {
        JsonNode document = document("content.v2.json");

        assertThatThrownBy(() -> ContentQuery.entity(ASSET, V2, document, "NOPE"))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_ENTITY_NOT_FOUND");
                    assertThat(error.statusCode()).isEqualTo(404);
                    assertThat(error.getMessage()).isEqualTo("实体不存在：NOPE");
                });
    }

    @Test
    @DisplayName("损坏文档（nodes/edges 不是数组）按空集合处理：content 返回空页，entity 报 404")
    void brokenDocumentDegradesToEmpty() {
        ObjectNode broken = Json.obj();
        broken.put("nodes", "nope");
        broken.putNull("edges");

        ObjectNode content = ContentQuery.content(ASSET, V2, broken, ContentQuery.Options.none());
        assertThat(content.get("total").asInt()).isZero();
        assertThat(content.get("matched").asInt()).isZero();
        assertThat(content.get("typeCounts").size()).isZero();
        assertThat(content.get("nodes").size()).isZero();
        assertThatThrownBy(() -> ContentQuery.entity(ASSET, V2, broken, "x"))
                .isInstanceOfSatisfying(GraphBuilderException.class,
                        error -> assertThat(error.code()).isEqualTo("ORG_GRAPH_ENTITY_NOT_FOUND"));
    }

    private static JsonNode document(String resource) throws IOException {
        try (InputStream stream = ContentQueryTest.class.getResourceAsStream("/fixtures/" + resource)) {
            assertThat(stream).as("夹具 %s 应在测试 classpath 上", resource).isNotNull();
            return Json.read(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
