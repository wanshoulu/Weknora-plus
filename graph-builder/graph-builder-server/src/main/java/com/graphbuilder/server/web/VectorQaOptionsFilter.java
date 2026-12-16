package com.graphbuilder.server.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * {@code OPTIONS /api/vector-qa/**} 的<b>唯一出口</b>（批次 V8d）：在进 {@code DispatcherServlet}
 * 之前就把这一发交给 {@link VectorQaRouter}，对位 Node {@code routes/vector-qa.js:973} 那个
 * 「在 {@code parseBody} <b>之前</b>就 {@code writeHead(204, 三条 CORS 头)} + {@code end()}」的短路。
 *
 * <p><b>为什么非得有个 Filter，controller 不够</b>（两条都是宿主机 V9 冒烟 + 沙箱实测出来的，
 * 现场由 {@code VectorQaOptionsFilterTest} 钉住）：
 * <ol>
 *   <li>方法级 {@code @RequestMapping} <b>不写 method 列表</b>时，spring-webmvc 6.1.14 的
 *       {@code RequestMethodsRequestCondition.getMatchingCondition} 里有一条硬编码：
 *       {@code methods.isEmpty() && "OPTIONS".equals(request.getMethod()) && dispatcherType != ERROR}
 *       ⇒ <b>返回 null</b>（判成不匹配）。于是 {@code RequestMappingInfoHandlerMapping.handleNoMatch}
 *       把这一发交给 Spring 自己的 {@code HttpOptionsHandler}，答
 *       <b>200 + {@code Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS} + {@code Accept-Patch:}</b>，
 *       而 {@link VectorQaController#dispatch} <b>一次都不会被调用</b>。
 *       ⚠ 这一层{@code RequestMappingHandlerMapping.getHandler} 单独看是照不到的：它返回的
 *       <b>也是</b>一个 {@code HandlerMethod}，只是 bean 换成了 {@code HttpOptionsHandler}
 *       （要断 {@code getBeanType()} 才分得出来）。</li>
 *   <li>那就把 method 列表写全（含 {@code OPTIONS}）？实测<b>能</b>进 {@code dispatch}，
 *       但 {@code FrameworkServlet.doOptions} 在 {@code processRequest} 之后还有一步：
 *       「响应里<b>没有</b> {@code Allow} 头，就再跑一遍 {@code HttpServlet.doOptions}」
 *       ⇒ 我们那份 204 上会被<b>补一个</b> {@code Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS, TRACE, PATCH}。
 *       契约是 <b>204 + 正好三条 CORS 头</b>（golden 逐字），多一条就是分叉；
 *       而自己写一条 {@code Allow} 去骗过那个早退，同样多一条。</li>
 * </ol>
 *
 * <p>Filter 在 {@code DispatcherServlet} <b>之前</b>跑 ⇒ 上面两条一起绕开。顺带也绕开了 Spring 的
 * CORS 层（{@code AbstractHandlerMapping} 会把带 {@code Origin} + {@code Access-Control-Request-Method}
 * 的真预检换成 {@code PreFlightHandler}、由插在第 0 位的 CORS 拦截器答 <b>403
 * {@code Invalid CORS request}</b>）⇒ 台账 <b>#277</b> / {@code docs/05} §12 的 <b>R10</b>
 * <b>就此关闭</b>：跨域真预检现在也是 204 + 那三条，与 Node 逐字相同（用户已拍板同源部署，
 * 所以这里<b>不需要</b>配 allowed origins——那三条头是 golden 里抄来的固定值，不是按 Origin 算的）。
 *
 * <p><b>状态码与头一律来自 {@link VectorQaRouter}</b>，这里一份都不抄：抄一份就会漂
 * （Node 改了 {@code CORS_HEADERS}、这里忘改，编译期与对拍都一声不响），
 * 与 {@link VectorQaController} 只留一个 {@code dispatch} 方法是同一条理由。
 *
 * <p><b>不读请求体</b>：Node 在 {@code parseBody} 之前就短路了，所以这里构造
 * {@link VectorQaHttpRequest} 时 {@code body} 恒 {@code null}——OPTIONS 带多大的体都不会被缓冲。
 *
 * <p><b>只拦这一条前缀</b>：Node 全仓只有 {@code routes/vector-qa.js:973} 一处 OPTIONS 短路，
 * org-graph 那 52 个端点<b>没有</b>，所以这里也不能替它们答（{@code shouldNotFilter} 双重把关：
 * 方法必须是 {@code OPTIONS}、路径必须在 {@link VectorQaRouter#PREFIX} 下）。
 * 判定口径与 {@link VectorQaRouter#handle} <b>完全一致</b>（都用<b>未解码</b>的
 * {@code getRequestURI()}、都不剥 {@code context-path}）⇒ 不会出现「Filter 拦了、router 说不管」的裂缝；
 * 万一 {@code handle} 真返回 {@code false}（URL 解析失败），就 {@code chain.doFilter} 交回宿主，
 * 与 Node 的 {@code return false}（「交回宿主继续派」）同义。
 *
 * <p>⚠ 宿主若<b>覆盖</b>这个 Bean（比如平台自己有统一 CORS 网关），OPTIONS 会退回
 * {@code DispatcherServlet} 那条路 ⇒ 现象就是 <b>200 + {@code Allow}</b>，不是 204。
 * 排查见 {@code docs/02-api-contract.md} §7.2 与 {@code V9-host-runbook.md} §10。
 */
public class VectorQaOptionsFilter extends OncePerRequestFilter {

    private final VectorQaRouter router;

    public VectorQaOptionsFilter(VectorQaRouter router) {
        this.router = router;
    }

    /** 状态码与那三条头的<b>唯一来源</b>（装配测试用它断「容器里那一份 router」）。 */
    public VectorQaRouter router() {
        return router;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"OPTIONS".equals(request.getMethod()) || !underPrefix(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        if (!router.handle(optionsRequest(request), captured)) {
            chain.doFilter(request, response);
            return;
        }
        VectorQaController.write(captured, response);
    }

    /**
     * {@code OPTIONS} 专用的那一面：Node 在这一发上不碰请求体 ⇒ {@code body} 恒 {@code null}。
     *
     * <p>其余三面与 {@link VectorQaController#read} 同源（{@code method} / {@code url} / {@code Host} 头），
     * 所以路由看到的东西与走 controller 时逐字相同。
     */
    static VectorQaHttpRequest optionsRequest(HttpServletRequest request) {
        return new VectorQaHttpRequest(request.getMethod(), VectorQaController.urlOf(request),
                request.getHeader("Host"), null);
    }

    /** {@code pathname !== PREFIX && !pathname.startsWith(PREFIX + '/')} 的反面（与 router 同口径）。 */
    static boolean underPrefix(String path) {
        return path != null
                && (path.equals(VectorQaRouter.PREFIX) || path.startsWith(VectorQaRouter.PREFIX + "/"));
    }
}
