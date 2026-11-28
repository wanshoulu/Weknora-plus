package com.graphbuilder.server.web;

import org.springframework.core.io.Resource;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;

/**
 * SPA 静态资源解析器：命中真实文件就原样返回，未命中则回落到 {@code index.html}，
 * 对齐 {@code web/nginx.conf} 的 {@code try_files $uri $uri/ /index.html}。
 * 回落是前端深链刷新的硬需求——{@code web/src/main.tsx} 里 {@code /builder}、{@code /review}、
 * {@code /vector-qa}、{@code /management} 全是客户端路由，服务端没有对应文件。
 *
 * <p>{@code api/} 与 {@code healthz} 两类前缀<b>不参与回落</b>：接口路径打错时必须让
 * {@link GlobalExceptionHandler} 给出 404 JSON 契约（{@code ORG_GRAPH_ROUTE_NOT_FOUND}）。
 * 返回一份 200 的 index.html 会让前端把 HTML 当 JSON 解析，报出与真实原因无关的错误。
 *
 * <p>存在性判断与「是否越出前端根目录」的校验全部委托
 * {@link PathResourceResolver#getResource(String, Resource)}，所以 {@code ../} 之类的
 * 路径穿越仍被父类的 {@code checkResource} 拦住；本类只负责「找不到时给不给 index.html」。
 */
public class SpaResourceResolver extends PathResourceResolver {

    private static final String INDEX_HTML = "index.html";

    @Override
    protected Resource getResource(String resourcePath, Resource location) throws IOException {
        Resource requested = super.getResource(resourcePath, location);
        if (requested != null) {
            return requested;
        }
        if (isServicePath(resourcePath)) {
            return null;
        }
        return super.getResource(INDEX_HTML, location);
    }

    /**
     * 是否属于服务端自己处理的路径（接口与探针）。{@code resourcePath} 是相对前端根目录的
     * 路径，带不带前导斜杠都可能出现（取决于 Servlet 容器怎么切），两种都归一。
     */
    private static boolean isServicePath(String resourcePath) {
        String path = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
        return path.equals("api") || path.startsWith("api/")
                || path.equals("healthz") || path.startsWith("healthz/");
    }
}
