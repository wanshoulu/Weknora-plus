package com.graphbuilder.server.web;

import com.graphbuilder.server.service.VectorQaRouteException;
import com.graphbuilder.server.service.VectorQaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link VectorQaController} 的三面：{@code read}（Servlet 请求 → {@link VectorQaHttpRequest}）、
 * {@code write}（{@link VectorQaHttpResponse} → 容器）与 {@code dispatch}（串起来的一发）
 * （批次 V8 补的覆盖）。
 *
 * <p><b>为什么这一层要单独钉</b>：19 个端点的<b>行为</b>全在 {@link VectorQaRouter} 上、
 * 由 L 段 182 例逐字对拍，但那一层驱动的是直接构造的 {@code VectorQaHttpRequest}——
 * 生产路径上多出来的这一层皮（{@code getRequestURI()} 与 {@code getQueryString()} 怎么拼、
 * 空请求体折成什么、{@code Content-Length} 什么时候设、{@code handled == false} 时写不写）
 * <b>一例都没经过</b>。这一层写错的后果是「对拍全绿、上线就歪」，正是最贵的那类缺陷。
 *
 * <p>⚠ {@code dispatch} 的两条用例刻意只走<b>不碰 service</b> 的三条路径
 * （前缀外交回宿主 / {@code OPTIONS} 204 / 段数不匹配 404），于是
 * {@code new VectorQaService(null, null, null, null)} 就够——
 * 那一层的产物由 L 段负责，这里只负责「皮抄得对不对」。
 */
@DisplayName("vector-qa 的 Servlet 皮：read / write / dispatch 三面")
class VectorQaControllerTest {

    // ── read ──

    @Test
    @DisplayName("read：URI 与查询串拼回 Node 的 req.url；未解码原文；Host 头照抄")
    void readAssemblesUriAndQuery() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/api/vector-qa/tasks/%E0%A4%A");
        request.setRequestURI("/api/vector-qa/tasks/%E0%A4%A");
        request.setQueryString("page=2&keyword=%E4%BB%80");
        request.addHeader("Host", "example.com:8080");

        VectorQaHttpRequest read = VectorQaController.read(request);

        assertThat(read.method()).isEqualTo("GET");
        assertThat(read.url())
                .as("req.url 是「路径 + ? + 查询」，且百分号一个都不解码")
                .isEqualTo("/api/vector-qa/tasks/%E0%A4%A?page=2&keyword=%E4%BB%80");
        assertThat(read.host()).isEqualTo("example.com:8080");
        assertThat(read.body()).as("没有请求体 ⇒ null（不是空数组）").isNull();
    }

    @Test
    @DisplayName("read：查询串为空串与缺席同样只给 URI；有体就把字节原样带过去")
    void readFoldsEmptyQueryAndCarriesBody() throws Exception {
        MockHttpServletRequest plain = new MockHttpServletRequest("DELETE",
                "/api/vector-qa/tasks/vq-1");
        plain.setRequestURI("/api/vector-qa/tasks/vq-1");
        plain.setQueryString("");
        VectorQaHttpRequest plainRead = VectorQaController.read(plain);
        assertThat(plainRead.url()).isEqualTo("/api/vector-qa/tasks/vq-1");
        assertThat(plainRead.hostOrLocalhost())
                .as("没有 Host 头 ⇒ 路由按 localhost 兜")
                .isEqualTo("localhost");
        // ⚠ read() 会关掉请求流（try-with-resources），所以一发请求只能读一次——
        //   生产路径上 dispatch 也只读一次；这条注释就是给「想复用 read 结果」的人看的。

        byte[] body = "{\"excludeNonIntent\":true}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest posted = new MockHttpServletRequest("POST",
                "/api/vector-qa/tasks/vq-1/runs");
        posted.setRequestURI("/api/vector-qa/tasks/vq-1/runs");
        posted.setContent(body);
        VectorQaHttpRequest read = VectorQaController.read(posted);
        assertThat(read.body()).containsExactly(body);
        // 空体折成 null：Node 侧「一个 data 块都没有」与「收到一个空块」同样折成 {}
        MockHttpServletRequest empty = new MockHttpServletRequest("POST",
                "/api/vector-qa/tasks/vq-1/cancel");
        empty.setRequestURI("/api/vector-qa/tasks/vq-1/cancel");
        empty.setContent(new byte[0]);
        assertThat(VectorQaController.read(empty).body()).isNull();
    }

    // ── write ──

    @Test
    @DisplayName("write：状态码、头的插入序、正文与 Content-Length 一次抄回去，并 flushBuffer")
    void writeCopiesStatusHeadersAndBody() throws Exception {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json;charset=utf-8");
        headers.put("Cache-Control", "no-store");
        captured.writeHead(404, headers);
        captured.end("{\"success\":false}");

        MockHttpServletResponse response = new MockHttpServletResponse();
        VectorQaController.write(captured, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getHeader("Content-Type")).isEqualTo("application/json;charset=utf-8");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeaderNames())
                .as("头的插入序照抄（容器自己会补 Date 之类，所以只钉这两个的相对次序）")
                .containsSubsequence("Content-Type", "Cache-Control");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"success\":false}");
        assertThat(response.getContentLength())
                .isEqualTo("{\"success\":false}".getBytes(StandardCharsets.UTF_8).length);
        assertThat(response.isCommitted()).as("flushBuffer 之后容器已提交").isTrue();
    }

    @Test
    @DisplayName("write：204 无体 ⇒ 一个字节都不写、Content-Length 保持容器缺省（不能设成 0）")
    void writeLeavesEmptyBodyAlone() throws Exception {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        captured.writeHead(204, VectorQaRouter.CORS_HEADERS);
        captured.end();

        MockHttpServletResponse response = new MockHttpServletResponse();
        VectorQaController.write(captured, response);

        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("*");
        assertThat(response.containsHeader("Content-Length"))
                .as("空体不设 Content-Length：OPTIONS 204 必须一个头都不多")
                .isFalse();
    }

    // ── dispatch ──

    @Test
    @DisplayName("dispatch：段数不匹配 ⇒ 404 + 统一错误外壳（Content-Type 分号后没有空格）")
    void dispatchWritesTheRouterEnvelope() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/vector-qa/nope");
        request.setRequestURI("/api/vector-qa/nope");
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller().dispatch(request, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getHeader("Content-Type")).isEqualTo("application/json;charset=utf-8");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"success\":false,\"error\":{\"code\":\"VECTOR_QA_NOT_FOUND\","
                        + "\"message\":\"接口不存在\"}}");
    }

    @Test
    @DisplayName("dispatch：OPTIONS 在匹配路由之前就 204 + 三条 CORS 头 + 空体")
    void dispatchShortCircuitsOptions() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/vector-qa");
        request.setRequestURI("/api/vector-qa");
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller().dispatch(request, response);

        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("*");
        assertThat(response.getHeader("Access-Control-Allow-Methods"))
                .isEqualTo("GET, POST, PUT, DELETE, OPTIONS");
        assertThat(response.getHeader("Access-Control-Allow-Headers")).isEqualTo("Content-Type");
        assertThat(response.getHeader("Content-Type"))
                .as("204 不该被 Spring 的 converter 补上 Content-Type")
                .isNull();
    }

    @Test
    @DisplayName("dispatch：路由交回宿主（handled == false）⇒ 一个字都不写")
    void dispatchWritesNothingWhenRouterDeclines() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/org-graph/assets");
        request.setRequestURI("/api/org-graph/assets");
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller().dispatch(request, response);

        assertThat(response.getStatus()).as("容器缺省的 200，皮不插手").isEqualTo(200);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(headerNames(response)).isEmpty();
        assertThat(response.isCommitted()).as("没有 flushBuffer ⇒ 还没提交").isFalse();
    }

    // ── body：严格解析（批次 V8 的反向验证 V8-C05 逼出来的断言缺口）──

    @Test
    @DisplayName("body()：第一个值之后还有尾随内容 ⇒ 仍然 400（parseStrict 与 read 的唯一可观测差别）")
    void bodyRejectsTrailingContentAfterFirstValue() {
        // L 段唯一的坏 JSON 语料 bodyInvalidJsonIs400 喂的是 "{"，两种解析器都抛 ⇒ 照不到这一支。
        // Json.read 在第一个值之后**停下并把尾随内容丢掉**，Node 的 JSON.parse 不会 ⇒ 必须 400。
        assertThatThrownBy(context("{\"a\":1} {\"b\":2}")::body)
                .isInstanceOf(VectorQaRouteException.class)
                .hasMessage("JSON 请求体无效");
        // 对照：只有一个值时照常解析（差别**只**在尾随内容上，不是「一律更严」）
        assertThat(context("{\"a\":1}").body().path("a").asInt()).isEqualTo(1);
    }

    // ── 助手 ──

    /** 一发已匹配路由的调用现场（body 是给定的 UTF-8 字节）。 */
    private static VectorQaRouteContext context(String body) {
        return new VectorQaRouteContext(
                VectorQaHttpRequest.of("POST", "/api/vector-qa/tasks/vq-1/runs", "localhost",
                        body.getBytes(StandardCharsets.UTF_8)),
                new VectorQaHttpResponse(), Map.of(), VectorQaQuery.empty());
    }

    /** 只走「不碰 service」的三条路径 ⇒ 四个依赖全给 null 就够（见类注释）。 */
    private static VectorQaController controller() {
        return new VectorQaController(
                new VectorQaRouter(new VectorQaService(null, null, null, null), null));
    }

    private static List<String> headerNames(MockHttpServletResponse response) {
        return new ArrayList<>(response.getHeaderNames());
    }
}
