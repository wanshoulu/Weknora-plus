'use strict';
/**
 * Offline guards for the promotion gate (#204 stage 1d).
 *
 * This file is the UNIT half: every verdict branch, every statistical helper and
 * every tolerance is pinned in isolation with hand-computed expectations. The
 * end-to-end half -- a fake scorer that randomly flips one borderline case, and a
 * deterministic-gain fixture walking the full adoption chain -- lives in
 * evolution-gate.integration.test.js, because that is where "single vote can
 * promote noise" can actually be observed.
 *
 * WHY A STRUCTURED VERDICT, NOT A BOOLEAN
 * Every refusal here names the reason and carries the numbers behind it. A bare
 * pass/fail is how a bad era boundary gets argued away six weeks later: nobody can
 * tell whether the gate refused on statistics, on case-count drift, or on a
 * fingerprint break. Same philosophy as #203's `breaks` list.
 *
 * THE HONESTY RULES THIS FILE ENFORCES
 *   - the ceiling is an ACTION-SPACE BOUND, never a recovery-rate forecast
 *     (upstream hardcoded 0.25 and computed a fake 77.2% ceiling forever)
 *   - unattributed failures make the ceiling UNKNOWABLE, not optimistic
 *   - relaxed_pct is never invented (our scoreCase does not emit one)
 *   - a baseline-failing case is QUARANTINED, not enforced (upstream rsi_t214:
 *     one legacy failure vetoed 6 of 8 branches permanently)
 *   - 1 fix / 0 breaks is evidence_insufficient, NOT a promotion
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const G = require('../tools/goal-gate.js');
const M = require('../tools/measurement.js');
const FP = require('../tools/engine-fingerprint.js');
const CS = require('../tools/case-scoring.js');

// ------------------------------------------------------------- fixture helpers

/** A row shaped like #202 scoreCase output. causeCode must be a real CAUSE key,
 *  otherwise deficits() counts it unattributed and the ceiling tests change meaning. */
function row(caseId, shape, strict, extra = {}) {
  const cause = extra.causeCode !== undefined ? extra.causeCode : (strict ? null : 'topic_not_covered');
  return {
    caseId,
    query: `q-${caseId}`,
    shape: shape || 'single_intent',
    strict,
    resultType: strict ? 'correct' : 'clarify_ok_set',
    causeCode: cause,
    mode: strict ? 'none' : (CS.CAUSE[cause] ? CS.CAUSE[cause].mode : 'unknown'),
    actionSpace: strict ? [] : (CS.CAUSE[cause] ? ['graph'] : []),
    ...extra,
  };
}

/**
 * Build a complete measurement result the way majorityVote would, from a per-case
 * verdict plan. Goes through the REAL aggregator so the gate is never tested against
 * a hand-shaped object that majorityVote could not actually produce.
 * `voteFingerprint` stamps each individual run (the era guard); `fingerprint` is the
 * identity echoed on the result. They differ only when a test needs a measurement that
 * succeeded but carries a malformed identity.
 */
function measurement(plan, opts = {}) {
  const votes = [];
  const vfp = opts.voteFingerprint === undefined ? opts.fingerprint : opts.voteFingerprint;
  for (let r = 0; r < 3; r++) {
    votes.push({ rows: plan.map((c) => row(c.caseId, c.shape, r < c.yesOf, c.extra)), fingerprint: vfp });
  }
  return M.majorityVote(votes, { mode: opts.mode || 'stable', fingerprint: opts.fingerprint, trainIds: opts.trainIds });
}

/** n cases of one shape, `passCount` of which pass. */
function uniform(n, passCount, shape = 'single_intent', extra = {}) {
  return Array.from({ length: n }, (_, i) => ({ caseId: `c${i + 1}`, shape, yesOf: i < passCount ? 3 : 0, extra }));
}

/** Same as `uniform` but the verdict is given per-case, so before/after can differ. */
function fromVerdicts(verdicts, shape = 'single_intent', extra = {}) {
  return verdicts.map((v, i) => ({ caseId: v.id || `c${i + 1}`, shape, yesOf: v.pass ? 3 : 0, extra: v.extra || extra }));
}

function fp(over = {}) {
  return {
    protoRev: 1, engineSha: 'aaaa11112222', engineMode: 'offline-deterministic',
    keyPresence: { DEEPSEEK_KEY: false, QWEN_KEY: false },
    semanticEndpoint: 'http://172.20.0.1:61462 BAAI/bge-small-zh-v1.5',
    policySha: 'bbbb33334444', datasetSha: 'cccc55556666', caseCount: 163, ...over,
  };
}

// ------------------------------------------------------- 1. goal normalization

test('the only promotable metric is strict_pct; asking for partial credit throws', () => {
  assert.equal(G.normalizeGoal({}).metric, 'strict_pct');
  assert.equal(G.normalizeGoal({ metric: 'strict_pct' }).metric, 'strict_pct');
  assert.throws(() => G.normalizeGoal({ metric: 'relaxed_pct' }), /仅支持完全正确率 strict_pct/);
  assert.throws(() => G.normalizeGoal({ metric: 'f1' }), /strict_pct/);
});

test('target accepts 1-100 and the targetStrict alias, and rejects everything else', () => {
  assert.equal(G.normalizeGoal({ target: 90 }).target, 90);
  assert.equal(G.normalizeGoal({ targetStrict: 70 }).target, 70);
  assert.equal(G.normalizeGoal({}).target, 85, 'default target');
  assert.equal(G.normalizeGoal({ target: 1 }).target, 1);
  assert.equal(G.normalizeGoal({ target: 100 }).target, 100);
  for (const bad of [0, 101, -5, NaN, Infinity, 'high']) {
    assert.throws(() => G.normalizeGoal({ target: bad }), /目标精度须为 1–100/, `target=${bad}`);
  }
});

test('minEffect has a 0.1pp floor: a zero-effect gate would promote a candidate that fixed nothing', () => {
  assert.equal(G.normalizeGoal({}).minEffect, 1);
  assert.equal(G.normalizeGoal({ minEffect: 2.5 }).minEffect, 2.5);
  assert.equal(G.normalizeGoal({ mde: 3 }).minEffect, 3, 'the upstream field name is accepted');
  assert.equal(G.normalizeGoal({ minEffect: 0.1 }).minEffect, 0.1);
  for (const bad of [0, -1, 51, NaN, 'x']) {
    assert.throws(() => G.normalizeGoal({ minEffect: bad }), /最小效应量须为 0.1–50/, `minEffect=${bad}`);
  }
});

test('alpha is bounded to [0.001, 0.2] so significance cannot be defined away', () => {
  assert.equal(G.normalizeGoal({}).alpha, 0.05);
  assert.equal(G.normalizeGoal({ alpha: 0.01 }).alpha, 0.01);
  for (const bad of [0, 1, -0.05, 0.5, NaN]) {
    assert.throws(() => G.normalizeGoal({ alpha: bad }), /显著性水平须为 0.001–0.2/, `alpha=${bad}`);
  }
});

test('safeGoal falls back to defaults instead of throwing mid-loop, and note is truncated', () => {
  const safe = G.safeGoal({ metric: 'relaxed_pct', target: 900 });
  assert.deepEqual(safe, { ...G.DEFAULTS, note: '' });
  assert.ok(Object.isFrozen(G.DEFAULTS));
  assert.equal(G.normalizeGoal({ note: 'x'.repeat(500) }).note.length, 200);
  assert.equal(G.normalizeGoal({ note: 42 }).note, '', 'a non-string note is dropped, not stringified');
  for (const bad of [null, undefined, 7, 'x']) {
    assert.deepEqual(G.safeGoal(bad), { ...G.DEFAULTS, note: '' });
  }
});

// ------------------------------------------------------- 2. statistical helpers

test('mdeFor shrinks with sample size and peaks at p=50 (hand-computed)', () => {
  // 196*sqrt(2*0.25/20) = 196*0.158114 = 30.99
  assert.equal(G.mdeFor(20, 50), 30.99);
  // 196*sqrt(2*0.69*0.31/163) = 10.04 -- our real set: 69% over 163 cases
  assert.equal(G.mdeFor(163, 69), 10.04);
  assert.ok(G.mdeFor(200, 50) < G.mdeFor(20, 50), 'more data detects a smaller effect');
  assert.ok(G.mdeFor(100, 50) > G.mdeFor(100, 90), 'p=50 is the worst case');
  assert.ok(G.mdeFor(100, 10) === G.mdeFor(100, 90), 'symmetric around 50');
});

test('mdeFor returns null rather than a number for unusable input', () => {
  assert.equal(G.mdeFor(0, 50), null);
  assert.equal(G.mdeFor(-1, 50), null);
  assert.equal(G.mdeFor(10, NaN), null);
  assert.equal(G.mdeFor(10, undefined), null);
  // p outside [0,100] is clamped, not propagated as a negative variance.
  assert.ok(Number.isFinite(G.mdeFor(10, 0)), 'p=0 clamps to 1e-6 instead of dividing by zero');
  assert.ok(Number.isFinite(G.mdeFor(10, 100)));
});

test('binomTwoSided is the exact two-sided tail, clamped to 1', () => {
  assert.equal(G.binomTwoSided(0, 0), 1, 'no discordant pairs carries no information');
  // 2 * P(X<=0 | n=5, p=.5) = 2/32
  assert.equal(+G.binomTwoSided(0, 5).toFixed(6), 0.0625);
  // 2 * P(X<=0 | n=10) = 2/1024
  assert.equal(+G.binomTwoSided(0, 10).toFixed(6), 0.001953);
  // 2 * P(X<=1 | n=4) = 2*(1+4)/16 = 0.625
  assert.equal(+G.binomTwoSided(1, 4).toFixed(6), 0.625);
  // 2 * P(X<=2 | n=4) = 2*(1+4+6)/16 = 1.375 -> clamped
  assert.equal(G.binomTwoSided(2, 4), 1);
  assert.equal(G.binomTwoSided(3, 3), 1, 'the whole tail doubles past 1 and must clamp');
  // Monotone: a larger minority tail is less significant.
  assert.ok(G.binomTwoSided(0, 8) < G.binomTwoSided(1, 8));
});

// ----------------------------------------------------------------- 3. McNemar

test('mcnemar counts only discordant pairs; concordant pairs never move the p-value', () => {
  const before = [row('a', 's', true), row('b', 's', false), row('c', 's', true), row('d', 's', false)];
  const after = [row('a', 's', true), row('b', 's', true), row('c', 's', false), row('d', 's', false)];
  const mc = G.mcnemar(before, after);
  assert.equal(mc.paired, 4);
  assert.equal(mc.both, 1, 'a passes both times');
  assert.equal(mc.fixed, 1, 'b: fail -> pass');
  assert.equal(mc.broken, 1, 'c: pass -> fail');
  assert.equal(mc.neither, 1, 'd fails both times');
  assert.equal(mc.unpaired, 0);
  assert.equal(mc.deltaCases, 0);
  assert.equal(mc.n, 2, 'only the two discordant pairs carry information');
  assert.equal(mc.pValue, 1, '1 fix / 1 break is maximally non-significant');
});

test('adding 1000 concordant pairs does not make a 1-fix/1-break result significant', () => {
  // The classic McNemar property, asserted because a naive proportion test would
  // "significantly" detect a 0.1pp difference over 1000 cases. Flip one baseline-pass
  // case to fail and one baseline-fail case to pass: exactly one discordant pair each way.
  const plan = uniform(1000, 900);
  const before = plan.map((c) => row(c.caseId, c.shape, c.yesOf > 0));
  const after = before.map((r, i) => (i === 0 || i === 999 ? { ...r, strict: !r.strict } : r));
  const mc = G.mcnemar(before, after);
  assert.equal(mc.paired, 1000);
  assert.equal(mc.both, 899);
  assert.equal(mc.neither, 99);
  assert.equal(mc.fixed, 1, 'c1000: fail -> pass');
  assert.equal(mc.broken, 1, 'c1: pass -> fail');
  assert.equal(mc.n, 2);
  assert.equal(mc.pValue, 1, '2*P(X<=1|n=2) = 1.5, clamped to 1 -- no information at all');
  assert.equal(mc.deltaCases, 0);
});

test('mcnemar returns null when there is no pairing, so the caller falls back to MDE', () => {
  assert.equal(G.mcnemar([], []), null);
  assert.equal(G.mcnemar(null, null), null);
  assert.equal(G.mcnemar('x', 'y'), null);
  assert.equal(G.mcnemar([row('a', 's', true)], []), null);
  assert.equal(G.mcnemar([], [row('a', 's', true)]), null);
});

test('cases present on only one side are counted unpaired, not silently dropped', () => {
  const before = [row('a', 's', true), row('b', 's', false), row('ghost', 's', false)];
  const after = [row('a', 's', true), row('b', 's', true), row('new', 's', true)];
  const mc = G.mcnemar(before, after);
  assert.equal(mc.paired, 2);
  assert.equal(mc.unpaired, 1, 'ghost has no counterpart');
  assert.equal(mc.fixed, 1);
  assert.equal(mc.broken, 0);
  // Positive control: the unpaired case did NOT get counted as a fix.
  assert.equal(mc.deltaCases, 1);
});

test('mcnemar pairs on caseId, not on row order', () => {
  const before = [row('a', 's', false), row('b', 's', true)];
  const after = [row('b', 's', true), row('a', 's', true)]; // same content, shuffled
  const mc = G.mcnemar(before, after);
  assert.equal(mc.fixed, 1);
  assert.equal(mc.broken, 0);
  assert.equal(mc.both, 1);
  assert.equal(mc.unpaired, 0);
});

test('a zero-break multi-fix result is exactly the hand-computed tail', () => {
  const before = [row('a', 's', false), row('b', 's', false), row('c', 's', false), row('d', 's', false), row('e', 's', false)];
  const after = before.map((r) => ({ ...r, strict: true }));
  const mc = G.mcnemar(before, after);
  assert.equal(mc.fixed, 5);
  assert.equal(mc.broken, 0);
  assert.equal(mc.n, 5);
  assert.equal(mc.pValue, 0.0625, '2/32 -- five clean fixes are NOT yet significant at alpha=0.05');
});

// --------------------------------------------------------------- 4. tolerances

test('toleranceFor has a 0.5pp floor for strict_pct so judge noise cannot trip it', () => {
  // n=2033 -> 100/n = 0.049pp, absurdly tight; the floor exists for exactly this.
  assert.equal(G.toleranceFor(2033), 0.5);
  // 100/163 = 0.6135pp: our real derived set sits just above the floor.
  assert.ok(Math.abs(G.toleranceFor(163) - 100 / 163) < 1e-9);
  assert.ok(G.toleranceFor(163) > 0.5, '163 cases give a slightly looser bound than the floor');
  assert.equal(G.toleranceFor(20), 5, '100/20 = 5pp on a small set');
  assert.equal(G.toleranceFor(200), 0.5, 'exactly at the floor');
  assert.equal(G.toleranceFor(0), 0.5, 'no cases -> the floor, not 0');
  // Monotone non-increasing in n: more data never loosens the bound.
  for (const n of [10, 50, 100, 500, 2000]) {
    assert.ok(G.toleranceFor(n) >= G.toleranceFor(n * 2), `tolerance must not widen with n at ${n}`);
  }
});

test('relaxed_pct tolerance has its own 2pp floor and never governs strict_pct', () => {
  assert.equal(G.toleranceFor(2033, 'relaxed_pct'), 2);
  assert.equal(G.toleranceFor(0, 'relaxed_pct'), 2);
  assert.ok(G.toleranceFor(163, 'relaxed_pct') !== G.toleranceFor(163));
});

test('shapeTolerance is ZERO for shapes with <=2 cases (one flip would be 50-100pp)', () => {
  assert.equal(G.shapeTolerance(0), 0);
  assert.equal(G.shapeTolerance(1), 0);
  assert.equal(G.shapeTolerance(2), 0);
  assert.equal(G.shapeTolerance(3), 20, 'capped at 20pp');
  assert.equal(G.shapeTolerance(10), 20);
  assert.equal(+G.shapeTolerance(11).toFixed(4), +(200 / 11).toFixed(4), '2*100/n past the cap point');
  assert.equal(G.shapeTolerance(100), 2);
});

// ------------------------------------------------------------- 5. goalProgress

test('goalProgress on an empty set reports the gap honestly instead of 0% or 100%', () => {
  const p = G.goalProgress({ target: 85 }, []);
  assert.equal(p.total, 0);
  assert.equal(p.current, 0);
  assert.equal(p.gapPts, 85);
  assert.equal(p.met, false);
  assert.equal(p.missingCases, 0);
  assert.equal(p.ceiling, null, 'no data means no ceiling, not an invented one');
  assert.match(p.summary, /尚无评测数据/);
  assert.deepEqual(p.byCause, []);
});

test('goalProgress arithmetic: current / gap / missingCases / met', () => {
  const p = G.goalProgress({ target: 85 }, M.majorityVote([{ rows: uniform(20, 16).map((c) => row(c.caseId, c.shape, c.yesOf > 0)) }], { mode: 'screening' }).rows);
  assert.equal(p.total, 20);
  assert.equal(p.correct, 16);
  assert.equal(p.current, 80);
  assert.equal(p.met, false);
  assert.equal(p.gapPts, 5);
  assert.equal(p.needCorrect, 17, 'ceil(85*20/100)');
  assert.equal(p.missingCases, 1, 'one more case reaches the target');
  assert.match(p.summary, /差 1 题\/5\.0pp/);

  const met = G.goalProgress({ target: 80 }, uniform(20, 16).map((c) => row(c.caseId, c.shape, c.yesOf > 0)));
  assert.equal(met.met, true);
  assert.equal(met.gapPts, 0);
  assert.equal(met.missingCases, 0);
  assert.match(met.summary, /已达标/);
});

test('goalProgress delegates attribution to #202 deficits -- one taxonomy, not two', () => {
  const rows = uniform(10, 6).map((c) => row(c.caseId, c.shape, c.yesOf > 0, { causeCode: 'evidence_below_threshold' }));
  const p = G.goalProgress({ target: 85 }, rows);
  const d = CS.deficits(rows, { target: 85 });
  assert.deepEqual(p.byCause, d.byCause, 'goalProgress must not keep its own cause table');
  assert.deepEqual(p.byMode, d.byMode);
  assert.deepEqual(p.weakest, d.weakest);
  assert.equal(p.unattributed, d.unattributed);
  assert.deepEqual(p.byCause.map((c) => c.causeCode), ['evidence_below_threshold']);
  assert.equal(p.byCause[0].caseCount, 4);
});

test('the ceiling is an ACTION-SPACE BOUND, labelled as such, never a recovery forecast', () => {
  // 20 cases, 16 pass, all 4 failures are mode 'graph' (topic_not_covered). If the
  // graph action space fully succeeded: (16+4)/20 = 100%.
  const rows = uniform(20, 16).map((c) => row(c.caseId, c.shape, c.yesOf > 0, { causeCode: 'topic_not_covered' }));
  const p = G.goalProgress({ target: 85 }, rows);
  assert.equal(p.ceiling.basis, 'action-space-bound');
  assert.equal(p.ceiling.pct, 100);
  assert.match(p.ceiling.why, /动作空间界，非回收率预测/);
  assert.equal(p.reachable, true);
  assert.match(p.summary, /动作空间上限 100%/);
  // Upstream's defect, asserted absent: no hardcoded rate is multiplied in.
  assert.ok(!/0\.25|回收率 25/.test(p.ceiling.why));
});

test('the ceiling takes the BEST reachable mode, and reports it per mode', () => {
  // 4 failures: 2 graph-only (topic_not_covered), 2 both (evidence_below_threshold).
  // graph reachable = (16+2)/20 = 90%; both reachable = (16+2)/20 = 90%. Make them
  // asymmetric: 3 graph + 1 both -> graph 95%, both 85%.
  const rows = [
    ...uniform(16, 16).map((c) => row(c.caseId, c.shape, true)),
    row('f1', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f2', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f3', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f4', 'single_intent', false, { causeCode: 'evidence_below_threshold' }),
  ];
  const p = G.goalProgress({ target: 99 }, rows);
  assert.equal(p.ceiling.basis, 'action-space-bound');
  assert.equal(p.ceiling.pct, 95, 'graph mode alone reaches 19/20');
  assert.equal(p.reachable, false, '99% is beyond even the best action space');
  assert.match(p.summary, /需扩动作空间或补数据/);
  const modes = Object.fromEntries(p.byMode.map((m) => [m.mode, m.reachableStrictPct]));
  assert.equal(modes.graph, 95);
  assert.equal(modes.both, 85);
});

test('an unattributed failure makes the ceiling UNKNOWABLE rather than optimistic', () => {
  // 3 explained graph failures + 1 unexplained. A cause we cannot explain is a cause
  // we cannot promise to fix, so no number may be reported at all.
  const rows = [
    ...uniform(16, 16).map((c) => row(c.caseId, c.shape, true)),
    row('f1', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f2', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f3', 'single_intent', false, { causeCode: 'topic_not_covered' }),
    row('f4', 'single_intent', false, { causeCode: 'unattributed_clarify' }),
  ];
  const p = G.goalProgress({ target: 85 }, rows);
  assert.equal(p.unattributed, 1);
  assert.equal(p.ceiling.basis, 'unknowable');
  assert.equal(p.ceiling.pct, null);
  assert.match(p.ceiling.why, /1 题未归因/);
  assert.equal(p.reachable, false);
  assert.match(p.summary, /上限不可估/);
  assert.match(p.summary, /⚠️ 1 题未归因/);
});

test('a failure that no mode can reach yields no-actionable-mode, not a 0% ceiling', () => {
  // bare_topic is mode 'none' (clarifying was correct behaviour) -> reachableStrictPct
  // null. A row set whose only failures are correct-by-design has nothing to fix.
  const rows = [
    ...uniform(18, 18).map((c) => row(c.caseId, c.shape, true)),
    row('f1', 'single_intent', false, { causeCode: 'bare_topic' }),
    row('f2', 'single_intent', false, { causeCode: 'bare_topic' }),
  ];
  const p = G.goalProgress({ target: 85 }, rows);
  assert.equal(p.ceiling.basis, 'no-actionable-mode');
  assert.equal(p.ceiling.pct, null);
  assert.equal(p.unattributed, 0, 'bare_topic is explained, just not actionable');
  assert.match(p.ceiling.why, /correct-by-design|无 mode 可达/);
});

test('byShape is derived from the shapes present and sorted by failures descending', () => {
  const rows = [
    ...uniform(5, 5, 'single_intent').map((c) => row(c.caseId, c.shape, true)),
    row('a1', 'ambiguous_intent', false, { causeCode: 'ambiguity_margin' }),
    row('a2', 'ambiguous_intent', false, { causeCode: 'ambiguity_margin' }),
    row('m1', 'multi_intent', false, { causeCode: 'multi_not_split' }),
  ];
  const p = G.goalProgress({ target: 85 }, rows);
  assert.deepEqual(p.byShape.map((s) => s.shape), ['ambiguous_intent', 'multi_intent', 'single_intent']);
  assert.deepEqual(p.byShape[0], { shape: 'ambiguous_intent', total: 2, correct: 0, failed: 2, strict_pct: 0 });
  assert.equal(p.byShape[2].strict_pct, 100);
  assert.ok(!p.byShape.some((s) => s.shape === 'negative_intent'), 'no hardcoded empty bucket');
});

test('rows with no shape land in an "unknown" bucket instead of vanishing', () => {
  const rows = [{ caseId: 'x', strict: false, causeCode: 'recall_absent' }];
  const p = G.goalProgress({ target: 85 }, rows);
  assert.deepEqual(p.byShape.map((s) => s.shape), ['unknown']);
  assert.equal(p.total, 1);
});

test('goalProgress tolerates a bad goal by falling back to defaults', () => {
  const p = G.goalProgress({ metric: 'relaxed_pct', target: 500 }, uniform(10, 5).map((c) => row(c.caseId, c.shape, c.yesOf > 0)));
  assert.equal(p.target, 85);
  assert.equal(p.total, 10);
  assert.equal(p.current, 50);
});

// ------------------------------------------------------------ 6. gate: invalid

test('a missing or refused measurement on either side is invalid, with the reason carried', () => {
  const ok = measurement(uniform(20, 16));
  const refused = M.majorityVote([], { mode: 'stable' });
  assert.equal(G.gateReport({}).verdict, 'invalid');
  assert.match(G.gateReport({}).reason, /基线测量无效：缺失/);
  assert.equal(G.gateReport({ before: ok }).verdict, 'invalid');
  assert.match(G.gateReport({ before: ok }).reason, /候选测量无效：缺失/);
  assert.match(G.gateReport({ before: refused, after: ok }).reason, /no votes supplied/);
  assert.match(G.gateReport({ before: ok, after: refused }).reason, /no votes supplied/);
  assert.equal(G.gateReport({ before: ok, after: refused }).passed, false);
});

test('a cross-era candidate is refused by #203 fingerprint, naming the broken axis', () => {
  const base = fp();
  const before = measurement(uniform(20, 16), { fingerprint: base });
  const after = measurement(uniform(20, 19), { fingerprint: fp({ engineSha: 'ffff0000eeee' }) });
  const r = G.gateReport({ before, after });
  assert.equal(r.verdict, 'invalid');
  assert.match(r.reason, /禁止跨口径晋升：engineSha/);
  assert.deepEqual(r.metrics.fingerprintBreaks.map((b) => b.axis), ['engineSha']);
  assert.equal(r.passed, false, 'a +15pp gain measured on a different engine is worth nothing');
});

test('a policySha break is refused too: the candidate IS the knob change, so it must be re-measured as its own era', () => {
  const before = measurement(uniform(20, 16), { fingerprint: fp() });
  const after = measurement(uniform(20, 19), { fingerprint: fp({ policySha: 'dddd77778888' }) });
  const r = G.gateReport({ before, after });
  assert.equal(r.verdict, 'invalid');
  assert.match(r.reason, /policySha/);
});

test('a fingerprint missing an axis is a shape break at BOTH layers, never coerced to equality', () => {
  // #203's own trap, asserted through this module. Layer 1: majorityVote refuses to
  // even build a measurement whose identity lacks an axis, because compareFingerprints
  // reports `shape` -- two fingerprints both missing keyPresence would compare EQUAL
  // and the axis would go permanently silent.
  const partial = fp();
  delete partial.keyPresence;
  const refused = measurement(uniform(20, 19), { fingerprint: partial });
  assert.equal(refused.ok, false);
  assert.match(refused.reason, /incomparable engine eras/);

  // Layer 2: a measurement result that reached disk BEFORE the axis existed (or was
  // hand-assembled) is still refused by the gate, with the break named in metrics.
  // Tamper after the fact, since layer 1 will not produce such a result any more.
  const before = measurement(uniform(20, 16), { fingerprint: fp() });
  const after = measurement(uniform(20, 19), { fingerprint: fp() });
  after.fingerprint = partial;
  const r = G.gateReport({ before, after });
  assert.equal(r.verdict, 'invalid');
  assert.ok(r.metrics.fingerprintBreaks.some((b) => b.axis === 'shape'),
    `expected a shape break, got ${JSON.stringify(r.metrics.fingerprintBreaks)}`);
  assert.match(r.reason, /禁止跨口径晋升：shape/);
  assert.equal(r.passed, false, 'a +15pp gain on an unidentifiable engine is not a gain');
});

test('identical fingerprints compare clean and the gate proceeds to the statistics', () => {
  const f = fp();
  const before = measurement(uniform(20, 16), { fingerprint: f });
  const after = measurement(uniform(20, 16), { fingerprint: f });
  const r = G.gateReport({ before, after });
  assert.equal(r.verdict, 'no_effect', 'comparable, so the gate got past the era guard');
  assert.ok(!r.metrics.fingerprintBreaks);
});

test('a provisional (single-vote or under-voted) measurement cannot promote, on either side', () => {
  const plan = uniform(20, 16);
  const stable = measurement(plan);
  const gainPlan = uniform(20, 19);
  const screening = M.majorityVote([{ rows: gainPlan.map((c) => row(c.caseId, c.shape, c.yesOf > 0)) }], { mode: 'screening' });
  assert.equal(screening.meta.confidence, 'provisional');

  const r1 = G.gateReport({ before: screening, after: measurement(gainPlan) });
  assert.equal(r1.verdict, 'invalid');
  assert.match(r1.reason, /基线测量置信度不足（provisional）/);

  const r2 = G.gateReport({ before: stable, after: screening });
  assert.equal(r2.verdict, 'invalid');
  assert.match(r2.reason, /候选测量置信度不足（provisional）/);
});

test('requireStable:false is an explicit escape hatch, and it is off by default', () => {
  const plan = uniform(20, 16);
  const gainPlan = uniform(20, 19);
  const one = (p) => M.majorityVote([{ rows: p.map((c) => row(c.caseId, c.shape, c.yesOf > 0)) }], { mode: 'screening' });
  const r = G.gateReport({ before: one(plan), after: one(gainPlan), requireStable: false });
  assert.equal(r.verdict, 'promoted', 'the caller explicitly accepted single-vote evidence');
  // adoptionChain never allows it.
  const chain = G.adoptionChain({ baseline: one(plan), candidate: one(gainPlan), externalGatesPassed: true });
  assert.equal(chain.adoptable, false);
  assert.match(chain.reason, /stable 门禁未通过/);
});

test('mismatched case counts are invalid, so a partial run cannot be compared', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(19, 19));
  const r = G.gateReport({ before, after });
  assert.equal(r.verdict, 'invalid');
  assert.match(r.reason, /题数不完整或不一致：基线 20 \/ 候选 19/);
});

test('an empty row set is refused by the aggregator, and the gate refuses it again if it slips through', () => {
  // Layer 1: three runs that each returned no rows is not a measurement of nothing
  // scored 0%, it is a measurement that did not happen. majorityVote must say so
  // rather than emit ok:true with rows:[] and strict_pct 0.
  const empty = M.majorityVote([{ rows: [] }, { rows: [] }, { rows: [] }], { mode: 'stable' });
  assert.equal(empty.ok, false);
  assert.match(empty.reason, /no ballots found/);
  assert.equal(empty.meta.confidence, 'provisional');

  // Layer 2: the gate independently refuses empty rows, because a result could have been
  // produced by an older aggregator or assembled by hand. Both reasons are actionable.
  const fakeEmpty = { ok: true, rows: [], scores: { all: { total: 0, strict_pct: 0 } }, meta: { confidence: 'stable' } };
  const good = measurement(uniform(20, 19));
  const r1 = G.gateReport({ before: fakeEmpty, after: good });
  assert.equal(r1.verdict, 'invalid');
  assert.match(r1.reason, /逐题结果为空/);
  const r2 = G.gateReport({ before: good, after: fakeEmpty });
  assert.equal(r2.verdict, 'invalid');
  assert.match(r2.reason, /逐题结果为空/);

  // A malformed vote list (bare row arrays instead of {rows}) is caught the same way,
  // which is how this guard was found: the typo produced a "successful" empty result.
  const malformed = M.majorityVote([[row('c1', 'single_intent', true)], [row('c1', 'single_intent', true)], [row('c1', 'single_intent', true)]], { mode: 'stable' });
  assert.equal(malformed.ok, false);
  assert.match(malformed.reason, /expected \{rows:\[\{caseId/);
});

test('an engine_error row voids the candidate measurement (a crash is not a score)', () => {
  const plan = uniform(20, 19);
  const after = measurement(plan);
  after.rows[0] = { ...after.rows[0], resultType: 'engine_error' };
  const r = G.gateReport({ before: measurement(uniform(20, 16)), after });
  assert.equal(r.verdict, 'invalid');
  assert.match(r.reason, /引擎错误/);
});

// --------------------------------------------------- 7. gate: the three channels

/** A promoted candidate via the CLEAN-FIXES channel: zero breaks, >= 2 net fixes. */
function cleanFixFixture(fixes = 4, breaks = 0, n = 20, basePass = 16) {
  const plan = [];
  for (let i = 0; i < n; i++) {
    const basePasses = i < basePass;
    const isFix = !basePasses && fixes-- > 0;
    const isBreak = basePasses && breaks-- > 0;
    plan.push({ caseId: `c${i + 1}`, base: basePasses, cand: basePasses ? !isBreak : isFix });
  }
  return {
    before: measurement(plan.map((c) => ({ caseId: c.caseId, yesOf: c.base ? 3 : 0 }))),
    after: measurement(plan.map((c) => ({ caseId: c.caseId, yesOf: c.cand ? 3 : 0 }))),
    plan,
  };
}

test('promoted via clean fixes: 4 fixes / 0 breaks passes even though p=0.125 is not significant', () => {
  const f = cleanFixFixture(4, 0);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.passed, true);
  assert.equal(r.verdict, 'promoted');
  assert.equal(r.metrics.pairedAll.fixed, 4);
  assert.equal(r.metrics.pairedAll.broken, 0);
  // 2*P(X<=0|n=4) = 2/16 = 0.125 -- four clean fixes are NOT significant at alpha=0.05,
  // so this promotion rides the zero-break channel alone.
  assert.equal(r.metrics.pairedAll.pValue, 0.125);
  assert.equal(r.metrics.significant, false);
  assert.equal(r.metrics.cleanFixes, true);
  assert.equal(r.metrics.deltaStrictAll, 20);
  assert.match(r.reason, /零破坏净修达标的干净晋升/);
  assert.match(r.reason, /全量净修 4 题/);
});

test('promoted via significance: enough discordant pairs to beat alpha with breaks present', () => {
  // 20 cases, baseline 10 pass. Candidate fixes 10 and breaks 2 -> n=12, minority 2:
  // 2*P(X<=2|n=12) = 2*(1+12+66)/4096 = 0.038574 < 0.05.
  const f = cleanFixFixture(10, 2, 20, 10);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.pairedAll.fixed, 10);
  assert.equal(r.metrics.pairedAll.broken, 2);
  assert.equal(r.metrics.pairedAll.pValue, 0.038574);
  assert.equal(r.metrics.significant, true);
  assert.equal(r.metrics.cleanFixes, false, 'breaks were present, so this is NOT the clean channel');
  assert.equal(r.passed, true);
  assert.equal(r.verdict, 'promoted');
  assert.match(r.reason, /p=0\.038574 显著/);
  assert.equal(r.metrics.overallNetCases, 8);
  assert.equal(r.metrics.deltaStrictAll, 40);
});

test('promoted via min effect: a large delta with balanced breaks still clears the effect gate', () => {
  // 20 cases, baseline 4 pass. Candidate fixes 10 and breaks 2 -> net 8 (+40pp), and
  // 40pp >> minEffect 1pp. Discordant n=12, minority 2 -> p=0.0386, so significance also
  // holds; isolate the effect channel by raising alpha below p.
  const f = cleanFixFixture(10, 2, 20, 4);
  const r = G.gateReport({ before: f.before, after: f.after, goal: { alpha: 0.001, minEffect: 10 } });
  assert.equal(r.metrics.significant, false, 'alpha tightened below p, so significance is off');
  assert.equal(r.metrics.cleanFixes, false);
  assert.equal(r.metrics.meetsEffect, true);
  assert.equal(r.metrics.deltaStrictAll, 40);
  assert.equal(r.passed, true);
  assert.match(r.reason, /达最小效应/);
});

test('the net-gain floor binds BEFORE the effect channels: a big percentage delta cannot buy a 1-case net', () => {
  // 20 cases: 3 fixed, 2 broken -> net 1, delta +5pp. +5pp clears minEffect (1pp) and
  // clears significance? no (n=5, minority 2 -> p=1). The point is that meetsEffect is
  // TRUE yet the candidate is still refused, because "net >= 2 cases" is evaluated
  // first. Without that ordering, a percentage threshold would promote a single
  // borderline flip on any small set -- 5pp on 20 cases IS one case.
  const f = cleanFixFixture(3, 2, 20, 16);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.pairedAll.fixed, 3);
  assert.equal(r.metrics.pairedAll.broken, 2);
  assert.equal(r.metrics.overallNetCases, 1);
  assert.equal(r.metrics.deltaStrictAll, 5);
  assert.equal(r.metrics.meetsEffect, true, 'the effect channel WOULD have passed');
  assert.equal(r.metrics.significant, false);
  assert.equal(r.metrics.cleanFixes, false);
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'evidence_insufficient');
  assert.match(r.reason, /全量净修复 1 题，稳定采纳要求 ≥2 题/);
});

test('two net fixes with no breaks is the smallest promotable change', () => {
  const f = cleanFixFixture(2, 0);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.overallNetCases, 2);
  assert.equal(r.passed, true, 'net 2 + zero breaks is exactly the floor, and it passes');
  assert.equal(r.verdict, 'promoted');
  assert.equal(r.metrics.pairedAll.pValue, 0.5, '2 fixes / 0 breaks is p=0.5, far from significant');
  assert.equal(r.metrics.cleanFixes, true);
});

test('two net fixes WITH two breaks is refused: net 0 is not a gain however large the churn', () => {
  const f = cleanFixFixture(2, 2, 20, 16);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.pairedAll.fixed, 2);
  assert.equal(r.metrics.pairedAll.broken, 2);
  assert.equal(r.metrics.overallNetCases, 0);
  assert.equal(r.metrics.deltaStrictAll, 0);
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'evidence_insufficient', 'net 0 < 2 -> insufficient, and not no_effect because cases DID change');
});

// -------------------------------------------------- 8. gate: no effect / insuff

test('1 fix / 0 breaks is evidence_insufficient, NEVER a promotion', () => {
  const f = cleanFixFixture(1, 0);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'evidence_insufficient');
  assert.match(r.reason, /全量净修复 1 题，稳定采纳要求 ≥2 题/);
  assert.match(r.reason, /1修\/0破只能算证据不足/);
  assert.equal(r.metrics.pairedAll.fixed, 1);
  assert.equal(r.metrics.pairedAll.broken, 0);
});

test('zero change anywhere is no_effect, not a pass and not insufficient', () => {
  const plan = uniform(20, 16);
  const r = G.gateReport({ before: measurement(plan), after: measurement(plan) });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'no_effect');
  assert.match(r.reason, /逐题结果零变化（修 0 \/ 破 0）/);
  assert.equal(r.metrics.pairedAll.fixed, 0);
  assert.equal(r.metrics.pairedAll.broken, 0);
  assert.equal(r.metrics.deltaStrictAll, 0);
});

test('no_effect requires ZERO per-case change; equal fixes and breaks is churn, i.e. insufficient', () => {
  // no_effect is reserved for "the candidate did literally nothing to any case"
  // (fixed===0 && broken===0). 6 fixed / 6 broken changed twelve cases and still nets
  // zero -- that is not "no effect", it is churn with no reliable gain, so it is
  // evidence_insufficient. The distinction matters: no_effect says "stop, this knob
  // does nothing"; insufficient says "this moved cases but not reliably upward".
  const f = cleanFixFixture(6, 6, 20, 10);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.pairedAll.fixed, 6);
  assert.equal(r.metrics.pairedAll.broken, 6);
  assert.equal(r.metrics.overallNetCases, 0);
  assert.equal(r.metrics.deltaStrictAll, 0);
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'evidence_insufficient');
  assert.match(r.reason, /全量净修复 0 题/);
});

test('a positive net below the floor is insufficient; a truly untouched set is no_effect', () => {
  // net 1 -> insufficient (smallest possible reliable gain is 2).
  const f = cleanFixFixture(1, 0, 20, 16);
  assert.equal(G.gateReport({ before: f.before, after: f.after }).verdict, 'evidence_insufficient');
  // Zero discordant pairs -> no_effect via the `unchanged` shortcut.
  const plan = uniform(20, 16);
  const same = measurement(plan);
  const r = G.gateReport({ before: same, after: measurement(plan) });
  assert.equal(r.verdict, 'no_effect');
  assert.equal(r.metrics.pairedAll.fixed, 0);
  assert.equal(r.metrics.pairedAll.broken, 0);
});

test('a net-negative candidate is regressed, never no_effect or insufficient', () => {
  // 2 fixed / 5 broken -> net -3. The net-gain hard gate fires as a regression.
  const f = cleanFixFixture(2, 5, 20, 16);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.metrics.overallNetCases, -3);
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'regressed');
  assert.match(r.reason, /全量净收益为负：修 2 \/ 破 5（净 -3）/);
});

test('without per-case pairing the gate falls back to the single-arm MDE', () => {
  // Strip the rows from the candidate so mcnemar returns null; the aggregate stays.
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const beforeNoRows = { ...before, rows: [] };
  // Gate refuses empty rows first, so build the unpaired case the legitimate way:
  // rows whose caseIds do not intersect at all.
  const relabel = { ...after, rows: after.rows.map((r) => ({ ...r, caseId: `other-${r.caseId}` })) };
  const r = G.gateReport({ before: { ...before, rows: beforeNoRows.rows.length ? beforeNoRows.rows : before.rows }, after: relabel });
  assert.equal(r.metrics.pairedAll.unpaired, 20);
  assert.equal(r.metrics.pairedAll.paired, 0);
  assert.equal(r.metrics.pairedAll.n, 0);
  assert.equal(r.metrics.pairedAll.pValue, 1);
  assert.ok(Number.isFinite(r.metrics.mde), 'the MDE fallback is reported');
  assert.equal(r.metrics.mde, G.mdeFor(20, 80));
});

// --------------------------------------------------------- 9. gate: regressions

test('a bounded strict_pct regression is caught with the tolerance named in the reason', () => {
  // 20 cases: baseline 18 pass, candidate 14 -> -20pp, tolerance 5pp.
  const f = cleanFixFixture(0, 4, 20, 18);
  const r = G.gateReport({ before: f.before, after: f.after });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'regressed');
  assert.match(r.reason, /完全正确率回退 -20\.0pp（容差 5\.0pp）/);
  assert.match(r.reason, /全量净收益为负：修 0 \/ 破 4（净 -4）/);
  assert.deepEqual(r.metrics.regressions.length >= 2, true, 'every violated check is listed, not just the first');
});

test('a regression inside the tolerance is NOT flagged (the floor exists for judge noise)', () => {
  // 2033 cases: 1 broken case = -0.05pp, far under the 0.5pp floor. This is the exact
  // case the unbounded net gate used to break: one judge flip on an unchanged engine
  // reads as fixed=0/broken=1, net=-1, and an unbounded `net < 0 -> regressed` would
  // have cried regression. The percentage floor is now the single criterion, so it is
  // recorded in metrics (netNegativeWithinTolerance) but does NOT regress.
  const n = 2033;
  const before = measurement(Array.from({ length: n }, (_, i) => ({ caseId: `c${i}`, yesOf: i < n - 100 ? 3 : 0 })));
  const after = measurement(Array.from({ length: n }, (_, i) => ({ caseId: `c${i}`, yesOf: i < n - 101 ? 3 : 0 })));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.deltaStrictAll, -0.05);
  assert.equal(r.metrics.pairedAll.broken, 1);
  assert.equal(r.metrics.netNegativeWithinTolerance, true, 'the net loss is recorded, just not treated as a regression');
  assert.ok(!r.metrics.regressions.some((x) => /回退|净收益为负/.test(x)), `got ${JSON.stringify(r.metrics.regressions)}`);
  assert.notEqual(r.verdict, 'regressed');
  assert.equal(r.verdict, 'evidence_insufficient', 'one case of churn over 2033 is neither a regression nor a gain');
});

test('the same one-case flip on a SMALL set IS a regression (the floor is absolute, not proportional)', () => {
  // Positive control for the test above: 20 cases, two broken = -10pp, past the
  // 100/20=5pp tolerance, so the bounded percentage check fires.
  const before = measurement(uniform(20, 18));
  const after = measurement(uniform(20, 16));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.deltaStrictAll, -10);
  assert.equal(r.metrics.pairedAll.fixed, 0);
  assert.equal(r.metrics.pairedAll.broken, 2);
  assert.equal(r.verdict, 'regressed');
  assert.ok(r.metrics.regressions.some((x) => /完全正确率回退 -10\.0pp/.test(x)));
});

test('a significant PURE LOSS inside every bounded check is still regressed (not insufficient)', () => {
  // THE GAP THIS RULE CLOSES, isolated so no other check could catch it. Layout: 2000
  // cases over 20 shapes of 100 each; the candidate breaks ONE case in each of 9 distinct
  // shapes and fixes nothing.
  //   overall: -9/2000 = -0.45pp, INSIDE the 0.5pp floor -> the bounded percentage check
  //     stays silent (it exists to ignore ~10-case judge noise on a large set).
  //   per-shape: each broken shape is 100 cases, -1 case = -1pp, inside its 2pp shape
  //     tolerance (min(2*100/100,20)) -> the per-shape check stays silent too. (probe
  //     probe-pureloss.js Case A proved a SINGLE-shape layout would trip this check, so
  //     the multi-shape spread is what isolates the pure-loss rule.)
  //   McNemar: fixed=0, broken=9 -> p = 2*P(X<=0|n=9) = 2/512 = 0.003906 < 0.05.
  // With zero fixes there is no "judge flips both ways" story; nine straight breaks is a
  // regression. Without this rule it would read evidence_insufficient, telling the loop
  // "keep searching" instead of "roll back" -- a costly mislabel on a large evalset.
  const SHAPES = 20, PER = 100, BREAKS = 9;
  const plan = [];
  for (let s = 0; s < SHAPES; s++) for (let j = 0; j < PER; j++) plan.push({ id: `s${s}_${j}`, shape: `shape${s}`, pass: true });
  const breakSet = new Set(Array.from({ length: BREAKS }, (_, s) => `s${s}_${PER - 1}`));
  const before = measurement(plan.map((c) => ({ caseId: c.id, shape: c.shape, yesOf: 3 })));
  const after = measurement(plan.map((c) => ({ caseId: c.id, shape: c.shape, yesOf: breakSet.has(c.id) ? 0 : 3 })));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.pairedAll.fixed, 0);
  assert.equal(r.metrics.pairedAll.broken, BREAKS);
  assert.equal(r.metrics.pairedAll.pValue, 0.003906);
  assert.equal(r.metrics.deltaStrictAll, -0.45);
  assert.equal(r.metrics.netNegativeWithinTolerance, true, 'the percentage floor did NOT fire');
  // Isolation proof: the ONLY regression flagged is the pure-loss rule.
  assert.deepEqual(r.metrics.regressions.length, 1);
  assert.match(r.metrics.regressions[0], /纯损失且统计显著/);
  assert.equal(r.verdict, 'regressed');
});

test('a pure loss that is NOT significant stays insufficient (the rule is significance-gated)', () => {
  // Same 2000-case multi-shape layout but only ONE break: p=1 (not significant), delta
  // -0.05pp inside the floor, no shape moves. Nothing fires -> evidence_insufficient.
  // This is the boundary that keeps the pure-loss rule from degenerating back into the
  // unbounded net gate it replaced (which fired on a single flip).
  const SHAPES = 20, PER = 100;
  const plan = [];
  for (let s = 0; s < SHAPES; s++) for (let j = 0; j < PER; j++) plan.push({ id: `s${s}_${j}`, shape: `shape${s}`, pass: true });
  const before = measurement(plan.map((c) => ({ caseId: c.id, shape: c.shape, yesOf: 3 })));
  const after = measurement(plan.map((c) => ({ caseId: c.id, shape: c.shape, yesOf: c.id === 's0_99' ? 0 : 3 })));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.pairedAll.broken, 1);
  assert.equal(r.metrics.pairedAll.pValue, 1);
  assert.equal(r.verdict, 'evidence_insufficient');
  assert.ok(!r.metrics.regressions.some((x) => /纯损失且统计显著/.test(x)));
});

test('the pure-loss rule needs ZERO fixes: 1 fix against 9 breaks stays insufficient, not regressed', () => {
  // fixed>0 means there IS a compensating direction, so the rule (fixed===0) must not
  // apply. Same multi-shape spread as the regressed test above, but now one real fix and
  // nine breaks: net -8 over 2000 = -0.4pp (inside the 0.5pp floor) and each broken shape
  // loses 1/100 = 1pp (inside its 2pp shape tolerance), so NEITHER bounded check fires
  // either. The only thing that could have called this a regression is the pure-loss rule
  // -- and it correctly abstains because fixed>0. Asserts that `fixed===0` guard is
  // load-bearing: without it, a candidate that fixed one case and broke nine would be
  // mislabelled regressed instead of insufficient.
  const SHAPES = 20, PER = 100, BREAKS = 9;
  const plan = [];
  for (let s = 0; s < SHAPES; s++) for (let j = 0; j < PER; j++) plan.push({ id: `s${s}_${j}`, shape: `shape${s}` });
  // baseline: s0_0 fails (so the candidate can fix it); everything else passes.
  const before = measurement(plan.map((c) => ({ caseId: c.id, shape: c.shape, yesOf: c.id === 's0_0' ? 0 : 3 })));
  // candidate: s0_0 fixed; one case broken in each of shapes 1..BREAKS.
  const breakSet = new Set(Array.from({ length: BREAKS }, (_, k) => `s${k + 1}_${PER - 1}`));
  const after = measurement(plan.map((c) => ({
    caseId: c.id, shape: c.shape,
    yesOf: breakSet.has(c.id) ? 0 : 3, // everything else passes, incl. the fixed s0_0
  })));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.pairedAll.fixed, 1);
  assert.equal(r.metrics.pairedAll.broken, BREAKS);
  assert.equal(r.metrics.overallNetCases, -8);
  assert.equal(r.metrics.netNegativeWithinTolerance, true, 'inside the floor');
  // Isolation proof: the pure-loss rule did NOT fire, and no bounded check fired either.
  assert.ok(!r.metrics.regressions.some((x) => /纯损失且统计显著/.test(x)));
  assert.deepEqual(r.metrics.regressions, [], `expected zero regressions, got ${JSON.stringify(r.metrics.regressions)}`);
  assert.equal(r.verdict, 'evidence_insufficient');
});

test('a per-shape regression is caught even when the overall score improves', () => {
  // single_intent 10/10 -> 6/10 (-40pp, shape tolerance min(2*100/10,20)=20pp) while
  // multi_intent goes 0/10 -> 10/10, lifting the OVERALL from 50% to 80% (+30pp). A
  // single-number gate would wave this through; the per-shape check catches the fact
  // that the gain was paid for by gutting one shape. This is exactly the failure a
  // graph-only candidate could produce by over-fitting one intent type.
  const before = measurement([
    ...uniform(10, 10, 'single_intent'),
    ...Array.from({ length: 10 }, (_, i) => ({ caseId: `m${i + 1}`, shape: 'multi_intent', yesOf: 0 })),
  ]);
  const after = measurement([
    ...uniform(10, 6, 'single_intent'),
    ...Array.from({ length: 10 }, (_, i) => ({ caseId: `m${i + 1}`, shape: 'multi_intent', yesOf: 3 })),
  ]);
  const r = G.gateReport({ before, after });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'regressed');
  assert.match(r.reason, /题型「single_intent」退化 -40\.0pp（容差 20\.0pp）/);
  assert.equal(r.metrics.deltaStrictAll, 30, 'overall improved sharply, which is why only the shape check could catch it');
});

test('a shape whose case count changed is reported as inconsistent, not silently compared', () => {
  const before = measurement([...uniform(10, 10, 'single_intent'), ...uniform(10, 5, 'multi_intent').map((c) => ({ ...c, caseId: `m-${c.caseId}` }))]);
  const after = measurement([...uniform(10, 10, 'single_intent'), ...uniform(9, 5, 'multi_intent').map((c) => ({ ...c, caseId: `m-${c.caseId}` })),
    { caseId: 'extra1', shape: 'ambiguous_intent', yesOf: 3 }]);
  const r = G.gateReport({ before, after });
  // Overall counts match (20 vs 20), so only the per-shape check can see the drift.
  assert.equal(r.metrics.pairedAll.unpaired, 1);
  assert.ok(r.metrics.regressions.some((x) => /题数不一致/.test(x)) || r.verdict === 'regressed',
    `expected a shape inconsistency, got ${JSON.stringify(r.metrics.regressions)} verdict=${r.verdict}`);
});

test('a shape with <=2 cases has zero tolerance but a single flip still needs to be a real drop', () => {
  const before = measurement([...uniform(18, 18, 'single_intent'), { caseId: 'r1', shape: 'rare_intent', yesOf: 3 }, { caseId: 'r2', shape: 'rare_intent', yesOf: 3 }]);
  const after = measurement([...uniform(18, 18, 'single_intent'), { caseId: 'r1', shape: 'rare_intent', yesOf: 0 }, { caseId: 'r2', shape: 'rare_intent', yesOf: 3 }]);
  const r = G.gateReport({ before, after });
  assert.equal(G.shapeTolerance(2), 0);
  assert.ok(r.metrics.regressions.some((x) => /rare_intent/.test(x)),
    `a 2-case shape flipping one case is -50pp with zero tolerance; got ${JSON.stringify(r.metrics.regressions)}`);
  assert.equal(r.verdict, 'regressed');
});

test('removing the unbounded overall net gate did NOT open the overfitting hole the heldout check now covers', () => {
  // train (4 cases): 0 -> 4 pass (trainNet +4). heldout (16 cases): 16 -> 11 (heldNet -5).
  // Overall: 80% -> 75%, delta -5pp, which sits exactly ON the 100/20=5pp floor and so
  // does NOT trip the bounded percentage check. Before this refactor an unbounded
  // "overallNet < 0" gate caught it; that gate is gone because it also fired on a single
  // judge flip out of 2033 cases. The coverage is preserved by the heldout net check,
  // and that is not luck: overall = train + heldout, so (overallNet < 0 AND trainNet > 0)
  // FORCES heldNet < 0. Any train gain paid for by an overall loss shows up on heldout.
  const trainIds = ['t1', 't2', 't3', 't4'];
  const mk = (trainPass, heldPass) => measurement([
    ...Array.from({ length: 4 }, (_, i) => ({ caseId: `t${i + 1}`, yesOf: i < trainPass ? 3 : 0 })),
    ...Array.from({ length: 16 }, (_, i) => ({ caseId: `h${i + 1}`, yesOf: i < heldPass ? 3 : 0 })),
  ], { trainIds });
  const r = G.gateReport({ before: mk(0, 16), after: mk(4, 11), trainIds });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'regressed');
  assert.equal(r.metrics.trainNetCases, 4, 'the train gain is real');
  assert.equal(r.metrics.heldoutNetCases, -5);
  assert.equal(r.metrics.deltaStrictAll, -5);
  assert.match(r.reason, /验证集净退化：修 0 题 \/ 破 5 题（净 -5 题/);
  assert.match(r.reason, /不能拿泛化集损失来换/);
  // The bounded overall check stayed silent (delta is on the floor, not past it), which
  // is exactly why the heldout check has to be the one that catches this.
  assert.ok(!r.metrics.regressions.some((x) => /完全正确率回退/.test(x)));
});

test('with NO split, an overall loss inside the floor is insufficient rather than regressed', () => {
  // The other half of removing the unbounded net gate: without a heldout set there is no
  // overfitting signal to read, so a sub-floor overall movement is honestly "not enough
  // evidence", not a regression. It still cannot PROMOTE (promotion needs net >= 2).
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 15)); // -5pp, exactly on the floor, net -1
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.deltaStrictAll, -5);
  assert.equal(r.metrics.overallNetCases, -1);
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'evidence_insufficient');
});

test('a heldout net degradation alone blocks promotion even when train improved', () => {
  const trainIds = ['t1', 't2', 't3', 't4', 't5', 't6'];
  const mk = (plan) => measurement(plan, { trainIds });
  const before = mk([
    ...Array.from({ length: 6 }, (_, i) => ({ caseId: `t${i + 1}`, yesOf: i < 3 ? 3 : 0 })),
    ...Array.from({ length: 14 }, (_, i) => ({ caseId: `h${i + 1}`, yesOf: i < 10 ? 3 : 0 })),
  ]);
  const after = mk([
    ...Array.from({ length: 6 }, (_, i) => ({ caseId: `t${i + 1}`, yesOf: i < 6 ? 3 : 0 })),
    ...Array.from({ length: 14 }, (_, i) => ({ caseId: `h${i + 1}`, yesOf: i < 9 ? 3 : 0 })),
  ]);
  const r = G.gateReport({ before, after, trainIds });
  assert.equal(r.passed, false);
  assert.match(r.reason, /验证集净退化：修 0 题 \/ 破 1 题（净 -1 题/);
  assert.equal(r.metrics.trainNetCases, 3);
  assert.equal(r.metrics.heldoutNetCases, -1);
  assert.equal(r.verdict, 'regressed');
});

test('a clean train+heldout gain passes with the split reported', () => {
  const trainIds = ['t1', 't2', 't3', 't4'];
  const mk = (trainPass, heldPass) => measurement([
    ...Array.from({ length: 4 }, (_, i) => ({ caseId: `t${i + 1}`, yesOf: i < trainPass ? 3 : 0 })),
    ...Array.from({ length: 16 }, (_, i) => ({ caseId: `h${i + 1}`, yesOf: i < heldPass ? 3 : 0 })),
  ], { trainIds });
  const r = G.gateReport({ before: mk(8 - 8, 8), after: mk(4, 12), trainIds });
  assert.equal(r.passed, true);
  assert.equal(r.verdict, 'promoted');
  assert.match(r.reason, /验证净 \+4 题/);
  assert.equal(r.metrics.heldoutNetCases, 4);
});

// ------------------------------------------------- 10. regression set & quarantine

test('a protected case the baseline PASSED and the candidate broke blocks promotion', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  // c1 passes in both; break it in the candidate while keeping the overall gain.
  const broken = after.rows.map((r) => (r.caseId === 'c1' ? { ...r, strict: false, resultType: 'rank_error', causeCode: 'ranked_out' } : r));
  const afterBroken = { ...after, rows: broken };
  afterBroken.scores.all.strict_pct = +(100 * broken.filter((r) => r.strict).length / broken.length).toFixed(2);
  const r = G.gateReport({ before, after: afterBroken, regression: { c1: { note: 'release blocker' } } });
  assert.equal(r.passed, false);
  assert.equal(r.verdict, 'regressed');
  assert.match(r.reason, /回归保护未通过：c1/);
  assert.equal(r.metrics.enforced, 1);
  assert.deepEqual(r.metrics.quarantined, []);
});

test('a protected case the baseline ALREADY failed is quarantined, not enforced (upstream rsi_t214)', () => {
  // 20 cases, baseline passes c1..c16; c17 fails. Protecting c17 must not veto a real
  // gain forever -- upstream let one legacy failure block 6 of 8 branches.
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const r = G.gateReport({ before, after, regression: { c17: { note: 'legacy' }, c18: {}, c1: {} } });
  assert.equal(r.passed, true, 'the gain is not vetoed by cases the baseline already failed');
  assert.equal(r.verdict, 'promoted');
  assert.deepEqual(r.metrics.quarantined.sort(), ['c17', 'c18']);
  assert.equal(r.metrics.enforced, 1);
  assert.match(r.reason, /quarantine 2 题（基线即失败）/);
});

test('a protected case absent from the candidate measurement is reported uncovered', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const r = G.gateReport({ before, after, regression: { 'not-a-case': {} } });
  assert.equal(r.passed, false);
  assert.match(r.reason, /not-a-case（未覆盖）/);
});

test('an empty regression set is a no-op, not a mass quarantine', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const r = G.gateReport({ before, after, regression: {} });
  assert.equal(r.passed, true);
  assert.deepEqual(r.metrics.quarantined, []);
  assert.equal(r.metrics.enforced, 0);
  assert.ok(!/quarantine/.test(r.reason));
});

test('more than six broken protected cases are truncated in the reason but counted', () => {
  // 20 cases all passing at baseline; the candidate breaks the first 12. All 12 are in
  // the protection set and all 12 were baseline passes, so none is quarantined.
  const plan = uniform(20, 20);
  const before = measurement(plan);
  const after = measurement(plan.map((c, i) => ({ ...c, yesOf: i < 12 ? 0 : 3 })));
  const regression = Object.fromEntries(Array.from({ length: 12 }, (_, i) => [`c${i + 1}`, {}]));
  const r = G.gateReport({ before, after, regression });
  assert.equal(r.verdict, 'regressed');
  assert.equal(r.metrics.enforced, 12);
  assert.deepEqual(r.metrics.quarantined, []);
  // Only the first six ids are listed; the count is exact so nobody thinks 6 is the total.
  assert.match(r.reason, /回归保护未通过：c1、c2、c3、c4、c5、c6 等 12 题/);
  assert.ok(!/c7/.test(r.reason), 'the reason must stay readable');
});

// ---------------------------------------------------------- 11. metrics surface

test('the gate always reports a structured metrics block, on every verdict', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const r = G.gateReport({ before, after });
  assert.equal(r.metrics.gateVersion, 2);
  assert.equal(r.metrics.minCleanFixes, 2);
  assert.equal(r.metrics.minEffect, 1);
  assert.equal(r.metrics.alpha, 0.05);
  for (const k of ['pairedAll', 'overallNetCases', 'deltaStrictAll', 'significant', 'cleanFixes', 'meetsEffect', 'mde', 'regressions', 'quarantined', 'enforced']) {
    assert.ok(k in r.metrics, `metrics.${k} missing`);
  }
  assert.equal(r.metrics.pairedAll.paired, 20);
  // A refused gate still names its version and the reason, so a log line is actionable.
  const bad = G.gateReport({});
  assert.equal(bad.metrics.gateVersion, 2);
  assert.ok(bad.reason.length > 0);
});

test('a promoted gate carries the goal state it was judged against, including the ceiling', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const r = G.gateReport({ before, after, goal: { target: 85 } });
  assert.equal(r.passed, true);
  assert.equal(r.metrics.goal.target, 85);
  assert.equal(r.metrics.goal.current, 95);
  assert.equal(r.metrics.goal.met, true);
  assert.equal(r.metrics.goal.missingCases, 0);
  assert.equal(r.metrics.goal.ceiling.basis, 'action-space-bound');
});

test('the gate is a pure function of its inputs (same fixture, same verdict twice)', () => {
  const before = measurement(uniform(20, 16));
  const after = measurement(uniform(20, 19));
  const a = G.gateReport({ before, after });
  const b = G.gateReport({ before, after });
  assert.deepEqual(a, b);
  // And it did not mutate the measurements it was handed.
  assert.equal(before.scores.all.strict_pct, 80);
  assert.equal(after.scores.all.strict_pct, 95);
});

// -------------------------------------------------------- 12. adoptionChain

test('a failed stable gate short-circuits the chain and names the gate that failed', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 17)); // 1 fix -> insufficient
  const r = G.adoptionChain({ baseline, candidate, externalGatesPassed: true, confirmation: measurement(uniform(20, 20)) });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'evidence_insufficient');
  assert.match(r.reason, /stable 门禁未通过/);
  assert.equal(r.confirmationGate, null, 'confirmation is never run once stable failed');
  assert.ok(r.stableGate);
});

test('an unasserted write-path gate blocks adoption: pending_external_gates', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 19));
  const r = G.adoptionChain({ baseline, candidate, confirmation: measurement(uniform(20, 19)) });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'pending_external_gates');
  assert.match(r.reason, /写路径门禁（schema\/重复性\/生产复核）尚未断言通过/);
  assert.equal(r.stableGate.passed, true, 'the statistics were fine; only the external assertion is missing');
  assert.equal(r.confirmationGate, null);
  // Default is false, so forgetting the field cannot adopt by accident.
  assert.equal(G.adoptionChain({ baseline, candidate }).verdict, 'pending_external_gates');
});

test('a missing confirmation re-run blocks adoption: pending_confirmation', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 19));
  const r = G.adoptionChain({ baseline, candidate, externalGatesPassed: true });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'pending_confirmation');
  assert.match(r.reason, /缺少独立 confirmation 复测/);
});

test('a confirmation that does not reproduce the gain blocks adoption and says so', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 19));
  const confirmation = measurement(uniform(20, 16)); // the gain evaporated on re-run
  const r = G.adoptionChain({ baseline, candidate, confirmation, externalGatesPassed: true });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'confirmation_no_effect');
  assert.match(r.reason, /confirmation 复测未复现收益/);
  assert.equal(r.stableGate.passed, true);
  assert.equal(r.confirmationGate.passed, false);
});

test('a confirmation measured on a different engine is refused, not accepted', () => {
  const baseline = measurement(uniform(20, 16), { fingerprint: fp() });
  const candidate = measurement(uniform(20, 19), { fingerprint: fp() });
  const confirmation = measurement(uniform(20, 19), { fingerprint: fp({ engineSha: 'ffff0000eeee' }) });
  const r = G.adoptionChain({ baseline, candidate, confirmation, externalGatesPassed: true });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'confirmation_invalid');
  assert.match(r.confirmationGate.reason, /禁止跨口径晋升/);
});

test('a provisional confirmation is refused: three votes are required to confirm three votes', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 19));
  const oneVote = M.majorityVote([{ rows: uniform(20, 19).map((c) => row(c.caseId, c.shape, c.yesOf > 0)) }], { mode: 'screening' });
  const r = G.adoptionChain({ baseline, candidate, confirmation: oneVote, externalGatesPassed: true });
  assert.equal(r.adoptable, false);
  assert.equal(r.verdict, 'confirmation_invalid');
  assert.match(r.confirmationGate.reason, /候选测量置信度不足（provisional）/);
});

test('goal and regression are passed through to BOTH gates in the chain', () => {
  const baseline = measurement(uniform(20, 16));
  const candidate = measurement(uniform(20, 19));
  // confirmation reproduces the gain on 19 cases but breaks c1, which is in the
  // regression protection set. The stable gate passes; the confirmation gate must catch
  // the regression AND honour the same goal/regression options -> confirmation_regressed.
  const confirmPlan = uniform(20, 19);
  const confVotes = [];
  for (let r = 0; r < 3; r++) {
    confVotes.push({ rows: confirmPlan.map((c) => row(c.caseId, c.shape, c.caseId === 'c1' ? false : r < c.yesOf)) });
  }
  const confirmation = M.majorityVote(confVotes, { mode: 'stable' });
  const chain = G.adoptionChain({ baseline, candidate, confirmation, externalGatesPassed: true, regression: { c1: {} }, goal: { target: 99 } });
  assert.equal(chain.adoptable, false);
  assert.equal(chain.verdict, 'confirmation_regressed');
  assert.match(chain.confirmationGate.reason, /回归保护未通过：c1/);
  // The goal was threaded through: both gates judged against target 99, and the stable
  // gate carried it in metrics.
  assert.equal(chain.stableGate.metrics.goal.target, 99);
  assert.equal(chain.confirmationGate.metrics.goal.target, 99);
  assert.equal(chain.stableGate.passed, true, 'the candidate itself was fine; only confirmation broke c1');
});

test('the exported surface is exactly what the loop consumes (no silent renames)', () => {
  assert.deepEqual(Object.keys(G).sort(), [
    'DEFAULTS', 'adoptionChain', 'binomTwoSided', 'gateReport', 'goalProgress', 'mcnemar',
    'mdeFor', 'normalizeGoal', 'safeGoal', 'shapeTolerance', 'toleranceFor',
  ]);
  assert.ok(Object.isFrozen(G.DEFAULTS));
  assert.equal(G.DEFAULTS.metric, 'strict_pct');
});

test('goal-gate requires measurement.js for the shared split normalizer (one meaning per input)', () => {
  // If the two modules ever diverge on what `trainIds: []` or a Set means, the gate
  // would report "no heldout" over a measurement that did split. Pin the sharing.
  assert.equal(M.toIdSet([]), null);
  const before = measurement(uniform(20, 16), { trainIds: new Set(['c1', 'c2']) });
  const after = measurement(uniform(20, 19), { trainIds: new Set(['c1', 'c2']) });
  const r = G.gateReport({ before, after, trainIds: new Set(['c1', 'c2']) });
  assert.ok(r.metrics.pairedTrain, 'a Set trainIds is honoured by the gate, not silently dropped');
  assert.equal(r.metrics.pairedTrain.paired, 2);
  assert.equal(r.metrics.pairedHeldout.paired, 18);
});
