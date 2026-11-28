package com.graphbuilder.core.error;

/**
 * 让一个 Java 异常声明它在 Node 侧对应的 {@code error.name}。
 *
 * <p>{@code AppLog.errorFields} 按 {@code name !== 'Error' ? name + ': ' + message : message}
 * 拼 {@code error} 字段，这是 golden 逐字比对的日志内容之一。Java 的
 * {@code getClass().getSimpleName()} 与 JS 的 {@code error.name} 没有对应关系——
 * Node 的 {@code fail()} 抛的是裸 {@code new Error(message)}（再挂 {@code code} /
 * {@code statusCode}），{@code _callLLM} 的传输失败也是裸 {@code Error}，
 * 若不声明就会多出 {@code GraphBuilderException: } / {@code HttpTransportException: } 这类前缀。
 *
 * <p>实现方：{@link GraphBuilderException}（恒 {@code Error}）、
 * {@code core.http.RemoteServiceException}（{@code MilvusError} / {@code HugeGraphError} / {@code Error}）、
 * {@code core.http.HttpTransportException}（恒 {@code Error}）、
 * {@code core.extract.GraphExtractor.LlmCallException}（{@code Error} / {@code SyntaxError} / {@code TypeError}）。
 */
/**
 * {@code AppLog.errorFields} 就按这三个方法还原 JS 的
 * {@code error.name / error.code / error.statusCode}，键序与「有值才写」的口径都对着 Node。
 */
public interface JsErrorName {

    /** JS 的 {@code error.name}；返回 {@code null} 或空串时按类名回落。 */
    String jsName();

    /** JS 的 {@code error.code}（业务错误码）；{@code null} 表示 Node 侧没挂这个字段。 */
    default String jsCode() {
        return null;
    }

    /** JS 的 {@code error.statusCode}（HTTP 状态码）；{@code null} 表示 Node 侧没挂这个字段。 */
    default Integer jsStatus() {
        return null;
    }
}
