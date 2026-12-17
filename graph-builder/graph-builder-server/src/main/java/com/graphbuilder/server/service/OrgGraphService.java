package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.TemplateDrivenGraphValidator;
import com.graphbuilder.core.template.ValidationReport;
import com.graphbuilder.core.template.X6GraphTemplateValidator;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 图谱资产服务：模板 / 草稿 / 版本 / 发布 / 回滚。
 *
 * <p>移植自 {@code routes/org-graph.js} 的资产生命周期部分。发布语义：单 active（无 alias 灰度），
 * 回退 = 版本列表重发旧版。发布门禁两关必须同时通过：
 * <ol>
 *   <li>资产校验器（{@link TemplateDrivenGraphValidator}，骨架）；</li>
 *   <li>X6 模板校验器（{@link X6GraphTemplateValidator}，字段/枚举/条件必填）。</li>
 * </ol>
 */
@Service
public class OrgGraphService {

    /** Node 的 {@code createLogger('org-graph')}：整个路由面共用这一个模块名。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    private final AssetRegistryStore registry;
    private final AssetStore assetStore;
    private final QualityPipelineService quality;
    private final GraphBuilderProperties properties;

    public OrgGraphService(AssetRegistryStore registry, AssetStore assetStore, QualityPipelineService quality,
                           GraphBuilderProperties properties) {
        this.registry = registry;
        this.assetStore = assetStore;
        this.quality = quality;
        this.properties = properties;
    }

    public AssetRegistryStore registry() {
        return registry;
    }

    public AssetStore assetStore() {
        return assetStore;
    }

    public AssetDefinition resolve(String assetId) {
        return registry.resolve(assetId);
    }

    // ── 资产与模板 ──

    public List<ObjectNode> listAssets() {
        List<ObjectNode> result = new ArrayList<>();
        for (ObjectNode record : registry.records()) {
            try {
                result.add(assetSummary(record));
            } catch (RuntimeException error) {
                // 坏模板/坏 manifest 跳过，不让列表整体 500
                LOG.warn("资产摘要失败", AppLog.fields()
                        .put("asset", JsonValues.asText(record.get("assetId")))
                        .error("error", error)
                        .build());
            }
        }
        return result;
    }

    private ObjectNode assetSummary(ObjectNode record) {
        AssetDefinition asset = registry.buildAsset(record);
        JsonNode template = assetStore.loadTemplate(asset);
        ObjectNode manifest = assetStore.loadManifest(asset);
        List<JsonNode> versions = new ArrayList<>();
        manifest.path("versions").forEach(versions::add);
        String activeVersion = manifest.hasNonNull("active_version")
                ? JsonValues.asText(manifest.get("active_version")) : null;
        JsonNode activeEntry = versions.stream()
                .filter(entry -> activeVersion != null && activeVersion.equals(JsonValues.asText(entry.get("version"))))
                .findFirst().orElse(null);

        boolean hasDraft = Files.isRegularFile(asset.draftPath());
        boolean draftPublished = false;
        if (hasDraft && activeVersion != null) {
            ObjectNode draftDoc = assetStore.loadDraft(asset);
            JsonNode activeDoc = Json.readIfExists(assetStore.paths().versionFile(asset.assetId(), activeVersion));
            if (draftDoc != null && JsonValues.isObject(activeDoc)) {
                draftPublished = GraphDigests.contentOnlyDigest(draftDoc)
                        .equals(GraphDigests.contentOnlyDigest(activeDoc));
            }
        }

        ObjectNode summary = Json.obj();
        summary.put("assetId", asset.assetId());
        String name = JsonValues.asText(record.get("name"));
        if (name.isEmpty()) {
            name = JsonValues.asText(template.get("name"));
        }
        summary.put("name", name.isEmpty() ? asset.assetId() : name);
        summary.put("name_en", JsonValues.asText(template.get("name_en")));
        summary.put("description", JsonValues.asText(record.get("description")));
        summary.put("builtin", false);
        summary.put("createdAt", JsonValues.asText(record.get("createdAt")));
        summary.put("templateId", JsonValues.asText(template.get("template_id")));
        summary.put("templateVersion", JsonValues.asText(template.get("template_version")));
        summary.set("nodeTypes", typeNames(template.get("node_types")));
        summary.set("edgeTypes", typeNames(template.get("edge_types")));
        summary.put("hasPublished", !versions.isEmpty());
        summary.put("versionCount", versions.size());
        summary.put("latestPublishedAt", versions.isEmpty() ? null
                : JsonValues.asText(versions.get(versions.size() - 1).get("published_at")));
        summary.put("activeVersion", activeVersion);
        summary.set("activeStats", activeEntry == null ? null : activeEntry.get("stats"));
        summary.put("hasDraft", hasDraft);
        // 发布不删除草稿文件：若仅凭 hasDraft 判定健康状态，已发布资产会永远显示「草稿待发布」
        summary.put("draftPublished", draftPublished);
        summary.put("graphId", activeVersion == null ? null
                : assetStore.paths().assetGraphId(asset.assetId(), activeVersion));
        return summary;
    }

    private ArrayNode typeNames(JsonNode types) {
        ArrayNode names = Json.arr();
        if (JsonValues.isArray(types)) {
            for (JsonNode type : types) {
                names.add(JsonValues.asText(type.get("type")));
            }
        }
        return names;
    }

    public ObjectNode listTemplateLibrary() {
        ObjectNode result = Json.obj();
        ArrayNode templates = Json.arr();
        registry.listTemplateLibrary().forEach(templates::add);
        result.set("templates", templates);
        return result;
    }

    public AssetDefinition registerAsset(ObjectNode body) {
        String assetId = JsonValues.trimmedField(body, "assetId");
        JsonNode template = resolveTemplateSource(body);
        if (template == null) {
            throw new GraphBuilderException(ErrorCodes.TEMPLATE_REQUIRED,
                    "注册资产需提供模板来源：templateKey / template / copyFrom 三选一", 400);
        }
        return registry.register(assetId, JsonValues.trimmedField(body, "name"),
                JsonValues.trimmedField(body, "description"), template);
    }

    private JsonNode resolveTemplateSource(ObjectNode body) {
        String templateKey = JsonValues.trimmedField(body, "templateKey");
        if (!templateKey.isEmpty()) {
            return registry.loadTemplateByKey(templateKey);
        }
        if (JsonValues.isObject(body.get("template"))) {
            return body.get("template");
        }
        String copyFrom = JsonValues.trimmedField(body, "copyFrom");
        if (!copyFrom.isEmpty()) {
            return assetStore.loadTemplate(registry.resolve(copyFrom));
        }
        // 第四种来源：配置的默认模板 key（graph-builder.template.default-key），**默认空 = 关闭**。
        // ⚠ 开启即刻意偏离 Node：Node 在三选一都缺时给 400 ORG_GRAPH_TEMPLATE_REQUIRED
        //   （routes/org-graph.js:3632），这条契约被 OrgGraphServiceAssetTest 的
        //   「模板来源三选一缺失时 400 TEMPLATE_REQUIRED」用例钉着。所以默认必须保持关闭，
        //   只在 Node 版已下线的纯 Java 部署里显式打开（DEFAULT_TEMPLATE_KEY=template.intent.v4）。
        //   注意仍走 loadTemplateByKey ⇒ key 拼错是 404 TEMPLATE_NOT_FOUND，不会静默回落。
        String defaultKey = properties.getTemplate().getDefaultKey();
        if (defaultKey != null && !defaultKey.trim().isEmpty()) {
            return registry.loadTemplateByKey(defaultKey.trim());
        }
        return null;
    }

    // ── 读取 ──

    public ObjectNode status(String assetId) {
        AssetDefinition asset = registry.resolve(assetId);
        ObjectNode manifest = assetStore.loadManifest(asset);
        ObjectNode draft = assetStore.loadDraft(asset);
        ObjectNode draftStatus = null;
        if (draft != null) {
            draftStatus = Json.obj();
            draftStatus.set("document_id", draft.get("document_id"));
            draftStatus.put("nodes", draft.path("nodes").size());
            draftStatus.put("edges", draft.path("edges").size());
            draftStatus.set("updated_at", draft.path("metadata").get("updated_at"));
            draftStatus.put("name", JsonValues.asText(draft.path("metadata").get("name")));
            String status = JsonValues.asText(draft.path("metadata").get("status"));
            draftStatus.put("status", status.isEmpty() ? "draft" : status);
        } else if (!manifest.hasNonNull("active_version")) {
            // 无草稿无发布版本 → 用模板 starter_graph 构造虚拟草稿状态，让前端触发 /load 回退
            JsonNode template = assetStore.loadTemplate(asset);
            JsonNode starterGraph = template.get("starter_graph");
            if (JsonValues.isObject(starterGraph)) {
                draftStatus = Json.obj();
                draftStatus.put("document_id", "starter");
                draftStatus.put("nodes", starterGraph.path("nodes").size());
                draftStatus.put("edges", starterGraph.path("edges").size());
                draftStatus.putNull("updated_at");
                draftStatus.put("is_starter", true);
            }
        }
        ObjectNode result = Json.obj();
        result.put("asset", assetId);
        result.set("activeVersion", manifest.get("active_version"));
        result.set("versions", manifest.path("versions").deepCopy());
        result.set("rollbacks", manifest.has("rollbacks") ? manifest.get("rollbacks").deepCopy() : Json.arr());
        result.set("draft", draftStatus);
        return result;
    }

    /**
     * 加载草稿或指定已发布版本。
     * 不传 version 时优先草稿 → 当前版本 → 模板 starter_graph。
     */
    public ObjectNode load(String assetId, String version) {
        AssetDefinition asset = registry.resolve(assetId);
        ObjectNode manifest = assetStore.loadManifest(asset);
        if (version != null && !version.isEmpty() && !"draft".equals(version)) {
            ObjectNode document = assetStore.loadVersionFile(asset, version);
            document.put("loaded_from", "version");
            return document;
        }
        if (version == null || version.isEmpty() || "draft".equals(version)) {
            ObjectNode draft = assetStore.loadDraft(asset);
            if (draft != null) {
                draft.put("loaded_from", "draft");
                return draft;
            }
            if (version == null || version.isEmpty()) {
                String active = manifest.hasNonNull("active_version")
                        ? JsonValues.asText(manifest.get("active_version")) : null;
                if (active != null) {
                    ObjectNode document = assetStore.loadVersionFile(asset, active);
                    document.put("loaded_from", "version");
                    return document;
                }
            }
            JsonNode template = assetStore.loadTemplate(asset);
            JsonNode starterGraph = template.get("starter_graph");
            if (JsonValues.isObject(starterGraph)) {
                ObjectNode document = Json.obj();
                document.set("nodes", starterGraph.path("nodes").deepCopy());
                document.set("edges", starterGraph.path("edges").deepCopy());
                document.set("metadata", starterGraph.has("metadata")
                        ? starterGraph.get("metadata").deepCopy() : Json.obj());
                ObjectNode templateRef = Json.obj();
                templateRef.put("template_id", JsonValues.asText(template.get("template_id")));
                templateRef.put("template_version", JsonValues.asText(template.get("template_version")));
                document.set("template_ref", templateRef);
                document.put("is_starter", true);
                document.put("loaded_from", "starter");
                return document;
            }
        }
        throw new GraphBuilderException(ErrorCodes.NOT_FOUND, "没有可加载的图谱（无发布版本也无草稿）", 404);
    }

    // ── 校验 ──

    /** 双校验器试跑：资产骨架校验 + 模板三段管线。 */
    public ObjectNode validate(String assetId, JsonNode document) {
        AssetDefinition asset = registry.resolve(assetId);
        JsonNode template = assetStore.loadTemplate(asset);
        ValidationReport assetCheck = TemplateDrivenGraphValidator.validate(document, template);
        ValidationReport templateCheck = X6GraphTemplateValidator.validateGraph(template, document);
        ObjectNode result = Json.obj();
        result.put("valid", assetCheck.valid() && templateCheck.valid());
        ObjectNode validation = Json.obj();
        validation.set("asset", Json.mapper().valueToTree(assetCheck));
        validation.set("template", Json.mapper().valueToTree(templateCheck));
        result.set("validation", validation);
        return result;
    }

    /**
     * {@code POST /review-state}：审核工作台的两关校验 + 待审汇总。
     *
     * <p>传 {@code document}（带 nodes 数组）→ 基于编辑中的内存文档实时计算，{@code scope} 记为
     * {@code edit}；不传 → 读磁盘草稿或已发布版本。模板不可用时**不报错**，两关校验都返回
     * 「valid 且无问题」的空结果（Node 侧同样是 try/catch 吞掉），因为审核面板要的是
     * 「有多少待审」，模板缺失是另一个问题。
     *
     * <p>{@code scope} 判定用的是严格相等（{@code body.scope === 'version'}），不做 trim；
     * {@code version} 走 {@code String(body.version || '')}，因此 {@code 0 / false / ''} 都归空串，
     * 版本范围为空时再回落到 {@code manifest.active_version}。
     */
    public ObjectNode reviewState(String assetId, ObjectNode body) {
        AssetDefinition asset = registry.resolve(assetId);
        JsonNode scopeNode = body.get("scope");
        String scope = scopeNode != null && scopeNode.isTextual() && "version".equals(scopeNode.textValue())
                ? "version" : "draft";
        JsonNode versionNode = body.get("version");
        String version = "version".equals(scope) && JsonValues.truthy(versionNode)
                ? JsonValues.jsString(versionNode) : "";
        JsonNode document = body.get("document");
        if (!JsonValues.isArray(document == null ? null : document.get("nodes"))) {
            if ("version".equals(scope)) {
                if (version.isEmpty()) {
                    version = JsonValues.asText(assetStore.loadManifest(asset).get("active_version"));
                }
                if (version.isEmpty()) {
                    throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "该资产还没有已发布版本", 404);
                }
                document = assetStore.loadVersionFile(asset, version);
            } else {
                document = assetStore.loadDraft(asset);
                if (document == null) {
                    throw new GraphBuilderException(ErrorCodes.DRAFT_MISSING, "没有可读取的草稿", 404);
                }
            }
        } else {
            scope = "edit";
        }

        ValidationReport assetCheck = new ValidationReport();
        ValidationReport templateCheck = new ValidationReport();
        try {
            JsonNode template = assetStore.loadTemplate(asset);
            assetCheck = TemplateDrivenGraphValidator.validate(document, template);
            templateCheck = X6GraphTemplateValidator.validateGraph(template, document);
        } catch (RuntimeException error) {
            // 模板不可用时返回空校验结果
            LOG.debug("review-state 校验跳过", AppLog.fields().error("error", error).build());
        }

        JsonNode metadata = document.get("metadata");
        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.put("scope", scope);
        if (version.isEmpty()) {
            result.putNull("version");
        } else {
            result.put("version", version);
        }
        result.put("checkedAt", Timestamps.now());
        result.put("documentFingerprint", GraphDigests.documentDigest(document));
        ObjectNode documentMeta = Json.obj();
        documentMeta.set("name", metaText(metadata, "name"));
        documentMeta.set("sourceFileName", metaText(metadata, "sourceFileName"));
        documentMeta.set("publishedAt", metaText(metadata, "published_at"));
        documentMeta.set("status", metaText(metadata, "status"));
        result.set("documentMeta", documentMeta);
        JsonNode reviewLog = metadata == null ? null : metadata.get("review_log");
        result.set("reviewLog", JsonValues.isArray(reviewLog) ? reviewLog.deepCopy() : Json.arr());
        ObjectNode validation = Json.obj();
        validation.set("asset", validationSummary(assetCheck));
        validation.set("template", validationSummary(templateCheck));
        result.set("validation", validation);
        return result;
    }

    /** {@code (doc.metadata && doc.metadata[key]) || ''}：假值归空串，真值原样透出（含非字符串）。 */
    private static JsonNode metaText(JsonNode metadata, String key) {
        JsonNode value = metadata == null ? null : metadata.get(key);
        return JsonValues.truthy(value) ? value.deepCopy() : TextNode.valueOf("");
    }

    /** {@code {valid, errorCount, warningCount, errors(最多 50 条)}}——面板只展示前 50 条错误。 */
    private static ObjectNode validationSummary(ValidationReport report) {
        ObjectNode node = Json.obj();
        node.put("valid", report.valid());
        node.put("errorCount", report.errorCount());
        node.put("warningCount", report.getWarnings().size());
        ArrayNode errors = Json.arr();
        report.getErrors().stream().limit(50)
                .forEach(issue -> errors.add(Json.mapper().valueToTree(issue)));
        node.set("errors", errors);
        return node;
    }

    // ── 草稿 ──

    public ObjectNode save(String assetId, ObjectNode body) {
        JsonNode document = body.get("document");
        if (!JsonValues.isObject(document)) {
            throw new GraphBuilderException(ErrorCodes.DOCUMENT_REQUIRED, "缺少 document 字段", 400);
        }
        // 已发布版本只读：只有草稿可写。显式传入非 draft 的版本号一律拒绝——
        // 前端置灰只是体验层，这里才是防绕过兜底（深链或直接构造 HTTP 请求都能跳过前端）。
        String version = JsonValues.trimmedField(body, "version");
        if (!version.isEmpty() && !"draft".equals(version)) {
            throw new GraphBuilderException(ErrorCodes.VERSION_READONLY,
                    "已发布版本 " + version + " 为只读，不能保存；请切换到草稿后编辑", 409);
        }
        AssetDefinition asset = registry.resolve(assetId);
        return assetStore.withLock(asset.assetId(), () -> {
            AssetStore.SaveOptions options = new AssetStore.SaveOptions(
                    JsonValues.booleanValue(body.get("force")), false,
                    JsonValues.asObject(body.get("sourceModel")));
            AssetStore.SaveResult saved = assetStore.saveDraft(asset, (ObjectNode) document, options);
            ObjectNode result = Json.obj();
            result.put("saved", true);
            result.put("asset", asset.assetId());
            result.put("sourceDigest", saved.sourceDigest());
            result.put("updatedAt", saved.updatedAt());
            return result;
        });
    }

    public ObjectNode draftHistory(String assetId) {
        AssetDefinition asset = registry.resolve(assetId);
        ObjectNode result = Json.obj();
        result.put("asset", asset.assetId());
        result.set("items", assetStore.listDraftHistory(asset));
        return result;
    }

    public ObjectNode restoreDraft(String assetId, String file) {
        AssetDefinition asset = registry.resolve(assetId);
        return assetStore.withLock(asset.assetId(), () -> {
            // 归档/保存与历史快照读取放在同一把资产锁内：避免读取后被并发覆盖或裁剪，
            // 也保证「先归档当前草稿再恢复」期间没有其他写者插入。
            ObjectNode document = assetStore.loadDraftHistoryFile(asset, file);
            ObjectNode current = assetStore.loadDraft(asset);
            String archived = current == null ? null : assetStore.archiveDraft(asset, current);
            // 恢复动作本身不再重复归档（上面已归档当前草稿）
            assetStore.saveDraft(asset, document, new AssetStore.SaveOptions(true, true, null));
            ObjectNode result = Json.obj();
            result.put("restored", true);
            result.put("asset", asset.assetId());
            result.put("file", file);
            result.put("nodes", document.path("nodes").size());
            result.put("edges", document.path("edges").size());
            result.put("previousArchivedAs", archived);
            return result;
        });
    }

    // ── 发布 ──

    public boolean publishApprovalEnabled() {
        return properties.isPublishApprovalRequired();
    }

    /** 发布入口：审批开启时转为发布申请，否则直接发版。 */
    public ObjectNode publish(String assetId, ObjectNode body) {
        JsonNode document = body.get("document");
        if (!JsonValues.isObject(document)) {
            throw new GraphBuilderException(ErrorCodes.DOCUMENT_REQUIRED, "缺少 document 字段", 400);
        }
        AssetDefinition asset = registry.resolve(assetId);
        String note = JsonValues.trimmedField(body, "note");
        return assetStore.withLock(asset.assetId(), () -> publishApprovalEnabled()
                ? createPublishRequest(asset, (ObjectNode) document, note)
                : publishDocument(asset, (ObjectNode) document, note, null));
    }

    /** 发布：门禁 → 两关校验 → 不可变版本文件 + manifest active 更新。 */
    public ObjectNode publishDocument(AssetDefinition asset, ObjectNode document, String note, ObjectNode model) {
        return publishDocument(asset, document, note, model, false);
    }

    /**
     * @param skipDigestCheck 审批通过路径传 {@code true}：复核对象是提交时固化的快照，
     *   源表用请求自带的快照配对，不能拿「当前草稿源表」比对（草稿已推进时摘要必然不等，会误判漂移）。
     */
    public ObjectNode publishDocument(AssetDefinition asset, ObjectNode document, String note, ObjectNode model,
                                      boolean skipDigestCheck) {
        AppLogger.Timer publishTimer = LOG.timer();
        LOG.info("发布开始", AppLog.fields()
                .put("asset", asset.assetId())
                .put("noteLength", (long) (note == null ? "" : note).length())
                .put("nodes", (long) document.path("nodes").size())
                .put("edges", (long) document.path("edges").size())
                .build());
        // 门禁：质检扫描 error 硬阻断（与 /release-gate 预检同口径）
        ObjectNode gate = quality.qualityScanGate(asset, document, model, skipDigestCheck);
        if (gate != null && JsonValues.isObject(gate.get("blocker"))) {
            ArrayNode blockers = Json.arr();
            blockers.add(gate.get("blocker"));
            LOG.warn("发布被质量门禁阻断", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("blocker", gate.get("blocker"))
                    .build());
            QualityPipelineService.throwReleaseGate(blockers);
        }
        JsonNode template = assetStore.loadTemplate(asset);
        ValidationReport assetCheck = TemplateDrivenGraphValidator.validate(document, template);
        ValidationReport templateCheck = X6GraphTemplateValidator.validateGraph(template, document);
        if (!assetCheck.valid() || !templateCheck.valid()) {
            LOG.warn("发布校验未通过", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("assetErrors", (long) assetCheck.errorCount())
                    .put("templateErrors", (long) templateCheck.errorCount())
                    .build());
            ObjectNode validation = Json.obj();
            validation.set("asset", Json.mapper().valueToTree(assetCheck));
            validation.set("template", Json.mapper().valueToTree(templateCheck));
            throw new GraphBuilderException(ErrorCodes.VALIDATION_FAILED, "发布校验未通过", 400)
                    .withValidation(validation);
        }

        ObjectNode manifest = assetStore.loadManifest(asset);
        String version = "org-graph-v" + assetStore.nextVersionNumber(manifest);
        String publishedAt = Timestamps.now();
        ObjectNode metadata = JsonValues.objectField(document, "metadata", true);
        metadata.put("published_at", publishedAt);
        metadata.put("publish_note", note == null ? "" : note);
        metadata.put("status", "published");
        String contentDigest = GraphDigests.documentDigest(document);
        ObjectNode stats = Json.obj();
        stats.put("nodes", document.path("nodes").size());
        stats.put("edges", document.path("edges").size());

        AssetRegistryStore.atomicWrite(assetStore.paths().versionFile(asset.assetId(), version), document);
        ObjectNode sourceSnapshot = snapshotSourceModel(asset, document, version, model);
        ObjectNode qualityReport = writePublishQualityReport(asset, version, publishedAt, stats,
                assetCheck, templateCheck, gate);

        ObjectNode entry = Json.obj();
        entry.put("version", version);
        entry.put("file", version + ".json");
        entry.put("document_id", JsonValues.asText(document.get("document_id")).isEmpty()
                ? "org-graph-doc" : JsonValues.asText(document.get("document_id")));
        entry.put("document_version", JsonValues.asText(document.get("document_version")).isEmpty()
                ? "1.0.0" : JsonValues.asText(document.get("document_version")));
        entry.put("template_id", JsonValues.asText(document.path("template_ref").get("template_id")));
        entry.put("published_at", publishedAt);
        entry.put("note", note == null ? "" : note);
        entry.put("name", JsonValues.asText(metadata.get("name")));
        entry.set("stats", stats);
        entry.put("quality_report", JsonValues.asText(qualityReport.get("file")));
        entry.set("source", sourceSnapshot);
        if (!JsonValues.isArray(manifest.get("versions"))) {
            manifest.set("versions", Json.arr());
        }
        ((ArrayNode) manifest.get("versions")).add(entry);

        ObjectNode auditDetail = Json.obj();
        auditDetail.put("version", version);
        auditDetail.put("note", note == null ? "" : note);
        auditDetail.set("stats", stats);
        auditDetail.put("contentDigest", contentDigest);
        assetStore.appendAudit(manifest, "publish", auditDetail);
        manifest.put("active_version", version);
        assetStore.saveManifest(asset, manifest);
        publishTimer.info("发布完成", AppLog.fields()
                .put("asset", asset.assetId())
                .put("version", version)
                .put("nodes", (long) stats.path("nodes").asInt())
                .put("edges", (long) stats.path("edges").asInt())
                .put("contentDigest", contentDigest)
                .build());

        ObjectNode result = Json.obj();
        result.put("version", version);
        result.set("manifest", manifest);
        result.put("contentDigest", contentDigest);
        result.set("stats", stats);
        result.set("qualityReport", qualityReport);
        result.set("source", sourceSnapshot);
        ObjectNode validation = Json.obj();
        validation.set("asset", Json.mapper().valueToTree(assetCheck));
        validation.set("template", Json.mapper().valueToTree(templateCheck));
        result.set("validation", validation);
        return result;
    }

    /** 审批模式：把调用方手里的 document 固化为快照转审批，而不是抛 400 死路。 */
    public ObjectNode createPublishRequest(AssetDefinition asset, ObjectNode document, String note) {
        if (document == null || !JsonValues.isArray(document.get("nodes"))) {
            throw new GraphBuilderException(ErrorCodes.DOCUMENT_INVALID, "发布内容缺失或格式非法", 400);
        }
        ObjectNode gate = quality.qualityScanGate(asset, document, null);
        if (gate != null && JsonValues.isObject(gate.get("blocker"))) {
            ArrayNode blockers = Json.arr();
            blockers.add(gate.get("blocker"));
            QualityPipelineService.throwReleaseGate(blockers);
        }
        ObjectNode manifest = assetStore.loadManifest(asset);
        if (!JsonValues.isArray(manifest.get("publishRequests"))) {
            manifest.set("publishRequests", Json.arr());
        }
        String requestId = "pr-" + Long.toString(System.currentTimeMillis(), 36) + "-" + randomToken(6);
        Path snapshotDir = asset.storageDir().resolve("publish-requests");
        AssetRegistryStore.atomicWrite(snapshotDir.resolve(requestId + ".json"), document);

        ObjectNode stats = Json.obj();
        stats.put("nodes", document.path("nodes").size());
        stats.put("edges", document.path("edges").size());

        // 源模型随发布请求快照：审批通过后可按同一份源表还原
        ObjectNode sourceSnapshot = null;
        try {
            ObjectNode model = assetStore.readDraftSourceModel(asset);
            if (model != null) {
                model = SourceModel.normalize(model);
                model.put("assetId", asset.assetId());
                AssetRegistryStore.atomicWrite(snapshotDir.resolve(requestId + ".source.json"), model);
                sourceSnapshot = Json.obj();
                sourceSnapshot.put("file", "publish-requests/" + requestId + ".source.json");
                sourceSnapshot.put("digest", JsonValues.asText(model.get("canonicalDigest")));
                sourceSnapshot.put("origin", JsonValues.asText(model.get("origin")));
                sourceSnapshot.put("rows", model.path("rows").size());
            }
        } catch (RuntimeException error) {
            LOG.warn("发布请求源模型快照失败（不阻塞提交）", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
        }

        ObjectNode record = Json.obj();
        record.put("id", requestId);
        record.put("status", "pending");
        record.put("note", note == null ? "" : note);
        record.put("snapshotFile", "publish-requests/" + requestId + ".json");
        record.set("stats", stats);
        record.set("source", sourceSnapshot);
        record.put("createdAt", Timestamps.now());
        ((ArrayNode) manifest.get("publishRequests")).add(record);

        ObjectNode auditDetail = Json.obj();
        auditDetail.put("requestId", requestId);
        auditDetail.set("stats", stats);
        auditDetail.put("note", JsonValues.asText(record.get("note")));
        assetStore.appendAudit(manifest, "publish_requested", auditDetail);
        assetStore.saveManifest(asset, manifest);

        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.set("request", record);
        result.put("pendingApproval", true);
        return result;
    }

    /**
     * POST /assets/{id}/publish-requests：把当前草稿固化为发布申请。
     * 审批流关闭时直接报错，避免调用方以为「提交了但没人审批」。
     */
    public ObjectNode submitPublishRequest(String assetId, String note) {
        if (!publishApprovalEnabled()) {
            throw new GraphBuilderException(ErrorCodes.APPROVAL_DISABLED,
                    "审批流未启用（REQUIRE_PUBLISH_APPROVAL=false），发布走 /publish 即可", 400);
        }
        AssetDefinition asset = registry.resolveStrict(assetId);
        return assetStore.withLock(asset.assetId(), () -> {
            ObjectNode draft = assetStore.loadDraft(asset);
            if (draft == null) {
                throw new GraphBuilderException(ErrorCodes.DRAFT_MISSING, "没有可提交审批的草稿", 400);
            }
            return createPublishRequest(asset, draft, note);
        });
    }

    /** GET /assets/{id}/publish-requests：倒序（最新在前），与 Node 侧 slice().reverse() 一致。 */
    public ObjectNode listPublishRequests(String assetId) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        ObjectNode manifest = assetStore.loadManifest(asset);
        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.set("requests", reversed(manifest.get("publishRequests")));
        return result;
    }

    /** GET /assets/{id}/audit：治理视图，倒序审计流水。 */
    public ObjectNode auditLog(String assetId) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        ObjectNode manifest = assetStore.loadManifest(asset);
        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.set("auditLog", reversed(manifest.get("auditLog")));
        return result;
    }

    /**
     * GET /assets/{id}/latest：把「资产」解析成运行时可检索的 graphId。
     * 对应 Node 侧 {@code latestPublishedGraphId}，供统一检索等内部调用。
     */
    public ObjectNode latestPublished(String assetId) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        ObjectNode manifest = assetStore.loadManifest(asset);
        JsonNode active = findVersion(manifest, JsonValues.asText(manifest.get("active_version")));
        if (active == null) {
            throw new GraphBuilderException(ErrorCodes.NO_PUBLISHED_VERSION,
                    "该资产还没有已发布版本：" + assetId, 404);
        }
        String version = JsonValues.asText(active.get("version"));
        ObjectNode result = Json.obj();
        result.put("assetId", asset.assetId());
        result.put("version", version);
        result.put("graphId", assetStore.paths().assetGraphId(asset.assetId(), version));
        result.put("publishedAt", JsonValues.asText(active.get("published_at")));
        result.put("note", JsonValues.asText(active.get("note")));
        // Node 侧 stats 缺失时键不出现在 JSON 里，这里保持一致（不写 null）
        if (active.has("stats")) {
            result.set("stats", active.get("stats"));
        }
        return result;
    }

    /**
     * POST /assets/{id}/publish-requests/{rid}/approve|reject。
     *
     * <p>审批对象是提交时固化的不可变快照，源表用请求自带的配对快照，
     * 不能拿「当前草稿源表」比对（草稿已推进时摘要必然不等，会误判漂移）。
     */
    public ObjectNode decidePublishRequest(String assetId, String requestId, boolean approve) {
        if (!publishApprovalEnabled()) {
            throw new GraphBuilderException(ErrorCodes.APPROVAL_DISABLED,
                    "审批流未启用（REQUIRE_PUBLISH_APPROVAL=false），发布走 /publish 即可", 400);
        }
        AssetDefinition asset = registry.resolveStrict(assetId);
        return assetStore.withLock(asset.assetId(), () -> {
            ObjectNode manifest = assetStore.loadManifest(asset);
            ObjectNode request = findRequest(manifest, requestId);
            if (request == null) {
                throw new GraphBuilderException(ErrorCodes.PUBLISH_REQUEST_NOT_FOUND,
                        "发布请求不存在：" + requestId, 404);
            }
            String status = JsonValues.asText(request.get("status"));
            if (!"pending".equals(status)) {
                throw new GraphBuilderException(ErrorCodes.PUBLISH_REQUEST_CLOSED,
                        "该请求已处理：" + status, 400);
            }

            ObjectNode published = null;
            if (approve) {
                Path snapshotFile = asset.storageDir().resolve(JsonValues.trimmedField(request, "snapshotFile"));
                JsonNode snapshot = Json.readIfExists(snapshotFile);
                if (!JsonValues.isObject(snapshot)) {
                    throw new GraphBuilderException(ErrorCodes.VERSION_FILE_MISSING,
                            "发布快照文件缺失：" + JsonValues.trimmedField(request, "snapshotFile"), 404);
                }
                String note = JsonValues.trimmedField(request, "note");
                ObjectNode result = publishDocument(asset, (ObjectNode) snapshot,
                        note.isEmpty() ? "（审批通过后发布）" : note, loadRequestSourceModel(asset, request), true);
                published = Json.obj();
                published.set("version", result.get("version"));
                published.set("stats", result.get("stats"));
                published.set("contentDigest", result.get("contentDigest"));
                // publishDocument 已保存 manifest：必须重读最新副本再记请求状态，否则旧副本覆盖新版本记录
                ObjectNode fresh = assetStore.loadManifest(asset);
                ObjectNode freshRequest = findRequest(fresh, requestId);
                if (freshRequest != null) {
                    freshRequest.put("status", "approved");
                    freshRequest.put("decidedAt", Timestamps.now());
                }
                request.put("status", "approved");
                ObjectNode approved = Json.obj();
                approved.put("requestId", requestId);
                approved.put("version", JsonValues.asText(result.get("version")));
                assetStore.appendAudit(fresh, "publish_approved", approved);
                assetStore.saveManifest(asset, fresh);
            } else {
                request.put("status", "rejected");
                request.put("decidedAt", Timestamps.now());
                ObjectNode rejected = Json.obj();
                rejected.put("requestId", requestId);
                assetStore.appendAudit(manifest, "publish_rejected", rejected);
                assetStore.saveManifest(asset, manifest);
            }

            ObjectNode response = Json.obj();
            response.put("assetId", asset.assetId());
            response.put("requestId", requestId);
            ObjectNode brief = Json.obj();
            brief.put("id", requestId);
            brief.put("status", JsonValues.asText(request.get("status")));
            response.set("request", brief);
            response.put("status", approve ? "approved" : "rejected");
            response.set("published", published);
            return response;
        });
    }

    /** 发布请求自带的源表快照（{@code publish-requests/<id>.source.json}）；无快照返回 null。 */
    public ObjectNode loadRequestSourceModel(AssetDefinition asset, ObjectNode request) {
        String file = request == null ? "" : JsonValues.asText(request.path("source").get("file"));
        if (file.isEmpty()) {
            return null;
        }
        JsonNode raw = Json.readIfExists(asset.storageDir().resolve(file));
        return JsonValues.isObject(raw) ? SourceModel.normalize((ObjectNode) raw) : null;
    }

    private static ObjectNode findRequest(ObjectNode manifest, String requestId) {
        for (JsonNode entry : manifest.path("publishRequests")) {
            if (requestId.equals(JsonValues.asText(entry.get("id")))) {
                return (ObjectNode) entry;
            }
        }
        return null;
    }

    private static JsonNode findVersion(ObjectNode manifest, String version) {
        if (version.isEmpty()) {
            return null;
        }
        for (JsonNode entry : manifest.path("versions")) {
            if (version.equals(JsonValues.asText(entry.get("version")))) {
                return entry;
            }
        }
        return null;
    }

    private static ArrayNode reversed(JsonNode array) {
        ArrayNode result = Json.arr();
        if (JsonValues.isArray(array)) {
            for (int index = array.size() - 1; index >= 0; index--) {
                result.add(array.get(index));
            }
        }
        return result;
    }

    /**
     * {@code POST /assets/:id/versions/:version/to-draft}：把已发布版本回滚为草稿。
     *
     * <p>版本链本身只读，回退靠「用旧版内容覆盖草稿」再重发。四处 Node 口径不能漏：
     * <ul>
     *   <li>先查 {@code manifest.versions} 再读文件——文件在盘上但版本链里没有，同样是 404；
     *       两条失败路径都必须在任何写盘之前抛出，manifest 不留痕迹；</li>
     *   <li>随版本固化的 {@code <v>.source.json} 要作为草稿源表一起还原，否则回滚后质检拿不到
     *       源表，只能退回「按文档反推」分支并误报 G02；</li>
     *   <li>草稿被整体替换 ⇒ 绑定在旧草稿上的质检产物作废（{@code clearQualityArtifacts}）；</li>
     *   <li>审计条目带 {@code from}（回滚时的 active 版本，JS 的 {@code || null}），且
     *       **不写 {@code rollbacks}**——那份记录只属于 {@code PUT /assets/:id/active}。</li>
     * </ul>
     *
     * <p>草稿的 {@code metadata.status} / {@code updated_at} / 默认名由 {@code saveDraft} 统一补，
     * 这里不额外加键（Node 侧也没有 {@code rolled_back_from} 这种字段）。
     */
    public ObjectNode rollbackVersionToDraft(String assetId, String version) {
        return assetStore.withLock(assetId, () -> {
            AssetDefinition asset = registry.resolveStrict(assetId);
            if (!assetStore.validVersionName(version)) {
                throw new GraphBuilderException(ErrorCodes.VERSION_INVALID, "版本名非法：" + version, 400);
            }
            ObjectNode manifest = assetStore.loadManifest(asset);
            if (findVersion(manifest, version) == null) {
                throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + version, 404);
            }
            ObjectNode document = assetStore.loadVersionFile(asset, version);
            ObjectNode snapshot = assetStore.readVersionSourceModel(asset, version);
            ObjectNode sourceModel = snapshot == null ? null : SourceModel.normalize(snapshot);
            assetStore.saveDraft(asset, document, new AssetStore.SaveOptions(true, false, sourceModel));
            assetStore.clearQualityArtifacts(asset);

            ObjectNode detail = Json.obj();
            detail.put("version", version);
            JsonNode active = manifest.get("active_version");
            if (JsonValues.truthy(active)) {
                detail.set("from", active);
            } else {
                detail.putNull("from");
            }
            assetStore.appendAudit(manifest, "rollback_to_draft", detail);
            assetStore.saveManifest(asset, manifest);

            ObjectNode stats = Json.obj();
            stats.put("nodes", document.path("nodes").size());
            stats.put("edges", document.path("edges").size());
            ObjectNode result = Json.obj();
            result.put("assetId", asset.assetId());
            result.put("version", version);
            result.put("saved", true);
            result.set("stats", stats);
            result.set("sourceModel", sourceModelSummary(sourceModel));
            return result;
        });
    }

    // ── 资产维护（Phase 1.5）──

    /**
     * {@code PATCH /assets/:id}：更新注册表元数据。
     *
     * <p>Node 侧口径：{@code body.name === undefined} 表示「不传该字段」，一旦传了就
     * {@code String(value).trim()}——JSON {@code null} 因此得到字面量 {@code "null"}，
     * 空白串 trim 后为空并触发 400。description 不 trim。校验先于注册表读取，
     * 名称非法时不产生任何写入。
     */
    public ObjectNode updateAsset(String assetId, ObjectNode body) {
        registry.resolveStrict(assetId);
        ObjectNode payload = body == null ? Json.obj() : body;
        String name = payload.has("name") ? JsonValues.jsString(payload.get("name")).trim() : null;
        String description = payload.has("description") ? JsonValues.jsString(payload.get("description")) : null;
        if (name != null && name.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.ASSET_NAME_EMPTY, "名称不能为空", 400);
        }
        registry.updateMetadata(assetId, name, description);
        // 切换模板：从模板库取 schema，按注册时的同一套校验整形后原子覆盖资产快照。
        // 草稿/版本文件不动——下一次 build 会全量重建草稿，历史版本仍按旧 schema 保留。
        String templateKey = payload.has("templateKey") ? JsonValues.trimmedField(payload, "templateKey") : "";
        if (!templateKey.isEmpty()) {
            JsonNode template = registry.prepareTemplate(registry.loadTemplateByKey(templateKey));
            assetStore.saveTemplate(registry.resolveStrict(assetId), template);
        }
        ObjectNode result = Json.obj();
        result.put("assetId", assetId);
        result.put("updated", true);
        return result;
    }

    /**
     * {@code DELETE /assets/:id}：持锁摘除注册表记录 + 递归删除存储目录。
     *
     * <p>草稿、历史版本、发布请求、向量导出、抽取缓存、私有模板都在 storageDir 内，随目录一起消失。
     * 外部系统（Neo4j 已部署图 / 运行时 V4 文件）不可归因到资产，不自动删。
     * Node 侧还会清掉内存里的增强提议任务，Java 的任务表在 Phase 2 落地时一并补。
     */
    public ObjectNode deleteAsset(String assetId) {
        return assetStore.withLock(assetId, () -> {
            AssetDefinition asset = registry.resolveStrict(assetId);
            registry.removeRecord(assetId);
            assetStore.deleteStorageDir(asset);
            // 内存中的增强提议任务一并清空，避免资产删除后轮询还能取到结果
            quality.clearEnhanceTasks(assetId);
            ObjectNode result = Json.obj();
            result.put("assetId", assetId);
            result.put("deleted", true);
            return result;
        });
    }

    /**
     * {@code PUT /assets/:id/active}：回滚 = 切换 active 指针。
     *
     * <p>历史版本文件不动，manifest 记一条 {@code rollbacks} 与一条 {@code rollback} 审计。
     * 目标版本不存在报 404（先于「已是 active」的 400），与 Node 的判定顺序一致。
     */
    public ObjectNode setActiveVersion(String assetId, ObjectNode body) {
        // JS: String(body.version || '')——null / 0 / '' 都归一到空串，随后在版本查找里 404
        JsonNode requested = body == null ? null : body.get("version");
        String version = JsonValues.truthy(requested) ? JsonValues.jsString(requested) : "";
        return assetStore.withLock(assetId, () -> {
            AssetDefinition asset = registry.resolveStrict(assetId);
            ObjectNode manifest = assetStore.loadManifest(asset);
            if (findVersion(manifest, version) == null) {
                throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + version, 404);
            }
            JsonNode previous = manifest.get("active_version");
            if (sameText(previous, version)) {
                throw new GraphBuilderException(ErrorCodes.VERSION_ALREADY_ACTIVE,
                        "该版本已是 active：" + version, 400);
            }
            manifest.put("active_version", version);
            ObjectNode rollback = Json.obj();
            setOrNone(rollback, "from", previous);
            rollback.put("to", version);
            rollback.put("at", Timestamps.now());
            JsonValues.arrayField(manifest, "rollbacks", true).add(rollback);
            ObjectNode detail = Json.obj();
            setOrNone(detail, "from", previous);
            detail.put("to", version);
            assetStore.appendAudit(manifest, "rollback", detail);
            assetStore.saveManifest(asset, manifest);

            ObjectNode result = Json.obj();
            result.put("assetId", assetId);
            result.put("activeVersion", version);
            setOrNone(result, "previous", previous);
            return result;
        });
    }

    /**
     * {@code DELETE /assets/:id/draft}：放弃草稿（未发布内容不可恢复）。
     *
     * <p>草稿没了，绑定在这份草稿上的质检结果与提议 / 审核任务一并作废，并记一条
     * {@code discard_draft} 审计。原本就没有草稿时是幂等的：不写 manifest、不记审计，
     * 只回 {@code hadDraft: false}。
     */
    public ObjectNode discardDraft(String assetId) {
        return assetStore.withLock(assetId, () -> {
            AssetDefinition asset = registry.resolveStrict(assetId);
            boolean hadDraft = assetStore.deleteDraft(asset);
            if (hadDraft) {
                assetStore.clearQualityArtifacts(asset);
                ObjectNode manifest = assetStore.loadManifest(asset);
                assetStore.appendAudit(manifest, "discard_draft", Json.obj());
                assetStore.saveManifest(asset, manifest);
            }
            ObjectNode result = Json.obj();
            result.put("assetId", assetId);
            result.put("discarded", true);
            result.put("hadDraft", hadDraft);
            return result;
        });
    }

    /**
     * {@code DELETE /assets/:id/versions/:version}：删除历史版本（active 版本不可删）。
     *
     * <p>同步剪掉指向该版本的回滚记录，避免 UI 给出指向已删文件的回滚目标；
     * {@code rollbacks} 因此总会被写回（原本缺失时落成空数组），与 Node 的
     * {@code manifest.rollbacks = (manifest.rollbacks || []).filter(...)} 一致。
     */
    public ObjectNode deleteVersion(String assetId, String version) {
        return assetStore.withLock(assetId, () -> {
            AssetDefinition asset = registry.resolveStrict(assetId);
            ObjectNode manifest = assetStore.loadManifest(asset);
            if (sameText(manifest.get("active_version"), version)) {
                throw new GraphBuilderException(ErrorCodes.VERSION_ACTIVE,
                        "active 版本不可删除，请先切换 active 到其他版本", 400);
            }
            ArrayNode versions = JsonValues.asArray(manifest.get("versions"));
            int index = indexOfVersion(versions, version);
            if (index < 0) {
                throw new GraphBuilderException(ErrorCodes.VERSION_NOT_FOUND, "版本不存在：" + version, 404);
            }
            versions.remove(index);
            ArrayNode rollbacks = Json.arr();
            for (JsonNode entry : manifest.path("rollbacks")) {
                if (!sameText(entry.get("from"), version) && !sameText(entry.get("to"), version)) {
                    rollbacks.add(entry);
                }
            }
            manifest.set("rollbacks", rollbacks);
            ObjectNode detail = Json.obj();
            detail.put("version", version);
            assetStore.appendAudit(manifest, "delete_version", detail);
            assetStore.saveManifest(asset, manifest);
            assetStore.deleteVersionFile(asset, version);

            ObjectNode result = Json.obj();
            result.put("assetId", assetId);
            result.put("version", version);
            result.put("deleted", true);
            result.put("remaining", versions.size());
            return result;
        });
    }

    // ── 内部 ──

    /** 源模型随版本快照：版本可脱离草稿独立还原源表。 */
    private ObjectNode snapshotSourceModel(AssetDefinition asset, ObjectNode document, String version,
                                           ObjectNode override) {
        try {
            ObjectNode model = override != null ? override : assetStore.readDraftSourceModel(asset);
            if (model == null) {
                return null;
            }
            model = SourceModel.normalize(model);
            model.put("assetId", asset.assetId());
            String relative = version + ".source.json";
            AssetRegistryStore.atomicWrite(assetStore.paths().versionSourceModel(asset.assetId(), version), model);
            ObjectNode snapshot = Json.obj();
            snapshot.put("file", relative);
            snapshot.put("digest", JsonValues.asText(model.get("canonicalDigest")));
            snapshot.put("origin", JsonValues.asText(model.get("origin")));
            snapshot.put("rows", model.path("rows").size());
            return snapshot;
        } catch (RuntimeException error) {
            LOG.warn("源模型版本快照失败（不阻塞发布）", AppLog.fields()
                    .put("asset", asset.assetId())
                    .put("version", version)
                    .error("error", error)
                    .build());
            return null;
        }
    }

    private ObjectNode writePublishQualityReport(AssetDefinition asset, String version, String publishedAt,
                                                 ObjectNode stats, ValidationReport assetCheck,
                                                 ValidationReport templateCheck, ObjectNode gate) {
        ObjectNode report = Json.obj();
        report.put("schema", 1);
        report.put("assetId", asset.assetId());
        report.put("version", version);
        report.put("publishedAt", publishedAt);
        report.set("stats", stats);
        ObjectNode validation = Json.obj();
        validation.set("asset", Json.mapper().valueToTree(assetCheck));
        validation.set("template", Json.mapper().valueToTree(templateCheck));
        report.set("validation", validation);
        report.set("quality", gate == null ? null : gate.get("summary"));
        report.set("score", gate == null ? null : gate.get("score"));
        String fileName = version + ".quality.json";
        Path dir = assetStore.paths().qualityDir(asset.assetId(), "");
        AssetRegistryStore.atomicWrite(dir.resolve(fileName), report);
        ObjectNode handle = Json.obj();
        handle.put("file", "quality/" + fileName);
        handle.set("report", report);
        return handle;
    }

    /**
     * 对应 Node 的 {@code sourceModelSummary}：回滚为草稿时把随版本固化的源表摘要回给前端。
     *
     * <p>键序与取值口径照抄：{@code digest} 取的是 {@code canonicalDigest}，{@code rows} /
     * {@code headers} 是**条数**而不是内容，{@code pending} 是待确认项条数（无 {@code items} 时为 0）。
     * 入参必须已经过 {@code SourceModel.normalize}——归一化后这 9 个键必然齐备，
     * 因此不会出现 JS 里 {@code undefined} 被 {@code JSON.stringify} 丢键的情况。
     */
    private static ObjectNode sourceModelSummary(ObjectNode model) {
        if (model == null) {
            return null;
        }
        ObjectNode summary = Json.obj();
        setOrNone(summary, "schema", model.get("schema"));
        setOrNone(summary, "digest", model.get("canonicalDigest"));
        setOrNone(summary, "pendingDigest", model.get("pendingDigest"));
        setOrNone(summary, "origin", model.get("origin"));
        summary.put("rows", model.path("rows").size());
        summary.put("headers", model.path("headers").size());
        setOrNone(summary, "columns", model.get("columns"));
        setOrNone(summary, "file", model.get("sourceFile"));
        summary.put("pending", model.path("pending").path("items").size());
        return summary;
    }

    /** JS: {@code value === text}，仅在 value 为字符串时可能成立。 */
    private static boolean sameText(JsonNode value, String text) {
        return value != null && value.isTextual() && value.textValue().equals(text);
    }

    /** JS 的 {@code key: maybeUndefined}：键缺失时 {@code JSON.stringify} 会丢键，这里统一落成 null。 */
    private static void setOrNone(ObjectNode target, String key, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            target.putNull(key);
        } else {
            target.set(key, value);
        }
    }

    private static int indexOfVersion(ArrayNode versions, String version) {
        if (versions == null) {
            return -1;
        }
        for (int index = 0; index < versions.size(); index += 1) {
            if (sameText(versions.get(index).get("version"), version)) {
                return index;
            }
        }
        return -1;
    }

    private static String randomToken(int length) {
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder builder = new StringBuilder(length);
        for (int index = 0; index < length; index += 1) {
            builder.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        }
        return builder.toString();
    }
}
