package com.graphbuilder.core.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vector.VectorStoreGolden;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.embedding.EmbeddingGolden.assertSectionSize;
import static com.graphbuilder.core.embedding.EmbeddingGolden.baseEnv;
import static com.graphbuilder.core.embedding.EmbeddingGolden.captureCase;
import static com.graphbuilder.core.embedding.EmbeddingGolden.env;
import static com.graphbuilder.core.embedding.EmbeddingGolden.okHandler;
import static com.graphbuilder.core.embedding.EmbeddingGolden.routeEnv;
import static com.graphbuilder.core.vector.VectorStoreGolden.repeat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * embedding 纯函数与路由推导的对拍（{@code parity/dump-vectorstore.js} 的 H 段）。
 *
 * <p>这一段全部是「不碰网络的确定性产物」：缓存键、LRU 截断、两种方言的响应解析、请求体构造、
 * 路由表与端点 URL 推导。其中 {@code endpoint:*} 八例观测的是 Node 真正交给
 * {@code http.request} 的 {@code {url, method, headers, body}}——这是<b>唯一</b>能证明
 * Java 侧算出的请求与 Node 逐字节相同的地方（含显式写出的端口与 UTF-8 字节数版
 * {@code Content-Length}），因此哪怕路由表看着一模一样也必须比对。
 */
@DisplayName("embedding 纯函数：缓存键 / LRU / parseVectors / buildBody / 路由与端点")
class EmbeddingRoutesTest {

    private static final String SECTION = "embeddingPure";

    /**
     * {@code limits:invalid:*} 六例断言的 {@code warnings} 是 {@code console.warn} 捕获到的
     * <b>整行日志</b>（{@code <ISO> WARN  [embedding] … {"value":…,"fallback":…}}），
     * 行首时间戳来自生成器钉住的 {@code Date}，所以这里同样把 {@code AppLog} 的时钟钉住。
     */
    @BeforeAll
    static void pinLogClock() {
        VectorStoreGolden.pinLogClock();
    }

    private static Map<String, EmbeddingRoute> table() {
        return EmbeddingRoutes.routes(baseEnv());
    }

    private static EmbeddingRoute route(String key) {
        return table().get(key);
    }

    /** 不需要真实缓存文件的场景（只读 status / limits）用这个。 */
    private static EmbeddingService detachedService(Map<String, String> env) {
        return EmbeddingGolden.service(null, env, new FakeTransport(EmbeddingGolden.okHandler()));
    }

    // ── 缓存键 ──

    @AfterAll
    static void allCasesCovered() {
        VectorStoreGolden.assertSectionCovered(SECTION);
        VectorStoreGolden.releaseLogClock();
    }

    @Test
    @DisplayName("cacheKey：sha256(model + NUL + text)，分隔符避免 model 与 text 拼接歧义")
    void cacheKey() {
        Map<String, String[]> cases = new LinkedHashMap<>();
        cases.put("basic", new String[]{"Qwen/Qwen3-Embedding-4B", "hello"});
        cases.put("unicode", new String[]{"qwen3.7-text-embedding", "汉字 · emoji 🎉"});
        cases.put("emptyText", new String[]{"m", ""});
        cases.put("separatorCollision", new String[]{"a", "b\u0000c"});
        cases.put("longText", new String[]{"m", repeat("x", 300)});
        assertThat(cases).hasSize(5);
        cases.forEach((name, input) -> captureCase(SECTION, "cacheKey:" + name, () -> {
            ObjectNode result = Json.obj();
            result.put("value", EmbeddingService.cacheKey(input[0], input[1]));
            return result.get("value");
        }));
    }

    // ── LRU 截断 ──

    @Test
    @DisplayName("latestEntries：只保留尾部最新的 limit 条，limit 非有限或非正数时全丢")
    void latestEntries() {
        ObjectNode entries = (ObjectNode) Json.read(
                "{\"k1\":[1],\"k2\":[2],\"k3\":[3],\"k4\":[4],\"k5\":[5]}");
        Map<String, Double> limits = new LinkedHashMap<>();
        limits.put("0", 0d);
        limits.put("-1", -1d);
        limits.put("1", 1d);
        limits.put("2", 2d);
        limits.put("5", 5d);
        limits.put("100", 100d);
        limits.put("2.7", 2.7d);
        limits.put("NaN", Double.NaN);
        limits.put("Infinity", Double.POSITIVE_INFINITY);
        assertThat(limits).hasSize(9);
        limits.forEach((name, limit) -> captureCase(SECTION, "latestEntries:" + name,
                () -> EmbeddingService.latestEntries(entries.deepCopy(), limit)));
        captureCase(SECTION, "latestEntries:empty",
                () -> EmbeddingService.latestEntries(Json.obj(), 3));
    }

    // ── parseVectors 两种方言 ──

    @Test
    @DisplayName("parseVectors（texts 方言）：text_index 优先于 index，乱序重排，四类无效索引")
    void parseVectorsTexts() {
        EmbeddingRoute texts = route(EmbeddingRoutes.QWEN_EMBEDDING);
        Map<String, String[]> cases = new LinkedHashMap<>();
        cases.put("shuffled", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":1,\"embedding\":[0.2]},{\"text_index\":0,\"embedding\":[0.1]}]}}", "2"});
        cases.put("indexAlias", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"index\":1,\"embedding\":[0.2]},{\"index\":0,\"embedding\":[0.1]}]}}", "2"});
        cases.put("textIndexWins", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"index\":1,\"embedding\":[0.9]}]}}", "1"});
        cases.put("textIndexNull", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":null,\"index\":0,\"embedding\":[0.9]}]}}", "1"});
        cases.put("alreadyOrdered", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"embedding\":[1]},{\"text_index\":1,\"embedding\":[2]}]}}", "2"});
        cases.put("countMismatch", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"embedding\":[1]}]}}", "2"});
        cases.put("notArray", new String[]{"{\"output\":{\"embeddings\":{\"a\":1}}}", "1"});
        cases.put("missing", new String[]{"{}", "1"});
        cases.put("emptyVector", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"embedding\":[]}]}}", "1"});
        cases.put("noEmbedding", new String[]{"{\"output\":{\"embeddings\":[{\"text_index\":0}]}}", "1"});
        cases.put("indexOutOfRange", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":5,\"embedding\":[1]}]}}", "1"});
        cases.put("indexNegative", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":-1,\"embedding\":[1]}]}}", "1"});
        cases.put("indexFloat", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0.5,\"embedding\":[1]}]}}", "1"});
        cases.put("indexMissing", new String[]{"{\"output\":{\"embeddings\":[{\"embedding\":[1]}]}}", "1"});
        cases.put("duplicateIndex", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"embedding\":[1]},{\"text_index\":0,\"embedding\":[2]}]}}", "2"});
        cases.put("gapIndex", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":0,\"embedding\":[1]},{\"text_index\":2,\"embedding\":[2]}]}}", "2"});
        cases.put("stringIndex", new String[]{"{\"output\":{\"embeddings\":["
                + "{\"text_index\":\"1\",\"embedding\":[2]},{\"text_index\":\"0\",\"embedding\":[1]}]}}", "2"});
        assertThat(cases).hasSize(17);
        cases.forEach((name, input) -> captureCase(SECTION, "parseVectors:texts:" + name,
                () -> EmbeddingService.parseVectors(texts, Json.read(input[0]), Integer.parseInt(input[1]))));
    }

    @Test
    @DisplayName("parseVectors（OpenAI 方言）：data[].index，缺 index 时保持原序，稳定排序")
    void parseVectorsOpenai() {
        EmbeddingRoute openai = route(EmbeddingRoutes.SILICONFLOW);
        Map<String, String[]> cases = new LinkedHashMap<>();
        cases.put("shuffled", new String[]{"{\"data\":[{\"index\":1,\"embedding\":[0.2]},"
                + "{\"index\":0,\"embedding\":[0.1]}]}", "2"});
        cases.put("noIndex", new String[]{"{\"data\":[{\"embedding\":[0.1]},{\"embedding\":[0.2]}]}", "2"});
        cases.put("countMismatch", new String[]{"{\"data\":[{\"index\":0,\"embedding\":[1]}]}", "2"});
        cases.put("emptyVector", new String[]{"{\"data\":[{\"index\":0,\"embedding\":[]}]}", "1"});
        cases.put("missing", new String[]{"{}", "1"});
        cases.put("nullItem", new String[]{"{\"data\":[null]}", "1"});
        cases.put("stableSortTies", new String[]{"{\"data\":[{\"embedding\":[\"a\"]},"
                + "{\"index\":0,\"embedding\":[\"b\"]},{\"embedding\":[\"c\"]}]}", "3"});
        assertThat(cases).hasSize(7);
        cases.forEach((name, input) -> captureCase(SECTION, "parseVectors:openai:" + name,
                () -> EmbeddingService.parseVectors(openai, Json.read(input[0]), Integer.parseInt(input[1]))));
    }

    // ── buildBody 与路由表 ──

    @Test
    @DisplayName("buildBody：texts 方言包 input.texts，OpenAI 方言裸数组且只有 qwen3 系列带 dimensions")
    void buildBody() {
        Map<String, String> routes = new LinkedHashMap<>();
        routes.put("texts", EmbeddingRoutes.QWEN_EMBEDDING);
        routes.put("openai", EmbeddingRoutes.SILICONFLOW);
        routes.put("dashscope", EmbeddingRoutes.TEXT_EMBEDDING_V4);
        routes.put("flash", EmbeddingRoutes.QWEN_EMBEDDING_FLASH);
        assertThat(routes).hasSize(4);
        routes.forEach((name, routeKey) -> captureCase(SECTION, "buildBody:" + name, () -> {
            Map<String, String> env = routeEnv(routeKey);
            return EmbeddingService.buildBody(EmbeddingRoutes.resolve(env, null), List.of("a", "b"));
        }));
    }

    @Test
    @DisplayName("路由表：四条 embedding 路由的 host / path / model / provider / dim / apiStyle / key")
    void routeTable() {
        captureCase(SECTION, "route:table", () -> {
            Map<String, EmbeddingRoute> routes = table();
            ObjectNode result = Json.obj();
            ArrayNode keys = Json.arr();
            routes.keySet().stream().filter(key -> key.contains("embedding")).forEach(keys::add);
            result.set("embeddingKeys", keys);
            ObjectNode table = Json.obj();
            for (String key : List.of(EmbeddingRoutes.TEXT_EMBEDDING_V4, EmbeddingRoutes.QWEN_EMBEDDING,
                    EmbeddingRoutes.QWEN_EMBEDDING_FLASH, EmbeddingRoutes.SILICONFLOW)) {
                EmbeddingRoute route = routes.get(key);
                ObjectNode entry = Json.obj();
                entry.put("host", route.host());
                entry.put("path", route.path());
                entry.put("model", route.model());
                entry.put("provider", route.provider());
                Json.putNumber(entry, "dim", route.dim());
                entry.put("apiStyle", route.apiStyle());
                Json.putNumber(entry, "batchSize", route.batchSize());
                if (route.dimensions() == null) {
                    entry.putNull("dimensions");
                } else {
                    Json.putNumber(entry, "dimensions", route.dimensions());
                }
                entry.put("key", route.apiKey());
                table.set(key, entry);
            }
            result.set("routes", table);
            return result;
        });
    }

    @Test
    @DisplayName("路由覆盖：自定义 SiliconFlow 模型、显式路由、未知路由回落、私有 MaaS 端点覆盖")
    void routeOverrides() {
        captureCase(SECTION, "route:customSiliconflowModel", () -> EmbeddingService.buildBody(
                EmbeddingRoutes.resolve(env("SILICONFLOW_EMBEDDING_MODEL", "BAAI/bge-m3",
                        "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.SILICONFLOW), null),
                List.of("a")));
        captureCase(SECTION, "route:customSiliconflowQwen3", () -> EmbeddingService.buildBody(
                EmbeddingRoutes.resolve(env("SILICONFLOW_EMBEDDING_MODEL", "Qwen/Qwen3-Embedding-8B",
                        "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.SILICONFLOW), null),
                List.of("a")));
        routeStatusCase("route:explicit", env("INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.TEXT_EMBEDDING_V4));
        routeStatusCase("route:unknownFallsBack", env("INTENT_EMBEDDING_ROUTE", "does-not-exist"));
        routeStatusCase("route:maasEndpointOverride", env(
                "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING,
                "QWEN_EMBEDDING_ENDPOINT", "http://10.0.0.5:8080/base/embeddings",
                "QWEN_EMBEDDING_MODEL", "custom-embed",
                "QWEN_EMBEDDING_API_STYLE", "openai"));
    }

    @Test
    @DisplayName("本地固定维度模型可通过 QWEN_EMBEDDING_DIM 指定实际维度，且不下发 dimensions")
    void localFixedDimensionRoute() {
        Map<String, String> localEnv = env(
                "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING,
                "QWEN_EMBEDDING_MODEL", "BAAI/bge-small-zh-v1.5",
                "QWEN_EMBEDDING_DIM", "512");
        EmbeddingRoute route = EmbeddingRoutes.resolve(localEnv, null);
        assertThat(route.model()).isEqualTo("BAAI/bge-small-zh-v1.5");
        assertThat(route.dim()).isEqualTo(512d);
        assertThat(route.dimensions()).isNull();

        EmbeddingService service = detachedService(localEnv);
        assertThat(service.embeddingStatus().get("dim").asDouble()).isEqualTo(512d);

        EmbeddingRoute fallback = EmbeddingRoutes.resolve(env(
                "INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING,
                "QWEN_EMBEDDING_MODEL", "BAAI/bge-small-zh-v1.5",
                "QWEN_EMBEDDING_DIM", "not-a-number"), null);
        assertThat(fallback.dim()).isEqualTo(1024d);
        assertThat(fallback.dimensions()).isNull();
    }

    /** {@code currentRouteModel(mod)} + {@code mod.embeddingStatus()} 的组合形状。 */
    private void routeStatusCase(String name, Map<String, String> env) {
        captureCase(SECTION, name, () -> {
            EmbeddingService service = detachedService(env);
            ObjectNode result = Json.obj();
            EmbeddingRoute route = service.currentRoute();
            result.put("model", route == null ? null : route.model());
            result.set("status", service.embeddingStatus());
            return result;
        });
    }

    // ── 缓存上限 ──

    @Test
    @DisplayName("EMBEDDING_CACHE_MAX_ENTRIES：合法值向下取整，非法值回落默认并告警")
    void cacheLimits() {
        captureCase(SECTION, "limits:default", () -> detachedService(env()).limits());
        captureCase(SECTION, "limits:custom",
                () -> detachedService(env("EMBEDDING_CACHE_MAX_ENTRIES", "3000")).limits());
        captureCase(SECTION, "limits:float",
                () -> detachedService(env("EMBEDDING_CACHE_MAX_ENTRIES", "2.7")).limits());
        for (String raw : List.of("abc", "0", "-5", "", "  ")) {
            captureCase(SECTION, "limits:invalid:" + Json.quote(raw), () -> {
                EmbeddingService service = detachedService(env("EMBEDDING_CACHE_MAX_ENTRIES", raw));
                ObjectNode result = Json.obj();
                result.set("limits", service.limits());
                ArrayNode warnings = Json.arr();
                if (service.configWarning() != null) {
                    warnings.add(service.configWarning());
                }
                result.set("warnings", warnings);
                return result;
            });
        }
        captureCase(SECTION, "limits:unsetNoWarning", () -> {
            EmbeddingService service = detachedService(env());
            ObjectNode result = Json.obj();
            result.set("limits", service.limits());
            ArrayNode warnings = Json.arr();
            if (service.configWarning() != null) {
                warnings.add(service.configWarning());
            }
            result.set("warnings", warnings);
            return result;
        });
    }

    // ── 端点推导 ──

    @Test
    @DisplayName("端点推导：显式端口、https 判定含 compatible-mode 特例、坏 URL 回落默认 MaaS")
    void endpoints() {
        String[][] endpoints = {
                {EmbeddingRoutes.TEXT_EMBEDDING_V4},
                {EmbeddingRoutes.QWEN_EMBEDDING},
                {EmbeddingRoutes.QWEN_EMBEDDING_FLASH},
                {EmbeddingRoutes.SILICONFLOW},
                {EmbeddingRoutes.QWEN_EMBEDDING, "QWEN_EMBEDDING_ENDPOINT", "http://10.0.0.5:8080/base/embeddings"},
                {EmbeddingRoutes.QWEN_EMBEDDING, "QWEN_EMBEDDING_ENDPOINT",
                        "https://maas.example.com:9443/api/v1/embed?x=1"},
                {EmbeddingRoutes.QWEN_EMBEDDING, "QWEN_EMBEDDING_ENDPOINT", "not a url"},
                {EmbeddingRoutes.SILICONFLOW, "SILICONFLOW_KEY", ""},
        };
        assertThat(endpoints).hasNumberOfRows(8);
        for (int position = 0; position < endpoints.length; position++) {
            String[] entry = endpoints[position];
            Map<String, String> env = env();
            for (int index = 1; index < entry.length; index += 2) {
                env.put(entry[index], entry[index + 1]);
            }
            env.put("INTENT_EMBEDDING_ROUTE", entry[0]);
            String name = "endpoint:" + entry[0] + ":" + position;
            captureCase(SECTION, name, () -> {
                FakeTransport transport = new FakeTransport(okHandler());
                EmbeddingService service = EmbeddingGolden.service(null, env, transport);
                ObjectNode result = Json.obj();
                try {
                    result.set("result", service.embedFresh(List.of("x")));
                } catch (RuntimeException error) {
                    result.set("error", EmbeddingGolden.shapeError(error));
                }
                ArrayNode calls = transport.callsJson();
                result.set("call", calls.isEmpty() ? Json.mapper().getNodeFactory().nullNode() : calls.get(0));
                service.shutdown();
                return result;
            });
        }
        assertSectionSize(SECTION);
    }

    @Test
    @DisplayName("splitEmbeddingEndpoint：完整 URL 拆成 origin 与 pathname+search，坏 URL 回落默认")
    void splitEndpoint() {
        String[] split = EmbeddingRoutes.splitEmbeddingEndpoint("http://10.0.0.5:8080/base/embeddings");
        assertThat(split).containsExactly("http://10.0.0.5:8080", "/base/embeddings");
        String[] query = EmbeddingRoutes.splitEmbeddingEndpoint("https://maas.example.com:9443/api/v1/embed?x=1");
        assertThat(query).containsExactly("https://maas.example.com:9443", "/api/v1/embed?x=1");
        String[] fallback = EmbeddingRoutes.splitEmbeddingEndpoint("not a url");
        assertThat(fallback).containsExactly(VectorStoreGolden.MAAS_ORIGIN, VectorStoreGolden.MAAS_PATH);
    }

    @Test
    @DisplayName("cosine：正交 / 反向 / 零向量 / 浮点边界")
    void cosine() {
        assertThat(EmbeddingService.cosine(Json.read("[1,0,0,0]"), Json.read("[1,0,0,0]"))).isEqualTo(1d);
        assertThat(EmbeddingService.cosine(Json.read("[1,0,0,0]"), Json.read("[0,1,0,0]"))).isZero();
        assertThat(EmbeddingService.cosine(Json.read("[0,0,0,0]"), Json.read("[1,0,0,0]"))).isZero();
        assertThat(EmbeddingService.cosine(Json.read("[0.1,0.2,0.3,0.4]"),
                EmbeddingGolden.vector(4, 1))).isEqualTo(0.9999999999999999d);
    }

    @Test
    @DisplayName("endpointUrl：host 带协议时按 URL 解析，不带协议时按 compatible-mode 特例判 https")
    void endpointUrl() {
        assertThat(EmbeddingRoutes.endpointUrl(route(EmbeddingRoutes.TEXT_EMBEDDING_V4)))
                .isEqualTo("https://dashscope.aliyuncs.com:443/compatible-mode/v1/embeddings");
        assertThat(EmbeddingRoutes.endpointUrl(route(EmbeddingRoutes.SILICONFLOW)))
                .isEqualTo("https://api.siliconflow.cn:443/v1/embeddings");
        JsonNode node = Json.read("{\"host\":\"http://10.0.0.5:8080\",\"path\":\"/base/embeddings\"}");
        EmbeddingRoute plain = new EmbeddingRoute("custom", node.get("host").asText(),
                node.get("path").asText(), "m", "k", "qwen", 1024d, "texts", 10d, null);
        assertThat(EmbeddingRoutes.endpointUrl(plain)).isEqualTo("http://10.0.0.5:8080/base/embeddings");
        assertThat(SECTION).isEqualTo("embeddingPure");
    }

    // ── 落盘：流式写与参考渲染器逐字节相同（Java-only，golden 里没有这一例）──

    /**
     * {@code flushDiskCache} 是**逐条**写出去的（见 {@code EmbeddingService.writeCacheFile} 的注释：
     * 整份缓存拼成一个 String 会把几百 MB 的堆峰值压到默认堆上，实测 4GB 内存的机器部署到一半就
     * {@code OutOfMemoryError}）。省内存的前提是<b>字节一个都不能变</b>——缓存文件格式是数据契约，
     * 而 golden 的 {@code cacheFile} / {@code cacheKeys} 比的是解析后的内容，键序与数字写法变了
     * 也未必看得出来，所以这里直接拿参考渲染器 {@link Json#stringify} 复算一遍盘上字节。
     */
    @Test
    @DisplayName("落盘：逐条流式写出的字节与 Json.stringify 完全相同，且不残留 .tmp")
    void flushWritesSameBytesAsStringify() throws Exception {
        Path cacheDir = EmbeddingGolden.freshCacheDir();
        EmbeddingService service = EmbeddingGolden.service(cacheDir,
                env("INTENT_EMBEDDING_ROUTE", EmbeddingRoutes.QWEN_EMBEDDING),
                new FakeTransport(okHandler()));
        try {
            service.embedTexts(List.of("a", "b", "c"), EmbeddingService.Options.defaults());
            service.flushDiskCache();

            Path cacheFile = cacheDir.resolve("embeddings-cache.json");
            String onDisk = Files.readString(cacheFile, StandardCharsets.UTF_8);
            // 解析回树再用参考渲染器序列化：漏一个逗号、1 写成 1.0、键的转义规则不同，这条就红
            assertThat(onDisk).isEqualTo(Json.stringify(Json.read(onDisk)));
            assertThat(Json.read(onDisk).size()).isEqualTo(3);
            // 写的是 <cache>.tmp 再 move，成功路径不能把临时文件留在数据目录里
            assertThat(Files.exists(cacheDir.resolve("embeddings-cache.json.tmp"))).isFalse();
        } finally {
            service.shutdown();
            EmbeddingGolden.deleteQuietly(cacheDir);
        }
    }
}
