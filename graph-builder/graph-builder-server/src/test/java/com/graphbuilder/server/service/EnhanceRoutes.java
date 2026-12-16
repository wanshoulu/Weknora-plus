package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2B-1 路由面对拍的共用夹具：装载 {@code parity/dump-enhance.js} E 段在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden，并铺一份<b>逐字段对应</b>的资产目录树。
 *
 * <p>做成 server 模块自己的类（而不是复用 core 测试里的 {@code EnhanceGolden}）是因为 Maven 的
 * test-jar 依赖会把 {@code maven-jar-plugin} 拖进 {@code mvn test} 的生命周期，本机仓库里没有
 * 这个插件（见 README「已知限制」）。两个模块各留一份夹具构造器，改一处必须同步另一处，
 * 与 {@code fixtures/template.intent.v4.json} 同规则。
 *
 * <p>归一口径见 {@link #normalized}：四类随机 ID（{@code ep-} 提议 / {@code ep-} 任务 /
 * {@code rv-} 会话 / {@code qs-} 扫描）按<b>字段名</b>而非正则整体替换，这样「proposalId 与 taskId
 * 写反」这类错误仍然会被抓到；时间戳统一钉回 Node 的固定时钟；{@code elapsedMs} 归零。
 * 其余字段（含 {@code reviews[].bytes} 与落盘文件树）都要求<b>逐字节</b>一致。
 */
final class EnhanceRoutes {

    /** Node 对拍时钉住的时钟（parity/dump-enhance.js 的 FIXED_NOW）。 */
    static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String RESOURCE = "/parity/enhance-routes-golden.json";
    private static final Pattern INSTANT =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    /**
     * 自动生成的文档名尾缀日期。{@code AssetStore.saveDraft} 在文档无 {@code name} 时补
     * {@code <资产名> - <今天>}（对应 Node 的 {@code routes/org-graph.js:1549}
     * {@code new Date().toISOString().slice(0, 10)}），取的是<b>真实</b>时钟而非固定时钟：
     * Node 对拍时 {@code global.Date} 被钉成 {@link #FIXED_NOW}，Java 侧没有等价的全局时钟钩子，
     * 于是跨日重跑必然 diff。这里按字段名精确归一（只认 {@code " - YYYY-MM-DD"} 尾缀），
     * 不去整体替换 JSON 里的裸日期，避免误伤夹具内容里合法的日期字段。
     */
    private static final Pattern DOC_NAME_DATE =
            Pattern.compile("^(.* - )(\\d{4}-\\d{2}-\\d{2})$");
    /** 归一后的占位符：刻意与真实 ID 形状不同，写错前缀不会被误判成「已归一」。 */
    private static final Map<String, String> ID_TOKENS = Map.of(
            "proposalId", "ep-PROPOSAL",
            "taskId", "ep-TASK",
            "reviewId", "rv-REVIEW",
            "scanId", "qs-SCAN",
            "applyId", "ap-APPLY");
    private static final Map<String, String> ID_PREFIXES = Map.of(
            "proposalId", "ep-",
            "taskId", "ep-",
            "reviewId", "rv-",
            "scanId", "qs-",
            "applyId", "ap-");
    /**
     * 落盘树里带随机 ID 的文件名。前缀做成捕获组是因为两种 {@code treeOf} 的根不同：
     * dump-enhance 从 {@code quality/} 起（{@code proposals/ep-….json}），
     * dump-apply 从资产目录起（{@code quality/proposals/ep-….json}）。
     */
    private static final Pattern TREE_PROPOSAL = Pattern.compile("^((?:quality/)?proposals/)ep-[^/]+\\.json$");
    private static final Pattern TREE_REVIEW = Pattern.compile("^((?:quality/)?reviews/)rv-[^/]+\\.json$");
    /**
     * 归档草稿的文件名内嵌「时间戳 + 随机串 + 节点数」（Node: {@code archiveDraft}）。
     * 前两段不可复现，节点数可复现且有意义（它证明归档的是哪一版），所以只归一前两段。
     */
    private static final Pattern TREE_HISTORY =
            Pattern.compile("^(drafts/history/)draft-.+-(\\d+n)\\.json$");
    private static final Pattern TREE_HISTORY_SOURCE =
            Pattern.compile("^(drafts/history/)draft-.+-(\\d+n)\\.source\\.json$");

    private static JsonNode golden;

    private EnhanceRoutes() {
    }

    // ── golden 装载 ──

    static JsonNode golden() {
        if (golden == null) {
            try (InputStream stream = EnhanceRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-enhance.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /** 一个路由场景的完整记录：{@code {method,url,requestBody,status,envelopeKeys,data,error,after}}。 */
    static ObjectNode scenario(String name) {
        JsonNode node = golden().path("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    /** 场景的成功响应体（golden 里存的是 {@code JSON.stringify} 的结果），已归一。 */
    static String goldenData(String name) {
        JsonNode data = scenario(name).get("data");
        assertThat(data.isTextual()).as("golden.routes.%s.data 应是字符串", name).isTrue();
        return normalized(Json.read(data.asText()));
    }

    /** 场景的落盘副作用（{@code after.tree}），已归一；golden 未记录时返回 null。 */
    static List<String> goldenTree(String name) {
        JsonNode tree = scenario(name).path("after").path("tree");
        if (tree.isMissingNode() || tree.isNull()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        tree.forEach(item -> names.add(item.asText()));
        return normalizeTree(names);
    }

    /** Java 侧响应体的归一序列化，与 {@link #goldenData} 的结果直接比字符串。 */
    static String normalized(JsonNode value) {
        JsonNode copy = value.deepCopy();
        rewrite(copy);
        return stamp(Json.write(copy));
    }

    /** 时间戳统一钉回固定时钟：Node 与 Java 都是 24 字符 ISO 串，替换不改变 {@code bytes} 计数。 */
    private static String stamp(String json) {
        Matcher matcher = INSTANT.matcher(json);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(FIXED_NOW));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static void rewrite(JsonNode node) {
        if (node instanceof ObjectNode object) {
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String name = field.getKey();
                JsonNode value = field.getValue();
                if ("elapsedMs".equals(name) && value.isNumber()) {
                    object.put("elapsedMs", 0);
                    continue;
                }
                // bytes 是会话文件的字节数，而文件里嵌着 scanId / proposalId：Node 的固定时钟把
                // 尾串压成 1 个字符（ep-mw64gxd7-i），真实时钟是 8 个字符，长度差直接体现在计数上。
                // 「写盘格式与 Node 一致」由 core 的 ReviewStoreTest 逐字段校验，这里归零，
                // 另在测试里断言它等于磁盘上的真实文件长度。
                if ("bytes".equals(name) && value.isNumber()) {
                    object.put("bytes", 0);
                    continue;
                }
                String prefix = ID_PREFIXES.get(name);
                if (prefix != null && value.isTextual() && value.textValue().startsWith(prefix)) {
                    object.put(name, ID_TOKENS.get(name));
                    continue;
                }
                if ("name".equals(name) && value.isTextual()) {
                    Matcher docName = DOC_NAME_DATE.matcher(value.textValue());
                    if (docName.matches()) {
                        object.put(name, docName.group(1) + FIXED_NOW.substring(0, 10));
                        continue;
                    }
                }
                rewrite(value);
            }
        } else if (node instanceof ArrayNode array) {
            for (int index = 0; index < array.size(); index += 1) {
                JsonNode item = array.get(index);
                if (item.isTextual()) {
                    String text = item.asText();
                    String normalized = normalizeTreeEntry(text);
                    if (!normalized.equals(text)) {
                        array.set(index, Json.mapper().getNodeFactory().textNode(normalized));
                    }
                    continue;
                }
                rewrite(item);
            }
        }
    }

    static List<String> normalizeTree(List<String> names) {
        List<String> normalized = new ArrayList<>();
        for (String name : names) {
            normalized.add(normalizeTreeEntry(name));
        }
        return normalized;
    }

    private static String normalizeTreeEntry(String name) {
        Matcher proposal = TREE_PROPOSAL.matcher(name);
        if (proposal.matches()) {
            return proposal.group(1) + "ep-PROPOSAL.json";
        }
        Matcher review = TREE_REVIEW.matcher(name);
        if (review.matches()) {
            return review.group(1) + "rv-REVIEW.json";
        }
        Matcher source = TREE_HISTORY_SOURCE.matcher(name);
        if (source.matches()) {
            return source.group(1) + "draft-<archived>-" + source.group(2) + ".source.json";
        }
        Matcher history = TREE_HISTORY.matcher(name);
        if (history.matches()) {
            return history.group(1) + "draft-<archived>-" + history.group(2) + ".json";
        }
        return name;
    }

    // ── 服务装配 ──

    /** 一套可直接调用端点方法的服务与它底下的目录树。 */
    record Harness(OrgGraphService orgGraph, QualityPipelineService quality, AssetStore assetStore,
                   DataPaths paths, GraphBuilderProperties properties) {
    }

    /** 夹具树构造器：不同批次的路由面各自铺一份目录树（enhance 两个资产 / apply 三个资产）。 */
    interface Fixture {
        void build(DataPaths paths, AssetRegistryStore registry) throws IOException;
    }

    /** 默认装配：无 LLM（{@code llmClient=null}），与 golden 的路由面一致。 */
    static Harness harness(Path dataDir) throws IOException {
        return harness(dataDir, QualityPipelineService::new);
    }

    /** 换一套夹具树的装配（{@code parity/dump-apply.js} 的三资产树）。 */
    static Harness harness(Path dataDir, Fixture fixture) throws IOException {
        return harness(dataDir, QualityPipelineService::new, fixture);
    }

    /**
     * @param services 服务工厂，测试可返回匿名子类以覆盖 {@code newEnhanceTaskRegistry()}
     *   或 {@code enhanceLlm()}
     */
    static Harness harness(Path dataDir, BiFunction<AssetStore, LlmClient, QualityPipelineService> services)
            throws IOException {
        return harness(dataDir, services, EnhanceRoutes::buildFixtureTree);
    }

    private static Harness harness(Path dataDir,
                                   BiFunction<AssetStore, LlmClient, QualityPipelineService> services,
                                   Fixture fixture)
            throws IOException {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        DataPaths paths = new DataPaths(properties);
        AssetRegistryStore registry = new AssetRegistryStore(paths);
        AssetStore assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        QualityPipelineService quality = services.apply(assetStore, null);
        OrgGraphService orgGraph = new OrgGraphService(registry, assetStore, quality, properties);
        fixture.build(paths, registry);
        return new Harness(orgGraph, quality, assetStore, paths, properties);
    }

    /**
     * 与 {@code parity/dump-enhance.js} 的 {@code buildFixtureTree} 逐资产对应：
     * asset-a 有模板 + 草稿 + 草稿源表（R02×2 / R04×1 / G01×1 共 4 条 finding），
     * asset-b 只有模板（触发 404 NO_DATA）。
     */
    private static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        Files.createDirectories(paths.assetStorageDir("asset-a"));
        Files.writeString(paths.assetTemplate("asset-a"), templateFixture(), StandardCharsets.UTF_8);
        writeJson(paths.draft("asset-a"), versionDoc("手机银行"));
        writeJson(paths.draftSourceModel("asset-a"), conflictModel());
        Files.createDirectories(paths.assetStorageDir("asset-b"));
        Files.writeString(paths.assetTemplate("asset-b"), templateFixture(), StandardCharsets.UTF_8);

        ObjectNode store = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(record("asset-a", "甲资产", "增强夹具", "2026-01-01T00:00:00.000Z"));
        assets.add(record("asset-b", "乙资产", "无数据", "2026-01-02T00:00:00.000Z"));
        store.set("assets", assets);
        store.set("builtinMeta", Json.obj());
        registry.saveRegistry(store);
    }

    static ObjectNode record(String assetId, String name, String description, String createdAt) {
        ObjectNode record = Json.obj();
        record.put("assetId", assetId);
        record.put("name", name);
        record.put("description", description);
        record.put("createdAt", createdAt);
        return record;
    }

    static void writeJson(Path file, JsonNode value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(value), StandardCharsets.UTF_8);
    }

    static String templateFixture() throws IOException {
        try (InputStream stream = EnhanceRoutes.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("模板 fixture 应在测试 classpath 上").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Node 的 {@code treeOf(dir)}：目录不存在返回 null，深度优先 + 同层按名字升序。 */
    static List<String> tree(Path dir) {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        List<String> names = new ArrayList<>();
        walk(dir, dir, names);
        return normalizeTree(names);
    }

    private static void walk(Path root, Path current, List<String> out) {
        try (Stream<Path> stream = Files.list(current)) {
            List<Path> entries = stream.sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    walk(root, entry, out);
                } else {
                    out.add(root.relativize(entry).toString().replace('\\', '/'));
                }
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static Path qualityDir(DataPaths paths, String assetId) {
        return paths.assetStorageDir(assetId).resolve("quality");
    }

    // ── 输入夹具（与 dump-enhance.js 的 modelRow / buildModel / conflictModel 同构）──

    /** 单 ROOT 节点、无 edges、**刻意不带 metadata**：与 Node 的 {@code versionDoc} 逐字段一致。 */
    static ObjectNode versionDoc(String title) {
        ObjectNode document = Json.obj();
        document.put("document_id", "fixture");
        ObjectNode node = Json.obj();
        node.put("id", "n1");
        node.put("type", "ROOT");
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", "00000");
        properties.put("node_role", "root");
        properties.put("scope_in", "x");
        node.set("properties", properties);
        ArrayNode nodes = Json.arr();
        nodes.add(node);
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        return document;
    }

    /** R04 exact（别名跨功能完全相同）+ R02 exact（负例与别名相同）+ R01（描述与别名冲突）。 */
    static ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        rows.add(modelRow(row("rowNumber", 1, "funcId", "00000", "name", "手机银行")));
        rows.add(modelRow(row("rowNumber", 2, "funcId", "10000", "name", "账户", "parentId", "00000")));
        rows.add(modelRow(row(
                "rowNumber", 3, "funcId", "10001", "name", "余额查询", "parentId", "10000",
                "path", "手机银行>账户>余额查询", "description", "查询账户余额",
                "keywords", List.of("余额"), "termSets", List.of("余额查询"),
                "aliases", List.of("查余额", "怎么转账"), "negatives", List.of("怎么转账"),
                "intentFlag", true)));
        rows.add(modelRow(row(
                "rowNumber", 4, "funcId", "10002", "name", "明细查询", "parentId", "10000",
                "description", "查询交易明细", "aliases", List.of("查余额"), "intentFlag", true)));
        rows.add(modelRow(row(
                "rowNumber", 5, "funcId", "10003", "name", "转账汇款", "parentId", "10000",
                "description", "办理转账", "aliases", List.of("转账"),
                "negatives", List.of("转账", "不要转账"), "intentFlag", true)));

        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        headers.add("上级功能ID");
        model.set("headers", headers);
        model.set("rows", rows);
        return model;
    }

    /** 键值对平铺成 Map，省掉 {@code Map.of} 的十对上限；键序由 {@link #modelRow} 固定，这里不关心。 */
    static Map<String, Object> row(Object... pairs) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            overrides.put((String) pairs[index], pairs[index + 1]);
        }
        return overrides;
    }

    /**
     * Node 的 {@code modelRow(overrides)}：{@code Object.assign} 只在原位覆盖，键序恒为基础键序。
     * Java 侧同样按固定顺序铺键，覆盖值原样落位——这样写盘的文件与 Node 的逐字节一致。
     */
    static ObjectNode modelRow(Map<String, Object> overrides) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", intOf(overrides, "rowNumber", 1));
        row.put("funcId", stringOf(overrides, "funcId", ""));
        row.put("parentId", stringOf(overrides, "parentId", ""));
        row.put("name", stringOf(overrides, "name", ""));
        row.put("path", stringOf(overrides, "path", ""));
        row.put("description", stringOf(overrides, "description", ""));
        row.set("keywords", textArray(overrides.get("keywords")));
        row.set("termSets", textArray(overrides.get("termSets")));
        row.set("aliases", textArray(overrides.get("aliases")));
        row.set("negatives", textArray(overrides.get("negatives")));
        row.set("capabilityRefs", textArray(overrides.get("capabilityRefs")));
        row.set("sameIds", textArray(overrides.get("sameIds")));
        row.set("samePaths", textArray(overrides.get("samePaths")));
        row.set("confusedIds", textArray(overrides.get("confusedIds")));
        row.set("confusedPaths", textArray(overrides.get("confusedPaths")));
        row.put("jumpParam", stringOf(overrides, "jumpParam", ""));
        if (overrides.containsKey("intentFlag")) {
            row.put("intentFlag", (Boolean) overrides.get("intentFlag"));
        } else {
            row.putNull("intentFlag");
        }
        row.put("level", stringOf(overrides, "level", ""));
        row.put("rowStatus", stringOf(overrides, "rowStatus", "valid"));
        return row;
    }

    private static int intOf(Map<String, Object> overrides, String key, int fallback) {
        Object value = overrides.get(key);
        return value instanceof Integer number ? number : fallback;
    }

    private static String stringOf(Map<String, Object> overrides, String key, String fallback) {
        Object value = overrides.get(key);
        return value instanceof String text ? text : fallback;
    }

    private static ArrayNode textArray(Object value) {
        ArrayNode array = Json.arr();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                array.add(String.valueOf(item));
            }
        }
        return array;
    }
}
