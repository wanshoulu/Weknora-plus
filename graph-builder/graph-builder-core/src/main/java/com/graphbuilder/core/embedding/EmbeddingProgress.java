package com.graphbuilder.core.embedding;

/**
 * 向量化进度回调，对应 {@code embedTexts(texts, {onProgress})}。
 *
 * <p>{@code total} 是<b>需要请求的条数</b>而不是输入条数——缓存命中的部分零请求，
 * 因此进度条从 0/N 起跳时 N 可能远小于素材总数，这是刻意行为（Node 侧同一处注释：
 * 「缓存命中部分零请求；total = 需请求条数」）。
 */
@FunctionalInterface
public interface EmbeddingProgress {

    void onProgress(double done, double total);
}
