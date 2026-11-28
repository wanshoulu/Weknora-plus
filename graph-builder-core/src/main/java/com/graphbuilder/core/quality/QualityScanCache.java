package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 质量扫描结果缓存（进程内 LRU + TTL），移植自 {@code tools/quality-cache.js}。
 *
 * <p>只缓存确定性扫描报告（base report）。缓存键由调用方按「资产 / 文档摘要 / 源表摘要 /
 * 模板版本 / 规则版本 / 豁免更新时间 / LLM 开关」计算，任一输入变化即失效。语义（LLM）结果
 * 不在此缓存——它由 {@link QualitySemantic} 按 digest 自行落盘缓存，因此缓存命中时分数
 * 不会被后追加的语义项改写。
 *
 * <p>Node 侧靠单线程事件循环天然互斥，Java 侧必须显式加锁：{@code get} 会改写 LRU 顺序与
 * 命中计数，两个请求同时打同一个资产就会撕裂 {@link LinkedHashMap} 的内部链表。
 *
 * <p>缓存的是**同一份 report 对象**，取出时按 Node 的 {@code Object.assign({}, cached, ...)}
 * 复制一层再交给调用方，避免下游就地改写污染缓存条目。
 */
public final class QualityScanCache {

    public static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;
    public static final int DEFAULT_MAX_ENTRIES = 50;

    private static final Map<String, Entry> STORE = new LinkedHashMap<>();
    private static long hits;
    private static long misses;

    private QualityScanCache() {
    }

    private record Entry(QualityScan.Result value, long expiresAt) {
    }

    /** 命中返回缓存值并把条目移到队尾；未命中或已过期返回 null（两种情况都记一次 miss）。 */
    public static synchronized QualityScan.Result get(String key) {
        Entry entry = STORE.get(key);
        if (entry == null) {
            misses += 1;
            return null;
        }
        if (entry.expiresAt() <= System.currentTimeMillis()) {
            STORE.remove(key);
            misses += 1;
            return null;
        }
        // LRU：命中后移到队尾
        STORE.remove(key);
        STORE.put(key, entry);
        hits += 1;
        return entry.value();
    }

    /**
     * 写入缓存并淘汰超额条目。
     *
     * @param ttlMs 非正数时取 {@link #DEFAULT_TTL_MS}（对应 Node 的 {@code ttlMs && ttlMs > 0}）
     */
    public static synchronized QualityScan.Result set(String key, QualityScan.Result value, Long ttlMs) {
        long ttl = ttlMs != null && ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS;
        STORE.put(key, new Entry(value, System.currentTimeMillis() + ttl));
        while (STORE.size() > DEFAULT_MAX_ENTRIES) {
            String oldest = STORE.keySet().iterator().next();
            STORE.remove(oldest);
        }
        return value;
    }

    /** 只清条目，不清命中计数（与 Node 一致：stats 反映进程生命周期的累计值）。 */
    public static synchronized void clear() {
        STORE.clear();
    }

    public static synchronized ObjectNode stats() {
        ObjectNode stats = Json.obj();
        stats.put("size", STORE.size());
        stats.put("hits", hits);
        stats.put("misses", misses);
        stats.put("maxEntries", DEFAULT_MAX_ENTRIES);
        stats.put("ttlMs", DEFAULT_TTL_MS);
        return stats;
    }
}
