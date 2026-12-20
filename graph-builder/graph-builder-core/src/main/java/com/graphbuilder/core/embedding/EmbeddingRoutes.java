package com.graphbuilder.core.embedding;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 语义向量化路由表与端点推导。移植自 {@code config/api-keys.js} 的 embedding 部分
 * 与 {@code embedding-service.js} 的 {@code embeddingRoute() / postJSON()} 端点拼装。
 *
 * <p>路由优先级（{@link #resolve}）：
 * {@code INTENT_EMBEDDING_ROUTE 显式指定 > 外部通道钩子 > 默认 siliconflow-embedding}。
 *
 * <p>{@code resolve} 的第二个参数是一个可空钩子：留给「由别人实现的向量化通道」
 * （离线 / 私有化部署的对接团队注册一个 {@link EmbeddingRoute} Bean 即可，装配层用
 * {@code ObjectProvider} 收口，多个时按 {@code @Order} 取最小）注入伪路由；
 * 缺席时按内置行为落到 {@code siliconflow-embedding}。原内网 ccbNewClient 信封的
 * {@code offline-embedding} 路由已随离线模块整体删除。
 */
public final class EmbeddingRoutes {

    public static final String TEXT_EMBEDDING_V4 = "text-embedding-v4";
    public static final String QWEN_EMBEDDING = "qwen3.7-text-embedding";
    public static final String QWEN_EMBEDDING_FLASH = "qwen3.7-text-embedding-flash";
    public static final String SILICONFLOW = "siliconflow-embedding";

    /** {@code SILICONFLOW_EMBEDDING_MODEL} 的缺省值。 */
    public static final String DEFAULT_SILICONFLOW_MODEL = "Qwen/Qwen3-Embedding-4B";

    /** {@code QWEN_EMBEDDING_ENDPOINT} 的缺省值（私有 MaaS）。 */
    public static final String DEFAULT_QWEN_ENDPOINT =
            "https://ws-ylarwhawonif5ihr.cn-beijing.maas.aliyuncs.com"
                    + "/api/v1/services/embeddings/text-embedding/text-embedding";

    public static final String DEFAULT_QWEN_MODEL = "qwen3.7-text-embedding";
    public static final String DEFAULT_QWEN_API_STYLE = "texts";
    public static final String SILICONFLOW_HOST = "https://api.siliconflow.cn";
    public static final String DASHSCOPE_HOST = "dashscope.aliyuncs.com";
    public static final String COMPATIBLE_EMBEDDINGS_PATH = "/compatible-mode/v1/embeddings";

    private static final String QWEN_FALLBACK_HOST = "https://ws-ylarwhawonif5ihr.cn-beijing.maas.aliyuncs.com";
    private static final String QWEN_FALLBACK_PATH = "/api/v1/services/embeddings/text-embedding/text-embedding";

    /**
     * 只有 qwen3-embedding 系列才下发 {@code dimensions}：固定维度的模型（如 {@code BAAI/bge-m3}）
     * 传 dimensions 会被 SiliconFlow 拒 400 {@code code 20015}。
     */
    private static final Pattern QWEN3_EMBEDDING = Pattern.compile("qwen3-embedding", Pattern.CASE_INSENSITIVE);

    private static final Pattern SCHEME_PREFIX = Pattern.compile("^https?://");

    private EmbeddingRoutes() {
    }

    /**
     * 构建 embedding 路由表。
     *
     * <p>键序即 Node 侧 {@code API_ROUTES} 里这四条的出现顺序（chat 路由不在本表内，
     * 它们由 {@code core/llm} 侧的 {@code LlmRoute} 承担）。
     */
    public static Map<String, EmbeddingRoute> routes(Map<String, String> env) {
        Map<String, String> environment = env == null ? Map.of() : env;
        Map<String, EmbeddingRoute> table = new LinkedHashMap<>();
        String qwenKey = environment.get("QWEN_KEY");
        table.put(TEXT_EMBEDDING_V4, new EmbeddingRoute(TEXT_EMBEDDING_V4, DASHSCOPE_HOST,
                COMPATIBLE_EMBEDDINGS_PATH, "qwen3.7-text-embedding-flash", qwenKey, "qwen",
                1024d, null, 10d, null));

        String[] endpoint = splitEmbeddingEndpoint(orDefault(environment.get("QWEN_EMBEDDING_ENDPOINT"),
                DEFAULT_QWEN_ENDPOINT));
        String qwenModel = orDefault(environment.get("QWEN_EMBEDDING_MODEL"), DEFAULT_QWEN_MODEL);
        String apiStyle = orDefault(environment.get("QWEN_EMBEDDING_API_STYLE"), DEFAULT_QWEN_API_STYLE);
        String qwenEmbeddingKey = orDefault(environment.get("QWEN_EMBEDDING_API_KEY"), qwenKey);
        double qwenDim = parseDimension(environment.get("QWEN_EMBEDDING_DIM"), 1024d);
        Double qwenDimensions = QWEN3_EMBEDDING.matcher(qwenModel).find() ? qwenDim : null;
        table.put(QWEN_EMBEDDING, new EmbeddingRoute(QWEN_EMBEDDING, endpoint[0], endpoint[1], qwenModel,
                qwenEmbeddingKey, "qwen", qwenDim, apiStyle, 10d, qwenDimensions));

        table.put(QWEN_EMBEDDING_FLASH, new EmbeddingRoute(QWEN_EMBEDDING_FLASH, DASHSCOPE_HOST,
                COMPATIBLE_EMBEDDINGS_PATH, "qwen3.7-text-embedding-flash", qwenKey, "qwen",
                1024d, null, 10d, null));

        String siliconflowModel = orDefault(environment.get("SILICONFLOW_EMBEDDING_MODEL"),
                DEFAULT_SILICONFLOW_MODEL);
        Double dimensions = QWEN3_EMBEDDING.matcher(siliconflowModel).find() ? 1024d : null;
        String siliconflowKey = orDefault(environment.get("SILICONFLOW_KEY"), qwenKey);
        table.put(SILICONFLOW, new EmbeddingRoute(SILICONFLOW, SILICONFLOW_HOST, "/v1/embeddings",
                siliconflowModel, siliconflowKey, "siliconflow", 1024d, null, 10d, dimensions));
        return table;
    }

    /** {@code embeddingRoute()}：显式路由 &gt; 外部通道钩子 &gt; SiliconFlow。 */
    public static EmbeddingRoute resolve(Map<String, String> env, EmbeddingRoute hookRoute) {
        Map<String, String> environment = env == null ? Map.of() : env;
        Map<String, EmbeddingRoute> table = routes(environment);
        String wanted = environment.get("INTENT_EMBEDDING_ROUTE");
        if (wanted != null && !wanted.isEmpty() && table.containsKey(wanted)) {
            return table.get(wanted);
        }
        if (hookRoute != null) {
            return hookRoute;
        }
        return table.get(SILICONFLOW);
    }

    /**
     * {@code splitEmbeddingEndpoint(raw)}：把完整 URL 拆成 {@code {host: origin, path: pathname + search}}。
     *
     * <p>解析失败时回落私有 MaaS 默认端点（Node 的 catch 分支）——配置写错不该让整个
     * 向量化链路起不来，回落到的默认值至少是可诊断的。
     *
     * @return 长度为 2 的数组 {@code [host, path]}
     */
    public static String[] splitEmbeddingEndpoint(String raw) {
        try {
            URI uri = URI.create(raw == null ? "" : raw.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                throw new IllegalArgumentException("缺少 scheme 或 host");
            }
            String lowerScheme = scheme.toLowerCase();
            int port = uri.getPort();
            String origin = lowerScheme + "://" + host.toLowerCase()
                    + (port > 0 && !isDefaultPort(lowerScheme, port) ? ":" + port : "");
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            String query = uri.getRawQuery();
            return new String[]{origin, query == null || query.isEmpty() ? path : path + "?" + query};
        } catch (RuntimeException failure) {
            return new String[]{QWEN_FALLBACK_HOST, QWEN_FALLBACK_PATH};
        }
    }

    /**
     * 推导一次向量化请求的完整 URL。
     *
     * <p>Node 的 {@code postJSON} 交给 {@code http.request} 的是拆开的
     * {@code {hostname, port, path}}，判 https 的规则也带一条历史特例：
     * <pre>
     *   isHttps = /^https:/.test(host) || (!/^http:/.test(host) &amp;&amp; path.startsWith('/compatible-mode'))
     * </pre>
     * 第二条是为了 {@code dashscope.aliyuncs.com} 这种「host 里不写协议、但走 compatible-mode」的
     * 路由——直接照抄，否则该路由会被降级成 http 明文。
     *
     * <p>{@code host} 带协议前缀时按完整 URL 解析出 hostname / port / basePath；
     * 不带前缀时 hostname 就是 host 本身、basePath 为空。端口一律显式写出，
     * 便于对拍时两侧字符串完全一致。
     */
    public static String endpointUrl(EmbeddingRoute route) {
        String host = route.host() == null ? "" : route.host();
        String path = route.path() == null ? "" : route.path();
        boolean hasScheme = SCHEME_PREFIX.matcher(host).find();
        boolean https = host.startsWith("https:") || (!host.startsWith("http:") && path.startsWith("/compatible-mode"));
        String hostname = SCHEME_PREFIX.matcher(host).replaceFirst("");
        int port = https ? 443 : 80;
        String basePath = "";
        if (hasScheme) {
            URI uri = URI.create(host);
            if (uri.getHost() != null) {
                hostname = uri.getHost();
            }
            if (uri.getPort() > 0) {
                port = uri.getPort();
            } else {
                port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            }
            String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
            basePath = rawPath.endsWith("/") ? rawPath.substring(0, rawPath.length() - 1) : rawPath;
        }
        return (https ? "https://" : "http://") + hostname + ":" + port + basePath + path;
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /**
     * 解析 {@code QWEN_EMBEDDING_DIM}：本地固定维度模型（如 bge-small-zh 为 512 维）
     * 需要显式告诉 graph-builder 实际维度，否则 {@code embeddingStatus.dim} 会按 1024
     * 建 Neo4j 向量索引，与实际返回向量不一致。非法/缺失值回落到 1024。
     */
    static double parseDimension(String raw, double fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            if (value > 0 && !Double.isNaN(value) && !Double.isInfinite(value)) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // fall through to default
        }
        return fallback;
    }
}
