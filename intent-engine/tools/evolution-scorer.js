'use strict';
/**
 * The production scorer for the evolution loop (#209).
 *
 * WHY THIS EXISTS
 * evolution-loop.js performs no I/O by construction: it requires an injected `scorer`
 * and refuses to run without one (normalizeRunOptions -> "缺少 scorer 注入"). Until this
 * module that injection point had no real implementation, so the three-mode loop (#205:
 * 4139 lines, all tests green) could only ever be driven by hand-written fake scorers.
 * This is the missing half. One scorer call == one vote == one full pass over the
 * dataset against the real engine, scored by the real #202 classifier and
 * admissibility-gated by the real #203 check.
 *
 * ★ WHY IN-PROCESS require() AND NOT "POST /trial TO THE CONTAINER"
 * HTTP is the obvious wiring -- intent-engine already serves /trial and accepts an
 * inlined {graph, policy}, which is exactly what a variant is. It is also wrong here,
 * and measurably so. Two facts, both verified on the running host, not inferred:
 *
 *   1. The container image (weknora-intent-engine:profile1) carries a STALE engine:
 *      md5 of /app/lib/intent-draft-trial.js inside the container equals md5 of
 *      intent-engine/lib/intent-draft-trial.js.bak-tiebreak in the repo, i.e. the image
 *      predates the tie-break fix (ef97ec7). The container also has no tools/ directory
 *      and zero volume mounts, so the algorithm layer has never been in the image.
 *   2. engineRevision() hashes DEPENDENCIES -- the four lib/ files resolved from
 *      path.join(__dirname, '..'), i.e. the REPO tree, never the container.
 *
 * An HTTP scorer would therefore stamp every measurement with a fingerprint describing
 * repo code while the container executed different code. That is exactly the silent
 * comparability error #203 exists to prevent, and it would be invisible: the run would
 * look healthy and its numbers would be unattributable to any engine. In-process
 * require() makes the fingerprint's scope and the executed code the same files BY
 * CONSTRUCTION -- there is no window in which they can diverge.
 *
 * It is also faster. Measured on 223-graph (94 nodes / 77 leaves, 163 derived cases),
 * rules strategy: 6 ms/case in-process vs 15 ms/case over HTTP, so a 3-vote baseline is
 * ~3.1 s vs ~7.5 s. The gap widens with votes because HTTP re-serializes the whole
 * graph per case (74 KB x 163 x 3) while in-process bridges the doc once per variant.
 *
 * DETERMINISM
 * rules strategy is byte-identical across repeated runs of the same input -- measured:
 * 3 runs of one case produced the same sha256 over {segments, stages, policy}. That is
 * what makes majority-voting meaningful instead of decorative. hybrid is NOT
 * deterministic (a cloud adjudicator with temperature), which is the reason #204 votes.
 *
 * WHAT THIS MODULE REFUSES TO DO (fail-closed; all four are deliberate)
 *   - It never starts a paid run. A variant whose policy.model is in PAID_MODELS throws
 *     unless the caller passed allowPaidModel:true -- the same constraint
 *     evolution-proposers.js places on proposals, re-asserted at the execution boundary
 *     so a hand-built variant cannot slip past it. It does NOT silently rewrite model to
 *     'off': a silent downgrade would make the measured arm differ from the armKey that
 *     identifies it, which is a fingerprint lie of the same class as #205's GRAPH_OP bug.
 *   - It never runs a semantic path without an embedding capability. A missing
 *     LOCAL_EMBED_TOKEN does not fail loudly by itself: it surfaces as
 *     stages.semantic='degraded: ...', which voids every ballot, and the run then
 *     reports the useless "no ballots found". Refusing up front names the variable.
 *   - It never reports a vote in which every ballot was voided. That is a wiring fault
 *     (endpoint unreachable, token rejected), not a measurement, and it is turned into
 *     an actionable refusal naming the stage that died -- same discipline as the
 *     read-only CI guards, which return EMPTY rather than 0 when they cannot observe.
 *   - It never drops a case. If the engine throws on one case the whole vote throws: a
 *     partial row set would be rejected by the loop's checkRows anyway, with a message
 *     blaming the loop instead of naming the real failure.
 */

const { runDraftIntentTrial } = require('../lib/intent-draft-trial.js');
const { toIntentDocument } = require('../lib/v41-bridge.js');
const { resolveGraphProfile } = require('../lib/graph-profile.js');
const { localEmbedTexts } = require('../lib/local-embed.js');
const CS = require('./case-scoring.js');
const FP = require('./engine-fingerprint.js');
const ED = require('./eval-dataset.js');
const P = require('./evolution-proposers.js');

const DEFAULTS = Object.freeze({
  concurrency: 4,   // rules is ~6 ms/case; 4 keeps a 163-case vote near 1 s without
                    // hammering the embedding service when strategy needs semantic
  allowPaidModel: false,
  maxQueryChars: 500,   // mirrors the engine's own query truncation
});

/** Thrown for every refusal, so a caller can distinguish "bad wiring" from "bad score". */
class ScorerError extends Error {
  constructor(code, message) {
    super(message);
    this.name = 'ScorerError';
    this.code = code;
  }
}

/**
 * The policy the ENGINE will actually run, including its defaults -- not the object the
 * variant handed us. Mirrors policyOptions() in lib/intent-draft-trial.js:277-287:
 *
 *   strategy: legal value, else DEFAULT_POLICY.strategy = 'hybrid'
 *   model:    legal value, else DEFAULT_POLICY.model    = 'auto'
 *
 * WHY THIS IS NOT COSMETIC. Both fallbacks land on the EXPENSIVE path: omitting model
 * means 'auto' (the cloud adjudicator) and omitting strategy means 'hybrid' (semantic +
 * adjudicator). A guard that inspects the raw variant instead of the effective policy
 * therefore fails in the dangerous direction -- `{strategy:'hybrid'}` with no model field
 * looks free to a `policy.model === 'auto'` check and then bills a real adjudicator call
 * per case per vote. Every guard below reads effectivePolicy() for exactly that reason.
 * This is the same class of bug as #205's GRAPH_OP mismatch: matching on the literal you
 * expect rather than the value the other side actually uses.
 */
const ENGINE_LEGAL = Object.freeze({
  strategy: ['rules', 'semantic', 'hybrid'],
  model: ['off', 'auto', 'deepseek-v4-flash', 'qwen-plus'],
});
const ENGINE_DEFAULT = Object.freeze({ strategy: 'hybrid', model: 'auto' });

function effectivePolicy(policy) {
  const p = policy && typeof policy === 'object' ? policy : {};
  return {
    ...p,
    strategy: ENGINE_LEGAL.strategy.includes(p.strategy) ? p.strategy : ENGINE_DEFAULT.strategy,
    model: ENGINE_LEGAL.model.includes(p.model) ? p.model : ENGINE_DEFAULT.model,
  };
}

/**
 * Does this policy enter the semantic branch? Mirrors the guard in
 * lib/intent-draft-trial.js:932 -- `if (policy.strategy !== 'rules')`. Read from the
 * source rather than guessed, because getting it wrong in the permissive direction
 * means a semantic variant runs with no embedding service and every ballot is voided.
 */
function needsEmbedding(policy) {
  return effectivePolicy(policy).strategy !== 'rules';
}

/**
 * Would this policy actually BILL the cloud adjudicator?
 *
 * Two conditions must hold together, and conflating them is a bug in both directions:
 *
 *   - The engine only enters the adjudicator branch when
 *     `strategy === 'hybrid' && model !== 'off' && shortlist non-empty`
 *     (lib/intent-draft-trial.js:1034). Under rules/semantic the model stage stays
 *     'skipped' no matter what model says, so model:'auto' there is INERT -- refusing it
 *     would block the free baseline, which is exactly what a paywall-shaped guard does.
 *   - model must name a paid route. PAID_MODELS comes from evolution-proposers.js so the
 *     execution gate and the proposal gate share ONE list and cannot drift.
 *
 * Because model defaults to 'auto' when absent (ENGINE_DEFAULT above), an omitted field
 * is paid under hybrid and free under rules -- which is why this reads effectivePolicy()
 * and the engine's own branch condition rather than the raw variant.
 *
 * One predicate, not two: a separate "did it REQUEST the adjudicator" helper would be
 * dead weight here, since after effectivePolicy() every legal non-'off' model is already
 * in PAID_MODELS, so the request check and the billing check are the same boolean.
 */
function wouldBillAdjudicator(policy) {
  const eff = effectivePolicy(policy);
  return eff.strategy === 'hybrid' && eff.model !== 'off' && P.PAID_MODELS.includes(eff.model);
}

/** Order-preserving concurrent map. Order matters: rows must follow dataset order. */
async function mapLimit(items, limit, fn) {
  const out = new Array(items.length);
  let next = 0;
  const workers = [];
  const n = Math.max(1, Math.min(items.length, limit));
  for (let w = 0; w < n; w++) {
    workers.push((async () => {
      for (;;) {
        const i = next;
        next += 1;
        if (i >= items.length) return;
        out[i] = await fn(items[i], i);
      }
    })());
  }
  await Promise.all(workers);
  return out;
}

/**
 * Build the injected scorer.
 *
 * @param {object} opts
 * @param {object} opts.dataset      #201 derived evalset; its cases are the gold rows.
 * @param {object} [opts.graph]      baseline graph, used when a variant carries none
 *                                   (engine mode searches policy only, so its variants
 *                                   legitimately have variant.graph === baseGraph or null).
 * @param {string|null} [opts.graphProfile]  passed to resolveGraphProfile.
 * @param {boolean} [opts.allowPaidModel]    required to run any PAID_MODELS variant.
 * @param {number} [opts.concurrency]        1..16 cases in flight per vote.
 * @param {Function} [opts.embed]     texts -> vectors. Defaults to lib/local-embed.
 * @param {Function} [opts.runTrial]  (doc, query, policy, deps) -> result. Defaults to
 *                                    the real engine; injectable so every guard below is
 *                                    testable offline and deterministically.
 * @returns {Function} scorer({variant, voteIndex, mode}) -> {rows, stats}
 *          with .stats() and .describe() attached for callers that need cost reporting.
 */
function createScorer(opts = {}) {
  const dataset = opts.dataset;
  if (!dataset || !Array.isArray(dataset.cases) || !dataset.cases.length) {
    throw new ScorerError('NO_DATASET', '缺少非空 dataset.cases（#201 派生题库）——scorer 无法凭空造题');
  }
  const cases = dataset.cases;
  const baseGraph = opts.graph && Array.isArray(opts.graph.nodes) && Array.isArray(opts.graph.edges)
    ? opts.graph : null;
  const profile = resolveGraphProfile(opts.graphProfile === undefined ? null : opts.graphProfile);
  const embed = typeof opts.embed === 'function' ? opts.embed : null;
  const runTrial = typeof opts.runTrial === 'function' ? opts.runTrial : runDraftIntentTrial;
  const allowPaidModel = opts.allowPaidModel === true;
  const concurrency = Math.max(1, Math.min(16, Math.floor(Number(opts.concurrency) || DEFAULTS.concurrency)));

  // Bridged doc per distinct graph, keyed by content digest: a variant graph is
  // bridged once and reused across its 3 votes, and two variants that converge on the
  // same graph (a1 adding an alias that already exists) share the work.
  const docCache = new Map();
  const totals = {
    votes: 0, cases: 0, ms: 0, voidedBallots: 0, ballots: 0,
    engineErrors: 0, refusals: 0, paidVotes: 0,
  };

  function bridgedDoc(graph) {
    const key = ED.digest(graph);
    let doc = docCache.get(key);
    if (!doc) {
      doc = toIntentDocument(graph);
      if (!doc.nodes.length) {
        throw new ScorerError('EMPTY_INTENT_DOC',
          'V4.1 bridge 产出了 0 个 INTENT 节点（图谱里没有 LEAF？）——测量它只会得到 0% 的假读数');
      }
      docCache.set(key, doc);
    }
    return doc;
  }

  function refuse(code, message) {
    totals.refusals += 1;
    throw new ScorerError(code, message);
  }

  /** Everything that must be true BEFORE spending a vote, checked before spending it. */
  function assertRunnable(policy) {
    const eff = effectivePolicy(policy);
    if (wouldBillAdjudicator(policy) && !allowPaidModel) {
      const missing = policy.model == null ? '（未传 model 字段，引擎默认 auto）' : `=${policy.model}`;
      return refuse('PAID_MODEL',
        `policy.model${missing} 且 strategy=${eff.strategy} 会真正调用付费裁决通道`
        + `（PAID_MODELS=${P.PAID_MODELS.join('/')}）。`
        + '进化循环不得自行启用：要么显式传 allowPaidModel:true，要么把 model 设为 off。'
        + `生效后的策略是 ${JSON.stringify({ strategy: eff.strategy, model: eff.model })}。`
        + '（rules/semantic 策略下 model 不执行，不会计费，故不受此限。）');
    }
    if (needsEmbedding(eff) && !embed && !process.env.LOCAL_EMBED_TOKEN) {
      return refuse('NO_EMBEDDING',
        `strategy=${eff.strategy} 需要语义召回，但 LOCAL_EMBED_TOKEN 未设置且未注入 embed。`
        + '直接跑会得到 stages.semantic=degraded -> 每一票作废 -> majorityVote 只报「no ballots」'
        + '（看不出是缺 token）。要么注入 token，要么改用 strategy:rules（纯字面路径，无需向量服务）。');
    }
    return null;
  }

  /**
   * A vote whose ballots were ALL voided measured nothing. Letting it through hands the
   * loop a "no ballots" refusal that names the loop instead of the dead dependency, so
   * the actual cause (which stage, what status) is reported here where it is known.
   */
  function assertVoteUsable(rows, voteLabel) {
    const voided = rows.filter((r) => r.admissible === false);
    if (voided.length && voided.length === rows.length) {
      const byStage = {};
      for (const r of voided) byStage[r.voidStage || 'unknown'] = (byStage[r.voidStage || 'unknown'] || 0) + 1;
      return refuse('ALL_BALLOTS_VOID',
        `${voteLabel}：全部 ${rows.length} 题的票都因阶段降级被作废，按阶段统计 ${JSON.stringify(byStage)}。`
        + '这不是测量结果，是依赖故障（向量服务不可达/401、裁决模型超时）。'
        + 'stages 为 skipped 的通道不算降级——那是策略没启用它，见 STABLE_STAGE_STATUSES。');
    }
    return null;
  }

  async function scorer(call = {}) {
    const variant = call.variant || {};
    const policy = variant.policy && typeof variant.policy === 'object' ? variant.policy : null;
    if (!policy) {
      return refuse('NO_POLICY', 'variant.policy 缺失：engine 通道的搜索对象就是 policy，没有它无法测量');
    }
    const graph = variant.graph && Array.isArray(variant.graph.nodes) && Array.isArray(variant.graph.edges)
      ? variant.graph : baseGraph;
    if (!graph) {
      return refuse('NO_GRAPH',
        'variant.graph 与 createScorer({graph}) 都缺失：引擎需要图谱才能召回，engine 模式也必须给基线图');
    }
    assertRunnable(policy);

    const doc = bridgedDoc(graph);
    const eff = effectivePolicy(policy);
    const deps = { graphProfile: profile };
    // Only wire embed when the strategy can reach it: injecting it unconditionally would
    // hide a missing token on the rules path, where it is genuinely unused.
    if (needsEmbedding(eff)) deps.embed = embed || localEmbedTexts;

    const label = `variant「${variant.label || call.mode || 'unlabelled'}」第 ${Number(call.voteIndex) || 0} 票`;
    const t0 = Date.now();
    const rows = await mapLimit(cases, concurrency, async (c) => {
      const query = String(c.query == null ? '' : c.query).slice(0, DEFAULTS.maxQueryChars);
      let resp;
      try {
        // Pass the EFFECTIVE policy, not the raw one. The engine would normalize it
        // identically, but making the defaults explicit here is what keeps the guard
        // above, the stats below, and the executed call talking about the same object.
        resp = await runTrial(doc, query, eff, deps);
      } catch (e) {
        totals.engineErrors += 1;
        throw new ScorerError('ENGINE_ERROR',
          `引擎在题 ${c.caseId} 上抛错：${String((e && e.message) || e)}。`
          + '整票作废而不是跳过该题——少一行的票会被 checkRows 拒绝，而那条报错会指向循环而非真因。');
      }
      const row = CS.scoreCase(c, resp);
      // The per-ballot admissibility flag measurement.js consumes. Setting it is what
      // makes a degraded channel void ONE (case,vote) unit instead of the measurement.
      const verdict = FP.voteAdmissible(resp);
      row.admissible = verdict.admissible;
      if (!verdict.admissible) row.voidStage = (verdict.degraded[0] || {}).stage || 'unknown';
      return row;
    });

    assertVoteUsable(rows, label);

    const ms = Date.now() - t0;
    totals.votes += 1;
    totals.cases += rows.length;
    totals.ms += ms;
    totals.ballots += rows.length;
    totals.voidedBallots += rows.filter((r) => r.admissible === false).length;
    if (wouldBillAdjudicator(eff)) totals.paidVotes += 1;

    return {
      rows,
      stats: {
        label, voteIndex: Number(call.voteIndex) || 0, mode: call.mode || null,
        cases: rows.length, ms,
        admissible: rows.filter((r) => r.admissible !== false).length,
        voided: rows.filter((r) => r.admissible === false).length,
        strict: rows.filter((r) => r.strict).length,
        bridgedIntents: doc.nodes.length,
        // Effective, not requested: this is the policy that actually ran.
        policy: { strategy: eff.strategy, model: eff.model },
      },
    };
  }

  /** Cumulative cost, for /evolve endpoints and for the post-run evidence packet. */
  scorer.stats = () => ({
    ...totals,
    datasetCases: cases.length,
    datasetDigest: dataset.digest || null,
    concurrency,
    allowPaidModel,
    bridgedDocsCached: docCache.size,
    engine: 'in-process:' + require.resolve('../lib/intent-draft-trial.js'),
  });

  /** What this scorer can and cannot measure -- for /evolve/capabilities, not hardcoded UI. */
  scorer.describe = () => ({
    transport: 'in-process',
    engineEntry: 'lib/intent-draft-trial.js',
    dataset: { cases: cases.length, digest: dataset.digest || null, counts: dataset.counts || null },
    strategies: ['rules', 'semantic', 'hybrid'],
    freeStrategies: ['rules'],
    paidModels: [...P.PAID_MODELS],
    allowPaidModel,
    embedding: {
      injected: !!embed,
      tokenPresent: !!process.env.LOCAL_EMBED_TOKEN,
      host: process.env.LOCAL_EMBED_HOST || '172.20.0.1',
      port: process.env.LOCAL_EMBED_PORT || '61462',
      model: process.env.LOCAL_EMBED_MODEL || 'BAAI/bge-small-zh-v1.5',
    },
    stableStageStatuses: [...FP.STABLE_STAGE_STATUSES],
    concurrency,
  });

  return scorer;
}

module.exports = {
  DEFAULTS, ScorerError, createScorer, mapLimit,
  ENGINE_LEGAL, ENGINE_DEFAULT, effectivePolicy,
  needsEmbedding, wouldBillAdjudicator,
};
