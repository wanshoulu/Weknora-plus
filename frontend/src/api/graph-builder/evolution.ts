/**
 * 图谱进化（graph-evolution）类型化客户端 — #213 前端接线。
 *
 * 后端契约见 internal/handler/graph_builder_evolution.go（#212）。三个要点决定
 * 了这个文件的形状，写下来免得后人重新踩：
 *
 *  1. 前端不碰 SSE。侧车的 run 生命周期 == 它的 SSE 连接，所以连接由 Go 侧的
 *     goroutine 持有，UI 只 poll `evolve-task/{taskId}`。刷新页面不停 run，
 *     这是设计而非优化（见 StartEvolveRun 注释）。因此这里没有 reader/EventSource。
 *
 *  2. 域（旋钮范围、8 个图谱动作、可提案的 2 个、停止原因措辞）一律来自
 *     `evolve-capabilities` 的逐字代理，前端不复制第二份——#205 已经为
 *     "大小写人类标签 vs 小写字面量" 漂移付过账。本文件只定义形状，不写常量域。
 *
 *  3. 字段名与 Go 的 snapshot() 逐字对齐（task_id / stop_reason / dataset_by_category
 *     / persistence ...），因为 Go 用 gin.H 手写下划线键，不是 camelCase 自动转换。
 *     改这里之前先改 Go，否则 poll 解析静默拿到 undefined。
 */
import { get, post } from '@/utils/request';

const BASE = '/api/v1/graph-builder';

/** GET evolve-capabilities 的逐字代理形状（侧车 tools/evolve-http.js capabilities()）。 */
export interface EvolveKnobDomain {
  /** 枚举型旋钮（strategy / model）的取值集合。 */
  values?: string[];
  /** 数值型旋钮（topK / matchThreshold ...）的闭区间。 */
  min?: number;
  max?: number;
}
export interface EvolveCapabilities {
  knobs: Record<string, EvolveKnobDomain>;
  /** 8 个图谱动作，键是 camelCase（scopeIn/scopeOut），值是人类标签串。 */
  graphActions: Record<string, string>;
  /** 可确定性提案的算子，snake_case（['a1','scope_out']）。 */
  proposableGraphOps: string[];
  /** 可物化写回的算子（proposable 的超集，含 scope_in）。 */
  materializableGraphOps: string[];
  modes: Record<string, { stages: string[] }>;
  defaults: {
    loop?: { maxGenerations?: number; noImproveRounds?: number; candidatesPerGeneration?: number; heldoutFraction?: number; budget?: { maxMetricCalls?: number } };
    votes?: { screeningVotes?: number; stableVotes?: number; confirmationVotes?: number };
    scorer?: { concurrency?: number; allowPaidModel?: boolean; maxQueryChars?: number };
    dataset?: Record<string, unknown>;
  };
  paidModels: string[];
  stopReasons: string[];
  /** 9 条停止原因的后端中文措辞——前端逐字渲染，绝不自建映射表。 */
  stopExplain: Record<string, string>;
  datasetId?: string;
  stableStageStatuses?: string[];
  scorer?: unknown;
}

/** POST evolve-dataset 的派生题库回执（不含 cases，includeCases 默认 false）。 */
export interface EvolveDataset {
  digest: string;
  caseCount: number;
  byCategory?: Record<string, number>;
  bySubcategory?: Record<string, number>;
  summary?: unknown;
}

/** 侧车 SSE 帧被 Go 逐字存进 poll 响应；前端按 type 解析这些原始帧。 */
export interface EvolveBaselineFrame {
  type?: 'baseline';
  strictPct?: number | null;
  rowCount?: number | null;
  confidence?: unknown;
  goalProgress?: {
    target?: number;
    current?: number;
    correct?: number;
    total?: number;
    met?: boolean;
    gapPts?: number;
    missingCases?: number;
    unattributed?: number;
    ceiling?: { pct: number | null; basis: string; why?: string } | null;
    reachable?: boolean;
    summary?: string;
  } | null;
  budget?: { calls?: number; remaining?: number } | null;
}
export interface EvolveAcceptedFrame {
  type?: 'accepted';
  runId?: string;
  mode?: string;
  stages?: string[];
  split?: { train?: number; heldout?: number } | null;
  budget?: { calls?: number; remaining?: number; maxMetricCalls?: number } | null;
  costEstimate?: {
    datasetCases?: number;
    votesPerStableMeasurement?: number;
    votesPerConfirmation?: number;
    maxMetricCalls?: number;
    engineCallsUpperBound?: number;
    note?: string;
  } | null;
  allowPaidModel?: boolean;
}
export interface EvolveGenerationFrame {
  type?: 'generation';
  gen?: number;
  phase?: 'start' | 'selected';
  generationLimit?: number;
  stage?: string;
  channel?: string;
  proposed?: number | null;
  measuredAny?: boolean | number | null;
  promoted?: number | null;
  improved?: boolean | number | null;
  result?: string | null;
  noGain?: number | null;
  championStrictPct?: number | null;
  championProvenance?: string | null;
  budget?: { calls?: number; remaining?: number } | null;
}
export interface EvolveCandidateFrame {
  type?: 'candidate';
  gen?: number;
  branchId?: string;
  stage?: string;
  kind?: string;
  armKey?: string | null;
  label?: string | null;
  status?: string;
  verdict?: string | null;
  reason?: string | null;
  strictPct?: number | null;
  deltaVsBaseline?: number | null;
  fixed?: number | null;
  broken?: number | null;
  votes?: number | null;
  confidence?: unknown;
  claim?: { causeCode?: string; expectedGain?: number } | null;
}
export interface EvolveStageSwitchFrame {
  type?: 'stage_switch';
  gen?: number;
  trigger?: string;
  from?: string;
  to?: string;
  detail?: string;
  forcedExtensionUsed?: boolean;
  generationLimit?: number;
}
export interface EvolveUnproposableFrame {
  type?: 'unproposable';
  gen?: number;
  stage?: string;
  causeCode?: string | null;
  caseCount?: number;
  reason?: string | null;
  actions?: string[];
}
export interface EvolveBudgetFrame {
  type?: 'budget';
  calls?: number;
  remaining?: number;
  reason?: string;
  votesNeeded?: number;
}
export interface EvolveIssueFrame {
  type?: 'error' | string;
  code?: string;
  phase?: string;
  message?: string;
}

/** terminated 帧里的 run 对象（证据包的主体），只声明前端渲染到的字段。 */
export interface EvolveRunEvidenceRun {
  id?: string;
  mode?: string;
  status?: string;
  stopReason?: string | null;
  generations?: number;
  adoption?: null;
  baseline?: { strictPct?: number | null } | null;
  champion?: {
    strictPct?: number | null;
    provenance?: string | null;
    deltaVsBaseline?: number | null;
    graphDigest?: string | null;
  } | null;
  goalUnreachable?: boolean;
  adoptableCandidates?: Array<{ branchId?: string; armKey?: string; verdict?: string }>;
  unproposable?: EvolveUnproposableFrame[];
  coverage?: Record<string, { measuredAttempts?: number; promoted?: number; deadOps?: string[] }>;
  budget?: { calls?: number; remaining?: number } | null;
  fingerprint?: unknown;
}
/** terminated 帧 = P0 证据包，逐字存。summary 来自后端 summarizeRun（纯函数）。 */
export interface EvolveEvidence {
  type?: 'terminated';
  status?: string;
  stopReason?: string | null;
  stopExplain?: string | null;
  adoption?: null;
  scorerStats?: unknown;
  summary?: { headline?: string; stopReason?: string | null; stopExplain?: string; details?: string[] } | null;
  run?: EvolveRunEvidenceRun | null;
}

/** GET evolve-task/{taskId} 的 poll 快照（Go gbEvolveRun.snapshot，逐字下划线键）。 */
export interface EvolveRunState {
  task_id: string;
  run_id: string;
  kb_id: string;
  asset: string;
  mode: string;
  /** deriving | running | done | stopped | failed */
  status: string;
  /** deriving | streaming | terminal */
  stage: string;
  message: string;
  error: string;
  code: string;
  stop_reason: string;
  stop_explain: string;
  allow_paid_model: boolean;
  options: Record<string, unknown>;
  dataset_digest: string;
  dataset_cases: number;
  dataset_by_category: Record<string, number> | null;
  dataset_by_subcategory: Record<string, number> | null;
  dataset_summary: unknown;
  baseline: EvolveBaselineFrame | null;
  budget: EvolveBudgetFrame | null;
  accepted: EvolveAcceptedFrame | null;
  generations: EvolveGenerationFrame[] | null;
  candidates: EvolveCandidateFrame[] | null;
  stage_switches: EvolveStageSwitchFrame[] | null;
  unproposable: EvolveUnproposableFrame[] | null;
  issues: EvolveIssueFrame[] | null;
  truncated: boolean;
  events_seen: number;
  last_event_type: string;
  started_at: string;
  updated_at: string;
  ended_at: string | null;
  /** 恒为 'memory_only'：P0 运行记录仅存于服务内存，应用重启后丢失。前端必须披露。 */
  persistence: string;
  /** 仅当 include_evidence=true 时出现。 */
  evidence?: EvolveEvidence | null;
}

/** GET evolve-runs 列表项（Go gbEvolveRun.listItem，紧凑形状）。 */
export interface EvolveRunListItem {
  task_id: string;
  run_id: string;
  kb_id: string;
  mode: string;
  status: string;
  stop_reason: string;
  stop_explain: string;
  dataset_digest: string;
  dataset_cases: number;
  candidates: number;
  generations: number;
  allow_paid_model: boolean;
  has_evidence: boolean;
  started_at: string;
  updated_at: string;
  ended_at: string | null;
  persistence: string;
}

/** evolve-start 的 202 回执。run_id 此刻为空，由 accepted 帧补，poll 拾取。 */
export interface EvolveStartResult {
  task_id: string;
  status: string;
  mode: string;
  dataset_digest: string;
  dataset_cases: number;
  dataset_by_category: Record<string, number> | null;
  dataset_by_subcategory: Record<string, number> | null;
  dataset_summary: unknown;
  run_id: string;
  persistence: string;
}

/** evolve-start 请求体。mode 必填；其余旋钮留空则由侧车 normalizeRunOptions 取默认。 */
export interface EvolveStartOptions {
  mode: 'graph' | 'engine' | 'joint' | string;
  goal?: { metric?: string; target?: number };
  policy?: Record<string, unknown>;
  maxGenerations?: number;
  noImproveRounds?: number;
  candidatesPerGeneration?: number;
  heldoutFraction?: number;
  budget?: { maxMetricCalls?: number };
  parentPolicy?: string;
  allowPaidModel?: boolean;
  /** 绑定派生时的 digest；与启动时重派生的不一致，Go 拒绝启动（防静默不可比）。 */
  datasetDigest?: string;
}

/** GET evolve-capabilities：域下发，前端只渲染不复制。 */
export async function fetchEvolveCapabilities(kbId: string): Promise<EvolveCapabilities> {
  const res = await get<{ success?: boolean; data?: EvolveCapabilities }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-capabilities`,
    { timeout: 30000 },
  );
  if (!res?.data || typeof res.data !== 'object') {
    throw new Error('invalid evolve capabilities payload');
  }
  return res.data;
}

/** POST evolve-dataset：从当前草稿图谱派生题库，回显 digest（绑定题库与图谱版本）。 */
export async function deriveEvolveDataset(
  kbId: string,
  opts: { includeCases?: boolean; topK?: number; datasetId?: string } = {},
): Promise<EvolveDataset> {
  const res = await post<{ success?: boolean; data?: EvolveDataset }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-dataset`,
    { ...opts },
    { timeout: 60000 },
  );
  const data = res?.data;
  if (!data || typeof data.digest !== 'string') {
    throw new Error('invalid evolve dataset payload');
  }
  return data;
}

/** POST evolve-start：派生题库 + 注册任务 + 后台起流，立即返回 task_id（202）。 */
export async function startEvolveRun(
  kbId: string,
  opts: EvolveStartOptions,
): Promise<EvolveStartResult> {
  const res = await post<{ success?: boolean; data?: EvolveStartResult }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-start`,
    { ...opts },
    { timeout: 60000 },
  );
  if (!res?.data?.task_id) {
    throw new Error('invalid evolve start payload');
  }
  return res.data;
}

/**
 * GET evolve-task/{taskId}：poll 一次运行。include_evidence=true 时附带完整证据包
 * （terminated 帧逐字），用于摘要视图与导出；运行中默认 false 以保持响应小。
 */
export async function pollEvolveRun(
  kbId: string,
  taskId: string,
  includeEvidence = false,
): Promise<EvolveRunState> {
  const qs = includeEvidence ? '?include_evidence=true' : '';
  const res = await get<{ success?: boolean; data?: EvolveRunState }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-task/${encodeURIComponent(taskId)}${qs}`,
    { timeout: 20000 },
  );
  if (!res?.data || typeof res.data.status !== 'string') {
    throw new Error('invalid evolve run state payload');
  }
  return res.data;
}

/** GET evolve-runs：本 KB 的运行历史（P0 内存态，进程重启后为空，这是诚实而非故障）。 */
export async function listEvolveRuns(
  kbId: string,
  limit = 50,
): Promise<{ runs: EvolveRunListItem[]; total: number; persistence: string; note?: string }> {
  const res = await get<{ success?: boolean; data?: { runs: EvolveRunListItem[]; total: number; persistence: string; note?: string } }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-runs?limit=${encodeURIComponent(String(limit))}`,
    { timeout: 20000 },
  );
  if (!res?.data || !Array.isArray(res.data.runs)) {
    throw new Error('invalid evolve runs payload');
  }
  return res.data;
}

/** POST evolve-stop：断开上游 SSE 连接（== 侧车的停止信号），幂等。 */
export async function stopEvolveRun(
  kbId: string,
  taskId: string,
): Promise<{ task_id: string; status: string; stop_reason: string; already_ended?: boolean; note?: string }> {
  const res = await post<{ success?: boolean; data?: { task_id: string; status: string; stop_reason: string; already_ended?: boolean; note?: string } }>(
    `${BASE}/kbs/${encodeURIComponent(kbId)}/evolve-stop`,
    { taskId },
    { timeout: 20000 },
  );
  if (!res?.data || typeof res.data.status !== 'string') {
    throw new Error('invalid evolve stop payload');
  }
  return res.data;
}
