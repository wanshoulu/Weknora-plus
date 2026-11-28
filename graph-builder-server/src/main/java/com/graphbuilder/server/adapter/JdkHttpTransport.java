package com.graphbuilder.server.adapter;

import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * {@link HttpTransport} 的默认实现：JDK 自带的 {@code java.net.http.HttpClient} 直连 REST。
 *
 * <p>按 {@code docs/00-migration-plan.md} §2.2 的既定方案，图库与向量库接入**不引入**
 * {@code neo4j-driver} / {@code hugegraph-client} / {@code milvus-sdk}，避免与宿主平台的
 * 依赖版本冲突；出站 HTTP 全部收口到本类，{@code core} 侧只认 {@link HttpTransport} 接口。
 *
 * <p>四处与 Node 传输原语（{@code fetch} / {@code http.request}）的口径差异，都是刻意的：
 * <ul>
 *   <li><b>restricted header 过滤</b>：{@code HttpEmbeddingClient} 会显式写
 *       {@code Content-Length}（对齐 Node 的 {@code Buffer.byteLength}），而 JDK 客户端禁止
 *       应用层设置 {@code content-length} / {@code host} / {@code connection} / {@code expect} /
 *       {@code upgrade}，直接透传会抛 {@code IllegalArgumentException}。这些头由 JDK 依
 *       {@code BodyPublisher} 自行计算，故在 {@link #toHttpRequest} 里静默丢弃——线上字节与 Node 相同。</li>
 *   <li><b>响应体上限按字节数计</b>：Node 是 {@code text.length > 20_000_000}（UTF-16 码元），
 *       这里按 UTF-8 字节数计。阈值本身是「服务端回了错误页/日志」的兜底，纯中文语料下
 *       字节数更大、更早触发，方向是保守的。超限抛 {@code 响应过大}，与 Node 文案一致。</li>
 *   <li><b>重定向跟随</b>：{@code fetch} 默认 follow，{@code http.request} 默认不 follow，
 *       两者本来就不一致。统一取 follow（{@code Redirect.NORMAL}），因为 Milvus / HugeGraph
 *       走的是 fetch 语义，而 embedding 端点回 3xx 属于配置错误。</li>
 *   <li><b>响应体解压</b>：{@code fetch}（undici）按 {@code Content-Encoding} 自动解 gzip / deflate，
 *       JDK 的 {@code HttpClient} <b>不会</b>。HugeGraph 1.7.0 对 {@code POST /gremlin} 与
 *       {@code GET …/graph/vertices} 无条件回 gzip（连 {@code Accept-Encoding: identity} 都照压），
 *       而 {@code /versions}、{@code …/schema/*}、{@code …/tasks/*} 不回——按端点而非按大小。
 *       不补这一步就会把二进制当 JSON 解析：{@code HugeGraphClient#gremlin} 的 {@code json} 恒为
 *       null 并静默返回 null，预清理数出来永远是 0（漏删旧数据，比报错更难查）。故在
 *       {@link #decoded} 里按响应头解压，且响应体上限与 Node 一致地按<b>解压后</b>的字节数计。</li>
 * </ul>
 *
 * <p><b>协议版本固定 HTTP/1.1</b>：{@code HttpClient} 不显式指定版本时默认 HTTP/2，而对明文
 * {@code http://} 地址它走 h2c 升级——首发报文带 {@code Upgrade: h2c} 与
 * {@code Connection: Upgrade, HTTP2-Settings}，<b>请求体不随首发报文送达</b>。HugeGraph 1.7.0
 * 的 Grizzly/Jersey 不支持 h2c：请求被正常路由进 {@code POST /gremlin} 的资源方法后，卡在
 * {@code @Entity String} 的读取上，30 秒后抛 {@code IOException: TimeoutException} 并回 500；
 * 500 属可重试状态（{@code HugeGraphClient#isRetryableStatus}），三次尝试约 90 秒后整个部署
 * 收口在「清理旧数据」这一步。无 body 的 GET（{@code /versions}、schema 存在性检查）不受影响，
 * 所以故障点看着像图库而不是传输层。Node 侧的 {@code fetch}（undici）本来就是 HTTP/1.1，
 * 这里与它对齐，缘由与宿主注意事项见 {@link #defaultClient()}。
 *
 * <p>六个静态助手（{@link #defaultClient} / {@link #toHttpRequest} / {@link #decoded} /
 * {@link #readCapped} / {@link #failure} /
 * {@link #restricted}）刻意做成包可见：本工程的验证沙箱**不允许 bind 监听端口**，
 * 起不了本地 {@code HttpServer}，于是把「不开 socket 也能验」的三处口径拆出来直接单测。
 */
public class JdkHttpTransport implements HttpTransport {

    /** JDK 客户端不允许应用层设置的头（小写比较，见 {@code jdk.internal.net.http.common.Utils}）。 */
    private static final Set<String> RESTRICTED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "upgrade");

    private static final int CHUNK = 8192;

    private final HttpClient client;

    public JdkHttpTransport() {
        this(defaultClient());
    }

    public JdkHttpTransport(HttpClient client) {
        if (client == null) {
            throw new IllegalStateException("JdkHttpTransport 需要 HttpClient 实例");
        }
        this.client = client;
    }

    /**
     * 默认客户端：<b>固定 HTTP/1.1</b>，绝不让 JDK 对明文地址走 h2c 升级（缘由见类注释）。
     *
     * <p>版本钉在<b>客户端</b>而不是逐个请求上：{@link #toHttpRequest} 不调
     * {@code HttpRequest.Builder#version}，于是宿主注入自己的 {@code HttpClient} 时那份选择
     * 仍然作数（例如平台侧确有 h2 连接池要复用）。但那种宿主必须自己保证明文目标不会踩 h2c：
     * 要么注入 1.1 的 client，要么整体换掉 {@code HttpTransport} Bean
     * （{@code GraphBuilderServerConfiguration#httpTransport} 是 {@code @ConditionalOnMissingBean}）。
     */
    static HttpClient defaultClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public Result exchange(Request request) {
        try {
            HttpResponse<InputStream> response =
                    client.send(toHttpRequest(request), HttpResponse.BodyHandlers.ofInputStream());
            String contentEncoding = response.headers().firstValue("Content-Encoding").orElse(null);
            try (InputStream body = decoded(contentEncoding, response.body())) {
                return new Result(response.statusCode(), readCapped(body, request.maxResponseBytes()));
            }
        } catch (HttpTransportException failure) {
            // readCapped 的「响应过大」原样透出，不能被下面的 RuntimeException 分支再包一层丢掉 abort 位。
            throw failure;
        } catch (HttpTimeoutException timeout) {
            // 含 HttpConnectTimeoutException；等价于 Node 的 AbortError 分支。
            throw failure(timeout, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure(interrupted, true);
        } catch (IOException | RuntimeException failure) {
            throw failure(failure, false);
        }
    }

    /** 是否是 JDK 客户端的 restricted header（大小写不敏感）。 */
    static boolean restricted(String name) {
        return name != null && RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * 把 SPI 的请求描述翻成 {@link HttpRequest}，不触碰网络。
     *
     * <p>用 {@code method()} 而不是 {@code GET}/{@code POST} 快捷方法：HugeGraph 的 schema
     * 删除走 {@code DELETE} 带查询串，Milvus 走 {@code POST}，两侧都要能表达任意动词。
     */
    static HttpRequest toHttpRequest(Request request) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(request.url()))
                .timeout(Duration.ofMillis(Math.max(1L, request.timeoutMillis())));
        request.headers().forEach((name, value) -> {
            if (name != null && value != null && !restricted(name)) {
                builder.header(name, value);
            }
        });
        String body = request.body();
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        builder.method(request.method() == null ? "GET" : request.method(), publisher);
        return builder.build();
    }

    /**
     * 按响应的 {@code Content-Encoding} 解压，只认 {@code gzip} / {@code x-gzip} / {@code deflate}
     * （大小写与首尾空白不敏感）。
     *
     * <p>其余取值一律<b>原样读</b>：{@code identity} 与头缺失本来就不该解，{@code br} 是 JDK 没有
     * 内置解码器，多级编码（{@code "gzip, deflate"}）则无法从单个头值还原嵌套顺序。这些情况下宁可
     * 让上层的 JSON 解析如实报错，也不要猜一种解码方式悄悄产出乱码。
     */
    static InputStream decoded(String contentEncoding, InputStream body) throws IOException {
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if ("gzip".equals(encoding) || "x-gzip".equals(encoding)) {
            return new GZIPInputStream(body);
        }
        if ("deflate".equals(encoding)) {
            return new InflaterInputStream(body);
        }
        return body;
    }

    /** 读满响应体；{@code maxBytes > 0} 且超限时抛「响应过大」。 */
    static String readCapped(InputStream stream, long maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[CHUNK];
        long total = 0L;
        int read;
        while ((read = stream.read(chunk)) != -1) {
            total += read;
            if (maxBytes > 0L && total > maxBytes) {
                throw new HttpTransportException("响应过大", false);
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    /** Node 侧的错误文案取自 {@code error.message}；Java 异常没有 message 时退回 {@code toString()}。 */
    static HttpTransportException failure(Throwable cause, boolean abort) {
        String message = cause.getMessage();
        return new HttpTransportException(
                message == null || message.isEmpty() ? cause.toString() : message, cause, abort);
    }
}
