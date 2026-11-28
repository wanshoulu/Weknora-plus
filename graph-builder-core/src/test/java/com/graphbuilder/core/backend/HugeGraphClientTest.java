package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.backend.GraphBackendGolden.EventClock;
import com.graphbuilder.core.backend.GraphBackendGolden.FakeTransport;
import com.graphbuilder.core.backend.GraphBackendGolden.Handler;
import com.graphbuilder.core.backend.GraphBackendGolden.Outcome;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

import static com.graphbuilder.core.backend.GraphBackendGolden.NO_SLEEP;
import static com.graphbuilder.core.backend.GraphBackendGolden.always;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.batchCallsJson;
import static com.graphbuilder.core.backend.GraphBackendGolden.byIndex;
import static com.graphbuilder.core.backend.GraphBackendGolden.callsJson;
import static com.graphbuilder.core.backend.GraphBackendGolden.arr;
import static com.graphbuilder.core.backend.GraphBackendGolden.gremlinRouter;
import static com.graphbuilder.core.backend.GraphBackendGolden.handlers;
import static com.graphbuilder.core.backend.GraphBackendGolden.number;
import static com.graphbuilder.core.backend.GraphBackendGolden.obj;
import static com.graphbuilder.core.backend.GraphBackendGolden.outcomes;
import static com.graphbuilder.core.backend.GraphBackendGolden.putValue;
import static com.graphbuilder.core.backend.GraphBackendGolden.repeat;
import static com.graphbuilder.core.backend.GraphBackendGolden.router;
import static com.graphbuilder.core.backend.GraphBackendGolden.rows;
import static com.graphbuilder.core.backend.GraphBackendGolden.script;
import static com.graphbuilder.core.backend.GraphBackendGolden.seq;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;

/**
 * B / C / D 三段对拍（{@code hgRequest} 76 + {@code hgGremlinScripts} 23 + {@code hgBatch} 49）。
 *
 * <p>三段的<b>核心价值都在 {@code calls}</b>：HugeGraph 没有 SDK 兜底，REST 路径、HTTP 方法、
 * 请求体键序、以及<b>逐字的 Gremlin 脚本</b>就是全部契约，人眼 review 必漏。
 * <ul>
 *   <li><b>B 段</b>：{@code request} 的错误码矩阵（{@code HG_HTTP_<s> / HG_RETRYABLE /
 *       HG_TIMEOUT / HG_NETWORK_ERROR / HG_UNKNOWN}）与重试额度、{@code gremlin} 的两条
 *       {@code HG_GREMLIN_ERROR} 出口、schema CRUD 的 {@code taskId} 提取规则、
 *       {@code waitTask} 的五条出口；末尾四个用例直接打模块级导出的纯函数。</li>
 *   <li><b>C 段</b>：计数/取值族的脚本口径。重点是 {@code quote()} 的 JSON 转义
 *       （标签里带引号/反斜杠/中文时脚本不能破）与 {@code Number(data[0]) || 0} 的归一化
 *       （{@code ['abc']} → 0、{@code [4,5]} 只取首元素）。</li>
 *   <li><b>D 段</b>：批量写入的分片与失败上下文（{@code batchIndex/batchFrom/batchSize}）、
 *       {@code readEdges} 的 falsy 过滤、{@code dropVertices} 的两条防御性出口
 *       （{@code HG_DROP_STALLED} / {@code HG_DROP_INCOMPLETE}）与 {@code dropVerticesByIds}
 *       的「顶点 id 走 hasId、业务键走 biz_id/func_id」双口径。</li>
 * </ul>
 *
 * <p><b>事件时钟</b>：{@code waitTask} 的轮询次数与超时触发点由 {@link EventClock} 决定，
 * 它与 {@link FakeTransport} 共享同一个计数器（每次出站请求 +1ms）。两者必须同源，
 * 否则 {@code waitTaskTimeout} 的 calls 条数会差。
 *
 * <p><b>两处刻意偏离</b>：① Node 的 {@code gremlin(script, 180000)} 把超时误当 bindings 传，
 * 而 {@code Object.keys(180000)} 为空 → 参数被静默忽略；Java 不提供这个入口（行为等价）。
 * ② {@code batchVertices({a:1})} 在 Java 的强类型下无法表达「传了个非数组」，
 * 用 {@code null} 触发同一条 {@code !Array.isArray(rows) || rows.length === 0} 守卫。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("HugeGraph 客户端：request 矩阵 / Gremlin 脚本 / 批量与删除")
class HugeGraphClientTest {

    private static final String REQUEST = "hgRequest";
    private static final String SCRIPTS = "hgGremlinScripts";
    private static final String BATCH = "hgBatch";

    private static final String URL = "http://hg:8080";

    // ══════════════ 驱动器 ══════════════

    @FunctionalInterface
    private interface Action {
        JsonNode apply(HugeGraphClient client);
    }

    @FunctionalInterface
    private interface BatchAction {
        JsonNode apply(HugeGraphClient client, BatchProgress progress);
    }

    /** B 段基础配置：带 Basic 认证 + {@code retries:0}（每例再覆盖）。 */
    private static ObjectNode authedBase() {
        ObjectNode base = plainBase();
        base.put("user", "u");
        base.put("password", "p");
        return base;
    }

    /** C / D 段基础配置：无认证（因此没有 Authorization 头）+ {@code retries:0}。 */
    private static ObjectNode plainBase() {
        ObjectNode base = Json.obj();
        base.put("url", URL);
        base.put("graph", "hugegraph");
        base.put("graphspace", "DEFAULT");
        Json.putNumber(base, "retries", 0d);
        return base;
    }

    /** {@code {result|error, calls}}——B / C 两段的载荷形状。 */
    private void requestCase(String section, String name, ObjectNode options, Handler handler, Action action) {
        EventClock clock = new EventClock();
        FakeTransport transport = new FakeTransport(handler, clock);
        ObjectNode payload = Json.obj();
        try {
            HugeGraphClient client = HugeGraphClient.create(options, transport, clock.supplier(), NO_SLEEP);
            JsonNode value = action.apply(client);
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        payload.set("calls", callsJson(transport));
        assertCase(section, name, payload);
    }

    private void authedCase(String name, ObjectNode options, Handler handler, Action action) {
        ObjectNode merged = authedBase();
        merged.setAll(options);
        requestCase(REQUEST, name, merged, handler, action);
    }

    private void scriptCase(String name, Handler handler, Action action) {
        requestCase(SCRIPTS, name, plainBase(), handler, action);
    }

    /** {@code {result|error, progress, calls}}——D 段的载荷形状（calls 是紧凑版）。 */
    private void batchCase(String name, ObjectNode options, Handler handler, BatchAction action) {
        EventClock clock = new EventClock();
        FakeTransport transport = new FakeTransport(handler, clock);
        ArrayNode progress = Json.arr();
        BatchProgress listener = (done, total, batches) -> {
            ArrayNode event = Json.arr();
            Json.putNumber(event, done);
            Json.putNumber(event, total);
            Json.putNumber(event, batches);
            progress.add(event);
        };
        ObjectNode payload = Json.obj();
        ObjectNode merged = plainBase();
        merged.setAll(options);
        try {
            HugeGraphClient client = HugeGraphClient.create(merged, transport, clock.supplier(), NO_SLEEP);
            JsonNode value = action.apply(client, listener);
            payload.set("result", value == null ? NullNode.getInstance() : value);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        payload.set("progress", progress);
        payload.set("calls", batchCallsJson(transport));
        assertCase(BATCH, name, payload);
    }

    // ══════════════ 用例选项 / handler 助手 ══════════════

    /** 按 Gremlin 脚本内容给计数：dump 脚本里 {@code (url, init) => …} 的那几个内联 handler。 */
    private static Handler countScript(Supplier<Double> counts, JsonNode dropData) {
        return (url, request, index) -> {
            if (!url.endsWith("/gremlin")) {
                return Outcome.json(Json.obj());
            }
            if (script(request).contains(".count()")) {
                return Outcome.data(arr(counts.get()));
            }
            return Outcome.data(dropData);
        };
    }

    private static ObjectNode emptyOptions() {
        return Json.obj();
    }

    private static ObjectNode retries(double value) {
        ObjectNode options = Json.obj();
        Json.putNumber(options, "retries", value);
        return options;
    }

    private static ObjectNode maxBatch(double value) {
        ObjectNode options = Json.obj();
        Json.putNumber(options, "maxBatch", value);
        return options;
    }

    /** {@code {intervalMs:1}}：把 waitTask 的真实等待压到最短（dump 脚本没有 patch setTimeout）。 */
    private static ObjectNode fastPolling() {
        ObjectNode options = Json.obj();
        Json.putNumber(options, "intervalMs", 1d);
        return options;
    }

    private static ObjectNode fastPolling(double timeoutMs) {
        ObjectNode options = fastPolling();
        Json.putNumber(options, "timeoutMs", timeoutMs);
        return options;
    }

    // ══════════════ B. request 错误码矩阵 ══════════════

    @Test
    @DisplayName("非 2xx 的六种响应体：json.message / json.exception / 纯文本 / 空体 / 非 JSON")
    void httpErrorMatrix() {
        authedCase("httpErrorJsonMessage", emptyOptions(),
                always(Outcome.json(400, obj("exception", "X", "message", "bad request"))),
                client -> client.schema("vertexlabels"));
        authedCase("httpErrorJsonExceptionOnly", emptyOptions(),
                always(Outcome.json(400, obj("exception", "IllegalStateException"))),
                client -> client.schema("vertexlabels"));
        authedCase("httpErrorJsonMessageOnly", emptyOptions(),
                always(Outcome.json(400, obj("message", "nope"))),
                client -> client.schema("vertexlabels"));
        authedCase("httpErrorPlainText", emptyOptions(),
                always(Outcome.text(500, repeat("boom ", 200))),
                client -> client.schema("vertexlabels"));
        authedCase("httpErrorEmptyBody", emptyOptions(),
                always(Outcome.text(404, "")),
                client -> client.schema("vertexlabels"));
        authedCase("httpErrorNonJsonText", emptyOptions(),
                always(Outcome.text(502, "<html>bad gateway</html>")),
                client -> client.schema("vertexlabels"));
    }

    @Test
    @DisplayName("重试与传输层失败：额度耗尽抛最后一次的错、abort 判超时、retries=-1 直接 HG_UNKNOWN")
    void retryAndTransportFailures() {
        authedCase("retryableExhausted", retries(1d),
                always(Outcome.json(503, obj("message", "unavailable"))),
                HugeGraphClient::versions);
        authedCase("retryableRecovers", retries(2d),
                byIndex(Outcome.json(503, Json.obj()), Outcome.json(obj("versions", obj("core", "1.7.0")))),
                HugeGraphClient::versions);
        authedCase("retryable429", retries(0d),
                always(Outcome.json(429, obj("message", "slow down"))),
                HugeGraphClient::versions);
        authedCase("retryable500", retries(0d), always(Outcome.text(500, "x")), HugeGraphClient::versions);
        authedCase("retryable502", retries(0d), always(Outcome.text(502, "x")), HugeGraphClient::versions);
        authedCase("retryable504", retries(0d), always(Outcome.text(504, "x")), HugeGraphClient::versions);
        authedCase("nonRetryable400", retries(2d),
                always(Outcome.json(400, obj("message", "bad"))),
                HugeGraphClient::versions);
        authedCase("networkError", emptyOptions(),
                always(Outcome.fail("connect ECONNREFUSED", false)),
                HugeGraphClient::versions);
        authedCase("abortErrorByName", emptyOptions(),
                always(Outcome.fail("This operation was aborted", true)),
                HugeGraphClient::versions);
        // name 是 'Error'，只靠 /abort/i 命中 message → 仍判超时
        authedCase("abortErrorByMessage", emptyOptions(),
                always(Outcome.fail("Aborted by controller", false)),
                HugeGraphClient::versions);
        // attempt <= retries 一次都不成立 → lastError 仍是 null → HG_UNKNOWN
        authedCase("negativeRetries", retries(-1d),
                always(Outcome.json(Json.obj())),
                HugeGraphClient::versions);
    }

    @Test
    @DisplayName("gremlin：bindings 只在非空对象时入体，两条 HG_GREMLIN_ERROR 出口，result.data 缺失归 null")
    void gremlinOutcomes() {
        authedCase("gremlinWithBindings", emptyOptions(), always(Outcome.data(1d)),
                client -> client.gremlin("g.V().count()", obj("gid", "g1")));
        authedCase("gremlinWithoutBindings", emptyOptions(), always(Outcome.data(2d)),
                client -> client.gremlin("g.V().count()"));
        authedCase("gremlinEmptyBindings", emptyOptions(), always(Outcome.data(3d)),
                client -> client.gremlin("g.V().count()", Json.obj()));
        authedCase("gremlinHttpStatusError", emptyOptions(),
                always(Outcome.json(500, obj("exception", "E", "message", "script failed"))),
                client -> client.gremlin("g.V().count()"));
        // 2xx 但响应体带 exception：HugeGraph 会把脚本错误塞进 200 里
        authedCase("gremlinExceptionInBody", emptyOptions(),
                always(Outcome.json(obj("exception", "org.apache.tinkerpop.X", "message", "no such property"))),
                client -> client.gremlin("g.V().count()"));
        authedCase("gremlinExceptionOnly", emptyOptions(),
                always(Outcome.json(obj("exception", "boom"))),
                client -> client.gremlin("g.V().count()"));
        authedCase("gremlinNoResult", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.gremlin("g.V().count()"));
        authedCase("gremlinResultWithoutData", emptyOptions(),
                always(Outcome.json(obj("result", Json.obj()))),
                client -> client.gremlin("g.V().count()"));
        authedCase("gremlinPlainTextError", emptyOptions(),
                always(Outcome.text(500, "plain failure")),
                client -> client.gremlin("g.V().count()"));
    }

    @Test
    @DisplayName("versions / schema 读取：非数组一律给空数组，图空间前缀只影响路径")
    void versionsAndSchemaRead() {
        authedCase("versions", emptyOptions(),
                always(Outcome.json(obj("versions", obj("core", "1.7.0", "gremlin", "3.7.0")))),
                HugeGraphClient::versions);
        authedCase("schemaArray", emptyOptions(),
                always(Outcome.json(obj("vertexlabels", arr(obj("name", "Scene"))))),
                client -> client.schema("vertexlabels"));
        authedCase("schemaMissingKey", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.schema("vertexlabels"));
        authedCase("schemaNotArray", emptyOptions(),
                always(Outcome.json(obj("propertykeys", obj("name", "x")))),
                client -> client.schema("propertykeys"));
        authedCase("schemaGraphspacePath", obj("apiStyle", "graphspace"),
                always(Outcome.json(obj("indexlabels", Json.arr()))),
                client -> client.schema("indexlabels"));
    }

    @Test
    @DisplayName("createSchema：只有 indexlabels 提 taskId，400 + already exists/已存在 视为幂等复用")
    void createSchemaOutcomes() {
        authedCase("createSchemaPropertyKey", emptyOptions(),
                always(Outcome.json(201, obj("id", 17, "name", "x"))),
                client -> client.createSchema("propertykeys", obj("name", "x", "data_type", "TEXT", "cardinality", "SINGLE")));
        authedCase("createSchemaIndexLabelWithTask", emptyOptions(),
                always(Outcome.json(202, arr(31))),
                client -> client.createSchema("indexlabels", obj("name", "idx", "base_type", "VERTEX_LABEL")));
        authedCase("createSchemaIndexLabelTaskObject", emptyOptions(),
                always(Outcome.json(202, obj("task_id", 42))),
                client -> client.createSchema("indexlabels", obj("name", "idx")));
        authedCase("createSchemaIndexLabelNoTask", emptyOptions(),
                always(Outcome.json(201, obj("index_label", obj("id", 3)))),
                client -> client.createSchema("indexlabels", obj("name", "idx")));
        // 响应里带 task_id 也不提取：vertex label 的 schema id 会被误当 task id 去轮询
        authedCase("createSchemaVertexLabelKeepsTaskIdNull", emptyOptions(),
                always(Outcome.json(201, obj("id", 9, "task_id", 77))),
                client -> client.createSchema("vertexlabels", obj("name", "Scene")));
        authedCase("createSchemaAlreadyExistsEn", emptyOptions(),
                always(Outcome.json(400, obj("message", "Property key 'x' already exists"))),
                client -> client.createSchema("propertykeys", obj("name", "x")));
        authedCase("createSchemaAlreadyExistsZh", emptyOptions(),
                always(Outcome.text(400, "已经存在同名 label")),
                client -> client.createSchema("vertexlabels", obj("name", "Scene")));
        // 状态码不是 400 就不算幂等：409 走通用失败出口
        authedCase("createSchemaAlreadyExistsWrongStatus", emptyOptions(),
                always(Outcome.json(409, obj("message", "already exists"))),
                client -> client.createSchema("propertykeys", obj("name", "x")));
        authedCase("createSchemaServerError", emptyOptions(),
                always(Outcome.json(500, obj("exception", "E", "message", "internal"))),
                client -> client.createSchema("edgelabels", obj("name", "HAS_CHILD")));
    }

    @Test
    @DisplayName("append*LabelProperties：nullable_keys 只在非空数组时入体，PUT ?action=append")
    void appendLabelProperties() {
        authedCase("appendVertexLabelWithNullable", emptyOptions(),
                always(Outcome.json(200, obj("name", "FunctionNode"))),
                client -> client.appendVertexLabelProperties("FunctionNode",
                        arr("sd_intent_type"), arr("sd_intent_type")));
        authedCase("appendVertexLabelEmptyNullable", emptyOptions(),
                always(Outcome.json(200, Json.obj())),
                client -> client.appendVertexLabelProperties("FunctionNode", arr("sd_intent_type"), Json.arr()));
        authedCase("appendVertexLabelNullProperties", emptyOptions(),
                always(Outcome.json(200, Json.obj())),
                client -> client.appendVertexLabelProperties("Scene", null, null));
        authedCase("appendVertexLabelFailure", emptyOptions(),
                always(Outcome.json(400, obj("message", "property not found"))),
                client -> client.appendVertexLabelProperties("Scene", arr("x"), Json.arr()));
        authedCase("appendEdgeLabelOk", emptyOptions(),
                always(Outcome.json(200, Json.obj())),
                client -> client.appendEdgeLabelProperties("CONFUSABLE_WITH",
                        arr("confusable_note"), arr("confusable_note")));
        authedCase("appendEdgeLabelFailure", emptyOptions(),
                always(Outcome.json(400, obj("exception", "E", "message", "nope"))),
                client -> client.appendEdgeLabelProperties("SAME_AS", arr("x"), Json.arr()));
    }

    @Test
    @DisplayName("deleteSchema：404 的返回里没有 json 键，propertykeys 恒不提 taskId")
    void deleteSchemaOutcomes() {
        authedCase("deleteSchemaNotFound", emptyOptions(),
                always(Outcome.json(404, Json.obj())),
                client -> client.deleteSchema("propertykeys", "x"));
        authedCase("deleteSchemaPropertyKeyNoTask", emptyOptions(),
                always(Outcome.json(200, obj("task_id", 5))),
                client -> client.deleteSchema("propertykeys", "x"));
        authedCase("deleteSchemaVertexLabelTask", emptyOptions(),
                always(Outcome.json(202, arr(8))),
                client -> client.deleteSchema("vertexlabels", "Scene"));
        authedCase("deleteSchemaFailure", emptyOptions(),
                always(Outcome.json(400, obj("message", "still in use"))),
                client -> client.deleteSchema("indexlabels", "idx"));
    }

    // ══════════════ B. 异步 Task ══════════════

    @Test
    @DisplayName("getTask：404 → found:false，非 2xx → HG_TASK_HTTP_<s>（错误里没有 path）")
    void getTaskOutcomes() {
        authedCase("getTaskOk", emptyOptions(),
                always(Outcome.json(obj("id", 7, "task_status", "success"))),
                client -> client.getTask(7d));
        authedCase("getTaskNotFound", emptyOptions(),
                always(Outcome.json(404, Json.obj())),
                client -> client.getTask(7d));
        authedCase("getTaskServerError", emptyOptions(),
                always(Outcome.text(500, "x")),
                client -> client.getTask(7d));
    }

    @Test
    @DisplayName("waitTask：五条出口的先后顺序与状态词表（含大小写与 status 回落键）")
    void waitTaskOutcomes() {
        authedCase("waitTaskNull", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.waitTask((JsonNode) null));
        authedCase("waitTaskUndefined", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.waitTask(MissingNode.getInstance()));
        authedCase("waitTaskImmediateSuccess", emptyOptions(),
                always(Outcome.json(obj("id", 7, "task_status", "success"))),
                client -> client.waitTask(number(7d), fastPolling()));
        authedCase("waitTaskPollsTwice", emptyOptions(),
                byIndex(Outcome.json(obj("task_status", "RUNNING")), Outcome.json(obj("task_status", "success"))),
                client -> client.waitTask(number(7d), fastPolling()));
        authedCase("waitTaskStatusSucceeded", emptyOptions(),
                always(Outcome.json(obj("task_status", "SUCCEEDED"))),
                client -> client.waitTask(number(7d), fastPolling()));
        authedCase("waitTaskStatusOk", emptyOptions(),
                always(Outcome.json(obj("task_status", "ok"))),
                client -> client.waitTask(number(7d), fastPolling()));
        authedCase("waitTaskStatusFinished", emptyOptions(),
                always(Outcome.json(obj("task_status", "FINISHED"))),
                client -> client.waitTask(number(7d), fastPolling()));
        authedCase("waitTaskFallbackStatusKey", emptyOptions(),
                always(Outcome.json(obj("status", "success"))),
                client -> client.waitTask(number(7d), fastPolling()));
        // 空状态既不算成功也不算失败 → 一直轮到 timeoutMs 走完
        authedCase("waitTaskEmptyStatus", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.waitTask(number(7d), fastPolling(4d)));
        authedCase("waitTaskFailed", emptyOptions(),
                always(Outcome.json(obj("task_status", "failed", "task_result", "index build boom"))),
                client -> client.waitTask(number(8d), fastPolling()));
        // 没有 task_result 时文案回落到已小写化的状态词
        authedCase("waitTaskFailedWithoutResult", emptyOptions(),
                always(Outcome.json(obj("task_status", "FAILED"))),
                client -> client.waitTask(number(8d), fastPolling()));
        authedCase("waitTaskCancelled", emptyOptions(),
                always(Outcome.json(obj("task_status", "cancelled"))),
                client -> client.waitTask(number(8d), fastPolling()));
        authedCase("waitTaskCanceled", emptyOptions(),
                always(Outcome.json(obj("task_status", "canceled", "task_result", "by user"))),
                client -> client.waitTask(number(8d), fastPolling()));
        authedCase("waitTaskNotFound", emptyOptions(),
                always(Outcome.json(404, Json.obj())),
                client -> client.waitTask(number(8d), fastPolling()));
        // 事件时钟每请求 +1ms，timeoutMs=3 → 恰好轮三次
        authedCase("waitTaskTimeout", emptyOptions(),
                always(Outcome.json(obj("task_status", "RUNNING"))),
                client -> client.waitTask(number(8d), fastPolling(3d)));
        // Number(0) || 180000 → 180000：timeoutMs:0 不是「立刻超时」
        authedCase("waitTaskZeroTimeoutFallsBack", emptyOptions(),
                always(Outcome.json(obj("task_status", "success"))),
                client -> client.waitTask(number(8d), obj("timeoutMs", 0d, "intervalMs", 1d)));
        authedCase("waitTaskStringId", emptyOptions(),
                always(Outcome.json(obj("task_status", "success"))),
                client -> client.waitTask(TextNode.valueOf("9"), fastPolling()));
    }

    @Test
    @DisplayName("waitAnyTask：null 短路，其余等价 waitTask")
    void waitAnyTaskOutcomes() {
        authedCase("waitAnyTaskNull", emptyOptions(),
                always(Outcome.json(Json.obj())),
                client -> client.waitAnyTask(NullNode.getInstance(), fastPolling()));
        authedCase("waitAnyTaskDelegates", emptyOptions(),
                always(Outcome.json(obj("task_status", "success"))),
                client -> client.waitAnyTask(number(7d), fastPolling()));
    }

    // ══════════════ B. 模块级导出的纯函数 ══════════════

    @Test
    @DisplayName("extractTaskId：数组必须长度 1 且元素是数字/纯数字串，对象按 task_id > taskId > taskID")
    void extractTaskIdMatrix() {
        ObjectNode result = Json.obj();
        putValue(result, "arrayNumber", HugeGraphClient.extractTaskId(arr(3)));
        putValue(result, "arrayNumericString", HugeGraphClient.extractTaskId(arr("3")));
        putValue(result, "arrayNonNumeric", HugeGraphClient.extractTaskId(arr("abc")));
        putValue(result, "arrayEmpty", HugeGraphClient.extractTaskId(Json.arr()));
        putValue(result, "arrayTwo", HugeGraphClient.extractTaskId(arr(1, 2)));
        putValue(result, "arrayNestedNumber", HugeGraphClient.extractTaskId(arr(arr(5))));
        putValue(result, "objectTaskIdSnake", HugeGraphClient.extractTaskId(obj("task_id", 4)));
        putValue(result, "objectTaskIdCamel", HugeGraphClient.extractTaskId(obj("taskId", 5)));
        putValue(result, "objectTaskIdUpper", HugeGraphClient.extractTaskId(obj("taskID", 6)));
        // 键序按 Node 的 ['task_id','taskId','taskID'] 而非字面量顺序 → 命中 2
        putValue(result, "objectPriority",
                HugeGraphClient.extractTaskId(obj("taskId", 1, "task_id", 2, "taskID", 3)));
        putValue(result, "objectNullTaskId", HugeGraphClient.extractTaskId(obj("task_id", null, "other", 9)));
        putValue(result, "objectNested", HugeGraphClient.extractTaskId(obj("a", obj("taskId", 7))));
        putValue(result, "objectNestedArray", HugeGraphClient.extractTaskId(obj("a", arr(11))));
        putValue(result, "objectNoTask", HugeGraphClient.extractTaskId(obj("a", 1, "b", "x")));
        putValue(result, "null", HugeGraphClient.extractTaskId(NullNode.getInstance()));
        putValue(result, "undefined", HugeGraphClient.extractTaskId(MissingNode.getInstance()));
        putValue(result, "number", HugeGraphClient.extractTaskId(number(12d)));
        putValue(result, "string", HugeGraphClient.extractTaskId(TextNode.valueOf("12")));
        putValue(result, "boolean", HugeGraphClient.extractTaskId(Json.mapper().getNodeFactory().booleanNode(true)));
        putValue(result, "emptyObject", HugeGraphClient.extractTaskId(Json.obj()));

        assertCase(REQUEST, "extractTaskId", obj("result", result));
    }

    @Test
    @DisplayName("isRetryableStatus：只有 429/500/502/503/504 可重试")
    void retryableStatusMatrix() {
        // 键序是 JS 的「数组索引样式键升序在前、'-1' 不是索引故排最后」，不能按字面量顺序写
        ObjectNode result = Json.obj();
        for (int status : List.of(0, 200, 201, 400, 404, 408, 429, 500, 501, 502, 503, 504, -1)) {
            result.put(String.valueOf(status), HugeGraphClient.isRetryableStatus(status));
        }
        assertCase(REQUEST, "isRetryableStatus", obj("result", result));
    }

    @Test
    @DisplayName("quote：等价 JSON.stringify(String(x))，含 null/undefined/[object Object]/数组 join")
    void quoteMatrix() {
        ObjectNode result = Json.obj();
        result.put("plain", HugeGraphClient.quote(TextNode.valueOf("FunctionNode")));
        result.put("chinese", HugeGraphClient.quote(TextNode.valueOf("场景")));
        result.put("doubleQuote", HugeGraphClient.quote(TextNode.valueOf("a\"b")));
        result.put("backslash", HugeGraphClient.quote(TextNode.valueOf("a\\b")));
        result.put("newline", HugeGraphClient.quote(TextNode.valueOf("a\nb")));
        result.put("tab", HugeGraphClient.quote(TextNode.valueOf("a\tb")));
        result.put("empty", HugeGraphClient.quote(TextNode.valueOf("")));
        result.put("number", HugeGraphClient.quote(number(12d)));
        result.put("null", HugeGraphClient.quote(NullNode.getInstance()));
        result.put("undefined", HugeGraphClient.quote(MissingNode.getInstance()));
        result.put("object", HugeGraphClient.quote(obj("a", 1)));
        result.put("array", HugeGraphClient.quote(arr(1, 2)));
        assertCase(REQUEST, "quote", obj("result", result));
    }

    @Test
    @DisplayName("MAX_BATCH 常量：服务端单次批量上限 500")
    void maxBatchConstant() {
        assertCase(REQUEST, "maxBatchConstant", obj("result", obj("MAX_BATCH", HugeGraphClient.MAX_BATCH)));
    }

    // ══════════════ C. 逐字 Gremlin 脚本 ══════════════

    @Test
    @DisplayName("顶点计数族：脚本口径 + Number(data[0]) || 0 的六种归一化")
    void vertexCounts() {
        scriptCase("countVertices",
                gremlinRouter(outcomes("hasLabel", Outcome.data(12d))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesEmptyData",
                gremlinRouter(outcomes("hasLabel", Outcome.data(Json.arr()))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesNullData",
                always(Outcome.json(obj("result", obj("data", NullNode.getInstance())))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesNoResult",
                always(Outcome.json(Json.obj())),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesStringNumber",
                gremlinRouter(outcomes("hasLabel", Outcome.data(arr("7")))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesZero",
                gremlinRouter(outcomes("hasLabel", Outcome.data(0d))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesGarbage",
                gremlinRouter(outcomes("hasLabel", Outcome.data(arr("abc")))),
                client -> number(client.countVertices("FunctionNode")));
        // data 是数组时只取首元素，多出来的 5 被忽略
        scriptCase("countVerticesTwoValues",
                gremlinRouter(outcomes("hasLabel", Outcome.data(4d, 5d))),
                client -> number(client.countVertices("FunctionNode")));
        scriptCase("countVerticesByGraph",
                gremlinRouter(outcomes("hasLabel", Outcome.data(3d))),
                client -> number(client.countVerticesByGraph("Scene", "g1")));
        scriptCase("countVerticesByGraphEmptyId",
                gremlinRouter(outcomes("hasLabel", Outcome.data(3d))),
                client -> number(client.countVerticesByGraph("Scene", "")));
        scriptCase("countVerticesWithProperty",
                gremlinRouter(outcomes("hasLabel", Outcome.data(5d))),
                client -> number(client.countVerticesWithProperty("Scene", "sd_intent_type", "g1")));
    }

    @Test
    @DisplayName("边计数从顶点侧 outE 走：graphId 为 falsy 时整段 .has('graph_id') 消失")
    void edgeCounts() {
        scriptCase("countEdgesFromVerticesWithGraph",
                gremlinRouter(outcomes("outE", Outcome.data(9d))),
                client -> number(client.countEdgesFromVertices("FunctionNode", "HAS_CHILD", "g1")));
        scriptCase("countEdgesFromVerticesNoGraph",
                gremlinRouter(outcomes("outE", Outcome.data(9d))),
                client -> number(client.countEdgesFromVertices("FunctionNode", "HAS_CHILD", "")));
        scriptCase("countEdgesFromVerticesNullGraph",
                gremlinRouter(outcomes("outE", Outcome.data(1d))),
                client -> number(client.countEdgesFromVertices("FunctionNode", "SAME_AS", null)));
        scriptCase("countEdgesWithPropertyGraph",
                gremlinRouter(outcomes("outE", Outcome.data(2d))),
                client -> number(client.countEdgesWithProperty("FunctionNode", "CONFUSABLE_WITH", "confusable_note", "g1")));
        scriptCase("countEdgesWithPropertyNoGraph",
                gremlinRouter(outcomes("outE", Outcome.data(2d))),
                client -> number(client.countEdgesWithProperty("FunctionNode", "CONFUSABLE_WITH", "confusable_note", "")));
    }

    @Test
    @DisplayName("取值族：非数组一律给空数组；quote 的转义不能把脚本拼坏")
    void idAndValueQueries() {
        scriptCase("ids",
                gremlinRouter(outcomes(".id()", Outcome.data(arr("g1:node:A", "g1:node:B")))),
                client -> client.ids("FunctionNode", "g1"));
        scriptCase("idsNonArray",
                always(Outcome.json(obj("result", obj("data", obj("a", 1))))),
                client -> client.ids("FunctionNode", "g1"));
        scriptCase("values",
                gremlinRouter(outcomes(".values(", Outcome.data(arr("L1", "L2")))),
                client -> client.values("Scene", "leaf_ref", "g1"));
        scriptCase("valuesNonArray",
                always(Outcome.json(obj("result", Json.obj()))),
                client -> client.values("Scene", "leaf_ref", "g1"));
        scriptCase("idsByProperty",
                gremlinRouter(outcomes("node_type", Outcome.data(arr("g1:node:ROOT")))),
                client -> client.idsByProperty("FunctionNode", "node_type", "ROOT"));
        scriptCase("quoteEscapingInScript",
                gremlinRouter(outcomes("hasLabel", Outcome.data(1d))),
                client -> number(client.countVerticesByGraph("a\"b\\c", "g\"1")));
        scriptCase("chineseLabelScript",
                gremlinRouter(outcomes("hasLabel", Outcome.data(1d))),
                client -> number(client.countVerticesByGraph("场景", "图谱一")));
    }

    // ══════════════ D. 批量写入 ══════════════

    @Test
    @DisplayName("batchVertices / batchEdges / writeEdgeOne：空行短路不发请求，超 500 直接拒绝")
    void batchWrites() {
        batchCase("batchVerticesEmpty", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.batchVertices(Json.arr()));
        batchCase("batchVerticesNull", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.batchVertices(null));
        // Node 传的是 {a:1}；Java 的强类型下用 null 触发同一条 !Array.isArray || length===0 守卫
        batchCase("batchVerticesNotArray", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.batchVertices(null));
        batchCase("batchVerticesOk", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.batchVertices(rows(2, "SceneText", "v")));
        batchCase("batchVerticesTooLarge", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.batchVertices(rows(501, "SceneText", "v")));
        batchCase("batchVerticesExactlyMax", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.batchVertices(rows(500, "SceneText", "v")));
        batchCase("batchEdgesEmpty", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.batchEdges(Json.arr()));
        batchCase("batchEdgesOk", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.batchEdges(arr(obj("label", "HAS_CHILD", "outV", "a", "inV", "b"))));
        batchCase("batchEdgesTooLarge", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.batchEdges(rows(501, "HAS_CHILD", "e")));
        batchCase("writeEdgeOneNull", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.writeEdgeOne(null));
        // 单条边写走 /graph/edges：batch 接口对边属性不可靠，且不会覆盖已存在的边
        batchCase("writeEdgeOneOk", emptyOptions(), always(Outcome.json(201, obj("id", "e1"))),
                (client, progress) -> client.writeEdgeOne(obj("label", "CONFUSABLE_WITH", "outV", "a", "inV", "b",
                        "properties", obj("confusable_note", "n"))));
    }

    @Test
    @DisplayName("writeVertices / writeEdges：批大小被 maxBatch 夹死，失败时挂上批次上下文")
    void shardedWrites() {
        batchCase("writeVerticesClampedTo500", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(rows(1200, "SceneText", "v"),
                        obj("batch", 1000d), progress));
        batchCase("writeVerticesCustomBatch", maxBatch(500d), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(rows(250, "SceneText", "v"),
                        obj("batch", 100d), progress));
        batchCase("writeVerticesBatchZeroUsesMax", maxBatch(200d), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(rows(450, "SceneText", "v"),
                        obj("batch", 0d), progress));
        batchCase("writeVerticesBatchGarbage", maxBatch(200d), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(rows(250, "SceneText", "v"),
                        obj("batch", "abc"), progress));
        // 不传 onProgress：进度数组必须保持空
        batchCase("writeVerticesNoProgress", maxBatch(100d), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(rows(150, "SceneText", "v"), obj("batch", 100d)));
        batchCase("writeVerticesEmpty", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(Json.arr(), obj("batch", 100d), progress));
        batchCase("writeVerticesNullRows", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeVertices(null, obj("batch", 100d), progress));
        // 第二片失败：error 上带 batchIndex(已完成批数)/batchFrom(起始下标)/batchSize(片长)
        batchCase("writeVerticesFailureDecorated", maxBatch(100d),
                byIndex(Outcome.json(201, Json.arr()), Outcome.json(400, obj("message", "bad row"))),
                (client, progress) -> client.writeVertices(rows(250, "SceneText", "v"),
                        obj("batch", 100d), progress));
        batchCase("writeEdgesClampedTo500", emptyOptions(), always(Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeEdges(rows(700, "HAS_CHILD", "e"),
                        obj("batch", 900d), progress));
        batchCase("writeEdgesFailureDecorated", maxBatch(100d),
                byIndex(Outcome.text(500, "boom"), Outcome.json(201, Json.arr())),
                (client, progress) -> client.writeEdges(rows(150, "HAS_CHILD", "e"),
                        obj("batch", 100d), progress));
    }

    @Test
    @DisplayName("readVertices / readEdges：orderBy 追加 order().by()，边 label 列表先滤 falsy")
    void readBack() {
        batchCase("readVerticesNoOrder", emptyOptions(),
                gremlinRouter(outcomes("elementMap", Outcome.data(arr(obj("id", "a", "name", "A"))))),
                (client, progress) -> client.readVertices("FunctionNode", "g1"));
        batchCase("readVerticesOrdered", emptyOptions(),
                gremlinRouter(outcomes("elementMap", Outcome.data(arr(obj("id", "a"))))),
                (client, progress) -> client.readVertices("SceneText", "g1", obj("orderBy", "biz_id")));
        batchCase("readVerticesNonArray", emptyOptions(),
                always(Outcome.json(obj("result", obj("data", NullNode.getInstance())))),
                (client, progress) -> client.readVertices("Scene", "g1"));
        batchCase("readEdgesSingleLabel", emptyOptions(),
                gremlinRouter(outcomes("elementMap", Outcome.data(arr(obj("id", "e1"))))),
                (client, progress) -> client.readEdges("g1", arr("HAS_CHILD")));
        // 多 label 时 hasLabel 的参数之间是「逗号 + 空格」
        batchCase("readEdgesMultipleLabels", emptyOptions(),
                gremlinRouter(outcomes("elementMap", Outcome.data(Json.arr()))),
                (client, progress) -> client.readEdges("g1", arr("HAS_CHILD", "SAME_AS", "CONFUSABLE_WITH")));
        batchCase("readEdgesEmptyLabels", emptyOptions(), gremlinRouter(outcomes()),
                (client, progress) -> client.readEdges("g1", Json.arr()));
        batchCase("readEdgesNullLabels", emptyOptions(), gremlinRouter(outcomes()),
                (client, progress) -> client.readEdges("g1", null));
        batchCase("readEdgesFiltersFalsy", emptyOptions(),
                gremlinRouter(outcomes("elementMap", Outcome.data(Json.arr()))),
                (client, progress) -> client.readEdges("g1", arr(null, "HAS_CHILD", "", "SAME_AS")));
        batchCase("readEdgesAllFalsy", emptyOptions(), gremlinRouter(outcomes()),
                (client, progress) -> client.readEdges("g1", arr(null, "")));
    }

    // ══════════════ D. 删除 ══════════════

    @Test
    @DisplayName("dropVertices：轮次推进、两条防御性出口（stalled / incomplete）与默认值回落")
    void dropVerticesRounds() {
        batchCase("dropVerticesNothingThere", emptyOptions(),
                gremlinRouter(outcomes(".count()", Outcome.data(0d), ".drop()", Outcome.data(arr(obj("task_id", 1))))),
                (client, progress) -> client.dropVertices("Scene", obj("graphId", "g1"), progress));
        batchCase("dropVerticesTwoRounds", emptyOptions(),
                countScript(seq(5d, 2d, 0d), arr(obj("task_id", 1))),
                (client, progress) -> client.dropVertices("Scene",
                        obj("graphId", "g1", "batch", 10d, "maxRounds", 5d), progress));
        batchCase("dropVerticesNoGraphId", emptyOptions(),
                countScript(seq(3d, 0d), Json.arr()),
                (client, progress) -> client.dropVertices("FunctionNode", obj("batch", 5d), progress));
        batchCase("dropVerticesStalled", emptyOptions(),
                gremlinRouter(outcomes(".count()", Outcome.data(4d), ".drop()", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVertices("Scene", obj("graphId", "g1"), progress));
        batchCase("dropVerticesMaxRounds", emptyOptions(),
                countScript(seq(9d, 7d, 5d, 3d, 1d), Json.arr()),
                (client, progress) -> client.dropVertices("Scene",
                        obj("graphId", "g1", "maxRounds", 2d), progress));
        // [{task_id:9}] 不是合法 task id（数组元素必须是数字/纯数字串）→ 根本不会去轮询 Task
        batchCase("dropVerticesTaskFailed", emptyOptions(),
                router(handlers("/tasks/", always(Outcome.json(obj("task_status", "failed", "task_result", "drop boom"))),
                        "/gremlin", countScript(() -> 2d, arr(obj("task_id", 9))))),
                (client, progress) -> client.dropVertices("Scene", obj("graphId", "g1"), progress));
        batchCase("dropVerticesTaskSucceeded", emptyOptions(),
                router(handlers("/tasks/", always(Outcome.json(obj("task_status", "success"))),
                        "/gremlin", countScript(seq(4d, 0d), arr(obj("task_id", 9))))),
                (client, progress) -> client.dropVertices("Scene", obj("graphId", "g1"), progress));
        batchCase("dropVerticesDefaults", emptyOptions(),
                gremlinRouter(outcomes(".count()", Outcome.data(0d))),
                (client, progress) -> client.dropVertices("Scene",
                        obj("graphId", "g1", "batch", 0d, "maxRounds", 0d), progress));
    }

    /**
     * 非 golden 的行为测试：轮次上限的自适应默认值（上游 commit {@code 4c13a11}）。
     *
     * <p>D 段那 8 条 {@code dropVertices} 用例<b>都覆盖不到它</b>：静态 50 与
     * {@code ceil(initial / batch) + 20} 只在「需要 51 轮以上才能清空」时才有区别，
     * 而对拍语料里的库最多 9 个顶点（且唯一跑到上限的那条显式传了 {@code maxRounds:2}）。
     */
    @Test
    @DisplayName("dropVertices：maxRounds 缺省时按 ceil(initial/batch)+20 自适应（静态 50 会误判未清空）")
    void dropVerticesAdaptiveMaxRounds() {
        // 5100 个顶点、每轮删 100 ⇒ 要 51 轮：静态上限 50 会抛 HG_DROP_INCOMPLETE，
        // 自适应上限 ceil(5100/100)+20 = 71 才跑得完
        AtomicInteger remaining = new AtomicInteger(5100);
        Handler handler = countScript(() -> {
            double value = remaining.get();
            remaining.set((int) Math.max(0d, value - 100d));
            return value;
        }, Json.arr());

        EventClock clock = new EventClock();
        FakeTransport transport = new FakeTransport(handler, clock);
        HugeGraphClient client = HugeGraphClient.create(plainBase(), transport, clock.supplier(), NO_SLEEP);
        ObjectNode result = client.dropVertices("Scene", obj("graphId", "g1", "batch", 100d));

        assertThat(result.path("initial").asDouble()).isEqualTo(5100d);
        assertThat(result.path("dropped").asDouble()).isEqualTo(5100d);
        assertThat(result.path("rounds").asDouble()).isEqualTo(51d);
        // 每一轮的 drop 脚本都带着调用方给的批量（不是回落值 1000）
        assertThat(dropScripts(transport)).hasSize(51)
                .allSatisfy(script -> assertThat(script).contains("limit(100).drop()"));
    }

    /** 出站请求里所有 {@code .drop()} 的 Gremlin 脚本原文。 */
    private static List<String> dropScripts(FakeTransport transport) {
        List<String> scripts = new ArrayList<>();
        for (FakeTransport.Call call : transport.calls()) {
            if (!call.url().endsWith("/gremlin") || call.body() == null) {
                continue;
            }
            String text = Json.read(call.body()).path("gremlin").asText();
            if (text.contains(".drop()")) {
                scripts.add(text);
            }
        }
        return scripts;
    }
    @Test
    @DisplayName("dropVerticesByIds：去 falsy + 插入序去重、分片、hasId 与 biz_id/func_id 双口径")
    void dropVerticesByIdsCases() {
        batchCase("dropByIdsEmpty", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", Json.arr()), progress));
        batchCase("dropByIdsNullIds", emptyOptions(), always(Outcome.json(Json.obj())),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", null), progress));
        batchCase("dropByIdsCypherIdsOnly", emptyOptions(),
                gremlinRouter(outcomes("hasId", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("g1:node:A:1", "g1:node:B:2")), progress));
        batchCase("dropByIdsBizKeysOnly", emptyOptions(),
                gremlinRouter(outcomes("biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F001", "F002")), progress));
        // 混合时分两条脚本：先 hasId(within(...))，再 or(biz_id, func_id)；within 内逗号后无空格
        batchCase("dropByIdsMixed", emptyOptions(),
                gremlinRouter(outcomes("hasId", Outcome.data(Json.arr()), "biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F001", "g1:node:A:1", "F002"), "batch", 10d), progress));
        batchCase("dropByIdsDedupesAndFilters", emptyOptions(),
                gremlinRouter(outcomes("biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F001", "F001", "", null, "F002")), progress));
        batchCase("dropByIdsNoGraphId", emptyOptions(),
                gremlinRouter(outcomes("biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("Scene", obj("ids", arr("S1")), progress));
        batchCase("dropByIdsBatchSplit", emptyOptions(),
                gremlinRouter(outcomes("biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F1", "F2", "F3", "F4", "F5"), "batch", 2d), progress));
        // Node 侧传的是 Set(['F1','F2'])；JSON 里没有 Set，两条路径的结果一致
        batchCase("dropByIdsSetInput", emptyOptions(),
                gremlinRouter(outcomes("biz_id", Outcome.data(Json.arr()))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F1", "F2")), progress));
        batchCase("dropByIdsFailure", emptyOptions(),
                always(Outcome.json(500, obj("message", "drop failed"))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("F1")), progress));
        batchCase("dropByIdsTaskWaited", emptyOptions(),
                router(handlers("/tasks/", always(Outcome.json(obj("task_status", "success"))),
                        "/gremlin", always(Outcome.data(arr(obj("task_id", 3)))))),
                (client, progress) -> client.dropVerticesByIds("FunctionNode",
                        obj("graphId", "g1", "ids", arr("g1:node:A:1")), progress));
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(REQUEST);
        assertSectionSize(SCRIPTS);
        assertSectionSize(BATCH);
        assertSectionCovered(REQUEST, SCRIPTS, BATCH);
    }
}
