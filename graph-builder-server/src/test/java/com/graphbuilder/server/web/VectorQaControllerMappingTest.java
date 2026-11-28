package com.graphbuilder.server.web;

import com.graphbuilder.server.service.VectorQaService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPatternParser;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link VectorQaController} 在 <b>Spring 里注册成什么路径</b>（批次 V8c 的回归钉，台账 #276）。
 *
 * <p><b>为什么非得单独钉一层</b>：V7 交付时 19 个端点「全部实现」的判据是 L 段 182 例 +
 * {@code VectorQaControllerTest} 的 8 例，可这两层驱动的都是<b>直接构造</b>的
 * {@link VectorQaHttpRequest} —— 它们从 {@code dispatch} 或 {@code router.handle} 开始跑，
 * <b>绕开了「Spring 把请求派给谁」这一步</b>。于是类级 {@code @RequestMapping(PREFIX)} 与
 * 方法级 {@code @RequestMapping({"/api/vector-qa", "/api/vector-qa/**"})} 拼成
 * {@code /api/vector-qa/api/vector-qa/**} 这种「一眼就该看出来的错」，
 * 在 1977 例全绿的情况下活到了宿主机冒烟的第一发（{@code GET /api/vector-qa/env} →
 * 404 {@code ORG_GRAPH_ROUTE_NOT_FOUND}，因为 {@code throw-exception-if-no-handler-found=true}
 * 把它交给了 {@code GlobalExceptionHandler} 的兜底壳）。
 *
 * <p><b>钉法</b>：两侧都钉，缺一侧就会漏。
 * <ol>
 *   <li><b>注册面</b>——照 Spring 自己的口径（{@link RequestMappingInfo#combine}）把两级注解拼起来，
 *       断言产物<b>正好</b>是 {@code /api/vector-qa} 与 {@code /api/vector-qa/**} 两条；</li>
 *   <li><b>派发面</b>——真起一个只装了本控制器的 {@link RequestMappingHandlerMapping}，
 *       对 19 个端点 + 裸前缀逐个 {@code getHandler}，断言拿到的都是 {@code VectorQaController#dispatch}；
 *       再断言前缀外的路径<b>一个都不吃</b>（兜底写成 {@code /**} 就会吃掉整站，
 *       那是另一个方向的同一个错）。</li>
 * </ol>
 *
 * <p>⚠⚠ <b>V8d 补的第三个盲点：{@code OPTIONS} 在 mapping 层就轮不到我们</b>。
 * spring-webmvc 6.1.14 的 {@code RequestMethodsRequestCondition.getMatchingCondition} 对
 * 「<b>空</b> methods 列表 + {@code OPTIONS} + 非 ERROR 派发」硬编码<b>返回 null</b>（判不匹配），
 * 于是 {@code RequestMappingInfoHandlerMapping.handleNoMatch} 把这一发交给 Spring 自己的
 * {@code HttpOptionsHandler} ⇒ 答 <b>200 + {@code Allow} + {@code Accept-Patch}</b>，
 * {@code dispatch} 一次都不跑。而 {@code getHandler} 返回的<b>也是</b>一个 {@code HandlerMethod}
 * ⇒ 只断 {@code isInstanceOf(HandlerMethod.class)} 是一条<b>假保险</b>（V7–V8c 三轮它都绿着，
 * 线上却是坏的）；要断 {@code getBeanType()} 才分得出来。真答这一发的是
 * {@link VectorQaOptionsFilter}（在进 {@code DispatcherServlet} 之前），现场见
 * {@code VectorQaOptionsFilterTest}。
 *
 * <p>⚠ 期望值一律写<b>字面量</b>（{@code "/api/vector-qa"} 而不是 {@code VectorQaRouter.PREFIX}）：
 * 常量被改错时，引常量的断言会跟着一起错（V6 立的字面量纪律）。
 */
@DisplayName("vector-qa 的 Spring 注册路径：单前缀 + 兜底（V8c 回归钉）")
class VectorQaControllerMappingTest {

    /** Node 的 {@code const PREFIX = '/api/vector-qa'}（字面量，不引 {@code VectorQaRouter.PREFIX}）。 */
    private static final String PREFIX = "/api/vector-qa";

    /** 端点数：Node 的 {@code ROUTES} 表就是 19 条（字面量，不许跟着 {@code routes().size()} 漂）。 */
    private static final int ENDPOINTS = 19;

    /** 路径参数的样本值：只为拼出一条真路径，值本身不参与断言。 */
    private static final Map<String, String> SAMPLES =
            Map.of("id", "vq-1", "runId", "run-1", "tsId", "ts-1");

    // ── 注册面 ──

    @Test
    @DisplayName("注册路径正好两条：前缀本身 + 前缀/**（方法级重抄绝对前缀就会拼出双前缀）")
    void registeredPatternsAreTheSinglePrefix() throws Exception {
        assertThat(registeredPatterns(true))
                .as("Spring Boot 3 的缺省匹配策略（PathPatternParser）下拼出来的注册路径")
                .containsExactlyInAnyOrder(PREFIX, PREFIX + "/**");
        assertThat(registeredPatterns(false))
                .as("宿主若把 matching-strategy 调回 ant-path-matcher，拼出来也一样")
                .containsExactlyInAnyOrder(PREFIX, PREFIX + "/**");
        assertThat(registeredPatterns(true))
                .as("V7 那个 bug 的形状：双前缀")
                .noneMatch(pattern -> pattern.contains(PREFIX + PREFIX));
    }

    // ── 派发面 ──

    @Test
    @DisplayName("19 个端点逐个都能派到 dispatch，且到了路由表这一侧也确实命中一条")
    void allNineteenEndpointsResolveToDispatch() throws Exception {
        VectorQaRouter router = router();
        assertThat(router.routes()).as("端点数").hasSize(ENDPOINTS);

        try (AnnotationConfigWebApplicationContext context = context()) {
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            List<String> resolved = new ArrayList<>();
            for (VectorQaRouter.Route route : router.routes()) {
                String path = pathOf(route);
                Object handler = handlerOf(mapping, route.method(), path, false);
                assertThat(handler)
                        .as("%s %s 应当派给 VectorQaController（拿到 %s 就是没注册上）",
                                route.method(), path, describe(handler))
                        .isInstanceOf(HandlerMethod.class);
                HandlerMethod method = (HandlerMethod) handler;
                assertThat(method.getBeanType()).isEqualTo(VectorQaController.class);
                assertThat(method.getMethod().getName()).isEqualTo("dispatch");
                // 派发对了只是一半：路由表这一侧也要真命中，否则还是 404 VECTOR_QA_NOT_FOUND
                assertThat(router.matchRoute(route.method(), segments(path)))
                        .as("%s %s 在 ROUTES 表里有条目", route.method(), path)
                        .isNotNull();
                resolved.add(route.method() + " " + path);
            }
            assertThat(resolved).as("19 个端点一个都不能漏").hasSize(ENDPOINTS);
        }
    }

    @Test
    @DisplayName("OPTIONS 在单前缀下命中 dispatch：裸前缀与深路径都 204 + 三条 CORS 头 + 空体")
    void optionsResolvesToDispatchUnderTheSinglePrefix() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            for (String path : List.of(PREFIX, PREFIX + "/tasks",
                    PREFIX + "/tasks/vq-1/runs/run-1/export")) {
                // ⚠ 别只断 isInstanceOf(HandlerMethod)：Spring 的 HttpOptionsHandler 也被包成
                // HandlerMethod（V7–V8c 那条假保险就是这么来的，见类注释）
                Object optionsHandler = handlerOf(mapping, "OPTIONS", path, false);
                assertThat(optionsHandler).isInstanceOf(HandlerMethod.class);
                assertThat(((HandlerMethod) optionsHandler).getBeanType().getSimpleName())
                        .as("OPTIONS %s 在 mapping 层被 Spring 的 HttpOptionsHandler 截胡，不是我们的 dispatch", path)
                        .isEqualTo("HttpOptionsHandler");

                // controller/router 这一层的形状照旧钉住：V8d 的 Filter 委托的就是同一个 router，
                // 204 与那三条头只有一个来源（变异体 V8d-M04 钉的正是「不许自己抄一份」）
                MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", path);
                request.setRequestURI(path);
                MockHttpServletResponse response = new MockHttpServletResponse();
                controller().dispatch(request, response);

                assertThat(response.getStatus()).as("OPTIONS %s", path).isEqualTo(204);
                assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("*");
                assertThat(response.getHeader("Access-Control-Allow-Methods"))
                        .isEqualTo("GET, POST, PUT, DELETE, OPTIONS");
                assertThat(response.getHeader("Access-Control-Allow-Headers")).isEqualTo("Content-Type");
                assertThat(response.getContentAsByteArray()).as("204 空体").isEmpty();
                assertThat(response.getHeader("Content-Type"))
                        .as("204 一个头都不许多（Spring 的 converter 没参与）")
                        .isNull();
            }
        }
    }

    @Test
    @DisplayName("裸前缀 GET /api/vector-qa 也归我们：404 的壳是 VECTOR_QA_NOT_FOUND，不是宿主的兜底")
    void barePrefixIsOursAndAnswersVectorQaNotFound() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            assertThat(handlerOf(mapping, "GET", PREFIX, false))
                    .as("GET %s（段数为 0）必须落在我们手里，否则会掉进 GlobalExceptionHandler 的 "
                            + "ORG_GRAPH_ROUTE_NOT_FOUND 壳——那正是宿主机冒烟第①步看到的现象", PREFIX)
                    .isInstanceOf(HandlerMethod.class);

            MockHttpServletRequest request = new MockHttpServletRequest("GET", PREFIX);
            request.setRequestURI(PREFIX);
            MockHttpServletResponse response = new MockHttpServletResponse();
            controller().dispatch(request, response);

            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                    .isEqualTo("{\"success\":false,\"error\":{\"code\":\"VECTOR_QA_NOT_FOUND\","
                            + "\"message\":\"接口不存在\"}}");
        }
    }

    @Test
    @DisplayName("兜底不越界：前缀外的路径一个都不吃（写成 /** 就会吃掉整站）")
    void mappingDoesNotSwallowOtherDomains() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            for (String path : List.of("/api/org-graph/assets", "/api/graph-builder/tools/node-review",
                    "/api/vector-qa-x", "/api/vector-qaX/tasks", "/healthz", "/")) {
                assertThat(handlerOf(mapping, "GET", path, false))
                        .as("GET %s 不该派给 vector-qa 的兜底", path)
                        .isNull();
                assertThat(handlerOf(mapping, "OPTIONS", path, false))
                        .as("OPTIONS %s 同上", path)
                        .isNull();
            }
            // 注意 /api/vector-qa/ 带斜杠是**该**命中的（Node 的 segments() 会滤掉空段）
            assertThat(handlerOf(mapping, "GET", PREFIX + "/", false))
                    .as("GET %s/ 仍归我们", PREFIX)
                    .isInstanceOf(HandlerMethod.class);
        }
    }

    /**
     * ⚠ <b>已知的 Node↔Java 分歧（台账 #277）</b>：带 {@code Origin} + {@code Access-Control-Request-Method}
     * 的<b>浏览器真预检</b>轮不到我们的 {@code dispatch}。
     *
     * <p>机制（spring-webmvc 6.1.14 实测 + 反编译核对）：{@code AbstractHandlerMapping.getHandler} 一看是
     * 预检就把链子换成 {@code PreFlightHandler}，而它<b>同时被插到拦截器 0 位</b> ⇒
     * {@code DispatcherServlet} 先跑它的 {@code preHandle} → {@code DefaultCorsProcessor.processRequest}；
     * 本工程<b>没有</b>注册任何 {@code CorsConfiguration}（全仓 grep 只有
     * {@code VectorQaRouter.corsHeaders()} 那三条），config 为 {@code null} 时预检一律
     * {@code rejectRequest} ⇒ <b>403 + "Invalid CORS request"</b>，我们的 204 永远写不出去。
     *
     * <p>Node 侧对同一发请求是 <b>204 + 三条 CORS 头</b>（{@code routes/vector-qa.js:973}）
     * ⇒ 若不管，<b>跨域前端在 Java 侧会被浏览器挡住</b>。同源部署（nginx 同时发前端与代理 {@code /api}）
     * 浏览器根本不发预检，本来就不受影响；{@code curl -X OPTIONS}（没有 {@code Origin}）也走不到这一层，
     * 但它在 V8d 之前同样被 Spring 截胡成 <b>200 + {@code Allow}</b>
     * （见 {@link #optionsResolvesToDispatchUnderTheSinglePrefix()}）。
     *
     * <p>✅ <b>批次 V8d 已按①落地 ⇒ 台账 #277 / {@code docs/05} §12 的 R10 关闭</b>：
     * {@link VectorQaOptionsFilter} 在进 {@code DispatcherServlet} <b>之前</b>就把 {@code OPTIONS}
     * （含真预检）交给 router 答 204 + 那三条，Spring 的 CORS 层根本轮不到
     * （现场见 {@code VectorQaOptionsFilterTest#crossOriginPreflightIsAnsweredTheSameWay}）。
     * 用户已拍板<b>同源部署</b> ⇒ 这里<b>不需要</b>配 allowed origins（那三条头是 golden 里的固定值，
     * 不是按 {@code Origin} 算的）。另一条路（注册 {@code CorsConfiguration} 让 Spring 自己答）
     * 刻意<b>没走</b>：那会是 <b>200</b> + 多一个 {@code Vary} 与 {@code Max-Age}，<b>不是</b> Node 的形状。
     *
     * <p>⚠ 本条现在钉的是「<b>Spring 那一层的原始行为</b>」：它既解释了 Filter 为什么必须存在，
     * 也是 Filter 被摘掉 / 被宿主覆盖时的<b>报警器</b>。改了就把它一起改。
     */
    @Test
    @DisplayName("跨域真预检在 Spring 那一层是 403 ⇒ 必须有 VectorQaOptionsFilter 挡在前面（#277 已由 V8d 关闭）")
    void crossOriginPreflightNeverReachesDispatch() throws Exception {
        try (AnnotationConfigWebApplicationContext context = context()) {
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);

            // ① 派发面：预检被换成 Spring 自己的 PreFlightHandler，不再是 VectorQaController#dispatch
            Object handler = handlerOf(mapping, "OPTIONS", PREFIX + "/tasks", true);
            assertThat(handler).as("预检的 handler").isNotNull();
            assertThat(handler).as("预检不落我们的 dispatch").isNotInstanceOf(HandlerMethod.class);
            assertThat(handler.getClass().getSimpleName())
                    .as("spring-webmvc 6.1.14 里这个类叫 PreFlightHandler")
                    .isEqualTo("PreFlightHandler");

            // ② 客户端实际看到的：PreFlightHandler 的 preHandle 就是 DefaultCorsProcessor 那一发
            MockHttpServletRequest preflight = new MockHttpServletRequest("OPTIONS", PREFIX + "/tasks");
            preflight.setRequestURI(PREFIX + "/tasks");
            preflight.addHeader("Origin", "http://localhost:5173");
            preflight.addHeader("Access-Control-Request-Method", "POST");
            preflight.addHeader("Access-Control-Request-Headers", "content-type");
            MockHttpServletResponse rejected = new MockHttpServletResponse();
            boolean allowed = new DefaultCorsProcessor().processRequest(null, preflight, rejected);
            assertThat(allowed).as("没有 CorsConfiguration ⇒ 预检被拒").isFalse();
            assertThat(rejected.getStatus()).as("Node 在这一发上是 204 + 三条 CORS 头").isEqualTo(403);
            assertThat(rejected.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("Invalid CORS request");
            assertThat(rejected.getHeader("Access-Control-Allow-Origin"))
                    .as("浏览器拿不到 Allow-Origin ⇒ 跨域前端会被挡住")
                    .isNull();

            // ③ 对照：同源 / curl 那种「没有 Origin 的 OPTIONS」照旧落我们的 dispatch，204 + 三条头
            assertThat(handlerOf(mapping, "OPTIONS", PREFIX + "/tasks", false))
                    .as("不带 Origin 的 OPTIONS 仍归我们")
                    .isInstanceOf(HandlerMethod.class);
        }
    }

    // ── 助手 ──

    /** 照 Spring 自己的口径拼两级注解（= {@code RequestMappingInfoHandlerMapping.getMappingForMethod}）。 */
    private static Set<String> registeredPatterns(boolean pathPatternParser) throws Exception {
        RequestMappingInfo.BuilderConfiguration options = new RequestMappingInfo.BuilderConfiguration();
        if (pathPatternParser) {
            options.setPatternParser(PathPatternParser.defaultInstance);
        }
        RequestMapping typeLevel = VectorQaController.class.getAnnotation(RequestMapping.class);
        assertThat(typeLevel).as("类级 @RequestMapping").isNotNull();
        assertThat(typeLevel.value()).as("类级路径就是前缀本身").containsExactly(PREFIX);
        Method dispatch = VectorQaController.class.getDeclaredMethod("dispatch",
                HttpServletRequest.class, HttpServletResponse.class);
        RequestMapping methodLevel = dispatch.getAnnotation(RequestMapping.class);
        assertThat(methodLevel).as("dispatch 上的 @RequestMapping").isNotNull();
        return RequestMappingInfo.paths(typeLevel.value()).options(options).build()
                .combine(RequestMappingInfo.paths(methodLevel.value()).options(options).build())
                .getPatternValues();
    }

    /** 只装本控制器的 handler mapping（Boot 3 缺省的 PathPatternParser 策略）。 */
    private static AnnotationConfigWebApplicationContext context() {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(MappingConfig.class);
        context.refresh();
        return context;
    }

    static class MappingConfig {
        @Bean
        VectorQaController vectorQaController() {
            return controller();
        }

        @Bean
        RequestMappingHandlerMapping requestMappingHandlerMapping() {
            RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
            mapping.setPatternParser(PathPatternParser.defaultInstance);
            return mapping;
        }
    }

    /** {@code mapping.getHandler(...)} 的原始产物（可能是 HandlerMethod、Spring 的 PreFlightHandler，或 null）。 */
    private static Object handlerOf(RequestMappingHandlerMapping mapping, String method, String path,
                                    boolean crossOrigin) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        if (crossOrigin) {
            request.addHeader("Origin", "http://localhost:5173");
            request.addHeader("Access-Control-Request-Method", "POST");
            request.addHeader("Access-Control-Request-Headers", "content-type");
        }
        ServletRequestPathUtils.parseAndCache(request);
        HandlerExecutionChain chain = mapping.getHandler(request);
        return chain == null ? null : chain.getHandler();
    }

    private static String describe(Object handler) {
        return handler == null ? "NO-HANDLER" : handler.getClass().getSimpleName();
    }

    private static VectorQaController controller() {
        return new VectorQaController(router());
    }

    /** 只走「不碰 service」的路径 ⇒ 四个依赖全给 null 就够（同 {@code VectorQaControllerTest}）。 */
    private static VectorQaRouter router() {
        return new VectorQaRouter(new VectorQaService(null, null, null, null), null);
    }

    private static String pathOf(VectorQaRouter.Route route) {
        StringBuilder path = new StringBuilder(PREFIX);
        for (String part : route.parts()) {
            path.append('/').append(part.startsWith(":") ? sample(part.substring(1)) : part);
        }
        return path.toString();
    }

    private static String sample(String name) {
        String value = SAMPLES.get(name);
        assertThat(value).as("路径参数 :%s 需要一个样本值", name).isNotNull();
        return value;
    }

    /** {@code pathname.slice(PREFIX.length).split('/').filter(Boolean)}。 */
    private static List<String> segments(String path) {
        List<String> segments = new ArrayList<>();
        for (String part : path.substring(PREFIX.length()).split("/")) {
            if (!part.isEmpty()) {
                segments.add(part);
            }
        }
        return segments;
    }
}
