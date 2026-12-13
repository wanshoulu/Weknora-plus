'use strict';
/**
 * #210: the three /evolve HTTP handlers, kept OUT of server.js so they are testable
 * without binding a port (server.js owns sockets; this module owns contracts).
 *
 *   GET  /evolve/capabilities  -> the search-space domains. Pure, no I/O, no state.
 *   POST /evolve/dataset       -> derive the #201 eval dataset from a graph. Pure.
 *   POST /evolve               -> run #205's loop over #209's real scorer, streaming
 *                                 progress as SSE (frame prefix "data: " WITH a space,
 *                                 matching audit-stream; the app's own SSE is "data:{"
 *                                 without one -- two conventions that must not be mixed).
 *
 * WHAT THIS MODULE DELIBERATELY DOES NOT DO
 *   - No filesystem writes. The container has ZERO volume mounts, so a run record
 *     written here would vanish on redeploy while looking durable. Run persistence is
 *     P0-b's job (Go + in-memory table, then Postgres in P1). This module is
 *     request-scoped: the SSE connection IS the run lifetime.
 *   - No adoption. run.adoption stays null because the loop guarantees it; nothing here
 *     may set it. The strongest verdict reachable is `statistically_adoptable`.
 *   - No clock, no randomness. Event payloads carry only counters and ids the run
 *     already has, so streaming cannot perturb determinism (proved by probe210a: the
 *     run digest is identical with and without an observer).
 *   - No paid model. allowPaidModel defaults false and is only ever read from the
 *     request body; the #209 scorer refuses a paid variant before spending a vote.
 */
const L = require('./evolution-loop.js');
const P = require('./evolution-proposers.js');
const CS = require('./case-scoring.js');
const ED = require('./eval-dataset.js');
const SC = require('./evolution-scorer.js');
const FP = require('./engine-fingerprint.js');
const M = require('./measurement.js');

/** Everything the frontend is forbidden to hardcode, read off the real constants. */
function capabilities(deps = {}) {
  const scorerDescribe = typeof deps.scorerDescribe === 'function' ? deps.scorerDescribe() : null;
  return {
    // The six engine knobs and their legal domains, verbatim from case-scoring.js.
    knobs: CS.ENGINE_KNOBS,
    // The FULL annotated graph action space (8 ops) -- the denominator of "2/8".
    graphActions: CS.GRAPH_ACTIONS,
    // What the DETERMINISTIC proposer can emit without inventing language material.
    // Named constants, not a literal list here: the doc once said 'scopeOut' while the
    // proposer emits 'scope_out', which would have rendered a coverage chip that never
    // matches a real proposal (the #205 casing-drift bug, on the API boundary).
    proposableGraphOps: [...P.PROPOSABLE_GRAPH_OPS],
    // What applyGraphProposal can WRITE -- superset of proposable (scope_in is writable
    // via an injected proposeFn but never invented by the default proposer).
    materializableGraphOps: [...P.MATERIALIZABLE_GRAPH_OPS],
    modes: P.MODES,
    defaults: {
      loop: L.DEFAULTS,
      votes: M.DEFAULTS,
      scorer: SC.DEFAULTS,
      dataset: ED.DEFAULT_LIMITS,
    },
    paidModels: [...P.PAID_MODELS],
    stopReasons: [...L.STOP_REASONS],
    // Single source of truth for stop-reason wording: the UI renders these strings
    // instead of keeping its own Chinese table (two copies of one wording drift).
    stopExplain: L.STOP_EXPLAIN,
    datasetId: ED.DATASET_ID,
    // Which stage statuses are configuration/env facts rather than measurement noise,
    // so the UI can explain why a ballot was kept instead of voided (#209).
    stableStageStatuses: [...FP.STABLE_STAGE_STATUSES],
    scorer: scorerDescribe,
  };
}

/**
 * Scorer metadata is a CONVENIENCE, not part of the contract: the loop only requires
 * `scorer` to be a function, and `.describe`/`.stats` are extras the real createScorer
 * attaches. An injected scorer without them must degrade to `null` metadata, never take
 * the stream down before its first frame -- the same guard `scorerStats` already had on
 * the terminal frame, applied here too (it was missing, which is how a test-only scorer
 * crashed a production code path). describe()/stats() may also throw; a broken identity
 * report is not a reason to lose the run.
 */
function safeScorerMeta(scorer, method) {
  if (!scorer || typeof scorer[method] !== 'function') return null;
  try {
    const out = scorer[method]();
    return out && typeof out === 'object' ? out : null;
  } catch {
    return null;
  }
}

/**
 * One SSE frame. `event:` lets a native EventSource subscribe by name, and the type is
 * ALSO inside the data payload so the project's hand-rolled "data: " reader (the
 * deepAudit precedent) keeps working without an event-name parser. Redundant by design.
 */
function formatSSE(payload) {
  const type = String((payload && payload.type) || 'message');
  return `event: ${type}\ndata: ${JSON.stringify(payload)}\n\n`;
}

/**
 * Pre-flight validation for POST /evolve. Returns {ok:false, code, message, status}
 * for anything that can be decided WITHOUT running, so those become real HTTP 4xx
 * responses (Go can surface them) rather than an SSE stream that opens and then dies.
 * Anything discovered later rides the `error` event.
 */
function validateEvolveRequest(body) {
  const b = body && typeof body === 'object' ? body : null;
  if (!b) return { ok: false, code: 'BAD_BODY', status: 400, message: '请求体必须是 JSON 对象' };
  if (!P.MODES[b.mode]) {
    return {
      ok: false, code: 'BAD_MODE', status: 400,
      message: `未知进化模式 ${b.mode || '(缺失)'}（合法：${Object.keys(P.MODES).join('/')}）`,
    };
  }
  // The graph is required for ALL modes, not just graph/joint: engine mode only searches
  // policy, but the engine still needs a graph document to search over. normalizeRunOptions
  // would let an engine run through without one and the scorer would then refuse with
  // NO_GRAPH mid-run -- better to say so up front.
  const graph = b.graph || b.document;
  if (!graph || !Array.isArray(graph.nodes) || !Array.isArray(graph.edges)) {
    return { ok: false, code: 'NO_GRAPH', status: 400, message: 'graph:{nodes[],edges[]} 必填（engine 模式也需要，图谱是引擎检索的对象）' };
  }
  if (!graph.nodes.length) {
    return { ok: false, code: 'EMPTY_GRAPH', status: 400, message: 'graph.nodes 为空：无叶子可评测，无法派生题库也无法测量' };
  }
  // datasetRef (a server-side handle for a previously derived dataset) is NOT implemented
  // in P0: this sidecar has no volume, so a ref would name something that does not
  // survive a restart. Refusing it loudly beats silently deriving a different dataset
  // than the digest the caller thinks it referenced.
  if (b.datasetRef != null && !b.dataset) {
    return {
      ok: false, code: 'DATASET_REF_UNSUPPORTED', status: 400,
      message: 'P0 不支持 datasetRef（intent-engine 容器零 volume 挂载，无处持久化已派生题库）。'
        + '请先 POST /evolve/dataset 派生，再把 dataset 内联传进 /evolve。',
    };
  }
  let dataset = b.dataset;
  if (!dataset || !Array.isArray(dataset.cases) || !dataset.cases.length) {
    return {
      ok: false, code: 'NO_DATASET', status: 400,
      message: '缺少非空 dataset.cases。请先 POST /evolve/dataset 从同一图谱派生题库（digest 必须与图谱版本绑定）。',
    };
  }
  if (b.allowPaidModel !== undefined && typeof b.allowPaidModel !== 'boolean') {
    return { ok: false, code: 'BAD_ALLOW_PAID_MODEL', status: 400, message: 'allowPaidModel 必须是 boolean' };
  }
  return { ok: true, graph, dataset };
}

/**
 * POST /evolve/dataset: wrap deriveEvalDataset and ECHO THE DIGEST.
 *
 * The digest is sha256(canonicalJson(dataset-without-digest)) and is what ties "this
 * question set" to "this graph version" -- the fingerprint era axis depends on it, so a
 * caller that loses it loses comparability. includeCases defaults FALSE: 163 cases is
 * payload the UI does not render, and the caller that wants to feed /evolve can ask for
 * it explicitly.
 */
function deriveDataset(body) {
  const b = body && typeof body === 'object' ? body : {};
  const graph = b.graph || b.document;
  if (!graph || !Array.isArray(graph.nodes) || !Array.isArray(graph.edges)) {
    return { ok: false, status: 400, code: 'NO_GRAPH', message: 'graph:{nodes[],edges[]} required' };
  }
  let derived;
  try {
    derived = ED.deriveEvalDataset(graph, {
      graphProfile: b.graphProfile,
      limits: b.limits,
      topK: b.topK,
      datasetId: b.datasetId,
      version: b.version,
    });
  } catch (e) {
    // EvalDatasetError carries its own code + HTTP status; anything else is a 500.
    const code = (e && e.code) || 'DATASET_DERIVE_ERROR';
    const status = Number((e && e.status) || 500);
    return { ok: false, status, code, message: String((e && e.message) || e) };
  }
  const dataset = derived.dataset;
  // includeCases defaults FALSE. Without it the response is the digest + counts +
  // summary -- enough for the UI's "题库已派生：163 题（single 94 / multi 46 /
  // ambiguous 23）" line. With it the COMPLETE dataset object comes back so the caller
  // can POST it straight into /evolve; that is the only way to get the cases, since
  // this sidecar has no volume to store them against a ref.
  const bodyOut = {
    digest: dataset.digest,
    caseCount: dataset.cases.length,
    // byCategory/bySubcategory rather than the doc's byShape/byFamily: those two names do
    // not exist in the derived dataset (its axes are category + subcategory), and
    // inventing a rename layer would be a second vocabulary for one fact.
    byCategory: dataset.counts,
    bySubcategory: dataset.subcounts,
    skipped: dataset.skipped,
    preflightSkipped: dataset.preflightSkipped,
    graph: dataset.graph,
    summary: ED.summarize(dataset),
  };
  if (b.includeCases === true) bodyOut.dataset = dataset;
  return { ok: true, status: 200, body: bodyOut };
}

/**
 * POST /evolve: build the real scorer, attach an observer, run the loop, stream.
 *
 * @param {object}   body          parsed request body
 * @param {object}   io            { write(str), isClosed() } -- injected so this stays
 *                                 testable without a socket
 * @param {object}   [deps]        { scorer, runEvolution } injection points for tests
 * @returns {Promise<{ok:boolean, status:number, code?:string, message?:string}>}
 *          `ok:false` means NOTHING was streamed yet and the caller should send a real
 *          HTTP error; `ok:true` means the SSE response was written and ended.
 */
async function runEvolveStream(body, io, deps = {}) {
  const v = validateEvolveRequest(body);
  if (!v.ok) return { ok: false, status: v.status, code: v.code, message: v.message };

  const { graph, dataset } = v;
  const allowPaidModel = body.allowPaidModel === true;
  const runEvolution = typeof deps.runEvolution === 'function' ? deps.runEvolution : L.runEvolution;
  const createScorer = typeof deps.createScorer === 'function' ? deps.createScorer : SC.createScorer;

  // Embedding is injected only when the graph profile actually needs it, and the scorer
  // refuses with NO_EMBEDDING (actionable message, #209) if it is missing -- so wiring it
  // unconditionally here is safe and keeps semantic/hybrid measurable. deps.embed is the
  // test injection point; production always takes the real local-bge adapter.
  const localEmbedTexts = typeof deps.embed === 'function'
    ? deps.embed
    : require('../lib/local-embed').localEmbedTexts;

  let scorer;
  try {
    scorer = createScorer({
      dataset, graph,
      embed: localEmbedTexts,
      graphProfile: body.graphProfile,
      allowPaidModel,
      concurrency: body.concurrency,
    });
  } catch (e) {
    // createScorer throws ScorerError for a bad dataset/graph before any vote is spent.
    return { ok: false, status: 400, code: (e && e.code) || 'SCORER_INIT', message: String((e && e.message) || e) };
  }

  io.write(formatSSE({
    type: 'capabilities',
    // Sent first so the UI can render domains (knob ranges, 2/8 coverage, stop wording)
    // before any measurement exists -- and so it never needs a second round trip.
    ...capabilities({ scorerDescribe: () => safeScorerMeta(scorer, 'describe') }),
  }));

  // Client disconnect -> cooperative stop. shouldStop is polled by the loop before every
  // vote, so a closed tab stops burning engine calls instead of running to completion
  // for nobody. The run still finishes cleanly with stopReason 'user_stop'.
  const run = await runEvolution({
    mode: body.mode,
    graph,
    dataset,
    scorer,
    policy: body.policy,
    goal: body.goal,
    fingerprint: body.fingerprint || null,
    allowPaidModel,
    maxGenerations: body.maxGenerations,
    noImproveRounds: body.noImproveRounds,
    candidatesPerGeneration: body.candidatesPerGeneration,
    heldoutFraction: body.heldoutFraction,
    budget: body.budget,
    parentPolicy: body.parentPolicy,
    confirmAdoptable: body.confirmAdoptable,
    stopOnGoal: body.stopOnGoal,
    stopOnAdoptable: body.stopOnAdoptable,
    env: body.env || {},
    shouldStop: () => io.isClosed(),
    onEvent: (e) => { if (!io.isClosed()) io.write(formatSSE(e)); },
  });

  // Terminal frame. Written even when the loop returned status:'error' so a consumer that
  // only reads the last frame (the documented NDJSON-compatible habit) still gets a
  // verdict instead of a truncated stream.
  if (!io.isClosed()) {
    io.write(formatSSE({
      type: 'terminated',
      status: run.status,
      stopReason: run.stopReason,
      stopExplain: L.explainStop(run.stopReason),
      adoption: run.adoption,            // always null; echoed so the UI cannot miss it
      scorerStats: safeScorerMeta(scorer, 'stats'),
      summary: L.summarizeRun(run),
      // The complete run object one more time at the very end: this is the P0 evidence
      // packet (branches, per-branch stored evidence, unproposable, coverage, fingerprint)
      // and it is the only thing the frontend needs in order to export or re-derive.
      run,
    }));
    io.end && io.end();
  }
  // ok:true means "the SSE response was written and ended" -- NOT that the run succeeded.
  // The run's own outcome is runStatus (done/stopped/error) and stopReason; a run can
  // legitimately end 'error' (baseline_invalid) and still be a correctly served stream.
  // Conflating HTTP success with run success is how a failed run gets reported as a win.
  return {
    ok: true, status: 200,
    runId: run.id, runStatus: run.status, stopReason: run.stopReason,
    adoption: run.adoption,
  };
}

module.exports = {
  capabilities, formatSSE, validateEvolveRequest, deriveDataset, runEvolveStream,
};
