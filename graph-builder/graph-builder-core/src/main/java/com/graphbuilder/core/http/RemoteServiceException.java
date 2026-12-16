package com.graphbuilder.core.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.JsErrorName;
import com.graphbuilder.core.json.Json;

/**
 * 远端业务失败：Milvus / HugeGraph REST 返回非 2xx、非 0 业务码、Task 失败等。
 *
 * <p>对应 Node 侧的 {@code MilvusError}（{@code tools/vector-store/milvus-client.js:15}）与
 * {@code HugeGraphError}（{@code tools/graph-backend/hugegraph-client.js}）：两者结构完全同型
 * （{@code name / code / status / path / body}），因此 Java 侧合成一个类型，用
 * {@link #errorName()} 还原 JS 的 {@code error.name}。
 *
 * <p>{@code code} 是<b>字符串错误码</b>（如 {@code MV_HTTP_408}、{@code HG_TASK_FAILED}），
 * 与 REST 层对外暴露的 {@code ORG_GRAPH_*} 码不是一回事：这些码只在服务端内部用于分支
 * （例如 Milvus store 靠 {@code MV_HTTP_408} 决定「批大小减半重试」），
 * 经路由统一 catch 后对外仍是 {@code 500 + ORG_GRAPH_ERROR + 原始文案}。
 */
public class RemoteServiceException extends RuntimeException implements JsErrorName {

    private final String errorName;
    private final String code;
    private final Integer status;
    private final String path;
    private final JsonNode body;
    private JsonNode summary;
    private ObjectNode details;

    public RemoteServiceException(String errorName, String code, String message) {
        this(errorName, code, message, null, null, null);
    }

    public RemoteServiceException(String errorName, String code, String message,
                                  Integer status, String path, JsonNode body) {
        super(message);
        this.errorName = errorName;
        this.code = code;
        this.status = status;
        this.path = path;
        this.body = body;
    }

    /** JS 的 {@code error.name}：{@code MilvusError} / {@code HugeGraphError} / {@code Error}。 */
    public String errorName() {
        return errorName;
    }

    @Override
    public String jsName() {
        return errorName;
    }

    @Override
    public String jsCode() {
        return code;
    }

    @Override
    public Integer jsStatus() {
        return status;
    }

    public String code() {
        return code;
    }

    /** 远端返回的 HTTP 状态码；传输层失败时为 null（Node 的 {@code options.status || null}）。 */
    public Integer status() {
        return status;
    }

    /** 出错的 REST 子路径，如 {@code entities/upsert}；无则为 null。 */
    public String path() {
        return path;
    }

    public JsonNode body() {
        return body;
    }

    /**
     * 部署失败时后端挂上来的部分结果（{@code error.summary}）。
     *
     * <p>{@code graph-deployer.deployGraph} 的 catch 里取 {@code e.summary || e.body || null}
     * 作为该目标的 summary，前端能看到「失败在哪一步、已经写了多少」。
     */
    public JsonNode summary() {
        return summary;
    }

    public RemoteServiceException withSummary(JsonNode value) {
        this.summary = value;
        return this;
    }

    /**
     * Node 侧往 error 对象上挂的额外属性（{@code error.batchIndex = ...}、{@code err.detail = {...}}）。
     *
     * <p>JS 的异常是普通对象，可以随手加字段；Java 不行，于是收进这个袋子。
     * {@code HugeGraphClient.writeVertices/writeEdges} 失败时挂 {@code batchIndex/batchFrom/batchSize}，
     * {@code hugegraph-schema.mismatch} 挂 {@code detail:{kind,name,field,expected,actual}}。
     * 返回自身以便链式调用。
     */
    public RemoteServiceException withDetail(String field, JsonNode value) {
        if (details == null) {
            details = Json.obj();
        }
        if (value == null) {
            details.putNull(field);
        } else {
            details.set(field, value);
        }
        return this;
    }

    public RemoteServiceException withDetail(String field, double value) {
        if (details == null) {
            details = Json.obj();
        }
        Json.putNumber(details, field, value);
        return this;
    }

    /** 附加属性；从未挂过时是 null（不是空对象，便于 {@code Json.stringify} 下整键消失）。 */
    public ObjectNode details() {
        return details;
    }

    /** {@code e.summary || e.body || null} 的等价物。 */
    public JsonNode summaryOrBody() {
        if (summary != null && !summary.isNull()) {
            return summary;
        }
        if (body != null && !body.isNull()) {
            return body;
        }
        return null;
    }
}
