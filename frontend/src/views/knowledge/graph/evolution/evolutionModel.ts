/**
 * 图谱进化前端纯函数层 — #213。
 *
 * 为什么独立成文件：这是从上游 rsiTaskOverviewModel.ts / rsiRunSummary.ts 学到的
 * 最有价值的一点——把"该显示什么"从组件里抽出来变成可单测的纯函数，组件只负责
 * 渲染。我方后端已经是这个风格（summarizeRun 是纯函数），前端对齐。
 *
 * 三条铁律（违反即重演上游/我方历史翻车）：
 *  1. 不含任何阈值判断。verdict / 达标与否一律来自后端，本文件只整形与归类颜色，
 *     绝不出现 `if (net >= 2)` 一类逻辑（《质检测评对比报告》§2.1 明令）。
 *  2. 不含 stopReason→中文映射。停止原因措辞用后端 stopExplain 逐字渲染；本文件
 *     只把 stopReason 归到三种颜色 tone，不产出任何文案。
 *  3. 不含域常量。旋钮范围、8 个图谱动作、可提案算子全部来自 capabilities 下发，
 *     本文件只消费，不复制第二份（#205 大小写漂移教训）。
 */
import type {
  EvolveCapabilities,
  EvolveGenerationFrame,
  EvolveStageSwitchFrame,
  EvolveCandidateFrame,
  EvolveUnproposableFrame,
  EvolveEvidence,
} from '@/api/graph-builder/evolution';

/** TDesign tag 的 theme 取值。本文件只产出颜色归类，不产出文案。 */
export type TagTheme = 'default' | 'primary' | 'success' | 'warning' | 'danger';

/* ==========================================================================
 * 图谱动作覆盖条：camelCase ↔ snake_case 归一化
 *
 * capabilities.graphActions 的键是 camelCase（scopeIn / scopeOut），而
 * proposableGraphOps 是 snake_case（scope_out）。直接 includes(key) 永远匹配
 * 不上 scope_out——这正是 #205「混合大小写人类标签 vs 小写字面量」漂移在前后端
 * 边界的重演。归一化必须是显式纯函数且带单测，否则覆盖条会静默少算一个算子。
 * ========================================================================== */

/** 把 camelCase 算子键归一化为 snake_case（scopeOut→scope_out，a1→a1）。 */
export function normalizeGraphOp(op: string): string {
  return String(op ?? '')
    .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
    .toLowerCase();
}

export interface GraphActionItem {
  /** capabilities.graphActions 的原始键（camelCase）。 */
  key: string;
  /** 归一化后的算子名（snake_case），用于与 proposableGraphOps 比对。 */
  op: string;
  /** 后端下发的人类标签串，逐字渲染。 */
  label: string;
  /** 该算子本轮是否可被确定性提案器搜索。 */
  proposable: boolean;
}
export interface GraphActionCoverage {
  total: number;
  proposableCount: number;
  items: GraphActionItem[];
}

/**
 * 计算动作空间覆盖条（设计文档 §5.2 ⑦：8 个动作里本轮可搜 2 个）。
 * caps 为 null（尚未加载）时返回空覆盖，组件渲染占位而非崩溃。
 */
export function graphActionCoverage(caps: EvolveCapabilities | null): GraphActionCoverage {
  const actions = caps?.graphActions ?? {};
  const proposable = new Set((caps?.proposableGraphOps ?? []).map(normalizeGraphOp));
  const items: GraphActionItem[] = Object.entries(actions).map(([key, label]) => {
    const op = normalizeGraphOp(key);
    return { key, op, label: String(label ?? ''), proposable: proposable.has(op) };
  });
  return {
    total: items.length,
    proposableCount: items.filter((i) => i.proposable).length,
    items,
  };
}

/* ==========================================================================
 * 决策卡：一个纯函数吃若干布尔量，吐"下一步该做什么"
 * （学上游 taskOverview()，但 label/hint 走 i18n 而非硬编码中文）
 * ========================================================================== */

export type NextStatus =
  | 'running'        // 有运行进行中 → 看进展
  | 'noDataset'      // 未派生题库 → 派生
  | 'noBaseline'     // 有题库无基线 → 启动运行测基线
  | 'staleBaseline'  // 基线对应的图谱版本已变 → 重新评测
  | 'pending'        // 有统计上可采纳候选待人工审阅 → 审阅证据
  | 'idle';          // 其余 → 配置新一轮
export interface NextStep {
  status: NextStatus;
  /** 建议动作（组件据此高亮对应按钮），与 status 一一对应。 */
  action: 'watch' | 'derive' | 'measure' | 'remeasure' | 'review' | 'configure';
}

/**
 * 决策卡派生。优先级即设计文档 §5.2 ①：running > !hasDataset > !hasBaseline
 * > !baselineCurrent > pendingCount>0 > idle。顺序本身是被测对象——把 running
 * 判断下移会让"运行中但未派生新题库"误报成 noDataset，这是变异测试的注入点。
 */
export function evolutionNextStep(v: {
  running: boolean;
  hasDataset: boolean;
  hasBaseline: boolean;
  baselineCurrent: boolean;
  pendingCount: number;
}): NextStep {
  if (v.running) return { status: 'running', action: 'watch' };
  if (!v.hasDataset) return { status: 'noDataset', action: 'derive' };
  if (!v.hasBaseline) return { status: 'noBaseline', action: 'measure' };
  if (!v.baselineCurrent) return { status: 'staleBaseline', action: 'remeasure' };
  if (v.pendingCount > 0) return { status: 'pending', action: 'review' };
  return { status: 'idle', action: 'configure' };
}

/* ==========================================================================
 * 颜色归类：只产出 tone，绝不产出文案、绝不改判定
 * ========================================================================== */

/**
 * 停止原因 → 颜色（设计文档 §5.2 ⑤的三类归组）。文案用后端 stopExplain，
 * 这里只决定 tag 颜色。未知原因归 default（如实，不编造）。
 */
export function stopReasonTone(reason: string | null | undefined): TagTheme {
  switch (reason) {
    case 'goal_reached':
    case 'gate_passed':
      return 'success';
    case 'metric_budget':
    case 'max_generations':
    case 'stages_exhausted':
    case 'no_improvement':
      return 'warning';
    case 'baseline_invalid':
    case 'error':
      return 'danger';
    case 'user_stop':
    case 'model_decision':
    default:
      return 'default';
  }
}

/**
 * 候选 verdict → 颜色。verdict 文本逐字渲染后端串，这里只归类：
 * 最高判定 statistically_adoptable 给 success（注意：统计上可采纳 ≠ 已采纳，
 * adoption 恒 null，组件不得据此渲染任何"采纳"动作）；regressed 给 danger；
 * 其余（duplicate/no_effect/evidence_insufficient/...）中性。未知归 default。
 */
export function verdictTone(verdict: string | null | undefined): TagTheme {
  switch (verdict) {
    case 'statistically_adoptable':
      return 'success';
    case 'regressed':
      return 'danger';
    default:
      return 'default';
  }
}

/** 运行 status → 颜色（deriving/running 进行中，done 成功，stopped 中性，failed 错误）。 */
export function runStatusTone(status: string | null | undefined): TagTheme {
  switch (status) {
    case 'done':
      return 'success';
    case 'failed':
      return 'danger';
    case 'running':
    case 'deriving':
      return 'primary';
    case 'stopped':
    default:
      return 'default';
  }
}

/* ==========================================================================
 * 代次流整形：generation 的 start/selected 两帧按 gen 合并，stage_switch 插桥接条
 * ========================================================================== */

export interface GenerationFlowItem {
  kind: 'generation';
  gen: number;
  stage?: string;
  channel?: string;
  /** 无 selected 帧 = 该代仍在测量中。 */
  running: boolean;
  proposed: number | null;
  measuredAny: boolean | number | null;
  promoted: number | null;
  improved: boolean | number | null;
  result: string | null;
  noGain: number | null;
  championStrictPct: number | null;
  championProvenance: string | null;
  budget: { calls?: number; remaining?: number } | null;
}
export interface StageSwitchFlowItem {
  kind: 'stage_switch';
  gen: number;
  trigger?: string;
  from?: string;
  to?: string;
  /** 后端已组装好的整句，逐字渲染，前端不重组。 */
  detail?: string;
}
export type FlowItem = GenerationFlowItem | StageSwitchFlowItem;

/**
 * 把 poll 响应里的 generations[]（每代 start+selected 两帧）与 stage_switches[]
 * 合并成一条按代升序的竖排流。同一代内 stage_switch 排在 generation 之前
 * （侧车在代开始时检查换阶段，见 evolution-loop.js tryStageSwitch）。
 */
export function shapeGenerationFlow(
  generations: EvolveGenerationFrame[] | null | undefined,
  stageSwitches: EvolveStageSwitchFrame[] | null | undefined,
): FlowItem[] {
  const byGen = new Map<number, EvolveGenerationFrame[]>();
  for (const f of generations ?? []) {
    if (!f || typeof f.gen !== 'number') continue;
    const arr = byGen.get(f.gen);
    if (arr) arr.push(f);
    else byGen.set(f.gen, [f]);
  }
  const items: FlowItem[] = [];
  for (const [gen, frames] of byGen) {
    const selected = frames.find((f) => f.phase === 'selected');
    const start = frames.find((f) => f.phase === 'start');
    const src = selected ?? start ?? frames[0];
    items.push({
      kind: 'generation',
      gen,
      stage: src.stage,
      channel: src.channel,
      running: !selected,
      proposed: selected ? (src.proposed ?? null) : null,
      measuredAny: selected ? (src.measuredAny ?? null) : null,
      promoted: src.promoted ?? null,
      improved: src.improved ?? null,
      result: src.result ?? null,
      noGain: src.noGain ?? null,
      championStrictPct: src.championStrictPct ?? null,
      championProvenance: src.championProvenance ?? null,
      budget: src.budget ?? null,
    });
  }
  for (const f of stageSwitches ?? []) {
    if (!f || typeof f.gen !== 'number') continue;
    items.push({
      kind: 'stage_switch',
      gen: f.gen,
      trigger: f.trigger,
      from: f.from,
      to: f.to,
      detail: f.detail,
    });
  }
  const weight = (it: FlowItem) => (it.kind === 'stage_switch' ? 0 : 1);
  return items.sort((a, b) => a.gen - b.gen || weight(a) - weight(b));
}

/* ==========================================================================
 * 收敛轨迹（#240）：把代次流里后端已给的 championStrictPct 排成逐代序列
 *
 * 只做两件事：① 挑出有有效数值的 generation 帧（running 中的代没有 selected 帧，
 * championStrictPct 为 null，如实跳过而不是补 0——补 0 会画出一条假的暴跌线）；
 * ② 算相邻两点的百分点差。
 *
 * 铁律边界：deltaVsPrev 只是「相邻两代的算术差」，不含任何阈值判断；它的符号
 * 交给 deltaClass 归类颜色，达标与否一律看后端 verdict。本函数不产出文案。
 * ========================================================================== */

export interface ConvergencePoint {
  gen: number;
  /** 该代结束时的 champion 严格准确率（后端逐字给值，0–100）。 */
  pct: number;
  /** 与上一个有效点的百分点差；首个点为 null（没有「上一代」可比）。 */
  deltaVsPrev: number | null;
}

/**
 * 代次流 → 收敛轨迹。入参须是 shapeGenerationFlow 的输出（已按 gen 升序）；
 * 本函数不再排序，只做筛选与相邻差，保持「整形不重排」的单一职责。
 */
export function shapeConvergence(flow: FlowItem[] | null | undefined): ConvergencePoint[] {
  const pts: ConvergencePoint[] = [];
  for (const it of flow ?? []) {
    if (!it || it.kind !== 'generation') continue;
    const pct = it.championStrictPct;
    // null / 非有限 = 该代没有可信 champion 值，跳过（不猜、不补 0）
    if (typeof pct !== 'number' || !Number.isFinite(pct)) continue;
    const prev = pts.length ? pts[pts.length - 1].pct : null;
    pts.push({
      gen: it.gen,
      pct,
      deltaVsPrev: prev == null ? null : Number((pct - prev).toFixed(2)),
    });
  }
  return pts;
}

/* ==========================================================================
 * 候选表整形：被拒候选保留并显示后端原因，不做"只看通过"过滤
 * ========================================================================== */

export interface CandidateRow {
  gen: number;
  branchId: string;
  stage?: string;
  channel?: string;
  armKey: string | null;
  label: string | null;
  status?: string;
  verdict: string | null;
  reason: string | null;
  strictPct: number | null;
  deltaVsBaseline: number | null;
  fixed: number | null;
  broken: number | null;
  votes: number | null;
}

/**
 * 候选帧 → 表行。sortBy='gen'（默认）按代升序、同代按 branchId；'delta' 按
 * Δvs基线降序（改进多的在前），null 排末尾。被拒候选一律保留（隐藏失败会让
 * 用户以为搜索没努力），verdict/reason 逐字来自后端。
 */
export function shapeCandidateRows(
  candidates: EvolveCandidateFrame[] | null | undefined,
  sortBy: 'gen' | 'delta' = 'gen',
): CandidateRow[] {
  const rows: CandidateRow[] = (candidates ?? [])
    .filter((c) => c && typeof c === 'object')
    .map((c) => ({
      gen: typeof c.gen === 'number' ? c.gen : 0,
      branchId: String(c.branchId ?? ''),
      stage: c.stage,
      channel: c.kind ?? c.stage,
      armKey: c.armKey ?? null,
      label: c.label ?? null,
      status: c.status,
      verdict: c.verdict ?? null,
      reason: c.reason ?? null,
      strictPct: c.strictPct ?? null,
      deltaVsBaseline: c.deltaVsBaseline ?? null,
      fixed: c.fixed ?? null,
      broken: c.broken ?? null,
      votes: c.votes ?? null,
    }));
  if (sortBy === 'delta') {
    rows.sort((a, b) => {
      const av = a.deltaVsBaseline;
      const bv = b.deltaVsBaseline;
      if (av == null && bv == null) return a.gen - b.gen;
      if (av == null) return 1;
      if (bv == null) return -1;
      return bv - av || a.gen - b.gen;
    });
  } else {
    rows.sort((a, b) => a.gen - b.gen || a.branchId.localeCompare(b.branchId));
  }
  return rows;
}

/* ==========================================================================
 * 候选表信息密度（#241）：量级条宽度 + 同原因续行判定
 *
 * 两者都是纯几何/纯比较，不含任何阈值判断：
 *  - magnitudePct 只把「值占本轮最大量级的比例」换算成 0–100 的条宽，
 *    正负号交给 deltaClass 决定颜色，本函数不看符号含义；
 *  - reasonContinuity 只比较「与上一行是否同一个后端 reason 串」，
 *    相同 = 视觉续行（省略分隔、缩进对齐），不同 = 分组起点。
 *    reason 逐字来自后端，本函数不翻译、不归类、不合并。
 * ========================================================================== */

/**
 * 量级条宽度百分比。max<=0 或非有限 → 0（没有可比量级时不画条，不猜）。
 * value 非有限 → 0。结果夹在 [0,100]，保留两位小数由 CSS 无差别渲染。
 */
export function magnitudePct(value: number | null | undefined, max: number | null | undefined): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return 0;
  if (typeof max !== 'number' || !Number.isFinite(max) || max <= 0) return 0;
  const pct = (Math.abs(value) / max) * 100;
  if (!Number.isFinite(pct)) return 0;
  return Math.min(100, Math.max(0, pct));
}

/**
 * 逐行「与上一行同 reason」标记（供表格做视觉分组：同组续行不画分隔）。
 * 只在 reason 非空时才算同组——两条都为 null 的候选不是「同一原因」，
 * 把它们连成一组会制造不存在的关联。顺序即入参数组顺序（已由 sortBy 决定）。
 */
export function reasonContinuity(rows: Array<{ reason: string | null }> | null | undefined): boolean[] {
  const out: boolean[] = [];
  const list = rows ?? [];
  for (let i = 0; i < list.length; i += 1) {
    const cur = list[i]?.reason ?? null;
    const prev = i > 0 ? (list[i - 1]?.reason ?? null) : null;
    out.push(i > 0 && cur != null && cur === prev);
  }
  return out;
}

/* ==========================================================================
 * ceiling 语义分歧：单模式判不可达，joint 不判（动作空间是并集，单模式界严重低估）
 * ========================================================================== */

export interface CeilingView {
  basis: string;
  pct: number | null;
  why: string;
  /** 单模式且 goalUnreachable 时为 true；joint 恒 false（设计文档 §5.2 ⑦）。 */
  showUnreachable: boolean;
  /** joint 模式恒 true：显示"并集低估，不作不可达判定"说明。 */
  jointCaveat: boolean;
  /** no-actionable-mode / unknowable / 不可达 → warning，其余 default。 */
  tone: TagTheme;
}

/**
 * 解析 ceiling 的呈现语义。ceiling 来自 baseline 帧的 goalProgress.ceiling
 * （{pct, basis, why}），goalUnreachable 来自 evidence.run。
 */
export function resolveCeiling(opts: {
  mode: string;
  goalUnreachable?: boolean | null;
  ceiling?: { pct: number | null; basis: string; why?: string } | null;
}): CeilingView {
  const basis = opts.ceiling?.basis ?? 'unknown';
  const pct = opts.ceiling?.pct ?? null;
  const why = opts.ceiling?.why ?? '';
  const isJoint = opts.mode === 'joint';
  const showUnreachable = !isJoint && opts.goalUnreachable === true;
  const jointCaveat = isJoint;
  let tone: TagTheme = 'default';
  if (basis === 'no-actionable-mode' || basis === 'unknowable') tone = 'warning';
  else if (showUnreachable) tone = 'warning';
  return { basis, pct, why, showUnreachable, jointCaveat, tone };
}

/* ==========================================================================
 * 采纳链：四段，②写路径门禁未实现 → 链恒停 pending_external_gates
 * （设计文档 §6.2；P0 没有任何可执行采纳动作，只能导出证据包）
 * ========================================================================== */

export type ChainState = 'passed' | 'blocked' | 'waiting' | 'notRun';
export interface ChainSegment {
  /** i18n 子键：stable / externalGates / confirmation / humanAuth。 */
  key: 'stable' | 'externalGates' | 'confirmation' | 'humanAuth';
  state: ChainState;
}

/**
 * 采纳链四段状态。hasAdoptable = 是否存在 statistically_adoptable 候选
 * （= stable+confirmation 双门禁已过，见 stopExplain.gate_passed）。
 * ② externalGates 恒 blocked（写路径门禁 P1-b 才实现）；④ humanAuth 恒 waiting。
 * 因此整链恒停 pending_external_gates，组件必须明写未实现说明，不得显示成"等待中"。
 */
export function adoptionChainState(hasAdoptable: boolean): ChainSegment[] {
  return [
    { key: 'stable', state: hasAdoptable ? 'passed' : 'notRun' },
    { key: 'externalGates', state: 'blocked' },
    { key: 'confirmation', state: hasAdoptable ? 'passed' : 'notRun' },
    { key: 'humanAuth', state: 'waiting' },
  ];
}

/* ==========================================================================
 * unproposable 聚合：按 reason 合并 caseCount（设计文档 §5.2 ⑦）
 * ========================================================================== */

export interface UnproposableGroup {
  reason: string;
  caseCount: number;
  actions: string[];
}

/** 把逐条 unproposable 帧按 reason 聚合，actions 取并集（去重保序）。 */
export function groupUnproposable(
  items: EvolveUnproposableFrame[] | null | undefined,
): UnproposableGroup[] {
  const byReason = new Map<string, UnproposableGroup>();
  for (const u of items ?? []) {
    if (!u || typeof u !== 'object') continue;
    const reason = String(u.reason ?? '');
    const g = byReason.get(reason) ?? { reason, caseCount: 0, actions: [] };
    g.caseCount += typeof u.caseCount === 'number' ? u.caseCount : 0;
    for (const a of u.actions ?? []) {
      if (a && !g.actions.includes(a)) g.actions.push(a);
    }
    byReason.set(reason, g);
  }
  return [...byReason.values()].sort((a, b) => b.caseCount - a.caseCount);
}

/* ==========================================================================
 * 证据包摘要：逐字透传后端 summarizeRun 输出，前端不重组文案
 * ========================================================================== */

export interface EvidenceSummary {
  headline: string;
  stopReason: string;
  stopExplain: string;
  details: string[];
}

/**
 * 从 terminated 帧（evidence）取后端 summarizeRun 的 headline/details/stopExplain，
 * 逐字返回。前端不重新组装任何句子（设计文档 §5.2 ⑤）。无 evidence 返回 null。
 */
export function evidenceSummary(ev: EvolveEvidence | null | undefined): EvidenceSummary | null {
  if (!ev || typeof ev !== 'object') return null;
  const s = ev.summary ?? null;
  return {
    headline: String(s?.headline ?? ''),
    stopReason: String(ev.stopReason ?? s?.stopReason ?? ''),
    stopExplain: String(ev.stopExplain ?? s?.stopExplain ?? ''),
    details: Array.isArray(s?.details) ? (s!.details as string[]).map((d) => String(d)) : [],
  };
}

/* ==========================================================================
 * 格式化（tabular-nums 由 CSS 负责，这里只产出稳定字符串）
 * ========================================================================== */

/** 百分比：95.71 → '95.71%'；null/undefined/NaN → '—'。 */
export function formatPct(v: number | null | undefined): string {
  if (typeof v !== 'number' || !Number.isFinite(v)) return '—';
  return `${v}%`;
}

/** 带符号的百分点差：2.5 → '+2.50pp'；-1.2 → '-1.20pp'；0 → '0.00pp'；null → '—'。 */
export function formatDelta(v: number | null | undefined): string {
  if (typeof v !== 'number' || !Number.isFinite(v)) return '—';
  const sign = v > 0 ? '+' : '';
  return `${sign}${v.toFixed(2)}pp`;
}

/** digest 短显：'sha256:bbc60207…' → 'bbc60207'（前 12 位 hex，去 sha256: 前缀）。 */
export function formatDigest(d: string | null | undefined): string {
  if (!d) return '—';
  return String(d).replace(/^sha256:/, '').slice(0, 12);
}

/** 预算读数：'123 / 300'；任一缺失 → '—'。 */
export function formatBudget(used: number | null | undefined, max: number | null | undefined): string {
  if (typeof used !== 'number' || typeof max !== 'number') return '—';
  return `${used} / ${max}`;
}
