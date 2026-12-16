package com.graphbuilder.core.template;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.ArrayList;
import java.util.List;

/**
 * 校验结果，序列化为 {@code {valid, errors, warnings}}。
 *
 * <p>对应 x6-graph-template-validator.js 的 {@code result()} 对象：
 * 只要调用过 {@link #error} 就会把 {@code valid} 置为 false；{@link #warn} 不影响 valid。
 */
@JsonPropertyOrder({"valid", "errors", "warnings"})
public final class ValidationReport {

    private boolean valid = true;
    private final List<ValidationIssue> errors = new ArrayList<>();
    private final List<ValidationIssue> warnings = new ArrayList<>();

    public ValidationReport error(String code, String message, String path) {
        errors.add(ValidationIssue.of(code, message, path));
        valid = false;
        return this;
    }

    /** 不带 path 的错误：骨架校验器的 {@code GEN_*} 问题在 Node 侧只有 {@code {code, message}}。 */
    public ValidationReport error(String code, String message) {
        return error(code, message, null);
    }

    public ValidationReport warn(String code, String message, String path) {
        warnings.add(ValidationIssue.of(code, message, path));
        return this;
    }

    /** 不带 path 的告警，语义同 {@link #error(String, String)}。 */
    public ValidationReport warn(String code, String message) {
        return warn(code, message, null);
    }

    /** Jackson 序列化入口（属性名 valid）。 */
    public boolean getValid() {
        return valid;
    }

    /** 代码内读取用，命名避开 getter 规则以免与序列化属性冲突。 */
    public boolean valid() {
        return valid;
    }

    public List<ValidationIssue> getErrors() {
        return errors;
    }

    public List<ValidationIssue> getWarnings() {
        return warnings;
    }

    @JsonIgnore
    public int errorCount() {
        return errors.size();
    }

    @JsonIgnore
    public boolean hasCode(String code) {
        return errors.stream().anyMatch(issue -> issue.code().equals(code));
    }

    /** 模板校验失败时，validateGraph 直接复用模板报告的 errors/warnings（与 Node 侧一致）。 */
    public static ValidationReport from(ValidationReport source) {
        ValidationReport copy = new ValidationReport();
        for (ValidationIssue issue : source.errors) {
            copy.error(issue.code(), issue.message(), issue.path());
        }
        for (ValidationIssue issue : source.warnings) {
            copy.warn(issue.code(), issue.message(), issue.path());
        }
        return copy;
    }
}
