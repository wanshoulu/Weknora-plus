package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 请求体大小限制，对应 Node 侧 {@code routes/org-graph.js} 的 {@code parseBody} + {@code LARGE_BODY_PATHS}。
 *
 * <p>口径：{@code /api/org-graph/*} 默认 1MB；下表登记的大载荷端点放开到 64MB
 * （整图文档 / 全量解析文本 / base64 二进制）。超限返回 413
 * {@code {success:false,error:{code:"REQUEST_TOO_LARGE",message:"请求体过大"}}}。
 *
 * <p>只拦 {@code /api/org-graph/} 前缀，避免引入宿主平台后误伤平台自身的接口。
 * 带 {@code Content-Length} 的请求直接按头判断（不缓冲）；分块传输的请求才边读边计数。
 *
 * <p><b>一条例外</b>（批次 3E-2）：{@code POST /api/org-graph/audit-stream} 整条放行。
 * 该端点自己 {@code parseBody(req, 64 * 1024 * 1024).catch(() => ({}))}
 * ——超限与解析失败<b>一起吞掉</b>折成空对象，随后推一个 {@code error} 事件。
 * 若这里照 1MB 拦，超限会变成 413 + 标准壳，与契约分叉；上限与折算由
 * {@link AuditStreamController#readBody} 复刻。
 */
public class BodyLimitFilter extends OncePerRequestFilter {

    private static final String GUARDED_PREFIX = "/api/org-graph/";

    /** 见类注释：这条路径自带 64MB 上限，且把超限折成空对象而不是 413。 */
    private static final Pattern AUDIT_STREAM_PATH =
            Pattern.compile("^/api/org-graph/audit-stream$");

    private static final Set<String> LARGE_BODY_PATHS = Set.of(
            "/api/org-graph/save", "/api/org-graph/parse-document",
            "/api/org-graph/extract",
            "/api/org-graph/document-triage",
            "/api/org-graph/validate", "/api/org-graph/publish", "/api/org-graph/resolve-entities",
            "/api/org-graph/fill-gaps",
            "/api/org-graph/review-state", "/api/org-graph/release-gate",
            "/api/org-graph/source-model/export",
            "/api/org-graph/quality/scan", "/api/org-graph/enhance/proposals",
            "/api/org-graph/reviews/decide", "/api/org-graph/reviews/apply");

    private final long largeBodyLimitBytes;
    private final long defaultBodyLimitBytes;

    public BodyLimitFilter(GraphBuilderProperties properties) {
        this.largeBodyLimitBytes = properties.getLargeBodyLimitBytes();
        this.defaultBodyLimitBytes = properties.getDefaultBodyLimitBytes();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = pathOf(request);
        if (!path.startsWith(GUARDED_PREFIX)) {
            return true;
        }
        return AUDIT_STREAM_PATH.matcher(path).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = pathOf(request);
        long limit = LARGE_BODY_PATHS.contains(path) ? largeBodyLimitBytes : defaultBodyLimitBytes;

        long declared = request.getContentLengthLong();
        if (declared > limit) {
            reject(response);
            return;
        }
        if (declared >= 0) {
            chain.doFilter(request, response);
            return;
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        InputStream source = request.getInputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = source.read(chunk)) != -1) {
            if (buffer.size() + read > limit) {
                reject(response);
                return;
            }
            buffer.write(chunk, 0, read);
        }
        chain.doFilter(new BufferedBodyRequest(request, buffer.toByteArray()), response);
    }

    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return uri;
    }

    private void reject(HttpServletResponse response) throws IOException {
        ObjectNode body = Api.fail(ErrorCodes.REQUEST_TOO_LARGE, "请求体过大");
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.getOutputStream().write(Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    /** 分块请求体缓冲后重放，供 Spring 的消息转换器正常读取。 */
    private static final class BufferedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        private BufferedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream delegate = new ByteArrayInputStream(body);
            return new ServletInputStream() {

                @Override
                public boolean isFinished() {
                    return delegate.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("异步读取不支持");
                }

                @Override
                public int read() {
                    return delegate.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return delegate.read(target, offset, length);
                }
            };
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
