package com.graphbuilder.server.web;

/**
 * 一次 vector-qa 请求的<b>最小三面</b>：方法、原始 URL、请求体（批次 V7）。
 *
 * <p>为什么不直接用 {@code HttpServletRequest}：{@code routes/vector-qa.js:961} 的
 * {@code handleVectorQaRequest(req, res)} 只读三样东西——{@code req.method}、{@code req.url}
 * （<b>原始</b>请求行里的那一串，含查询、<b>未</b>解码）、{@code req.headers.host}——
 * 加上 {@code parseBody} 累积的字节。把这四面收进一个 record，路由就成了纯函数：
 * 对拍可以拿 {@code MockHttpServletRequest} 之外的任何东西驱动它（golden 回放器用的就是
 * 直接构造），生产侧由 {@link VectorQaController} 从 Spring 的请求上抄一遍。
 *
 * <p>⚠ {@code url} 必须是<b>未解码</b>的原文：{@code routePercentEncodedIdIsNotDecoded}
 * 那例钉的是「{@code %E0%A4%A} 一路带到 {@code validTaskId} 才被否掉（404）」，
 * 提前解码就变成另一条路径了。
 *
 * @param method HTTP 方法（大写）
 * @param url    请求行里的 URL（{@code /api/vector-qa/tasks?x=1} 或绝对 URL）
 * @param host   {@code Host} 头；缺失时路由按 Node 的 {@code req.headers.host || 'localhost'} 兜
 * @param body   请求体字节；{@code null} 表示「一个 data 块都没有」
 *               （Node 侧 {@code parts.length === 0} 与「收到一个空块」同样折成 {@code {}}）
 */
public record VectorQaHttpRequest(String method, String url, String host, byte[] body) {

    /** 无请求体的请求（GET / DELETE / OPTIONS）。 */
    public static VectorQaHttpRequest of(String method, String url) {
        return new VectorQaHttpRequest(method, url, "localhost", null);
    }

    public static VectorQaHttpRequest of(String method, String url, String host, byte[] body) {
        return new VectorQaHttpRequest(method, url, host, body);
    }

    /** {@code req.headers.host || 'localhost'}。 */
    public String hostOrLocalhost() {
        return host == null || host.isEmpty() ? "localhost" : host;
    }
}
