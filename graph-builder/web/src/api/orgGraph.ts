/**
 * AI Harbor org-graph API 客户端（图谱构建工作台专用）
 *
 * ⚠️ 全部 fetch 走同源 /api 前缀，由反向代理转发到图谱服务。
 * org-graph 在 AI Harbor（3000），经 nginx 同源代理 /api/org-graph/* 访问
 * （生产 docker/nginx/nginx.conf 与 vite dev proxy 均已配置）。
 */
import { createLogger, newRequestId } from '../utils/logger';

const BASE = '/api/org-graph';

const log = createLogger('org-graph-api');
// 前端侧慢请求阈值：与后端 SLOW_REQUEST_MS 默认值一致，便于对照排查
const SLOW_REQUEST_MS = 5000;

// ── 类型（与 AI Harbor routes/org-graph.js 响应形状一致） ──

export interface GraphTemplateField {
  key: string;
  label: string;
  type: 'string' | 'multiline' | 'number' | 'boolean' | 'date' | 'enum' | 'multi_enum' | 'tags' | 'url';
  required: boolean;
  default?: unknown;
  options?: string[];
}

export interface GraphTemplateNodeType {
  type: string;
  label: string;
  style?: { color?: string; shape?: string };
  fields: GraphTemplateField[];
}

export interface GraphTemplateEdgeType {
  type: string;
  label: string;
  source_types: string[];
  target_types: string[];
  style?: { color?: string };
  fields: GraphTemplateField[];
}

/** 树骨架边声明（支持多种边各自指定父节点端） */
export type TreeEdgeDecl = { type: string; parent?: 'source' | 'target' };

/** 模板声明的布局与边显示偏好（组织树等规整布局） */
export interface GraphTemplateLayout {
  /** 树骨架边类型（string[] 时父端统一取 tree_parent）；声明后布局用组织树布局替代 dagre */
  tree_edges?: string[] | TreeEdgeDecl[];
  /** 树边的父节点端（REPORTS_TO 方向为 下级→上级 → parent 在 target） */
  tree_parent?: 'source' | 'target';
  /** 默认隐藏的边类型（噪声大时提升可读性，工具栏可开关） */
  default_hidden_edges?: string[];
  /** 首次加载的默认布局（无坐标时生效）；force=力导向（知识图谱观感） */
  default_layout?: 'force' | 'tree' | 'dagre';
  /** 初始折叠深度（根=0，折叠 depth >= 该值的子树；默认 3；大图资产设小值只显示顶层） */
  initial_collapse_depth?: number;
}

export interface GraphTemplate {
  template_id: string;
  template_version: string;
  name: string;
  name_en?: string;
  description?: string;
  node_types: GraphTemplateNodeType[];
  edge_types: GraphTemplateEdgeType[];
  starter_graph?: { nodes: unknown[]; edges: unknown[] };
  validation_rules: Record<string, boolean>;
  layout?: GraphTemplateLayout;
  metadata?: Record<string, unknown>;
}

export interface GraphAsset {
  assetId: string;
  name: string;
  name_en?: string;
  /** 管理字段（旧版 AI Harbor 可能缺省） */
  description?: string;
  builtin?: boolean;
  createdAt?: string;
  versionCount?: number;
  latestPublishedAt?: string | null;
  templateId: string;
  templateVersion: string;
  nodeTypes: string[];
  edgeTypes: string[];
  hasPublished: boolean;
  /** active 版本内容统计（P0 闭环字段，旧版缺省） */
  activeVersion?: string | null;
  activeStats?: { nodes: number; edges: number } | null;
  hasDraft?: boolean;
  /** 草稿内容已随 active 版本发布（nodes/edges 一致）——此时不应再显示「草稿待发布」 */
  draftPublished?: boolean;
  /** 运行时消费端使用的图谱 ID（org/<子目录>/<version>） */
  graphId?: string | null;
}

/** 溯源/置信度/审阅状态放元素顶层（X6 校验器只查 properties，已验证安全） */
export interface GraphProvenance {
  source: 'manual' | 'ai-generate' | 'ai-extract' | 'ai-assist' | 'tabular';
  sourceDoc?: string;
  sourceChunk?: string;
  description?: string;
  generatedAt?: string;
}

export type ReviewStatus = 'pending' | 'accepted' | 'rejected' | 'merged';

export interface GraphNode {
  id: string;
  type: string;
  properties: Record<string, unknown>;
  x?: number;
  y?: number;
  provenance?: GraphProvenance;
  confidence?: number;
  review_status?: ReviewStatus;
  /** v2.1 原对象整存（数据桥双通道无损保真；X6 校验器不查顶层键） */
  raw?: unknown;
}

export interface GraphEdge {
  id: string;
  type: string;
  source: string;
  target: string;
  properties: Record<string, unknown>;
  provenance?: GraphProvenance;
  confidence?: number;
  review_status?: ReviewStatus;
  /** v2.1 原对象整存（同上） */
  raw?: unknown;
}

export interface GraphDocument {
  document_id?: string;
  document_version?: string;
  asset_id?: string;
  template_ref?: { template_id: string; template_version: string };
  nodes: GraphNode[];
  edges: GraphEdge[];
  metadata?: Record<string, unknown>;
  /** 服务端 /load 回传的加载来源：draft / version / starter */
  loaded_from?: 'draft' | 'version' | 'starter';
  /** 无草稿无版本时回退模板 starter_graph */
  is_starter?: boolean;
}

export interface GraphStatus {
  asset: string;
  activeVersion: string | null;
  versions: { version: string; file: string; published_at: string; note?: string; name?: string; stats?: { nodes: number; edges: number } }[];
  /** 回滚事件（切 active 指针时记录；旧版后端缺省） */
  rollbacks?: { from: string | null; to: string; at: string }[];
  draft: { document_id?: string; nodes: number; edges: number; updated_at?: string; name?: string; status?: string; is_starter?: boolean } | null;
}

export interface ValidationReport {
  valid: boolean;
  errors: { code: string; message: string; path?: string }[];
  warnings?: { code: string; message: string }[];
}

/** 质量校验发现（规则检查与 LLM 语义审查共用形状） */
export interface AuditFinding {
  severity: 'high' | 'medium' | 'low';
  category: string;
  node_ids: string[];
  edge_ids: string[];
  issue: string;
  suggestion: string;
}

export interface AuditResult {
  /** 确定性规则检查（不发 LLM，秒出） */
  deterministic: AuditFinding[];
  /** LLM 语义审查（全图摘要 → deepseek → qwen 回退；失败为空） */
  semantic: AuditFinding[];
  stats: {
    nodes: number; edges: number; deterministic: number;
    coverage?: 'full' | 'partial' | 'batched';
    batches?: number;
    batchDetail?: { ok: number; failed: number; failedBatches: { batch: number; error: string }[]; globalPass: string };
    auditedNodes?: number; auditedEdges?: number;
  };
  /** 'ok' = LLM 审查完成；'parse_error' = 输出解析失败（≠无发现）；其他 = LLM 不可用原因 */
  llm: string;
}

// ── 建图输入：文档解析 / 体检 / 分块抽取 ──

export interface ExtractResult {
  entities: { name: string; type: string; description?: string; fields?: Record<string, unknown>; sourceDoc?: string; sourceChunk?: string; confidence?: number }[];
  relations: { source: string; type: string; target: string; fields?: Record<string, unknown>; sourceDoc?: string; confidence?: number }[];
  stats?: Record<string, unknown>;
  resume?: ExtractResume;
  /** ID 直连/路径前缀建树产物（mode≠'extract' 时服务端已组装完整文档，直接使用，不走 entities 按名转换） */
  document?: GraphDocument;
  mode?: 'extract' | 'id-tree' | 'path-tree';
  /** 源模型暂存摘要（ID 直连/路径建树时由服务端固化，saveDraft 时转正） */
  sourceModel?: { schema: number; digest: string; origin: string; rows: number; headers: number; mode: string } | null;
}

export interface ExtractResume {
  total: number;
  fromCache: number;
  failed: number;
  failedDocs?: { id: string; error: string }[];
}

export interface ExtractOptions {
  jobId?: string;
  onProgress?: (completed: number, total: number, phase?: string, gleanTotal?: number) => void;
}

/** 服务端文档解析：docx/pdf/xlsx 走 base64 二进制；txt/md/csv 前端已读文本走 content */
export interface ParsedDocument {
  fileName: string;
  format: string;
  totalLength: number;
  truncated: boolean;
  maxChars: number;
  /** xlsx 才有：每个 sheet 的表头与行数据（行数据上限 2000 行，dataTruncated 标记截断） */
  sheets: { name: string; headers: string[]; rows: number; data?: string[][]; dataTruncated?: boolean }[] | null;
  text: string;
  preview: string;
}

export interface DocumentProfile {
  chars: number;
  lines: number;
  emptyLineRatio: number;
  garbledRatio: number;
  tableLikeRatio: number;
}

export interface SheetStructureMatch {
  name: string;
  headers: string[];
  rows: number;
  match: { score: number; matchedCount: number; headerCount: number; matched: { header: string; field: string; nodeType: string }[] } | null;
}

export interface TriageResult {
  profile: DocumentProfile;
  structure: SheetStructureMatch[] | null;
  relevance: { relevant: boolean | null; confidence: number | null; reasons: string; contentTypes: string };
  plan: { blocks: number; llmCalls: number; estSeconds: number };
  recommendation: { mode: 'extract' | 'suggest_tabular' | 'low_relevance' | 'reject'; reasons: string[]; idTree?: { sheet: string } | null };
}

// ── 质量流水线：scan → proposal → review → apply ──

export interface QualityTarget {
  kind?: string;
  funcId?: string;
  nodeId?: string;
  edgeId?: string;
  /** 语义边补丁（kind=edge）：端点节点/功能与边类型 */
  sourceId?: string;
  targetId?: string;
  sourceFuncId?: string;
  targetFuncId?: string;
  edgeType?: string;
  sourceTitle?: string;
  targetTitle?: string;
  nodeTitle?: string;
  rowNumber?: number | null;
  column?: string;
  sceneIndex?: number;
  field?: string;
}

export interface QualityEnhanceTrigger {
  task: string;
  label?: string;
  field: string;
  auto: boolean;
  /** 仅在 finding.values.mode 匹配时生效；空表示不区分（exact / semantic） */
  mode?: string;
  /** 该模式下的建议文案 */
  suggestion?: string;
}

export interface QualityFinding {
  id: string;
  ruleId: string;
  code: string;
  layer: 'source' | 'graph';
  category: string;
  severity: 'error' | 'warning' | 'info';
  /** 判定引擎：deterministic=确定性规则；llm=纯语义；mixed=确定性 + 语义两段 */
  engine?: 'deterministic' | 'llm' | 'mixed';
  /** 问题归属：description / aliases / negatives / structure，用于增强动作分派 */
  subject?: string;
  /** 是否参与发布门禁阻断（LLM 规则恒为 false） */
  blocking?: boolean;
  title: string;
  message: string;
  suggestion: string;
  target: QualityTarget;
  values?: { current?: unknown; expected?: unknown };
  enhance?: QualityEnhanceTrigger | null;
  rescan?: 'target' | 'always';
}

export interface QualityRuleMeta {
  id: string;
  code: string;
  layer: 'source' | 'graph';
  category: string;
  severity: 'error' | 'warning' | 'info';
  engine?: 'deterministic' | 'llm' | 'mixed';
  subject?: string;
  blocking?: boolean;
  title: string;
  description: string;
  target: string;
  rescan: 'target' | 'always';
  /** 规则级增强提示：一条规则可按 exact / semantic 挂多个提示 */
  enhance: QualityEnhanceTrigger[] | null;
  suggestion: string;
}

/** 质量评分维度（后端 quality-score 输出） */
export interface QualityScoreDimension {
  key: 'structure' | 'recall' | 'semantic' | 'connectivity';
  name: string;
  /** 维度分；源表缺失时为 null（skipped） */
  score: number | null;
  weight: number;
  issues: number;
  skipped: boolean;
}

/** 改进建议：由后端按规则聚合，前端只渲染与跳转 */
export interface QualityAdvice {
  kind: 'blocker' | 'autofix' | 'manual' | 'dimension';
  label: string;
  ruleIds: string[];
  count: number;
  action: 'enhance' | 'quality-panel' | 'locate';
  filter?: { ruleId?: string; task?: string };
  sampleTarget?: QualityTarget;
}

/** 质量评分（发布口径唯一实现） */
export interface QualityScore {
  overall: number | null;
  grade: 'A' | 'B' | 'C' | 'D' | 'F' | null;
  blocking: boolean;
  rulesVersion: string;
  dimensions: QualityScoreDimension[];
  metrics?: {
    nodeCount: number;
    edgeCount: number;
    components: number;
    largestRatio: number;
    edgeNodeRatio: number;
    orphanRatio: number;
  };
  advice: QualityAdvice[];
  skipped: string[];
}

export interface QualityScanSummary {
  findingCount: number;
  errorCount: number;
  warningCount: number;
  infoCount: number;
  enhancedCount: number;
  byLayer: Record<string, number>;
  byCategory: Record<string, number>;
  byRule: Record<string, number>;
  /** 豁免过滤掉的 finding 总数（规则级 + 单条，N09） */
  ignoredCount?: number;
  /** 规则级豁免按规则计数 */
  ignoredByRule?: Record<string, number>;
  /** 单条 finding 豁免命中数 */
  findingIgnoredCount?: number;
}

/** 质量豁免记录（N09）：kind=rule 按规则；kind=finding 按指纹 */
export interface QualityIgnoreEntry {
  kind: 'rule' | 'finding';
  ruleId: string;
  code: string;
  /** kind=finding 时的指纹（qf-<16位>） */
  findingId?: string;
  target?: QualityTarget | null;
  message?: string;
  reason: string;
  note: string;
  operator: string;
  createdAt: string;
  expiresAt: string | null;
  /** 服务端计算：是否仍在有效期内 */
  active?: boolean;
}

export interface QualityIgnoreAudit {
  at: string;
  action: 'ignore.rule.added' | 'ignore.rule.removed' | 'ignore.finding.added' | 'ignore.finding.removed';
  kind?: 'rule' | 'finding';
  ruleId: string;
  findingId?: string;
  code: string;
  target?: QualityTarget | null;
  message?: string;
  reason: string;
  note: string;
  operator: string;
  expiresAt: string | null;
}

export interface QualityIgnoreStore {
  schema: number;
  updatedAt: string;
  entries: QualityIgnoreEntry[];
  audit: QualityIgnoreAudit[];
}

export interface QualityIgnoreActive {
  ruleIds: string[];
  findingIds: string[];
  entries: QualityIgnoreEntry[];
}

export interface QualityIgnoreResponse {
  assetId: string;
  store: QualityIgnoreStore;
  active?: QualityIgnoreActive;
  activeRuleIds: string[];
  activeFindingIds: string[];
}

export interface QualityScanReport {
  schema: number;
  scanId: string;
  assetId: string;
  scope: string;
  generatedAt: string;
  sourceDigest: string;
  semanticDigest: string;
  /** 源表来源：request / draft / staged / version / derived / none */
  modelSource?: 'request' | 'draft' | 'staged' | 'version' | 'derived' | 'none';
  /** 源表为图反推：展示源表层问题但不计分 */
  modelDerived?: boolean;
  /** 是否命中服务端评分缓存 */
  cacheHit?: boolean;
  layers: Record<string, { skipped: boolean; findingCount: number; errorCount: number; warningCount: number; infoCount: number; ruleCounts: Record<string, number> }>;
  summary: QualityScanSummary;
  findings: QualityFinding[];
  totalFindings?: number;
  returned?: number;
  offset?: number;
  limit?: number;
  /** 服务端分页：是否还有下一页；nextOffset 为下一页起始偏移（末页为 null） */
  hasMore?: boolean;
  nextOffset?: number | null;
  rules?: QualityRuleMeta[];
  /** 连通性指标（后端计算，前端只展示） */
  metrics?: QualityScore['metrics'] | null;
  /** 质量评分：空图谱或无文档时为 null */
  score?: QualityScore | null;
  /** 豁免统计（N09）：规则级 + 单条 finding */
  ignores?: {
    ruleIds: string[];
    findingIds: string[];
    ignoredCount: number;
    ignoredByRule: Record<string, number>;
    findingIgnoredCount: number;
    /** 指纹失配（目标已变化 / 问题已修复）的豁免，不再生效 */
    staleFindingIds: string[];
  };
  ignoreStore?: QualityIgnoreStore;
  /** LLM 语义规则（源表 R01–R04）执行状态；llm 关闭或未配置时为 null */
  semantic?: {
    llmAvailable: boolean;
    promptVersion: string;
    rules: Array<{
      ruleId: string;
      status: 'cached' | 'ran' | 'skipped' | 'failed' | 'empty';
      count: number;
      digest: string;
      truncated: boolean;
      error: string | null;
    }>;
  } | null;
}

export type ProposalAction = 'add' | 'remove' | 'replace' | 'reproject' | 'manual';

/** 生成该提议的质检问题原文（质检阶段记录，随提议下发） */
export interface ProposalProblem {
  findingId: string;
  ruleId: string;
  code: string;
  severity: string;
  title: string;
  message: string;
  suggestion: string;
  target?: QualityTarget | null;
}

/** 跨功能问题涉及的功能：funcId + 名称 + 功能菜单路径 */
export interface ProposalFunctionRef {
  funcId: string;
  name: string;
  /** 功能菜单路径（源表「功能菜单路径」列，缺省由图节点 scope 推导） */
  path?: string;
}

export interface EnhanceProposal {
  id: string;
  taskId: string;
  task: string;
  title: string;
  layer: 'source' | 'graph';
  ruleIds: string[];
  ruleCodes: string[];
  target: QualityTarget;
  field: string;
  action: ProposalAction;
  current: unknown;
  proposed: unknown;
  source: 'rule' | 'derived' | 'llm' | 'manual';
  confidence?: number;
  auto: boolean;
  status: 'proposed' | 'manual' | 'skipped';
  evidence: string;
  /** 生成该提议的质检问题（当前数据哪里有问题），由后端在质检阶段带出 */
  problems?: ProposalProblem[];
  /** 跨功能问题（R03/R04）涉及的全部功能，目标不止一个时下发 */
  involvedFunctions?: ProposalFunctionRef[];
  rejected?: { value?: unknown; reason: string }[];
}

export interface EnhanceProposalSummary {
  findings: number;
  covered: number;
  uncovered: number;
  uncoveredByRule: Record<string, number>;
  proposals: number;
  byTask: Record<string, number>;
  byLayer: Record<string, number>;
  byAction: Record<string, number>;
  autoCount: number;
  manualCount: number;
  /** 真实失败（LLM 不可用/调用失败/生成器异常），前端需告警 */
  deferred: { taskId: string; task: string; reason: string; targets: number; detail?: string }[];
  /** 目标无法自动推导（需人工），仅做次要提示 */
  skipped?: { taskId: string; task: string; reason: string; targets: number }[];
}

export interface EnhanceProposalResponse {
  proposalId: string;
  reviewId: string;
  llm: { available: boolean; calls: number; failed: number };
  summary: EnhanceProposalSummary;
  proposals: EnhanceProposal[];
  /** 本次生成使用的范围过滤（未限定为 null） */
  filters?: { severity?: string[]; ruleId?: string[] } | null;
  /** 实际参与生成的 finding 数（过滤后） */
  findings?: number;
  scan: { scanId: string; generatedAt: string; summary: QualityScanSummary; sourceDigest: string; semanticDigest: string };
  session: { reviewId: string; stats: ReviewSessionStats };
}

export interface ReviewSessionStats {
  total: number;
  pending: number;
  accepted: number;
  rejected: number;
  edited: number;
  skipped: number;
  actionable: number;
  manual: number;
  applied: number;
  failed: number;
}

export interface ReviewDecision {
  proposalId: string;
  action: 'accept' | 'reject' | 'edit' | 'skip';
  value?: unknown;
  note?: string;
}

export interface ReviewDecideResponse {
  reviewId: string;
  updated: number;
  ignored: { index: number; proposalId: string; reason: string }[];
  byDecision: { accepted: number; rejected: number; edited: number; skipped: number };
  stats: ReviewSessionStats;
}

export interface ReviewApplyItem {
  proposalId: string;
  taskId: string;
  task?: string;
  status: 'applied' | 'failed' | 'skipped';
  reason: string;
  detail?: string;
  field: string;
  target: QualityTarget;
  appliedValue: unknown;
  verified: boolean | null;
  remaining: { ruleId: string; code: string; message: string; target: QualityTarget }[];
}

/** 审核会话条目（服务端 review-store 落盘结构，apply 后用于过滤已闭环项） */
export interface ReviewSessionItem {
  proposalId: string;
  taskId: string;
  task: string;
  title: string;
  layer: 'source' | 'graph';
  action: ProposalAction;
  field: string;
  target: QualityTarget;
  ruleIds: string[];
  ruleCodes: string[];
  current: unknown;
  proposed: unknown;
  source: 'rule' | 'derived' | 'llm' | 'manual';
  confidence?: number;
  auto: boolean;
  evidence: string;
  /** 生成该提议的质检问题原文 */
  problems?: ProposalProblem[];
  /** 跨功能问题涉及的功能 */
  involvedFunctions?: ProposalFunctionRef[];
  status: string;
  decision: 'pending' | 'accepted' | 'rejected' | 'edited' | 'skipped';
  editedValue?: unknown;
  note?: string;
  apply: { status: 'pending' | 'applied' | 'failed' | 'skipped'; reason?: string; appliedValue?: unknown; verified?: boolean | null };
}

/** 审核会话详情（GET /review-session）：刷新后据此恢复未处理完的提议与决策 */
export interface ReviewSessionDetail {
  reviewId: string;
  assetId?: string;
  createdAt: string;
  updatedAt: string;
  operator?: string;
  scanId?: string;
  proposalId?: string;
  sourceDigest?: string;
  semanticDigest?: string;
  items: ReviewSessionItem[];
  stats?: ReviewSessionStats;
  baseline?: unknown;
  log?: unknown[];
}

export interface ReviewApplyResponse {
  saved: boolean;
  reviewId: string;
  summary: {
    total: number;
    actionable: number;
    applied: number;
    failed: number;
    skipped: number;
    verified: number;
    reprojected: boolean;
  };
  warnings: string[];
  applied: ReviewApplyItem[];
  recheck: {
    summary: QualityScanSummary;
    resolvedByRule: Record<string, number>;
    addedByRule: Record<string, number>;
  } | null;
  sessionStats: ReviewSessionStats;
  /** 应用后的审核会话条目（含决策与应用状态） */
  items?: ReviewSessionItem[];
  document?: GraphDocument;
  modelDigest?: string;
  sourceDigest: string;
  semanticDigest: string;
}

// ── 底层 fetch（统一错误处理；响应包 {success, data} / {success:false, error}） ──

/** 携带后端错误码的 API 错误（如 ORG_GRAPH_DRAFT_SHRINK_GUARD），调用方按 code 分支处理 */
export class OrgGraphApiError extends Error {
  code: string;
  statusCode: number;
  /** 结构化错误上下文（发布门禁 409 的 blockers 等） */
  details?: unknown;
  constructor(message: string, code: string, statusCode: number, details?: unknown) {
    super(message);
    this.name = 'OrgGraphApiError';
    this.code = code;
    this.statusCode = statusCode;
    this.details = details;
  }
}

export function isOrgGraphError(e: unknown, code: string): boolean {
  return e instanceof OrgGraphApiError && e.code === code;
}

/** 常规请求默认超时；LLM 长任务端点（抽取/填充/审查等）显式传 LLM_TIMEOUT_MS */
const DEFAULT_TIMEOUT_MS = 120_000;
const LLM_TIMEOUT_MS = 1_800_000; // 长文档分块抽取/增强：与 nginx 1h 上限保持余量
const TRIAGE_TIMEOUT_MS = 600_000; // 文档分诊含单次 LLM 相关性评估
/** 发布改为两阶段：接口只等版本落盘；兼容旧部署仍保留较长超时 */
const PUBLISH_TIMEOUT_MS = 300_000;

async function request<T>(method: string, path: string, body?: unknown, timeoutMs: number = DEFAULT_TIMEOUT_MS): Promise<T> {
  const requestId = newRequestId();
  const startedAt = Date.now();
  const headers: Record<string, string> = { Accept: 'application/json', 'X-Request-Id': requestId };
  let payload: string | undefined;
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  const controller = new AbortController();
  const timer = timeoutMs > 0 ? setTimeout(() => controller.abort(), timeoutMs) : null;
  let res: Response;
  try {
    // cache: no-store —— 模板/资产/图谱数据实时变化，禁止浏览器启发式缓存旧响应
    res = await fetch(`${BASE}${path}`, { method, headers, body: payload, cache: 'no-store', signal: controller.signal });
  } catch (e) {
    const durationMs = Date.now() - startedAt;
    if (e instanceof DOMException && e.name === 'AbortError') {
      log.warn('请求超时', { requestId, method, path, timeoutMs, durationMs });
      throw new OrgGraphApiError(`请求超时（${Math.round(timeoutMs / 1000)} 秒无响应）：服务可能仍在处理，请稍后重试`, 'ORG_GRAPH_TIMEOUT', 0);
    }
    log.error('网络请求失败', { requestId, method, path, durationMs, error: e });
    throw new Error('网络连接失败，请检查图谱服务（org-graph API）是否可用');
  } finally {
    if (timer) clearTimeout(timer);
  }
  const json = await res.json().catch(() => ({}));
  const durationMs = Date.now() - startedAt;
  if (!json.success) {
    const nested = json.error;
    const message = (nested && nested.message) || (typeof nested === 'string' ? nested : '') || json.message || `HTTP ${res.status}`;
    const error = new OrgGraphApiError(message, (nested && nested.code) || 'ORG_GRAPH_ERROR', res.status, json.details);
    log.error('接口返回失败', { requestId, method, path, status: res.status, code: error.code, durationMs, message: message });
    throw error;
  }
  if (durationMs >= SLOW_REQUEST_MS) log.warn('慢请求', { requestId, method, path, status: res.status, durationMs });
  else log.debug('请求完成', { requestId, method, path, status: res.status, durationMs });
  return json.data as T;
}

function get<T>(path: string): Promise<T> {
  return request<T>('GET', path);
}

function post<T>(path: string, body: unknown, timeoutMs?: number): Promise<T> {
  return request<T>('POST', path, body, timeoutMs);
}

function patch<T>(path: string, body: unknown): Promise<T> {
  return request<T>('PATCH', path, body);
}

function put<T>(path: string, body: unknown): Promise<T> {
  return request<T>('PUT', path, body);
}

function del<T>(path: string): Promise<T> {
  return request<T>('DELETE', path);
}

// ── 端点（与 AI Harbor routes/org-graph.js 一一对应） ──

/** 资产列表（模板选择器数据源） */
export function listAssets(): Promise<GraphAsset[]> {
  return get<GraphAsset[]>('/assets');
}

// ── 内容级管理（P1）/ 治理（P2）──

export interface AssetLatest {
  assetId: string;
  version: string;
  graphId: string;
  publishedAt: string;
  note: string;
  stats: { nodes: number; edges: number };
}

export interface AssetContentPage {
  assetId: string;
  version: string;
  total: number;
  matched: number;
  typeCounts: Record<string, number>;
  nodes: { id: string; type: string; properties: Record<string, unknown> }[];
  offset: number;
  limit: number;
}

export interface EntityDetail {
  assetId: string;
  version: string;
  node: GraphNode;
  degree: number;
  edges: GraphEdge[];
  neighbors: { id: string; type: string; properties: Record<string, unknown> }[];
}

export interface AssetDiff {
  assetId: string;
  from: string;
  to: string;
  summary: {
    nodes: { from: number; to: number; added: number; removed: number; changed: number };
    edges: { from: number; to: number; added: number; removed: number; changed: number };
  };
  nodes: { added: { id: string; type: string; name: string }[]; removed: { id: string; type: string; name: string }[]; changed: { id: string; type: string; name: string }[] };
  edges: { added: { id: string; type: string; source: string; target: string }[]; removed: { id: string; type: string; source: string; target: string }[]; changed: { id: string; type: string; source: string; target: string }[] };
}

export interface AuditEntry {
  at: string;
  action: string;
  version?: string;
  note?: string;
  from?: string | null;
  to?: string;
  requestId?: string;
  stats?: { nodes: number; edges: number };
  [key: string]: unknown;
}

/** 最新已发布版本 */
export function getLatestPublished(asset: string): Promise<AssetLatest> {
  return get<AssetLatest>(`/assets/${encodeURIComponent(asset)}/latest`);
}

/** 实体检索 + 类型分布（active 或指定版本） */
export function fetchAssetContent(asset: string, params: { q?: string; type?: string; limit?: number; offset?: number; version?: string } = {}): Promise<AssetContentPage> {
  const search = new URLSearchParams();
  if (params.q) search.set('q', params.q);
  if (params.type) search.set('type', params.type);
  if (params.limit) search.set('limit', String(params.limit));
  if (params.offset) search.set('offset', String(params.offset));
  if (params.version) search.set('version', params.version);
  const qs = search.toString();
  return get<AssetContentPage>(`/assets/${encodeURIComponent(asset)}/content${qs ? `?${qs}` : ''}`);
}

/** 单实体详情（属性 + 关联边 + 邻居） */
export function fetchEntityDetail(asset: string, nodeId: string, version?: string): Promise<EntityDetail> {
  const suffix = version ? `?version=${encodeURIComponent(version)}` : '';
  return get<EntityDetail>(`/assets/${encodeURIComponent(asset)}/entities/${encodeURIComponent(nodeId)}${suffix}`);
}

/** 两版本内容 diff（默认 to=active） */
export function fetchAssetDiff(asset: string, from: string, to?: string): Promise<AssetDiff> {
  const suffix = to ? `&to=${encodeURIComponent(to)}` : '';
  return get<AssetDiff>(`/assets/${encodeURIComponent(asset)}/diff?from=${encodeURIComponent(from)}${suffix}`);
}

/** 操作审计日志（倒序） */
export function fetchAssetAudit(asset: string): Promise<{ assetId: string; auditLog: AuditEntry[] }> {
  return get<{ assetId: string; auditLog: AuditEntry[] }>(`/assets/${encodeURIComponent(asset)}/audit`);
}

export interface PublishRequest {
  id: string;
  status: 'pending' | 'approved' | 'rejected';
  note: string;
  snapshotFile: string;
  stats: { nodes: number; edges: number };
  createdAt: string;
  decidedAt?: string;
}

/** 发布审批申请列表（倒序，含已处理） */
export function listPublishRequests(asset: string): Promise<{ assetId: string; requests: PublishRequest[] }> {
  return get(`/assets/${encodeURIComponent(asset)}/publish-requests`);
}

/** 审批通过 / 拒绝（通过即按提交时快照发布） */
export function decidePublishRequest(asset: string, requestId: string, approve: boolean): Promise<{ assetId: string; requestId?: string; status?: string; request: { id?: string; status?: string }; published?: { version: string; stats: { nodes: number; edges: number }; contentDigest?: string } }> {
  return post(`/assets/${encodeURIComponent(asset)}/publish-requests/${encodeURIComponent(requestId)}/${approve ? 'approve' : 'reject'}`, {}, PUBLISH_TIMEOUT_MS);
}

/** 资产模板（编辑器 schema 来源） */
export function getTemplate(asset: string): Promise<GraphTemplate> {
  return get<GraphTemplate>(`/template?asset=${encodeURIComponent(asset)}`);
}

/** 状态（activeVersion / 版本历史 / 草稿摘要） */
export function getStatus(asset: string): Promise<GraphStatus> {
  return get<GraphStatus>(`/status?asset=${encodeURIComponent(asset)}`);
}

/** 加载：draft 优先 → 指定版本 → active 版本 */
export function loadGraph(asset: string, version?: string): Promise<GraphDocument> {
  const query = version ? `&version=${encodeURIComponent(version)}` : '';
  return get<GraphDocument>(`/load?asset=${encodeURIComponent(asset)}${query}`);
}

/** 保存草稿；force=true（手动保存/导入/恢复）绕过骤减防线，自动保存不放行 */
export function saveGraph(
  asset: string,
  document: GraphDocument,
  options?: { force?: boolean; version?: string },
): Promise<{
  saved: boolean;
  asset: string;
  /** 落盘后的最终源模型摘要：后端保存时可能重建/转正源模型并改写 metadata.sourceDigest */
  sourceDigest?: string;
  updatedAt?: string;
}> {
  // version 用于服务端只读兜底：非 'draft' 的版本一律拒绝保存（409）。
  // 不传时后端视为草稿，兼容既有调用方与脚本。
  return post('/save', { asset, document, version: options?.version, force: options?.force === true });
}

/** 草稿历史项 */
export interface DraftHistoryItem {
  file: string;
  savedAt: string;
  nodes: number;
  edges: number;
  bytes: number;
}

/** 草稿历史列表（倒序，最近 30 份） */
export function draftHistory(asset: string): Promise<{ asset: string; items: DraftHistoryItem[] }> {
  return get<{ asset: string; items: DraftHistoryItem[] }>(`/draft-history?asset=${encodeURIComponent(asset)}`);
}

/** 从草稿历史恢复：当前草稿先归档，历史快照写回草稿 */
export function restoreDraft(asset: string, file: string): Promise<{ restored: boolean; asset: string; file: string; nodes: number; edges: number; previousArchivedAs: string }> {
  return post<{ restored: boolean; asset: string; file: string; nodes: number; edges: number; previousArchivedAs: string }>('/draft-restore', { asset, file });
}

/** 双关校验（资产校验器 + X6 模板校验器） */
export function validateGraph(asset: string, document: GraphDocument): Promise<{ valid: boolean; asset: ValidationReport; template: ValidationReport }> {
  return post<{ valid: boolean; asset: ValidationReport; template: ValidationReport }>('/validate', { asset, document });
}

/** 发布（校验通过 → 不可变版本 + manifest active 切换）；审批模式下转发布请求，pendingApproval=true */
export interface GraphPublishResult {
  version: string;
  manifest: unknown;
  contentDigest: string;
  stats: { nodes: number; edges: number };
  validation: { asset: ValidationReport; template: ValidationReport };
  pendingApproval?: boolean;
  request?: { id: string; status: string };
}

export function publishGraph(asset: string, document: GraphDocument, note: string): Promise<GraphPublishResult> {
  return post<GraphPublishResult>('/publish', { asset, document, note }, PUBLISH_TIMEOUT_MS);
}

// ── 建图输入：文档解析 / 体检 / 分块抽取 ──

export function parseDocument(fileName: string, payload: { base64?: string; content?: string }): Promise<ParsedDocument> {
  return post<ParsedDocument>('/parse-document', { fileName, ...payload }, 300_000);
}

/** 文档体检：画像与结构匹配零成本，相关性评估为单次 LLM 调用（服务端 fail-open） */
export function documentTriage(asset: string, text: string, sheets?: { name: string; headers: string[]; rows: number }[] | null): Promise<TriageResult> {
  return post<TriageResult>('/document-triage', { asset, text, sheets: sheets || undefined }, TRIAGE_TIMEOUT_MS);
}

/** 文档抽取（长文分块 → LLM 抽取实体/关系；jobId 断点续跑：已完成文档从 extract-cache 恢复不重复调用 LLM） */
export function extractGraph(asset: string, content: string, fileName?: string, maxChunks?: number, options?: ExtractOptions): Promise<ExtractResult> {
  // 块数未指定时按文档大小自动放大（4000 字/块 + 200 重叠），避免长文档被服务端默认 10 块静默截尾
  const blocks = maxChunks ?? Math.min(80, Math.max(10, Math.ceil(content.length / 3800) + 1));
  const jobId = options?.jobId || `ej-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  const onProgress = options?.onProgress;
  let timer: ReturnType<typeof setInterval> | null = null;
  if (onProgress) {
    timer = setInterval(() => {
      get<{ jobId: string; completed: number; total: number; phase?: string; gleanTotal?: number }>(`/extract-progress?jobId=${encodeURIComponent(jobId)}`)
        .then((p) => { if (p && p.total > 0) onProgress(p.completed, p.total, p.phase, p.gleanTotal); })
        .catch(() => { /* 轮询失败不干扰主请求 */ });
    }, 1500);
  }
  return post<ExtractResult>('/extract', { asset, content, fileName: fileName || '未命名文档', maxChunks: blocks, jobId }, LLM_TIMEOUT_MS)
    .finally(() => { if (timer) clearInterval(timer); });
}

// ── 逐节点/逐边 AI 字段审核（graph-builder-tools /node-review，响应不包裹 {success, data}） ──

/** 单条字段审核建议（与 node-review 接口返回的 AssistItem 形状一致） */
export interface NodeReviewItem {
  id: string;
  kind: 'node-review';
  payload: {
    field: string;
    fieldLabel: string;
    issueType: 'missing' | 'incomplete' | 'inaccurate' | 'inconsistent' | 'style';
    issue: string;
    suggestion: string;
    /** 可直接采纳的完整新值（空字符串表示仅提示问题无修改值） */
    newValue: string;
    severity: 'error' | 'warning' | 'info';
  };
  status: 'suggested' | 'accepted' | 'rejected' | 'ignored';
}

const TOOLS_BASE = '/api/graph-builder/tools';

/**
 * 逐节点/逐边 AI 字段审核：提交选中元素的 JSON，后端按模板字段逐项 LLM 审核。
 * 走 vite proxy：/api/graph-builder/tools/node-review → /api/graph-builder/tools/node-review。
 */
export async function nodeReview(
  element: { kind: 'node' | 'edge'; id: string; data: Record<string, unknown>; source?: string; target?: string },
  assetId?: string,
  groupKey?: string,
  fieldKeys?: string[],
): Promise<{ items: NodeReviewItem[]; generatedAt: string }> {
  const requestId = newRequestId();
  const startedAt = Date.now();
  const headers: Record<string, string> = { 'Content-Type': 'application/json', Accept: 'application/json', 'X-Request-Id': requestId };
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 180_000);
  let res: Response;
  try {
    res = await fetch(`${TOOLS_BASE}/node-review`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ element, assetId: assetId || '', groupKey, fieldKeys }),
      cache: 'no-store',
      signal: controller.signal,
    });
  } catch (e) {
    const durationMs = Date.now() - startedAt;
    if (e instanceof DOMException && e.name === 'AbortError') {
      log.warn('节点 AI 审核超时', { requestId, kind: element.kind, elementId: element.id, durationMs });
      throw new Error('AI 审核超时（180 秒），请缩小审核范围后重试');
    }
    log.error('节点 AI 审核请求失败', { requestId, kind: element.kind, elementId: element.id, durationMs, error: e });
    throw new Error('网络连接失败，请检查图谱工具服务是否可用');
  } finally {
    clearTimeout(timer);
  }
  const json = await res.json().catch(() => ({}));
  if (!res.ok || json.error) {
    const message = json.error || `HTTP ${res.status}`;
    log.error('节点 AI 审核接口返回失败', { requestId, kind: element.kind, elementId: element.id, status: res.status, durationMs: Date.now() - startedAt, message: message });
    throw new Error(message);
  }
  log.debug('节点 AI 审核完成', { requestId, kind: element.kind, elementId: element.id, durationMs: Date.now() - startedAt });
  return json as { items: NodeReviewItem[]; generatedAt: string };
}

// ── 审核工作台：质检状态 / 发布门禁 ──

/** 审核应用写入 document.metadata.review_log 的单条记录 */
export interface ReviewLogEntry {
  reviewId: string;
  applyId?: string;
  at: string;
  action: string;
  proposalId?: string;
  task: string;
  field: string;
  nodeId: string;
  sceneIndex: number | null;
  value: unknown;
  previous: unknown;
  operator: string;
  applyStatus?: string;
}

export interface ReviewState {
  assetId: string;
  scope: 'draft' | 'version' | 'edit';
  version: string | null;
  checkedAt: string;
  documentFingerprint: string;
  documentMeta: { name: string; sourceFileName: string; publishedAt: string; status: string };
  reviewLog: ReviewLogEntry[];
  validation: {
    asset: { valid: boolean; errorCount: number; warningCount: number; errors: unknown[] };
    template: { valid: boolean; errorCount: number; warningCount: number; errors: unknown[] };
  };
}

/** 质检 + 校验 + 审计日志；传 document 基于编辑中内容计算，不传读磁盘草稿/版本 */
export function getReviewState(
  asset: string,
  document?: GraphDocument | null,
  options?: { scope?: 'draft' | 'version'; version?: string },
  timeoutMs = DEFAULT_TIMEOUT_MS,
): Promise<ReviewState> {
  return post<ReviewState>('/review-state', {
    asset,
    document: document || undefined,
    scope: options?.scope || 'draft',
    version: options?.version,
  }, timeoutMs);
}

export interface ReleaseGateItem {
  code: string;
  severity: 'blocker' | 'warning';
  count: number;
  scenes?: number;
  byField?: Record<string, number>;
  /** 阻断/提醒关联的规则 TOP 列表（质检扫描类项目） */
  topRules?: { rule: string; count: number }[];
  message: string;
  action: 'review' | 'quality' | 'publish';
}

export interface ReleaseGate {
  passed: boolean;
  checkedAt: string;
  blockers: ReleaseGateItem[];
  warnings: ReleaseGateItem[];
  /** 质检扫描摘要（error 已计入 blockers，warning 计入 warnings） */
  quality: {
    scanId: string;
    generatedAt: string;
    errorCount: number;
    warningCount: number;
    infoCount: number;
    ruleCounts: Record<string, number>;
    topErrors: { rule: string; count: number }[];
    /** 源表来源（与 Web 端 modelSource 一致） */
    modelSource?: 'request' | 'draft' | 'staged' | 'version' | 'derived' | 'none';
    /** 与 /quality/scan 同源的质量评分 */
    score?: QualityScore | null;
  } | null;
}

/** 发布门禁预检（发布确认弹窗与 409 回填共用） */
export function getReleaseGate(asset: string, document: GraphDocument, timeoutMs = DEFAULT_TIMEOUT_MS): Promise<ReleaseGate> {
  return post<ReleaseGate>('/release-gate', { asset, document }, timeoutMs);
}

// ── SourceModel：导出 ──

/** 源模型 → 按原始表格模板导出 xlsx（扩展列插在「备注」之后） */
export async function exportSourceModel(
  asset: string,
  options?: { scope?: 'draft' | 'version'; version?: string; fileName?: string },
): Promise<{ blob: Blob; fileName: string; scope: string; digest: string }> {
  const headers: Record<string, string> = { 'Content-Type': 'application/json', Accept: 'application/json' };
  const res = await fetch(`${BASE}/source-model/export`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ asset, scope: options?.scope || 'draft', version: options?.version, fileName: options?.fileName }),
    cache: 'no-store',
  });
  if (!res.ok) {
    const j = await res.json().catch(() => ({}));
    throw new OrgGraphApiError(j?.error?.message || j?.message || `HTTP ${res.status}`, j?.error?.code || 'ORG_GRAPH_ERROR', res.status);
  }
  const cd = res.headers.get('Content-Disposition') || '';
  const m = cd.match(/filename\*?=UTF-8''(.+)/) || cd.match(/filename="?(.+?)"?$/);
  const fileName = m ? decodeURIComponent(m[1]) : `${asset}-source.xlsx`;
  return {
    blob: await res.blob(),
    fileName,
    scope: decodeURIComponent(res.headers.get('X-Source-Scope') || ''),
    digest: decodeURIComponent(res.headers.get('X-Source-Digest') || ''),
  };
}

// ── 质量流水线：scan → proposal → review → apply ──

/** 质量扫描（源表 / 图谱两层）；document 传当前画布内容，缺省读草稿（只对草稿质检） */
export function scanQuality(
  asset: string,
  payload?: {
    document?: GraphDocument;
    /** 调用方自带的源表快照（自动建图未保存时使用，优先级最高） */
    model?: unknown;
    filters?: { layer?: string | string[]; severity?: string | string[]; ruleId?: string | string[]; keyword?: string };
    limit?: number;
    offset?: number;
    /** 是否执行 LLM 语义规则（默认 true） */
    llm?: boolean;
  },
): Promise<QualityScanReport> {
  return post<QualityScanReport>('/quality/scan', { asset, ...payload }, LLM_TIMEOUT_MS);
}

/** 质量豁免清单（N09：规则级 + 单条 finding，含审计流水） */
export function fetchQualityIgnores(asset: string): Promise<QualityIgnoreResponse> {
  return get<QualityIgnoreResponse>(`/quality/ignores?asset=${encodeURIComponent(asset)}`);
}

/** 新增/撤销质量豁免（kind 缺省 rule；均写入审计流水，服务端持久化） */
export function updateQualityIgnore(
  asset: string,
  payload: {
    action: 'add' | 'remove';
    kind?: 'rule' | 'finding';
    ruleId?: string;
    findingId?: string;
    target?: QualityTarget | null;
    message?: string;
    reason: string;
    note?: string;
    operator?: string;
    expiresAt?: string | null;
  },
): Promise<{
  action: 'added' | 'removed';
  kind: 'rule' | 'finding';
  entry: QualityIgnoreEntry;
  store: QualityIgnoreStore;
  active?: QualityIgnoreActive;
  activeRuleIds: string[];
  activeFindingIds: string[];
}> {
  return post('/quality/ignores', { asset, ...payload });
}

export interface EnhanceProposalFilters {
  severity?: string[];
  ruleId?: string[];
}

/** N07 异步提议任务：提交后按 taskId 轮询结果 */
export interface EnhanceProposalProgress {
  percent: number;
  phase?: 'prepare' | 'scan' | 'semantic' | 'proposals' | 'task' | 'batch' | 'done' | string;
  taskId?: string | null;
  task?: string;
  done?: number;
  total?: number;
  message?: string;
}

export interface EnhanceProposalTask {
  taskId: string;
  status: 'running' | 'done' | 'failed';
  assetId?: string;
  elapsedMs?: number;
  /** 生成进度（异步任务轮询返回） */
  progress?: EnhanceProposalProgress | null;
  result?: EnhanceProposalResponse;
  error?: { code?: string; message: string } | null;
}

/** 异步提交提议生成任务（立即返回 taskId） */
export function startEnhanceProposals(
  asset: string,
  payload?: {
    document?: GraphDocument;
    operator?: string;
    options?: { targetAliases?: number; maxLlmTargets?: number };
    /** 只针对选定的严重度 / 规则生成（缺省全部） */
    filters?: EnhanceProposalFilters;
  },
): Promise<{ taskId: string; status: 'running' }> {
  return post<{ taskId: string; status: 'running' }>('/enhance/proposals', { asset, ...payload, async: true }, LLM_TIMEOUT_MS);
}

/** 轮询异步提议任务状态与结果 */
export function fetchEnhanceProposalTask(taskId: string): Promise<EnhanceProposalTask> {
  return get<EnhanceProposalTask>(`/enhance/proposals/task?taskId=${encodeURIComponent(taskId)}`);
}

/** 提交审核决策（accept/reject/edit/skip） */
export function decideReview(
  asset: string,
  reviewId: string,
  decisions: ReviewDecision[],
  operator?: string,
): Promise<ReviewDecideResponse> {
  return post<ReviewDecideResponse>('/reviews/decide', { asset, reviewId, decisions, operator });
}

/** 应用审核决策；save=true 时同步保存草稿（含源模型）并返回新文档（只作用于草稿） */
export function applyReview(
  asset: string,
  reviewId: string,
  payload?: {
    document?: GraphDocument;
    decisions?: ReviewDecision[];
    save?: boolean;
    operator?: string;
  },
): Promise<ReviewApplyResponse> {
  return post<ReviewApplyResponse>('/reviews/apply', { asset, reviewId, ...payload }, LLM_TIMEOUT_MS);
}

/** 审核会话列表 */
export function listReviewSessions(asset: string): Promise<{ asset: string; reviews: { reviewId: string; createdAt: string; updatedAt: string; stats: ReviewSessionStats }[] }> {
  return get(`/reviews?asset=${encodeURIComponent(asset)}`);
}

/** 读取单个审核会话 */
export function fetchReviewSession(asset: string, reviewId: string): Promise<ReviewSessionDetail> {
  return get(`/review-session?asset=${encodeURIComponent(asset)}&reviewId=${encodeURIComponent(reviewId)}`);
}

/** 部署目标（GET /deploy-targets；前端动态渲染目标选择器） */
export interface DeployTargetInfo {
  id: string;
  label: string;
  backend: 'neo4j' | 'hugegraph' | string;
  vector: 'neo4j-native' | 'milvus' | string;
  available: boolean;
}

/** 单目标内的子任务进度（由后端按 phase 累积；labels 为同阶段的分项进度，如 vertices 的 FunctionNode/Scene/SceneText） */
export interface DeployStepProgress {
  phase: string;
  status: 'pending' | 'running' | 'done' | 'failed';
  label?: string;
  done?: number;
  total?: number;
  labels?: { label: string; done: number; total: number; note?: string }[];
  detail?: Record<string, unknown> | null;
}

/** 闭合校验中的单类实体哈希摘要（缺失/多余/哈希不符 + 跨库摘要对比） */
export interface DeployClosureHashCheck {
  checked: number;
  mismatch: number;
  missing: number;
  extra: number;
  digestExpected?: string | null;
  digestActual?: string | null;
}

/** 一键同步部署：单目标进度（targets[id]；phase 见 deploy-graph 后端：connecting/schema/cleaning/vertices/edges/vectors/prune/closure/done） */
export interface DeployTargetProgress {
  status: 'pending' | 'running' | 'ok' | 'failed';
  backend?: 'neo4j' | 'hugegraph' | string;
  /** 同步方式：全量不包含 diff 阶段 */
  mode?: DeployMode;
  phase?: string;
  steps?: DeployStepProgress[];
  data?: { done?: number; total?: number; label?: string } & Record<string, unknown>;
  summary?: {
    targetId?: string;
    backend?: string;
    /** 实际生效的同步方式（可能因基线不可信从 incremental 降级为 full） */
    mode?: DeployMode;
    durationMs?: number;
    vectorIndex?: string;
    vectors?: {
      sceneText: number; scene: number; leaf: number; closed: boolean;
      hasScene?: number; expectedHasScene?: number; hasText?: number; edgesClosed?: boolean;
    };
    treeCounts?: {
      root: number; domain: number; category: number; leaf: number; hasChild: number; orphan: number;
      sameAs?: number; confusable?: number;
    };
    tree?: {
      byType?: Record<string, number>;
      edges?: number;
      edgeSkipped?: number;
      relations?: Record<string, number>;
      relationSkipped?: Record<string, number>;
    };
    vertices?: { functionNode: number; scene: number; sceneText: number };
    edges?: { hasChild: number; hasScene: number; hasText: number; sameAs?: number; confusableWith?: number };
    counts?: { functionNode: number; scene: number; sceneText: number; hasChild: number; hasScene: number; hasText: number; orphan: number };
    closure?: {
      ok: boolean;
      countsClosed?: boolean; referencesClosed?: boolean; vectorClosed?: boolean; sceneMetaClosed?: boolean;
      titlesClosed?: boolean; sceneFieldsClosed?: boolean; textsClosed?: boolean; edgePairsClosed?: boolean;
      /** 逐 ID 内容哈希（§5.2） */
      nodesHashed?: boolean; scenesHashed?: boolean; textsHashed?: boolean; edgesHashed?: boolean;
      /** ID 集合 / Milvus 标量 / 向量抽样（§5.3~5.5） */
      idSetsClosed?: boolean; vectorScalarsClosed?: boolean; vectorFreshnessClosed?: boolean;
      /** 多余属性检测（§5.6）：哈希只证明"应有的都对"，这里补"没有多出来的" */
      propsClosed?: boolean;
      props?: Record<string, {
        checked?: number;
        extra?: Array<{ key: string; count: number }>;
        samples?: Array<{ id: string; key: string }>;
      }>;
      hashes?: {
        nodes?: DeployClosureHashCheck; scenes?: DeployClosureHashCheck;
        texts?: DeployClosureHashCheck; edges?: DeployClosureHashCheck;
      };
      vectorStore?: {
        count?: number; expected?: number; missingPks?: number; extraPks?: number; textMismatch?: number;
        scalars?: { mismatch?: number; samples?: unknown[] };
        freshness?: { sampled?: number; pass?: number; warn?: number; fail?: number; minCosine?: number | null };
        /** Milvus schema 中登记表之外的字段（§5.6） */
        schemaExtra?: string[];
      };
      failures?: string[];
      warnings?: string[];
    };
    /** 部署清单：解释基线可信度与向量是否整表重写 */
    manifest?: {
      source?: 'graph' | 'file' | 'missing' | string;
      reason?: string | null;
      conflict?: boolean;
      rewriteAll?: boolean;
      rewriteReason?: string | null;
      previousKey?: string | null;
      currentKey?: string;
      gate?: {
        ok: boolean;
        reason?: string | null;
        counts?: Record<string, number> | null;
        expectedCounts?: Record<string, number> | null;
      };
    };
    /** 清单双写结果（闭合 ok 之后才写） */
    manifestWrite?: { graphOk?: boolean; fileOk?: boolean; error?: string };
    vector?: {
      provider: string; expected: number; count: number; upserted?: number | null; pruned?: unknown;
      pending?: number; rewriteAll?: boolean; rewriteReason?: string | null;
      scalars?: { checked?: number; repaired?: number; mismatched?: number } | null;
    };
  } & Record<string, unknown>;
  error?: string;
}

/** 一键同步部署进度（POST /deploy-graph 启动后轮询 /deploy-progress；内存态，进程重启即失） */
export interface DeployGraphProgress {
  status: 'idle' | 'running' | 'done' | 'failed';
  deployId?: string;
  asset?: string;
  version?: string;
  graphId?: string;
  embedding?: {
    status: string;
    /** embedding 请求已完成条数 */
    done: number;
    /** 本轮需要重算的条数（不再等于全量素材数） */
    total: number;
    /** 全量场景素材条数 */
    materials: number;
    /** 本轮需要重算的条数（与 total 同值，语义更明确） */
    pending?: number;
    /** 实际发往 embedding 服务的条数（缓存未命中的部分） */
    requested?: number;
    /** 磁盘缓存命中条数 */
    cacheHits?: number;
  } | null;
  targets?: Record<string, DeployTargetProgress>;
  durationMs?: number;
  error?: string;
}

/** 部署方式：全量重写 / 只写差异。由人显式选择，后端严格按所选执行，不会自动切换 */
export type DeployMode = 'full' | 'incremental';

/** 增量预演：某目标本轮会写多少、能省多少（GET /deploy-preview；基线固定为服务器实际数据） */
export interface DeployPreviewDiff {
  nodes: {
    total: number; added: number; changed: number; removed: number; unchanged: number; changeRate: number;
    /** 顶点 id 漂移数：业务键没变但图里的顶点 id 变了（节点在层级间移动，如分类改叶子）。
     *  >0 时后端会删除旧顶点再重建；比例很高说明结构变化大，建议改用全量。 */
    idDrifted?: number;
    /** 漂移占全部节点的比例（0~1） */
    idDriftRate?: number;
  };
  edges: { total: number; added: number; changed: number; removed: number; unchanged: number };
  vectors: {
    total: number; added: number; changed: number; removed: number; unchanged: number;
    needEmbedding: number; changeRate: number;
    /** 仅标量元数据变化（leaf_title/menu/scene_type 等），需要补写 Milvus 但不重新向量化 */
    metaChanged?: number;
    /** 模型指纹缺失/变化：本轮确定性整表重写向量 */
    rewriteAll?: boolean;
    rewriteReason?: string;
  };
}

/** 预演内容体检的单项结论（标题 / 场景字段 / 文本 / 挂载端点） */
export interface DeployPreviewContentIssue {
  ok: boolean;
  failures: string[];
}

/** 预演内容体检：目标版本 vs 服务器实际内容（不阻断部署，只提示增量会覆盖修正哪些偏差） */
export interface DeployPreviewContent {
  ok: boolean;
  failures: string[];
  /** 人类可读样例（如「Scene.title 样例 xxx：库内… / 目标…」） */
  samples?: string[];
  titles: DeployPreviewContentIssue;
  scenes: DeployPreviewContentIssue;
  texts: DeployPreviewContentIssue & { mismatch: number; missing: number; extra: number };
  hasSceneAnchor: DeployPreviewContentIssue & { mismatch: number; missing: number };
}

export interface DeployPreviewTarget {
  baseline: string | null;
  deployedAt?: string;
  lastMode?: string;
  hint?: string;
  diff?: DeployPreviewDiff | null;
  hints?: string[];
  /** 内容体检结果；无基线时为 null */
  content?: DeployPreviewContent | null;
  /** 部署清单：解释基线来源与向量是否需要整表重写 */
  manifest?: {
    source?: 'graph' | 'file' | 'missing' | string;
    embeddingKey?: string;
    model?: string;
    dim?: number;
    rewriteAll?: boolean;
    rewriteReason?: string;
  };
}

export interface DeployPreviewResult {
  asset: string;
  version: string;
  activeVersion?: string;
  targets: Record<string, DeployPreviewTarget>;
  note?: string;
}

/** 增量预演：只算差异不写库，用于让用户「知情地选」全量还是增量 */
export function fetchDeployPreview(
  asset: string,
  opts?: { version?: string; targets?: string[] }
): Promise<DeployPreviewResult> {
  const qs = new URLSearchParams({ asset });
  if (opts?.version) qs.set('version', opts.version);
  if (opts?.targets?.length) qs.set('targets', opts.targets.join(','));
  return get(`/deploy-preview?${qs.toString()}`);
}

/** 部署目标清单（含 available；配置读 NEO4J_DEPLOY_URL / NEO4J_SSH_* / HUGEGRAPH_DEPLOY_* / MILVUS_*） */
export function fetchDeployTargets(): Promise<{ targets: DeployTargetInfo[] }> {
  return get('/deploy-targets');
}

/** 一键同步部署到图数据库（发布版本 → 树结构+场景向量一体导入；异步执行，返回 deployId 供轮询） */
export function deployGraph(
  asset: string,
  version: string,
  targets: string[],
  opts?: { mode?: DeployMode }
): Promise<{
  status: string;
  deployId: string;
  asset: string;
  version: string;
  graphId: string;
  targets: string[];
  mode?: DeployMode;
  baselines?: Record<string, string | null>;
}> {
  return post('/deploy-graph', {
    asset, version, targets,
    mode: opts?.mode || 'full',
  });
}

/** 部署进度查询（deployId 缺省查该资产最新一条） */
export function fetchDeployProgress(asset: string, deployId?: string): Promise<DeployGraphProgress> {
  const qs = new URLSearchParams({ asset });
  if (deployId) qs.set('deployId', deployId);
  return get(`/deploy-progress?${qs.toString()}`);
}

// ── 资产管理端点（图谱管理页） ──

/** 模板库条目（注册资产时直接选择模板） */
export interface TemplateLibraryItem {
  /** 模板文件 key（文件名去扩展名），注册时作为 templateKey 回传 */
  key: string;
  file: string;
  templateId?: string;
  name?: string;
  version?: string;
  description?: string;
  nodeTypeCount?: number;
  edgeTypeCount?: number;
  defaultLayout?: string;
  /** 模板解析失败时存在，前端禁用该项 */
  error?: string;
}

/** 模板库清单（扫描 graph-builder-templates） */
export function listTemplates(): Promise<{ templates: TemplateLibraryItem[] }> {
  return get<{ templates: TemplateLibraryItem[] }>('/templates');
}

/** 注册资产：从模板库选择模板或上传模板 JSON */
export function registerAsset(payload: {
  assetId: string;
  name?: string;
  description?: string;
  template?: GraphTemplate;
  templateKey?: string;
  copyFrom?: string;
}): Promise<{ assetId: string; name: string; created: boolean }> {
  return post('/assets', payload);
}

/** 更新资产元数据（内置资产写入覆盖元数据） */
export function updateAsset(assetId: string, meta: { name?: string; description?: string }): Promise<{ assetId: string; updated: boolean }> {
  return patch(`/assets/${encodeURIComponent(assetId)}`, meta);
}

/** 删除自建资产（内置资产后端拒绝） */
export function deleteAsset(assetId: string): Promise<{ assetId: string; deleted: boolean }> {
  return del(`/assets/${encodeURIComponent(assetId)}`);
}

/** 回滚：切换 active 版本指针（manifest 记录回滚事件，历史不重写） */
export function setActiveVersion(assetId: string, version: string): Promise<{ assetId: string; activeVersion: string; previous: string | null }> {
  return put(`/assets/${encodeURIComponent(assetId)}/active`, { version });
}

/** 发布版本回滚为草稿（覆盖当前草稿，旧草稿进草稿历史）：之后可对草稿做质检与增强 */
export function rollbackVersionToDraft(
  assetId: string,
  version: string,
): Promise<{ assetId: string; version: string; saved: boolean; stats: { nodes: number; edges: number } }> {
  return post(`/assets/${encodeURIComponent(assetId)}/versions/${encodeURIComponent(version)}/to-draft`, {});
}

/** 放弃草稿（未发布内容不可恢复） */
export function discardDraft(assetId: string): Promise<{ assetId: string; discarded: boolean; hadDraft: boolean }> {
  return del(`/assets/${encodeURIComponent(assetId)}/draft`);
}

/** 删除历史版本（active 版本后端拒绝） */
export function deleteVersion(assetId: string, version: string): Promise<{ assetId: string; version: string; deleted: boolean; remaining: number }> {
  return del(`/assets/${encodeURIComponent(assetId)}/versions/${encodeURIComponent(version)}`);
}

// ── SSE 流式审核 ──

export interface AuditStreamEvent {
  type: 'progress' | 'findings' | 'merged' | 'done' | 'warning' | 'error';
  current?: number;
  total?: number;
  step?: string;
  batch?: number;
  deterministic?: AuditFinding[];
  semantic?: AuditFinding[];
  message?: string;
  summary?: {
    nodes: number;
    edges: number;
    deterministic: number;
    semantic: number;
    batches: number;
    coverage: string;
  };
}

export interface AuditStreamCallbacks {
  onProgress?: (current: number, total: number, step: string) => void;
  onFindings?: (deterministic: AuditFinding[], semantic: AuditFinding[], batch: number) => void;
  onMerged?: (deterministic: AuditFinding[], semantic: AuditFinding[]) => void;
  onDone?: (summary: AuditStreamEvent['summary']) => void;
  onWarning?: (message: string) => void;
  onError?: (message: string) => void;
}

/**
 * SSE 流式审核：通过 fetch + ReadableStream 接收逐批审核结果。
 * 会话建图移除后这条端点挪到 `/api/org-graph/audit-stream`，不再挂在 builder-agent 前缀下。
 */
export async function streamAuditGraph(
  asset: string,
  document: GraphDocument,
  callbacks: AuditStreamCallbacks,
): Promise<void> {
  const requestId = newRequestId();
  const startedAt = Date.now();
  const headers: Record<string, string> = { 'Content-Type': 'application/json', Accept: 'text/event-stream', 'X-Request-Id': requestId };

  let res: Response;
  try {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 300_000);
    log.debug('流式审核请求发出', { requestId, nodes: (document.nodes || []).length });
    res = await fetch(`${BASE}/audit-stream`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ asset, document }),
      cache: 'no-store',
      signal: controller.signal,
    });
    clearTimeout(timer);
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') {
      log.warn('流式审核超时', { requestId, durationMs: Date.now() - startedAt });
      throw new Error('审核超时（300 秒），请缩小图谱规模后重试');
    }
    log.error('流式审核请求失败', { requestId, durationMs: Date.now() - startedAt, error: e });
    throw new Error('审核服务连接失败，请确认后端已启动');
  }

  if (!res.ok) {
    const json = await res.json().catch(() => ({}));
    const msg = json.detail?.message || json.detail || json.message || `HTTP ${res.status}`;
    log.error('流式审核接口返回失败', { requestId, status: res.status, message: msg });
    throw new Error(msg);
  }

  const reader = res.body!.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });

      const lines = buffer.split('\n');
      buffer = lines.pop() || '';

      for (const line of lines) {
        if (!line.startsWith('data: ')) continue;
        const data = line.slice(6).trim();
        if (!data) continue;
        let event: AuditStreamEvent;
        try {
          event = JSON.parse(data);
        } catch {
          continue;
        }
        switch (event.type) {
          case 'progress':
            callbacks.onProgress?.(event.current || 0, event.total || 0, event.step || '');
            break;
          case 'findings':
            callbacks.onFindings?.(event.deterministic || [], event.semantic || [], event.batch || 0);
            break;
          case 'merged':
            callbacks.onMerged?.(event.deterministic || [], event.semantic || []);
            break;
          case 'done':
            callbacks.onDone?.(event.summary);
            break;
          case 'warning':
            callbacks.onWarning?.(event.message || '');
            break;
          case 'error':
            callbacks.onError?.(event.message || '审核失败');
            break;
        }
      }
    }
  } finally {
    reader.releaseLock();
  }
}
