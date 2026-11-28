package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

/**
 * 统一响应包装：{@code {success:true, data:...}} / {@code {success:false, error:{code,message}}}。
 *
 * <p>对应 Node 侧 routes/org-graph.js 末尾的 sendJson 约定。前端按此解构，不可变更。
 * 例外：{@code /healthz} 使用自己的专有形状（见对应控制器）。
 */
public final class Api {

    private Api() {
    }

    public static ObjectNode ok(JsonNode data) {
        ObjectNode body = Json.obj();
        body.put("success", true);
        body.set("data", data);
        return body;
    }

    public static ObjectNode ok(Object data) {
        return ok(Json.mapper().valueToTree(data));
    }

    public static ObjectNode fail(String code, String message) {
        ObjectNode body = Json.obj();
        body.put("success", false);
        ObjectNode error = Json.obj();
        error.put("code", code);
        error.put("message", message);
        body.set("error", error);
        return body;
    }

    public static ObjectNode fail(String code, String message, JsonNode validation) {
        ObjectNode body = fail(code, message);
        body.set("validation", validation);
        return body;
    }

    public static ObjectNode failWithDetails(String code, String message, JsonNode details) {
        ObjectNode body = fail(code, message);
        body.set("details", details);
        return body;
    }
}
