package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.backend.VectorStore;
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
 * 向量存储注册表与解析器。移植自 {@code tools/vector-store/contract.js}。
 *
 * <p>契约方法：{@code ensure / upsert / count / pruneStale / close}（{@link VectorStore}）。
 * {@code external=false} 表示向量由图后端原生管理（Neo4j），编排层不得直接调用 upsert / count。
 *
 * <p><b>为什么是实例而不是静态注册表</b>：Node 的 {@code registerVectorStore} 是模块级全局，
 * 因为整个进程只有一份配置。Java 侧内建的 {@code milvus} 工厂需要 {@link HttpTransport}
 * 与环境变量视图才能构造客户端，把它们做成实例状态既能被 Spring 注入，
 * 也让测试可以各持一份互不污染的注册表。
 */
public final class VectorStores {

    /** 契约方法名，顺序与 Node 的 {@code REQUIRED_METHODS} 一致（校验失败时报第一个缺失的方法）。 */
    public static final List<String> REQUIRED_METHODS =
            List.of("ensure", "upsert", "count", "pruneStale", "close");

    /** 内建 provider 的 id 顺序，即 {@code Object.keys(builtinFactories)} 的顺序。 */
    public static final List<String> BUILTIN_PROVIDERS = List.of("neo4j-native", "milvus");

    private final Map<String, VectorStore> customStores = new LinkedHashMap<>();
    private final HttpTransport transport;
    private final Map<String, String> env;
    private final LongSupplier clock;
    private final LongConsumer sleeper;

    public VectorStores(HttpTransport transport, Map<String, String> env) {
        this(transport, env, System::currentTimeMillis, null);
    }

    public VectorStores(HttpTransport transport, Map<String, String> env, LongSupplier clock, LongConsumer sleeper) {
        this.transport = transport;
        this.env = env == null ? Map.of() : env;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.sleeper = sleeper;
    }

    /**
     * {@code providerOf(target)}：取 {@code target.vector.provider}，缺失或 trim 后为空都回落
     * {@code neo4j-native}——「没配向量库」等价于「用图库自带的向量能力」，这是默认部署形态。
     */
    public static String providerOf(JsonNode target) {
        JsonNode provider = target == null ? null : target.get("vector");
        JsonNode value = JsonValues.isObject(provider) ? provider.get("provider") : null;
        String text = JsonValues.truthy(value) ? JsonValues.jsString(value) : "neo4j-native";
        String trimmed = text.trim();
        return trimmed.isEmpty() ? "neo4j-native" : trimmed;
    }

    /**
     * {@code validateStore(id, impl)}。
     *
     * <p>形参是 {@code Object} 而不是 {@link VectorStore}，为的是保留 Node 的两级校验：
     * 传 null 或 JS 原始值（字符串 / 数字 / 布尔）→ {@code 向量存储实现必须是非空对象}；
     * 传对象但没实现全部契约方法 → {@code 向量存储 <id> 缺少契约方法: <method>}。
     * Java 侧后一种情况统一报第一个契约方法名，因为对一个非 {@link VectorStore}
     * 对象来说五个方法全缺，报哪个都对——这是登记在案的偏离，
     * 见 docs/03-parity-testing.md §7。
     */
    public static VectorStore validateStore(String id, Object impl) {
        if (impl == null || impl instanceof CharSequence || impl instanceof Number
                || impl instanceof Boolean || impl instanceof Character) {
            throw invalid(id, "向量存储实现必须是非空对象: " + id);
        }
        if (impl instanceof VectorStore store) {
            return store;
        }
        throw invalid(id, "向量存储 " + id + " 缺少契约方法: " + REQUIRED_METHODS.get(0));
    }

    /** 注册自定义向量存储（宿主平台自带的 ANN 服务可从这里接进来）。 */
    public VectorStore registerVectorStore(String id, Object impl) {
        String key = id == null ? "" : id.trim();
        if (key.isEmpty()) {
            throw invalid("", "向量存储 id 不能为空");
        }
        customStores.put(key, validateStore(key, impl));
        return customStores.get(key);
    }

    public boolean unregisterVectorStore(String id) {
        return customStores.remove(id == null ? "" : id.trim()) != null;
    }

    /**
     * {@code resolveVectorStore(target)}：自定义优先，其次内建工厂，都没有则
     * {@code UNKNOWN_VECTOR_STORE}。
     *
     * <p>内建工厂每次调用都<b>新建</b>一个实例（Node 的 milvus 工厂同样如此），
     * 因为 store 里带着 {@code ensured} 状态，跨部署复用会拿到上一次的维度。
     */
    public VectorStore resolveVectorStore(JsonNode target) {
        String id = providerOf(target);
        VectorStore custom = customStores.get(id);
        if (custom != null) {
            return custom;
        }
        if ("neo4j-native".equals(id)) {
            return validateStore(id, Neo4jNativeVectorStore.INSTANCE);
        }
        if ("milvus".equals(id)) {
            return validateStore(id, MilvusStore.fromTarget(target, env, transport, clock, sleeper));
        }
        throw new RemoteServiceException("Error", "UNKNOWN_VECTOR_STORE", "未知向量存储: " + id);
    }

    /**
     * 解析关键词词表存储（docs/07-milvus-keyword-recall.md §5.2 步骤 0 的门禁）。
     *
     * <p>返回 {@code null} 表示「本目标没有可写的词表」，调用方据此<b>跳过且不在部署摘要里写
     * {@code lexicon} 键</b>——跳过是常态而不是异常，给每个非 Milvus 目标的摘要加一个
     * {@code skipped} 键只会让部署结果的键序契约凭空多出一段。两种情况返回 null：
     * <ul>
     *   <li>{@code provider != milvus}（含缺省的 {@code neo4j-native}）——没有 Milvus 可写；</li>
     *   <li>宿主为 {@code milvus} 注册了<b>自定义</b>向量存储——那个实现指向的未必是 Milvus，
     *       词表不能盲写（{@code resolveVectorStore} 同样是自定义优先）。</li>
     * </ul>
     *
     * <p>与 {@link #resolveVectorStore} 一样每次调用都<b>新建</b>实例：调用方用完即 {@code close()}。
     */
    public MilvusLexiconStore resolveLexiconStore(JsonNode target) {
        String id = providerOf(target);
        if (!"milvus".equals(id) || customStores.containsKey(id)) {
            return null;
        }
        return MilvusLexiconStore.fromTarget(target, env, transport, clock, sleeper);
    }

    /** {@code listVectorStores()}：内建 + 自定义，去重且保持「内建在前」的顺序。 */
    public List<String> listVectorStores() {
        LinkedHashSet<String> ids = new LinkedHashSet<>(BUILTIN_PROVIDERS);
        ids.addAll(customStores.keySet());
        return new ArrayList<>(ids);
    }

    /** 当前注册的自定义存储数（测试与运维探针用）。 */
    public int customCount() {
        return customStores.size();
    }

    private static RemoteServiceException invalid(String id, String message) {
        return new RemoteServiceException("Error", "INVALID_VECTOR_STORE", message);
    }
}
