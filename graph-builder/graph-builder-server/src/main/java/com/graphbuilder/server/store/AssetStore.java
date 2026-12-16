package com.graphbuilder.server.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.review.ReviewStore;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.server.config.GraphBuilderProperties;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.regex.Pattern;

/**
 * 资产文件存储层：manifest / 草稿 / 版本 / 草稿历史 / 源模型。
 *
 * <p>移植自 routes/org-graph.js 的存储部分。三条必须保住的语义：
 * <ul>
 *   <li><strong>per-asset 互斥锁</strong>：并发保存/发布会把 manifest 切成半截 JSON；</li>
 *   <li><strong>原子写</strong>：先落 {@code .tmp} 再 rename；</li>
 *   <li><strong>manifest 损坏不按空 manifest 继续</strong>：否则后续保存会把真实版本列表整体覆盖掉，
 *       必须先备份现场再显式报错。</li>
 * </ul>
 */
public class AssetStore {

    /** Node 的 {@code createLogger('org-graph')}：存储层的日志与路由层共用同一个模块名。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    /** 草稿历史主快照文件名规则（{@code .source.json} 伴生文件不匹配此正则）。 */
    public static final Pattern DRAFT_HISTORY_FILE_RE =
            Pattern.compile("^draft-\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{3}-[a-z0-9]{4}-\\d+n\\.json$");

    private static final Pattern VERSION_NAME = Pattern.compile("^org-graph-v\\d+$");
    /** 质量流水线产物目录：草稿被整体替换或丢弃时一并清空。 */
    private static final List<String> QUALITY_ARTIFACT_DIRS = List.of("scans", "proposals", "reviews");
    private static final Pattern VERSION_NUMBER = Pattern.compile("^org-graph-v(\\d+)$");

    private final DataPaths paths;
    private final GraphBuilderProperties properties;
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public AssetStore(DataPaths paths, GraphBuilderProperties properties) {
        this.paths = paths;
        this.properties = properties;
    }

    public DataPaths paths() {
        return paths;
    }

    /** per-asset 互斥：同一资产的写路径串行化。 */
    public <T> T withLock(String assetId, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(assetId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    // ── manifest ──

    public ObjectNode loadManifest(AssetDefinition asset) {
        if (!Files.isRegularFile(asset.manifestPath())) {
            // 首次使用：返回空骨架是合法语义
            String assetId = "graph-asset";
            JsonNode template = Json.readIfExists(asset.templatePath());
            if (JsonValues.text(template == null ? null : template.get("template_id"))) {
                assetId = JsonValues.asText(template.get("template_id"));
            }
            ObjectNode skeleton = Json.obj();
            skeleton.put("asset_id", assetId);
            skeleton.putNull("active_version");
            skeleton.set("versions", Json.arr());
            return skeleton;
        }
        // 读取失败与解析失败在 Node 侧是两个错误码：IO 错误报 UNREADABLE（不备份，文件本身不可读），
        // JSON 坏了报 CORRUPT 并先备份现场——合并成一个会让「损坏备份」这道安全网静默失效。
        String text;
        try {
            text = Files.readString(asset.manifestPath());
        } catch (IOException error) {
            throw new GraphBuilderException(ErrorCodes.MANIFEST_UNREADABLE,
                    "manifest 读取失败：" + asset.manifestPath(), 500);
        }
        JsonNode raw;
        try {
            raw = Json.read(text);
        } catch (UncheckedIOException error) {
            Throwable cause = error.getCause();
            throw corrupt(asset, cause == null ? error.getMessage() : cause.getMessage());
        }
        if (!JsonValues.isObject(raw)) {
            throw corrupt(asset, "manifest 不是 JSON 对象");
        }
        return (ObjectNode) raw;
    }

    private GraphBuilderException corrupt(AssetDefinition asset, String reason) {
        // 损坏时绝不能按空 manifest 继续——后续 saveManifest 会把真实版本列表整体覆盖掉。
        String backup = asset.manifestPath().getFileName() + ".corrupt-" + System.currentTimeMillis();
        try {
            Files.copy(asset.manifestPath(), asset.manifestPath().resolveSibling(backup));
            // Node 侧这条从 console.error 降成了 warn：损坏本身由紧随其后的 500 报错，
            // 备份成功不是故障，只是排障线索
            LOG.warn("manifest 损坏，已备份", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("backup", backup)
                    .build());
        } catch (IOException error) {
            LOG.warn("manifest 损坏备份失败", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
        }
        return new GraphBuilderException(ErrorCodes.MANIFEST_CORRUPT,
                "manifest JSON 损坏（已备份为 " + backup + "，请人工恢复后再操作）：" + reason, 500);
    }

    public void saveManifest(AssetDefinition asset, ObjectNode manifest) {
        AssetRegistryStore.atomicWrite(asset.manifestPath(), manifest);
    }

    /** 操作审计：追加式写入 manifest.auditLog（上限 500 条）。 */
    public void appendAudit(ObjectNode manifest, String action, ObjectNode detail) {
        if (!JsonValues.isArray(manifest.get("auditLog"))) {
            manifest.set("auditLog", Json.arr());
        }
        ArrayNode auditLog = (ArrayNode) manifest.get("auditLog");
        ObjectNode entry = Json.obj();
        entry.put("at", Timestamps.now());
        entry.put("action", action);
        if (detail != null) {
            detail.fields().forEachRemaining(field -> entry.set(field.getKey(), field.getValue()));
        }
        auditLog.add(entry);
        while (auditLog.size() > 500) {
            auditLog.remove(0);
        }
    }

    /** 启动时校准 manifest：只保留文件真实存在的版本；active 失效则回退到最后一个有效版本。 */
    public void reconcileManifest(AssetDefinition asset) {
        if (!Files.isRegularFile(asset.manifestPath())) {
            return;
        }
        try {
            ObjectNode manifest = loadManifest(asset);
            List<JsonNode> versions = new ArrayList<>();
            manifest.path("versions").forEach(versions::add);
            List<JsonNode> valid = new ArrayList<>();
            for (JsonNode entry : versions) {
                if (!JsonValues.isObject(entry)) {
                    continue;
                }
                String file = JsonValues.asText(entry.get("file"));
                if (file.isEmpty()) {
                    String version = JsonValues.asText(entry.get("version"));
                    file = version.isEmpty() ? "" : version + ".json";
                }
                if (!file.isEmpty() && Files.exists(asset.storageDir().resolve(file))) {
                    valid.add(entry);
                }
            }
            String active = manifest.hasNonNull("active_version")
                    ? JsonValues.asText(manifest.get("active_version")) : null;
            // lambda 只能捕获 effectively final 的局部量，而 active 随后会被回退赋值
            String declaredActive = active;
            boolean activeValid = declaredActive != null && valid.stream()
                    .anyMatch(entry -> declaredActive.equals(JsonValues.asText(entry.get("version"))));
            if (active != null && !activeValid) {
                active = valid.isEmpty() ? null : JsonValues.asText(valid.get(valid.size() - 1).get("version"));
            }
            String previousActive = manifest.hasNonNull("active_version")
                    ? JsonValues.asText(manifest.get("active_version")) : null;
            boolean sameActive = active == null ? previousActive == null : active.equals(previousActive);
            if (valid.size() != versions.size() || !sameActive) {
                ArrayNode validArray = Json.arr();
                valid.forEach(validArray::add);
                manifest.set("versions", validArray);
                if (active == null) {
                    manifest.putNull("active_version");
                } else {
                    manifest.put("active_version", active);
                }
                saveManifest(asset, manifest);
                LOG.info("manifest 校准：有效版本数变化", AppLog.fields()
                        .put("asset", asset.assetId())
                        .put("valid", (long) valid.size())
                        .put("total", (long) versions.size())
                        .put("active", active)
                        .build());
            }
        } catch (RuntimeException error) {
            LOG.warn("manifest 校准失败", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
        }
    }

    // ── 模板 / 版本 / 草稿 ──

    /** 切换资产模板：原子覆盖私有模板快照，草稿与历史版本保持不变。 */
    public void saveTemplate(AssetDefinition asset, JsonNode template) {
        writeJson(asset.templatePath(), template);
    }

    public JsonNode loadTemplate(AssetDefinition asset) {
        JsonNode template = Json.readIfExists(asset.templatePath());
        if (template == null) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_MISSING,
                    "图谱模板缺失：" + asset.templatePath(), 500);
        }
        return template;
    }

    public boolean validVersionName(String version) {
        return version != null && VERSION_NAME.matcher(version).matches();
    }

    public ObjectNode loadVersionFile(AssetDefinition asset, String version) {
        if (!validVersionName(version)) {
            throw new GraphBuilderException(ErrorCodes.VERSION_INVALID, "版本名非法：" + version, 400);
        }
        JsonNode document = Json.readIfExists(paths.versionFile(asset.assetId(), version));
        if (!JsonValues.isObject(document)) {
            throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + version, 404);
        }
        return (ObjectNode) document;
    }

    /** 读草稿；不存在或损坏返回 null（与 Node 侧 catch → null 一致）。 */
    public ObjectNode loadDraft(AssetDefinition asset) {
        // 无草稿（首次使用）是正常路径，对应 Node 的 error.code === 'ENOENT'：一条日志都不打
        if (!Files.isRegularFile(asset.draftPath())) {
            return null;
        }
        try {
            JsonNode draft = Json.read(asset.draftPath());
            return JsonValues.isObject(draft) ? (ObjectNode) draft : null;
        } catch (RuntimeException error) {
            // 文件损坏 / 无权限必须留痕，否则会被当成「没有草稿」，用户下一次保存就把内容覆盖了
            LOG.warn("草稿读取失败（按无草稿处理）", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("path", asset.draftPath().toString())
                    .error("error", error)
                    .build());
            return null;
        }
    }

    public int nextVersionNumber(ObjectNode manifest) {
        int max = 0;
        for (JsonNode entry : manifest.path("versions")) {
            String version = JsonValues.asText(entry.get("version"));
            var matcher = VERSION_NUMBER.matcher(version);
            if (matcher.matches()) {
                max = Math.max(max, Integer.parseInt(matcher.group(1)));
            }
        }
        return max + 1;
    }

    /** 保存草稿的可选行为。 */
    public record SaveOptions(boolean force, boolean skipArchive, ObjectNode sourceModel) {

        public static SaveOptions defaults() {
            return new SaveOptions(false, false, null);
        }
    }

    /** 保存结果：落盘后的最终摘要（调用方必须同步，否则会带着旧摘要去做质检并误报 G02）。 */
    public record SaveResult(String sourceDigest, String updatedAt) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("sourceDigest", sourceDigest);
            node.put("updatedAt", updatedAt);
            return node;
        }
    }

    /**
     * 保存草稿：归档旧稿 → 骤减防线 → 补默认名与时间戳 → 合并审核日志 → 同步源模型 → 落盘。
     */
    public SaveResult saveDraft(AssetDefinition asset, ObjectNode document, SaveOptions options) {
        SaveOptions opts = options == null ? SaveOptions.defaults() : options;
        if (document == null || !JsonValues.isArray(document.get("nodes"))
                || !JsonValues.isArray(document.get("edges"))) {
            throw new GraphBuilderException(ErrorCodes.DRAFT_INVALID, "草稿必须包含 nodes/edges 数组", 400);
        }
        try {
            Files.createDirectories(asset.draftPath().getParent());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        // 暂存源模型的匹配摘要：按 nodes/edges 内容比对（metadata 里的文件名/时间戳/摘要指针不参与）
        String incomingDigest = GraphDigests.draftContentDigest(document);
        ObjectNode existing = loadDraft(asset);
        if (existing != null && JsonValues.isArray(existing.get("nodes")) && !opts.skipArchive()) {
            // 只比对实质内容：metadata 里全是时间戳/领域标注等非结构性字段，会造成假差异
            ObjectNode strippedExisting = existing.deepCopy();
            strippedExisting.remove("metadata");
            ObjectNode strippedIncoming = document.deepCopy();
            strippedIncoming.remove("metadata");
            boolean same = GraphDigests.documentDigest(strippedExisting)
                    .equals(GraphDigests.documentDigest(strippedIncoming));
            if (!same) {
                archiveDraft(asset, existing);
                // 覆盖防线：新草稿规模骤减（<一半且原有 ≥10 节点）时默认拒绝——
                // 「自动保存小图盖掉大图」的事故入口。手动确认的保存带 force=true 放行；历史已归档可恢复。
                int existingNodes = existing.get("nodes").size();
                int incomingNodes = document.get("nodes").size();
                if (!opts.force() && existingNodes >= 10 && incomingNodes < existingNodes * 0.5) {
                    throw new GraphBuilderException(ErrorCodes.DRAFT_SHRINK_GUARD,
                            "本次保存会把草稿从 " + existingNodes + " 节点覆盖为 " + incomingNodes
                                    + " 节点（规模骤减超一半），已拦截。原草稿已归档到草稿历史；"
                                    + "确要覆盖请使用手动保存，或到「草稿历史」恢复。", 409);
                }
            }
        }

        // 文档级命名：无 name 时自动生成默认名（资产名 + 日期）
        ObjectNode metadata = JsonValues.objectField(document, "metadata", true);
        if (!JsonValues.text(metadata.get("name"))) {
            String assetName = JsonValues.asText(asset.registry().get("name"));
            if (assetName.isEmpty()) {
                assetName = asset.assetId();
            }
            metadata.put("name", assetName + " - " + Timestamps.now().substring(0, 10));
        }
        metadata.put("status", "draft");
        metadata.put("updated_at", Timestamps.now());
        mergeReviewLog(document, existing);

        // ── SourceModel 同步 ──
        // 1) 自动建图/新导入：暂存模型与本次文档摘要一致 → 直接转正（源模型即真源）
        // 2) 辅助建图/画布编辑：保留既有源模型（Node 侧此处按文档反推可同步字段，见下方 TODO）
        // 3) 历史资产（无源模型、无暂存）：不自动回填
        ObjectNode sourceModel = opts.sourceModel() == null ? null : SourceModel.normalize(opts.sourceModel());
        if (sourceModel == null) {
            ObjectNode staged = readStagedSourceModel(asset);
            if (staged != null && incomingDigest.equals(JsonValues.asText(staged.get("documentDigest")))) {
                sourceModel = SourceModel.normalize(staged.get("model"));
            } else {
                ObjectNode base = staged != null && JsonValues.isObject(staged.get("model"))
                        ? (ObjectNode) staged.get("model")
                        : readDraftSourceModel(asset);
                // TODO(phase-2): 移植 source-model.js 的 fromGraphDocument（按文档反推可同步字段，
                //   保留未知列与推导元数据）。当前保持既有源模型不变，摘要口径仍然自洽。
                sourceModel = base;
            }
        }
        if (sourceModel != null) {
            ObjectNode sourceFile = JsonValues.objectField(sourceModel, "sourceFile", true);
            if (!JsonValues.text(sourceFile.get("name"))) {
                sourceFile.put("name", JsonValues.asText(metadata.get("sourceFileName")));
            }
            if (!JsonValues.text(sourceFile.get("sheet"))) {
                sourceFile.put("sheet", JsonValues.asText(metadata.get("sheetName")));
            }
            if (!JsonValues.text(sourceFile.get("importedAt"))) {
                sourceFile.put("importedAt", Timestamps.now());
            }
            sourceModel = SourceModel.normalize(sourceModel);
            metadata.put("sourceDigest", JsonValues.asText(sourceModel.get("canonicalDigest")));
            writeDraftSourceModel(asset, sourceModel);
            clearStagedSourceModel(asset);
        }

        writeJson(asset.draftPath(), document);
        return new SaveResult(JsonValues.asText(metadata.get("sourceDigest")),
                JsonValues.asText(metadata.get("updated_at")));
    }

    /** 审计日志只追加：调用方文档可能来自较早快照，落盘前与磁盘草稿合并，避免覆盖历史 review_log。 */
    private void mergeReviewLog(ObjectNode document, ObjectNode existing) {
        List<JsonNode> incoming = list(document.path("metadata").get("review_log"));
        List<JsonNode> history = existing == null ? List.of() : list(existing.path("metadata").get("review_log"));
        if (incoming.isEmpty() && history.isEmpty()) {
            return;
        }
        List<String> seen = new ArrayList<>();
        ArrayNode merged = Json.arr();
        List<JsonNode> all = new ArrayList<>(history);
        all.addAll(incoming);
        for (JsonNode entry : all) {
            String key = Json.write(entry);
            if (seen.contains(key)) {
                continue;
            }
            seen.add(key);
            merged.add(entry);
        }
        while (merged.size() > 200) {
            merged.remove(0);
        }
        JsonValues.objectField(document, "metadata", true).set("review_log", merged);
    }

    // ── 草稿历史 ──

    /**
     * 每次覆盖草稿前归档一份（毫秒+随机命名，同毫秒多次保存不互相覆盖），
     * 只保留最近 {@code draft-history-keep} 份。源模型随草稿一起归档，恢复时才能还原同一份源表快照。
     */
    public String archiveDraft(AssetDefinition asset, ObjectNode existing) {
        if (existing == null) {
            return null;
        }
        Path dir = paths.draftHistoryDir(asset.assetId());
        try {
            Files.createDirectories(dir);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        String stamp = Timestamps.now().replaceAll("[:.TZ]", "-").replaceAll("-+$", "");
        String random = randomToken();
        int nodes = JsonValues.isArray(existing.get("nodes")) ? existing.get("nodes").size() : 0;
        String name = "draft-" + stamp + "-" + random + "-" + nodes + "n.json";
        writeJson(dir.resolve(name), existing);
        ObjectNode source = readDraftSourceModel(asset);
        if (source != null) {
            writeJson(dir.resolve(name.replaceAll("\\.json$", ".source.json")), source);
        }
        pruneHistory(dir);
        return name;
    }

    private void pruneHistory(Path dir) {
        List<Path> files = historyFiles(dir);
        int keep = properties.getDraftHistoryKeep();
        int index = 0;
        while (files.size() - index > keep) {
            Path expired = files.get(index++);
            try {
                Files.deleteIfExists(expired);
                // 源模型快照与主快照成对归档，必须一起删：它不匹配主快照正则，
                // 只裁主快照会让 .source.json 无界累积
                Files.deleteIfExists(expired.resolveSibling(
                        expired.getFileName().toString().replaceAll("\\.json$", ".source.json")));
            } catch (IOException error) {
                LOG.warn("草稿历史清理失败", AppLog.fields().error("error", error).build());
            }
        }
    }

    private List<Path> historyFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            return stream
                    .filter(path -> DRAFT_HISTORY_FILE_RE.matcher(path.getFileName().toString()).matches())
                    .sorted(Comparator.comparing((Path path) -> path.getFileName().toString()))
                    .toList();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** 草稿历史列表（新→旧）。坏历史条目按 0 展示，不阻塞列表。 */
    public ArrayNode listDraftHistory(AssetDefinition asset) {
        ArrayNode items = Json.arr();
        List<Path> files = new ArrayList<>(historyFiles(paths.draftHistoryDir(asset.assetId())));
        files.sort(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed());
        for (Path file : files) {
            int nodes = 0;
            int edges = 0;
            String savedAt = "";
            JsonNode document = Json.readIfExists(file);
            if (JsonValues.isObject(document)) {
                nodes = JsonValues.isArray(document.get("nodes")) ? document.get("nodes").size() : 0;
                edges = JsonValues.isArray(document.get("edges")) ? document.get("edges").size() : 0;
                savedAt = JsonValues.asText(document.path("metadata").get("updated_at"));
            }
            if (savedAt.isEmpty()) {
                savedAt = mtime(file);
            }
            ObjectNode item = Json.obj();
            item.put("file", file.getFileName().toString());
            item.put("savedAt", savedAt);
            item.put("nodes", nodes);
            item.put("edges", edges);
            item.put("bytes", size(file));
            items.add(item);
        }
        return items;
    }

    public ObjectNode loadDraftHistoryFile(AssetDefinition asset, String file) {
        if (file == null || !DRAFT_HISTORY_FILE_RE.matcher(file).matches()) {
            throw new GraphBuilderException(ErrorCodes.DRAFT_HISTORY_INVALID, "非法的历史文件名", 400);
        }
        Path full = paths.draftHistoryDir(asset.assetId()).resolve(file);
        JsonNode document = Json.readIfExists(full);
        if (!JsonValues.isObject(document)) {
            throw new GraphBuilderException(ErrorCodes.DRAFT_HISTORY_NOT_FOUND, "历史草稿不存在：" + file, 404);
        }
        return (ObjectNode) document;
    }

    // ── 源模型持久化（草稿 / 暂存）──

    public ObjectNode readDraftSourceModel(AssetDefinition asset) {
        JsonNode model = Json.readIfExists(paths.draftSourceModel(asset.assetId()));
        return JsonValues.isObject(model) ? (ObjectNode) model : null;
    }

    /** 读版本配对的源表快照；缺失或损坏返回 null（Node 的 {@code readJsonIfExists} 同口径）。 */
    public ObjectNode readVersionSourceModel(AssetDefinition asset, String version) {
        JsonNode model = Json.readIfExists(paths.versionSourceModel(asset.assetId(), version));
        return JsonValues.isObject(model) ? (ObjectNode) model : null;
    }

    /**
     * 按作用域取源模型，对应 {@code routes/org-graph.js} 的 {@code resolveSourceModelScope}。
     *
     * @param model 归一化后的源模型；草稿、版本快照、图谱反推三条路都没有时为 null
     * @param scope 实际生效的作用域标签（{@code draft} / {@code graph-backfill} / 版本名），
     *              导出响应头 {@code X-Source-Scope} 用它而不是请求里的原始值
     */
    public record SourceModelScope(ObjectNode model, String scope) {
    }

    /**
     * 读取指定作用域的源模型：草稿 / 历史版本（历史资产无源表快照时按草稿图谱反推，不落盘）。
     *
     * <p>三条判定顺序不可换，其中两条容易踩：
     * <ul>
     *   <li>{@code version} 作用域下<b>只查快照文件</b>，不查 manifest。所以一个 manifest 里
     *       根本没有的版本名（{@code org-graph-v9}）得到的是 404
     *       {@code SOURCE_MODEL_NOT_FOUND} 而不是 {@code VERSION_NOT_FOUND}；</li>
     *   <li>版本名合法性校验发生在查文件<b>之前</b>，{@code ../evil} 这类值先被 400
     *       {@code VERSION_INVALID} 拦下，不会走到路径拼接；</li>
     *   <li>草稿源表读出后必须再 {@code normalize} 一次——落盘文件可能是旧 schema，
     *       直接交给导出会让 {@code canonicalDigest} 与 {@code X-Source-Digest} 对不上。</li>
     * </ul>
     */
    public SourceModelScope resolveSourceModelScope(AssetDefinition asset, String scope, String version) {
        if ("version".equals(scope)) {
            ObjectNode manifest = loadManifest(asset);
            String target = version != null && !version.isEmpty()
                    ? version
                    : JsonValues.asText(manifest.get("active_version"));
            if (target.isEmpty()) {
                throw new GraphBuilderException(ErrorCodes.NO_PUBLISHED_VERSION, "该资产尚无已发布版本", 404);
            }
            if (!validVersionName(target)) {
                throw new GraphBuilderException(ErrorCodes.VERSION_INVALID, "版本名非法：" + target, 400);
            }
            ObjectNode snapshot = readVersionSourceModel(asset, target);
            if (snapshot == null) {
                throw new GraphBuilderException(ErrorCodes.SOURCE_MODEL_NOT_FOUND,
                        "版本 " + target + " 没有源模型快照（该版本发布早于 SourceModel 落盘）", 404);
            }
            return new SourceModelScope(SourceModel.normalize(snapshot), target);
        }
        ObjectNode draftModel = readDraftSourceModel(asset);
        if (draftModel != null) {
            return new SourceModelScope(SourceModel.normalize(draftModel), "draft");
        }
        ObjectNode draft = loadDraft(asset);
        if (draft != null) {
            ObjectNode options = Json.obj();
            options.put("origin", "graph-backfill");
            return new SourceModelScope(SourceModel.fromGraphDocument(draft, options), "graph-backfill");
        }
        return new SourceModelScope(null, "draft");
    }

    /**
     * 写草稿源表。Node 的 {@code writeDraftSourceModel} 会**再归一化一次**并注入 {@code assetId}
     * （键落在最后，因为它是归一化之后才补上的），前端与导出脚本按这个键认资产归属。
     */
    public void writeDraftSourceModel(AssetDefinition asset, ObjectNode model) {
        ObjectNode normalized = SourceModel.normalize(model);
        normalized.put("assetId", asset.assetId());
        writeJson(paths.draftSourceModel(asset.assetId()), normalized);
    }

    public ObjectNode readStagedSourceModel(AssetDefinition asset) {
        JsonNode staged = Json.readIfExists(paths.stagedSourceModel(asset.assetId()));
        return JsonValues.isObject(staged) ? (ObjectNode) staged : null;
    }

    /**
     * 暂存源表（自动建图落草稿前的中转）。对应 Node 的 {@code stageSourceModel}：
     * 同样归一化并注入 {@code assetId}。
     *
     * @return 归一化后的模型（Node 的 {@code stageSourceModel} 也 {@code return normalized}）：
     *         {@code POST /extract} 的两条零模型通道要读它的 {@code schema} / {@code canonicalDigest} /
     *         {@code origin} / {@code rows.length} / {@code headers.length} 拼 {@code sourceModel} 摘要，
     *         并回填 {@code document.metadata.sourceDigest}。批次 3D-3 之前返回 {@code void}。
     */
    public ObjectNode writeStagedSourceModel(AssetDefinition asset, ObjectNode model, String documentDigest) {
        ObjectNode normalized = SourceModel.normalize(model);
        normalized.put("assetId", asset.assetId());
        ObjectNode staged = Json.obj();
        staged.put("documentDigest", documentDigest);
        staged.put("stagedAt", Timestamps.now());
        staged.set("model", normalized);
        writeJson(paths.stagedSourceModel(asset.assetId()), staged);
        return normalized;
    }

    public void clearStagedSourceModel(AssetDefinition asset) {
        try {
            Files.deleteIfExists(paths.stagedSourceModel(asset.assetId()));
        } catch (IOException error) {
            LOG.warn("清理暂存源模型失败", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
        }
    }

    // ── 质检结果落盘 ──

    /**
     * 质检结果落盘：{@code <asset>/quality/scans/latest.json}（单文件，永远只有当前草稿这一份）。
     * 记录完整扫描报告（未分页、未筛选）与摘要信息，便于刷新/重启后追溯与复用同一口径。
     *
     * <p>键序照抄 Node 的 {@code Object.assign({}, report, meta, {savedAt})}：meta 里与 report
     * 重名的键（{@code modelSource} / {@code modelDerived}）原位覆盖，新键（{@code documentDigest}）
     * 追加到 report 之后，{@code savedAt} 永远最后。report 不是扫描产物（没有 findings 数组）时
     * 返回 null 且不写盘。
     *
     * @param meta 追加的摘要信息，可为 null
     * @return 实际落盘的记录（含 {@code savedAt}），未落盘时为 null
     */
    public ObjectNode saveScanReport(AssetDefinition asset, ObjectNode report, ObjectNode meta) {
        if (report == null || !JsonValues.isArray(report.get("findings"))) {
            return null;
        }
        Path dir = paths.qualityDir(asset.assetId(), "scans");
        ObjectNode record = report.deepCopy();
        if (JsonValues.isObject(meta)) {
            record.setAll(meta);
        }
        record.put("savedAt", Timestamps.now());
        writeJson(dir.resolve("latest.json"), record);
        // 质检结果只保留最新一份（历史文件顺带清掉）
        pruneDirByMtime(dir, 1);
        return record;
    }

    /**
     * 提议报告落盘：{@code <asset>/quality/proposals/<proposalId>.json}，对应 Node 的
     * {@code saveProposalReport}。
     *
     * <p>与 {@link #saveScanReport} 的两处差别都是刻意的：不追加 {@code savedAt}
     * （提议报告自带 {@code generatedAt}，再盖一个时间戳会让「同一份提议」在两版实现间产生 diff），
     * 也不做 {@code findings} 数组校验（提议报告本来就没有 findings）。
     * 增强提议与质检结果一一对应，同样只保留最新一份。
     */
    public void saveProposalReport(AssetDefinition asset, ObjectNode report) {
        if (report == null) {
            return;
        }
        Path dir = paths.qualityDir(asset.assetId(), "proposals");
        writeJson(dir.resolve(JsonValues.jsText(report.get("proposalId")) + ".json"), report);
        pruneDirByMtime(dir, 1);
    }

    /** 审核会话目录 {@code <asset>/quality/reviews}（{@code ReviewStore} 的落盘位置）。 */
    public Path reviewsDir(AssetDefinition asset) {
        return ReviewStore.reviewDirFor(asset.storageDir());
    }

    /**
     * 按 mtime 只保留最新的 {@code keep} 份 {@code *.json}，返回删除数量。
     * 对应 Node 的 {@code pruneDirByMtime}：目录不存在返回 0，单个文件删不掉只跳过。
     */
    private int pruneDirByMtime(Path dir, int keep) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparingLong(AssetStore::mtimeMillis).reversed())
                    .toList();
        } catch (IOException | RuntimeException error) {
            LOG.warn("质检产物目录不可读", AppLog.fields()
                    .put("dir", dir.toString())
                    .error("error", error)
                    .build());
            return 0;
        }
        int removed = 0;
        for (Path path : files.subList(Math.min(keep, files.size()), files.size())) {
            try {
                Files.deleteIfExists(path);
                removed += 1;
            } catch (IOException | RuntimeException error) {
                LOG.warn("质检产物清理失败", AppLog.fields()
                        .put("file", path.getFileName().toString())
                        .error("error", error)
                        .build());
            }
        }
        return removed;
    }

    private static long mtimeMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException error) {
            return 0L;
        }
    }

    // ── 删除：资产目录 / 草稿 / 版本文件 / 质量产物 ──

    /**
     * 清空质量流水线产物：{@code quality/{scans,proposals,reviews}} 下的 {@code *.json}。
     *
     * <p>对应 Node 侧 {@code clearQualityArtifacts}。草稿被整体替换或丢弃后，旧任务与新的
     * 质检结果不再一一对应，必须一起作废；单个文件删不掉只记日志、不阻塞（Node 同为 try/catch 吞掉）。
     * 灰度期 Node 版仍会往这三个目录落盘，Java 侧同样要能清。
     */
    public void clearQualityArtifacts(AssetDefinition asset) {
        for (String name : QUALITY_ARTIFACT_DIRS) {
            Path dir = paths.qualityDir(asset.assetId(), name);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> stream = Files.list(dir)) {
                files = stream.filter(path -> path.getFileName().toString().endsWith(".json")).toList();
            } catch (IOException error) {
                LOG.warn("质量产物目录不可读", AppLog.fields()
                        .put("dir", dir.toString())
                        .error("error", error)
                        .build());
                continue;
            }
            for (Path file : files) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException error) {
                    LOG.warn("清理质量产物失败", AppLog.fields()
                            .put("file", file.getFileName().toString())
                            .error("error", error)
                            .build());
                }
            }
        }
    }

    /**
     * 丢弃草稿：只删草稿文件本身。源表快照（{@code drafts/source-model.json}）、暂存与草稿历史
     * 一律保留——与 Node 的 {@code rmSync(draftPath, {force: true})} 同范围。
     *
     * @return 删除前草稿是否存在（Node 侧的 {@code hadDraft}，决定要不要记审计）
     */
    public boolean deleteDraft(AssetDefinition asset) {
        boolean hadDraft = Files.exists(asset.draftPath());
        try {
            Files.deleteIfExists(asset.draftPath());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return hadDraft;
    }

    /**
     * 删除历史版本文件。Node 只删 {@code <version>.json}，随版本固化的源表快照
     * （{@code <version>.source.json}）与质检报告（{@code quality/<version>.quality.json}）保留；
     * 这里保持同范围，避免与 Node 版共库时出现「一边删一边留」的分叉。
     */
    public void deleteVersionFile(AssetDefinition asset, String version) {
        try {
            Files.deleteIfExists(paths.versionFile(asset.assetId(), version));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * 删除资产的整个存储目录：私有模板 / 草稿与历史 / 全部版本 / 质量产物一并消失。
     * 对应 {@code fs.rmSync(storageDir, {recursive: true, force: true})}。
     *
     * <p>递归删除前先做一次容器校验：{@code storageDir} 由注册表里的 assetId 拼出，而注册表是
     * 磁盘上可被人工编辑的 JSON。已部署到图库的内容不归因到资产，Node 与 Java 都不自动删。
     */
    public void deleteStorageDir(AssetDefinition asset) {
        Path root = asset.storageDir().toAbsolutePath().normalize();
        Path container = paths.orgStorageDir().toAbsolutePath().normalize();
        if (root.equals(container) || !root.startsWith(container)) {
            throw new GraphBuilderException(ErrorCodes.ASSET_ID_INVALID,
                    "assetId 非法，拒绝删除存储目录：" + asset.assetId(), 400);
        }
        deleteRecursively(root);
    }

    private void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> tree;
        try (Stream<Path> stream = Files.walk(root)) {
            // 先删叶子再删目录：Files.walk 是前序，倒过来即是后序
            tree = stream.sorted(Comparator.reverseOrder()).toList();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        for (Path path : tree) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    // ── 小工具 ──

    private void writeJson(Path file, JsonNode value) {
        AssetRegistryStore.atomicWrite(file, value);
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(items::add);
        }
        return items;
    }

    private static String randomToken() {
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder builder = new StringBuilder(4);
        for (int index = 0; index < 4; index += 1) {
            builder.append(alphabet.charAt((int) (Math.random() * alphabet.length())));
        }
        return builder.toString();
    }

    private static String mtime(Path file) {
        try {
            return Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()).toString();
        } catch (IOException error) {
            return "";
        }
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException error) {
            return 0L;
        }
    }
}
