package com.graphbuilder.server.web;

import com.graphbuilder.server.config.GraphBuilderServerConfiguration;
import com.graphbuilder.server.service.VectorQaService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletConfig;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link VectorQaOptionsFilter}：{@code OPTIONS /api/vector-qa/**} 必须在<b>进
 * {@code DispatcherServlet} 之前</b>被交回 {@link VectorQaRouter}（批次 V8d，台账 #279）。
 *
 * <p><b>为什么这一层非得单独钉</b>：宿主机 V9 冒烟第②步实测 {@code OPTIONS /api/vector-qa/tasks}
 * 返回 <b>200 + {@code Allow}</b>，而契约（Node {@code routes/vector-qa.js:973}）是
 * <b>204 + 正好三条 CORS 头、无 {@code Content-Type}</b>。V7/V8c 那三层测试
 * （L 段 182 例 golden、{@code VectorQaControllerTest} 8 例、{@code VectorQaControllerMappingTest} 6 例）
 * <b>全都照不到</b>：前两层直接构造 {@code VectorQaHttpRequest}（连 Servlet 都没有），
 * 第三层只走到 {@code RequestMappingHandlerMapping.getHandler}——而它对 OPTIONS 返回的
 * <b>也是</b>一个 {@code HandlerMethod}，只是 bean 是 Spring 自己的 {@code HttpOptionsHandler}
 * （不断 {@code getBeanType()} 就分不出来）。⇒ 与 #276 同一条纪律的<b>再下一层</b>：
 * <b>「注册面对了」不等于「Servlet 派发面对了」</b>。
 *
 * <p><b>钉法</b>：① 过滤器单元面（204 + 头的<b>插入序</b>与字面值、不碰请求体、
 * 越界与别的方法一律放行、router 不管时交回宿主）；② <b>真 {@code DispatcherServlet}</b> 面
 * ——先照 Spring 原样跑一遍（钉住「没有这个 Filter 就是 200 + {@code Allow}」这个根因），
 * 再把 Filter 串在它前面跑一遍（钉住线上真实那一发的形状：204、正好三条头、
 * <b>没有</b> {@code Allow} / {@code Accept-Patch}、servlet 一次都没跑）；
 * ③ 装配面（第 27 个 {@code @Bean}、Bean 名即覆盖点、依赖的是 router 而不是自己抄一份头）。
 *
 * <p>⚠ 期望值一律写<b>字面量</b>（{@code "/api/vector-qa"}、三条头的值），
 * 不引 {@code VectorQaRouter.PREFIX} / {@code CORS_HEADERS}——常量被改错时，
 * 引常量的断言会跟着一起错（V6 立的字面量纪律）。
 */
@DisplayName("vector-qa 的 OPTIONS：Filter 在 DispatcherServlet 之前把它交回 router（V8d）")
class VectorQaOptionsFilterTest {

    /** Node 的 {@code const PREFIX = '/api/vector-qa'}（字面量）。 */
    private static final String PREFIX = "/api/vector-qa";

    /** Node {@code writeHead(204, {...})} 的三条头，<b>顺序即插入序</b>（字面量）。 */
    private static final List<String> CORS_HEADER_NAMES = List.of(
            "Access-Control-Allow-Origin", "Access-Control-Allow-Methods", "Access-Control-Allow-Headers");

    // ── ① 过滤器单元面 ──

    @Test
    @DisplayName("前缀下的 OPTIONS 由 router 答：204 + 正好三条 CORS 头（含顺序）+ 空体 + 不再往 chain 走")
    void optionsUnderPrefixIsAnsweredByTheRouter() throws Exception {
        for (String path : List.of(PREFIX, PREFIX + "/tasks",
                PREFIX + "/tasks/vq-1/runs/run-1/export", PREFIX + "/env")) {
            MockHttpServletRequest request = options(path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            RecordingChain chain = new RecordingChain();

            filter().doFilter(request, response, chain);

            assertThat(chain.calls).as("OPTIONS %s 不该再往下派", path).isZero();
            assertThat(response.getStatus()).as("OPTIONS %s", path).isEqualTo(204);
            assertThat(response.getHeaderNames())
                    .as("204 一个头都不许多（Spring 的 converter 与 doOptions 都没参与）")
                    .containsExactlyElementsOf(CORS_HEADER_NAMES);
            assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("*");
            assertThat(response.getHeader("Access-Control-Allow-Methods"))
                    .isEqualTo("GET, POST, PUT, DELETE, OPTIONS");
            assertThat(response.getHeader("Access-Control-Allow-Headers")).isEqualTo("Content-Type");
            assertThat(response.getContentAsByteArray()).as("204 空体").isEmpty();
            assertThat(response.getContentType()).as("无 Content-Type").isNull();
        }
    }

    @Test
    @DisplayName("跨域真预检（Origin + Access-Control-Request-Method）也是 204 + 那三条 ⇒ #277 / R10 关闭")
    void crossOriginPreflightIsAnsweredTheSameWay() throws Exception {
        MockHttpServletRequest request = options(PREFIX + "/tasks");
        request.addHeader("Origin", "http://localhost:5173");
        request.addHeader("Access-Control-Request-Method", "POST");
        request.addHeader("Access-Control-Request-Headers", "content-type");
        MockHttpServletResponse response = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();

        filter().doFilter(request, response, chain);

        assertThat(chain.calls).as("轮不到 Spring 的 PreFlightHandler / CORS 拦截器（那会答 403）").isZero();
        assertThat(response.getStatus()).as("Node 在这一发上是 204 + 三条 CORS 头").isEqualTo(204);
        assertThat(response.getHeaderNames()).containsExactlyElementsOf(CORS_HEADER_NAMES);
        assertThat(response.getContentAsString()).as("不是 Spring 那句 Invalid CORS request").isEmpty();
    }

    @Test
    @DisplayName("别的方法一律放行：GET / POST / PUT / DELETE / PATCH / HEAD 一个字都不写，原样交给 chain")
    void otherMethodsPassThroughUntouched() throws Exception {
        for (String method : List.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD")) {
            MockHttpServletRequest request = new MockHttpServletRequest(method, PREFIX + "/tasks");
            request.setRequestURI(PREFIX + "/tasks");
            MockHttpServletResponse response = new MockHttpServletResponse();
            RecordingChain chain = new RecordingChain();

            filter().doFilter(request, response, chain);

            assertThat(chain.calls).as("%s %s 必须往下派", method, PREFIX).isOne();
            assertThat(chain.lastRequest).as("原样传递，不换 request 包装").isSameAs(request);
            assertThat(response.getStatus()).as("%s 不该被写", method).isEqualTo(200);
            assertThat(response.getHeaderNames()).as("%s 一个头都不该有", method).isEmpty();
        }
    }

    @Test
    @DisplayName("前缀外的 OPTIONS 一律放行：org-graph 那 52 个端点没有 OPTIONS 短路，不能替它们答")
    void optionsOutsideThePrefixPassesThrough() throws Exception {
        for (String path : List.of("/api/org-graph/save", "/api/org-graph/quality/scan",
                PREFIX + "-x", PREFIX + "x", "/api/vectorqa/tasks", "/", "/healthz")) {
            MockHttpServletRequest request = options(path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            RecordingChain chain = new RecordingChain();

            filter().doFilter(request, response, chain);

            assertThat(chain.calls).as("OPTIONS %s 不归我们", path).isOne();
            assertThat(response.getStatus()).as("OPTIONS %s", path).isEqualTo(200);
            assertThat(response.getHeaderNames()).as("OPTIONS %s 一个头都不该有", path).isEmpty();
        }
        assertThat(VectorQaOptionsFilter.underPrefix(PREFIX)).isTrue();
        assertThat(VectorQaOptionsFilter.underPrefix(PREFIX + "/")).isTrue();
        assertThat(VectorQaOptionsFilter.underPrefix(PREFIX + "-x")).as("前缀边界").isFalse();
        assertThat(VectorQaOptionsFilter.underPrefix(null)).as("缺 URI 也不能炸").isFalse();
    }

    @Test
    @DisplayName("router 说「不归我管」时交回宿主（chain），与 Node 的 return false 同义，且一个头都不写")
    void unhandledOptionsFallsBackToTheChain() throws Exception {
        MockHttpServletRequest request = options(PREFIX + "/tasks");
        request.addHeader("Host", "%zz");
        MockHttpServletResponse response = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();

        // 前置自证：这一发 router 确实不管（URL 解析失败 ⇒ 连 404 都不给）
        VectorQaHttpResponse direct = new VectorQaHttpResponse();
        assertThat(router().handle(VectorQaOptionsFilter.optionsRequest(request), direct))
                .as("前置：new URL 抛 ⇒ handle 返回 false").isFalse();

        filter().doFilter(request, response, chain);

        assertThat(chain.calls).as("交回宿主继续派").isOne();
        assertThat(response.getStatus()).as("什么都不写（容器给 200 空体）").isEqualTo(200);
        assertThat(response.getHeaderNames()).isEmpty();
    }

    @Test
    @DisplayName("不读请求体：OPTIONS 带 1MB 体也照答 204（Node 在 parseBody 之前就 writeHead 了）")
    void optionsBodyIsNeverRead() throws Exception {
        MockHttpServletRequest request = options(PREFIX + "/tasks");
        request.setContent(new byte[1024 * 1024]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(chain.calls).isZero();
        assertThat(VectorQaOptionsFilter.optionsRequest(request).body())
                .as("body 恒 null ⇒ 不缓冲").isNull();
    }

    // ── ② 真 DispatcherServlet 面（钉根因 + 钉线上那一发的形状）──

    @Test
    @DisplayName("⚠ 根因：没有这个 Filter 时，Spring 自己答 OPTIONS = 200 + Allow，dispatch 一次都不跑")
    void springWithoutTheFilterAnswersOptionsItself() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            DispatcherServlet servlet = servlet(context);

            MockHttpServletResponse response = new MockHttpServletResponse();
            servlet.service(options(PREFIX + "/tasks"), response);

            assertThat(response.getStatus()).as("宿主机 V9 冒烟第②步实测到的就是这个 200").isEqualTo(200);
            assertThat(response.getHeader("Allow"))
                    .as("Spring 的 HttpOptionsHandler 写的（不是 Tomcat 那份：无空格、有 HEAD、无 TRACE）")
                    .isEqualTo("GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS");
            assertThat(response.getHeader("Access-Control-Allow-Origin"))
                    .as("契约要的三条头一条都没有 ⇒ 这一发压根没进 router").isNull();
            assertThat(response.getContentAsByteArray()).isEmpty();

            // 对照：同一张装配图上 GET 照旧进 dispatch（所以「200 + Allow」不是装配坏了，是 OPTIONS 被特判）
            MockHttpServletResponse get = new MockHttpServletResponse();
            servlet.service(new MockHttpServletRequest("GET", PREFIX), get);
            assertThat(get.getStatus()).as("裸前缀 GET 是我们自己的 404 壳").isEqualTo(404);
        }
    }

    @Test
    @DisplayName("串上 Filter 之后，线上那一发逐字对上 Node：204 + 三条头，没有 Allow / Accept-Patch，servlet 没跑")
    void throughTheFilterTheWireShapeMatchesNode() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            DispatcherServlet servlet = servlet(context);
            VectorQaOptionsFilter filter = new VectorQaOptionsFilter(context.getBean(VectorQaRouter.class));
            FilterChain intoServlet = (request, response) -> servlet.service(
                    (jakarta.servlet.http.HttpServletRequest) request,
                    (jakarta.servlet.http.HttpServletResponse) response);

            for (String path : List.of(PREFIX, PREFIX + "/tasks", PREFIX + "/env")) {
                MockHttpServletResponse response = new MockHttpServletResponse();
                filter.doFilter(options(path), response, intoServlet);

                assertThat(response.getStatus()).as("OPTIONS %s", path).isEqualTo(204);
                assertThat(response.getHeaderNames())
                        .as("OPTIONS %s：Allow / Accept-Patch / Vary / Content-Type 一个都不许有", path)
                        .containsExactlyElementsOf(CORS_HEADER_NAMES);
                assertThat(response.getHeader("Allow")).isNull();
                assertThat(response.getContentAsByteArray()).isEmpty();
            }
        }
    }

    // ── ③ 装配面 ──

    @Test
    @DisplayName("第 27 个 @Bean：Bean 名 vectorQaOptionsFilter 即覆盖点，依赖 router（不是自己抄一份头）")
    void registeredAsTheTwentySeventhConditionalBean() throws Exception {
        Method factory = GraphBuilderServerConfiguration.class
                .getMethod("vectorQaOptionsFilter", VectorQaRouter.class);

        assertThat(factory.isAnnotationPresent(Bean.class)).as("@Bean").isTrue();
        assertThat(factory.isAnnotationPresent(ConditionalOnMissingBean.class))
                .as("宿主可覆盖（与其余 27 个 @Bean 同一口径）").isTrue();
        assertThat(factory.getReturnType()).isEqualTo(VectorQaOptionsFilter.class);
        assertThat(factory.getParameterTypes())
                .as("只依赖 router ⇒ 状态码与那三条头只有一个来源").containsExactly(VectorQaRouter.class);

        long beans = java.util.Arrays.stream(GraphBuilderServerConfiguration.class.getMethods())
                .filter(method -> method.isAnnotationPresent(Bean.class)).count();
        assertThat(beans).as("GraphBuilderServerConfiguration 的 @Bean 总数（vector-qa 八个 + 本仓其余二十个）")
                .isEqualTo(28);
    }

    // ── 助手 ──

    private static VectorQaOptionsFilter filter() {
        return new VectorQaOptionsFilter(router());
    }

    /** 只走「不碰 service」的路径 ⇒ 四个依赖全给 null 就够（同 {@code VectorQaControllerMappingTest}）。 */
    private static VectorQaRouter router() {
        return new VectorQaRouter(new VectorQaService(null, null, null, null), null);
    }

    private static MockHttpServletRequest options(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", path);
        request.setRequestURI(path);
        return request;
    }

    /** 只装 vector-qa 那两个 Bean 的最小 MVC 上下文（Boot 的 DispatcherServlet 缺省配置对齐）。 */
    private static AnnotationConfigWebApplicationContext context() {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(Config.class);
        context.refresh();
        return context;
    }

    /** 与 Boot 的 {@code DispatcherServletAutoConfiguration} 同参：dispatchOptionsRequest=true。 */
    private static DispatcherServlet servlet(AnnotationConfigWebApplicationContext context) throws Exception {
        DispatcherServlet servlet = new DispatcherServlet(context);
        servlet.setDispatchOptionsRequest(true);
        servlet.setThrowExceptionIfNoHandlerFound(true);
        servlet.init(new MockServletConfig(context.getServletContext(), "dispatcherServlet"));
        return servlet;
    }

    @EnableWebMvc
    static class Config {
        @Bean
        VectorQaRouter vectorQaRouter() {
            return router();
        }

        @Bean
        VectorQaController vectorQaController(VectorQaRouter router) {
            return new VectorQaController(router);
        }
    }

    /** 记下「有没有被往下派」的 chain。 */
    static final class RecordingChain implements FilterChain {

        private int calls;
        private ServletRequest lastRequest;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            this.calls++;
            this.lastRequest = request;
        }
    }
}
