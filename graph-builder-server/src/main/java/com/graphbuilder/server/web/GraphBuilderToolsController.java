package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.server.service.NodeReviewService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 图谱构建工具 API（对应 Node 侧 {@code routes/graph-builder-tools.js}）。
 *
 * <p>只有一个端点：{@code POST /node-review}（逐节点 / 逐边 AI 字段审核，批次 3E-1）。
 *
 * <p><b>请求体自己按 UTF-8 读字节</b>，不用 {@code @RequestBody String}：Node 侧是
 * {@code Buffer.concat(chunks).toString('utf8')}，恒定 UTF-8 且不看 {@code Content-Type}
 * 里的 charset；而 Spring 的 {@code StringHttpMessageConverter} 会按请求头的 charset 解码
 * （缺省时才回落 {@code server.servlet.encoding.charset}），于是客户端写
 * {@code charset=gbk} 时两侧会解出不同的字符串。直接读流把这条分叉面消掉。
 *
 * <p><b>响应头显式带 {@code charset=utf-8}</b>：Node 的 {@code sendJSON} 写死了
 * {@code 'application/json; charset=utf-8'}，而 Spring 默认只给 {@code application/json}。
 * 响应体是纯 ASCII 时两者等价，但 {@code items[].payload.issue} 是中文，
 * 探针与老前端按 charset 解码时会分叉。
 *
 * <p>这个端点<b>不套</b> {@code {success,data}}，错误体是裸 {@code {error:"…"}}，
 * 详见 {@link NodeReviewService}。
 */
@RestController
@RequestMapping("/api/graph-builder/tools")
public class GraphBuilderToolsController {

    /**
     * Node: {@code res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })}。
     *
     * <p>写成<b>字面量头</b>而不是 {@link MediaType#valueOf}：{@code MediaType.toString()} 会把
     * 参数前的空格吃掉（{@code application/json;charset=utf-8}），而 golden 里记的是 Node
     * 原样的 {@code application/json; charset=utf-8}。两者按 RFC 9110 的 OWS 规则等价。
     *
     * <p>⚠ <b>但这个字面量只活到 Mock 层为止</b>（批次 V8e 查 CSV 那个同族 bug 时一并核实）：
     * {@code ResponseEntity} 的头最终由 Spring 交给 {@code setContentType} / {@code setHeader}，
     * 而 Tomcat 对这个头有特例——先解析成 {@code contentInfo} 再重新序列化 ⇒ <b>真机 wire 上
     * 仍然是 {@code application/json;charset=utf-8}（少一个空格）</b>。详见 {@link ContentTypeWriter}。
     * 这一处<b>刻意没修</b>：要修就得像 {@code AuditStreamController} 那样改成自己写
     * {@link jakarta.servlet.http.HttpServletResponse}，而正文的序列化路径会从
     * {@code MappingJackson2HttpMessageConverter} 换成手写，牵连面比这个空格大得多。
     * vector-qa 的 CSV / 矩阵与 org-graph 的 SSE 三处已经走 {@link ContentTypeWriter} 修掉了。
     */
    static final String JSON_UTF8 = "application/json; charset=utf-8";

    private final NodeReviewService nodeReview;

    public GraphBuilderToolsController(NodeReviewService nodeReview) {
        this.nodeReview = nodeReview;
    }

    @PostMapping("/node-review")
    public ResponseEntity<ObjectNode> nodeReview(HttpServletRequest request) throws IOException {
        try (InputStream stream = request.getInputStream()) {
            NodeReviewService.Result result = nodeReview.handle(
                    new String(stream.readAllBytes(), StandardCharsets.UTF_8), RequestContexts.requestId());
            return ResponseEntity.status(result.status())
                    .header(HttpHeaders.CONTENT_TYPE, JSON_UTF8)
                    .body(result.body());
        }
    }
}
