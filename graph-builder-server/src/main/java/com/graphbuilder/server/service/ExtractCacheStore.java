package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.server.store.DataPaths;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 抽取断点缓存 {@code extract-cache/<sha1>.json}，对应 {@code routes/org-graph.js:874-928}
 * 的 {@code readExtractCheckpoint / upsertExtractCheckpoint / pruneExtractCache}。
 *
 * <p><b>为什么要有它</b>：一份长文档会被 {@code chunkContent} 切成几十块，每块一次模型调用。
 * 中途失败（超时、限流、进程重启）后从头再来要把已经烧掉的 token 重烧一遍，所以逐块结果按
 * 「资产 + 内容 + 块数上限 + 分块策略」的摘要落盘，重试时只补未完成 / 失败的块。
 * 摘要算法见 {@link com.graphbuilder.core.extract.ExtractDigests}。
 *
 * <h2>三处必须与 Node 逐字一致的语义</h2>
 * <ul>
 *   <li><b>读：三重守卫</b>。{@code !parsed || typeof parsed !== 'object' || !parsed.docs} 任一命中
 *       就返回 {@code null}——文件缺失、JSON 损坏、空文件、合法 JSON 但没有 {@code docs} 键、
 *       {@code docs} 为 {@code null}，全部走同一条「当作没有缓存」的路，<b>不抛异常</b>。
 *       注意 {@code docs: {}} 是<b>真值</b>（空对象算有缓存），只有 {@code null} / 缺失才算没有；</li>
 *   <li><b>写：{@code prev} 没有 {@code docs} 就整份丢弃</b>。此时不是「合并」而是从
 *       {@code {digest,total,docs:{},gleaned:{},updatedAt:''} 这份骨架重来，
 *       于是上一份缓存里的自定义键会消失；反过来 {@code prev} <b>有</b> {@code docs} 时
 *       自定义键与既有键位全部保留（golden 的 {@code upsertPrevExtraKeysSurvive} 钉住），
 *       {@code total} 覆盖但保位、{@code updatedAt} 缺失时追加在末尾；</li>
 *   <li><b>清：{@code /\.json$/} 大小写敏感</b>，{@code JSON} / {@code notes.txt} 一律跳过；
 *       单个文件的 stat / unlink 失败（并发删除、权限）被吞掉，不影响其余文件与返回值。</li>
 * </ul>
 *
 * <p>写盘是 {@code JSON.stringify} 的紧凑形态、<b>无末尾换行</b>；键序 = 插入序
 * （{@link ObjectNode} 由 {@code LinkedHashMap} 支撑，与 JS 对象同性质）。
 *
 * <p>刻意不是 Spring bean：生命周期跟着 {@link ExtractService} 走，
 * {@link Clock} 可注入是为了让 {@code updatedAt} 与 7 天 TTL 在测试里钉死。
 */
public class ExtractCacheStore {

    /** Node: {@code EXTRACT_CACHE_TTL_MS = 7 * 24 * 3600 * 1000}。 */
    public static final long TTL_MILLIS = 7L * 24 * 3600 * 1000;

    /** 首次写入时的骨架键序（{@code digest, total, docs, gleaned, updatedAt}）。 */
    static final List<String> SKELETON_KEYS = List.of("digest", "total", "docs", "gleaned", "updatedAt");

    /**
     * Node 的 {@code /\.json$/}。<b>用 {@code \z} 而不是 {@code $}</b>：JS 无 {@code m} 标志时
     * {@code $} 只匹配输入末尾，而 Java 的 {@code $} 还会匹配「末尾换行之前」，
     * 于是名为 {@code "x.json\n"} 的条目在 Java 侧会被误当成缓存文件删掉。
     */
    private static final Pattern JSON_FILE = Pattern.compile("\\.json\\z");

    private static final String SUFFIX = ".json";

    private final DataPaths paths;
    private final TestableClock clock;

    public ExtractCacheStore(DataPaths paths) {
        this(paths, Clock.systemUTC());
    }

    public ExtractCacheStore(DataPaths paths, Clock clock) {
        this.paths = paths;
        this.clock = new TestableClock(clock);
    }

    /**
     * 可钉死的时钟。{@code pruneExtractCache} 只看 {@code Date.now() - mtime} 这个差值，
     * 于是「恰好等于 7 天」这条边界在真实时钟下永远踩不到（mtime 与 now 之间总有几毫秒抖动）；
     * 测试里把 now 钉成绝对值、mtime 也钉成绝对值，{@code > TTL} 与 {@code >= TTL} 才分得开。
     *
     * <p>生产路径就是 {@link Clock#systemUTC()}，这层包装不改变任何行为。
     */
    public static final class TestableClock {

        private final Clock delegate;
        private Long fixedMillis;

        TestableClock(Clock delegate) {
            this.delegate = delegate == null ? Clock.systemUTC() : delegate;
        }

        public void fix(long millis) {
            this.fixedMillis = millis;
        }

        public void system() {
            this.fixedMillis = null;
        }

        long millis() {
            return fixedMillis == null ? delegate.millis() : fixedMillis;
        }

        Instant instant() {
            return fixedMillis == null ? delegate.instant() : Instant.ofEpochMilli(fixedMillis);
        }
    }

    /** 时钟（测试用：把 {@code prune} 的 now 钉成绝对值）。 */
    public TestableClock clock() {
        return clock;
    }

    /** {@code extractCacheDir(a)}：{@code <asset>/drafts/extract-cache}。 */
    public Path cacheDir(String assetId) {
        return paths.extractCacheDir(assetId);
    }

    private Path cacheFile(String assetId, String digest) {
        return cacheDir(assetId).resolve(digest + SUFFIX);
    }

    /**
     * {@code readExtractCheckpoint(a, digest)}：读出逐块结果，任何异常一律 {@code null}。
     *
     * @return 缓存文件解析后的<b>原对象</b>（键序 = 文件里的键序），没有可用缓存时 {@code null}
     */
    public JsonNode read(String assetId, String digest) {
        try {
            JsonNode parsed = parseCacheFile(cacheFile(assetId, digest));
            if (!JsonValues.isObject(parsed) || !JsonValues.truthy(parsed.get("docs"))) {
                return null;
            }
            return parsed;
        } catch (RuntimeException error) {
            return null;
        }
    }

    /**
     * {@code upsertExtractCheckpoint(a, digest, entry)}：写入一块的结果并落盘。
     *
     * @param entry 形如 {@code {total, docId, entities, relations, kind?}}；
     *              {@code kind === 'glean'} 时结果落 {@code gleaned}（二次扫描与首抽各自断点），
     *              其余一律落 {@code docs}
     * @return 落盘的那份 checkpoint（与文件内容同形，{@code updatedAt} 已填 ISO 时间戳）
     */
    public ObjectNode upsert(String assetId, String digest, ObjectNode entry) {
        Path dir = cacheDir(assetId);
        ensureDir(dir);
        Path file = dir.resolve(digest + SUFFIX);
        ObjectNode checkpoint = skeleton(digest, entry);
        try {
            JsonNode prev = parseCacheFile(file);
            if (JsonValues.isObject(prev) && JsonValues.truthy(prev.get("docs"))) {
                checkpoint = (ObjectNode) prev;
            }
            if (!JsonValues.truthy(checkpoint.get("gleaned"))) {
                checkpoint.set("gleaned", Json.obj());
            }
        } catch (RuntimeException error) {
            // 首次写入 / 上一份坏了：骨架重来（prev 整份丢弃，不做部分合并）
        }
        assignUnlessUndefined(checkpoint, "total", entry.get("total"));
        ObjectNode result = Json.obj();
        assignUnlessUndefined(result, "entities", entry.get("entities"));
        assignUnlessUndefined(result, "relations", entry.get("relations"));
        String docId = JsonValues.jsString(entry.get("docId"));
        String bucket = "glean".equals(asText(entry.get("kind"))) ? "gleaned" : "docs";
        // 不做「不是对象就补一个」的兜底：Node 在 'use strict' 下 `checkpoint.docs[id] = …`
        // 遇到非对象会抛 TypeError → 路由 500。Java 侧让 ClassCastException 同样冒到
        // GlobalExceptionHandler，两边都是 500 ORG_GRAPH_ERROR（错误文案不是契约，见台账 #166 口径）
        ((ObjectNode) checkpoint.get(bucket)).set(docId, result);
        checkpoint.put("updatedAt", Timestamps.iso(clock.instant()));
        write(file, checkpoint);
        return checkpoint;
    }

    /**
     * {@code pruneExtractCache(a)}：删掉超过 7 天的缓存文件。
     *
     * @return 实际删除的文件数；目录不存在时为 0（<b>不是</b>异常）
     */
    public int prune(String assetId) {
        Path dir = cacheDir(assetId);
        if (!Files.exists(dir)) {
            return 0;
        }
        int pruned = 0;
        long now = clock.millis();
        for (Path entry : listSorted(dir)) {
            if (!JSON_FILE.matcher(entry.getFileName().toString()).find()) {
                continue;
            }
            try {
                if (now - Files.getLastModifiedTime(entry).toMillis() > TTL_MILLIS) {
                    Files.delete(entry);
                    pruned += 1;
                }
            } catch (IOException | RuntimeException error) {
                // 并发删除 / 权限不足 / 是个非空目录：跳过这一个，其余照删
            }
        }
        return pruned;
    }

    /** {@code { digest, total: entry.total, docs: {}, gleaned: {}, updatedAt: '' }}——键序是契约。 */
    private static ObjectNode skeleton(String digest, ObjectNode entry) {
        ObjectNode checkpoint = Json.obj();
        checkpoint.put("digest", digest);
        assignUnlessUndefined(checkpoint, "total", entry.get("total"));
        checkpoint.set("docs", Json.obj());
        checkpoint.set("gleaned", Json.obj());
        checkpoint.put("updatedAt", "");
        return checkpoint;
    }

    /**
     * JS: {@code obj[key] = value}，但 {@code value === undefined} 时 {@code JSON.stringify}
     * 会把整键丢掉——所以这里直接 {@code remove}：既复现「新键不出现」，也复现
     * 「已有键被赋成 undefined 后从序列化结果里消失」。
     *
     * <p>与 Node 的唯一分叉是 {@code Object.keys} 看得见值为 undefined 的键
     * （见 docs/03-parity-testing.md 台账 #153 / #163 家族）。落盘与响应都走
     * {@code JSON.stringify}，两边一致；只有「直接数返回对象的键」才会看出差别。
     */
    private static void assignUnlessUndefined(ObjectNode target, String key, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            target.remove(key);
        } else {
            target.set(key, value);
        }
    }

    /** {@code entry.kind === 'glean'}：严格字符串相等，其余（含缺失）都走 docs。 */
    private static String asText(JsonNode value) {
        return value != null && value.isTextual() ? value.asText() : "";
    }

    /** {@code JSON.parse(fs.readFileSync(file, 'utf8'))}——严格解析，空串与尾随内容都算失败。 */
    private static JsonNode parseCacheFile(Path file) {
        try {
            return Json.parseStrict(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void write(Path file, JsonNode value) {
        try {
            // JSON.stringify(checkpoint)：紧凑、无末尾换行
            Files.writeString(file, Json.write(value), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code fs.readdirSync(dir)} 的顺序不确定，排序后再逐个处理，保证行为可复现。 */
    private static List<Path> listSorted(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> entries = new ArrayList<>(stream.toList());
            entries.sort((left, right) -> left.getFileName().toString()
                    .compareTo(right.getFileName().toString()));
            return entries;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 缓存文件路径（测试与运维探针用）。 */
    public Path cacheFileOf(String assetId, String digest) {
        return cacheFile(assetId, digest);
    }
}
