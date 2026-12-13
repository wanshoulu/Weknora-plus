'use strict';
/**
 * Offline guards for the fault-attribution classifier.
 *
 * Every fixture is a SYNTHETIC /trial response, but its shape was copied from the
 * real 120-response sweep (/tmp/tie-out2) and each asserted premise was checked
 * against lib/intent-draft-trial.js first. No engine call, no I/O: if a fixture
 * stops matching the engine's real output the guard fails loudly rather than
 * silently passing on stale assumptions.
 *
 * The premises these tests defend, all measured on the sweep:
 *   1. stats lives on data.stats, NOT on data.segments[i] — reading seg.stats made
 *      the original tie-band predicate doubly dead (shortlisted was always 0).
 *   2. decide() judges `candidate = selected || top`, so 24/120 rows are decided on
 *      a row other than candidates[0].
 *   3. The ambiguity margin uses positions 0 and 1 and is only consulted when there
 *      is no judgment at all.
 *   4. All 18 tied bands were cap bands (score == clarifyThreshold + cap evidence);
 *      zero were genuine ties. cap_band and tie_band must therefore stay separate
 *      codes — they imply opposite actions.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const CS = require('../tools/case-scoring.js');

const POLICY = { strategy: 'hybrid', topK: 5, matchThreshold: 50, clarifyThreshold: 40, ambiguityMargin: 9, model: 'auto' };

/** A candidate row shaped exactly like the engine's compact() output. */
function cand(id, score, opts) {
  const o = opts || {};
  const evidence = [];
  if (o.exactExpression) evidence.push(`表达精确命中：${o.exactExpression}`);
  if (o.nearExpression) evidence.push(`相近表达：${o.nearExpression}`);
  if (o.actionMismatch) evidence.push(`动作不符：${o.actionMismatch}`);
  if (o.actionAgree) evidence.push(`动作一致：${o.actionAgree}`);
  if (o.qualifierGap) evidence.push('业务限定词未覆盖');
  if (o.negativeHit) evidence.push(`命中排除边界：${o.negativeHit}`);
  if (o.semanticScore != null && o.semanticScore >= 65) evidence.push(`语义相近：${o.semanticScore} 分`);
  return {
    id, name: id, domain: '', intentType: o.intentType || 'QUERY', businessObject: o.businessObject || '',
    score, localScore: o.localScore == null ? 0 : o.localScore, literalEvidence: o.literalEvidence || 0,
    semanticScore: o.semanticScore == null ? 0 : o.semanticScore,
    evidence, fulfillmentKind: 'unconfigured',
  };
}

/** A capped candidate sitting exactly on the clarify line, as the sweep produced. */
const capped = (id, o) => cand(id, 40, Object.assign({ actionMismatch: 'DO/QUERY', qualifierGap: true }, o || {}));

/** A response envelope shaped like the HTTP wrapper around /trial. */
function resp(opts) {
  const o = opts || {};
  const data = {
    query: o.query || '测试查询',
    shape: o.shape || 'single_intent',
    status: o.status || 'clarify',
    segments: o.segments === undefined ? [seg(o)] : o.segments,
    intentCount: o.intentCount == null ? 77 : o.intentCount,
    engine: 'draft_hybrid',
    policy: o.policy || POLICY,
    stats: o.stats || {
      scoredCandidates: o.scored == null ? (o.leaves == null ? 77 : o.leaves) : o.scored,
      localHits: 1, semanticPool: 60, shortlisted: 5, judged: 1, promoted: 0,
      local: o.local || { exactExpressions: 0, nearExpressions: 5, objectHits: 0, partialObjectHits: 0, negativeHits: 0, actionMismatches: 77, qualifierGaps: 77, expressions: [], objects: [], negatives: [], actions: ['DO'], topics: [] },
      graph: {}, semantic: {}, model: {},
    },
    reason: o.reason || '',
    source_node_count: o.sourceNodes == null ? 94 : o.sourceNodes,
    intent_node_count: o.leaves == null ? 77 : o.leaves,
  };
  return { success: true, data };
}

function seg(o) {
  return {
    text: o.text || o.query || '测试查询',
    inferredAction: o.inferredAction || 'DO',
    candidates: o.candidates || [],
    promotedCount: 0,
    judgment: o.judgment === undefined ? null : o.judgment,
    status: o.status || 'clarify',
    selectedId: o.selectedId || '',
    reason: o.reason || '',
    graphBasis: [],
    clarification: typeof o.clarification === 'string' ? o.clarification : '',
  };
}

/** The hand-labelled gold format from /tmp/p30.sh. */
const handGold = (query, expected, category) => ({ query, expected, category });
/** The derived-dataset gold format from tools/eval-dataset.js. */
const derivedGold = (query, expectedIntents, over) => Object.assign({
  caseId: `C-${query}`, category: 'SINGLE_INTENT', query,
  expected: { resolution: 'intent', intent_shape: 'single_intent', expected_intents: expectedIntents },
}, over || {});

// ---------------------------------------------------------------- 1. unwrap
test('unwrap accepts both the HTTP envelope and a bare payload', () => {
  const r = resp({ candidates: [capped('A')] });
  assert.equal(CS.unwrap(r).query, '测试查询');
  assert.equal(CS.unwrap(r.data).query, '测试查询');
  assert.equal(CS.unwrap(null), null);
  assert.equal(CS.unwrap({ nonsense: 1 }), null);
});

// ------------------------------------------- 2. stats lives on data, not segment
test('premise: stats is on the response, never on the segment', () => {
  const r = CS.unwrap(resp({ candidates: [capped('A')] }));
  assert.ok(r.stats && typeof r.stats.scoredCandidates === 'number');
  assert.equal('stats' in r.segments[0], false);
  // A classifier reading seg.stats.shortlisted would get undefined -> 0. That is
  // what made the original tie predicate dead; pin it so it cannot come back.
  assert.equal(r.segments[0].stats, undefined);
});

// ------------------------------------------------------- 3. cap fingerprints
test('capOf reads the cap off the response own clarifyThreshold', () => {
  const p25 = Object.assign({}, POLICY, { clarifyThreshold: 25 });
  // Same graph was swept at ct=40 and at production ct=25; a hardcoded 25 would
  // misattribute one of them.
  assert.equal(CS.capOf(cand('A', 25, { actionMismatch: 'DO/QUERY' }), p25), 'action_cap');
  assert.equal(CS.capOf(cand('A', 40, { actionMismatch: 'DO/QUERY' }), p25), null);
  assert.equal(CS.capOf(cand('A', 40, { actionMismatch: 'DO/QUERY' }), POLICY), 'action_cap');
  assert.equal(CS.capOf(cand('A', 40, { qualifierGap: true }), POLICY), 'qualifier_cap');
  assert.equal(CS.capOf(cand('A', CS.NEGATIVE_CAP, { negativeHit: 'X' }), POLICY), 'negative_cap');
  // On the line but with no cap evidence: not a cap.
  assert.equal(CS.capOf(cand('A', 40, {}), POLICY), null);
  // Above the line with cap evidence: the cap did not bind.
  assert.equal(CS.capOf(cand('A', 70, { actionMismatch: 'DO/QUERY' }), POLICY), null);
});

// ------------------------------------------- 4. cap band vs genuine tie
test('capBand requires full band at clarifyThreshold, every candidate capped, and a full shortlist', () => {
  const ctx = { capCounters: { actionMismatches: 77, qualifierGaps: 77, negativeHits: 0 } };
  const band = seg({ candidates: [capped('A'), capped('B'), capped('C'), capped('D'), capped('E')] });
  assert.equal(CS.capBand(band, POLICY, ctx).code, 'cap_band_truncated');

  // One honest candidate in the band -> NOT a cap band. Checking top1 alone would
  // have hidden a real ranking bug behind the cap label.
  const mixed = seg({ candidates: [capped('A'), capped('B'), capped('C'), capped('D'), cand('E', 40, {})] });
  assert.equal(CS.capBand(mixed, POLICY, ctx), null);

  // Band shorter than topK cannot have pushed anything out.
  const short = seg({ candidates: [capped('A'), capped('B')] });
  assert.equal(CS.capBand(short, POLICY, ctx), null);

  // Band not on the clarify line is not a cap band.
  const offLine = seg({ candidates: [cand('A', 55, { actionMismatch: 'DO/QUERY' }), cand('B', 55, { actionMismatch: 'DO/QUERY' }), cand('C', 55, {}), cand('D', 55, {}), cand('E', 55, {})] });
  assert.equal(CS.capBand(offLine, POLICY, ctx), null);

  // No corroborating aggregate counters -> refuse to claim a cap band.
  assert.equal(CS.capBand(band, POLICY, { capCounters: {} }), null);

  // Negative hard cap band reports negative_cap, not the generic band code.
  const negBand = seg({ candidates: [1, 2, 3, 4, 5].map((i) => cand('N' + i, CS.NEGATIVE_CAP, { negativeHit: 'X' })) });
  assert.equal(CS.capBand(negBand, POLICY, { capCounters: { negativeHits: 5 } }).code, 'negative_cap');
});

test('tieBand catches a genuine tie, which the sweep never produced', () => {
  const equal = seg({ candidates: [1, 2, 3, 4, 5].map((i) => cand('T' + i, 60, {})) });
  assert.equal(CS.tieBand(equal, POLICY).score, 60);
  // A cap band is also tied by score, so tieBand alone cannot separate them —
  // capBand must be consulted first, and that ordering is asserted in the
  // attribution test below.
  const band = seg({ candidates: [capped('A'), capped('B'), capped('C'), capped('D'), capped('E')] });
  assert.ok(CS.tieBand(band, POLICY));
  assert.ok(CS.capBand(band, POLICY, { capCounters: { actionMismatches: 77 } }));
  assert.equal(CS.tieBand(seg({ candidates: [cand('A', 60), cand('B', 59), cand('C', 58), cand('D', 57), cand('E', 56)] }), POLICY), null);
});

// ------------------------------------------- 5. effective candidate (decide parity)
test('effectiveCandidate mirrors decide(): selected || top', () => {
  const picked = seg({
    candidates: [cand('管理他行卡', 41, { qualifierGap: true }), capped('开户行查询', { actionMismatch: null })],
    judgment: { id: '开户行查询', clarify: false, question: '', reason: '语义匹配', topCandidateId: '开户行查询' },
  });
  // #12 orig-base had exactly this shape: top1 uncapped at 41, the judged row
  // capped at 40. Reading top1 reported "no cap", which is the wrong lever.
  assert.equal(CS.effectiveCandidate(picked).candidate.id, '开户行查询');
  assert.equal(CS.effectiveCandidate(picked).promotedByModel, true);

  // A judgment that asked for clarification does NOT promote its pick.
  const refused = seg({
    candidates: [cand('A', 41), cand('B', 40)],
    judgment: { id: 'B', clarify: true, question: '？', reason: '无可靠候选', topCandidateId: 'B' },
  });
  assert.equal(CS.effectiveCandidate(refused).candidate.id, 'A');
  assert.equal(CS.effectiveCandidate(refused).promotedByModel, false);

  // An empty id (refusal with an informational topCandidateId) does not promote.
  const empty = seg({ candidates: [cand('A', 40), cand('B', 39)], judgment: { id: '', clarify: true, topCandidateId: 'B' } });
  assert.equal(CS.effectiveCandidate(empty).candidate.id, 'A');

  // A pick outside the shortlist cannot be adopted.
  const outside = seg({ candidates: [cand('A', 40)], judgment: { id: 'Z', clarify: false } });
  assert.equal(CS.effectiveCandidate(outside).candidate.id, 'A');
  assert.equal(CS.effectiveCandidate(outside).promotedByModel, false);
});

// --------------------------------------------------- 6. the clarify gates
test('clarifyGate maps each decide() gate to its own reason text', () => {
  assert.equal(CS.clarifyGate({ reason: '只说出了业务主题，尚不清楚是咨询、查询还是办理。' }), 'bare_topic');
  assert.equal(CS.clarifyGate({ reason: '“加一个收款人”的限定信息未在候选意图中找到可靠对应，不能直接命中“修改收款人”。' }), 'topic_not_covered');
  assert.equal(CS.clarifyGate({ reason: '没有足够证据命中当前草稿。' }), 'below_clarify');
  assert.equal(CS.clarifyGate({ reason: '多收款人转账：张三、李四，需确认金额分配方式。' }), 'transfer_split');
  assert.equal(CS.clarifyGate({ reason: '候选接近或证据不足，请先确认具体目标。' }), 'threshold_or_judge');
  assert.equal(CS.clarifyGate({ reason: '' }), 'unknown');
});

// ------------------------------------------- 7. margin only applies without judgment
test('ambiguity margin is read off positions 0/1 and only when there is no judgment', () => {
  // #26 orig-new regression: the judged candidate sat at index 1, so a classifier
  // using `cand` computed 44-44=0 and reported a false ambiguity_margin. The real
  // gap is 54-44=10, and a judgment existed, so the margin gate never applied.
  const r = resp({
    candidates: [cand('存款产品持仓查询', 54, { qualifierGap: true }), cand('存款产品产品查询', 44, { qualifierGap: true })],
    judgment: { id: '存款产品产品查询', clarify: false, question: '', reason: '语义最匹配', topCandidateId: '存款产品产品查询' },
  });
  const row = CS.scoreCase(handGold('定期存款利率是多少', '-', 'NEG'), r);
  assert.equal(row.resultType, 'correct'); // negative gold, correctly refused
  assert.equal(row.causeCode, 'evidence_below_threshold');
  assert.notEqual(row.causeCode, 'ambiguity_margin');
  assert.equal(row.judgedScore, 44);

  // With no judgment at all and a thin gap, the margin gate does apply.
  const thin = resp({
    candidates: [cand('A', 45, {}), cand('B', 44, {}), cand('C', 43, {}), cand('D', 42, {}), cand('E', 41, {})],
    judgment: null,
  });
  const row2 = CS.scoreCase(derivedGold('查询A', ['A']), thin);
  assert.equal(row2.causeCode, 'ambiguity_margin');
});

// ------------------------------------------- 8. acceptance: cap band vs clarify_ok_set
test('the #19 pair separates cap_band_truncated from model_overridden_by_cap', () => {
  // orig-new: the expected intent is NOT in the shortlist, whole band capped.
  const origNew = resp({
    query: '帮我加一个收款人',
    candidates: [capped('修改收款人'), capped('删除收款人'), capped('境外收款人名册'), capped('手机号收款设置'), capped('查询收款人')],
    judgment: { id: '', clarify: true, question: '请确认', reason: '无可靠候选', topCandidateId: '修改收款人' },
    reason: '“加一个收款人”的限定信息未在候选意图中找到可靠对应，不能直接命中“修改收款人”。',
  });
  const a = CS.scoreCase(handGold('帮我加一个收款人', '添加收款人', 'POS'), origNew);
  assert.equal(a.resultType, 'recall_miss');
  assert.equal(a.causeCode, 'cap_band_truncated');
  assert.equal(a.capBandSize, 5);
  // The note must say aliases cannot help, or the loop will try them.
  assert.match(a.causeNote, /补别名无用/);

  // fix-new: same cap band, but the expected intent survived into the shortlist and
  // the judge adopted it -> clarify_ok_set with a cap veto.
  const fixNew = resp({
    query: '帮我加一个收款人',
    candidates: [capped('添加收款人'), capped('修改收款人'), capped('删除收款人'), capped('查询收款人'), capped('境外收款人名册')],
    judgment: { id: '添加收款人', clarify: false, question: '', reason: '完全匹配，无需澄清', topCandidateId: '添加收款人' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const b = CS.scoreCase(handGold('帮我加一个收款人', '添加收款人', 'POS'), fixNew);
  assert.equal(b.resultType, 'clarify_ok_set');
  assert.equal(b.causeCode, 'model_overridden_by_cap');
  assert.equal(b.modelAdoptedGold, true);
  assert.match(b.causeNote, /补别名无效/);
  // Opposite action spaces for the two rows — the whole point of the split.
  assert.ok(b.actionSpace.some((s) => s.startsWith('graph:relabel_intent_type')));
  assert.ok(!a.actionSpace.some((s) => s.startsWith('graph:A1')));
});

test('a judged-but-capped row is attributed to the judged row, not to top1', () => {
  // #12 orig-base: top1 41 uncapped, judged row 40 qualifier-capped.
  const r = resp({
    query: '我这张卡是哪个支行开的',
    candidates: [
      cand('管理他行卡', 41, { qualifierGap: true }),
      capped('开户行查询', { actionMismatch: null }),
      cand('C', 39), cand('D', 37), cand('E', 35),
    ],
    judgment: { id: '开户行查询', clarify: false, question: '', reason: '直接匹配', topCandidateId: '开户行查询' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const row = CS.scoreCase(handGold('我这张卡是哪个支行开的', '开户行查询', 'POS'), r);
  assert.equal(row.resultType, 'clarify_ok_set');
  assert.equal(row.causeCode, 'model_overridden_by_cap');
  assert.equal(row.judgedCandidate, '开户行查询');
  assert.equal(row.judgedScore, 40);
  assert.equal(row.engineTop1, '管理他行卡');
  assert.match(row.causeNote, /qualifier_cap/);
});

// ------------------------------------------- 9. topic gate: aliases DO help
test('topic_not_covered is attributed to the graph layer, not to a cap', () => {
  const r = resp({
    candidates: [cand('资信证明', 68, {}), cand('B', 43, {}), cand('C', 42, {}), cand('D', 41, {}), cand('E', 41, {})],
    judgment: { id: '资信证明', clarify: false, question: '', reason: '匹配', topCandidateId: '资信证明' },
    reason: '“资信证明”的限定信息未在候选意图中找到可靠对应，不能直接命中“资信证明”。',
  });
  const row = CS.scoreCase(handGold('开个资信证明', '资信证明', 'POS'), r);
  assert.equal(row.resultType, 'clarify_ok_set');
  assert.equal(row.causeCode, 'topic_not_covered');
  assert.equal(row.mode, 'graph');
  assert.ok(row.actionSpace.some((s) => s.startsWith('graph:A1')));
  // Score is above matchThreshold, so the note must not claim it fell short.
  assert.match(row.causeNote, /score=68 ≥ matchThreshold=50/);
});

// ------------------------------------------- 10. no_match: gate after modelAffirmed
test('no_match does not exempt an affirmative judgment', () => {
  // #11 orig-base: judged 卡号查询 at 39, one point below clarifyThreshold 40.
  const r = resp({
    status: 'no_match',
    candidates: [cand('卡号查询', 39, { nearExpression: '查卡号' }), cand('B', 35), cand('C', 34), cand('D', 33), cand('E', 33)],
    judgment: { id: '卡号查询', clarify: false, question: '', reason: '直接匹配', topCandidateId: '卡号查询' },
    reason: '没有足够证据命中当前草稿。',
  });
  const row = CS.scoreCase(handGold('我卡号是多少我给忘了', '卡号查询', 'POS'), r);
  assert.equal(row.resultType, 'rank_error');
  assert.equal(row.causeCode, 'evidence_below_threshold');
  assert.match(row.causeNote, /no_match 门不豁免模型裁决/);

  // The same query one point higher matches, so the score is the only difference.
  const ok = resp({
    status: 'matched', selectedId: '卡号查询',
    candidates: [cand('卡号查询', 55, { nearExpression: '查卡号' }), cand('B', 39), cand('C', 37), cand('D', 37), cand('E', 37)],
    judgment: { id: '卡号查询', clarify: false, question: '', reason: '直接匹配' },
    reason: '直接匹配',
  });
  const row2 = CS.scoreCase(handGold('我卡号是多少我给忘了', '卡号查询', 'POS'), ok);
  assert.equal(row2.resultType, 'correct');
  assert.equal(row2.strict, true);
  assert.equal(row2.causeCode, null);
});

// ------------------------------------------- 11. ranked_out vs recall_absent
test('a missing expected intent is ranked_out only when the sweep proves full scoring', () => {
  // scoredCandidates == intent_node_count: every leaf was scored, so the gold was
  // ranked out rather than never retrieved -> ranking/weights lever.
  const full = resp({
    leaves: 77, scored: 77, status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const fullRow = CS.scoreCase(derivedGold('查询Z', ['Z']), full);
  assert.equal(fullRow.causeCode, 'ranked_out');
  assert.equal(fullRow.scoredEverything, true);

  // Only 77 of 120 leaves were scored: cannot claim ranked_out, the honest label is
  // recall_absent -> corpus lever (aliases/description).
  const partial = resp({
    leaves: 120, scored: 77, status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const partialRow = CS.scoreCase(derivedGold('查询Z', ['Z']), partial);
  assert.equal(partialRow.causeCode, 'recall_absent');
  assert.equal(partialRow.scoredEverything, false);
});

// ------------------------------------------- 12. negative gold
test('negative gold passes on any refusal and records why', () => {
  const g = handGold('今天天气怎么样', '-', 'NEG');
  assert.equal(CS.scoreCase(g, resp({ status: 'no_match', candidates: [cand('A', 30)], reason: '没有足够证据命中当前草稿。' })).resultType, 'correct');
  const clarified = CS.scoreCase(g, resp({
    status: 'clarify', candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: { id: 'A', clarify: false, reason: 'x' }, reason: '候选接近或证据不足，请先确认具体目标。',
  }));
  assert.equal(clarified.resultType, 'correct');
  assert.equal(clarified.strict, true);
  // Only a committed business verdict violates a rejection.
  const violated = CS.scoreCase(g, resp({
    status: 'matched', selectedId: 'A', candidates: [cand('A', 90, { exactExpression: 'A' })],
    judgment: { id: 'A', clarify: false, reason: 'x' }, reason: '表达、业务对象和动作证据支持该意图。',
  }));
  assert.equal(violated.resultType, 'negative_violation');
  assert.equal(violated.strict, false);
});

// ------------------------------------------- 13. bare topic
test('a bare-topic clarify is correct behaviour when the gold expects clarify', () => {
  const r = resp({
    status: 'clarify', candidates: [cand('月度账单', 60, { nearExpression: 'x' })],
    reason: '只说出了业务主题，尚不清楚是咨询、查询还是办理。',
  });
  const expectsClarify = CS.scoreCase(derivedGold('月度账单', ['月度账单'], {
    expected: { resolution: 'clarify', reason: 'bare_topic', intent_shape: 'single_intent', expected_intents: ['月度账单'] },
  }), r);
  assert.equal(expectsClarify.causeCode, 'bare_topic');
  assert.equal(expectsClarify.strict, true);
  assert.equal(expectsClarify.resultType, 'correct');
  assert.equal(expectsClarify.mode, 'none');

  // A gold that expects a match against a bare topic is a gold/derivation defect,
  // not an engine defect — the engine cannot structurally match it.
  const wantsMatch = CS.scoreCase(derivedGold('月度账单', ['月度账单']), r);
  assert.equal(wantsMatch.resultType, 'clarify_ok_set');
  assert.equal(wantsMatch.causeCode, 'bare_topic');
  assert.equal(wantsMatch.strict, false);
  assert.match(wantsMatch.causeNote, /真值\/派生问题/);
});

// ------------------------------------------- 14. wrong selection
test('a match on the wrong intent is rank_error when gold was available', () => {
  const r = resp({
    status: 'matched', selectedId: '修改收款人',
    candidates: [cand('修改收款人', 88, { exactExpression: 'x' }), cand('添加收款人', 60), cand('C', 40), cand('D', 30), cand('E', 20)],
    judgment: { id: '修改收款人', clarify: false, reason: 'x' },
    reason: '表达、业务对象和动作证据支持该意图。',
  });
  const row = CS.scoreCase(handGold('帮我加一个收款人', '添加收款人', 'POS'), r);
  assert.equal(row.resultType, 'rank_error');
  assert.equal(row.causeCode, 'wrong_selection');
  assert.equal(row.strict, false);
});

// ------------------------------------------- 15. multi-intent
test('multi-intent rows report split failures and per-segment mechanisms', () => {
  const gold = { caseId: 'M1', query: '查余额然后转账', shape: 'multi_intent', expectedIntents: ['余额查询', '普通转账'], steps: ['余额查询', '普通转账'], resolution: 'intent', minCoverage: 0, isNegative: false, expectsClarify: false, category: 'MULTI_INTENT', subcategory: null };
  const notSplit = resp({ shape: 'single_intent', status: 'clarify', segments: [seg({ candidates: [capped('A'), capped('B'), capped('C'), capped('D'), capped('E')] })] });
  const a = CS.scoreCase(gold, notSplit);
  assert.equal(a.resultType, 'multi_not_split');
  assert.equal(a.causeCode, 'multi_not_split');

  const ok = resp({
    shape: 'multi_intent', status: 'matched',
    segments: [
      seg({ status: 'matched', selectedId: '余额查询', candidates: [cand('余额查询', 90, { exactExpression: 'x' })], judgment: { id: '余额查询', clarify: false }, reason: 'ok' }),
      seg({ status: 'matched', selectedId: '普通转账', candidates: [cand('普通转账', 90, { exactExpression: 'x' })], judgment: { id: '普通转账', clarify: false }, reason: 'ok' }),
    ],
  });
  assert.equal(CS.scoreCase(gold, ok).resultType, 'correct');

  const partial = resp({
    shape: 'multi_intent', status: 'clarify',
    segments: [
      seg({ status: 'matched', selectedId: '余额查询', candidates: [cand('余额查询', 90)], judgment: { id: '余额查询', clarify: false }, reason: 'ok' }),
      seg({ status: 'clarify', selectedId: '', candidates: [capped('X'), capped('Y'), capped('Z'), capped('W'), capped('V')], judgment: { id: '', clarify: true, reason: '无可靠候选' }, reason: '候选接近或证据不足' }),
    ],
  });
  const p = CS.scoreCase(gold, partial);
  assert.equal(p.resultType, 'multi_missing');
  assert.match(p.causeNote, /cap_band_truncated/);
});

// ------------------------------------------- 16. ambiguous
test('ambiguous rows need minCoverage of the expected set', () => {
  const gold = { caseId: 'A1', query: '养老金', shape: 'ambiguous_intent', expectedIntents: ['个人养老金账户余额查询', '个人养老金账户明细查询'], steps: [], resolution: 'clarify', minCoverage: 2, isNegative: false, expectsClarify: true, category: 'AMBIGUOUS_INTENT', subcategory: 'shared_surface_over' };
  const covered = resp({
    status: 'clarify',
    candidates: [cand('个人养老金账户余额查询', 45), cand('个人养老金账户明细查询', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  assert.equal(CS.scoreCase(gold, covered).strict, true);

  const uncovered = resp({
    status: 'clarify',
    candidates: [cand('个人养老金账户余额查询', 45), cand('X', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const u = CS.scoreCase(gold, uncovered);
  assert.equal(u.strict, false);
  assert.equal(u.resultType, 'clarify_missing_expected');
  assert.equal(u.causeCode, 'clarify_options_missing');
});

test('a single-intent clarify gold also needs minCoverage, not just any coverage', () => {
  // M11b guard: singleIntent's expectsClarify branch carries the SAME
  // `inCandidates.length >= need` predicate as ambiguousIntent. The ambiguous one
  // was covered; this one was not, so mutating it to `length > 0` survived a full
  // green suite. A single-intent gold can legitimately expect clarify with several
  // acceptable answers (any of the shared-surface leaves), and covering 1 of 2 is
  // a real shortfall: the user could not have picked the missing one.
  const gold = {
    caseId: 'S-CLARIFY', query: '养老金', shape: 'single_intent', resolution: 'clarify',
    expectedIntents: ['个人养老金账户余额查询', '个人养老金账户明细查询'], minCoverage: 2,
  };
  const partial = resp({
    status: 'clarify',
    candidates: [cand('个人养老金账户余额查询', 45), cand('X', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const p = CS.scoreCase(gold, partial);
  assert.equal(p.expectsClarify, true, 'premise: this gold must reach the expectsClarify branch');
  assert.equal(p.shape, 'single_intent');
  assert.equal(p.strict, false);
  assert.equal(p.resultType, 'clarify_missing_expected');
  assert.equal(p.causeCode, 'clarify_options_missing');

  // Full coverage on the same shape passes, so the guard is not just "always fail".
  const full = resp({
    status: 'clarify',
    candidates: [cand('个人养老金账户余额查询', 45), cand('个人养老金账户明细查询', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const f = CS.scoreCase(gold, full);
  assert.equal(f.strict, true);
  assert.equal(f.resultType, 'correct');
  // strict=true keeps the clarify mechanism on record (thin margin here), which is
  // what lets the roll-up explain WHY the engine asked without counting it as a miss.
  assert.equal(f.causeCode, 'ambiguity_margin');
});

// ------------------------------------------- 17. gold normalization
test('normalizeGold accepts both the hand-labelled and derived formats', () => {
  const h = CS.normalizeGold({ query: 'q', expected: 'a|b', category: 'POS' });
  assert.deepEqual(h.expectedIntents, ['a', 'b']);
  assert.equal(h.isNegative, false);
  assert.equal(h.shape, 'single_intent');

  const n = CS.normalizeGold({ query: 'q', expected: '-', category: 'NEG' });
  assert.equal(n.isNegative, true);
  assert.deepEqual(n.expectedIntents, []);
  assert.equal(n.resolution, 'reject');

  const d = CS.normalizeGold(derivedGold('q', ['x']));
  assert.deepEqual(d.expectedIntents, ['x']);
  assert.equal(d.expectsClarify, false);

  const dc = CS.normalizeGold({ query: 'q', category: 'AMBIGUOUS_INTENT', expected: { resolution: 'clarify', candidateIntentIds: ['x', 'y'], minCoverage: 2 } });
  assert.deepEqual(dc.expectedIntents, ['x', 'y']);
  assert.equal(dc.minCoverage, 2);
  assert.equal(dc.shape, 'ambiguous_intent');
});

// ------------------------------- 17b. derived multi_intent gold via steps (#209)
// The #201 deriver writes a MULTI_INTENT gold using ONLY expected.steps (each {order,
// intentId}) -- no expected_intents, no candidateIntentIds, no top-level intentId. This
// is the exact shape deriveEvalDataset produces (probe over 223-graph). Before the fix
// normalizeGold's `||` chain short-circuited on `(candidateIntentIds || [])` -> [],
// so every such case became invalid_gold and scored a permanent 0%.
function derivedMultiGold(query, steps) {
  return {
    caseId: 'multi:' + steps.join(':'), query, category: 'MULTI_INTENT', subcategory: 'sibling_pair',
    expected: {
      resolution: 'multi_intent_plan', intent_shape: 'multi_intent',
      steps: steps.map((intentId, i) => ({ order: i + 1, intentId })),
    },
  };
}

test('normalizeGold reads expectedIntents from steps for a derived multi gold (#209)', () => {
  const g = CS.normalizeGold(derivedMultiGold('查余额然后转账', ['余额查询', '普通转账']));
  assert.equal(g.malformed, false, 'steps-only 的 derived multi 不是 malformed');
  assert.equal(g.shape, 'multi_intent');
  // The whole fix: steps must populate expectedIntents instead of being short-circuited.
  assert.deepEqual(g.expectedIntents, ['余额查询', '普通转账']);
  assert.deepEqual(g.steps, ['余额查询', '普通转账']);
});

test('a derived multi gold is scored, not rejected as invalid_gold (#209 end to end)', () => {
  // The damage was invisible at normalizeGold alone: it surfaced as scoreCase returning
  // invalid_gold (which carries no mode, so the loop counted it as unattributed_failure).
  // Assert the consequence -- a correct multi response must now score 'correct'.
  const gold = derivedMultiGold('查余额然后转账', ['余额查询', '普通转账']);
  const multiResp = {
    shape: 'multi_intent', status: 'matched',
    segments: [
      { text: '查余额', selectedId: '余额查询', status: 'matched', candidates: [] },
      { text: '转账', selectedId: '普通转账', status: 'matched', candidates: [] },
    ],
  };
  const row = CS.scoreCase(gold, multiResp);
  assert.equal(row.resultType, 'correct', '修复前这里是 invalid_gold（expectedIntents 被短路成空）');
  assert.equal(row.strict, true);
  assert.equal(row.causeCode, null);
  assert.equal(row.mode, 'none', 'correct 行必须 mode:none，不能是 undefined/unattributed');
});

test('firstNonEmpty preserves the documented source priority and other shapes (#209)', () => {
  // expected_intents outranks steps when both are present (single_intent derivation).
  const both = CS.normalizeGold({ query: 'q', category: 'SINGLE_INTENT',
    expected: { intent_shape: 'single_intent', expected_intents: ['primary'], steps: [{ order: 1, intentId: 'secondary' }] } });
  assert.deepEqual(both.expectedIntents, ['primary'], 'expected_intents 优先于 steps');

  // candidateIntentIds still wins for ambiguous (unchanged behaviour).
  const amb = CS.normalizeGold({ query: 'q', category: 'AMBIGUOUS_INTENT',
    expected: { resolution: 'clarify', candidateIntentIds: ['a', 'b'], minCoverage: 2 } });
  assert.deepEqual(amb.expectedIntents, ['a', 'b']);

  // The previously-dead intentId branch now works for a single-intent derived gold that
  // carries intentId but no expected_intents/candidateIntentIds.
  const byId = CS.normalizeGold({ query: 'q', category: 'SINGLE_INTENT', expected: { intent_shape: 'single_intent', intentId: 'only' } });
  assert.deepEqual(byId.expectedIntents, ['only']);

  // Empty sources fall through to [] -- a genuinely intentless gold is still malformed-ish
  // (expectedIntents empty), which scoreCase then reports, never silently scores.
  const none = CS.normalizeGold({ query: 'q', category: 'SINGLE_INTENT', expected: { intent_shape: 'single_intent' } });
  assert.deepEqual(none.expectedIntents, []);
});

test('firstNonEmpty skips an EMPTY array source -- the exact bug the || chain had (#209)', () => {
  // The || chain's defect was that an empty array is truthy, so `(candidateIntentIds || [])`
  // returned [] and short-circuited every fallback beneath it (intentId, steps -> dead code).
  // firstNonEmpty fixes that by requiring a.length. Pin the distinction DIRECTLY, because
  // the other tests only cover an absent (undefined) source, and undefined is falsy under
  // both implementations -- so they cannot tell firstNonEmpty apart from `(a || [])`. Only
  // an explicitly-empty array in front of a populated one does.
  const g = CS.normalizeGold({
    query: 'q', category: 'MULTI_INTENT',
    expected: {
      intent_shape: 'multi_intent',
      expected_intents: [],       // explicitly empty -> must be SKIPPED, not returned
      candidateIntentIds: [],     // explicitly empty -> must be SKIPPED, not returned
      steps: [{ order: 1, intentId: 'a' }, { order: 2, intentId: 'b' }],
    },
  });
  assert.deepEqual(g.expectedIntents, ['a', 'b'],
    '两个显式空数组源必须被跳过、落到 steps；退回 (a || []) 会在此短路返回 []');
});

// ------------------------------------------- 18. malformed input
test('malformed gold and unparseable responses are reported, never silently scored', () => {
  assert.equal(CS.scoreCase({ query: 'q', expected: '' }, resp({})).resultType, 'invalid_gold');
  assert.equal(CS.scoreCase(handGold('q', 'a', 'POS'), { nonsense: 1 }).resultType, 'invalid_gold');
  assert.equal(CS.scoreCase(handGold('q', 'a', 'POS'), { success: true, data: { query: 'q', segments: [] } }).resultType, 'invalid_gold');
  // A gold row with NO expected field and no explicit intents/steps must be
  // malformed, not silently defaulted to negative (which would score it strict:true
  // and inflate the accuracy this layer exists to measure).
  assert.equal(CS.scoreCase({ query: 'q', category: 'POS' }, resp({})).resultType, 'invalid_gold');
  assert.equal(CS.normalizeGold({ query: 'q', category: 'POS' }).malformed, true);
  // category and expected contradicting each other is malformed too.
  assert.equal(CS.normalizeGold({ query: 'q', expected: 'x', category: 'NEG' }).malformed, true);
  assert.equal(CS.normalizeGold({ query: 'q', expected: '-', category: 'POS' }).malformed, true);
  // But an explicit top-level shape is honoured, so a future hand-labelled
  // multi-intent table is not reinterpreted as a single-intent negative row.
  const explicitMulti = CS.normalizeGold({ query: 'q', shape: 'multi_intent', steps: ['a', 'b'] });
  assert.equal(explicitMulti.malformed, false);
  assert.equal(explicitMulti.shape, 'multi_intent');
  assert.deepEqual(explicitMulti.expectedIntents, ['a', 'b']);
});

test('a correct row reports mode:none, never unknown', () => {
  // M12 guard: mode was read from CAUSE[causeCode], but a correct row has no
  // causeCode, so it fell through to 'unknown' — reporting 59 passing rows as
  // "unexplained failures" in any mode roll-up that read row.mode directly.
  const ok = CS.scoreCase(handGold('我卡号是多少我给忘了', '卡号查询', 'POS'), resp({
    status: 'matched', selectedId: '卡号查询',
    candidates: [cand('卡号查询', 90, { exactExpression: 'x' })],
    judgment: { id: '卡号查询', clarify: false, reason: 'ok' }, reason: '证据充分',
  }));
  assert.equal(ok.strict, true);
  assert.equal(ok.resultType, 'correct');
  assert.equal(ok.causeCode, null);
  assert.equal(ok.mode, 'none');
});

test('a clarify with a judgment present does not consult the ambiguity margin', () => {
  // M5 guard: decide() only checks the margin in its `!judgment` branch. With a
  // judgment present and a thin top1/second gap, the margin must NOT be blamed —
  // the row is clarify because the judged score is below matchThreshold.
  const r = resp({
    status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    // id names a row outside the shortlist, so effectiveCandidate falls back to top1
    // and modelPick is not authoritative; clarifyCause runs with a judgment present.
    judgment: { id: 'Z', clarify: false, question: '', reason: 'x' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const row = CS.scoreCase(handGold('查询A', 'A', 'POS'), r);
  assert.equal(row.resultType, 'clarify_ok_set');
  assert.equal(row.causeCode, 'evidence_below_threshold');
  assert.notEqual(row.causeCode, 'ambiguity_margin');
  // The same shape with NO judgment does hit the margin gate (gap 1 < 9).
  const noJudge = resp({
    status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  });
  assert.equal(CS.scoreCase(handGold('查询A', 'A', 'POS'), noJudge).causeCode, 'ambiguity_margin');
});

test('a judge mention that decide() did not adopt is not model_overridden_by_cap', () => {
  // M10 guard: judgment.topCandidateId is informational. When the judge actually
  // asked for clarification (id empty), decide() never adopted the pick, so a
  // capped row must be attributed to the cap — not to "the model chose it and a cap
  // vetoed it", which would misreport the cheapest-win bucket.
  const r = resp({
    status: 'clarify',
    candidates: [capped('添加收款人'), capped('修改收款人'), capped('删除收款人'), capped('查询收款人'), capped('境外收款人名册')],
    judgment: { id: '', clarify: true, question: '请确认', reason: '候选均为修改/删除类，无新增', topCandidateId: '添加收款人' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const row = CS.scoreCase(handGold('帮我加一个收款人', '添加收款人', 'POS'), r);
  assert.equal(row.modelAdoptedGold, false);
  assert.equal(row.resultType, 'clarify_ok_set');
  assert.equal(row.causeCode, 'action_cap');
  assert.notEqual(row.causeCode, 'model_overridden_by_cap');
});

test('a genuine tie reached through clarifyCause is tie_band_truncated, not a cap band', () => {
  // M14 guard: with the expected intent IN the shortlist (topkHit), attribution
  // runs through clarifyCause rather than the recall branch. A no-cap equal-score
  // band there must stay tie_band_truncated; folding it into cap_band_truncated
  // would tell the loop to relabel intent_type on rows that have no cap.
  const r = resp({
    status: 'clarify',
    candidates: [cand('A', 60), cand('B', 60), cand('C', 60), cand('D', 60), cand('E', 60)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
    local: { actionMismatches: 0, qualifierGaps: 0, negativeHits: 0 },
  });
  const row = CS.scoreCase(handGold('查询A', 'A', 'POS'), r);
  assert.equal(row.resultType, 'clarify_ok_set');
  assert.equal(row.causeCode, 'tie_band_truncated');
  assert.equal(CS.CAUSE.tie_band_truncated.mode, 'both');
});

// ------------------------------------------- 19. deficits roll-up
test('deficits ranks causes and reports what each mode could reach', () => {
  const rows = [
    CS.scoreCase(handGold('帮我加一个收款人', '添加收款人', 'POS'), resp({
      candidates: [capped('修改收款人'), capped('删除收款人'), capped('境外收款人名册'), capped('手机号收款设置'), capped('查询收款人')],
      judgment: { id: '', clarify: true, reason: '无可靠候选' },
      reason: '“加一个收款人”的限定信息未在候选意图中找到可靠对应，不能直接命中“修改收款人”。',
    })),
    CS.scoreCase(handGold('今天天气怎么样', '-', 'NEG'), resp({ status: 'no_match', candidates: [cand('A', 20)], reason: '没有足够证据命中当前草稿。' })),
    CS.scoreCase(handGold('我卡号是多少', '卡号查询', 'POS'), resp({
      status: 'matched', selectedId: '卡号查询', candidates: [cand('卡号查询', 90, { exactExpression: 'x' })],
      judgment: { id: '卡号查询', clarify: false, reason: 'ok' }, reason: 'ok',
    })),
  ];
  const d = CS.deficits(rows, { target: 85 });
  assert.equal(d.total, 3);
  assert.equal(d.correct, 2);
  assert.equal(d.overall.strict_pct, 66.7);
  assert.equal(d.overall.gapPts, 18.3);
  assert.equal(d.byCause[0].causeCode, 'cap_band_truncated');
  assert.equal(d.byCause[0].caseCount, 1);
  assert.equal(d.unattributed, 0);
  // The cap-band row is mode:both, so a graph-only run could reach 100%.
  const both = d.byMode.find((m) => m.mode === 'both');
  assert.equal(both.caseCount, 1);
  assert.equal(both.reachableStrictPct, 100);
  assert.match(d.summary, /cap_band_truncated/);
});

test('deficits counts unattributable failures instead of folding them in', () => {
  // A clarify above threshold with a judgment that did not refuse, no cap, and no
  // thin margin: nothing explains it, so it must stay visible.
  const r = resp({
    status: 'clarify',
    candidates: [cand('A', 80, { exactExpression: 'A' }), cand('B', 40), cand('C', 30), cand('D', 20), cand('E', 10)],
    judgment: { id: 'Z', clarify: false, question: '', reason: 'x' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  });
  const row = CS.scoreCase(handGold('A', 'A', 'POS'), r);
  assert.equal(row.causeCode, 'unattributed_clarify');
  const d = CS.deficits([row]);
  assert.equal(d.unattributed, 1);
  assert.match(d.summary, /无法归因/);
});

// ------------------------------------------- 20. cause table hygiene
test('every causeCode the classifier can emit is declared with a mode and actions', () => {
  const src = require('node:fs').readFileSync(require.resolve('../tools/case-scoring.js'), 'utf8');
  const emitted = new Set([...src.matchAll(/causeCode:\s*'([a-z_]+)'/g)].map((m) => m[1]));
  for (const code of emitted) {
    assert.ok(CS.CAUSE[code], `causeCode ${code} is emitted but not declared in CAUSE`);
    assert.ok(['graph', 'engine', 'both', 'none', 'unknown'].includes(CS.CAUSE[code].mode), `${code} has an invalid mode`);
    if (CS.CAUSE[code].mode !== 'none' && CS.CAUSE[code].mode !== 'unknown') {
      assert.ok(CS.CAUSE[code].actions.length > 0, `${code} declares a fixable mode but no actions`);
    }
  }
});

test('every resultType is declared in the upstream-compatible FAULT table', () => {
  const src = require('node:fs').readFileSync(require.resolve('../tools/case-scoring.js'), 'utf8');
  const emitted = new Set([...src.matchAll(/resultType:\s*'([a-z_]+)'/g)].map((m) => m[1]));
  for (const t of emitted) assert.ok(CS.FAULT[t], `resultType ${t} is emitted but missing from FAULT`);
});

/**
 * Real reachability: run every scenario through the classifier and assert BOTH the
 * mechanism (causeCode) and the phenomenon (resultType). Source-grep reachability
 * would pass on a cause merely mentioned inside a dead branch, which is exactly how
 * dead vocabulary accumulates in a cause table — the FAULT table grep it replaces
 * had the same weakness.
 *
 * Uncovered causes fail the test rather than being listed as acceptable: every one
 * of the 21 has a scenario here, including the honest-unknown buckets.
 */
const MULTI_GOLD = (want) => ({
  caseId: 'M1', query: '查余额然后转账', shape: 'multi_intent', expectedIntents: want,
  steps: want, resolution: 'intent', minCoverage: 0, isNegative: false, expectsClarify: false,
  category: 'MULTI_INTENT', subcategory: null,
});
const segMatched = (id, score) => seg({
  status: 'matched', selectedId: id, candidates: [cand(id, score || 90, { exactExpression: 'x' })],
  judgment: { id, clarify: false, reason: 'ok' }, reason: 'ok',
});
const segClarify = (cands, j) => seg({
  status: 'clarify', selectedId: '', candidates: cands, judgment: j,
  reason: '候选接近或证据不足，请先确认具体目标。',
});

const SCENARIOS = [
  ['cap_band_truncated', 'recall_miss', handGold('帮我加一个收款人', '添加收款人', 'POS'), resp({
    candidates: [capped('修改收款人'), capped('删除收款人'), capped('境外收款人名册'), capped('手机号收款设置'), capped('查询收款人')],
    judgment: { id: '', clarify: true, reason: '无可靠候选' },
    reason: '“加一个收款人”的限定信息未在候选意图中找到可靠对应，不能直接命中“修改收款人”。',
  })],
  ['model_overridden_by_cap', 'clarify_ok_set', handGold('帮我加一个收款人', '添加收款人', 'POS'), resp({
    candidates: [capped('添加收款人'), capped('修改收款人'), capped('删除收款人'), capped('查询收款人'), capped('境外收款人名册')],
    judgment: { id: '添加收款人', clarify: false, reason: '完全匹配' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['action_cap', 'clarify_ok_set', handGold('撤销刚才那笔转账', '撤销转账', 'POS'), resp({
    candidates: [capped('撤销转账', { actionMismatch: 'CANCEL/QUERY' }), cand('B', 39), cand('C', 38), cand('D', 37)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['qualifier_cap', 'clarify_ok_set', handGold('开个资信证明', '资信证明', 'POS'), resp({
    candidates: [cand('资信证明', 40, { qualifierGap: true }), cand('B', 39), cand('C', 38), cand('D', 37)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['negative_cap', 'clarify_ok_set', handGold('不要这个收款人了', '删除收款人', 'POS'), resp({
    candidates: [cand('删除收款人', CS.NEGATIVE_CAP, { negativeHit: '不要' }), cand('B', 30), cand('C', 29), cand('D', 28)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
    local: { negativeHits: 3, actionMismatches: 0, qualifierGaps: 0 },
  })],
  ['topic_not_covered', 'clarify_ok_set', handGold('开个资信证明', '资信证明', 'POS'), resp({
    candidates: [cand('资信证明', 68), cand('B', 43), cand('C', 42), cand('D', 41), cand('E', 41)],
    judgment: { id: '资信证明', clarify: false, reason: '匹配' },
    reason: '“资信证明”的限定信息未在候选意图中找到可靠对应，不能直接命中“资信证明”。',
  })],
  ['bare_topic', 'correct', derivedGold('月度账单', ['月度账单'], {
    expected: { resolution: 'clarify', reason: 'bare_topic', intent_shape: 'single_intent', expected_intents: ['月度账单'] },
  }), resp({
    candidates: [cand('月度账单', 60, { nearExpression: 'x' })], reason: '只说出了业务主题，尚不清楚是咨询、查询还是办理。',
  })],
  ['bare_topic', 'clarify_ok_set', derivedGold('月度账单', ['月度账单']), resp({
    // Same engine behaviour, but the gold demands a match: the engine cannot
    // structurally produce one, so this is a gold/derivation defect, not a bug.
    candidates: [cand('月度账单', 60, { nearExpression: 'x' })], reason: '只说出了业务主题，尚不清楚是咨询、查询还是办理。',
  })],
  ['model_rejected_candidates', 'clarify_ok_set', handGold('帮我办个业务', 'A', 'POS'), resp({
    // Expected intent IS in the shortlist, so this is not a recall problem: the
    // judge looked at it and still refused. No cap, no tie, wide margin.
    candidates: [cand('A', 60), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: { id: '', clarify: true, reason: '候选均与需求不符，无可靠候选' },
    reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['ambiguity_margin', 'clarify_ok_set', derivedGold('查询A', ['A']), resp({
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['evidence_below_threshold', 'rank_error', handGold('我卡号是多少我给忘了', '卡号查询', 'POS'), resp({
    status: 'no_match', candidates: [cand('卡号查询', 39, { nearExpression: '查卡号' }), cand('B', 35), cand('C', 34), cand('D', 33), cand('E', 33)],
    judgment: { id: '卡号查询', clarify: false, reason: '直接匹配' }, reason: '没有足够证据命中当前草稿。',
  })],
  ['ranked_out', 'recall_miss', derivedGold('查询Z', ['Z']), resp({
    leaves: 77, status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  // Only 77 of 120 leaves were scored, so "not in the shortlist" genuinely means
  // the corpus failed to retrieve it — aliases are the lever, not weights.
  ['recall_absent', 'recall_miss', derivedGold('查询Z', ['Z']), resp({
    leaves: 120, scored: 77, status: 'clarify',
    candidates: [cand('A', 45), cand('B', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['wrong_selection', 'rank_error', handGold('帮我加一个收款人', '添加收款人', 'POS'), resp({
    status: 'matched', selectedId: '修改收款人',
    candidates: [cand('修改收款人', 88, { exactExpression: 'x' }), cand('添加收款人', 60), cand('C', 40), cand('D', 30), cand('E', 20)],
    judgment: { id: '修改收款人', clarify: false, reason: 'x' }, reason: '表达、业务对象和动作证据支持该意图。',
  })],
  ['wrong_selection', 'wrong_label', handGold('帮我加一个收款人', '添加收款人', 'POS'), resp({
    // Matched a wrong intent that was never in the shortlist as gold.
    status: 'matched', selectedId: '别的意图',
    candidates: [cand('别的意图', 88, { exactExpression: 'x' }), cand('C', 40), cand('D', 30), cand('E', 20), cand('F', 10)],
    judgment: { id: '别的意图', clarify: false, reason: 'x' }, reason: '证据支持',
  })],
  ['wrong_selection', 'clarify_not_triggered', derivedGold('月度账单', ['月度账单'], {
    expected: { resolution: 'clarify', reason: 'bare_topic', intent_shape: 'single_intent', expected_intents: ['月度账单'] },
  }), resp({
    status: 'matched', selectedId: '月度账单', candidates: [cand('月度账单', 90, { exactExpression: 'x' })],
    judgment: { id: '月度账单', clarify: false, reason: 'x' }, reason: '证据充分',
  })],
  ['negative_violation', 'negative_violation', handGold('今天天气怎么样', '-', 'NEG'), resp({
    status: 'matched', selectedId: 'A', candidates: [cand('A', 90, { exactExpression: 'A' })],
    judgment: { id: 'A', clarify: false, reason: 'x' }, reason: '表达、业务对象和动作证据支持该意图。',
  })],
  ['clarify_options_missing', 'clarify_missing_expected', {
    caseId: 'A1', query: '养老金', shape: 'ambiguous_intent', expectedIntents: ['X', 'Y'], steps: [],
    resolution: 'clarify', minCoverage: 2, isNegative: false, expectsClarify: true,
    category: 'AMBIGUOUS_INTENT', subcategory: 'over',
  }, resp({
    status: 'clarify', candidates: [cand('X', 45), cand('Z', 44), cand('C', 43), cand('D', 42), cand('E', 41)],
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['multi_not_split', 'multi_not_split', MULTI_GOLD(['余额查询', '普通转账']), resp({
    shape: 'single_intent', status: 'clarify', segments: [seg({ candidates: [capped('A'), capped('B'), capped('C'), capped('D'), capped('E')] })],
  })],
  ['multi_step_missing', 'multi_missing', MULTI_GOLD(['余额查询', '普通转账']), resp({
    shape: 'multi_intent', status: 'clarify',
    segments: [segMatched('余额查询'), segClarify([cand('Q', 45), cand('W', 44), cand('C', 43), cand('D', 42), cand('E', 41)], null)],
  })],
  ['multi_step_missing', 'multi_missing_extra', MULTI_GOLD(['余额查询', '普通转账']), resp({
    shape: 'multi_intent', status: 'matched',
    segments: [segMatched('余额查询'), segMatched('多余意图')],
  })],
  ['multi_step_missing', 'unexpected_clarification', MULTI_GOLD(['余额查询', '普通转账']), resp({
    // Both steps named, but one segment still clarified: steps complete, not clean.
    shape: 'multi_intent', status: 'clarify',
    segments: [segMatched('余额查询'), seg({
      status: 'clarify', selectedId: '普通转账', candidates: [cand('普通转账', 90)],
      judgment: { id: '普通转账', clarify: false, reason: 'ok' }, reason: 'ok',
    })],
  })],
  ['multi_step_extra', 'multi_extra', MULTI_GOLD(['余额查询']), resp({
    shape: 'multi_intent', status: 'matched', segments: [segMatched('余额查询'), segMatched('多余意图')],
  })],
  ['unattributed_clarify', 'clarify_ok_set', handGold('A', 'A', 'POS'), resp({
    // Above matchThreshold, exact-expression evidence, no cap, wide margin, and a
    // judgment that neither refused nor adopted gold: nothing explains the clarify.
    status: 'clarify',
    candidates: [cand('A', 80, { exactExpression: 'A' }), cand('B', 40), cand('C', 30), cand('D', 20), cand('E', 10)],
    judgment: { id: 'Z', clarify: false, reason: 'x' }, reason: '候选接近或证据不足，请先确认具体目标。',
  })],
  ['unattributed_failure', 'invalid_gold', handGold('q', 'a', 'POS'), { nonsense: 1 }],
  ['unattributed_failure', 'invalid_gold', { query: 'q', expected: { intent_shape: 'single_intent', expected_intents: [] } }, resp({})],
  ['tie_band_truncated', 'recall_miss', derivedGold('查询T', ['T']), resp({
    status: 'clarify',
    candidates: [1, 2, 3, 4, 5].map((i) => cand('T' + i, 60)),
    judgment: null, reason: '候选接近或证据不足，请先确认具体目标。',
    local: { actionMismatches: 0, qualifierGaps: 0, negativeHits: 0 },
  })],
];

test('every declared cause is reachable by a real scenario, labelling both mechanism and phenomenon', () => {
  const observed = new Set();
  const mismatches = [];
  for (const [wantCause, wantResult, gold, response] of SCENARIOS) {
    const row = CS.scoreCase(gold, response);
    const gotCause = row.causeCode;
    if (gotCause !== wantCause || row.resultType !== wantResult) {
      mismatches.push(`want ${wantCause}/${wantResult} got ${gotCause}/${row.resultType} :: ${JSON.stringify(gold.query)} :: ${row.causeNote}`);
    }
    observed.add(gotCause);
  }
  assert.deepEqual(mismatches, []);

  const uncovered = Object.keys(CS.CAUSE).filter((c) => !observed.has(c));
  assert.deepEqual(uncovered, [], 'these declared causes have no scenario proving they can fire');
});

test('every resultType in the upstream FAULT table is produced by a real scenario', () => {
  const observed = new Set(SCENARIOS.map(([, , gold, response]) => CS.scoreCase(gold, response).resultType));
  // correct is produced by the passing scenarios asserted elsewhere.
  observed.add('correct');
  const uncovered = Object.keys(CS.FAULT).filter((t) => !observed.has(t));
  assert.deepEqual(uncovered, [], 'FAULT declares resultTypes no scenario can produce');
});

test('cause modes map to the action spaces the evolution loop is allowed to use', () => {
  // The measurement layer exists to keep the loop inside its action space, so the
  // mode/action pairing is a contract, not decoration.
  for (const [code, meta] of Object.entries(CS.CAUSE)) {
    if (meta.mode === 'none') {
      assert.deepEqual(meta.actions, [], `${code} is not a defect but offers actions`);
      continue;
    }
    if (meta.mode === 'unknown') {
      assert.deepEqual(meta.actions, [], `${code} is unattributable but offers actions`);
      continue;
    }
    assert.ok(meta.actions.length > 0, `${code} is fixable but offers no actions`);
    const prefixes = new Set(meta.actions.map((a) => a.split(':')[0]));
    if (meta.mode === 'graph') {
      assert.deepEqual([...prefixes], ['graph'], `${code} is graph-mode but offers ${[...prefixes]} actions`);
    }
    if (meta.mode === 'engine') {
      assert.deepEqual([...prefixes], ['engine'], `${code} is engine-mode but offers ${[...prefixes]} actions`);
    }
    if (meta.mode === 'both') {
      assert.ok(prefixes.has('graph') && prefixes.has('engine'), `${code} is both-mode but offers only ${[...prefixes]}`);
    }
  }
});

/**
 * The engine action space is parameter search over six knobs — that was the scoping
 * decision. A cause table that proposes `engine:打分权重` or
 * `engine:shortlist 仲裁键` would have the loop emit moves it cannot execute, and the
 * run records "no improvement" while the real lever sits untouched. That is the
 * upstream RSI failure mode, reproduced one level down.
 */
test('every engine action names one of the six configurable knobs', () => {
  const knobs = Object.keys(CS.ENGINE_KNOBS);
  const offenders = [];
  for (const [code, meta] of Object.entries(CS.CAUSE)) {
    for (const a of meta.actions) {
      if (!a.startsWith('engine:')) continue;
      const named = knobs.filter((k) => a.includes(k));
      if (named.length === 0) offenders.push(`${code}: ${a}`);
    }
  }
  assert.deepEqual(offenders, [], 'these engine actions are not expressible as a knob move');
});

test('knob ranges in the cause table match policyOptions clamps', () => {
  // If the clamp ranges drift, an action can propose an unreachable value and the
  // loop will report a null result that looks like "the lever does not work".
  assert.deepEqual(CS.ENGINE_KNOBS, {
    strategy: { values: ['rules', 'semantic', 'hybrid'] },
    model: { values: ['off', 'auto', 'deepseek-v4-flash', 'qwen-plus'] },
    topK: { min: 1, max: 10 },
    matchThreshold: { min: 40, max: 85 },
    clarifyThreshold: { min: 25, max: 70 },
    ambiguityMargin: { min: 3, max: 25 },
  });
  // NEGATIVE_CAP must stay below the smallest legal matchThreshold, otherwise the
  // claim "no knob can rescue a negative-capped row" in negative_cap's label is false.
  assert.ok(CS.NEGATIVE_CAP < CS.ENGINE_KNOBS.matchThreshold.min);
});

test('non-actionable contributors go to observations, not actions', () => {
  // The split failure is code-level: splitQuery has no knob. Graph side only.
  assert.deepEqual(CS.CAUSE.multi_not_split.actions, [CS.GRAPH_ACTIONS.a3]);
  assert.ok(CS.CAUSE.multi_not_split.observations.some((o) => o.includes('splitQuery')));
  // A cap band's real cure is relabelling; the shortlist tiebreak key is code.
  assert.ok(CS.CAUSE.cap_band_truncated.actions.includes(CS.GRAPH_ACTIONS.relabel));
  assert.ok(!CS.CAUSE.cap_band_truncated.actions.some((a) => a.includes('仲裁键')));
  assert.ok(CS.CAUSE.cap_band_truncated.observations.some((o) => o.includes('仲裁键')));
});

test('the measured split: a cap band must not suggest aliases, a topic gap must', () => {
  // The whole point of the two-layer design. Adding aliases to a capped candidate
  // raises localScore and Math.min eats the gain — the 22 cases attributed to
  // "weak discrimination" in the first draft of this work would have stayed broken.
  assert.ok(!CS.CAUSE.cap_band_truncated.actions.some((a) => a.startsWith('graph:A1')));
  assert.ok(!CS.CAUSE.model_overridden_by_cap.actions.some((a) => a.startsWith('graph:A1')));
  assert.ok(CS.CAUSE.topic_not_covered.actions.some((a) => a.startsWith('graph:A1')));
  assert.ok(CS.CAUSE.recall_absent.actions.some((a) => a.startsWith('graph:A1')));
});
