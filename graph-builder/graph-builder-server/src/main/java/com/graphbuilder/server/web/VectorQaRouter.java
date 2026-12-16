package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.VectorQaLogSink;
import com.graphbuilder.server.service.VectorQaRouteException;
import com.graphbuilder.server.service.VectorQaService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code routes/vector-qa.js:932–998} 的 Java 形态：<b>19 条路由表</b> + 前缀守卫 +
 * {@code OPTIONS} 短路 + 统一的成功外壳与错误外壳（批次 V7）。
 *
 * <p><b>为什么不让 Spring MVC 直接映射这 19 个端点</b>：{@code handleVectorQaRequest} 的
 * 五条行为在 Spring 的 {@code @GetMapping} 世界里根本没有对应物——
 * ① 前缀不匹配要 {@code return false}（交回宿主，不是 404）；② {@code new URL} 抛要
 * {@code return false}（连 404 都不给）；③ {@code OPTIONS} 在<b>匹配路由之前</b>就 204
 * （于是 {@code /api/vector-qa} 这个「零段」路径也 204）；④ 段数不等<b>不</b>做前缀匹配；
 * ⑤ 路径参数是<b>未解码</b>原文（{@code %E0%A4%A} 要一路带到 {@code validTaskId} 才被否掉）。
 * 把这五条塞进 Spring 的注解等于逐条对抗框架，所以路由表留在自己手里，
 * {@link VectorQaController} 只负责「把 Servlet 请求抄成 {@link VectorQaHttpRequest}」。
 *
 * <p><b>URL 解析不走 {@code java.net.URI}</b>：{@code URI} 对<b>不成对的百分号转义</b>
 * 一律抛 {@code IllegalArgumentException}，而 WHATWG 的 {@code new URL} 只在
 * <b>host</b> 位置校验转义（{@code http://%zz} 才抛），路径里的 {@code %E0%A4%A}
 * 原样保留。于是这里是 {@link #parseUrl} 手写的一小段：切 scheme / authority /
 * query / fragment，路径按 RFC 3986 的 {@code remove_dot_segments} 归一
 * （{@code runDetailDotSegmentsAreNormalizedBeforeMatching} 钉这条），
 * 百分号<b>一律不解码</b>。
 *
 * <p>{@link #RAW} 是 Node 那个 {@code Symbol('raw-response')} 的对位物：
 * 导出 CSV 与矩阵下载两条<b>裸响应</b>端点自己写过 {@code writeHead} + {@code end} 之后
 * 返回它，路由就<b>不再</b>套 {@code {success:true,data}} 外壳。用引用相等判定，
 * 与 JS 的 Symbol 语义一致（不可能被业务数据伪造）。
 */
public final class VectorQaRouter {

    /** {@code const PREFIX = '/api/vector-qa'}。 */
    public static final String PREFIX = "/api/vector-qa";

    /** {@code const MAX_BODY_BYTES = 20 * 1024 * 1024}（§8.3 设计参数）。 */
    public static final int MAX_BODY_BYTES = 20 * 1024 * 1024;

    /** {@code const RAW = Symbol('raw-response')}：handler 已经自己写完响应。 */
    public static final Object RAW = new Object();

    /** {@code OPTIONS} 的三条 CORS 头（顺序即插入序，{@code writeHead} 一次写完）。 */
    static final Map<String, String> CORS_HEADERS = corsHeaders();

    /** 一个端点：{@code {req, res, url, params}} → 响应数据（或 {@link #RAW}）。 */
    @FunctionalInterface
    public interface Handler {

        Object handle(VectorQaRouteContext context);
    }

    /**
     * 路由表的一项：{@code { method, parts: pattern.split('/'), handler } }。
     *
     * <p>{@code parts} 里以 {@code :} 开头的是路径参数名，其余是<b>字面</b>段。
     */
    public record Route(String method, List<String> parts, Handler handler) {
    }

    /** {@code matchRoute} 的产物：{@code {handler, params}}。 */
    record Matched(Route route, Map<String, String> params) {
    }

    private final VectorQaService service;
    private final VectorQaLogSink logSink;
    private final List<Route> routes;

    public VectorQaRouter(VectorQaService service, VectorQaLogSink logSink) {
        this.service = service;
        this.logSink = logSink == null ? VectorQaLogSink.SYSTEM : logSink;
        this.routes = List.of(
                route("GET", "env", context -> service.getEnv()),
                route("GET", "tasks", context -> service.listTasks()),
                route("POST", "tasks", service::createTask),
                route("GET", "tasks/:id", service::getTask),
                route("DELETE", "tasks/:id", service::deleteTask),
                route("PUT", "tasks/:id/config", service::putConfig),
                route("PUT", "tasks/:id/intent", service::putIntent),
                route("POST", "tasks/:id/embed", service::startEmbed),
                route("POST", "tasks/:id/cancel", service::cancelTask),
                route("POST", "tasks/:id/runs", service::createRun),
                route("GET", "tasks/:id/runs/:runId", service::getRun),
                route("GET", "tasks/:id/runs/:runId/items", service::getItems),
                route("GET", "tasks/:id/runs/:runId/export", service::exportItems),
                route("GET", "tasks/:id/matrix", service::getMatrix),
                route("POST", "tasks/:id/testsets", service::uploadTestset),
                route("POST", "tasks/:id/testsets/:tsId/evaluate", service::evaluateTestset),
                route("PUT", "tasks/:id/equivalence", service::putEquivalence),
                route("GET", "tasks/:id/equivalence/suggest", service::suggestEquivalence),
                route("POST", "tasks/:id/clone", service::cloneTask));
    }

    /** 路由表的<b>只读</b>视图（对拍用它机械校验「19 个端点、顺序与 Node 一致」）。 */
    public List<Route> routes() {
        return routes;
    }

    public VectorQaService service() {
        return service;
    }

    private static Route route(String method, String pattern, Handler handler) {
        return new Route(method, List.of(pattern.split("/")), handler);
    }

    // ══════════════════════ handleVectorQaRequest ══════════════════════

    /**
     * {@code handleVectorQaRequest(req, res)}（{:960}）。
     *
     * @return {@code false} = 「不归我管」，宿主继续往下派（前缀不匹配 / URL 解析失败两种）
     */
    public boolean handle(VectorQaHttpRequest request, VectorQaHttpResponse response) {
        Parsed parsed = parseUrl(request.url(), request.hostOrLocalhost());
        if (parsed == null) {
            return false;
        }
        String pathname = parsed.pathname();
        if (!pathname.equals(PREFIX) && !pathname.startsWith(PREFIX + "/")) {
            return false;
        }
        if ("OPTIONS".equals(request.method())) {
            response.writeHead(204, CORS_HEADERS);
            response.end();
            return true;
        }
        Matched matched = matchRoute(request.method(), segments(pathname));
        if (matched == null) {
            sendError(response, VectorQaRouteException.fail("VECTOR_QA_NOT_FOUND", "接口不存在", 404));
            return true;
        }
        VectorQaRouteContext context = new VectorQaRouteContext(
                request, response, matched.params(), VectorQaQuery.parse(parsed.rawQuery()));
        Object data;
        try {
            data = matched.route().handler().handle(context);
        } catch (Throwable error) {
            sendError(response, error);
            return true;
        }
        if (data != RAW) {
            sendJson(response, 200, envelope(data));
        }
        return true;
    }

    /** {@code matchRoute(method, segments)}（{:951}）：method 相同<b>且</b>段数相等。 */
    Matched matchRoute(String method, List<String> segments) {
        for (Route candidate : routes) {
            if (!candidate.method().equals(method) || candidate.parts().size() != segments.size()) {
                continue;
            }
            Map<String, String> params = new LinkedHashMap<>();
            boolean ok = true;
            for (int index = 0; index < candidate.parts().size(); index += 1) {
                String part = candidate.parts().get(index);
                if (part.startsWith(":")) {
                    params.put(part.substring(1), segments.get(index));
                } else if (!part.equals(segments.get(index))) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return new Matched(candidate, params);
            }
        }
        return null;
    }

    // ══════════════════════ 响应外壳 ══════════════════════

    /**
     * {@code sendJson(res, statusCode, value)}（{:59}）。
     *
     * <p>⚠ {@code Content-Type} 是字面量 {@code application/json;charset=utf-8}——
     * 分号后<b>没有</b>空格；导出 CSV 那条是 {@code text/csv; charset=utf-8}（<b>有</b>空格）。
     * 两个都是 golden 里逐字比的头，差一个空格就红。
     */
    public void sendJson(VectorQaHttpResponse response, int statusCode, JsonNode value) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json;charset=utf-8");
        headers.put("Cache-Control", "no-store");
        response.writeHead(statusCode, headers);
        response.end(Json.stringify(value));
    }

    /** {@code sendError(res, error)}（{:70}）：认「{@code statusCode} 是不是整数」这一条判据。 */
    public void sendError(VectorQaHttpResponse response, Throwable error) {
        VectorQaRouteException.Known known = VectorQaRouteException.knownOf(error);
        if (known == null) {
            logSink.error("[vector-qa] " + VectorQaLogSink.stackTraceOf(error));
        }
        if (response.headersSent()) {
            response.end();
            return;
        }
        ObjectNode body = Json.obj();
        body.put("code", known == null ? "VECTOR_QA_INTERNAL_ERROR" : known.code());
        String message = error == null ? null : error.getMessage();
        body.put("message", message == null || message.isEmpty() ? "内部错误" : message);
        if (known != null && known.details() != null) {
            body.set("details", known.details());
        }
        ObjectNode envelope = Json.obj();
        envelope.put("success", false);
        envelope.set("error", body);
        sendJson(response, known == null ? 500 : known.statusCode(), envelope);
    }

    /** {@code {success:true, data}}：唯一一处成功外壳（19 个端点里 17 个走它）。 */
    static ObjectNode envelope(Object data) {
        ObjectNode out = Json.obj();
        out.put("success", true);
        out.set("data", data instanceof JsonNode node ? node : Json.mapper().valueToTree(data));
        return out;
    }

    // ══════════════════════ URL 解析（WHATWG 口径的最小实现）══════════════════════

    /** {@code url.pathname} + {@code url.searchParams} 的原料（都<b>未解码</b>）。 */
    record Parsed(String pathname, String rawQuery) {
    }

    /**
     * {@code new URL(req.url, 'http://' + (req.headers.host || 'localhost'))}。
     *
     * @return {@code null} = Node 侧 {@code catch { return false; } }（只有 host 里的
     *         百分号转义不合法才会走到，golden 的 {@code routeMalformedUrlIsUnhandled}）
     */
    static Parsed parseUrl(String url, String host) {
        if (url == null) {
            return null;
        }
        String rest = url;
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            rest = rest.substring(0, hash);
        }
        String effectiveHost = host;
        int schemeEnd = rest.indexOf("://");
        int firstSlash = indexOfPathStart(rest);
        if (schemeEnd > 0 && (firstSlash < 0 || schemeEnd < firstSlash) && isScheme(rest, schemeEnd)) {
            int cut = endOfAuthority(rest, schemeEnd + 3);
            effectiveHost = authorityHost(rest.substring(schemeEnd + 3, cut));
            rest = rest.substring(cut);
        } else if (rest.startsWith("//")) {
            int cut = endOfAuthority(rest, 2);
            effectiveHost = authorityHost(rest.substring(2, cut));
            rest = rest.substring(cut);
        }
        if (!validHost(effectiveHost)) {
            return null;
        }
        int question = rest.indexOf('?');
        String path = question < 0 ? rest : rest.substring(0, question);
        String rawQuery = question < 0 ? null : rest.substring(question + 1);
        if (path.isEmpty()) {
            path = "/";
        }
        return new Parsed(removeDotSegments(path), rawQuery);
    }

    /** {@code pathname.slice(PREFIX.length).split('/').filter(Boolean)}：空段一律滤掉。 */
    static List<String> segments(String pathname) {
        String tail = pathname.startsWith(PREFIX) ? pathname.substring(PREFIX.length()) : pathname;
        List<String> out = new ArrayList<>();
        for (String segment : tail.split("/", -1)) {
            if (!segment.isEmpty()) {
                out.add(segment);
            }
        }
        return out;
    }

    /** RFC 3986 §5.2.4 的 {@code remove_dot_segments}（{@code java.net.URI.normalize()} 同义）。 */
    static String removeDotSegments(String path) {
        boolean absolute = path.startsWith("/");
        String[] parts = path.split("/", -1);
        List<String> out = new ArrayList<>();
        // ⚠ 绝对路径 split 出来的第 0 项是空串，它是「前导斜杠」而不是一个段：
        //   连它一起塞进 out，最后再补一个 "/" 就会得到 "//api/vector-qa"
        for (int index = absolute ? 1 : 0; index < parts.length; index += 1) {
            String part = parts[index];
            if (part.equals("..")) {
                if (!out.isEmpty()) {
                    out.remove(out.size() - 1);
                }
            } else if (!part.equals(".")) {
                out.add(part);
            }
        }
        String joined = String.join("/", out);
        return absolute ? "/" + joined : joined;
    }

    private static boolean isScheme(String text, int end) {
        if (end == 0 || !isAlpha(text.charAt(0))) {
            return false;
        }
        for (int index = 1; index < end; index += 1) {
            char current = text.charAt(index);
            if (!isAlpha(current) && !isDigit(current) && current != '+' && current != '-'
                    && current != '.') {
                return false;
            }
        }
        return true;
    }

    private static int indexOfPathStart(String text) {
        for (int index = 0; index < text.length(); index += 1) {
            char current = text.charAt(index);
            if (current == '/' || current == '?' || current == '#') {
                return index;
            }
        }
        return -1;
    }

    private static int endOfAuthority(String text, int from) {
        for (int index = from; index < text.length(); index += 1) {
            char current = text.charAt(index);
            if (current == '/' || current == '?' || current == '#') {
                return index;
            }
        }
        return text.length();
    }

    /** 去掉 {@code user:pass@} 与 {@code :port}，只留 host（本路由只关心 host 是否合法）。 */
    private static String authorityHost(String authority) {
        int at = authority.lastIndexOf('@');
        String host = at < 0 ? authority : authority.substring(at + 1);
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            return close < 0 ? host : host.substring(0, close + 1);
        }
        int colon = host.indexOf(':');
        return colon < 0 ? host : host.substring(0, colon);
    }

    /**
     * WHATWG 的 host 解析只在 host 位置<b>校验</b>百分号转义：{@code %zz} 让
     * {@code new URL} 抛 {@code TypeError: Invalid URL}。路径里的坏转义<b>不</b>校验。
     */
    private static boolean validHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        for (int index = 0; index < host.length(); index += 1) {
            if (host.charAt(index) != '%') {
                continue;
            }
            if (index + 2 >= host.length() || !isHex(host.charAt(index + 1))
                    || !isHex(host.charAt(index + 2))) {
                return false;
            }
            index += 2;
        }
        return true;
    }

    private static boolean isAlpha(char value) {
        return (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z');
    }

    private static boolean isDigit(char value) {
        return value >= '0' && value <= '9';
    }

    private static boolean isHex(char value) {
        return isDigit(value) || (value >= 'a' && value <= 'f') || (value >= 'A' && value <= 'F');
    }

    private static Map<String, String> corsHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        headers.put("Access-Control-Allow-Headers", "Content-Type");
        return java.util.Collections.unmodifiableMap(headers);
    }
}
