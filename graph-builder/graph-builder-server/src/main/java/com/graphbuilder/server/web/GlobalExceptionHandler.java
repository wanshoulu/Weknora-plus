package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 统一异常翻译：把领域异常映射成 Node 侧同形状的响应体。
 *
 * <p>三种形状（与 routes/org-graph.js 的 catch 分支一一对应）：
 * <ul>
 *   <li>校验失败：{@code {success:false, error:{code,message}, validation:{asset,template}}}</li>
 *   <li>带明细：{@code {success:false, error:{code,message}, details:{...}}}</li>
 *   <li>普通：{@code {success:false, error:{code,message}}}</li>
 * </ul>
 *
 * <p><b>失败日志也在这里出</b>：Node 侧 {@code handleOrgGraphRequest} 的
 * {@code execute().catch(...)} 是「翻译响应体 + 记一行日志」两件事一起做的，Java 拆成
 * {@code @ExceptionHandler}（翻译）+ {@link OrgGraphRequestLogs}（记日志）。只有
 * {@code /api/org-graph/} 前缀的请求进这条日志——Node 那条 catch 也只包 org-graph 路由。
 *
 * <p>404 有<b>两个</b>触发源，响应体必须完全相同（见 {@link #onNotFound}）：
 * {@code NoHandlerFoundException} 来自「没有任何 handler 匹配」（纯 API 形态，
 * {@code spring.mvc.throw-exception-if-no-handler-found}）；{@code NoResourceFoundException}
 * 来自 {@code ResourceHttpRequestHandler}（开启前端托管后 {@code /**} 有了兜底 handler，
 * 未匹配路径改由它抛出，见 {@code WebStaticConfiguration}）。两者对调用方是同一件事。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(GraphBuilderException.class)
    public ResponseEntity<ObjectNode> onGraphBuilderError(GraphBuilderException error) {
        ObjectNode body;
        if (error.validation() != null) {
            body = Api.fail(error.code(), error.getMessage(), error.validation());
        } else if (error.details() != null) {
            body = Api.failWithDetails(error.code(), error.getMessage(), error.details());
        } else {
            body = Api.fail(error.code(), error.getMessage());
        }
        logRequestFailure(error.statusCode(), error.code(), error.getMessage(), error);
        return ResponseEntity.status(error.statusCode()).body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ObjectNode> onBadJson(HttpMessageNotReadableException error) {
        return ResponseEntity.badRequest()
                .body(Api.fail("REQUEST_JSON_INVALID", "JSON 请求体无效"));
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ObjectNode> onNotFound(Exception error) {
        ObjectNode body = Api.fail("ORG_GRAPH_ROUTE_NOT_FOUND", "组织图谱路由不存在");
        return ResponseEntity.status(404).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ObjectNode> onIllegalArgument(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Api.fail("ORG_GRAPH_BAD_REQUEST", error.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ObjectNode> onUnexpected(Exception error) {
        String message = error.getMessage() == null ? "内部错误" : error.getMessage();
        logRequestFailure(500, OrgGraphRequestLogs.DEFAULT_CODE, message, error);
        return ResponseEntity.status(500).body(Api.fail(OrgGraphRequestLogs.DEFAULT_CODE, message));
    }

    /**
     * {@code execute().catch(...)} 里那行日志。非 org-graph 路径退回原来的 slf4j 输出，
     * 免得宿主平台自己的接口失败时一声不响。
     *
     * <p>请求上下文从 {@link RequestContextHolder} 取，而不是给 {@code @ExceptionHandler} 加
     * {@code HttpServletRequest} 形参：那会让每个直接调这两个方法的端点测试都得凭空造一个
     * request 对象，而它们要钉的是<b>响应体形状</b>，跟日志无关。取不到（脱离 MVC 的直接调用）
     * 就按「非 org-graph」走 slf4j 兜底。
     */
    private void logRequestFailure(int status, String code, String message, Throwable error) {
        HttpServletRequest request = RequestContexts.current();
        String path = request == null ? null : request.getRequestURI();
        if (!OrgGraphRequestLogs.covers(path)) {
            if (status >= 500) {
                LOG.error("[graph-builder] {} {}", code, message);
            } else {
                LOG.warn("[graph-builder] {} {}", code, message);
            }
            return;
        }
        OrgGraphRequestLogs.failure(RequestContexts.requestId(), request.getMethod(), path,
                queryAsset(request), status, code, RequestContexts.elapsedMs(), message, error);
    }

    /** {@code url.searchParams.get('asset') || ''}。 */
    private static String queryAsset(HttpServletRequest request) {
        String asset = request.getParameter("asset");
        return asset == null ? "" : asset;
    }
}
