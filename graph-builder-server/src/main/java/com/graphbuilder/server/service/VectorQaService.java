package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.UriEncoding;
import com.graphbuilder.core.vectorqa.VectorQaConfig;
import com.graphbuilder.core.vectorqa.VectorQaCsv;
import com.graphbuilder.core.vectorqa.VectorQaCsvExport;
import com.graphbuilder.core.vectorqa.VectorQaDetailRows;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaEquivalence;
import com.graphbuilder.core.vectorqa.VectorQaEvaluate;
import com.graphbuilder.core.vectorqa.VectorQaException;
import com.graphbuilder.core.vectorqa.VectorQaRunParams;
import com.graphbuilder.core.vectorqa.VectorQaSheet;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.core.vectorqa.VectorQaTexts;
import com.graphbuilder.core.vectorqa.VectorQaWorkbook;
import com.graphbuilder.server.spi.WorkbookReader;
import com.graphbuilder.server.web.NotPorted;
import com.graphbuilder.server.web.VectorQaQuery;
import com.graphbuilder.server.web.VectorQaRouteContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * vector-qa 的 <b>19 个端点</b>（{@code routes/vector-qa.js:634–930}，批次 V7）。
 *
 * <p>一个方法对一个 handler，<b>顺序与 Node 的 {@code ROUTES} 表一致</b>；每个方法的
 * 校验顺序、错误码、状态码、文案与响应体的<b>键序</b>都逐字照抄——键序是契约，
 * 因为 golden 比的是 {@code JSON.stringify} 之后的整串（{@code VectorQaRoutesGolden}）。
 *
 * <p><b>三处 Java 特有的取舍</b>：
 * <ol>
 *   <li>{@link #parseTable} 走 {@link WorkbookReader} SPI（POI 条件装配）：宿主把 POI 排除掉时
 *       上传类端点给 <b>501 {@code ORG_GRAPH_NOT_PORTED}</b>，而不是启动就炸
 *       （{@code WorkbookReaderConfiguration} 的既定口径）；</li>
 *   <li>Node 的 {@code path.basename} / {@code path.extname} / {@code path.parse().name}
 *       在这里是三个私有静态方法（{@link #basename} / {@link #extname} / {@link #nameWithoutExtension}），
 *       按 <b>POSIX</b> 语义实现——{@code decodeUpload} 那例「210 个「长」+ .xlsx」钉的正是
 *       「<b>先</b> {@code slice(0, 200)} <b>再</b> {@code extname}」这个顺序，扩展名被切掉
 *       ⇒ 报「只接受 .xlsx 文件」；</li>
 *   <li>{@code detailOf} 的列求值走 {@link VectorQaDetailRows}：Node 的 getter 直接吃
 *       jsonl 里的普通对象，Java 的 {@code Column<T>} 吃具名 record ⇒ 中间要还原一次
 *       （列的文案逻辑仍然只有一份）。</li>
 * </ol>
 *
 * <p>作业队列（向量化 / 子进程）在 {@link VectorQaJobRegistry}，本类只负责
 * 「HTTP 语义 + 读写 task.json」；两者的分工见 {@code docs/05-vector-qa-migration-plan.md} §8.2。
 */
public final class VectorQaService {

    /** {@code PAGE_SIZE}（{@code routes/vector-qa.js:29}）。 */
    public static final int PAGE_SIZE = 50;

    /** {@code MAX_PAGE_SIZE}。 */
    public static final int MAX_PAGE_SIZE = 500;

    /** {@code intParam(page, 1, 1, 1e9)} 的上界（<b>含</b>）。 */
    public static final int PAGE_UPPER_BOUND = 1_000_000_000;

    /** {@code slice(0, 200)}：上传文件名与等价清单文件名的截断长度。 */
    public static final int FILE_NAME_LIMIT = 200;

    /** {@code slice(0, 100)}：任务名的截断长度。 */
    public static final int TASK_NAME_LIMIT = 100;

    /** {@code STATUS_LABELS}：{@code requireStatus} 的报错文案里插的中文名。 */
    public static final Map<String, String> STATUS_LABELS;

    /** {@code XLSX_MAGIC}：xlsx 是 zip 包，先按文件头拦住（否则 xlsx 库会把它当文本表读进来）。 */
    public static final byte[] XLSX_MAGIC = {0x50, 0x4b, 0x03, 0x04};

    /** {@code decodeUpload(body, ['.xlsx'])}。 */
    public static final List<String> XLSX_ONLY = List.of(".xlsx");

    /** {@code decodeUpload(body, ['.xlsx', '.csv'])}。 */
    public static final List<String> TABLE_UPLOADS = List.of(".xlsx", ".csv");

    /** {@code requireStatus} 的四组允许集。 */
    public static final List<String> STATUS_FOR_CONFIG = List.of("uploaded", "configured", "failed");
    public static final List<String> STATUS_FOR_INTENT =
            List.of("configured", "embedding", "ready", "failed", "interrupted");
    public static final List<String> STATUS_FOR_EMBED = List.of("configured", "failed", "interrupted");
    public static final List<String> STATUS_FOR_READY = List.of("ready");

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("uploaded", "已上传");
        labels.put("configured", "已配置");
        labels.put("embedding", "向量化中");
        labels.put("ready", "向量已生成");
        labels.put("failed", "向量化失败");
        labels.put("interrupted", "已中断");
        STATUS_LABELS = java.util.Collections.unmodifiableMap(labels);
    }

    private final VectorQaStore store;
    private final VectorQaJobRegistry jobs;
    private final VectorQaEmbeddingPort embedding;
    private final WorkbookReader workbookReader;

    public VectorQaService(VectorQaStore store, VectorQaJobRegistry jobs,
                           VectorQaEmbeddingPort embedding, WorkbookReader workbookReader) {
        this.store = store;
        this.jobs = jobs;
        this.embedding = embedding;
        this.workbookReader = workbookReader;
    }

    public VectorQaStore store() {
        return store;
    }

    public VectorQaJobRegistry jobs() {
        return jobs;
    }

    // ══════════════════════ 端点（顺序 = ROUTES 表）══════════════════════

    /** {@code GET /env}（{:643}）：{@code s.x || null} 把空串与 0 一起折成 null。 */
    public ObjectNode getEnv() {
        ObjectNode status = embedding.embeddingStatus();
        ObjectNode out = Json.obj();
        out.put("enabled", JsonValues.truthy(status.get("enabled")));
        out.set("provider", falsyToNull(status.get("provider")));
        out.set("model", falsyToNull(status.get("model")));
        out.set("dim", falsyToNull(status.get("dim")));
        return out;
    }

    /** {@code GET /tasks}（{:649}）：顺带清一次过期任务，再逐个 {@code reconcileTask}。 */
    public ArrayNode listTasks() {
        jobs.prune();
        ArrayNode out = Json.arr();
        for (ObjectNode task : store.listTasks()) {
            out.add(taskListItem(jobs.reconcileTask(task)));
        }
        return out;
    }

    /** {@code POST /tasks}（{:654}）：上传源表 → 建任务目录 → 三键响应。 */
    public ObjectNode createTask(VectorQaRouteContext context) {
        JsonNode body = context.body();
        Upload upload = decodeUpload(body, XLSX_ONLY);
        VectorQaWorkbook workbook = parseTable(upload.buffer(), upload.ext());
        ArrayNode sheets = VectorQaWorkbook.summarizeSheets(workbook);
        boolean anyHeader = false;
        for (JsonNode sheet : sheets) {
            if (sheet.path("headers").size() > 0) {
                anyHeader = true;
                break;
            }
        }
        if (!anyHeader) {
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED",
                    "文件中没有带表头的工作表（表头须在第 1 行）");
        }
        JsonNode nameNode = body.get("name");
        String name = null;
        if (nameNode != null && nameNode.isTextual() && !JsonValues.jsTrim(nameNode.textValue()).isEmpty()) {
            name = slice(JsonValues.jsTrim(nameNode.textValue()), TASK_NAME_LIMIT);
        }
        VectorQaConfig suggested = VectorQaConfig.suggest(workbook.sheets());
        ObjectNode task = store.createTask(new VectorQaStore.NewTask(upload.fileName(), upload.buffer(),
                sheets, suggested == null ? NullNode.getInstance() : suggested.toJson(), name, null, null));
        ObjectNode out = Json.obj();
        out.put("taskId", task.path("taskId").asText());
        out.put("expiresAt", task.path("expiresAt").asText());
        out.set("task", task);
        return out;
    }

    /** {@code GET /tasks/:id}（{:666}）：整个 task.json + {@code activity}（摊在<b>最后</b>）。 */
    public ObjectNode getTask(VectorQaRouteContext context) {
        ObjectNode task = withEquivalenceIntent(loadTask(context.param("id")));
        ObjectNode out = task.deepCopy();
        out.set("activity", jobs.activityOf(task.path("taskId").asText()));
        return out;
    }

    /** {@code DELETE /tasks/:id}（{:925}）：⚠ <b>不读请求体</b>（Node 那边也没有 parseBody）。 */
    public ObjectNode deleteTask(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        String taskId = task.path("taskId").asText();
        jobs.deleteTaskFully(taskId);
        ObjectNode out = Json.obj();
        out.put("taskId", taskId);
        out.put("deleted", true);
        return out;
    }

    /** {@code PUT /tasks/:id/config}（{:671}）：确认字段配置（{@code dryRun} 时只校验不保存）。 */
    public ObjectNode putConfig(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_CONFIG, "修改配置");
        JsonNode rawConfig = JsonValues.truthy(body.get("config")) ? body.get("config") : body;
        VectorQaConfig config = VectorQaConfig.normalize(rawConfig);
        String taskId = task.path("taskId").asText();
        Path dir = store.taskDir(taskId);
        VectorQaWorkbook workbook = parseTable(readSource(dir), ".xlsx");
        if (config.sheet().isEmpty() && workbook.sheets().size() == 1) {
            config = config.withSheet(workbook.sheets().get(0).name());
        }
        VectorQaSheet sheet = VectorQaWorkbook.getSheet(workbook, config.sheet());
        VectorQaConfig.Validation validation = config.validate(sheet);
        VectorQaTexts.Extracted extracted = validation.ok()
                ? VectorQaTexts.extractTexts(sheet, config) : null;
        if (extracted != null) {
            validation = withWarnings(validation, VectorQaTexts.queryWarnings(extracted, config));
        }
        ObjectNode preview = extracted == null ? null
                : VectorQaTexts.buildPreview(extracted, config).toJson();
        ObjectNode intent = publicIntent(sheet == null ? null : config.intentSummary(sheet, extracted));
        if (preview != null && intent != null) {
            preview.set("intent", intent);
        }
        if (isTrue(body.get("dryRun"))) {
            ObjectNode dry = Json.obj();
            dry.put("dryRun", true);
            dry.set("config", config.toJson());
            dry.set("validation", validation.toJson());
            dry.set("preview", preview == null ? NullNode.getInstance() : preview);
            dry.set("intent", intent == null ? NullNode.getInstance() : intent);
            return dry;
        }
        if (!validation.ok()) {
            throw VectorQaRouteException.fail("VECTOR_QA_CONFIG_INVALID",
                    String.join("；", validation.errors()), 400, detailsOf("validation", validation.toJson()));
        }
        if (!JsonValues.truthy(preview.get("uniqueTexts"))) {
            ObjectNode details = detailsOf("validation", validation.toJson());
            details.set("preview", preview);
            throw VectorQaRouteException.fail("VECTOR_QA_CONFIG_INVALID",
                    "所选字段中没有可向量化的文本", 400, details);
        }
        store.writeJsonAtomic(VectorQaStore.textsFile(dir), extracted.toJson());
        VectorQaConfig saved = config;
        VectorQaConfig.Validation savedValidation = validation;
        ObjectNode savedPreview = preview;
        ObjectNode updated = jobs.updateTask(taskId, current -> {
            current.set("config", saved.toJson());
            current.set("validation", savedValidation.toJson());
            current.set("preview", savedPreview);
            current.put("status", "configured");
            current.putNull("error");
        });
        ObjectNode out = Json.obj();
        out.set("task", updated == null ? NullNode.getInstance() : updated);
        out.set("validation", validation.toJson());
        out.set("preview", preview);
        return out;
    }

    /** {@code PUT /tasks/:id/intent}（{:702}）：只改意图设置，不动文本与向量。 */
    public ObjectNode putIntent(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_INTENT, "修改意图设置");
        String taskId = task.path("taskId").asText();
        JsonNode extractedNode = JsonValues.truthy(task.get("config"))
                ? store.readJsonSafe(VectorQaStore.textsFile(store.taskDir(taskId))) : null;
        if (extractedNode == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID", "请先确认字段配置", 409);
        }
        VectorQaTexts.Extracted extracted = VectorQaTexts.Extracted.fromJson(extractedNode);
        ObjectNode merged = task.get("config") instanceof ObjectNode object
                ? object.deepCopy() : Json.obj();
        merged.set("intentColumn", body.get("intentColumn") == null
                ? NullNode.getInstance() : body.get("intentColumn"));
        merged.set("intentValues", body.get("intentValues") == null
                ? NullNode.getInstance() : body.get("intentValues"));
        VectorQaConfig config = VectorQaConfig.normalize(merged);
        VectorQaSheet sheet = sourceSheetOf(task);
        VectorQaConfig.Validation validation = config.validateIntent(sheet);
        ObjectNode intent = publicIntent(config.intentSummary(sheet, extracted));
        if (isTrue(body.get("dryRun"))) {
            ObjectNode dry = Json.obj();
            dry.put("dryRun", true);
            dry.set("validation", validation.toJson());
            dry.set("intent", intent == null ? NullNode.getInstance() : intent);
            return dry;
        }
        if (!validation.ok()) {
            throw VectorQaRouteException.fail("VECTOR_QA_CONFIG_INVALID",
                    String.join("；", validation.errors()), 400, detailsOf("validation", validation.toJson()));
        }
        ObjectNode intentForTask = intent;
        ObjectNode updated = jobs.updateTask(taskId, current -> {
            ObjectNode currentConfig = current.get("config") instanceof ObjectNode object
                    ? object.deepCopy() : Json.obj();
            currentConfig.put("intentColumn", config.intentColumn());
            ArrayNode values = currentConfig.putArray("intentValues");
            config.intentValues().forEach(values::add);
            current.set("config", currentConfig);
            VectorQaConfig.Validation all = VectorQaConfig.normalize(currentConfig).validate(sheet);
            all = withWarnings(all, VectorQaTexts.queryWarnings(extracted,
                    VectorQaConfig.normalize(currentConfig)));
            current.set("validation", all.toJson());
            JsonNode preview = current.get("preview");
            if (JsonValues.truthy(preview) && preview instanceof ObjectNode object) {
                if (intentForTask != null) {
                    object.set("intent", intentForTask);
                } else {
                    object.remove("intent");
                }
            }
        });
        ObjectNode out = Json.obj();
        out.set("task", updated == null ? NullNode.getInstance() : withEquivalenceIntent(updated));
        out.set("validation", validation.toJson());
        out.set("intent", intent == null ? NullNode.getInstance() : intent);
        return out;
    }

    /** {@code POST /tasks/:id/embed}（{:733}）：入队向量化，返回 {@code {task, position}}。 */
    public ObjectNode startEmbed(VectorQaRouteContext context) {
        context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_EMBED, "开始向量化");
        String taskId = task.path("taskId").asText();
        if (!JsonValues.truthy(task.get("config"))
                || !Files.exists(VectorQaStore.textsFile(store.taskDir(taskId)))) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID", "请先确认字段配置", 409);
        }
        ObjectNode status = embedding.embeddingStatus();
        if (!JsonValues.truthy(status.get("enabled"))) {
            throw VectorQaRouteException.fail(VectorQaException.CODE_EMBEDDING_DISABLED,
                    VectorQaException.MSG_EMBEDDING_DISABLED);
        }
        ObjectNode updated = jobs.updateTask(taskId, current -> {
            current.put("status", "embedding");
            current.putNull("error");
            ObjectNode embeddingSummary = Json.obj();
            setOrOmit(embeddingSummary, "provider", status.get("provider"));
            setOrOmit(embeddingSummary, "model", status.get("model"));
            setOrOmit(embeddingSummary, "configuredDim", status.get("dim"));
            embeddingSummary.put("queuedAt", store.nowIso());
            embeddingSummary.putNull("startedAt");
            embeddingSummary.putNull("finishedAt");
            embeddingSummary.putNull("error");
            current.set("embedding", embeddingSummary);
        });
        int position = jobs.enqueueEmbed(VectorQaJobRegistry.EmbedJob.KIND_TASK, taskId, null);
        ObjectNode out = Json.obj();
        out.set("task", updated == null ? NullNode.getInstance() : updated);
        out.put("position", position);
        return out;
    }

    /** {@code POST /tasks/:id/cancel}（{:752}）：取消该任务的全部作业。 */
    public ObjectNode cancelTask(VectorQaRouteContext context) {
        context.body();
        ObjectNode task = loadTask(context.param("id"));
        return jobs.cancelTaskWork(task.path("taskId").asText(), false).toJson();
    }

    /** {@code POST /tasks/:id/runs}（{:766}）：发起库内质检。 */
    public ObjectNode createRun(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_READY, "发起质检");
        JsonNode runParams = runParamsOf(task, body, "check");
        VectorQaJobRegistry.StartedRun started = jobs.startRun(task,
                new VectorQaJobRegistry.RunSpec("check", runParams, null, intentScopeOf(task, runParams)));
        return started.toJson();
    }

    /** {@code GET /tasks/:id/runs/:runId}（{:781}）：状态来自<b>文件</b>，进度来自<b>内存作业</b>。 */
    public ObjectNode getRun(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        JsonNode run = loadRun(task, context.param("runId"));
        VectorQaJobRegistry.RunJob job =
                jobs.findRunJob(task.path("taskId").asText(), run.path("runId").asText());
        ObjectNode out = ((ObjectNode) run).deepCopy();
        out.set("progress", job == null || job.progress() == null ? NullNode.getInstance() : job.progress());
        out.put("position", job == null ? NullNode.getInstance().asInt() : jobs.runPosition(job));
        if (job == null) {
            out.putNull("position");
        }
        return out;
    }

    /** {@code GET /tasks/:id/runs/:runId/items}（{:808}）：明细分页。 */
    public ObjectNode getItems(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        JsonNode run = loadRun(task, context.param("runId"));
        VectorQaQuery query = context.query();
        String check = query.get("check");
        Detail detail = detailOf(task, run, check, filtersOf(query));
        int page = intParam(query.get("page"), 1, 1, PAGE_UPPER_BOUND);
        int pageSize = intParam(query.get("pageSize"), PAGE_SIZE, 1, MAX_PAGE_SIZE);
        List<JsonNode> rows = "raw".equals(query.get("format")) ? detail.raw() : detail.display();
        ObjectNode out = Json.obj();
        out.put("check", check);
        out.put("page", page);
        out.put("pageSize", pageSize);
        out.put("total", rows.size());
        ArrayNode columns = out.putArray("columns");
        for (VectorQaCsvExport.Column<Object> column : detail.columns()) {
            ObjectNode entry = Json.obj();
            entry.put("key", column.key());
            entry.put("label", column.label());
            columns.add(entry);
        }
        long start = (long) (page - 1) * pageSize;
        long end = (long) page * pageSize;
        int from = (int) Math.min(Math.max(start, 0L), rows.size());
        int to = (int) Math.min(Math.max(end, from), rows.size());
        ArrayNode slice = out.putArray("rows");
        for (int i = from; i < to; i++) {
            slice.add(rows.get(i));
        }
        return out;
    }

    /**
     * {@code GET /tasks/:id/runs/:runId/export}（{:826}）：<b>裸</b> CSV 响应（不套外壳）。
     *
     * <p>⚠ 三个头的字面量与 JSON 那条<b>不同</b>：这里是 {@code text/csv; charset=utf-8}
     * （分号后<b>有</b>空格），{@code sendJson} 是 {@code application/json;charset=utf-8}（没有）。
     */
    public Object exportItems(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        JsonNode run = loadRun(task, context.param("runId"));
        VectorQaQuery query = context.query();
        String check = query.get("check");
        Detail detail = detailOf(task, run, check, filtersOf(query));
        String fileName = nameWithoutExtension(task.path("fileName").asText())
                + ("-".concat("evaluate".equals(text(run.get("type"))) ? "库外评测" : "质检"))
                + "-" + check + "-" + run.path("runId").asText() + ".csv";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "text/csv; charset=utf-8");
        headers.put("Content-Disposition", contentDisposition(fileName));
        headers.put("Cache-Control", "no-store");
        context.response().writeHead(200, headers);
        context.response().end(VectorQaDetailRows.toCsv(check, detail.raw()));
        return com.graphbuilder.server.web.VectorQaRouter.RAW;
    }

    /** {@code GET /tasks/:id/matrix}（{:838}）：相似度矩阵只提供下载。 */
    public Object getMatrix(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        String taskId = task.path("taskId").asText();
        Long size = jobs.matrixSize(taskId);
        if (size == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_NOT_FOUND",
                    "相似度矩阵尚未生成（完成一次未排除非意图节点的库内质检后生成）", 404);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "text/csv; charset=utf-8");
        headers.put("Content-Length", String.valueOf(size.longValue()));
        headers.put("Cache-Control", "no-store");
        headers.put("Content-Disposition", contentDisposition(
                nameWithoutExtension(task.path("fileName").asText()) + "-similarity-matrix.csv"));
        context.response().writeHead(200, headers);
        try {
            context.response().end(Files.readAllBytes(jobs.matrixFile(taskId)));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return com.graphbuilder.server.web.VectorQaRouter.RAW;
    }

    /** {@code POST /tasks/:id/testsets}（{:851}）：上传测试集并入队查询向量化。 */
    public ObjectNode uploadTestset(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_READY, "上传测试集");
        String taskId = task.path("taskId").asText();
        Upload upload = decodeUpload(body, TABLE_UPLOADS);
        VectorQaEvaluate.Testset parsed =
                VectorQaEvaluate.parseTestset(parseTable(upload.buffer(), upload.ext()), knownIdsOf(taskId));
        if (!parsed.ok()) {
            ObjectNode details = Json.obj();
            ArrayNode errors = details.putArray("errors");
            parsed.errors().forEach(errors::add);
            ArrayNode warnings = details.putArray("warnings");
            parsed.warnings().forEach(warnings::add);
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED",
                    String.join("；", parsed.errors()), 400, details);
        }
        ObjectNode status = embedding.embeddingStatus();
        if (!JsonValues.truthy(status.get("enabled"))) {
            throw VectorQaRouteException.fail(VectorQaException.CODE_EMBEDDING_DISABLED,
                    VectorQaException.MSG_EMBEDDING_DISABLED);
        }
        Path dir = store.taskDir(taskId);
        JsonNode index = store.readJsonSafe(VectorQaStore.vectorsIndexFile(dir));
        if (index != null && JsonValues.jsNumber(status.get("dim")) != JsonValues.jsNumber(index.get("dim"))) {
            throw VectorQaRouteException.fail(VectorQaException.CODE_DIM_MISMATCH,
                    "当前配置维度 " + JsonValues.jsString(status.get("dim"))
                            + " 与任务向量维度 " + JsonValues.jsString(index.get("dim")) + " 不一致");
        }
        String tsId = store.newId("ts-");
        String createdAt = store.nowIso();
        ObjectNode testset = Json.obj();
        testset.put("tsId", tsId);
        testset.put("fileName", upload.fileName());
        testset.put("sheet", parsed.sheet());
        testset.put("createdAt", createdAt);
        ArrayNode rows = testset.putArray("rows");
        parsed.rows().forEach(row -> rows.add(row.toJson()));
        ArrayNode fileWarnings = testset.putArray("warnings");
        parsed.warnings().forEach(fileWarnings::add);
        testset.set("stats", parsed.stats().toJson());
        testset.putNull("vectors");
        testset.putNull("embedding");
        store.writeJsonAtomic(VectorQaStore.testsetFile(dir, tsId), testset);
        ObjectNode summary = Json.obj();
        summary.put("tsId", tsId);
        summary.put("fileName", upload.fileName());
        summary.put("sheet", parsed.sheet());
        summary.put("createdAt", createdAt);
        summary.put("status", "embedding");
        summary.set("stats", parsed.stats().toJson());
        ArrayNode summaryWarnings = summary.putArray("warnings");
        parsed.warnings().forEach(summaryWarnings::add);
        summary.putNull("embedding");
        summary.putNull("error");
        jobs.updateTask(taskId, current -> {
            ArrayNode testsets = current.get("testsets") instanceof ArrayNode array
                    ? array : current.putArray("testsets");
            testsets.add(summary.deepCopy());
        });
        int position = jobs.enqueueEmbed(VectorQaJobRegistry.EmbedJob.KIND_TESTSET, taskId, tsId);
        ObjectNode out = summary.deepCopy();
        out.put("position", position);
        return out;
    }

    /** {@code POST /tasks/:id/testsets/:tsId/evaluate}（{:877}）：发起库外评测。 */
    public ObjectNode evaluateTestset(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_READY, "运行库外评测");
        String tsId = context.param("tsId");
        ObjectNode testset = null;
        JsonNode testsets = task.get("testsets");
        if (testsets instanceof ArrayNode array) {
            for (JsonNode item : array) {
                if (item instanceof ObjectNode object && Objects.equals(text(object.get("tsId")), tsId)) {
                    testset = object;
                    break;
                }
            }
        }
        if (testset == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_NOT_FOUND", "测试集不存在", 404);
        }
        String status = text(testset.get("status"));
        if ("embedding".equals(status)) {
            throw VectorQaRouteException.fail("VECTOR_QA_TASK_BUSY", "测试集正在向量化", 409);
        }
        if (!"ready".equals(status)) {
            JsonNode error = testset.get("error");
            String reason = JsonValues.truthy(error) ? JsonValues.jsString(error) : status;
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                    "测试集没有可用的查询向量（" + reason + "），请重新上传", 409);
        }
        JsonNode runParams = runParamsOf(task, body, "evaluate");
        return jobs.startRun(task, new VectorQaJobRegistry.RunSpec("evaluate", runParams, tsId,
                intentScopeOf(task, runParams))).toJson();
    }

    /** {@code PUT /tasks/:id/equivalence}（{:884}）：替换等价 ID 清单（空文本 = 清除）。 */
    public ObjectNode putEquivalence(VectorQaRouteContext context) {
        JsonNode body = context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_READY, "修改等价 ID 清单");
        String taskId = task.path("taskId").asText();
        if (jobs.activityOf(taskId).path("runs").size() > 0) {
            throw VectorQaRouteException.fail("VECTOR_QA_TASK_BUSY",
                    "有质检正在排队或运行，结束后再修改等价 ID 清单", 409);
        }
        JsonNode textNode = body.get("text");
        if (textNode == null || !textNode.isTextual()) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST", "缺少 text");
        }
        VectorQaEquivalence.Parsed parsed =
                VectorQaEquivalence.parseEquivalenceText(textNode, knownIdsOf(taskId));
        Path file = VectorQaStore.equivalenceFile(store.taskDir(taskId));
        JsonNode fileNameNode = body.get("fileName");
        String fileName = fileNameNode != null && fileNameNode.isTextual()
                ? slice(basename(fileNameNode.textValue()), FILE_NAME_LIMIT) : "";
        String updatedAt = store.nowIso();
        ObjectNode summary = null;
        if (!parsed.groups().isEmpty()) {
            ObjectNode payload = Json.obj();
            ArrayNode groups = payload.putArray("groups");
            for (List<String> group : parsed.groups()) {
                ArrayNode ids = groups.addArray();
                group.forEach(ids::add);
            }
            ArrayNode warnings = payload.putArray("warnings");
            parsed.warnings().forEach(warnings::add);
            payload.put("fileName", fileName);
            payload.put("updatedAt", updatedAt);
            store.writeJsonAtomic(file, payload);
            summary = Json.obj();
            summary.put("groups", parsed.groups().size());
            Set<String> unique = new LinkedHashSet<>();
            parsed.groups().forEach(unique::addAll);
            summary.put("ids", unique.size());
            summary.put("fileName", fileName);
            summary.put("updatedAt", updatedAt);
            ArrayNode summaryWarnings = summary.putArray("warnings");
            parsed.warnings().forEach(summaryWarnings::add);
            ObjectNode intent = equivalenceIntentOf(task, parsed.groups());
            if (intent != null) {
                summary.set("intent", intent);
            }
        } else {
            deleteQuietly(file);
        }
        ObjectNode finalSummary = summary;
        jobs.updateTask(taskId, current -> current.set("equivalence",
                finalSummary == null ? NullNode.getInstance() : finalSummary.deepCopy()));
        ObjectNode out = Json.obj();
        out.set("equivalence", finalSummary == null ? NullNode.getInstance() : finalSummary);
        ArrayNode outWarnings = out.putArray("warnings");
        parsed.warnings().forEach(outWarnings::add);
        return out;
    }

    /** {@code GET /tasks/:id/equivalence/suggest}（{:911}）：按同名生成候选清单（只给文本）。 */
    public ObjectNode suggestEquivalence(VectorQaRouteContext context) {
        ObjectNode task = loadTask(context.param("id"));
        String taskId = task.path("taskId").asText();
        JsonNode extracted = JsonValues.truthy(task.get("config"))
                ? store.readJsonSafe(VectorQaStore.textsFile(store.taskDir(taskId))) : null;
        if (extracted == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                    "缺少文本抽取结果，请先确认字段配置", 409);
        }
        String flag = context.query().get("excludeNonIntent");
        boolean exclude = ("1".equals(flag) || "true".equals(flag))
                && JsonValues.truthy(task.path("config").get("intentColumn"));
        VectorQaConfig.IntentSummary intent = null;
        if (exclude) {
            intent = VectorQaConfig.normalize(task.get("config"))
                    .intentSummary(sourceSheetOf(task), VectorQaTexts.Extracted.fromJson(null));
        }
        // JS: extracted.ids 缺失时是 undefined.forEach ⇒ TypeError（golden 的两个 500 用例）
        JsonNode records = Objects.requireNonNull(extracted.get("ids"), "extracted.ids");
        ArrayNode excludedIds = Json.arr();
        if (intent != null) {
            intent.excludedIds().forEach(excludedIds::add);
        }
        VectorQaEquivalence.Suggestion suggestion =
                VectorQaEquivalence.suggestEquivalenceByName(records, excludedIds);
        ObjectNode out = suggestion.toJson();
        out.put("excludeNonIntent", intent != null);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < suggestion.groups().size(); i++) {
            if (i > 0) {
                text.append('\n');
            }
            text.append(String.join("；", suggestion.groups().get(i).ids()));
        }
        out.put("text", text.toString());
        return out;
    }

    /** {@code POST /tasks/:id/clone}（{:921}）：只复制源表 + 摘要 + 配置，状态回到 uploaded。 */
    public ObjectNode cloneTask(VectorQaRouteContext context) {
        context.body();
        ObjectNode task = loadTask(context.param("id"));
        requireStatus(task, STATUS_FOR_READY, "复制为新任务");
        ObjectNode copy = store.cloneTask(task);
        ObjectNode out = Json.obj();
        out.put("taskId", copy.path("taskId").asText());
        out.put("expiresAt", copy.path("expiresAt").asText());
        out.set("task", copy);
        return out;
    }

    // ══════════════════════ 任务读写与状态规则 ══════════════════════

    /** {@code loadTask(taskId)}（{:268}）：正在删除的任务一律当<b>不存在</b>。 */
    public ObjectNode loadTask(String taskId) {
        ObjectNode task = jobs.isDeleting(taskId) ? null : store.readTask(taskId);
        if (task == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_TASK_NOT_FOUND", "任务不存在", 404);
        }
        return jobs.reconcileTask(task);
    }

    /** {@code requireStatus(task, allowed, action)}（{:274}）：两条 409 的文案不同。 */
    public static void requireStatus(JsonNode task, List<String> allowed, String action) {
        String status = text(task.get("status"));
        if (allowed.contains(status)) {
            return;
        }
        if ("embedding".equals(status)) {
            throw VectorQaRouteException.fail("VECTOR_QA_TASK_BUSY", "任务正在向量化，不能" + action, 409);
        }
        String label = STATUS_LABELS.getOrDefault(status, status);
        throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                "任务状态为「" + label + "」，不能" + action, 409);
    }

    /** {@code loadRun(task, runId)}（{:775}）：子 ID 合法且不是 {@code ts-} 前缀才读文件。 */
    public JsonNode loadRun(ObjectNode task, String runId) {
        JsonNode run = jobs.loadRunFile(task.path("taskId").asText(), runId);
        if (run == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_NOT_FOUND", "运行记录不存在", 404);
        }
        return run;
    }

    /** {@code runParamsOf(task, body, type)}（{:758}）。 */
    public JsonNode runParamsOf(ObjectNode task, JsonNode body, String type) {
        JsonNode raw = JsonValues.truthy(body.get("params")) ? body.get("params") : body;
        VectorQaRunParams.Result result = VectorQaRunParams.normalizeRunParams(raw,
                VectorQaConfig.normalize(task.get("config")), type);
        if (!result.errors().isEmpty()) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST",
                    String.join("；", result.errors()));
        }
        JsonNode params = result.params().toJson();
        if (params.path("useEquivalence").asBoolean(false)
                && !(JsonValues.truthy(task.get("equivalence"))
                        && JsonValues.truthy(task.path("equivalence").get("groups")))) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST", "尚未上传等价 ID 清单");
        }
        return params;
    }

    /** {@code knownIdsOf(taskId)}（{:281}）。 */
    public Set<String> knownIdsOf(String taskId) {
        JsonNode extracted = store.readJsonSafe(VectorQaStore.textsFile(store.taskDir(taskId)));
        if (extracted == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                    "缺少文本抽取结果，请重新确认字段配置", 409);
        }
        Set<String> ids = new LinkedHashSet<>();
        JsonNode records = Objects.requireNonNull(extracted.get("ids"), "extracted.ids");
        for (JsonNode record : records) {
            ids.add(record.path("id").asText());
        }
        return ids;
    }

    /** {@code sourceSheetOf(task)}（{:288}）：意图节点按源表与当前意图设置<b>现算</b>。 */
    public VectorQaSheet sourceSheetOf(ObjectNode task) {
        byte[] source = readSource(store.taskDir(task.path("taskId").asText()));
        return VectorQaWorkbook.getSheet(parseTable(source, ".xlsx"),
                text(task.path("config").get("sheet")));
    }

    /**
     * {@code intentScopeOf(task, params)}（{:299}）：写进运行记录的意图快照（去掉两个内部键）。
     *
     * <p>⚠ {@code const { valueCounts, distinctValues, ...scope } = s} 只解构掉<b>两个</b>键，
     * {@code excludedIds} <b>留在</b> {@code scope} 里——worker 就是靠
     * {@code run.intent.excludedIds} 排除非意图节点的（{@code VectorQaWorker:292}）。
     * 剥掉它是 {@code publicIntent(s)}（{:293}）的事，两处口径<b>恰好相反</b>：
     * 任务摘要与接口只给计数，完整 ID 列表只记在运行记录中。
     */
    public ObjectNode intentScopeOf(ObjectNode task, JsonNode params) {
        if (!params.path("excludeNonIntent").asBoolean(false)) {
            return null;
        }
        String taskId = task.path("taskId").asText();
        JsonNode extractedNode = store.readJsonSafe(VectorQaStore.textsFile(store.taskDir(taskId)));
        if (extractedNode == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                    "缺少文本抽取结果，请重新确认字段配置", 409);
        }
        VectorQaTexts.Extracted extracted = VectorQaTexts.Extracted.fromJson(extractedNode);
        VectorQaConfig config = VectorQaConfig.normalize(task.get("config"));
        VectorQaConfig.IntentSummary summary = config.intentSummary(sourceSheetOf(task), extracted);
        if (summary == null) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST",
                    "意图标记列「" + text(task.path("config").get("intentColumn"))
                            + "」不在表头中，请检查意图设置或关闭「排除非意图节点」");
        }
        Set<String> excluded = new LinkedHashSet<>(summary.excludedIds());
        boolean any = false;
        for (VectorQaTexts.IdRecord record : extracted.ids()) {
            if (!record.texts().isEmpty() && !excluded.contains(record.id())) {
                any = true;
                break;
            }
        }
        if (!any) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST",
                    "排除非意图节点后没有可质检的 ID，请检查意图取值或关闭「排除非意图节点」");
        }
        ObjectNode scope = summary.toJson();
        scope.remove("valueCounts");
        scope.remove("distinctValues");
        return scope;
    }

    /** {@code equivalenceIntentOf(task, groups)}（{:334}）。 */
    public ObjectNode equivalenceIntentOf(ObjectNode task, List<List<String>> groups) {
        JsonNode columnNode = task.path("config").get("intentColumn");
        if (!JsonValues.truthy(columnNode)) {
            return null;
        }
        String taskId = task.path("taskId").asText();
        VectorQaConfig config = VectorQaConfig.normalize(task.get("config"));
        VectorQaConfig.IntentSummary summary =
                config.intentSummary(sourceSheetOf(task), VectorQaTexts.Extracted.fromJson(null));
        Set<String> excluded = new LinkedHashSet<>(summary == null ? List.of() : summary.excludedIds());
        Set<String> keep = new LinkedHashSet<>();
        for (String id : knownIdsOf(taskId)) {
            if (!excluded.contains(id)) {
                keep.add(id);
            }
        }
        ObjectNode out = Json.obj();
        out.put("column", columnNode.asText());
        ArrayNode values = out.putArray("values");
        JsonNode intentValues = task.path("config").get("intentValues");
        if (intentValues instanceof ArrayNode array) {
            array.forEach(values::add);
        }
        out.put("effectiveGroups", effectiveGroupsOf(groups, keep));
        return out;
    }

    /**
     * {@code withEquivalenceIntent(task)}（{:345}）：{@code task.equivalence.intent} 按意图设置缓存，
     * 缺失或不一致时重算并保存；重算抛错（409 之类）时<b>整个 catch 吞掉</b>、原样返回。
     */
    public ObjectNode withEquivalenceIntent(ObjectNode task) {
        JsonNode equivalence = task.get("equivalence");
        if (!JsonValues.truthy(equivalence) || !JsonValues.truthy(task.get("config"))) {
            return task;
        }
        JsonNode columnNode = task.path("config").get("intentColumn");
        String column = JsonValues.truthy(columnNode) ? JsonValues.jsString(columnNode) : "";
        JsonNode values = task.path("config").get("intentValues");
        ArrayNode valueArray = Json.arr();
        if (values instanceof ArrayNode array) {
            array.forEach(valueArray::add);
        }
        JsonNode cached = equivalence.get("intent");
        boolean hit;
        if (column.isEmpty()) {
            hit = !JsonValues.truthy(cached);
        } else {
            hit = JsonValues.truthy(cached)
                    && Objects.equals(text(cached.get("column")), column)
                    && Json.stringify(cached.get("values") == null
                            ? NullNode.getInstance() : cached.get("values"))
                            .equals(Json.stringify(valueArray));
        }
        if (hit) {
            return task;
        }
        ObjectNode intent;
        try {
            intent = equivalenceIntentOf(task, equivalenceGroupsOf(task.path("taskId").asText()));
        } catch (RuntimeException error) {
            return task;
        }
        ObjectNode updated = jobs.updateTask(task.path("taskId").asText(), current -> {
            JsonNode currentEquivalence = current.get("equivalence");
            if (!JsonValues.truthy(currentEquivalence) || !(currentEquivalence instanceof ObjectNode object)) {
                return;
            }
            if (intent != null) {
                object.set("intent", intent.deepCopy());
            } else {
                object.remove("intent");
            }
        });
        return updated == null ? task : updated;
    }

    /** {@code equivalenceGroupsOf(taskId)}（{:325}）。 */
    public List<List<String>> equivalenceGroupsOf(String taskId) {
        JsonNode equivalence = store.readJsonSafe(VectorQaStore.equivalenceFile(store.taskDir(taskId)));
        List<List<String>> groups = new ArrayList<>();
        JsonNode array = equivalence == null ? null : equivalence.get("groups");
        if (array instanceof ArrayNode nodes) {
            for (JsonNode group : nodes) {
                List<String> ids = new ArrayList<>();
                group.forEach(id -> ids.add(id.asText()));
                groups.add(ids);
            }
        }
        return groups;
    }

    /** {@code effectiveGroupsOf(groups, keep)}（{:330}）：组内至少 2 个参与本次运行的 ID。 */
    public static int effectiveGroupsOf(List<List<String>> groups, Set<String> keep) {
        int count = 0;
        for (List<String> group : groups) {
            int inside = 0;
            for (String id : group) {
                if (keep.contains(id)) {
                    inside++;
                }
            }
            if (inside >= 2) {
                count++;
            }
        }
        return count;
    }

    /** {@code equivalenceSnapshotOf(task, intent)}（{:355}）：运行记录里的那份（<b>去掉</b> intent 缓存）。 */
    public static ObjectNode equivalenceSnapshotOf(VectorQaStore store, ObjectNode task, JsonNode intent) {
        ObjectNode snapshot = task.get("equivalence") instanceof ObjectNode object
                ? object.deepCopy() : Json.obj();
        snapshot.remove("intent");
        if (JsonValues.truthy(intent)) {
            Set<String> excluded = new LinkedHashSet<>();
            JsonNode ids = intent.get("excludedIds");
            if (ids instanceof ArrayNode array) {
                array.forEach(id -> excluded.add(id.asText()));
            }
            Set<String> keep = new LinkedHashSet<>();
            JsonNode extracted = store.readJsonSafe(
                    VectorQaStore.textsFile(store.taskDir(task.path("taskId").asText())));
            if (extracted == null) {
                throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID",
                        "缺少文本抽取结果，请重新确认字段配置", 409);
            }
            JsonNode records = Objects.requireNonNull(extracted.get("ids"), "extracted.ids");
            for (JsonNode record : records) {
                String id = record.path("id").asText();
                if (!excluded.contains(id)) {
                    keep.add(id);
                }
            }
            List<List<String>> groups = new ArrayList<>();
            JsonNode file = store.readJsonSafe(
                    VectorQaStore.equivalenceFile(store.taskDir(task.path("taskId").asText())));
            JsonNode groupArray = file == null ? null : file.get("groups");
            if (groupArray instanceof ArrayNode array) {
                for (JsonNode group : array) {
                    List<String> ids2 = new ArrayList<>();
                    group.forEach(id -> ids2.add(id.asText()));
                    groups.add(ids2);
                }
            }
            snapshot.put("effectiveGroups", effectiveGroupsOf(groups, keep));
        }
        return snapshot;
    }

    // ══════════════════════ 明细（:786–:824）══════════════════════════

    /** {@code filtersOf(url)} 的产物。 */
    public record Filters(String q, List<String[]> eq) {
    }

    /** {@code detailOf} 的产物三面。 */
    public record Detail(List<VectorQaCsvExport.Column<Object>> columns, List<JsonNode> raw,
                         List<JsonNode> display) {
    }

    /** {@code filtersOf(url)}（{:776}）：{@code q} 一个 + {@code f.<字段>} 若干（<b>保序保重复</b>）。 */
    public static Filters filtersOf(VectorQaQuery query) {
        List<String[]> eq = new ArrayList<>();
        for (VectorQaQuery.Entry entry : query.entries()) {
            if (entry.key().startsWith("f.") && entry.key().length() > 2) {
                eq.add(new String[]{entry.key().substring(2), entry.value()});
            }
        }
        return new Filters(query.get("q"), eq);
    }

    /** {@code detailOf(task, run, check, {q, eq})}（{:786}）。 */
    public Detail detailOf(ObjectNode task, JsonNode run, String check, Filters filters) {
        if (!"done".equals(text(run.get("status")))) {
            throw VectorQaRouteException.fail("VECTOR_QA_STATUS_INVALID", "运行尚未完成", 409);
        }
        boolean evaluate = "evaluate".equals(text(run.get("type")));
        Map<String, List<VectorQaCsvExport.Column<?>>> all = VectorQaDetailRows.columnsOf(evaluate);
        if (check == null || check.isEmpty() || !all.containsKey(check)) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST",
                    "check 须为 " + String.join(" / ", all.keySet()) + " 之一");
        }
        List<VectorQaCsvExport.Column<Object>> columns = VectorQaDetailRows.columns(check);
        List<JsonNode> raw = store.readJsonl(VectorQaStore.runDetailFile(
                store.taskDir(task.path("taskId").asText()), run.path("runId").asText(), check));
        if (raw == null) {
            raw = new ArrayList<>();
        }
        List<ObjectNode> display = VectorQaDetailRows.display(check, raw);
        String keyword = JsonValues.jsTrim(filters.q() == null ? "" : filters.q()).toLowerCase();
        List<JsonNode> keptRaw = new ArrayList<>();
        List<JsonNode> keptDisplay = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            JsonNode row = raw.get(i);
            boolean fieldMatch = true;
            for (String[] pair : filters.eq()) {
                if (!row.isObject() || !row.has(pair[0])
                        || !JsonValues.jsString(row.get(pair[0])).equals(pair[1])) {
                    fieldMatch = false;
                    break;
                }
            }
            boolean keywordMatch = keyword.isEmpty();
            if (!keywordMatch) {
                for (VectorQaCsvExport.Column<Object> column : columns) {
                    JsonNode value = display.get(i).get(column.key());
                    String rendered = value == null || value.isNull() ? "" : JsonValues.jsString(value);
                    if (rendered.toLowerCase().contains(keyword)) {
                        keywordMatch = true;
                        break;
                    }
                }
            }
            if (fieldMatch && keywordMatch) {
                keptRaw.add(row);
                keptDisplay.add(display.get(i));
            }
        }
        return new Detail(columns, keptRaw, new ArrayList<>(keptDisplay));
    }

    // ══════════════════════ 摘要与列表项（:180–:236、:634）══════════════════════════

    /** {@code taskListItem(t)}（{:634}）：12 个键。 */
    public static ObjectNode taskListItem(JsonNode task) {
        ObjectNode out = Json.obj();
        setOrOmit(out, "taskId", task.get("taskId"));
        setOrOmit(out, "name", task.get("name"));
        setOrOmit(out, "fileName", task.get("fileName"));
        setOrOmit(out, "fileSize", task.get("fileSize"));
        setOrOmit(out, "status", task.get("status"));
        setOrOmit(out, "createdAt", task.get("createdAt"));
        setOrOmit(out, "expiresAt", task.get("expiresAt"));
        out.set("error", falsyToNull(task.get("error")));
        JsonNode preview = task.get("preview");
        if (JsonValues.truthy(preview)) {
            ObjectNode picked = Json.obj();
            setOrOmit(picked, "idCount", preview.get("idCount"));
            setOrOmit(picked, "textCount", preview.get("textCount"));
            setOrOmit(picked, "uniqueTexts", preview.get("uniqueTexts"));
            out.set("preview", picked);
        } else {
            out.putNull("preview");
        }
        JsonNode embedding = task.get("embedding");
        if (embedding != null && JsonValues.truthy(embedding.get("model"))) {
            ObjectNode picked = Json.obj();
            setOrOmit(picked, "provider", embedding.get("provider"));
            setOrOmit(picked, "model", embedding.get("model"));
            picked.set("actualDim", falsyToNull(embedding.get("actualDim")));
            out.set("embedding", picked);
        } else {
            out.putNull("embedding");
        }
        out.put("runs", arraySize(task.get("runs")));
        out.put("testsets", arraySize(task.get("testsets")));
        return out;
    }

    /** {@code publicIntent(s)}（{:293}）：剥掉 {@code excludedIds}。 */
    public static ObjectNode publicIntent(VectorQaConfig.IntentSummary summary) {
        if (summary == null) {
            return null;
        }
        ObjectNode node = summary.toJson();
        node.remove("excludedIds");
        return node;
    }

    /** {@code publicIntent(run.intent)} 的 JSON 版（{@code runSummaryOf} 用）。 */
    public static JsonNode publicIntent(JsonNode intent) {
        if (!JsonValues.truthy(intent)) {
            return NullNode.getInstance();
        }
        if (!(intent instanceof ObjectNode object)) {
            return intent;
        }
        ObjectNode copy = object.deepCopy();
        copy.remove("excludedIds");
        return copy;
    }

    /** {@code runSummaryOf(run)}（{:220}）：task.json 里的一条运行摘要（11 键）。 */
    public static ObjectNode runSummaryOf(JsonNode run) {
        ObjectNode out = Json.obj();
        setOrOmit(out, "runId", run.get("runId"));
        setOrOmit(out, "type", run.get("type"));
        out.set("testsetId", falsyToNull(run.get("testsetId")));
        setOrOmit(out, "status", run.get("status"));
        setOrOmit(out, "params", run.get("params"));
        setOrOmit(out, "createdAt", run.get("createdAt"));
        out.set("startedAt", falsyToNull(run.get("startedAt")));
        out.set("finishedAt", falsyToNull(run.get("finishedAt")));
        out.set("error", falsyToNull(run.get("error")));
        out.set("intent", publicIntent(run.get("intent")));
        out.set("headline", headlineOf(run));
        return out;
    }

    /** {@code headlineOf(run)}（{:196}）：三处「早于此项的运行没有」的兼容分支。 */
    public static JsonNode headlineOf(JsonNode run) {
        JsonNode summary = run.get("summary");
        if (!JsonValues.truthy(summary)) {
            return NullNode.getInstance();
        }
        if ("evaluate".equals(text(run.get("type")))) {
            ObjectNode out = Json.obj();
            setOrOmit(out, "rows", summary.get("rows"));
            setOrOmit(out, "positives", summary.get("positives"));
            setOrOmit(out, "negatives", summary.get("negatives"));
            setOrOmit(out, "accuracy", summary.get("accuracy"));
            setOrOmit(out, "topkRecall", summary.get("topkRecall"));
            setOrOmit(out, "indistinguishableRate", summary.get("indistinguishableRate"));
            return out;
        }
        ObjectNode out = Json.obj();
        JsonNode looColumns = summary.get("looColumns");
        if (JsonValues.truthy(looColumns)) {
            ArrayNode array = Json.arr();
            for (JsonNode column : looColumns) {
                ObjectNode entry = Json.obj();
                setOrOmit(entry, "column", column.get("column"));
                setOrOmit(entry, "accuracy", column.get("accuracy"));
                setOrOmit(entry, "topkRecall", column.get("topkRecall"));
                setOrOmit(entry, "indistinguishableRate", column.get("indistinguishableRate"));
                setOrOmit(entry, "wrong", column.get("wrong"));
                JsonNode idTiers = column.get("idTiers");
                if (JsonValues.truthy(idTiers)) {
                    setOrOmit(entry, "zeroIds", idTiers.get("zero"));
                }
                array.add(entry);
            }
            out.set("loo", array);
        } else {
            JsonNode loo = Objects.requireNonNull(summary.get("loo"), "summary.loo");
            setOrOmit(out, "accuracy", loo.get("accuracy"));
            setOrOmit(out, "topkRecall", loo.get("topkRecall"));
            setOrOmit(out, "indistinguishableRate", loo.get("indistinguishableRate"));
            setOrOmit(out, "wrong", loo.get("wrong"));
        }
        JsonNode duplicates = Objects.requireNonNull(summary.get("duplicates"), "summary.duplicates");
        setOrOmit(out, "duplicates", duplicates.get("texts"));
        JsonNode pairs = summary.get("pairs");
        if (JsonValues.truthy(pairs)) {
            setOrOmit(out, "pairsMust", pairs.get("must"));
            setOrOmit(out, "pairsSuggest", pairs.get("suggest"));
            setOrOmit(out, "pairsOptional", pairs.get("optional"));
            setOrOmit(out, "sharedTexts", pairs.get("sharedTexts"));
        }
        JsonNode outliers = Objects.requireNonNull(summary.get("outliers"), "summary.outliers");
        setOrOmit(out, "outliers", outliers.get("count"));
        JsonNode strong = outliers.get("strong");
        if (strong != null) {
            setOrOmit(out, "outliersStrong", strong);
        }
        return out;
    }

    // ══════════════════════ 请求体与响应头的小工具（:106–:135）══════════════════════════

    /** {@code decodeUpload} 的产物三面。 */
    public record Upload(String fileName, String ext, byte[] buffer) {
    }

    /** {@code decodeUpload(body, allowed)}（{:107}）：五条错误各有各的文案。 */
    public static Upload decodeUpload(JsonNode body, List<String> allowed) {
        JsonNode nameNode = body == null ? null : body.get("fileName");
        String raw = JsonValues.truthy(nameNode) ? JsonValues.jsString(nameNode) : "";
        String fileName = slice(basename(JsonValues.jsTrim(raw)), FILE_NAME_LIMIT);
        if (fileName.isEmpty()) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST", "缺少 fileName");
        }
        String ext = extname(fileName).toLowerCase();
        if (!allowed.contains(ext)) {
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED",
                    "只接受 " + String.join(" / ", allowed) + " 文件");
        }
        JsonNode base64Node = body.get("base64");
        if (base64Node == null || !base64Node.isTextual() || base64Node.textValue().isEmpty()) {
            throw VectorQaRouteException.fail("VECTOR_QA_BAD_REQUEST", "缺少 base64");
        }
        byte[] buffer = decodeBase64(base64Node.textValue());
        if (buffer.length == 0) {
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED", "文件为空");
        }
        return new Upload(fileName, ext, buffer);
    }

    /** {@code parseTable(buffer, ext)}（{:118}）：先按文件头拦非 zip，再交给解析器。 */
    public VectorQaWorkbook parseTable(byte[] buffer, String ext) {
        if (".xlsx".equals(ext) && !startsWithMagic(buffer)) {
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED", "不是有效的 xlsx 文件");
        }
        if (".csv".equals(ext)) {
            return VectorQaCsv.readCsv(buffer);
        }
        if (workbookReader == null) {
            throw NotPorted.capability("POST /api/vector-qa/tasks", "表格解析（WorkbookReader / Apache POI）");
        }
        try {
            return workbookReader.read(buffer);
        } catch (RuntimeException error) {
            throw VectorQaRouteException.fail("VECTOR_QA_PARSE_FAILED",
                    "文件解析失败：" + error.getMessage());
        }
    }

    /**
     * {@code intParam(value, dflt, lo, hi)}（{:129}）。
     *
     * <p>⚠ 越界<b>回落缺省</b>而不是钳到边界：{@code pageSize=999} 给的是 {@code 50}，不是 500。
     * {@code null} / {@code ''} 单独判（{@code Number(null) === 0} 会把缺省吃掉）。
     */
    public static int intParam(String value, int fallback, int low, int high) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        double number = JsonValues.jsNumber(com.fasterxml.jackson.databind.node.TextNode.valueOf(value));
        return JsonValues.isJsInteger(number) && number >= low && number <= high
                ? (int) number : fallback;
    }

    /** {@code contentDisposition(fileName)}（{:135}）：ASCII 段 + RFC 5987 段。 */
    public static String contentDisposition(String fileName) {
        String ascii = fileName.replaceAll("[^\\x20-\\x7e]", "_")
                .replace("\"", "_").replace("\\", "_");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''"
                + UriEncoding.encodeComponent(fileName);
    }

    /** POSIX 的 {@code path.basename}（尾斜杠先剥掉，全是斜杠时给空串）。 */
    static String basename(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        if (end == 0) {
            return "";
        }
        int start = value.lastIndexOf('/', end - 1);
        return value.substring(start + 1, end);
    }

    /** POSIX 的 {@code path.extname}（点在第 0 位或没有点 ⇒ 空串）。 */
    static String extname(String value) {
        int dot = value.lastIndexOf('.');
        return dot <= 0 ? "" : value.substring(dot);
    }

    /** {@code path.parse(fileName).name}：basename 去掉最后一个扩展名。 */
    static String nameWithoutExtension(String fileName) {
        String base = basename(fileName);
        int dot = base.lastIndexOf('.');
        return dot <= 0 ? base : base.substring(0, dot);
    }

    /** {@code String.prototype.slice(0, limit)}（按 UTF-16 码元，与 JS 同口径）。 */
    static String slice(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    // ══════════════════════ JS 语义的小工具 ══════════════════════

    /** {@code x || null}（假值一律折成 JSON {@code null}，键<b>仍在</b>）。 */
    static JsonNode falsyToNull(JsonNode value) {
        return JsonValues.truthy(value) ? value : NullNode.getInstance();
    }

    /** JS 的对象字面量赋值：{@code undefined} 会让键<b>消失</b>，{@code null} 不会。 */
    static void setOrOmit(ObjectNode target, String key, JsonNode value) {
        if (value == null) {
            return;
        }
        target.set(key, value);
    }

    /** {@code (Array.isArray(x) ? x : []).length}。 */
    static int arraySize(JsonNode value) {
        return value instanceof ArrayNode array ? array.size() : 0;
    }

    /** {@code body.dryRun === true}（<b>严格</b>相等，字符串 {@code "true"} 不算）。 */
    static boolean isTrue(JsonNode value) {
        return value != null && value.isBoolean() && value.booleanValue();
    }

    static String text(JsonNode value) {
        return value == null || value.isNull() ? null : value.asText();
    }

    private static ObjectNode detailsOf(String key, JsonNode value) {
        ObjectNode details = Json.obj();
        details.set(key, value);
        return details;
    }

    private static VectorQaConfig.Validation withWarnings(VectorQaConfig.Validation validation,
                                                          List<String> extra) {
        if (extra.isEmpty()) {
            return validation;
        }
        List<String> warnings = new ArrayList<>(validation.warnings());
        warnings.addAll(extra);
        return new VectorQaConfig.Validation(validation.ok(), validation.errors(), warnings);
    }

    private byte[] readSource(Path dir) {
        try {
            return Files.readAllBytes(VectorQaStore.sourceFile(dir));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static boolean startsWithMagic(byte[] buffer) {
        if (buffer.length < XLSX_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < XLSX_MAGIC.length; i++) {
            if (buffer[i] != XLSX_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * {@code Buffer.from(text, 'base64')} 的宽松解码：非字母表字符<b>跳过</b>、
     * url-safe 的 {@code -_} 与标准的 {@code +/} 都认、缺填充也不报错
     * （解码不出来就是空 buffer ⇒ 报「文件为空」）。
     */
    static byte[] decodeBase64(String text) {
        StringBuilder cleaned = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '-') {
                cleaned.append('+');
            } else if (current == '_') {
                cleaned.append('/');
            } else if (current == '=' || isBase64Char(current)) {
                cleaned.append(current);
            }
        }
        String normalized = cleaned.toString();
        int padding = (4 - normalized.length() % 4) % 4;
        normalized = normalized + "====".substring(0, padding);
        try {
            return Base64.getDecoder().decode(normalized);
        } catch (IllegalArgumentException error) {
            return new byte[0];
        }
    }

    private static boolean isBase64Char(char value) {
        return (value >= 'A' && value <= 'Z') || (value >= 'a' && value <= 'z')
                || (value >= '0' && value <= '9') || value == '+' || value == '/';
    }
}
