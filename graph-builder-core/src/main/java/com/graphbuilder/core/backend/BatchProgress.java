package com.graphbuilder.core.backend;

/**
 * 批量写入/删除的位置参数进度回调，对应 Node 侧 {@code options.onProgress(done, total, batches)}。
 *
 * <p>与 {@link VectorProgress} 同形但少了第四个 {@code extra}：HugeGraph 的批量写入没有
 * 「批大小被下调」这种事（批大小在入口就被 {@code maxBatch} 夹死），
 * 而 Milvus 的 upsert 会在 408 时减半并透 {@code {downshift:n}}。两个接口刻意不合并，
 * 否则 HugeGraph 侧要多传一个恒 null 的参数。
 *
 * <p>三个数字都按 JS 的 {@code number} 语义用 {@code double}：{@code done/total} 是行数，
 * {@code batches} 是已完成的批次数（从 1 开始）。
 */
@FunctionalInterface
public interface BatchProgress {

    void onProgress(double done, double total, double batches);

    BatchProgress NOOP = (done, total, batches) -> {
    };

    static BatchProgress orNoop(BatchProgress progress) {
        return progress == null ? NOOP : progress;
    }
}
