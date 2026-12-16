package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * {@code routes/vector-qa.js:64} 那个 {@code fail(code, message, statusCode = 400, details)}
 * 的 Java 形态（批次 V7）。
 *
 * <p>为什么不复用 core 的 {@link com.graphbuilder.core.vectorqa.VectorQaException}：那个类是
 * {@code final}、构造器只吃 {@code (code, message, statusCode)}，<b>没有</b> {@code details}
 * 这个位置——而路由的四条 400 恰恰要带 {@code details}
 * （{@code VECTOR_QA_CONFIG_INVALID} 带 {@code {validation}} 或 {@code {validation, preview}}、
 * {@code VECTOR_QA_PARSE_FAILED} 带 {@code {errors, warnings}}）。给 core 的类加字段等于
 * 动 E 段 golden 钉住的 {@code ownKeys()}，所以这里另立一个。
 *
 * <p>{@code sendError} 认的是「{@code statusCode} 是不是整数」（{@code Number.isInteger}）：
 * 本类的 {@code statusCode} 是原始 {@code int} ⇒ <b>恒</b>为「已知错误」，走
 * {@code error.code} + {@code error.statusCode}；任何别的 {@link RuntimeException}
 * 一律折成 500 {@code VECTOR_QA_INTERNAL_ERROR}。
 *
 * <p>⚠ {@code details} 的挂载条件是 JS 的<b>真值</b>判定（{@code if (details)}）：
 * {@code null} 不挂，<b>空对象 {@code {}} 要挂</b>（对象恒真值）⇒ 这里按「非 null 就挂」。
 */
public final class VectorQaRouteException extends RuntimeException {

    /** {@code fail} 的第三个参数缺省值。 */
    public static final int STATUS_DEFAULT = 400;

    private final String code;
    private final int statusCode;
    private final JsonNode details;

    public VectorQaRouteException(String code, String message, int statusCode, JsonNode details) {
        super(message);
        this.code = code;
        this.statusCode = statusCode;
        this.details = details;
    }

    /** {@code fail(code, message)}：400、无 details。 */
    public static VectorQaRouteException fail(String code, String message) {
        return new VectorQaRouteException(code, message, STATUS_DEFAULT, null);
    }

    /** {@code fail(code, message, statusCode)}。 */
    public static VectorQaRouteException fail(String code, String message, int statusCode) {
        return new VectorQaRouteException(code, message, statusCode, null);
    }

    /** {@code fail(code, message, statusCode, details)}。 */
    public static VectorQaRouteException fail(String code, String message, int statusCode,
                                              JsonNode details) {
        return new VectorQaRouteException(code, message, statusCode, details);
    }

    public String code() {
        return code;
    }

    public int statusCode() {
        return statusCode;
    }

    /** {@code error.details}；{@code null} 表示当初就没挂（于是响应体里<b>没有</b>这个键）。 */
    public JsonNode details() {
        return details;
    }

    /**
     * 任意 {@link Throwable} → {@code {code, statusCode}} 两面（{@code sendError} 的判据）。
     *
     * <p>三个来源：本类（带 details）、core 的 {@code VectorQaException}（{@code embed.js}
     * 抛的那些，有 code 与 statusCode、<b>没有</b> details）、其余一律「未知」
     * ⇒ {@code null}，由调用方折成 500 + {@code VECTOR_QA_INTERNAL_ERROR}。
     */
    public static Known knownOf(Throwable error) {
        if (error instanceof VectorQaRouteException route) {
            return new Known(route.code(), route.statusCode(), route.details());
        }
        if (error instanceof com.graphbuilder.core.vectorqa.VectorQaException core) {
            return new Known(core.code(), core.statusCode(), null);
        }
        return null;
    }

    /** 「已知错误」的三面；{@code details} 可为 {@code null}。 */
    public record Known(String code, int statusCode, JsonNode details) {
    }
}
