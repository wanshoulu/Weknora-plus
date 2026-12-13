'use strict';
/**
 * Goal / gate layer for the evolution loop (#204 stage 1d) -- the "is this measurement
 * good enough to adopt" decision.
 *
 * WHY THIS EXISTS
 * measurement.js makes a single measurement trustworthy (majority vote). This module
 * decides whether a CANDIDATE measurement beats the BASELINE measurement by enough,
 * reliably enough, to promote. Without a paired statistical gate the loop adopts noise:
 * a single borderline case that happened to flip reads as "+1 fix" and gets promoted.
 * The task's own evidence: query #20 flipped on the unchanged engine, and upstream saw
 * 5/71 flip on a re-measure of an identical asset.
 *
 * PORTED FROM upstream routes/rsi-goal.js (McNemar exact test, gateReport v2,
 * goalProgress) with the same measured-reality adaptations applied in measurement.js,
 * plus two that are specific to the gate:
 *
 *   1. ATTRIBUTION IS DELEGATED, NOT COPIED. Upstream's goalProgress classifies each
 *      failure into a FAMILY via rsi-strategy.FAMILY_PRIOR + rsi-learning.diagnoseError,
 *      then weights a ceiling by a recovery RATE per family. We already built a richer,
 *      measured attribution in #202 (case-scoring.deficits: causeCode + mode +
 *      actionSpace + reachableStrictPct). Copying upstream's family table would be the
 *      same mistake as copying its env whitelist in #203: two competing taxonomies for
 *      one codebase. So goalProgress calls deficits() and reports OUR causes/modes.
 *
 *   2. THE CEILING IS NEVER FABRICATED. Upstream's own audit records the trap: a
 *      recovery rate hardcoded to 0.25 made every run compute a fake 77.2% ceiling, so
 *      the loop thought the goal was unreachable when it was not. We have NO historical
 *      recovery data yet (this is the first measurement-capable loop). So we do not
 *      invent a rate. The ceiling reported here is an ACTION-SPACE BOUND -- "if every
 *      failure a given mode (graph/engine) could reach were fixed, strict_pct would top
 *      out here" -- explicitly labelled as a bound, not a forecast. When deficits reports
 *      unattributed > 0, the ceiling is declared UNKNOWABLE rather than guessed, because
 *      a cause we cannot explain is a cause we cannot promise to fix.
 *
 *   3. shape buckets are dynamic (our evalset has 3 shapes, no negative_intent --
 *      probe-evalset-shape.js) and relaxed checks are conditional (scoreCase emits no
 *      relaxed_pct), mirroring measurement.js.
 *
 *   4. rows key on `caseId` and each before/after carries a #203 fingerprint, so the
 *      gate's first act is to REFUSE a cross-era comparison via compareFingerprints --
 *      you must never promote a candidate measured on a different engine than the
 *      baseline, which is the entire reason #203 exists.
 *
 * WHAT THIS MODULE DOES *NOT* DO
 *   - It does not measure. It consumes two already-voted measurements (baseline +
 *     candidate), each a majorityVote() result.
 *   - It does not implement the write-path gates (schema validation / duplicate check /
 *     production review). Those are the #205 loop's job; adoption criterion #5 in the
 *     task delegates to them and this module documents the handoff rather than faking it.
 */

const FP = require('./engine-fingerprint.js');
const CS = require('./case-scoring.js');
const MV = require('./measurement.js');

const DEFAULTS = Object.freeze({ metric: 'strict_pct', target: 85, minEffect: 1, alpha: 0.05 });

/**
 * The only metric a promotion may be judged on is strict_pct (fully-correct rate).
 * Partial credit is an auxiliary read, never the promotion criterion -- a candidate
 * that scores partial credit on more cases but fully-correct on none has fixed nothing.
 */
function normalizeGoal(raw = {}) {
  const src = raw && typeof raw === 'object' ? raw : {};
  if (src.metric != null && src.metric !== DEFAULTS.metric) {
    throw new Error('验收目标仅支持完全正确率 strict_pct；部分得分率仅作辅助指标');
  }
  const num = (v, fallback, min, max, name) => {
    if (v == null || v === '') return fallback;
    const n = Number(v);
    if (!Number.isFinite(n) || n < min || n > max) throw new Error(`${name}须为 ${min}–${max} 的数值`);
    return n;
  };
  return {
    metric: DEFAULTS.metric,
    target: num(src.target ?? src.targetStrict, DEFAULTS.target, 1, 100, '目标精度'),
    // minEffect floor is 0.1pp not 0: a zero min-effect gate would promote a candidate
    // that fixed literally nothing measurable. Upstream lowered 3 -> 1 once the net-gain
    // hard gate existed; we keep 1 as the "reliable improvement" floor for the same reason.
    minEffect: num(src.minEffect ?? src.mde, DEFAULTS.minEffect, 0.1, 50, '最小效应量'),
    alpha: num(src.alpha, DEFAULTS.alpha, 0.001, 0.2, '显著性水平'),
    note: typeof src.note === 'string' ? src.note.slice(0, 200) : '',
  };
}

function safeGoal(goal) {
  try { return normalizeGoal(goal); } catch (_) { return { ...DEFAULTS, note: '' }; }
}

/**
 * Minimum detectable effect for a SINGLE-ARM proportion at 95%: the conservative floor
 * used only when no per-case pairing is available (then we cannot run McNemar). Smaller
 * samples demand a larger observed delta before we believe it, so one noise flip in a
 * 20-case set cannot be adopted.
 */
function mdeFor(n, p) {
  if (!(n > 0) || !Number.isFinite(p)) return null;
  const q = Math.max(1e-6, Math.min(1 - 1e-6, p / 100));
  return +(196 * Math.sqrt(2 * q * (1 - q) / n)).toFixed(2); // percentage points
}

const LOG_FACT = [0];
function logFact(n) {
  for (let i = LOG_FACT.length; i <= n; i++) LOG_FACT[i] = LOG_FACT[i - 1] + Math.log(i);
  return LOG_FACT[n];
}
/** Two-sided exact binomial tail: P(X <= k) doubled, clamped to 1. */
function binomTwoSided(k, n) {
  if (!n) return 1;
  const tail = (i) => Math.exp(logFact(n) - logFact(i) - logFact(n - i) - n * Math.LN2);
  let p = 0;
  for (let i = 0; i <= k; i++) p += tail(i);
  return Math.min(1, 2 * p);
}

/**
 * McNemar exact test. Only DISCORDANT pairs carry information: b = (baseline pass,
 * candidate fail) and c = (baseline fail, candidate pass). Concordant pairs (both pass /
 * both fail) are counted but do not affect significance. Returns null when there are no
 * paired rows, so the caller falls back to the single-arm MDE rather than inventing a
 * p-value.
 *
 * Rows key on `caseId` and carry `strict` (adaptation #4).
 */
function mcnemar(beforeRows = [], afterRows = []) {
  if (!Array.isArray(beforeRows) || !beforeRows.length) return null;
  if (!Array.isArray(afterRows) || !afterRows.length) return null;
  const after = new Map(afterRows.map((r) => [r.caseId, r]));
  let both = 0, fixed = 0, broken = 0, neither = 0, unpaired = 0;
  for (const b of beforeRows) {
    const a = after.get(b.caseId);
    if (!a) { unpaired++; continue; }
    if (b.strict && a.strict) both++;
    else if (!b.strict && a.strict) fixed++;
    else if (b.strict && !a.strict) broken++;
    else neither++;
  }
  const n = fixed + broken;
  return {
    paired: both + fixed + broken + neither, both, fixed, broken, neither, unpaired,
    deltaCases: fixed - broken,
    pValue: n ? +binomTwoSided(Math.min(fixed, broken), n).toFixed(6) : 1,
    n,
  };
}

/** Bounded regression tolerance. strict_pct floor 0.5pp: on a large set 100/n is tiny
 * (n=2033 -> 0.049pp) and a judge flipping 1-5 cases would trip it; 0.5pp ~ 10 cases is
 * the statistically sane floor. */
function toleranceFor(n, metric) {
  if (!n) return metric === 'relaxed_pct' ? 2 : 0.5;
  return metric === 'relaxed_pct' ? Math.max(2, 100 / n) : Math.max(0.5, 100 / n);
}
/** A shape with <=2 cases has no meaningful tolerance: one flip is 50-100pp. */
function shapeTolerance(n) {
  if (!n || n <= 2) return 0;
  return Math.min(2 * 100 / n, 20);
}

function fmt(n, digits = 1) { return Number.isFinite(n) ? (+n).toFixed(digits) : '—'; }

/**
 * Goal-gap attribution, delegating the failure taxonomy to #202 (adaptation #1).
 *
 * @param {object} goal   normalized-or-raw goal (target/minEffect/alpha).
 * @param {Array}  rows   per-case voted rows (majorityVote .rows), each a scoreCase output.
 * @returns goal progress: current/gap/missing, byShape, and deficits' byCause/byMode,
 *          plus an HONEST ceiling (action-space bound, never a fabricated recovery rate).
 */
function goalProgress(goal, rows = [], opts = {}) {
  const g = safeGoal(goal);
  const list = Array.isArray(rows) ? rows : [];
  const total = list.length;
  if (!total) {
    return { ...g, total: 0, correct: 0, current: 0, gapPts: g.target, missingCases: 0, met: false,
      byShape: [], byCause: [], byMode: [], unattributed: 0, ceiling: null, summary: `目标 ${g.target}%｜尚无评测数据` };
  }
  const correct = list.filter((r) => r.strict).length;
  const current = +(100 * correct / total).toFixed(1);
  const needCorrect = Math.ceil(g.target * total / 100 - 1e-9);
  const missingCases = Math.max(0, needCorrect - correct);
  const met = current >= g.target;

  // Dynamic shape buckets (adaptation #3): derive from the shapes actually present.
  const shapeMap = new Map();
  for (const r of list) {
    const sh = r.shape || 'unknown';
    const s = shapeMap.get(sh) || { shape: sh, total: 0, correct: 0, failed: 0 };
    s.total++; if (r.strict) s.correct++; else s.failed++;
    shapeMap.set(sh, s);
  }
  const byShape = [...shapeMap.values()].sort((a, b) => b.failed - a.failed)
    .map((s) => ({ ...s, strict_pct: +(100 * s.correct / Math.max(1, s.total)).toFixed(1) }));

  // Delegate cause/mode attribution to #202 deficits -- one taxonomy, not two.
  const def = CS.deficits(list, { target: g.target });

  // HONEST ceiling (adaptation #2). No recovery rate is invented. The bound is: if one
  // mode's entire reachable action space succeeded, where would strict_pct top out?
  // deficits already computes reachableStrictPct per mode. If ANY failure is
  // unattributed, the ceiling is unknowable -- we cannot promise to fix what we cannot
  // explain, and guessing would reproduce upstream's fake-77.2% defect.
  const reachable = (def.byMode || []).filter((m) => m.reachableStrictPct != null);
  const bestReach = reachable.length ? Math.max(...reachable.map((m) => m.reachableStrictPct)) : null;
  const ceiling = def.unattributed > 0
    ? { pct: null, basis: 'unknowable', why: `${def.unattributed} 题未归因，无法给出可信上限（先人工解释再估）` }
    : bestReach == null
      ? { pct: null, basis: 'no-actionable-mode', why: '无 mode 可达的失败（全部 correct-by-design 或 unknown）' }
      : { pct: bestReach, basis: 'action-space-bound',
          why: `若某个 mode 的动作空间全部命中，strict_pct 上限约 ${bestReach}%（是动作空间界，非回收率预测）` };

  return {
    ...g, total, correct, current, gapPts: +Math.max(0, g.target - current).toFixed(1),
    missingCases, needCorrect, met,
    byShape, byCause: def.byCause, byMode: def.byMode, unattributed: def.unattributed,
    weakest: def.weakest,
    ceiling,
    reachable: ceiling.pct != null && ceiling.pct >= g.target,
    summary: `目标 ${g.target}%｜当前 ${current}%（${correct}/${total}）｜${met ? '已达标' : `差 ${missingCases} 题/${fmt(g.target - current)}pp`}`
      + (ceiling.pct != null ? `｜动作空间上限 ${ceiling.pct}%（${ceiling.basis}）${ceiling.pct < g.target ? '，需扩动作空间或补数据' : ''}` : `｜上限不可估：${ceiling.why}`)
      + (def.unattributed ? `｜⚠️ ${def.unattributed} 题未归因` : ''),
  };
}

/**
 * Promotion gate. Compares a CANDIDATE measurement against the BASELINE measurement and
 * returns a structured verdict -- never a bare boolean, because a silent pass/fail is
 * how a bad era boundary gets argued away later (same philosophy as #203's breaks).
 *
 * @param {object} p
 *   before / after   each a majorityVote() result: {ok, rows, scores, meta, fingerprint?}.
 *                    scores.{all,train,heldout} carry {total, strict_pct, shapes{}}.
 *   trainIds         optional array/Set splitting rows into train vs heldout.
 *   goal             optional {target,minEffect,alpha}; defaults applied.
 *   regression       optional {caseId: meta} protection set.
 *   requireStable    when true (default), a non-'stable' measurement cannot promote --
 *                    screening/single-vote evidence is refused, not averaged in.
 *
 * Verdicts: invalid | no_effect | evidence_insufficient | regressed | promoted.
 */
function gateReport(p = {}) {
  const g = safeGoal(p.goal);
  const requireStable = p.requireStable !== false;
  const before = p.before, after = p.after;
  const metrics = { gateVersion: 2, minCleanFixes: 2, minEffect: g.minEffect, alpha: g.alpha };

  const reject = (verdict, reason, extra = {}) => ({ passed: false, verdict, reason, metrics: { ...metrics, ...extra } });

  // --- 0. both sides must be OK measurements. ---
  if (!before || before.ok === false) return reject('invalid', `基线测量无效：${before && before.reason ? before.reason : '缺失'}`);
  if (!after || after.ok === false) return reject('invalid', `候选测量无效：${after && after.reason ? after.reason : '缺失'}`);

  // --- 1. same engine era (the #203 guard, first and hardest). ---
  const bfp = before.fingerprint || (before.scores && before.scores.fingerprint) || null;
  const afp = after.fingerprint || (after.scores && after.scores.fingerprint) || null;
  if (bfp && afp) {
    const cmp = FP.compareFingerprints(bfp, afp);
    if (!cmp.comparable) {
      return reject('invalid', `评测器指纹不同，禁止跨口径晋升：${cmp.breaks.map((b) => b.axis).join('、')}`,
        { fingerprintBreaks: cmp.breaks });
    }
  }

  // --- 2. confidence: a stable baseline is required to adopt (task criterion #1). ---
  const bConf = (before.meta && before.meta.confidence) || null;
  const aConf = (after.meta && after.meta.confidence) || null;
  if (requireStable && bConf !== 'stable') return reject('invalid', `基线测量置信度不足（${bConf}），采纳要求 stable 多数票`);
  if (requireStable && aConf !== 'stable') return reject('invalid', `候选测量置信度不足（${aConf}），采纳要求 stable 多数票`);

  const beforeRows = Array.isArray(before.rows) ? before.rows : [];
  const afterRows = Array.isArray(after.rows) ? after.rows : [];
  if (!beforeRows.length || !afterRows.length) return reject('invalid', '基线或候选逐题结果为空');

  const bAll = (before.scores && before.scores.all) || {};
  const aAll = (after.scores && after.scores.all) || {};
  if (!(bAll.total > 0) || aAll.total !== bAll.total) {
    return reject('invalid', `题数不完整或不一致：基线 ${bAll.total || 0} / 候选 ${aAll.total || 0}`);
  }
  // An engine_error row voids the measurement entirely (it is a crash, not a score).
  if (afterRows.some((r) => r.resultType === 'engine_error')) return reject('invalid', '候选包含引擎错误，成绩无效');

  // The split is normalized through measurement.toIdSet so that one input cannot mean
  // two things in two modules: `trainIds.length` on a Set is undefined, which would have
  // silently dropped the split here while measurement.js honoured it, producing a gate
  // that reports "no heldout" over a measurement that did split.
  const trainSet = MV.toIdSet(p.trainIds);
  const trainRows = trainSet ? beforeRows.filter((r) => trainSet.has(r.caseId)) : beforeRows;
  const trainAfter = trainSet ? afterRows.filter((r) => trainSet.has(r.caseId)) : afterRows;
  const heldBefore = trainSet ? beforeRows.filter((r) => !trainSet.has(r.caseId)) : [];
  const heldAfter = trainSet ? afterRows.filter((r) => !trainSet.has(r.caseId)) : [];

  const allMc = mcnemar(beforeRows, afterRows);
  const trainMc = trainSet ? mcnemar(trainRows, trainAfter) : allMc;
  const heldMc = (heldBefore.length && heldAfter.length) ? mcnemar(heldBefore, heldAfter) : null;

  const overallNet = allMc ? allMc.fixed - allMc.broken : null;
  const trainNet = trainMc ? trainMc.fixed - trainMc.broken : null;
  const heldNet = heldMc ? heldMc.fixed - heldMc.broken : null;
  const unchanged = !!allMc && allMc.fixed === 0 && allMc.broken === 0;
  const minCleanFixes = 2;

  const dAll = (aAll.strict_pct || 0) - (bAll.strict_pct || 0);
  const significant = !!allMc && allMc.pValue < g.alpha && allMc.fixed > allMc.broken;
  const cleanFixes = !!allMc && allMc.broken === 0 && allMc.fixed >= minCleanFixes;
  const meetsEffect = dAll >= g.minEffect;

  Object.assign(metrics, {
    pairedAll: allMc, pairedTrain: trainMc, pairedHeldout: heldMc,
    overallNetCases: overallNet, trainNetCases: trainNet, heldoutNetCases: heldNet,
    deltaStrictAll: +dAll.toFixed(2), significant, cleanFixes, meetsEffect,
    mde: mdeFor(bAll.total, bAll.strict_pct),
  });

  // Goal state is attached to EVERY verdict, not just a promotion. A refusal that does
  // not say how far the candidate was from the target is half an answer: "evidence
  // insufficient" on a candidate already sitting above the goal reads very differently
  // from one 20pp short. Computed once here and reused in the promotion message.
  const progress = goalProgress(g, afterRows);
  metrics.goal = {
    target: g.target, current: progress.current, gapPts: progress.gapPts, met: progress.met,
    missingCases: progress.missingCases, ceiling: progress.ceiling, unattributed: progress.unattributed,
  };

  // --- 3. bounded regression checks. ---
  // ONE noise floor governs every complete-set check, deliberately. An earlier draft
  // also carried an unbounded "net gain must not be negative" gate alongside it, and
  // the two contradict each other: with complete pairing dAll == 100*net/n exactly, so
  // a net of -1 on a 2033-case set is -0.05pp -- deep inside the 0.5pp floor that
  // toleranceFor() documents existing for ("a judge flipping 1-5 cases would trip it")
  // -- yet the unbounded count gate reported `regressed` anyway, making the floor dead
  // code on any large set. A gate that cries regression on one borderline case out of
  // two thousand is a gate the loop learns to ignore, and judge flips on an UNCHANGED
  // engine are measured reality here (query #20 "境外汇款怎么弄": matched during the
  // sweep, clarify on 5/5 re-runs). So the percentage tolerance is the single criterion
  // and the paired counts ride along in its message; a net loss that stays inside the
  // floor is recorded in metrics rather than silently dropped.
  // Note this cannot let a net-negative candidate through: promotion separately
  // requires overallNet >= minCleanFixes (2), so a loss can only ever be reported as
  // no_effect / evidence_insufficient instead of regressed.
  const regressions = [];
  const tolAll = toleranceFor(bAll.total);
  if (dAll < -tolAll) {
    regressions.push(`完全正确率回退 ${fmt(dAll)}pp（容差 ${fmt(tolAll)}pp）`
      + (allMc && overallNet < 0
        ? `；全量净收益为负：修 ${allMc.fixed} / 破 ${allMc.broken}（净 ${overallNet}），分片提升不能掩盖整体回退`
        : ''));
  }
  metrics.netNegativeWithinTolerance = !!allMc && overallNet < 0 && dAll >= -tolAll;

  // PURE LOSS is a regression even inside the percentage floor. The floor exists because
  // judge noise moves cases in BOTH directions (measured here: query #20 flipped matched
  // -> clarify on an unchanged engine), so a small net movement is not evidence of
  // anything. But a candidate that fixed NOTHING and broke N cases has no compensating
  // direction to attribute the movement to: with n=N, fixed=0 the exact two-sided
  // McNemar p is 2^-N+1, which is unambiguous. On a 2033-case set the 0.5pp floor covers
  // ~10 cases, so without this rule ten straight breaks would be reported as merely
  // "evidence insufficient" instead of "regressed" -- and the two verdicts drive
  // different loop actions (roll back vs keep searching), so mislabelling is not free.
  if (allMc && allMc.fixed === 0 && allMc.broken > 0 && allMc.pValue < g.alpha) {
    regressions.push(`纯损失且统计显著：修 0 / 破 ${allMc.broken}（p=${allMc.pValue}），无任何修复可归因于裁判噪声`);
  }

  // heldout must not NET-degrade at all (criterion #4). This is deliberately an
  // UNBOUNDED count check, unlike the overall percentage floor above, because the two
  // answer different questions:
  //   - the overall floor asks "is the candidate better on the whole set?" over a large
  //     N where one judge flip is noise -> needs a tolerance.
  //   - the heldout check asks "did train-side gains get paid for by heldout losses?"
  //     -- that is an OVERFITTING signature. The entire reason to hold cases out is to
  //     detect it, so ANY net loss on the held-out subset blocks, however small, and the
  //     conservative direction (refuse a promotion) is the safe one.
  // Computed from the paired ROWS, not scores.heldout, because rows are what McNemar
  // paired and they are present whenever heldNet is (heldMc requires both sides).
  if (heldNet != null && heldNet < 0) {
    const pctOf = (rows) => (rows.length ? 100 * rows.filter((r) => r.strict).length / rows.length : 0);
    const dHeld = pctOf(heldAfter) - pctOf(heldBefore);
    metrics.heldoutDelta = +dHeld.toFixed(2);
    regressions.push(`验证集净退化：修 ${heldMc.fixed} 题 / 破 ${heldMc.broken} 题（净 ${heldNet} 题，${fmt(dHeld)}pp）——分片提升不能拿泛化集损失来换`);
  } else if (trainSet && before.scores && before.scores.heldout && after.scores && after.scores.heldout) {
    // Heldout did not net-degrade, but still guard its percentage against a within-floor
    // swing that the net count could mask (e.g. equal fixes/breaks but a net-flat drop).
    const dHeld = (after.scores.heldout.strict_pct || 0) - (before.scores.heldout.strict_pct || 0);
    const tolHeld = toleranceFor(before.scores.heldout.total);
    metrics.heldoutDelta = +dHeld.toFixed(2);
    if (dHeld < -tolHeld) regressions.push(`验证完全正确率回退 ${fmt(dHeld)}pp（容差 ${fmt(tolHeld)}pp）`);
  }
  // per-shape regression (dynamic buckets): a shape that lost more than its tolerance.
  const bShapes = (bAll.shapes) || {}, aShapes = (aAll.shapes) || {};
  for (const sh of Object.keys(bShapes)) {
    const b = bShapes[sh], a = aShapes[sh];
    if (!(b && b.total > 0)) continue;
    if (!a || a.total !== b.total) { regressions.push(`题型 ${sh} 题数不一致`); continue; }
    const drop = (a.strict_pct || 0) - (b.strict_pct || 0);
    if (drop < -shapeTolerance(b.total)) regressions.push(`题型「${sh}」退化 ${fmt(drop)}pp（容差 ${fmt(shapeTolerance(b.total))}pp）`);
  }
  // NOTE: there is deliberately NO standalone "overallNet < 0 -> regressed" gate here any
  // more. It used to sit at this point and it contradicted the noise floor above: with
  // complete pairing dAll === 100*overallNet/bAll.total exactly, so the unbounded count
  // check was a strictly TIGHTER version of the percentage check and fired on a single
  // judge flip out of 2033 cases. The train-local-gain-hiding-an-overall-loss scenario it
  // was written for is still covered, twice: by the bounded percentage check above and by
  // the promotion requirement overallNet >= minCleanFixes below (a net loss can never
  // promote; it is reported as evidence_insufficient instead of regressed).
  // regression protection set: only protect cases the baseline PASSED; baseline-failing
  // cases are quarantined, not enforced (else a legacy failure vetoes forever -- the
  // upstream rsi_t214 defect where 6/8 branches blocked on one baseline-failing case).
  const beforeStrict = new Map(beforeRows.map((r) => [r.caseId, !!r.strict]));
  const afterById = new Map(afterRows.map((r) => [r.caseId, r]));
  const enforced = [], quarantined = [], broken = [];
  for (const id of Object.keys(p.regression || {})) {
    const row = afterById.get(id);
    const bStrict = beforeStrict.get(id);
    if (!row) { broken.push(`${id}（未覆盖）`); continue; }
    if (beforeStrict.size && bStrict === undefined) { quarantined.push(id); continue; }
    if (beforeStrict.size && bStrict === false) { quarantined.push(id); continue; }
    enforced.push(id);
    if (!row.strict) broken.push(id);
  }
  if (broken.length) regressions.push(`回归保护未通过：${broken.slice(0, 6).join('、')}${broken.length > 6 ? ` 等 ${broken.length} 题` : ''}`);
  Object.assign(metrics, { enforced: enforced.length, quarantined, regressions: regressions.slice() });

  if (regressions.length) return { passed: false, verdict: 'regressed', reason: regressions.join('；'), metrics };

  // --- 4. no effect / insufficient evidence / promotion. ---
  if (unchanged) return { passed: false, verdict: 'no_effect', reason: '未观测到可靠提升：完整集逐题结果零变化（修 0 / 破 0）', metrics };
  if (allMc && overallNet < minCleanFixes) {
    return { passed: false, verdict: 'evidence_insufficient',
      reason: `证据不足：全量净修复 ${overallNet} 题，稳定采纳要求 ≥${minCleanFixes} 题（1修/0破只能算证据不足，不可采纳）`, metrics };
  }
  // With pairing available, require net >= minCleanFixes AND (significant OR meets min
  // effect OR zero-break clean fixes). Without pairing, fall back to single-arm MDE.
  const effectOk = allMc
    ? overallNet >= minCleanFixes && (significant || meetsEffect || cleanFixes)
    : dAll >= Math.max(g.minEffect, mdeFor(bAll.total, bAll.strict_pct) || 0);
  if (!effectOk) {
    const why = dAll <= 0
      ? `完全正确率未提升（${fmt(dAll)}pp）`
      : `+${fmt(dAll)}pp 未达门槛（${allMc ? `配对 ${allMc.fixed} 修 / ${allMc.broken} 破，p=${allMc.pValue}；` : ''}要求 ≥${fmt(g.minEffect)}pp 且 p<${g.alpha}，或零破坏净修 ≥${minCleanFixes}）`;
    return { passed: false, verdict: dAll > 0 ? 'evidence_insufficient' : 'no_effect', reason: `未观测到可靠提升：${why}`, metrics };
  }

  const mcText = allMc
    ? `配对 ${allMc.fixed} 修 / ${allMc.broken} 破（${significant ? `p=${allMc.pValue} 显著` : cleanFixes ? '零破坏净修达标的干净晋升' : `p=${allMc.pValue}，达最小效应`}）`
    : `无逐题对照，按 MDE ${fmt(mdeFor(bAll.total, bAll.strict_pct))}pp 判定`;

  return {
    passed: true, verdict: 'promoted',
    reason: `完全正确率 +${fmt(dAll)}pp（${mcText}）；全量净修 ${overallNet} 题${heldNet != null ? `；验证净 ${heldNet >= 0 ? '+' : ''}${heldNet} 题` : ''}；回归 ${enforced.length - broken.length}/${enforced.length} 通过${quarantined.length ? `，quarantine ${quarantined.length} 题（基线即失败）` : ''}`,
    metrics,
  };
}

/**
 * Adoption chain (task criteria #1-#4 + #6). Ties the stable gate and the confirmation
 * re-run together into one decision, and names which criterion failed if not adoptable.
 *
 * Criterion #5 (schema / duplicate / production-review gates) belongs to the write path
 * and is NOT evaluated here; `externalGatesPassed` must be supplied by the #205 loop, so
 * this module never fakes a production check it cannot perform.
 *
 * @param {object} p
 *   baseline, candidate, confirmation  three majorityVote() results (confirmation is the
 *                                      INDEPENDENT re-run of the candidate after the gate).
 *   externalGatesPassed                boolean from the write-path gates (criterion #5).
 *   trainIds, goal, regression         passed through to gateReport.
 * @returns {adoptable, verdict, reason, stableGate, confirmationGate}
 */
function adoptionChain(p = {}) {
  const { baseline, candidate, confirmation, externalGatesPassed = false } = p;
  const gateOpts = { trainIds: p.trainIds, goal: p.goal, regression: p.regression, requireStable: true };

  const stableGate = gateReport({ before: baseline, after: candidate, ...gateOpts });
  if (!stableGate.passed) {
    return { adoptable: false, verdict: stableGate.verdict, reason: `stable 门禁未通过：${stableGate.reason}`, stableGate, confirmationGate: null };
  }
  // Criterion #5: the write-path gates must have passed. We do not run them; we require
  // the caller to assert them, and refuse to adopt on an unasserted check.
  if (!externalGatesPassed) {
    return { adoptable: false, verdict: 'pending_external_gates',
      reason: 'stable 门禁已通过，但写路径门禁（schema/重复性/生产复核）尚未断言通过；不得跳过',
      stableGate, confirmationGate: null };
  }
  // Criterion #6: an INDEPENDENT confirmation re-run must also pass, against the SAME
  // baseline. Confirmation must itself be a stable (>=3 vote) measurement, else it is
  // just another anecdote.
  if (!confirmation) {
    return { adoptable: false, verdict: 'pending_confirmation', reason: 'stable 门禁通过，但缺少独立 confirmation 复测，不得采纳', stableGate, confirmationGate: null };
  }
  const confirmationGate = gateReport({ before: baseline, after: confirmation, ...gateOpts });
  if (!confirmationGate.passed) {
    return { adoptable: false, verdict: `confirmation_${confirmationGate.verdict}`,
      reason: `confirmation 复测未复现收益：${confirmationGate.reason}`, stableGate, confirmationGate };
  }
  return {
    adoptable: true, verdict: 'adoptable',
    reason: `stable 与 confirmation 双门禁通过，写路径门禁已断言：${stableGate.reason}`,
    stableGate, confirmationGate,
  };
}

module.exports = {
  DEFAULTS, normalizeGoal, safeGoal, mdeFor, binomTwoSided, mcnemar,
  goalProgress, gateReport, adoptionChain, toleranceFor, shapeTolerance,
};
