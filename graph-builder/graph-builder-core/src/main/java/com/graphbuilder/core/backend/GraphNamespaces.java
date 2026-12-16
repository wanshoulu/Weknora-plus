package com.graphbuilder.core.backend;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 图谱命名空间：把 {@code graphId (+ text_kind)} 映射成稳定的 Neo4j label / 索引名。
 *
 * <p>为什么需要：Neo4j 的 label 与索引都是全局命名对象，不能参数化。历史上所有图谱共用
 * 一个 {@code :SceneText} 与一个混合向量索引，导致
 * <ul>
 *   <li>向量 ANN 的 topK 在全部图谱、全部 text_kind 里竞争，单图谱召回被挤占；</li>
 *   <li>索引名只反映"第一个部署的图谱"，与实际覆盖范围不符；</li>
 *   <li>换 embedding 维度时静默复用旧索引。</li>
 * </ul>
 *
 * <p>本类只做纯函数计算，不触碰数据库。label / 索引名拼进 Cypher 前必须先过
 * {@link #requireSafe(String)}——它们不能被参数化，白名单是唯一防线。
 *
 * <p>命名规则（与 HugeGraph / Milvus 的登记口径对齐）：
 * <pre>
 *   gk        = safeGraphId(graphId)
 *   KIND      = safe(kind).toUpperCase()
 *   作用域标签 = &lt;Base&gt;_&lt;gk&gt;               例：SceneText_ccb_mobilebank_intent_graph_full_1
 *   kind 标签  = SceneText_&lt;gk&gt;__&lt;KIND&gt;     例：SceneText_..._full_1__ALIAS
 *   范围索引   = g_&lt;type&gt;_id_&lt;gk&gt;            例：g_scene_text_id_..._full_1
 *   向量索引   = g_scene_text_vec_&lt;gk&gt;__&lt;KIND&gt;
 * </pre>
 *
 * <p>{@code g_} 前缀是刻意的：历史全局索引名恰好可能等于某个图谱的
 * {@code <type>_id_<gk>}（如 {@code scene_text_id_mobilebank_intent_graph}），
 * 加前缀后新旧索引可以并存，迁移期不必先删旧索引。
 *
 * <p>{@code __} 是 graphKey 与 KIND 的唯一分隔符；graphKey 内只会有单下划线，因此标签
 * 无需反解析、只做正向计算。
 */
public final class GraphNamespaces {

    /** 与 {@link GraphIds#safeGraphId(String)} 保持同一字符集口径。 */
    private static final Pattern UNSAFE = Pattern.compile("[^0-9A-Za-z_]");

    /** 合法 Cypher 标识符（label / 索引名）。 */
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z_][0-9A-Za-z_]*");

    private static final String KIND_SEPARATOR = "__";

    private GraphNamespaces() {
    }

    /** graphId → 命名空间键；空值回落 {@code graph}，保证 label 永远合法。 */
    public static String graphKey(String graphId) {
        String raw = graphId == null ? "" : graphId;
        String key = UNSAFE.matcher(raw).replaceAll("_");
        return key.isEmpty() ? "graph" : key;
    }

    /** text_kind → 大写种类键；空值回落 {@code UNKNOWN}。 */
    public static String kindKey(String kind) {
        String raw = kind == null ? "" : kind;
        String key = UNSAFE.matcher(raw).replaceAll("_");
        return key.isEmpty() ? "UNKNOWN" : key.toUpperCase(Locale.ROOT);
    }

    /** 图谱作用域标签：{@code <Base>_<gk>}。 */
    public static String scopeLabel(String base, String graphId) {
        String label = base + "_" + graphKey(graphId);
        requireSafe(label);
        return label;
    }

    /** 图谱 + 文本种类标签：{@code SceneText_<gk>__<KIND>}。 */
    public static String kindLabel(String graphId, String kind) {
        String label = "SceneText_" + graphKey(graphId) + KIND_SEPARATOR + kindKey(kind);
        requireSafe(label);
        return label;
    }

    /** 范围索引：{@code g_<type>_id_<gk>}。{@code type} 用 snake 形式（scene_text / function_node）。 */
    public static String idIndex(String type, String graphId) {
        String name = "g_" + type + "_id_" + graphKey(graphId);
        requireSafe(name);
        return name;
    }

    /** 向量索引：{@code g_scene_text_vec_<gk>__<KIND>}。 */
    public static String vectorIndex(String graphId, String kind) {
        String name = "g_scene_text_vec_" + graphKey(graphId) + KIND_SEPARATOR + kindKey(kind);
        requireSafe(name);
        return name;
    }

    /** 跨后端登记用的命名空间键：{@code <gk>::<KIND>}。 */
    public static String vectorNamespace(String graphId, String kind) {
        return graphKey(graphId) + "::" + kindKey(kind);
    }

    /**
     * 拼进 Cypher 前的白名单校验。
     *
     * @throws IllegalArgumentException label / 索引名含非法字符
     */
    public static void requireSafe(String identifier) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("非法 Cypher 标识符: " + identifier);
        }
    }
}
