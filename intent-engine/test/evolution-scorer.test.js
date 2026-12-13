'use strict';
/**
 * Offline guards for the production scorer (#209), tools/evolution-scorer.js.
 *
 * Everything here injects a fake `runTrial`, so no test touches the real engine, the
 * embedding service, or the network. The real engine was exercised separately by probe
 * E/F on 223-graph (163 cases x 3 votes in ~2 s, strict_pct 60.74% after the
 * normalizeGold fix); these tests pin the CONTRACT the loop depends on, deterministically:
 *
 *   1. Fail-closed refusals -- paid model, missing embedding, missing graph/policy,
 *      empty bridge output, all-void vote, engine throw -- each with a stable .code,
 *      each raised BEFORE a vote is spent (proved by an engine call counter).
 *   2. The paid guard reads the EFFECTIVE policy, not the raw one, so an omitted model
 *      field (engine default 'auto') under hybrid is caught -- the hole probe E found.
 *   3. rows carry the per-ballot `admissible` flag wired from #203 voteAdmissible, and a
 *      skipped channel is NOT voided (the voteAdmissible fix these two are coupled to).
 *   4. End to end: 3 scorer votes -> majorityVote -> a stable measurement, which is the
 *      actual handoff into evolution-loop.js.
 *   5. describe()/stats() shape, because /evolve/capabilities will publish them verbatim
 *      and the UI must not hardcode domains (frontend design constraint).
 */
const test = require('node:test');
const assert = require('node:assert/strict');

const S = require('../tools/evolution-scorer.js');
const ED = require('../tools/eval-dataset.js');
const M = require('../tools/measurement.js');

// ------------------------------------------------------------------ fixture world
// A 3-leaf graph so deriveEvalDataset produces a real, small, deterministic evalset.
function mkGraph() {
  const leaves = [
    { id: '余额查询', title: '余额查询', intent: 'QUERY' },
    { id: '普通转账', title: '普通转账', intent: 'DO' },
    { id: '挂失补办', title: '挂失补办', intent: 'DO' },
  ];
  const nodes = [{ id: 'root', type: 'ROOT', properties: { title: '根', node_role: 'root' } }];
  const edges = [];
  for (const l of leaves) {
    nodes.push({
      id: l.id, type: 'LEAF',
      properties: {
        title: l.title, node_role: 'leaf', scope_in: [], scope_out: [],
        scenes: JSON.stringify([{
          retrieval_profile: { aliases: [l.title] },
          scene_type: l.intent,
          semantic_definition: { intentType: l.intent, description: l.title, userGoal: l.title },
        }]),
      },
    });
    edges.push({ from: 'root', to: l.id, type: 'has_child' });
  }
  return { nodes, edges };
}

const GRAPH = mkGraph();
const { dataset: DS } = ED.deriveEvalDataset(GRAPH, {});
const FREE = { strategy: 'rules', model: 'off', topK: 5, matchThreshold: 55, clarifyThreshold: 40, ambiguityMargin: 9 };

/** A response the #202 classifier accepts: one matched segment selecting the gold intent. */
function okResponse(query) {
  return {
    shape: 'single_intent', status: 'matched',
    stages: { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'skipped' },
    segments: [{
      text: query, inferredAction: 'QUERY', status: 'matched', selectedId: query,
      candidates: [{ id: query, name: query, score: 100, localScore: 100, literalEvidence: 78, semanticScore: 0, evidence: [`表达精确命中：${query}`], fulfillmentKind: 'unconfigured' }],
      promotedCount: 0, judgment: null, reason: '', graphBasis: [], clarification: '',
    }],
    intentCount: 3, engine: 'draft_hybrid', policy: FREE,
    stats: { scoredCandidates: 3, localHits: 1, semanticPool: 0, shortlisted: 3, judged: 0, promoted: 0, local: { exactExpressions: 1, nearExpressions: 0, objectHits: 0, partialObjectHits: 0, negativeHits: 0, actionMismatches: 0, qualifierGaps: 0, expressions: [], objects: [], negatives: [], actions: [], topics: [] }, graph: {} },
  };
}

/** Fake engine that records how many times it was actually invoked. */
function countingEngine(responseFn) {
  const state = { calls: 0 };
  const fn = async (doc, query) => { state.calls += 1; return responseFn ? responseFn(query, doc) : okResponse(query); };
  fn.state = state;
  return fn;
}

const embedStub = async (texts) => texts.map(() => new Array(8).fill(0.01));

// ------------------------------------------------------------------ 1. refusals
test('createScorer refuses an empty dataset up front', () => {
  assert.throws(() => S.createScorer({ dataset: { cases: [] }, graph: GRAPH }),
    (e) => e.code === 'NO_DATASET');
  assert.throws(() => S.createScorer({ graph: GRAPH }), (e) => e.code === 'NO_DATASET');
});

test('a variant with no policy is refused, not defaulted', async () => {
  const eng = countingEngine();
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: eng });
  await assert.rejects(() => sc({ variant: { graph: GRAPH }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'NO_POLICY');
  assert.equal(eng.state.calls, 0, '拒绝必须发生在花钱之前');
});

test('engine mode (no variant.graph) uses the baseline graph from createScorer', async () => {
  const eng = countingEngine();
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: eng });
  const out = await sc({ variant: { policy: FREE, label: 'engine:topK' }, voteIndex: 0, mode: 'stable' });
  assert.equal(out.rows.length, DS.cases.length);
});

test('no graph anywhere is refused with NO_GRAPH', async () => {
  const sc = S.createScorer({ dataset: DS, runTrial: countingEngine() });
  await assert.rejects(() => sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'NO_GRAPH');
});

test('a graph that bridges to zero intents is refused, not scored as 0%', async () => {
  const sc = S.createScorer({ dataset: DS, graph: { nodes: [{ id: 'r', type: 'ROOT', properties: { title: '根' } }], edges: [] }, runTrial: countingEngine() });
  await assert.rejects(() => sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'EMPTY_INTENT_DOC',
    '0 个 INTENT 的图谱测量出来是假的 0%，必须拒绝');
});

// ------------------------------------------------------- 2. paid model (fail-closed)
test('a hybrid+auto variant is refused as PAID_MODEL before any engine call', async () => {
  const eng = countingEngine();
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: eng, embed: embedStub });
  await assert.rejects(() => sc({ variant: { policy: { strategy: 'hybrid', model: 'auto', topK: 5 }, label: 'paid' }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'PAID_MODEL');
  assert.equal(eng.state.calls, 0, '付费守卫必须在调用引擎（=花钱）之前拦住');
});

test('an omitted model field under hybrid is caught (engine defaults to auto = paid)', async () => {
  // The hole probe E surfaced: a guard reading the raw variant sees no model and waves it
  // through, but the engine's policyOptions defaults model to 'auto'. Reading
  // effectivePolicy() is what makes the guard match what will actually be billed.
  const eng = countingEngine();
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: eng, embed: embedStub });
  await assert.rejects(() => sc({ variant: { policy: { strategy: 'hybrid', topK: 5 }, label: 'no-model' }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'PAID_MODEL');
  assert.equal(eng.state.calls, 0);
});

test('an empty policy defaults to hybrid+auto and is refused as paid', async () => {
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine(), embed: embedStub });
  await assert.rejects(() => sc({ variant: { policy: { topK: 5 } }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'PAID_MODEL');
});

test('allowPaidModel:true releases the paid path, and it is then counted', async () => {
  const eng = countingEngine();
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: eng, embed: embedStub, allowPaidModel: true });
  const out = await sc({ variant: { policy: { strategy: 'hybrid', model: 'auto', topK: 5 }, label: 'authorized' }, voteIndex: 0, mode: 'stable' });
  assert.equal(out.rows.length, DS.cases.length);
  assert.equal(sc.stats().paidVotes, 1);
  assert.equal(sc.stats().allowPaidModel, true);
});

test('rules/model:off never bills, so it needs no allowPaidModel', async () => {
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
  const out = await sc({ variant: { policy: FREE, label: 'free' }, voteIndex: 0, mode: 'stable' });
  assert.equal(out.rows.length, DS.cases.length);
  assert.equal(sc.stats().paidVotes, 0, '免费路径不计入 paidVotes');
});

test('wouldBillAdjudicator is strategy-aware: model:auto under rules does NOT bill', () => {
  // The engine only enters the adjudicator branch for strategy==='hybrid' (source line
  // 1034), so model:'auto' under rules is inert. A guard that refused it would block the
  // free baseline -- a paywall, not a safety gate.
  assert.equal(S.wouldBillAdjudicator({ strategy: 'rules', model: 'auto' }), false);
  assert.equal(S.wouldBillAdjudicator({ strategy: 'hybrid', model: 'auto' }), true);
  assert.equal(S.wouldBillAdjudicator({ strategy: 'hybrid', model: 'off' }), false);
  assert.equal(S.wouldBillAdjudicator({ strategy: 'hybrid', model: 'deepseek-v4-flash' }), true);
});

// ---------------------------------------------------- 3. embedding capability guard
test('a semantic strategy without embedding capability is refused, not silently voided', async () => {
  const saved = process.env.LOCAL_EMBED_TOKEN;
  delete process.env.LOCAL_EMBED_TOKEN;
  try {
    const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
    await assert.rejects(() => sc({ variant: { policy: { strategy: 'semantic', model: 'off', topK: 5 }, label: 'sem' }, voteIndex: 0, mode: 'stable' }),
      (e) => e.code === 'NO_EMBEDDING');
  } finally {
    if (saved !== undefined) process.env.LOCAL_EMBED_TOKEN = saved;
  }
});

test('injecting an embed function releases the semantic path', async () => {
  const saved = process.env.LOCAL_EMBED_TOKEN;
  delete process.env.LOCAL_EMBED_TOKEN;
  try {
    const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine(), embed: embedStub });
    const out = await sc({ variant: { policy: { strategy: 'semantic', model: 'off', topK: 5 }, label: 'sem' }, voteIndex: 0, mode: 'stable' });
    assert.equal(out.rows.length, DS.cases.length);
  } finally {
    if (saved !== undefined) process.env.LOCAL_EMBED_TOKEN = saved;
  }
});

test('needsEmbedding mirrors the engine guard: only rules skips semantic', () => {
  assert.equal(S.needsEmbedding({ strategy: 'rules' }), false);
  assert.equal(S.needsEmbedding({ strategy: 'semantic' }), true);
  assert.equal(S.needsEmbedding({ strategy: 'hybrid' }), true);
  assert.equal(S.needsEmbedding({}), true, 'omitted strategy defaults to hybrid, which needs embedding');
});

// --------------------------------------- 4. per-ballot admissibility + skipped (#209)
test('rows carry admissible:true for a healthy response with skipped channels', async () => {
  // The coupled fix: skipped is configuration, not degradation, so it must NOT void the
  // ballot. This is the exact path that made the whole loop unusable before #209.
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
  const out = await sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' });
  for (const r of out.rows) {
    assert.equal(r.admissible, true, 'skipped semantic/model 不应作废票');
    assert.equal(r.voidStage, undefined);
    assert.equal(typeof r.strict, 'boolean', 'scoreCase 行必须有 boolean strict（checkRows 判据）');
  }
  assert.equal(out.stats.voided, 0);
  assert.equal(out.stats.admissible, out.rows.length);
});

test('a degraded channel voids each ballot and the whole vote is refused as ALL_BALLOTS_VOID', async () => {
  const dead = async () => ({ ...okResponse('x'), stages: { local: 'ok', graph: 'ok', semantic: 'degraded: 向量服务 401', model: 'skipped' } });
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: dead, embed: embedStub });
  await assert.rejects(() => sc({ variant: { policy: { strategy: 'semantic', model: 'off', topK: 5 } }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'ALL_BALLOTS_VOID' && /semantic/.test(e.message),
    '全票作废要给点名死掉阶段的可行动拒答，不能让 majorityVote 报含糊的 no ballots');
});

test('a single engine throw voids the whole vote, never silently drops a case', async () => {
  const flaky = async (doc, query) => {
    if (query === DS.cases[0].query) throw new Error('模拟引擎崩溃');
    return okResponse(query);
  };
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: flaky });
  await assert.rejects(() => sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' }),
    (e) => e.code === 'ENGINE_ERROR' && e.message.includes(DS.cases[0].caseId),
    '少一行的票会被 checkRows 拒绝且报错指向循环；整票拒绝才能点名真因');
});

// ------------------------------------------------------- 5. end to end -> measurement
test('three scorer votes feed majorityVote into a stable measurement', async () => {
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
  const votes = [];
  for (let v = 0; v < 3; v++) {
    const out = await sc({ variant: { policy: FREE, label: 'baseline' }, voteIndex: v, mode: 'stable' });
    votes.push({ rows: out.rows });
  }
  const meas = M.majorityVote(votes, { mode: 'stable' });
  assert.equal(meas.ok, true, meas.reason || 'three healthy votes must yield a measurement');
  assert.equal(meas.admissibility.totalBallots, DS.cases.length * 3);
  assert.equal(meas.admissibility.voidedBallots, 0);
  assert.equal(meas.meta.confidence, 'stable');
  assert.equal(typeof meas.scores.all.strict_pct, 'number');
});

test('mapLimit preserves input order regardless of concurrency', async () => {
  const out = await S.mapLimit([1, 2, 3, 4, 5], 3, async (n) => {
    await new Promise((r) => setTimeout(r, (6 - n) * 2)); // later items resolve first
    return n * 10;
  });
  assert.deepEqual(out, [10, 20, 30, 40, 50], 'rows 必须跟 dataset 顺序一致，否则 checkRows 会错位');
});

// ------------------------------------------------------- 6. published contract surface
test('describe() publishes capabilities the UI must not hardcode', async () => {
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
  await sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' });
  const d = sc.describe();
  assert.equal(d.transport, 'in-process');
  assert.deepEqual(d.strategies, ['rules', 'semantic', 'hybrid']);
  assert.deepEqual(d.freeStrategies, ['rules']);
  assert.deepEqual(d.paidModels, ['auto', 'deepseek-v4-flash', 'qwen-plus']);
  assert.deepEqual(d.stableStageStatuses, ['ok', 'skipped', 'unavailable']);
  assert.equal(d.dataset.cases, DS.cases.length);
  assert.equal(d.dataset.digest, DS.digest);
});

test('stats() reports cumulative cost and the resolved engine path', async () => {
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, runTrial: countingEngine() });
  await sc({ variant: { policy: FREE }, voteIndex: 0, mode: 'stable' });
  await sc({ variant: { policy: FREE }, voteIndex: 1, mode: 'stable' });
  const st = sc.stats();
  assert.equal(st.votes, 2);
  assert.equal(st.cases, DS.cases.length * 2);
  assert.equal(st.ballots, DS.cases.length * 2);
  assert.equal(st.bridgedDocsCached, 1, 'same graph across votes -> bridged once');
  assert.match(st.engine, /^in-process:.*intent-draft-trial\.js$/, 'engine path proves in-process wiring, not HTTP');
  assert.equal(st.paidVotes, 0);
});
