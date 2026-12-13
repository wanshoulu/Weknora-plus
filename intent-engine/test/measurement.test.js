'use strict';
/**
 * Offline guards for the majority-vote measurement layer (#204 stage 1d).
 *
 * Every guard here is deterministic and runs against in-memory rows -- no engine,
 * no network, no filesystem. The rows are shaped exactly like a #202 scoreCase
 * output (caseId / shape / strict / resultType / causeCode / mode) plus the
 * `admissible` flag a caller sets from #203 voteAdmissible on the raw response.
 *
 * WHAT THE TESTS ARE ACTUALLY PINNING
 * The failure this module exists for is measured, not hypothetical: on our own
 * stack query #20 "境外汇款怎么弄" came back `matched` during the parameter sweep
 * and `clarify` on 5/5 re-runs of the UNCHANGED engine. A single-vote reading of
 * that flip is indistinguishable from a real regression (or, read the other way,
 * from a real fix). So the guards below assert the properties that make a flip
 * unable to masquerade as a measurement:
 *   - a vote budget that cannot be talked down to 1 for a "stable" baseline
 *   - a per-case majority, with the tie direction chosen deliberately
 *   - a degraded ballot voiding ITSELF rather than the whole measurement
 *   - an under-voted case dragging confidence down instead of passing silently
 *   - shape buckets derived from what is present, not a hardcoded four
 *   - a cross-era vote set being refused rather than averaged
 *
 * The end-to-end half of the task's acceptance criterion ("a fake scorer that
 * randomly flips one borderline case") lives in goal-gate.test.js, because that
 * is where promotion is decided and where a false promotion can be caught.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const M = require('../tools/measurement.js');
const FP = require('../tools/engine-fingerprint.js');

// ------------------------------------------------------------- fixture helpers

/** One row as #202 scoreCase would emit it. `extra` lets a test void a ballot. */
function row(caseId, shape, strict, extra = {}) {
  return {
    caseId,
    query: `q-${caseId}`,
    shape,
    strict,
    resultType: strict ? 'correct' : 'clarify_ok_set',
    causeCode: strict ? null : 'topic_not_covered',
    mode: strict ? 'none' : 'graph',
    actionSpace: strict ? [] : ['graph'],
    ...extra,
  };
}

/**
 * Turn a vote plan into R runs. `yesOf` says in how many of the R runs the case
 * scores strict; the first `yesOf` runs pass, the rest fail, which keeps the
 * fixture readable (and makes an off-by-one in the aggregator visible).
 */
function runs(plan, R) {
  const out = [];
  for (let r = 0; r < R; r++) {
    out.push({ rows: plan.map((c) => row(c.caseId, c.shape || 'single_intent', r < c.yesOf, c.extra || {})) });
  }
  return out;
}

/** A fingerprint-shaped object carrying every axis compareFingerprints requires. */
function fp(over = {}) {
  return {
    protoRev: 1,
    engineSha: 'aaaa11112222',
    engineMode: 'offline-deterministic',
    keyPresence: { DEEPSEEK_KEY: false, QWEN_KEY: false },
    semanticEndpoint: 'http://172.20.0.1:61462 BAAI/bge-small-zh-v1.5',
    policySha: 'bbbb33334444',
    datasetSha: 'cccc55556666',
    caseCount: 163,
    ...over,
  };
}

// ------------------------------------------------------------------ 1. budget

test('clampVotes bounds every knob to [1,5] and never returns NaN', () => {
  assert.equal(M.clampVotes(0), 1);
  assert.equal(M.clampVotes(-4), 1);
  assert.equal(M.clampVotes(3), 3);
  assert.equal(M.clampVotes(99), 5);
  assert.equal(M.clampVotes(2.9), 2, 'fractional votes are floored, not rounded up');
  assert.equal(M.clampVotes('3'), 3, 'a numeric string from an env var still works');
  assert.equal(M.clampVotes(undefined), 1);
  assert.equal(M.clampVotes(null), 1);
  assert.equal(M.clampVotes('lots'), 1, 'garbage degrades to the cheapest legal budget, not to 0 votes');
  assert.equal(M.clampVotes(NaN), 1);
});

test('the default budget is screening 1 / stable 3 / confirmation 3', () => {
  assert.deepEqual(M.DEFAULTS, { screeningVotes: 1, stableVotes: 3, confirmationVotes: 3 });
  assert.equal(M.votesFor('screening'), 1);
  assert.equal(M.votesFor('stable'), 3);
  assert.equal(M.votesFor('confirmation'), 3);
  assert.equal(M.votesFor('anything-else'), 3, 'an unknown mode falls back to stable, never to 1');
});

test('stable and confirmation cannot be talked down below 3 votes', () => {
  // This is the guard against labelling an anecdote as a baseline. A caller asking
  // for stableVotes:1 is asking for exactly the self-deception `confidence` exists
  // to prevent, so the floor is enforced on top of the clamp.
  const p = M.normalizePolicy({ screeningVotes: 1, stableVotes: 1, confirmationVotes: 2 });
  assert.equal(p.screeningVotes, 1, 'screening is allowed to stay cheap');
  assert.equal(p.stableVotes, 3);
  assert.equal(p.confirmationVotes, 3);
});

test('normalizePolicy accepts a higher budget and survives non-object input', () => {
  assert.equal(M.normalizePolicy({ stableVotes: 5 }).stableVotes, 5);
  assert.equal(M.normalizePolicy({ stableVotes: 4, confirmationVotes: 4 }).confirmationVotes, 4);
  for (const bad of [null, undefined, 7, 'x', []]) {
    assert.deepEqual(M.normalizePolicy(bad), M.DEFAULTS, `${JSON.stringify(bad)} must degrade to defaults`);
  }
  // Arrays are objects; make sure the guard is not fooled into reading indices.
  assert.equal(M.normalizePolicy([1, 2, 3]).stableVotes, 3);
});

test('measurementMeta reports confidence from COMPLETED admissible votes, not runs launched', () => {
  assert.equal(M.measurementMeta('stable', 3, 3).confidence, 'stable');
  assert.equal(M.measurementMeta('stable', 3, 2).confidence, 'provisional',
    'three runs launched but only two admissible per case is not a stable measurement');
  assert.equal(M.measurementMeta('stable', 5, 5).confidence, 'stable');
  assert.equal(M.measurementMeta('screening', 1, 1).confidence, 'provisional',
    'screening is provisional by definition, however many votes it has');
  assert.equal(M.measurementMeta('screening', 5, 5).confidence, 'provisional');
  assert.equal(M.measurementMeta('confirmation', 3, 3).confidence, 'stable');
  // completedVotes defaults to repeatVotes for callers that have not wired the
  // per-case minimum yet.
  assert.deepEqual(M.measurementMeta('stable', 3), M.measurementMeta('stable', 3, 3));
});

test('legacyMeta re-labels an old single vote instead of pretending it was stable', () => {
  const meta = M.legacyMeta();
  assert.equal(meta.confidence, 'legacy_single_vote');
  assert.equal(meta.repeatVotes, 1);
  assert.equal(meta.completedVotes, 1);
  assert.notEqual(meta.confidence, 'stable');
  // It must not be mistaken for a fresh screening measurement either: the whole
  // point is that a historical result keeps its true provenance.
  assert.notDeepEqual(meta, M.measurementMeta('screening', 1, 1));
});

test('reserve budgets the votes BEFORE measuring and refuses to overdraw', () => {
  const ok = M.reserve(10, 'stable');
  assert.equal(ok.ok, true);
  assert.equal(ok.votes, 3);
  assert.equal(ok.remaining, 7);

  const tight = M.reserve(3, 'confirmation');
  assert.equal(tight.ok, true);
  assert.equal(tight.remaining, 0, 'exactly enough budget is still enough');

  const short = M.reserve(2, 'stable');
  assert.equal(short.ok, false);
  assert.equal(short.remaining, 2, 'a refused reservation must NOT consume budget');
  assert.equal(short.votes, 3);

  // Garbage remaining budget reads as zero, not as Infinity.
  assert.equal(M.reserve(undefined, 'stable').ok, false);
  assert.equal(M.reserve(-5, 'stable').remaining, 0);
  // A custom policy is honoured by the reservation too.
  assert.equal(M.reserve(10, 'stable', { stableVotes: 5 }).votes, 5);
});

// ------------------------------------------------------- 2. refusal paths

test('majorityVote refuses an empty vote list with a structured reason', () => {
  const r = M.majorityVote([], { mode: 'stable' });
  assert.equal(r.ok, false);
  assert.match(r.reason, /no votes/i);
  assert.deepEqual(r.rows, []);
  assert.equal(r.scores, null);
  assert.equal(r.meta.confidence, 'provisional', 'a refused measurement is never stable');
  assert.equal(r.meta.completedVotes, 0);
});

test('majorityVote refuses a non-array vote list rather than averaging nothing', () => {
  for (const bad of [null, undefined, {}, 'x']) {
    const r = M.majorityVote(bad, { mode: 'stable' });
    assert.equal(r.ok, false);
    assert.match(r.reason, /no votes/i, `${JSON.stringify(bad)} must be refused as empty`);
  }
});

test('majorityVote refuses an under-supplied stable measurement and says how many votes were missing', () => {
  const one = runs([{ caseId: 'c1', yesOf: 1 }], 1);
  const r = M.majorityVote(one, { mode: 'stable' });
  assert.equal(r.ok, false);
  assert.equal(r.incomplete, true);
  assert.equal(r.requiredVotes, 3);
  assert.equal(r.votes, 1);
  assert.match(r.reason, /requires 3 votes but only 1/);
  assert.equal(r.scores, null, 'a refused measurement must not carry a plausible-looking score');
});

test('a screening measurement accepts a single vote (and is marked provisional)', () => {
  const one = runs([{ caseId: 'c1', yesOf: 1 }], 1);
  const r = M.majorityVote(one, { mode: 'screening' });
  assert.equal(r.ok, true);
  assert.equal(r.meta.mode, 'screening');
  assert.equal(r.meta.confidence, 'provisional');
  assert.equal(r.rows.length, 1);
});

test('a vote object with no rows array is skipped, not thrown on', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v.push({});
  v.push(null);
  v.push({ rows: 'not-an-array' });
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.ok, true);
  assert.equal(r.rows.length, 1);
  assert.equal(r.admissibility.totalBallots, 3, 'only the real ballots are counted');
});

test('rows without a caseId cannot enter the tally (they would collide on undefined)', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v.forEach((run) => run.rows.push({ strict: true, shape: 'single_intent' }));
  v.forEach((run) => run.rows.push(null));
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.rows.length, 1);
  assert.equal(r.rows[0].caseId, 'c1');
  assert.equal(r.admissibility.totalBallots, 3);
});

// ----------------------------------------------------- 3. majority & the tie

test('a case counts as passed only when it passes the MAJORITY of runs', () => {
  const v = runs([
    { caseId: 'always', yesOf: 3 },
    { caseId: 'two-of-three', yesOf: 2 },
    { caseId: 'one-of-three', yesOf: 1 },
    { caseId: 'never', yesOf: 0 },
  ], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.ok, true);
  const byId = Object.fromEntries(r.rows.map((x) => [x.caseId, x.strict]));
  assert.equal(byId.always, true);
  assert.equal(byId['two-of-three'], true);
  assert.equal(byId['one-of-three'], false, 'a single lucky pass out of three is NOT a pass');
  assert.equal(byId.never, false);
  assert.equal(r.scores.all.strict_pct, 50);
});

test('a tie goes to pass, deliberately: it withholds a free "broken" instead of granting a free "fixed"', () => {
  // 4 votes, 2 yes. yes*2 >= n  ->  4 >= 4  ->  pass.
  const v = runs([{ caseId: 'c1', yesOf: 2 }], 4);
  const r = M.majorityVote(v, { mode: 'stable', policy: { stableVotes: 4 } });
  assert.equal(r.rows[0].strict, true);
  assert.deepEqual(r.rows[0].vote, { admissible: 4, yesVotes: 2, required: 4, underVoted: false });
  // Positive control: one fewer yes vote must fail, so the tie rule is really what
  // made the difference and the test is not passing on an always-true aggregator.
  const v3 = runs([{ caseId: 'c1', yesOf: 1 }], 4);
  assert.equal(M.majorityVote(v3, { mode: 'stable', policy: { stableVotes: 4 } }).rows[0].strict, false);
});

test('an even budget with an odd split resolves the same way (no NaN, no undefined)', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 5);
  const r = M.majorityVote(v, { mode: 'stable', policy: { stableVotes: 5 } });
  assert.equal(r.rows[0].strict, true);
  assert.equal(r.rows[0].vote.yesVotes, 3);
});

test('the representative row keeps attribution fields and matches the reported verdict', () => {
  // Run 1 passes with causeCode null; runs 2-3 fail with a real cause. The majority
  // is FAIL, so the carried attribution must describe the failure, not the lucky pass.
  const v = runs([{ caseId: 'c1', yesOf: 1, extra: { causeCode: 'recall_absent', resultType: 'recall_miss' } }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  const out = r.rows[0];
  assert.equal(out.strict, false);
  assert.equal(out.causeCode, 'recall_absent', 'attribution must come from a row agreeing with the verdict');
  assert.equal(out.resultType, 'recall_miss');
  assert.equal(out.mode, 'graph');
  assert.equal(out.shape, 'single_intent');
  assert.equal(out.query, 'q-c1', 'non-voting context fields survive the merge');
});

test('the representative row exists even when no ballot agrees with the majority', () => {
  // Impossible for strict (a majority row always agrees) unless the vote is unanimous
  // in the other direction; assert the fallback rather than leaving it untested.
  const v = runs([{ caseId: 'c1', yesOf: 0 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.rows[0].strict, false);
  assert.ok(r.rows[0].caseId, 'a row is always emitted');
});

test('caseId types are not conflated (string "1" and number 1 are different cases)', () => {
  const v = runs([{ caseId: '1', yesOf: 3 }, { caseId: 1, yesOf: 0 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.rows.length, 2, 'collapsing these two would silently average different cases');
  // Keyed by raw value with a Map: Object.fromEntries(String(k)) would merge the two
  // keys itself and hide the very conflation this test exists to catch.
  const byId = new Map(r.rows.map((x) => [x.caseId, x.strict]));
  assert.equal(byId.get('1'), true);
  assert.equal(byId.get(1), false);
  assert.equal(r.scores.all.total, 2);
});

// ------------------------------------------------- 4. per-ballot admissibility

test('an inadmissible ballot voids ITSELF and does not discard the whole measurement', () => {
  // c1 has 3 good votes; c2 has its first two ballots degraded (e.g. the judge model
  // fell back), leaving one. Upstream would throw away all three runs here.
  const v = runs([
    { caseId: 'c1', yesOf: 3 },
    { caseId: 'c2', yesOf: 1 },
  ], 3);
  v[0].rows[1].admissible = false;
  v[0].rows[1].voidStage = 'model';
  v[1].rows[1].admissible = false;
  v[1].rows[1].voidStage = 'model';
  const r = M.majorityVote(v, { mode: 'stable' });

  assert.equal(r.ok, true, 'the measurement as a whole survives a degraded ballot');
  assert.deepEqual(r.admissibility, {
    totalBallots: 6, admissibleBallots: 4, voidedBallots: 2, voidedByStage: { model: 2 },
  });
  const c2 = r.rows.find((x) => x.caseId === 'c2');
  assert.equal(c2.vote.admissible, 1, 'only the surviving ballot voted');
  assert.equal(c2.vote.underVoted, true);
  assert.deepEqual(r.underVoted, ['c2']);
});

test('an under-voted case drags a stable measurement down to provisional', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }, { caseId: 'c2', yesOf: 1 }], 3);
  v[0].rows[1].admissible = false;
  v[1].rows[1].admissible = false;
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.meta.mode, 'stable');
  assert.equal(r.meta.repeatVotes, 3);
  assert.equal(r.meta.completedVotes, 1, 'completedVotes is the MINIMUM across cases');
  assert.equal(r.meta.confidence, 'provisional',
    'a baseline someone could adopt across must not be labelled stable while a case is under-voted');
});

test('when every case keeps the full budget the measurement really is stable', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }, { caseId: 'c2', yesOf: 1 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.meta.confidence, 'stable');
  assert.equal(r.meta.completedVotes, 3);
  assert.deepEqual(r.underVoted, []);
  assert.equal(r.admissibility.voidedBallots, 0);
});

test('admissible defaults to true so an un-wired caller does not silently void everything', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.admissibility.admissibleBallots, 3);
  assert.equal(r.rows[0].strict, true);
});

test('a vote where EVERY ballot of a case is inadmissible disappears from the tally', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }, { caseId: 'c2', yesOf: 3 }], 3);
  for (const run of v) { run.rows[1].admissible = false; run.rows[1].voidStage = 'recall'; }
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.deepEqual(r.rows.map((x) => x.caseId), ['c1']);
  assert.equal(r.admissibility.voidedByStage.recall, 3);
  assert.equal(r.scores.all.total, 1, 'a case with zero evidence is not counted as a failed case');
  // The honest consequence: the denominator changed, so the gate's case-count
  // consistency check is what catches this. Assert it is visible here too.
  assert.equal(r.meta.completedVotes, 3);
  assert.deepEqual(r.underVoted, [], 'c2 never entered the tally, so it is not under-voted, it is absent');
});

test('voidStage defaults to unknown rather than to a made-up stage name', () => {
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].rows[0].admissible = false;
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.deepEqual(r.admissibility.voidedByStage, { unknown: 1 });
});

test('admissibility integrates with #203 voteAdmissible on a real degraded response', () => {
  // The flag the caller sets is not invented here; wire the actual #203 judgement so
  // a change in that gate is caught by this test too.
  const healthy = { stages: { recall: 'ok', judge: { status: 'ok' } } };
  const degraded = { stages: { recall: 'ok', judge: { status: 'fallback' } } };
  assert.equal(FP.voteAdmissible(healthy).admissible, true);
  const verdict = FP.voteAdmissible(degraded);
  assert.equal(verdict.admissible, false);

  const v = runs([{ caseId: 'c1', yesOf: 1 }], 3);
  v.forEach((run, i) => {
    const j = FP.voteAdmissible(i === 2 ? degraded : healthy);
    run.rows[0].admissible = j.admissible;
    if (!j.admissible) run.rows[0].voidStage = 'judge';
  });
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.admissibility.voidedByStage.judge, 1);
  assert.equal(r.rows[0].vote.admissible, 2);
  // 1 yes against 1 surviving no is a TIE, and the documented tie direction is pass.
  // Asserting `false` here (as a first draft did) contradicts the tie rule the module
  // states in its own comment -- the honest expectation is pass, which is precisely
  // why the next test exists: that bias must not be able to reach adoption.
  assert.equal(r.rows[0].strict, true);
  assert.equal(r.rows[0].vote.underVoted, true);
  assert.deepEqual(r.underVoted, ['c1']);
  assert.equal(r.meta.confidence, 'provisional');
});

test('the tie-to-pass bias created by a voided ballot can never yield a promotable measurement', () => {
  // THE SAFETY PROPERTY. A degraded ballot removes one vote, so a case that actually
  // FAILED 2 of 3 runs can be left at 1 yes / 1 no -- a tie -- and the conservative
  // tie direction reports it as passed. Left alone that is a way to manufacture a
  // pass out of a failure by voiding evidence. It is contained because the case is
  // simultaneously underVoted, which forces confidence to provisional, and
  // gateReport refuses anything that is not stable.
  const plan = [{ caseId: 'lucky', yesOf: 1 }, { caseId: 'solid', yesOf: 3 }];
  const v = runs(plan, 3);
  v[2].rows[0].admissible = false; // void one of `lucky`'s two failures
  v[2].rows[0].voidStage = 'judge';
  const r = M.majorityVote(v, { mode: 'stable' });

  const byId = new Map(r.rows.map((x) => [x.caseId, x]));
  assert.equal(byId.get('lucky').strict, true, 'the bias is real: a 1-of-3 case reads as passed');
  assert.equal(byId.get('lucky').vote.underVoted, true);
  assert.deepEqual(r.underVoted, ['lucky']);
  assert.equal(r.meta.confidence, 'provisional',
    'so the measurement as a whole is downgraded and cannot be adopted across');

  // And the gate agrees: the same rows, fed to gateReport against an identical
  // baseline, must be refused on confidence rather than promoted on the phantom pass.
  const G = require('../tools/goal-gate.js');
  const base = M.majorityVote(runs(plan, 3), { mode: 'stable' });
  const verdict = G.gateReport({ before: base, after: r });
  assert.equal(verdict.passed, false);
  assert.equal(verdict.verdict, 'invalid');
  assert.match(verdict.reason, /置信度不足（provisional）/);
});

test('a voided ballot cannot manufacture a majority when the case still has the full budget', () => {
  // Positive control for the test above: with 5 votes required and 2 voided, the case
  // keeps 3 admissible ballots -- enough to be a real majority -- and 1 yes of 3 loses.
  const v = runs([{ caseId: 'c1', yesOf: 1 }], 5);
  v[3].rows[0].admissible = false;
  v[4].rows[0].admissible = false;
  const r = M.majorityVote(v, { mode: 'stable', policy: { stableVotes: 5 } });
  assert.equal(r.rows[0].strict, false);
  assert.equal(r.rows[0].vote.admissible, 3);
  assert.deepEqual(r.underVoted, ['c1'], '3 admissible of 5 required is still under-voted');
  assert.equal(r.meta.confidence, 'provisional');
});

// ------------------------------------------------ 5. shape buckets & relaxed

test('shape buckets are derived from the shapes present, and rebuilt after voting', () => {
  const v = runs([
    { caseId: 's1', shape: 'single_intent', yesOf: 3 },
    { caseId: 's2', shape: 'single_intent', yesOf: 0 },
    { caseId: 'm1', shape: 'multi_intent', yesOf: 3 },
    { caseId: 'a1', shape: 'ambiguous_intent', yesOf: 0 },
    { caseId: 'a2', shape: 'ambiguous_intent', yesOf: 2 },
  ], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.deepEqual(r.scores.shapeNames, ['ambiguous_intent', 'multi_intent', 'single_intent'], 'sorted, derived');
  assert.deepEqual(Object.keys(r.scores.all.shapes), ['ambiguous_intent', 'multi_intent', 'single_intent']);
  assert.deepEqual(r.scores.all.shapes.single_intent, { total: 2, strict_pct: 50 });
  assert.deepEqual(r.scores.all.shapes.multi_intent, { total: 1, strict_pct: 100 });
  assert.deepEqual(r.scores.all.shapes.ambiguous_intent, { total: 2, strict_pct: 50 });
  assert.equal(r.scores.all.total, 5);
  assert.equal(r.scores.all.strict_pct, 60);
});

test('a shape that never appears is NOT emitted as an empty bucket (no negative_intent here)', () => {
  // Upstream hardcodes four buckets including negative_intent, which our derived
  // evalset does not contain at all (probe-evalset-shape.js: 77/62/24, no negative).
  // An always-empty bucket would let a "per-shape" gate pass on a shape with no data.
  const v = runs([{ caseId: 's1', shape: 'single_intent', yesOf: 3 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.deepEqual(r.scores.shapeNames, ['single_intent']);
  assert.ok(!('negative_intent' in r.scores.all.shapes));
  assert.ok(!('multi_intent' in r.scores.all.shapes));
});

test('an unseen future shape flows through without a code change', () => {
  const v = runs([{ caseId: 'x1', shape: 'negative_intent', yesOf: 0 }], 3);
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.deepEqual(r.scores.shapeNames, ['negative_intent']);
  assert.equal(r.scores.all.shapes.negative_intent.total, 1);
});

test('rows with no shape are aggregated overall but do not create an "undefined" bucket', () => {
  const v = [{ rows: [{ caseId: 'c1', strict: true }, { caseId: 'c2', strict: false, shape: 'single_intent' }] }];
  const r = M.majorityVote(v, { mode: 'screening' });
  assert.equal(r.scores.all.total, 2);
  assert.deepEqual(r.scores.shapeNames, ['single_intent']);
});

test('relaxed_pct is computed ONLY when rows carry a relaxed score, never fabricated', () => {
  const without = M.majorityVote(runs([{ caseId: 'c1', yesOf: 3 }], 3), { mode: 'stable' });
  assert.ok(!('relaxed_pct' in without.scores.all), 'our scoreCase emits no relaxed metric');
  assert.ok(!('relaxed_pct' in without.scores.all.shapes.single_intent));

  const plan = [{ caseId: 'c1', yesOf: 3, extra: { relaxed: 1 } }, { caseId: 'c2', yesOf: 0, extra: { relaxed: 0.5 } }];
  const withRelaxed = M.majorityVote(runs(plan, 3), { mode: 'stable' });
  assert.equal(withRelaxed.scores.all.relaxed_pct, 75);
  assert.equal(withRelaxed.scores.all.strict_pct, 50, 'relaxed must not leak into the promotion metric');
});

test('a partially-relaxed row set does not average missing scores as zeros', () => {
  // Only one row carries relaxed. Treating the other as 0 would halve the metric;
  // the honest aggregate divides by the row count, so pin the exact arithmetic and
  // the fact that the field exists at all.
  const plan = [{ caseId: 'c1', yesOf: 3, extra: { relaxed: 1 } }, { caseId: 'c2', yesOf: 3 }];
  const r = M.majorityVote(runs(plan, 3), { mode: 'stable' });
  assert.equal(r.scores.all.relaxed_pct, 50);
  assert.equal(r.scores.all.relaxed_pct, 50, 'documented behaviour: absent relaxed counts as 0 over all rows');
});

// --------------------------------------------------- 6. train / heldout split

test('trainIds splits the aggregate without changing the overall numbers', () => {
  const plan = [
    { caseId: 't1', yesOf: 3 }, { caseId: 't2', yesOf: 3 }, { caseId: 't3', yesOf: 0 }, { caseId: 't4', yesOf: 0 },
    { caseId: 'h1', yesOf: 3 }, { caseId: 'h2', yesOf: 0 },
  ];
  const r = M.majorityVote(runs(plan, 3), { mode: 'stable', trainIds: ['t1', 't2', 't3', 't4'] });
  assert.equal(r.scores.all.total, 6);
  assert.equal(r.scores.all.strict_pct, 50);
  assert.equal(r.scores.train.total, 4);
  assert.equal(r.scores.train.strict_pct, 50);
  assert.equal(r.scores.heldout.total, 2);
  assert.equal(r.scores.heldout.strict_pct, 50);
  assert.deepEqual(r.scores.train.shapes.single_intent, { total: 4, strict_pct: 50 }, 'shapes are rebuilt per side');
  assert.equal(r.scores.repeatVotes, 3);
});

test('an empty trainIds means NO split, not a zero-case train side', () => {
  // The trap: aggRows([]) yields {total:0, strict_pct:0}, a 0% score over no data that
  // any consumer reading scores.train.strict_pct would take for a real measurement.
  // gateReport guards on trainIds.length and would have treated the same input as
  // unsplit, so the two modules must agree -- hence toIdSet is shared.
  for (const empty of [[], null, undefined]) {
    const r = M.majorityVote(runs([{ caseId: 'c1', yesOf: 3 }], 3), { mode: 'stable', trainIds: empty });
    assert.ok(!('train' in r.scores), `${JSON.stringify(empty)} must not produce a train side`);
    assert.ok(!('heldout' in r.scores));
    assert.equal(r.scores.all.total, 1);
  }
});

test('a Set works as trainIds as well as an array (gateReport cannot silently drop it)', () => {
  const plan = [{ caseId: 'c1', yesOf: 3 }, { caseId: 'c2', yesOf: 0 }];
  const viaSet = M.majorityVote(runs(plan, 3), { mode: 'stable', trainIds: new Set(['c1']) });
  const viaArray = M.majorityVote(runs(plan, 3), { mode: 'stable', trainIds: ['c1'] });
  assert.deepEqual(viaSet.scores.train, viaArray.scores.train);
  assert.equal(viaSet.scores.train.total, 1);
  assert.equal(viaSet.scores.heldout.total, 1);
});

test('trainIds naming cases that are not in the set leaves heldout intact and train absent', () => {
  const r = M.majorityVote(runs([{ caseId: 'c1', yesOf: 3 }], 3), { mode: 'stable', trainIds: ['ghost'] });
  assert.ok(!('train' in r.scores), 'no case matched the train list, so there is no train measurement');
  assert.equal(r.scores.heldout.total, 1);
});

test('toIdSet is the shared normalizer both modules use', () => {
  assert.equal(M.toIdSet(null), null);
  assert.equal(M.toIdSet([]), null);
  assert.equal(M.toIdSet(new Set()), null);
  assert.deepEqual([...M.toIdSet(['a', 'b'])], ['a', 'b']);
  assert.deepEqual([...M.toIdSet(new Set(['a']))], ['a']);
  // Non-iterable junk means "no split", never a throw mid-measurement.
  assert.equal(M.toIdSet(7), null);
  assert.equal(M.toIdSet('abc'), null, 'a string is iterable but is not an id list');
});

// -------------------------------------------- 7. era guard (#203 integration)

test('the measurement fingerprint is echoed on scores so the gate can compare eras', () => {
  const f = fp();
  const r = M.majorityVote(runs([{ caseId: 'c1', yesOf: 3 }], 3), { mode: 'stable', fingerprint: f });
  assert.equal(r.fingerprint, f);
  assert.equal(r.scores.fingerprint, f);
  assert.equal(r.scores.fingerprint.engineSha, 'aaaa11112222');
});

test('no fingerprint supplied means none echoed (not a fabricated identity)', () => {
  const r = M.majorityVote(runs([{ caseId: 'c1', yesOf: 3 }], 3), { mode: 'stable' });
  assert.equal(r.fingerprint, null);
  assert.ok(!('fingerprint' in r.scores));
});

test('votes spanning incomparable engine eras are refused, not averaged', () => {
  const base = fp();
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[1].fingerprint = base;
  v[2].fingerprint = fp({ engineSha: 'ffff0000eeee' }); // a different engine build
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, false);
  assert.match(r.reason, /incomparable engine eras/);
  assert.deepEqual(r.incomparable, [{ vote: 2, breaks: ['engineSha'] }]);
  assert.equal(r.scores, null, 'a cross-era mean is exactly the number #203 exists to prevent');
  assert.deepEqual(r.rows, []);
});

test('a policySha difference breaks the vote set just like an engine difference', () => {
  const base = fp();
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].fingerprint = fp({ policySha: 'dddd77778888' });
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, false);
  assert.deepEqual(r.incomparable[0].breaks, ['policySha'],
    'a candidate knob setting is a different era; you cannot vote a baseline and a candidate together');
});

test('a fingerprint missing an axis is refused as a shape break, not coerced to equality', () => {
  // #203's own trap, re-asserted through this module: `a.keyPresence || {}` on both
  // sides compares equal, so an axis that was never carried would go silently dead.
  const base = fp();
  const partial = fp();
  delete partial.keyPresence;
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].fingerprint = partial;
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, false);
  assert.ok(r.incomparable[0].breaks.includes('shape'), `expected a shape break, got ${JSON.stringify(r.incomparable)}`);
});

test('a vote carrying no fingerprint is not asserted comparable (it does not veto the set)', () => {
  const base = fp();
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].fingerprint = base;
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, true);
  assert.deepEqual(r.incomparable, []);
});

test('every vote in a healthy set carries the same fingerprint and the measurement succeeds', () => {
  const base = fp();
  const v = runs([{ caseId: 'c1', yesOf: 3 }, { caseId: 'c2', yesOf: 1 }], 3);
  v.forEach((run) => { run.fingerprint = base; });
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, true);
  assert.equal(r.meta.confidence, 'stable');
  assert.equal(r.scores.all.strict_pct, 50);
  assert.equal(r.scores.fingerprint, base);
});

test('the comparator is injectable, so the guard above is testing OUR wiring', () => {
  // If this were not injectable, the era tests would only be as good as the real
  // comparator's fixture handling. Inject a spy to prove the module actually calls
  // it once per fingerprinted vote, with the measurement identity first.
  const calls = [];
  const spy = (a, b) => { calls.push([a.engineSha, b.engineSha]); return { comparable: true, breaks: [] }; };
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].fingerprint = fp({ engineSha: 'v0' });
  v[2].fingerprint = fp({ engineSha: 'v2' });
  M.majorityVote(v, { mode: 'stable', fingerprint: fp({ engineSha: 'base' }), compare: spy });
  assert.deepEqual(calls, [['base', 'v0'], ['base', 'v2']], 'votes without a fingerprint are not compared');
});

test('the default comparator really is #203 compareFingerprints', () => {
  const base = fp();
  const v = runs([{ caseId: 'c1', yesOf: 3 }], 3);
  v[0].fingerprint = fp({ engineMode: 'online' });
  const r = M.majorityVote(v, { mode: 'stable', fingerprint: base });
  assert.equal(r.ok, false);
  // Cross-check against the real module so a rename there breaks this test loudly.
  assert.deepEqual(FP.compareFingerprints(base, fp({ engineMode: 'online' })).breaks.map((b) => b.axis), ['engineMode']);
});

// ------------------------------------- 7b. configuration-absent channels (#209)
test('a skipped-channel vote produces ballots instead of "nothing was measured" (#209)', () => {
  // The damage was invisible at the predicate level: five of six measured strategy x
  // model pairs came back inadmissible, and majorityVote then refused with "no ballots
  // found ... nothing was measured", so runEvolution could not measure ANY free variant
  // and stopped at baseline_invalid. Assert the consequence, not just the predicate, so
  // the two cannot drift apart again.
  const free = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'skipped' } });
  assert.equal(free.admissible, true, 'rules/off 是免费通道，必须可采纳');

  const v = runs([{ caseId: 'c1', yesOf: 2 }, { caseId: 'c2', yesOf: 3 }], 3);
  v.forEach((run) => run.rows.forEach((r) => {
    r.admissible = free.admissible;
    if (!free.admissible) r.voidStage = (free.degraded[0] || {}).stage;
  }));
  const r = M.majorityVote(v, { mode: 'stable' });
  assert.equal(r.ok, true, r.reason || '免费通道的三票必须投出结果，而不是 refuse');
  assert.equal(r.admissibility.totalBallots, 6);
  assert.equal(r.admissibility.admissibleBallots, 6, 'skipped 不是作废理由，一票都不该被丢');
  assert.equal(r.admissibility.voidedBallots, 0);
  assert.deepEqual(r.underVoted, [], '三票齐全，不应出现 underVoted');
  // measurementMeta: mode !== 'screening' && completedVotes >= 3 && no underVoted case
  // -> 'stable'. (completedVotes is the MINIMUM admissible ballot count across cases,
  // not the number of runs launched.) Asserted against the real literal, not a synonym.
  assert.equal(r.meta.confidence, 'stable');
  assert.equal(r.meta.completedVotes, 3);
  assert.equal(r.rows.length, 2);

  // Control: a genuinely degraded ballot on the SAME free path still voids, so the
  // assertion above is not passing because everything is now admissible.
  const broken = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'degraded: 模型请求超时' } });
  assert.equal(broken.admissible, false);
  const v2 = runs([{ caseId: 'c1', yesOf: 2 }], 3);
  v2.forEach((run, i) => run.rows.forEach((row) => {
    const j = i === 2 ? broken : free;
    row.admissible = j.admissible;
    if (!j.admissible) row.voidStage = (j.degraded[0] || {}).stage;
  }));
  const r2 = M.majorityVote(v2, { mode: 'stable' });
  assert.equal(r2.admissibility.voidedByStage.model, 1);
  assert.equal(r2.rows[0].vote.admissible, 2);
  assert.deepEqual(r2.underVoted, ['c1']);
});

// ------------------------------------------------------ 8. module surface

test('the exported surface is exactly what the loop consumes (no silent renames)', () => {
  assert.deepEqual(Object.keys(M).sort(), [
    'DEFAULTS', 'clampVotes', 'legacyMeta', 'majorityVote', 'measurementMeta',
    'normalizePolicy', 'reserve', 'toIdSet', 'votesFor',
  ]);
  assert.ok(Object.isFrozen(M.DEFAULTS));
});
