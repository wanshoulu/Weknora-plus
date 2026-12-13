'use strict';
/**
 * Contract tests for the #210 /evolve handlers (tools/evolve-http.js) and for the
 * progress observer added to tools/evolution-loop.js.
 *
 * Everything here injects a fake scorer, so no test touches the real engine, the
 * embedding service, or the network. The real engine was exercised over a real socket
 * by probe210d on 2026-12-13 (17 frames, 3 generations, baseline 33.33%, zero paid
 * calls); these tests pin the CONTRACT that probe verified, deterministically.
 *
 * The properties that matter most, in order:
 *   1. The observer cannot change the result. Progress is a VIEW of the run, not state:
 *      same opts + same scorer must give a byte-identical run with and without onEvent.
 *      If this breaks, whether a browser happens to be listening changes measurement.
 *   2. Published domains are the real constants, not copies. proposableGraphOps is
 *      ['a1','scope_out'] -- snake_case, what defaultGraphProposer emits and
 *      applyGraphProposal accepts. The design doc wrote 'scopeOut'; publishing that
 *      would render a coverage chip matching nothing (the #205 casing-drift bug,
 *      reborn on the API boundary).
 *   3. Refusals are fail-closed and pre-flight: a bad request returns an HTTP 4xx and
 *      streams NOTHING. A stream that opens and then dies cannot be surfaced by the Go
 *      proxy, and tells the user less than a status code does.
 *   4. adoption stays null end to end, including in the terminal frame.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const H = require('../tools/evolve-http.js');
const L = require('../tools/evolution-loop.js');
const P = require('../tools/evolution-proposers.js');
const CS = require('../tools/case-scoring.js');
const ED = require('../tools/eval-dataset.js');
const M = require('../tools/measurement.js');
const SC = require('../tools/evolution-scorer.js');
const FP = require('../tools/engine-fingerprint.js');

// ---------------------------------------------------------------- fixtures
// Six leaves under two intent groups so MULTI_INTENT cases derive at all (4 leaves
// under one root yielded single-intent only, which starves the multi path).
function mkGraph() {
  const leaves = [
    ['n0', '查询余额', 'QUERY', ['查余额', '看看还有多少钱'], ['还款']],
    ['n1', '查询交易明细', 'QUERY', ['查明细', '流水'], []],
    ['n2', '转账汇款', 'TRANSFER', ['转账', '汇款'], []],
    ['n3', '信用卡还款', 'REPAY', ['还信用卡'], []],
    ['n4', '水电费缴纳', 'PAY', ['交水电费'], []],
    ['n5', '手机号充值', 'PAY', ['充话费'], []],
  ];
  const nodes = [{ id: 'r', type: 'ROOT', name: '根' }, { id: 'p1', type: 'INTENT', name: '账户业务' }, { id: 'p2', type: 'INTENT', name: '支付业务' }];
  const edges = [{ source: 'r', target: 'p1', type: 'has_child' }, { source: 'r', target: 'p2', type: 'has_child' }];
  for (const [id, name, intentType, aliases, scopeOut] of leaves) {
    nodes.push({ id, type: 'LEAF', name, props: { title: name, scope_in: [], scope_out: scopeOut, scenes: [{ retrieval_profile: { aliases }, semantic_definition: { intentType } }] } });
    edges.push({ source: id <= 'n2' ? 'p1' : 'p2', target: id, type: 'has_child' });
  }
  return { nodes, edges };
}

function derived(includeCases = true) {
  const out = H.deriveDataset({ graph: mkGraph(), includeCases });
  assert.equal(out.ok, true, `fixture derivation must succeed: ${out.code || ''}`);
  return out.body;
}

/**
 * TWO different injection points, deliberately kept separate because conflating them was
 * a real bug in the first draft of this file:
 *   - `runEvolution({ scorer })` takes a CONSTRUCTED scorer: a function
 *     `({variant, voteIndex, mode}) => {rows}` (loop line 206).
 *   - `runEvolveStream(body, io, { createScorer })` takes a FACTORY:
 *     `createScorer({dataset, graph, embed, allowPaidModel, ...}) => scorer`.
 * Passing a factory straight to the loop makes `opts` be `{variant,...}`, so `opts.dataset`
 * is undefined and the run dies at baseline with 'baseline_invalid'. That failure is quiet:
 * it produced an 'error' + 'done'-less run whose digest still compared equal to the
 * no-observer run, so the observer-purity test passed VACUOUSLY on two error runs.
 * Every run below now asserts the run actually completed.
 *
 * Truth depends on matchThreshold (pass iff <= 40) so an engine run has something real to
 * search for. A scorer that always passes would score 100% at baseline, meet the goal at
 * gen 1, and leave the generation/candidate frames -- the reason this endpoint exists --
 * silently untested. The baseline reads 33.33%, mirroring probe210b.
 *
 * `mode` on a row is the REACHABILITY axis (none/engine/graph/both, case-scoring.js:1077),
 * not the case shape. Passing rows say 'none'; the engine-capped failures say 'engine'
 * because that is the channel a fix would have to come from. Writing the shape string
 * there instead would silently mark every failure unreachable.
 */
function makeFakeScorer(cases) {
  const buildRows = (variant) => {
    const th = Number(variant && variant.policy && variant.policy.matchThreshold != null
      ? variant.policy.matchThreshold : 55);
    return cases.map((c, i) => {
      // A third of the cases are engine-capped, a third always pass, a third never pass
      // (so no policy can reach 100% and a run must actually search rather than luck in).
      const cls = i % 3;
      const strict = cls === 1 ? true : cls === 2 ? false : th <= 40;
      return {
        caseId: c.caseId, shape: c.shape || 'single_intent', strict,
        resultType: strict ? 'correct' : 'clarify_ok_set',
        causeCode: strict ? null : 'action_cap',
        mode: strict ? 'none' : 'engine',
        actionSpace: strict ? [] : CS.CAUSE.action_cap.actions,
        expected: [c.gold && c.gold.intentId].filter(Boolean),
        query: c.query,
      };
    });
  };
  const scorer = ({ variant }) => ({ rows: buildRows(variant), stats: { cases: cases.length } });
  scorer.stats = () => ({ votes: 3, cases: cases.length, engine: 'injected-fake' });
  scorer.describe = () => ({ transport: 'injected-fake', dataset: { cases: cases.length } });
  return scorer;
}

/** The CONSTRUCTED scorer, for direct `runEvolution` calls. */
function fakeScorer() {
  return makeFakeScorer(derived().dataset.cases);
}

/** The FACTORY, for `runEvolveStream(..., { createScorer })`. */
function fakeScorerFactory(opts) {
  return makeFakeScorer(opts.dataset.cases);
}

/** Fail loudly rather than asserting properties of a run that never happened. */
function assertRan(run) {
  assert.equal(run.stopReason === 'baseline_invalid', false,
    `the fixture run must actually execute, got ${run.stopReason}: ${run.error || ''}`);
  assert.notEqual(run.status, 'error', `unexpected error run: ${run.error || ''}`);
}

/** Collecting SSE sink. */
function mkIO(opts = {}) {
  const io = {
    frames: [], written: '', ended: false, closed: !!opts.closed,
    write(s) { this.written += s; this.frames.push(s); if (opts.onFrame) opts.onFrame(s, this); },
    isClosed() { return this.closed; },
    end() { this.ended = true; },
  };
  return io;
}

/** Parse raw SSE text the way a "data: " reader does. */
function parseSSE(raw) {
  return raw.split('\n\n').filter((b) => b.includes('data: ')).map((block) => {
    const lines = block.split('\n');
    const ev = lines.find((l) => l.startsWith('event: '));
    const data = lines.find((l) => l.startsWith('data: '));
    return { event: ev ? ev.slice(7) : null, payload: data ? JSON.parse(data.slice(6)) : null };
  });
}

const baseBody = () => ({
  mode: 'engine', graph: mkGraph(), dataset: derived().dataset,
  policy: { strategy: 'rules', topK: 5, matchThreshold: 50, clarifyThreshold: 40, model: 'off' },
  goal: { metric: 'strict_pct', target: 99 },
  maxGenerations: 1, budget: { maxMetricCalls: 12 },
});

// ================================================================ 1. observer purity
test('the progress observer cannot change the run object (byte-identical with/without)', async () => {
  const opts = () => ({
    mode: 'joint', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
    stopOnAdoptable: false,
  });
  const plain = await L.runEvolution(opts());
  const events = [];
  const watched = await L.runEvolution({ ...opts(), onEvent: (e) => events.push(e) });

  // Guard against the vacuous pass: two error runs are trivially byte-identical, so this
  // property is only evidence if the runs really ran (see makeFakeScorer comment).
  assertRan(plain);
  assertRan(watched);
  assert.equal(plain.status, 'done');
  assert.ok(plain.rounds.some((r) => r.kind === 'generation'), 'generations were actually executed');
  assert.equal(ED.digest(plain), ED.digest(watched), 'an observer must not perturb the measurement');
  assert.equal(JSON.stringify(plain), JSON.stringify(watched));
  assert.ok(events.length > 0, 'the observer really did receive events');
});

test('an observer that throws cannot break the run', async () => {
  const run = await L.runEvolution({
    mode: 'engine', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', matchThreshold: 55 }, goal: { target: 99 },
    maxGenerations: 2, budget: { maxMetricCalls: 60 },
    onEvent: () => { throw new Error('a broken SSE consumer'); },
  });
  assert.equal(run.status, 'done');
  assert.ok(run.stopReason, 'the run reached a real stop reason despite the throwing observer');
});

test('event payloads carry no clock and no randomness', async () => {
  const events = [];
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
    stopOnAdoptable: false, onEvent: (e) => events.push(e),
  });
  assertRan(run);
  const suspicious = events.filter((e) => /"(ts|timestamp|time|at|elapsed|durationMs|random|uuid)":/i.test(JSON.stringify(e)));
  assert.deepEqual(suspicious, [], 'a timestamped event would make two identical runs produce different streams');
});

// ================================================================ 2. event key contract
test('every SSE event type carries the payload keys the frontend is promised', async () => {
  const REQUIRED = {
    accepted: ['runId', 'mode', 'stages', 'split', 'budget', 'costEstimate'],
    baseline: ['strictPct', 'goalProgress'],
    generation: ['gen', 'stage', 'channel', 'proposed', 'measuredAny'],
    candidate: ['gen', 'armKey', 'kind', 'verdict', 'strictPct', 'deltaVsBaseline', 'fixed', 'broken', 'votes', 'reason'],
    stage_switch: ['gen', 'trigger', 'from', 'to', 'detail'],
    unproposable: ['reason', 'caseCount', 'actions'],
    budget: ['calls', 'remaining'],
    done: ['run'],
    error: ['code', 'message'],
  };
  const events = [];
  const run = await L.runEvolution({
    mode: 'joint', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 },
    goal: { target: 99 }, maxGenerations: 4, budget: { maxMetricCalls: 200 },
    stopOnAdoptable: false, onEvent: (e) => events.push(e),
  });
  assertRan(run);
  // the error path needs a scorer that fails, so it gets its own run
  const failingScorer = () => { throw Object.assign(new Error('缺 embedding'), { code: 'NO_EMBEDDING' }); };
  await L.runEvolution({
    mode: 'engine', dataset: derived().dataset, scorer: failingScorer,
    policy: { strategy: 'rules' }, goal: { target: 99 }, budget: { maxMetricCalls: 20 },
    onEvent: (e) => events.push(e),
  });

  const missing = [];
  for (const e of events) {
    const need = REQUIRED[e.type];
    if (!need) { missing.push(`unknown event type: ${e.type}`); continue; }
    for (const k of need) if (!(k in e)) missing.push(`${e.type}: missing '${k}'`);
  }
  assert.deepEqual(missing, []);

  const produced = new Set(events.map((e) => e.type));
  for (const t of ['accepted', 'baseline', 'generation', 'candidate', 'budget', 'done']) {
    assert.ok(produced.has(t), `event type '${t}' was never produced -- its contract is untested`);
  }
});

test('generation start declares nulls rather than omitting promised keys', async () => {
  const events = [];
  const run = await L.runEvolution({
    mode: 'engine', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', matchThreshold: 55 }, goal: { target: 99 },
    maxGenerations: 1, budget: { maxMetricCalls: 60 }, onEvent: (e) => events.push(e),
  });
  assertRan(run);
  const start = events.find((e) => e.type === 'generation' && e.phase === 'start');
  assert.ok(start, 'a generation start event was emitted');
  // null, not undefined/absent: the UI must be able to tell "not known yet" from "zero".
  assert.equal(start.proposed, null);
  assert.equal(start.measuredAny, null);
  const selected = events.find((e) => e.type === 'generation' && e.phase === 'selected');
  assert.ok(selected, 'a generation selected event was emitted');
  assert.equal(typeof selected.proposed, 'number', 'the selected phase replaces the null with a real count');
});

test('no orphan generation event when the goal is already met at gen 1', async () => {
  const events = [];
  const ds = derived().dataset;
  const allPass = () => ({
    rows: ds.cases.map((c) => ({ caseId: c.caseId, shape: 'single_intent', strict: true, mode: 'none' })),
  });
  const run = await L.runEvolution({
    mode: 'engine', graph: mkGraph(), dataset: ds, scorer: allPass,
    policy: { strategy: 'rules' }, goal: { target: 50 }, maxGenerations: 3,
    budget: { maxMetricCalls: 60 }, onEvent: (e) => events.push(e),
  });
  assert.equal(run.stopReason, 'goal_reached');
  const starts = events.filter((e) => e.type === 'generation' && e.phase === 'start');
  const selecteds = events.filter((e) => e.type === 'generation' && e.phase === 'selected');
  // Every announced generation must be closed: an announced-but-never-run row is the
  // quiet cousin of fake progress.
  assert.equal(starts.length, selecteds.length, 'each generation start is matched by a selected');
});

test('done event carries the complete run and adoption is null', async () => {
  const events = [];
  const run = await L.runEvolution({
    mode: 'engine', graph: mkGraph(), dataset: derived().dataset, scorer: fakeScorer(),
    policy: { strategy: 'rules', matchThreshold: 55 }, goal: { target: 99 },
    maxGenerations: 2, budget: { maxMetricCalls: 60 }, onEvent: (e) => events.push(e),
  });
  assertRan(run);
  const done = events.find((e) => e.type === 'done');
  assert.ok(done, `a completed run must emit 'done' (stopReason was ${run.stopReason})`);
  assert.equal(ED.digest(done.run), ED.digest(run), 'done.run IS the run object, not a copy');
  assert.equal(done.run.adoption, null);
  assert.equal(done.adoption, null);
  assert.equal(done.stopExplain, L.explainStop(run.stopReason));
  assert.equal(done.stopExplain, L.summarizeRun(run).stopExplain, 'one wording source, two consumers');
});

test('STOP_EXPLAIN covers every STOP_REASON and explainStop never invents wording', () => {
  assert.equal(Object.keys(L.STOP_EXPLAIN).length, L.STOP_REASONS.length);
  for (const r of L.STOP_REASONS) assert.equal(typeof L.STOP_EXPLAIN[r], 'string');
  assert.ok(L.explainStop('goal_reached').length > 0);
  // An unknown reason is REPORTED, not mapped to some plausible-sounding text.
  assert.match(L.explainStop('totally_made_up'), /totally_made_up/);
  assert.match(L.explainStop(undefined), /未记录/);
});

// ================================================================ 3. capabilities
test('capabilities publishes the real op vocabulary, not a hardcoded copy', () => {
  const cap = H.capabilities();
  assert.deepEqual(cap.proposableGraphOps, ['a1', 'scope_out']);
  assert.ok(!cap.proposableGraphOps.includes('scopeOut'),
    'camelCase scopeOut matches no real proposal -- the design doc got this wrong');
  assert.deepEqual(cap.materializableGraphOps, ['a1', 'scope_in', 'scope_out']);
  // The published materializable set must equal what applyGraphProposal actually accepts.
  const g = mkGraph();
  const accepted = ['a1', 'scope_in', 'scope_out', 'a2', 'relabel', 'scopeOut'].filter((type) => P.applyGraphProposal(
    g, { type, target: 'n0', addAliases: ['x'], addExclusions: ['y'], addQualifiers: ['z'] },
  ).ok);
  assert.deepEqual(accepted, [...cap.materializableGraphOps], 'published ops == accepted ops');
});

test('capabilities domains are the constants themselves (no drift by copy)', () => {
  const cap = H.capabilities();
  assert.deepEqual(cap.knobs, CS.ENGINE_KNOBS);
  assert.deepEqual(cap.graphActions, CS.GRAPH_ACTIONS);
  assert.deepEqual(cap.modes, P.MODES);
  assert.deepEqual(cap.paidModels, [...P.PAID_MODELS]);
  assert.deepEqual(cap.stopReasons, [...L.STOP_REASONS]);
  assert.deepEqual(cap.stopExplain, L.STOP_EXPLAIN);
  assert.deepEqual(cap.stableStageStatuses, [...FP.STABLE_STAGE_STATUSES]);
  assert.deepEqual(cap.defaults.loop, L.DEFAULTS);
  assert.deepEqual(cap.defaults.votes, M.DEFAULTS);
  assert.deepEqual(cap.defaults.scorer, SC.DEFAULTS);
  assert.deepEqual(cap.defaults.dataset, ED.DEFAULT_LIMITS);
});

test('capabilities states the honest 2/8 coverage denominator', () => {
  const cap = H.capabilities();
  assert.equal(Object.keys(cap.graphActions).length, 8, 'the full annotated action space');
  assert.equal(cap.proposableGraphOps.length, 2, 'what the deterministic proposer can emit');
  // every proposable op must also be a real GRAPH_ACTIONS key, so "2 of 8" is comparing
  // like with like rather than two unrelated vocabularies
  const canonToAction = new Map(Object.entries(CS.GRAPH_ACTIONS).map(([k, v]) => [k, v]));
  for (const op of cap.proposableGraphOps) {
    const normalized = op === 'scope_out' ? 'scopeOut' : op;
    assert.ok(canonToAction.has(normalized) || canonToAction.has(op),
      `proposable op ${op} must appear in GRAPH_ACTIONS (as ${op} or ${normalized})`);
  }
});

test('capabilities exposes scorer identity only when a scorer is supplied', () => {
  assert.equal(H.capabilities().scorer, null);
  const cap = H.capabilities({ scorerDescribe: () => ({ transport: 'in-process', engineEntry: 'lib/x.js' }) });
  assert.deepEqual(cap.scorer, { transport: 'in-process', engineEntry: 'lib/x.js' });
});

// ================================================================ 4. deriveDataset
test('deriveDataset echoes the digest that binds questions to a graph version', () => {
  const out = H.deriveDataset({ graph: mkGraph() });
  assert.equal(out.ok, true);
  assert.match(out.body.digest, /^sha256:/);
  assert.ok(out.body.caseCount > 0);
  assert.equal(out.body.caseCount, out.body.summary.totalCases);
  // the digest is sha256(canonicalJson) of the dataset: re-deriving the same graph is stable
  assert.equal(out.body.digest, H.deriveDataset({ graph: mkGraph() }).body.digest);
});

test('deriveDataset omits the case payload unless explicitly asked', () => {
  const slim = H.deriveDataset({ graph: mkGraph() });
  const full = H.deriveDataset({ graph: mkGraph(), includeCases: true });
  assert.ok(!('dataset' in slim.body), 'the default response is not 163 cases of bandwidth');
  assert.ok(Array.isArray(full.body.dataset.cases) && full.body.dataset.cases.length === slim.body.caseCount);
  assert.equal(slim.body.digest, full.body.digest, 'same digest either way');
  // and the returned dataset feeds /evolve unmodified
  assert.equal(H.validateEvolveRequest({ mode: 'engine', graph: mkGraph(), dataset: full.body.dataset }).ok, true);
});

test('deriveDataset failures carry their own code and HTTP status', () => {
  const noGraph = H.deriveDataset({});
  assert.equal(noGraph.ok, false);
  assert.equal(noGraph.code, 'NO_GRAPH');
  assert.equal(noGraph.status, 400);
  const empty = H.deriveDataset({ graph: { nodes: [], edges: [] } });
  assert.equal(empty.code, 'EVAL_GRAPH_EMPTY', 'EvalDatasetError codes pass through, not a generic 500');
  assert.equal(empty.status, 400);
});

// ================================================================ 5. validation
test('validateEvolveRequest refuses before any work, with a stable code', () => {
  const g = mkGraph();
  const ds = derived().dataset;
  const cases = [
    [undefined, 'BAD_BODY'],
    [{}, 'BAD_MODE'],
    [{ mode: 'nope', graph: g }, 'BAD_MODE'],
    [{ mode: 'engine' }, 'NO_GRAPH'],
    [{ mode: 'graph', dataset: ds }, 'NO_GRAPH'],
    [{ mode: 'joint', dataset: ds }, 'NO_GRAPH'],
    [{ mode: 'engine', graph: { nodes: [], edges: [] }, dataset: ds }, 'EMPTY_GRAPH'],
    [{ mode: 'engine', graph: g }, 'NO_DATASET'],
    [{ mode: 'engine', graph: g, dataset: { cases: [] } }, 'NO_DATASET'],
    [{ mode: 'engine', graph: g, datasetRef: 'abc' }, 'DATASET_REF_UNSUPPORTED'],
    [{ mode: 'engine', graph: g, dataset: ds, allowPaidModel: 'yes' }, 'BAD_ALLOW_PAID_MODEL'],
  ];
  for (const [body, want] of cases) {
    const r = H.validateEvolveRequest(body);
    // JSON.stringify(undefined) is undefined, so the message itself must not assume a body.
    const shown = body === undefined ? '<undefined>' : JSON.stringify(body).slice(0, 60);
    assert.equal(r.ok, false, `${shown} should be refused`);
    assert.equal(r.code, want, `expected ${want} for ${shown}`);
    assert.equal(r.status, 400);
    assert.ok(typeof r.message === 'string' && r.message.length > 0, 'refusals must be actionable');
  }
  for (const mode of ['graph', 'engine', 'joint']) {
    assert.equal(H.validateEvolveRequest({ mode, graph: g, dataset: ds }).ok, true, `${mode} accepted`);
  }
  // the `document` alias works the way /trial accepts it
  assert.equal(H.validateEvolveRequest({ mode: 'engine', document: g, dataset: ds }).ok, true);
});

test('engine mode also requires a graph: the graph is what the engine searches', () => {
  // normalizeRunOptions only demands a graph for graph/joint, but engine mode still needs
  // a document to search -- refusing up front beats a mid-run NO_GRAPH after a vote.
  const r = H.validateEvolveRequest({ mode: 'engine', dataset: derived().dataset });
  assert.equal(r.code, 'NO_GRAPH');
});

// ================================================================ 6. SSE framing
test('formatSSE uses "data: " WITH a space and terminates with a blank line', () => {
  const frame = H.formatSSE({ type: 'baseline', strictPct: 42 });
  assert.equal(frame, 'event: baseline\ndata: {"type":"baseline","strictPct":42}\n\n');
  assert.ok(frame.startsWith('event: '), 'a native EventSource can subscribe by name');
  assert.ok(frame.includes('data: '), 'the audit-stream convention, not the app\'s "data:{');
  assert.ok(frame.endsWith('\n\n'), 'frames must be blank-line terminated');
  // both reader styles agree on the type
  const name = /^event: (\w+)/.exec(frame)[1];
  const type = JSON.parse(frame.split('data: ')[1].split('\n')[0]).type;
  assert.equal(name, type);
});

test('formatSSE falls back to "message" for a payload with no type', () => {
  assert.ok(H.formatSSE({}).startsWith('event: message\n'));
});

test('the stream opens with capabilities and closes with terminated', async () => {
  const io = mkIO();
  const res = await H.runEvolveStream(baseBody(), io, { createScorer: fakeScorerFactory, embed: async () => [] });
  assert.equal(res.ok, true);
  assert.equal(io.ended, true);
  const parsed = parseSSE(io.written);
  assert.ok(parsed.length >= 4);
  assert.equal(parsed[0].payload.type, 'capabilities', 'domains arrive before any measurement exists');
  assert.equal(parsed[0].payload.proposableGraphOps.length, 2);
  assert.equal(parsed[0].payload.scorer.transport, 'injected-fake', 'the live scorer identifies itself');
  const last = parsed[parsed.length - 1].payload;
  assert.equal(last.type, 'terminated');
  assert.equal(last.adoption, null);
  assert.equal(last.run.adoption, null, 'no frame may imply adoption happened');
  assert.ok(last.run.branches !== undefined && last.run.rounds !== undefined, 'the evidence packet is complete');
  assert.equal(typeof last.stopExplain, 'string');
  assert.equal(last.summary.headline.length > 0, true);
  assert.ok(last.scorerStats, 'cost is reported at the end, not only while running');
  assert.equal(res.runId, last.run.id);
});

test('accepted publishes a worst-case cost estimate before any budget is spent', async () => {
  const io = mkIO();
  await H.runEvolveStream(baseBody(), io, { createScorer: fakeScorerFactory, embed: async () => [] });
  const acc = parseSSE(io.written).find((p) => p.payload.type === 'accepted').payload;
  assert.equal(acc.allowPaidModel, false, 'paid stays off unless explicitly requested');
  assert.equal(acc.costEstimate.maxMetricCalls, 12);
  assert.equal(acc.costEstimate.votesPerStableMeasurement, M.DEFAULTS.stableVotes);
  assert.equal(acc.costEstimate.engineCallsUpperBound, 12 * acc.costEstimate.datasetCases,
    'upper bound = budget votes x cases, because one scorer call is one full dataset pass');
  assert.equal(acc.budget.calls, 0, 'nothing spent yet at accept time');
  assert.ok(acc.runId && acc.split.train >= 1 && acc.split.heldout >= 1);
});

// ================================================================ 7. refusal / lifecycle
test('a pre-flight refusal streams nothing and returns an HTTP status', async () => {
  const io = mkIO();
  const res = await H.runEvolveStream({ mode: 'engine', graph: mkGraph() }, io, { createScorer: fakeScorerFactory });
  assert.equal(res.ok, false);
  assert.equal(res.code, 'NO_DATASET');
  assert.equal(res.status, 400);
  assert.equal(io.frames.length, 0, 'no half-open stream: the caller can still send a real 4xx');
  assert.equal(io.ended, false);
});

test('a scorer that refuses at construction is a 400, not a broken stream', async () => {
  const io = mkIO();
  const throwing = () => { throw Object.assign(new Error('缺题'), { code: 'NO_DATASET' }); };
  const res = await H.runEvolveStream(baseBody(), io, { createScorer: throwing, embed: async () => [] });
  assert.equal(res.ok, false);
  assert.equal(res.code, 'NO_DATASET', 'the ScorerError code survives to the HTTP layer');
  assert.equal(res.status, 400);
});

test('a scorer that fails mid-run surfaces its code as an error event, not a hang', async () => {
  const io = mkIO();
  let calls = 0;
  const flaky = (opts) => {
    const rows = opts.dataset.cases.map((c) => ({ caseId: c.caseId, shape: 'single_intent', strict: true, mode: 'single_intent' }));
    return () => {
      calls += 1;
      if (calls > 1) throw Object.assign(new Error('语义召回需要 LOCAL_EMBED_TOKEN'), { code: 'NO_EMBEDDING' });
      return { rows };
    };
  };
  const res = await H.runEvolveStream(baseBody(), io, { createScorer: flaky, embed: async () => [] });
  assert.equal(res.ok, true, 'the stream itself completed: a failed run is still a served run');
  assert.equal(res.runStatus, 'error');
  const parsed = parseSSE(io.written);
  const errs = parsed.filter((p) => p.payload.type === 'error');
  assert.ok(errs.length >= 1, 'the failure was reported on the stream');
  assert.equal(errs[0].payload.code, 'NO_EMBEDDING', 'the actionable #209 message reaches the UI verbatim');
  const last = parsed[parsed.length - 1].payload;
  assert.equal(last.type, 'terminated');
  assert.equal(last.status, 'error');
});

test('a client disconnect stops the run cooperatively and writes no further frames', async () => {
  let scorerCalls = 0;
  const counting = (opts) => {
    const rows = opts.dataset.cases.map((c) => ({ caseId: c.caseId, shape: 'single_intent', strict: true, mode: 'single_intent' }));
    const s = () => { scorerCalls += 1; return { rows }; };
    s.stats = () => ({}); s.describe = () => ({});
    return s;
  };
  const io = mkIO({
    onFrame: (frame, self) => { if (frame.includes('"type":"baseline"')) self.closed = true; },
  });
  const body = { ...baseBody(), maxGenerations: 6, budget: { maxMetricCalls: 60 } };
  const res = await H.runEvolveStream(body, io, { createScorer: counting, embed: async () => [] });
  assert.equal(res.runStatus, 'stopped');
  assert.equal(res.stopReason, 'user_stop');
  assert.ok(scorerCalls <= 6, `a closed tab must stop spending budget (spent ${scorerCalls} of 60 allowed)`);
  assert.equal(io.ended, false, 'nothing is written to a closed connection');
});

test('allowPaidModel is read from the request and defaults to false', async () => {
  const seen = [];
  const spyScorer = (opts) => { seen.push(opts.allowPaidModel); return fakeScorerFactory(opts); };
  await H.runEvolveStream(baseBody(), mkIO(), { createScorer: spyScorer, embed: async () => [] });
  assert.equal(seen[0], false, 'the default is free-only');
  seen.length = 0;
  await H.runEvolveStream({ ...baseBody(), allowPaidModel: true }, mkIO(), { createScorer: spyScorer, embed: async () => [] });
  assert.equal(seen[0], true, 'an explicit request is honored (the scorer still gates per variant)');
});

test('the loop options are passed through rather than re-defaulted here', async () => {
  const captured = [];
  const spyLoop = async (opts) => {
    captured.push(opts);
    return L.runEvolution(opts);
  };
  const body = {
    ...baseBody(), mode: 'joint', maxGenerations: 3, noImproveRounds: 1,
    candidatesPerGeneration: 2, heldoutFraction: 0.25, parentPolicy: 'pareto_population',
    budget: { maxMetricCalls: 40 },
  };
  await H.runEvolveStream(body, mkIO(), { createScorer: fakeScorerFactory, runEvolution: spyLoop, embed: async () => [] });
  const o = captured[0];
  assert.equal(o.mode, 'joint');
  assert.equal(o.maxGenerations, 3);
  assert.equal(o.noImproveRounds, 1);
  assert.equal(o.candidatesPerGeneration, 2);
  assert.equal(o.heldoutFraction, 0.25);
  assert.equal(o.parentPolicy, 'pareto_population');
  assert.equal(o.budget.maxMetricCalls, 40);
  assert.equal(typeof o.shouldStop, 'function', 'disconnect is wired as the loop stop hook');
  assert.equal(typeof o.onEvent, 'function', 'progress is wired as the loop observer');
  assert.equal(o.allowPaidModel, false);
});

test('runId is content-addressed: same input same id, different policy/mode different id', async () => {
  // runId = evo-<sha256(mode, dataset.digest, caseCount, policyKey(basePolicy))[7:27]>.
  // No clock, no randomness -- which is why the two identical /evolve calls in probe210d
  // logged the SAME runId. That is a CONTRACT the frontend relies on (it keys a run by
  // runId) and a CONSTRAINT for P0-b: a Go-side registry keyed only by runId would collide
  // on two identical requests, so it needs a per-connection discriminator. Not #210's job,
  // but pinned here so the determinism is a tested property rather than a surprise.
  const idOf = async (body) => {
    const io = mkIO();
    const res = await H.runEvolveStream(body, io, { createScorer: fakeScorerFactory, embed: async () => [] });
    assert.equal(res.ok, true, `stream served: ${res.code || ''}`);
    const parsed = parseSSE(io.written);
    const accepted = parsed.find((p) => p.payload.type === 'accepted').payload;
    assert.equal(accepted.runId, res.runId, 'the accepted frame advertises the run id');
    assert.equal(parsed[parsed.length - 1].payload.run.id, res.runId, 'terminated.run.id agrees');
    return res.runId;
  };
  const a = await idOf(baseBody());
  assert.match(a, /^evo-[0-9a-f]{20}$/, 'runId shape is evo-<20 hex>');
  assert.equal(a, await idOf(baseBody()), 'identical requests are deterministically identical');
  assert.notEqual(a, await idOf({ ...baseBody(), policy: { ...baseBody().policy, matchThreshold: 70 } }),
    'a different base policy is a different search, hence a different run');
  assert.notEqual(a, await idOf({ ...baseBody(), mode: 'joint' }),
    'a different mode is a different search, hence a different run');
});

test('the exported surface is exactly what server.js consumes', () => {
  assert.deepEqual(Object.keys(H).sort(), ['capabilities', 'deriveDataset', 'formatSSE', 'runEvolveStream', 'validateEvolveRequest']);
  for (const fn of Object.values(H)) assert.equal(typeof fn, 'function');
  // the loop's new exports, since capabilities and the terminal frame depend on them
  assert.equal(typeof L.explainStop, 'function');
  assert.equal(typeof L.STOP_EXPLAIN, 'object');
});
