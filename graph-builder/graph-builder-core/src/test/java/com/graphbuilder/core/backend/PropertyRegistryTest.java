package com.graphbuilder.core.backend;

import com.graphbuilder.core.backend.PropertyRegistry.LabelEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 属性登记表测试（{@code property-registry.js}）。
 *
 * <p>登记表是「增量清理范围」的唯一依据，两处漂移都会静默留脏数据：
 * <ul>
 *   <li>{@code written} 少登记一个键 → 该键下线后永远不会被清理；</li>
 *   <li>{@code written} 与写入口径不一致 → 清理会删掉正在写的属性。</li>
 * </ul>
 *
 * <p>夹具与 Node 侧 {@code tests/graph-content-check.test.js} 的
 * 「property-registry」两用例对应，另外把两后端的具体键序钉死（Node 侧只校验安全性）。
 */
@DisplayName("属性登记表：键名安全 / written-deprecated 不重叠 / 场景清理范围")
class PropertyRegistryTest {

    /** 由覆盖写保证的核心场景字段：先清后写不能预删（锚点缺失时会抹掉在用的数据）。 */
    private static final List<String> SCENE_CORE_FIELDS =
            List.of("scene_type", "scene_index", "leaf_key", "leaf_ref", "title");

    @Test
    @DisplayName("written/deprecated 键名安全、互不重叠，managed 覆盖两者")
    void registeredKeysAreSafeAndDisjoint() {
        assertThat(PropertyRegistry.STORES).containsOnlyKeys("neo4j", "hugegraph");
        for (Map.Entry<String, Map<String, LabelEntry>> store : PropertyRegistry.STORES.entrySet()) {
            assertThat(store.getValue()).containsOnlyKeys("FunctionNode", "Scene", "SceneText");
            for (Map.Entry<String, LabelEntry> entry : store.getValue().entrySet()) {
                String label = entry.getKey();
                List<String> written = entry.getValue().written();
                List<String> deprecated = entry.getValue().deprecated();

                List<String> all = new ArrayList<>(written);
                all.addAll(deprecated);
                for (String key : all) {
                    assertThat(PropertyRegistry.SAFE_KEY.matcher(key).matches())
                            .as("%s/%s 非法键名: %s", store.getKey(), label, key).isTrue();
                }
                List<String> overlap = new ArrayList<>(written);
                overlap.retainAll(deprecated);
                assertThat(overlap).as("%s/%s written-deprecated 重叠", store.getKey(), label).isEmpty();

                List<String> managed = PropertyRegistry.managedKeys(store.getKey(), label);
                assertThat(managed).as("%s/%s managed 覆盖不全", store.getKey(), label).containsAll(all);
                assertThat(managed).doesNotHaveDuplicates();
                assertThat(PropertyRegistry.writtenKeys(store.getKey(), label)).isEqualTo(written);
                assertThat(PropertyRegistry.deprecatedKeys(store.getKey(), label)).isEqualTo(deprecated);
            }
        }
        assertThat(PropertyRegistry.deprecatedKeys("neo4j", "FunctionNode")).isEmpty();
        assertThat(PropertyRegistry.deprecatedKeys("hugegraph", "SceneText")).isEmpty();
    }

    @Test
    @DisplayName("written 与两后端的写入口径一致（leaf_key 仅 Neo4j，biz_id/node_type 仅 HugeGraph）")
    void writtenKeysMatchBackendWrites() {
        assertThat(PropertyRegistry.writtenKeys("neo4j", "FunctionNode")).containsExactly(
                "name", "title", "type", "node_role", "func_id", "menu",
                "scope_in", "navigation_terms", "description");
        assertThat(PropertyRegistry.writtenKeys("hugegraph", "FunctionNode")).containsExactly(
                "biz_id", "node_type", "name", "title", "node_role", "func_id", "menu",
                "scope_in", "navigation_terms", "description");
        assertThat(PropertyRegistry.writtenKeys("neo4j", "SceneText")).containsExactly(
                "text", "text_kind", "embedding", "scene_ref", "leaf_ref", "title");
        assertThat(PropertyRegistry.writtenKeys("hugegraph", "SceneText")).containsExactly(
                "biz_id", "text", "text_kind", "scene_ref", "leaf_ref", "title");

        List<String> meta = PropertyRegistry.SCENE_META_PROPS;
        assertThat(meta).hasSize(15).contains("rp_aliases");
        assertThat(PropertyRegistry.writtenKeys("neo4j", "Scene"))
                .startsWith("scene_type", "scene_index", "leaf_key", "leaf_ref", "title")
                .endsWith(meta.toArray(new String[0]));
        assertThat(PropertyRegistry.writtenKeys("hugegraph", "Scene"))
                .startsWith("biz_id", "scene_type", "scene_index", "leaf_ref", "title")
                .endsWith(meta.toArray(new String[0]))
                .doesNotContain("leaf_key", "embedding");
    }

    @Test
    @DisplayName("场景先清后写只清元数据（不含由覆盖写保证的核心字段）")
    void sceneCleanupOnlyDropsMetadata() {
        for (String store : List.of("neo4j", "hugegraph")) {
            List<String> keys = PropertyRegistry.sceneCleanupKeys(store);
            assertThat(keys).as("%s 场景清理范围", store)
                    .containsAll(PropertyRegistry.SCENE_META_PROPS)
                    .containsAll(PropertyRegistry.deprecatedKeys(store, "Scene"))
                    .doesNotHaveDuplicates();
        }
        for (String store : List.of("neo4j", "hugegraph")) {
            assertThat(PropertyRegistry.sceneCleanupKeys(store)).doesNotContainAnyElementsOf(SCENE_CORE_FIELDS);
        }
        assertThat(PropertyRegistry.sceneCleanupKeys("neo4j")).contains("rp_aliases");
    }
}
