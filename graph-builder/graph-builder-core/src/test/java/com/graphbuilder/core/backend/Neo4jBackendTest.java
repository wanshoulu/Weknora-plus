package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.number;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I 段（{@code neo4jStatic} 2 例）：Cypher 常量与两个纯函数。
 *
 * <p><b>为什么这里只钉常量与纯函数</b>：Node 走真 Bolt driver（{@code neo4j-driver}），Java 按既定
 * 选型（docs/00-migration-plan.md §2.2）改走 HTTP tx 端点，避免与宿主平台的 driver 版本冲突。
 * 两侧的传输错误码与重试语义不可能逐字对齐；能逐字对齐、也必须逐字对齐的是
 * <b>Cypher 语句本身</b>——这些语句是线上库的实际写入契约，改一个字段名就会静默写坏数据。
 * 写入主体（{@code deployDocument} / {@code readGraphState} / {@code preClean} / 索引族）
 * 已在批次 2C-2b-2b 落地，其「有序 (cypher, params) 序列」的动态 golden 见
 * {@link Neo4jBackendDeployTest}（I-2 段 {@code neo4jDeploy} 42 例）。
 *
 * <p>{@code exportKeys} 一例是公开常量面快照：由反射 {@link Neo4jBackend} 的 public static
 * 字段得到（新增公开常量就会红）。非隔离路径已整体删除，Node 的函数导出面不再需要对应物。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("Neo4j 后端：Cypher 常量 / label 白名单 / 后端形状")
class Neo4jBackendTest {

    private static final String SECTION = "neo4jStatic";

    // ══════════════ 导出面 ══════════════

    @Test
    @DisplayName("exportKeys：公开常量面收敛为 5 项")
    void exportKeys() {
        assertThat(publicConstantNames()).containsExactlyInAnyOrder(
                "RELATION_LABELS", "DEPLOYED_EDGE_LABELS",
                "PRE_CLEAN_CYPHER", "PRE_CLEAN_BATCH_CYPHER", "PRE_CLEAN_BATCH_SIZE");
    }

    private static List<String> publicConstantNames() {
        List<String> names = new ArrayList<>();
        for (Field field : Neo4jBackend.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && !field.isSynthetic()) {
                names.add(field.getName());
            }
        }
        return names;
    }

    // ══════════════ Cypher 常量（逐字节）══════════════

    @Test
    @DisplayName("scopedCypher：语句带图谱作用域标签，kind 标签随行写入")
    void scopedCypherConstants() {
        String graphId = "g_neo";
        String fn = GraphNamespaces.scopeLabel("FunctionNode", graphId);
        String vector = Neo4jBackend.scopedVectorCypher(graphId, "ALIAS");
        assertThat(vector)
                .startsWith("\nUNWIND $rows AS row")
                .contains("MERGE (l:FunctionNode:`" + fn + "` {graph_id:$gid, id:row.leafId})")
                .contains("SET t:`" + GraphNamespaces.kindLabel(graphId, "ALIAS") + "`")
                .contains("t.text_kind=row.kind");
        assertThat(Neo4jBackend.scopedVectorLeafLabelCypher(graphId))
                .contains("SET l:FunctionLeaf:`" + GraphNamespaces.scopeLabel("FunctionLeaf", graphId) + "`");
        assertThat(Neo4jBackend.scopedSceneMetaCypher(graphId))
                .contains("MATCH (s:Scene:`" + GraphNamespaces.scopeLabel("Scene", graphId) + "`");
        assertThat(Neo4jBackend.scopedSceneTextRefCypher(graphId))
                .contains("MATCH (t:SceneText:`" + GraphNamespaces.scopeLabel("SceneText", graphId) + "`");
        // 预清理语句与批大小保持历史形状（未随隔离改造而变化）
        assertThat(Neo4jBackend.PRE_CLEAN_CYPHER)
                .isEqualTo("MATCH (n) WHERE n.graph_id = $gid DETACH DELETE n");
        assertThat(Neo4jBackend.PRE_CLEAN_BATCH_SIZE).isEqualTo(2000d);
    }

    // ══════════════ 横切关系白名单 ══════════════

    @Test
    @DisplayName("RELATION_LABELS：键序 same_as → confusable_with，且不可变（对应 Object.freeze）")
    void relationLabels() {
        ArrayNode keys = Json.arr();
        ArrayNode values = Json.arr();
        Neo4jBackend.RELATION_LABELS.forEach((key, value) -> {
            keys.add(key);
            values.add(value);
        });
        ObjectNode result = Json.obj();
        result.set("keys", keys);
        result.set("values", values);
        result.put("frozen", isFrozen(Neo4jBackend.RELATION_LABELS));
        ObjectNode payload = Json.obj();
        payload.set("result", result);
        assertCase(SECTION, "relationLabels", payload);

        assertThatThrownBy(() -> Neo4jBackend.RELATION_LABELS.put("same_as", "X"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("scopedRelationCypherForType：白名单内拼 label，白名单外报「未知关系类型」")
    void scopedRelationCypherForType() {
        assertThat(Neo4jBackend.scopedRelationCypherForType("same_as", "g_neo"))
                .contains("MERGE (a)-[r:SAME_AS]->(b)");
        assertThat(Neo4jBackend.scopedRelationCypherForType("confusable_with", "g_neo"))
                .contains("MERGE (a)-[r:CONFUSABLE_WITH]->(b)");
        // Node 抛的是裸 Error（无 code）：Java 侧 code 必须是 null
        assertThatThrownBy(() -> Neo4jBackend.scopedRelationCypherForType("has_child", "g_neo"))
                .isInstanceOfSatisfying(RemoteServiceException.class,
                        error -> assertThat(error.code()).isNull());
    }

    // ══════════════ 节点类型白名单 ══════════════

    @Test
    @DisplayName("scopedTreeCypherForType：^[A-Z][A-Z0-9_]*$ 之外的类型一律拒绝（label 不能参数化）")
    void scopedTreeCypherForType() {
        String cypher = Neo4jBackend.scopedTreeCypherForType("ROOT", "g_neo");
        assertThat(cypher)
                .contains("SET n:ROOT, n.name=row.name")
                .contains("FunctionNode:`" + GraphNamespaces.scopeLabel("FunctionNode", "g_neo") + "`");
        for (String bad : List.of("root", "1ROOT", "", "ROOT;DROP", "ROOT-X")) {
            assertThatThrownBy(() -> Neo4jBackend.scopedTreeCypherForType(bad, "g_neo"))
                    .isInstanceOf(RemoteServiceException.class);
        }
    }

    // ══════════════ 后端形状 ══════════════

    @Test
    @DisplayName("backendShape：契约面就是 id / capabilities / deployDocument 三项")
    void backendShape() {
        Neo4jBackend backend = new Neo4jBackend(null, Map.of());
        ObjectNode result = Json.obj();
        result.set("keys", contractKeys());
        result.put("id", backend.id());
        result.set("capabilities", backend.capabilities().deepCopy());
        // Node 用 Object.freeze 锁死 capabilities；Java 侧以「共享常量实例」表达同一约定
        result.put("frozen", backend.capabilities() == backend.capabilities());
        result.put("hasDeployDocument", hasContractMethod("deployDocument"));
        ObjectNode payload = Json.obj();
        payload.set("result", result);
        assertCase(SECTION, "backendShape", payload);
    }

    /** {@link GraphBackend} 的方法名排序，对应 Node 的 {@code Object.keys(impl).sort()}。 */
    private static ArrayNode contractKeys() {
        List<String> names = new ArrayList<>();
        for (Method method : GraphBackend.class.getDeclaredMethods()) {
            if (!method.isSynthetic()) {
                names.add(method.getName());
            }
        }
        Collections.sort(names);
        ArrayNode array = Json.arr();
        names.forEach(array::add);
        return array;
    }

    private static boolean hasContractMethod(String name) {
        for (Method method : GraphBackend.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** {@code Object.isFrozen} 的 Java 对应物：不可修改的视图即视为已冻结。 */
    private static boolean isFrozen(Map<String, String> labels) {
        try {
            labels.put("__frozen_probe__", "x");
            labels.remove("__frozen_probe__");
            return false;
        } catch (UnsupportedOperationException expected) {
            return true;
        }
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(SECTION);
        assertSectionCovered(SECTION);
    }

    /** 常量层的形状自检：capabilities 键序即契约，前端按它决定 UI 分支。 */
    @Test
    @DisplayName("capabilities 键序：nativeVector → multiLabel → externalVector")
    void capabilitiesKeyOrder() {
        JsonNode capabilities = new Neo4jBackend(null, Map.of()).capabilities();
        assertThat(number(capabilities.size()).asDouble()).isEqualTo(3d);
        List<String> keys = new ArrayList<>();
        capabilities.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactly("nativeVector", "multiLabel", "externalVector");
        assertThat(capabilities.path("nativeVector").booleanValue()).isTrue();
        assertThat(capabilities.path("externalVector").booleanValue()).isFalse();
    }
}
