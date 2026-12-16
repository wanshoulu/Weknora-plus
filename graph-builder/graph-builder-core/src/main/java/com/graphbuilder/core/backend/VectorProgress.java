package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 向量库写入进度回调，对应 Node 侧 {@code args.onProgress(done, total, batches, extra)}。
 *
 * <p>第四个参数 {@code extra} 只在「批大小被下调」时出现：Milvus 的 upsert 遇到 408
 * 会把批大小减半重试，并透 {@code {downshift:<新批大小>}} 让前端知道进度为什么变慢了
 * （{@code tools/vector-store/milvus-store.js} 的 upsert 循环）。正常推进时为 null。
 */
@FunctionalInterface
public interface VectorProgress {

    void onProgress(double done, double total, double batches, JsonNode extra);

    /** 便于「只关心 done/total」的调用方，例如 embedding 进度事件。 */
    default void onProgress(double done, double total, double batches) {
        onProgress(done, total, batches, null);
    }
}
