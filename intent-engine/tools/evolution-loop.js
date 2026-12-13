'use strict';
/**
 * Three-mode evolution loop (#205 stage 2): graph / engine / joint, multi-round
 * with governance, measured through the #201-#204 layer and NEVER touching
 * production state on its own.
 *
 * WHAT THIS MODULE IS
 * A pure, deterministic run controller. Everything expensive or side-effectful is
 * injected: `scorer` measures one variant (in production wiring: POST /trial with
 * the variant graph/policy inlined, then #202 scoreCase, then #203 voteAdmissible
 * per row -- the /trial contract {graph, query, policy} is exactly why measuring an
 * arbitrary variant does not pollute the KB). This module itself performs no I/O.
 *
 * THE THREE MODES (task definition, aligned with upstream TARGETS)
 *   graph   -> stage [graph_annotations]: alias(a1)/scope_in/scope_out rewrites,
 *              applied to a COPY of the graph; the variant is measured inline.
 *   engine  -> stage [engine_knobs]: the six knobs only (user-limited action space,
 *              KB-level configurable since #57-60 -- no rebuild, no deploy).
 *   joint   -> stages [engine_knobs, graph_annotations]: engine first (cheapest),
 *              forced stage switch after noImproveRounds measured no-gain generations.
 * Excluded by design: engine_code (upstream `reserved`: needs isolated build +
 * code-eval adapter; today's tie-arbitration fix was done by human attribution +
 * guard tests + mutation verification, and is NOT auto-searchable) and model
 * training (upstream `reserved`). The loop refuses proposals outside the space.
 *
 * ERA FINGERPRINT: THE ONE PLACE #203 IS DELIBERATELY NARROWED
 * compareFingerprints lists policySha as an era axis -- but the engine mode's whole
 * action space IS the policy. Stamping each candidate with its own policySha would
 * declare every engine candidate cross-era and refuse it before measurement. So the
 * run freezes ONE era fingerprint (computed from the BASELINE policy) and stamps it
 * on the baseline and every candidate alike. This does not weaken #203 where it
 * matters: protoRev/engineSha/engineMode/keyPresence/semanticEndpoint/datasetSha/
 * caseCount all stay live, so an engine-code change or a question-set change mid-run
 * still breaks comparability. What is frozen is precisely the searched variable, and
 * only for the duration of one run: cross-run comparisons keep full fingerprints.
 *
 * SAFETY CONSTRAINTS (task, non-negotiable, enforced structurally)
 *   - The loop never adopts or rolls back production. `champion` is an in-memory
 *     recommendation; run.adoption is always null. Adopting requires the user to
 *     run adoptionChain with externalGatesPassed asserted by the WRITE-PATH gates
 *     (schema/duplication/production review), which live outside this module --
 *     so this loop passes externalGatesPassed:false and its best verdict for a
 *     candidate is `statistically_adoptable` with the confirmation evidence stored
 *     alongside, ready for the authorized chain to re-derive the same conclusion
 *     (all pure functions: same inputs -> same verdicts).
 *   - The loop never starts a paid run: moving the `model` knob to a paid value is
 *     refused by applyEngineProposal unless the caller explicitly authorized it.
 *   - History is append-only: rounds and branches are pushed, never rewritten; a
 *     refused or failed candidate is recorded with its reason, not deleted.
 *
 * NO-IMPROVEMENT ACCOUNTING (upstream §5.1, the rule that took three runs to learn)
 * noGain increments ONLY on a completed measurement with no promoted winner.
 * Unmeasured candidates (generation_error, execution_error, duplicate) consume NO
 * quota -- an error is evidence of nothing. Stage switching is evaluated BEFORE any
 * advisory stop (canStop hook) is honored, and a forced switch extends the
 * generation limit by exactly one so the new stage actually gets to run.
 */

const G = require('./goal-gate.js');
const M = require('./measurement.js');
const FP = require('./engine-fingerprint.js');
const ED = require('./eval-dataset.js');
const P = require('./evolution-proposers.js');
const CS = require('./case-scoring.js');

const DEFAULTS = Object.freeze({
  maxGenerations: 6,
  noImproveRounds: 2,            // upstream default after the 10-31 fix (was 3)
  candidatesPerGeneration: 4,
  heldoutFraction: 0.3,
  budget: Object.freeze({ maxMetricCalls: 300 }), // 1 scorer call = 1 vote = 1 metric call
});

const STOP_REASONS = Object.freeze([
  'goal_reached',        // champion met the target (stopOnGoal)
  'gate_passed',         // stopOnAdoptable and a candidate reached statistically_adoptable
  'stages_exhausted',    // every authorized operator in every remaining stage is dead
  'metric_budget',       // vote budget insufficient for the next required measurement
  'user_stop',           // opts.shouldStop() returned true
  'model_decision',      // injected advisory canStop() -- honored only AFTER the
                         // server-side forced-exploration duty (switchStage) ran
  'no_improvement',      // noImproveRounds measured no-gain generations, nowhere to switch
  'max_generations',     // generation limit reached
  'baseline_invalid',    // the baseline measurement itself was refused
]);

function intOr(v, fallback, min, max) {
  const n = Math.floor(Number(v));
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, n));
}

/** Validate + normalize run options. Refuses (never mutates) an illegal run shape. */
function normalizeRunOptions(opts = {}) {
  const mode = String(opts.mode || '');
  if (!P.MODES[mode]) {
    return { ok: false, reason: `未知进化模式 ${mode || '(缺失)'}（合法：graph/engine/joint）` };
  }
  const graph = opts.graph && Array.isArray(opts.graph.nodes) && Array.isArray(opts.graph.edges) ? opts.graph : null;
  if ((mode === 'graph' || mode === 'joint') && !graph) {
    return { ok: false, reason: `${mode} 模式需要 graph:{nodes,edges}（图谱是搜索对象）` };
  }
  const dataset = opts.dataset;
  if (!dataset || !Array.isArray(dataset.cases) || !dataset.cases.length) {
    return { ok: false, reason: '缺少非空 dataset.cases（#201 派生题库）' };
  }
  if (typeof opts.scorer !== 'function') {
    return { ok: false, reason: '缺少 scorer 注入（循环自身不发起任何 I/O）' };
  }
  return {
    ok: true,
    mode,
    stages: P.MODES[mode].stages,
    graph,
    dataset,
    scorer: opts.scorer,
    goal: G.safeGoal(opts.goal),
    basePolicy: opts.policy && typeof opts.policy === 'object' ? { ...opts.policy } : { strategy: 'rules', topK: 5 },
    fingerprint: opts.fingerprint || null,
    allowPaidModel: opts.allowPaidModel === true,
    proposeFn: typeof opts.proposeFn === 'function' ? opts.proposeFn : null,
    canStop: typeof opts.canStop === 'function' ? opts.canStop : null,
    shouldStop: typeof opts.shouldStop === 'function' ? opts.shouldStop : null,
    stopOnGoal: opts.stopOnGoal !== false,
    stopOnAdoptable: opts.stopOnAdoptable !== false,
    maxGenerations: intOr(opts.maxGenerations, DEFAULTS.maxGenerations, 1, 200),
    noImproveRounds: intOr(opts.noImproveRounds, DEFAULTS.noImproveRounds, 1, 5),
    candidatesPerGeneration: intOr(opts.candidatesPerGeneration, DEFAULTS.candidatesPerGeneration, 1, 8),
    heldoutFraction: Number.isFinite(Number(opts.heldoutFraction))
      ? Math.min(0.5, Math.max(0.05, Number(opts.heldoutFraction))) : DEFAULTS.heldoutFraction,
    budget: { maxMetricCalls: intOr((opts.budget || {}).maxMetricCalls, DEFAULTS.budget.maxMetricCalls, 1, 100000) },
    parentPolicy: opts.parentPolicy === 'pareto_population' ? 'pareto_population' : 'champion',
    confirmAdoptable: opts.confirmAdoptable !== false,
    // Progress observer (#210). Deliberately NOT part of the run id nor the era
    // fingerprint: who happens to be watching cannot make two runs incomparable.
    onEvent: typeof opts.onEvent === 'function' ? opts.onEvent : null,
  };
}

/**
 * Deterministic train/heldout split. Stable by construction: order the cases by
 * sha256(caseId) and take the leading fraction as heldout. Same dataset -> same
 * split on every run and every machine, which is what makes the heldout-net veto
 * in the gate meaningful across rounds (a re-shuffled split would turn every
 * heldout comparison into noise).
 */
function splitDataset(dataset, heldoutFraction = DEFAULTS.heldoutFraction) {
  const cases = Array.isArray(dataset && dataset.cases) ? dataset.cases : [];
  const ordered = [...cases].sort((a, b) => {
    const ha = ED.digest(String(a.caseId)), hb = ED.digest(String(b.caseId));
    return ha < hb ? -1 : ha > hb ? 1 : String(a.caseId).localeCompare(String(b.caseId));
  });
  const heldoutCount = Math.max(1, Math.min(ordered.length - 1, Math.round(ordered.length * heldoutFraction)));
  const heldout = ordered.slice(0, heldoutCount).map((c) => c.caseId);
  const train = ordered.slice(heldoutCount).map((c) => c.caseId);
  return { train, heldout, heldoutSet: new Set(heldout), trainSet: new Set(train) };
}

/** Minimal shape check on a scorer row: garbage in must fail loudly, not average. */
function checkRows(rows, caseIds) {
  if (!Array.isArray(rows)) return '一票结果不是数组';
  if (!rows.length) return '一票结果为空';
  const want = new Set(caseIds);
  const seen = new Set();
  for (const r of rows) {
    if (!r || r.caseId == null) return '票内存在缺 caseId 的行';
    if (!want.has(r.caseId)) return `票内出现题库外 caseId：${r.caseId}`;
    if (seen.has(r.caseId)) return `票内 caseId 重复：${r.caseId}`;
    seen.add(r.caseId);
    if (typeof r.strict !== 'boolean') return `行 ${r.caseId} 的 strict 不是 boolean`;
  }
  for (const id of caseIds) if (!seen.has(id)) return `票内缺少题库行：${id}`;
  return null;
}

/**
 * Measure one variant `votes` times and majority-vote it (#204). One scorer call =
 * one metric call, reserved up-front: a measurement that runs out of budget halfway
 * would leave incomplete evidence, the exact failure upstream §3.1 forbids.
 */
async function measureVariant(run, ctx, variant, mode) {
  const votesNeeded = M.votesFor(mode, ctx.opts);
  const have = ctx.budget.remaining;
  const res = M.reserve(have, mode, ctx.opts);
  if (!res.ok) {
    emit(ctx, 'budget', {
      reason: 'reserve_refused', mode, votesNeeded: res.votes,
      calls: ctx.budget.calls, remaining: have,
    });
    return { measurement: null, reason: `预算不足：${mode} 需要 ${res.votes} 票，仅剩 ${have}` };
  }
  // Cost visibility while the run is still spending, not only after it ends. Both
  // numbers are the TRUE current values at emit time: reserve() only checks, the vote
  // loop below actually spends, so a projected post-spend figure would be a number
  // that does not survive inspection.
  emit(ctx, 'budget', {
    reason: 'reserved', mode, votes: res.votes,
    calls: ctx.budget.calls, remaining: ctx.budget.remaining,
  });
  const allCaseIds = [...ctx.split.train, ...ctx.split.heldout];
  const votes = [];
  for (let v = 0; v < res.votes; v++) {
    if (ctx.userStopped()) return { measurement: null, reason: 'user_stop' };
    let scored;
    try {
      scored = await ctx.opts.scorer({ variant, voteIndex: v, mode });
      ctx.budget.calls += 1;
      ctx.budget.remaining -= 1;
    } catch (e) {
      ctx.budget.calls += 1;
      ctx.budget.remaining -= 1;
      // Surfaces the #209 ScorerError .code (PAID_MODEL / NO_EMBEDDING / ...) to the
      // UI verbatim: those messages are written to be actionable (they name the missing
      // thing), and re-wording them here would lose exactly that.
      emit(ctx, 'error', {
        code: (e && e.code) || 'scorer_error', phase: mode, voteIndex: v,
        message: String((e && e.message) || e),
      });
      return { measurement: null, reason: `scorer 执行错误：${String((e && e.message) || e)}` };
    }
    const rows = scored && Array.isArray(scored.rows) ? scored.rows : scored;
    const bad = checkRows(rows, allCaseIds);
    if (bad) return { measurement: null, reason: `scorer 返回不合法：${bad}` };
    votes.push({ rows, fingerprint: ctx.eraFingerprint });
  }
  const measurement = M.majorityVote(votes, {
    mode, fingerprint: ctx.eraFingerprint, trainIds: ctx.split.train,
  });
  emit(ctx, 'budget', {
    reason: 'spent', mode, votes: res.votes,
    calls: ctx.budget.calls, remaining: ctx.budget.remaining,
  });
  if (!measurement.ok) {
    emit(ctx, 'error', {
      code: 'majority_vote_refused', phase: mode,
      message: String(measurement.reason),
    });
    return { measurement: null, reason: `多数票拒绝：${measurement.reason}` };
  }
  return { measurement, reason: null };
}

/** Heldout-shape vector for pareto domination (upstream used heldout per-shape dims). */
function paretoDims(measurement) {
  const held = (measurement.scores && measurement.scores.heldout) || (measurement.scores && measurement.scores.all) || {};
  const shapes = (measurement.scores && measurement.scores.shapeNames) || [];
  return shapes.map((sh) => (held.shapes && held.shapes[sh] ? held.shapes[sh].strict_pct : 0));
}

function dominates(a, b) {
  return a.length === b.length && a.every((v, i) => v >= b[i]) && a.some((v, i) => v > b[i]);
}

/**
 * Run one evolution. Async because the injected scorer may be (real /trial calls),
 * but the controller itself is deterministic: same opts + same scorer behavior ->
 * same run object, byte for byte (no wall-clock, no random, no I/O of its own).
 *
 * @returns run {
 *   id, mode, stages, status: 'done'|'stopped'|'error', stopReason,
 *   baseline: {measurement, strictPct},
 *   champion: {graph?, policy, strictPct, provenance: 'baseline'|'promoted'},
 *   adoption: null,                      // ALWAYS null: see safety constraints
 *   rounds: [...],                       // append-only generation records
 *   branches: {...},                     // append-only candidate records
 *   budget: {calls, remaining},
 *   split: {train, heldout},
 *   coverage: {causeCode: {measuredAttempts, promoted, deadOps}},
 *   unproposable: [...],                 // what the default proposers honestly cannot try
 *   adoptableCandidates: [...],          // statistically_adoptable + confirmation evidence
 * }
 */
/**
 * The nine stop reasons and their exact wording: the SINGLE SOURCE OF TRUTH.
 * GET /evolve/capabilities publishes this verbatim so no frontend keeps its own Chinese
 * mapping -- two copies of the same wording is how a UI ends up explaining a stop reason
 * the backend never produced. That is the same class of drift #205 hit when GRAPH_ACTIONS
 * turned out to be human-cased labels rather than the literals the parser matched on.
 */
const STOP_EXPLAIN = Object.freeze({
  goal_reached: '已达到目标精度，停止消耗预算。',
  gate_passed: '出现统计上可采纳的候选（stable+confirmation 双门禁通过），按配置停止等待人工授权。',
  stages_exhausted: '全部有效阶段耗尽：授权动作或已证否，或目标超出动作空间上限。',
  metric_budget: '评测预算不足以下一次稳定测量（stable 需 3 票一次性预留）。',
  user_stop: '用户请求停止。',
  model_decision: '顾问建议停止，且服务端强制探索义务已履行完毕。',
  no_improvement: '连续多代已完成测量但无净增益，且无后续阶段可换。',
  max_generations: '达到代数上限。',
  baseline_invalid: '基线测量本身被拒绝，运行未开始。',
});

/** Wording for one stop reason. Unknown reasons are reported, never invented. */
function explainStop(stopReason) {
  return STOP_EXPLAIN[stopReason] || `停止原因：${stopReason || '未记录'}。`;
}

/**
 * Fire-and-forget progress notification for the SSE endpoint (#210).
 *
 * Absent `opts.onEvent` this is a no-op, which is what every pre-#210 caller gets.
 * It must never throw into the controller: a disconnected SSE consumer cannot be
 * allowed to abort a measurement that already spent budget.
 */
function emit(ctx, type, payload) {
  const fn = ctx && ctx.opts && ctx.opts.onEvent;
  if (typeof fn !== 'function') return;
  try { fn({ type, ...(payload || {}) }); } catch (_) { /* an observer must not break a run */ }
}

async function runEvolution(opts = {}) {
  const norm = normalizeRunOptions(opts);
  if (!norm.ok) return { status: 'error', error: norm.reason, stopReason: null, rounds: [], branches: {}, generations: 0 };
  const run = {
    id: `evo-${ED.digest(ED.canonicalJson([norm.mode, norm.dataset.digest || null, norm.dataset.cases.length, P.policyKey(norm.basePolicy)])).slice(7, 27)}`,
    mode: norm.mode, stages: norm.stages, status: 'running', stopReason: null, generations: 0,
    adoption: null, rounds: [], branches: {}, adoptableCandidates: [],
    budget: { calls: 0, remaining: norm.budget.maxMetricCalls },
    unproposable: [], coverage: {},
  };

  const split = splitDataset(norm.dataset, norm.heldoutFraction);
  run.split = { train: split.train, heldout: split.heldout };

  // One frozen era fingerprint for the whole run (see header: the searched variable
  // is exempt from era-breaking WITHIN a run; every other axis stays live).
  const eraFingerprint = norm.fingerprint
    || FP.measurementFingerprint({ env: opts.env || {}, policy: norm.basePolicy, dataset: norm.dataset });
  run.fingerprint = eraFingerprint;

  let userStop = false;
  const ctx = {
    opts: norm, split, eraFingerprint,
    budget: run.budget,
    userStopped: () => {
      if (userStop) return true;
      if (norm.shouldStop && norm.shouldStop()) { userStop = true; }
      return userStop;
    },
    seen: new Set(),          // measured-or-duplicate armKeys: never re-measured
    coverage: run.coverage,   // per-cause measured attempts / promoted / dead ops
  };

  // 'accepted' is emitted from the controller, not from the HTTP handler, because the
  // handler cannot know run.id (a digest of mode+dataset+caseCount+baseline policy) or
  // the train/heldout split without duplicating both computations -- and a duplicated
  // digest formula is a second source of truth waiting to drift.
  // costEstimate states the WORST CASE in engine calls, because "how expensive could
  // this get" must be answerable before the run is allowed to spend anything.
  emit(ctx, 'accepted', {
    runId: run.id, mode: run.mode, stages: run.stages,
    split: { train: split.train.length, heldout: split.heldout.length },
    budget: { calls: run.budget.calls, remaining: run.budget.remaining, maxMetricCalls: norm.budget.maxMetricCalls },
    costEstimate: {
      datasetCases: norm.dataset.cases.length,
      votesPerStableMeasurement: M.votesFor('stable', norm),
      votesPerConfirmation: M.votesFor('confirmation', norm),
      maxMetricCalls: norm.budget.maxMetricCalls,
      engineCallsUpperBound: norm.budget.maxMetricCalls * norm.dataset.cases.length,
      note: '一次 scorer 调用 = 一票 = 对整个数据集跑一遍真实引擎；上界 = 预算票数 × 题数',
    },
    allowPaidModel: norm.allowPaidModel,
  });

  // ------------------------------------------------------------- baseline (stable)
  const baseVariant = { graph: norm.graph, policy: norm.basePolicy, label: 'baseline' };
  const baseRes = await measureVariant(run, ctx, baseVariant, 'stable');
  if (baseRes.reason === 'user_stop') { run.status = 'stopped'; run.stopReason = 'user_stop'; return run; }
  if (!baseRes.measurement) {
    run.status = 'error'; run.stopReason = 'baseline_invalid'; run.error = baseRes.reason;
    emit(ctx, 'error', { code: 'baseline_invalid', phase: 'baseline', message: String(baseRes.reason) });
    return run;
  }
  run.baseline = { measurement: baseRes.measurement, strictPct: baseRes.measurement.scores.all.strict_pct };
  emit(ctx, 'baseline', {
    strictPct: run.baseline.strictPct,
    // Row COUNT, not the row array: 163 rows per frame is bandwidth the UI does not
    // render (it renders the aggregate plus goalProgress), and the full run object
    // already arrives on 'done' for anyone who needs per-case detail.
    rowCount: baseRes.measurement.rows.length,
    confidence: baseRes.measurement.meta ? baseRes.measurement.meta.confidence : null,
    goalProgress: G.goalProgress(norm.goal, baseRes.measurement.rows),
    budget: { calls: run.budget.calls, remaining: run.budget.remaining },
  });

  const champion = { graph: norm.graph, policy: { ...norm.basePolicy }, measurement: baseRes.measurement, provenance: 'baseline' };
  let population = [{ key: 'b0', graph: champion.graph, policy: champion.policy, measurement: champion.measurement, dims: paretoDims(champion.measurement) }];

  // ------------------------------------------------------------- loop state
  let stageIndex = 0;
  let noGain = 0;
  let generationLimit = norm.maxGenerations;
  let forcedExtensionUsed = false;
  let goalHit = false, gatePassed = false, stagesExhausted = false, modelStop = false, budgetStop = false;
  let goalUnreachable = false; // target above the action-space ceiling; recorded, not fatal

  const activeStage = () => norm.stages[Math.min(stageIndex, norm.stages.length - 1)];

  /** All clusters' authorized ops for the active stage are dead -> nothing left to try. */
  const stageExhausted = () => {
    const stage = activeStage();
    const channel = stage === 'engine_knobs' ? 'engine' : 'graph';
    const failures = champion.measurement.rows.filter((r) => !r.strict && split.trainSet.has(r.caseId));
    if (!failures.length) return false; // nothing to fix is goal territory, not exhaustion
    const clusters = P.clusterByCause(failures);
    return clusters.every((c) => {
      const ops = new Set(c.rows.flatMap((r) => P.parseActions(r.actionSpace)[channel]));
      if (!ops.size) return true; // cluster not actionable in this stage: exhausted here
      const dead = (ctx.coverage[c.causeCode] && ctx.coverage[c.causeCode].deadOps) || [];
      return [...ops].every((op) => dead.includes(op));
    });
  };

  /**
   * Stage switch, two distinct triggers (both from upstream §5.1 + the joint-mode
   * reality that a stage can be a dead end on its own terms):
   *   - 'no_improve': noGain reached noImproveRounds AND a next stage exists. This is
   *     the classic forced switch -- the searched stage plateaued, try the other one.
   *   - 'exhausted': the CURRENT stage has no live authorized operator for any failure
   *     cluster (every op is dead, or the failures are all attributable to the OTHER
   *     channel). Switching here must NOT wait for noGain to accumulate: in joint mode
   *     an all-graph failure set means the engine stage can propose nothing useful from
   *     generation 1, and grinding noImproveRounds of empty engine generations before
   *     moving to graph would burn budget on a stage that was never going to fire.
   * Single-stage modes have nowhere to switch: returns false -> caller stops.
   * A switch resets noGain and extends the generation limit by exactly one (once per
   * run), so the new stage is guaranteed at least one generation instead of the switch
   * being recorded and the run ending immediately -- upstream's named defect.
   */
  const switchStage = (gen, trigger) => {
    if (ctx.userStopped()) return false;
    if (stageIndex >= norm.stages.length - 1) return false;
    if (trigger === 'no_improve' && noGain < norm.noImproveRounds) return false;
    stageIndex += 1;
    noGain = 0;
    if (gen >= generationLimit && !forcedExtensionUsed) { generationLimit += 1; forcedExtensionUsed = true; }
    run.rounds.push({ kind: 'strategy', gen, trigger, detail: (trigger === 'exhausted'
      ? `当前阶段 ${norm.stages[stageIndex - 1]} 已无可用授权动作（失败全部归属另一通道或算子已证否），换阶段 -> ${activeStage()}`
      : `连续 ${norm.noImproveRounds} 代无净增益，强制换阶段 -> ${activeStage()}`)
      + (forcedExtensionUsed && gen >= generationLimit - 1 ? '（已追加 1 代保证新阶段至少跑一代）' : '') });
    emit(ctx, 'stage_switch', {
      gen, trigger, from: norm.stages[stageIndex - 1], to: activeStage(),
      detail: run.rounds[run.rounds.length - 1].detail,
      forcedExtensionUsed, generationLimit,
    });
    return true;
  };

  // ------------------------------------------------------------- generations
  for (let gen = 1; gen <= generationLimit; gen++) {
    if (ctx.userStopped()) break;
    if (ctx.budget.remaining < M.votesFor('stable', norm)) {
      budgetStop = true;
      emit(ctx, 'budget', {
        reason: 'insufficient_for_stable', votesNeeded: M.votesFor('stable', norm),
        calls: run.budget.calls, remaining: run.budget.remaining,
      });
      break;
    }

    // Goal check first: the point is reaching the line, not burning budget past it.
    if (norm.stopOnGoal && norm.goal && norm.goal.target != null) {
      const progress = G.goalProgress(norm.goal, champion.measurement.rows);
      if (progress.met) { goalHit = true; break; }
      // Honest ceiling (gen 1 only -- later generations re-check via stageExhausted).
      // The ceiling shapes mean OPPOSITE things and must not share a code path:
      //   no-actionable-mode  EVERY remaining failure is correct-by-design or
      //                       unactionable: there is no legal move in ANY mode -> stop
      //                       now. This holds for joint too (a union of empty sets is
      //                       empty), so it is evaluated regardless of mode.
      //   pct < target        the reachable maximum is below the line. BUT pct is a
      //                       SINGLE-MODE bound (#202 goalProgress computes "if one
      //                       mode's whole action space landed"). For a SINGLE-mode run
      //                       that IS the true ceiling, so record it as unreachable.
      //                       For JOINT the action space is the UNION of both modes and
      //                       the single-mode bound UNDERSTATES it -- the integration
      //                       fixture measured a joint run reaching 83.3% while the
      //                       engine-only ceiling read 66.7%. Declaring joint
      //                       "unreachable" off a single-mode bound would be a lie, so
      //                       joint records nothing here and lets the run proceed; the
      //                       honest statement is "the union ceiling is not computable
      //                       from a single-mode bound".
      //   unknowable          some failures are unattributed -> do NOT stop: the
      //                       attributed part is still searchable, and the honest
      //                       report is "a human must explain the rest first".
      if (gen === 1 && progress.ceiling) {
        if (progress.ceiling.basis === 'no-actionable-mode') {
          run.rounds.push({ kind: 'strategy', gen, detail: `失败全部不可动作（${progress.ceiling.why}），无合法修复动作可搜` });
          stagesExhausted = true; break;
        }
        if (norm.mode !== 'joint' && progress.ceiling.pct != null && progress.ceiling.pct < norm.goal.target) {
          goalUnreachable = true;
          run.rounds.push({ kind: 'strategy', gen, detail: `目标 ${norm.goal.target}% 超出动作空间上限 ${progress.ceiling.pct}%（${progress.ceiling.basis}）；目标在本动作空间内不可达，循环继续逼近上限并如实报告差距，不以「目标不可达」为由放弃可得的增益` });
        }
      }
    }

    const stage = activeStage();
    const channel = stage === 'engine_knobs' ? 'engine' : 'graph';
    // Two generation events per generation: 'start' puts the row on screen before the
    // (possibly slow) measurements run, 'selected' fills in the outcome. One event at the
    // end only would leave the UI blank for exactly as long as the work takes -- which is
    // the fake-progress failure mode, not a live one.
    emit(ctx, 'generation', {
      gen, phase: 'start', generationLimit, stage, channel,
      // Explicit nulls, not omitted keys: the doc's generation payload is
      // {gen, stage, channel, proposed, measuredAny}, and these are unknown until the
      // proposals exist and have been measured. A missing key forces the frontend to
      // guess whether "absent" means zero or not-yet-known; null says not-yet-known.
      proposed: null, measuredAny: null,
      promoted: null, improved: null, result: null, noGain: null,
      championStrictPct: champion.measurement.scores.all.strict_pct,
      championProvenance: champion.provenance,
      budget: { calls: run.budget.calls, remaining: run.budget.remaining },
    });
    const parents = norm.parentPolicy === 'pareto_population' ? population : [population[0]];
    const trainFailures = champion.measurement.rows.filter((r) => !r.strict && split.trainSet.has(r.caseId));

    // ---------------------------------------------------------- propose
    let proposals = [], unproposable = [], proposeError = null;
    try {
      for (const parent of parents) {
        const pctx = {
          basePolicy: parent.policy, graph: parent.graph,
          feedback: parent.measurement.rows.filter((r) => !r.strict && split.trainSet.has(r.caseId)),
          seen: ctx.seen, coverage: ctx.coverage,
          perGeneration: norm.candidatesPerGeneration,
        };
        const out = norm.proposeFn
          ? norm.proposeFn({ stage, parent, ...pctx })
          : P.defaultProposer(stage, pctx);
        if (out && Array.isArray(out.proposals)) {
          // Stamp each proposal with the parent it was derived from: under
          // pareto_population several parents propose in one generation, and a
          // proposal materialized against the WRONG parent's policy/graph would
          // measure a variant nobody proposed.
          for (const pr of out.proposals) proposals.push({ ...pr, __parent: parent });
        }
        if (out && Array.isArray(out.unproposable)) unproposable.push(...out.unproposable);
      }
    } catch (e) {
      proposeError = String((e && e.message) || e);
    }
    run.unproposable.push(...unproposable.map((u) => ({ gen, stage, ...u })));
    if (unproposable.length) {
      // Honest non-coverage, published as it happens -- ONE event per item, matching
      // the doc's {reason, caseCount, actions} shape and the run.unproposable row shape
      // (batching into items[] would make the event the only place with a different
      // grouping, and two groupings of the same fact drift).
      // The actions field is what the CAUSE table AUTHORIZED for that cause, so the UI
      // can say "these actions were allowed, the deterministic proposer could propose
      // none of them" instead of letting the user read a 2/8 action space as "the graph
      // is beyond help" (upstream P0-3).
      for (const u of unproposable) {
        emit(ctx, 'unproposable', {
          gen, stage,
          causeCode: u.causeCode || null,
          caseCount: u.caseCount || 0,
          reason: u.reason || null,
          actions: P.parseActions(((CS.CAUSE[u.causeCode] || {}).actions) || []),
        });
      }
    }
    proposals = proposals.slice(0, norm.candidatesPerGeneration);

    const round = {
      kind: 'generation', gen, stage, parentPolicy: norm.parentPolicy,
      proposed: proposals.length, proposeError,
      branchIds: [], promoted: null, improved: false, measuredAny: false, result: null,
    };

    // ---------------------------------------------------------- per candidate
    let winner = null;
    // Per-branch progress numbers for the 'candidate' event, keyed by branchId.
    // Kept in a LOCAL map: adding fields to run.branches would change the #205 run
    // shape, and an observer must not be able to alter the recorded evidence.
    const branchProgress = new Map();
    for (const raw of proposals) {
      if (ctx.userStopped() || ctx.budget.remaining < M.votesFor('stable', norm)) break;
      const branchId = `g${gen}-${Object.keys(run.branches).length + 1}`;
      const branch = { id: branchId, gen, stage, armKey: raw.armKey || null, status: 'pending', gate: null, error: null };
      run.branches[branchId] = branch;
      round.branchIds.push(branchId);

      // Evidence discipline (upstream §5.2): the claim must cite real train caseIds.
      const gainErr = P.validateExpectedGain(raw, split.trainSet);
      if (gainErr) { branch.status = 'generation_error'; branch.error = gainErr; continue; }

      // Duplicate: the same arm was already measured (or already refused as duplicate).
      // Upstream lesson: a repeated candidate consumes budget AND wrongly counts as a
      // no-gain generation; it must do neither.
      if (raw.armKey && ctx.seen.has(raw.armKey)) { branch.status = 'duplicate'; continue; }

      // Materialize the variant against the parent it was proposed from.
      const parent = raw.__parent || population[0];
      let variant = null;
      if (stage === 'engine_knobs') {
        const applied = P.applyEngineProposal(parent.policy, raw, { allowPaidModel: norm.allowPaidModel });
        if (!applied.ok) { branch.status = 'generation_error'; branch.error = applied.reason; continue; }
        variant = { graph: parent.graph, policy: applied.policy, label: `engine:${raw.knob}=${applied.policy[raw.knob]}` };
      } else {
        const applied = P.applyGraphProposal(parent.graph, raw);
        if (!applied.ok) { branch.status = 'generation_error'; branch.error = applied.reason; continue; }
        if (!applied.changed) { branch.status = 'duplicate'; branch.error = '提案材料与图谱现状重复（写入后无变化）'; if (raw.armKey) ctx.seen.add(raw.armKey); continue; }
        variant = { graph: applied.graph, policy: { ...parent.policy }, label: `graph:${raw.type}@${raw.target}` };
      }
      branch.armKey = raw.armKey || `${variant.label}:${ED.digest(raw.expectedGainCases || [])}`;
      branchProgress.set(branchId, { label: variant.label, kind: channel });
      branch.claim = { expectedGainCases: raw.expectedGainCases || [], expectedGain: raw.expectedGain ?? (raw.expectedGainCases || []).length, causeCode: raw.causeCode || null, motivation: raw.motivation || null };

      // ---------------------------------------------------------- measure (stable)
      const meas = await measureVariant(run, ctx, variant, 'stable');
      if (meas.reason === 'user_stop') { branch.status = 'interrupted'; break; }
      if (!meas.measurement) {
        // execution_error: recorded, NOT counted against noGain (an error is evidence
        // of nothing -- upstream §5.1).
        branch.status = 'execution_error'; branch.error = meas.reason;
        if (meas.reason.startsWith('预算不足')) { budgetStop = true; }
        continue;
      }
      branch.status = 'measured';
      round.measuredAny = true;
      const prog = branchProgress.get(branchId) || { label: variant.label, kind: channel };
      prog.strictPct = meas.measurement.scores.all.strict_pct;
      prog.deltaVsBaseline = +(prog.strictPct - run.baseline.strictPct).toFixed(2);
      prog.votes = meas.measurement.meta ? meas.measurement.meta.completedVotes : null;
      prog.confidence = meas.measurement.meta ? meas.measurement.meta.confidence : null;
      branchProgress.set(branchId, prog);
      ctx.seen.add(branch.armKey);
      const cov = ctx.coverage[branch.claim.causeCode || '_uncategorized'] || (ctx.coverage[branch.claim.causeCode || '_uncategorized'] = { measuredAttempts: 0, promoted: 0, deadOps: [] });
      cov.measuredAttempts += 1;

      // ---------------------------------------------------------- gate (#204)
      const gate = G.gateReport({
        before: champion.measurement, after: meas.measurement,
        trainIds: split.train, goal: norm.goal,
      });
      branch.gate = { verdict: gate.verdict, reason: gate.reason, passed: gate.passed, fixed: gate.metrics.pairedAll ? gate.metrics.pairedAll.fixed : null, broken: gate.metrics.pairedAll ? gate.metrics.pairedAll.broken : null };
      {
        const prog = branchProgress.get(branchId) || { label: variant.label, kind: channel };
        prog.verdict = gate.verdict;
        prog.reason = gate.reason;
        prog.fixed = branch.gate.fixed;
        prog.broken = branch.gate.broken;
        branchProgress.set(branchId, prog);
      }
      if (gate.passed) {
        branch.status = 'passed';
        cov.promoted += 1;
        if (!winner || meas.measurement.scores.train.strict_pct > winner.measurement.scores.train.strict_pct) {
          winner = { branchId, variant, measurement: meas.measurement, gate };
        }
      } else if (gate.verdict === 'regressed' || gate.verdict === 'no_effect') {
        // Two measured refusals of the same operator on the same cluster: mark it
        // dead so the exploration quota moves on (upstream: dead ops get downweighted,
        // never re-bet). Only MEASURED refusals count -- generation errors don't.
        const opKey = stage === 'engine_knobs' ? `${raw.knob}` : `${raw.type}`;
        cov.refusals = { ...(cov.refusals || {}), [opKey]: ((cov.refusals || {})[opKey] || 0) + 1 };
        if (cov.refusals[opKey] >= 2 && !(cov.deadOps || []).includes(opKey)) {
          cov.deadOps = [...(cov.deadOps || []), opKey];
        }
      }

      // ---------------------------------------------------------- confirmation
      // A stable-gate pass is NOT adoption. If authorized (default: yes, it is just
      // more of the same free measurement), re-run an independent confirmation and
      // store the evidence. externalGatesPassed stays FALSE here by construction --
      // the write-path gates are a human-authorized step outside this loop. The best
      // verdict this loop can produce is `statistically_adoptable`.
      if (gate.passed && norm.confirmAdoptable && !ctx.userStopped()) {
        const conf = await measureVariant(run, ctx, variant, 'confirmation');
        if (conf.measurement) {
          const confGate = G.gateReport({ before: champion.measurement, after: conf.measurement, trainIds: split.train, goal: norm.goal });
          branch.confirmation = { verdict: confGate.verdict, passed: confGate.passed, reason: confGate.reason };
          if (confGate.passed) {
            branch.status = 'statistically_adoptable';
            // Store the full majority-vote measurements (rows are per-case vote
            // SUMMARIES, not the three raw responses -- upstream §3.2's state-size
            // discipline) so an authorized adoption can RE-DERIVE the verdict from
            // stored evidence via adoptionPacket(). The stored baseline is the
            // CHAMPION at gate time (which may itself be an earlier promotion),
            // not the run-start baseline: re-deriving against a different baseline
            // than the gate used would not reproduce the same verdict. Without this
            // the "adoption needs user authorization" constraint would be
            // unexecutable: nothing to hand the adoptionChain when the user says yes.
            branch.evidence = {
              baseline: champion.measurement,
              candidate: meas.measurement,
              confirmation: conf.measurement,
              trainIds: split.train,
            };
            run.adoptableCandidates.push({
              branchId, stage, armKey: branch.armKey, label: variant.label,
              variant: { policy: variant.policy, graphDigest: variant.graph ? ED.digest(variant.graph) : null },
              stableGate: { verdict: gate.verdict, reason: gate.reason },
              confirmationGate: { verdict: confGate.verdict, reason: confGate.reason },
              note: '统计上可采纳；最终采纳需用户授权写路径门禁后调用 adoptionChain(externalGatesPassed:true) 复算',
            });
            if (norm.stopOnAdoptable) gatePassed = true;
          }
        } else {
          branch.confirmation = { verdict: 'not_run', passed: false, reason: conf.reason };
        }
      }
    }

    // One 'candidate' event per branch, emitted after every branch has reached a
    // terminal status for this generation, in branchId order (deterministic). Every
    // path gets one -- including the early "continue" exits (generation_error,
    // duplicate), which is why this is a post-loop sweep rather than an inline emit:
    // an inline emit would have to be duplicated at five exits and one of them would
    // be missed.
    for (const bid of round.branchIds) {
      const b = run.branches[bid];
      const prog = branchProgress.get(bid) || {};
      emit(ctx, 'candidate', {
        gen, branchId: bid, stage,
        kind: prog.kind || channel,
        armKey: b.armKey || null,
        label: prog.label || null,
        status: b.status,
        verdict: prog.verdict || (b.gate && b.gate.verdict) || null,
        reason: prog.reason || (b.gate && b.gate.reason) || b.error || null,
        strictPct: prog.strictPct ?? null,
        deltaVsBaseline: prog.deltaVsBaseline ?? null,
        fixed: prog.fixed ?? null,
        broken: prog.broken ?? null,
        votes: prog.votes ?? null,
        confidence: prog.confidence || null,
        claim: b.claim ? {
          causeCode: b.claim.causeCode, expectedGain: b.claim.expectedGain,
          motivation: b.claim.motivation,
        } : null,
        confirmation: b.confirmation || null,
        error: b.error || null,
      });
    }
    // NOTE: no 'end' phase event here. The doc's generation payload
    // {gen, stage, channel, proposed, measuredAny} is only fully known after the winner
    // is selected, and emitting a second event microseconds before that one would give
    // the UI two near-identical frames with one of them carrying nulls. The 'start'
    // event above provides the liveness signal; 'selected' below provides the outcome.

    // ---------------------------------------------------------- select + account
    if (winner) {
      round.promoted = winner.branchId;
      round.improved = true;
      noGain = 0;
      champion.graph = winner.variant.graph;
      champion.policy = { ...winner.variant.policy };
      champion.measurement = winner.measurement;
      champion.provenance = 'promoted';
      // pareto population maintenance: keep the winner plus non-dominated arms (max 3).
      const entry = { key: winner.branchId, graph: champion.graph, policy: champion.policy, measurement: winner.measurement, dims: paretoDims(winner.measurement) };
      const pool = [...population, entry].filter((c) => ![...population, entry].some((o) => o !== c && dominates(o.dims, c.dims)));
      population = [entry, ...pool.filter((c) => c !== entry)].slice(0, 3);
    } else {
      // noGain moves ONLY on a completed measurement with no winner (§5.1).
      if (round.measuredAny) noGain += 1;
    }
    round.result = winner ? 'improved'
      : round.measuredAny ? 'no_improve'
      : round.branchIds.length ? (round.branchIds.every((id) => run.branches[id].status === 'duplicate') ? 'all_duplicate' : 'no_measurement')
      : (proposeError ? 'propose_error' : 'no_proposals');
    round.noGain = noGain;
    round.championStrictPct = champion.measurement.scores.all.strict_pct;
    run.rounds.push(round);
    // Same event type as the 'start'/'end' pair above, but this one carries the
    // SELECTED outcome (promotion), which is only known after the winner is chosen.
    emit(ctx, 'generation', {
      gen, phase: 'selected', stage, channel,
      proposed: proposals.length, measuredAny: round.measuredAny,
      promoted: round.promoted, improved: round.improved, result: round.result,
      noGain: round.noGain,
      championStrictPct: round.championStrictPct,
      championProvenance: champion.provenance,
      budget: { calls: run.budget.calls, remaining: run.budget.remaining },
    });

    if (gatePassed) break;
    if (ctx.userStopped()) break;

    // Advisory model stop -- but ONLY after the server-side forced-exploration duty
    // has been evaluated (upstream §5.3: a model's "stop" cannot cancel a switch the
    // server already owes). An exhausted stage switches immediately; a plateaued one
    // switches once noGain is owed.
    if (norm.canStop && norm.canStop({ gen, round, noGain, champion })) {
      if ((stageExhausted() && switchStage(gen, 'exhausted')) || switchStage(gen, 'no_improve')) { modelStop = false; continue; }
      modelStop = true; break;
    }

    // Exhausted stage switches FIRST and does NOT wait for noGain: a stage with no live
    // authorized operator (all failures belong to the other channel, or every op is dead)
    // would only burn empty generations if we waited out the no-improve quota. This is
    // what lets joint mode fall through from a spent engine stage to the graph stage on
    // the very next generation instead of grinding.
    if (stageExhausted()) {
      if (switchStage(gen, 'exhausted')) continue;
      stagesExhausted = true; break; // last stage exhausted: truly nothing left to try
    }

    // Plateau switch: noImproveRounds measured no-gain generations, try the next stage.
    if (noGain >= norm.noImproveRounds) {
      if (switchStage(gen, 'no_improve')) continue;
      break; // nowhere to switch: no_improvement stop
    }
  }

  // ------------------------------------------------------------- finish
  run.champion = {
    policy: champion.policy, provenance: champion.provenance,
    strictPct: champion.measurement.scores.all.strict_pct,
    graphDigest: champion.graph ? ED.digest(champion.graph) : null,
    deltaVsBaseline: +(champion.measurement.scores.all.strict_pct - run.baseline.strictPct).toFixed(2),
  };
  if (norm.graph) run.champion.graph = champion.graph;
  run.adoption = null; // never anything else: see safety constraints
  run.goalUnreachable = goalUnreachable;
  run.status = ctx.userStopped() ? 'stopped' : 'done';
  run.stopReason = goalHit ? 'goal_reached'
    : gatePassed ? 'gate_passed'
    : stagesExhausted ? 'stages_exhausted'
    : modelStop ? 'model_decision'
    : ctx.userStopped() ? 'user_stop'
    : budgetStop ? 'metric_budget'
    : noGain >= norm.noImproveRounds ? 'no_improvement'
    : 'max_generations';
  run.generations = run.rounds.filter((r) => r.kind === 'generation').length;
  // 'done' carries the COMPLETE run object (design doc §4.1) plus a flat summary, so
  // the frontend renders the terminal state from one frame and the P0 evidence-packet
  // export has everything (branches, evidence, unproposable, coverage) without a
  // second call. This is the one large frame by design; the incremental events above
  // are deliberately small.
  emit(ctx, 'done', {
    run,
    summary: summarizeRun(run),
    status: run.status, stopReason: run.stopReason, stopExplain: explainStop(run.stopReason),
    generations: run.generations,
    baselineStrictPct: run.baseline.strictPct,
    championStrictPct: run.champion.strictPct,
    championProvenance: run.champion.provenance,
    deltaVsBaseline: run.champion.deltaVsBaseline,
    goalUnreachable: run.goalUnreachable,
    adoptableCandidates: run.adoptableCandidates.length,
    adoption: run.adoption,
    budget: { calls: run.budget.calls, remaining: run.budget.remaining },
  });
  return run;
}

/**
 * Human-readable run summary: what happened, why it stopped, what was NOT tried and
 * why. Mirrors upstream buildRunConclusion's contract (every stop produces an
 * explanation) without its model dependency.
 */
function summarizeRun(run) {
  if (!run || run.status === 'error') return { headline: `运行失败：${(run && run.error) || '选项不合法'}`, stopReason: run && run.stopReason, details: [] };
  const stopExplain = explainStop(run.stopReason);
  const details = [];
  details.push(`${run.mode} 模式，${run.generations} 代，基线 ${run.baseline.strictPct}% -> 冠军 ${run.champion.strictPct}%（${run.champion.provenance === 'baseline' ? '无候选通过门禁，冠军仍是基线' : '经门禁晋升'}，Δ${run.champion.deltaVsBaseline}pp）。`);
  if (run.goalUnreachable) {
    details.push('目标在本次动作空间内不可达（ceiling 低于 target）：已尽量逼近上限，剩余差距需要扩动作空间（如注入 proposeFn 覆盖 a2/a4/relabel）或人工解释未归因失败。');
  }
  const adoptable = run.adoptableCandidates || [];
  details.push(adoptable.length
    ? `${adoptable.length} 个候选达到 statistically_adoptable（confirmation 已复现）；采纳需人工授权写路径门禁。`
    : '无候选达到 statistically_adoptable；循环未推荐任何生产变更。');
  if ((run.unproposable || []).length) {
    const byReason = new Map();
    for (const u of run.unproposable) byReason.set(u.reason, (byReason.get(u.reason) || 0) + u.caseCount);
    details.push('确定性提案器诚实未覆盖：' + [...byReason.entries()].map(([reason, n]) => `${reason}（${n} 题）`).join('；') + '。需要注入 proposeFn（人工/授权模型）才能搜索这些动作。');
  }
  details.push(`评测消耗 ${run.budget.calls} 次 scorer 调用。循环未采纳、未回滚、未重写任何历史。`);
  return { headline: `${run.mode} 进化完成：${stopExplain}`, stopReason: run.stopReason, stopExplain, details };
}

/**
 * Authorized-adoption bridge. The loop itself NEVER adopts (safety constraint); when
 * a human authorizes adoption, this function re-derives the #204 adoptionChain from
 * the measurements stored on the branch, so the verdict comes from the same pure gate
 * code with the same evidence -- not from a remembered boolean. externalGatesPassed
 * must be asserted by the caller's write-path gates (schema/duplication/production
 * review); without it the chain stops at pending_external_gates, exactly as #204
 * designed.
 */
function adoptionPacket(run, branchId, opts = {}) {
  const branch = run && run.branches && run.branches[branchId];
  if (!branch) return { adoptable: false, verdict: 'unknown_branch', reason: `分支 ${branchId} 不存在` };
  if (!branch.evidence) {
    return { adoptable: false, verdict: 'no_stored_evidence', reason: '该分支没有存储的三票测量证据（只有 statistically_adoptable 分支有），无法复算采纳链' };
  }
  const ev = branch.evidence;
  const chain = G.adoptionChain({
    baseline: ev.baseline, candidate: ev.candidate, confirmation: ev.confirmation,
    trainIds: ev.trainIds, goal: opts.goal, externalGatesPassed: opts.externalGatesPassed === true,
  });
  return { ...chain, branchId, branchStatus: branch.status, armKey: branch.armKey };
}

module.exports = {
  DEFAULTS, STOP_REASONS, STOP_EXPLAIN, explainStop,
  normalizeRunOptions, splitDataset, checkRows, measureVariant,
  paretoDims, dominates, runEvolution, summarizeRun, adoptionPacket,
};
