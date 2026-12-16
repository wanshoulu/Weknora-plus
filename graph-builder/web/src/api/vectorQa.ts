/**
 * 向量质检 API 客户端（方案 v0.3 §8.2、§9）：/api/vector-qa/*
 *
 * 写法同 orgGraph.ts 的 request：响应包 {success, data} / {success:false, error:{code, message, details}}。
 * 任务不存在一律 404 VECTOR_QA_TASK_NOT_FOUND。
 */

import { createLogger, newRequestId } from '../utils/logger';

const BASE = '/api/vector-qa';
const DEFAULT_TIMEOUT_MS = 120_000;

const log = createLogger('vector-qa-api');
const SLOW_REQUEST_MS = 5000;

// ── 类型（与 routes/vector-qa.js、tools/vector-qa/* 的输出一致） ──

export type TaskStatus = 'uploaded' | 'configured' | 'embedding' | 'ready' | 'failed' | 'interrupted';
export type RunStatus = 'queued' | 'running' | 'done' | 'failed' | 'cancelled' | 'interrupted';
export type Aggregate = 'max' | 'topkMean' | 'vote';

export interface VectorQaEnv {
  enabled: boolean;
  provider: string | null;
  model: string | null;
  dim: number | null;
}

export interface FieldConfig {
  column: string;
  kind: string;
  separators: string[];
  inLibrary: boolean;
  asQuery: boolean;
}

export interface TaskConfig {
  sheet: string;
  idColumn: string;
  nameColumn: string;
  emptyValues: string[];
  fields: FieldConfig[];
  /** 意图标记列：取值（trim 后）在 intentValues 中的 ID 为意图节点，其余为非意图节点；空 = 不区分（旧任务没有） */
  intentColumn?: string;
  intentValues?: string[];
}

export interface SheetSummary {
  name: string;
  headers: string[];
  rowCount: number;
}

export interface Validation {
  ok: boolean;
  errors: string[];
  warnings: string[];
}

/** 规模表（§4.4，与 v0.1 §3.1 同格式） */
export interface Preview {
  idCount: number;
  withContent: number;
  empty: number;
  single: number;
  textCount: number;
  byKind: Record<string, number>;
  libraryTexts: number;
  queryTexts: number;
  uniqueTexts: number;
  invalidRows: number;
  blankRows: number;
  /** 配置了意图标记列时才有 */
  intent?: IntentSummary;
}

/** 意图节点汇总（按源表与当前意图设置现算） */
export interface IntentSummary {
  column: string;
  values: string[];
  intentIds: number;
  nonIntentIds: number;
  /** 非意图节点的文本条数；字段配置校验不通过（没有抽取结果）时为 null */
  nonIntentTexts: number | null;
  /** 意图标记列各取值的 ID 数，从多到少，最多 20 种；'' 为空值 */
  valueCounts: { value: string; count: number }[];
  distinctValues: number;
}

/** 运行创建时记下的意图快照（开启「排除非意图节点」才有） */
export interface RunIntent {
  column: string;
  values: string[];
  intentIds: number;
  nonIntentIds: number;
  nonIntentTexts: number;
}

export interface Consistency {
  text?: string;
  ok: boolean;
  similarity: number | null;
  rounded: number | null;
  reason?: string | null;
}

export interface EmbeddingMeta {
  provider?: string;
  model?: string;
  configuredDim?: number;
  actualDim?: number;
  uniqueTexts?: number;
  cacheHits?: number;
  fetched?: number;
  segments?: number;
  resumedSegments?: number;
  consistency?: Consistency | null;
  queuedAt?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  error?: string | null;
  done?: number;
}

export interface RunParams {
  aggregate: Aggregate;
  aggregateK: number;
  topK: number;
  libraryFields: string[];
  queryFields: string[];
  useEquivalence: boolean;
  /** 排除非意图节点：既不作查询也不作候选（旧运行没有，即未排除） */
  excludeNonIntent?: boolean;
  minQueries: number | null;
  minTextLength: number;
  thinFields: string[];
  /** 易混淆 ID 对分级阈值（旧运行没有这两个参数） */
  pairWrongRatePct?: number;
  pairLowMarginPct?: number;
  /** 留一法按 ID 体检：准确率不为 0 但低于此百分比 → 准确率偏低（旧运行没有） */
  idLowAccuracyPct?: number;
  /** 离群文本分级：差值 ≥ strong 为明显，≥ medium 为较明显（旧运行没有） */
  outlierStrongGap?: number;
  outlierMediumGap?: number;
}

/** 运行记录里一个查询字段的留一法结果 */
export interface RunHeadlineLoo {
  column: string;
  accuracy: number | null;
  topkRecall: number | null;
  indistinguishableRate: number | null;
  wrong: number;
  /** 全错的 ID 数（早于按 ID 体检的运行没有） */
  zeroIds?: number;
}

export interface RunHeadline {
  /** 库内质检：每个查询字段一份（列内留一法）；早于列内留一法的运行没有，用下面的 accuracy 等 */
  loo?: RunHeadlineLoo[];
  /** 库外评测，以及早于列内留一法的库内质检（跨列） */
  accuracy?: number | null;
  topkRecall?: number | null;
  indistinguishableRate?: number | null;
  wrong?: number;
  duplicates?: number;
  pairsMust?: number;
  pairsSuggest?: number;
  pairsOptional?: number;
  sharedTexts?: number;
  outliers?: number;
  /** 离群文本中「明显」的条数（早于离群文本分级的运行没有） */
  outliersStrong?: number;
  rows?: number;
  positives?: number;
  negatives?: number;
}

export interface RunListItem {
  runId: string;
  type: 'check' | 'evaluate';
  testsetId: string | null;
  status: RunStatus;
  params: RunParams;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  error: string | null;
  /** 排除了非意图节点时的计数（旧运行没有） */
  intent?: RunIntent | null;
  headline: RunHeadline | null;
}

export interface TestsetSummary {
  tsId: string;
  fileName: string;
  sheet: string;
  createdAt: string;
  status: 'embedding' | 'ready' | 'failed' | 'interrupted';
  stats: { rows: number; positives: number; negatives: number; uniqueQueries: number; unknownIds: string[] };
  warnings: string[];
  embedding: { model?: string; cacheHits?: number; fetched?: number; finishedAt?: string } | null;
  error: string | null;
  errorCode?: string;
}

export interface EquivalenceSummary {
  groups: number;
  ids: number;
  fileName: string;
  updatedAt: string;
  warnings: string[];
  /** 任务上：按当前意图设置，开启「排除非意图节点」后仍生效的组数（组内至少 2 个意图节点）；未选意图标记列时没有 */
  intent?: { column: string; values: string[]; effectiveGroups: number };
  /** 运行记录上：本次排除非意图节点后仍生效的组数；未排除时没有 */
  effectiveGroups?: number;
}

/** 按同名生成的等价 ID 候选清单（不保存） */
export interface EquivalenceSuggestion {
  groups: { name: string; ids: string[] }[];
  /** 有 2 个及以上 ID 的同名组数 */
  sameName: number;
  /** 去掉非意图节点后不足 2 个 ID、被跳过的组数 */
  skipped: number;
  droppedIds: number;
  excludeNonIntent: boolean;
  /** 每行一组，可直接作为等价 ID 清单保存 */
  text: string;
}

export interface TaskError {
  code: string;
  message: string;
}

export interface JobProgress {
  queued: boolean;
  position: number;
  cancelling: boolean;
  done?: number;
  total?: number;
  cacheHits?: number;
  fetched?: number;
  segments?: number;
  segmentsDone?: number;
  resumedSegments?: number;
}

export interface TaskActivity {
  embedding: JobProgress | null;
  testsets: (JobProgress & { tsId: string })[];
  runs: { runId: string; queued: boolean; position: number; cancelling: boolean; progress: { done: number; total: number } | null }[];
}

export interface TaskDetail {
  taskId: string;
  name: string;
  fileName: string;
  fileSize: number;
  sha256: string;
  createdAt: string;
  expiresAt: string;
  status: TaskStatus;
  sheets: SheetSummary[];
  suggestedConfig: TaskConfig | null;
  config: TaskConfig | null;
  validation: Validation | null;
  preview: Preview | null;
  embedding: EmbeddingMeta | null;
  runs: RunListItem[];
  testsets: TestsetSummary[];
  equivalence: EquivalenceSummary | null;
  error: TaskError | null;
  activity?: TaskActivity;
}

export interface TaskListItem {
  taskId: string;
  name: string;
  fileName: string;
  fileSize: number;
  status: TaskStatus;
  createdAt: string;
  expiresAt: string;
  error: TaskError | null;
  preview: { idCount: number; textCount: number; uniqueTexts: number } | null;
  embedding: { provider: string; model: string; actualDim: number | null } | null;
  runs: number;
  testsets: number;
}

export interface Dist {
  count: number;
  min: number | null;
  p5: number | null;
  p10: number | null;
  median: number | null;
  p95: number | null;
  max: number | null;
  mean: number | null;
}

export interface Judged {
  queries: number;
  evaluated: number;
  notEvaluable: number;
  correct: number;
  wrong: number;
  indistinguishable: number;
  accuracy: number | null;
  indistinguishableRate: number | null;
  topK: number;
  topkRecall: number | null;
  margin: Dist;
}

export interface NearestCombo {
  key: string;
  label: string;
  evaluated: number;
  misses: number;
  ties: number;
  rate: number | null;
  missQueryIds: number;
  missInvolvedIds: number;
}

/** 一个查询字段的列内留一法：候选为同一列的其他文本 */
export interface LooColumn extends Judged {
  column: string;
  kind: string;
  /** 按本列统计：0 条 → 本列检索不到该 ID；1 条 → 无法做列内留一法 */
  coverage: { ids: number; noQuery: number; singleQuery: number; belowMin: number | null; minQueries: number | null; notEvaluableIds: number };
  /** 按 ID 体检各级的 ID 数（早于按 ID 体检的运行没有） */
  idTiers?: Record<IdTier, number> & { lowAccuracyPct: number };
  /** 误判时正确 ID 排第几：第 2 名 / 第 3～k 名 / k 名以外（同上） */
  wrongByRank?: { second: number; withinTopK: number; beyondTopK: number };
  /** 在等价 ID 中有完全相同文本、已一并留出的查询数（早于这一口径的运行没有） */
  equivalentCopies?: number;
}

export type IdTier = 'zero' | 'low' | 'partial' | 'full' | 'none';
export type LooStatus = 'correct' | 'wrong' | 'indistinguishable' | 'not_evaluable';

/** 留一法逐条查询（/items?check=loo&format=raw） */
export interface LooRow {
  column: string;
  id: string;
  name: string;
  kind: string;
  kinds: string[];
  text: string;
  status: LooStatus;
  statusLabel: string;
  /** 正确 ID 的名次；无法评测为 null */
  rank: number | null;
  correctId: string | null;
  correctScore: number | null;
  correctText: string | null;
  bestOtherId: string | null;
  bestOtherName: string | null;
  bestOtherScore: number | null;
  bestOtherText: string | null;
  margin: number | null;
  topk: { id: string; name: string; score: number; text: string }[];
}

/** 留一法按 ID（/items?check=looById&format=raw）；tier 等字段早于按 ID 体检的运行没有 */
export interface LooByIdRow {
  column: string;
  id: string;
  name: string;
  queries: number;
  evaluated: number;
  correct: number;
  wrong: number;
  indistinguishable: number;
  notEvaluable: number;
  accuracy: number | null;
  meanMargin: number | null;
  tier?: IdTier;
  tierLabel?: string;
  confusedWith?: { id: string; name: string; count: number }[];
}

export type OutlierSeverity = 'strong' | 'medium' | 'mild';

/** 离群文本（/items?check=outliers&format=raw）；severity 等字段早于离群文本分级的运行没有 */
export interface OutlierRow {
  id: string;
  name: string;
  kind: string;
  text: string;
  bestSameText: string;
  bestSameScore: number;
  bestOtherId: string;
  bestOtherName: string;
  bestOtherText: string;
  bestOtherScore: number;
  gap: number;
  severity?: OutlierSeverity;
  severityLabel?: string;
  /** 以它为查询时留一法是否也判错；不是查询或留一法无法评测为 null */
  looWrong?: boolean | null;
}

export interface CheckSummary {
  scale: { items: number; uniqueTexts: number; dim: number; ids: number; idsWithContent: number; libraryItems: number; queryItems: number };
  distribution: {
    intra: Dist;
    inter: Dist;
    interAboveIntraMedian: number;
    method: string;
    histogram: { binWidth: number; from: number; intra: number[]; inter: number[] };
  };
  nearest: NearestCombo[];
  duplicates: { texts: number; ids: number };
  /** 列内留一法，每个查询字段一份；早于列内留一法的运行没有，页面提示重新运行 */
  looColumns?: LooColumn[];
  /** 早于列内留一法的运行：跨列的单份结果 */
  loo?: Judged;
  /** 旧运行没有（当时是 confusable），页面提示重新运行 */
  pairs?: PairsSummary;
  /** strong 等字段早于离群文本分级的运行没有 */
  outliers: {
    count: number;
    evaluated: number;
    strong?: number;
    medium?: number;
    mild?: number;
    strongGap?: number;
    mediumGap?: number;
    inLooWrong?: number;
  };
  /** 早于列内留一法的运行才有 */
  coverage?: { ids: number; noQuery: number; singleQuery: number; belowMin: number | null; minQueries: number | null; looNotEvaluableIds: number };
  text: {
    fieldMissing: Record<string, { missing: number; missingWithContent: number }>;
    thin: { count: number; placeholder: number; sameAsName: number; short: number; fields: string[]; minTextLength: number };
    placeholderXX: { rows: number; texts: number; ids: number };
    textCountHistogram: Record<string, number>;
    textCountByKind: Record<string, Record<string, number>>;
  };
}

export type PairTier = 'must' | 'suggest' | 'optional';

export interface PairsSummary {
  ids: number;
  total: number;
  must: number;
  suggest: number;
  optional: number;
  involvedIds: number;
  sharedTexts: number;
  sharedTextIds: number;
  wrongRatePct: number;
  lowMarginPct: number;
  /** 酌情处理的领先幅度上限（正确查询领先幅度的 lowMarginPct 分位）；未启用或无正确查询为 null */
  lowMarginMax: number | null;
}

/** 一个方向（A→B：A 的查询被判给 B）的统计 */
export interface PairDirection {
  evaluated: number;
  wrong: number;
  indistinguishable: number;
  lowMargin: number;
}

export interface PairEvidence {
  type: 'identical' | 'indistinguishable' | 'wrong' | 'lowMargin';
  typeLabel: string;
  /** 查询来自哪一侧；完全相同文本固定为 A */
  from: 'A' | 'B';
  /** 留一法证据所属的查询列；完全相同文本为 null（旧运行没有） */
  column?: string | null;
  text: string;
  kinds: string[];
  ownText: string | null;
  ownScore: number | null;
  otherText: string | null;
  otherKinds: string[];
  otherScore: number | null;
  margin: number | null;
}

/** 易混淆 ID 对（无向，A 为问题较重的一侧） */
export interface PairRow {
  tier: PairTier;
  tierLabel: string;
  diagnosis: 'identical' | 'indistinguishable' | 'mutual' | 'oneWay' | 'lowMargin';
  diagnosisLabel: string;
  action: string;
  aId: string;
  aName: string;
  aPairs: number;
  bId: string;
  bName: string;
  bPairs: number;
  ab: PairDirection;
  ba: PairDirection;
  identical: number;
  maxRate: number | null;
  conflict: { a: string; b: string; count: number }[];
  evidenceTotal: number;
  evidence: PairEvidence[];
}

export interface RejectionRow {
  threshold: number;
  rejected: number;
  negRejected: number;
  posRejected: number;
  rejectRecall: number | null;
  rejectPrecision: number | null;
  posAcceptedCorrect: number;
  posAccuracy: number | null;
  f1: number | null;
}

export interface EvaluateSummary extends Judged {
  rows: number;
  positives: number;
  negatives: number;
  negativeTop1: Dist | null;
  positiveTop1: Dist | null;
  rejection: { thresholds: number; bestF1: RejectionRow | null } | null;
  rejectScore: string;
  /** 无法评测中、期望 ID 是被排除的非意图节点的样本数（旧运行没有） */
  excludedExpected?: number;
}

export interface RunDetail {
  runId: string;
  type: 'check' | 'evaluate';
  testsetId: string | null;
  status: RunStatus;
  params: RunParams;
  equivalence: EquivalenceSummary | null;
  intent?: (RunIntent & { excludedIds: string[] }) | null;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  error: string | null;
  summary?: CheckSummary | EvaluateSummary;
  detailCounts?: Record<string, number>;
  progress: { done: number; total: number } | null;
  position: number | null;
}

export interface ItemsPage {
  check: string;
  page: number;
  pageSize: number;
  total: number;
  columns: { key: string; label: string }[];
  rows: Record<string, string | number | boolean | null>[];
}

// ── 底层 fetch ──

/** 携带后端错误码的 API 错误；details 为校验明细（如 VECTOR_QA_CONFIG_INVALID 的 validation） */
export class VectorQaApiError extends Error {
  code: string;
  statusCode: number;
  details?: Record<string, unknown>;
  constructor(message: string, code: string, statusCode: number, details?: Record<string, unknown>) {
    super(message);
    this.name = 'VectorQaApiError';
    this.code = code;
    this.statusCode = statusCode;
    this.details = details;
  }
}

function baseHeaders(): Record<string, string> {
  return { Accept: 'application/json' };
}

async function request<T>(method: string, path: string, body?: unknown, timeoutMs: number = DEFAULT_TIMEOUT_MS): Promise<T> {
  const requestId = newRequestId();
  const startedAt = Date.now();
  const headers = baseHeaders();
  headers['X-Request-Id'] = requestId;
  let payload: string | undefined;
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  const controller = new AbortController();
  const timer = timeoutMs > 0 ? setTimeout(() => controller.abort(), timeoutMs) : null;
  let res: Response;
  try {
    res = await fetch(`${BASE}${path}`, { method, headers, body: payload, cache: 'no-store', signal: controller.signal });
  } catch (e) {
    const durationMs = Date.now() - startedAt;
    if (e instanceof DOMException && e.name === 'AbortError') {
      log.warn('请求超时', { requestId, method, path, timeoutMs, durationMs });
      throw new VectorQaApiError(`请求超时（${Math.round(timeoutMs / 1000)} 秒无响应）`, 'VECTOR_QA_TIMEOUT', 0);
    }
    log.error('网络请求失败', { requestId, method, path, durationMs, error: e });
    throw new Error('网络连接失败，请检查 graph-builder 服务是否可用');
  } finally {
    if (timer) clearTimeout(timer);
  }
  const json = await res.json().catch(() => ({}));
  const durationMs = Date.now() - startedAt;
  if (!json.success) {
    const message = json.error?.message || json.message || `HTTP ${res.status}`;
    const error = new VectorQaApiError(message, json.error?.code || 'VECTOR_QA_ERROR', res.status, json.error?.details);
    log.error('接口返回失败', { requestId, method, path, status: res.status, code: error.code, durationMs, message: message });
    throw error;
  }
  if (durationMs >= SLOW_REQUEST_MS) log.warn('慢请求', { requestId, method, path, status: res.status, durationMs });
  else log.debug('请求完成', { requestId, method, path, status: res.status, durationMs });
  return json.data as T;
}

/** 下载（CSV）：取 blob，文件名取 Content-Disposition 的 filename* */
async function download(path: string, fallbackName: string): Promise<void> {
  const res = await fetch(`${BASE}${path}`, { method: 'GET', headers: baseHeaders(), cache: 'no-store' });
  if (!res.ok) {
    const j = await res.json().catch(() => ({}));
    throw new VectorQaApiError(j?.error?.message || `HTTP ${res.status}`, j?.error?.code || 'VECTOR_QA_ERROR', res.status);
  }
  const cd = res.headers.get('Content-Disposition') || '';
  const m = cd.match(/filename\*=UTF-8''([^;]+)/);
  const fileName = m ? decodeURIComponent(m[1]) : fallbackName;
  const url = URL.createObjectURL(await res.blob());
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  a.click();
  URL.revokeObjectURL(url);
}

async function fileToBase64(file: File): Promise<string> {
  const bytes = new Uint8Array(await file.arrayBuffer());
  let binary = '';
  for (let i = 0; i < bytes.byteLength; i += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(binary);
}

const taskPath = (taskId: string) => `/tasks/${encodeURIComponent(taskId)}`;

// ── 接口 ──

export function getEnv(): Promise<VectorQaEnv> {
  return request('GET', '/env');
}

export function listTasks(): Promise<TaskListItem[]> {
  return request('GET', '/tasks');
}

export async function createTask(file: File, name?: string): Promise<{ taskId: string; expiresAt: string; task: TaskDetail }> {
  return request('POST', '/tasks', { fileName: file.name, name, base64: await fileToBase64(file) });
}

export function getTask(taskId: string): Promise<TaskDetail> {
  return request('GET', taskPath(taskId));
}

export function deleteTask(taskId: string): Promise<{ taskId: string; deleted: boolean }> {
  return request('DELETE', taskPath(taskId));
}

/** 保存字段配置（§4）；dryRun 只校验并预览、不保存 */
export function putConfig(taskId: string, config: TaskConfig): Promise<{ task: TaskDetail; validation: Validation; preview: Preview }> {
  return request('PUT', `${taskPath(taskId)}/config`, { config });
}

export function previewConfig(taskId: string, config: TaskConfig): Promise<{ dryRun: true; config: TaskConfig; validation: Validation; preview: Preview | null; intent: IntentSummary | null }> {
  return request('PUT', `${taskPath(taskId)}/config`, { config, dryRun: true });
}

export interface IntentSetting {
  intentColumn: string;
  intentValues: string[];
}

/** 意图设置：向量化后也能改（不影响文本与向量）；intentColumn 为空表示不区分 */
export function putIntent(taskId: string, setting: IntentSetting): Promise<{ task: TaskDetail; validation: Validation; intent: IntentSummary | null }> {
  return request('PUT', `${taskPath(taskId)}/intent`, setting);
}

export function previewIntent(taskId: string, setting: IntentSetting): Promise<{ dryRun: true; validation: Validation; intent: IntentSummary | null }> {
  return request('PUT', `${taskPath(taskId)}/intent`, { ...setting, dryRun: true });
}

export function startEmbed(taskId: string): Promise<{ task: TaskDetail; position: number }> {
  return request('POST', `${taskPath(taskId)}/embed`, {});
}

export function cancelTask(taskId: string): Promise<{ embedding: boolean; testsets: number; runs: number }> {
  return request('POST', `${taskPath(taskId)}/cancel`, {});
}

export function createRun(taskId: string, params: Partial<RunParams>): Promise<{ runId: string; status: RunStatus; position: number }> {
  return request('POST', `${taskPath(taskId)}/runs`, { params });
}

export function getRun(taskId: string, runId: string): Promise<RunDetail> {
  return request('GET', `${taskPath(taskId)}/runs/${encodeURIComponent(runId)}`);
}

/** 明细筛选：q 为关键词（任一列包含），filters 为原始字段精确匹配（f.<key>=<value>） */
function itemsQuery(base: Record<string, string>, q?: string, filters?: Record<string, string>): string {
  const qs = new URLSearchParams(base);
  if (q) qs.set('q', q);
  Object.entries(filters || {}).forEach(([k, v]) => qs.set(`f.${k}`, v));
  return qs.toString();
}

export function getItems(taskId: string, runId: string, check: string, page: number, pageSize: number, q?: string, filters?: Record<string, string>): Promise<ItemsPage> {
  const qs = itemsQuery({ check, page: String(page), pageSize: String(pageSize) }, q, filters);
  return request('GET', `${taskPath(taskId)}/runs/${encodeURIComponent(runId)}/items?${qs}`);
}

/** 原始明细行（含嵌套字段，如 ID 对的证据）；分页与筛选同 getItems */
export function getRawItems<T>(taskId: string, runId: string, check: string, page: number, pageSize: number, q?: string, filters?: Record<string, string>): Promise<Omit<ItemsPage, 'rows'> & { rows: T[] }> {
  const qs = itemsQuery({ check, page: String(page), pageSize: String(pageSize), format: 'raw' }, q, filters);
  return request('GET', `${taskPath(taskId)}/runs/${encodeURIComponent(runId)}/items?${qs}`);
}

export function exportItems(taskId: string, runId: string, check: string, q?: string, filters?: Record<string, string>): Promise<void> {
  const qs = itemsQuery({ check }, q, filters);
  return download(`${taskPath(taskId)}/runs/${encodeURIComponent(runId)}/export?${qs}`, `${check}-${runId}.csv`);
}

export function downloadMatrix(taskId: string): Promise<void> {
  return download(`${taskPath(taskId)}/matrix`, 'similarity-matrix.csv');
}

export async function uploadTestset(taskId: string, file: File): Promise<TestsetSummary & { position: number }> {
  return request('POST', `${taskPath(taskId)}/testsets`, { fileName: file.name, base64: await fileToBase64(file) });
}

export function evaluateTestset(taskId: string, tsId: string, params: Partial<RunParams>): Promise<{ runId: string; status: RunStatus; position: number }> {
  return request('POST', `${taskPath(taskId)}/testsets/${encodeURIComponent(tsId)}/evaluate`, { params });
}

/** 等价 ID 清单：每行一组，组内用 ；,、或空白分隔；空文本表示清除 */
export function putEquivalence(taskId: string, text: string, fileName?: string): Promise<{ equivalence: EquivalenceSummary | null; warnings: string[] }> {
  return request('PUT', `${taskPath(taskId)}/equivalence`, { text, fileName });
}

/** 按同名生成等价 ID 候选清单；excludeNonIntent 时跳过非意图节点 */
export function suggestEquivalence(taskId: string, excludeNonIntent: boolean): Promise<EquivalenceSuggestion> {
  return request('GET', `${taskPath(taskId)}/equivalence/suggest?excludeNonIntent=${excludeNonIntent ? 1 : 0}`);
}

export function cloneTask(taskId: string): Promise<{ taskId: string; expiresAt: string; task: TaskDetail }> {
  return request('POST', `${taskPath(taskId)}/clone`, {});
}
