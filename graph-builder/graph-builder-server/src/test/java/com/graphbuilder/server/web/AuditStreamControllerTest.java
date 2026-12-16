package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.service.AuditStreamService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AuditStreamController} 里那些<b>只有控制器层能钉住</b>的口径（批次 3E-2）：
 * 请求体的四种折算、SSE 帧的字节形状、以及 {@link BodyLimitFilter} 对这条路径的放行。
 *
 * <p>帧内容本身由 {@code AuditStreamEndpointTest} 的 41 例 golden 对拍钉住，这里只补三件
 * golden 表达不出来的事：
 * <ul>
 *   <li><b>64MB 上限的折算分支</b>：golden 只有一例 1.1MB 的正文（走的是「收得下」那一支），
 *       「超限」那一支要真造 64MB 才够，于是这里直接给 {@code readBody} 传一个小上限来走同一条分支；</li>
 *   <li><b>读流抛 IOException</b>：Node 那边 {@code req.on('error')} 会让 {@code parseBody} reject，
 *       再被 {@code .catch(() => ({}))} 吞掉——Java 侧同样折成空对象；</li>
 *   <li><b>帧用 {@code Json.stringify} 而不是 {@code Json.write}</b>：两者对整值双精度数的写法不同
 *       （{@code 1} vs {@code 1.0}），Node 的 {@code JSON.stringify} 只有一种。</li>
 * </ul>
 */
@DisplayName("SSE 控制器：请求体折算 / 帧字节形状 / 过滤器放行")
class AuditStreamControllerTest {

    private static final String PATH = "/api/org-graph/audit-stream";

    private static MockHttpServletRequest request(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setRequestURI(PATH);
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test
    @DisplayName("超限折成空对象：parseBody 的 413 也被 .catch(() => ({})) 吞掉")
    void oversizeBodyFoldsToEmptyObject() {
        JsonNode body = AuditStreamController.readBody(request("123456789"), 4);
        assertThat(body.toString()).as("上限用参数注入，走的是与 64MB 相同的那条分支").isEqualTo("{}");
        assertThat(AuditStreamController.MAX_BODY_BYTES)
                .as("Node 原文：parseBody(req, 64 * 1024 * 1024)")
                .isEqualTo(64L * 1024 * 1024);
    }

    @Test
    @DisplayName("读流失败折成空对象，绝不抛到 GlobalExceptionHandler")
    void ioFailureFoldsToEmptyObject() {
        // MockHttpServletRequest.getInputStream() 没有 throws IOException，覆写不了 ⇒ 用动态代理造一个
        // 读流就抛 IOException 的请求（readBody 只调 getInputStream，其余方法一律不碰）
        HttpServletRequest broken = (HttpServletRequest) Proxy.newProxyInstance(
                AuditStreamControllerTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> {
                    throw new IOException("boom");
                });
        assertThat(AuditStreamController.readBody(broken, AuditStreamController.MAX_BODY_BYTES).toString())
                .isEqualTo("{}");
    }

    @Test
    @DisplayName("空体与坏体殊途同归：0 字节走空串分支，纯空白与 {oops 走 SyntaxError 分支")
    void emptyAndMalformedBodiesFoldToEmptyObject() {
        for (String raw : new String[]{"", "   ", "{oops", "\n\t "}) {
            assertThat(AuditStreamController.readBody(request(raw), AuditStreamController.MAX_BODY_BYTES).toString())
                    .as("请求体 %s 应折成空对象", Json.quote(raw))
                    .isEqualTo("{}");
        }
    }

    @Test
    @DisplayName("合法 JSON 原样返回：对象、数组、标量都不挑（后续由 document 校验兜住）")
    void validJsonIsReturnedAsIs() {
        assertThat(AuditStreamController.readBody(request("{\"a\":1}"), 1024).toString()).isEqualTo("{\"a\":1}");
        assertThat(AuditStreamController.readBody(request("[1,2]"), 1024).toString()).isEqualTo("[1,2]");
        assertThat(AuditStreamController.readBody(request("42"), 1024).toString()).isEqualTo("42");
        assertThat(AuditStreamController.readBody(request("\"abc\""), 1024).toString()).isEqualTo("\"abc\"");
    }

    @Test
    @DisplayName("帧的字节形状：data: 前缀（带那个空格）+ JSON.stringify + 两个换行")
    void frameUsesJsNumberLiterals() throws IOException {
        ObjectNode event = Json.obj();
        event.put("type", "probe");
        event.put("ratio", 1.0);
        AuditStreamController controller = new AuditStreamController(new AuditStreamService(null, null, null) {
            @Override
            public void stream(JsonNode body, EventSink sink) {
                sink.accept(event);
            }
        });
        MockHttpServletResponse response = new MockHttpServletResponse();
        controller.auditStream(request("{}"), response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .as("Json.write 会把 1.0 写成 1.0，JSON.stringify 只写 1")
                .isEqualTo("data: {\"type\":\"probe\",\"ratio\":1}\n\n");
        assertThat(AuditStreamController.FRAME_PREFIX).isEqualTo("data: ");
        assertThat(AuditStreamController.FRAME_SUFFIX).isEqualTo("\n\n");
        assertThat(AuditStreamController.SSE_CONTENT_TYPE)
                .as("Node 原文带分号后的那个空格")
                .isEqualTo("text/event-stream; charset=utf-8");
        assertThat(AuditStreamController.CACHE_CONTROL).isEqualTo("no-cache");
        assertThat(AuditStreamController.CONNECTION).isEqualTo("keep-alive");
    }

    @Test
    @DisplayName("BodyLimitFilter 只放行这一条路径：其余 org-graph 路径照旧受 1MB / 64MB 管辖")
    void bodyLimitFilterExemptsStreamPathOnly() {
        BodyLimitFilter filter = new BodyLimitFilter(new GraphBuilderProperties());
        assertThat(filter.shouldNotFilter(request(PATH)))
                .as("这条路径自带 64MB 上限，且把超限折成空对象而不是 413")
                .isTrue();
        assertThat(filter.shouldNotFilter(post("/api/org-graph/status"))).isFalse();
        assertThat(filter.shouldNotFilter(post("/api/org-graph/extract"))).isFalse();
        assertThat(filter.shouldNotFilter(post("/api/org-graph/builder-agent/v1/chat")))
                .as("旧 builder-agent 前缀已整体移除，不再有任何豁免")
                .isFalse();
        assertThat(filter.shouldNotFilter(post("/api/org-graph/audit-stream/x")))
                .as("多一段就不是同一条路径")
                .isFalse();
        assertThat(filter.shouldNotFilter(post(PATH + "/")))
                .as("末尾多一个斜杠就不是同一条路径（Node 正则的 $ 同口径）")
                .isFalse();
        assertThat(filter.shouldNotFilter(post("/healthz")))
                .as("非 org-graph 前缀一律不拦")
                .isTrue();
    }

    private static MockHttpServletRequest post(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setRequestURI(path);
        return request;
    }
}
