'use strict';
/**
 * Majority-vote measurement for the evolution loop (#204 stage 1d).
 *
 * WHY THIS EXISTS
 * A single scored run is not a measurement, it is an anecdote. The judge stage is a
 * cloud LLM with temperature, so the SAME graph under the SAME engine fingerprint
 * flips on borderline cases between runs. Measured on our own stack: query #20
 * "境外汇款怎么弄" came back `matched` during the sweep but `clarify` on 5/5 re-runs of
 * the UNCHANGED production engine -- a single-vote reading would have logged that flip
 * as a regression (or, on the other side, promoted a candidate that merely caught a
 * lucky flip). Upstream measured the same thing: 5 of 71 cases flipped on a re-measure
 * of an identical asset+engineRev (strict 69.0% -> 67.6%).
 *
 * The fix is to vote: run the same measurement R times and take the per-case majority,
 * so a case only counts as passed when it passes MOST runs, not when it passes once.
 * This module owns (a) how many votes a measurement mode requires and (b) how R runs
 * of per-case rows collapse into one trustworthy row set + aggregate.
 *
 * PORTED FROM upstream routes/rsi-measurement-policy.js (vote budget) and the
 * scoreRepeat() aggregator in routes/rsi-production-runtime.js:437-484. Four
 * adaptations were required, each driven by measured reality on our stack rather than
 * by preference -- the same discipline that kept engine-fingerprint.js from copying
 * upstream's env whitelist verbatim:
 *
 *   1. KEY NAME. Upstream rows key on `case_id`; our #202 scoreCase emits `caseId`.
 *      Copied verbatim the merge would silently treat every case as new (no key ever
 *      matches) and average nothing.
 *
 *   2. SHAPE BUCKETS. Upstream hardcodes four buckets incl. `negative_intent` and
 *      rebuilds exactly those after voting (its comment: "题型分桶必须重建，否则门禁的
 *      题数一致性检查会把投票结果全部拦下"). Our derived evalset has THREE shapes
 *      (single_intent 77 / multi_intent 62 / ambiguous_intent 24 -- probe-evalset-shape.js)
 *      and NO negative_intent at all, because the deriver found scope_out empty on
 *      223-graph (#201). Hardcoding four would emit an always-empty negative bucket and
 *      miss any future shape, so buckets are derived from the shapes actually present.
 *
 *   3. NO RELAXED METRIC. Upstream aggregates strict_pct AND relaxed_pct and its gate
 *      checks relaxed for regressions. Our scoreCase produces only `strict` (there is no
 *      partial-credit scorer). relaxed is therefore computed ONLY if rows carry it, never
 *      fabricated -- a made-up relaxed_pct would let the gate "pass" a relaxed check that
 *      measured nothing.
 *
 *   4. PER-BALLOT ADMISSIBILITY, not whole-measurement void. Upstream's
 *      assertComparableEvidence THROWS if ANY row in the measurement shows a degraded
 *      model/recall channel -- one bad response discards all R runs. We already have a
 *      finer instrument from #203: voteAdmissible(response) judges a SINGLE response.
 *      So a degraded ballot voids just that (case, vote) unit; the other cases in that
 *      run and the other runs for that case still count. A case left with fewer than the
 *      required admissible ballots is reported `underVoted` and drags measurement
 *      confidence to provisional -- honest, and it never silently averages a void ballot
 *      as if it were real evidence.
 *
 * WHAT THIS MODULE DOES *NOT* DO
 *   - It never calls the engine. `votes` are pre-scored rows (each a #202 scoreCase
 *     output plus an `admissible` flag the caller set from #203 voteAdmissible on the
 *     raw response). That keeps every guard here offline and deterministic.
 *   - It does not split train/heldout. The caller passes `trainIds` if a split exists;
 *     the gate consumes it. A splitter is a separate concern (upstream keeps it in
 *     rsi-task-dataset.js) and is not needed for the vote/gate logic.
 *   - It does not decide promotion. That is goal-gate.js. This module only makes the
 *     measurement trustworthy enough to gate on.
 */

const FP = require('./engine-fingerprint.js');

/**
 * Vote budget per measurement mode.
 *   screening    1 vote  -- a probe / early-kill pass. NEVER used to adopt: one vote is
 *                           exactly the anecdote this module exists to avoid.
 *   stable      >=3 votes -- the formal baseline and the gate's evidence. Three is the
 *                           smallest odd number that survives one flip.
 *   confirmation>=3 votes -- an INDEPENDENT re-run after the gate passes, so a candidate
 *                           is not adopted on the same rolls that selected it.
 * clampVotes bounds every knob to [1,5]: more than 5 repeats buys little against LLM
 * temperature and costs wall-clock linearly; fewer than 1 is meaningless.
 */
const DEFAULTS = Object.freeze({ screeningVotes: 1, stableVotes: 3, confirmationVotes: 3 });

function clampVotes(value) {
  return Math.max(1, Math.min(5, Math.floor(Number(value)) || 1));
}

/**
 * A train/heldout split as a Set, or null when there is no split at all.
 * Accepts an array or a Set; empty/absent/non-iterable input means "no split" and
 * returns null so no empty side is ever emitted.
 */
function toIdSet(ids) {
  if (ids == null) return null;
  const list = ids instanceof Set ? [...ids] : Array.isArray(ids) ? ids : null;
  if (!list || !list.length) return null;
  return new Set(list);
}

function normalizePolicy(input = {}) {
  const src = input && typeof input === 'object' ? input : {};
  return {
    screeningVotes: clampVotes(src.screeningVotes ?? DEFAULTS.screeningVotes),
    // stable/confirmation have a floor of 3 ON TOP of the clamp: a caller asking for 1
    // "stable" vote is asking for an anecdote labelled as a baseline, which is the exact
    // self-deception the confidence field must not permit.
    stableVotes: Math.max(3, clampVotes(src.stableVotes ?? DEFAULTS.stableVotes)),
    confirmationVotes: Math.max(3, clampVotes(src.confirmationVotes ?? DEFAULTS.confirmationVotes)),
  };
}

function votesFor(mode, policy = DEFAULTS) {
  const normalized = normalizePolicy(policy);
  if (mode === 'screening') return normalized.screeningVotes;
  if (mode === 'confirmation') return normalized.confirmationVotes;
  return normalized.stableVotes;
}

/**
 * Confidence of a completed measurement.
 * `completedVotes` is the MINIMUM admissible ballot count across cases (see
 * majorityVote), not the number of runs launched -- a run whose ballots were mostly
 * void did not really complete. screening is always provisional regardless of count,
 * because its whole purpose is a cheap non-authoritative probe.
 */
function measurementMeta(mode, repeatVotes, completedVotes = repeatVotes) {
  return {
    mode,
    repeatVotes,
    completedVotes,
    confidence: mode === 'screening'
      ? 'provisional'
      : completedVotes >= 3 ? 'stable' : 'provisional',
  };
}

/**
 * A historical single-vote result, re-labelled rather than re-measured. Upstream's rule
 * (and ours): do NOT rewrite an old 1-vote result to look stable, and do NOT pretend it
 * was never taken. It is carried at its true confidence so nobody later promotes across
 * it by mistake.
 */
function legacyMeta() {
  return { mode: 'screening', repeatVotes: 1, completedVotes: 1, confidence: 'legacy_single_vote' };
}

/**
 * Reserve the vote budget BEFORE measuring, so a run cannot stop half-way when the
 * budget is exhausted and leave incomplete evidence on disk (upstream's reserve()).
 * Returns whether the reservation fits and the remaining budget after it.
 */
function reserve(remaining, mode, policy) {
  const votes = votesFor(mode, policy);
  const have = Math.max(0, Math.floor(Number(remaining)) || 0);
  return { ok: have >= votes, votes, remaining: have >= votes ? have - votes : have };
}

/**
 * Collapse R runs of per-case scored rows into one trustworthy row set + aggregate.
 *
 * @param {Array} votes  each element {rows:[row...], fingerprint?} -- one completed run.
 *                       A row is a #202 scoreCase output: {caseId, shape, strict,
 *                       resultType, causeCode, mode, ...} plus an optional `admissible`
 *                       boolean (default true) the caller set from #203 voteAdmissible.
 * @param {object} opts
 *   mode           'screening'|'stable'|'confirmation' -> required votes + confidence.
 *   policy         vote-budget overrides (normalizePolicy).
 *   fingerprint    the measurement identity every vote must match (from #203). If any
 *                  vote's own fingerprint breaks comparability, the whole call fails --
 *                  you cannot majority-vote across eras, that is the one thing #203
 *                  exists to prevent.
 *   compare        injected comparator, defaults to FP.compareFingerprints (testability).
 *   trainIds       optional array/Set; when present, the aggregate is split train/heldout.
 *
 * @returns {object} { ok, reason?, rows, scores, meta, underVoted, admissibility,
 *                     incomparable } -- ok:false carries a structured reason instead of
 *                     throwing, so the loop can report WHY a measurement was refused
 *                     (same philosophy as goal-gate returning verdicts, not booleans).
 */
function majorityVote(votes, opts = {}) {
  const list = Array.isArray(votes) ? votes : [];
  const mode = opts.mode || 'stable';
  const required = votesFor(mode, opts.policy);
  const compare = typeof opts.compare === 'function' ? opts.compare : FP.compareFingerprints;

  const refuse = (reason, extra = {}) => ({
    ok: false, reason, votes: list.length, requiredVotes: required,
    rows: [], scores: null, meta: measurementMeta(mode, list.length, 0),
    underVoted: [], admissibility: null, incomparable: [],
    fingerprint: opts.fingerprint || null, ...extra,
  });

  if (!list.length) return refuse('no votes supplied');
  if (list.length < required) {
    return refuse(`measurement mode '${mode}' requires ${required} votes but only ${list.length} were supplied`,
      { incomplete: true });
  }

  // --- Era guard: every vote must carry the same fingerprint (or none at all). ---
  // Averaging rows from two engine versions is the precise failure #203 prevents, so it
  // is refused here rather than allowed to produce a plausible-looking mean.
  const incomparable = [];
  if (opts.fingerprint) {
    list.forEach((v, i) => {
      if (!v || !v.fingerprint) return; // a vote with no fingerprint is not asserted comparable
      const cmp = compare(opts.fingerprint, v.fingerprint);
      if (!cmp.comparable) incomparable.push({ vote: i, breaks: cmp.breaks.map((b) => b.axis) });
    });
    if (incomparable.length) {
      return refuse('votes span incomparable engine eras; cannot majority-vote across a fingerprint break',
        { incomparable });
    }
  }

  // --- Collect ballots per case, dropping inadmissible ones. ---
  const byCase = new Map();
  let totalBallots = 0, admissibleBallots = 0;
  const voidedByStage = {};
  for (const vote of list) {
    const rows = (vote && Array.isArray(vote.rows)) ? vote.rows : [];
    for (const row of rows) {
      if (!row || row.caseId == null) continue;
      totalBallots += 1;
      // admissible defaults to true: a caller that has not wired voteAdmissible yet gets
      // the old behaviour rather than having every ballot silently voided.
      const admissible = row.admissible !== false;
      if (!admissible) {
        const stage = row.voidStage || 'unknown';
        voidedByStage[stage] = (voidedByStage[stage] || 0) + 1;
        continue; // this (case,vote) ballot is void; it does not get to vote
      }
      admissibleBallots += 1;
      const bucket = byCase.get(row.caseId) || [];
      bucket.push(row);
      byCase.set(row.caseId, bucket);
    }
  }

  // --- Majority per case. Tie goes to "对" (pass), deliberately conservative: a tie
  // means the case is genuinely borderline, and counting a borderline case as passed
  // does NOT hand the candidate a free "fixed" -- it withholds a free "broken". Upstream
  // chose the same direction for the same reason ("不给候选白送破坏票"). ---
  const merged = [];
  const underVoted = [];
  let minAdmissible = Infinity;
  for (const [caseId, ballots] of byCase) {
    const n = ballots.length;
    if (n < minAdmissible) minAdmissible = n;
    if (n < required) underVoted.push(caseId);
    const yes = ballots.filter((r) => r.strict).length;
    const strict = yes * 2 >= n; // >= half, ties round up to pass
    // Representative row: prefer one whose strict matches the majority verdict, so the
    // carried attribution (resultType/causeCode/mode) describes the outcome we report.
    const rep = ballots.find((r) => !!r.strict === strict) || ballots[0];
    merged.push({
      ...rep,
      caseId,
      strict,
      vote: { admissible: n, yesVotes: yes, required, underVoted: n < required },
      // keep the representative's own resultType/causeCode/mode/shape/actionSpace intact
    });
  }
  if (minAdmissible === Infinity) minAdmissible = 0;

  // Zero ballots collected means the vote objects were shaped wrong (a caller passing
  // bare row arrays instead of {rows:[...]}) or the runs came back empty. Returning
  // ok:true with rows:[] would hand the loop a "successful measurement of nothing" --
  // which reads as a 0% score, the same fabrication the empty-split guard below
  // refuses. Refuse it with a reason instead; the gate already rejects empty rows, but
  // a malformed call should be loud at the point where the malformation happened.
  if (!byCase.size) {
    return refuse('no ballots found in the supplied votes (expected {rows:[{caseId,...}]} per vote); nothing was measured',
      { admissibility: { totalBallots, admissibleBallots, voidedBallots: totalBallots - admissibleBallots, voidedByStage } });
  }

  // --- Aggregate: overall + one bucket per shape ACTUALLY PRESENT (adaptation #2). ---
  // An EMPTY trainIds means "there is no split", not "the train side has zero cases":
  // aggRows([]) yields {total:0, strict_pct:0}, a 0% score over no data that any
  // consumer reading scores.train.strict_pct would take for a real measurement. That
  // is the same class of fabrication adaptation #3 refuses for relaxed_pct. It also
  // has to agree with gateReport, which guards on `trainIds.length` -- one input must
  // not mean two different things in two modules of one loop.
  const trainSet = toIdSet(opts.trainIds);
  const aggRows = (rows) => {
    const total = rows.length;
    const strictN = rows.filter((r) => r.strict).length;
    const out = { total, strict_pct: total ? +(100 * strictN / total).toFixed(2) : 0 };
    // relaxed only if the rows carry it (adaptation #3); never invent a partial score.
    if (rows.some((r) => typeof r.relaxed === 'number')) {
      out.relaxed_pct = +(100 * rows.reduce((s, r) => s + (r.relaxed || 0), 0) / (total || 1)).toFixed(2);
    }
    return out;
  };
  const shapeNames = [...new Set(merged.map((r) => r.shape).filter(Boolean))].sort();
  const buildSide = (rows) => {
    const side = aggRows(rows);
    side.shapes = {};
    for (const sh of shapeNames) {
      const sub = rows.filter((r) => r.shape === sh);
      if (sub.length) side.shapes[sh] = aggRows(sub);
    }
    return side;
  };
  const scores = { all: buildSide(merged), repeatVotes: list.length, shapeNames };
  // Echo the measurement fingerprint on scores (like upstream puts engineRev there) so
  // the gate can compare before/after measurements and refuse a cross-era promotion.
  if (opts.fingerprint) scores.fingerprint = opts.fingerprint;
  if (trainSet) {
    const trainRows = merged.filter((r) => trainSet.has(r.caseId));
    const heldRows = merged.filter((r) => !trainSet.has(r.caseId));
    // Only emit a side that actually holds cases, for the same reason as above: an
    // empty side reports strict_pct 0, which reads as "this side scored nothing"
    // rather than "this side was never measured".
    if (trainRows.length) scores.train = buildSide(trainRows);
    if (heldRows.length) scores.heldout = buildSide(heldRows);
  }

  const meta = measurementMeta(mode, list.length, minAdmissible);
  // A stable baseline where some case got fewer than `required` admissible ballots is not
  // fully stable; downgrade so nobody adopts across an under-voted case by accident.
  if (meta.confidence === 'stable' && underVoted.length) meta.confidence = 'provisional';

  return {
    ok: true,
    reason: null,
    rows: merged,
    scores,
    meta,
    fingerprint: opts.fingerprint || null,
    underVoted,
    admissibility: { totalBallots, admissibleBallots, voidedBallots: totalBallots - admissibleBallots, voidedByStage },
    incomparable: [],
  };
}

module.exports = {
  DEFAULTS, normalizePolicy, clampVotes, votesFor, measurementMeta, legacyMeta, reserve,
  majorityVote, toIdSet,
};
