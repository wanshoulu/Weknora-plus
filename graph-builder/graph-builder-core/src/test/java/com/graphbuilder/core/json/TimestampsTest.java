package com.graphbuilder.core.json;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 时间戳必须与 {@code new Date().toISOString()} 逐字符一致，否则写盘文件对不上。 */
class TimestampsTest {

    @Test
    @DisplayName("恒定 3 位毫秒：整秒不能省略小数部分")
    void alwaysThreeFractionDigits() {
        assertThat(Timestamps.iso(Instant.parse("2026-11-06T10:00:00Z")))
                .isEqualTo("2026-11-06T10:00:00.000Z");
        assertThat(Timestamps.iso(Instant.parse("2026-11-06T10:00:00.500Z")))
                .isEqualTo("2026-11-06T10:00:00.500Z");
    }

    @Test
    @DisplayName("亚毫秒精度截断到毫秒（JS Date 没有更高精度）")
    void truncatesSubMillisecondPrecision() {
        assertThat(Timestamps.iso(Instant.parse("2026-11-06T10:00:00.123456789Z")))
                .isEqualTo("2026-11-06T10:00:00.123Z");
    }

    @Test
    @DisplayName("now() 形状与 JS 一致：24 字符、Z 结尾")
    void nowMatchesIsoShape() {
        String value = Timestamps.now();

        assertThat(value).hasSize(24).endsWith("Z").matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    }

    @Test
    @DisplayName("解析兼容 JS 产物与无时区写法，坏值返回 null（对应 Date.parse 的 NaN）")
    void parseIsLenientLikeDateParse() {
        assertThat(Timestamps.parse("2026-11-06T10:00:00.000Z")).isEqualTo(Instant.parse("2026-11-06T10:00:00Z"));
        assertThat(Timestamps.parse("2026-11-06T10:00:00Z")).isEqualTo(Instant.parse("2026-11-06T10:00:00Z"));
        assertThat(Timestamps.parse("2026-11-06T10:00:00")).isEqualTo(Instant.parse("2026-11-06T10:00:00Z"));
        assertThat(Timestamps.parse("2026-11-06")).isEqualTo(Instant.parse("2026-11-06T00:00:00Z"));
        assertThat(Timestamps.parse("不是时间")).isNull();
        assertThat(Timestamps.parse("")).isNull();
        assertThat(Timestamps.parse(null)).isNull();
    }

    @Test
    @DisplayName("iso(null) 返回空串而不是抛异常")
    void isoOfNullIsEmpty() {
        assertThat(Timestamps.iso(null)).isEmpty();
    }
}
