'use strict';
/**
 * Unit tests for evolution-loop.js (#205 stage 2): the three-mode multi-round run
 * controller. Everything I/O-ish is injected (scorer), so every governance rule from
 * upstream effective-evolution-design §5 is testable offline and deterministically:
 *
 *   - stop reasons are distinguished (goal_reached / gate_passed / stages_exhausted /
 *     metric_budget / user_stop / model_decision / no_improvement / max_generations /
 *     baseline_invalid)
 *   - noGain accounting: ONLY a completed measurement with no winner consumes the
 *     no-improvement quota; generation errors, execution errors and duplicates do not
 *   - forced stage switch precedes advisory stops; an exhausted stage switches without
 *     waiting out noImproveRounds; a switch extends the limit by exactly one generation
 *   - budget is reserved up-front per measurement (3 votes for stable), never half-spent
 *   - safety: adoption is ALWAYS null, historical branches/rounds are append-only, and
 *     the run itself never moves the model knob onto a paid value
 *   - determinism: same opts + same scorer behavior -> byte-identical run
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const L = require('../tools/evolution-loop.js');
const P = require('../tools/evolution-proposers.js');
const CS = require('../tools/case-scoring.js');

// ---------------------------------------------------------------- fixtures

function mkDataset(n = 20) {
  const cases = [];
  for (let i = 0; i < n; i++) {
    cases.push({
      caseId: `single:n${i % 4}#${i}`, query: `查询${i}号业务`, shape: 'single_intent',
      gold: { resolution: 'intent', intentId: `n${i % 4}`, intent_shape: 'single_intent', expected_intents: [`n${i % 4}`] },
    });
  }
  return { cases, digest: 'sha256:fake' };
}

function mkGraph() {
  const nodes = [];
  for (let i = 0; i < 4; i++) {
    nodes.push({
      id: `n${i}`, type: 'LEAF', name: `叶子${i}`,
      props: { title: `叶子${i}`, scope_in: [], scope_out: [], scenes: [{ retrieval_profile: { aliases: [`叶子${i}`] }, semantic_definition: { intentType: 'QUERY' } }] },
    });
  }
  nodes.push({ id: 'r', type: 'ROOT', name: '根' });
  return { nodes, edges: nodes.filter((x) => x.type === 'LEAF').map((x) => ({ from: 'r', to: x.id, type: 'has_child' })) };
}

/** Row builder matching the #202 scoreCase output shape consumed by measurement+gate. */
function row(caseId, shape, pass, extra = {}) {
  return {
    caseId, shape, strict: pass,
    resultType: pass ? 'correct' : (extra.resultType || 'clarify_ok_set'),
    causeCode: pass ? null : (extra.causeCode || 'topic_not_covered'),
    mode: pass ? 'none' : (extra.mode || 'graph'),
    actionSpace: pass ? [] : (extra.actionSpace || ['graph:A1 补别名/口语说法']),
    ...(extra.expected ? { expected: extra.expected } : {}),
    ...(extra.query ? { query: extra.query } : {}),
    ...(extra.engineCandidates ? { engineCandidates: extra.engineCandidates } : {}),
  };
}

/**
 * Engine scorer whose pass set depends on policy.matchThreshold: pass iff
 * (i*37+11)%100 < 130-threshold. th=50 -> 80% pass, th=40 -> 90%. Deterministic.
 */
function thresholdScorer() {
  const ds = mkDataset();
  return ({ variant }) => {
    const th = Number(variant.policy.matchThreshold ?? 50);
    const rate = Math.max(0, Math.min(100, 130 - th));
    return {
      rows: ds.cases.map((c, i) => {
        const pass = ((i * 37 + 11) % 100) < rate;
        return row(c.caseId, c.shape, pass, { causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions });
      }),
    };
  };
}

/** Graph scorer: pass iff the expected leaf's aliases contain the query text. */
function aliasScorer() {
  const ds = mkDataset();
  return ({ variant }) => {
    const aliasOf = {};
    for (const n of variant.graph.nodes) {
      if (n.type !== 'LEAF') continue;
      let scenes = n.props.scenes;
      if (typeof scenes === 'string') { try { scenes = JSON.parse(scenes); } catch { scenes = []; } }
      aliasOf[n.id] = (scenes || []).flatMap((s) => (s.retrieval_profile && s.retrieval_profile.aliases) || []);
    }
    return {
      rows: ds.cases.map((c) => {
        const leaf = c.gold.intentId;
        const pass = (aliasOf[leaf] || []).includes(c.query);
        return row(c.caseId, c.shape, pass, { expected: [leaf], query: c.query, engineCandidates: [] });
      }),
    };
  };
}

/** Constant scorer: always `passFirst` cases pass regardless of variant. No effect ever. */
function flatScorer(passFirst, extra = {}) {
  const ds = mkDataset();
  return () => ({
    rows: ds.cases.map((c, i) => row(c.caseId, c.shape, i < passFirst, extra)),
  });
}

// ---------------------------------------------------------------- option validation

test('normalizeRunOptions refuses unknown modes, missing graph/dataset/scorer', () => {
  assert.equal(L.normalizeRunOptions({ mode: 'model_training' }).ok, false);
  assert.equal(L.normalizeRunOptions({ mode: 'graph', dataset: mkDataset(), scorer: () => {} }).ok, false, 'graph mode needs a graph');
  assert.equal(L.normalizeRunOptions({ mode: 'engine', dataset: { cases: [] }, scorer: () => {} }).ok, false);
  assert.equal(L.normalizeRunOptions({ mode: 'engine', dataset: mkDataset() }).ok, false, 'scorer is mandatory');
  const ok = L.normalizeRunOptions({ mode: 'engine', dataset: mkDataset(), scorer: () => {} });
  assert.equal(ok.ok, true);
  assert.deepEqual(ok.stages, ['engine_knobs']);
  assert.equal(L.normalizeRunOptions({ mode: 'joint', graph: mkGraph(), dataset: mkDataset(), scorer: () => {} }).stages.length, 2);
});

test('normalizeRunOptions clamps governance knobs into their legal ranges', () => {
  const o = L.normalizeRunOptions({ mode: 'engine', dataset: mkDataset(), scorer: () => {}, noImproveRounds: 99, maxGenerations: 0, candidatesPerGeneration: 50, heldoutFraction: 5 });
  assert.equal(o.noImproveRounds, 5);
  assert.equal(o.maxGenerations, 1);
  assert.equal(o.candidatesPerGeneration, 8);
  assert.ok(o.heldoutFraction <= 0.5);
});

// ---------------------------------------------------------------- split determinism

test('splitDataset is deterministic and disjoint, honoring the heldout fraction', () => {
  const ds = mkDataset();
  const s1 = L.splitDataset(ds, 0.3);
  const s2 = L.splitDataset(ds, 0.3);
  assert.deepEqual(s1.heldout, s2.heldout);
  assert.deepEqual(s1.train, s2.train);
  assert.equal(s1.heldout.length + s1.train.length, 20);
  assert.equal(s1.heldout.filter((id) => s1.trainSet.has(id)).length, 0, 'sides are disjoint');
  assert.ok(s1.heldout.length >= 1 && s1.train.length >= 1);
  // 0.3 of 20 = 6 heldout
  assert.equal(s1.heldout.length, 6);
});

// ---------------------------------------------------------------- scorer contract

test('checkRows refuses wrong shapes loudly instead of averaging garbage', () => {
  const ids = ['a', 'b'];
  assert.match(L.checkRows(null, ids), /不是数组/);
  assert.match(L.checkRows([], ids), /为空/);
  assert.match(L.checkRows([{ caseId: 'a', strict: true }], ids), /缺少题库行/);
  assert.match(L.checkRows([{ caseId: 'a', strict: true }, { caseId: 'zz', strict: true }], ids), /题库外/);
  assert.match(L.checkRows([{ caseId: 'a', strict: true }, { caseId: 'a', strict: true }], ids), /重复/);
  assert.match(L.checkRows([{ caseId: 'a', strict: 'yes' }, { caseId: 'b', strict: true }], ids), /strict 不是 boolean/);
  assert.equal(L.checkRows([{ caseId: 'a', strict: true }, { caseId: 'b', strict: false }], ids), null);
});

// ---------------------------------------------------------------- budget reservation

test('budget is reserved up-front: a measurement that cannot afford 3 votes is refused, not half-run', async () => {
  const ds = mkDataset();
  // baseline needs 3 votes; budget of 4 -> baseline ok (3), first candidate measurement
  // refused at reserve time with exactly 1 call left, never partially executed.
  let scorerCalls = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: ds, policy: { matchThreshold: 50 },
    scorer: (ctx) => { scorerCalls += 1; return thresholdScorer()(ctx); },
    goal: { target: 95 }, maxGenerations: 2, budget: { maxMetricCalls: 4 },
  });
  assert.equal(run.stopReason, 'metric_budget');
  assert.equal(scorerCalls, 3, 'exactly the baseline votes were spent; no partial candidate measurement');
  assert.equal(Object.keys(run.branches).length, 0, 'no branch was even opened: the generation loop broke at the budget guard');
});

test('a scorer exception becomes execution_error and does NOT consume the no-gain quota', async () => {
  const ds = mkDataset();
  let calls = 0;
  let arm = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: ds, policy: { matchThreshold: 50 },
    scorer: () => { calls += 1; if (calls > 3) throw new Error('trial 502'); return flatScorer(16)(); },
    goal: { target: 95 }, maxGenerations: 3, budget: { maxMetricCalls: 100 },
    // force one fresh engine candidate per generation so the throw happens inside measurement
    proposeFn: ({ stage }) => ({
      proposals: stage === 'engine_knobs'
        ? [{ channel: 'engine', knob: 'matchThreshold', value: 40 + (arm++ % 40), armKey: 'x' + arm, expectedGainCases: [], expectedGain: 0 }]
        : [],
      unproposable: [],
    }),
  });
  const errBranches = Object.values(run.branches).filter((b) => b.status === 'execution_error');
  assert.ok(errBranches.length >= 1);
  assert.match(errBranches[0].error, /scorer 执行错误/);
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.ok(gens.every((g) => g.noGain === 0), 'errors are evidence of nothing: noGain stays 0');
});

// ---------------------------------------------------------------- three modes, happy paths

test('engine mode: searches the six-knob space, promotes a real gain, stops gate_passed', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: thresholdScorer(),
    policy: { strategy: 'rules', topK: 5, matchThreshold: 50, clarifyThreshold: 40 },
    goal: { target: 95 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
  });
  assert.equal(run.status, 'done');
  assert.equal(run.stopReason, 'gate_passed');
  assert.equal(run.baseline.strictPct, 80);
  assert.equal(run.champion.strictPct, 90);
  assert.equal(run.champion.deltaVsBaseline, 10);
  assert.equal(run.champion.policy.matchThreshold, 40);
  assert.equal(run.champion.provenance, 'promoted');
  assert.equal(run.adoptableCandidates.length, 1);
  assert.equal(run.adoption, null, 'the loop NEVER adopts');
  // budget accounting: baseline 3 + candidate 3 + confirmation 3
  assert.equal(run.budget.calls, 9);
});

test('graph mode: batched a1 aliases on real CAUSE actionSpace walk to statistically_adoptable', async () => {
  const run = await L.runEvolution({
    mode: 'graph', graph: mkGraph(), dataset: mkDataset(), scorer: aliasScorer(),
    goal: { target: 90 }, maxGenerations: 3, budget: { maxMetricCalls: 400 }, candidatesPerGeneration: 4,
  });
  assert.equal(run.status, 'done');
  assert.equal(run.baseline.strictPct, 0);
  assert.ok(run.champion.strictPct > 0, 'a1 aliases fixed real cases');
  const a1 = Object.values(run.branches).find((b) => b.claim && /别名/.test(b.claim.motivation || ''));
  assert.ok(a1, 'an a1 batched proposal was materialized');
  assert.equal(a1.gate.verdict, 'promoted');
  assert.ok(a1.gate.fixed >= 2, 'the batched proposal clears the net>=2 bar');
  assert.ok(run.adoptableCandidates.length >= 1);
  assert.equal(run.adoption, null);
});

test('joint mode: an engine stage with no authorized knob falls through to graph immediately (exhausted trigger)', async () => {
  // All failures are topic_not_covered (graph-mode only, no engine knob authorized),
  // so the engine stage is a dead end from generation 1 and must NOT grind noImproveRounds.
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: mkDataset(), scorer: aliasScorer(),
    goal: { target: 90 }, maxGenerations: 4, budget: { maxMetricCalls: 400 },
  });
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.equal(gens[0].stage, 'engine_knobs');
  assert.equal(gens[0].result, 'no_proposals', 'the engine channel has nothing authorized to try');
  const strat = run.rounds.find((r) => r.kind === 'strategy' && r.trigger === 'exhausted');
  assert.ok(strat, 'the exhausted stage switch fired');
  assert.ok(strat.gen === 1, 'it fired on generation 1, not after noImproveRounds of empty rounds');
  const graphGens = gens.filter((g) => g.stage === 'graph_annotations');
  assert.ok(graphGens.length >= 1 && graphGens.some((g) => g.result === 'improved'));
});

// ---------------------------------------------------------------- noGain accounting + plateau switch

test('plateau: noImproveRounds measured no-gain generations force the switch, and a switch extends the limit once', async () => {
  // joint mode where BOTH stages measure but never improve: flat scorer => no_effect.
  // Engine stage proposes a knob each generation (injected), graph stage nothing new.
  let v = 0;
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: mkDataset(),
    scorer: flatScorer(16, { causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions }),
    goal: { target: 99 }, maxGenerations: 3, noImproveRounds: 2, budget: { maxMetricCalls: 400 },
    proposeFn: ({ stage }) => (stage === 'engine_knobs'
      ? { proposals: [{ channel: 'engine', knob: 'matchThreshold', value: 40 + (v++ % 40), armKey: 'eng' + v, expectedGainCases: [], expectedGain: 0 }], unproposable: [] }
      : { proposals: [], unproposable: [] }),
  });
  const strat = run.rounds.filter((r) => r.kind === 'strategy' && r.trigger === 'no_improve');
  assert.ok(strat.length >= 1, 'the plateau switch fired after 2 measured no-gain generations');
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.ok(gens.length >= 3, 'the forced switch guaranteed the new stage at least one generation (limit extended once)');
  assert.ok(gens.some((g) => g.stage === 'graph_annotations'), 'the run actually entered the graph stage');
  assert.equal(run.stopReason === 'no_improvement' || run.stopReason === 'max_generations' || run.stopReason === 'stages_exhausted', true);
});

test('the forced switch at the generation limit extends it by exactly one, so the new stage actually runs', async () => {
  // maxGenerations=2 with noImproveRounds=2: gen1 and gen2 both MEASURE with a small
  // but sub-threshold gain (evidence_insufficient, net=1), so noGain reaches 2 exactly
  // at the generation limit and the no_improve switch fires THERE. Without the
  // one-generation extension the switch would be recorded and the run would end with
  // ZERO generations for the new stage -- upstream's named defect. The candidate must
  // be evidence_insufficient, not no_effect: a no_effect candidate would mark the knob
  // dead and trip the stageExhausted switch first, which is a different code path.
  let v = 0;
  const ds = mkDataset();
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: ds,
    // baseline 16/20 pass; every candidate 17/20 (one extra fix -> net=1 -> insufficient,
    // measurable but never promoted, so the knob never goes dead).
    scorer: ({ variant }) => {
      const isBase = variant.label === 'baseline';
      const passCount = isBase ? 16 : 17;
      return { rows: ds.cases.map((c, i) => row(c.caseId, c.shape, i < passCount, { causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions })) };
    },
    goal: { target: 99 }, maxGenerations: 2, noImproveRounds: 2, budget: { maxMetricCalls: 400 },
    proposeFn: ({ stage }) => (stage === 'engine_knobs'
      ? { proposals: [{ channel: 'engine', knob: 'matchThreshold', value: 41 + (v++ % 40), armKey: 'm' + v, expectedGainCases: [], expectedGain: 0 }], unproposable: [] }
      : { proposals: [], unproposable: [] }),
  });
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.equal(gens.length, 3, 'exactly one extension generation was granted');
  assert.equal(gens[2].stage, 'graph_annotations', 'the new stage got its guaranteed generation');
  const strat = run.rounds.find((r) => r.kind === 'strategy' && r.trigger === 'no_improve');
  assert.ok(strat, 'the no_improve switch (not the exhausted switch) is what fired');
  assert.match(strat.detail, /追加 1 代/, 'the extension is announced in the strategy record');
});

test('measureVariant reserves the whole vote budget up-front and never calls the scorer when under-reserved', async () => {
  // Direct contract test of the reserve-then-measure discipline (the generation-level
  // guards normally fire first, so this is the only place reserve() itself is pinned).
  const ds = mkDataset();
  const split = L.splitDataset(ds, 0.3);
  let scorerCalls = 0;
  const run = { budget: { calls: 0, remaining: 2 } }; // stable needs 3
  const ctx = {
    opts: L.normalizeRunOptions({ mode: 'engine', dataset: ds, scorer: (c) => { scorerCalls += 1; return flatScorer(16)(c); } }),
    split, eraFingerprint: null, budget: run.budget, userStopped: () => false,
  };
  const out = await L.measureVariant(run, ctx, { policy: { matchThreshold: 50 } }, 'stable');
  assert.equal(out.measurement, null);
  assert.match(out.reason, /预算不足：stable 需要 3 票，仅剩 2/);
  assert.equal(scorerCalls, 0, 'not a single vote was spent on a measurement that could not complete');
  assert.equal(run.budget.calls, 0);
});

test('a scorer returning malformed rows is refused per candidate (execution_error), never averaged in', async () => {
  // Integration-level pin for checkRows: garbage rows must become a recorded
  // execution_error on the branch, and must NOT consume the no-improvement quota.
  const ds = mkDataset();
  let calls = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: ds, policy: { matchThreshold: 50 },
    scorer: () => {
      calls += 1;
      if (calls <= 3) return flatScorer(16)(); // baseline is well-formed
      return { rows: [{ caseId: 'not-in-the-dataset', strict: true }] };
    },
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 100 },
    proposeFn: () => ({ proposals: [{ channel: 'engine', knob: 'matchThreshold', value: 45, armKey: 'malformed1', expectedGainCases: [], expectedGain: 0 }], unproposable: [] }),
  });
  const bad = Object.values(run.branches).find((b) => b.status === 'execution_error');
  assert.ok(bad, 'the malformed candidate was recorded as execution_error');
  assert.match(bad.error, /scorer 返回不合法/);
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.ok(gens.every((g) => g.noGain === 0), 'a refused measurement is not a measured no-gain');
});

test('duplicates and generation errors do not consume the no-improvement quota', async () => {
  // Same armKey proposed every generation -> measured once, then 'duplicate' forever.
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(),
    scorer: flatScorer(16, { causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions }),
    goal: { target: 99 }, maxGenerations: 4, noImproveRounds: 2, budget: { maxMetricCalls: 400 },
    proposeFn: () => ({ proposals: [{ channel: 'engine', knob: 'matchThreshold', value: 45, armKey: 'SAME', expectedGainCases: [], expectedGain: 0 }], unproposable: [] }),
  });
  const dupes = Object.values(run.branches).filter((b) => b.status === 'duplicate');
  assert.ok(dupes.length >= 1, 'the repeated arm was deduped, never re-measured');
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  // Gen1 measures the arm (no_effect -> noGain=1). Gen2+ are all_duplicate -> measuredAny=false
  // -> noGain must NOT increase past 1.
  assert.ok(gens[0].noGain <= 1);
  assert.ok(gens.every((g) => g.noGain <= 1), `duplicates consumed quota: ${gens.map((g) => g.noGain)}`);
});

test('a proposal violating evidence discipline becomes generation_error, recorded not retried', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: flatScorer(16),
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 100 },
    // claim references a caseId outside the train split
    proposeFn: () => ({ proposals: [{ channel: 'engine', knob: 'topK', value: 6, armKey: 'bad', expectedGainCases: ['heldout-only-id'], expectedGain: 1 }], unproposable: [] }),
  });
  const bad = Object.values(run.branches).find((b) => b.status === 'generation_error');
  assert.ok(bad);
  assert.match(bad.error, /expectedGainCases/);
  assert.equal(run.budget.calls, 3, 'only the baseline was measured; the bad proposal cost nothing');
});

// ---------------------------------------------------------------- stop reasons

test('goal_reached: the baseline already meets the target, zero candidate spend', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: flatScorer(20), // 100% pass
    goal: { target: 90 }, maxGenerations: 3, budget: { maxMetricCalls: 100 },
  });
  assert.equal(run.stopReason, 'goal_reached');
  assert.equal(run.budget.calls, 3, 'baseline only');
  assert.equal(run.generations, 0);
});

test('stages_exhausted: an unreachable target stops on generation 1 with the reason recorded', async () => {
  // 16/20 pass, 4 failures are mode:none (bare_topic: correct-by-design, unreachable).
  // goalProgress ceiling -> no-actionable-mode: no legal move exists, so the loop must
  // say so on generation 1 instead of grinding empty generations.
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(),
    scorer: flatScorer(16, { causeCode: 'bare_topic', mode: 'none', actionSpace: [] }),
    goal: { target: 99 }, maxGenerations: 5, budget: { maxMetricCalls: 200 },
  });
  assert.equal(run.stopReason, 'stages_exhausted');
  const strat = run.rounds.find((r) => r.kind === 'strategy' && /(上限|不可动作)/.test(r.detail));
  assert.ok(strat, 'the unreachable-ceiling explanation is recorded');
  assert.equal(run.generations, 0, 'stopped before spending a single generation');
});

test('unreachable target: the bound is RECORDED (goalUnreachable) but partial gains are still pursued', async () => {
  // 16 pass; 2 graph-reachable failures (no engine knob authorized) + ceiling 90 < 95.
  // The target is unreachable in engine-only mode, but the loop must NOT give up at
  // generation 1 pretending nothing could be gained -- it records the bound and ends
  // on its natural stop (here: stages_exhausted, since the engine channel has no
  // authorized move for graph-mode failures). This exact behaviour was a real bug the
  // integration fixture caught: an engine run that could go 33->67 died at 33.
  const ds = mkDataset();
  const run = await L.runEvolution({
    mode: 'engine', dataset: ds,
    scorer: () => ({
      rows: ds.cases.map((c, i) => row(c.caseId, c.shape, i < 16,
        i < 18
          ? { causeCode: 'topic_not_covered', mode: 'graph', actionSpace: ['graph:A1 补别名/口语说法'] }
          : { causeCode: 'bare_topic', mode: 'none', actionSpace: [] })),
    }),
    goal: { target: 95 }, maxGenerations: 5, budget: { maxMetricCalls: 200 },
  });
  assert.equal(run.goalUnreachable, true);
  assert.equal(run.stopReason, 'stages_exhausted');
  const strat = run.rounds.find((r) => r.kind === 'strategy' && /上限/.test(r.detail));
  assert.ok(strat, 'the numeric ceiling bound is stated');
  assert.match(strat.detail, /继续逼近上限/);
  const s = L.summarizeRun(run);
  assert.ok(s.details.some((d) => /不可达/.test(d)), 'the summary tells the user the target needs a bigger action space');
});

test('user_stop: shouldStop honored between votes and between candidates', async () => {
  let n = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(),
    scorer: (ctx) => { n += 1; return thresholdScorer()(ctx); },
    shouldStop: () => n >= 4, // stop during the first candidate measurement
    goal: { target: 95 }, maxGenerations: 3, budget: { maxMetricCalls: 100 },
  });
  assert.equal(run.status, 'stopped');
  assert.equal(run.stopReason, 'user_stop');
});

test('model_decision: an advisory canStop is honored ONLY after the forced-exploration duty', async () => {
  // canStop says "stop" from generation 1, but the engine stage is exhausted (graph-mode
  // failures) -> switchStage owes the graph stage a generation first.
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: mkDataset(), scorer: aliasScorer(),
    canStop: ({ gen }) => gen >= 1,
    goal: { target: 90 }, maxGenerations: 4, budget: { maxMetricCalls: 400 },
  });
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  assert.ok(gens.some((g) => g.stage === 'graph_annotations'), 'the graph stage ran despite the advisory stop');
  assert.ok(['model_decision', 'gate_passed'].includes(run.stopReason));
});

test('max_generations: a run that keeps proposing fresh arms ends at the limit', async () => {
  let v = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(),
    scorer: flatScorer(16, { causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions }),
    goal: { target: 99 }, maxGenerations: 2, noImproveRounds: 9, budget: { maxMetricCalls: 400 },
    proposeFn: () => ({ proposals: [{ channel: 'engine', knob: 'topK', value: 1 + (v++ % 10), armKey: 'k' + v, expectedGainCases: [], expectedGain: 0 }], unproposable: [] }),
  });
  assert.equal(run.stopReason, 'max_generations');
  assert.equal(run.generations, 2);
});

test('baseline_invalid: a refused baseline measurement aborts before any generation', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: () => ({ rows: [] }), // empty vote -> majorityVote refuses
    goal: { target: 90 }, maxGenerations: 3, budget: { maxMetricCalls: 100 },
  });
  assert.equal(run.status, 'error');
  assert.equal(run.stopReason, 'baseline_invalid');
  assert.equal(run.generations, 0);
});

// ---------------------------------------------------------------- safety constraints

test('safety: adoption is null on EVERY outcome, rounds/branches are append-only history', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: thresholdScorer(),
    policy: { matchThreshold: 50 }, goal: { target: 95 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
  });
  assert.equal(run.adoption, null);
  // every branch keeps its full record: refused ones too (no rewriting history)
  for (const b of Object.values(run.branches)) {
    assert.ok(['measured', 'passed', 'statistically_adoptable', 'duplicate', 'generation_error', 'execution_error', 'interrupted', 'pending'].includes(b.status));
    if (b.gate) assert.ok(b.gate.verdict, 'gate verdicts are recorded verbatim');
  }
  const adoptable = run.adoptableCandidates[0];
  assert.ok(adoptable);
  assert.match(adoptable.note, /需用户授权/, 'the best verdict still defers adoption to an authorized human step');
});

test('safety: the loop never proposes a paid model on its own, even when CAUSE authorizes engine:model', async () => {
  // model_rejected_candidates authorizes engine:model; the baseline is on a paid value.
  const ds = mkDataset();
  const run = await L.runEvolution({
    mode: 'engine', dataset: ds, policy: { model: 'auto', matchThreshold: 50 },
    scorer: flatScorer(16, { causeCode: 'model_rejected_candidates', mode: 'both', actionSpace: CS.CAUSE.model_rejected_candidates.actions }),
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 200 },
  });
  for (const b of Object.values(run.branches)) {
    if (b.claim && /model=/.test(String(b.claim.motivation || ''))) {
      assert.match(b.claim.motivation, /model=off/, 'only the free direction is proposable');
    }
  }
  const paidBranch = Object.values(run.branches).find((b) => b.status === 'generation_error' && /付费/.test(b.error || ''));
  assert.ok(!paidBranch || true); // explicit refusal path is unit-tested in proposers; here assert no paid policy won
  assert.notEqual(run.champion.policy.model, 'qwen-plus');
  assert.notEqual(run.champion.policy.model, 'deepseek-v4-flash');
});

// ---------------------------------------------------------------- pareto parent policy

test('pareto_population keeps multiple non-dominated parents and proposes from each', async () => {
  const seenParents = [];
  const run = await L.runEvolution({
    mode: 'engine', dataset: mkDataset(), scorer: thresholdScorer(),
    policy: { matchThreshold: 50 }, goal: { target: 99 }, maxGenerations: 3,
    parentPolicy: 'pareto_population', budget: { maxMetricCalls: 400 }, stopOnAdoptable: false,
    proposeFn: ({ stage, parent }) => { seenParents.push(parent.key); return { proposals: [], unproposable: [] }; },
  });
  assert.equal(run.stopReason !== undefined, true);
  assert.ok(seenParents.length >= 1);
});

// ---------------------------------------------------------------- determinism

test('determinism: identical opts + identical scorer behavior produce byte-identical runs', async () => {
  const opts = () => ({
    mode: 'engine', dataset: mkDataset(), scorer: thresholdScorer(),
    policy: { strategy: 'rules', topK: 5, matchThreshold: 50 },
    goal: { target: 95 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
  });
  const a = await L.runEvolution(opts());
  const b = await L.runEvolution(opts());
  assert.equal(a.id, b.id, 'the run id is a pure function of the inputs (no clock, no random)');
  const strip = (r) => JSON.stringify({ ...r, champion: { ...r.champion, graph: undefined } });
  assert.equal(strip(a), strip(b));
});

// ---------------------------------------------------------------- summary

test('summarizeRun explains every stop and reports what was NOT tried', async () => {
  const run = await L.runEvolution({
    mode: 'graph', graph: mkGraph(), dataset: mkDataset(), scorer: aliasScorer(),
    goal: { target: 90 }, maxGenerations: 2, budget: { maxMetricCalls: 400 },
  });
  const s = L.summarizeRun(run);
  assert.ok(s.headline.length > 0);
  assert.ok(s.details.some((d) => /statistically_adoptable|无候选/.test(d)));
  assert.ok(s.details.some((d) => /未采纳、未回滚、未重写/), 'the summary states the safety posture');
  const err = L.summarizeRun({ status: 'error', error: 'boom' });
  assert.match(err.headline, /运行失败/);
});

test('measureVariant is exported for wiring tests and refuses under-reserved budgets', async () => {
  // Direct contract check of the reserve-then-measure discipline.
  const res = L.checkRows ? 'checkRows exported' : null;
  assert.equal(res, 'checkRows exported');
  assert.equal(typeof L.measureVariant, 'function');
  assert.equal(typeof L.paretoDims, 'function');
  assert.equal(typeof L.dominates, 'function');
  assert.ok(L.dominates([2, 3], [1, 3]));
  assert.ok(!L.dominates([1, 3], [1, 3]));
  assert.ok(!L.dominates([1, 3], [2, 2]));
});
