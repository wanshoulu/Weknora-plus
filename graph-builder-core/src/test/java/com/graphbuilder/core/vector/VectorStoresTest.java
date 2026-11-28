package com.graphbuilder.core.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vector.VectorStoreGolden.FakeTransport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static com.graphbuilder.core.vector.VectorStoreGolden.assertCase;
import static com.graphbuilder.core.vector.VectorStoreGolden.assertSectionSize;
import static com.graphbuilder.core.vector.VectorStoreGolden.shapeError;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 向量存储契约的对拍（{@code parity/dump-vectorstore.js} 的 G 段）。
 *
 * <p>Node 侧的行为基准是 {@code tests/vector-store-contract.test.js}。这一段钉住三件事：
 * provider 的回落口径（没配就等于 {@code neo4j-native}）、注册表的<b>校验矩阵</b>
 * （null / JS 原始值 / 缺契约方法各自报什么），以及「自定义注册 → 解析 → 注销 → 再解析」的
 * 完整生命周期——宿主平台要把自带 ANN 服务接进来时走的就是这条路。
 *
 * <p>{@code VectorStores} 在 Java 侧是<b>实例</b>而不是模块级全局（内建 milvus 工厂需要
 * transport 与 env 才能构造），因此每个用例各持一份注册表，天然互不污染。
 */
@DisplayName("向量存储契约：providerOf / resolve / register")
class VectorStoresTest {

    /** dump 脚本里的 {@code fake}：一个满足全部五个契约方法的最小自定义实现。 */
    private static final class FakeAnnStore implements VectorStore {

        @Override
        public String provider() {
            return "fake-ann";
        }

        @Override
        public String mode() {
            return "external-ann";
        }

        @Override
        public boolean external() {
            return true;
        }

        @Override
        public ObjectNode capabilities() {
            return (ObjectNode) Json.read("{\"ann\":\"external\"}");
        }

        @Override
        public ObjectNode ensure(ObjectNode args) {
            return (ObjectNode) Json.read("{\"provider\":\"fake-ann\"}");
        }

        @Override
        public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
            return (ObjectNode) Json.read("{\"upserted\":0}");
        }

        @Override
        public double count(ObjectNode args) {
            return 0;
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            return (ObjectNode) Json.read("{\"deleted\":0}");
        }

        @Override
        public void close() {
        }
    }

    private static VectorStores registry() {
        return new VectorStores(new FakeTransport(null), Map.of());
    }

    /**
     * dump 脚本的 {@code describeStore}：collection / dim / dbName 只有 milvus 有，
     * 其余实现按 JS 的 {@code undefined} 处理，序列化后是 null。
     */
    private static ObjectNode describeStore(VectorStore store) {
        ObjectNode node = Json.obj();
        node.put("provider", store.provider());
        node.put("mode", store.mode());
        node.put("external", store.external());
        node.set("capabilities", store.capabilities());
        if (store instanceof MilvusStore milvus) {
            node.put("collection", milvus.collection());
            Json.putNumber(node, "dim", milvus.dim());
            node.put("dbName", milvus.dbName());
        } else {
            node.putNull("collection");
            node.putNull("dim");
            node.putNull("dbName");
        }
        return node;
    }

    private static void resultCase(String name, Supplier<JsonNode> action) {
        ObjectNode casePayload = Json.obj();
        VectorStoreGolden.putOutcome(casePayload, action);
        assertCase("contract", name, casePayload);
    }

    @AfterAll
    static void allCasesCovered() {
        VectorStoreGolden.assertSectionCovered("contract");
    }

    @Test
    @DisplayName("REQUIRED_METHODS：五个契约方法及其顺序")
    void requiredMethods() {
        assertThat(Json.stringify(Json.mapper().valueToTree(VectorStores.REQUIRED_METHODS)))
                .as("contract.requiredMethods")
                .isEqualTo(Json.stringify(VectorStoreGolden.section("contract").get("requiredMethods")));
        VectorStoreGolden.markCovered("contract", "requiredMethods");
    }

    @Test
    @DisplayName("providerOf：缺失 / null / 纯空白都回落 neo4j-native")
    void providerOf() {
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("empty", "{}");
        targets.put("null", "null");
        targets.put("explicit", "{\"vector\":{\"provider\":\"milvus\"}}");
        targets.put("blank", "{\"vector\":{\"provider\":\"   \"}}");
        targets.put("noVector", "{\"id\":\"remote\"}");
        assertThat(targets).hasSize(5);
        targets.forEach((name, target) -> {
            ObjectNode casePayload = Json.obj();
            casePayload.put("result", VectorStores.providerOf(Json.read(target)));
            assertCase("contract", "providerOf:" + name, casePayload);
        });
    }

    @Test
    @DisplayName("resolveVectorStore：默认走 neo4j-native，未知 provider 报 UNKNOWN_VECTOR_STORE")
    void resolve() {
        resultCase("resolve:default", () -> {
            VectorStore store = registry().resolveVectorStore(Json.obj());
            ObjectNode result = Json.obj();
            result.set("store", describeStore(store));
            result.set("result", store.ensure((ObjectNode) Json.read("{\"graphId\":\"g1\",\"dim\":1024}")));
            return result;
        });

        resultCase("resolve:nativeManaged", () -> {
            VectorStore store = registry().resolveVectorStore(
                    (ObjectNode) Json.read("{\"vector\":{\"provider\":\"neo4j-native\"}}"));
            ArrayNode results = Json.arr();
            results.add(catching(() -> {
                store.upsert(Json.obj());
                return NullNode.getInstance();
            }));
            results.add(catching(() -> numberNode(store.count(Json.obj()))));
            results.add(catching(() -> store.pruneStale(Json.obj())));
            results.add(catching(() -> {
                store.close();
                return NullNode.getInstance();
            }));
            ObjectNode result = Json.obj();
            result.set("results", results);
            result.put("code", Neo4jNativeVectorStore.NATIVE_MANAGED_CODE);
            return result;
        });

        resultCase("resolve:unknown", () -> {
            registry().resolveVectorStore((ObjectNode) Json.read("{\"vector\":{\"provider\":\"nope\"}}"));
            return NullNode.getInstance();
        });

        resultCase("resolve:milvus", () -> describeStore(registry().resolveVectorStore((ObjectNode) Json.read(
                "{\"vector\":{\"provider\":\"milvus\",\"url\":\"http://milvus:19530\","
                        + "\"collection\":\"graph_scene_text\",\"dim\":1024}}"))));

        resultCase("resolve:milvusNoUrl", () -> {
            registry().resolveVectorStore((ObjectNode) Json.read("{\"vector\":{\"provider\":\"milvus\"}}"));
            return NullNode.getInstance();
        });
    }

    private static JsonNode catching(Supplier<JsonNode> action) {
        try {
            JsonNode value = action.get();
            return value == null ? NullNode.getInstance() : value;
        } catch (RuntimeException error) {
            return shapeError(error);
        }
    }

    private static JsonNode numberNode(double value) {
        ObjectNode holder = Json.obj();
        Json.putNumber(holder, "value", value);
        return holder.get("value");
    }

    @Test
    @DisplayName("listVectorStores：内建在前、自定义在后且去重")
    void list() {
        resultCase("list:default", () -> Json.mapper().valueToTree(registry().listVectorStores()));
    }

    @Test
    @DisplayName("registerVectorStore：自定义生命周期与四种校验失败")
    void register() {
        resultCase("register:custom", () -> {
            VectorStores stores = registry();
            FakeAnnStore fake = new FakeAnnStore();
            stores.registerVectorStore("fake-ann", fake);
            VectorStore resolved = stores.resolveVectorStore(
                    (ObjectNode) Json.read("{\"vector\":{\"provider\":\"fake-ann\"}}"));
            ArrayNode list = Json.mapper().valueToTree(stores.listVectorStores());
            boolean same = resolved == fake;
            boolean removed = stores.unregisterVectorStore("fake-ann");
            ArrayNode afterList = Json.mapper().valueToTree(stores.listVectorStores());
            ObjectNode result = Json.obj();
            result.set("resolved", describeStore(resolved));
            result.set("list", list);
            result.put("same", same);
            result.put("removed", removed);
            result.set("afterList", afterList);
            result.set("afterError", catching(() -> {
                stores.resolveVectorStore((ObjectNode) Json.read("{\"vector\":{\"provider\":\"fake-ann\"}}"));
                return NullNode.getInstance();
            }));
            return result;
        });

        // 传对象但没实现契约方法：Java 侧统一报第一个契约方法名（登记在案的偏离）
        resultCase("register:missingMethod", () -> {
            registry().registerVectorStore("bad", Map.of("external", true));
            return NullNode.getInstance();
        });
        resultCase("register:null", () -> {
            registry().registerVectorStore("nul", null);
            return NullNode.getInstance();
        });
        resultCase("register:notObject", () -> {
            registry().registerVectorStore("str", "nope");
            return NullNode.getInstance();
        });
        resultCase("register:emptyId", () -> {
            registry().registerVectorStore("  ", new FakeAnnStore());
            return NullNode.getInstance();
        });
        resultCase("register:blankIdNull", () -> {
            registry().registerVectorStore(null, new FakeAnnStore());
            return NullNode.getInstance();
        });
    }

    @Test
    @DisplayName("unregister / validate 的返回值口径")
    void unregisterAndValidate() {
        resultCase("unregister:unknown", () -> {
            ObjectNode result = Json.obj();
            result.put("value", registry().unregisterVectorStore("never-registered"));
            return result.get("value");
        });
        resultCase("validate:ok", () -> {
            FakeAnnStore fake = new FakeAnnStore();
            ObjectNode result = Json.obj();
            result.put("value", VectorStores.validateStore("fake-ann", fake) == fake);
            return result.get("value");
        });
        assertSectionSize("contract");
        assertThat(VectorStores.BUILTIN_PROVIDERS).containsExactly("neo4j-native", "milvus");
    }
}
