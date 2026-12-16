package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 抽取任务的内存态进度表，{@code GET /extract-progress} 的唯一数据源。
 * 移植自 {@code routes/org-graph.js:875} 的模块级 {@code extractJobProgress} Map
 * 与 {@code setExtractProgress / getExtractProgress}。
 *
 * <p><b>内存态，进程重启即失</b>——Node 侧就是这个语义：进度只在一个抽取会话内有意义，
 * 断点续跑靠的是 {@link ExtractCacheStore} 落盘的那份 checkpoint，不是这张表。
 * 因此刻意不落盘、不进 Redis；多副本部署时由网关把同一 {@code jobId} 的轮询粘到同一实例
 * （与 {@link DeployProgressRegistry} / {@link EnhanceTaskRegistry} 同款取舍）。
 *
 * <h2>四处 JS 语义，改任何一处都会让前端进度条失真</h2>
 * <ul>
 *   <li><b>{@code Object.assign} 的键序</b>：值恒为
 *       {@code completed, total, phase, updatedAt} + {@code extra} 的新键；
 *       {@code extra} 里的同名键<b>覆盖值但保位</b>；</li>
 *   <li><b>整对象覆盖</b>：{@code set} 不是「合并」，第二次调用漏带 {@code gleanTotal}
 *       就会把已存的分母抹掉（路由注释专门提醒过这一点，golden 的
 *       {@code overwriteDropsExtra} 钉住）；</li>
 *   <li><b>入参不做任何强制转换</b>：{@code completed} 传字符串 {@code "2"} 就存字符串
 *       {@code "2"}，原样透传到响应里（前端自己 {@code Number()}）；</li>
 *   <li><b>Map 键用原值</b>：{@code set(123)} 之后 {@code get("123")} <b>查不到</b>
 *       （JS 的 Map 走 SameValueZero，数字键与字符串键不同）。路由侧恒传
 *       {@code String(url.searchParams.get('jobId') || '')}，所以线上只会用到字符串键；
 *       数字键这条路只在同进程内的调用方写错类型时才会踩到。</li>
 * </ul>
 *
 * <p>{@code get} 返回的是<b>存进去的那个对象引用</b>（不是快照）——Node 就是这样，
 * 于是后台线程边跑边改、轮询线程读到的是当下的中间态，这正是进度条要的效果。
 * 代价是调用方不能就地改返回值，Java 侧同样不做防御性拷贝。
 *
 * <p><b>TTL 是 30 分钟且「读时惰性清理」</b>：超期的条目在 {@code get} 里被顺手删掉并返回
 * {@code null}，因此时钟回拨也查不回来。判定是严格 {@code >}（正好 1800000ms 仍算活着），
 * 没有后台清理线程——不轮询的 job 会一直占着一条 Map 记录，与 Node 同性质。
 *
 * <p>Node 靠事件循环单线程保证「读改」原子；Java 侧抽取跑在后台线程、轮询跑在请求线程，
 * 因此全部方法收在同一个监视器上。{@link LongSupplier} 时钟可注入，测试里钉死
 * （golden 的 D 段就是打桩 {@code Date.now} 跑出来的）。
 */
public class ExtractProgressRegistry {

    /** Node: {@code 30 * 60 * 1000}。 */
    public static final long TTL_MILLIS = 30L * 60 * 1000;

    /** Node: {@code phase || 'extracting'}。 */
    public static final String DEFAULT_PHASE = "extracting";

    /** {@code setExtractProgress} 的四个核心键（顺序即 {@code Object.assign} 的目标字面量顺序）。 */
    static final String[] CORE_KEYS = {"completed", "total", "phase", "updatedAt"};

    private final Map<JsonNode, ObjectNode> entries = new LinkedHashMap<>();
    private final LongSupplier clock;

    public ExtractProgressRegistry() {
        this(System::currentTimeMillis);
    }

    public ExtractProgressRegistry(LongSupplier clock) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * {@code setExtractProgress(jobId, completed, total, phase, extra)}（字符串键的便捷重载，
     * 路由与抽取主循环都用这一版）。
     */
    public void set(String jobId, JsonNode completed, JsonNode total, JsonNode phase, JsonNode extra) {
        set(TextNode.valueOf(jobId == null ? "" : jobId), completed, total, phase, extra);
    }

    /** {@code getExtractProgress(jobId)}（字符串键的便捷重载）。 */
    public ObjectNode get(String jobId) {
        return get(jobId == null ? TextNode.valueOf("") : TextNode.valueOf(jobId));
    }

    /**
     * JS 保真版：{@code jobId} / {@code completed} / {@code total} / {@code phase} / {@code extra}
     * 都是原始 JS 值（{@code null} / {@code MissingNode} 表示 {@code undefined}）。
     */
    public synchronized void set(JsonNode jobId, JsonNode completed, JsonNode total,
                                 JsonNode phase, JsonNode extra) {
        ObjectNode entry = Json.obj();
        assignUnlessUndefined(entry, "completed", completed);
        assignUnlessUndefined(entry, "total", total);
        // phase || 'extracting'：假值回落默认，真值原样存（不做 String() 转换）
        entry.set("phase", JsonValues.truthy(phase) ? phase : TextNode.valueOf(DEFAULT_PHASE));
        entry.put("updatedAt", clock.getAsLong());
        // Object.assign(target, extra || {})：extra 的新键追加，同名键覆盖值但保位
        if (JsonValues.isObject(extra)) {
            extra.fields().forEachRemaining(field -> assignUnlessUndefined(entry, field.getKey(), field.getValue()));
        }
        entries.put(key(jobId), entry);
    }

    /**
     * JS 保真版取数：没有记录、或已超过 30 分钟 TTL（此时<b>顺手删掉</b>）都返回 {@code null}。
     *
     * @return 存进去的那个 {@link ObjectNode} 引用，<b>不是</b>快照
     */
    public synchronized ObjectNode get(JsonNode jobId) {
        JsonNode key = key(jobId);
        ObjectNode entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (clock.getAsLong() - JsonValues.jsNumber(entry.get("updatedAt")) > TTL_MILLIS) {
            entries.remove(key);
            return null;
        }
        return entry;
    }

    /** 当前记录数（测试与运维探针用；已过 TTL 但还没被读过的条目仍算在内）。 */
    public synchronized int size() {
        return entries.size();
    }

    /**
     * Map 键的口径。JS 的 {@code 123} 与 {@code 123.0} 是同一个 Number，
     * 而 Jackson 的 {@code IntNode(123)} 与 {@code DoubleNode(123.0)} 互不相等，
     * 于是数字键统一折成 {@link DoubleNode}；字符串键与 {@code undefined} 原样保留，
     * 这样 {@code set(123)} 之后 {@code get("123")} 依然查不到（SameValueZero 的类型区分）。
     */
    private static JsonNode key(JsonNode jobId) {
        return jobId != null && jobId.isNumber() ? DoubleNode.valueOf(JsonValues.jsNumber(jobId)) : jobId;
    }

    /**
     * JS: {@code target[key] = value}，但 {@code value === undefined} 时
     * {@code JSON.stringify} 会把整键丢掉——所以直接 {@code remove}。
     *
     * <p>与 Node 的分叉只在 {@code Object.keys}：JS 看得见值为 undefined 的键
     * （golden 的 {@code undefinedCompleted} 记了 4 个键，序列化结果只有 2 个），
     * Java 的 {@link ObjectNode} 表达不出「值为 undefined 的键」。
     * 见 docs/03-parity-testing.md 台账 #172（#153 / #163 家族的新站点）。
     */
    private static void assignUnlessUndefined(ObjectNode target, String key, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            target.remove(key);
        } else {
            target.set(key, value);
        }
    }
}
