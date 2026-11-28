package com.graphbuilder.server.config;

import com.graphbuilder.server.web.SpaResourceResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

/**
 * 前端产物同源托管：把 {@code web/dist} 挂到 {@code /**}，一个进程同时出 API 与页面。
 *
 * <p>存在意义是「Node 版 graph-builder 仓废弃后本仓要能自洽」：{@code web/} 与 {@code data/}
 * 都已迁入本仓，独立部署不再需要 nginx / caddy 再搭一层同源网关。前端调后端用的是<b>相对路径</b>
 * （{@code web/src/api/orgGraph.ts} 的 {@code BASE = '/api/org-graph'}），所以页面与接口必须同源，
 * 这层托管（或等价的反向代理）省不掉。
 *
 * <p><b>退避判据</b>（{@link #resolveDistRoot}）：{@code graph-builder.web.dist-dir} 指向的目录里
 * 没有 {@code index.html} 就整体不注册，服务保持纯 API 形态——宿主以 starter 方式集成时通常没有
 * 这个目录，因此默认值 {@code web/dist} 对宿主无副作用；显式关掉用 {@code WEB_DIST_DIR=}（空串）。
 * 退避时未匹配路径继续抛 {@code NoHandlerFoundException}
 * （{@code spring.mvc.throw-exception-if-no-handler-found}），404 契约与从前逐字节一致。
 *
 * <p><b>开启后的契约差异</b>（仅一处，且刻意）：{@code /**} 有了兜底 handler，未匹配路径不再抛
 * {@code NoHandlerFoundException}，而是由 {@code ResourceHttpRequestHandler} 抛
 * {@code NoResourceFoundException}；{@link com.graphbuilder.server.web.GlobalExceptionHandler}
 * 对两者给出<b>同一个</b> 404 响应体，所以 {@code /api/*} 打错路径的对外行为不变。
 * 非接口路径（前端深链 {@code /builder}、{@code /review} 等）按 SPA 语义回落 {@code index.html}，
 * 对齐 {@code web/nginx.conf} 的 {@code try_files}。
 *
 * <p>控制器的 {@code RequestMappingHandlerMapping}（order 0）优先级高于资源 handler
 * （order {@code Integer.MAX_VALUE - 1}），所以 {@code /api/**}、{@code /healthz} 一律先走控制器，
 * 不会被静态文件盖掉。
 *
 * @see SpaResourceResolver
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebStaticConfiguration implements WebMvcConfigurer {

    private static final Logger LOG = LoggerFactory.getLogger(WebStaticConfiguration.class);
    private static final String INDEX_HTML = "index.html";

    private final GraphBuilderProperties properties;
    private final String serverPort;

    public WebStaticConfiguration(GraphBuilderProperties properties,
                                 @Value("${server.port:8080}") String serverPort) {
        this.properties = properties;
        this.serverPort = serverPort;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // /docs/**、/tools/** 必须先于 /** 注册（注册顺序即匹配优先级）：
        // 前者对齐 Node 版「/tools 托管 web/public/tools，不依赖 dist 构建」的口径，
        // 后者补上 Node 版 /docs/* 文档静态托管。
        registerStaticRoot(registry, "/docs/**", properties.getWeb().getDocsDir(), "文档");
        registerStaticRoot(registry, "/tools/**", properties.getWeb().getToolsDir(), "独立工具页");

        Optional<Path> dist = resolveDistRoot(properties.getWeb());
        if (dist.isEmpty()) {
            return;
        }
        registry.addResourceHandler("/**")
                // toUri() 对目录自带结尾斜杠，而 addResourceLocations 要求 location 以 / 结尾
                .addResourceLocations(dist.get().toUri().toString())
                // 不缓存解析结果：dev 下反复 build:web 之后要立刻看到新产物
                .resourceChain(false)
                .addResolver(new SpaResourceResolver());
        LOG.info("[graph-builder] 前端已托管：http://localhost:{} （产物 {}）", serverPort, dist.get());
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // 根路径单独兜底：/** 的资源 handler 不接管空路径，访问 http://host:port/ 会落到
        // NoHandlerFoundException → 404 JSON（深链 /builder 反过来是正常的）。这里显式转发
        // index.html，与 nginx 的 try_files $uri $uri/ /index.html 对齐；dist 不存在时不注册，
        // 保持纯 API 形态。
        if (resolveDistRoot(properties.getWeb()).isEmpty()) {
            return;
        }
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    private static void registerStaticRoot(ResourceHandlerRegistry registry, String pattern,
                                           Path configured, String label) {
        Optional<Path> root = resolveStaticRoot(configured, label);
        if (root.isEmpty()) {
            return;
        }
        registry.addResourceHandler(pattern)
                .addResourceLocations(root.get().toUri().toString())
                .resourceChain(false)
                .addResolver(new DirectoryIndexResolver());
        LOG.info("[graph-builder] {}已托管：{} → {}", label, pattern, root.get());
    }

    /**
     * 解析静态目录：目录存在即托管（与 {@link #resolveDistRoot} 不同，不要求 index.html）。
     *
     * @return 归一化后的绝对路径；未配置 / 配空 / 目录不存在时为 {@link Optional#empty()}
     */
    static Optional<Path> resolveStaticRoot(Path configured, String label) {
        if (configured == null || configured.toString().isBlank()) {
            return Optional.empty();
        }
        Path root = configured.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            LOG.info("[graph-builder] 未托管{}：目录不存在 {}", label, root);
            return Optional.empty();
        }
        return Optional.of(root);
    }

    /**
     * 解析出「可托管的前端根目录」，判据是目录存在且里面有 {@code index.html}。
     *
     * <p>抽成静态方法是为了可单测：本仓测试一律直接 {@code new} 被测对象（沙箱禁 socket，
     * 起不了真 Servlet 上下文），而 {@code ResourceHandlerRegistry} 的自省入口
     * （{@code getHandlerMapping} / {@code hasMappingForPattern}）都是 {@code protected}，
     * 只能把「该不该注册」这个决策单独拎出来验。
     *
     * @return 归一化后的绝对路径；未配置 / 配空 / 目录不存在 / 缺 index.html 时为 {@link Optional#empty()}
     */
    static Optional<Path> resolveDistRoot(GraphBuilderProperties.Web web) {
        Path configured = web.getDistDir();
        if (configured == null || configured.toString().isBlank()) {
            LOG.info("[graph-builder] 未配置前端产物目录（web.dist-dir 为空），按纯 API 服务运行");
            return Optional.empty();
        }
        Path dist = configured.toAbsolutePath().normalize();
        if (!Files.isDirectory(dist) || !Files.isRegularFile(dist.resolve(INDEX_HTML))) {
            LOG.info("[graph-builder] 未托管前端产物：{} 下没有 {}，按纯 API 服务运行"
                    + "（需要页面请先 npm run build:web）", dist, INDEX_HTML);
            return Optional.empty();
        }
        return Optional.of(dist);
    }

    /**
     * 目录请求回落 {@code index.html}（对齐 Node 版 {@code /tools/*} 的目录处理）。
     *
     * <p>{@link PathResourceResolver} 自身已做路径穿越防护（越界返回 null），
     * 这里只负责把「命中目录」改写成该目录下的 {@code index.html}。
     */
    static final class DirectoryIndexResolver extends PathResourceResolver {

        @Override
        protected Resource getResource(String resourcePath, Resource location) throws IOException {
            try {
                Path root = Paths.get(location.getURI());
                Path target = root.resolve(resourcePath).normalize();
                if (target.startsWith(root) && Files.isDirectory(target)) {
                    String base = resourcePath.endsWith("/")
                            ? resourcePath.substring(0, resourcePath.length() - 1)
                            : resourcePath;
                    return super.getResource(base.isEmpty() ? "index.html" : base + "/index.html", location);
                }
            } catch (RuntimeException exception) {
                // 非 file: location（classpath / jar）不存在目录语义，按父类原逻辑处理
            }
            return super.getResource(resourcePath, location);
        }
    }
}
