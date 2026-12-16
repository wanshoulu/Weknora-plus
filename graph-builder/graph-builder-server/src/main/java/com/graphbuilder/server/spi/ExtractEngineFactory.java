package com.graphbuilder.server.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.extract.GraphExtractor;

import java.util.List;

/**
 * {@code POST /api/org-graph/extract} 的抽取引擎接缝（批次 3D-3）。
 *
 * <p>路由本体只负责编排：入参校验 → ID 直连 / 路径前缀两条零模型通道 → 分块 →
 * 断点缓存与进度回调 → 全失败 502 → {@code pruneExtractCache}。真正「怎么调模型」
 * 收在这个接口后面，默认实现见
 * {@link com.graphbuilder.server.adapter.GraphExtractorEngineFactory}。
 *
 * <h2>为什么需要这个接缝</h2>
 * {@link GraphExtractor} 是 {@code final} 的（30 个方法里 23 个是纯函数、7 个出网，
 * 全部由 {@code graphextractor-golden.json} 的 381 例逐字钉住），<b>无法子类化</b>。
 * 而路由面的对拍语料（{@code extract-routes-golden.json} 的 F 段 96 例）必须在
 * 「整个 GraphExtractor」这一层打桩——Node 侧生成器就是把
 * {@code tools/graph-extractor.js} 在 {@code require.cache} 里整体换掉的，
 * 桩记录的是<b>构造入参 + docs + opts + hook 触发序 + 返回值</b>。
 * 若只在 {@code _callLLM} 那一层打桩，路由面的用例就会被内核的行为污染，
 * 两批语料的边界也就糊了。
 *
 * <p>宿主若要接自己的建图服务（例如平台侧已有统一的抽取网关），
 * 声明同类型 Bean 即整体替换（与 {@code DocumentTextExtractor} / {@code SshTunnelTransport}
 * 同一个套路）。
 */
public interface ExtractEngineFactory {

    /**
     * @param options Node 侧 {@code new GraphExtractor(options)} 的那份入参，键序恒为
     *                {@code llmRoute, entityTypes, relationTypes, rootTitle}
     */
    ExtractEngine create(JsonNode options);

    /** {@code extractor.extractFromDocsResumable(docs, opts)} 的单方法视图。 */
    @FunctionalInterface
    interface ExtractEngine {

        /**
         * @param docs    分块产物，每块 {@code {id, title, content}}（键序即契约）
         * @param options {@code gleaning} / {@code concurrency} / {@code completed} /
         *                {@code gleaned} 三个 hook；⚠ {@code gleaning} 与 {@code concurrency}
         *                保留成 {@link JsonNode}，因为 Node 的判据是<b>严格比较</b>
         *                （{@code opts.gleaning !== false}）与<b>假值回落</b>
         *                （{@code Number(opts.concurrency) || 3}）
         * @return {@code {entities, relations, resumed, failedDocs, stats}}（键序即契约）
         */
        ObjectNode extractFromDocsResumable(List<JsonNode> docs, GraphExtractor.ResumableOptions options);
    }
}
