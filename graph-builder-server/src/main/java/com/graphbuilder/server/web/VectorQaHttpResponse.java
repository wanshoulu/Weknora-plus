package com.graphbuilder.server.web;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次 vector-qa 响应的<b>可观测面</b>：状态码、头、正文（批次 V7）。
 *
 * <p>对位 Node 的 {@code http.ServerResponse}，但只保留路由真正碰到的那几个动作
 * （{@code writeHead} / {@code end} / {@code write}（{@code createReadStream().pipe(res)}）
 * 与对拍要读的四个字段（{@code statusCode} / {@code headers} / 正文 / {@code headersSent}）。
 * 头用 {@link LinkedHashMap} 存<b>插入序</b>：golden 的 {@code headers} 面是排序后比的，
 * 但 {@code writeHead} 被调两次时的覆盖语义（后写的赢、位置不变）与 JS 的对象一致。
 *
 * <p>{@code headersSent} 是 {@code sendError} 的守卫（{@code routes/vector-qa.js:70}）：
 * 裸响应（导出 / 矩阵下载）已经把头写出去之后再出错，就<b>只能</b>结束、不能再改状态码。
 */
public final class VectorQaHttpResponse {

    private int status = 200;
    private final Map<String, String> headers = new LinkedHashMap<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private boolean headersSent;
    private boolean ended;

    /** {@code res.writeHead(statusCode, headers)}。 */
    public VectorQaHttpResponse writeHead(int statusCode, Map<String, String> values) {
        this.status = statusCode;
        if (values != null) {
            headers.putAll(values);
        }
        this.headersSent = true;
        return this;
    }

    /** {@code res.write(chunk)}（只有 {@code pipe(res)} 那一条路会用到）。 */
    public VectorQaHttpResponse write(byte[] chunk) {
        if (chunk != null && chunk.length > 0) {
            body.write(chunk, 0, chunk.length);
        }
        return this;
    }

    /** {@code res.end()}。 */
    public VectorQaHttpResponse end() {
        this.headersSent = true;
        this.ended = true;
        return this;
    }

    /** {@code res.end(payload)}。 */
    public VectorQaHttpResponse end(byte[] payload) {
        write(payload);
        return end();
    }

    public VectorQaHttpResponse end(String payload) {
        return end(payload == null ? null : payload.getBytes(StandardCharsets.UTF_8));
    }

    public int status() {
        return status;
    }

    /** 头的<b>只读</b>插入序视图。 */
    public Map<String, String> headers() {
        return Collections.unmodifiableMap(headers);
    }

    public byte[] bodyBytes() {
        return body.toByteArray();
    }

    public String bodyText() {
        return new String(bodyBytes(), StandardCharsets.UTF_8);
    }

    public boolean headersSent() {
        return headersSent;
    }

    public boolean ended() {
        return ended;
    }
}
