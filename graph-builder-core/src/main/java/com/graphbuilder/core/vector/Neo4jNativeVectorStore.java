package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;

/**
 * Neo4j 原生向量存储标记。移植自 {@code tools/vector-store/neo4j-store.js}。
 *
 * <p>Neo4j 的 embedding 写在 SceneText 节点属性上，向量索引也由图后端创建
 * （{@code neo4j-backend.js} 的 {@code VECTOR_CYPHER} / {@code VECTOR_LEAF_LABEL_CYPHER}），
 * 因此本类不承担实际写入；编排层通过 {@link #external()} == false 跳过向量存储调用。
 *
 * <p>upsert / count / pruneStale 被调用时<b>必须报错</b>而不是静默成功：
 * 那意味着编排层的 external 判定被绕过了，静默返回会让「向量数 = 0」被当成正常结果，
 * 闭合校验就再也发现不了漏写。错误码 {@link #NATIVE_MANAGED_CODE} 与 Node 同字面量。
 */
public final class Neo4jNativeVectorStore implements VectorStore {

    public static final String NATIVE_MANAGED_CODE = "NATIVE_VECTOR_MANAGED_BY_BACKEND";

    /** Node 侧是模块级单例（无状态），Java 保持同款。 */
    public static final Neo4jNativeVectorStore INSTANCE = new Neo4jNativeVectorStore();

    private Neo4jNativeVectorStore() {
    }

    @Override
    public String provider() {
        return "neo4j-native";
    }

    @Override
    public String mode() {
        return "native-ann";
    }

    @Override
    public boolean external() {
        return false;
    }

    @Override
    public ObjectNode capabilities() {
        ObjectNode capabilities = Json.obj();
        capabilities.put("ann", "native");
        capabilities.put("managedBy", "graph-backend");
        return capabilities;
    }

    /** 原生通道无需准备：返回 {@code {provider, skipped:true, managedBy}}，让编排层记一笔「已跳过」。 */
    @Override
    public ObjectNode ensure(ObjectNode args) {
        ObjectNode result = Json.obj();
        result.put("provider", "neo4j-native");
        result.put("skipped", true);
        result.put("managedBy", "graph-backend");
        return result;
    }

    @Override
    public ObjectNode upsert(ObjectNode args, com.graphbuilder.core.backend.VectorProgress progress) {
        throw managedByBackend("upsert");
    }

    @Override
    public double count(ObjectNode args) {
        throw managedByBackend("count");
    }

    @Override
    public ObjectNode pruneStale(ObjectNode args) {
        throw managedByBackend("pruneStale");
    }

    @Override
    public void close() {
        // 无资源可释放
    }

    private static RemoteServiceException managedByBackend(String operation) {
        return new RemoteServiceException("Error", NATIVE_MANAGED_CODE,
                "neo4j-native 向量由图后端管理，不应调用 " + operation);
    }
}
