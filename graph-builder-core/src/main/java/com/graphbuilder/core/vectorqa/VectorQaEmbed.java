package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 分段向量化 / 断点续算 / 向量校验。移植自 {@code tools/vector-qa/embed.js}（134 行，批次 V5）。
 *
 * <p>复用宿主的 embedding 能力（路由 / 模型 / 维度 / Key 都不自己配），固定 {@code cache='read'}：
 * 命中共享缓存直接用，新向量只落任务目录，删任务即彻底删除（方案 §5.3）。分段是每段一次
 * {@code embedTexts}，成功的段写 {@code embed-partial/seg-XXXX.json}；重试时
 * {@link #segmentHash}（模型 + 段内文本）一致的段直接复用。
 *
 * <p><b>七处「照抄才对」的口径</b>（每处都有 E 段 golden 用例钉着，改动即红）：
 * <ol>
 *   <li><b>回填下标用 {@code segmentSize} 而不是段长</b>：{@code rows[k * segmentSize + i]}。
 *       末段通常比 {@code segmentSize} 短，误用段长会把末段写到前面的位置、留下空洞
 *       （{@code embedAllSegmentationUsesSegmentSize}）；</li>
 *   <li><b>{@code rows} 是 JS 数组</b>：预填 {@code null} 到 {@code texts.length}，
 *       但**可以被撑长**——服务返回的向量比段长多时 {@code rows} 会长过 {@code texts}，
 *       而 {@code meta.uniqueTexts} 仍是 {@code texts.length}，全程无人校验
 *       （{@code embedAllExtraVectorsExtendRows}）。反过来返回得少就留下 {@code null}，
 *       维度那一句 {@code v.length} 直接抛 {@link NullPointerException}（= JS 的
 *       {@code TypeError}，{@code embedAllNullRowThrowsTypeError}）；</li>
 *   <li><b>维度守卫的两个析取项有序</b>：{@code dims.size() > 1 || (rows.length && actualDim !== dim)}。
 *       文案里的「实际」是 {@code [...dims].join('/')}，{@code dims} 是 <b>Set</b> ⇒
 *       <b>插入序</b>不是升序（{@code embedAllDimMismatchInsertionOrder} 钉住 {@code 2/3/4}）。
 *       空语料两项都假 ⇒ {@code actualDim} 落成 0 而<b>不抛</b>；</li>
 *   <li><b>断点命中是五项连乘</b>：文件读得出来 + {@code hash} 相同 + {@code model} 相同 +
 *       {@code vectors} 是数组 + 长度等于段长。任何一项假都重取并<b>原地覆盖</b>
 *       （九种不命中各有用例）。命中时 {@code cacheHits} / {@code fetched} / {@code hitIndexes}
 *       是<b>从文件里读回来的上次统计</b>，三个键缺失时用 {@code || []} / {@code || 0} 兜底
 *       （老断点文件向前兼容）；</li>
 *   <li><b>三个取消检查点</b>：每段段前、取回向量后（只在重取支）、抽检前。
 *       断点命中的段<b>不走</b>第二个 ⇒ {@code shouldCancel} 的调用次数本身是契约
 *       （{@code embedAllCancelCallSites} 实测 5 次）。{@code shouldCancel} 为 {@code null}
 *       等价于 JS 的「传了个非函数」（{@code typeof} 守卫）⇒ 永不取消；</li>
 *   <li><b>抽检的判据是 {@code hitRows.length}</b>，不是 {@code cacheHits > 0}
 *       （{@code embedConsistencyCacheHitsWithoutHitIndexes}）；只抽 {@code hitRows[0]} 那一条、
 *       只发一次请求；{@code consistency} 恒为 <b>5 键</b>
 *       {@code {text, ok, similarity, rounded, reason}}——{@code verifyEmbeddingConsistency}
 *       返回的 {@code dim} <b>不进来</b>；{@code ok} 是 {@code !!v.ok}、{@code reason} 是
 *       {@code v.reason || null}；</li>
 *   <li><b>{@code embedQueries} 与 {@code embedAll} 有三处不同</b>：分段恒用
 *       {@link #SEGMENT_SIZE}（没有 {@code segmentSize} 入参）、每段只在<b>段前</b>查一次取消、
 *       「服务没返回向量」报的是 {@code VECTOR_QA_DIM_MISMATCH} 而不是
 *       {@code VECTOR_QA_EMBED_FAILED}；{@code meta} 也只有 4 键且 {@code model} 在前。</li>
 * </ol>
 *
 * <p><b>三处已知的 JS 形状分叉（刻意保留，不要「顺手修」）</b>：
 * <ul>
 *   <li>{@link #segmentHash} 的分隔符是 NUL（分隔 model 与 texts）+ SOH（分隔各条文本）⇒
 *       {@code ["a\u0001b"]} 与 {@code ["a","b"]} <b>撞出同一个 hash</b>。断点复用只比
 *       {@code hash} 与 {@code model} 两项，所以这对撞车挡不住（{@code model} 那侧的 NUL 撞车
 *       被 {@code saved.model === model} 挡住）。给 {@code join} 前面加长度前缀就是漂移；</li>
 *   <li>{@link #segFile} 的 {@code padStart(4, '0')} <b>只补不截</b>：{@code k = 123456} 给
 *       {@code seg-123456.json}、{@code k = -1} 给 {@code seg-00-1.json}。
 *       ⚠ 不能用 {@code String.format("%04d", k)}（负数会给 {@code -001}）；</li>
 *   <li>维度取值 {@code v.length}：JS 里「非数组也不是 null」的值给 {@code undefined}，
 *       Java 的 {@code JsonNode.size()} 给 0。语料里到不了这一支（重取支有
 *       {@code !Array.isArray(v) || !v.length} 守卫、断点支要求 {@code vectors} 是数组），
 *       只有「断点文件里 {@code vectors} 的元素是标量」才可能撞上。</li>
 * </ul>
 *
 * <p><b>与 Node 的一处实现差异</b>：Node 的两个函数都是 {@code async}，Java 退化成同步
 * （{@link VectorQaEmbeddingPort} 也是同步接口）。取消与进度事件的**次序**因此完全一致，
 * 而并发由调用方（V7b 的作业执行体）用线程去表达。
 */
public final class VectorQaEmbed {

    /** 分段大小。⚠ 只有 {@link #embedAll} 能被入参覆盖，{@link #embedQueries} 恒用它。 */
    public static final int SEGMENT_SIZE = 100;

    /** 断点文件名的补零位数。 */
    public static final int SEGMENT_NAME_WIDTH = 4;

    /** {@code segmentHash} 里 model 与 texts 之间的分隔符。 */
    public static final String HASH_MODEL_SEPARATOR = "\u0000";

    /** {@code segmentHash} 里各条文本之间的分隔符。 */
    public static final String HASH_TEXT_SEPARATOR = "\u0001";

    private final VectorQaStore store;

    public VectorQaEmbed(VectorQaStore store) {
        if (store == null) {
            throw new NullPointerException("store");
        }
        this.store = store;
    }

    /**
     * {@code embedAll} 的入参（对应 Node 的那个解构对象字面量）。
     *
     * @param texts        去重后的文本，顺序即 {@code vectors.f32} 的行号
     * @param partialDir   断点目录（不存在会被 {@code recursive} 建出来）
     * @param service      向量能力
     * @param segmentSize  {@code null} = 用 {@link #SEGMENT_SIZE}（JS 的默认参数只认 undefined）
     * @param onProgress   进度回调；{@code null} = 不发（对应 JS 的 {@code if (onProgress)}）
     * @param shouldCancel 取消探针；{@code null} = 永不取消（对应 JS 的 {@code typeof !== 'function'}）
     */
    public record Request(List<String> texts, Path partialDir, VectorQaEmbeddingPort service,
                          Integer segmentSize, Consumer<ObjectNode> onProgress,
                          BooleanSupplier shouldCancel) {

        public static Request of(List<String> texts, Path partialDir, VectorQaEmbeddingPort service) {
            return new Request(texts, partialDir, service, null, null, null);
        }
    }

    /**
     * {@code embedQueries} 的入参。
     *
     * @param expectedDim 任务向量维度，用 {@code JsonNode} 承接是因为 JS 那两道守卫要区分
     *                    {@code undefined} / {@code null} / {@code 0}（都假值，但报错文案里
     *                    插出来的字面量不同），而 {@code null} 在 Java 里表达不了这个三分
     */
    public record QueryRequest(List<String> texts, VectorQaEmbeddingPort service,
                               JsonNode expectedDim, BooleanSupplier shouldCancel) {

        public static QueryRequest of(List<String> texts, VectorQaEmbeddingPort service, double expectedDim) {
            return new QueryRequest(texts, service, Json.jsNumber(expectedDim), null);
        }
    }

    /**
     * 两个函数的共同产物形状 {@code {rows, meta}}。
     *
     * <p>{@code rows} 用 {@code List<JsonNode>} 而不是 {@code List<double[]>}：它是
     * <b>服务返回的那些数组对象本身</b>（Node 直接塞进 {@code rows}，一份都没拷），
     * 而且可能含 {@code null}（服务返回得比段长短时留下的洞）。
     */
    public record Result(List<JsonNode> rows, ObjectNode meta) {
    }

    // ── 纯函数 ──

    /**
     * {@code sha256(model + '\u0000' + texts.join('\u0001'))} 的十六进制串（恒 64 位小写）。
     *
     * <p>⚠ 见类注释：两个分隔符不同，于是 {@code ["a\u0001b"]} 与 {@code ["a","b"]} 同 hash。
     * 空 {@code texts} 给的是 {@code sha256(model + '\u0000')}，<b>不是</b> {@code sha256(model)}。
     *
     * <p><b>两处空值口径都照 JS 抄，不要「顺手兜成 undefined」</b>：
     * <ul>
     *   <li>{@code model} 为 {@code null} 时，JS 的 {@code model + '\u0000'} 把 {@code null}
     *       折成字面量 {@code "null"}——Java 的字符串拼接<b>同形</b>，所以这里<b>刻意不写</b>
     *       三元兜底（写了 {@code "undefined"} 反而是漂移）；</li>
     *   <li>{@code texts} 里有 {@code null} 时，{@code Array.prototype.join} 把
     *       {@code null} / {@code undefined} 元素折成<b>空串</b>（{@code ['a', null].join('|')}
     *       是 {@code "a|"}），<b>不是</b> {@code "null"} 也不是 {@code "undefined"}。</li>
     * </ul>
     * 生产路径上两者都到不了（{@code embedAll} 传的是
     * {@code JsonValues.jsString(status.model)} 与真实文本），所以由
     * {@code VectorQaEmbedTest} 的 Java-only 断言钉住。
     */
    public static String segmentHash(String model, List<String> texts) {
        StringBuilder joined = new StringBuilder();
        List<String> safe = texts == null ? List.of() : texts;
        for (int index = 0; index < safe.size(); index++) {
            if (index > 0) {
                joined.append(HASH_TEXT_SEPARATOR);
            }
            joined.append(safe.get(index) == null ? "" : safe.get(index));
        }
        return Json.sha256Hex(model + HASH_MODEL_SEPARATOR + joined);
    }

    /**
     * {@code path.join(partialDir, 'seg-' + String(k).padStart(4, '0') + '.json')}。
     *
     * <p>⚠ <b>刻意包内可见</b>：Node 侧 {@code segFile} 是模块私有函数（不在
     * {@code module.exports} 里），生成器靠 {@code __private} 副本才拍得到它。Java 用
     * 「不给 {@code public}」表达同一件事——E 段的 {@code embedExportSurface} 用例正是靠
     * 反射看修饰符来判定 {@code privateOnly: ['segFile']} 的。
     */
    static Path segFile(Path partialDir, long segmentIndex) {
        return partialDir.resolve(segName(segmentIndex));
    }

    /** {@code 'seg-' + String(k).padStart(4, '0') + '.json'}（只补不截，负数在负号前塞零）。 */
    static String segName(long segmentIndex) {
        String digits = Long.toString(segmentIndex);
        StringBuilder padded = new StringBuilder(digits);
        while (padded.length() < SEGMENT_NAME_WIDTH) {
            padded.insert(0, '0');
        }
        return "seg-" + padded + ".json";
    }

    // ── embedAll ──

    /**
     * 任务级向量化：分段 → 断点复用或重取 → 维度校验 → 缓存一致性抽检。
     *
     * @throws VectorQaException 未启用（400）/ 取消（409）/ 某段没返回向量（500）/
     *                           维度不一致（400）/ 抽检不一致（500，带 {@code consistency}）
     * @throws NullPointerException 服务返回的向量**少于**段长 ⇒ {@code rows} 里留下 {@code null}
     *                              ⇒ 维度那一句取 {@code size()} 时炸（= JS 的 {@code TypeError}）
     */
    public Result embedAll(Request request) {
        List<String> texts = request.texts() == null ? List.of() : request.texts();
        ObjectNode status = request.service().embeddingStatus();
        if (!JsonValues.truthy(status.get("enabled"))) {
            throw new VectorQaException(VectorQaException.CODE_EMBEDDING_DISABLED,
                    VectorQaException.MSG_EMBEDDING_DISABLED);
        }
        JsonNode modelNode = status.get("model");
        String model = JsonValues.jsString(modelNode);
        int segmentSize = request.segmentSize() == null ? SEGMENT_SIZE : request.segmentSize();
        BooleanSupplier shouldCancel = request.shouldCancel();

        List<List<String>> segments = new ArrayList<>();
        for (int start = 0; start < texts.size(); start += segmentSize) {
            segments.add(new ArrayList<>(texts.subList(start, Math.min(start + segmentSize, texts.size()))));
        }
        createDirectories(request.partialDir());

        List<JsonNode> rows = new ArrayList<>(Collections.nCopies(texts.size(), (JsonNode) null));
        List<Integer> hitRows = new ArrayList<>();
        double cacheHits = 0d;
        double fetched = 0d;
        int resumedSegments = 0;
        int done = 0;
        report(request.onProgress(), done, texts.size(), cacheHits, fetched, segments.size(), 0, resumedSegments);

        for (int k = 0; k < segments.size(); k++) {
            checkCancel(shouldCancel);
            List<String> seg = segments.get(k);
            String hash = segmentHash(model, seg);
            Path file = segFile(request.partialDir(), k);
            JsonNode saved = store.readJsonSafe(file);
            if (!resumeHit(saved, hash, modelNode, seg.size())) {
                ObjectNode stats = Json.obj();
                JsonNode vectors = request.service().embedTexts(seg, "read", stats);
                checkCancel(shouldCancel);
                if (hasBadVector(vectors)) {
                    throw new VectorQaException(VectorQaException.CODE_EMBED_FAILED,
                            "第 " + (k + 1) + " 段有文本未返回向量", VectorQaException.STATUS_SERVER);
                }
                ObjectNode payload = Json.obj();
                payload.put("hash", hash);
                payload.put("model", model);
                payload.set("texts", textArray(seg));
                payload.set("vectors", vectors);
                payload.set("hitIndexes", orEmptyArray(stats.get("hitIndexes")));
                Json.putNumber(payload, "cacheHits", truthyNumber(stats.get("cacheHits")));
                Json.putNumber(payload, "fetched", truthyNumber(stats.get("fetched")));
                payload.put("at", store.nowIso());
                store.writeJsonAtomic(file, payload);
                saved = payload;
            } else {
                resumedSegments++;
            }
            int base = k * segmentSize;
            JsonNode savedVectors = saved.get("vectors");
            for (int i = 0; i < savedVectors.size(); i++) {
                jsSet(rows, base + i, savedVectors.get(i));
            }
            JsonNode hitIndexes = saved.get("hitIndexes");
            if (JsonValues.isArray(hitIndexes)) {
                for (JsonNode item : hitIndexes) {
                    hitRows.add(base + (int) JsonValues.jsNumber(item));
                }
            }
            cacheHits += truthyNumber(saved.get("cacheHits"));
            fetched += truthyNumber(saved.get("fetched"));
            done += seg.size();
            report(request.onProgress(), done, texts.size(), cacheHits, fetched, segments.size(),
                    k + 1, resumedSegments);
        }

        Set<Double> dims = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            // row 为 null ⇒ NPE，对齐 JS 在 null 上取 .length 的 TypeError
            dims.add((double) row.size());
        }
        int actualDim = rows.isEmpty() ? 0 : rows.get(0).size();
        double configuredDim = JsonValues.jsNumber(status.get("dim"));
        if (dims.size() > 1 || (!rows.isEmpty() && actualDim != configuredDim)) {
            StringBuilder actual = new StringBuilder();
            for (Double dim : dims) {
                if (actual.length() > 0) {
                    actual.append('/');
                }
                actual.append(JsNumbers.toString(dim));
            }
            throw new VectorQaException(VectorQaException.CODE_DIM_MISMATCH,
                    "向量维度不一致：实际 " + actual + "，配置 " + JsNumbers.toString(configuredDim));
        }

        ObjectNode consistency = null;
        if (!hitRows.isEmpty()) {
            checkCancel(shouldCancel);
            int r = hitRows.get(0);
            String text = r >= 0 && r < texts.size() ? texts.get(r) : null;
            JsonNode vector = r >= 0 && r < rows.size() ? rows.get(r) : null;
            ObjectNode verified = request.service().verifyEmbeddingConsistency(text, vector);
            consistency = Json.obj();
            consistency.put("text", text);
            consistency.put("ok", JsonValues.truthy(verified.get("ok")));
            consistency.set("similarity", orNull(verified.get("similarity")));
            consistency.set("rounded", orNull(verified.get("rounded")));
            JsonNode reason = verified.get("reason");
            if (JsonValues.truthy(reason)) {
                consistency.set("reason", reason);
            } else {
                consistency.putNull("reason");
            }
            if (!JsonValues.truthy(verified.get("ok"))) {
                String suffix = JsonValues.truthy(reason) ? "，" + JsonValues.jsString(reason) : "";
                throw new VectorQaException(VectorQaException.CODE_CACHE_INCONSISTENT,
                        "缓存与当前模型不一致（抽检「" + (text == null ? "undefined" : text) + "」余弦 "
                                + JsNumbers.toString(JsonValues.jsNumber(verified.get("rounded"))) + suffix + "）",
                        VectorQaException.STATUS_SERVER).withConsistency(consistency);
            }
        }

        ObjectNode meta = Json.obj();
        meta.put("provider", JsonValues.jsString(status.get("provider")));
        meta.put("model", model);
        Json.putNumber(meta, "configuredDim", configuredDim);
        Json.putNumber(meta, "actualDim", actualDim);
        Json.putNumber(meta, "uniqueTexts", texts.size());
        Json.putNumber(meta, "cacheHits", cacheHits);
        Json.putNumber(meta, "fetched", fetched);
        Json.putNumber(meta, "segments", segments.size());
        Json.putNumber(meta, "resumedSegments", resumedSegments);
        if (consistency == null) {
            meta.putNull("consistency");
        } else {
            meta.set("consistency", consistency);
        }
        return new Result(rows, meta);
    }

    // ── embedQueries ──

    /**
     * 查询文本向量化（库外测试集）：同样走 {@code cache='read'}，返回与 {@code texts} 等长的向量。
     *
     * <p><b>不写任何文件</b>（没有断点续跑），也<b>不做</b>一致性抽检（查询向量不进库）。
     *
     * @throws VectorQaException 未启用（400）/ 配置维度与任务维度不一致（400）/ 取消（409）/
     *                           某条查询向量维度不对（400）
     */
    public Result embedQueries(QueryRequest request) {
        List<String> texts = request.texts() == null ? List.of() : request.texts();
        ObjectNode status = request.service().embeddingStatus();
        if (!JsonValues.truthy(status.get("enabled"))) {
            throw new VectorQaException(VectorQaException.CODE_EMBEDDING_DISABLED,
                    VectorQaException.MSG_EMBEDDING_DISABLED);
        }
        JsonNode expected = request.expectedDim();
        // ⚠ 刻意不做「缺键兜 0」：JS 的 status.dim 缺失时模板里插出来的是 NaN，
        //   而 NaN !== expectedDim 为真 ⇒ 守卫照样抛（与 Node 同形）
        double configuredDim = JsonValues.jsNumber(status.get("dim"));
        boolean dimsEqual = expected != null && expected.isNumber() && configuredDim == expected.doubleValue();
        if (JsonValues.truthy(status.get("model")) && JsonValues.truthy(expected) && !dimsEqual) {
            throw new VectorQaException(VectorQaException.CODE_DIM_MISMATCH,
                    "当前配置维度 " + JsNumbers.toString(configuredDim) + " 与任务向量维度 "
                            + JsonValues.jsString(expected) + " 不一致");
        }
        List<JsonNode> rows = new ArrayList<>();
        double cacheHits = 0d;
        double fetched = 0d;
        for (int start = 0; start < texts.size(); start += SEGMENT_SIZE) {
            if (request.shouldCancel() != null && request.shouldCancel().getAsBoolean()) {
                throw new VectorQaException(VectorQaException.CODE_CANCELLED,
                        VectorQaException.MSG_CANCELLED, VectorQaException.STATUS_CONFLICT);
            }
            ObjectNode stats = Json.obj();
            List<String> seg = new ArrayList<>(
                    texts.subList(start, Math.min(start + SEGMENT_SIZE, texts.size())));
            JsonNode vectors = request.service().embedTexts(seg, "read", stats);
            if (JsonValues.isArray(vectors)) {
                vectors.forEach(rows::add);
            } else {
                throw new NullPointerException("vectors.forEach is not a function");
            }
            cacheHits += truthyNumber(stats.get("cacheHits"));
            fetched += truthyNumber(stats.get("fetched"));
        }
        for (JsonNode row : rows) {
            boolean matches = JsonValues.isArray(row) && expected != null && expected.isNumber()
                    && row.size() == (int) expected.doubleValue();
            if (!matches) {
                throw new VectorQaException(VectorQaException.CODE_DIM_MISMATCH,
                        "查询向量维度与任务向量维度 " + JsonValues.jsString(expected) + " 不一致");
            }
        }
        ObjectNode meta = Json.obj();
        meta.put("model", JsonValues.jsString(status.get("model")));
        meta.put("provider", JsonValues.jsString(status.get("provider")));
        Json.putNumber(meta, "cacheHits", cacheHits);
        Json.putNumber(meta, "fetched", fetched);
        return new Result(rows, meta);
    }

    // ── 私有口径 ──

    /** {@code if (cancelled()) throw new VectorQaError('VECTOR_QA_CANCELLED', '已取消', 409)}。 */
    private static void checkCancel(BooleanSupplier shouldCancel) {
        if (shouldCancel != null && shouldCancel.getAsBoolean()) {
            throw new VectorQaException(VectorQaException.CODE_CANCELLED,
                    VectorQaException.MSG_CANCELLED, VectorQaException.STATUS_CONFLICT);
        }
    }

    /** {@code if (onProgress) onProgress({…})}：键序 {@code done/total/cacheHits/fetched/segments/segmentsDone/resumedSegments}。 */
    private static void report(Consumer<ObjectNode> onProgress, int done, int total, double cacheHits,
                               double fetched, int segments, int segmentsDone, int resumedSegments) {
        if (onProgress == null) {
            return;
        }
        ObjectNode event = Json.obj();
        Json.putNumber(event, "done", done);
        Json.putNumber(event, "total", total);
        Json.putNumber(event, "cacheHits", cacheHits);
        Json.putNumber(event, "fetched", fetched);
        Json.putNumber(event, "segments", segments);
        Json.putNumber(event, "segmentsDone", segmentsDone);
        Json.putNumber(event, "resumedSegments", resumedSegments);
        onProgress.accept(event);
    }

    /** 断点命中的**五项连乘**判据。 */
    private static boolean resumeHit(JsonNode saved, String hash, JsonNode modelNode, int segLength) {
        if (!JsonValues.truthy(saved)) {
            return false;
        }
        JsonNode savedHash = saved.get("hash");
        if (savedHash == null || !savedHash.isTextual() || !savedHash.textValue().equals(hash)) {
            return false;
        }
        if (!sameNode(saved.get("model"), modelNode)) {
            return false;
        }
        JsonNode savedVectors = saved.get("vectors");
        return JsonValues.isArray(savedVectors) && savedVectors.size() == segLength;
    }

    /** {@code vectors.some((v) => !Array.isArray(v) || !v.length)}。 */
    private static boolean hasBadVector(JsonNode vectors) {
        if (!JsonValues.isArray(vectors)) {
            throw new NullPointerException("vectors.some is not a function");
        }
        for (JsonNode vector : vectors) {
            if (!JsonValues.isArray(vector) || vector.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** JS 数组的下标赋值：越界时先用 {@code null} 补齐（于是数组会被**撑长**）。 */
    private static void jsSet(List<JsonNode> rows, int index, JsonNode value) {
        while (rows.size() <= index) {
            rows.add(null);
        }
        rows.set(index, value);
    }

    private static ArrayNode textArray(List<String> texts) {
        ArrayNode array = Json.arr();
        texts.forEach(array::add);
        return array;
    }

    /** {@code x || []}。⚠ 空数组在 JS 里是**真值**，所以 {@code [] || []} 给的是原来那个 {@code []}。 */
    private static JsonNode orEmptyArray(JsonNode value) {
        return JsonValues.truthy(value) ? value : Json.arr();
    }

    /** {@code x || 0}。 */
    private static double truthyNumber(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsNumber(value) : 0d;
    }

    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isMissingNode() ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : value;
    }

    /** {@code ===} 的节点版：{@code null} 与 {@code MissingNode} 视为同一个「不存在」。 */
    private static boolean sameNode(JsonNode left, JsonNode right) {
        boolean leftAbsent = left == null || left.isMissingNode();
        boolean rightAbsent = right == null || right.isMissingNode();
        if (leftAbsent || rightAbsent) {
            return leftAbsent && rightAbsent;
        }
        return left.equals(right);
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException | RuntimeException error) {
            throw new UncheckedIOException(new IOException(String.valueOf(error.getMessage()), error));
        }
    }
}
