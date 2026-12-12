'use strict';
/**
 * Guards for the shortlist tiebreak.
 *
 * The failure this locks down is structural, not a one-off miss. The
 * actionMismatch and qualifierGap caps deliberately pin a capped candidate to
 * exactly clarifyThreshold -- high enough to keep it clarifyable, never so low
 * that it becomes a silent no_match. The consequence is that a whole confusable
 * family lands on ONE score, and from there the shortlist is decided purely by
 * the tiebreak.
 *
 * Ranking those ties by `id.localeCompare` let the spelling of an opaque node
 * id choose who the user was offered. On the live CCB graph, widening utterance
 * coverage pushed more siblings into the tie band, and the candidate the
 * embeddings had ranked highest was truncated out of topK -- recall went DOWN
 * from adding MORE evidence.
 *
 * semanticScore is the discriminator because it is the only evidence a cap does
 * not touch: it is the raw cosine similarity that justified keeping the
 * candidate alive in the first place.
 *
 * These tests are offline on purpose. The real-graph fixture (/tmp/g.json) is
 * absent on a clean checkout, which silently skips every test that depends on
 * it; a guard that skips is worse than no guard, because it reads as coverage.
 *
 * Run:  node --test test/tie-break-guards.test.js   (from intent-engine/)
 */
const test = require('node:test');
const assert = require('node:assert/strict');

const { runDraftIntentTrial } = require('../lib/intent-draft-trial.js');

// A substantive-action query: inferAction scans CANCEL, CHANGE, QUERY, ASK, DO
// in that order, so the leading 查 resolves this to QUERY before 帮我 can make
// it DO. Every candidate below is typed DO, which is a genuine mismatch --
// QUERY/DO both count as substantive, so askNeutral does not exempt them and
// actionMismatch fires on all of them.
const QUERY = '查询余额明细';

/**
 * All three share one literal profile on purpose: same exact utterance hit
 * (0.56), same business-object hit (余额 -> 0.21), same actionMismatch penalty
 * (-0.28) => raw 0.49 => localScore 49. Identical localScore is the point: the
 * blended score then exceeds the clarify line for every one of them, so the cap
 * pins all three to exactly 40 and NOTHING but the tiebreak separates them.
 *
 * Names are latin so dice(query, name) stays under the 0.27 name-similarity
 * floor and cannot leak a per-candidate literal bonus into the tie.
 *
 * ids are ordered so that dictionary order and semantic order DISAGREE: i3 is
 * the best match semantically but sorts last by id, which is exactly the
 * production shape -- under topK=2 the id tiebreak truncates the right answer.
 */
function tieGraph() {
  const leaf = (id, name, type) => ({
    id, type: 'INTENT',
    properties: {
      name, intent_type: type, utterance_view: [QUERY],
      tb_object_name: '余额', scope_in: [], scope_out: [],
    },
  });
  return {
    nodes: [
      leaf('i1', 'alpha-one', 'DO'),
      leaf('i2', 'bravo-two', 'DO'),
      leaf('i3', 'charlie-three', 'DO'),
    ],
    edges: [],
  };
}

/**
 * semanticRecall embeds [query, ...pool.map(c => c.semanticText)], and
 * semanticText leads with the node name, so keying on a substring of the name
 * gives exact control over each cosine without depending on how the rest of
 * semanticText is assembled.
 */
function embedByName(table) {
  return async (texts) => texts.map((text, i) => {
    if (i === 0) return [1, 0];
    const entry = Object.entries(table).find(([name]) => String(text).includes(name));
    const want = (entry ? entry[1] : 0) / 100;
    return [want, Math.sqrt(Math.max(0, 1 - want * want))];
  });
}

/** The shortlist as the consumer sees it, minus rows appended by promotion. */
function shortlist(result) {
  return result.segments[0].candidates.filter((c) => !c.promoted);
}

test('shortlist: a tie band is ordered by semantic evidence, not by node id', async () => {
  const result = await runDraftIntentTrial(tieGraph(), QUERY,
    { strategy: 'hybrid', model: 'off', topK: 5, clarifyThreshold: 40 },
    { embed: embedByName({ 'alpha-one': 50, 'bravo-two': 70, 'charlie-three': 90 }) });

  assert.equal(result.stages.semantic, 'ok');
  const list = shortlist(result);
  // All three really are tied: if any cap had failed to fire, the scores would
  // separate them and this test would be asserting nothing about the tiebreak.
  assert.deepEqual(list.map((c) => c.score), [40, 40, 40],
    'the cap must pin the whole family onto one score, or there is no tie to break');
  assert.deepEqual(list.map((c) => c.id), ['i3', 'i2', 'i1'],
    'ties go to the candidate the embeddings ranked highest, not to the lowest-sorting id');
  assert.deepEqual(list.map((c) => c.semanticScore), [90, 70, 50]);
});

test('shortlist: topK truncation keeps the semantic best instead of dropping it', async () => {
  // The production signature. topK is smaller than the tie band, so truncation
  // is what decides the outcome; under the id tiebreak the 90-scoring i3 sorted
  // last and was cut entirely -- adding utterance coverage made the right
  // intent UNREACHABLE.
  const result = await runDraftIntentTrial(tieGraph(), QUERY,
    { strategy: 'hybrid', model: 'off', topK: 2, clarifyThreshold: 40 },
    { embed: embedByName({ 'alpha-one': 50, 'bravo-two': 70, 'charlie-three': 90 }) });

  const ids = shortlist(result).map((c) => c.id);
  assert.deepEqual(ids, ['i3', 'i2']);
  assert.ok(ids.includes('i3'), 'the highest-scoring candidate must survive truncation');
});

test('shortlist: semantic evidence is a tiebreak, never a way around a cap', async () => {
  // A capped candidate must not be able to climb over a clean match by scoring
  // well on cosine alone. `clean` agrees with the query action (QUERY/QUERY),
  // so no cap touches it and its score stays far above the clarify line;
  // `capped` has a higher semanticScore but is pinned to 40.
  const doc = {
    nodes: [
      { id: 'clean', type: 'INTENT', properties: {
        name: 'delta-four', intent_type: 'QUERY', utterance_view: [QUERY],
        tb_object_name: '余额', scope_in: [], scope_out: [] } },
      { id: 'capped', type: 'INTENT', properties: {
        name: 'echo-five', intent_type: 'DO', utterance_view: [QUERY],
        tb_object_name: '余额', scope_in: [], scope_out: [] } },
    ],
    edges: [],
  };
  const result = await runDraftIntentTrial(doc, QUERY,
    { strategy: 'hybrid', model: 'off', topK: 5, clarifyThreshold: 40 },
    { embed: embedByName({ 'delta-four': 30, 'echo-five': 95 }) });

  const list = shortlist(result);
  assert.equal(list[0].id, 'clean', 'an uncapped match outranks a capped one');
  assert.ok(list[0].score > list[1].score, 'score still dominates; semanticScore only breaks ties');
  assert.equal(result.stats.semantic.caps.actionMismatch, 1);
});

test('shortlist: the rules path has no embedding evidence, so it keeps the id ordering', async () => {
  // strategy:'rules' never enters semanticRecall, so semanticScore stays null
  // for every candidate and the new key must collapse to the old behaviour.
  // Without this, the fix would silently re-order a path that has no evidence
  // to reorder on.
  const result = await runDraftIntentTrial(tieGraph(), QUERY,
    { strategy: 'rules', model: 'off', topK: 5 }, {});

  const list = shortlist(result);
  assert.ok(list.length > 1, 'the literal path must still recall candidates');
  assert.ok(list.every((c) => c.semanticScore === null),
    'rules runs embed nothing, so there is no semantic evidence to prefer');
  const ids = list.map((c) => c.id);
  assert.deepEqual(ids, [...ids].sort((a, b) => a.localeCompare(b)),
    'with no semantic evidence the tiebreak stays deterministic by id');
});
