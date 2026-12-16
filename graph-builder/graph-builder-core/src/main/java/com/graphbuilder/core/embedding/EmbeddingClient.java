package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.error.JsErrorName;

/**
 * 向量化请求的传输 SPI，对应 {@code embedding-service.js} 的 {@code postJSON(route, body, timeoutMs)}。
 *
 * <p>单独抽出接口的理由与 {@code LlmClient} 相同：不同厂商 / 私有网关的报文协议完全不同，
 * 传输实现要能整体替换，而 {@code embedTexts} 的缓存 / 分批 / 重试 / 进度逻辑必须共用。
 *
 * <p><b>离线 / 私有接口就实现本接口并注册成 Bean</b>（装配层 {@code @ConditionalOnMissingBean}
 * 让位，建议 {@code @Order(100)}），同时注册一个 {@link EmbeddingRoute} 伪路由 Bean 交代
 * {@code model}（进磁盘缓存键）/ {@code dim}（进 {@code embeddingStatus()} 与建索引）/
 * {@code batchSize}，{@code apiKey} 必须非空。把返回体归一化成
 * {@code {"data":[{"index":i,"embedding":[…]}]}}（条数与顺序严格等于输入）就能原样复用
 * {@code EmbeddingService} 的缓存 / 分批 / 减半重试 / 进度回调——{@code apiStyle} 留 null
 * 即走这个方言，填 {@code texts} 则要按百炼原生的 {@code output.embeddings[].text_index} 出。
 * 代价是下面那四条前端依赖的文案由实现方自己产出。
 *
 * <p>失败一律抛 {@link RuntimeException}，且 message 必须与 Node 逐字一致——
 * 这些文案会经 {@code routes/org-graph.js} 的统一 catch 直接透到前端：
 * <ul>
 *   <li>{@code 向量化服务返回 <status>} —— HTTP 非 200；</li>
 *   <li>{@code 向量化服务响应不是 JSON} —— 响应体解析失败；</li>
 *   <li>{@code 向量化请求超时} —— 超时；</li>
 *   <li>{@code 响应过大} —— 超过 20MB 保护上限。</li>
 * </ul>
 *
 * <p><b>非 200 请抛 {@link HttpStatusException}</b>：{@code embedTexts} 的重试日志要读
 * {@code statusCode} 与 {@code responseSnippet} 才能区分「限流 / 超时 / 鉴权失败」，
 * 只有一个 message 时最终报错看不出根因（Node 侧是
 * {@code Object.assign(new Error(msg), {statusCode, responseSnippet})}）。
 * 抛别的 {@code RuntimeException} 不会失败，只是那两个字段在日志里缺席。
 */
public interface EmbeddingClient {

    /** Node 侧硬编码的单次向量化超时。 */
    long DEFAULT_TIMEOUT_MILLIS = 60_000L;

    /** 响应体上限：向量批量响应可能很大，但超过 20MB 一定是服务端返回了错误页/日志。 */
    long MAX_RESPONSE_BYTES = 20_000_000L;

    JsonNode postJson(EmbeddingRoute route, JsonNode body, long timeoutMillis);

    /** 响应体截断上限：Node 的 {@code String(text || '').slice(0, 200)}。 */
    int RESPONSE_SNIPPET_CHARS = 200;

    /**
     * HTTP 非 200 的失败。Node 侧是裸 {@code new Error('向量化服务返回 <status>')} 再挂两个字段，
     * 因此 {@link #jsName()} 恒为 {@code Error}、{@link #jsCode()} 恒为 null。
     */
    final class HttpStatusException extends IllegalStateException implements JsErrorName {

        private final int statusCode;
        private final String responseSnippet;

        public HttpStatusException(int statusCode, String responseSnippet) {
            super("向量化服务返回 " + statusCode);
            this.statusCode = statusCode;
            this.responseSnippet = responseSnippet;
        }

        @Override
        public String jsName() {
            return "Error";
        }

        @Override
        public Integer jsStatus() {
            return statusCode;
        }

        public int statusCode() {
            return statusCode;
        }

        /** 响应体前 {@link #RESPONSE_SNIPPET_CHARS} 字；实现方拿不到时为 null。 */
        public String responseSnippet() {
            return responseSnippet;
        }
    }
}
