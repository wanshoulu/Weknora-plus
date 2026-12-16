package com.graphbuilder.core.http;

import com.graphbuilder.core.error.JsErrorName;

/**
 * 传输层失败：连不上、被中断、超时、响应超限。
 *
 * <p>对应 Node 侧 {@code fetch} / {@code http.request} 抛出的异常。调用方按
 * {@link #abort()} 区分「超时中断」与「普通网络错误」——Milvus 与 HugeGraph 客户端
 * 都靠这个判据在 {@code MV_TIMEOUT} / {@code MV_NETWORK_ERROR}（以及 HG_ 同型）之间选错误码，
 * Node 的原文判据是 {@code error.name === 'AbortError' || /abort/i.test(error.message)}。
 */
public class HttpTransportException extends RuntimeException implements JsErrorName {

    private final boolean abort;

    public HttpTransportException(String message, boolean abort) {
        this(message, null, abort);
    }

    public HttpTransportException(String message, Throwable cause, boolean abort) {
        super(message, cause);
        this.abort = abort;
    }

    /** 是否属于「超时 / 主动中断」，等价于 Node 的 {@code AbortError} 判定。 */
    public boolean abort() {
        return abort;
    }

    /** Node 侧 {@code req.on('error', reject)} 透传的是裸 {@code Error}（含 {@code AbortError} 的 message 判据）。 */
    @Override
    public String jsName() {
        return "Error";
    }
}
