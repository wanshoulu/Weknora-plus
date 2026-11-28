package com.graphbuilder.server.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.template.X6GraphTemplateValidator;
import com.graphbuilder.core.text.JsCollations;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 资产注册表（{@code data/graph-assets-registry.json}）与资产定义解析。
 *
 * <p>移植自 routes/org-graph.js 的注册表部分。内置资产已全部下线：
 * 资产只来自注册表，每套资产在 {@code data/graphs/org/custom/<assetId>/} 下拥有独立的
 * 草稿/版本/manifest/私有模板。
 *
 * <p>启动时执行两项幂等迁移，与 Node 侧一致：
 * <ul>
 *   <li>{@link #migrateAssetTemplates()} —— 把旧版本写在模板库里的私有模板收进资产目录；</li>
 *   <li>{@link #reconcileManifests()} —— 剔除文件已不存在的版本条目，active 失效则回退到最后一个有效版本。</li>
 * </ul>
 */
public class AssetRegistryStore {

    /** 资产 ID 规则：小写字母开头，可含小写字母/数字/连字符，长度 3-64。 */
    public static final Pattern ASSET_ID_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{2,63}$");

    /** Node 侧用 {@code /\.json$/i}，大小写不敏感。 */
    private static final Pattern JSON_SUFFIX = Pattern.compile("\\.json$", Pattern.CASE_INSENSITIVE);

    private static final String ASSET_TEMPLATE_FILE = "template.json";

    /** Node 的 {@code createLogger('org-graph')}：迁移与校准都发生在路由模块加载期。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    private final DataPaths paths;

    public AssetRegistryStore(DataPaths paths) {
        this.paths = paths;
    }

    public DataPaths paths() {
        return paths;
    }

    public ObjectNode loadRegistry() {
        JsonNode raw = Json.readIfExists(paths.registryFile());
        if (!JsonValues.isObject(raw)) {
            ObjectNode empty = Json.obj();
            empty.set("assets", Json.arr());
            empty.set("builtinMeta", Json.obj());
            return empty;
        }
        ObjectNode registry = (ObjectNode) raw;
        if (!JsonValues.isArray(registry.get("assets"))) {
            registry.set("assets", Json.arr());
        }
        return registry;
    }

    public void saveRegistry(ObjectNode registry) {
        atomicWrite(paths.registryFile(), registry);
    }

    public List<ObjectNode> records() {
        List<ObjectNode> records = new ArrayList<>();
        for (JsonNode record : loadRegistry().get("assets")) {
            if (JsonValues.isObject(record)) {
                records.add((ObjectNode) record);
            }
        }
        return records;
    }

    /** 注册表记录 → 资产定义。 */
    public AssetDefinition buildAsset(ObjectNode record) {
        String assetId = JsonValues.asText(record.get("assetId"));
        Path storageDir = paths.assetStorageDir(assetId);
        return new AssetDefinition(assetId,
                JsonValues.asText(record.get("name")),
                JsonValues.asText(record.get("description")),
                JsonValues.asText(record.get("createdAt")),
                storageDir,
                storageDir.resolve("org-graph-manifest.json"),
                storageDir.resolve("drafts").resolve("org-graph-draft.json"),
                storageDir.resolve(ASSET_TEMPLATE_FILE),
                record);
    }

    /** 未显式指定资产时的默认资产：取注册表第一个自建资产。 */
    public String defaultAssetId() {
        List<ObjectNode> records = records();
        return records.isEmpty() ? null : JsonValues.asText(records.get(0).get("assetId"));
    }

    /**
     * Node 的 {@code resolveAsset(assetId)}（{@code routes/org-graph.js:288}）：
     * 只有 {@code undefined} / {@code null} / {@code ''} 三种值回落默认资产，<b>其余原样进注册表严格查找</b>。
     *
     * <p>⚠ <b>不要在这里 trim</b>（台账 #213 已收口）：Node 不 trim，于是 {@code asset:"   "} 在两侧
     * 都查不到 ⇒ 404 {@code 图谱资产不存在：   }（错误文案里也是<b>原样</b>的空白）。
     * 早先这里 trim 过，会让调用方拿到<b>默认资产</b>的结果——这是已知分叉里唯一一条
     * 「返回了别的资产的数据」的条目，比单纯的 404 vs 200 更难发现。
     */
    public AssetDefinition resolve(String assetId) {
        String resolved = assetId == null || assetId.isEmpty() ? defaultAssetId() : assetId;
        if (resolved == null || resolved.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.ASSET_REQUIRED, "请先选择图谱资产（当前没有可用资产）", 400);
        }
        return records().stream()
                .filter(record -> resolved.equals(JsonValues.asText(record.get("assetId"))))
                .findFirst()
                .map(this::buildAsset)
                .orElseThrow(() -> new GraphBuilderException(ErrorCodes.ASSET_NOT_FOUND,
                        "图谱资产不存在：" + resolved, 404));
    }

    public boolean exists(String assetId) {
        return records().stream()
                .anyMatch(record -> assetId.equals(JsonValues.asText(record.get("assetId"))));
    }

    /**
     * 管理端点专用解析：不做「缺省取第一个资产」的兜底，不存在即 404。
     *
     * <p>对应 Node 侧 {@code resolveAssetStrict}，{@code /assets/:id/*} 全线走这条路径；
     * 与 {@link #resolve} 的差别是既不 trim 也不回落默认资产——{@code ===} 比较，
     * 传空串不会意外命中第一个资产。
     */
    public AssetDefinition resolveStrict(String assetId) {
        String id = assetId == null ? "" : assetId;
        ObjectNode record = findRecord(loadRegistry(), id);
        if (record == null) {
            throw new GraphBuilderException(ErrorCodes.ASSET_NOT_FOUND, "图谱资产不存在：" + id, 404);
        }
        return buildAsset(record);
    }

    /**
     * {@code PATCH /assets/:id}：只改注册表里的 name / description。
     *
     * @param name        {@code null} = 请求未带该字段，保持原值（JS 的 {@code undefined}）
     * @param description 同上；Node 侧不做 trim，空串合法
     */
    public void updateMetadata(String assetId, String name, String description) {
        ObjectNode registry = loadRegistry();
        ObjectNode record = findRecord(registry, assetId);
        if (record == null) {
            throw new GraphBuilderException(ErrorCodes.ASSET_NOT_FOUND, "图谱资产不存在：" + assetId, 404);
        }
        if (name != null) {
            record.put("name", name);
        }
        if (description != null) {
            record.put("description", description);
        }
        saveRegistry(registry);
    }

    /** {@code DELETE /assets/:id}：摘掉注册表记录（只删第一条）；记录不存在时同样落盘，与 Node 一致。 */
    public void removeRecord(String assetId) {
        ObjectNode registry = loadRegistry();
        ArrayNode assets = JsonValues.arrayField(registry, "assets", true);
        for (int index = 0; index < assets.size(); index += 1) {
            if (assetId.equals(JsonValues.asText(assets.get(index).get("assetId")))) {
                assets.remove(index);
                break;
            }
        }
        saveRegistry(registry);
    }

    private static ObjectNode findRecord(ObjectNode registry, String assetId) {
        for (JsonNode record : registry.path("assets")) {
            if (JsonValues.isObject(record) && assetId.equals(JsonValues.asText(record.get("assetId")))) {
                return (ObjectNode) record;
            }
        }
        return null;
    }

    /**
     * 注册新资产：三选一提供模板来源（{@code templateKey} 引用模板库 / {@code template} 直接上传 /
     * {@code copyFrom} 复制既有资产）。新资产只继承 schema，{@code starter_graph} 置空。
     */
    public AssetDefinition register(String assetId, String name, String description, JsonNode template) {
        String id = assetId == null ? "" : assetId.trim();
        if (!ASSET_ID_PATTERN.matcher(id).matches()) {
            throw new GraphBuilderException(ErrorCodes.ASSET_ID_INVALID,
                    "资产 ID 非法（小写字母开头，可含小写字母/数字/连字符，长度 3-64）：" + id, 400);
        }
        if (exists(id)) {
            throw new GraphBuilderException(ErrorCodes.ASSET_EXISTS, "图谱资产已存在：" + id, 409);
        }
        ObjectNode privateTemplate = prepareTemplate(template);
        Path storageDir = paths.assetStorageDir(id);
        try {
            Files.createDirectories(storageDir);
            Files.createDirectories(storageDir.resolve("drafts"));
            Files.writeString(storageDir.resolve(ASSET_TEMPLATE_FILE), Json.writePretty(privateTemplate));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }

        ObjectNode registry = loadRegistry();
        ObjectNode record = Json.obj();
        record.put("assetId", id);
        record.put("name", name == null || name.trim().isEmpty() ? id : name.trim());
        record.put("description", description == null ? "" : description.trim());
        record.put("createdAt", Timestamps.now());
        ((ArrayNode) registry.get("assets")).add(record);
        saveRegistry(registry);
        return buildAsset(record);
    }

    /** 注册时的模板整形：结构自检 + starter_graph 置空 + 保证通过模板校验器。 */
    private ObjectNode prepareTemplate(JsonNode template) {
        if (!JsonValues.isObject(template)) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_INVALID, "模板必须是 JSON 对象", 400);
        }
        ObjectNode copy = ((ObjectNode) template).deepCopy();
        if (!JsonValues.isArray(copy.get("node_types")) || copy.get("node_types").isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_INVALID,
                    "模板缺少 node_types 数组（至少一种节点类型）", 400);
        }
        if (!JsonValues.isArray(copy.get("edge_types"))) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_INVALID, "模板缺少 edge_types 数组", 400);
        }
        // 新资产只继承 schema，不复制种子图（与 Node 侧注册语义一致）
        ObjectNode starterGraph = Json.obj();
        starterGraph.set("nodes", Json.arr());
        starterGraph.set("edges", Json.arr());
        copy.set("starter_graph", starterGraph);
        var report = X6GraphTemplateValidator.validateTemplate(copy);
        if (!report.valid()) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_INVALID,
                    "模板校验未通过：" + report.getErrors().get(0).message(), 400)
                    .withValidation(Json.mapper().valueToTree(report));
        }
        return copy;
    }

    /**
     * 模板库清单：注册资产时直接选择模板。
     *
     * <p>字段名与键序严格对齐 Node 侧 {@code listTemplateLibrary}
     * （{@code web/src/pages/GraphManagement/RegisterAssetModal.tsx} 直接消费这些名字）：
     * {@code key, file, templateId, name, version, description, nodeTypeCount, edgeTypeCount,
     * defaultLayout}；解析失败的文件**也要列出**，只带 {@code key, file, error}——
     * 前端据此把该项显示为禁用，而不是让它凭空消失。
     *
     * <p>排序按 {@code name} 的 zh-CN 拼音序（Node: {@code localeCompare(name, 'zh-CN')}）；
     * 缺 name 的坏文件在 Node 侧参与排序的字面量是 {@code "undefined"}，此处照搬。
     * 同名时再按文件名兜底，避免依赖 {@code Files.list} 的不确定顺序。
     *
     * <p>Node 侧另有 5 秒 TTL 缓存，Java 版按次读盘（模板文件极少变，量级为个位数）；
     * 宿主若在意可在此包一层缓存，语义不受影响。
     */
    public List<ObjectNode> listTemplateLibrary() {
        List<ObjectNode> templates = new ArrayList<>();
        Path dir = paths.templateLibraryDir();
        if (!Files.isDirectory(dir)) {
            return templates;
        }
        try (var stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> JSON_SUFFIX.matcher(path.getFileName().toString()).find())
                    .sorted(Comparator.comparing((Path path) -> path.getFileName().toString()))
                    .toList();
            for (Path file : files) {
                templates.add(templateLibraryEntry(file));
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        templates.sort(Comparator
                .comparing((ObjectNode entry) -> templateSortName(entry), JsCollations.byChinese())
                .thenComparing((ObjectNode entry) -> JsonValues.asText(entry.get("file"))));
        return templates;
    }

    private ObjectNode templateLibraryEntry(Path file) {
        String fileName = file.getFileName().toString();
        ObjectNode entry = Json.obj();
        String key = JSON_SUFFIX.matcher(fileName).replaceFirst("");
        entry.put("key", key);
        entry.put("file", fileName);
        JsonNode template;
        try {
            template = Json.read(file);
        } catch (RuntimeException error) {
            // 坏文件保留在清单里，只标 error（与 Node 的 try/catch 分支一致）
            entry.put("error", "模板解析失败");
            return entry;
        }
        JsonNode fields = JsonValues.isObject(template) ? template : Json.obj();
        entry.put("templateId", textOr(fields.get("template_id"), key));
        entry.put("name", textOr(fields.get("name"), textOr(fields.get("template_id"), key)));
        entry.put("version", textOr(fields.get("template_version"), ""));
        entry.put("description", textOr(fields.get("description"), ""));
        entry.put("nodeTypeCount", fields.path("node_types").isArray() ? fields.path("node_types").size() : 0);
        entry.put("edgeTypeCount", fields.path("edge_types").isArray() ? fields.path("edge_types").size() : 0);
        JsonNode layout = fields.path("layout").path("default_layout");
        if (JsonValues.truthy(layout)) {
            // Node 这里没有 String() 包裹，非字符串值原样透传
            entry.set("defaultLayout", layout);
        } else {
            entry.put("defaultLayout", "");
        }
        return entry;
    }

    private static String templateSortName(ObjectNode entry) {
        JsonNode name = entry.get("name");
        return name == null ? "undefined" : JsonValues.asText(name);
    }

    /** JS: {@code String(value || fallback)}。 */
    private static String textOr(JsonNode value, String fallback) {
        return JsonValues.truthy(value) ? JsonValues.asText(value) : fallback;
    }

    public JsonNode loadTemplateByKey(String templateKey) {
        Path file = paths.templateLibraryDir().resolve(templateKey + ".json");
        JsonNode template = Json.readIfExists(file);
        if (template == null) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_NOT_FOUND, "模板库无此模板：" + templateKey, 404);
        }
        return template;
    }

    /** 旧版本把私有模板写在模板库目录，启动时幂等迁移进资产目录。 */
    public void migrateAssetTemplates() {
        ObjectNode registry = loadRegistry();
        boolean changed = false;
        for (JsonNode record : registry.get("assets")) {
            ObjectNode entry = (ObjectNode) record;
            String assetId = JsonValues.asText(entry.get("assetId"));
            Path storageDir = paths.assetStorageDir(assetId);
            Path target = storageDir.resolve(ASSET_TEMPLATE_FILE);
            String legacyName = JsonValues.asText(entry.get("templateFile"));
            if (!Files.exists(target) && !legacyName.isEmpty()) {
                Path legacy = paths.templateLibraryDir().resolve(legacyName);
                if (Files.isRegularFile(legacy)) {
                    try {
                        Files.createDirectories(storageDir);
                        Files.copy(legacy, target, StandardCopyOption.REPLACE_EXISTING);
                        // 旧注册流程用 <assetId>.json 命名私有副本 → 从模板库移除
                        if (legacyName.equals(assetId + ".json")) {
                            Files.deleteIfExists(legacy);
                        }
                    } catch (IOException error) {
                        throw new UncheckedIOException(error);
                    }
                } else {
                    // 与内置模板同名（上传同名模板）的文件本就保留在模板库，源文件缺失不是故障
                    LOG.info("资产模板迁移跳过（源文件缺失）", AppLog.fields()
                            .put("asset", assetId)
                            .put("legacy", legacy.toString())
                            .build());
                }
            }
            if (entry.has("templateFile")) {
                entry.remove("templateFile");
                changed = true;
            }
            // 模板校验器要求 starter_graph 是对象：历史注册若删掉了该字段，补空图（幂等）
            try {
                JsonNode template = Json.readIfExists(target);
                if (JsonValues.isObject(template)) {
                    ObjectNode mutable = (ObjectNode) template;
                    if (!JsonValues.isObject(mutable.get("starter_graph"))) {
                        ObjectNode starterGraph = Json.obj();
                        starterGraph.set("nodes", Json.arr());
                        starterGraph.set("edges", Json.arr());
                        mutable.set("starter_graph", starterGraph);
                        atomicWrite(target, mutable);
                    }
                }
            } catch (RuntimeException error) {
                LOG.warn("私有模板补空 starter_graph 失败", AppLog.fields()
                        .put("asset", assetId)
                        .error("error", error)
                        .build());
            }
        }
        if (changed) {
            saveRegistry(registry);
        }
    }

    /**
     * manifest 版本校准：版本文件可能已被清理/迁移，而 manifest 仍残留条目（/load 会 404）。
     * 只保留文件真实存在的版本；active 失效则回退到最后一个有效版本。
     */
    public void reconcileManifests(AssetStore assetStore) {
        for (ObjectNode record : records()) {
            AssetDefinition asset = buildAsset(record);
            assetStore.reconcileManifest(asset);
        }
    }

    /** 原子写：先落临时文件再替换，防进程中断/并发写把 JSON 切成半截。 */
    public static void atomicWrite(Path file, JsonNode value) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.writePretty(value));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
