package com.graphbuilder.core.error;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 业务异常：携带错误码与 HTTP 状态码，对应 Node 侧 {@code fail(code, message, statusCode)}
 * 抛出的 {@code Error} 对象（error.code / error.statusCode / error.validation / error.details）。
 *
 * <p>REST 层统一在 {@code GlobalExceptionHandler} 里翻译成
 * {@code {success:false, error:{code,message}}} 响应，保证与既有前端契约逐字段一致。
 */
public class GraphBuilderException extends RuntimeException implements JsErrorName {

    private final String code;
    private final int statusCode;
    private JsonNode validation;
    private JsonNode details;

    public GraphBuilderException(String code, String message) {
        this(code, message, 400);
    }

    public GraphBuilderException(String code, String message, int statusCode) {
        super(message);
        this.code = code;
        this.statusCode = statusCode;
    }

    public static GraphBuilderException of(String code, String message, int statusCode) {
        return new GraphBuilderException(code, message, statusCode);
    }

    public GraphBuilderException withValidation(JsonNode report) {
        this.validation = report;
        return this;
    }

    public GraphBuilderException withDetails(JsonNode payload) {
        this.details = payload;
        return this;
    }

    public String code() {
        return code;
    }

    /** Node 的 {@code fail()} 抛的是裸 {@code new Error(message)} ⇒ {@code name === 'Error'}。 */
    @Override
    public String jsName() {
        return "Error";
    }

    /** Node 的 {@code error.code = code}。 */
    @Override
    public String jsCode() {
        return code;
    }

    /** Node 的 {@code error.statusCode = statusCode || 400}。 */
    @Override
    public Integer jsStatus() {
        return statusCode;
    }

    public int statusCode() {
        return statusCode;
    }

    public JsonNode validation() {
        return validation;
    }

    public JsonNode details() {
        return details;
    }
}
