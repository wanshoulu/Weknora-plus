package com.graphbuilder.core.backend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 部署属性登记表：Neo4j / HugeGraph 各自「由部署链路管理」的顶点属性清单。
 *
 * <p>移植自 {@code tools/graph-backend/property-registry.js}（上游 commit {@code 7b1d6c1}）。
 * 解决两个问题：
 * <ol>
 *   <li>字段从写入口径下线后，旧值在库里永久残留（两后端都不会自动删属性）；</li>
 *   <li>增量清理的范围不能依赖「当前版本写了什么」，否则下线的字段永远不在清理列表里。</li>
 * </ol>
 *
 * <p>约定：
 * <ul>
 *   <li>{@code written} —— 当前版本仍会写入的属性（必须与写 Cypher / 行构建保持一致）；</li>
 *   <li>{@code deprecated} —— 历史上写过、当前已下线，增量时需要从库里删掉的属性；</li>
 *   <li>{@code managed} = written + deprecated（HugeGraph 的「先清后写」用全量 managed）。</li>
 * </ul>
 *
 * <p>字段下线时：把 key 从 {@code written} 移到 {@code deprecated}，并注明下线版本；
 * <b>不要直接删除记录</b>，否则存量库里的旧值再也无法被清理。
 *
 * <p>{@code graph_id} / {@code id} 属于结构键，不参与清理，故不登记。
 */
public final class PropertyRegistry {

    /**
     * 一个 label 的属性登记项。
     *
     * @param written    当前版本仍会写入的属性（顺序即登记序）
     * @param deprecated 已下线、增量时要从库里删掉的属性
     */
    public record LabelEntry(List<String> written, List<String> deprecated) {
    }

    /** 场景元数据扁平属性（14 个）：从行构建的字段映射派生，避免两处清单漂移。 */
    public static final List<String> SCENE_META_PROPS = sceneMetaProperties();

    public static final Map<String, LabelEntry> NEO4J = buildNeo4j();

    public static final Map<String, LabelEntry> HUGEGRAPH = buildHugeGraph();

    /** 登记表全集：{@code neo4j} / {@code hugegraph} 两个 store（键序即 Node 的对象字面量序）。 */
    public static final Map<String, Map<String, LabelEntry>> STORES = buildStores();

    /** 可安全拼进 Cypher / Gremlin 的键名（防注入；登记表本身也应通过单测校验）。 */
    public static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    /**
     * 内容哈希不覆盖的字段（上游 {@code f07499e}）：
     * <ul>
     *   <li>{@code graph_id} / {@code id} / {@code biz_id} 是结构键，不是内容；</li>
     *   <li>{@code embedding} 体积大，单独由模型指纹 + 抽样校验。</li>
     * </ul>
     */
    public static final Set<String> HASH_EXCLUDE = frozenSet("graph_id", "id", "biz_id", "embedding");

    /**
     * 登记表之外、由后端/部署链路维护的结构属性：{@code graph_id} / {@code id} / {@code biz_id}
     * 是结构键，{@code label} 是 HugeGraph {@code elementMap} 自带，{@code embedding} 体积大、
     * 单独抽样校验。多余属性检测必须放行它们，否则每次都会误报。
     *
     * <p>⚠ 用 {@code List} 而不是 {@code Set}：{@code allowedPropKeys} 要按 Node 的
     * {@code [...STRUCTURAL_KEYS]} 展开序追加，顺序即登记序。
     */
    public static final List<String> STRUCTURAL_KEYS =
            List.of("graph_id", "id", "label", "biz_id", "embedding");

    /**
     * 规范字段名 → 后端实际字段名（仅登记有差异的字段）：{@code store → label → canonical → actual}。
     * 两库的结构差异在此吸收，避免维护两套内容白名单。
     *
     * <p>HugeGraph 用 {@code node_type} 存节点类型，统一按 {@code type} 计算；
     * Neo4j 的 {@code type} 就是 {@code type}（显式登记，保持两侧形状对称）。
     */
    public static final Map<String, Map<String, Map<String, String>>> FIELD_ALIAS = buildFieldAlias();

    private PropertyRegistry() {
    }

    private static Set<String> frozenSet(String... values) {
        Set<String> set = new LinkedHashSet<>();
        Collections.addAll(set, values);
        return Collections.unmodifiableSet(set);
    }

    private static Map<String, Map<String, Map<String, String>>> buildFieldAlias() {
        Map<String, Map<String, Map<String, String>>> alias = new LinkedHashMap<>();
        alias.put("neo4j", Map.of("FunctionNode", Map.of("type", "type")));
        alias.put("hugegraph", Map.of("FunctionNode", Map.of("type", "node_type")));
        return Collections.unmodifiableMap(alias);
    }

    private static List<String> sceneMetaProperties() {
        List<String> out = new ArrayList<>();
        for (Map<String, TreeRows.SceneField> mapping : TreeRows.SCENE_META_SECTIONS.values()) {
            for (TreeRows.SceneField meta : mapping.values()) {
                if (!out.contains(meta.prop())) {
                    out.add(meta.prop());
                }
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static Map<String, LabelEntry> buildNeo4j() {
        Map<String, LabelEntry> table = new LinkedHashMap<>();
        table.put("FunctionNode", new LabelEntry(
                List.of("name", "title", "type", "node_role", "func_id", "menu",
                        "scope_in", "navigation_terms", "description"),
                List.of()));
        table.put("Scene", new LabelEntry(withSceneMeta(
                List.of("scene_type", "scene_index", "leaf_key", "leaf_ref", "title")),
                List.of()));
        table.put("SceneText", new LabelEntry(
                List.of("text", "text_kind", "embedding", "scene_ref", "leaf_ref", "title"),
                List.of()));
        return Collections.unmodifiableMap(table);
    }

    private static Map<String, LabelEntry> buildHugeGraph() {
        Map<String, LabelEntry> table = new LinkedHashMap<>();
        // HugeGraph 用 node_type，且额外存 biz_id；没有 Neo4j 的 type
        table.put("FunctionNode", new LabelEntry(
                List.of("biz_id", "node_type", "name", "title", "node_role", "func_id", "menu",
                        "scope_in", "navigation_terms", "description"),
                List.of()));
        // HugeGraph 无 leaf_key，额外存 biz_id
        table.put("Scene", new LabelEntry(withSceneMeta(
                List.of("biz_id", "scene_type", "scene_index", "leaf_ref", "title")),
                List.of()));
        table.put("SceneText", new LabelEntry(
                List.of("biz_id", "text", "text_kind", "scene_ref", "leaf_ref", "title"),
                List.of()));
        return Collections.unmodifiableMap(table);
    }

    /** JS 的 {@code [...head, ...SCENE_META_PROPS]}。 */
    private static List<String> withSceneMeta(List<String> head) {
        List<String> out = new ArrayList<>(head);
        out.addAll(SCENE_META_PROPS);
        return Collections.unmodifiableList(out);
    }

    private static Map<String, Map<String, LabelEntry>> buildStores() {
        Map<String, Map<String, LabelEntry>> stores = new LinkedHashMap<>();
        stores.put("neo4j", NEO4J);
        stores.put("hugegraph", HUGEGRAPH);
        return Collections.unmodifiableMap(stores);
    }

    private static LabelEntry labelOf(String store, String label) {
        Map<String, LabelEntry> table = STORES.get(store);
        if (table == null) {
            throw new IllegalArgumentException("未知属性登记表: " + store);
        }
        LabelEntry entry = table.get(label);
        if (entry == null) {
            throw new IllegalArgumentException("属性登记表缺少 label: " + store + "/" + label);
        }
        return entry;
    }

    /** 只保留可安全拼进 Cypher / Gremlin 的键名。 */
    private static List<String> safeKeys(List<String> keys) {
        List<String> out = new ArrayList<>();
        for (String key : keys == null ? List.<String>of() : keys) {
            if (key != null && SAFE_KEY.matcher(key).matches()) {
                out.add(key);
            }
        }
        return out;
    }

    public static List<String> writtenKeys(String store, String label) {
        return safeKeys(labelOf(store, label).written());
    }

    public static List<String> deprecatedKeys(String store, String label) {
        return safeKeys(labelOf(store, label).deprecated());
    }

    public static List<String> managedKeys(String store, String label) {
        LabelEntry entry = labelOf(store, label);
        List<String> out = new ArrayList<>();
        for (String key : safeKeys(entry.written())) {
            if (!out.contains(key)) {
                out.add(key);
            }
        }
        for (String key : safeKeys(entry.deprecated())) {
            if (!out.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /**
     * 场景「先清后写」的清理范围：当前 14 个元数据字段 + 已下线的场景属性。
     *
     * <p><b>刻意不包含</b> {@code scene_type} / {@code scene_index} / {@code leaf_key} /
     * {@code leaf_ref} / {@code title}：这些字段由 {@code SCENE_UPSERT} 无条件 SET（覆盖写），
     * 不需要预先删除；先删反而会在「锚点缺失、场景被跳过」时把仍在使用的数据抹掉。
     */
    public static List<String> sceneCleanupKeys(String store) {
        List<String> keys = new ArrayList<>(SCENE_META_PROPS);
        for (String key : deprecatedKeys(store, "Scene")) {
            if (!keys.contains(key)) {
                keys.add(key);
            }
        }
        return keys;
    }

    /**
     * 内容哈希覆盖的字段（<b>规范</b>字段名）：{@link #writtenKeys} 去掉结构键与向量，
     * 再把后端实际字段名映射成规范名（如 hugegraph 的 {@code node_type → type}）。
     *
     * <p>与 {@code writtenKeys} 的差异仅在于「跨库同义字段统一命名」与「排除非内容字段」，
     * 字段集合本身仍由登记表单点维护。
     */
    public static List<String> hashFields(String store, String label) {
        Map<String, String> aliases = fieldAlias(store, label);
        Map<String, String> canonicalByActual = new LinkedHashMap<>();
        aliases.forEach((canonical, actual) -> canonicalByActual.put(actual, canonical));
        List<String> out = new ArrayList<>();
        for (String key : writtenKeys(store, label)) {
            if (HASH_EXCLUDE.contains(key)) {
                continue;
            }
            String canonical = canonicalByActual.getOrDefault(key, key);
            if (!out.contains(canonical)) {
                out.add(canonical);
            }
        }
        return out;
    }

    /**
     * 顶点上「允许存在」的属性键（后端<b>真实</b>字段名）。
     *
     * <p>与 {@link #hashFields} 的区别：这里不排除结构键与 {@code embedding}，因为多余属性检测
     * 要证明的是「库里没有登记表之外的字段」，而不是「哪些字段参与内容比对」。
     * {@code deprecated} 字段刻意不在允许集内——它们本就该被增量清理，残留即视为多余。
     */
    public static List<String> allowedPropKeys(String store, String label) {
        List<String> out = new ArrayList<>();
        List<String> all = new ArrayList<>(writtenKeys(store, label));
        all.addAll(STRUCTURAL_KEYS);
        for (String key : all) {
            if (!out.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /** {@code (FIELD_ALIAS[store] && FIELD_ALIAS[store][label]) || {}}。 */
    private static Map<String, String> fieldAlias(String store, String label) {
        Map<String, Map<String, String>> byLabel = FIELD_ALIAS.get(store);
        if (byLabel == null) {
            return Map.of();
        }
        Map<String, String> aliases = byLabel.get(label);
        return aliases == null ? Map.of() : aliases;
    }
}
