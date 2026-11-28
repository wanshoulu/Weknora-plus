package com.graphbuilder.server.config;

import com.graphbuilder.server.web.SpaResourceResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 「前端产物真的被托管出来了吗」——在<b>不绑任何端口</b>的前提下端到端压一遍。
 *
 * <p>本仓沙箱禁 socket，起不了真服务，所以这里绕开容器直接压 Spring MVC 的两层：
 * <ol>
 *   <li><b>注册面</b>：{@link WebStaticConfiguration#addResourceHandlers} 到底往
 *       {@link ResourceHandlerRegistry} 里塞了什么（{@code /**} 一条，location 是 dist 的
 *       {@code file:} URL）。{@code ResourceHandlerRegistry} 的自省入口是 {@code protected}，
 *       用 {@link ExposedRegistry} 子类暴露；{@code getUrlMap()} 是 public，且不需要
 *       {@code initApplicationContext}（那一步才会去建 handlerMap）。</li>
 *   <li><b>出内容面</b>：直接 {@code new} 一个 {@link ResourceHttpRequestHandler}，装上同一个
 *       {@link SpaResourceResolver} 与 dist location，喂 {@code MockHttpServletRequest}
 *       断言响应体。这条路径与生产完全同构——容器只是把
 *       {@code HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE} 算好后交进来，
 *       这里手工塞同一个属性。</li>
 * </ol>
 *
 * <p>覆盖的是最容易写歪又最难在编译期发现的两点：{@code addResourceLocations} 要求 location
 * <b>以斜杠结尾</b>（{@code dist.toUri()} 自带，手写字符串很容易漏），以及 {@code api/} 前缀必须
 * 抛 {@link NoResourceFoundException} 而不是回落 index.html（回落了就是 404 变 200 HTML，
 * 前端把 HTML 当 JSON 解析，报出的错与真实原因无关）。
 */
@DisplayName("前端产物托管的注册面与出内容面")
class WebStaticServingTest {

    // ── 注册面 ──

    @Test
    @DisplayName("注册了且只注册 /** 一条，location 是以斜杠结尾的 dist file: URL")
    void registersSingleCatchAllAtDist(@TempDir Path dist) throws IOException {
        writeIndex(dist);

        ExposedRegistry registry = registry();
        configuration(dist).addResourceHandlers(registry);

        SimpleUrlHandlerMapping mapping = registry.mapping();
        assertThat(mapping).isNotNull();
        assertThat(mapping.getUrlMap()).containsOnlyKeys("/**");

        ResourceHttpRequestHandler handler = (ResourceHttpRequestHandler) mapping.getUrlMap().get("/**");
        assertThat(handler.getLocations()).hasSize(1);
        Resource location = handler.getLocations().get(0);
        // addResourceLocations 要求 location 以斜杠结尾；写歪了不报错，只会静默解析不到任何文件
        assertThat(location.getURL().toString()).endsWith("/");
        assertThat(location.getFile().toPath()).isEqualTo(dist.toAbsolutePath().normalize());
        assertThat(handler.getResourceResolvers())
                .anySatisfy(resolver -> assertThat(resolver).isInstanceOf(SpaResourceResolver.class));
    }

    @Test
    @DisplayName("dist 里没有 index.html 时一条都不注册（退避成纯 API 服务）")
    void registersNothingWithoutIndexHtml(@TempDir Path dist) {
        ExposedRegistry registry = registry();
        configuration(dist).addResourceHandlers(registry);

        assertThat(registry.mapping()).isNull();
    }

    @Test
    @DisplayName("配了 docs / tools 目录时各注册一条，且排在 /** 之前")
    void registersDocsAndToolsBeforeCatchAll(@TempDir Path root) throws IOException {
        Path dist = root.resolve("dist");
        Files.createDirectories(dist);
        writeIndex(dist);
        Path docs = Files.createDirectories(root.resolve("docs"));
        Path tools = Files.createDirectories(root.resolve("tools"));

        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.getWeb().setDistDir(dist);
        properties.getWeb().setDocsDir(docs);
        properties.getWeb().setToolsDir(tools);
        ExposedRegistry registry = registry();
        new WebStaticConfiguration(properties, "3000").addResourceHandlers(registry);

        assertThat(registry.mapping().getUrlMap())
                .containsOnlyKeys("/docs/**", "/tools/**", "/**");
    }

    @Test
    @DisplayName("/tools/ 目录请求回落该目录的 index.html")
    void directoryFallsBackToIndex(@TempDir Path tools) throws Exception {
        write(tools, "index.html", "<html>TOOLS</html>");

        WebStaticConfiguration.DirectoryIndexResolver resolver =
                new WebStaticConfiguration.DirectoryIndexResolver();
        Resource resolved = resolver.getResource("", new UrlResource(toUrl(tools)));
        assertThat(resolved).isNotNull();
        try (java.io.InputStream in = resolved.getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("<html>TOOLS</html>");
        }
    }

    // ── 出内容面 ──

    @Test
    @DisplayName("深链 /builder 与 /tools/* 都出 200，静态文件原样、深链回落 index.html")
    void servesSpaAndTools(@TempDir Path dist) throws Exception {
        writeIndex(dist);
        write(dist, "tools/graph-intent-visual.html", "<html>VISUAL</html>");
        write(dist, "assets/app.js", "console.log('APP')");

        ResourceHttpRequestHandler handler = handler(dist);

        assertThat(get(handler, "/builder")).isEqualTo("<!doctype html>SPA-INDEX");
        assertThat(get(handler, "/review")).isEqualTo("<!doctype html>SPA-INDEX");
        assertThat(get(handler, "/knowledge/graph/builder")).isEqualTo("<!doctype html>SPA-INDEX");
        assertThat(get(handler, "/tools/graph-intent-visual.html")).isEqualTo("<html>VISUAL</html>");
        assertThat(get(handler, "/assets/app.js")).isEqualTo("console.log('APP')");
    }

    @Test
    @DisplayName("api/ 与 healthz 打错路径抛 NoResourceFoundException，由 GlobalExceptionHandler 出 404 JSON")
    void apiPathsNeverFallBackToIndex(@TempDir Path dist) throws Exception {
        writeIndex(dist);
        ResourceHttpRequestHandler handler = handler(dist);

        for (String path : new String[]{"/api/org-graph/nope", "/api/vector-qa/query", "/healthz/deep"}) {
            assertThatThrownBy(() -> get(handler, path))
                    .as("%s 不该回落 index.html", path)
                    .isInstanceOf(NoResourceFoundException.class);
        }
    }

    // ── 夹具 ──

    private static WebStaticConfiguration configuration(Path dist) {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.getWeb().setDistDir(dist);
        return new WebStaticConfiguration(properties, "3000");
    }

    private static ExposedRegistry registry() {
        return new ExposedRegistry(new StaticApplicationContext(), new MockServletContext());
    }

    private static ResourceHttpRequestHandler handler(Path dist) throws Exception {
        ResourceHttpRequestHandler handler = new ResourceHttpRequestHandler();
        handler.setServletContext(new MockServletContext());
        handler.setLocations(List.of(new UrlResource(toUrl(dist))));
        handler.setResourceResolvers(List.of(new SpaResourceResolver()));
        handler.afterPropertiesSet();
        return handler;
    }

    private static String get(ResourceHttpRequestHandler handler, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        // 容器算好路径后交给 handler 的入口属性，这里手工塞同名的值
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.handleRequest(request, response);
        assertThat(response.getStatus()).as("%s 的状态码", path).isEqualTo(200);
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static java.net.URL toUrl(Path dist) {
        try {
            return dist.toUri().toURL();
        } catch (java.net.MalformedURLException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void writeIndex(Path dist) throws IOException {
        write(dist, "index.html", "<!doctype html>SPA-INDEX");
    }

    private static void write(Path root, String relativePath, String content) throws IOException {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    /** {@code ResourceHandlerRegistry.getHandlerMapping()} 是 protected，子类暴露给测试。 */
    private static final class ExposedRegistry extends ResourceHandlerRegistry {

        private ExposedRegistry(org.springframework.context.ApplicationContext context,
                                jakarta.servlet.ServletContext servletContext) {
            super(context, servletContext);
        }

        private SimpleUrlHandlerMapping mapping() {
            return (SimpleUrlHandlerMapping) getHandlerMapping();
        }
    }
}
