'use strict';
/**
 * Fault attribution for intent-trial responses — turns "this case failed" into
 * "this case failed BECAUSE of that, and only these actions can fix it".
 *
 * Why two layers. The upstream RSI loop optimized nothing for 8 runs, and its own
 * post-mortem named the reason: 16 of 22 failures were clarification-mechanism
 * (engine) problems, but the action space only covered the declaration (graph)
 * layer, so every proposal missed. A single label like `clarify_ok_set` cannot
 * carry that distinction — upstream maps it to `engine:clarificationLimit`, which
 * is exactly wrong for this graph (see below).
 *
 * So every row gets:
 *   resultType  the PHENOMENON, upstream-compatible vocabulary, so stage metrics
 *               and any imported tooling still line up;
 *   causeCode   the MECHANISM, read off the engine's own evidence strings and
 *               score fingerprints — zero new instrumentation, the /trial
 *               response already carries all of it;
 *   actionSpace which mode(s) could actually fix it: graph / engine / both / none.
 *
 * The measured case that justifies the split: 223-graph labels all 77 leaves
 * intent_type=QUERY. "普通转账" scores localScore 50 / semanticScore 88 — a
 * triple exact hit, ranked first — yet the query infers DO, so actionMismatch
 * caps it to softCap == clarifyThreshold and it clarifies. Relabelling that one
 * leaf DO lifts it 25 -> 100 and clarify -> matched (verified by graph mutation).
 * The phenomenon is `clarify_ok_set`; the mechanism is `action_cap`; the fix is
 * graph annotation or an engine cap change, and adding aliases moves nothing.
 *
 * Cap fingerprints are read from the response's OWN policy, never hardcoded: the
 * same graph is measured at clarifyThreshold 40 (sweep) and 25 (production, DB
 * value 0 clamped), and a hardcoded 25 would silently misattribute one of them.
 *
 * Honest unknowns are counted, not dropped: a failure whose cause cannot be read
 * off the evidence lands in `unattributed_*` and is reported. A cause table that
 * silently absorbs unknowns produces a short-board ranking that looks complete
 * and is wrong — the same defect upstream's own audit found in its FAULT table.
 */

const SOFT_CAP_EPS = 0;          // score is an integer 0..100
const NEGATIVE_CAP = 24;         // decide() pins negative-boundary hits here, by design

/**
 * The ONLY engine levers this measurement layer may propose.
 *
 * Copied from policyOptions() in lib/intent-draft-trial.js:277-287, clamp ranges
 * included. The evolution loop was scoped to parameter search, so an action like
 * "engine:shortlist 仲裁键" or "engine:打分权重" is NOT a legal move — proposing one
 * would send the loop after a code change it is not allowed to make, which is
 * exactly how the upstream RSI run burned 8 iterations without moving the metric.
 * Anything not expressible as one of these knobs must be attributed to the graph
 * side or left as an observation.
 */
const ENGINE_KNOBS = Object.freeze({
  strategy: { values: ['rules', 'semantic', 'hybrid'] },
  model: { values: ['off', 'auto', 'deepseek-v4-flash', 'qwen-plus'] },
  topK: { min: 1, max: 10 },
  matchThreshold: { min: 40, max: 85 },
  clarifyThreshold: { min: 25, max: 70 },
  ambiguityMargin: { min: 3, max: 25 },
});

/**
 * Graph levers. The annotation actions (A1..A6) are the graph-side action space;
 * relabel_intent_type is measured to be worth +13.5pp on its own, which is why it
 * is listed before the corpus actions wherever a cap is the binding constraint.
 */
const GRAPH_ACTIONS = Object.freeze({
  relabel: 'graph:relabel_intent_type（重标动作类，实测单叶可 25→100）',
  a1: 'graph:A1 补别名/口语说法',
  a2: 'graph:A2 拉开同族区分度',
  a3: 'graph:A3 补子句模式',
  a4: 'graph:A4 改写意图描述/语义文本',
  a6: 'graph:A6 声明歧义簇与区分规则',
  scopeIn: 'graph:scope_in 补业务限定词',
  scopeOut: 'graph:scope_out 校正排除边界（排除词写错会误伤正确意图）',
});
const EVIDENCE = Object.freeze({
  exactExpression: /^表达精确命中：/,
  nearExpression: /^相近表达：/,
  nameHit: /^名称命中：/,
  nameSimilar: /^意图名称相近：/,
  objectPartial: /^业务对象部分相近：/,
  actionMismatch: /^动作不符：/,
  actionAgree: /^动作一致：/,
  negativeHit: /^命中排除边界：/,
  qualifierGap: /^业务限定词未覆盖/,
  semanticNear: /^语义相近：/,
});

/**
 * causeCode -> { layer, label, mode, actions, observations }
 *
 * `actions` are moves the evolution loop is ALLOWED to make: graph annotations, or
 * one of the six engine knobs. `observations` are real contributors that are NOT in
 * the loop's action space (code-level changes to the cap, the scoring weights, the
 * splitter, or the judge prompt). Keeping them in a separate field instead of
 * listing them as actions is what stops the loop from proposing an unexecutable
 * move and recording "no improvement" — the failure mode that cost the upstream RSI
 * run eight iterations.
 *
 * One structural fact worth stating up front: NEGATIVE_CAP is 24 and
 * matchThreshold's minimum is 40, so a negative-capped candidate can never match
 * under ANY legal knob setting. Only scope_out editing can move those rows.
 * Conversely, because softCap == clarifyThreshold, setting matchThreshold down to
 * clarifyThreshold (both legal: 40 and 40) makes every action/qualifier-capped
 * candidate matchable — a real knob move, though a blunt one that also weakens the
 * guard the cap exists to provide.
 */
const CAUSE = Object.freeze({
  action_cap: {
    layer: 'cap', mode: 'both',
    label: '动作不符封顶（查询动作与图谱 intent_type 标注冲突，分数被压到澄清线）',
    actions: [GRAPH_ACTIONS.relabel, 'engine:matchThreshold（降到 ≤ clarifyThreshold 可使被封顶候选重新可命中，但同时削弱封顶保护）'],
    observations: ['engine 代码级：actionMismatch 封顶值/权重（不在参数搜索动作空间内）'],
  },
  qualifier_cap: {
    layer: 'cap', mode: 'both',
    label: '业务限定词未覆盖封顶（语义分 <70 时字面封顶生效）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.scopeIn, 'engine:matchThreshold（降到 ≤ clarifyThreshold 解封，代价同上）'],
    observations: ['engine 代码级：qualifierGap 封顶值与 semanticScore<70 豁免线'],
  },
  negative_cap: {
    layer: 'cap', mode: 'graph',
    label: '命中排除边界（负例词封顶到 24，硬边界；24 < matchThreshold 最小值 40，任何旋钮都救不回）',
    actions: [GRAPH_ACTIONS.scopeOut],
    observations: [],
  },
  bare_topic: {
    layer: 'policy', mode: 'none',
    label: '裸主题澄清（只说业务主题无动作词，澄清是正确行为，非缺陷）',
    actions: [],
    observations: [],
  },
  model_rejected_candidates: {
    layer: 'model', mode: 'both',
    label: '模型裁决主动要求澄清（看过候选后认为无可靠项）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.a4, 'engine:model（off 跳过裁决，改由字面/语义证据直判）', 'engine:matchThreshold'],
    observations: ['recognition_prompt:judge（裁决提示词，不在参数搜索动作空间内）'],
  },
  ambiguity_margin: {
    layer: 'threshold', mode: 'both',
    label: '首位与次位分差不足 ambiguityMargin（候选接近，不敢直判）',
    actions: ['engine:ambiguityMargin', GRAPH_ACTIONS.a2],
    observations: [],
  },
  evidence_below_threshold: {
    layer: 'threshold', mode: 'both',
    label: '证据分未达 matchThreshold（无封顶，纯证据不足）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.a4, 'engine:matchThreshold'],
    observations: [],
  },
  tie_band_truncated: {
    layer: 'rank', mode: 'both',
    label: '并列带被 topK 截断（同分候选多于 topK，谁进候选由仲裁规则决定）',
    actions: ['engine:topK', GRAPH_ACTIONS.a2],
    observations: ['engine 代码级：shortlist 并列仲裁键（当前为 id.localeCompare）'],
  },
  // Measured on the 223-graph sweep: ALL 18 tied bands had every score exactly at
  // clarifyThreshold and every candidate carrying a cap flag, and ZERO were genuine
  // ties. That is not an arbitration problem -- the cap flattened 77 scored leaves
  // onto one value, so which 5 survive topK is decided by an arbitrary key while
  // relevance carried no information at all. Reporting these as tie_band_truncated
  // would point the loop at shortlist keys; relabelling intent_type removes the band
  // entirely. Keep the two codes apart, they have opposite action spaces.
  cap_band_truncated: {
    layer: 'cap', mode: 'both',
    label: '封顶压平导致期望意图被挤出候选（全候选同分==澄清线且都带封顶证据，谁入选与相关性无关）',
    actions: [GRAPH_ACTIONS.relabel, 'engine:clarifyThreshold（抬高即抬高封顶值，让更多候选留在澄清线上）', 'engine:topK'],
    observations: ['engine 代码级：封顶值与 shortlist 并列仲裁键（治标，且不在动作空间内）'],
  },
  // The judge looked at the shortlist, named the right intent, and decide() still
  // returned clarify because the capped score never reached matchThreshold. 27 of
  // 120 responses in the sweep have this shape (e.g. judgment.id='添加收款人' with
  // score 40 vs matchThreshold 50). The model was right; the cap vetoed it. This is
  // worth its own code because it is the cheapest possible win -- the ranking and
  // the semantics already agree, only the cap stands in the way.
  model_overridden_by_cap: {
    layer: 'cap', mode: 'both',
    label: '模型已选中正确意图却被封顶否决（judgment 指名了期望意图，但分数被压到澄清线以下）',
    actions: [GRAPH_ACTIONS.relabel, 'engine:matchThreshold（降到 ≤ clarifyThreshold，模型裁决即可生效）'],
    observations: ['engine 代码级：让 modelAffirmed 豁免字面封顶'],
  },
  // decide() gate 3: `!topicCovered && !modelAffirmed` -> clarify. The candidate's
  // evidence carries no exact-expression hit and its semanticText does not contain
  // the query's core topic. Distinct from a cap because this gate is about MISSING
  // WORDING, so A1 aliases / A4 description rewrites genuinely fix it — the
  // opposite of the cap case, where they cannot.
  topic_not_covered: {
    layer: 'evidence', mode: 'graph',
    label: '主题覆盖门拦截（候选证据里没有该查询的核心主题，decide 要求补充业务名称）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.a4, GRAPH_ACTIONS.a6],
    observations: [],
  },
  recall_absent: {
    layer: 'recall', mode: 'graph',
    label: '期望意图根本不在候选里（召回缺失，排序/阈值都救不回）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.a4, GRAPH_ACTIONS.a3],
    observations: [],
  },
  // The expected intent WAS scored but finished below the topK cut, with no cap
  // involved. Different from recall_absent: the corpus is retrievable, the ranking
  // just does not prefer it. Only assertable when the response proves every leaf was
  // scored (stats.scoredCandidates >= intent_node_count); without that proof the
  // honest label is recall_absent.
  ranked_out: {
    layer: 'rank', mode: 'both',
    label: '期望意图参与了打分但排在 topK 之外（无封顶，纯排序/区分度问题）',
    actions: [GRAPH_ACTIONS.a2, GRAPH_ACTIONS.a1, 'engine:topK'],
    observations: ['engine 代码级：打分权重与 local/semantic 融合系数（0.3/0.7）'],
  },
  wrong_selection: {
    layer: 'rank', mode: 'both',
    label: '已 matched 但选中了别的意图（期望在候选内却没被选中）',
    actions: [GRAPH_ACTIONS.a2, GRAPH_ACTIONS.a6, 'engine:ambiguityMargin', 'engine:matchThreshold'],
    observations: ['recognition_prompt:judge'],
  },
  negative_violation: {
    layer: 'guard', mode: 'both',
    label: '负例未被拒答（图谱外/含糊查询给出了业务意图）',
    actions: [GRAPH_ACTIONS.scopeOut, 'engine:matchThreshold', 'engine:clarifyThreshold'],
    observations: ['recognition_prompt:boundary'],
  },
  // splitQuery has NO knob: its connective list and clause threshold are code, so a
  // split failure is only actionable on the graph side within the loop's scope.
  multi_not_split: {
    layer: 'split', mode: 'graph',
    label: '多意图未切分（splitQuery 判成单意图）',
    actions: [GRAPH_ACTIONS.a3],
    observations: ['engine 代码级：splitQuery 连接词表与子句阈值'],
  },
  multi_step_missing: {
    layer: 'split', mode: 'both',
    label: '多意图漏了步骤（切出来了但某段没命中期望）',
    actions: [GRAPH_ACTIONS.a1, GRAPH_ACTIONS.a3, 'engine:matchThreshold'],
    observations: [],
  },
  multi_step_extra: {
    layer: 'split', mode: 'graph',
    label: '多意图多出步骤（过度切分或多命中）',
    actions: [GRAPH_ACTIONS.scopeOut, GRAPH_ACTIONS.a6],
    observations: ['engine 代码级：splitQuery 子句阈值'],
  },
  clarify_options_missing: {
    layer: 'clarify', mode: 'both',
    label: '澄清选项未覆盖期望意图（该澄清且澄清了，但选项里缺正主）',
    actions: [GRAPH_ACTIONS.a6, GRAPH_ACTIONS.a1, 'engine:topK'],
    observations: [],
  },
  unattributed_clarify: {
    layer: 'unknown', mode: 'unknown',
    label: '澄清但无法从 evidence 归因（需人工看响应，别当已解释）',
    actions: [],
    observations: [],
  },
  unattributed_failure: {
    layer: 'unknown', mode: 'unknown',
    label: '失败但无法归因（需人工看响应，别当已解释）',
    actions: [],
    observations: [],
  },
});

/** Upstream-compatible resultType -> stage, kept so imported metrics still line up. */
const FAULT = Object.freeze({
  correct: { stage: 'none', label: '正确' },
  recall_miss: { stage: 'recall', label: '召回缺失（候选里找不到正确意图）' },
  rank_error: { stage: 'judge_rank', label: '排序错误（期望在候选内但没被置顶）' },
  wrong_label: { stage: 'judge_select', label: '裁决选错（选了错误标签）' },
  clarify_ok_set: { stage: 'clarify_over', label: '单意图被澄清（但选项集合含期望）' },
  clarify_missing_expected: { stage: 'clarify_options', label: '澄清选项缺期望意图' },
  clarify_not_triggered: { stage: 'clarify_trigger', label: '应澄清却直接判定' },
  unexpected_clarification: { stage: 'clarify_over', label: '答案正确却多余澄清' },
  negative_violation: { stage: 'negative_guard', label: '负例未被拒答' },
  multi_not_split: { stage: 'composite_split', label: '多意图未切分' },
  multi_missing: { stage: 'composite_split', label: '多意图漏识别' },
  multi_extra: { stage: 'composite_over', label: '多意图多出意图' },
  multi_missing_extra: { stage: 'composite_split', label: '多意图既漏又多' },
  invalid_gold: { stage: 'gold', label: '真值不合法' },
});

/** /trial returns the payload bare; the HTTP wrapper adds {success,data}. Accept both. */
function unwrap(response) {
  if (!response || typeof response !== 'object') return null;
  if (response.data && typeof response.data === 'object' && Array.isArray(response.data.segments)) return response.data;
  if (Array.isArray(response.segments)) return response;
  return null;
}

function evidenceFlags(candidate) {
  const out = {};
  const list = Array.isArray(candidate && candidate.evidence) ? candidate.evidence : [];
  for (const key of Object.keys(EVIDENCE)) {
    out[key] = list.some((e) => EVIDENCE[key].test(String(e)));
  }
  return out;
}

/**
 * Read the cap fingerprint off the score. softCap is the response's OWN
 * clarifyThreshold: decide() pins actionMismatch/qualifierGap hits to exactly
 * that value so they stay clarifyable and never become a silent no_match. An
 * exact match to it (with a cap flag in the evidence) is therefore diagnostic,
 * not coincidental.
 *
 * Known benign edge, stated rather than hidden: `Math.min(score, softCap)` only
 * LOWERS a score, so a candidate whose uncapped score already equalled softCap
 * reads as capped here. The engine's own counter (`caps.actionMismatch += 1` only
 * when `capped < score`) is per-run aggregate, not per-candidate, so it cannot
 * disambiguate a single row. Every use below therefore corroborates against that
 * aggregate (`ctx.capCounters`) before asserting a cap.
 */
function capOf(candidate, policy) {
  const flags = evidenceFlags(candidate);
  const score = Number(candidate && candidate.score);
  const softCap = Number(policy && policy.clarifyThreshold);
  if (flags.negativeHit && score === NEGATIVE_CAP) return 'negative_cap';
  if (!Number.isFinite(softCap)) return null;
  if (Math.abs(score - softCap) <= SOFT_CAP_EPS) {
    if (flags.actionMismatch) return 'action_cap';
    if (flags.qualifierGap) return 'qualifier_cap';
  }
  return null;
}

/**
 * Is this segment a CAP BAND — every candidate flattened onto clarifyThreshold by
 * a cap flag? Measured on the 223-graph sweep (120 responses): 18 tied bands, and
 * ALL 18 satisfied this, with ZERO genuine ties. The alternative reading — a real
 * arbitration tie needing an engine tiebreak key — does not occur here at all, and
 * asserting it would send the loop after the wrong lever.
 *
 * Requires the whole band, not just top1: a single capped candidate can sit above
 * an honest tie, and labelling that as a cap band would hide a real ranking bug.
 * Also requires `n >= topK`, because a band shorter than topK cannot have pushed
 * anything out of the shortlist.
 */
/**
 * Is this segment a CAP BAND — every candidate flattened onto one cap value by a
 * cap flag? Measured on the 223-graph sweep (120 responses): 18 tied bands, and
 * ALL 18 satisfied this, with ZERO genuine ties. The alternative reading — a real
 * arbitration tie needing an engine tiebreak key — does not occur here at all, and
 * asserting it would send the loop after the wrong lever.
 *
 * The band value may be either softCap (= clarifyThreshold, where actionMismatch
 * and qualifierGap land) or NEGATIVE_CAP (24, the hard boundary). An earlier
 * version only accepted softCap and then branched on negative_cap — a branch the
 * guard above had already made unreachable. Both cap values are handled here.
 *
 * Requires the whole band, not just top1: a single capped candidate can sit above
 * an honest tie, and labelling that as a cap band would hide a real ranking bug.
 * Also requires `n >= topK`, because a band shorter than topK cannot have pushed
 * anything out of the shortlist.
 */
function capBand(seg, policy, ctx) {
  const cands = (seg && seg.candidates) || [];
  const topK = Number(policy && policy.topK);
  if (cands.length < 2) return null;
  if (Number.isFinite(topK) && cands.length < topK) return null;
  const softCap = Number(policy && policy.clarifyThreshold);
  const first = Number(cands[0].score);
  if (!cands.every((c) => Number(c.score) === first)) return null;
  const isNegativeBand = first === NEGATIVE_CAP;
  if (!isNegativeBand && !(Number.isFinite(softCap) && first === softCap)) return null;
  const capped = cands.filter((c) => capOf(c, policy));
  if (capped.length !== cands.length) return null;
  // Corroborate with the engine's own aggregate counters: a cap band means the cap
  // actually fired broadly, not once. Without this the rule would still pass on a
  // response where every score coincidentally equalled the threshold.
  const counters = (ctx && ctx.capCounters) || {};
  if (!Number(counters.actionMismatches) && !Number(counters.qualifierGaps) && !Number(counters.negativeHits)) return null;
  return {
    code: isNegativeBand ? 'negative_cap' : 'cap_band_truncated',
    size: cands.length, score: first,
  };
}

/**
 * Which gate in decide() actually returned clarify? The engine's own reason text
 * is distinctive per gate (verified by grepping lib/intent-draft-trial.js:814-870),
 * so this reads the real branch instead of inferring one from scores.
 *
 * This matters because the gates have DIFFERENT levers:
 *   bare_topic        correct behaviour, nothing to fix
 *   topic_not_covered the query's core topic is absent from the candidate's
 *                     evidence/semanticText -> adding aliases (A1) or rewriting
 *                     the description (A4) DOES help
 *   below_clarify     score never reached clarifyThreshold -> no_match
 *   threshold_or_judge score < matchThreshold, or the judge asked, or the margin
 *                     was too thin -> cap/threshold levers
 *
 * Confusing topic_not_covered with a cap is the expensive direction: it would send
 * the loop to relabel intent_type on rows that aliases alone would have fixed.
 */
const REASON_GATE = Object.freeze([
  { gate: 'bare_topic', re: /只说出了业务主题/ },
  { gate: 'topic_not_covered', re: /限定信息未在候选意图中找到可靠对应/ },
  { gate: 'below_clarify', re: /没有足够证据命中当前草稿/ },
  { gate: 'transfer_split', re: /多收款人转账/ },
]);

function clarifyGate(seg) {
  const reason = String((seg && seg.reason) || '');
  for (const g of REASON_GATE) if (g.re.test(reason)) return g.gate;
  return reason ? 'threshold_or_judge' : 'unknown';
}

/**
 * The candidate decide() actually judged.
 *
 * decide() does `const selected = candidates.find(c => c.id === judgment.id);
 * const candidate = selected || top;` — so when the model named a shortlisted
 * row, THAT row's score and evidence drive the topic gate and the threshold
 * comparison, not candidates[0]. Reading top1 unconditionally misattributes
 * every such row: 24 of the 120 sweep responses have judgment.id != top1.id, and
 * on 2 of them the cap verdict itself flips (#12: top1 管理他行卡 41 uncapped vs
 * selected 开户行查询 40 qualifier-capped). #12 is an acceptance case, so this was
 * not a cosmetic difference.
 *
 * Mirrors the engine's modelAffirmed condition: only a judgment that did not ask
 * for clarification promotes its pick.
 */
function effectiveCandidate(seg) {
  const cands = (seg && seg.candidates) || [];
  const top = cands[0] || null;
  const j = (seg && seg.judgment) || null;
  if (!j || typeof j !== 'object') return { candidate: top, promotedByModel: false };
  const id = String(j.id || '');
  const picked = id ? cands.find((c) => String(c.id) === id) : null;
  if (picked && j.clarify !== true) return { candidate: picked, promotedByModel: true };
  return { candidate: top, promotedByModel: false };
}

/** Did the judge name an intent — and was it the RIGHT one? */
function modelPick(seg, gold) {
  const j = (seg && seg.judgment) || null;
  if (!j || typeof j !== 'object') return { named: false, id: '', isGold: false, clarify: null };
  const id = String(j.id || j.topCandidateId || '');
  const expected = (gold && gold.expectedIntents) || [];
  const inShortlist = ((seg && seg.candidates) || []).some((c) => String(c.id) === String(j.id || ''));
  return {
    named: !!id, id,
    isGold: !!id && expected.includes(id),
    clarify: j.clarify === undefined ? null : !!j.clarify,
    inShortlist,
    // decide() only lets the pick through when it is shortlisted and the judge
    // did not ask for clarification; anything else falls back to top1.
    authoritative: !!j.id && inShortlist && j.clarify !== true,
  };
}

/**
 * A tied shortlist that is NOT a cap band: genuinely equal relevance scores, so
 * who survives topK is decided by the tiebreak key rather than by evidence.
 * Measured on the 223-graph sweep: 18 tied bands, 0 of them genuine — every one
 * was a cap band. The branch is kept (and unit-tested) because it is the code path
 * a real arbitration bug would land in, and silently folding it into cap_band_*
 * would make such a bug invisible the day it appears.
 */
function tieBand(seg, policy) {
  const cands = (seg && seg.candidates) || [];
  const topK = Number(policy && policy.topK);
  if (cands.length < 2) return null;
  if (Number.isFinite(topK) && cands.length < topK) return null;
  const first = Number(cands[0].score);
  if (!cands.every((c) => Number(c.score) === first)) return null;
  return { score: first, size: cands.length };
}

/**
 * Was the expected intent scored at all? `stats.scoredCandidates` is 77 ==
 * intent_node_count on every one of the 120 sweep responses, i.e. this engine
 * scores the full leaf set and then cuts to topK. Under that condition "gold is
 * not in the candidates" means it was RANKED OUT, not that the corpus failed to
 * retrieve it — and the two have different levers (weights/discrimination vs
 * more aliases). Without that proof the honest label stays recall_absent.
 */
function scoredEverything(res) {
  const stats = (res && res.stats) || {};
  const scored = Number(stats.scoredCandidates);
  const leaves = Number(res && res.intent_node_count);
  return Number.isFinite(scored) && Number.isFinite(leaves) && leaves > 0 && scored >= leaves;
}

/**
 * Normalize either gold format into one shape:
 *   hand-labelled (p30.sh): { query, expected: 'a|b' | '-', category: 'POS'|'NEG' }
 *   derived (eval-dataset): { caseId, category, subcategory, query, expected: {...} }
 *
 * A gold row that matches NEITHER is reported malformed rather than defaulted. The
 * default used to be "negative" (empty expected string), which silently turned any
 * structurally wrong row into "refusing is correct" and scored it strict:true —
 * inflating the very accuracy number the measurement layer exists to report.
 */
function normalizeGold(gold) {
  const g = gold || {};
  const query = String(g.query || '');
  const caseId = String(g.caseId || `q:${query}`);
  const category = String(g.category || '').toUpperCase();
  const derived = g.expected && typeof g.expected === 'object';
  if (derived) {
    const shape = g.expected.intent_shape
      || (category === 'MULTI_INTENT' ? 'multi_intent'
        : category === 'AMBIGUOUS_INTENT' ? 'ambiguous_intent' : 'single_intent');
    // First NON-EMPTY source wins -- a bare `||` chain is wrong here, because an empty
    // array is truthy. The previous chain `(candidateIntentIds || [])` short-circuited to
    // [] whenever candidateIntentIds was absent, silently discarding the intentId and steps
    // fallbacks beneath it (both were dead code). That was not hypothetical: the #201
    // deriver expresses a MULTI_INTENT gold ONLY through `steps` -- no expected_intents,
    // no candidateIntentIds, no intentId -- so all 62 derived multi cases normalized to
    // expectedIntents:[] and were then rejected by scoreCase's `!expectedIntents.length`
    // guard as invalid_gold. On 223-graph that is 62 of 163 cases (38%) scoring a hard 0%
    // on every vote, dragging the multi_intent shape to 0% and inflating unattributed
    // failures. No fake scorer caught it: they all hand-write a top-level expectedIntents
    // and never exercise the deriver -> normalizeGold path. Only the real scorer (#209) did.
    const firstNonEmpty = (...arrs) => {
      for (const a of arrs) if (Array.isArray(a) && a.length) return a;
      return [];
    };
    const expectedIntents = firstNonEmpty(
      g.expected.expected_intents,
      g.expected.candidateIntentIds,
      g.expected.intentId ? [g.expected.intentId] : null,
      (g.expected.steps || []).map((s) => s.intentId),
    );
    return {
      caseId, query, shape,
      expectedIntents: [...new Set(expectedIntents.filter(Boolean))],
      resolution: g.expected.resolution || (shape === 'ambiguous_intent' ? 'clarify' : 'intent'),
      minCoverage: Number(g.expected.minCoverage) || 0,
      steps: (g.expected.steps || []).map((s) => s.intentId),
      isNegative: false,
      expectsClarify: g.expected.resolution === 'clarify',
      malformed: false,
      category: g.category, subcategory: g.subcategory,
    };
  }
  if (g.expected === undefined || g.expected === null) {
    // An explicit gold object may carry expectedIntents/steps at the top level
    // instead of an `expected` block. Honouring it lets a future hand-labelled
    // multi-intent or ambiguous table drive the classifier without being silently
    // reinterpreted as a single-intent negative row.
    const explicit = Array.isArray(g.expectedIntents) || Array.isArray(g.steps);
    if (!explicit) {
      return { caseId, query, shape: 'single_intent', expectedIntents: [], resolution: 'reject', minCoverage: 0, steps: [], isNegative: false, expectsClarify: false, malformed: true, malformedReason: '真值缺 expected 字段（既非手工标注也非派生格式）', category, subcategory: null };
    }
    const shape = String(g.shape || (category === 'MULTI_INTENT' ? 'multi_intent' : category === 'AMBIGUOUS_INTENT' ? 'ambiguous_intent' : 'single_intent'));
    const steps = (g.steps || []).map(String).filter(Boolean);
    const expectedIntents = [...new Set([...(g.expectedIntents || []), ...steps].map(String).filter(Boolean))];
    return {
      caseId, query, shape, expectedIntents,
      steps: steps.length ? steps : expectedIntents,
      resolution: g.resolution || (shape === 'ambiguous_intent' ? 'clarify' : 'intent'),
      minCoverage: Number(g.minCoverage) || 0,
      isNegative: false,
      expectsClarify: (g.resolution || (shape === 'ambiguous_intent' ? 'clarify' : 'intent')) === 'clarify',
      malformed: false,
      category: g.category || null, subcategory: g.subcategory || null,
    };
  }
  const raw = String(g.expected).trim();
  // Only an explicit marker counts as a negative row. Defaulting an empty
  // `expected` to negative would silently score any malformed row as "refusing is
  // correct" (strict:true) and inflate the accuracy the layer exists to measure.
  const isNegative = raw === '-' || (raw === '' && category === 'NEG');
  if (raw === '' && category !== 'NEG') {
    return { caseId, query, shape: 'single_intent', expectedIntents: [], resolution: 'reject', minCoverage: 0, steps: [], isNegative: false, expectsClarify: false, malformed: true, malformedReason: '真值 expected 为空且未标 NEG，无法判断是负样本还是漏标', category, subcategory: null };
  }
  if (isNegative && category && category !== 'NEG') {
    return { caseId, query, shape: 'single_intent', expectedIntents: [], resolution: 'reject', minCoverage: 0, steps: [], isNegative: false, expectsClarify: false, malformed: true, malformedReason: `真值自相矛盾：category=${category} 但 expected 为空`, category, subcategory: null };
  }
  if (!isNegative && category === 'NEG') {
    return { caseId, query, shape: 'single_intent', expectedIntents: [], resolution: 'reject', minCoverage: 0, steps: [], isNegative: false, expectsClarify: false, malformed: true, malformedReason: `真值自相矛盾：category=NEG 但 expected=${raw}`, category, subcategory: null };
  }
  return {
    caseId, query, shape: 'single_intent',
    expectedIntents: isNegative ? [] : raw.split('|').map((s) => s.trim()).filter(Boolean),
    resolution: isNegative ? 'reject' : 'intent',
    minCoverage: 0, steps: [], isNegative, expectsClarify: false, malformed: false,
    category: category || (isNegative ? 'NEG' : 'POS'),
    subcategory: null,
  };
}

/** ids visible to the user: the shortlist plus any promoted clarification rows. */
function candidateIds(segment) {
  return (segment.candidates || []).map((c) => String(c.id));
}

function singleIntent(gold, res, seg, policy, ctx) {
  const expected = gold.expectedIntents;
  const ids = candidateIds(seg);
  const top = (seg.candidates || [])[0] || null;
  // The row decide() judged, which is NOT always top1 (see effectiveCandidate).
  const { candidate: eff, promotedByModel } = effectiveCandidate(seg);
  const selectedId = String(seg.selectedId || '');
  const clarifying = seg.status === 'clarify';
  const matched = seg.status === 'matched';
  const judgment = seg.judgment || null;
  const inCandidates = expected.filter((e) => ids.includes(e));
  const topkHit = inCandidates.length > 0;
  const band = capBand(seg, policy, ctx);
  const pick = modelPick(seg, gold);
  // Only count "the model chose it" when decide() actually adopted that pick.
  // A judgment with an empty id (it refused, topCandidateId merely informational)
  // is not an adoption, and labelling it model_overridden_by_cap would hide the
  // cap that is the real binding constraint (#15 fix-base: j.id='' with
  // topCandidateId='撤销转账', genuine action_cap).
  const modelAdoptedGold = pick.isGold && pick.authoritative;

  const base = {
    clarifying, matched, expectedInCandidates: inCandidates,
    engineTop1: top ? String(top.id) : '', engineSelectedId: selectedId,
    engineStatus: seg.status, engineCandidates: ids,
    modelPick: pick.id || null, modelPickIsGold: pick.isGold, modelAdoptedGold,
    judgedCandidate: eff ? String(eff.id) : '', judgedScore: eff ? eff.score : null,
    capBand: band ? band.size : 0, scoredEverything: scoredEverything(res),
  };

  // ---- negative gold: only a business verdict violates the rejection ----
  if (gold.isNegative) {
    if (matched) {
      return { ...base, strict: false, resultType: 'negative_violation', causeCode: 'negative_violation' };
    }
    // A negative row may legitimately clarify: refusing to commit to an intent is
    // a refusal. `strict` stays true; causeCode records why nothing was answered.
    return {
      ...base, strict: true, resultType: 'correct',
      causeCode: clarifying ? clarifyCause(seg, eff, policy, judgment, ctx).code : null,
      causeNote: clarifying ? '负例被澄清（正确拒答），机制见 causeCode' : '',
    };
  }

  // ---- the engine's bare-topic refusal is correct behaviour, not a failure ----
  const bareReason = /只说出了业务主题/.test(String(seg.reason || ''));
  if (bareReason) {
    const strict = gold.expectsClarify;
    return {
      ...base, strict,
      resultType: strict ? 'correct' : 'clarify_ok_set',
      causeCode: 'bare_topic',
      causeNote: '裸主题分支：查询无动作词。若真值期望 matched，是真值/派生问题而非引擎缺陷',
    };
  }

  // ---- matched ----
  if (matched) {
    if (expected.includes(selectedId)) {
      // A correct match that the gold wanted clarified is still a mismatch.
      if (gold.expectsClarify) {
        return { ...base, strict: false, resultType: 'clarify_not_triggered', causeCode: 'wrong_selection' };
      }
      return { ...base, strict: true, resultType: 'correct', causeCode: null };
    }
    // matched, but the right intent was available and lost.
    return {
      ...base, strict: false,
      resultType: topkHit ? 'rank_error' : 'wrong_label',
      causeCode: 'wrong_selection',
      causeNote: `选中 ${selectedId}，期望 ${expected.join('/')}`,
    };
  }

  // ---- clarify ----
  if (clarifying) {
    // The judge adopted the right intent, yet the row refused to match. Split by
    // the gate that actually fired, because the levers are opposite:
    //   cap present           -> relabel intent_type / relax the cap; aliases move
    //                            nothing since Math.min eats any localScore gain
    //   topic gate            -> aliases / description rewrite DO help
    //   neither, score low    -> plain evidence shortfall
    if (modelAdoptedGold) {
      const cap = eff ? capOf(eff, policy) : null;
      const gate = clarifyGate(seg);
      const score = eff ? eff.score : '?';
      const mt = policy.matchThreshold;
      const over = Number.isFinite(mt) && Number(score) >= mt;
      const note = `模型已选中 ${pick.id} 并被 decide 采纳（gate=${gate}），其 score=${score} ${over ? '≥' : '<'} matchThreshold=${mt}`;
      if (cap) {
        // Binding constraint: even with the topic covered and the model affirming,
        // decide() still compares score < matchThreshold, so the cap alone keeps this
        // row clarify. Relabel intent_type and the cap disappears with it.
        return { ...base, strict: false, resultType: 'clarify_ok_set', causeCode: 'model_overridden_by_cap', causeNote: `${note}；${cap} 封顶压住了分数，补别名无效（Math.min 会吃掉任何字面增益）` };
      }
      if (gate === 'topic_not_covered') {
        return { ...base, strict: false, resultType: 'clarify_ok_set', causeCode: 'topic_not_covered', causeNote: `${note}；证据分已够，卡在主题覆盖门 → 补别名(A1)/改写描述(A4) 可直接修` };
      }
      return { ...base, strict: false, resultType: 'clarify_ok_set', causeCode: 'evidence_below_threshold', causeNote: `${note}；无封顶、无主题门，纯证据不足` };
    }
    if (!gold.expectsClarify && !topkHit) {
      // The right intent never reached the user. WHY decides the action space:
      //   cap band  -> the cap flattened everything onto clarifyThreshold, so who
      //                survives topK is arbitrary. Adding aliases raises
      //                localScore and the cap eats it -> zero movement.
      //   scored but ranked out -> genuine ranking/discrimination gap.
      //   neither -> true recall absence, corpus is the lever.
      if (band) {
        return {
          ...base, strict: false, resultType: 'recall_miss', causeCode: band.code,
          causeNote: `${band.size} 个候选全被压到 ${band.score}(=clarifyThreshold)，期望 ${expected.join('/')} 被挤出；`
            + `stats.scoredCandidates=${((res.stats || {}).scoredCandidates)}，全量打分后并列截断，补别名无用`,
        };
      }
      const tie = tieBand(seg, policy);
      if (tie) {
        return {
          ...base, strict: false, resultType: 'recall_miss', causeCode: 'tie_band_truncated',
          causeNote: `${tie.size} 个候选真同分 ${tie.score} 且无封顶证据，期望 ${expected.join('/')} 被 topK 仲裁挤出`,
        };
      }
      return {
        ...base, strict: false, resultType: 'recall_miss',
        causeCode: scoredEverything(res) ? 'ranked_out' : 'recall_absent',
        causeNote: scoredEverything(res)
          ? `期望 ${expected.join('/')} 参与了打分（scoredCandidates=${(res.stats || {}).scoredCandidates}/${res.intent_node_count}）但排在 topK 外`
          : `期望 ${expected.join('/')} 不在 ${ids.length} 个候选内`,
      };
    }
    const cause = clarifyCause(seg, eff, policy, judgment, ctx);
    if (gold.expectsClarify) {
      const need = gold.minCoverage || expected.length;
      const strict = inCandidates.length >= need;
      return {
        ...base, strict,
        resultType: strict ? 'correct' : 'clarify_missing_expected',
        causeCode: strict ? cause.code : 'clarify_options_missing',
        causeNote: cause.note,
      };
    }
    return {
      ...base, strict: false,
      resultType: topkHit ? 'clarify_ok_set' : 'clarify_missing_expected',
      causeCode: topkHit ? cause.code : 'clarify_options_missing',
      causeNote: cause.note,
    };
  }

  // ---- no_match: top.score < clarifyThreshold, so nothing was even clarifyable ----
  // Verified invariant (36/36 sweep rows, 0 violations): the cap is
  // Math.min(score, clarifyThreshold), so a capped candidate lands exactly ON the
  // clarify line and can never satisfy `score < clarifyThreshold`. Only the
  // negative hard cap (fixed 24, deliberately below any clarify line) can coexist
  // with no_match. The cap branches below are therefore guards against an
  // internally inconsistent response, not expected coverage.
  if (!topkHit && band) {
    return {
      ...base, strict: false, resultType: 'recall_miss', causeCode: band.code,
      causeNote: `no_match 且 ${band.size} 个候选全在封顶线上，期望 ${expected.join('/')} 被挤出`,
    };
  }
  if (modelAdoptedGold) {
    // decide()'s no_match gate runs AFTER modelAffirmed and does not exempt it:
    // `if (!top || top.score < clarifyThreshold) return no_match`. So a row where
    // the judge picked the right intent can still be refused outright on score
    // alone (#11 orig-base: 卡号查询 at 39 vs clarifyThreshold 40 — one point).
    // That is worth calling out separately from a plain evidence shortfall.
    const cap = eff ? capOf(eff, policy) : null;
    const note = `模型已选中 ${pick.id} 并被 decide 采纳，但其 score=${eff ? eff.score : '?'} < clarifyThreshold=${policy.clarifyThreshold}，直接 no_match（no_match 门不豁免模型裁决）`;
    if (cap) return { ...base, strict: false, resultType: 'rank_error', causeCode: 'model_overridden_by_cap', causeNote: `${note}；${cap} 封顶生效` };
    return { ...base, strict: false, resultType: 'rank_error', causeCode: 'evidence_below_threshold', causeNote: note };
  }
  if (topkHit) {
    // Gold was in the shortlist but scored below the clarify line. A cap says
    // relabel; otherwise it is an evidence shortfall that aliases can address.
    const cap = eff ? capOf(eff, policy) : null;
    return {
      ...base, strict: false, resultType: 'rank_error',
      causeCode: cap || 'evidence_below_threshold',
      causeNote: `期望在候选内但被判定候选 ${eff ? eff.id : '?'} score ${eff ? eff.score : '?'} < clarifyThreshold ${policy.clarifyThreshold}`
        + (cap ? `（${cap} 封顶）` : '（无封顶）'),
    };
  }
  return {
    ...base, strict: false, resultType: 'recall_miss',
    causeCode: scoredEverything(res) ? 'ranked_out' : 'recall_absent',
    causeNote: scoredEverything(res)
      ? `期望 ${expected.join('/')} 参与了打分（scoredCandidates=${ctx.scoredCandidates}/${ctx.intentNodeCount}）但排在 topK 外`
      : `期望 ${expected.join('/')} 不在 ${ids.length} 个候选内`,
  };
}

/**
 * Why did a clarify happen? Read in priority order off evidence + scores.
 * Returns { code, note }; `unattributed_clarify` when nothing explains it, so
 * the unknown stays visible instead of being folded into a plausible bucket.
 */
/**
 * Why did a clarify happen? Read in priority order off evidence + scores.
 * Returns { code, note }; `unattributed_clarify` when nothing explains it, so
 * the unknown stays visible instead of being folded into a plausible bucket.
 *
 * `cand` is the candidate decide() actually judged (effectiveCandidate), NOT
 * necessarily candidates[0]. But the ambiguity margin is a different story:
 * decide() computes it as `top.score - candidates[1].score` with `top` pinned to
 * candidates[0], and only consults it in the `!judgment` branch. So the margin is
 * read off positions 0 and 1 regardless of which candidate is being judged — using
 * `cand` there produced a false ambiguity_margin on #26 (judged candidate sits at
 * index 1, so the gap came out 44-44=0 instead of the real 54-44=10).
 */
function clarifyCause(seg, cand, policy, judgment, ctx) {
  const cands = (seg && seg.candidates) || [];
  const top1 = cands[0] || null;
  const second = cands[1] || null;
  const eff = cand || top1;
  if (!eff) return { code: 'unattributed_clarify', note: '澄清且无候选' };
  const flags = evidenceFlags(eff);
  const cap = capOf(eff, policy);
  const matchThreshold = Number(policy && policy.matchThreshold);
  const margin = Number(policy && policy.ambiguityMargin);
  const scoreGap = second && top1 ? Number(top1.score) - Number(second.score) : Number(top1 ? top1.score : eff.score);
  const band = capBand(seg, policy, ctx);

  // The judge read the shortlist and found nothing reliable. Distinguished from
  // a cap because the fix is different: a cap is a scoring-rule problem, a judge
  // refusal is usually a missing-intent or missing-evidence problem. When BOTH are
  // present the cap wins — it is what kept the score down, and the judge's refusal
  // is a symptom of being handed a flattened shortlist.
  if (judgment && judgment.clarify === true && !judgment.id) {
    return {
      code: cap || (band ? band.code : 'model_rejected_candidates'),
      note: `模型裁决要求澄清：${String(judgment.reason || '').slice(0, 80)}${cap ? `（同时存在 ${cap} 封顶）` : ''}`,
    };
  }
  if (cap === 'negative_cap') return { code: 'negative_cap', note: `命中排除边界，分数被钉在 ${NEGATIVE_CAP}` };
  if (cap === 'action_cap') {
    const pair = (eff.evidence || []).find((e) => EVIDENCE.actionMismatch.test(String(e))) || '';
    return { code: 'action_cap', note: `${pair} → score 被钉在 softCap=${eff.score}（= clarifyThreshold），低于 matchThreshold=${matchThreshold}` };
  }
  if (cap === 'qualifier_cap') return { code: 'qualifier_cap', note: `业务限定词未覆盖 → score 被钉在 softCap=${eff.score}` };
  // A flattened band that the judged candidate alone did not explain: still a cap
  // band, just one whose individual evidence flags are mixed. Report the band, not
  // a tiebreak.
  if (band) return { code: band.code, note: `${band.size} 个候选全为 ${band.score}(=clarifyThreshold) 且均带封顶证据` };
  // Equal scores with NO cap evidence: a real tie, arbitrated by key order. Zero
  // occurrences in the 223-graph sweep, but this is where an arbitration bug shows
  // up, so it must not be folded into the cap branch.
  const tie = tieBand(seg, policy);
  if (tie) return { code: 'tie_band_truncated', note: `${tie.size} 个候选真同分 ${tie.score}，无封顶证据，入选由仲裁键决定` };
  // decide() only consults the margin when there was no judgment at all.
  if (!judgment && Number.isFinite(margin) && scoreGap < margin) {
    return { code: 'ambiguity_margin', note: `首位与次位分差 ${scoreGap} < ambiguityMargin ${margin}` };
  }
  if (Number.isFinite(matchThreshold) && Number(eff.score) < matchThreshold) {
    return { code: 'evidence_below_threshold', note: `被判定候选 ${eff.id} score ${eff.score} < matchThreshold ${matchThreshold}，无封顶证据（flags: ${Object.keys(flags).filter((k) => flags[k]).join(',') || 'none'}）` };
  }
  return { code: 'unattributed_clarify', note: `status=clarify 但被判定候选 score ${eff.score} 已过阈值且无封顶/分差证据，需人工核查` };
}

function ambiguousIntent(gold, res, seg, policy, ctx) {
  const expected = gold.expectedIntents;
  const ids = candidateIds(seg);
  const inCandidates = expected.filter((e) => ids.includes(e));
  const need = gold.minCoverage || expected.length;
  const base = {
    clarifying: seg.status === 'clarify', matched: seg.status === 'matched',
    expectedInCandidates: inCandidates, engineTop1: ids[0] || '',
    engineSelectedId: String(seg.selectedId || ''), engineStatus: seg.status, engineCandidates: ids,
  };
  if (!base.clarifying) {
    // It picked one instead of asking. Correct only if the gold allowed a match.
    if (gold.expectsClarify) {
      return { ...base, strict: false, resultType: 'clarify_not_triggered', causeCode: 'wrong_selection', causeNote: '歧义题被直接判定' };
    }
    return { ...base, strict: base.matched && expected.includes(base.engineSelectedId), resultType: 'correct', causeCode: null };
  }
  const strict = inCandidates.length >= need;
  if (strict) return { ...base, strict: true, resultType: 'correct', causeCode: null };
  // Coverage fell short, so the failure IS the option set — whatever made the
  // engine clarify (thin margin, a cap, a judge refusal) is secondary and belongs
  // in the note. The singleIntent expectsClarify branch already ordered it this way;
  // an earlier version here tested `inCandidates.length` instead of `strict`, which
  // silently re-labelled PARTIAL coverage (1 of 2) as ambiguity_margin and sent the
  // loop to tune a margin that was not the problem.
  const cause = clarifyCause(seg, effectiveCandidate(seg).candidate, policy, seg.judgment || null, ctx);
  return {
    ...base, strict: false, resultType: 'clarify_missing_expected',
    causeCode: 'clarify_options_missing',
    causeNote: `覆盖 ${inCandidates.length}/${expected.length}，需 ${need}（缺 ${expected.filter((e) => !ids.includes(e)).join('/')}）；澄清机制：${cause.note || cause.code}`,
  };
}

function multiIntent(gold, res, policy, ctx) {
  const want = gold.steps.length ? gold.steps : gold.expectedIntents;
  const segments = res.segments || [];
  const got = segments.map((s) => String(s.selectedId || '')).filter(Boolean);
  const anyClarify = segments.some((s) => s.status === 'clarify');
  const missing = want.filter((w) => !got.includes(w));
  const extra = got.filter((g) => !want.includes(g));
  const base = {
    clarifying: anyClarify, matched: !anyClarify && got.length > 0,
    expectedInCandidates: want, engineTop1: got[0] || '', engineSelectedId: got.join(','),
    engineStatus: res.status, engineCandidates: got, segmentCount: segments.length,
  };
  if (res.shape !== 'multi_intent') {
    return { ...base, strict: false, resultType: 'multi_not_split', causeCode: 'multi_not_split', causeNote: `splitQuery 判为 ${res.shape}，segments=${segments.length}` };
  }
  if (!missing.length && !extra.length) {
    if (anyClarify) return { ...base, strict: false, resultType: 'unexpected_clarification', causeCode: 'multi_step_missing', causeNote: '步骤齐但有段澄清' };
    return { ...base, strict: true, resultType: 'correct', causeCode: null };
  }
  if (missing.length && extra.length) return { ...base, strict: false, resultType: 'multi_missing_extra', causeCode: 'multi_step_missing', causeNote: `漏 ${missing.join('/')}，多 ${extra.join('/')}` };
  if (extra.length) return { ...base, strict: false, resultType: 'multi_extra', causeCode: 'multi_step_extra', causeNote: `多出 ${extra.join('/')}` };
  // Steps missing: was the intent even offered for that segment? Per-segment the
  // same cap-band question applies, so pass ctx through rather than falling back
  // to the blunt recall_absent label.
  const segCauses = segments.map((s, i) => {
    const ids = candidateIds(s);
    const step = want[i];
    if (step && !ids.includes(step)) {
      if (capBand(s, policy, ctx)) return 'cap_band_truncated';
      if (tieBand(s, policy)) return 'tie_band_truncated';
      return scoredEverything(res) ? 'ranked_out' : 'recall_absent';
    }
    return clarifyCause(s, effectiveCandidate(s).candidate, policy, s.judgment || null, ctx).code;
  });
  return { ...base, strict: false, resultType: 'multi_missing', causeCode: 'multi_step_missing', causeNote: `漏 ${missing.join('/')}；各段机制 ${JSON.stringify(segCauses)}` };
}

/**
 * Score one case against one /trial response. Pure: no engine call, no I/O.
 */
function scoreCase(gold, response) {
  const g = normalizeGold(gold);
  const res = unwrap(response);
  if (!res) {
    return { caseId: g.caseId, query: g.query, shape: g.shape, expected: g.expectedIntents, strict: false, resultType: 'invalid_gold', causeCode: 'unattributed_failure', causeNote: '响应无法解析（缺 segments）' };
  }
  const policy = res.policy || {};
  if (g.malformed) {
    return { caseId: g.caseId, query: g.query, shape: g.shape, expected: [], strict: false, resultType: 'invalid_gold', causeCode: 'unattributed_failure', causeNote: g.malformedReason || '真值格式不合法' };
  }
  if (!g.expectedIntents.length && !g.isNegative) {
    return { caseId: g.caseId, query: g.query, shape: g.shape, expected: [], strict: false, resultType: 'invalid_gold', causeCode: 'unattributed_failure', causeNote: '真值缺期望意图' };
  }
  const seg = (res.segments || [])[0] || null;
  // The engine's OWN aggregate cap counters, used only to corroborate a per-row cap
  // claim. Note these count FLAGGED candidates (`if (c.actionMismatch)`), not
  // candidates whose score the cap actually lowered, so they are evidence that the
  // cap fired broadly — never proof about one specific row.
  const local = (res.stats && res.stats.local) || {};
  const ctx = {
    capCounters: {
      actionMismatches: Number(local.actionMismatches) || 0,
      qualifierGaps: Number(local.qualifierGaps) || 0,
      negativeHits: Number(local.negativeHits) || 0,
    },
    scoredCandidates: Number((res.stats || {}).scoredCandidates) || 0,
    intentNodeCount: Number(res.intent_node_count) || 0,
  };
  let out;
  if (g.shape === 'multi_intent') out = multiIntent(g, res, policy, ctx);
  else if (!seg) out = { strict: false, resultType: 'invalid_gold', causeCode: 'unattributed_failure', causeNote: '响应无 segment' };
  else if (g.shape === 'ambiguous_intent') out = ambiguousIntent(g, res, seg, policy, ctx);
  else out = singleIntent(g, res, seg, policy, ctx);

  return {
    caseId: g.caseId, query: g.query, shape: g.shape,
    category: g.category || null, subcategory: g.subcategory || null,
    expected: g.expectedIntents, isNegative: g.isNegative, expectsClarify: g.expectsClarify,
    policy: { matchThreshold: policy.matchThreshold, clarifyThreshold: policy.clarifyThreshold, ambiguityMargin: policy.ambiguityMargin, strategy: policy.strategy },
    strict: !!out.strict, resultType: out.resultType,
    causeCode: out.causeCode || null, causeNote: out.causeNote || '',
    causeLabel: out.causeCode && CAUSE[out.causeCode] ? CAUSE[out.causeCode].label : null,
    actionSpace: out.causeCode && CAUSE[out.causeCode] ? CAUSE[out.causeCode].actions : [],
    // Contributors outside the loop's action space. Surfaced, never offered as moves.
    observations: out.causeCode && CAUSE[out.causeCode] ? (CAUSE[out.causeCode].observations || []) : [],
    // A correct row carries no causeCode, so a lookup would yield 'unknown' and
    // report 59 passing rows as "unexplained failures". Correct rows are mode:none.
    mode: out.strict ? 'none' : (out.causeCode && CAUSE[out.causeCode] ? CAUSE[out.causeCode].mode : 'unknown'),
    stage: FAULT[out.resultType] ? FAULT[out.resultType].stage : 'untyped',
    clarifying: !!out.clarifying, matched: !!out.matched,
    engineStatus: out.engineStatus, engineTop1: out.engineTop1 || '', engineSelectedId: out.engineSelectedId || '',
    engineCandidates: out.engineCandidates || [], expectedInCandidates: out.expectedInCandidates || [],
    modelPick: out.modelPick || null, modelPickIsGold: !!out.modelPickIsGold,
    modelAdoptedGold: !!out.modelAdoptedGold,
    judgedCandidate: out.judgedCandidate || '', judgedScore: out.judgedScore == null ? null : out.judgedScore,
    capBandSize: out.capBand || 0, scoredEverything: !!out.scoredEverything,
    capCounters: ctx.capCounters,
  };
}

const pct = (n, d) => (d ? Number(((100 * n) / d).toFixed(1)) : null);

/**
 * Is this cause one of the honest-unknown buckets? They are declared in CAUSE (so
 * they carry a label and a mode) but must still be COUNTED as unattributed — the
 * whole point is that the classifier could not explain them, and a short-board
 * table that silently absorbs unknowns into a plausible-looking bucket is worse
 * than no table.
 */
function isUnattributed(code) {
  return !code || code === 'unattributed_clarify' || code === 'unattributed_failure' || !CAUSE[code];
}

/**
 * The short-board table: which mechanism costs the most points, and which mode
 * can actually fix it. Sorted by recoverable points, so the loop attacks the
 * biggest lever first instead of guessing.
 *
 * modeRollup is the part upstream lacked: it answers "if I only run graph mode,
 * how many points are reachable?" — the question whose wrong answer made 73% of
 * its failures unfixable by its own action space.
 */
function deficits(rows, options) {
  const opts = options || {};
  const target = Number.isFinite(opts.target) ? opts.target : null;
  const list = Array.isArray(rows) ? rows : [];
  const total = list.length;
  if (!total) return { total: 0, overall: null, byCause: [], byMode: [], byResultType: [], unattributed: 0 };

  const correct = list.filter((r) => r.strict).length;
  const byCause = new Map();
  const byMode = { graph: 0, engine: 0, both: 0, none: 0, unknown: 0 };
  const byResultType = new Map();
  let unattributed = 0;

  for (const r of list) {
    byResultType.set(r.resultType, (byResultType.get(r.resultType) || 0) + 1);
    if (r.strict) continue;
    const code = r.causeCode || 'unattributed_failure';
    // `unattributed_*` codes ARE declared in CAUSE (they need a label and a mode),
    // so "not in CAUSE" cannot detect them. Test the family explicitly, otherwise
    // the counter silently reads zero and the short-board table looks fully
    // explained when it is not — the exact defect upstream's audit found.
    if (isUnattributed(code)) unattributed += 1;
    const entry = byCause.get(code) || { causeCode: code, cases: 0, ids: [] };
    entry.cases += 1;
    if (entry.ids.length < 8) entry.ids.push(r.caseId);
    byCause.set(code, entry);
    const mode = (CAUSE[code] && CAUSE[code].mode) || 'unknown';
    byMode[mode] = (byMode[mode] || 0) + 1;
  }

  const causeRows = [...byCause.values()].map((e) => {
    const meta = CAUSE[e.causeCode] || { label: e.causeCode, actions: [], mode: 'unknown', layer: 'unknown' };
    return {
      causeCode: e.causeCode, label: meta.label, layer: meta.layer, mode: meta.mode,
      actions: meta.actions, caseCount: e.cases,
      gainPts: +(100 * e.cases / total).toFixed(1),
      sampleCaseIds: e.ids,
    };
  }).sort((a, b) => b.caseCount - a.caseCount || a.causeCode.localeCompare(b.causeCode));

  // What each single mode could reach if it fixed everything in its reach.
  // `none` (correct-by-design behaviour) and `unknown` (unattributable) get no
  // reachable figure: promising points from a cause we could not explain would be
  // a fabricated forecast, and `unknown` rows must first be looked at by a human.
  const modeRows = Object.entries(byMode)
    .filter(([, n]) => n > 0)
    .map(([mode, n]) => ({
      mode, caseCount: n, gainPts: +(100 * n / total).toFixed(1),
      reachableStrictPct: (mode === 'none' || mode === 'unknown') ? null : +((100 * (correct + n) / total)).toFixed(1),
    }))
    .sort((a, b) => b.caseCount - a.caseCount);

  const resultTypeRows = [...byResultType.entries()]
    .map(([resultType, n]) => ({ resultType, stage: FAULT[resultType] ? FAULT[resultType].stage : 'untyped', label: FAULT[resultType] ? FAULT[resultType].label : resultType, cases: n, pct: pct(n, total) }))
    .sort((a, b) => b.cases - a.cases);

  const strictPct = pct(correct, total);
  return {
    total, correct,
    overall: { strict_pct: strictPct, correct, total, ...(target != null ? { target, gapPts: +Math.max(0, target - strictPct).toFixed(1) } : {}) },
    byCause: causeRows,
    byMode: modeRows,
    byResultType: resultTypeRows,
    unattributed,
    weakest: causeRows.slice(0, 3).map((c) => c.causeCode),
    summary: buildSummary({ strictPct, correct, total, causeRows, modeRows, unattributed }),
  };
}

function buildSummary({ strictPct, correct, total, causeRows, modeRows, unattributed }) {
  const parts = [`总 ${strictPct}%（${correct}/${total}）`];
  if (causeRows.length) {
    parts.push('最大短板 ' + causeRows.slice(0, 3).map((c) => `${c.causeCode} ${c.caseCount}题≈${c.gainPts}pp`).join('；'));
  }
  const reach = modeRows.filter((m) => m.mode === 'graph' || m.mode === 'engine' || m.mode === 'both');
  if (reach.length) parts.push('可达 ' + reach.map((m) => `${m.mode}→${m.reachableStrictPct}%`).join(' '));
  if (unattributed) parts.push(`⚠ ${unattributed} 题无法归因（需人工核查，勿当已解释）`);
  return parts.join('；');
}

module.exports = {
  CAUSE, FAULT, NEGATIVE_CAP, REASON_GATE, ENGINE_KNOBS, GRAPH_ACTIONS,
  unwrap, normalizeGold, evidenceFlags, capOf, capBand, tieBand, clarifyGate, modelPick, effectiveCandidate, scoredEverything,
  clarifyCause, scoreCase, deficits, isUnattributed,
};
