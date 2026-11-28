package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扫描结果缓存（进程内 LRU + TTL）的行为，对齐 {@code tools/quality-cache.js}。
 *
 * <p>缓存的是**同一份 report 对象**，因此命中判定、LRU 顺序与淘汰边界都必须与 Node 一致，
 * 否则灰度期两版对同一份数据会给出不同的 {@code cacheHit} 与 {@code scanId}。
 */
@DisplayName("质量扫描缓存：命中 / TTL 过期 / LRU 淘汰 / 统计")
class QualityScanCacheTest {

    @BeforeEach
    void resetCache() {
        QualityScanCache.clear();
    }

    private static QualityScan.Result report(String scanId) {
        ObjectNode node = Json.obj();
        node.put("scanId", scanId);
        node.set("findings", Json.arr());
        return new QualityScan.Result(node, java.util.List.of());
    }

    @Test
    @DisplayName("未命中记 miss，命中记 hit 并返回同一份 report")
    void hitsAndMisses() {
        ObjectNode before = QualityScanCache.stats();
        assertThat(QualityScanCache.get("k1")).isNull();
        QualityScan.Result value = report("qs-1");
        assertThat(QualityScanCache.set("k1", value, null)).isSameAs(value);

        QualityScan.Result hit = QualityScanCache.get("k1");
        assertThat(hit).isNotNull();
        assertThat(hit.report().get("scanId").asText()).isEqualTo("qs-1");

        // 计数是进程级静态状态，断言看增量而不是绝对值
        ObjectNode stats = QualityScanCache.stats();
        assertThat(stats.get("size").asInt()).isEqualTo(before.get("size").asInt() + 1);
        assertThat(stats.get("hits").asLong()).isEqualTo(before.get("hits").asLong() + 1);
        assertThat(stats.get("misses").asLong()).isEqualTo(before.get("misses").asLong() + 1);
        assertThat(stats.get("maxEntries").asInt()).isEqualTo(QualityScanCache.DEFAULT_MAX_ENTRIES);
        assertThat(stats.get("ttlMs").asLong()).isEqualTo(QualityScanCache.DEFAULT_TTL_MS);
        assertThat(keys(stats)).containsExactly("size", "hits", "misses", "maxEntries", "ttlMs");
    }

    @Test
    @DisplayName("TTL 非正数时回落到默认 10 分钟；已过期的条目按 miss 处理并从表中删除")
    void expiresEntries() {
        QualityScanCache.set("k1", report("qs-1"), 0L);
        assertThat(QualityScanCache.get("k1")).isNotNull();

        // 负 TTL 同样回落默认值（Node: ttlMs && ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS）
        QualityScanCache.set("k2", report("qs-2"), -1L);
        assertThat(QualityScanCache.get("k2")).isNotNull();

        QualityScanCache.set("k3", report("qs-3"), 1L);
        sleep(5L);
        assertThat(QualityScanCache.get("k3")).isNull();
        assertThat(QualityScanCache.stats().get("size").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("超过 50 条时淘汰最旧的一条；命中会把条目移到队尾从而免于淘汰")
    void evictsLeastRecentlyUsed() {
        QualityScanCache.set("oldest", report("qs-0"), null);
        for (int index = 1; index < QualityScanCache.DEFAULT_MAX_ENTRIES; index += 1) {
            QualityScanCache.set("k" + index, report("qs-" + index), null);
        }
        assertThat(QualityScanCache.stats().get("size").asInt()).isEqualTo(50);
        // 命中 oldest 之后它变成最近使用，下一个超额条目该淘汰 k1
        assertThat(QualityScanCache.get("oldest")).isNotNull();

        QualityScanCache.set("overflow", report("qs-x"), null);
        assertThat(QualityScanCache.stats().get("size").asInt()).isEqualTo(50);
        assertThat(QualityScanCache.get("oldest")).isNotNull();
        assertThat(QualityScanCache.get("k1")).isNull();
        assertThat(QualityScanCache.get("overflow")).isNotNull();
    }

    @Test
    @DisplayName("clear 只清条目，命中/未命中计数按进程生命周期累计")
    void clearKeepsCounters() {
        ObjectNode before = QualityScanCache.stats();
        QualityScanCache.set("k1", report("qs-1"), null);
        QualityScanCache.get("k1");
        QualityScanCache.get("missing");

        QualityScanCache.clear();

        ObjectNode stats = QualityScanCache.stats();
        assertThat(stats.get("size").asInt()).isZero();
        assertThat(stats.get("hits").asLong()).isEqualTo(before.get("hits").asLong() + 1);
        assertThat(stats.get("misses").asLong()).isEqualTo(before.get("misses").asLong() + 1);
        assertThat(QualityScanCache.get("k1")).isNull();
    }

    private static java.util.List<String> keys(ObjectNode node) {
        java.util.List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
