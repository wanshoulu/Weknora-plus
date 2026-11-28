package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.AuditStreamService;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.apache.catalina.connector.Response;
import org.apache.catalina.connector.ResponseFacade;
import org.apache.tomcat.util.http.MimeHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link ContentTypeWriter} 的<b>wire 面</b>回归钉（批次 V8e，Bug A）。
 *
 * <p><b>为什么必须有一层真 Tomcat 的夹具</b>：既有测试全跑在 {@code MockHttpServletResponse} 上，
 * 而 Mock <b>不归一化</b> {@code Content-Type}——它把字面量原样存下来。于是
 * {@code text/csv; charset=utf-8} 在单测里「看起来一直是对的」，真机上却少一个空格
 * （宿主机复验抓到的偏差）。这一层的教训是：<b>Mock 照不到容器对头的重新序列化</b>，
 * 所以这里直接搭一个<b>不绑端口</b>的真 connector {@link Response} + {@link ResponseFacade}
 * （两者的构造器都是 public，{@code setCoyoteResponse} 也是），再按
 * {@code Http11Processor.prepareResponse} 的规则把它投影成「wire 上的值」来断言。
 *
 * <p>⚠ 这里刻意<b>不</b>走 {@code getOutputStream()}：裸 connector Response 没有
 * {@code OutputBuffer}（那要真连接器才有），写字节会 NPE。于是
 * {@link BodyCapturingResponse} 只把<b>正文</b>那一面接走，头那一面仍然落到真 Tomcat 上
 * ——顺带也就验了 {@code ServletResponseWrapper} 的剥壳。
 *
 * <p>⚠ 期望值一律写<b>字面量</b>（V6 立的纪律）：不引 {@code AuditStreamController.SSE_CONTENT_TYPE}
 * 之类的被测常量，常量被改错时期望值才不会跟着一起错。
 */
@DisplayName("Content-Type 的 wire 面：分号后那个空格必须活着到线上")
class ContentTypeWriterTest {

    private static final String CSV = "text/csv; charset=utf-8";
    private static final String CSV_NORMALIZED = "text/csv;charset=utf-8";
    private static final String SSE = "text/event-stream; charset=utf-8";
    private static final String JSON = "application/json;charset=utf-8";

    // ── Mock 面（短路：字面量与容器结果相同 ⇒ 一行反射都不走）──

    @Test
    @DisplayName("Mock 上三个字面量逐字保留（短路生效，既有 1992 例的形状一个都不变）")
    void mockKeepsEveryLiteralVerbatim() {
        for (String literal : List.of(CSV, SSE, JSON)) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            ContentTypeWriter.write(response, literal);
            assertThat(response.getContentType()).as("literal=%s", literal).isEqualTo(literal);
            assertThat(response.getHeader("Content-Type")).isEqualTo(literal);
        }
    }

    @Test
    @DisplayName("容器归一化 + 非 Tomcat（拿不到 MimeHeaders）⇒ 静默降级，但头绝不丢")
    void degradesQuietlyWhenMimeHeadersAreUnreachable() {
        NormalizingResponse response = new NormalizingResponse();

        assertThatCode(() -> ContentTypeWriter.write(response, CSV)).doesNotThrowAnyException();

        assertThat(response.getContentType())
                .as("这类容器就是会把空格吃掉，我们认了——但绝不能因为反射失败而少一个头")
                .isEqualTo(CSV_NORMALIZED);
        assertThat(response.getHeader("Content-Type"))
                .as("头仍在（值是容器归一化后的那个）").isEqualTo(CSV);
    }

    // ── 真 Tomcat 面 ──

    @Test
    @DisplayName("根因对照组：只用 setHeader ⇒ wire 上是 text/csv;charset=utf-8（不是我们抄错字面量）")
    void plainSetHeaderLosesTheSpaceOnTheWire() {
        Response connector = connector();

        new ResponseFacade(connector).setHeader("Content-Type", CSV);

        assertThat(wire(connector))
                .as("Tomcat 把这个头解析成 contentInfo 再重新序列化，空格就是这么没的")
                .isEqualTo(CSV_NORMALIZED);
    }

    @Test
    @DisplayName("走 ContentTypeWriter ⇒ wire 上逐字 text/csv; charset=utf-8，且 contentInfo 已清空")
    void writerKeepsTheSpaceOnTheWire() {
        Response connector = connector();
        HttpServletResponse facade = new ResponseFacade(connector);

        ContentTypeWriter.write(facade, CSV);

        assertThat(coyote(connector).getContentType())
                .as("setContentType(null) 必须生效：否则 prepareResponse 会用 contentInfo 把头盖回去")
                .isNull();
        assertThat(coyote(connector).getMimeHeaders().getHeader("Content-Type").toString()).isEqualTo(CSV);
        assertThat(wire(connector))
                .as("按 prepareResponse 的规则投影出来的、真正写到线上的那个值")
                .isEqualTo(CSV);
    }

    @Test
    @DisplayName("隔着 ServletResponseWrapper 也照样剥到真身（Spring / 容器套皮不影响）")
    void unwrapsServletResponseWrappers() {
        Response connector = connector();
        HttpServletResponse wrapped = new HttpServletResponseWrapper(
                new HttpServletResponseWrapper(new ResponseFacade(connector)));

        ContentTypeWriter.write(wrapped, SSE);

        assertThat(wire(connector)).isEqualTo(SSE);
    }

    @Test
    @DisplayName("只动 Content-Type：其它头的名字、值、相对次序与 Content-Length 一概不碰")
    void leavesOtherHeadersAndContentLengthAlone() {
        Response connector = connector();
        HttpServletResponse facade = new ResponseFacade(connector);
        facade.setHeader("Content-Disposition", "attachment; filename*=UTF-8''a.csv");
        facade.setHeader("Cache-Control", "no-store");

        ContentTypeWriter.write(facade, CSV);
        facade.setContentLength(1234);

        MimeHeaders headers = coyote(connector).getMimeHeaders();
        List<String> names = new ArrayList<>();
        for (int index = 0; index < headers.size(); index++) {
            names.add(headers.getName(index).toString());
        }
        assertThat(names).containsExactly("Content-Disposition", "Cache-Control", "Content-Type");
        assertThat(headers.getHeader("Content-Disposition").toString())
                .isEqualTo("attachment; filename*=UTF-8''a.csv");
        assertThat(headers.getHeader("Cache-Control").toString()).isEqualTo("no-store");
        assertThat(coyote(connector).getContentLengthLong()).isEqualTo(1234);
    }

    // ── 两个真端点的 wire 面（端到端，不绑端口）──

    @Test
    @DisplayName("CSV 下载：VectorQaController.write 之后 wire 上逐字带空格，正文与 Content-Length 不变")
    void csvDownloadPinsTheWireLiteral() throws IOException {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", CSV);
        headers.put("Content-Disposition", "attachment; filename*=UTF-8''a-%E8%B4%A8%E6%A3%80-checks-run-1.csv");
        headers.put("Cache-Control", "no-store");
        captured.writeHead(200, headers);
        captured.end("a,b\r\n1,2\r\n");

        Response connector = connector();
        BodyCapturingResponse response = new BodyCapturingResponse(new ResponseFacade(connector));
        VectorQaController.write(captured, response);

        assertThat(wire(connector)).as("宿主机抓到的是 text/csv;charset=utf-8，这里必须钉住有空格那版")
                .isEqualTo(CSV);
        assertThat(coyote(connector).getMimeHeaders().getHeader("Content-Disposition").toString())
                .isEqualTo("attachment; filename*=UTF-8''a-%E8%B4%A8%E6%A3%80-checks-run-1.csv");
        assertThat(coyote(connector).getMimeHeaders().getHeader("Cache-Control").toString())
                .isEqualTo("no-store");
        assertThat(coyote(connector).getContentLengthLong())
                .isEqualTo("a,b\r\n1,2\r\n".getBytes(StandardCharsets.UTF_8).length);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("a,b\r\n1,2\r\n");
        assertThat(response.flushed()).as("皮最后照旧 flushBuffer").isTrue();
    }

    @Test
    @DisplayName("JSON 外壳：归一化结果与字面量逐字相同 ⇒ 短路，wire 与改动前一模一样")
    void jsonEnvelopeIsUnchangedByTheWriter() throws IOException {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", JSON);
        headers.put("Cache-Control", "no-store");
        captured.writeHead(404, headers);
        captured.end("{\"success\":false}");

        Response connector = connector();
        VectorQaController.write(captured, new BodyCapturingResponse(new ResponseFacade(connector)));

        assertThat(wire(connector)).isEqualTo(JSON);
        assertThat(coyote(connector).getContentType())
                .as("短路那条路不碰 contentInfo，charset 照常登记（getCharacterEncoding 不失真）")
                .isEqualTo(JSON);
    }

    @Test
    @DisplayName("SSE（org-graph 的同族 bug）：真控制器写完之后 wire 上也有那个空格")
    void sseHeaderPinsTheWireLiteral() throws IOException {
        ObjectNode event = Json.obj();
        event.put("type", "probe");
        AuditStreamController controller = new AuditStreamController(new AuditStreamService(null, null, null) {
            @Override
            public void stream(JsonNode body, EventSink sink) {
                sink.accept(event);
            }
        });
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/org-graph/audit-stream");
        request.setRequestURI("/api/org-graph/audit-stream");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));

        Response connector = connector();
        BodyCapturingResponse response = new BodyCapturingResponse(new ResponseFacade(connector));
        controller.auditStream(request, response);

        assertThat(wire(connector)).isEqualTo(SSE);
        assertThat(coyote(connector).getMimeHeaders().getHeader("Cache-Control").toString()).isEqualTo("no-cache");
        assertThat(coyote(connector).getMimeHeaders().getHeader("Connection").toString()).isEqualTo("keep-alive");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("data: {\"type\":\"probe\"}\n\n");
    }

    // ── 夹具 ──

    /** 不绑端口的真 connector 响应（{@code Response} / {@code ResponseFacade} 的构造器都是 public）。 */
    private static Response connector() {
        Response connector = new Response();
        connector.setCoyoteResponse(new org.apache.coyote.Response());
        return connector;
    }

    private static org.apache.coyote.Response coyote(Response connector) {
        return connector.getCoyoteResponse();
    }

    /**
     * 「wire 上到底是什么」的投影：照抄 {@code Http11Processor.prepareResponse}
     * 里写 {@code Content-Type} 的那一段（字节码偏移 223–243 已核）——
     * {@code coyote.getContentType() != null} 就 {@code mimeHeaders.setValue(...)}，
     * 而 {@code setValue} 是<b>覆盖</b>。这一行规则正是「只补写头表不清 contentInfo 会被盖回去」的原因。
     */
    private static String wire(Response connector) {
        org.apache.coyote.Response coyote = connector.getCoyoteResponse();
        MimeHeaders headers = coyote.getMimeHeaders();
        String contentType = coyote.getContentType();
        if (contentType != null) {
            headers.setValue("Content-Type").setString(contentType);
        }
        return headers.getHeader("Content-Type") == null
                ? null
                : headers.getHeader("Content-Type").toString();
    }

    /**
     * 把<b>正文</b>那一面接走的包装器：裸 connector Response 没有 {@code OutputBuffer}，
     * 真写字节会 NPE。头那一面仍然原样落到真 Tomcat 上，于是它同时也是「剥壳」的用例。
     */
    private static final class BodyCapturingResponse extends HttpServletResponseWrapper {

        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private boolean flushed;

        BodyCapturingResponse(HttpServletResponse response) {
            super(response);
        }

        @Override
        public ServletOutputStream getOutputStream() {
            return new ServletOutputStream() {

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener listener) {
                    // 一次性写完就结束，用不上异步写
                }

                @Override
                public void write(int value) {
                    body.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) {
                    body.write(bytes, offset, length);
                }
            };
        }

        @Override
        public void flushBuffer() {
            flushed = true;
        }

        byte[] body() {
            return body.toByteArray();
        }

        boolean flushed() {
            return flushed;
        }
    }

    /** 假装是「会归一化 Content-Type 但不是 Tomcat」的容器：反射拿不到 MimeHeaders ⇒ 必须静默降级。 */
    private static final class NormalizingResponse extends MockHttpServletResponse {

        @Override
        public String getContentType() {
            String raw = super.getContentType();
            return raw == null ? null : raw.replace("; ", ";");
        }
    }
}
