package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.extract.ExtractChunker;
import com.graphbuilder.core.extract.ExtractDigests;
import com.graphbuilder.core.extract.GraphExtractor;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.projection.IdTreeMapper;
import com.graphbuilder.core.quality.AssetRules;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.template.TemplateDrivenGraphValidator;
import com.graphbuilder.core.template.ValidationReport;
import com.graphbuilder.core.template.X6GraphTemplateValidator;
import com.graphbuilder.server.spi.ExtractEngineFactory;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 抽取链路的服务面。批次 3D-1a 只落地<b>零模型的进度查询</b>
 * （{@code GET /api/org-graph/extract-progress}，对应 {@code routes/org-graph.js:3072}）；
 * 真正的分块抽取 {@code POST /extract} 在批次 3D-3 接入 {@code GraphExtractor} 后补上。
 *
 * <h2>响应形状</h2>
 * 走标准 {@code {success,data}} 外壳，
 * {@code data} 的键序是 {@code jobId, completed, total, phase, gleanTotal}：
 * <ul>
 *   <li>{@code jobId} 恒为字符串——Node 是 {@code String(url.searchParams.get('jobId') || '')}，
 *       缺参数与空参数都折成 {@code ""}，随后查不到记录而 404（<b>不是</b> 400「参数缺失」）；</li>
 *   <li>{@code completed} / {@code total} <b>原样透传</b>，不做 {@code Number()}：
 *       写进去是字符串就出字符串（{@link ExtractProgressRegistry} 的同一条纪律）；</li>
 *   <li>{@code phase} 有<b>双重默认</b>：registry 里 {@code phase || 'extracting'}，
 *       路由里又 {@code p.phase || 'extracting'} 一遍。第二遍不是冗余——{@code extra} 里
 *       带 {@code phase: ''} 时 {@code Object.assign} 会把默认值覆盖回假值，得靠路由这层兜住；</li>
 *   <li>{@code gleanTotal} 只在二次扫描阶段存在：值为 {@code undefined} 时
 *       {@code JSON.stringify} 把整键丢掉，于是响应里是 4 个键而不是「5 个键其中一个是 null」。</li>
 * </ul>
 *
 * <p><b>进度表里的其它键一律不外泄</b>：{@code updatedAt} 是内部字段，{@code extra} 里
 * 随手塞的调试键（golden 的 {@code progressExtraKeyNotLeaked} 用的是 {@code secret}）
 * 也不会出现在响应里——路由是<b>逐键挑</b>而不是整对象展开。
 */
@Service
public class ExtractService {

    /** Node: {@code chunkContent(content, 4000, 400, maxChunks, isTabular)} 的头两个常量。 */
    static final int CHUNK_MAX_LEN = 4000;
    static final int CHUNK_OVERLAP = 400;
    /** Node: {@code Math.min(Math.max(Number(body.maxChunks) || 10, 10), 80)} 的两道门槛。 */
    static final int MAX_CHUNKS_FLOOR = 10;
    static final int MAX_CHUNKS_CEILING = 80;
    /** Node 把并发写死成字面量 5（不是 {@code GraphExtractor} 的默认 3）。 */
    static final int CONCURRENCY = 5;
    /** Node: {@code String(body.fileName || '组织文档')} 的缺省值。 */
    static final String DEFAULT_FILE_NAME = "组织文档";
    /** Node: {@code result.failedDocs.slice(0, 5)}。 */
    static final int FAILED_DOCS_LIMIT = 5;
    /** Node: {@code isTabular ? 'rows2' : 'sent'}——分块策略入摘要，策略变更即旧缓存失效。 */
    static final String CHUNK_MODE_ROWS = "rows2";
    static final String CHUNK_MODE_SENT = "sent";
    /** 暂存源模型在草稿里的固定相对路径（Node 侧同为字面量）。 */
    static final String STAGED_SOURCE_MODEL_FILE = "drafts/source-model.json";

    /**
     * Node: {@code /\.(xlsx|xls|csv)$/i}。⚠ 必须用 {@code \z} 而不是 {@code $}：
     * Java 的 {@code $} 还匹配「末尾换行之前」，而 JS 非 multiline 的 {@code $} 只匹配串尾
     * ——{@code "a.csv\n"} 在 Node 里不是表格，用 {@code $} 就会误判（台账 #174 同类）。
     */
    private static final Pattern TABULAR_SUFFIX =
            Pattern.compile("\\.(xlsx|xls|csv)\\z", Pattern.CASE_INSENSITIVE);

    /** Node 的 {@code console.error}：生产装配的默认出口（{@code logSink} 传 null 时用它）。 */
    private static final Consumer<String> STDERR = line -> System.err.println(line);

    private final OrgGraphService orgGraph;
    private final AssetStore assetStore;
    private final LlmClient llmClient;
    private final ExtractEngineFactory engineFactory;
    private final ExtractCacheStore cacheStore;
    private final ExtractProgressRegistry progress;
    private final Consumer<String> logSink;
    /**
     * Node 的 {@code createLogger('org-graph')}：路由层与抽取编排共用同一个模块名。
     * <b>只有 error 级进 {@link #logSink}</b>——Node 的对拍生成器只打桩 {@code console.error}，
     * golden 的 {@code logs} 数组里因此一条 info/warn 都没有。
     */
    private final AppLogger log;

    /** 生产装配：系统时钟 + 默认数据目录（与 Node 的模块级 Map、{@code new Date()} 同义）。 */
    @Autowired
    public ExtractService(OrgGraphService orgGraph, AssetStore assetStore, LlmClient llmClient,
                          ExtractEngineFactory engineFactory, DataPaths paths) {
        this(orgGraph, assetStore, llmClient, engineFactory,
                new ExtractCacheStore(paths), new ExtractProgressRegistry(), null);
    }

    /**
     * 进度查询专用装配（C / D / E 三段只打 {@code GET /extract-progress}）。
     * 四个编排依赖传 {@code null}：{@link #progress(String)} 一概不碰它们。
     */
    public ExtractService(ExtractCacheStore cacheStore, ExtractProgressRegistry progress) {
        this(null, null, null, null, cacheStore, progress, null);
    }

    /** 全量测试装配：缓存目录、两处时钟与日志出口都可注入。 */
    public ExtractService(OrgGraphService orgGraph, AssetStore assetStore, LlmClient llmClient,
                          ExtractEngineFactory engineFactory, ExtractCacheStore cacheStore,
                          ExtractProgressRegistry progress, Consumer<String> logSink) {
        this.orgGraph = orgGraph;
        this.assetStore = assetStore;
        this.llmClient = llmClient;
        this.engineFactory = engineFactory;
        this.cacheStore = cacheStore;
        this.progress = progress;
        this.logSink = logSink == null ? STDERR : logSink;
        this.log = AppLog.createLogger("org-graph", (level, line) -> {
            if ("error".equals(level)) {
                this.logSink.accept(line);
            } else {
                AppLog.defaultSink().write(level, line);
            }
        });
    }

    public ExtractCacheStore cacheStore() {
        return cacheStore;
    }

    public ExtractProgressRegistry progressRegistry() {
        return progress;
    }

    /**
     * {@code GET /extract-progress} 的 {@code data}。
     *
     * @param jobId 查询参数原值；{@code null}（缺参数）按 Node 的 {@code || ''} 折成空串
     * @throws GraphBuilderException 404 {@code ORG_GRAPH_PROGRESS_NOT_FOUND}
     *                               ——jobId 不存在，或已超过 30 分钟 TTL
     */
    public ObjectNode progress(String jobId) {
        String id = jobId == null ? "" : jobId;
        ObjectNode entry = progress.get(id);
        if (entry == null) {
            throw new GraphBuilderException(ErrorCodes.PROGRESS_NOT_FOUND, "抽取任务不存在或已过期", 404);
        }
        ObjectNode data = Json.obj();
        data.put("jobId", id);
        copyUnlessUndefined(data, "completed", entry.get("completed"));
        copyUnlessUndefined(data, "total", entry.get("total"));
        JsonNode phase = entry.get("phase");
        data.set("phase", JsonValues.truthy(phase) ? phase : TextNode.valueOf(ExtractProgressRegistry.DEFAULT_PHASE));
        copyUnlessUndefined(data, "gleanTotal", entry.get("gleanTotal"));
        return data;
    }

    // ── POST /extract（批次 3D-3）──

    /**
     * {@code POST /api/org-graph/extract} 的 {@code data}，对应 {@code routes/org-graph.js:2911}。
     *
     * <h2>三条通道的先后次序就是契约</h2>
     * <ol>
     *   <li><b>ID 直连</b>：内容能解析成规整表格且含「功能ID + 上级功能ID」外键列对时，
     *       树是精确 join 出来的——{@code mode:'id-tree'}，<b>零 LLM</b>；</li>
     *   <li><b>路径前缀降级</b>：无上级列但有「功能ID + 功能菜单路径」列对时按路径段建树——
     *       {@code mode:'path-tree'}，同样零 LLM；</li>
     *   <li><b>LLM 分块抽取</b>：前两条都没命中才走 {@link ExtractEngineFactory}。
     * </ol>
     * 于是「没配模型」只有在第三条通道才 503：{@code llmRouteMissingAfterIdTreeStillSucceeds}
     * 钉的就是这条——ID 直连命中时 {@code getLLMRoute()} <b>一次都不调</b>（{@code routeCalls:0}）。
     *
     * <h2>两条通道返回不同的 {@code data} 键序</h2>
     * 零模型通道是 {@code document, stats, mode, sourceModel, validation, entities, relations, resume}
     * （{@code entities} / {@code relations} 恒为空数组，只为兼容旧 {@code ExtractResult} 消费方）；
     * LLM 通道是 {@code entities, relations, stats, resume}，<b>没有 document</b>。
     *
     * <h2>一处必须记住的怪癖</h2>
     * <b>摘要键与缓存目录不是同一个东西</b>：{@code buildExtractDigest(asset, …)} 用的是
     * <b>请求里的原始 asset 值</b>（缺省时是空串），而 {@code readExtractCheckpoint(a, …)} /
     * {@code pruneExtractCache(a)} 用的是<b>解析后的资产目录</b>。于是「不带 asset」的请求
     * 摘要键是 {@code sha1(''|…)}，文件却落在注册表第一个资产的目录下。
     *
     * @param body       请求体（{@code content} 必填；{@code asset} / {@code fileName} /
     *                   {@code maxChunks} / {@code jobId} / {@code gleaning} 可选）
     * @param queryAsset 查询参数 {@code ?asset=}；Node 侧是 {@code url.searchParams.get('asset') || ''}
     * @throws GraphBuilderException 400 {@code ORG_GRAPH_EXTRACT_CONTENT_REQUIRED}（content 为空）、
     *                               404 {@code ORG_GRAPH_ASSET_NOT_FOUND}、
     *                               503 {@code ORG_GRAPH_LLM_UNAVAILABLE}（未配模型且要走 LLM 通道）、
     *                               502 {@code ORG_GRAPH_EXTRACT_ALL_FAILED}（全部块都失败）
     */
    public ObjectNode extract(ObjectNode body, String queryAsset) {
        ObjectNode request = body == null ? Json.obj() : body;
        JsonNode rawContent = request.get("content");
        String content = JsonValues.jsTrim(
                JsonValues.truthy(rawContent) ? JsonValues.jsString(rawContent) : "");
        if (content.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.EXTRACT_CONTENT_REQUIRED,
                    "缺少 content 字段（文档内容）", 400);
        }
        // asset 的原始 JS 值：既喂 resolveAsset，也喂 buildExtractDigest（两者口径不同，见类注释）
        JsonNode rawAsset = JsonValues.truthy(request.get("asset"))
                ? request.get("asset")
                : TextNode.valueOf(queryAsset == null ? "" : queryAsset);
        AssetDefinition asset = orgGraph.resolve(JsonValues.jsText(rawAsset));
        // 日志里的 asset 用**请求里的原始值**（Node: `const asset = body.asset || queryAsset`），
        // 与解析后的 asset.assetId() 刻意不同：缺省时它就是空串
        String assetParam = JsonValues.jsString(rawAsset);
        JsonNode rawFileName = request.get("fileName");
        String fileName = JsonValues.truthy(rawFileName)
                ? JsonValues.jsString(rawFileName) : DEFAULT_FILE_NAME;
        boolean tabular = TABULAR_SUFFIX.matcher(fileName).find();

        ArrayNode sections = IdTreeMapper.parseTabularSections(content);
        JsonNode template = loadTemplateOrNull(asset);

        ObjectNode idTree = buildZeroModelTree(sections, template, asset, fileName, true);
        if (idTree != null) {
            return idTree;
        }
        ObjectNode pathTree = buildZeroModelTree(sections, template, asset, fileName, false);
        if (pathTree != null) {
            return pathTree;
        }

        LlmRoute route = llmClient == null ? null : llmClient.route();
        if (route == null) {
            throw new GraphBuilderException(ErrorCodes.LLM_UNAVAILABLE, "未配置 LLM API Key", 503);
        }
        ObjectNode ctorOptions = Json.obj();
        ctorOptions.set("llmRoute", routeJson(route));
        ctorOptions.set("entityTypes", AssetRules.deriveEntityTypes(template));
        ctorOptions.set("relationTypes", AssetRules.deriveRelationTypes(template));
        ctorOptions.set("rootTitle", rootTitleOf(template));

        double maxChunks = maxChunksOf(request.get("maxChunks"));
        JsonNode maxChunksNode = DoubleNode.valueOf(maxChunks);
        List<String> chunks = ExtractChunker.chunk(TextNode.valueOf(content),
                DoubleNode.valueOf(CHUNK_MAX_LEN), DoubleNode.valueOf(CHUNK_OVERLAP),
                maxChunksNode, BooleanNode.valueOf(tabular));
        ArrayNode docs = Json.arr();
        for (int index = 0; index < chunks.size(); index += 1) {
            ObjectNode doc = Json.obj();
            doc.put("id", fileName + "#chunk" + (index + 1));
            doc.put("title", fileName + " 第" + (index + 1) + "段");
            doc.put("content", chunks.get(index));
            docs.add(doc);
        }

        String digest = ExtractDigests.build(rawAsset, TextNode.valueOf(content), maxChunksNode,
                TextNode.valueOf(tabular ? CHUNK_MODE_ROWS : CHUNK_MODE_SENT));
        JsonNode checkpoint = cacheStore.read(asset.assetId(), digest);
        int fromCache = checkpoint == null ? 0 : JsonValues.orObject(checkpoint.get("docs")).size();
        JsonNode rawJobId = request.get("jobId");
        String jobId = JsonValues.truthy(rawJobId) ? JsonValues.jsString(rawJobId) : "";
        int total = chunks.size();

        ObjectNode resumeOptions = Json.obj();
        // gleaning !== false：严格比较，于是 null / 0 / '' / 'false' 都算「开启」
        JsonNode rawGleaning = request.get("gleaning");
        boolean gleaning = !(rawGleaning != null && rawGleaning.isBoolean() && !rawGleaning.booleanValue());
        resumeOptions.put("gleaning", gleaning);
        resumeOptions.put("concurrency", CONCURRENCY);
        resumeOptions.set("completed", checkpoint == null ? Json.obj() : JsonValues.orObject(checkpoint.get("docs")).deepCopy());
        resumeOptions.set("gleaned", gleanedOf(checkpoint));

        Progress progressState = new Progress(jobId, total, fromCache);
        progressState.seed(progress);
        AppLogger.Timer extractTimer = log.timer();
        log.info("文档抽取开始（LLM 分块）", AppLog.fields()
                .put("asset", assetParam)
                .put("fileName", fileName)
                .put("chars", (long) content.length())
                .put("chunks", (long) total)
                .put("fromCache", (long) fromCache)
                .put("gleaning", gleaning)
                .put("model", route.model())
                .put("jobId", jobId.isEmpty() ? null : jobId)
                .build());
        ExtractEngineFactory.ExtractEngine engine = engineFactory.create(ctorOptions);
        ObjectNode result = engine.extractFromDocsResumable(nodeList(docs),
                GraphExtractor.ResumableOptions.from(resumeOptions)
                        .onDocDone((docId, entities, relations) -> {
                            upsert(asset.assetId(), digest, total, docId, entities, relations, null);
                            progressState.docDone(progress);
                        })
                        .onGleanStart(gleanTotal -> progressState.gleanStart(progress, gleanTotal))
                        .onGleanDone((docId, entities, relations) -> {
                            upsert(asset.assetId(), digest, total, docId, entities, relations, "glean");
                            progressState.gleanDone(progress);
                        }));

        ArrayNode failedDocs = array(result.get("failedDocs"));
        if (array(result.get("entities")).isEmpty() && failedDocs.size() >= total) {
            String reason = failedDocs.isEmpty() ? "undefined"
                    : JsonValues.jsString(failedDocs.get(0).get("error"));
            // firstError 缺失时整个键都不写（JS 的 undefined 被 JSON.stringify 丢掉）
            String firstError = failedDocs.isEmpty() ? "未知原因"
                    : textOrNull(failedDocs.get(0).get("error"));
            log.error("文档抽取全部失败", AppLog.fields()
                    .put("asset", assetParam)
                    .put("fileName", fileName)
                    .put("chunks", (long) total)
                    .put("failedDocs", (long) failedDocs.size())
                    .putIfPresent("firstError", firstError)
                    .build());
            throw new GraphBuilderException(ErrorCodes.EXTRACT_ALL_FAILED,
                    "分块抽取全部失败（" + total + " 块）：" + reason, 502);
        }
        cacheStore.prune(asset.assetId());
        ObjectNode extractMeta = AppLog.fields()
                .put("asset", assetParam)
                .put("fileName", fileName)
                .put("chunks", (long) total)
                .put("fromCache", (long) fromCache)
                .put("failedDocs", (long) failedDocs.size())
                .put("entities", (long) array(result.get("entities")).size())
                .put("relations", (long) array(result.get("relations")).size())
                .build();
        // 部分块失败属可重试的降级：warn 留痕（含失败数），全成功才 info
        if (!failedDocs.isEmpty()) {
            extractTimer.warn("文档抽取部分失败", extractMeta);
        } else {
            extractTimer.info("文档抽取完成", extractMeta);
        }

        ObjectNode data = Json.obj();
        data.set("entities", result.get("entities"));
        data.set("relations", result.get("relations"));
        data.set("stats", result.get("stats"));
        ObjectNode resume = Json.obj();
        resume.put("total", total);
        resume.put("fromCache", fromCache);
        resume.put("failed", failedDocs.size());
        ArrayNode truncated = Json.arr();
        for (int index = 0; index < Math.min(failedDocs.size(), FAILED_DOCS_LIMIT); index += 1) {
            truncated.add(failedDocs.get(index));
        }
        resume.set("failedDocs", truncated);
        data.set("resume", resume);
        return data;
    }

    // ── 零模型通道（ID 直连 / 路径前缀降级）──

    /**
     * 两条零模型通道共用的循环体，只在「列检测器 / 建树函数 / 源模型来源 / mode 字面量 /
     * 日志文案」五处不同（{@code idTree} 决定走哪一套）。
     *
     * @return 命中即返回 {@code data}；本通道一个区段都没命中时返回 {@code null}
     */
    private ObjectNode buildZeroModelTree(ArrayNode sections, JsonNode template,
                                          AssetDefinition asset, String fileName, boolean idTree) {
        for (JsonNode item : sections) {
            ObjectNode section = (ObjectNode) item;
            JsonNode headers = section.get("headers");
            JsonNode rows = section.get("rows");
            ObjectNode columns = idTree ? IdTreeMapper.detectIdTreeColumns(headers)
                    : IdTreeMapper.detectPathTreeColumns(headers);
            if (columns == null || !JsonValues.isArray(rows) || rows.size() < 2) {
                continue;
            }
            String sheetName = JsonValues.asText(section.get("name"));
            ObjectNode options = Json.obj();
            options.set("rows", rows);
            options.set("columns", columns);
            options.set("template", template);
            options.put("fileName", fileName);
            options.put("sheetName", sheetName);
            ObjectNode built = idTree ? IdTreeMapper.buildDocumentFromIdTree(options)
                    : IdTreeMapper.buildDocumentFromPathTree(options);
            ObjectNode document = JsonValues.isObject(built.get("document"))
                    ? (ObjectNode) built.get("document") : null;
            if (document == null || array(document.get("nodes")).isEmpty()) {
                continue;
            }
            JsonNode stats = JsonValues.orObject(built.get("stats"));
            // 生成即校验：asset 校验器读模板文件，模板校验器读已加载的模板
            ValidationReport assetCheck =
                    TemplateDrivenGraphValidator.forTemplateFile(asset.templatePath()).validate(document);
            JsonNode templateCheck = template == null ? validStub()
                    : Json.mapper().valueToTree(X6GraphTemplateValidator.validateGraph(template, document));
            // 结构化上下文取代原先那串拼接文案：同一条日志现在能按字段检索
            if (idTree) {
                log.info("ID 直连建树（零 LLM）", AppLog.fields()
                        .put("asset", asset.assetId())
                        .put("fileName", fileName)
                        .put("sheet", orEmpty(sheetName))
                        .put("nodes", (long) array(document.get("nodes")).size())
                        .put("edges", (long) array(document.get("edges")).size())
                        .put("intents", numValue(stats.get("intentCount")))
                        .put("scenes", numValue(stats.get("sceneCount")))
                        .put("unresolvedRelations", relationValue(stats, "unresolved"))
                        .build());
            } else {
                log.info("路径前缀建树（降级，零 LLM）", AppLog.fields()
                        .put("asset", asset.assetId())
                        .put("fileName", fileName)
                        .put("sheet", orEmpty(sheetName))
                        .put("nodes", (long) array(document.get("nodes")).size())
                        .put("edges", (long) array(document.get("edges")).size())
                        .put("synthesizedNodes", numValue(stats.get("synthesizedNodes")))
                        .build());
            }
            ObjectNode sourceMeta = stageSourceModel(asset, document, section, headers, rows,
                    columns, fileName, sheetName, idTree ? "id-tree" : "path-tree");

            ObjectNode data = Json.obj();
            data.set("document", document);
            data.set("stats", stats);
            data.put("mode", idTree ? "id-tree" : "path-tree");
            data.set("sourceModel", sourceMeta);
            ObjectNode validation = Json.obj();
            validation.set("asset", Json.mapper().valueToTree(assetCheck));
            validation.set("template", templateCheck);
            validation.put("valid", assetCheck.valid()
                    && JsonValues.truthy(templateCheck.get("valid")));
            data.set("validation", validation);
            data.set("entities", Json.arr());
            data.set("relations", Json.arr());
            ObjectNode resume = Json.obj();
            resume.put("total", 0);
            resume.put("fromCache", 0);
            resume.put("failed", 0);
            resume.set("failedDocs", Json.arr());
            data.set("resume", resume);
            return data;
        }
        return null;
    }

    /**
     * SourceModel 一等公民：提取即固化源模型（暂存），保存草稿时按文档摘要转正。
     * <b>整段包在 try 里</b>——Node 侧暂存失败只打一行日志，建树产物照常出门。
     *
     * @return {@code {schema, digest, origin, rows, headers, mode}}；失败时 {@code null}
     */
    private ObjectNode stageSourceModel(AssetDefinition asset, ObjectNode document, ObjectNode section,
                                        JsonNode headers, JsonNode rows, ObjectNode columns,
                                        String fileName, String sheetName, String mode) {
        try {
            ObjectNode options = Json.obj();
            options.set("rows", rows);
            options.set("headers", headers);
            options.set("columns", columns);
            options.put("fileName", fileName);
            options.put("sheetName", sheetName);
            options.put("origin", "id-tree".equals(mode) ? "import" : "path-tree");
            ObjectNode model = "id-tree".equals(mode) ? SourceModel.fromRows(options)
                    : SourceModel.fromPathRows(options);
            ObjectNode staged = assetStore.writeStagedSourceModel(asset, model,
                    GraphDigests.draftContentDigest(document));
            ObjectNode metadata = JsonValues.isObject(document.get("metadata"))
                    ? (ObjectNode) document.get("metadata") : Json.obj();
            metadata.put("sourceDigest", JsonValues.asText(staged.get("canonicalDigest")));
            metadata.put("sourceModelFile", STAGED_SOURCE_MODEL_FILE);
            document.set("metadata", metadata);
            ObjectNode summary = Json.obj();
            summary.set("schema", staged.get("schema"));
            summary.put("digest", JsonValues.asText(staged.get("canonicalDigest")));
            summary.set("origin", staged.get("origin"));
            summary.put("rows", array(staged.get("rows")).size());
            summary.put("headers", array(staged.get("headers")).size());
            summary.put("mode", mode);
            return summary;
        } catch (RuntimeException error) {
            log.warn("SourceModel 暂存失败（不阻塞建图）", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
            return null;
        }
    }

    // ── 断点续跑与进度 ──

    /** {@code upsertExtractCheckpoint(a, digest, {total, docId, entities, relations[, kind]})}。 */
    private void upsert(String assetId, String digest, int total, String docId,
                        List<ObjectNode> entities, List<ObjectNode> relations, String kind) {
        ObjectNode entry = Json.obj();
        entry.put("total", total);
        entry.put("docId", docId);
        entry.set("entities", Json.mapper().valueToTree(entities));
        entry.set("relations", Json.mapper().valueToTree(relations));
        if (kind != null) {
            entry.put("kind", kind);
        }
        cacheStore.upsert(assetId, digest, entry);
    }

    /**
     * 路由里那四个 {@code let} 变量（{@code jobId} / {@code total} / {@code doneCount} /
     * {@code gleanTotalSeen}）与三个回调的闭包状态。
     *
     * <p>{@code gleanTotal} 随每帧重发：{@code setExtractProgress} 是<b>整对象覆盖</b>，
     * 漏带会把已存分母抹掉（{@code gleanDoneWithoutStartDropsExtra} 钉的就是「没有 start
     * 时响应里连 {@code gleanTotal} 键都没有」）。
     */
    private static final class Progress {

        private final String jobId;
        private final int total;
        private int doneCount;
        private int gleanTotalSeen;

        private Progress(String jobId, int total, int doneCount) {
            this.jobId = jobId;
            this.total = total;
            this.doneCount = doneCount;
        }

        /** {@code if (jobId) setExtractProgress(jobId, doneCount, total)}——phase 走默认值。 */
        private void seed(ExtractProgressRegistry registry) {
            if (!jobId.isEmpty()) {
                registry.set(jobId, IntNode.valueOf(doneCount), IntNode.valueOf(total), null, null);
            }
        }

        private void docDone(ExtractProgressRegistry registry) {
            doneCount += 1;
            if (!jobId.isEmpty()) {
                registry.set(jobId, IntNode.valueOf(doneCount), IntNode.valueOf(total),
                        TextNode.valueOf(ExtractProgressRegistry.DEFAULT_PHASE), null);
            }
        }

        private void gleanStart(ExtractProgressRegistry registry, int gleanTotal) {
            gleanTotalSeen = gleanTotal;
            if (!jobId.isEmpty()) {
                registry.set(jobId, IntNode.valueOf(doneCount), IntNode.valueOf(total),
                        TextNode.valueOf("gleaning"), gleanTotalExtra(gleanTotal));
            }
        }

        private void gleanDone(ExtractProgressRegistry registry) {
            doneCount += 1;
            if (!jobId.isEmpty()) {
                registry.set(jobId, IntNode.valueOf(doneCount), IntNode.valueOf(total),
                        TextNode.valueOf("gleaning"),
                        gleanTotalSeen == 0 ? null : gleanTotalExtra(gleanTotalSeen));
            }
        }

        private static ObjectNode gleanTotalExtra(int gleanTotal) {
            ObjectNode extra = Json.obj();
            extra.put("gleanTotal", gleanTotal);
            return extra;
        }
    }

    // ── 小工具 ──

    /**
     * {@code Math.min(Math.max(Number(body.maxChunks) || 10, 10), 80)}。
     *
     * <p>{@code || 10} 吃的是 {@code Number()} 的<b>结果</b>而不是入参，于是
     * {@code 0} / {@code ''} / {@code null} / {@code 'abc'}（NaN）全部回落 10，
     * 而 {@code -3} 是真值 ⇒ 先过 {@code max(…, 10)} 再被门槛兜住。
     * 返回 {@code double}：{@code 12.7} 既进分块上限也进摘要串（{@code String(12.7)='12.7'}）。
     */
    static double maxChunksOf(JsonNode raw) {
        double value = JsonValues.jsNumber(raw);
        if (value == 0d || Double.isNaN(value)) {
            value = MAX_CHUNKS_FLOOR;
        }
        return Math.min(Math.max(value, MAX_CHUNKS_FLOOR), MAX_CHUNKS_CEILING);
    }

    /**
     * starter graph 的 ROOT 标题注入：LLM 常不抽 ROOT（根由 starter 提供），
     * 顶级菜单段补 {@code scope_in} / 挂根需要根功能名。
     *
     * <p>Node 是 {@code rootNode && rootNode.properties && (title || name) || null}——
     * 四层回落，任何一层假值都折成 {@code null}（{@code NullNode}，<b>不是</b>缺键：
     * 构造入参的键序 {@code llmRoute, entityTypes, relationTypes, rootTitle} 恒在）。
     */
    static JsonNode rootTitleOf(JsonNode template) {
        JsonNode nodes = template == null ? null : template.path("starter_graph").path("nodes");
        if (!JsonValues.isArray(nodes)) {
            return NullNode.getInstance();
        }
        for (JsonNode node : nodes) {
            if (!"ROOT".equals(JsonValues.asText(node.get("type")))) {
                continue;
            }
            JsonNode properties = node.get("properties");
            if (!JsonValues.truthy(properties)) {
                return NullNode.getInstance();
            }
            JsonNode title = JsonValues.truthy(properties.get("title"))
                    ? properties.get("title") : properties.get("name");
            return JsonValues.truthy(title) ? title
                    : NullNode.getInstance();
        }
        return NullNode.getInstance();
    }

    /** {@code {host, path, apiKey, model[, provider]}}：{@code provider} 为 null 时不落键。 */
    static ObjectNode routeJson(LlmRoute route) {
        ObjectNode json = Json.obj();
        json.put("host", route.host());
        json.put("path", route.path());
        json.put("apiKey", route.apiKey());
        json.put("model", route.model());
        if (route.provider() != null) {
            json.put("provider", route.provider());
        }
        return json;
    }

    /** {@code loadTemplate(a)} 包 try/catch：模板不可用时按裸树组装（Node 同口径）。 */
    private JsonNode loadTemplateOrNull(AssetDefinition asset) {
        try {
            return assetStore.loadTemplate(asset);
        } catch (RuntimeException error) {
            // Node 在 /extract 里有两处 loadTemplate（建树用、ROOT 标题注入用），Java 侧只加载一次，
            // 于是两处 catch 合并成这一条 debug（台账已登记）
            log.debug("抽取建树：模板不可用，按裸树组装", AppLog.fields()
                    .put("asset", asset.assetId())
                    .error("error", error)
                    .build());
            return null;
        }
    }

    /** {@code checkpoint && checkpoint.gleaned ? checkpoint.gleaned : {}}。 */
    private static JsonNode gleanedOf(JsonNode checkpoint) {
        if (checkpoint == null) {
            return Json.obj();
        }
        JsonNode gleaned = checkpoint.get("gleaned");
        return JsonValues.truthy(gleaned) ? gleaned : Json.obj();
    }

    /** {@code template ? validateGraph(…) : {valid: true, errors: [], warnings: []}}。 */
    private static JsonNode validStub() {
        ObjectNode stub = Json.obj();
        stub.put("valid", true);
        stub.set("errors", Json.arr());
        stub.set("warnings", Json.arr());
        return stub;
    }

    private static ArrayNode array(JsonNode node) {
        return JsonValues.isArray(node) ? (ArrayNode) node : Json.arr();
    }

    private static List<JsonNode> nodeList(ArrayNode array) {
        List<JsonNode> docs = new ArrayList<>(array.size());
        array.forEach(docs::add);
        return docs;
    }

    /** 非文本 / 缺失 / null 一律折成 {@code null}（对应 JS 的 {@code undefined}）。 */
    private static String textOrNull(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    /** {@code section.name || ''}。 */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** JS 的 {@code x || 0}（数字口径）。 */
    private static double numValue(JsonNode value) {
        return JsonValues.jsNumber(JsonValues.truthy(value) ? value : IntNode.valueOf(0));
    }

    /** {@code (stats.relations && stats.relations[key]) || 0}（数字口径）。 */
    private static double relationValue(JsonNode stats, String key) {
        JsonNode relations = stats.get("relations");
        return numValue(JsonValues.truthy(relations) ? relations.get(key) : null);
    }

    /** {@code { completed: p.completed, … }}：undefined 的键被 {@code JSON.stringify} 整个丢掉。 */
    private static void copyUnlessUndefined(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isMissingNode()) {
            target.set(key, value);
        }
    }
}
