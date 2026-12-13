'use strict';
/**
 * END-TO-END guards for the three-mode evolution loop (#205 stage 2).
 *
 * These are the acceptance-level tests: they run whole evolutions through the real
 * #201-#204 measurement stack (majorityVote + gateReport + goalProgress + fingerprints)
 * with injected deterministic scorers, and pin the properties the task demands:
 *
 *   AC-A  Each of the three modes (graph / engine / joint) completes a full
 *         search-measure-gate loop and a REAL deterministic gain reaches
 *         `statistically_adoptable` -- the furthest verdict this loop may produce.
 *   AC-B  The authorized-adoption bridge works: adoptionPacket() re-derives the
 *         #204 adoptionChain from STORED evidence; without externalGatesPassed it
 *         stops at pending_external_gates, with it the same evidence yields
 *         adoptable. The loop itself never adopts (run.adoption === null always).
 *   AC-C  Multi-round governance in a realistic joint run: engine stage first,
 *         plateau/exhaustion switches to graph, gains ACCUMULATE across stages
 *         (champion delta = engine gain + graph gain), history is append-only.
 *   AC-D  Safety: a paid model value never wins a promotion without authorization;
 *         no historical branch/round is ever rewritten; the run is deterministic.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const L = require('../tools/evolution-loop.js');
const CS = require('../tools/case-scoring.js');
const ED = require('../tools/eval-dataset.js');

// ---------------------------------------------------------------- fixtures
// A 24-case derived-style dataset over 4 leaves. Failure modes are split so both
// channels have real work: 8 cases fail for an engine-reachable cause (action_cap,
// unlocked by lowering matchThreshold to the clarify floor) and 8 fail for a
// graph-reachable cause (topic_not_covered, fixed by adding the query as an alias).
// The remaining 8 always pass. This mirrors the measured production mix (caps +
// topic gaps) closely enough that both proposers fire on real CAUSE actionSpaces.

function mkDataset() {
  const cases = [];
  for (let i = 0; i < 24; i++) {
    cases.push({
      caseId: `single:n${i % 4}#${i}`, query: `查询${i}号业务`, shape: 'single_intent',
      gold: { resolution: 'intent', intentId: `n${i % 4}`, intent_shape: 'single_intent', expected_intents: [`n${i % 4}`] },
    });
  }
  return { cases, digest: 'sha256:joint-fixture' };
}
const DS = mkDataset();
const CASE_IDS = DS.cases.map((c) => c.caseId);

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

// Case classes by index (stable across scorer calls -- the "truth" of this world):
//   i < 8          always pass (ballast)
//   8 <= i < 16    engine-capped: pass iff matchThreshold <= 40
//   16 <= i < 24   topic gap: pass iff the query text is among the leaf's aliases
const ENGINE_CAP_IDS = new Set(CASE_IDS.slice(8, 16));
const TOPIC_GAP_IDS = new Set(CASE_IDS.slice(16, 24));

/** The world scorer: deterministic truth from (policy.matchThreshold, graph aliases). */
function worldScorer({ variant }) {
  const th = Number(variant.policy && variant.policy.matchThreshold != null ? variant.policy.matchThreshold : 50);
  const aliasOf = {};
  for (const n of (variant.graph && variant.graph.nodes) || []) {
    if (String(n.type || '').toUpperCase() !== 'LEAF') continue;
    let scenes = n.props && n.props.scenes;
    if (typeof scenes === 'string') { try { scenes = JSON.parse(scenes); } catch { scenes = []; } }
    aliasOf[n.id] = (scenes || []).flatMap((s) => (s.retrieval_profile && s.retrieval_profile.aliases) || []);
  }
  const rows = DS.cases.map((c, i) => {
    let pass;
    if (ENGINE_CAP_IDS.has(c.caseId)) pass = th <= 40;
    else if (TOPIC_GAP_IDS.has(c.caseId)) pass = (aliasOf[c.gold.intentId] || []).includes(c.query);
    else pass = true;
    if (pass) {
      return { caseId: c.caseId, shape: c.shape, strict: true, resultType: 'correct', causeCode: null, mode: 'none', actionSpace: [] };
    }
    if (ENGINE_CAP_IDS.has(c.caseId)) {
      // action_cap: BOTH channels authorized (matchThreshold down, or relabel) -- real
      // CAUSE strings, so the engine proposer's directional prior must fire on them.
      return { caseId: c.caseId, shape: c.shape, strict: false, resultType: 'clarify_ok_set',
        causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions };
    }
    // topic_not_covered: graph-only channel.
    return { caseId: c.caseId, shape: c.shape, strict: false, resultType: 'clarify_ok_set',
      causeCode: 'topic_not_covered', mode: 'graph', actionSpace: CS.CAUSE.topic_not_covered.actions,
      expected: [c.gold.intentId], query: c.query, engineCandidates: [] };
  });
  return { rows };
}

// ---------------------------------------------------------------- AC-A: three modes each close the loop

test('AC-A engine mode: the knob search unlocks the capped cases and reaches statistically_adoptable', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS, scorer: worldScorer,
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 4, budget: { maxMetricCalls: 100 },
  });
  // baseline: 8/24 pass = 33.33%; after matchThreshold -> 40: 16/24 = 66.67%
  assert.equal(run.baseline.strictPct, 33.33);
  assert.equal(run.champion.strictPct, 66.67);
  assert.equal(run.champion.policy.matchThreshold, 40, 'the down_to_clarify prior found the documented unlock');
  assert.equal(run.stopReason, 'gate_passed');
  assert.equal(run.adoptableCandidates.length, 1);
  assert.equal(run.adoptableCandidates[0].label, 'engine:matchThreshold=40');
  assert.equal(run.adoption, null);
  // the graph-mode failures remain: honest reporting, not fabricated fixes
  assert.ok(run.champion.strictPct < 99);
});

test('AC-A graph mode: batched a1 aliases fix the topic-gap cases', async () => {
  const run = await L.runEvolution({
    mode: 'graph', graph: mkGraph(), dataset: DS, scorer: worldScorer,
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55 },
    goal: { target: 99 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
  });
  assert.equal(run.baseline.strictPct, 33.33);
  assert.ok(run.champion.strictPct > 33.33, 'aliases fixed topic-gap cases');
  // champion graph carries the new aliases (variant measured inline, then promoted).
  // Only TRAIN-side topic queries can become aliases -- heldout text must never leak
  // into the graph, so assert on a train-side case and assert heldout text is absent.
  const trainSet = new Set(run.split.train);
  const trainTopicCase = DS.cases.find((c) => TOPIC_GAP_IDS.has(c.caseId) && trainSet.has(c.caseId));
  const champAliases = run.champion.graph.nodes
    .filter((n) => String(n.type || '').toUpperCase() === 'LEAF')
    .flatMap((n) => {
      let s = n.props && n.props.scenes; if (typeof s === 'string') s = JSON.parse(s);
      return (s || []).flatMap((x) => (x.retrieval_profile && x.retrieval_profile.aliases) || []);
    });
  assert.ok(champAliases.includes(trainTopicCase.query), `the train-side failed query became an alias (looked for ${trainTopicCase.query})`);
  const heldTopicCase = DS.cases.find((c) => TOPIC_GAP_IDS.has(c.caseId) && !trainSet.has(c.caseId));
  if (heldTopicCase) assert.ok(!champAliases.includes(heldTopicCase.query), 'heldout query text must NEVER be written into the graph');
  assert.equal(run.adoption, null);
});

test('AC-A joint mode: engine stage first, then graph; gains ACCUMULATE across stages', async () => {
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: DS, scorer: worldScorer,
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 6, budget: { maxMetricCalls: 400 },
    stopOnAdoptable: false, // keep searching after the first adoptable so the switch is exercised
  });
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  const engineGens = gens.filter((g) => g.stage === 'engine_knobs');
  const graphGens = gens.filter((g) => g.stage === 'graph_annotations');
  assert.ok(engineGens.length >= 1 && engineGens[0].gen === 1, 'engine stage runs first (cheapest)');
  assert.ok(graphGens.length >= 1, 'the run switched to the graph stage');
  // The switch happened via one of the two documented triggers.
  const strat = run.rounds.filter((r) => r.kind === 'strategy' && r.trigger);
  assert.ok(strat.length >= 1);
  assert.ok(strat.every((s) => ['exhausted', 'no_improve'].includes(s.trigger)));
  // Accumulation: engine unlocks 8 capped cases, graph aliases fix (most of) the 8
  // topic-gap cases -> champion strictly above what EITHER channel alone reached.
  assert.ok(run.champion.strictPct > 66.67, `joint must beat engine-only 66.67, got ${run.champion.strictPct}`);
  // The single-mode ceiling (66.7%) must NOT be declared as the joint run's bound:
  // the union action space reaches 83.33% here, so goalUnreachable would be a lie.
  assert.equal(run.goalUnreachable, false, 'joint must not inherit a single-mode ceiling verdict');
  // History is append-only: every generation and every branch kept its record.
  assert.equal(gens.length, engineGens.length + graphGens.length);
  for (const b of Object.values(run.branches)) {
    assert.ok(b.status !== 'pending', 'no branch left in a non-terminal state');
  }
  assert.equal(run.adoption, null);
});

test('AC-A joint accumulation: graph gains stack round over round (armKey includes the base graph digest)', async () => {
  // Regression for a real accumulation bug the first draft had: the a1 armKey omitted
  // the base graph fingerprint, so the same edit re-proposed on the NEW champion after
  // a promotion was deduped as 'duplicate' and its gain could never stack. With the
  // digest in the key, successive rounds fix train-side topic cases leaf by leaf.
  const run = await L.runEvolution({
    mode: 'graph', graph: mkGraph(), dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55 }, goal: { target: 99 },
    maxGenerations: 4, budget: { maxMetricCalls: 400 }, stopOnAdoptable: false,
  });
  const gens = run.rounds.filter((r) => r.kind === 'generation');
  const improved = gens.filter((g) => g.result === 'improved');
  assert.ok(improved.length >= 2, `graph gains must stack across rounds; got ${improved.length} improved generations`);
  for (let i = 1; i < improved.length; i++) {
    assert.ok(improved[i].championStrictPct > improved[i - 1].championStrictPct, 'each promoted round strictly increases the champion');
  }
});

// ---------------------------------------------------------------- AC-B: authorized adoption bridge

test('AC-B: adoptionPacket re-derives the chain from stored evidence; unauthorized stops at pending_external_gates', async () => {
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 100 },
  });
  assert.equal(run.adoptableCandidates.length, 1);
  const branchId = run.adoptableCandidates[0].branchId;

  // Without the write-path assertion: the statistics passed, adoption still refused.
  const pending = L.adoptionPacket(run, branchId, { externalGatesPassed: false });
  assert.equal(pending.adoptable, false);
  assert.equal(pending.verdict, 'pending_external_gates');
  assert.equal(pending.stableGate.passed, true);

  // With the user-authorized write-path gates asserted: SAME stored evidence, and the
  // pure #204 chain re-derives adoptable. Nothing was re-measured, nothing rewritten.
  const authorized = L.adoptionPacket(run, branchId, { externalGatesPassed: true });
  assert.equal(authorized.adoptable, true);
  assert.equal(authorized.verdict, 'adoptable');
  assert.equal(authorized.confirmationGate.passed, true);
  assert.equal(authorized.branchId, branchId);

  // A non-adoptable branch has no evidence packet, and says so instead of guessing.
  const unknown = L.adoptionPacket(run, 'g99-nope', { externalGatesPassed: true });
  assert.equal(unknown.adoptable, false);
  assert.equal(unknown.verdict, 'unknown_branch');
});

test('AC-B: the stored evidence is the majority-vote SUMMARY, not three raw response copies', async () => {
  // Upstream §3.2 / §2: repeated voting must not triple the stored state. Our stored
  // measurement rows are per-case vote summaries (vote:{admissible,yesVotes,required}).
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 100 },
  });
  const branch = run.branches[run.adoptableCandidates[0].branchId];
  assert.ok(branch.evidence);
  for (const side of ['baseline', 'candidate', 'confirmation']) {
    const m = branch.evidence[side];
    assert.equal(m.rows.length, DS.cases.length, 'one summary row per case, not per vote');
    assert.ok(m.rows.every((r) => r.vote && Number.isFinite(r.vote.yesVotes)), 'rows carry the vote summary');
    assert.equal(m.meta.repeatVotes, 3);
  }
});

// ---------------------------------------------------------------- AC-C: governance in a realistic run

test('AC-C: minimum exploration quota -- an unmeasured cause cluster jumps ahead of a bigger measured one', async () => {
  // orderClusters is unit-tested; here verify it operates INSIDE a run: the first
  // generation's engine proposal must target the action_cap cluster (the only cluster
  // with an authorized knob), and its claim cites exactly that cluster's real cases.
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 1, budget: { maxMetricCalls: 100 },
  });
  const measured = Object.values(run.branches).find((b) => b.claim);
  assert.ok(measured);
  assert.equal(measured.claim.causeCode, 'action_cap');
  // The claim covers the cluster's TRAIN-side cases only (heldout cases are off-limits
  // as gain evidence). The split puts a deterministic subset of the 8 capped cases on
  // the heldout side; recompute the same subset here instead of hardcoding a number.
  const trainSet = new Set(run.split.train);
  const expectedIds = [...ENGINE_CAP_IDS].filter((id) => trainSet.has(id));
  assert.equal(measured.claim.expectedGain, expectedIds.length, 'the claim is the real cluster, not a generalized number');
  assert.deepEqual([...measured.claim.expectedGainCases].sort(), expectedIds.sort());
  for (const id of measured.claim.expectedGainCases) assert.ok(ENGINE_CAP_IDS.has(id), 'claims cite real train caseIds only');
});

test('AC-C: budget accounting is exact -- every scorer call is a vote, every vote is reserved', async () => {
  let calls = 0;
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS,
    scorer: (ctx) => { calls += 1; return worldScorer(ctx); },
    policy: { matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 2, budget: { maxMetricCalls: 100 },
  });
  assert.equal(run.budget.calls, calls, 'the loop counts exactly what it spent');
  assert.equal(run.budget.calls + run.budget.remaining, 100);
  // baseline 3 + candidate 3 + confirmation 3 = 9 (one promoted candidate, one stop)
  assert.equal(run.budget.calls, 9);
});

// ---------------------------------------------------------------- AC-D: safety

test('AC-D: the run is a pure function of its inputs (id, verdicts, budget all reproducible)', async () => {
  const opts = () => ({
    mode: 'joint', graph: mkGraph(), dataset: DS, scorer: worldScorer,
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 6, budget: { maxMetricCalls: 400 }, stopOnAdoptable: false,
  });
  const a = await L.runEvolution(opts());
  const b = await L.runEvolution(opts());
  assert.equal(a.id, b.id);
  assert.equal(a.stopReason, b.stopReason);
  assert.equal(a.champion.strictPct, b.champion.strictPct);
  assert.equal(a.budget.calls, b.budget.calls);
  const strip = (r) => JSON.stringify({ ...r, champion: { ...r.champion, graph: undefined } });
  assert.equal(strip(a), strip(b));
});

test('AC-D: the production graph object handed in is NEVER mutated by the run', async () => {
  const graph = mkGraph();
  const before = ED.digest(graph);
  await L.runEvolution({
    mode: 'graph', graph, dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55 }, goal: { target: 99 }, maxGenerations: 3, budget: { maxMetricCalls: 300 },
  });
  assert.equal(ED.digest(graph), before, 'the input graph is pristine: variants were measured inline');
});

test('AC-D: no paid model value can win a promotion without explicit authorization', async () => {
  // A scorer that would REWARD the paid adjudicator: with model==='qwen-plus' every
  // case passes. If the loop were allowed to move the knob there on its own it would
  // find a 100% champion -- which is exactly the unauthorized paid run the safety
  // constraint forbids. The proposal must be refused at materialization instead.
  const passIds = new Set(CASE_IDS.slice(0, 16)); // baseline 16/24 pass
  const paidLovesScorer = ({ variant }) => {
    const paid = variant.policy.model === 'qwen-plus';
    return {
      rows: DS.cases.map((c) => {
        const pass = paid || passIds.has(c.caseId);
        return {
          caseId: c.caseId, shape: c.shape, strict: pass,
          resultType: pass ? 'correct' : 'clarify_ok_set',
          causeCode: pass ? null : 'model_rejected_candidates', mode: pass ? 'none' : 'both',
          actionSpace: pass ? [] : CS.CAUSE.model_rejected_candidates.actions,
        };
      }),
    };
  };
  const run = await L.runEvolution({
    mode: 'engine', dataset: DS, scorer: paidLovesScorer,
    policy: { model: 'auto', matchThreshold: 50 }, goal: { target: 99 },
    maxGenerations: 3, budget: { maxMetricCalls: 300 },
  });
  assert.notEqual(run.champion.policy.model, 'qwen-plus', 'the paid value must never win');
  assert.notEqual(run.champion.policy.model, 'deepseek-v4-flash');
  assert.ok(run.champion.strictPct < 100, 'the 100%-only-under-paid-model gain was never realized');
  // The refusal is recorded honestly rather than silently dropped.
  const refused = Object.values(run.branches).filter((b) => b.status === 'generation_error' && /付费/.test(b.error || ''));
  assert.ok(refused.length >= 1 || run.champion.provenance === 'baseline',
    'either the paid proposal was refused, or nothing was promoted at all');
  assert.equal(run.adoption, null);
});

test('AC-D: summarizeRun states the safety posture and lists honest non-coverage', async () => {
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: DS, scorer: worldScorer,
    policy: { matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 6, budget: { maxMetricCalls: 400 }, stopOnAdoptable: false,
  });
  const s = L.summarizeRun(run);
  assert.match(s.details.join('\n'), /未采纳、未回滚、未重写/);
  // joint fixture leaves no unproposable clusters (a1+matchThreshold cover everything),
  // so assert the summary structure instead: headline, stopReason, details present.
  assert.ok(s.headline.length > 10);
  assert.ok(s.stopReason);
  assert.ok(s.details.length >= 3);
});
