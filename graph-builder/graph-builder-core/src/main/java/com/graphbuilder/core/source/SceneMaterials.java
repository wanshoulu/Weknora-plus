package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.embedding.EmbeddingProgress;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Scene 素材收集 —— 图数据库部署链路的向量化输入。
 *
 * <p>移植自 {@code tools/scene-text-exporter.js}：{@code collectSceneMaterials}（纯函数那半，
 * 批次 2C-1）与 {@code vectorizeMaterials}（批次 2C-2c）。
 *
 * <p>素材 2 类，每条素材独立一个 SceneText 顶点（多向量设计，检索侧按场景取 max 相似度）：
 * <ul>
 *   <li>{@code title_description}：标题与描述合并为一条，格式 {@code "userGoal：description"}；
 *       空值降级——仅标题存在取标题、仅描述存在取描述，两者皆无则跳过；</li>
 *   <li>{@code alias}：{@code retrieval_profile.aliases}。</li>
 * </ul>
 *
 * <p>召回词组（{@code retrieval_profile.recallTermSets}）<b>不参与向量化</b>，字段仍保留在
 * 场景元数据里供词法通道使用。
 *
 * <p>本类只负责「文档 → 素材」，向量化、落库与闭合校验由部署编排层负责。
 */
public final class SceneMaterials {

    /**
     * 场景承载节点类型（V4「功能 × 场景」）：末位在 LEAF，非末位意图功能场景挂 CATEGORY/DOMAIN。
     *
     * <p>Neo4j 侧 label 仍用 FunctionLeaf（agent-runtime {@code semantic_recall_v4} 的检索锚点，
     * 保持兼容）。与 {@code TreeRows.SCENE_META_SCENE_TYPES} 必须同步。
     */
    public static final Set<String> SCENE_NODE_TYPES = Set.of("LEAF", "CATEGORY", "DOMAIN");

    /** 标题与描述的合并分隔符（全角冒号，与检索侧的分词假设一致）。 */
    private static final String MERGE_SEPARATOR = "：";

    /**
     * 向量化入口，对应 Node 的 {@code options.embed || embedTexts}。
     *
     * <p>Node 侧 {@code vectorizeMaterials} 的第二个参数可以省略（回落到模块级
     * {@code embedding-service.embedTexts}）。Java 的 {@code core} 没有全局单例可回落
     * ——{@code EmbeddingService} 要磁盘缓存路径、环境变量视图与传输实现才能构造，
     * 因此这里<b>必须由调用方注入</b>；生产侧由 {@code server} 的部署编排把
     * {@code EmbeddingService::embedTexts} 接上。
     */
    @FunctionalInterface
    public interface Embedder {

        /**
         * @param texts    待向量化文本（顺序与素材一致）
         * @param progress 进度回调；{@code total} 是「需要请求的条数」而不是输入条数（缓存命中零请求）
         * @return 与 {@code texts} 等长的向量数组；某条失败时该位置是空数组 / null
         */
        JsonNode embed(List<String> texts, EmbeddingProgress progress);
    }

    /**
     * {@code vectorizeMaterials} 的返回值。
     *
     * @param embedded 拿到非空向量的素材（原素材键序 + 末尾追加 {@code embedding}）
     * @param failed   空向量条数——部署链路对此<b>零容忍</b>（半量导入会让线上图谱长期不一致）
     */
    public record VectorizeResult(ArrayNode embedded, int failed) {
    }

    private SceneMaterials() {
    }

    /**
     * 收集素材（不做向量化）。
     *
     * @param document 图文档（草稿或已发布版本）
     * @return {@code {materials: [...], stats: {leaves, scenes, materials}}}
     */
    public static ObjectNode collectSceneMaterials(JsonNode document) {
        ArrayNode materials = Json.arr();
        int leaves = 0;
        int scenes = 0;
        int count = 0;
        for (JsonNode node : array(document == null ? null : document.get("nodes"))) {
            JsonNode properties = node.path("properties");
            String raw = string(properties.get("scenes"));
            JsonNode typeNode = node.get("type");
            if (typeNode == null || !typeNode.isTextual() || !SCENE_NODE_TYPES.contains(typeNode.textValue())
                    || !raw.startsWith("[")) {
                continue;
            }
            JsonNode parsed;
            try {
                parsed = Json.read(raw);
            } catch (RuntimeException error) {
                continue;
            }
            if (!JsonValues.isArray(parsed)) {
                continue;
            }
            leaves += 1;
            JsonNode funcIdValue = properties.get("func_id");
            String funcId = string(funcIdValue);
            JsonNode leafKeyValue = funcId.isEmpty() ? node.get("id") : text(funcId);
            // JS: string(p.title) || node.id —— 标题为空时回落原始 node.id（可能是 undefined，
            // 于是 leafTitle 这个键在 JSON.stringify 下整个消失）
            String nodeTitle = string(properties.get("title"));
            JsonNode leafTitleValue = nodeTitle.isEmpty() ? node.get("id") : text(nodeTitle);
            int sceneIndex = 0;
            for (JsonNode scene : parsed) {
                int index = sceneIndex;
                sceneIndex += 1;
                String sceneType = string(scene == null ? null : scene.get("scene_type"));
                if (!JsonValues.truthy(scene) || sceneType.isEmpty()) {
                    continue;
                }
                scenes += 1;
                JsonNode retrieval = orObject(scene.get("retrieval_profile"));
                JsonNode semantic = orObject(scene.get("semantic_definition"));
                List<String[]> items = new ArrayList<>();
                // 2 类素材：标题+描述（合并为一条）/ 别名
                // 召回词组（recallTermSets）不再参与向量化，字段仍保留在场景元数据里供词法通道使用
                String title = string(semantic.get("userGoal"));
                String description = string(semantic.get("description"));
                String merged = !title.isEmpty() && !description.isEmpty()
                        ? title + MERGE_SEPARATOR + description
                        : firstNonEmpty(title, description);
                items.add(new String[]{"title_description", merged});
                for (String alias : strings(retrieval.get("aliases"))) {
                    items.add(new String[]{"alias", alias});
                }
                for (String[] item : items) {
                    if (item[1].isEmpty()) {
                        continue;
                    }
                    ObjectNode material = Json.obj();
                    putRaw(material, "leafId", node.get("id"));
                    putRaw(material, "leafKey", leafKeyValue);
                    putRaw(material, "leafTitle", leafTitleValue);
                    material.put("funcId", funcId);
                    material.put("menu", string(properties.get("menu")));
                    material.put("sceneIndex", index);
                    material.put("sceneType", sceneType);
                    material.put("kind", item[0]);
                    material.put("text", item[1]);
                    materials.add(material);
                    count += 1;
                }
            }
        }
        ObjectNode stats = Json.obj();
        stats.put("leaves", leaves);
        stats.put("scenes", scenes);
        stats.put("materials", count);
        ObjectNode result = Json.obj();
        result.set("materials", materials);
        result.set("stats", stats);
        return result;
    }

    // ── JS 语义小工具 ──

    /** {@code typeof s === 'string' ? s.trim() : ''}——数字 / 布尔 / 数组一律当没填。 */
    private static String string(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue().trim() : "";
    }

    /** {@code Array.isArray(a) ? a.map(string).filter(Boolean) : []}。 */
    private static List<String> strings(JsonNode value) {
        List<String> result = new ArrayList<>();
        if (!JsonValues.isArray(value)) {
            return result;
        }
        for (JsonNode item : value) {
            String text = string(item);
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return result;
    }

    /**
     * 向量化素材（磁盘缓存命中零请求；空向量计 {@code failed} 并剔除）。
     *
     * <p>逐条判定与 Node 完全一致：{@code Array.isArray(vectors[i]) && vectors[i].length}
     * ——即「必须是数组」且「长度非 0」。缺位（向量数组比素材短）等价于空向量，计 failed。
     * 因此 {@code embedded.length + failed === materials.length} 恒成立，编排层那条
     * 「向量化不闭合」的守卫在 Node 侧就是死代码，Java 原样保留（见 docs/03 §7）。
     *
     * @param materials {@link #collectSceneMaterials} 产出的 {@code materials} 数组
     * @param embedder  向量化入口（不可为 null）
     * @param progress  进度回调，可为 null
     */
    public static VectorizeResult vectorizeMaterials(JsonNode materials, Embedder embedder,
                                                     EmbeddingProgress progress) {
        if (embedder == null) {
            throw new IllegalArgumentException("vectorizeMaterials 需要注入 Embedder（core 无全局 embedding 单例）");
        }
        List<JsonNode> items = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (JsonNode material : array(materials)) {
            items.add(material);
            texts.add(JsonValues.jsString(material.get("text")));
        }
        JsonNode vectors = embedder.embed(texts, progress);
        ArrayNode embedded = Json.arr();
        int failed = 0;
        for (int index = 0; index < items.size(); index += 1) {
            JsonNode vector = JsonValues.isArray(vectors) ? vectors.get(index) : null;
            if (JsonValues.isArray(vector) && vector.size() > 0) {
                // Object.assign({}, m, {embedding})：素材键序原样保留，embedding 追加在末尾
                ObjectNode row = ((ObjectNode) items.get(index)).deepCopy();
                row.set("embedding", vector);
                embedded.add(row);
            } else {
                failed += 1;
            }
        }
        return new VectorizeResult(embedded, failed);
    }

    /** {@code x || {}}：非对象（含数组）也回落到空对象，与 Node 的取值口径一致。 */
    private static JsonNode orObject(JsonNode value) {
        return JsonValues.isObject(value) ? value : Json.obj();
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static Iterable<JsonNode> array(JsonNode value) {
        return JsonValues.isArray(value) ? value : List.of();
    }

    private static JsonNode text(String value) {
        return Json.mapper().getNodeFactory().textNode(value);
    }

    /** 值为 {@code null}（JS 的 undefined）时整个键都不写，与 {@code JSON.stringify} 一致。 */
    private static void putRaw(ObjectNode target, String field, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return;
        }
        target.set(field, value.deepCopy());
    }
}
