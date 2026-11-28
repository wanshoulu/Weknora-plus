package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.VectorQaRouteException;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

/**
 * 一次已匹配路由的<b>调用现场</b>：{@code {req, res, url, params}} 的 Java 形态（批次 V7）。
 *
 * <p>⚠ 请求体是<b>惰性</b>解析的，因为 Node 侧每个 handler 自己决定要不要
 * {@code await parseBody(req)}——19 个端点里有 8 个<b>压根不读体</b>
 * （{@code GET /env}、{@code GET /tasks}、{@code GET /tasks/:id}、{@code GET …/runs/:runId}、
 * {@code GET …/items}、{@code GET …/export}、{@code GET …/matrix}、{@code GET …/equivalence/suggest}）
 * 与 1 个只读不用（{@code DELETE /tasks/:id}）。改成在路由里统一解析，
 * 「坏 JSON 是 400 而不是 404」这条顺序契约（{@code bodyInvalidJsonIs400} 那例）就没了。
 *
 * <p>解析口径逐字照 {@code routes/vector-qa.js:78-104}：超过
 * {@value VectorQaRouter#MAX_BODY_BYTES} 字节 → 413 {@code REQUEST_TOO_LARGE}；
 * 空体（一个块都没有，或收到一个空块）→ 折成 {@code {}} 而<b>不是</b>报错；
 * 解析不出 JSON → 400 {@code REQUEST_JSON_INVALID}。
 */
public final class VectorQaRouteContext {

    private final VectorQaHttpRequest request;
    private final VectorQaHttpResponse response;
    private final Map<String, String> params;
    private final VectorQaQuery query;
    private JsonNode body;
    private boolean parsed;

    public VectorQaRouteContext(VectorQaHttpRequest request, VectorQaHttpResponse response,
                                Map<String, String> params, VectorQaQuery query) {
        this.request = request;
        this.response = response;
        this.params = params == null ? Map.of() : Collections.unmodifiableMap(params);
        this.query = query == null ? VectorQaQuery.empty() : query;
    }

    public VectorQaHttpRequest request() {
        return request;
    }

    public VectorQaHttpResponse response() {
        return response;
    }

    /** 路径参数（{@code :id} / {@code :runId} / {@code :tsId}），<b>未解码</b>。 */
    public Map<String, String> params() {
        return params;
    }

    public String param(String name) {
        return params.get(name);
    }

    public VectorQaQuery query() {
        return query;
    }

    /** {@code await parseBody(req)}：只解析一次，之后重复调用给同一个对象。 */
    public JsonNode body() {
        if (parsed) {
            return body;
        }
        parsed = true;
        byte[] raw = request.body();
        if (raw != null && raw.length > VectorQaRouter.MAX_BODY_BYTES) {
            throw VectorQaRouteException.fail("REQUEST_TOO_LARGE",
                    "请求体超过 " + (VectorQaRouter.MAX_BODY_BYTES / 1024 / 1024) + " MB", 413);
        }
        String text = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        if (text.isEmpty()) {
            body = Json.obj();
            return body;
        }
        try {
            body = Json.parseStrict(text);
        } catch (RuntimeException error) {
            throw VectorQaRouteException.fail("REQUEST_JSON_INVALID", "JSON 请求体无效");
        }
        return body;
    }
}
