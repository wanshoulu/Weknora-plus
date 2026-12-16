package com.graphbuilder.core.template;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 单条校验问题，序列化为 {@code {code, message, path}}。
 * 字段顺序与 Node 侧 {@code {code, message, path}} 一致，前端按此解构。
 *
 * <p>{@code path} 为 null 时**整键不输出**，这是两个校验器在 Node 侧的真实差异：
 * X6 模板校验器每条问题都带 path（含显式的空串，如 {@code TEMPLATE_INVALID}），而骨架校验器的
 * {@code GEN_*} 问题只有 {@code {code, message}} 两个键——Node 的 {@code JSON.stringify} 会丢掉值为
 * {@code undefined} 的键。因此「没有 path」必须与「path 是空串」区分开，否则 {@code /validate}、
 * {@code /review-state}、发布失败的 {@code details.validation} 都会多出一个 Node 没有的字段。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ValidationIssue(String code, String message, String path) {

    public static ValidationIssue of(String code, String message, String path) {
        return new ValidationIssue(code, message, path);
    }
}
