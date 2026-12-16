package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * {@link VectorQaEmbed} 需要的**三个**向量能力。移植自 {@code embed.js} 里
 * {@code service} 入参的隐式契约（批次 V5）。
 *
 * <p>Node 侧 {@code embedAll({service})} / {@code embedQueries({service})} 只要求 {@code service}
 * 上有这三个方法，既不是类也不注册在任何地方——是一份**结构性**接口。Java 侧把它显式化，
 * 理由有两条：
 * <ol>
 *   <li>{@code core/embedding/EmbeddingService} 是 {@code final} 类且构造器要
 *       {@code cachePath} / {@code env} / {@code EmbeddingClient} / {@code EmbeddingRoute}
 *       四件东西，对拍时**没法**注入一个「按脚本返回向量」的假服务；</li>
 *   <li>E 段 golden 钉的恰恰是「发了几次请求、每次带了什么、{@code stats} 回填了什么」这类
 *       **调用形状**，只有假服务能观测到。</li>
 * </ol>
 *
 * <p>生产侧的实现是 {@link VectorQaEmbeddingAdapter}（薄薄一层委托，不改
 * {@code EmbeddingService} 一个字，见 {@code docs/05} §4.1「只做接口对齐」）。
 *
 * <p><b>三个方法的签名逐一对上 Node</b>：
 * <ul>
 *   <li>{@code embeddingStatus()} → {@code {enabled, model, dim, cached, provider}}
 *       （键序也是契约，见 {@code EmbeddingService#embeddingStatus()}）；</li>
 *   <li>{@code embedTexts(texts, {cache:'read', stats})} → 与输入等长的向量数组，
 *       并把 {@code {cacheHits, fetched, hitIndexes}} **回填进 {@code stats}**
 *       （Node 是 {@code Object.assign(options.stats, …)}，Java 是往出参 {@code ObjectNode} 里塞）；</li>
 *   <li>{@code verifyEmbeddingConsistency(text, vector)} → {@code {ok, reason?, text?, similarity, rounded, dim?}}
 *       （四条出口的键集各不相同）。</li>
 * </ul>
 */
public interface VectorQaEmbeddingPort {

    /** {@code service.embeddingStatus()}：是否可用 + 模型 + 维度 + 缓存条数 + provider。 */
    ObjectNode embeddingStatus();

    /**
     * {@code service.embedTexts(seg, { cache: 'read', stats })}。
     *
     * @param texts  这一段的文本（**已按段切好**，实现侧不要再分段）
     * @param cache  缓存模式；vector-qa 恒传 {@code "read"}（命中共享缓存直接用，
     *               新向量只落任务目录 ⇒ 删任务即彻底删除，方案 §5.3）
     * @param stats  出参：实现往里回填 {@code cacheHits} / {@code fetched} / {@code hitIndexes}
     *               三个键；传 {@code null} 表示调用方不关心（Node 侧是 {@code const stats = {}}，
     *               恒非 null）
     * @return 与 {@code texts} 对齐的向量数组
     */
    ArrayNode embedTexts(java.util.List<String> texts, String cache, ObjectNode stats);

    /**
     * {@code service.verifyEmbeddingConsistency(texts[r], rows[r])}：任取一条文本单独重算一次，
     * 与库内（即将写入）向量比余弦。<b>不读不写缓存</b>，所以每次调用都会多发一个请求。
     *
     * @param text           被抽检的原文；越界时是 {@code null}（对应 JS 的 {@code undefined}）
     * @param expectedVector 库内向量；同上
     */
    ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector);
}
