package com.graphbuilder.core.http;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 出站 HTTP 传输 SPI。
 *
 * <p>Node 侧三条外呼链路各自用不同的传输原语：Milvus / HugeGraph 用全局 {@code fetch}
 * （{@code tools/vector-store/milvus-client.js}、{@code tools/graph-backend/hugegraph-client.js}），
 * embedding 用 {@code http.request / https.request}（{@code tools/embedding-service.js} 的
 * {@code postJSON}）。Java 侧统一收到本接口上，理由有二：
 * <ul>
 *   <li><b>依赖隔离</b>：按 docs/00-migration-plan.md §2.2 的既定方案，图库接入用 JDK 自带的
 *       {@code java.net.http.HttpClient} 直连 REST，不引 {@code neo4j-driver} /
 *       {@code hugegraph-client} / {@code milvus-sdk}，避免与宿主平台的依赖版本冲突；</li>
 *   <li><b>可测性</b>：core 模块不依赖任何 HTTP 实现，对拍测试注入 fake transport 即可
 *       完全确定性地复现 Node 的重试 / 超时 / 错误码矩阵，不碰真实服务。</li>
 * </ul>
 *
 * <p>实现方：{@code server} 模块的 {@code JdkHttpTransport}；测试用内存 fake。
 */
public interface HttpTransport {

    /**
     * 发一次请求并读完响应体。
     *
     * <p>语义对齐 {@code fetch}：只要拿到响应就正常返回（含 4xx / 5xx），由调用方判
     * {@link Result#ok()}；连不上、被中断、超时才抛 {@link HttpTransportException}。
     */
    Result exchange(Request request);

    /**
     * 请求描述。
     *
     * <p>刻意是可变的流式对象而不是 record：三条链路的请求构造都是「先定 url/method，
     * 再按条件补 header / body / 超时」，用 record 会变成十几层 {@code withXxx} 嵌套。
     */
    final class Request {

        private final String url;
        private String method = "GET";
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String body;
        private long timeoutMillis = 60_000L;
        private long maxResponseBytes;

        public Request(String url) {
            this.url = url;
        }

        public Request method(String value) {
            this.method = value == null ? "GET" : value;
            return this;
        }

        public Request header(String name, String value) {
            this.headers.put(name, value);
            return this;
        }

        public Request headers(Map<String, String> values) {
            if (values != null) {
                this.headers.putAll(values);
            }
            return this;
        }

        public Request body(String value) {
            this.body = value;
            return this;
        }

        public Request timeoutMillis(long value) {
            this.timeoutMillis = value;
            return this;
        }

        /** 响应体字节上限；{@code <=0} 表示不限（对应 Node 的 20MB 保护只在 embedding 链路生效）。 */
        public Request maxResponseBytes(long value) {
            this.maxResponseBytes = value;
            return this;
        }

        public String url() {
            return url;
        }

        public String method() {
            return method;
        }

        public Map<String, String> headers() {
            return headers;
        }

        public String body() {
            return body;
        }

        public long timeoutMillis() {
            return timeoutMillis;
        }

        public long maxResponseBytes() {
            return maxResponseBytes;
        }
    }

    /**
     * 响应。
     *
     * @param status HTTP 状态码
     * @param body   响应体原文（{@code res.text()}），没有内容时是空串而不是 null
     */
    record Result(int status, String body) {

        /** {@code res.ok}：仅 2xx 为真。 */
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }
}
