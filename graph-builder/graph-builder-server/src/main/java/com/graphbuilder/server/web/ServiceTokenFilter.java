package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内网服务令牌校验，对应「graph-builder 无内置鉴权」这条技术债的收口接缝。
 *
 * <p>graph-builder 本身没有账号体系：独立部署时由自己的前端直连，托管到
 * WeKnora 后则只应接受来自 WeKnora 反代的调用。配置
 * {@code GRAPH_BUILDER_SERVICE_TOKEN} 后，所有 {@code /api/*} 请求都要求
 * {@code X-Graph-Builder-Token} 与之匹配；WeKnora 的
 * {@code GraphBuilderProxyHandler} 在 Director 里注入同一个值。
 *
 * <p><b>留空 = 整个过滤器短路</b>（{@link #shouldNotFilter}），独立部署行为
 * 零变化。{@code /healthz} 与 {@code /api/health} 始终放行，供编排探针使用；
 * 它们的响应体是固定三键契约，不能包进 {@code {success,error}} 外壳。
 *
 * <p>注意：配置令牌后 graph-builder 自带前端（{@code web/dist}）无法再直连
 * 本服务。这是有意的——托管形态下前端入口是 WeKnora，不是 graph-builder。
 */
public class ServiceTokenFilter extends OncePerRequestFilter {

    public static final String TOKEN_HEADER = "X-Graph-Builder-Token";

    private static final String GUARDED_PREFIX = "/api/";
    private static final String HEALTH_PATH = "/api/health";

    private final String expectedToken;

    public ServiceTokenFilter(GraphBuilderProperties properties) {
        String configured = properties.getServiceToken();
        this.expectedToken = configured == null ? "" : configured.trim();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (expectedToken.isEmpty()) {
            return true;
        }
        String path = pathOf(request);
        return !path.startsWith(GUARDED_PREFIX) || HEALTH_PATH.equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String provided = request.getHeader(TOKEN_HEADER);
        if (provided == null || !MessageDigest.isEqual(
                expectedToken.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8))) {
            reject(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return uri;
    }

    private static void reject(HttpServletResponse response) throws IOException {
        ObjectNode body = Api.fail("UNAUTHORIZED", "graph-builder service token is missing or invalid");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.getOutputStream().write(Json.write(body).getBytes(StandardCharsets.UTF_8));
    }
}
