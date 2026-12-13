'use strict';
/**
 * Deterministic candidate proposers for the three-mode evolution loop (#205 stage 2).
 *
 * WHY A DETERMINISTIC PROPOSER EXISTS AT ALL
 * Upstream generates graph proposals with an LLM (deps.callLLM) and engine proposals
 * with a parameter grid. Our safety constraints forbid the loop from starting paid
 * model runs on its own, and the engine action space is user-limited to the six knobs.
 * So the default proposers here are pure functions of the measurement evidence:
 *
 *   - engine channel: parse the authorized `engine:knob` actions out of each failure
 *     cluster's actionSpace (the #202 CAUSE table already declares them), then apply
 *     a DIRECTIONAL prior per cause -- extracted from the CAUSE table's own comments,
 *     e.g. action_cap says "matchThreshold 降到 <= clarifyThreshold 解封", so the
 *     prior moves matchThreshold down to the clarify floor. Grid fallback (+/- one
 *     step) covers knobs a cause authorizes without a documented direction.
 *   - graph channel: the only honest deterministic material is the FAILED QUERY ITSELF
 *     (real text from the derived eval set, never invented wording). a1 adds it to the
 *     expected leaf's aliases -- exactly the manual fix #197 did with 567 aliases.
 *     scope_out adds a negative-case query to the leaf that wrongly matched it.
 *     Actions needing invented language (a2 differentiation, a4 rewrites, relabel)
 *     are NOT proposable here and are reported as such; an injected proposeFn (human
 *     or LLM, user-authorized) can fill them. Pretending otherwise would repeat the
 *     upstream failure where the loop proposed unexecutable moves and recorded
 *     "no improvement" against operators that were never actually tried.
 *
 * Overfitting note: using train failure queries as alias material is deliberate and
 * bounded -- the loop measures on the frozen train+heldout split and the #204 gate's
 * unbounded heldout-net check is exactly the veto against alias-stuffing that only
 * memorizes the train side.
 *
 * EVIDENCE DISCIPLINE (task requirement, upstream §5.2):
 * Every proposal carries expectedGainCases referencing ONLY real caseIds from the
 * train split; the declared count must equal the array length. validateExpectedGain
 * enforces this at the loop boundary; a violating proposal becomes a generation_error
 * (recorded, does NOT consume the no-improvement budget -- an unmeasured candidate
 * is evidence of nothing).
 */

const CS = require('./case-scoring.js');
const ED = require('./eval-dataset.js');

const MODES = Object.freeze({
  graph: Object.freeze({ stages: ['graph_annotations'] }),
  engine: Object.freeze({ stages: ['engine_knobs'] }),
  joint: Object.freeze({ stages: ['engine_knobs', 'graph_annotations'] }),
});

// Paid adjudication models. The loop may never move `model` TO one of these on its
// own (safety constraint: no auto-starting paid runs). Moving to 'off' is free and
// always allowed; keeping the baseline value is a no-op, not a proposal.
const PAID_MODELS = Object.freeze(['auto', 'deepseek-v4-flash', 'qwen-plus']);

/** Generic grid step for a numeric knob: eighth of the legal range, at least 1. */
function knobStep(knob) {
  const d = CS.ENGINE_KNOBS[knob];
  if (!d || d.values) return null;
  return Math.max(1, Math.round((d.max - d.min) / 8));
}

/** Clamp a numeric knob into its legal domain; enums pass through only if listed. */
function clampKnob(knob, value) {
  const d = CS.ENGINE_KNOBS[knob];
  if (!d) return { ok: false, reason: `未知旋钮 ${knob}` };
  if (d.values) {
    const v = String(value);
    if (!d.values.includes(v)) return { ok: false, reason: `旋钮 ${knob} 非法值 ${v}（合法：${d.values.join('/')}）` };
    return { ok: true, value: v };
  }
  const n = Number(value);
  if (!Number.isFinite(n)) return { ok: false, reason: `旋钮 ${knob} 需要数值，收到 ${value}` };
  const clamped = Math.min(d.max, Math.max(d.min, Math.round(n)));
  return { ok: true, value: clamped, clamped: clamped !== n };
}

/**
 * Directional prior per (causeCode, knob), extracted from the CAUSE table comments in
 * case-scoring.js -- not invented here. 'down_to_clarify' encodes the documented
 * action_cap unlock (matchThreshold <= clarifyThreshold, floored at the knob minimum
 * 40). Anything a cause authorizes without a documented direction falls back to the
 * generic +/- step grid so the authorization in CAUSE still gets searched.
 */
const DIRECTIONAL_PRIOR = Object.freeze({
  action_cap: { matchThreshold: 'down_to_clarify', clarifyThreshold: 'up' },
  qualifier_cap: { matchThreshold: 'down_to_clarify' },
  model_rejected_candidates: { matchThreshold: 'down' },
  model_overridden_by_cap: { matchThreshold: 'down_to_clarify' },
  ambiguity_margin: { ambiguityMargin: 'down' },
  evidence_below_threshold: { matchThreshold: 'down' },
  tie_band_truncated: { topK: 'up' },
  cap_band_truncated: { clarifyThreshold: 'up', topK: 'up' },
  ranked_out: { topK: 'up' },
  wrong_selection: { ambiguityMargin: 'up' },
  negative_violation: { matchThreshold: 'up', clarifyThreshold: 'up' },
  multi_step_missing: { matchThreshold: 'down' },
  clarify_options_missing: { topK: 'up' },
});

/**
 * Canonical graph-operator names. GRAPH_ACTIONS values are human labels of mixed
 * case -- 'graph:A1 补别名...' (uppercase A1) vs 'graph:scope_out ...' (lowercase) vs
 * 'graph:relabel_intent_type（...）'. The proposer must match on ONE canonical form or
 * it silently misses every real cluster: the CAUSE table feeds actionSpace straight
 * from GRAPH_ACTIONS, so without this map `ops.has('a1')` never fires on production
 * data and graph mode proposes nothing. (Caught by reading the real CAUSE strings
 * before writing tests; the lowercase-only probe fixture would have hidden it.)
 */
const GRAPH_OP_CANON = Object.freeze({ relabel_intent_type: 'relabel' });

/**
 * The graph-op vocabulary, named once. Three distinct sets that a capabilities
 * endpoint must not conflate:
 *   GRAPH_ACTIONS (case-scoring.js, 8 ops)  the FULL annotated action space -- the
 *                                           denominator of "2/8 proposable".
 *   PROPOSABLE_GRAPH_OPS (2)                what defaultGraphProposer actually emits
 *                                           WITHOUT a language model: a1 (batched
 *                                           aliases) and scope_out (exclusion edges).
 *                                           a2/a3/a4/a6/relabel/scope_in all need
 *                                           invented language material, so the
 *                                           deterministic proposer refuses them and
 *                                           reports them as "unproposable".
 *   MATERIALIZABLE_GRAPH_OPS (3)            what applyGraphProposal can WRITE. scope_in
 *                                           is materializable but not proposable: an
 *                                           injected proposeFn may supply qualifiers,
 *                                           the default proposer will not invent them.
 */
const PROPOSABLE_GRAPH_OPS = Object.freeze(['a1', 'scope_out']);
const MATERIALIZABLE_GRAPH_OPS = Object.freeze(['a1', 'scope_in', 'scope_out']);

function canonGraphOp(token) {
  const t = String(token || '').toLowerCase();
  return GRAPH_OP_CANON[t] || t;
}

/** Split a row's actionSpace into normalized {graph:[op...], engine:[knob...]}. */
function parseActions(actionSpace) {
  const out = { graph: [], engine: [] };
  for (const raw of Array.isArray(actionSpace) ? actionSpace : []) {
    const s = String(raw || '');
    const g = /^graph:([A-Za-z0-9_]+)/.exec(s);
    if (g) { out.graph.push(canonGraphOp(g[1])); continue; }
    // Engine knob names are camelCase (matchThreshold, topK, ambiguityMargin) and match
    // ENGINE_KNOBS keys verbatim, so no case folding -- folding would break them.
    const e = /^engine:([A-Za-z0-9_]+)/.exec(s);
    if (e && CS.ENGINE_KNOBS[e[1]]) out.engine.push(e[1]);
  }
  return { graph: [...new Set(out.graph)], engine: [...new Set(out.engine)] };
}

/** Canonical identity of a policy variant, for dedupe (armKey in upstream terms). */
function policyKey(policy) {
  const p = policy && typeof policy === 'object' ? policy : {};
  const canonical = {
    strategy: p.strategy == null ? null : String(p.strategy),
    model: p.model == null ? null : String(p.model),
    topK: p.topK == null ? null : Number(p.topK),
    matchThreshold: p.matchThreshold == null ? null : Number(p.matchThreshold),
    clarifyThreshold: p.clarifyThreshold == null ? null : Number(p.clarifyThreshold),
    ambiguityMargin: p.ambiguityMargin == null ? null : Number(p.ambiguityMargin),
  };
  return 'policy:' + ED.canonicalJson(canonical);
}

/**
 * Apply an engine proposal to a base policy. Returns {ok, policy} or {ok:false,
 * reason}: an illegal knob value is a generation_error at the loop boundary, never a
 * silently clamped candidate (clamping would measure a different policy than the one
 * proposed and deduped).
 */
function applyEngineProposal(basePolicy, proposal, opts = {}) {
  const p = proposal || {};
  const knob = String(p.knob || '');
  if (!CS.ENGINE_KNOBS[knob]) return { ok: false, reason: `提案引用未知旋钮：${knob || '(缺失)'}` };
  const c = clampKnob(knob, p.value);
  if (!c.ok) return { ok: false, reason: c.reason };
  if (knob === 'model' && PAID_MODELS.includes(c.value) && opts.allowPaidModel !== true) {
    return { ok: false, reason: `model=${c.value} 是付费裁决通道，进化循环不得自行启用（allowPaidModel 未授权）` };
  }
  const policy = { ...(basePolicy || {}), [knob]: c.value };
  return { ok: true, policy, clamped: !!c.clamped };
}

/**
 * Apply a graph proposal to a graph doc, returning a NEW doc (never mutates the
 * input -- the production graph object must stay untouched; /trial accepts the
 * variant inline, which is what makes graph search non-polluting).
 *
 * Supported deterministic ops (the task's action space: alias expansion / scope_in /
 * scope_out rewrites):
 *   a1        addAliases  -> scenes[].retrieval_profile.aliases (v41-bridge reads it)
 *   scope_in  addQualifiers -> props.scope_in (also feeds utterance_view)
 *   scope_out addExclusions -> props.scope_out (the only exclusion field the bridge maps)
 *
 * scenes may be a JSON string (the storage form parseScenes expects) or an array; the
 * edit preserves whichever form the input used, because String(array) would corrupt
 * a string round-trip and JSON.parse(array) returns [] silently.
 */
function applyGraphProposal(graph, proposal) {
  const p = proposal || {};
  const op = String(p.type || '');
  const target = String(p.target || '');
  const material = p.type === 'a1' ? p.addAliases : p.type === 'scope_in' ? p.addQualifiers : p.addExclusions;
  const adds = [...new Set((Array.isArray(material) ? material : []).map((x) => String(x || '').trim()).filter(Boolean))];
  if (!MATERIALIZABLE_GRAPH_OPS.includes(op)) {
    return { ok: false, reason: `图谱提案算子 ${op || '(缺失)'} 不在确定性动作空间（a1/scope_in/scope_out）；其余动作需注入 proposeFn` };
  }
  if (!target) return { ok: false, reason: '图谱提案缺少 target 节点 id' };
  if (!adds.length) return { ok: false, reason: `图谱提案 ${op} 没有可写入的非空文本（不编造材料）` };
  const nodes = Array.isArray(graph && graph.nodes) ? graph.nodes : [];
  const idx = nodes.findIndex((n) => n && String(n.id) === target && String(n.type || '').toUpperCase() === 'LEAF');
  if (idx < 0) return { ok: false, reason: `目标节点 ${target} 不是图谱中的 LEAF（别名/scope 只能挂在意图叶子上）` };

  const next = { ...graph, nodes: nodes.map((n, i) => (i === idx ? structuredClone(n) : n)) };
  const node = next.nodes[idx];
  const props = node.props || node.properties || (node.props = {});

  if (op === 'scope_in') {
    const have = Array.isArray(props.scope_in) ? props.scope_in.map(String) : [];
    props.scope_in = [...new Set([...have, ...adds])];
    return { ok: true, graph: next, changed: props.scope_in.length !== have.length };
  }
  if (op === 'scope_out') {
    const have = Array.isArray(props.scope_out) ? props.scope_out.map(String) : [];
    props.scope_out = [...new Set([...have, ...adds])];
    return { ok: true, graph: next, changed: props.scope_out.length !== have.length };
  }
  // a1 -> aliases inside scenes[].retrieval_profile
  const scenesWereString = typeof props.scenes === 'string';
  let scenes = props.scenes;
  if (scenesWereString) {
    try { const parsed = JSON.parse(String(scenes || '').trim() || '[]'); scenes = Array.isArray(parsed) ? parsed : []; }
    catch { scenes = []; }
  }
  if (!Array.isArray(scenes) || !scenes.length) {
    return { ok: false, reason: `节点 ${target} 没有可编辑的 scenes（a1 别名写在 scenes[].retrieval_profile.aliases，无场景则无处可写）` };
  }
  let changed = false;
  scenes = scenes.map((sc) => {
    const scene = structuredClone(sc && typeof sc === 'object' ? sc : {});
    const rp = scene.retrieval_profile || (scene.retrieval_profile = {});
    const have = Array.isArray(rp.aliases) ? rp.aliases.map(String) : [];
    const merged = [...new Set([...have, ...adds])];
    if (merged.length !== have.length) changed = true;
    rp.aliases = merged;
    return scene;
  });
  props.scenes = scenesWereString ? JSON.stringify(scenes) : scenes;
  return { ok: true, graph: next, changed };
}

/**
 * Evidence-discipline check (upstream §5.2, task requirement). expectedGainCases must
 * reference real train caseIds and match the declared count. A proposal with no claim
 * (exploration) is legal -- fabricating gain numbers is what is not.
 */
function validateExpectedGain(proposal, trainIdSet) {
  const p = proposal || {};
  const ids = p.expectedGainCases;
  if (ids == null) return '候选缺少 expectedGainCases 字段（无增益主张也要显式声明空数组，不接受缺省）';
  if (!Array.isArray(ids)) return 'expectedGainCases 必须是 caseId 数组';
  const declared = Number(p.expectedGain);
  if (Number.isFinite(declared) && declared !== ids.length) {
    return `expectedGain 声明 ${declared} 题但 expectedGainCases 只有 ${ids.length} 个，数量必须一致`;
  }
  for (const id of ids) {
    if (!trainIdSet.has(id)) return `expectedGainCases 引用了训练集外的 caseId：${id}（不许拿验证/测试题当增益证据）`;
  }
  return null;
}

/** Group train failure rows by causeCode, biggest cluster first, stable tie order. */
function clusterByCause(rows) {
  const by = new Map();
  for (const r of Array.isArray(rows) ? rows : []) {
    if (!r || r.strict) continue;
    const code = r.causeCode || 'unattributed_failure';
    const list = by.get(code) || [];
    list.push(r);
    by.set(code, list);
  }
  return [...by.entries()]
    .map(([causeCode, list]) => ({
      causeCode, rows: list, caseCount: list.length,
      caseIds: list.map((r) => r.caseId),
      sampleCaseIds: list.slice(0, 8).map((r) => r.caseId),
    }))
    .sort((a, b) => b.caseCount - a.caseCount || a.causeCode.localeCompare(b.causeCode));
}

/**
 * Cluster ordering with the minimum-exploration quota (upstream §5.2): a cluster that
 * has failures but ZERO completed measurements goes first no matter how small -- the
 * upstream post-mortem was exactly a search locked onto rank1 while unmeasured
 * clusters never got a single experiment. Then bigger clusters, then clusters whose
 * authorized operators in this channel are already exhausted go last.
 */
function orderClusters(clusters, coverage, channel) {
  const exhausted = (c) => {
    const cov = (coverage && coverage[c.causeCode]) || {};
    const ops = c.rows.flatMap((r) => parseActions(r.actionSpace)[channel]);
    const authorized = new Set(ops);
    return authorized.size > 0 && [...authorized].every((op) => (cov.deadOps || []).includes(op));
  };
  return [...clusters].sort((a, b) => {
    const ca = (coverage && coverage[a.causeCode]) || {}, cb = (coverage && coverage[b.causeCode]) || {};
    const ua = (ca.measuredAttempts || 0) === 0 ? 0 : 1, ub = (cb.measuredAttempts || 0) === 0 ? 0 : 1;
    if (ua !== ub) return ua - ub;                       // unmeasured clusters first
    const ea = exhausted(a) ? 1 : 0, eb = exhausted(b) ? 1 : 0;
    if (ea !== eb) return ea - eb;                       // exhausted clusters last
    return b.caseCount - a.caseCount || a.causeCode.localeCompare(b.causeCode);
  });
}

/**
 * Default engine proposer: six knobs only (the user-limited action space). For each
 * failure cluster, take the knobs its CAUSE entry authorizes, apply the directional
 * prior where documented, else the generic grid step. Dedupes against seen armKeys so
 * a repeated candidate is never re-measured (and never consumes the no-improve quota).
 */
function defaultEngineProposer(ctx) {
  const { basePolicy, feedback, seen, coverage, perGeneration } = ctx;
  const proposals = [];
  const clusters = orderClusters(clusterByCause(feedback), coverage, 'engine');
  const unproposable = [];

  for (const cluster of clusters) {
    const knobs = [...new Set(cluster.rows.flatMap((r) => parseActions(r.actionSpace).engine))];
    if (!knobs.length) { unproposable.push({ causeCode: cluster.causeCode, caseCount: cluster.caseCount, reason: 'CAUSE 未授权任何 engine 旋钮' }); continue; }
    for (const knob of knobs) {
      const prior = (DIRECTIONAL_PRIOR[cluster.causeCode] || {})[knob];
      const current = basePolicy ? basePolicy[knob] : undefined;
      const moves = [];
      if (prior === 'down_to_clarify') {
        // Documented unlock: matchThreshold <= clarifyThreshold (floor at the knob min).
        const floor = CS.ENGINE_KNOBS.matchThreshold.min;
        const clarify = Number(basePolicy && basePolicy.clarifyThreshold) || CS.ENGINE_KNOBS.clarifyThreshold.min;
        moves.push(Math.max(floor, Math.min(clarify, Number(current) || CS.ENGINE_KNOBS[knob].max)));
      } else if (prior === 'down' || prior === 'up') {
        const step = knobStep(knob);
        if (step != null && Number.isFinite(Number(current))) moves.push(Number(current) + (prior === 'up' ? step : -step));
      }
      if (!moves.length) {
        // Generic grid: one step each direction from the current value.
        const step = knobStep(knob);
        if (step != null && Number.isFinite(Number(current))) moves.push(Number(current) + step, Number(current) - step);
      }
      for (const value of moves) {
        const c = clampKnob(knob, value);
        if (!c.ok) continue;
        const policy = { ...(basePolicy || {}), [knob]: c.value };
        const armKey = policyKey(policy);
        if (seen && seen.has(armKey)) continue;
        proposals.push({
          channel: 'engine', knob, value: c.value, armKey,
          causeCode: cluster.causeCode,
          expectedGainCases: cluster.caseIds,
          expectedGain: cluster.caseIds.length,
          motivation: `${cluster.causeCode}（${cluster.caseCount} 题）授权 ${knob}，${prior ? '方向先验 ' + prior : '网格步进'}：${current} -> ${c.value}`,
        });
      }
    }
  }

  // model knob: only the free direction is proposable without user authorization.
  if (basePolicy && PAID_MODELS.includes(String(basePolicy.model)) && !(seen && seen.has(policyKey({ ...basePolicy, model: 'off' })))) {
    proposals.push({
      channel: 'engine', knob: 'model', value: 'off', armKey: policyKey({ ...basePolicy, model: 'off' }),
      causeCode: null, expectedGainCases: [], expectedGain: 0,
      motivation: 'model 当前为付费裁决通道，提议 off（免费直判）作为降本探索；不承诺增益',
    });
  }

  // Sort: claims with more evidence first; exploration (no claim) last. Cap perGeneration.
  proposals.sort((a, b) => (b.expectedGainCases.length - a.expectedGainCases.length)
    || String(a.causeCode || '').localeCompare(String(b.causeCode || ''))
    || a.armKey.localeCompare(b.armKey));
  return { proposals: proposals.slice(0, Math.max(1, perGeneration || 4)), unproposable };
}

/**
 * Default graph proposer: real failed-query text only, never invented wording.
 *   - a1: single_intent train failure whose CAUSE authorizes graph:a1 -> add the query
 *     text to the expected leaf's aliases (the #197 manual fix, mechanized).
 *   - scope_out: negative_violation -> add the negative query to the leaf that wrongly
 *     matched (engineCandidates[0]), so the exclusion boundary actually excludes it.
 * Everything else (a2/a3/a4/a6/relabel/scope_in wording) needs language material this
 * deterministic proposer refuses to fabricate; it is reported in unproposable so the
 * run summary tells the truth about what the default channel could not attempt.
 */
function defaultGraphProposer(ctx) {
  const { feedback, seen, coverage, perGeneration, graph } = ctx;
  const proposals = [];
  const unproposable = [];
  const clusters = orderClusters(clusterByCause(feedback), coverage, 'graph');
  // A graph variant is (base graph + proposal), so the arm identity MUST include the
  // base graph's fingerprint. Without it, the same a1 edit proposed on two DIFFERENT
  // champions (e.g. round 1 on the raw graph, round 2 on a graph that already absorbed
  // another leaf's aliases) collapses to one armKey: the second is deduped as
  // 'duplicate' and its gain can never stack onto the new champion. That is a real
  // accumulation bug, not a cosmetic key choice. (The engine channel does not need
  // this: its armKey is policyKey of the FULL resulting policy, and an engine variant
  // is fully determined by the policy alone -- the graph never changes there.)
  const baseDigest = graph ? ED.digest(graph) : 'graph:none';

  for (const cluster of clusters) {
    const ops = new Set(cluster.rows.flatMap((r) => parseActions(r.actionSpace).graph));
    if (!ops.size) { unproposable.push({ causeCode: cluster.causeCode, caseCount: cluster.caseCount, reason: 'CAUSE 未授权任何 graph 动作' }); continue; }

    if (cluster.causeCode === 'negative_violation' && (ops.has('scope_out') || ops.has('scopeOut'))) {
      for (const r of cluster.rows.slice(0, 4)) {
        const wrongLeaf = Array.isArray(r.engineCandidates) && r.engineCandidates[0] ? String(r.engineCandidates[0].id || r.engineCandidates[0].intentId || '') : '';
        if (!wrongLeaf || !r.query) continue;
        const armKey = `graph:scope_out:${baseDigest}:${wrongLeaf}:${ED.digest([r.query])}`;
        if (seen && seen.has(armKey)) continue;
        proposals.push({
          channel: 'graph', type: 'scope_out', target: wrongLeaf, addExclusions: [String(r.query)], armKey,
          causeCode: cluster.causeCode, expectedGainCases: [r.caseId], expectedGain: 1,
          motivation: `负例「${String(r.query).slice(0, 24)}」被 ${wrongLeaf} 误接，写入其 scope_out 排除边界`,
        });
      }
      continue;
    }

    if (ops.has('a1')) {
      // Batch per target leaf: one proposal adds ALL failed single-intent queries that
      // map to the same leaf. This is how the #197 manual fix worked (567 aliases in one
      // pass) and it is what lets a single candidate clear the gate's net>=2 bar -- a
      // one-alias-per-candidate proposal could only ever fix one case and would be
      // refused as evidence_insufficient forever, no matter how many were tried.
      const byLeaf = new Map();
      let skipped = 0;
      for (const r of cluster.rows) {
        if (r.shape !== 'single_intent' || !(Array.isArray(r.expected) && r.expected.length === 1)) { skipped += 1; continue; }
        const target = String(r.expected[0]);
        if (!target || !r.query) { skipped += 1; continue; }
        const entry = byLeaf.get(target) || { queries: [], caseIds: [] };
        entry.queries.push(String(r.query));
        entry.caseIds.push(r.caseId);
        byLeaf.set(target, entry);
      }
      for (const [target, entry] of [...byLeaf.entries()].sort((a, b) => b[1].caseIds.length - a[1].caseIds.length || a[0].localeCompare(b[0]))) {
        const armKey = `graph:a1:${baseDigest}:${target}:${ED.digest(entry.queries)}`;
        if (seen && seen.has(armKey)) continue;
        proposals.push({
          channel: 'graph', type: 'a1', target, addAliases: entry.queries, armKey,
          causeCode: cluster.causeCode, expectedGainCases: entry.caseIds, expectedGain: entry.caseIds.length,
          motivation: `${cluster.causeCode}：把 ${entry.queries.length} 条训练失败查询补进 ${target} 的别名（heldout 净门守过拟合）`,
        });
      }
      if (skipped) unproposable.push({ causeCode: cluster.causeCode, caseCount: skipped, reason: '多意图/复合期望行需要逐段材料映射，确定性提案器不编造；需注入 proposeFn' });
      continue;
    }

    unproposable.push({ causeCode: cluster.causeCode, caseCount: cluster.caseCount, reason: `授权动作 ${[...ops].join('/')} 需要语言材料（区分度/描述改写/重标），确定性提案器不编造` });
  }

  proposals.sort((a, b) => (b.expectedGainCases.length - a.expectedGainCases.length) || a.armKey.localeCompare(b.armKey));
  return { proposals: proposals.slice(0, Math.max(1, perGeneration || 4)), unproposable };
}

/** Stage -> default proposer dispatch. An injected proposeFn replaces this entirely. */
function defaultProposer(stage, ctx) {
  if (stage === 'engine_knobs') return defaultEngineProposer(ctx);
  if (stage === 'graph_annotations') return defaultGraphProposer(ctx);
  return { proposals: [], unproposable: [], error: `未知阶段 ${stage}` };
}

/** Does a graph doc still hold node `id` as a LEAF? Cheap sanity for targets. */
function hasLeaf(graph, id) {
  return (Array.isArray(graph && graph.nodes) ? graph.nodes : [])
    .some((n) => n && String(n.id) === String(id) && String(n.type || '').toUpperCase() === 'LEAF');
}

module.exports = {
  MODES, PAID_MODELS, DIRECTIONAL_PRIOR, GRAPH_OP_CANON,
  PROPOSABLE_GRAPH_OPS, MATERIALIZABLE_GRAPH_OPS,
  knobStep, clampKnob, canonGraphOp, parseActions, policyKey,
  applyEngineProposal, applyGraphProposal, validateExpectedGain,
  clusterByCause, orderClusters, defaultEngineProposer, defaultGraphProposer, defaultProposer, hasLeaf,
};
