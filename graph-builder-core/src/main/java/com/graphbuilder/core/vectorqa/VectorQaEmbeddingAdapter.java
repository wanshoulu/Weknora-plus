package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.embedding.EmbeddingService;

import java.util.List;

/**
 * {@link VectorQaEmbeddingPort} 的生产实现：把三个调用**原样转交**给既有的
 * {@link EmbeddingService}（{@code tools/embedding-service.js} 的移植，批次 2C-2a）。
 *
 * <p>这一层刻意薄到「一行一个委托」：路由选择、磁盘缓存、批量与并发上限 2、进度事件、
 * 单次重试**全在 {@code EmbeddingService} 里**，vector-qa 一个字都不重写
 * （{@code docs/05} §4.1：「{@code embed.js} 的三个调用签名已逐一对上 ⇒ 只写适配层，不动内核」）。
 *
 * <p>唯一的实质映射是 {@code options} 的形状：Node 传的是对象字面量
 * {@code { cache: 'read', stats }}（**没有** {@code progress} 键），Java 是
 * {@link EmbeddingService.Options} 这个 record ⇒ {@code progress} 位置填 {@code null}。
 * {@code stats} 在两侧都是**出参**（Node 是 {@code Object.assign}，Java 是往 ObjectNode 里塞）。
 */
public final class VectorQaEmbeddingAdapter implements VectorQaEmbeddingPort {

    private final EmbeddingService service;

    public VectorQaEmbeddingAdapter(EmbeddingService service) {
        if (service == null) {
            throw new NullPointerException("service");
        }
        this.service = service;
    }

    public EmbeddingService delegate() {
        return service;
    }

    @Override
    public ObjectNode embeddingStatus() {
        return service.embeddingStatus();
    }

    @Override
    public ArrayNode embedTexts(List<String> texts, String cache, ObjectNode stats) {
        return service.embedTexts(texts, new EmbeddingService.Options(cache, null, stats));
    }

    @Override
    public ObjectNode verifyEmbeddingConsistency(String text, JsonNode expectedVector) {
        return service.verifyEmbeddingConsistency(text, expectedVector);
    }
}
