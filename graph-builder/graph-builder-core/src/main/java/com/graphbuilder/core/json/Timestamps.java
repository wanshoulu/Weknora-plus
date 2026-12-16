package com.graphbuilder.core.json;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * ISO-8601 时间戳，严格对齐 JS 的 {@code new Date().toISOString()}。
 *
 * <p>为什么不能直接用 {@link Instant#toString()}：JS 恒定输出 3 位毫秒
 * （{@code 2026-11-06T10:00:00.000Z}），而 {@code Instant.toString()} 在毫秒为 0 时
 * 省略小数部分（{@code 2026-11-06T10:00:00Z}），纳秒非 0 时又会输出 6 或 9 位。
 * 这些字段会被写进 manifest / 草稿 / 审计流水，格式漂移会让「同一份数据」在
 * Node 版与 Java 版之间产生无谓 diff，也会让按字符串排序的时间序列错位。
 *
 * <p>纪律：凡是写入 JSON 的时间字段一律走本类，禁止直接使用 {@code Instant.toString()}。
 */
public final class Timestamps {

    private static final DateTimeFormatter ISO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);

    private Timestamps() {
    }

    /** 当前时间的 ISO 字符串（UTC，3 位毫秒）。 */
    public static String now() {
        return iso(Instant.now());
    }

    /** 指定时刻的 ISO 字符串（UTC，3 位毫秒）；{@code null} 返回空串。 */
    public static String iso(Instant instant) {
        return instant == null ? "" : ISO_MILLIS.format(instant);
    }

    /**
     * 解析 ISO 时间戳，失败返回 {@code null}。
     *
     * <p>兼容 JS 产物（3 位毫秒）、{@code Instant.toString()} 产物（0/3/6/9 位），
     * 以及 JS {@code Date.parse} 额外接受的无时区写法（{@code 2026-12-01T00:00:00} /
     * {@code 2026-12-01}，按 UTC 解释）。仍解析不了的返回 {@code null}，
     * 对应 JS 的 {@code NaN}。
     */
    public static Instant parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String raw = text.trim();
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ignored) {
            // 继续尝试更宽松的写法
        }
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException ignored) {
            // 继续尝试无时区写法
        }
        try {
            return LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // 继续尝试纯日期
        }
        try {
            return LocalDate.parse(raw).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException error) {
            return null;
        }
    }
}
