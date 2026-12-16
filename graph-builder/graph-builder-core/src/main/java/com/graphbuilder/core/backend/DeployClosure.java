package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.JsNumbers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 图后端闭合校验（Neo4j / HugeGraph 共用）。
 *
 * <p>移植自 {@code tools/graph-backend/closure.js}。统一三件事，避免两个后端各写一套口径：
 * <ol>
 *   <li>从树行 / 向量行推导期望值（{@link #buildExpectedClosure}）；</li>
 *   <li>用同一套规则判定实际值（{@link #evaluateClosure}）；</li>
 *   <li>输出统一失败清单与告警（{@code failures} / {@code warnings}）。</li>
 * </ol>
 *
 * <p>只做纯计算，不依赖任何数据库驱动。失败文案是<b>面向运维的中文串</b>，会原样进部署进度与
 * 审计日志，因此逐字复刻、不做「更好的措辞」改写。
 *
 * <p><b>内容级校验</b>（上游 commit {@code 7b1d6c1}）：计数全对但值错是增量同步最隐蔽的一类残留
 * （上游实测某库有 19 条 {@code Scene.title} 为空/旧值，所有计数校验都通过），因此期望侧额外带出
 * {@code titles} / {@code content} / {@code edgePairs} / {@code rootIds}，判定侧逐项比对。
 * 值的比较口径全部委托给 {@link ContentCheck}，两个后端与增量预演共用同一套。
 *
 * <p><b>逐 ID 哈希与向量库对账</b>（上游 commit {@code f07499e}）：内容级校验仍是「按类聚合」的口径，
 * 计数与标题全对也可能「A 的字段写到 B 上」。于是补五类检查，每类都有独立的三档灰度
 * （{@code off} / {@code warn} / {@code fail}，默认 {@code warn}）：
 * <ol>
 *   <li>逐 ID 内容哈希（{@code CLOSURE_HASH_MODE}）——委托 {@link ClosureHash}；</li>
 *   <li>ID 集合相等（{@code CLOSURE_ID_SET_MODE}）——哈希已隐含，单独给出集合级计数；</li>
 *   <li>Milvus 标量逐 pk 比对（{@code CLOSURE_VECTOR_SCALARS}）；</li>
 *   <li>向量新鲜度抽样（{@code CLOSURE_VECTOR_FRESHNESS}）；</li>
 *   <li>多余属性（{@code CLOSURE_PROPS_MODE}）——哈希只证明「应有的都对」，这里补「没有多出来的」。</li>
 * </ol>
 * 后三类的实际值由 {@code actual.vectorStore}（{@link VectorClosure#verifyVectorStore} 的产物）与
 * {@link ActualSide} 提供；逐 ID 的大对象<b>只参与判定、不进摘要</b>，与 Node 在返回前
 * {@code delete expectedOut.hashes} 等五处删除逐字对应。
 *
 * <p>入参统一用 {@link JsonNode}（而不是 typed record）：Node 侧 {@code tree} / {@code actual}
 * 都是松形状对象，两个后端各自读回的实际值字段集合并不相同，收紧成 record 反而要在调用方补空壳。
 */
public final class DeployClosure {

    /** 参与闭合校验的节点类型（顺序即失败信息的输出顺序）。 */
    public static final List<String> TREE_TYPES = List.of("ROOT", "DOMAIN", "CATEGORY", "LEAF");

    /** 会被真正部署的边类型；其余类型只在 warnings 里点名。 */
    public static final List<String> DEPLOYED_EDGE_TYPES = List.of("has_child", "same_as", "confusable_with");

    private static final List<String[]> EDGE_CHECKS = List.of(
            new String[]{"hasChild", "HAS_CHILD"},
            new String[]{"sameAs", "SAME_AS"},
            new String[]{"confusableWith", "CONFUSABLE_WITH"});

    private static final List<String[]> VECTOR_CHECKS = List.of(
            new String[]{"sceneText", "SceneText"},
            new String[]{"scene", "Scene"},
            new String[]{"hasScene", "HAS_SCENE"},
            new String[]{"hasText", "HAS_TEXT"});

    private static final List<String[]> REFERENCE_CHECKS = List.of(
            new String[]{"missingLeafRefs", "缺失leaf_ref"},
            new String[]{"emptyLeafRefs", "空leaf_ref"},
            new String[]{"missingSceneRefs", "缺失scene_ref"},
            new String[]{"emptySceneRefs", "空scene_ref"},
            new String[]{"scenesWithoutText", "空场景"});

    /** 内容级校验的三个灰度档位（与 {@link ContentCheck#contentMode} 同口径）。 */
    private static final Set<String> CONTENT_MODES = Set.of("fail", "warn", "skip");

    /** 五类新检查共用的三档灰度取值（Node 的 {@code triMode}）。 */
    private static final Set<String> TRI_MODES = Set.of("off", "warn", "fail");

    /** 哈希比对的样例条数上限（Node 侧 {@code compareHashCategory(…, 5)}）。 */
    private static final int HASH_SAMPLE_LIMIT = 5;

    /** 多余属性比对的样例条数上限（Node 侧 {@code countExtraProps(…, 5)}）。 */
    private static final int PROP_SAMPLE_LIMIT = 5;

    private DeployClosure() {
    }

    /**
     * {@code evaluateClosure} 的可选入参（Node 侧是 {@code args} 上的同名键）。
     *
     * @param contentMode    内容级校验灰度：{@code fail} / {@code warn} / {@code skip}；
     *                       不是这三个值时按 {@code fail}（= Node 在环境变量未配时的默认）
     * @param leafStrict     {@code FunctionLeaf} 严格相等灰度：{@code fail} / {@code warn}；其余按 {@code fail}
     * @param sceneFieldKeys 参与比对的 Scene 字段白名单（Neo4j 有 {@code leaf_key}，HugeGraph 没有）；
     *                       null 时 {@link ContentCheck} 回落到不含 {@code leaf_key} 的三字段
     * @param hashMode       逐 ID 内容哈希灰度；null → {@link #hashMode(Map)} 的 {@code warn}
     * @param idSetMode      ID 集合相等灰度；null → {@link #idSetMode(Map)} 的 {@code warn}
     * @param vectorScalarsMode   Milvus 标量闭合灰度；null → {@link #vectorScalarsMode(Map)} 的 {@code warn}
     * @param vectorFreshnessMode 向量新鲜度抽样灰度；null → {@link #vectorFreshnessMode(Map)} 的 {@code warn}
     * @param propsMode      多余属性检测灰度；null → {@link #propsMode(Map)} 的 {@code warn}
     */
    public record Options(String contentMode, String leafStrict, JsonNode sceneFieldKeys,
                          String hashMode, String idSetMode, String vectorScalarsMode,
                          String vectorFreshnessMode, String propsMode) {

        /** 三参构造：五类新检查全部回落到各自的默认灰度（{@code warn}）。 */
        public Options(String contentMode, String leafStrict, JsonNode sceneFieldKeys) {
            this(contentMode, leafStrict, sceneFieldKeys, null, null, null, null, null);
        }
    }

    /**
     * {@code actual} 上「不进摘要」的那几份逐 ID 大对象。
     *
     * <p>Node 侧它们直接挂在 {@code actual} 上（{@code actual.hashes} / {@code actual.hashRecords} /
     * {@code actual.hashDigests} / {@code actual.idSets} / {@code actual.propKeys}），
     * 返回前再逐个 {@code delete}；Java 侧改成旁路参数，于是 {@code actual} 从头到尾
     * 就是可序列化的那一份，少一次「先塞进去再删掉」的往返，产物逐字节相同。
     *
     * <p>⚠ {@code actual.vectorStore} <b>不在</b>本 record 里：Node 只删上面五个键，
     * 向量库摘要是要进部署结果的。
     *
     * @param hashes      {@code {nodes,scenes,texts,edges}} → id → 16 位摘要
     * @param hashRecords {@code {nodes,scenes,texts,edges}} → id → 归一后的记录（字段级差异定位用）
     * @param hashDigests {@code {nodes,scenes,texts,edges}} → 32 位聚合摘要
     * @param idSets      {@code {nodes,scenes,texts,edges}} → id 数组
     * @param propKeys    {@code {nodes,scenes,texts,edges}} → id → 库内实际属性名数组
     */
    public record ActualSide(ObjectNode hashes, ObjectNode hashRecords, ObjectNode hashDigests,
                             ObjectNode idSets, ObjectNode propKeys) {

        /** 五份都缺省时用：等价于 Node 侧「后端没采集哈希」。 */
        public static ActualSide none() {
            return new ActualSide(null, null, null, null, null);
        }
    }

    /**
     * {@link #buildExpectedClosure} 的产物。
     *
     * <p>{@code expected.content.scenes} / {@code .texts} 在 Node 侧是 {@code Map}，
     * {@code JSON.stringify} 恒为 <code>{}</code>；Java 把它们拆到 record 旁路上，
     * 于是 {@link #json()} 与 Node 逐字节相同，而 {@link #evaluateClosure} 仍能拿到真身做内容比对。
     * 详见 {@link ContentCheck.ExpectedContent}。
     *
     * <p>{@code hash} 同理：Node 把 {@code hashes} / {@code hashRecords} / {@code hashDigests} /
     * {@code hashIdSets} 挂在 {@code expected} 上、返回前删掉，只有 {@code hashFields}
     * （三类实体的字段白名单）留在摘要里，故它在 {@link #json()} 内、其余四份在旁路上。
     *
     * @param json   可序列化视图（{@code content.scenes} / {@code content.texts} 恒为空对象）
     * @param scenes 场景 id → 期望字段值
     * @param texts  文本 id → 期望文本
     * @param hash   逐 ID 期望摘要；{@code buildExpectedClosure} 之外构造时可为 null
     */
    public record Expected(ObjectNode json, ObjectNode scenes, ObjectNode texts, ClosureHash.Bundle hash) {

        /** 三参构造：不带哈希（{@code evaluateClosure} 的兜底空期望用）。 */
        public Expected(ObjectNode json, ObjectNode scenes, ObjectNode texts) {
            this(json, scenes, texts, null);
        }
    }

    /**
     * {@code FunctionLeaf} 严格相等灰度。
     *
     * <ul>
     *   <li>{@code fail}（默认）：多出的历史 {@code FunctionLeaf} 计入失败；</li>
     *   <li>{@code warn}：多出只告警（<b>少写仍算失败</b>）。</li>
     * </ul>
     *
     * <p>巡检已确认存量库无超量，默认切 fail；需要应急降噪时显式设 warn。
     *
     * @param env 环境变量视图；null 等价于「什么都没配」
     */
    public static String leafStrictMode(Map<String, String> env) {
        String raw = env == null ? null : env.get("CLOSURE_STRICT_LEAF");
        String value = (raw == null || raw.isEmpty() ? "fail" : raw).toLowerCase(Locale.ROOT);
        return "warn".equals(value) ? "warn" : "fail";
    }

    /** 逐 ID 内容哈希灰度（首版 {@code warn}：只告警不阻断）。 */
    public static String hashMode(Map<String, String> env) {
        return triMode(env, "CLOSURE_HASH_MODE", "warn");
    }

    /** Milvus 标量闭合灰度。 */
    public static String vectorScalarsMode(Map<String, String> env) {
        return triMode(env, "CLOSURE_VECTOR_SCALARS", "warn");
    }

    /** ID 集合相等灰度（与逐 ID 哈希互补：哈希已隐含 ID 集合）。 */
    public static String idSetMode(Map<String, String> env) {
        return triMode(env, "CLOSURE_ID_SET_MODE", "warn");
    }

    /** 向量新鲜度抽样灰度。 */
    public static String vectorFreshnessMode(Map<String, String> env) {
        return triMode(env, "CLOSURE_VECTOR_FRESHNESS", "warn");
    }

    /**
     * 多余属性检测灰度。
     *
     * <p>默认 {@code warn} 观察一版：只告警不阻断，重点看两库系统属性/迁移残留是否造成误报；
     * 观察稳定后再切 {@code fail}。
     */
    public static String propsMode(Map<String, String> env) {
        return triMode(env, "CLOSURE_PROPS_MODE", "warn");
    }

    /**
     * 三档灰度开关（Node 的 {@code triMode}）：{@code off} / {@code warn} / {@code fail}。
     *
     * <p>取值不在三档内时回落 {@code fallback}（而不是 {@code warn}）——这是 Node 的写法，
     * 五个开关的 fallback 恰好都是 {@code warn}，但口径要照抄，否则将来某个开关改默认值就会漂。
     */
    private static String triMode(Map<String, String> env, String name, String fallback) {
        String effective = fallback == null || fallback.isEmpty() ? "warn" : fallback;
        String configured = env == null ? null : env.get(name);
        String value = (configured == null || configured.isEmpty() ? effective : configured)
                .toLowerCase(Locale.ROOT);
        return TRI_MODES.contains(value) ? value : effective;
    }

    /** 把哈希比对结果压成一条可读消息（样例最多 5 条）。 */
    private static String formatHashIssue(String label, ClosureHash.CategoryCheck check) {
        List<String> parts = new ArrayList<>();
        ContentHash.Comparison diff = check.diff();
        parts.add(label + " 内容不一致：缺失=" + diff.missing().size()
                + "，多余=" + diff.extra().size()
                + "，哈希不符=" + diff.mismatched().size());
        if (!diff.missing().isEmpty()) {
            parts.add("缺失样例 " + joinSample(diff.missing()));
        }
        if (!diff.extra().isEmpty()) {
            parts.add("多余样例 " + joinSample(diff.extra()));
        }
        for (JsonNode sample : check.samples()) {
            parts.add("样例 " + JsonValues.jsString(sample.get("id"))
                    + "：field=" + JsonValues.jsString(sample.get("field"))
                    + " 期望「" + JsonValues.jsString(sample.get("expected"))
                    + "」实际「" + JsonValues.jsString(sample.get("actual")) + "」");
        }
        return String.join("；", parts);
    }

    /** {@code list.slice(0, 5).join('、')}。 */
    private static String joinSample(ArrayNode values) {
        List<String> sample = new ArrayList<>();
        for (JsonNode value : values) {
            if (sample.size() >= HASH_SAMPLE_LIMIT) {
                break;
            }
            sample.add(JsonValues.jsString(value));
        }
        return String.join("、", sample);
    }

    /** {@code TREE_TYPES} 全零的计数对象（键序即 {@link #TREE_TYPES}）。 */
    public static ObjectNode zeroByType() {
        ObjectNode node = Json.obj();
        for (String type : TREE_TYPES) {
            node.put(type, 0);
        }
        return node;
    }

    /**
     * 推导闭合期望值。
     *
     * @param document   发布文档（只用于 {@code nodeTotal} 兜底与「未部署边类型」统计）
     * @param steps      本次部署实际执行的步骤；缺省按 {@code {vectors:true, tree:true}}
     * @param tree       {@link TreeRows.TreeResult#toJson()} 的产物，可为 null
     * @param vectorRows 向量行
     * @param embedded   向量化后的素材；给了就用它的长度当 {@code sceneText} 期望值
     * @param sceneMeta  {@link TreeRows.SceneResult#toJson()} 的产物，仅 {@code steps.sceneMeta} 时读
     */
    public static Expected buildExpectedClosure(JsonNode document, JsonNode steps, JsonNode tree,
                                                JsonNode vectorRows, JsonNode embedded, JsonNode sceneMeta) {
        return buildExpectedClosure(document, steps, tree, vectorRows, embedded, sceneMeta, null);
    }

    /**
     * 推导闭合期望值（指定后端）。
     *
     * <p>{@code backend} 决定两件事：内容哈希的字段白名单（HugeGraph 的 {@code node_type} 要归一成
     * {@code type}）与多余属性检测的允许集（用后端<b>真实</b>字段名）。缺省按 {@code neo4j}，
     * 与 Node 的 {@code (args && args.backend) || 'neo4j'} 一致。
     */
    public static Expected buildExpectedClosure(JsonNode document, JsonNode steps, JsonNode tree,
                                                JsonNode vectorRows, JsonNode embedded, JsonNode sceneMeta,
                                                String backend) {
        String store = backend == null || backend.isEmpty() ? "neo4j" : backend;
        ObjectNode effectiveSteps = mergeSteps(steps);
        JsonNode rows = JsonValues.isArray(vectorRows) ? vectorRows : Json.arr();
        boolean hasTree = JsonValues.truthy(tree);

        ObjectNode byType = zeroByType();
        if (hasTree && JsonValues.truthy(tree.path("byType"))) {
            for (String type : TREE_TYPES) {
                Json.putNumber(byType, type, orZero(tree.path("byType").get(type)));
            }
        }
        double nodeTotal;
        if (hasTree) {
            nodeTotal = 0;
            for (String type : JsonValues.jsObjectKeys(fieldNames(tree.path("byType")))) {
                nodeTotal += orZero(tree.path("byType").get(type));
            }
        } else {
            nodeTotal = length(document == null ? null : document.path("nodes"));
        }

        ObjectNode vectors = null;
        if (JsonValues.truthy(effectiveSteps.get("vectors"))) {
            Set<JsonNode> sceneIds = new LinkedHashSet<>();
            Set<String> hasSceneKeys = new LinkedHashSet<>();
            Set<JsonNode> anchors = new LinkedHashSet<>();
            for (JsonNode row : rows) {
                sceneIds.add(row.path("sceneId"));
                hasSceneKeys.add(JsonValues.jsString(row.get("leafRef")) + '\u0000'
                        + JsonValues.jsString(row.get("sceneId")));
                anchors.add(JsonValues.truthy(row.get("leafId")) ? row.path("leafId") : row.path("leafRef"));
            }
            vectors = Json.obj();
            Json.putNumber(vectors, "sceneText",
                    JsonValues.truthy(embedded) ? length(embedded) : length(rows));
            Json.putNumber(vectors, "scene", sceneIds.size());
            Json.putNumber(vectors, "hasScene", hasSceneKeys.size());
            Json.putNumber(vectors, "hasText", length(rows));
            // Neo4j 专有：导树时 FunctionLeaf 只覆盖 LEAF；仅导向量时覆盖全部场景锚点
            Json.putNumber(vectors, "leafAnchors",
                    hasTree ? length(tree.path("leafRows")) : anchors.size());
        }

        ObjectNode edges = null;
        ObjectNode edgeProps = null;
        if (JsonValues.truthy(effectiveSteps.get("tree")) && hasTree) {
            JsonNode relationRows = tree.path("relationRows");
            ArrayNode relations = JsonValues.isArray(relationRows) ? (ArrayNode) relationRows : Json.arr();
            edges = Json.obj();
            Json.putNumber(edges, "hasChild", length(tree.path("edgeRows")));
            Json.putNumber(edges, "sameAs", countType(relations, "same_as"));
            Json.putNumber(edges, "confusableWith", countType(relations, "confusable_with"));

            // 边属性期望值：模板声明的字段先补 0（本版没写也必须为 0，防旧值残留），再叠加实际计数
            edgeProps = Json.obj();
            for (JsonNode prop : iterable(tree.path("edgeFieldKeys"))) {
                Json.putNumber(edgeProps, JsonValues.jsString(prop), 0d);
            }
            for (String prop : JsonValues.jsObjectKeys(fieldNames(tree.path("edgeProps")))) {
                Json.putNumber(edgeProps, prop, orZero(tree.path("edgeProps").get(prop)));
            }
        }

        // 关系/层级边的端点身份（type + src + dst）：
        // 只比数量时，端点对调（A→B 变 B→A）或两条边互换了端点都查不出来。
        ArrayNode edgePairs = null;
        if (JsonValues.truthy(effectiveSteps.get("tree")) && hasTree) {
            edgePairs = Json.arr();
            for (JsonNode row : iterable(tree.path("edgeRows"))) {
                edgePairs.add("HAS_CHILD::" + JsonValues.jsString(row.get("srcId"))
                        + "::" + JsonValues.jsString(row.get("dstId")));
            }
            for (JsonNode row : iterable(tree.path("relationRows"))) {
                edgePairs.add(JsonValues.jsString(row.get("type")).toUpperCase(Locale.ROOT)
                        + "::" + JsonValues.jsString(row.get("srcId"))
                        + "::" + JsonValues.jsString(row.get("dstId")));
            }
        }

        ObjectNode sceneMetaNode = null;
        if (JsonValues.truthy(effectiveSteps.get("sceneMeta")) && JsonValues.truthy(sceneMeta)) {
            ObjectNode fields = Json.obj();
            for (String prop : JsonValues.jsObjectKeys(fieldNames(sceneMeta.path("fields")))) {
                Json.putNumber(fields, prop, orZero(sceneMeta.path("fields").get(prop)));
            }
            sceneMetaNode = Json.obj();
            Json.putNumber(sceneMetaNode, "scenes", length(sceneMeta.path("rows")));
            sceneMetaNode.set("fields", fields);
        }

        ObjectNode ignoredEdgesByType = Json.obj();
        for (JsonNode edge : iterable(document == null ? null : document.path("edges"))) {
            JsonNode typeNode = edge.get("type");
            if (typeNode != null && typeNode.isTextual() && DEPLOYED_EDGE_TYPES.contains(typeNode.textValue())) {
                continue;
            }
            String key = JsonValues.jsString(typeNode);
            Json.putNumber(ignoredEdgesByType, key, orZero(ignoredEdgesByType.get(key)) + 1);
        }

        // 内容期望：标题 / Scene 字段 / SceneText 文本（与增量预演共用同一构建口径）
        ContentCheck.ExpectedContent content = ContentCheck.buildExpectedContent(tree, rows,
                JsonValues.truthy(sceneMeta) ? sceneMeta.path("rows") : null);

        ObjectNode integrity = Json.obj();
        Json.putNumber(integrity, "edgeSkipped", orZero(hasTree ? tree.path("edgeSkipped") : null));
        integrity.set("relationSkipped", shallowCopyObject(hasTree ? tree.path("relationSkipped") : null));
        integrity.set("ignoredEdgesByType", ignoredEdgesByType);

        ObjectNode nodes = Json.obj();
        Json.putNumber(nodes, "total", nodeTotal);
        nodes.set("byType", byType);

        ObjectNode result = Json.obj();
        result.set("steps", effectiveSteps);
        result.set("propAllowed", propAllowed(store, hasTree ? tree : null));
        result.set("nodes", nodes);
        setOrNull(result, "vectors", vectors);
        setOrNull(result, "edges", edges);
        setOrNull(result, "edgeProps", edgeProps);
        result.set("edgePairs", edgePairs == null ? NullNode.getInstance() : edgePairs);
        setOrNull(result, "sceneMeta", sceneMetaNode);
        result.set("titles", content.titles());
        result.set("content", content.json());
        // 逐 ID 内容哈希。Node 把五个键都挂在期望对象上，其中 hashes / hashRecords 是
        // {@code Map<id,…>}、hashIdSets 是 {@code Set<id>} ⇒ {@code JSON.stringify} 后每类恒为 {}，
        // 只有 hashDigests / hashFields 带真值；{@link #evaluateClosure} 返回前会 delete 掉前四个，
        // 于是部署摘要里只看得到 hashFields。逐 ID 的真身走 {@link Expected#hash()} 旁路。
        ClosureHash.Bundle hash = ClosureHash.buildExpectedHashes(store, hasTree ? tree : null, rows,
                JsonValues.truthy(sceneMeta) ? sceneMeta.path("rows") : null);
        result.set("hashes", opaqueCategoryMap());
        result.set("hashRecords", opaqueCategoryMap());
        result.set("hashDigests", hash.digests());
        result.set("hashFields", hash.fields());
        // emptyResult 那条路径没有 idSets（Node 侧是 undefined ⇒ 整个键被 JSON.stringify 省略）
        if (hash.idSets() != null) {
            result.set("hashIdSets", opaqueCategoryMap());
        }
        // 期望 ROOT 顶点 id：孤儿判定用它豁免（不再按 :ROOT 标签豁免）
        result.set("rootIds", content.rootIds());
        result.set("integrity", integrity);
        return new Expected(result, content.scenes(), content.texts(), hash);
    }

    /**
     * 多余属性检测的允许集：登记表字段 + 结构键；边另按模板声明的业务字段放行。
     *
     * <p>用 backend 的真实字段名（如 HugeGraph 的 {@code node_type}），不参与哈希的
     * {@code embedding} 也放行。边的允许集以 {@link ClosureHash#EDGE_STRUCTURAL_KEYS} 打底
     * （<b>顺序即契约</b>），再叠加 {@code tree.edgeFieldKeys} 与关系行实际出现过的 props 键。
     */
    private static ObjectNode propAllowed(String store, JsonNode tree) {
        Set<String> edgeAllowed = new LinkedHashSet<>(ClosureHash.EDGE_STRUCTURAL_KEYS);
        if (tree != null) {
            for (JsonNode prop : iterable(tree.path("edgeFieldKeys"))) {
                edgeAllowed.add(JsonValues.jsString(prop));
            }
            for (JsonNode row : iterable(tree.path("relationRows"))) {
                JsonNode props = row.get("props");
                if (props != null && props.isObject()) {
                    props.fieldNames().forEachRemaining(edgeAllowed::add);
                }
            }
        }
        ObjectNode allowed = Json.obj();
        allowed.set("nodes", stringArray(PropertyRegistry.allowedPropKeys(store, "FunctionNode")));
        allowed.set("scenes", stringArray(PropertyRegistry.allowedPropKeys(store, "Scene")));
        allowed.set("texts", stringArray(PropertyRegistry.allowedPropKeys(store, "SceneText")));
        allowed.set("edges", stringArray(new ArrayList<>(edgeAllowed)));
        return allowed;
    }

    private static ArrayNode stringArray(List<String> values) {
        ArrayNode array = Json.arr();
        values.forEach(array::add);
        return array;
    }

    /**
     * 判定闭合。
     *
     * <p>{@code actual} 形状：
     * <pre>
     * {
     *   nodes: { total, byType },
     *   vectors: { sceneText, scene, hasScene, hasText, leafAnchors?, missingEmbedding? },
     *   edges: { hasChild, sameAs, confusableWith },
     *   edgeProps: { 属性名: 条数 },
     *   orphans,
     *   references: { missingLeafRefs, emptyLeafRefs, missingSceneRefs, emptySceneRefs, scenesWithoutText },
     *   vector: { count } | null,
     *   sceneMeta: { scenes, fields }
     * }
     * </pre>
     *
     * @param steps    覆盖 {@code expected.steps} 的步骤集合；两者都缺时按 {@code {vectors,tree}} 全开
     * @param expected {@link #buildExpectedClosure} 的产物
     * @param actual   后端读回的实际计数
     */
    public static ObjectNode evaluateClosure(JsonNode steps, Expected expected, JsonNode actual) {
        return evaluateClosure(steps, expected, actual, null);
    }

    /**
     * 判定闭合（带内容级校验灰度）。
     *
     * <p>{@code actual} 在 3 参版的形状之上还可以带：
     * <pre>
     * {
     *   vectors: { …, embeddingDimMismatch? },
     *   titles: { node: […], scene: […] },
     *   sceneFields: [{id, scene_type, scene_index, leaf_ref, leaf_key?}],
     *   texts: [{id, text}],
     *   edgePairs: ["HAS_CHILD::src::dst", …],
     *   hasSceneAnchorMismatch, hasTextAnchorMismatch
     * }
     * </pre>
     *
     * @param options null 等价于 {@code {contentMode:"fail", leafStrict:"fail", sceneFieldKeys:null}}
     *                ——即 Node 在两个环境变量都未配置时的默认
     */
    public static ObjectNode evaluateClosure(JsonNode steps, Expected expectedValue, JsonNode actual, Options options) {
        return evaluateClosure(steps, expectedValue, actual, options, null);
    }

    /**
     * 判定闭合（带五类新检查的实际值旁路）。
     *
     * <p>{@code side} 承载逐 ID 的哈希/记录/ID 集合/属性键表——它们只参与判定，不进摘要；
     * {@code actual.vectorStore}（Milvus 对账结果）仍在 {@code actual} 里，与 Node 只删五个键一致。
     * 传 null 等价于「后端没采集哈希」，此时哈希与 ID 集合两类检查整体跳过。
     */
    public static ObjectNode evaluateClosure(JsonNode steps, Expected expectedValue, JsonNode actual,
                                             Options options, ActualSide sideValue) {
        Expected expected = expectedValue == null ? new Expected(Json.obj(), Json.obj(), Json.obj()) : expectedValue;
        JsonNode expectedNode = expected.json();
        JsonNode effectiveActual = JsonValues.truthy(actual) ? actual : Json.obj();
        ObjectNode effectiveSteps = mergeSteps(JsonValues.truthy(steps) ? steps : expectedNode.path("steps"));
        ArrayNode failures = Json.arr();
        ArrayNode warnings = Json.arr();

        boolean countsClosed = true;
        boolean referencesClosed = true;
        boolean orphanClosed = true;
        boolean vectorClosed = true;
        boolean sceneMetaClosed = true;
        boolean titlesClosed = true;
        boolean sceneFieldsClosed = true;
        boolean textsClosed = true;
        boolean edgePairsClosed = true;
        boolean nodesHashed = true;
        boolean scenesHashed = true;
        boolean textsHashed = true;
        boolean edgesHashed = true;
        boolean vectorScalarsClosed = true;
        boolean vectorFreshnessClosed = true;
        boolean idSetsClosed = true;
        boolean propsClosed = true;
        String contentMode = options != null && options.contentMode() != null
                && CONTENT_MODES.contains(options.contentMode())
                ? options.contentMode() : ContentCheck.contentMode(null);
        String leafMode = options != null && "warn".equals(options.leafStrict()) ? "warn"
                : (options != null && "fail".equals(options.leafStrict()) ? "fail" : leafStrictMode(null));
        JsonNode sceneFieldKeys = options == null ? null : options.sceneFieldKeys();
        String hashModeValue = mode(options == null ? null : options.hashMode(), hashMode(null));
        String idSetModeValue = mode(options == null ? null : options.idSetMode(), idSetMode(null));
        String vectorScalarsModeValue =
                mode(options == null ? null : options.vectorScalarsMode(), vectorScalarsMode(null));
        String vectorFreshnessModeValue =
                mode(options == null ? null : options.vectorFreshnessMode(), vectorFreshnessMode(null));
        String propsModeValue = mode(options == null ? null : options.propsMode(), propsMode(null));
        ActualSide side = sideValue == null ? ActualSide.none() : sideValue;

        if (JsonValues.truthy(effectiveSteps.get("tree"))) {
            JsonNode nodes = truthyOrEmpty(effectiveActual.get("nodes"));
            double actualTotal = orZero(nodes.get("total"));
            if (actualTotal != orZero(expectedNode.path("nodes").get("total"))) {
                countsClosed = false;
                failures.add("FunctionNode=" + num(actualTotal) + "/" + num(expectedNode.path("nodes").get("total")));
            }
            for (String type : TREE_TYPES) {
                double value = orZero(nodes.path("byType").get(type));
                JsonNode want = expectedNode.path("nodes").path("byType").get(type);
                if (value != number(want)) {
                    countsClosed = false;
                    failures.add(type + "=" + num(value) + "/" + num(want));
                }
            }
            JsonNode actualEdges = truthyOrEmpty(effectiveActual.get("edges"));
            for (String[] check : EDGE_CHECKS) {
                double value = orZero(actualEdges.get(check[0]));
                JsonNode want = expectedNode.path("edges").get(check[0]);
                if (value != number(want)) {
                    countsClosed = false;
                    failures.add(check[1] + "=" + num(value) + "/" + num(want));
                }
            }
            double orphans = orZero(effectiveActual.get("orphans"));
            if (orphans != 0) {
                orphanClosed = false;
                failures.add("孤儿=" + num(orphans));
            }
            // 边属性闭合：期望值与实际值逐字段比对（空值不写入，口径与行构建一致）
            JsonNode expectedProps = truthyOrEmpty(expectedNode.get("edgeProps"));
            JsonNode actualProps = truthyOrEmpty(effectiveActual.get("edgeProps"));
            for (String prop : JsonValues.jsObjectKeys(fieldNames(expectedProps))) {
                double want = orZero(expectedProps.get(prop));
                double got = orZero(actualProps.get(prop));
                if (got != want) {
                    countsClosed = false;
                    failures.add("边属性 " + prop + "=" + num(got) + "/" + num(want));
                }
            }
            double edgeSkipped = number(expectedNode.path("integrity").get("edgeSkipped"));
            if (edgeSkipped > 0) {
                countsClosed = false;
                failures.add("跳过HAS_CHILD=" + num(edgeSkipped));
            }
            JsonNode relationSkipped = expectedNode.path("integrity").path("relationSkipped");
            for (String type : JsonValues.jsObjectKeys(fieldNames(relationSkipped))) {
                double skipped = orZero(relationSkipped.get(type));
                if (skipped > 0) {
                    countsClosed = false;
                    failures.add("跳过关系=" + type + ":" + num(skipped));
                }
            }
        }

        if (JsonValues.truthy(effectiveSteps.get("vectors"))) {
            JsonNode vectors = truthyOrEmpty(effectiveActual.get("vectors"));
            for (String[] check : VECTOR_CHECKS) {
                double value = orZero(vectors.get(check[0]));
                JsonNode want = expectedNode.path("vectors").get(check[0]);
                if (value != number(want)) {
                    countsClosed = false;
                    failures.add(check[1] + "=" + num(value) + "/" + num(want));
                }
            }
            JsonNode leafAnchors = vectors.get("leafAnchors");
            if (leafAnchors != null && !leafAnchors.isMissingNode()) {
                double got = number(leafAnchors);
                JsonNode want = expectedNode.path("vectors").get("leafAnchors");
                String message = "FunctionLeaf=" + num(got) + "/" + num(want);
                if (got < number(want)) {
                    // 少写必须失败：场景锚点缺失会直接导致检索缺路
                    countsClosed = false;
                    failures.add(message);
                } else if (got > number(want)) {
                    // 多出多为历史残留标签；按灰度决定是否阻断
                    if ("fail".equals(leafMode)) {
                        countsClosed = false;
                        failures.add(message);
                    } else {
                        warnings.add("[FunctionLeaf] " + message + "（CLOSURE_STRICT_LEAF=warn，未计入失败）");
                    }
                }
            }
            double missingEmbedding = orZero(vectors.get("missingEmbedding"));
            if (missingEmbedding > 0) {
                countsClosed = false;
                failures.add("缺向量=" + num(missingEmbedding));
            }

            JsonNode references = truthyOrEmpty(effectiveActual.get("references"));
            for (String[] check : REFERENCE_CHECKS) {
                double value = countOf(references.get(check[0]));
                if (value > 0) {
                    referencesClosed = false;
                    failures.add(check[1] + "=" + num(value));
                }
            }

            if (JsonValues.truthy(effectiveActual.get("vector"))
                    && orZero(effectiveActual.path("vector").get("count"))
                    != number(expectedNode.path("vectors").get("hasText"))) {
                vectorClosed = false;
                double count = orZero(effectiveActual.path("vector").get("count"));
                failures.add("向量=" + num(count) + "/" + num(expectedNode.path("vectors").get("hasText")));
            }
            if (orZero(vectors.get("embeddingDimMismatch")) > 0) {
                vectorClosed = false;
                failures.add("向量维度不一致=" + num(orZero(vectors.get("embeddingDimMismatch"))));
            }
        }

        // 标题内容校验：计数全对但值错，是增量同步最隐蔽的一类残留
        // （上游实测某库有 19 条 Scene.title 为空/旧值，所有计数校验都通过）。
        if (JsonValues.truthy(expectedNode.get("titles")) && JsonValues.truthy(effectiveActual.get("titles"))) {
            ObjectNode titleCheck = ContentCheck.compareTitles(expectedNode.get("titles"), effectiveActual.get("titles"));
            if (!titleCheck.get("ok").booleanValue()) {
                titlesClosed = false;
                failures.addAll((ArrayNode) titleCheck.get("failures"));
            }
        }

        // Scene 字段 / SceneText 文本 / 关系边端点身份：按灰度决定计入失败还是只告警
        if (!"skip".equals(contentMode) && JsonValues.truthy(expectedNode.get("content"))) {
            if (JsonValues.truthy(effectiveActual.get("sceneFields"))) {
                ObjectNode sceneCheck = ContentCheck.compareSceneFields(
                        expected.scenes(), effectiveActual.get("sceneFields"), sceneFieldKeys);
                if (!sceneCheck.get("ok").booleanValue()) {
                    sceneFieldsClosed = false;
                    recordContent(sceneCheck, contentMode, failures, warnings);
                }
            }
            if (JsonValues.truthy(effectiveActual.get("texts"))) {
                ObjectNode textCheck = ContentCheck.compareTexts(
                        expected.texts(), effectiveActual.get("texts"));
                if (!textCheck.get("ok").booleanValue()) {
                    textsClosed = false;
                    recordContent(textCheck, contentMode, failures, warnings);
                }
            }
            // 关系/层级边端点身份：数量相等但端点对调/挂错时，计数校验发现不了
            if (JsonValues.truthy(expectedNode.get("edgePairs")) && JsonValues.truthy(effectiveActual.get("edgePairs"))) {
                Set<String> expectedSet = pairSet(expectedNode.get("edgePairs"));
                Set<String> actualSet = pairSet(effectiveActual.get("edgePairs"));
                List<String> missing = new ArrayList<>();
                for (String key : expectedSet) {
                    if (!actualSet.contains(key)) {
                        missing.add(key);
                    }
                }
                List<String> extra = new ArrayList<>();
                for (String key : actualSet) {
                    if (!expectedSet.contains(key)) {
                        extra.add(key);
                    }
                }
                if (!missing.isEmpty() || !extra.isEmpty()) {
                    edgePairsClosed = false;
                    StringBuilder message = new StringBuilder("关系边端点不一致：缺失=")
                            .append(missing.size()).append("，多余=").append(extra.size());
                    if (!missing.isEmpty()) {
                        message.append("；缺失样例 ").append(pairSample(missing));
                    }
                    if (!extra.isEmpty()) {
                        message.append("；多余样例 ").append(pairSample(extra));
                    }
                    recordContent(message.toString(), contentMode, failures, warnings);
                }
            }
        }

        // 挂载边端点校验：HAS_SCENE 必须由 Scene.leaf_ref 指向的节点发出
        if (orZero(effectiveActual.get("hasSceneAnchorMismatch")) > 0) {
            referencesClosed = false;
            failures.add("HAS_SCENE 端点不一致=" + num(orZero(effectiveActual.get("hasSceneAnchorMismatch"))));
        }

        // 挂载边端点校验：HAS_TEXT 必须由 SceneText.scene_ref 指向的 Scene 发出
        if (orZero(effectiveActual.get("hasTextAnchorMismatch")) > 0) {
            referencesClosed = false;
            failures.add("HAS_TEXT 端点不一致=" + num(orZero(effectiveActual.get("hasTextAnchorMismatch"))));
        }

        if (JsonValues.truthy(effectiveSteps.get("sceneMeta")) && JsonValues.truthy(expectedNode.get("sceneMeta"))) {
            JsonNode sceneMeta = truthyOrEmpty(effectiveActual.get("sceneMeta"));
            double wantScenes = number(expectedNode.path("sceneMeta").get("scenes"));
            // 文档无场景元数据时不做场景数比对（仅比对各字段计数为 0），避免与「仅向量图」口径互相干扰
            if (wantScenes > 0 && orZero(sceneMeta.get("scenes")) != wantScenes) {
                sceneMetaClosed = false;
                failures.add("场景元数据=" + num(orZero(sceneMeta.get("scenes"))) + "/" + num(wantScenes));
            }
            JsonNode actualFields = truthyOrEmpty(sceneMeta.get("fields"));
            JsonNode expectedFields = expectedNode.path("sceneMeta").path("fields");
            for (String prop : JsonValues.jsObjectKeys(fieldNames(expectedFields))) {
                double want = orZero(expectedFields.get(prop));
                double got = orZero(actualFields.get(prop));
                if (got != want) {
                    sceneMetaClosed = false;
                    failures.add("场景字段 " + prop + "=" + num(got) + "/" + num(want));
                }
            }
        }

        // ── 逐 ID 内容哈希（§5.2）──
        // 计数/标题全对也可能「A 的字段写到 B 上」，哈希比对直接回答「每个 ID 的每个白名单字段是否等于目标值」。
        ObjectNode hashesSummary = null;
        ObjectNode idSetsSummary = null;
        ObjectNode vectorStoreSummary = null;
        ObjectNode propsSummary = null;
        ClosureHash.Bundle expectedHash = expected.hash();
        boolean doTree = JsonValues.truthy(effectiveSteps.get("tree"));
        boolean doVectors = JsonValues.truthy(effectiveSteps.get("vectors"));
        if (!"off".equals(hashModeValue) && expectedHash != null && expectedHash.hashes() != null
                && side.hashes() != null) {
            hashesSummary = Json.obj();
            Map<String, Boolean> flags = new LinkedHashMap<>();
            List<String[]> checks = new ArrayList<>();
            if (doTree) {
                checks.add(new String[]{"nodes", "FunctionNode"});
                checks.add(new String[]{"edges", "关系边"});
            }
            if (doVectors) {
                checks.add(new String[]{"scenes", "Scene"});
                checks.add(new String[]{"texts", "SceneText"});
            }
            for (String[] item : checks) {
                ClosureHash.CategoryCheck check = ClosureHash.compareHashCategory(
                        hashCategory(expectedHash.hashes(), expectedHash.records(), item[0]),
                        hashCategory(side.hashes(), side.hashRecords(), item[0]), HASH_SAMPLE_LIMIT);
                flags.put(item[0], check.diff().ok());
                ObjectNode category = Json.obj();
                category.put("checked", check.checked());
                category.put("mismatch", check.diff().mismatched().size());
                category.put("missing", check.diff().missing().size());
                category.put("extra", check.diff().extra().size());
                setDigest(category, "digestExpected", expectedHash.digests(), item[0]);
                setDigest(category, "digestActual", side.hashDigests(), item[0]);
                hashesSummary.set(item[0], category);
                if (!check.diff().ok()) {
                    String message = formatHashIssue(item[1], check);
                    if ("fail".equals(hashModeValue)) {
                        failures.add(message);
                    } else {
                        warnings.add("[哈希] " + message);
                    }
                }
            }
            if (doTree) {
                nodesHashed = !Boolean.FALSE.equals(flags.get("nodes"));
                edgesHashed = !Boolean.FALSE.equals(flags.get("edges"));
            }
            if (doVectors) {
                scenesHashed = !Boolean.FALSE.equals(flags.get("scenes"));
                textsHashed = !Boolean.FALSE.equals(flags.get("texts"));
            }
        }

        // ── ID 集合相等（§5.5）──
        // 哈希已隐含该信息，这里单独给出「缺失/多余」计数，便于前端在关闭哈希时仍能看到集合级差异。
        if (!"off".equals(idSetModeValue) && expectedHash != null && expectedHash.idSets() != null
                && side.idSets() != null) {
            idSetsSummary = Json.obj();
            List<String> categories = new ArrayList<>();
            if (doTree) {
                categories.add("nodes");
                categories.add("edges");
            }
            if (doVectors) {
                categories.add("scenes");
                categories.add("texts");
            }
            for (String key : categories) {
                List<String> want = idList(expectedHash.idSets().get(key));
                List<String> got = idList(side.idSets().get(key));
                Set<String> gotSet = new LinkedHashSet<>(got);
                Set<String> wantSet = new LinkedHashSet<>(want);
                List<String> missing = new ArrayList<>();
                for (String id : want) {
                    if (!gotSet.contains(id)) {
                        missing.add(id);
                    }
                }
                List<String> extra = new ArrayList<>();
                for (String id : got) {
                    if (!wantSet.contains(id)) {
                        extra.add(id);
                    }
                }
                ObjectNode category = Json.obj();
                category.put("missing", missing.size());
                category.put("extra", extra.size());
                category.set("missingSamples", sampleArray(missing));
                category.set("extraSamples", sampleArray(extra));
                idSetsSummary.set(key, category);
                if (!missing.isEmpty() || !extra.isEmpty()) {
                    idSetsClosed = false;
                    // 哈希开启时缺失/多余已由哈希消息覆盖，避免重复告警
                    if ("off".equals(hashModeValue)) {
                        String message = key + " ID 集合不一致：缺失=" + missing.size() + "，多余=" + extra.size();
                        if ("fail".equals(idSetModeValue)) {
                            failures.add("[ID集合] " + message);
                        } else {
                            warnings.add("[ID集合] " + message);
                        }
                    }
                }
            }
        }

        // ── 向量库闭合（§5.3 / §5.4）──：标量/文本逐 pk 比对 + 向量抽样新鲜度
        if (doVectors && JsonValues.truthy(effectiveActual.get("vectorStore"))) {
            JsonNode vs = effectiveActual.get("vectorStore");
            int missingPks = sizeOf(vs.get("missingPks"));
            int extraPks = sizeOf(vs.get("extraPks"));
            double scalarMismatch = orZero(vs.path("scalars").get("mismatch"));
            double textMismatch = orZero(vs.get("textMismatch"));
            if (!"off".equals(vectorScalarsModeValue)) {
                if (missingPks > 0 || extraPks > 0) {
                    vectorScalarsClosed = false;
                    String message = "pk 集合不一致：缺失=" + missingPks + "，多余=" + extraPks
                            + (vs.get("expected") != null && !vs.get("expected").isMissingNode()
                            ? "（期望 " + num(vs.get("expected")) + " / 库内 " + num(vs.get("count")) + "）" : "");
                    if ("fail".equals(vectorScalarsModeValue)) {
                        failures.add(message);
                    } else {
                        warnings.add("[向量库] " + message);
                    }
                }
                if (scalarMismatch != 0d) {
                    vectorScalarsClosed = false;
                    List<String> samples = new ArrayList<>();
                    for (JsonNode sample : iterable(vs.path("scalars").get("samples"))) {
                        samples.add(JsonValues.jsString(sample.get("pk"))
                                + "：field=" + JsonValues.jsString(sample.get("field"))
                                + " 期望「" + JsonValues.jsString(sample.get("expected"))
                                + "」实际「" + JsonValues.jsString(sample.get("actual")) + "」");
                    }
                    String message = "标量不一致=" + num(scalarMismatch)
                            + (textMismatch != 0d ? "（其中文本不一致 " + num(textMismatch) + "）" : "")
                            + (!samples.isEmpty() ? "；样例 " + String.join("；", samples) : "");
                    if ("fail".equals(vectorScalarsModeValue)) {
                        failures.add(message);
                    } else {
                        warnings.add("[向量库] " + message);
                    }
                }
            }
            JsonNode freshness = vs.get("freshness");
            if (!"off".equals(vectorFreshnessModeValue) && JsonValues.truthy(freshness)) {
                String cosine = freshness.get("minCosine") != null && !freshness.get("minCosine").isNull()
                        && !freshness.get("minCosine").isMissingNode()
                        ? "（最低余弦 " + num(freshness.get("minCosine")) + "）" : "";
                if (orZero(freshness.get("fail")) > 0) {
                    vectorFreshnessClosed = false;
                    String message = "向量抽样不一致=" + num(freshness.get("fail")) + "/"
                            + num(freshness.get("sampled")) + cosine;
                    if ("fail".equals(vectorFreshnessModeValue)) {
                        failures.add("[向量新鲜度] " + message);
                    } else {
                        warnings.add("[向量新鲜度] " + message);
                    }
                } else if (orZero(freshness.get("warn")) > 0) {
                    warnings.add("[向量新鲜度] 抽样近似=" + num(freshness.get("warn")) + "/"
                            + num(freshness.get("sampled")) + cosine);
                }
            }
            vectorStoreSummary = Json.obj();
            copyIfPresent(vectorStoreSummary, "count", vs.get("count"));
            copyIfPresent(vectorStoreSummary, "expected", vs.get("expected"));
            vectorStoreSummary.put("missingPks", missingPks);
            vectorStoreSummary.put("extraPks", extraPks);
            Json.putNumber(vectorStoreSummary, "textMismatch", textMismatch);
            ObjectNode scalars = Json.obj();
            Json.putNumber(scalars, "mismatch", scalarMismatch);
            scalars.set("samples", vs.path("scalars").has("samples")
                    ? vs.path("scalars").get("samples").deepCopy() : Json.arr());
            vectorStoreSummary.set("scalars", scalars);
            vectorStoreSummary.set("freshness", JsonValues.truthy(freshness)
                    ? freshness.deepCopy() : NullNode.getInstance());
            vectorStoreSummary.set("schemaExtra", JsonValues.isArray(vs.get("schemaExtra"))
                    ? vs.get("schemaExtra").deepCopy() : Json.arr());
        }

        // ── 多余属性检测（§5.6）──
        // 哈希只能证明「应有字段都对」，这里补反向证明「没有多出来的字段」。
        // 只有 propKeys 被后端采集时才检查，保证未接入的后端/mock 不会误报。
        if (!"off".equals(propsModeValue)) {
            List<String[]> categories = new ArrayList<>();
            if (doTree) {
                categories.add(new String[]{"nodes", "FunctionNode"});
                categories.add(new String[]{"edges", "关系边"});
            }
            if (doVectors) {
                categories.add(new String[]{"scenes", "Scene"});
                categories.add(new String[]{"texts", "SceneText"});
            }
            JsonNode allowed = truthyOrEmpty(expectedNode.get("propAllowed"));
            JsonNode actualKeys = side.propKeys() == null ? Json.obj() : side.propKeys();
            propsSummary = Json.obj();
            for (String[] item : categories) {
                JsonNode keySet = actualKeys.get(item[0]);
                if (keySet == null || keySet.isMissingNode() || keySet.isNull()) {
                    continue;
                }
                ClosureHash.ExtraProps check = ClosureHash.countExtraProps(keySet,
                        new LinkedHashSet<>(stringList(allowed.get(item[0]))), PROP_SAMPLE_LIMIT);
                ObjectNode category = Json.obj();
                category.put("checked", check.checked());
                category.set("extra", check.extra().deepCopy());
                category.set("samples", check.samples().deepCopy());
                propsSummary.set(item[0], category);
                if (!check.ok()) {
                    propsClosed = false;
                    List<String> detail = new ArrayList<>();
                    for (JsonNode extra : check.extra()) {
                        detail.add(JsonValues.jsString(extra.get("key")) + "=" + num(extra.get("count")));
                    }
                    String message = "多余属性：" + item[1] + "." + String.join("、", detail);
                    if ("fail".equals(propsModeValue)) {
                        failures.add(message);
                    } else {
                        warnings.add("[多余属性] " + message);
                    }
                }
            }
            // Milvus 的「多余属性」是 schema 字段漂移，不与顶点 key 同口径，单独汇总
            JsonNode schemaExtra = effectiveActual.path("vectorStore").get("schemaExtra");
            if (JsonValues.isArray(schemaExtra) && !schemaExtra.isEmpty()) {
                propsClosed = false;
                ObjectNode category = Json.obj();
                category.put("checked", 1);
                ArrayNode extra = Json.arr();
                List<String> names = new ArrayList<>();
                for (JsonNode name : schemaExtra) {
                    ObjectNode item = Json.obj();
                    item.put("key", JsonValues.jsString(name));
                    item.put("count", 1);
                    extra.add(item);
                    names.add(JsonValues.jsString(name) + "=1");
                }
                category.set("extra", extra);
                category.set("samples", Json.arr());
                propsSummary.set("vectorStore", category);
                String message = "多余属性：Milvus." + String.join("、", names);
                if ("fail".equals(propsModeValue)) {
                    failures.add(message);
                } else {
                    warnings.add("[多余属性] " + message);
                }
            }
        }

        JsonNode ignored = expectedNode.path("integrity").path("ignoredEdgesByType");
        for (String type : JsonValues.jsObjectKeys(fieldNames(ignored))) {
            double count = orZero(ignored.get(type));
            if (count > 0) {
                warnings.add("边类型 " + type + "=" + num(count) + " 条未部署（后端不支持）");
            }
        }

        ObjectNode result = Json.obj();
        result.put("ok", countsClosed && referencesClosed && orphanClosed && vectorClosed && sceneMetaClosed
                && titlesClosed
                && (!"fail".equals(hashModeValue) || (nodesHashed && scenesHashed && textsHashed && edgesHashed))
                && (!"fail".equals(idSetModeValue) || idSetsClosed)
                && (!"fail".equals(vectorScalarsModeValue) || vectorScalarsClosed)
                && (!"fail".equals(vectorFreshnessModeValue) || vectorFreshnessClosed)
                && (!"fail".equals(propsModeValue) || propsClosed)
                && (!"fail".equals(contentMode) || (sceneFieldsClosed && textsClosed && edgePairsClosed)));
        result.put("countsClosed", countsClosed);
        result.put("referencesClosed", referencesClosed);
        result.put("orphanClosed", orphanClosed);
        result.put("vectorClosed", vectorClosed);
        result.put("sceneMetaClosed", sceneMetaClosed);
        result.put("titlesClosed", titlesClosed);
        result.put("sceneFieldsClosed", sceneFieldsClosed);
        result.put("textsClosed", textsClosed);
        result.put("edgePairsClosed", edgePairsClosed);
        result.put("nodesHashed", nodesHashed);
        result.put("scenesHashed", scenesHashed);
        result.put("textsHashed", textsHashed);
        result.put("edgesHashed", edgesHashed);
        result.put("idSetsClosed", idSetsClosed);
        result.put("vectorScalarsClosed", vectorScalarsClosed);
        result.put("vectorFreshnessClosed", vectorFreshnessClosed);
        result.put("propsClosed", propsClosed);
        setOrNull(result, "hashes", hashesSummary);
        setOrNull(result, "idSets", idSetsSummary);
        setOrNull(result, "vectorStore", vectorStoreSummary);
        setOrNull(result, "props", propsSummary);
        // Node：const expectedOut = Object.assign({}, expected); delete expectedOut.hashRecords/hashes/
        // hashDigests/hashIdSets —— 逐 ID 大对象不进摘要，hashFields 保留。
        ObjectNode expectedOut = expectedNode.deepCopy();
        expectedOut.remove("hashRecords");
        expectedOut.remove("hashes");
        expectedOut.remove("hashDigests");
        expectedOut.remove("hashIdSets");
        result.set("expected", expectedOut);
        result.set("actual", effectiveActual.deepCopy());
        result.set("failures", failures);
        result.set("warnings", warnings);
        return result;
    }

    // ── 内容级校验的小工具 ──

    /**
     * {@code recordContent}：内容级偏差在 {@code fail} 档计入失败，其余档只告警（前缀 {@code [内容] }）。
     */
    /**
     * {@code {nodes:{},scenes:{},texts:{},edges:{}}}：Node 侧这四类的值是 {@code Map} / {@code Set}，
     * {@code JSON.stringify} 一律渲染成空对象——键必须在、内容必须空，两者都是契约的一部分。
     */
    private static ObjectNode opaqueCategoryMap() {
        ObjectNode out = Json.obj();
        for (String category : List.of("nodes", "scenes", "texts", "edges")) {
            out.set(category, Json.obj());
        }
        return out;
    }

    private static void recordContent(ObjectNode check, String contentMode, ArrayNode failures, ArrayNode warnings) {
        for (JsonNode message : iterable(check.get("failures"))) {
            recordContent(JsonValues.jsString(message), contentMode, failures, warnings);
        }
    }

    private static void recordContent(String message, String contentMode, ArrayNode failures, ArrayNode warnings) {
        if ("fail".equals(contentMode)) {
            failures.add(message);
        } else {
            warnings.add("[内容] " + message);
        }
    }

    /** {@code new Set(list)}：去重且保留插入序（样例要取「前 3 条」，顺序即库内读回序）。 */
    private static Set<String> pairSet(JsonNode list) {
        Set<String> set = new LinkedHashSet<>();
        for (JsonNode item : iterable(list)) {
            set.add(JsonValues.jsString(item));
        }
        return set;
    }

    /** {@code list.slice(0, 3).map((key) => key.replace(/::/g, ' → ')).join('、')}。 */
    private static String pairSample(List<String> list) {
        List<String> parts = new ArrayList<>();
        for (int index = 0; index < list.size() && index < 3; index += 1) {
            parts.add(list.get(index).replace("::", " → "));
        }
        return String.join("、", parts);
    }

    // ── JS 语义小工具 ──

    /** {@code Object.assign({vectors:true, tree:true}, source)}：键序 vectors → tree → source 的其余键。 */
    private static ObjectNode mergeSteps(JsonNode source) {
        ObjectNode result = Json.obj();
        result.put("vectors", true);
        result.put("tree", true);
        if (JsonValues.isObject(source)) {
            source.fields().forEachRemaining(entry -> result.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        return result;
    }

    /** {@code Number(x || 0)}：falsy 直接归零，其余照 {@code Number()}（可能是 NaN）。 */
    private static double orZero(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsNumber(value) : 0d;
    }

    /** 直接 {@code Number(x)}（不做 falsy 回落），用于读期望值。 */
    private static double number(JsonNode value) {
        return JsonValues.jsNumber(value);
    }

    /** {@code Array.isArray(v) ? v.length : Number(v || 0)}。 */
    private static double countOf(JsonNode value) {
        return JsonValues.isArray(value) ? value.size() : orZero(value);
    }

    /** 模板字符串里的数字插值。 */
    private static String num(double value) {
        return JsNumbers.toString(value);
    }

    private static String num(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        return JsNumbers.toString(JsonValues.jsNumber(value));
    }

    /** Node 的 {@code args.xxxMode || xxxMode()}：显式入参优先，空串按未配处理。 */
    private static String mode(String explicit, String fallback) {
        return explicit == null || explicit.isEmpty() ? fallback : explicit;
    }

    /** 取一类实体的 {@code {hashes, records}}，供 {@link ClosureHash#compareHashCategory} 消费。 */
    private static ObjectNode hashCategory(JsonNode hashes, JsonNode records, String key) {
        ObjectNode category = Json.obj();
        category.set("hashes", hashes == null || hashes.get(key) == null
                ? NullNode.getInstance() : hashes.get(key));
        category.set("records", records == null || records.get(key) == null
                ? NullNode.getInstance() : records.get(key));
        return category;
    }

    /** {@code (digests && digests[key]) || null}。 */
    private static void setDigest(ObjectNode target, String field, JsonNode digests, String key) {
        JsonNode value = digests == null ? null : digests.get(key);
        if (value == null || value.isMissingNode() || !JsonValues.truthy(value)) {
            target.putNull(field);
        } else {
            target.set(field, value);
        }
    }

    /** ID 集合（Node 侧是 {@code Set}，Java 侧统一是字符串数组）。 */
    private static List<String> idList(JsonNode value) {
        List<String> ids = new ArrayList<>();
        for (JsonNode id : iterable(value)) {
            ids.add(JsonValues.jsString(id));
        }
        return ids;
    }

    private static List<String> stringList(JsonNode value) {
        return idList(value);
    }

    /** {@code list.slice(0, 5)} 的数组形态。 */
    private static ArrayNode sampleArray(List<String> values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            if (array.size() >= HASH_SAMPLE_LIMIT) {
                break;
            }
            array.add(value);
        }
        return array;
    }

    /** {@code (x || []).length}。 */
    private static int sizeOf(JsonNode value) {
        return JsonValues.isArray(value) ? value.size() : 0;
    }

    /** JS 的对象字面量口径：值为 {@code undefined} 时键整个不出现。 */
    private static void copyIfPresent(ObjectNode target, String field, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(field, value.deepCopy());
        }
    }

    private static int length(JsonNode value) {
        return JsonValues.isArray(value) ? value.size() : 0;
    }

    private static int countType(ArrayNode relations, String type) {
        int count = 0;
        for (JsonNode row : relations) {
            JsonNode typeNode = row.get("type");
            if (typeNode != null && typeNode.isTextual() && type.equals(typeNode.textValue())) {
                count += 1;
            }
        }
        return count;
    }

    private static JsonNode truthyOrEmpty(JsonNode value) {
        return JsonValues.isObject(value) ? value : Json.obj();
    }

    private static ObjectNode shallowCopyObject(JsonNode value) {
        ObjectNode copy = Json.obj();
        if (JsonValues.isObject(value)) {
            value.fields().forEachRemaining(entry -> copy.set(entry.getKey(), entry.getValue().deepCopy()));
        }
        return copy;
    }

    /** JS 的 {@code null}（不是 {@code undefined}）：这四个键在产物里始终存在。 */
    private static void setOrNull(ObjectNode target, String field, ObjectNode value) {
        target.set(field, value == null ? NullNode.getInstance() : value);
    }

    private static Iterable<JsonNode> iterable(JsonNode value) {
        return JsonValues.isArray(value) ? value : List.of();
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        if (object != null && object.isObject()) {
            object.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }
}
