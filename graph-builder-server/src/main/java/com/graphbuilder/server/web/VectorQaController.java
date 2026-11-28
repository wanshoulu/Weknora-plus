package com.graphbuilder.server.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/vector-qa/*} 的<b>唯一</b>入口：把 Servlet 请求抄成
 * {@link VectorQaHttpRequest}、交给 {@link VectorQaRouter}、再把
 * {@link VectorQaHttpResponse} 的三面写回去（批次 V7）。
 *
 * <p><b>为什么只有一个方法</b>：19 个端点的映射规则全在 {@link VectorQaRouter#routes()} 里，
 * 那里是逐字对位 {@code routes/vector-qa.js:932} 的 {@code ROUTES} 表。若在 Spring 的注解上
 * 再抄一份，就等于同一张表写两遍——两遍就会漂（Node 加一条、Java 的注解忘了一条，
 * 编译期一声不响）。所以这里刻意退化成一个 {@code /**} 兜底方法：
 * Spring 只负责「把这个前缀的请求送到我手上」，<b>选哪个 handler 与 Spring 无关</b>。
 * 同一路数见 {@code OrgGraphController} 的 {@code notFound()} 与 {@code AuditStreamController}。
 *
 * <p>⚠ <b>类级与方法级的 {@code @RequestMapping} 是「拼接」不是「覆盖」</b>：方法级只能写
 * <b>相对</b>路径——{@code ""} 就是前缀本身（{@code GET /api/vector-qa}，Node 在这一发上是
 * 段数为 0 ⇒ 404 {@code VECTOR_QA_NOT_FOUND}，也必须送到这里来），{@code "/**"} 是前缀下的
 * 所有子路径。<b>绝不能</b>在方法级再写一遍绝对前缀：批次 V7 就是这么写的
 * （{@code {"/api/vector-qa", "/api/vector-qa/**"}}），拼出来是
 * {@code /api/vector-qa/api/vector-qa/**} ⇒ 19 个端点在真机上<b>全部 404</b>，
 * 而且因为 {@code spring.mvc.throw-exception-if-no-handler-found=true}，
 * 落到的是 {@code GlobalExceptionHandler} 的 {@code ORG_GRAPH_ROUTE_NOT_FOUND} 壳
 * （看着像「这条前缀被指到别的控制器」，其实是自己没注册上）。
 * 对拍与单测都照不到这一层：L 段 182 例与 {@code VectorQaControllerTest} 的 8 例驱动的都是
 * <b>直接构造</b>的 {@code VectorQaHttpRequest}，绕开了 Spring 的注册路径
 * ⇒ 回归钉是 {@code VectorQaControllerMappingTest}（台账 #276）。
 *
 * <p><b>不加 {@link BodyLimitFilter}</b>：那个过滤器只拦 {@code /api/org-graph/}，
 * 而且它在<b>进 handler 之前</b>就按 {@code Content-Length} 判超限。vector-qa 的 20 MB 上限
 * 必须留在 {@link VectorQaRouteContext#body()} 里才逐字对得上 Node 的
 * {@code parseBody}——那套口径有三条互相咬合的细节（超限后<b>不再缓存</b>后续块、
 * 空体折成 {@code {}} 而不是报错、解析失败是 400 而<b>不是</b> 404），
 * 挪到过滤器里三条全断。
 *
 * <p>⚠ <b>两条生产侧不可达但刻意保留的口径</b>：
 * <ol>
 *   <li>{@link VectorQaRouter#handle} 返回 {@code false} 时（前缀不匹配 / URL 解析失败）
 *       Node 是「交回宿主继续派」。Spring 的 {@code /**} 兜底里<b>没有</b>宿主可交，
 *       于是这里照 Node 的另一种结局处理：什么都不写（容器给 200 空体）。
 *       实际上前缀已经由 {@code @RequestMapping} 保证、Servlet 容器也早就把非法 URL 挡在
 *       连接器层（{@code %E0%A4%A} 那种在 Tomcat 是 400），⇒ 这一支只在直接构造
 *       {@code VectorQaHttpRequest} 的对拍里可达；</li>
 *   <li>{@code request.getRequestURI()} 是<b>未解码</b>原文，正是路由要的那一面；
 *       容器已经替我们做过「非法转义 400」，于是 Java 侧看不到
 *       {@code routeMalformedUrlIsUnhandled} 的现场（那条在 golden 里由直接构造驱动）。</li>
 * </ol>
 */
@RestController
@RequestMapping(VectorQaRouter.PREFIX)
public class VectorQaController {

    private static final String CONTENT_TYPE = "Content-Type";

    private final VectorQaRouter router;

    public VectorQaController(VectorQaRouter router) {
        this.router = router;
    }

    public VectorQaRouter router() {
        return router;
    }

    /**
     * 全部方法（含 {@code OPTIONS}）、前缀本身与全部子路径。
     *
     * <p>⚠ 路径是<b>相对</b>类级 {@link VectorQaRouter#PREFIX} 写的，见类注释里那条「拼接不是覆盖」。
     *
     * <p>返回 {@code void} + 自己写 {@link HttpServletResponse}：响应可能是 JSON、
     * 可能是裸 CSV（{@code Content-Disposition} 下载）、也可能是 204 无体，
     * 让 Spring 的 {@code HttpMessageConverter} 参与就得多绕一层 {@code ResponseEntity}，
     * 而且它会「好心」补 {@code Content-Type} ——那正是 {@code OPTIONS} 204 必须<b>没有</b>的头。
     */
    @RequestMapping({"", "/**"})
    public void dispatch(HttpServletRequest request, HttpServletResponse response) throws IOException {
        VectorQaHttpResponse captured = new VectorQaHttpResponse();
        boolean handled = router.handle(read(request), captured);
        if (!handled) {
            return;
        }
        write(captured, response);
    }

    /** {@code req.url}：请求行里的<b>原始</b> URL（含查询、<b>未</b>解码）。 */
    static String urlOf(HttpServletRequest request) {
        String query = request.getQueryString();
        return query == null || query.isEmpty()
                ? request.getRequestURI()
                : request.getRequestURI() + "?" + query;
    }

    /** {@code {req.method, req.url, req.headers.host}} + {@code parseBody} 要累积的字节。 */
    static VectorQaHttpRequest read(HttpServletRequest request) throws IOException {
        String url = urlOf(request);
        byte[] body;
        try (InputStream stream = request.getInputStream()) {
            body = stream.readAllBytes();
        }
        return new VectorQaHttpRequest(request.getMethod(), url, request.getHeader("Host"),
                body.length == 0 ? null : body);
    }

    /**
     * 把捕获到的三面写回容器（头的<b>插入序</b>照抄，容器自己会补 {@code Date} 之类）。
     *
     * <p>⚠ {@code Content-Type} <b>不能</b>直接 {@code setHeader}：Tomcat 会把它解析成
     * {@code contentInfo} 再重新序列化，于是 Node 侧 {@code res.writeHead} 逐字上 wire 的
     * {@code text/csv; charset=utf-8} 会少掉<b>分号后那个空格</b>（CSV 下载与相似度矩阵两处）。
     * 走 {@link ContentTypeWriter}，理由与实测证据全在那个类的注释里。
     * 键名比对用 {@code equalsIgnoreCase}：HTTP 头名大小写不敏感，Node 侧写的是首字母大写，
     * 但这一层不该因为有人改成小写就悄悄退回归一化。
     */
    static void write(VectorQaHttpResponse captured, HttpServletResponse response) throws IOException {
        response.setStatus(captured.status());
        for (Map.Entry<String, String> header : captured.headers().entrySet()) {
            if (CONTENT_TYPE.equalsIgnoreCase(header.getKey())) {
                ContentTypeWriter.write(response, header.getValue());
            } else {
                response.setHeader(header.getKey(), header.getValue());
            }
        }
        byte[] body = captured.bodyBytes();
        if (body.length > 0) {
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
        }
        response.flushBuffer();
    }
}
