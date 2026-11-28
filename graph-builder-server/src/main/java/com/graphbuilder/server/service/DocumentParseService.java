package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.core.source.DocumentParse;
import com.graphbuilder.core.source.SourceExcel;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.triage.DocumentTriage;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractors;
import com.graphbuilder.server.spi.XlsxWriter;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.web.NotPorted;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 文档语料入口的三个端点：解析（{@code /parse-document}）、分诊（{@code /document-triage}）、
 * 源表导出（{@code /source-model/export}），对应 {@code routes/org-graph.js} 的同名分支。
 *
 * <p>三件事的共同点是「确定性逻辑在 core、外部能力在 SPI」：
 * <ul>
 *   <li>解析：清洗与响应体拼装在 {@link DocumentParse}，docx/pdf/xlsx 的字节解码走
 *       {@link DocumentTextExtractor}；</li>
 *   <li>分诊：画像/匹配/裁决在 {@link DocumentTriage}，相关性评估走 {@link LlmClient}
 *       且 <b>fail-open</b>；</li>
 *   <li>导出：列序与取值在 {@link SourceExcel}，字节序列化走 {@link XlsxWriter}。</li>
 * </ul>
 */
@Service
public class DocumentParseService {

    /** Node 的 {@code createLogger('org-graph')}：三个语料端点都挂在 org-graph 路由面上。 */
    private static final AppLogger LOG = AppLog.createLogger("org-graph");

    private static final List<String> BINARY_EXTENSIONS = List.of("docx", "pdf", "xlsx", "xls");

    private final AssetStore assetStore;
    private final LlmClient llmClient;
    private final DocumentTextExtractors extractors;
    private final XlsxWriter xlsxWriter;

    public DocumentParseService(AssetStore assetStore, LlmClient llmClient,
                                DocumentTextExtractors extractors, XlsxWriter xlsxWriter) {
        this.assetStore = assetStore;
        this.llmClient = llmClient;
        this.extractors = extractors;
        this.xlsxWriter = xlsxWriter;
    }

    // ── POST /parse-document ──

    /**
     * 解析上传的文档语料，对应 {@code parseDocumentToText}。
     *
     * <p>两条通道互斥且 {@code base64} 优先：前端把 txt/md/csv 直接读成文本走 {@code content}，
     * docx/pdf/xlsx 传 base64 走服务端解码。所以一个 {@code .txt} 同时带 base64 时得到的是
     * 400 {@code PARSE_UNSUPPORTED}（扩展名不在二进制白名单里），而不是「用 base64 覆盖文本」。
     *
     * <p>三个校验的顺序也是契约：先 {@code fileName}，再「base64 与 content 至少有一个」，
     * 最后才进解码——{@code {fileName:'e.xlsx', base64:'!'}} 这种「字符串为真值但解码得零字节」
     * 的输入要落到 {@code PARSE_EMPTY} 而不是 {@code PARSE_CONTENT_REQUIRED}。
     */
    public ObjectNode parseDocument(ObjectNode body) {
        JsonNode fileNameNode = body == null ? null : body.get("fileName");
        String fileName = JsonValues.truthy(fileNameNode) ? JsonValues.jsString(fileNameNode) : "";
        if (fileName.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.PARSE_NAME_REQUIRED, "缺少 fileName 字段", 400);
        }
        JsonNode base64Node = body.get("base64");
        boolean hasBase64 = JsonValues.truthy(base64Node);
        JsonNode contentNode = body.get("content");
        String rawContent = JsonValues.truthy(contentNode) ? JsonValues.jsString(contentNode) : "";
        if (!hasBase64 && rawContent.trim().isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.PARSE_CONTENT_REQUIRED, "缺少 base64 或 content 字段", 400);
        }

        String extension = DocumentParse.extensionOf(fileName);
        if (hasBase64) {
            return parseBinary(fileName, extension, JsonValues.jsString(base64Node));
        }
        // 文本通道清洗：Node 侧在路由里就把 body.content 覆写成清洗结果，再交给 parseDocumentToText
        String content = JsonValues.truthy(contentNode) ? DocumentParse.cleanTextContent(rawContent) : "";
        return DocumentParse.assemble(fileName, "text", content, null);
    }

    private ObjectNode parseBinary(String fileName, String extension, String base64) {
        byte[] content = decodeBase64(base64);
        if (content.length == 0) {
            throw new GraphBuilderException(ErrorCodes.PARSE_EMPTY, "base64 内容解码后为空", 400);
        }
        if (!BINARY_EXTENSIONS.contains(extension)) {
            throw new GraphBuilderException(ErrorCodes.PARSE_UNSUPPORTED,
                    "二进制解析仅支持 docx/pdf/xlsx，收到扩展名：" + (extension.isEmpty() ? "无" : extension), 400);
        }
        DocumentTextExtractor extractor = extractors.find(extension);
        if (extractor == null) {
            throw NotPorted.capability("POST /api/org-graph/parse-document（" + extension + " 二进制解析）",
                    "宿主未注册 " + DocumentTextExtractor.class.getSimpleName() + " 适配器（POI / PDFBox 缺席）");
        }
        DocumentTextExtractor.Extracted extracted = extractor.extract(content, extension);
        return DocumentParse.assemble(fileName, extracted.format(), extracted.text(), extracted.sheets());
    }

    /**
     * JS {@code Buffer.from(value, 'base64')} 的宽松解码。
     *
     * <p>{@link java.util.Base64} 的解码器遇到非法字符会抛异常，而 Node 是<b>静默跳过</b>：
     * {@code Buffer.from('!', 'base64')} 得到零长度缓冲。这条差异必须复刻，否则
     * 「字符串是真值但解码后为空」这个分支永远走不到，前端拿到的是 500 而不是 400。
     *
     * <p>实现按 6 位一组累积、每满 8 位吐一个字节，末尾不足 8 位的余量丢弃——
     * 与 Node 忽略填充符、忽略不完整末尾量子的行为一致。
     */
    static byte[] decodeBase64(String value) {
        if (value == null || value.isEmpty()) {
            return new byte[0];
        }
        byte[] out = new byte[value.length() * 3 / 4 + 1];
        int length = 0;
        int buffer = 0;
        int bits = 0;
        for (int index = 0; index < value.length(); index += 1) {
            int sextet = base64Value(value.charAt(index));
            if (sextet < 0) {
                continue;
            }
            buffer = (buffer << 6) | sextet;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[length++] = (byte) (buffer >>> bits);
            }
        }
        byte[] result = new byte[length];
        System.arraycopy(out, 0, result, 0, length);
        return result;
    }

    private static int base64Value(char character) {
        if (character >= 'A' && character <= 'Z') {
            return character - 'A';
        }
        if (character >= 'a' && character <= 'z') {
            return character - 'a' + 26;
        }
        if (character >= '0' && character <= '9') {
            return character - '0' + 52;
        }
        if (character == '+') {
            return 62;
        }
        if (character == '/') {
            return 63;
        }
        return -1;
    }

    // ── POST /document-triage ──

    /**
     * 文档体检，对应 {@code documentTriage}：确定性画像 + 模板结构匹配 + 相关性评估 → 分诊建议。
     *
     * <p>模板是<b>按需加载</b>的，这一点必须照抄 Node：{@code matchHeadersToTemplate} 只在
     * 「sheets 非空且某张表的 headers 是非空数组」时才 {@code loadTemplate}，
     * {@code assessCorpusRelevance} 只在画像没有必然 reject 时才加载。
     * 于是「模板缺失 + 文档过短」在 Node 侧是 200（一次模板都没读），Java 侧若提前加载就会变成 500。
     */
    public ObjectNode documentTriage(AssetDefinition asset, ObjectNode body) {
        JsonNode textNode = body == null ? null : body.get("text");
        String text = JsonValues.truthy(textNode) ? JsonValues.jsString(textNode) : "";
        if (text.trim().isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.TRIAGE_EMPTY, "缺少 text 字段（分诊内容为空）", 400);
        }
        AppLogger.Timer triageTimer = LOG.timer();
        JsonNode sheets = body.get("sheets");
        ObjectNode profile = DocumentTriage.buildProfile(text);
        boolean doomed = DocumentTriage.isDoomed(profile);
        JsonNode template = needsTemplate(sheets, doomed) ? assetStore.loadTemplate(asset) : null;
        ObjectNode relevance = doomed ? null : assessRelevance(profile.get("sample").asText(), template);
        ObjectNode result = DocumentTriage.triage(text, template, sheets, relevance);
        triageTimer.info("文档分诊完成", AppLog.fields()
                .put("asset", asset.assetId())
                .put("chars", JsonValues.jsNumber(profile.get("chars")))
                .put("garbledRatio", JsonValues.jsNumber(profile.get("garbledRatio")))
                .put("mode", JsonValues.asText(result.path("recommendation").get("mode")))
                .put("relevance", relevanceLabel(relevance, doomed))
                .put("blocks", result.path("plan").get("blocks"))
                .put("sheets", (long) (JsonValues.isArray(sheets) ? sheets.size() : 0))
                .build());
        return result;
    }

    /**
     * {@code relevance && (relevance.status || relevance.verdict) || (doomed ? 'skipped' : 'unknown')}。
     * 评估跑过但两个字段都空时同样落到后半段——JS 的 {@code ||} 就是这么短路的。
     */
    private static String relevanceLabel(JsonNode relevance, boolean doomed) {
        String fallback = doomed ? "skipped" : "unknown";
        if (!JsonValues.truthy(relevance)) {
            return fallback;
        }
        String status = JsonValues.jsString(relevance.get("status"));
        if (!status.isEmpty()) {
            return status;
        }
        String verdict = JsonValues.jsString(relevance.get("verdict"));
        return verdict.isEmpty() ? fallback : verdict;
    }

    /** Node 会真正 deref 模板的两个条件：有可用表头的 sheets，或者还没被判死刑（要走相关性评估）。 */
    private static boolean needsTemplate(JsonNode sheets, boolean doomed) {
        if (!doomed) {
            return true;
        }
        if (!JsonValues.isArray(sheets)) {
            return false;
        }
        for (JsonNode sheet : sheets) {
            JsonNode headers = JsonValues.isObject(sheet) ? sheet.get("headers") : null;
            if (JsonValues.isArray(headers) && headers.size() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 相关性评估：单次 LLM 调用，<b>fail-open</b>。
     *
     * <p>模型不可用 / 超时 / 回包解析不出对象，一律返回 {@code relevant:null} 并带上说明文案，
     * 由确定性画像规则兜底——绝不因为「问不到模型」就把用户的文档判成无关而拒绝抽取。
     */
    private ObjectNode assessRelevance(String sample, JsonNode template) {
        if (llmClient == null || llmClient.route() == null) {
            return DocumentTriage.relevanceUnavailable();
        }
        try {
            String reply = llmClient.chat(DocumentTriage.relevancePrompt(sample, template),
                    DocumentTriage.RELEVANCE_SYSTEM,
                    new LlmClient.Options(DocumentTriage.RELEVANCE_MAX_TOKENS, 0, 0));
            JsonNode parsed = DocumentTriage.parseLlmJson(reply);
            // Node: parseLLMJson(out) || {}——解析不出对象时用空对象归一（各字段 null / ''），
            // 与「调用失败」的 fail-open 文案是两条不同分支
            return DocumentTriage.normalizeRelevance(parsed == null || parsed.isNull() ? Json.obj() : parsed);
        } catch (RuntimeException error) {
            return DocumentTriage.relevanceUnavailable();
        }
    }

    // ── POST /source-model/export ──

    /**
     * 导出结果。响应头是契约的一半，所以文件名与作用域要原样带出（编码在控制器里做）。
     *
     * @param scope 实际生效的作用域标签；请求显式带了 {@code model} 时用请求里的 {@code scope} 原值
     * @param digest 源模型摘要；表头为空时是空串（Node 侧同一个三元判定）
     */
    public record ExportResult(byte[] content, String fileName, String scope, String digest) {
    }

    /**
     * 导出源表为 xlsx，对应 {@code POST /source-model/export}。
     *
     * <p>响应是<b>裸二进制</b>，不套 {@code {success,data}} 壳——前端直接把它当文件流下载。
     *
     * <p>模型来源三选一：请求显式带 {@code model}（前端刚编辑完、还没落盘）→ 按 {@code scope}
     * 读草稿或版本快照 → 都没有时按草稿图谱反推（{@code graph-backfill}，不落盘）。
     * 模板不可用时<b>不报错</b>，退回默认扩展列（空表），因为导出的首要目标是还原业务列。
     */
    public ExportResult exportSourceModel(AssetDefinition asset, ObjectNode body) {
        JsonNode scopeNode = body == null ? null : body.get("scope");
        String scope = JsonValues.truthy(scopeNode) ? JsonValues.jsString(scopeNode) : "draft";
        ObjectNode model;
        String scopeLabel;
        if (body != null && JsonValues.truthy(body.get("model"))) {
            model = SourceModel.normalize(body.get("model"));
            scopeLabel = scope;
        } else {
            JsonNode versionNode = body == null ? null : body.get("version");
            String version = JsonValues.truthy(versionNode) ? JsonValues.jsString(versionNode) : "";
            AssetStore.SourceModelScope resolved = assetStore.resolveSourceModelScope(asset, scope, version);
            model = resolved.model();
            scopeLabel = resolved.scope();
        }
        if (model == null) {
            throw new GraphBuilderException(ErrorCodes.SOURCE_MODEL_NOT_FOUND, "该资产尚无源模型，请先导入源表", 404);
        }
        JsonNode template = null;
        try {
            template = assetStore.loadTemplate(asset);
        } catch (RuntimeException error) {
            // 模板不可用时用默认扩展列（空表），导出的首要目标是原样还原业务列
        }

        JsonNode fileNameNode = body == null ? null : body.get("fileName");
        ObjectNode options = Json.obj();
        if (template != null) {
            options.set("template", template);
        }
        options.put("fileName", JsonValues.truthy(fileNameNode)
                ? JsonValues.jsString(fileNameNode)
                : asset.assetId() + "-source.xlsx");
        JsonNode sheetNameNode = body == null ? null : body.get("sheetName");
        if (JsonValues.truthy(sheetNameNode)) {
            options.set("sheetName", sheetNameNode);
        }
        options.put("assetId", asset.assetId());

        SourceExcel.ExportPlan plan = SourceExcel.exportSourceModel(model, options);
        byte[] content = xlsxWriter.write(plan.aoa(), plan.sheetName());
        String digest = plan.headers().isEmpty() ? "" : JsonValues.asText(model.get("canonicalDigest"));
        return new ExportResult(content, plan.fileName(), scopeLabel, digest);
    }
}
