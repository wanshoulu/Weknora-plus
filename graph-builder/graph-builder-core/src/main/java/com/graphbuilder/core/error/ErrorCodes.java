package com.graphbuilder.core.error;

/**
 * 错误码常量表，与 docs/api.md「主要错误码」一一对应。
 * 前端按 code 分支处理，重命名即破坏契约。
 */
public final class ErrorCodes {

    public static final String ROUTE_NOT_FOUND = "ORG_GRAPH_ROUTE_NOT_FOUND";
    public static final String ASSET_REQUIRED = "ORG_GRAPH_ASSET_REQUIRED";
    public static final String ASSET_NOT_FOUND = "ORG_GRAPH_ASSET_NOT_FOUND";
    public static final String ASSET_ID_INVALID = "ORG_GRAPH_ASSET_ID_INVALID";
    public static final String ASSET_EXISTS = "ORG_GRAPH_ASSET_EXISTS";
    public static final String ASSET_NAME_EMPTY = "ORG_GRAPH_ASSET_NAME_EMPTY";
    public static final String NOT_FOUND = "ORG_GRAPH_NOT_FOUND";
    public static final String DOCUMENT_REQUIRED = "ORG_GRAPH_DOCUMENT_REQUIRED";
    public static final String DRAFT_INVALID = "ORG_GRAPH_DRAFT_INVALID";
    public static final String DRAFT_MISSING = "ORG_GRAPH_DRAFT_MISSING";
    public static final String DRAFT_SHRINK_GUARD = "ORG_GRAPH_DRAFT_SHRINK_GUARD";
    public static final String DRAFT_HISTORY_INVALID = "ORG_GRAPH_DRAFT_HISTORY_INVALID";
    public static final String DRAFT_HISTORY_NOT_FOUND = "ORG_GRAPH_DRAFT_HISTORY_NOT_FOUND";
    public static final String VERSION_READONLY = "ORG_GRAPH_VERSION_READONLY";
    public static final String VERSION_INVALID = "ORG_GRAPH_VERSION_INVALID";
    public static final String VERSION_NOT_FOUND = "ORG_GRAPH_VERSION_NOT_FOUND";
    public static final String VERSION_FILE_MISSING = "ORG_GRAPH_VERSION_FILE_MISSING";
    public static final String NO_PUBLISHED_VERSION = "ORG_GRAPH_NO_PUBLISHED_VERSION";
    public static final String APPROVAL_DISABLED = "ORG_GRAPH_APPROVAL_DISABLED";
    public static final String DOCUMENT_INVALID = "ORG_GRAPH_DOCUMENT_INVALID";
    public static final String VERSION_ALREADY_ACTIVE = "ORG_GRAPH_VERSION_ALREADY_ACTIVE";
    public static final String VERSION_ACTIVE = "ORG_GRAPH_VERSION_ACTIVE";
    public static final String PUBLISH_REQUEST_NOT_FOUND = "ORG_GRAPH_PUBLISH_REQUEST_NOT_FOUND";
    public static final String PUBLISH_REQUEST_CLOSED = "ORG_GRAPH_PUBLISH_REQUEST_CLOSED";
    public static final String ENTITY_NOT_FOUND = "ORG_GRAPH_ENTITY_NOT_FOUND";
    public static final String DIFF_PARAMS = "ORG_GRAPH_DIFF_PARAMS";
    public static final String MANIFEST_UNREADABLE = "ORG_GRAPH_MANIFEST_UNREADABLE";
    public static final String MANIFEST_CORRUPT = "ORG_GRAPH_MANIFEST_CORRUPT";
    public static final String TEMPLATE_REQUIRED = "ORG_GRAPH_TEMPLATE_REQUIRED";
    public static final String TEMPLATE_NOT_FOUND = "ORG_GRAPH_TEMPLATE_NOT_FOUND";
    public static final String TEMPLATE_INVALID = "ORG_GRAPH_TEMPLATE_INVALID";
    public static final String TEMPLATE_MISSING = "ORG_GRAPH_TEMPLATE_MISSING";
    public static final String VALIDATION_FAILED = "ORG_GRAPH_VALIDATION_FAILED";
    public static final String QUALITY_NO_DATA = "ORG_GRAPH_QUALITY_NO_DATA";
    public static final String QUALITY_DRAFT_ONLY = "ORG_GRAPH_QUALITY_DRAFT_ONLY";
    public static final String SOURCE_MODEL_NOT_FOUND = "ORG_GRAPH_SOURCE_MODEL_NOT_FOUND";
    public static final String PARSE_NAME_REQUIRED = "ORG_GRAPH_PARSE_NAME_REQUIRED";
    public static final String PARSE_CONTENT_REQUIRED = "ORG_GRAPH_PARSE_CONTENT_REQUIRED";
    public static final String PARSE_EMPTY = "ORG_GRAPH_PARSE_EMPTY";
    public static final String PARSE_UNSUPPORTED = "ORG_GRAPH_PARSE_UNSUPPORTED";
    public static final String PARSE_NO_TEXT = "ORG_GRAPH_PARSE_NO_TEXT";
    public static final String TRIAGE_EMPTY = "ORG_GRAPH_TRIAGE_EMPTY";
    /** Node 侧 {@code knowledge-builder-data-import.fail} 的码，无 {@code ORG_GRAPH_} 前缀。 */
    public static final String DATA_PARSE_INVALID = "DATA_PARSE_INVALID";
    public static final String LLM_UNAVAILABLE = "ORG_GRAPH_LLM_UNAVAILABLE";
    public static final String REVIEW_ID_REQUIRED = "ORG_GRAPH_REVIEW_ID_REQUIRED";
    public static final String REVIEW_NOT_FOUND = "ORG_GRAPH_REVIEW_NOT_FOUND";
    public static final String TASK_ID_REQUIRED = "ORG_GRAPH_TASK_ID_REQUIRED";
    /** 抽取进度轮询：jobId 不存在，或已超过 30 分钟 TTL 被顺手删掉（404）。 */
    public static final String PROGRESS_NOT_FOUND = "ORG_GRAPH_PROGRESS_NOT_FOUND";
    /** {@code POST /extract}：{@code content} 缺失或 trim 后为空（400）。 */
    public static final String EXTRACT_CONTENT_REQUIRED = "ORG_GRAPH_EXTRACT_CONTENT_REQUIRED";
    /**
     * {@code POST /extract}：所有分块都拿不到结果（502，不是 200 空结果）。
     * Node 侧的注释写得很直白——旧行为是静默返回空结果，用户以为抽取成功其实丢了全部块。
     */
    public static final String EXTRACT_ALL_FAILED = "ORG_GRAPH_EXTRACT_ALL_FAILED";
    public static final String TASK_NOT_FOUND = "ORG_GRAPH_TASK_NOT_FOUND";
    public static final String REQUEST_TOO_LARGE = "REQUEST_TOO_LARGE";
    public static final String REQUEST_JSON_INVALID = "REQUEST_JSON_INVALID";
    public static final String MISSING_KEY = "MISSING_KEY";
    public static final String DEPLOY_MODE_INVALID = "ORG_GRAPH_DEPLOY_MODE_INVALID";
    public static final String DEPLOY_TARGETS_REQUIRED = "ORG_GRAPH_DEPLOY_TARGETS_REQUIRED";
    public static final String DEPLOY_NO_TARGET = "ORG_GRAPH_DEPLOY_NO_TARGET";
    public static final String DEPLOY_TUNNEL_FAILED = "ORG_GRAPH_DEPLOY_TUNNEL_FAILED";
    public static final String DEPLOY_HUGEGRAPH_TUNNEL_FAILED = "ORG_GRAPH_DEPLOY_HUGEGRAPH_TUNNEL_FAILED";
    public static final String DEPLOY_MILVUS_TUNNEL_FAILED = "ORG_GRAPH_DEPLOY_MILVUS_TUNNEL_FAILED";
    /**
     * {@code POST /deploy-graph}：增量模式下有目标读不到服务器基线（409）。
     *
     * <p>此前是静默降级成全量——全量会<b>清空整图重写</b>，与用户显式选择的「增量」相悖。
     * 现在直接失败，让调用方先修连接或显式改选全量。
     */
    public static final String DEPLOY_BASELINE_UNAVAILABLE = "ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE";

    private ErrorCodes() {
    }
}
