import assert from 'node:assert/strict';
import test from 'node:test';

import {
  normalizeGraphOp,
  graphActionCoverage,
  evolutionNextStep,
  stopReasonTone,
  verdictTone,
  runStatusTone,
  shapeGenerationFlow,
  shapeCandidateRows,
  shapeConvergence,
  magnitudePct,
  reasonContinuity,
  resolveCeiling,
  adoptionChainState,
  groupUnproposable,
  evidenceSummary,
  formatPct,
  formatDelta,
  formatDigest,
  formatBudget,
} from './evolutionModel';

/** capabilities 的最小真实形状：键取自线上 GET /evolve/capabilities 实测。 */
const CAPS_FIXTURE = {
  graphActions: {
    relabel: 'graph:relabel_intent_type（重标动作类，实测单叶可 25→100）',
    a1: 'graph:A1 补别名/口语说法',
    a2: 'graph:A2 拉开同族区分度',
    a3: 'graph:A3 补子句模式',
    a4: 'graph:A4 改写意图描述/语义文本',
    a6: 'graph:A6 声明歧义簇与区分规则',
    scopeIn: 'graph:scope_in 补业务限定词',
    scopeOut: 'graph:scope_out 校正排除边界（排除词写错会误伤正确意图）',
  },
  proposableGraphOps: ['a1', 'scope_out'],
} as never;

/* ---------------- 归一化：camelCase ↔ snake_case ---------------- */

test('normalizeGraphOp 把 camelCase 算子键归一为 snake_case，短算子名原样保留', () => {
  assert.equal(normalizeGraphOp('scopeOut'), 'scope_out');
  assert.equal(normalizeGraphOp('scopeIn'), 'scope_in');
  assert.equal(normalizeGraphOp('a1'), 'a1');
  assert.equal(normalizeGraphOp('relabel'), 'relabel');
  assert.equal(normalizeGraphOp(''), '');
});

test('覆盖条按归一化名求交集：scope_out 必须被算作可提案（#205 大小写漂移防线）', () => {
  const cov = graphActionCoverage(CAPS_FIXTURE);
  assert.equal(cov.total, 8);
  assert.equal(cov.proposableCount, 2);
  const byKey = Object.fromEntries(cov.items.map((i) => [i.key, i.proposable]));
  // graphActions 的键是 scopeOut（camelCase），proposableGraphOps 是 scope_out
  // （snake_case）；不归一化就会漏算，覆盖条显示 1/8 而不是真实的 2/8。
  assert.equal(byKey.scopeOut, true);
  assert.equal(byKey.a1, true);
  assert.equal(byKey.scopeIn, false);
  assert.equal(byKey.relabel, false);
  assert.equal(byKey.a2, false);
});

test('capabilities 尚未加载时覆盖条为空而非抛错（组件渲染占位）', () => {
  const cov = graphActionCoverage(null);
  assert.deepEqual(cov, { total: 0, proposableCount: 0, items: [] });
});

/* ---------------- 决策卡优先级 ---------------- */

const RUNNING = { running: true, hasDataset: true, hasBaseline: true, baselineCurrent: true, pendingCount: 0 };

test('决策卡优先级：running 压倒一切（运行中不得报"去派生题库"）', () => {
  assert.deepEqual(evolutionNextStep({ ...RUNNING, hasDataset: false, hasBaseline: false }), {
    status: 'running',
    action: 'watch',
  });
});

test('决策卡：未派生题库 → derive', () => {
  assert.deepEqual(
    evolutionNextStep({ running: false, hasDataset: false, hasBaseline: true, baselineCurrent: true, pendingCount: 3 }),
    { status: 'noDataset', action: 'derive' },
  );
});

test('决策卡：有题库无基线 → measure', () => {
  assert.deepEqual(
    evolutionNextStep({ running: false, hasDataset: true, hasBaseline: false, baselineCurrent: true, pendingCount: 0 }),
    { status: 'noBaseline', action: 'measure' },
  );
});

test('决策卡：基线对应的图谱版本已变 → remeasure（优先于 pending）', () => {
  assert.deepEqual(
    evolutionNextStep({ running: false, hasDataset: true, hasBaseline: true, baselineCurrent: false, pendingCount: 5 }),
    { status: 'staleBaseline', action: 'remeasure' },
  );
});

test('决策卡：有统计上可采纳候选 → review', () => {
  assert.deepEqual(
    evolutionNextStep({ running: false, hasDataset: true, hasBaseline: true, baselineCurrent: true, pendingCount: 1 }),
    { status: 'pending', action: 'review' },
  );
});

test('决策卡：pendingCount 为 0 时不算待审阅 → idle', () => {
  assert.deepEqual(evolutionNextStep({ ...RUNNING, running: false }), { status: 'idle', action: 'configure' });
});

/* ---------------- 颜色归类：只产出 tone，不产出文案 ---------------- */

test('stopReasonTone 三类归组，未知原因归 default（不编造）', () => {
  assert.equal(stopReasonTone('goal_reached'), 'success');
  assert.equal(stopReasonTone('gate_passed'), 'success');
  assert.equal(stopReasonTone('metric_budget'), 'warning');
  assert.equal(stopReasonTone('max_generations'), 'warning');
  assert.equal(stopReasonTone('stages_exhausted'), 'warning');
  assert.equal(stopReasonTone('no_improvement'), 'warning');
  assert.equal(stopReasonTone('baseline_invalid'), 'danger');
  assert.equal(stopReasonTone('error'), 'danger');
  assert.equal(stopReasonTone('user_stop'), 'default');
  assert.equal(stopReasonTone('model_decision'), 'default');
  assert.equal(stopReasonTone('some_new_reason'), 'default');
  assert.equal(stopReasonTone(null), 'default');
  assert.equal(stopReasonTone(undefined), 'default');
});

test('capabilities 下发的 9 个 stopReason 全部有颜色归类（无遗漏）', () => {
  const REASONS = [
    'goal_reached', 'gate_passed', 'stages_exhausted', 'metric_budget', 'user_stop',
    'model_decision', 'no_improvement', 'max_generations', 'baseline_invalid',
  ];
  for (const r of REASONS) {
    assert.notEqual(stopReasonTone(r), undefined, `${r} 未归类`);
  }
  // 归组必须覆盖三类语义色，否则说明映射表退化成常量
  const tones = new Set(REASONS.map(stopReasonTone));
  assert.ok(tones.has('success'));
  assert.ok(tones.has('warning'));
  assert.ok(tones.has('danger'));
});

test('verdictTone：最高判定 statistically_adoptable 给 success，regressed 给 danger，其余中性', () => {
  assert.equal(verdictTone('statistically_adoptable'), 'success');
  assert.equal(verdictTone('regressed'), 'danger');
  assert.equal(verdictTone('duplicate'), 'default');
  assert.equal(verdictTone('no_effect'), 'default');
  assert.equal(verdictTone('evidence_insufficient'), 'default');
  assert.equal(verdictTone('generation_error'), 'default');
  assert.equal(verdictTone(null), 'default');
});

test('runStatusTone 覆盖 poll 的 5 个 status', () => {
  assert.equal(runStatusTone('deriving'), 'primary');
  assert.equal(runStatusTone('running'), 'primary');
  assert.equal(runStatusTone('done'), 'success');
  assert.equal(runStatusTone('stopped'), 'default');
  assert.equal(runStatusTone('failed'), 'danger');
});

/* ---------------- 代次流整形 ---------------- */

test('代次流：同一代 start+selected 两帧合并为一行，selected 优先', () => {
  const flow = shapeGenerationFlow(
    [
      { type: 'generation', gen: 1, phase: 'start', stage: 'engine_knobs', channel: 'engine', proposed: null, measuredAny: null },
      { type: 'generation', gen: 1, phase: 'selected', stage: 'engine_knobs', channel: 'engine', proposed: 4, measuredAny: true, promoted: 1, result: 'improved', noGain: 0, championStrictPct: 60.5, championProvenance: 'promoted' },
    ],
    [],
  );
  assert.equal(flow.length, 1);
  const row = flow[0];
  assert.equal(row.kind, 'generation');
  if (row.kind !== 'generation') throw new Error('unreachable');
  assert.equal(row.running, false);
  assert.equal(row.proposed, 4);
  assert.equal(row.measuredAny, true);
  assert.equal(row.promoted, 1);
  assert.equal(row.result, 'improved');
  assert.equal(row.championStrictPct, 60.5);
});

test('代次流：只有 start 帧 → running=true（测量中，不是假进度）', () => {
  const flow = shapeGenerationFlow(
    [{ type: 'generation', gen: 2, phase: 'start', stage: 'graph_annotations', channel: 'graph', proposed: null }],
    [],
  );
  assert.equal(flow.length, 1);
  const row = flow[0];
  if (row.kind !== 'generation') throw new Error('unreachable');
  assert.equal(row.running, true);
  assert.equal(row.proposed, null);
});

test('代次流：stage_switch 桥接条按代插入，且排在同代 generation 之前', () => {
  const flow = shapeGenerationFlow(
    [
      { type: 'generation', gen: 1, phase: 'selected', proposed: 2, measuredAny: true },
      { type: 'generation', gen: 2, phase: 'selected', proposed: 1, measuredAny: false },
    ],
    [{ type: 'stage_switch', gen: 2, trigger: 'no_improve', from: 'engine_knobs', to: 'graph_annotations', detail: '连续 2 代无净增益，强制换阶段 -> graph_annotations（已追加 1 代保证新阶段至少跑一代）' }],
  );
  assert.deepEqual(flow.map((i) => `${i.kind}:${i.gen}`), ['generation:1', 'stage_switch:2', 'generation:2']);
  const bridge = flow[1];
  if (bridge.kind !== 'stage_switch') throw new Error('unreachable');
  // detail 是后端组装好的整句，必须逐字保留供组件渲染
  assert.match(bridge.detail!, /强制换阶段 -> graph_annotations/);
});

test('代次流：空输入 → 空数组（不是 null，组件可直接 v-for）', () => {
  assert.deepEqual(shapeGenerationFlow(null, null), []);
  assert.deepEqual(shapeGenerationFlow([], []), []);
});

test('代次流：畸形帧（缺 gen）被丢弃而不是产生 NaN 行', () => {
  const flow = shapeGenerationFlow([{ type: 'generation', phase: 'selected' } as never], [{} as never]);
  assert.deepEqual(flow, []);
});

/* ---------------- 候选表整形 ---------------- */

const CANDIDATES = [
  { type: 'candidate', gen: 2, branchId: 'b2', stage: 'graph_annotations', kind: 'graph', armKey: 'a1', verdict: 'statistically_adoptable', reason: null, strictPct: 71.2, deltaVsBaseline: 4.5, fixed: 7, broken: 1, votes: 3 },
  { type: 'candidate', gen: 1, branchId: 'b0', stage: 'engine_knobs', kind: 'engine', armKey: 'matchThreshold', verdict: 'regressed', reason: '净增益为负', strictPct: 62.1, deltaVsBaseline: -4.6, fixed: 2, broken: 9, votes: 3 },
  { type: 'candidate', gen: 1, branchId: 'b1', stage: 'engine_knobs', kind: 'engine', armKey: 'topK', verdict: 'duplicate', reason: 'armKey 已测过', strictPct: null, deltaVsBaseline: null, fixed: null, broken: null, votes: null },
] as never[];

test('候选表默认按代升序、同代按 branchId；被拒候选一律保留', () => {
  const rows = shapeCandidateRows(CANDIDATES, 'gen');
  assert.deepEqual(rows.map((r) => r.branchId), ['b0', 'b1', 'b2']);
  // 被拒候选（regressed / duplicate）带后端原因原样保留
  assert.equal(rows[0].verdict, 'regressed');
  assert.equal(rows[0].reason, '净增益为负');
  assert.equal(rows[1].verdict, 'duplicate');
  assert.equal(rows[1].reason, 'armKey 已测过');
  assert.equal(rows[2].verdict, 'statistically_adoptable');
});

test('候选表按 Δ 降序排时 null 排末尾（未测候选不冒充改进）', () => {
  const rows = shapeCandidateRows(CANDIDATES, 'delta');
  assert.deepEqual(rows.map((r) => r.deltaVsBaseline), [4.5, -4.6, null]);
});

test('候选表空输入 → 空数组', () => {
  assert.deepEqual(shapeCandidateRows(null), []);
  assert.deepEqual(shapeCandidateRows([]), []);
});

/* ---------------- ceiling 语义分歧 ---------------- */

test('ceiling：单模式 + goalUnreachable → 显示不可达且 tone=warning', () => {
  const v = resolveCeiling({
    mode: 'engine',
    goalUnreachable: true,
    ceiling: { pct: 66.7, basis: 'action-space-bound', why: '若某个 mode 的动作空间全部命中，strict_pct 上限约 66.7%' },
  });
  assert.equal(v.showUnreachable, true);
  assert.equal(v.jointCaveat, false);
  assert.equal(v.pct, 66.7);
  assert.equal(v.basis, 'action-space-bound');
  assert.equal(v.tone, 'warning');
});

test('ceiling：joint 模式恒不判不可达（动作空间是并集，单模式界严重低估）', () => {
  const v = resolveCeiling({
    mode: 'joint',
    goalUnreachable: true, // 即使后端给了 true，joint 也不渲染"不可达"
    ceiling: { pct: 66.7, basis: 'action-space-bound', why: '...' },
  });
  assert.equal(v.showUnreachable, false);
  assert.equal(v.jointCaveat, true);
  assert.equal(v.tone, 'default');
});

test('ceiling：单模式未超上限 → 不显示不可达', () => {
  const v = resolveCeiling({ mode: 'graph', goalUnreachable: false, ceiling: { pct: 90, basis: 'action-space-bound' } });
  assert.equal(v.showUnreachable, false);
  assert.equal(v.jointCaveat, false);
  assert.equal(v.tone, 'default');
});

test('ceiling：no-actionable-mode / unknowable → warning（上限不可估要显眼）', () => {
  assert.equal(resolveCeiling({ mode: 'joint', ceiling: { pct: null, basis: 'no-actionable-mode', why: '无 mode 可达' } }).tone, 'warning');
  assert.equal(resolveCeiling({ mode: 'engine', ceiling: { pct: null, basis: 'unknowable', why: '3 题未归因' } }).tone, 'warning');
});

test('ceiling 缺失时 basis=unknown 且不崩', () => {
  const v = resolveCeiling({ mode: 'engine' });
  assert.equal(v.basis, 'unknown');
  assert.equal(v.pct, null);
  assert.equal(v.showUnreachable, false);
  assert.equal(v.tone, 'default');
});

/* ---------------- 采纳链：安全属性 ---------------- */

test('采纳链恒停在 ②写路径门禁 blocked（P0 没有可执行采纳动作）', () => {
  for (const hasAdoptable of [true, false]) {
    const chain = adoptionChainState(hasAdoptable);
    assert.equal(chain.length, 4);
    const external = chain.find((s) => s.key === 'externalGates');
    assert.equal(external?.state, 'blocked', 'externalGates 必须恒 blocked');
    const human = chain.find((s) => s.key === 'humanAuth');
    assert.equal(human?.state, 'waiting', 'humanAuth 必须恒 waiting');
  }
});

test('采纳链：有 statistically_adoptable 候选时 ①③ 判 passed，否则 notRun', () => {
  const passed = adoptionChainState(true);
  assert.equal(passed.find((s) => s.key === 'stable')?.state, 'passed');
  assert.equal(passed.find((s) => s.key === 'confirmation')?.state, 'passed');
  const none = adoptionChainState(false);
  assert.equal(none.find((s) => s.key === 'stable')?.state, 'notRun');
  assert.equal(none.find((s) => s.key === 'confirmation')?.state, 'notRun');
});

/* ---------------- unproposable 聚合 ---------------- */

test('unproposable 按 reason 聚合 caseCount，actions 取并集去重', () => {
  const groups = groupUnproposable([
    { type: 'unproposable', gen: 1, reason: 'relabel_intent_type', caseCount: 5, actions: ['relabel'] },
    { type: 'unproposable', gen: 2, reason: 'relabel_intent_type', caseCount: 3, actions: ['relabel', 'a2'] },
    { type: 'unproposable', gen: 1, reason: 'a2_family_confusion', caseCount: 7, actions: ['a2'] },
  ]);
  assert.deepEqual(groups.map((g) => [g.reason, g.caseCount]), [
    ['relabel_intent_type', 8],
    ['a2_family_confusion', 7],
  ]);
  assert.deepEqual(groups[0].actions, ['relabel', 'a2']);
});

test('unproposable 空输入 → 空数组', () => {
  assert.deepEqual(groupUnproposable(null), []);
  assert.deepEqual(groupUnproposable([]), []);
});

/* ---------------- 证据包摘要：逐字透传 ---------------- */

test('evidenceSummary 逐字透传后端 summarizeRun 输出，不重组文案', () => {
  const HEADLINE = 'joint 进化完成：出现统计上可采纳的候选（stable+confirmation 双门禁通过），按配置停止等待人工授权。';
  const EXPLAIN = '出现统计上可采纳的候选（stable+confirmation 双门禁通过），按配置停止等待人工授权。';
  const s = evidenceSummary({
    type: 'terminated',
    status: 'done',
    stopReason: 'gate_passed',
    stopExplain: EXPLAIN,
    adoption: null,
    summary: {
      headline: HEADLINE,
      stopReason: 'gate_passed',
      stopExplain: EXPLAIN,
      details: [
        'joint 模式，3 代，基线 66.7% -> 冠军 71.2%（经门禁晋升，Δ4.5pp）。',
        '1 个候选达到 statistically_adoptable（confirmation 已复现）；采纳需人工授权写路径门禁。',
        '评测消耗 12 次 scorer 调用。循环未采纳、未回滚、未重写任何历史。',
      ],
    },
  });
  assert.equal(s?.headline, HEADLINE);
  assert.equal(s?.stopReason, 'gate_passed');
  assert.equal(s?.stopExplain, EXPLAIN);
  assert.equal(s?.details.length, 3);
  assert.match(s!.details[2], /循环未采纳、未回滚、未重写任何历史/);
});

test('evidenceSummary 无 evidence → null（组件渲染有信息量空态而非崩溃）', () => {
  assert.equal(evidenceSummary(null), null);
  assert.equal(evidenceSummary(undefined), null);
});

test('evidenceSummary 缺 summary 时给空 headline/details 而不是 undefined', () => {
  const s = evidenceSummary({ type: 'terminated', status: 'error', stopReason: 'baseline_invalid' });
  assert.equal(s?.headline, '');
  assert.deepEqual(s?.details, []);
  assert.equal(s?.stopReason, 'baseline_invalid');
});

/* ---------------- #240 收敛轨迹 ---------------- */

test('shapeConvergence：逐代 championStrictPct 排成序列，相邻差 deltaVsPrev（首点 null）', () => {
  const flow = shapeGenerationFlow(
    [
      { type: 'generation', gen: 1, phase: 'selected', championStrictPct: 60.5 },
      { type: 'generation', gen: 2, phase: 'selected', championStrictPct: 66.7 },
      { type: 'generation', gen: 3, phase: 'selected', championStrictPct: 64.2 },
    ],
    [],
  );
  const pts = shapeConvergence(flow);
  assert.equal(pts.length, 3);
  assert.deepEqual(pts.map((p) => p.gen), [1, 2, 3]);
  assert.deepEqual(pts.map((p) => p.pct), [60.5, 66.7, 64.2]);
  // 首点没有「上一代」→ null，不是 0（0 会被画成持平，是假信息）
  assert.equal(pts[0].deltaVsPrev, null);
  // 66.7 - 60.5 = 6.2；64.2 - 66.7 = -2.5（负号必须保留，柱色据此判跌）
  assert.equal(pts[1].deltaVsPrev, 6.2);
  assert.equal(pts[2].deltaVsPrev, -2.5);
});

test('shapeConvergence：running 中代（无 championStrictPct）如实跳过，不补 0（补 0 会画成暴跌假线）', () => {
  const flow = shapeGenerationFlow(
    [
      { type: 'generation', gen: 1, phase: 'selected', championStrictPct: 70 },
      // gen 2 只有 start 帧 → running，championStrictPct 缺失
      { type: 'generation', gen: 2, phase: 'start' },
      { type: 'generation', gen: 3, phase: 'selected', championStrictPct: 75 },
    ],
    [],
  );
  const pts = shapeConvergence(flow);
  assert.deepEqual(pts.map((p) => p.gen), [1, 3]);
  // 关键：gen3 的 deltaVsPrev 是相对 gen1（上一个**有效**点），不是相对被跳过的 gen2
  assert.equal(pts[1].deltaVsPrev, 5);
});

test('shapeConvergence：stage_switch 帧与非有限值不进轨迹', () => {
  const flow = shapeGenerationFlow(
    [
      { type: 'generation', gen: 1, phase: 'selected', championStrictPct: 50 },
      { type: 'generation', gen: 2, phase: 'selected', championStrictPct: Number.NaN },
    ],
    [{ type: 'stage_switch', gen: 2, trigger: 'x', from: 'a', to: 'b', detail: 'a → b' }],
  );
  const pts = shapeConvergence(flow);
  assert.deepEqual(pts.map((p) => p.gen), [1]); // NaN 代与 stage_switch 都不画柱
});

test('shapeConvergence：空/单点 → 空或单元素（组件靠 length>1 决定是否渲染，不会画孤立柱）', () => {
  assert.deepEqual(shapeConvergence([]), []);
  assert.deepEqual(shapeConvergence(null), []);
  const one = shapeConvergence(shapeGenerationFlow(
    [{ type: 'generation', gen: 1, phase: 'selected', championStrictPct: 42 }], [],
  ));
  assert.equal(one.length, 1);
  assert.equal(one[0].deltaVsPrev, null);
});

/* ---------------- #241 量级条宽度 ---------------- */

test('magnitudePct：|value|/max 归一到 0–100，负值取绝对值（条宽只看量级，方向由颜色表达）', () => {
  assert.equal(magnitudePct(5, 10), 50);
  assert.equal(magnitudePct(-5, 10), 50);
  assert.equal(magnitudePct(10, 10), 100);
  assert.equal(magnitudePct(0, 10), 0);
  // 超量级夹到 100（脏数据不画穿）
  assert.equal(magnitudePct(999, 10), 100);
});

test('magnitudePct：max<=0 或非有限 → 0（没有可比量级就不画条，不除以 0 得 Infinity）', () => {
  assert.equal(magnitudePct(5, 0), 0);
  assert.equal(magnitudePct(5, -3), 0);
  assert.equal(magnitudePct(5, null), 0);
  assert.equal(magnitudePct(null, 10), 0);
  assert.equal(magnitudePct(Number.NaN, 10), 0);
});

/* ---------------- #241 同 reason 续行分组 ---------------- */

test('reasonContinuity：相邻同 reason 且非空 → true（续行）；首行恒 false', () => {
  const flags = reasonContinuity([
    { reason: 'duplicate' },
    { reason: 'duplicate' },
    { reason: 'no_effect' },
    { reason: 'no_effect' },
    { reason: 'no_effect' },
  ]);
  assert.deepEqual(flags, [false, true, false, true, true]);
});

test('reasonContinuity：两条 reason 都为 null 不算同组（null==null 会制造不存在的关联）', () => {
  const flags = reasonContinuity([{ reason: null }, { reason: null }, { reason: 'x' }]);
  assert.deepEqual(flags, [false, false, false]);
});

test('reasonContinuity：空数组 → 空（组件不渲染分组，不越界）', () => {
  assert.deepEqual(reasonContinuity([]), []);
  assert.deepEqual(reasonContinuity(null), []);
});

/* ---------------- 格式化 ---------------- */

test('formatPct：有限数值带 %，null/NaN → 破折号', () => {
  assert.equal(formatPct(95.71), '95.71%');
  assert.equal(formatPct(0), '0%');
  assert.equal(formatPct(null), '—');
  assert.equal(formatPct(undefined), '—');
  assert.equal(formatPct(Number.NaN), '—');
});

test('formatDelta：正数带 +，两位小数 + pp；null → 破折号', () => {
  assert.equal(formatDelta(4.5), '+4.50pp');
  assert.equal(formatDelta(-4.6), '-4.60pp');
  assert.equal(formatDelta(0), '0.00pp');
  assert.equal(formatDelta(null), '—');
  assert.equal(formatDelta(Number.POSITIVE_INFINITY), '—');
});

test('formatDigest：去 sha256: 前缀取前 12 位 hex', () => {
  assert.equal(formatDigest('sha256:bbc60207a1b2c3d4e5f6'), 'bbc60207a1b2');
  assert.equal(formatDigest('bbc60207a1b2c3d4'), 'bbc60207a1b2');
  assert.equal(formatDigest(''), '—');
  assert.equal(formatDigest(null), '—');
});

test('formatBudget：两值齐全才拼读数，否则破折号（不给假的 0）', () => {
  assert.equal(formatBudget(123, 300), '123 / 300');
  assert.equal(formatBudget(0, 300), '0 / 300');
  assert.equal(formatBudget(null, 300), '—');
  assert.equal(formatBudget(123, undefined), '—');
});
