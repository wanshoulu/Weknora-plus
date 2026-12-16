package com.graphbuilder.server.adapter;

import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * {@link JdkHttpTransport} 的传输口径校验。
 *
 * <p><b>为什么不起本地 {@code HttpServer}</b>：验证沙箱禁止一切 socket 操作
 * （{@code bind} 与 {@code connect} 都返回 {@code Operation not permitted}），
 * 端到端的 HTTP 回环在本工程的环境里跑不起来。于是本类只覆盖 JdkHttpTransport
 * **独有的五处口径**（restricted header 过滤 / 响应体上限 / abort 语义 / 协议版本 /
 * Content-Encoding 解压）——
 * 它们都被拆成了不开 socket 的包可见静态助手。业务语义（重试、退避、错误码矩阵）
 * 由 core 侧对着 Node golden 对拍（{@code MilvusClientTest} / {@code EmbeddingServiceTest}），
 * 不在这里重复。
 *
 * <p>宿主在自己的环境里跑这套测试时，{@code exchangeRejectsUnreachableHost} 会从
 * 「沙箱拒绝」变成「连接被拒」，两者都是 {@code IOException} → {@code abort=false}，断言不变。
 */
@DisplayName("JdkHttpTransport：restricted header / 响应上限 / abort 语义 / 协议版本 / 解压")
class JdkHttpTransportTest {

    private final JdkHttpTransport transport = new JdkHttpTransport();

    @Test
    @DisplayName("五个 restricted header 被识别（大小写不敏感），其余放行")
    void restrictedHeaderNames() {
        assertThat(JdkHttpTransport.restricted("Content-Length")).isTrue();
        assertThat(JdkHttpTransport.restricted("content-length")).isTrue();
        assertThat(JdkHttpTransport.restricted("HOST")).isTrue();
        assertThat(JdkHttpTransport.restricted("Connection")).isTrue();
        assertThat(JdkHttpTransport.restricted("Expect")).isTrue();
        assertThat(JdkHttpTransport.restricted("upgrade")).isTrue();
        assertThat(JdkHttpTransport.restricted("Authorization")).isFalse();
        assertThat(JdkHttpTransport.restricted("Content-Type")).isFalse();
        assertThat(JdkHttpTransport.restricted(null)).isFalse();
    }

    @Test
    @DisplayName("显式 Content-Length 被静默丢弃而不是抛 IllegalArgumentException（HttpEmbeddingClient 就写它）")
    void dropsRestrictedHeadersInsteadOfThrowing() {
        String payload = "{\"model\":\"golden\"}";
        HttpRequest request = JdkHttpTransport.toHttpRequest(new HttpTransport.Request("http://127.0.0.1:9/echo")
                .method("POST")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer golden-key")
                // 对齐 Node 的 Buffer.byteLength(payload)：JDK 会自己算，这里必须被过滤掉
                .header("Content-Length", String.valueOf(payload.getBytes(StandardCharsets.UTF_8).length))
                .header("Host", "should-be-ignored")
                .header("Connection", "keep-alive")
                .body(payload));

        Map<String, List<String>> headers = request.headers().map();
        assertThat(firstHeader(headers, "Authorization")).isEqualTo("Bearer golden-key");
        assertThat(firstHeader(headers, "Content-Type")).isEqualTo("application/json");
        assertThat(hasHeader(headers, "Content-Length")).isFalse();
        assertThat(hasHeader(headers, "Host")).isFalse();
        assertThat(hasHeader(headers, "Connection")).isFalse();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri().toString()).isEqualTo("http://127.0.0.1:9/echo");
        // body 交给 BodyPublisher，长度按 UTF-8 字节数算
        assertThat(request.bodyPublisher()).isPresent();
        assertThat(request.bodyPublisher().get().contentLength())
                .isEqualTo(payload.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("无 body 时是 noBody 而不是 null publisher；动词与超时按 SPI 原样透传")
    void noBodyAndVerbAndTimeout() {
        HttpRequest request = JdkHttpTransport.toHttpRequest(
                new HttpTransport.Request("http://127.0.0.1:9/graphs/g/schema/vertexlabels")
                        .method("DELETE")
                        .timeoutMillis(30_000L));

        assertThat(request.method()).isEqualTo("DELETE");
        assertThat(request.timeout()).contains(Duration.ofMillis(30_000L));
        assertThat(request.bodyPublisher()).isPresent();
        assertThat(request.bodyPublisher().get().contentLength()).isZero();
    }

    @Test
    @DisplayName("超时被夹到至少 1ms：timeoutMillis(0) 不会变成 JDK 的「无限等待」")
    void timeoutHasFloor() {
        HttpRequest request = JdkHttpTransport.toHttpRequest(
                new HttpTransport.Request("http://127.0.0.1:9/").timeoutMillis(0L));

        assertThat(request.timeout()).contains(Duration.ofMillis(1L));
    }

    @Test
    @DisplayName("中文字符串按 UTF-8 字节数计长度，不是字符数")
    void bodyLengthIsUtf8Bytes() {
        HttpRequest request = JdkHttpTransport.toHttpRequest(new HttpTransport.Request("http://127.0.0.1:9/")
                .method("POST")
                .body("{\"text\":\"语义向量\"}"));

        assertThat(request.bodyPublisher().get().contentLength())
                .isEqualTo("{\"text\":\"语义向量\"}".getBytes(StandardCharsets.UTF_8).length)
                .isGreaterThan("{\"text\":\"语义向量\"}".length());
    }

    @Test
    @DisplayName("响应体在上限内原样读回；maxBytes<=0 表示不限")
    void readsBodyUnderCap() throws IOException {
        String body = "{\"data\":[[3]]}";
        assertThat(JdkHttpTransport.readCapped(stream(body), 1024)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(stream(body), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(stream(body), -1)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(stream(body), body.getBytes(StandardCharsets.UTF_8).length))
                .isEqualTo(body);
    }

    @Test
    @DisplayName("超过上限抛「响应过大」，与 Node 的 req.destroy(new Error('响应过大')) 文案逐字一致")
    void oversizedResponseUsesNodeMessage() {
        HttpTransportException failure = catchThrowableOfType(
                () -> JdkHttpTransport.readCapped(stream("x".repeat(4096)), 1024),
                HttpTransportException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getMessage()).isEqualTo("响应过大");
        assertThat(failure.abort()).isFalse();
    }

    @Test
    @DisplayName("跨 chunk 边界的多字节字符不会被截断（先攒字节、最后整体解码）")
    void decodesMultiByteAcrossChunkBoundary() throws IOException {
        String body = "语义向量".repeat(4096);

        assertThat(JdkHttpTransport.readCapped(stream(body), 0)).isEqualTo(body);
    }

    @Test
    @DisplayName("异常 → HttpTransportException：文案取 getMessage()，缺失时退回 toString()")
    void failureMessageMapping() {
        HttpTransportException withMessage = JdkHttpTransport.failure(new IOException("ECONNREFUSED"), false);
        assertThat(withMessage.getMessage()).isEqualTo("ECONNREFUSED");
        assertThat(withMessage.abort()).isFalse();
        assertThat(withMessage.getCause()).isInstanceOf(IOException.class);

        HttpTransportException withoutMessage = JdkHttpTransport.failure(new IllegalStateException(), true);
        assertThat(withoutMessage.getMessage()).isEqualTo("java.lang.IllegalStateException");
        assertThat(withoutMessage.abort()).isTrue();
    }

    @Test
    @DisplayName("exchange 把连不上的 IOException 收成 abort=false 的传输失败，不漏原始异常类型")
    void exchangeRejectsUnreachableHost() {
        HttpTransportException failure = catchThrowableOfType(
                () -> transport.exchange(new HttpTransport.Request("http://127.0.0.1:1/").timeoutMillis(2_000L)),
                HttpTransportException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.abort()).isFalse();
        assertThat(failure.getMessage()).isNotEmpty();
    }

    @Test
    @DisplayName("exchange 把非法 URL 也收成传输失败（URI.create 的 IllegalArgumentException 不漏出去）")
    void exchangeWrapsMalformedUrl() {
        HttpTransportException failure = catchThrowableOfType(
                () -> transport.exchange(new HttpTransport.Request("not a url")),
                HttpTransportException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.abort()).isFalse();
    }

    @Test
    @DisplayName("构造器拒绝 null HttpClient")
    void rejectsNullClient() {
        assertThatThrownBy(() -> new JdkHttpTransport(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JdkHttpTransport 需要 HttpClient 实例");
    }

    @Test
    @DisplayName("默认客户端固定 HTTP/1.1：明文 http:// 不走 h2c 升级（升级请求会让 HugeGraph 读不到 body）")
    void defaultClientPinsHttp11() {
        // JDK 的 HttpClient 默认 HTTP/2，对明文地址会发 Upgrade: h2c 且请求体不随首发报文送达；
        // HugeGraph 的 Grizzly 读不到 body，30 秒后回 500，部署就停在「清理旧数据」。
        assertThat(JdkHttpTransport.defaultClient().version()).isEqualTo(HttpClient.Version.HTTP_1_1);
    }

    @Test
    @DisplayName("协议版本只钉在客户端上：单个请求不覆盖，宿主注入的 HttpClient 选择仍然作数")
    void requestDoesNotOverrideVersion() {
        HttpRequest request = JdkHttpTransport.toHttpRequest(
                new HttpTransport.Request("http://127.0.0.1:9/gremlin")
                        .method("POST")
                        .body("{\"gremlin\":\"g.V().limit(1).count()\"}"));

        assertThat(request.version()).isEmpty();
    }

    @Test
    @DisplayName("gzip / x-gzip / deflate 按 Content-Encoding 解压（fetch 会自动解，JDK 不会）")
    void decodesCompressedBody() throws IOException {
        // HugeGraph 1.7.0 的 POST /gremlin 无条件回 gzip，不解压就会被当成非 JSON 响应
        String body = "{\"requestId\":\"golden\",\"result\":{\"data\":[373]}}";

        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("gzip", gzip(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded(" GZIP ", gzip(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("x-gzip", gzip(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("deflate", deflate(body)), 0)).isEqualTo(body);
    }

    @Test
    @DisplayName("identity / 未知编码 / 头缺失都原样读，不猜解码方式")
    void leavesPlainBodyAlone() throws IOException {
        String body = "{\"versions\":{\"core\":\"1.7.0\"}}";

        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded(null, stream(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("", stream(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("identity", stream(body)), 0)).isEqualTo(body);
        assertThat(JdkHttpTransport.readCapped(JdkHttpTransport.decoded("br", stream(body)), 0)).isEqualTo(body);
    }

    @Test
    @DisplayName("响应体上限按解压后的字节数计：压缩过的超限响应照样抛「响应过大」")
    void capAppliesAfterDecoding() {
        String oversized = "语义向量".repeat(4096);
        HttpTransportException failure = catchThrowableOfType(
                () -> JdkHttpTransport.readCapped(JdkHttpTransport.decoded("gzip", gzip(oversized)), 1024),
                HttpTransportException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getMessage()).isEqualTo("响应过大");
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static InputStream gzip(String text) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream compressor = new GZIPOutputStream(buffer)) {
            compressor.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return new ByteArrayInputStream(buffer.toByteArray());
    }

    private static InputStream deflate(String text) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DeflaterOutputStream compressor = new DeflaterOutputStream(buffer)) {
            compressor.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return new ByteArrayInputStream(buffer.toByteArray());
    }

    /** {@code HttpRequest.headers()} 保留调用方给的大小写，断言时统一按名字查。 */
    private static boolean hasHeader(Map<String, List<String>> headers, String name) {
        return headers.keySet().stream().anyMatch(key -> key.equalsIgnoreCase(name));
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(entry -> entry.getValue().get(0))
                .findFirst()
                .orElse(null);
    }
}
