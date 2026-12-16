package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.AuditStreamService;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * SSE 流式审核端点（批次 3E-2），对应 Node 侧 {@code routes/org-graph.js:2367} 的
 * {@code handleAuditStream}：{@code POST /api/org-graph/audit-stream}。
 *
 * <p><b>路径已从 {@code builder-agent} 前缀下摘出</b>（台账 #297）：对话建图整体移除后，
 * 这条「AI 语义审核」是唯一保留的本地能力，不再借用 Python 代理的路径；
 * 同时也不再存在「同一前缀里其余路径 404、Node 503」的那处分叉。
 * 网关配置见 {@code 02-api-contract.md} §6 的 D 组。
 *
 * <p><b>响应形状与全工程其它端点都不同</b>：不套 {@code {success,data}}、也不是裸
 * {@code {error}}，而是 {@code text/event-stream} 的 {@code data: <json>\n\n} 帧流。
 * HTTP 状态码<b>恒 200</b>（头在校验之前就发出去了），失败只能靠事件表达，
 * 详见 {@link AuditStreamService}。
 *
 * <p><b>请求体自己读、自己限 64MB</b>：Node 是 {@code parseBody(req, 64 * 1024 * 1024).catch(() => ({}))}
 * ——这个端点<b>不看</b> {@code LARGE_BODY_PATHS}，而且把「超限」与「解析失败」<b>一起吞掉</b>
 * 折成空对象，随后由 {@code document} 校验推一个 {@code error} 事件。因此
 * {@link BodyLimitFilter} 必须<b>放行</b>这条路径（否则超限会变成 413 + 标准壳，与 Node 分叉），
 * 上限与折算都由本控制器复刻。
 */
@RestController
@RequestMapping("/api/org-graph")
public class AuditStreamController {

    /**
     * Node: {@code res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', … })}。
     *
     * <p>⚠ 分号后那个空格是<b>契约的一部分</b>：既有测试只在 Mock 层钉字面量
     * （{@code AuditStreamRoutes} / {@code AuditStreamEndpointTest}），Mock 不归一化 ⇒ 照不到
     * 真机上被 Tomcat 吃掉空格的那一面，回归钉是 {@code ContentTypeWriterTest}。
     */
    static final String SSE_CONTENT_TYPE = "text/event-stream; charset=utf-8";
    static final String CACHE_CONTROL = "no-cache";
    static final String CONNECTION = "keep-alive";

    /** Node: {@code parseBody(req, 64 * 1024 * 1024)}。 */
    static final long MAX_BODY_BYTES = 64L * 1024 * 1024;

    /** Node: {@code res.write('data: ' + JSON.stringify(event) + '\n\n')}。 */
    static final String FRAME_PREFIX = "data: ";
    static final String FRAME_SUFFIX = "\n\n";

    private static final int READ_CHUNK = 8192;

    private final AuditStreamService auditStream;

    public AuditStreamController(AuditStreamService auditStream) {
        this.auditStream = auditStream;
    }

    /**
     * 审核对象完全由请求体里的 {@code document} 决定，路径上没有任何变量；
     * 原先 Node 正则里的 {@code :sessionId} 占位已随对话建图移除（台账 #297）。
     */
    @PostMapping("/audit-stream")
    public void auditStream(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonNode body = readBody(request, MAX_BODY_BYTES);
        response.setStatus(HttpServletResponse.SC_OK);
        // ⚠ 不能直接 setHeader：Tomcat 会把 Content-Type 解析成 contentInfo 再重新序列化，
        //   Node 侧 writeHead 逐字上 wire 的「分号后那个空格」就没了（同族问题见 ContentTypeWriter）
        ContentTypeWriter.write(response, SSE_CONTENT_TYPE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL);
        response.setHeader(HttpHeaders.CONNECTION, CONNECTION);
        ServletOutputStream out = response.getOutputStream();
        auditStream.stream(body, event -> writeFrame(out, event));
        out.flush();
    }

    private static void writeFrame(ServletOutputStream out, ObjectNode event) {
        try {
            // Json.stringify 而不是 Json.write：前者严格等价于 JSON.stringify（数字走 JS 字面量），
            // 帧是逐字对拍的，DoubleNode(1.0) 写成 "1.0" 就会红
            out.write((FRAME_PREFIX + Json.stringify(event) + FRAME_SUFFIX).getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException error) {
            // 客户端断开：Node 侧 res.write 会抛 EPIPE 并被外层 .catch 吞掉，这里同样就地终止
            throw new UncheckedIOException(error);
        }
    }

    /**
     * {@code parseBody(req, maxBytes).catch(() => ({}))} 的等价物：超限、读失败、解析失败
     * <b>一律折成空对象</b>，绝不抛——Node 的 {@code .catch} 把 413 也吞了，
     * 所以「请求体过大」在这个端点上表现为 {@code {type:"error",message:"缺少图谱文档"}} 而不是 413。
     *
     * <p>空体（0 字节）走 {@code body ? JSON.parse(body) : {}} 的空串分支，同样是 {@code {}}；
     * 纯空白体走 {@code JSON.parse('   ')} 抛 SyntaxError 再被吞 ⇒ 也是 {@code {}}。
     * 两条在 Node 里殊途同归，但 golden 各留一例，免得 Java 侧把「空」与「坏」合成一条分支后
     * 顺手改了 {@code document} 校验的次序。
     */
    static JsonNode readBody(HttpServletRequest request, long maxBytes) {
        byte[] bytes;
        try (InputStream stream = request.getInputStream()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[READ_CHUNK];
            long total = 0;
            int read;
            while ((read = stream.read(chunk)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return Json.obj();
                }
                buffer.write(chunk, 0, read);
            }
            bytes = buffer.toByteArray();
        } catch (IOException error) {
            return Json.obj();
        }
        if (bytes.length == 0) {
            return Json.obj();
        }
        try {
            return Json.parseStrict(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException error) {
            return Json.obj();
        }
    }
}
