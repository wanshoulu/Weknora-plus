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

/** 查询部署进度（发布返回 202 后继续轮询）。 */
export async function pollDeployStatus(
  kbId: string,
  deployId: string,
): Promise<{ status: string; steps?: Record<string, unknown> }> {
  const res = await get<{ success?: boolean; data?: { status: string; steps?: Record<string, unknown> } }>(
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
 */
export async function saveGraphDraft(
  kbId: string,
  doc: { nodes: Array<Record<string, unknown>>; edges: Array<Record<string, unknown>> },
): Promise<GraphSaveDraftResult> {
  const res = await post<{ success?: boolean; data?: GraphSaveDraftResult }>(
    `${BASE}/kbs/${kbId}/save-draft`,
    doc,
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
  status: matched | clarify | no_match;
  candidates: Array<{ id: string; name: string; score: number; intentType?: string; fulfillmentKind?: string }>;
  reason?: string;
}

export interface IntentTrialResult {
  status: matched | clarify | no_match;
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
