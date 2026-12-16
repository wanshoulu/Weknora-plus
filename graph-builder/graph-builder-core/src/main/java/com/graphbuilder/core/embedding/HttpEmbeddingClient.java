package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 基于 {@link HttpTransport} 的向量化传输实现，对应 {@code embedding-service.js} 的
 * {@code postJSON}（公网 / OpenAI 兼容分支）。
 *
 * <p>放在 core 而不是 server：本类只依赖 {@code HttpTransport} SPI，没有任何 JDK HTTP 细节，
 * 放 core 才能让「请求 URL / header / body」这组可观测产物直接被 golden 对拍覆盖，
 * 不必为它单开一套 server 侧测试脚手架。离线 / 私有化部署的向量化接口不改本类，
 * 而是另注册一个 {@link EmbeddingClient} Bean：本类只是内置默认，装配层
 * {@code @ConditionalOnMissingBean} 会让位（契约见 {@link EmbeddingClient} 的类注释）。
 *
 * <p>三个 header 与 Node 逐字一致，包括显式写出的 {@code Content-Length}
 * （{@code Buffer.byteLength(payload)}，即 UTF-8 字节数而非字符数）。
 */
public final class HttpEmbeddingClient implements EmbeddingClient {

    private final HttpTransport transport;

    public HttpEmbeddingClient(HttpTransport transport) {
        if (transport == null) {
            throw new IllegalStateException("HttpEmbeddingClient 需要 HttpTransport 实现");
        }
        this.transport = transport;
    }

    @Override
    public JsonNode postJson(EmbeddingRoute route, JsonNode body, long timeoutMillis) {
        String payload = Json.stringify(body);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer " + (route.apiKey() == null ? "" : route.apiKey()));
        headers.put("Content-Length", String.valueOf(payload.getBytes(StandardCharsets.UTF_8).length));
        HttpTransport.Result response;
        try {
            response = transport.exchange(new HttpTransport.Request(EmbeddingRoutes.endpointUrl(route))
                    .method("POST")
                    .headers(headers)
                    .body(payload)
                    .timeoutMillis(timeoutMillis)
                    .maxResponseBytes(MAX_RESPONSE_BYTES));
        } catch (HttpTransportException failure) {
            // Node 的 timeout 分支是 req.destroy(new Error('向量化请求超时'))，
            // 最终同样从 req.on('error') 出来，因此这里只按 abort 与否区分文案。
            if (failure.abort()) {
                throw new IllegalStateException("向量化请求超时", failure);
            }
            throw new IllegalStateException(failure.getMessage(), failure);
        }
        String text = response.body() == null ? "" : response.body();
        if (response.status() != 200) {
            // statusCode / responseSnippet 是给 embedTexts 的重试日志用的：
            // 只有 message 时看不出是限流（429）、鉴权失败（401）还是网关挂了（5xx）
            throw new EmbeddingClient.HttpStatusException(response.status(),
                    text.length() > EmbeddingClient.RESPONSE_SNIPPET_CHARS
                            ? text.substring(0, EmbeddingClient.RESPONSE_SNIPPET_CHARS) : text);
        }
        try {
            return Json.read(text);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("向量化服务响应不是 JSON", failure);
        }
    }
}
