package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 部署内容比对（纯函数）：节点/场景标题、Scene 业务字段、SceneText 文本。
 *
 * <p>移植自 {@code tools/graph-backend/content-check.js}（上游 commit {@code 7b1d6c1}）。
 * 与闭合校验的分工：
 * <ul>
 *   <li>{@link DeployClosure} 负责「数量 + 引用 + 内容」的统一判定与失败口径；</li>
 *   <li>本类只负责「期望怎么构建」「库里的实际值怎么比」，两后端与增量预演共用，
 *       避免三个调用点各写一套比较口径。</li>
 * </ul>
 *
 * <p>只做值比较，不依赖任何数据库驱动，可被预演接口安全调用。
 *
 * <p>Node 侧的 {@code Map<string, …>} 在 Java 侧一律用 {@link ObjectNode} 承载：
 * Jackson 的对象节点就是插入有序的 {@code LinkedHashMap}，与 JS {@code Map} 的迭代序一致，
 * 而「样例只取前 5 条」「失败信息按字段序拼接」都依赖这个顺序。
 *
 * <p>失败文案是<b>面向运维的中文串</b>，会原样进部署进度、审计日志与预演响应，
 * 因此逐字复刻、不做「更好的措辞」改写。
 */
public final class ContentCheck {

    /** {@code compareSceneFields} 未给字段白名单时的默认比对范围（HugeGraph 口径，无 leaf_key）。 */
    private static final List<String> DEFAULT_SCENE_FIELDS = List.of("scene_type", "scene_index", "leaf_ref");

    /** 标题比对的两侧：{@code node} = FunctionNode.title，{@code scene} = Scene.title。 */
    private static final List<String> TITLE_KINDS = List.of("node", "scene");

    /** 样例条数上限（Node 侧到处都是 {@code slice(0, 5)}，改一处就会让预演响应漂）。 */
    private static final int SAMPLE_LIMIT = 5;

    /** 失败信息里的样例条数上限（比 {@code samples} 更短，只为让一行日志可读）。 */
    private static final int FAILURE_SAMPLE_LIMIT = 3;

    /** {@code trunc} 的截断长度。 */
    private static final int TRUNC_LIMIT = 160;

    private ContentCheck() {
    }

    /**
     * {@link #buildExpectedContent} 的产物。
     *
     * <p>Node 侧 {@code scenes} / {@code texts} 是 {@code Map}，而 {@code JSON.stringify(new Map(…))}
     * 恒为 <code>{}</code>——条目只活在内存里，永远不会出现在部署摘要、审计日志或预演响应中。
     * Java 用 {@link ObjectNode} 承载同样的插入有序映射，如果直接挂进 {@code json}，
     * 序列化就会比 Node 多出成千上万个场景/文本条目（对拍必红，接口契约也会漂）。
     * 因此这里把「可序列化的视图」与「内存里的映射」拆开：
     * <ul>
     *   <li>{@link #json()}：{@code {titles, scenes:{}, texts:{}, rootIds}}，与 Node 逐字节相同；</li>
     *   <li>{@link #scenes()} / {@link #texts()}：真实条目，只喂给 {@link #compareSceneFields}
     *       与 {@link #compareTexts}。</li>
     * </ul>
     *
     * @param json   可序列化视图（{@code scenes} / {@code texts} 恒为空对象）
     * @param scenes 场景 id → {@code {scene_type, scene_index, leaf_ref[, leaf_key]}}
     * @param texts  文本 id → 文本内容
     */
    public record ExpectedContent(ObjectNode json, ObjectNode scenes, ObjectNode texts) {

        /** 期望标题：{@code {node:[…], scene:[…]}}。 */
        public JsonNode titles() {
            return json.path("titles");
        }

        /** 期望 ROOT 顶点 id 列表（孤儿判定用它豁免）。 */
        public JsonNode rootIds() {
            return json.path("rootIds");
        }
    }

    /**
     * 构建期望内容。
     *
     * @param tree       {@code buildTreeRows} 产物（节点标题 + ROOT id），可为 null
     * @param vectorRows {@code buildVectorRowsWithAnchors} 产物（场景标题/字段 + 文本）
     * @param sceneRows  {@code buildSceneRows} 产物（{@code leaf_key}，仅 Neo4j 有该属性）
     * @return {@link ExpectedContent}：{@code json} = {@code {titles:{node,scene}, scenes:{}, texts:{}, rootIds}}
     */
    public static ExpectedContent buildExpectedContent(JsonNode tree, JsonNode vectorRows, JsonNode sceneRows) {
        boolean hasTree = JsonValues.truthy(tree);
        ArrayNode nodeTitles = Json.arr();
        ArrayNode sceneTitles = Json.arr();
        if (hasTree) {
            for (JsonNode row : iterable(tree.path("leafRows"))) {
                if (JsonValues.truthy(row.get("title"))) {
                    nodeTitles.add(JsonValues.jsString(row.get("title")));
                }
            }
            for (JsonNode row : iterable(tree.path("treeRows"))) {
                if (JsonValues.truthy(row.get("name"))) {
                    nodeTitles.add(JsonValues.jsString(row.get("name")));
                }
            }
        }

        ObjectNode scenes = Json.obj();
        ObjectNode texts = Json.obj();
        // 场景标题按 sceneId 去重：一个场景通常有多条素材（别名/标题描述），
        // Scene.title 只有一份；逐素材累加会把期望放大成素材条数（实测 7521 vs 1894）。
        List<String> sceneTitleSeen = new ArrayList<>();
        for (JsonNode row : iterable(vectorRows)) {
            boolean hasSceneId = JsonValues.truthy(row.get("sceneId"));
            String sceneId = s(row.get("sceneId"));
            if (hasSceneId && JsonValues.truthy(row.get("leafTitle")) && !sceneTitleSeen.contains(sceneId)) {
                sceneTitleSeen.add(sceneId);
                sceneTitles.add(s(row.get("leafTitle")));
            }
            if (hasSceneId) {
                ObjectNode item = Json.obj();
                item.put("scene_type", s(row.get("sceneType")));
                Json.putNumber(item, "scene_index", n(row.get("sceneIndex")));
                item.put("leaf_ref", s(orFallback(row.get("leafRef"), row.get("leafId"))));
                scenes.set(sceneId, item);
            }
            if (JsonValues.truthy(row.get("textId"))) {
                texts.put(s(row.get("textId")), s(row.get("text")));
            }
        }
        for (JsonNode row : iterable(sceneRows)) {
            String id = s(row.get("sceneId"));
            if (id.isEmpty()) {
                continue;
            }
            JsonNode existing = scenes.get(id);
            if (JsonValues.isObject(existing)) {
                ((ObjectNode) existing).put("leaf_key", s(row.get("leafKey")));
            } else {
                ObjectNode item = Json.obj();
                item.put("scene_type", "");
                Json.putNumber(item, "scene_index", 0d);
                item.put("leaf_ref", "");
                item.put("leaf_key", s(row.get("leafKey")));
                scenes.set(id, item);
            }
        }

        ArrayNode rootIds = Json.arr();
        if (hasTree) {
            for (JsonNode row : iterable(tree.path("treeRows"))) {
                JsonNode type = row.get("type");
                if (type != null && type.isTextual() && "ROOT".equals(type.textValue())
                        && JsonValues.truthy(row.get("cypherId"))) {
                    rootIds.add(s(row.get("cypherId")));
                }
            }
        }

        ObjectNode titles = Json.obj();
        titles.set("node", nodeTitles);
        titles.set("scene", sceneTitles);
        // scenes / texts 在 Node 侧是 Map，JSON.stringify 恒为 {}：视图里放空对象，真身走 record 旁路。
        ObjectNode content = Json.obj();
        content.set("titles", titles);
        content.set("scenes", Json.obj());
        content.set("texts", Json.obj());
        content.set("rootIds", rootIds);
        return new ExpectedContent(content, scenes, texts);
    }

    /**
     * 多重集比较：返回缺失/多出的值（用于标题这类「只看值集合」的字段）。
     *
     * @return {@code {missing, extra, same}}；两个数组的元素序 = 各自首次出现的顺序
     */
    public static ObjectNode multisetDiff(JsonNode expected, JsonNode actual) {
        Map<String, Integer> balance = new LinkedHashMap<>();
        for (JsonNode value : iterable(expected)) {
            String key = s(value);
            balance.merge(key, 1, Integer::sum);
        }
        for (JsonNode value : iterable(actual)) {
            String key = s(value);
            balance.merge(key, -1, Integer::sum);
        }
        ArrayNode missing = Json.arr();
        ArrayNode extra = Json.arr();
        for (Map.Entry<String, Integer> entry : balance.entrySet()) {
            if (entry.getValue() > 0) {
                missing.add(entry.getKey());
            } else if (entry.getValue() < 0) {
                extra.add(entry.getKey());
            }
        }
        ObjectNode result = Json.obj();
        result.set("missing", missing);
        result.set("extra", extra);
        result.put("same", missing.isEmpty() && extra.isEmpty());
        return result;
    }

    /**
     * 标题比对：计数全对但值不同也能发现（增量同步最隐蔽的一类残留）。
     *
     * @return {@code {ok, failures, samples}}；{@code samples} 只含有偏差的那一侧
     */
    public static ObjectNode compareTitles(JsonNode expectedTitles, JsonNode actualTitles) {
        ArrayNode failures = Json.arr();
        ObjectNode samples = Json.obj();
        for (String kind : TITLE_KINDS) {
            JsonNode wantNode = expectedTitles == null ? null : expectedTitles.get(kind);
            JsonNode gotNode = actualTitles == null ? null : actualTitles.get(kind);
            if (!JsonValues.isArray(wantNode) || !JsonValues.isArray(gotNode)) {
                continue;
            }
            List<String> want = sortedStrings(wantNode);
            List<String> got = sortedStrings(gotNode);
            ObjectNode diff = diffOfLists(want, got);
            if (diff.get("same").booleanValue()) {
                continue;
            }
            String label = "node".equals(kind) ? "FunctionNode.title" : "Scene.title";
            ArrayNode missing = (ArrayNode) diff.get("missing");
            ArrayNode extra = (ArrayNode) diff.get("extra");
            StringBuilder message = new StringBuilder(label)
                    .append(" 不一致：库内 ").append(got.size())
                    .append(" / 期望 ").append(want.size());
            if (!missing.isEmpty()) {
                message.append("；缺失 ").append(quoteSample(missing));
            }
            if (!extra.isEmpty()) {
                message.append("；多出 ").append(quoteSample(extra));
            }
            failures.add(message.toString());
            ObjectNode sample = Json.obj();
            sample.set("missing", head(missing, SAMPLE_LIMIT));
            sample.set("extra", head(extra, SAMPLE_LIMIT));
            samples.set(kind, sample);
        }
        ObjectNode result = Json.obj();
        result.put("ok", failures.isEmpty());
        result.set("failures", failures);
        result.set("samples", samples);
        return result;
    }

    /**
     * 比较 Scene 业务字段。
     *
     * @param expectedScenes {@link #buildExpectedContent} 的 {@code scenes}
     * @param actualScenes   {@code [{id, scene_type, scene_index, leaf_ref, leaf_key?}]}
     * @param fields         需要比较的字段（后端支持范围不同：{@code leaf_key} 仅 Neo4j）；
     *                       null / 非数组时回落 {@link #DEFAULT_SCENE_FIELDS}
     * @return {@code {ok, failures, samples, fields}}
     */
    public static ObjectNode compareSceneFields(JsonNode expectedScenes, JsonNode actualScenes, JsonNode fields) {
        List<String> compareFields = fieldList(fields);
        ArrayNode failures = Json.arr();
        ObjectNode samples = Json.obj();
        ObjectNode fieldStats = Json.obj();
        if (!JsonValues.isObject(expectedScenes) || !JsonValues.isArray(actualScenes)) {
            return sceneFieldResult(true, failures, samples, fieldStats);
        }
        Map<String, JsonNode> actualById = new LinkedHashMap<>();
        for (JsonNode row : actualScenes) {
            String id = s(row == null ? null : row.get("id"));
            if (!id.isEmpty()) {
                actualById.put(id, row);
            }
        }
        Map<String, int[]> stats = new LinkedHashMap<>();
        for (String field : compareFields) {
            stats.put(field, new int[]{0, 0});
        }

        for (Map.Entry<String, JsonNode> entry : objectEntries(expectedScenes)) {
            String id = entry.getKey();
            JsonNode want = entry.getValue();
            JsonNode got = actualById.get(id);
            for (String field : compareFields) {
                // 该字段不在期望里（如无 sceneRows 时的 leaf_key）就不比较
                if (want == null || !want.has(field)) {
                    continue;
                }
                int[] stat = stats.get(field);
                if (stat == null) {
                    continue;
                }
                if (got == null) {
                    stat[1] += 1;
                    pushSample(samples, field, sampleItem(id, want.get(field), textNode("(场景不存在)")));
                    continue;
                }
                boolean numeric = "scene_index".equals(field);
                JsonNode actualValue = numeric ? numberNode(n(got.get(field))) : textNode(s(got.get(field)));
                JsonNode expectedValue = numeric ? numberNode(n(want.get(field))) : textNode(s(want.get(field)));
                if (!actualValue.equals(expectedValue)) {
                    stat[0] += 1;
                    pushSample(samples, field, sampleItem(id, expectedValue, actualValue));
                }
            }
        }
        for (String field : compareFields) {
            int[] stat = stats.get(field);
            int bad = stat[0] + stat[1];
            ObjectNode node = Json.obj();
            Json.putNumber(node, "mismatch", stat[0]);
            Json.putNumber(node, "missing", stat[1]);
            fieldStats.set(field, node);
            if (bad == 0) {
                continue;
            }
            failures.add("Scene." + field + " 不一致=" + bad + (stat[1] > 0 ? "（含缺失场景 " + stat[1] + "）" : ""));
        }
        return sceneFieldResult(failures.isEmpty(), failures, samples, fieldStats);
    }

    /**
     * 比较 SceneText 文本。
     *
     * @return {@code {ok, failures, mismatch, missing, extra, samples}}
     */
    public static ObjectNode compareTexts(JsonNode expectedTexts, JsonNode actualTexts) {
        ArrayNode failures = Json.arr();
        ArrayNode samples = Json.arr();
        if (!JsonValues.isObject(expectedTexts) || !JsonValues.isArray(actualTexts)) {
            return textResult(failures, samples, 0, 0, 0);
        }
        Map<String, String> actualById = new LinkedHashMap<>();
        for (JsonNode row : actualTexts) {
            String id = s(row == null ? null : row.get("id"));
            if (!id.isEmpty()) {
                actualById.put(id, s(row.get("text")));
            }
        }
        int mismatch = 0;
        int missing = 0;
        for (Map.Entry<String, JsonNode> entry : objectEntries(expectedTexts)) {
            String id = entry.getKey();
            String want = s(entry.getValue());
            if (!actualById.containsKey(id)) {
                missing += 1;
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(sampleItem(id, textNode(trunc(want)), textNode("(不存在)")));
                }
                continue;
            }
            String got = actualById.get(id);
            if (!got.equals(want)) {
                mismatch += 1;
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(sampleItem(id, textNode(trunc(want)), textNode(trunc(got))));
                }
            }
        }
        int extra = 0;
        for (String id : actualById.keySet()) {
            if (!expectedTexts.has(id)) {
                extra += 1;
            }
        }
        if (mismatch != 0 || missing != 0 || extra != 0) {
            failures.add("SceneText.text 不一致=" + mismatch + "，缺失=" + missing + "，多余=" + extra);
        }
        return textResult(failures, samples, mismatch, missing, extra);
    }

    /**
     * HAS_SCENE 端点自洽：{@code Scene.leaf_ref} 必须等于挂载该场景的 HAS_SCENE 边 OUT 顶点。
     *
     * <p>预演没有执行写入，只能校验库内自洽性；闭环部署时由后端用 Cypher 直接比对。
     *
     * @return {@code {ok, failures, mismatch, missing, samples}}
     */
    public static ObjectNode compareHasSceneAnchors(JsonNode rawScenes, JsonNode rawEdges) {
        Map<String, String> outByScene = new LinkedHashMap<>();
        for (JsonNode edge : iterable(rawEdges)) {
            if (!"HAS_SCENE".equals(upper(orFallback(edge == null ? null : edge.get("label"),
                    edge == null ? null : edge.get("type"))))) {
                continue;
            }
            String outId = endpointId(orFirst(edge, "OUT", "outV", "out"));
            String inId = endpointId(orFirst(edge, "IN", "inV", "in"));
            if (!outId.isEmpty() && !inId.isEmpty()) {
                outByScene.put(inId, outId);
            }
        }
        int mismatch = 0;
        int missing = 0;
        ArrayNode samples = Json.arr();
        for (JsonNode scene : iterable(rawScenes)) {
            String id = s(scene == null ? null : scene.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String leafRef = s(scene.get("leaf_ref"));
            if (!outByScene.containsKey(id)) {
                missing += 1;
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(sampleItem(id, textNode(leafRef), textNode("(无 HAS_SCENE 边)")));
                }
            } else if (!outByScene.get(id).equals(leafRef)) {
                mismatch += 1;
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(sampleItem(id, textNode(leafRef), textNode(outByScene.get(id))));
                }
            }
        }
        ArrayNode failures = Json.arr();
        if (missing != 0) {
            failures.add("HAS_SCENE 边缺失=" + missing);
        }
        if (mismatch != 0) {
            failures.add("HAS_SCENE 端点不一致=" + mismatch);
        }
        ObjectNode result = Json.obj();
        result.put("ok", failures.isEmpty());
        result.set("failures", failures);
        Json.putNumber(result, "mismatch", mismatch);
        Json.putNumber(result, "missing", missing);
        result.set("samples", samples);
        return result;
    }

    /**
     * 把服务器回读的原始集合归一成与期望同口径的实际内容。
     *
     * @param raw {@code {vertices|nodes, scenes, sceneTexts}}
     * @return {@code {titles:{node,scene}, sceneFields, texts}}
     */
    public static ObjectNode buildActualContent(JsonNode raw) {
        JsonNode source = JsonValues.isObject(raw) ? raw : Json.obj();
        JsonNode vertices = JsonValues.truthy(source.get("vertices"))
                ? source.get("vertices") : source.get("nodes");

        ArrayNode nodeTitles = Json.arr();
        for (JsonNode vertex : iterable(vertices)) {
            String title = s(orFallback(vertex == null ? null : vertex.get("title"),
                    vertex == null ? null : vertex.get("name")));
            if (!title.isEmpty()) {
                nodeTitles.add(title);
            }
        }

        ArrayNode sceneTitles = Json.arr();
        ArrayNode sceneFields = Json.arr();
        for (JsonNode scene : iterable(source.get("scenes"))) {
            String id = s(scene == null ? null : scene.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String title = s(scene.get("title"));
            if (!title.isEmpty()) {
                sceneTitles.add(title);
            }
            ObjectNode row = Json.obj();
            row.put("id", id);
            row.put("scene_type", s(scene.get("scene_type")));
            Json.putNumber(row, "scene_index", n(scene.get("scene_index")));
            row.put("leaf_ref", s(scene.get("leaf_ref")));
            // HugeGraph 没有 leaf_key；不参与比较时该字段会被 sceneFieldKeys 过滤掉
            row.put("leaf_key", s(scene.get("leaf_key")));
            sceneFields.add(row);
        }

        ArrayNode texts = Json.arr();
        for (JsonNode text : iterable(source.get("sceneTexts"))) {
            String id = s(text == null ? null : text.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            ObjectNode row = Json.obj();
            row.put("id", id);
            row.put("text", s(text.get("text")));
            texts.add(row);
        }

        ObjectNode titles = Json.obj();
        titles.set("node", nodeTitles);
        titles.set("scene", sceneTitles);
        ObjectNode actual = Json.obj();
        actual.set("titles", titles);
        actual.set("sceneFields", sceneFields);
        actual.set("texts", texts);
        return actual;
    }

    /**
     * 预演内容体检：期望（目标版本）vs 实际（服务器回读原始集合）。
     *
     * <p>与闭合校验共用同一套比较口径，但不涉及计数；结果只用于展示，<b>不阻断部署</b>。
     *
     * @param expected {@link #buildExpectedContent} 产物；null 等价于「没有期望」：
     *                 标题 / 场景字段 / 文本三段直接判 ok，HAS_SCENE 自洽性仍按库内数据校验
     * @param raw      {@code readServerBaseline} 回读的原始集合
     * @param options  {@code {sceneFields:[…]}} 后端支持的场景字段白名单
     * @return {@code {ok, titles, scenes, texts, hasSceneAnchor, failures, samples}}
     */
    public static ObjectNode compareContent(ExpectedContent expected, JsonNode raw, JsonNode options) {
        ObjectNode actual = buildActualContent(raw);
        // Node 侧写的是 expected && expected.titles / .scenes / .texts：期望缺失时传 null，
        // 三个 compare* 各自走「没有期望」的早退分支。传空对象会漂两处——
        // scenes 的 fields 会变成「每字段 0/0」而不是 {}，texts 会把库内文本全判成「多余」。
        boolean hasExpected = expected != null;
        ObjectNode titles = compareTitles(hasExpected ? expected.titles() : null, actual.get("titles"));
        ObjectNode scenes = compareSceneFields(hasExpected ? expected.scenes() : null,
                actual.get("sceneFields"), options == null ? null : options.get("sceneFields"));
        ObjectNode texts = compareTexts(hasExpected ? expected.texts() : null, actual.get("texts"));
        JsonNode rawNode = JsonValues.isObject(raw) ? raw : Json.obj();
        ObjectNode hasSceneAnchor = compareHasSceneAnchors(rawNode.get("scenes"), rawNode.get("edges"));

        ArrayNode failures = Json.arr();
        failures.addAll((ArrayNode) titles.get("failures"));
        failures.addAll((ArrayNode) scenes.get("failures"));
        failures.addAll((ArrayNode) texts.get("failures"));
        failures.addAll((ArrayNode) hasSceneAnchor.get("failures"));

        ArrayNode samples = Json.arr();
        for (Map.Entry<String, JsonNode> entry : objectEntries(scenes.get("samples"))) {
            JsonNode list = entry.getValue();
            JsonNode first = JsonValues.isArray(list) && list.size() > 0 ? list.get(0) : null;
            if (first != null) {
                samples.add("Scene." + entry.getKey() + " 样例 " + s(first.get("id"))
                        + "：库内 " + brief(first.get("actual")) + " / 目标 " + brief(first.get("expected")));
            }
        }
        for (JsonNode item : iterable(texts.get("samples"))) {
            samples.add("SceneText 样例 " + s(item.get("id"))
                    + "：库内 " + brief(item.get("actual")) + " / 目标 " + brief(item.get("expected")));
        }
        for (JsonNode item : iterable(hasSceneAnchor.get("samples"))) {
            samples.add("HAS_SCENE 样例 " + s(item.get("id"))
                    + "：库内 " + brief(item.get("actual")) + " / 目标 " + brief(item.get("expected")));
        }

        ObjectNode result = Json.obj();
        result.put("ok", failures.isEmpty());
        result.set("titles", titles);
        result.set("scenes", scenes);
        result.set("texts", texts);
        result.set("hasSceneAnchor", hasSceneAnchor);
        result.set("failures", failures);
        result.set("samples", samples);
        return result;
    }

    /**
     * 内容校验灰度：{@code fail}（默认）= 不一致计入闭合失败；{@code warn} = 只告警；
     * {@code skip} = 不采集不校验。
     *
     * <p>存量库观察期已结束，默认切 fail；需要应急降噪时显式设 warn/skip。
     *
     * @param env 环境变量视图；null 等价于「什么都没配」
     */
    public static String contentMode(Map<String, String> env) {
        String raw = env == null ? null : env.get("CLOSURE_CONTENT_STRICT");
        String value = (raw == null || raw.isEmpty() ? "fail" : raw).toLowerCase(Locale.ROOT);
        if ("warn".equals(value)) {
            return "warn";
        }
        if ("skip".equals(value)) {
            return "skip";
        }
        return "fail";
    }

    /**
     * 边端点 id：HugeGraph {@code elementMap} 的 {@code IN}/{@code OUT} 是对象 {@code {id}}，
     * Neo4j 侧同样是对象。
     */
    public static String endpointId(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isObject()) {
            JsonNode id = value.get("id");
            if (id != null && !id.isMissingNode() && !id.isNull()) {
                return JsonValues.jsString(id);
            }
            return "";
        }
        if (value.isArray()) {
            return value.size() > 0 ? endpointId(value.get(0)) : "";
        }
        return "";
    }

    /** {@code trunc}：超过 160 个 UTF-16 码元就截断并补省略号。 */
    public static String trunc(String value) {
        String text = value == null ? "" : value;
        return text.length() > TRUNC_LIMIT ? text.substring(0, TRUNC_LIMIT) + "…" : text;
    }

    // ── 内部 ──

    /** JS 的 {@code S(value)}：{@code null / undefined} → 空串，其余照 {@code String()}。 */
    private static String s(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        return JsonValues.jsString(value);
    }

    /** JS 的 {@code N(value)}：{@code Number()} 后非有限值一律归零。 */
    private static double n(JsonNode value) {
        double number = JsonValues.jsNumber(value);
        return Double.isFinite(number) ? number : 0d;
    }

    /** JS 的 {@code a || b}（取第一个真值）。 */
    private static JsonNode orFallback(JsonNode first, JsonNode second) {
        return JsonValues.truthy(first) ? first : second;
    }

    /** JS 的 {@code edge.OUT || edge.outV || edge.out}。 */
    private static JsonNode orFirst(JsonNode owner, String... keys) {
        for (String key : keys) {
            JsonNode value = owner == null ? null : owner.get(key);
            if (JsonValues.truthy(value)) {
                return value;
            }
        }
        return null;
    }

    private static String upper(JsonNode value) {
        return s(value).toUpperCase(Locale.ROOT);
    }

    private static Iterable<JsonNode> iterable(JsonNode value) {
        return JsonValues.isArray(value) ? value : List.of();
    }

    private static List<Map.Entry<String, JsonNode>> objectEntries(JsonNode value) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        if (JsonValues.isObject(value)) {
            value.fields().forEachRemaining(entries::add);
        }
        return entries;
    }

    /** {@code (fields || 默认三字段).filter(Boolean)}。 */
    private static List<String> fieldList(JsonNode fields) {
        List<String> out = new ArrayList<>();
        if (JsonValues.isArray(fields)) {
            for (JsonNode field : fields) {
                if (JsonValues.truthy(field)) {
                    out.add(s(field));
                }
            }
            return out;
        }
        return new ArrayList<>(DEFAULT_SCENE_FIELDS);
    }

    /** {@code list.slice().sort()}：JS 默认按 UTF-16 码元排序，与 {@code String.compareTo} 同口径。 */
    private static List<String> sortedStrings(JsonNode value) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : iterable(value)) {
            out.add(s(item));
        }
        out.sort(null);
        return out;
    }

    /** {@link #multisetDiff} 的 {@code List<String>} 版（避免为标题再绕一趟 JSON）。 */
    private static ObjectNode diffOfLists(List<String> expected, List<String> actual) {
        Map<String, Integer> balance = new LinkedHashMap<>();
        for (String value : expected) {
            balance.merge(value, 1, Integer::sum);
        }
        for (String value : actual) {
            balance.merge(value, -1, Integer::sum);
        }
        ArrayNode missing = Json.arr();
        ArrayNode extra = Json.arr();
        for (Map.Entry<String, Integer> entry : balance.entrySet()) {
            if (entry.getValue() > 0) {
                missing.add(entry.getKey());
            } else if (entry.getValue() < 0) {
                extra.add(entry.getKey());
            }
        }
        ObjectNode result = Json.obj();
        result.set("missing", missing);
        result.set("extra", extra);
        result.put("same", missing.isEmpty() && extra.isEmpty());
        return result;
    }

    /** {@code list.slice(0, 3).map(JSON.stringify).join('、')}。 */
    private static String quoteSample(ArrayNode list) {
        List<String> parts = new ArrayList<>();
        for (int index = 0; index < list.size() && index < FAILURE_SAMPLE_LIMIT; index += 1) {
            parts.add(Json.quote(list.get(index).asText()));
        }
        return String.join("、", parts);
    }

    private static ArrayNode head(ArrayNode list, int limit) {
        ArrayNode out = Json.arr();
        for (int index = 0; index < list.size() && index < limit; index += 1) {
            out.add(list.get(index).deepCopy());
        }
        return out;
    }

    private static void pushSample(ObjectNode samples, String field, ObjectNode item) {
        JsonNode list = samples.get(field);
        if (!JsonValues.isArray(list)) {
            list = Json.arr();
            samples.set(field, list);
        }
        if (list.size() < SAMPLE_LIMIT) {
            ((ArrayNode) list).add(item);
        }
    }

    /** {@code {id, expected, actual}}：键序即 Node 的对象字面量序。 */
    private static ObjectNode sampleItem(String id, JsonNode expected, JsonNode actual) {
        ObjectNode item = Json.obj();
        item.put("id", id);
        item.set("expected", expected);
        item.set("actual", actual);
        return item;
    }

    private static ObjectNode sceneFieldResult(boolean ok, ArrayNode failures, ObjectNode samples,
                                              ObjectNode fieldStats) {
        ObjectNode result = Json.obj();
        result.put("ok", ok);
        result.set("failures", failures);
        result.set("samples", samples);
        result.set("fields", fieldStats);
        return result;
    }

    private static ObjectNode textResult(ArrayNode failures, ArrayNode samples,
                                        int mismatch, int missing, int extra) {
        ObjectNode result = Json.obj();
        result.put("ok", failures.isEmpty());
        result.set("failures", failures);
        Json.putNumber(result, "mismatch", mismatch);
        Json.putNumber(result, "missing", missing);
        Json.putNumber(result, "extra", extra);
        result.set("samples", samples);
        return result;
    }

    /**
     * {@code trunc(JSON.stringify(value))}。
     *
     * <p>⚠ {@code JSON.stringify(undefined)} 返回 JS 的 {@code undefined}（不是字符串），
     * 再经 {@code trunc} 里的 {@code S()} 落成空串——所以缺失节点必须是 {@code ""} 而不是 {@code "null"}。
     */
    private static String brief(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "";
        }
        return trunc(Json.stringify(value));
    }

    private static TextNode textNode(String value) {
        return TextNode.valueOf(value);
    }

    /** JS 数字的 JSON 形态（整值不带小数点），与 {@link Json#putNumber} 同口径。 */
    private static JsonNode numberNode(double value) {
        return Json.putNumber(Json.arr(), value).get(0);
    }
}
