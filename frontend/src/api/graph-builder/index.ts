/**
 * graph-builder 类型化客户端。
 *
 * graph-builder-java 服务已通过 WeKnora 后端反代接入（GRAPH_BUILDER_ADDR）。
 * GET /graph、GET /versions、GET /templates、POST /build、POST /publish 走真实
 * 链路；任何失败由调用方（GraphExplorer / GraphVersionsTab）catch 后回退到
 * ./mock.ts 的内置演示数据，并在画布右上角显示“演示数据”标签。
 */
import { get, post } from '@/utils/request';

export interface GraphNode {
  id: string;
  /** 实体类型，如 product / share_class / fee_rate / custodian */
  type: string;
  /** 展示名 */
  name: string;
  description?: string;
  /** 其余模板字段 */
  props?: Record<string, unknown>;
}

export interface GraphEdge {
  id: string;
  /** 关系类型，如 has_share_class / custodied_by */
  type: string;
  source: string;
  target: string;
}

export interface GraphMeta {
  version?: string;
  status?: 'draft' | 'published';
  kb_id?: string;
  /** graph-builder 资产 id（kb-<折叠后的 kbId>），用于拉资产模板快照 */
  asset?: string;
  generated_at?: string;
  template_id?: string;
}

export interface GraphDocument {
  meta: GraphMeta;
  nodes: GraphNode[];
  edges: GraphEdge[];
}

export interface GraphVersion {
  version: string;
  status: 'draft' | 'published';
  node_count: number;
  edge_count: number;
  created_at: string;
  remark?: string;
  /** 历史草稿的归档文件名，回滚时透传以精确定位（发布版本无此字段） */
  file?: string;
}

export interface GraphTemplate {
  /** 模板库 key（= graph-builder 模板目录下的文件名），建图时传给后端 */
  key: string;
  /** 模板声明的 template_id（如 intent-graph-v4），仅用于展示比对 */
  id: string;
  name: string;
  description: string;
  node_types: string[];
  edge_types: string[];
}

export interface GraphBuildPayload {
  document_ids: string[];
  /** schema 模板的库 key；仅在首次建图（资产未注册）时生效 */
  template_key: string;
  version_note?: string;
}

export interface GraphBuildReport {
  entities: number;
  relations: number;
  groups: Array<{ name: string; count: number }>;
  version: string;
}

const BASE = '/api/v1/graph-builder';

/** 拉取某个知识库当前生效的图谱文档。payload 不合法时抛错，由调用方回退 mock。 */
export async function fetchGraphDocument(kbId: string): Promise<GraphDocument> {
  const res = await get<{ success?: boolean; data?: GraphDocument }>(
    `${BASE}/kbs/${kbId}/graph`,
  );
  const doc = res?.data;
  if (!doc || !Array.isArray(doc.nodes) || !Array.isArray(doc.edges)) {
    throw new Error('invalid graph document payload');
  }
  return doc;
}

/** 拉取版本列表。 */
export async function fetchGraphVersions(kbId: string): Promise<GraphVersion[]> {
  const res = await get<{ success?: boolean; data?: GraphVersion[] }>(
    `${BASE}/kbs/${kbId}/versions`,
  );
  if (!Array.isArray(res?.data)) {
    throw new Error('invalid graph versions payload');
  }
  return res.data;
}

/** 模板列表（graph-builder 服务提供）。key 即注册用的模板库 key，直接透传。 */
export async function fetchGraphTemplates(): Promise<GraphTemplate[]> {
  const res = await get<{ success?: boolean; data?: { templates?: Array<Record<string, unknown>> } }>(
    `${BASE}/templates`,
  );
  const raw = res?.data?.templates;
  if (!Array.isArray(raw) || raw.length === 0) {
    throw new Error('no graph templates');
  }
  // graph-builder 模板对象是 camelCase 元信息（key/templateId/name/
  // description/nodeTypeCount/edgeTypeCount...），映射为前端 GraphTemplate；
  // node_types/edge_types 只有数量没有枚举，留空数组。
  const templates = raw
    .map((t) => ({
      key: String(t.key ?? ''),
      id: String(t.templateId ?? t.key ?? ''),
      name: String(t.name ?? t.templateId ?? t.key ?? ''),
      description: String(t.description ?? ''),
      node_types: [] as string[],
      edge_types: [] as string[],
    }))
    .filter((t) => t.key);
  if (templates.length === 0) {
    throw new Error('invalid graph templates payload');
  }
  return templates;
}

/** 资产模板快照里的节点类型声明（用于按模板派生节点颜色）。 */
export interface AssetTemplateNodeType {
  type: string;
  label?: string;
  style?: { color?: string; shape?: string };
}

/** 资产模板快照（GET /api/org-graph/template?asset= 经后端代理透传）。 */
export async function fetchAssetTemplate(
  asset: string,
): Promise<{ template_id: string; template_version?: string; name?: string; node_types: AssetTemplateNodeType[] }> {
  const res = await get<{
    success?: boolean;
    data?: { template_id?: string; template_version?: string; name?: string; node_types?: AssetTemplateNodeType[] };
  }>(`${BASE}/template?asset=${encodeURIComponent(asset)}`);
  const tpl = res?.data;
  if (!tpl || !Array.isArray(tpl.node_types) || tpl.node_types.length === 0) {
    throw new Error('invalid asset template payload');
  }
  return {
    template_id: String(tpl.template_id ?? ''),
    template_version: tpl.template_version,
    name: tpl.name,
    node_types: tpl.node_types,
  };
}

export interface GraphBuildResult {
  entity_count: number;
  relation_count: number;
  version_hint: string;
  asset?: string;
  documents?: number;
  chars?: number;
  truncated?: boolean;
  /** 因源码长度上限而未能参与本次构建的文档数 */
  skipped_documents?: number;
}

export interface GraphPublishResult {
  version: string;
  asset?: string;
  deploy_id?: string;
  deploy_status?: string;
  deploy_pending?: boolean;
  deploy_error?: string;
  neo4j_target?: string;
}

/**
 * 发起一次真实图谱构建：WeKnora 后端拉 chunks → graph-builder 解析 + LLM 抽取
 * → 保存草稿。templateKey 选 schema 模板（已有资产时会切换资产模板快照）。
 * 默认走同步接口；UI 使用 startBuildAsync + pollBuildTask 走异步链路以避免
 * 大文档把请求卡住。失败时抛出带 graph-builder 错误原文的异常。
 */
export async function realBuildGraph(
  kbId: string,
  documentIds: string[],
  templateKey?: string,
): Promise<GraphBuildResult> {
  const res = await post<{ success?: boolean; data?: GraphBuildResult }>(
    `${BASE}/kbs/${kbId}/build`,
    { document_ids: documentIds, ...(templateKey ? { template_key: templateKey } : {}) },
    { timeout: 610000 },
  );
  const result = res?.data;
  if (!result || typeof result.entity_count !== 'number' || typeof result.relation_count !== 'number') {
    throw new Error('invalid graph build result payload');
  }
  return result;
}

export interface GraphBuildTaskStart {
  task_id: string;
  status: string;
}

export interface GraphBuildTaskState {
  task_id: string;
  kb_id: string;
  status: 'running' | 'done' | 'failed';
  stage: string;
  progress: number;
  message: string;
  result?: GraphBuildResult;
  error?: string;
}

/** 提交异步构建：后端立即返回 task_id，LLM 抽取在后台执行。 */
export async function startBuildAsync(
  kbId: string,
  documentIds: string[],
  templateKey?: string,
): Promise<GraphBuildTaskStart> {
  const res = await post<{ success?: boolean; data?: GraphBuildTaskStart }>(
    `${BASE}/kbs/${kbId}/build`,
    {
      document_ids: documentIds,
      ...(templateKey ? { template_key: templateKey } : {}),
      async: true,
    },
    { timeout: 30000 },
  );
  if (!res?.data?.task_id) throw new Error('invalid build task start payload');
  return res.data;
}

/** 查询异步构建任务的真实阶段进度与最终结果。 */
export async function pollBuildTask(
  kbId: string,
  taskId: string,
): Promise<GraphBuildTaskState> {
  const res = await get<{ success?: boolean; data?: GraphBuildTaskState }>(
    `${BASE}/kbs/${kbId}/build-task/${encodeURIComponent(taskId)}`,
    { timeout: 20000 },
  );
  if (!res?.data || typeof res.data.progress !== 'number') {
    throw new Error('invalid build task state payload');
  }
  return res.data;
}

export interface DeployProgress {
  status: string;
  steps?: Record<string, unknown>;
  targets?: Record<string, unknown>;
  error?: string;
}

/** 查询部署进度（发布返回 202 后继续轮询）。 */
export async function pollDeployStatus(
  kbId: string,
  deployId: string,
): Promise<DeployProgress> {
  const res = await get<{ success?: boolean; data?: DeployProgress }>(
    `${BASE}/kbs/${kbId}/deploy-status?deploy_id=${encodeURIComponent(deployId)}`,
    { timeout: 20000 },
  );
  if (!res?.data?.status) throw new Error('invalid deploy status payload');
  return res.data;
}

/** 发布当前草稿并部署到 Neo4j（graph-builder publish + deploy-graph）。 */
export async function publishGraphVersion(kbId: string, version?: string, note?: string): Promise<GraphPublishResult> {
  const res = await post<{ success?: boolean; data?: GraphPublishResult }>(
    `${BASE}/kbs/${kbId}/publish`,
    { version, note },
    { timeout: 610000 },
  );
  const result = res?.data;
  if (!result || !result.version) {
    throw new Error('invalid graph publish result payload');
  }
  return result;
}

/**
 * 资产级部署状态（读 Neo4j DeployMeta）。
 *
 * 为什么不用 deploy-progress：它需要发布时返回的 deploy_id（页面刷新即丢），
 * 且部署一结束就回 idle。DeployMeta 是 graph-builder 成功部署后写入 Neo4j 的
 * 唯一持久记录，因此版本页用它回答"这张图到底在不在 Neo4j、什么时候进去的"。
 *
 * DeployMeta 的粒度是 asset+target、payload 里没有 version 字段，所以这是
 * **资产级**状态（当前生效的那一份），无法逐版本行映射。
 */
export type DeployStateStatus = 'deployed' | 'not-deployed' | 'unknown';

export interface GraphDeployState {
  deployed: boolean;
  /** unknown = NEO4J_ENABLE 未开，读不到部署记录（不等于"未部署"） */
  state: DeployStateStatus;
  target?: string;
  mode?: string;
  deployed_at?: string;
  embedding_model?: string;
  /** state=unknown 时的原因说明 */
  reason?: string;
  counts?: { nodes: number; edges: number; scenes: number; scene_texts: number };
}

/** 查询资产级 Neo4j 部署状态。后端 Neo4j 故障时返回 503（不会伪装成 not-deployed）。 */
export async function fetchDeployState(kbId: string): Promise<GraphDeployState> {
  const res = await get<{ success?: boolean; data?: GraphDeployState }>(
    `${BASE}/kbs/${kbId}/deploy-state`,
    { timeout: 20000 },
  );
  if (!res?.data || typeof res.data.deployed !== 'boolean' || !res.data.state) {
    throw new Error('invalid deploy state payload');
  }
  return res.data;
}

/**
 * 重新部署一个已发布版本（发布只成功了一半时的重试入口）。
 *
 * 发布时若 deploy 这一段失败，版本上游已是 published —— 此时再发布一次会造出
 * 重复版本，而重部署同一版本在 graph-builder 侧是幂等的（mode=full）。
 * version 省略则部署资产的 active（最新发布）版本。
 */
export async function redeployGraphVersion(
  kbId: string,
  version?: string,
): Promise<GraphPublishResult> {
  const res = await post<{ success?: boolean; data?: GraphPublishResult }>(
    `${BASE}/kbs/${kbId}/deploy`,
    { ...(version ? { version } : {}) },
    { timeout: 610000 },
  );
  const result = res?.data;
  if (!result || !result.version) {
    throw new Error('invalid deploy result payload');
  }
  return result;
}

export interface GraphSaveDraftResult {
  saved: boolean;
  nodes: number;
  edges: number;
}

/**
 * 画布编辑保存：把当前画布全量图（节点/关系，含 props 原始字段）写入
 * graph-builder 草稿。同步覆盖草稿，上一版草稿自动归档进 draft-history。
 *
 * sourceModel（可选）：源表模型（人工校订的评分素材）。上游把它存为草稿
 * .source.json，quality-scan 的 resolveContext 按优先级 request > staged >
 * draft > derived 拾取，从而解锁 recall/semantic 两维计分（derived 源表
 * 不计分，是「100/A 假满分」的根因）。必须是 JSON 对象，非对象会被
 * Go 层 400 拒绝。
 */
export interface SaveGraphDraftOptions {
  sourceModel?: Record<string, unknown>;
  /** Pass through graph-builder's DRAFT_SHRINK_GUARD override after the user confirms. */
  force?: boolean;
}

export async function saveGraphDraft(
  kbId: string,
  doc: { nodes: Array<Record<string, unknown>>; edges: Array<Record<string, unknown>> },
  options?: SaveGraphDraftOptions,
): Promise<GraphSaveDraftResult> {
  const res = await post<{ success?: boolean; data?: GraphSaveDraftResult }>(
    `${BASE}/kbs/${kbId}/save-draft`,
    {
      ...doc,
      ...(options?.sourceModel ? { sourceModel: options.sourceModel } : {}),
      ...(options?.force ? { force: true } : {}),
    },
    { timeout: 60000 },
  );
  const result = res?.data;
  if (!result || !result.saved) {
    throw new Error('invalid graph save-draft result payload');
  }
  return result;
}

/** 回滚到发布版本或历史草稿（都落成新草稿），返回回滚后的草稿图数据。 */
export async function rollbackGraphVersion(
  kbId: string,
  version: string,
  file?: string,
): Promise<GraphDocument> {
  const res = await post<{ success?: boolean; data?: GraphDocument }>(
    `${BASE}/kbs/${kbId}/rollback`,
    { version, ...(file ? { file } : {}) },
    { timeout: 60000 },
  );
  const result = res?.data;
  if (!result || !Array.isArray(result.nodes) || !Array.isArray(result.edges)) {
    throw new Error('invalid graph rollback result payload');
  }
  return result;
}

// ── 图谱意图试问（消费引擎）────────────────────────────────────────────
// 通过 nginx 的 /api/intent-trial/ location 代理到 intent-engine sidecar。
// 图谱由调用方先用 fetchGraphDocument 拉取并传入；sidecar 只读、无副作用。

export interface IntentTrialSegment {
  text: string;
  inferredAction: string;
  status: "matched" | "clarify" | "no_match";
  candidates: Array<{ id: string; name: string; score: number; intentType?: string; fulfillmentKind?: string }>;
  reason?: string;
}

export interface IntentTrialResult {
  status: "matched" | "clarify" | "no_match";
  intentCount: number;
  source_node_count?: number;
  intent_node_count?: number;
  segments: IntentTrialSegment[];
  reason?: string;
  stages?: Record<string, string>;
}

export type IntentTrialStrategy = "rules" | "semantic" | "hybrid";

/** 用图谱消费引擎识别用户问题的意图。rules 档离线可用；semantic/hybrid 走 bge 向量（约 +1s）。 */
export async function trialGraphIntent(
  graph: Pick<GraphDocument, "nodes" | "edges">,
  query: string,
  strategy: IntentTrialStrategy = "hybrid",
): Promise<IntentTrialResult> {
  const res = await post<{ success?: boolean; data?: IntentTrialResult }>(
    "/api/intent-trial/trial",
    { graph: { nodes: graph.nodes, edges: graph.edges }, query, policy: { strategy, topK: 5 } },
    { timeout: 30000 },
  );
  const data = res?.data;
  if (!data || !Array.isArray(data.segments)) {
    throw new Error("invalid intent-trial result payload");
  }
  return data;
}

// ── 内容浏览 / 实体详情（已发布版本检索）─────────────────────────────
// 对应 GET /assets/{asset}/content 与 /assets/{asset}/entities/{nodeId}，
// 经 Go 层 action=content / action=node-detail 转发。
//
// 契约来自实测（223-graph，94 节点）：搜索参数名是 q（不是 term）——
// Go 层原样透传 RawQuery，参数名以上游为准。节点是上游形状
// {id,type,properties}，与画布的 {id,name,props} 不同，消费方自行取 properties.title。

export interface ContentNode {
  id: string;
  type: string;
  properties: Record<string, unknown>;
}

export interface GraphContentPage {
  assetId: string;
  version: string;
  /** 该版本节点总数（不受 q/type 过滤影响） */
  total: number;
  /** 命中 q/type 过滤的条数 */
  matched: number;
  /** 全量的类型分布，用于筛选下拉的「类型（N）」标签 */
  typeCounts: Record<string, number>;
  nodes: ContentNode[];
  offset: number;
  limit: number;
}

export interface GraphContentQuery {
  /** 关键词（上游按 id/title/description 匹配） */
  q?: string;
  /** 节点类型精确过滤，取自 typeCounts 的 key */
  type?: string;
  limit?: number;
  offset?: number;
  /** 缺省为当前生效版本 */
  version?: string;
}

/** 分页浏览已发布版本的节点。matched < total 即说明过滤生效。 */
export async function fetchGraphContent(
  kbId: string,
  query: GraphContentQuery = {},
): Promise<GraphContentPage> {
  const params = new URLSearchParams();
  if (query.q) params.set('q', query.q);
  if (query.type) params.set('type', query.type);
  if (query.limit !== undefined) params.set('limit', String(query.limit));
  if (query.offset !== undefined) params.set('offset', String(query.offset));
  if (query.version) params.set('version', query.version);
  const qs = params.toString();

  const res = await get<{ success?: boolean; data?: GraphContentPage }>(
    `${BASE}/kbs/${kbId}/content${qs ? `?${qs}` : ''}`,
    { timeout: 60000 },
  );
  const page = res?.data;
  if (!page || !Array.isArray(page.nodes)) {
    throw new Error('invalid graph content payload');
  }
  return page;
}

export interface EntityDetailEdge {
  id: string;
  type: string;
  source: string;
  target: string;
  properties?: Record<string, unknown>;
}

export interface EntityDetail {
  assetId: string;
  version: string;
  node: ContentNode;
  /** 关联边总数（可能多于下面 edges 的长度） */
  degree: number;
  edges: EntityDetailEdge[];
  neighbors: ContentNode[];
}

/**
 * 单节点取证视图：节点字段 + 关联边 + 邻居。
 *
 * node_id 走查询串而不是路径段：本项目节点 id 是中文标签，且上游 Tomcat 对
 * 百分号编码的分隔符（%2F）一律 400，所以含 '/' 的 id 无法寻址 —— 后端会回
 * 一条点名该限制的 400，前端原样展示即可，不要把它当成"节点不存在"。
 */
export async function fetchEntityDetail(
  kbId: string,
  nodeId: string,
  version?: string,
): Promise<EntityDetail> {
  const params = new URLSearchParams({ node_id: nodeId });
  if (version) params.set('version', version);

  const res = await get<{ success?: boolean; data?: EntityDetail }>(
    `${BASE}/kbs/${kbId}/node-detail?${params.toString()}`,
    { timeout: 60000 },
  );
  const detail = res?.data;
  if (!detail || !detail.node || typeof detail.node.id !== 'string') {
    throw new Error('invalid entity detail payload');
  }
  return detail;
}

// ── 部署预演（dry-run diff，不触碰部署目标）────────────────────────────

export interface DeployDiffCount {
  total?: number;
  added?: number;
  changed?: number;
  removed?: number;
  unchanged?: number;
  idDrifted?: number;
  changeRate?: number;
  idDriftRate?: number;
  /** vectors 专有 */
  textChanged?: number;
  metaChanged?: number;
  pending?: number;
  rewriteAll?: boolean;
  rewriteReason?: string | null;
  needEmbedding?: number;
}

export interface DeployPreviewTarget {
  /** 基线说明；读不到基线时为 null，此时只能全量 */
  baseline?: string | null;
  deployedAt?: string;
  lastMode?: string;
  hint?: string;
  diff?: {
    nodes?: DeployDiffCount;
    edges?: DeployDiffCount;
    vectors?: DeployDiffCount;
  } | null;
  /** 已渲染好的中文摘要，优先直接展示，不要自己再拼一遍 */
  hints?: string[];
  manifest?: Record<string, unknown>;
  content?: Record<string, unknown>;
}

export interface GraphDeployPreview {
  asset: string;
  version?: string;
  activeVersion?: string;
  /** key 是部署目标 id（remote / hg-remote …），value 是该目标的 diff */
  targets: Record<string, DeployPreviewTarget>;
  /** 增量/全量由调用方显式选择，系统不自动切换 */
  note?: string;
}

/**
 * 预演一次部署会写多少、改多少（上游是 GET，选项由 Go 层转成查询串）。
 *
 * 无参即预演当前生效版本 —— 后端容忍空 body，不要为了"没选项"而塞占位字段。
 */
export async function fetchDeployPreview(
  kbId: string,
  options: Record<string, string> = {},
): Promise<GraphDeployPreview> {
  const res = await post<{ success?: boolean; data?: GraphDeployPreview }>(
    `${BASE}/kbs/${kbId}/deploy-preview`,
    options,
    { timeout: 120000 },
  );
  const preview = res?.data;
  if (!preview || typeof preview.targets !== 'object' || preview.targets === null) {
    throw new Error('invalid deploy preview payload');
  }
  return preview;
}

// ── 文档分诊（抽取前的零成本健康检查）──────────────────────────────────

export interface TriageProfile {
  chars: number;
  lines: number;
  emptyLineRatio: number;
  garbledRatio: number;
  tableLikeRatio: number;
  sample?: string;
}

export interface TriageRecommendation {
  /** extract = 值得抽取；reject = 上游给出了具体理由，应原样展示 */
  mode: 'extract' | 'reject' | string;
  reasons?: string[];
}

/** Excel 多工作表分诊结构（structure 块的单项）。纯文本通道下 structure 恒为 null。 */
export interface TriageSheet {
  name?: string;
  headers?: string[];
  rows?: number;
  match?: unknown | null;
}
export interface TriageResult {
  profile?: TriageProfile;
  /** 相关性判定是 fail-open：LLM 不可用时为 null，不能当成"不相关" */
  relevance?: unknown | null;
  /** 仅当调用方传入 sheets（Excel 多表）时非空；纯文本分诊恒为 null */
  structure?: TriageSheet[] | null;
  /** 抽取成本预估：分块数 / 预计秒数 / 预计模型调用次数 */
  plan?: { blocks?: number; estSeconds?: number; llmCalls?: number };
  recommendation?: TriageRecommendation;
}

/**
 * 抽取前分诊：拦掉过短/乱码/离题的文档，零 LLM 成本。
 *
 * relevance 为 null 表示上游没能判定（fail-open），此时不该显示"不相关"，
 * 否则一次 graph-builder 故障会变成对正常文档的错误否决。
 */
export async function triageDocument(
  kbId: string,
  text: string,
  sheets?: Array<{ name: string; headers: string[]; rows: number }> | null,
): Promise<TriageResult> {
  const res = await post<{ success?: boolean; data?: TriageResult }>(
    `${BASE}/kbs/${kbId}/document-triage`,
    { text, sheets: sheets ?? undefined },
    { timeout: 120000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid document triage payload');
  }
  return result;
}

// ── 整图修复通道（fill-gaps / resolve-entities）─────────────────────────
// 两者都返回**上游形状**的 document，且默认只读：不带 save:true 时后端不会
// 写草稿（这两个是探针，点了"扫描"不等于同意改写已部署资产的草稿）。
// 写回由后端完成（POST 上游 /api/org-graph/save），前端不做任何形状反向映射。

export interface FillGapEntry {
  nodeId?: string;
  field?: string;
  key?: string;
  oldValue?: unknown;
  newValue?: unknown;
  value?: unknown;
  reason?: string;
  evidence?: string;
  [k: string]: unknown;
}

export interface WholeGraphSaveOutcome {
  /** true = 已写回草稿；false + reason = 无可保存内容（不是失败） */
  saved: boolean;
  reason?: string;
  nodes?: number;
  edges?: number;
}

export interface FillGapsResult {
  document?: unknown;
  fills?: FillGapEntry[];
  rejected?: FillGapEntry[];
  warnings?: string[];
  stats?: { gaps?: number; filled?: number; rejected?: number };
  /** 仅当请求带 save:true 时出现 */
  saved?: WholeGraphSaveOutcome;
}

/**
 * 原文取证补缺口：占位符/空必填 → 让模型只从原文取证填值，再过白名单。
 *
 * 无缺口时上游压根不调模型（stats.gaps=0），所以这个调用很便宜；但模型未
 * 配置时是 503 —— 顺序在缺口计算之前，于是"无缺口 + 无模型"仍然 503。
 *
 * save=true 才会把修复结果写回草稿；响应里的 saved 是写回回执。
 */
export async function fillGaps(
  kbId: string,
  options: { save?: boolean } = {},
): Promise<FillGapsResult> {
  const res = await post<{ success?: boolean; data?: FillGapsResult }>(
    `${BASE}/kbs/${kbId}/fill-gaps`,
    options,
    // LLM 取证通道：上游 gbCall 允许 180s+，前端给足余量
    { timeout: 600000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid fill-gaps payload');
  }
  return result;
}

export interface EntityMerge {
  keptId: string;
  keptName: string;
  droppedId: string;
  droppedName: string;
  type: string;
}

export interface ResolveEntitiesResult {
  document?: unknown;
  merges?: EntityMerge[];
  warnings?: string[];
  stats?: {
    groups?: number;
    mergedNodes?: number;
    movedEdges?: number;
    droppedEdges?: number;
  };
  /** 仅当请求带 save:true 时出现 */
  saved?: WholeGraphSaveOutcome;
}

/**
 * 确定性实体消解（零模型调用）：归一名 + 白名单合并。
 *
 * 模板缺失/损坏被上游吞掉（只按节点自身名称合并），所以 warnings 要看。
 * save=true 才会写回草稿。
 */
export async function resolveEntities(
  kbId: string,
  options: { save?: boolean } = {},
): Promise<ResolveEntitiesResult> {
  const res = await post<{ success?: boolean; data?: ResolveEntitiesResult }>(
    `${BASE}/kbs/${kbId}/resolve-entities`,
    options,
    { timeout: 120000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid resolve-entities payload');
  }
  return result;
}

/* ── 一键修复：LLM 提议 → 逐条决策 → 落地草稿 ──────────────────────
 * 后端 graph-builder 已有完整链路，app 网关透传以下 4 个 action：
 *   enhance-start（异步提议）→ enhance-task（轮询）→ review-decide → review-apply。
 * 契约以 graph-builder ReviewStore/EnhanceProposals 为准，字段逐字对应。 */

/** 一条修复提议（review session 的 item） */
export interface ReviewItem {
  proposalId: string;
  taskId?: string;
  task?: string;
  title?: string;
  layer?: string;
  action: string;
  field?: string;
  target?: Record<string, unknown>;
  ruleIds?: string[];
  ruleCodes?: string[];
  current?: unknown;
  proposed?: unknown;
  source?: string;
  confidence?: number;
  auto?: boolean;
  evidence?: string;
  problems?: Array<Record<string, unknown>>;
  status: string;
  decision: 'pending' | 'accepted' | 'rejected' | 'edited' | 'skipped';
  editedValue?: unknown;
  note?: string;
  apply?: Record<string, unknown>;
}

/** 修复提议任务启动响应 */
export interface EnhanceStartResult {
  taskId: string;
  status: string;
}

/** 任务轮询响应（对齐 graph-builder EnhanceTaskRegistry.poll）：running 时带 progress，
 *  done 时 result 里带 reviewId/proposals，失败时 error 为非空字符串。 */
export interface EnhanceTaskResult {
  taskId?: string;
  status: string;
  assetId?: string;
  elapsedMs?: number;
  reviewId?: string;
  proposalId?: string;
  proposals?: ReviewItem[];
  summary?: Record<string, unknown>;
  progress?: Record<string, unknown> | null;
  result?: { reviewId?: string; proposals?: ReviewItem[] } | null;
  error?: string | { message?: string } | null;
}

/** 启动异步修复提议生成（不写图谱） */
export async function startEnhanceProposals(
  kbId: string,
  options: { severity?: string[]; ruleId?: string[] } = {},
): Promise<EnhanceStartResult> {
  // graph-builder 服务端读取 body.filters.severity / body.filters.ruleId 收窄生成范围，
  // 早期把 options 平铺在顶层会导致筛选条件全部失效。
  const filters: Record<string, unknown> = {};
  if (options.severity?.length) filters.severity = options.severity;
  if (options.ruleId?.length) filters.ruleId = options.ruleId;
  const body: Record<string, unknown> = Object.keys(filters).length ? { filters } : {};
  const res = await post<{ success?: boolean; data?: EnhanceStartResult }>(
    `${BASE}/kbs/${kbId}/enhance-start`,
    body,
    { timeout: 120000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object' || !result.taskId) {
    throw new Error('invalid enhance-start payload');
  }
  return result;
}

/** 轮询提议任务（返回进行中状态或完成的提议列表） */
export async function getEnhanceTask(
  kbId: string,
  taskId: string,
): Promise<EnhanceTaskResult> {
  const res = await get<{ success?: boolean; data?: EnhanceTaskResult }>(
    `${BASE}/kbs/${kbId}/enhance-task/${encodeURIComponent(taskId)}`,
    { timeout: 60000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid enhance-task payload');
  }
  return result;
}

/** 逐条决策：accept/reject/edit/skip（只改内存会话，save=true 时落盘会话，不改图谱） */
export async function decideReview(
  kbId: string,
  reviewId: string,
  decisions: Array<{ proposalId: string; action: string; value?: unknown; note?: string }>,
): Promise<Record<string, unknown>> {
  const res = await post<{ success?: boolean; data?: Record<string, unknown> }>(
    `${BASE}/kbs/${kbId}/review-decide`,
    { reviewId, decisions },
    { timeout: 60000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid review-decide payload');
  }
  return result;
}

/** 落地：把已接受/编辑的提议写回源表与图谱草稿（唯一写操作，UI 必须二次确认） */
export async function applyReview(
  kbId: string,
  reviewId: string,
  save = true,
): Promise<{ saved?: boolean; reviewId?: string; document?: Record<string, unknown>; summary?: Record<string, unknown> }> {
  const res = await post<{ success?: boolean; data?: Record<string, unknown> }>(
    `${BASE}/kbs/${kbId}/review-apply`,
    { reviewId, save },
    { timeout: 120000 },
  );
  const result = res?.data;
  if (!result || typeof result !== 'object') {
    throw new Error('invalid review-apply payload');
  }
  return result;
}
