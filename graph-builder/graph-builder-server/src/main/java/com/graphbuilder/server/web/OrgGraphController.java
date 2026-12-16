package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.text.UriEncoding;
import com.graphbuilder.server.service.AssetContentService;
import com.graphbuilder.server.service.DeployService;
import com.graphbuilder.server.service.DocumentParseService;
import com.graphbuilder.server.service.ExtractService;
import com.graphbuilder.server.service.GraphToolsService;
import com.graphbuilder.server.service.OrgGraphService;
import com.graphbuilder.server.service.QualityPipelineService;
import com.graphbuilder.server.spi.XlsxWriter;
import com.graphbuilder.server.store.AssetDefinition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 图谱资产管理端点 {@code /api/org-graph/*}。
 *
 * <p>URL、查询参数、请求体字段与响应形状全部对齐 Node 侧（docs/api.md）：
 * 除 {@code /healthz} 外统一包 {@code {success,data}}。移植期间未落地的端点
 * 返回 501 {@code ORG_GRAPH_NOT_PORTED}，便于网关按路径灰度分流。
 */
@RestController
@RequestMapping("/api/org-graph")
public class OrgGraphController {

    private final OrgGraphService orgGraph;
    private final QualityPipelineService quality;
    private final AssetContentService assetContent;
    private final DocumentParseService documents;
    private final DeployService deploy;
    private final GraphToolsService graphTools;
    private final ExtractService extract;

    public OrgGraphController(OrgGraphService orgGraph, QualityPipelineService quality,
                              AssetContentService assetContent, DocumentParseService documents,
                              DeployService deploy, GraphToolsService graphTools,
                              ExtractService extract) {
        this.orgGraph = orgGraph;
        this.quality = quality;
        this.assetContent = assetContent;
        this.documents = documents;
        this.deploy = deploy;
        this.graphTools = graphTools;
        this.extract = extract;
    }

    // ── 资产与模板 ──

    @GetMapping("/assets")
    public ObjectNode listAssets() {
        return Api.ok(orgGraph.listAssets());
    }

    @PostMapping("/assets")
    public ObjectNode registerAsset(@RequestBody ObjectNode body) {
        AssetDefinition asset = orgGraph.registerAsset(body);
        ObjectNode data = Json.obj();
        data.put("assetId", asset.assetId());
        data.put("name", asset.name());
        data.put("created", true);
        return Api.ok(data);
    }

    @GetMapping("/templates")
    public ObjectNode listTemplates() {
        return Api.ok(orgGraph.listTemplateLibrary());
    }

    @GetMapping("/template")
    public ObjectNode template(@RequestParam(name = "asset", required = false) String asset) {
        return Api.ok(orgGraph.assetStore().loadTemplate(orgGraph.resolve(asset)));
    }

    @GetMapping("/status")
    public ObjectNode status(@RequestParam(name = "asset", required = false) String asset) {
        return Api.ok(orgGraph.status(asset));
    }

    @GetMapping("/load")
    public ObjectNode load(@RequestParam(name = "asset", required = false) String asset,
                           @RequestParam(name = "version", required = false) String version) {
        return Api.ok(orgGraph.load(asset, version));
    }

    // ── 草稿 ──

    @PostMapping("/save")
    public ObjectNode save(@RequestBody ObjectNode body,
                           @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(orgGraph.save(asset, body));
    }

    @GetMapping("/draft-history")
    public ObjectNode draftHistory(@RequestParam(name = "asset", required = false) String asset) {
        return Api.ok(orgGraph.draftHistory(asset));
    }

    @PostMapping("/draft-restore")
    public ObjectNode restoreDraft(@RequestBody ObjectNode body,
                                   @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(orgGraph.restoreDraft(asset, JsonValues.trimmedField(body, "file")));
    }

    // ── 校验与发布门禁 ──

    @PostMapping("/validate")
    public ObjectNode validate(@RequestBody ObjectNode body,
                               @RequestParam(name = "asset", required = false) String queryAsset) {
        JsonNode document = requireDocument(body);
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(orgGraph.validate(asset, document));
    }

    @PostMapping("/review-state")
    public ObjectNode reviewState(@RequestBody ObjectNode body,
                                  @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(orgGraph.reviewState(asset, body));
    }

    @PostMapping("/release-gate")
    public ObjectNode releaseGate(@RequestBody ObjectNode body,
                                  @RequestParam(name = "asset", required = false) String queryAsset) {
        JsonNode document = requireDocument(body);
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.buildReleaseGate(orgGraph.resolve(asset), document));
    }

    @PostMapping("/publish")
    public ObjectNode publish(@RequestBody ObjectNode body,
                              @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(orgGraph.publish(asset, body));
    }

    // ── 资产维度：/assets/{assetId}/... ──

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/latest")
    public ObjectNode latest(@PathVariable("assetId") String assetId) {
        return Api.ok(orgGraph.latestPublished(assetId));
    }

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/audit")
    public ObjectNode auditLog(@PathVariable("assetId") String assetId) {
        return Api.ok(orgGraph.auditLog(assetId));
    }

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/publish-requests")
    public ObjectNode publishRequests(@PathVariable("assetId") String assetId) {
        return Api.ok(orgGraph.listPublishRequests(assetId));
    }

    @PostMapping("/assets/{assetId:[a-z0-9-]+}/publish-requests")
    public ObjectNode submitPublishRequest(@PathVariable("assetId") String assetId,
                                           @RequestBody(required = false) ObjectNode body) {
        String note = body == null ? "" : JsonValues.trimmedField(body, "note");
        return Api.ok(orgGraph.submitPublishRequest(assetId, note));
    }

    @PostMapping("/assets/{assetId:[a-z0-9-]+}/publish-requests/{requestId:[a-z0-9-]+}/approve")
    public ObjectNode approvePublishRequest(@PathVariable("assetId") String assetId,
                                            @PathVariable("requestId") String requestId) {
        return Api.ok(orgGraph.decidePublishRequest(assetId, requestId, true));
    }

    @PostMapping("/assets/{assetId:[a-z0-9-]+}/publish-requests/{requestId:[a-z0-9-]+}/reject")
    public ObjectNode rejectPublishRequest(@PathVariable("assetId") String assetId,
                                           @PathVariable("requestId") String requestId) {
        return Api.ok(orgGraph.decidePublishRequest(assetId, requestId, false));
    }

    @PostMapping("/assets/{assetId:[a-z0-9-]+}/versions/{version:[a-z0-9-]+}/to-draft")
    public ObjectNode versionToDraft(@PathVariable("assetId") String assetId,
                                     @PathVariable("version") String version) {
        return Api.ok(orgGraph.rollbackVersionToDraft(assetId, version));
    }

    // Node 的 parseBody 对空请求体返回 {}，故三个写端点的 body 都是可选的
    @PatchMapping("/assets/{assetId:[a-z0-9-]+}")
    public ObjectNode updateAsset(@PathVariable("assetId") String assetId,
                                  @RequestBody(required = false) ObjectNode body) {
        return Api.ok(orgGraph.updateAsset(assetId, body));
    }

    @DeleteMapping("/assets/{assetId:[a-z0-9-]+}")
    public ObjectNode deleteAsset(@PathVariable("assetId") String assetId) {
        return Api.ok(orgGraph.deleteAsset(assetId));
    }

    @PutMapping("/assets/{assetId:[a-z0-9-]+}/active")
    public ObjectNode setActiveVersion(@PathVariable("assetId") String assetId,
                                       @RequestBody(required = false) ObjectNode body) {
        return Api.ok(orgGraph.setActiveVersion(assetId, body));
    }

    @DeleteMapping("/assets/{assetId:[a-z0-9-]+}/draft")
    public ObjectNode discardDraft(@PathVariable("assetId") String assetId) {
        return Api.ok(orgGraph.discardDraft(assetId));
    }

    @DeleteMapping("/assets/{assetId:[a-z0-9-]+}/versions/{version:[a-z0-9-]+}")
    public ObjectNode deleteVersion(@PathVariable("assetId") String assetId,
                                    @PathVariable("version") String version) {
        return Api.ok(orgGraph.deleteVersion(assetId, version));
    }

    // ── 内容浏览：已发布版本的检索 / 单实体详情 / 版本对比 ──

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/content")
    public ObjectNode content(@PathVariable("assetId") String assetId,
                              @RequestParam(name = "version", required = false) String version,
                              @RequestParam(name = "q", required = false) String q,
                              @RequestParam(name = "type", required = false) String type,
                              @RequestParam(name = "limit", required = false) String limit,
                              @RequestParam(name = "offset", required = false) String offset) {
        return Api.ok(assetContent.content(assetId, version, q, type, limit, offset));
    }

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/entities/{nodeId}")
    public ObjectNode entity(@PathVariable("assetId") String assetId,
                             @PathVariable("nodeId") String nodeId,
                             @RequestParam(name = "version", required = false) String version) {
        return Api.ok(assetContent.entity(assetId, nodeId, version));
    }

    @GetMapping("/assets/{assetId:[a-z0-9-]+}/diff")
    public ObjectNode diff(@PathVariable("assetId") String assetId,
                           @RequestParam(name = "from", required = false) String from,
                           @RequestParam(name = "to", required = false) String to) {
        return Api.ok(assetContent.diff(assetId, from, to));
    }

    // ── 质量流水线 ──

    @PostMapping("/quality/scan")
    public ObjectNode qualityScan(@RequestBody ObjectNode body,
                                  @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.scanEndpoint(orgGraph.resolve(asset), body));
    }

    @GetMapping("/quality/ignores")
    public ObjectNode listIgnores(@RequestParam(name = "asset", required = false) String asset) {
        return Api.ok(quality.listIgnores(orgGraph.resolve(asset)));
    }

    @PostMapping("/quality/ignores")
    public ObjectNode updateIgnores(@RequestBody ObjectNode body,
                                    @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.updateIgnores(orgGraph.resolve(asset), body));
    }

    @PostMapping("/enhance/proposals")
    public ObjectNode enhanceProposals(@RequestBody ObjectNode body,
                                       @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.enhanceEndpoint(orgGraph.resolve(asset), body));
    }

    @GetMapping("/enhance/proposals/task")
    public ObjectNode enhanceTask(@RequestParam(name = "taskId", required = false) String taskId) {
        return Api.ok(quality.enhanceTask(taskId));
    }

    // ── 审核工作台 ──

    @GetMapping("/reviews")
    public ObjectNode reviews(@RequestParam(name = "asset", required = false) String asset) {
        return Api.ok(quality.listReviews(orgGraph.resolve(asset)));
    }

    @GetMapping("/review-session")
    public ObjectNode reviewSession(@RequestParam(name = "asset", required = false) String asset,
                                    @RequestParam(name = "reviewId", required = false) String reviewId) {
        return Api.ok(quality.reviewSession(orgGraph.resolve(asset), reviewId));
    }

    @PostMapping("/reviews/decide")
    public ObjectNode decide(@RequestBody ObjectNode body,
                             @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.reviewDecide(orgGraph.resolve(asset), body));
    }

    @PostMapping("/reviews/apply")
    public ObjectNode apply(@RequestBody ObjectNode body,
                            @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(quality.applyEndpoint(orgGraph.resolve(asset), body));
    }

    // ── 建图输入（AI 链路）──

    /**
     * 分块抽取（AI 建图链路的主入口）。
     *
     * <p>三条通道的<b>先后次序就是契约</b>：ID 直连（{@code mode:'id-tree'}）→ 路径前缀降级
     * （{@code mode:'path-tree'}）→ LLM 分块抽取。前两条<b>零 LLM</b>，于是「未配置模型」
     * 只在第三条通道才 503；两条零模型通道的 {@code data} 键序也与 LLM 通道不同
     * （多 {@code document} / {@code mode} / {@code sourceModel} / {@code validation} 四键）。
     *
     * <p>请求体上限是 <b>64MB</b> 而不是 1MB：{@code /extract} 在 Node 的
     * {@code LARGE_BODY_PATHS} 白名单里（整份文档原文直接进 body）。
     */
    @PostMapping("/extract")
    public ObjectNode extract(@RequestBody ObjectNode body,
                              @RequestParam(name = "asset", required = false) String queryAsset) {
        return Api.ok(extract.extract(body, queryAsset));
    }

    /**
     * 抽取进度轮询（内存态，进程重启即失）。
     *
     * <p>参数名是 {@code jobId}（早期桩里写成 {@code job} 是笔误，已按 Node 的
     * {@code url.searchParams.get('jobId')} 口径改正）。缺参数与空参数都折成 {@code ""}，
     * 随后按「查不到记录」返回 <b>404</b> {@code ORG_GRAPH_PROGRESS_NOT_FOUND}——
     * 不是 400「参数缺失」，与 {@code /deploy-progress} 的入参校验口径<b>不同</b>。
     */
    @GetMapping("/extract-progress")
    public ObjectNode extractProgress(@RequestParam(name = "jobId", required = false) String jobId) {
        return Api.ok(extract.progress(jobId));
    }

    @PostMapping("/parse-document")
    public ObjectNode parseDocument(@RequestBody ObjectNode body) {
        return Api.ok(documents.parseDocument(body));
    }

    @PostMapping("/document-triage")
    public ObjectNode documentTriage(@RequestBody ObjectNode body,
                                     @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(documents.documentTriage(orgGraph.resolve(asset), body));
    }

    /**
     * 原文取证补缺口。查询参数 {@code asset} 只在请求体没带时生效（Node 的
     * {@code body.asset || queryAsset}），与其余 {@code /api/org-graph/*} 端点同口径。
     *
     * <p>没有缺口时<b>压根不调模型</b>，直接回原文档；模型未配置则是 503——顺序在缺口计算之前，
     * 于是「无缺口 + 无模型」仍然 503。
     */
    @PostMapping("/fill-gaps")
    public ObjectNode fillGaps(@RequestBody ObjectNode body,
                               @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(graphTools.fillGaps(body, asset));
    }

    /**
     * 确定性实体消解（零模型调用）。与 {@code /fill-gaps} 的两处差别都是契约：
     * document 缺失的文案多一个「（图文档）」后缀，且模板缺失/损坏被<b>吞掉</b>而不是 500。
     */
    @PostMapping("/resolve-entities")
    public ObjectNode resolveEntities(@RequestBody ObjectNode body,
                                      @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        return Api.ok(graphTools.resolveEntities(body, asset));
    }

    /**
     * 源表导出：响应是<b>裸二进制</b>，不套 {@code {success,data}} 壳。
     *
     * <p>三个自定义响应头都是契约的一部分：{@code Content-Disposition} 走 RFC 5987 的
     * {@code filename*=UTF-8''} 形式（中文文件名必须百分号编码），{@code X-Source-Scope} 报
     * 实际生效的作用域（请求说 {@code version} 但落到 active 版本时，报的是版本名），
     * {@code X-Source-Digest} 让前端能校验「下载的是不是我刚看到的那份源表」。
     */
    @PostMapping("/source-model/export")
    public ResponseEntity<byte[]> exportSourceModel(@RequestBody ObjectNode body,
                                                    @RequestParam(name = "asset", required = false) String queryAsset) {
        String asset = firstNonEmpty(JsonValues.trimmedField(body, "asset"), queryAsset);
        DocumentParseService.ExportResult result = documents.exportSourceModel(orgGraph.resolve(asset), body);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, XlsxWriter.CONTENT_TYPE);
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename*=UTF-8''" + UriEncoding.encodeComponent(result.fileName()));
        headers.setContentLength(result.content().length);
        headers.set("X-Source-Scope", UriEncoding.encodeComponent(result.scope()));
        headers.set("X-Source-Digest", UriEncoding.encodeComponent(result.digest()));
        return new ResponseEntity<>(result.content(), headers, HttpStatus.OK);
    }

    // ── 部署 ──

    /**
     * 部署目标清单（前端动态渲染；只返回 id/label/backend/vector/available，不含密钥）。
     *
     * <p>与 Node 一致：本端点<b>不校验 asset、不碰图库</b>，纯配置投影，因此永远 200。
     */
    @GetMapping("/deploy-targets")
    public ObjectNode deployTargets() {
        return Api.ok(deploy.deployTargetsInfo());
    }

    /**
     * 增量预演：只算差异，不写库。前端据此展示「本次会写多少、能省多少」，供人决定用哪种模式。
     *
     * <p>三个查询参数都是可选的：{@code version} 留空回落到 {@code manifest.active_version}，
     * {@code targets} 留空回落到 {@code remote,hg-remote}（逗号分隔，逐项 trim 后丢弃空项）。
     * 与 {@code /deploy-graph} 不同的是<b>预演不校验目标是否可用</b>——未知目标 id 会照常出现在
     * 结果里，只是基线为 {@code null}（Node 侧同一行为）。
     */
    @GetMapping("/deploy-preview")
    public ObjectNode deployPreview(@RequestParam(name = "asset", required = false) String asset,
                                    @RequestParam(name = "version", required = false) String version,
                                    @RequestParam(name = "targets", required = false) String targets) {
        return Api.ok(deploy.deployPreview(asset, version, targets, asset));
    }

    /**
     * 一键同步部署到远程图数据库（发布版本 → 树结构 + 场景向量一体导入）。
     *
     * <p><b>异步执行</b>：立即返回 {@code {status:'started', deployId, ...}}，前端拿 {@code deployId}
     * 轮询 {@code /deploy-progress}。Neo4j 连接读 {@code NEO4J_DEPLOY_URL} / {@code NEO4J_SSH_*}；
     * 未配直连 URL 时自动建进程内 SSH 隧道（隧道失败 502，不静默降级）。
     */
    @PostMapping("/deploy-graph")
    public ObjectNode deployGraph(@RequestBody ObjectNode body,
                                  @RequestParam(name = "asset", required = false) String queryAsset) {
        return Api.ok(deploy.deployGraph(body, queryAsset));
    }

    /**
     * 部署进度查询（内存态，进程重启即失）。
     *
     * <p>参数名是 {@code asset} + {@code deployId}（早期桩里写成 {@code job} 是笔误，已按 Node
     * 的 {@code url.searchParams} 口径改正）。
     */
    @GetMapping("/deploy-progress")
    public ObjectNode deployProgress(@RequestParam(name = "asset", required = false) String asset,
                                     @RequestParam(name = "deployId", required = false) String deployId) {
        return Api.ok(deploy.deployProgress(asset, deployId));
    }

    // ── 兜底 ──

    /**
     * 未匹配到任何 {@code /api/org-graph/*} 子路径时返回 404，
     * 对应 Node 侧 {@code fail('ORG_GRAPH_ROUTE_NOT_FOUND', ...)}。
     */
    @RequestMapping("/**")
    public ObjectNode notFound() {
        throw new GraphBuilderException(ErrorCodes.ROUTE_NOT_FOUND, "组织图谱路由不存在", 404);
    }

    private static JsonNode requireDocument(ObjectNode body) {
        JsonNode document = body.get("document");
        if (!JsonValues.isObject(document)) {
            throw new GraphBuilderException(ErrorCodes.DOCUMENT_REQUIRED, "缺少 document 字段", 400);
        }
        return document;
    }

    private static String firstNonEmpty(String first, String second) {
        return first != null && !first.isEmpty() ? first : second;
    }
}
