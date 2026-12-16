package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * 图后端注册表与解析器。移植自 {@code tools/graph-backend/contract.js}。
 *
 * <p>契约方法只有一个：{@code deployDocument}（{@link GraphBackend}）。{@code id} 与
 * {@code capabilities} 是「两个内建后端都有、但契约不强制」的部分——所以
 * {@link #validateBackend} 也只校验 {@code deployDocument}。
 *
 * <p><b>为什么是实例而不是静态注册表</b>：Node 的 {@code registerBackend} 是模块级全局，
 * 因为整个进程只有一份配置。Java 侧内建工厂需要 {@link HttpTransport}、环境变量视图与
 * {@link EmbeddingService} 才能构造后端，做成实例状态既能被 Spring 注入，
 * 也让测试可以各持一份互不污染的注册表（同 {@code VectorStores}）。
 *
 * <p><b>自定义后端可以遮蔽内建 id</b>：注册 {@code 'neo4j'} 会覆盖内建工厂，
 * 但 {@link #listBackends()} 用 {@link LinkedHashSet} 去重，列表里仍然只有一个 {@code neo4j}。
 * 这条语义来自 Node 的 {@code customBackends.has(id)} 优先判定，golden 的
 * {@code registryLifecycle} 用例把它钉住了。
 */
public final class GraphBackends {

    /** 契约方法名，与 Node 的 {@code REQUIRED_METHODS} 一致（校验失败时报第一个缺失的方法）。 */
    public static final List<String> REQUIRED_METHODS = List.of("deployDocument");

    /** 内建后端的 id 顺序，即 {@code Object.keys(builtinFactories)} 的顺序。 */
    public static final List<String> BUILTIN_BACKENDS = List.of("neo4j", "hugegraph");

    private final Map<String, GraphBackend> customBackends = new LinkedHashMap<>();
    private final HttpTransport transport;
    private final Map<String, String> env;
    private final LongSupplier clock;
    private final LongConsumer sleeper;
    private final EmbeddingService embedding;

    public GraphBackends(HttpTransport transport, Map<String, String> env) {
        this(transport, env, System::currentTimeMillis, null, null);
    }

    public GraphBackends(HttpTransport transport, Map<String, String> env, LongSupplier clock,
                         LongConsumer sleeper, EmbeddingService embedding) {
        this.transport = transport;
        this.env = env == null ? Map.of() : env;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.sleeper = sleeper;
        this.embedding = embedding;
    }

    /**
     * {@code backendIdOf(target)}：取 {@code target.backend}，缺失或 trim 后为空都回落
     * {@code neo4j}——「没配后端」等价于「用默认的 Neo4j 通道」，这是历史部署形态。
     */
    public static String backendIdOf(JsonNode target) {
        JsonNode backend = JsonValues.isObject(target) ? target.get("backend") : null;
        String text = JsonValues.truthy(backend) ? JsonValues.jsString(backend) : "neo4j";
        String trimmed = text.trim();
        return trimmed.isEmpty() ? "neo4j" : trimmed;
    }

    /**
     * {@code validateBackend(id, impl)}。
     *
     * <p>形参是 {@code Object} 而不是 {@link GraphBackend}，为的是保留 Node 的两级校验：
     * 传 null 或 JS 原始值（字符串 / 数字 / 布尔）→ {@code 图后端实现必须是非空对象}；
     * 传对象但没实现契约方法 → {@code 图后端 <id> 缺少契约方法: deployDocument}。
     * JS 的数组也是 object，因此 {@code ArrayNode} 走第二条而不是第一条。
     */
    public static GraphBackend validateBackend(String id, Object impl) {
        if (impl == null || impl instanceof CharSequence || impl instanceof Number
                || impl instanceof Boolean || impl instanceof Character) {
            throw invalid("图后端实现必须是非空对象: " + id);
        }
        if (impl instanceof GraphBackend backend) {
            return backend;
        }
        throw invalid("图后端 " + id + " 缺少契约方法: " + REQUIRED_METHODS.get(0));
    }

    /** 注册自定义图后端（宿主平台自带的图库适配层可从这里接进来）。 */
    public GraphBackend registerBackend(String id, Object impl) {
        String key = id == null ? "" : id.trim();
        if (key.isEmpty()) {
            throw invalid("图后端 id 不能为空");
        }
        customBackends.put(key, validateBackend(key, impl));
        return customBackends.get(key);
    }

    public boolean unregisterBackend(String id) {
        return customBackends.remove(id == null ? "" : id.trim()) != null;
    }

    /**
     * {@code resolveBackend(target)}：自定义优先，其次内建工厂，都没有则 {@code UNKNOWN_GRAPH_BACKEND}。
     *
     * <p>内建工厂每次调用都<b>新建</b>一个实例（Node 的两个工厂同样如此）：后端对象里带着
     * 传输与时钟依赖，跨部署复用会让「一次部署的进度回调」漏到下一次。
     */
    public GraphBackend resolveBackend(JsonNode target) {
        String id = backendIdOf(target);
        GraphBackend custom = customBackends.get(id);
        if (custom != null) {
            return custom;
        }
        if ("neo4j".equals(id)) {
            return validateBackend(id, new Neo4jBackend(transport, env, clock, sleeper, embedding));
        }
        if ("hugegraph".equals(id)) {
            return validateBackend(id, new HugeGraphBackend(transport, env, clock, sleeper, embedding));
        }
        throw new RemoteServiceException("Error", "UNKNOWN_GRAPH_BACKEND", "未知图后端: " + id);
    }

    /** {@code listBackends()}：内建 + 自定义，去重且保持「内建在前」的顺序。 */
    public List<String> listBackends() {
        LinkedHashSet<String> ids = new LinkedHashSet<>(BUILTIN_BACKENDS);
        ids.addAll(customBackends.keySet());
        return new ArrayList<>(ids);
    }

    /** 当前注册的自定义后端数（测试与运维探针用）。 */
    public int customCount() {
        return customBackends.size();
    }

    private static RemoteServiceException invalid(String message) {
        return new RemoteServiceException("Error", "INVALID_GRAPH_BACKEND", message);
    }
}
