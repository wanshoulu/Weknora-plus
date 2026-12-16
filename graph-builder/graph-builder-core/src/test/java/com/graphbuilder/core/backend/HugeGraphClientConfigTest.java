package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.backend.GraphBackendGolden.EventClock;
import com.graphbuilder.core.backend.GraphBackendGolden.FakeTransport;
import com.graphbuilder.core.backend.GraphBackendGolden.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.graphbuilder.core.backend.GraphBackendGolden.NO_SLEEP;
import static com.graphbuilder.core.backend.GraphBackendGolden.always;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.callsJson;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;

/**
 * A 段（{@code hgClientConfig}，24 例）：{@code createHugeGraphClient} 的配置推导。
 *
 * <p>这一段钉住的是<b>纯字符串/数值口径</b>，全是 Node 里靠 {@code ||}、{@code Number()}、
 * {@code Number.isFinite()}、{@code Math.min()} 拼出来、肉眼极易看错的分支：
 * <ul>
 *   <li>{@code url} 只剥<b>尾部</b>斜杠，空白串 {@code '   '} 是 truthy → 不报未配置；</li>
 *   <li>{@code graphspace} 的空串被 {@code || 'DEFAULT'} 吃掉，于是 Node 里
 *       {@code aliasGraph} 的三元表达式恒走前缀分支（else 是死代码）；</li>
 *   <li>{@code maxBatch = Math.min(Number(x) || 500, 500)} <b>不夹下界</b>：{@code -5} 照透
 *       （Node 同款缺陷，会让 {@code writeVertices} 死循环，这里如实对拍而非"修好"）；</li>
 *   <li>{@code retries} 走 {@code Number.isFinite}——{@code 0} 是合法值不能被 {@code || 2} 吃掉，
 *       字符串 {@code '1'} 反而不算；</li>
 *   <li>{@code Authorization} 只在 {@code user || password} 任一非空时出现，且按 UTF-8 编码。</li>
 * </ul>
 *
 * <p><b>与 Node 的两处刻意偏离</b>（golden 形状不变，只是构造方式不同）：
 * Node 的 {@code fetchImpl: null} 会回落到全局 {@code fetch}，Java 的 {@code transport} 必传，
 * 所以 {@code fetchImplNullFallsBackToGlobal} 在 Java 侧直接给 {@link FakeTransport}；
 * {@code fetchUnavailable} 则反过来——Java 传 {@code null} transport 触发同一条
 * {@code FETCH_UNAVAILABLE}，文案保留 Node 原文「当前 Node 运行时不支持 fetch」。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("HugeGraph 客户端：配置推导 / maxBatch 夹取 / 认证头")
class HugeGraphClientConfigTest {

    private static final String SECTION = "hgClientConfig";
    private static final String URL = "http://hg:8080";

    /** A 段的 handler 恒回 {@code {body:{}}}：这一段只关心「构造出了什么」，不关心响应。 */
    private static FakeTransport transport() {
        return new FakeTransport(always(Outcome.json(Json.obj())));
    }

    private static ObjectNode options(String url) {
        ObjectNode options = Json.obj();
        if (url != null) {
            options.put("url", url);
        }
        return options;
    }

    /** golden 的 {@code describe(client)}：键序即契约。 */
    private static ObjectNode describe(HugeGraphClient client) {
        ObjectNode described = Json.obj();
        described.put("url", client.url());
        described.put("graph", client.graph());
        described.put("graphspace", client.graphspace());
        described.put("apiStyle", client.apiStyle());
        described.put("basePath", client.basePath());
        described.set("aliases", client.aliases());
        Json.putNumber(described, "maxBatch", client.maxBatch());
        return described;
    }

    /** {@code {result: described, calls}}；构造失败时是 {@code {error, calls}}。 */
    private static void configCase(String name, ObjectNode options) {
        FakeTransport transport = transport();
        ObjectNode payload = Json.obj();
        try {
            payload.set("result", describe(HugeGraphClient.create(options, transport, clock().supplier(), NO_SLEEP)));
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        payload.set("calls", callsJson(transport));
        assertCase(SECTION, name, payload);
    }

    private static EventClock clock() {
        EventClock clock = new EventClock();
        clock.reset();
        return clock;
    }

    // ══════════════ URL 归一化与两条构造期错误 ══════════════

    @Test
    @DisplayName("url：剥尾斜杠 / 缺失与空串报 HUGEGRAPH_NOT_CONFIGURED / 空白串照透")
    void urlNormalization() {
        configCase("defaults", options(URL));
        configCase("trailingSlashes", options(URL + "///"));
        configCase("missingUrl", options(null));
        configCase("emptyUrl", options(""));
        configCase("blankUrl", options("   "));
    }

    @Test
    @DisplayName("apiStyle：只有字面量 'graphspace' 走图空间前缀，其余一律 legacy")
    void apiStyleAndBasePath() {
        ObjectNode graphspace = options(URL);
        graphspace.put("apiStyle", "graphspace");
        configCase("graphspaceStyle", graphspace);

        ObjectNode bogus = options(URL);
        bogus.put("apiStyle", "nope");
        configCase("bogusApiStyle", bogus);

        ObjectNode customGraph = options(URL);
        customGraph.put("graph", "org graph/slash");
        configCase("customGraph", customGraph);

        ObjectNode customGraphspace = options(URL);
        customGraphspace.put("graphspace", "gs 1");
        customGraphspace.put("apiStyle", "graphspace");
        configCase("customGraphspace", customGraphspace);

        ObjectNode emptyGraphspace = options(URL);
        emptyGraphspace.put("graphspace", "");
        configCase("graphspaceEmpty", emptyGraphspace);
    }

    // ══════════════ maxBatch / retries 的数值口径 ══════════════

    @Test
    @DisplayName("maxBatch：Math.min(Number(x) || 500, 500)，负数不夹下界（Node 同款缺陷）")
    void maxBatchClamping() {
        ObjectNode withAction = options(URL);
        FakeTransport transport = transport();
        HugeGraphClient client = HugeGraphClient.create(withAction, transport, clock().supplier(), NO_SLEEP);
        ObjectNode payload = Json.obj();
        payload.set("result", describe(client));
        Json.putNumber(payload, "action", client.maxBatch());
        payload.set("calls", callsJson(transport));
        assertCase(SECTION, "maxBatchDefault", payload);

        configCase("maxBatchClamped", maxBatch(1000d));
        configCase("maxBatchSmaller", maxBatch(120d));
        configCase("maxBatchZero", maxBatch(0d));
        configCase("maxBatchNegative", maxBatch(-5d));

        ObjectNode garbage = options(URL);
        garbage.put("maxBatch", "abc");
        configCase("maxBatchGarbage", garbage);
    }

    private static ObjectNode maxBatch(double value) {
        ObjectNode options = options(URL);
        Json.putNumber(options, "maxBatch", value);
        return options;
    }

    @Test
    @DisplayName("retries=0 是合法值：一次 503 就直接抛 HG_HTTP_503，不重试")
    void retriesZeroKept() {
        ObjectNode busy = Json.obj();
        busy.put("message", "busy");
        FakeTransport transport = new FakeTransport(always(Outcome.json(503, busy)));
        ObjectNode options = options(URL);
        Json.putNumber(options, "retries", 0d);
        HugeGraphClient client = HugeGraphClient.create(options, transport, clock().supplier(), NO_SLEEP);

        ObjectNode payload = Json.obj();
        ObjectNode result = Json.obj();
        RuntimeException failure = null;
        try {
            client.versions();
            result.putNull("code");
        } catch (RuntimeException error) {
            failure = error;
            result.put("code", error instanceof RemoteServiceException remote ? remote.code() : null);
        }
        Json.putNumber(result, "calls", transport.callCount());
        payload.set("result", result);
        if (failure != null) {
            payload.set("error", shapeError(failure));
        }
        assertCase(SECTION, "retriesZeroKept", payload);
    }

    @Test
    @DisplayName("传输层可用性：Java 必传 transport（对应 Node 回落全局 fetch）/ null 触发 FETCH_UNAVAILABLE")
    void transportAvailability() {
        configCase("fetchImplNullFallsBackToGlobal", options(URL));

        ObjectNode payload = Json.obj();
        try {
            HugeGraphClient.create(options(URL), null, clock().supplier(), NO_SLEEP);
            ObjectNode result = Json.obj();
            result.put("threw", false);
            payload.set("result", result);
        } catch (RuntimeException error) {
            payload.set("error", shapeError(error));
        }
        assertCase(SECTION, "fetchUnavailable", payload);
    }

    // ══════════════ 认证头 ══════════════

    @Test
    @DisplayName("Authorization：user||password 任一非空才带，按 UTF-8 + Base64")
    void authHeader() {
        authCase("authUserAndPassword", "u", "p");
        authCase("authUserOnly", "u", null);
        authCase("authPasswordOnly", null, "p");
        authCase("authNone", null, null);
        authCase("authUtf8", "用户", "p#ss");
    }

    private static void authCase(String name, String user, String password) {
        ObjectNode body = Json.obj();
        ObjectNode versions = Json.obj();
        versions.put("core", "1.7.0");
        body.set("versions", versions);
        FakeTransport transport = new FakeTransport(always(Outcome.json(body)));

        ObjectNode options = options(URL);
        if (user != null) {
            options.put("user", user);
        }
        if (password != null) {
            options.put("password", password);
        }
        HugeGraphClient client = HugeGraphClient.create(options, transport, clock().supplier(), NO_SLEEP);
        client.versions();

        JsonNode headers = callsJson(transport).get(0).get("headers");
        ObjectNode payload = Json.obj();
        ObjectNode result = Json.obj();
        result.set("headers", headers.deepCopy());
        payload.set("result", result);
        payload.set("calls", callsJson(transport));
        assertCase(SECTION, name, payload);
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(SECTION);
        assertSectionCovered(SECTION);
    }
}
