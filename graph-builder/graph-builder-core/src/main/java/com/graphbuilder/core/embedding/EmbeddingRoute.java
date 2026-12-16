package com.graphbuilder.core.embedding;

/**
 * 语义向量化路由，对应 {@code config/api-keys.js} 里 {@code API_ROUTES} 的 embedding 条目。
 *
 * <p>{@code apiKey} 非空且 trim 后非空是「有没有向量模型」的唯一判据
 * （{@code embedding-service.js} 的 {@code embedTexts / embedFresh} 都先查它），
 * 缺失时抛 {@code 未配置语义向量模型（QWEN_KEY）}。
 *
 * @param key        路由 id，即 {@code INTENT_EMBEDDING_ROUTE} 认的键
 * @param host       主机名或完整 origin（两种形态都合法，见 {@link EmbeddingRoutes#endpointUrl}）
 * @param path       请求路径（含 query）
 * @param model      模型名
 * @param apiKey     {@code route.getKey()} 的求值结果
 * @param provider   {@code qwen} / {@code siliconflow}；外部通道接管时用 {@code gateway}
 * @param dim        向量维度（{@code embeddingStatus} 透出，缺省 1024）
 * @param apiStyle   {@code texts} = 百炼原生方言（{@code input.texts} 包装 + {@code output.embeddings}
 *                   + {@code text_index}）；其余 = OpenAI/DashScope compatible-mode（{@code input} 裸数组 + {@code data[].index}）
 * @param batchSize  单次请求的文本条数，缺省 10
 * @param dimensions 需要显式下发维度时才非 null：固定维度的模型（如 {@code BAAI/bge-m3}）传 dimensions
 *                   会被 SiliconFlow 拒 400（{@code code 20015}），所以只有 qwen3-embedding 系列才带
 */
public record EmbeddingRoute(String key, String host, String path, String model, String apiKey,
                             String provider, double dim, String apiStyle, double batchSize,
                             Double dimensions) {

    /** {@code !!(route.getKey() && route.getKey().trim())}。 */
    public boolean available() {
        return apiKey != null && !apiKey.trim().isEmpty();
    }

    /** {@code route.apiStyle === 'texts'}。 */
    public boolean textsStyle() {
        return "texts".equals(apiStyle);
    }
}
