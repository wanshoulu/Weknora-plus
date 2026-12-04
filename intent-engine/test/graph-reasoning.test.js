'use strict';
/**
 * Offline tests for the graph-reasoning stage and the per-path detail the
 * engine now reports.
 *
 * Two kinds of fixture are used on purpose:
 *  - the real CCB mobile-banking graph (2237 nodes / 2411 edges) for the
 *    end-to-end behaviour a user actually sees, with every expected number
 *    derived independently from the raw edges in this file rather than copied
 *    from a previous run, so a logic change cannot be "confirmed" by a stale
 *    constant;
 *  - small synthetic graphs for the edge cases the live graph does not contain
 *    (dangling ends, same_as-only pairs, poisoned edges, cap bookkeeping).
 *
 * Run:  node --test test/            (from intent-engine/)
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const engine = require('../lib/intent-draft-trial.js');
const { toIntentDocument } = require('../lib/v41-bridge.js');

const {
  buildGraphIndex, annotateConfusable, graphClarification, summarizeLocal,
  semanticRecall, runDraftIntentTrial,
} = engine;

// ---------------------------------------------------------------------------
// fixtures
// ---------------------------------------------------------------------------

const FIXTURE = process.env.GRAPH_FIXTURE || '/tmp/g.json';
const hasRealGraph = fs.existsSync(FIXTURE);
const raw = hasRealGraph ? JSON.parse(fs.readFileSync(FIXTURE, 'utf8')) : null;
const realDoc = hasRealGraph ? toIntentDocument(raw.data) : null;

/**
 * Recompute the graph-index numbers straight from the raw edge list.
 *
 * This deliberately does NOT reuse buildGraphIndex: the point is to have a
 * second, independent reading of the same edges so the assertions compare two
 * derivations instead of comparing one derivation against itself.
 *
 * Mirrors v41-bridge, which keeps LEAF nodes only -- so an edge whose far end
 * is CATEGORY/DOMAIN/ROOT has no INTENT to point at and is dangling.
 */
function deriveExpectedFromRaw(doc) {
  const leaf = new Set(
    doc.nodes.filter((n) => String(n.type).toUpperCase() === 'LEAF').map((n) => String(n.id)),
  );
  const edges = doc.edges;
  const keyOf = (a, b) => (a < b ? `${a}|${b}` : `${b}|${a}`);
  const out = {
    edgesScanned: edges.length, hierarchyEdges: 0,
    confusableUsable: 0, confusableDangling: 0,
    equivalentUsable: 0, equivalentDangling: 0,
    contradictoryPairs: 0, annotatedNeighbors: 0, intentsWithNeighbors: 0,
  };
  const confPairs = new Set();
  const eqPairs = new Set();
  const touched = new Set();
  for (const e of edges) {
    const type = String((e && e.type) || '');
    if (type !== 'confusable_with' && type !== 'same_as') { if (type) out.hierarchyEdges += 1; continue; }
    const s = String((e && e.source) || '');
    const t = String((e && e.target) || '');
    if (!s || !t || s === t || !leaf.has(s) || !leaf.has(t)) {
      if (type === 'confusable_with') out.confusableDangling += 1; else out.equivalentDangling += 1;
      continue;
    }
    const key = keyOf(s, t);
    if (type === 'same_as') {
      if (!eqPairs.has(key)) { out.equivalentUsable += 1; eqPairs.add(key); }
      continue;
    }
    if (!confPairs.has(key)) { out.confusableUsable += 1; confPairs.add(key); }
    const props = (e && e.properties) || {};
    if (String(props.confusable_note || props.evidence || '').trim()) out.annotatedNeighbors += 1;
    touched.add(s); touched.add(t);
  }
  for (const key of confPairs) if (eqPairs.has(key)) out.contradictoryPairs += 1;
  out.intentsWithNeighbors = touched.size;
  return out;
}

/** A leaf-shaped V4.1 node, the only shape the bridge turns into an INTENT. */
function leaf(id, title, extra = {}) {
  return {
    id,
    type: 'LEAF',
    properties: {
      title,
      domain: extra.domain || 'ccb',
      scope_in: extra.scope_in || [],
      scenes: JSON.stringify(extra.scenes || []),
    },
  };
}

/** An INTENT node in the engine's own document shape (post-bridge). */
function intent(id, name, props = {}) {
  return {
    id, type: 'INTENT',
    properties: {
      name,
      domain: props.domain || 'ccb',
      intent_type: props.intent_type || 'QUERY',
      tb_object_name: props.tb_object_name || '',
      object_view: props.object_view || [],
      utterance_view: props.utterance_view || [name],
      scope_in: props.scope_in || [],
      scope_out: props.scope_out || [],
      negative_view: props.negative_view || [],
      clarification_prompt: props.clarification_prompt || '',
      ...props.extra,
    },
  };
}

function confusable(source, target, note) {
  return { id: `e.${source}.${target}`, type: 'confusable_with', source, target, properties: note ? { confusable_note: note } : {} };
}
function sameAs(source, target) {
  return { id: `s.${source}.${target}`, type: 'same_as', source, target, properties: {} };
}

// modelJudge's injection point sits at the provider layer, so a fake judge has
// to return the raw OpenAI shape; modelJudge parses choices[0].message.content.
const providerReply = (decisions) => async () => ({
  choices: [{ message: { content: JSON.stringify({ decisions }) } }],
});
const fakeRoute = () => ({ id: 'fake-model', route: {} });

// semanticRecall embeds [query, ...pool.map(c => c.semanticText)], so a score
// table keyed by semanticText gives exact control over each cosine.
function embedByScore(table) {
  return async (texts) => texts.map((t, i) => {
    if (i === 0) return [1, 0];
    const want = Number(table[t] ?? 0) / 100;
    return [want, Math.sqrt(Math.max(0, 1 - want * want))];
  });
}

/** A candidate shaped the way localRecall hands it to semanticRecall. */
function scored(id, name, localScore, semanticText, flags = {}) {
  return {
    id, name, semanticText, localScore, score: localScore, semanticScore: null,
    evidence: [], actionMismatch: !!flags.actionMismatch, negative: !!flags.negative,
    qualifierGap: !!flags.qualifierGap,
  };
}

// ---------------------------------------------------------------------------
// 1. graph index over the real CCB graph
// ---------------------------------------------------------------------------

test('buildGraphIndex: every reported count matches an independent reading of the raw edges', { skip: !hasRealGraph }, () => {
  const { stats } = buildGraphIndex(realDoc);
  const expected = deriveExpectedFromRaw(raw.data);
  for (const key of Object.keys(expected)) {
    assert.equal(stats[key], expected[key], `stats.graph.${key}`);
  }
});

test('buildGraphIndex: real graph carries contradictions and annotations worth reasoning over', { skip: !hasRealGraph }, () => {
  const { stats } = buildGraphIndex(realDoc);
  // The live graph stores most relations twice; the index must dedupe to pairs.
  assert.ok(stats.confusableUsable > 0, 'expected usable confusable pairs');
  assert.ok(stats.annotatedNeighbors > stats.confusableUsable,
    'bidirectional duplicates should make annotated occurrences exceed unique pairs');
  assert.ok(stats.contradictoryPairs >= 1,
    'the live graph is known to label some pairs both same_as and confusable_with');
  assert.ok(stats.intentsWithNeighbors > 0, 'some intents must have confusable neighbours');
  // Nothing may be silently dropped: every scanned edge is either hierarchy or
  // one of the two semantic relations, so the three must add back up to the total.
  const rawConfusable = raw.data.edges.filter((e) => e.type === 'confusable_with').length;
  const rawSameAs = raw.data.edges.filter((e) => e.type === 'same_as').length;
  assert.equal(stats.hierarchyEdges + rawConfusable + rawSameAs, stats.edgesScanned,
    'edge accounting must close');
});

/**
 * The index dedupes relations stored in both directions to one pair, so the
 * usable counters count pairs while the dangling counters count edges. Both
 * readings have to be consistent with the raw edge list.
 */
test('buildGraphIndex: pair deduplication is consistent with the raw edge list', { skip: !hasRealGraph }, () => {
  const { stats } = buildGraphIndex(realDoc);
  const leaf = new Set(raw.data.nodes.filter((n) => n.type === 'LEAF').map((n) => String(n.id)));
  const pairs = (type) => {
    const set = new Set();
    let dangling = 0;
    for (const e of raw.data.edges) {
      if (e.type !== type) continue;
      const s = String(e.source);
      const t = String(e.target);
      if (!s || !t || s === t || !leaf.has(s) || !leaf.has(t)) { dangling += 1; continue; }
      set.add([s, t].sort().join('|'));
    }
    return { pairs: set.size, dangling };
  };
  const conf = pairs('confusable_with');
  const eq = pairs('same_as');
  assert.equal(stats.confusableUsable, conf.pairs);
  assert.equal(stats.confusableDangling, conf.dangling);
  assert.equal(stats.equivalentUsable, eq.pairs);
  assert.equal(stats.equivalentDangling, eq.dangling);
  assert.ok(conf.dangling < conf.pairs * 2, 'most confusable edges resolve to a real pair');
});

test('buildGraphIndex: same_as is indexed but never becomes a reasoning neighbour', { skip: !hasRealGraph }, () => {
  const { neighbors } = buildGraphIndex(realDoc);
  // Every neighbour row must come from a confusable_with edge. same_as pairs that
  // are not ALSO confusable must not appear anywhere.
  const confusablePairs = new Set();
  for (const e of raw.data.edges) {
    if (e.type !== 'confusable_with') continue;
    confusablePairs.add([e.source, e.target].sort().join('|'));
  }
  for (const [from, rows] of neighbors) {
    for (const row of rows) {
      assert.ok(confusablePairs.has([from, row.id].sort().join('|')),
        `neighbour ${from} -> ${row.id} is not backed by a confusable_with edge`);
    }
  }
});

test('buildGraphIndex: notes are truncated to the documented cap', { skip: !hasRealGraph }, () => {
  const { neighbors } = buildGraphIndex(realDoc);
  let sawTruncation = false;
  for (const rows of neighbors.values()) {
    for (const row of rows) {
      if (!row.note) continue;
      assert.ok(row.note.length <= 141, `note too long: ${row.note.length}`);
      if (row.note.length === 141) {
        assert.ok(row.note.endsWith('…'), 'truncated note must end with an ellipsis');
        sawTruncation = true;
      }
    }
  }
  assert.ok(sawTruncation, 'the live graph has notes long enough to truncate');
});

// ---------------------------------------------------------------------------
// 2. synthetic edge cases the live graph does not cover
// ---------------------------------------------------------------------------

test('buildGraphIndex: an edge whose far end is not an INTENT is dangling, not dropped', () => {
  const doc = {
    nodes: [intent('a', '甲'), intent('b', '乙')],
    edges: [confusable('a', 'b', '规则'), confusable('a', 'category.x', '悬空规则')],
  };
  const { stats, neighbors } = buildGraphIndex(doc);
  assert.equal(stats.confusableUsable, 1);
  assert.equal(stats.confusableDangling, 1);
  assert.equal(stats.edgesScanned, 2);
  assert.deepEqual([...neighbors.get('a')].map((r) => r.id), ['b']);
});

test('buildGraphIndex: one edge annotates both endpoints exactly once', () => {
  const doc = { nodes: [intent('a', '甲'), intent('b', '乙')], edges: [confusable('a', 'b', '规则')] };
  const { neighbors, stats } = buildGraphIndex(doc);
  assert.deepEqual(neighbors.get('a').map((r) => r.id), ['b']);
  assert.deepEqual(neighbors.get('b').map((r) => r.id), ['a']);
  assert.equal(neighbors.get('a')[0].note, '规则');
  assert.equal(neighbors.get('b')[0].note, '规则');
  assert.equal(stats.annotatedNeighbors, 1, 'a single edge must not be counted twice');
  assert.equal(stats.intentsWithNeighbors, 2);
});

test('buildGraphIndex: a pair stored in both directions stays one pair but keeps its note', () => {
  const doc = {
    nodes: [intent('a', '甲'), intent('b', '乙')],
    // second copy carries the note the first one lacks
    edges: [confusable('a', 'b', ''), confusable('b', 'a', '补上的规则')],
  };
  const { neighbors, stats } = buildGraphIndex(doc);
  assert.equal(stats.confusableUsable, 1);
  assert.equal(neighbors.get('a').length, 1);
  assert.equal(neighbors.get('a')[0].note, '补上的规则');
  assert.equal(neighbors.get('b')[0].note, '补上的规则');
});

test('buildGraphIndex: same_as alone produces no neighbours but is still counted', () => {
  const doc = { nodes: [intent('a', '甲'), intent('b', '乙')], edges: [sameAs('a', 'b')] };
  const { neighbors, stats } = buildGraphIndex(doc);
  assert.equal(stats.equivalentUsable, 1);
  assert.equal(stats.contradictoryPairs, 0);
  assert.equal(neighbors.size, 0, 'same_as must never drive reasoning');
});

test('buildGraphIndex: a pair labelled both same_as and confusable_with is reported as contradictory', () => {
  const doc = {
    nodes: [intent('a', '甲'), intent('b', '乙')],
    edges: [confusable('a', 'b', '规则'), sameAs('a', 'b')],
  };
  const { stats, neighbors } = buildGraphIndex(doc);
  assert.equal(stats.contradictoryPairs, 1);
  assert.equal(stats.confusableUsable, 1);
  assert.equal(stats.equivalentUsable, 1);
  // The contradiction is reported, but the annotated rule stays usable: it was
  // written by a human to separate exactly these two intents.
  assert.equal(neighbors.get('a')[0].note, '规则');
});

test('buildGraphIndex: a self-loop and an empty endpoint are both dangling', () => {
  const doc = {
    nodes: [intent('a', '甲')],
    edges: [confusable('a', 'a', '自环'), confusable('', 'a', '缺端点')],
  };
  const { stats, neighbors } = buildGraphIndex(doc);
  assert.equal(stats.confusableUsable, 0);
  assert.equal(stats.confusableDangling, 2);
  assert.equal(neighbors.size, 0);
});

test('buildGraphIndex: falls back to evidence when confusable_note is absent', () => {
  const doc = {
    nodes: [intent('a', '甲'), intent('b', '乙')],
    edges: [{ id: 'e1', type: 'confusable_with', source: 'a', target: 'b', properties: { evidence: '来自证据的说明' } }],
  };
  const { neighbors } = buildGraphIndex(doc);
  assert.equal(neighbors.get('a')[0].note, '来自证据的说明');
});

test('annotateConfusable: annotated rules survive the neighbour cap', () => {
  const doc = {
    nodes: [intent('a', '甲'), intent('b', '乙'), intent('c', '丙'), intent('d', '丁'), intent('e', '戊')],
    edges: [
      // b/c/d have no note; e does. Alphabetical order would drop e without the
      // "notes first" sort, and e is the only row that can drive a clarification.
      confusable('a', 'b', ''), confusable('a', 'c', ''), confusable('a', 'd', ''), confusable('a', 'e', '有规则的邻居'),
    ],
  };
  const graph = buildGraphIndex(doc);
  const shortlist = [[{ id: 'a', name: '甲', evidence: [] }]];
  assert.equal(annotateConfusable(shortlist, graph), 1);
  const rows = shortlist[0][0].confusable;
  assert.equal(rows.length, 3, 'GRAPH_NEIGHBOR_MAX');
  assert.equal(rows[0].id, 'e', 'the annotated neighbour must be kept first');
  // The evidence names the annotated one first; the other two are whatever the
  // cap kept, so assert the shape (annotated first, three names) not the tail.
  const evidence = shortlist[0][0].evidence[0];
  assert.ok(evidence.startsWith('图谱易混淆：戊'), evidence);
  assert.equal(evidence.split('、').length, 3, evidence);
});

test('annotateConfusable: candidates without neighbours are left untouched and uncounted', () => {
  const doc = { nodes: [intent('a', '甲'), intent('b', '乙'), intent('z', '孤')], edges: [confusable('a', 'b', '规则')] };
  const graph = buildGraphIndex(doc);
  const shortlist = [[{ id: 'z', name: '孤', evidence: [] }]];
  assert.equal(annotateConfusable(shortlist, graph), 0);
  assert.equal(shortlist[0][0].confusable, undefined);
  assert.deepEqual(shortlist[0][0].evidence, []);
});

test('graphClarification: quotes the annotated rule and names both intents', () => {
  const text = graphClarification({ name: '月收益', confusable: [{ id: 'x', name: '收益分析', note: '笼统问收益→收益分析；明确只要当月→月收益。' }] });
  assert.ok(text.startsWith('笼统问收益→收益分析；明确只要当月→月收益。'), text);
  assert.ok(text.includes('“月收益”'), text);
  assert.ok(text.includes('“收益分析”'), text);
});

test('graphClarification: returns "" without an annotated rule so callers can fall back', () => {
  assert.equal(graphClarification({ name: '甲', confusable: [{ id: 'b', name: '乙', note: '' }] }), '');
  assert.equal(graphClarification({ name: '甲', confusable: [] }), '');
  assert.equal(graphClarification({ name: '甲' }), '');
  assert.equal(graphClarification(null), '');
});

test('graphClarification: a lone annotated neighbour names the intent the rule separates', () => {
  // The dominant shape in the live graph is a single annotated pair. Naming only
  // the candidate would leave out the intent the note was written to contrast,
  // which is the whole reason the note exists.
  const text = graphClarification({ name: '甲', confusable: [{ id: 'b', name: '乙', note: '规则' }] });
  assert.equal(text, '规则 您是想办理“甲”，还是“乙”？');
});

test('graphClarification: falls back to a yes/no question when the neighbour is unnamed', () => {
  const text = graphClarification({ name: '甲', confusable: [{ id: 'b', name: '', note: '规则' }] });
  assert.equal(text, '规则 您是想办理“甲”吗？');
});

test('graphClarification: does not name the candidate as its own alternative', () => {
  const text = graphClarification({ name: '甲', confusable: [{ id: 'a', name: '甲', note: '规则' }] });
  assert.equal(text, '规则 您是想办理“甲”吗？');
});

// ---------------------------------------------------------------------------
// 3. literal path detail
// ---------------------------------------------------------------------------

test('summarizeLocal: reports which literal signals fired, not just how many rows scored', () => {
  const lists = [[
    { expressionExact: true, expressionText: '查询余额', objectHitText: '余额', nearExpression: false, partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
    { expressionExact: false, nearExpression: true, expressionText: '看看余额', objectHitText: '', partialObject: true, negative: true, negativeTerms: ['余额明细'], actionMismatch: true, qualifierGap: true },
    { expressionExact: true, expressionText: '查询余额', objectHitText: '账户余额', nearExpression: false, partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
  ]];
  const summary = summarizeLocal(lists, ['查一下余额']);
  assert.equal(summary.exactExpressions, 2);
  assert.equal(summary.nearExpressions, 1);
  assert.equal(summary.objectHits, 2);
  assert.equal(summary.partialObjectHits, 1);
  assert.equal(summary.negativeHits, 1);
  assert.equal(summary.actionMismatches, 1);
  assert.equal(summary.qualifierGaps, 1);
  assert.deepEqual(summary.expressions, ['查询余额', '看看余额'],
    'exact matches are listed first, duplicates once, near matches after');
  assert.deepEqual(summary.objects, ['余额', '账户余额']);
  assert.deepEqual(summary.negatives, ['余额明细'], 'the exclusion term that fired is named');
  assert.deepEqual(summary.actions, ['QUERY'], '查一下余额 infers a query action');
  assert.ok(summary.topics.length >= 1);
});

test('summarizeLocal: near matches are sampled when nothing matched verbatim', () => {
  // The live CCB graph has no utterance that equals a spoken query verbatim, so
  // sampling exact hits only would report an empty list while dozens of near
  // matches went unseen.
  const lists = [[
    { expressionExact: false, nearExpression: true, expressionText: '相近表达一', objectHitText: '', partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
    { expressionExact: false, nearExpression: true, expressionText: '相近表达二', objectHitText: '', partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
  ]];
  const summary = summarizeLocal(lists, ['随便问问']);
  assert.equal(summary.exactExpressions, 0);
  assert.equal(summary.nearExpressions, 2);
  assert.deepEqual(summary.expressions, ['相近表达一', '相近表达二']);
});

test('summarizeLocal: exact matches are listed before near ones', () => {
  const lists = [[
    { expressionExact: false, nearExpression: true, expressionText: '近似', objectHitText: '', partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
    { expressionExact: true, expressionText: '精确', objectHitText: '', partialObject: false, negative: false, negativeTerms: [], actionMismatch: false, qualifierGap: false },
  ]];
  assert.deepEqual(summarizeLocal(lists, ['精确']).expressions, ['精确', '近似']);
});

test('summarizeLocal: each sample list is bounded', () => {
  const rows = Array.from({ length: 40 }, (_, i) => ({
    expressionExact: true, expressionText: `表达${i}`, objectHitText: `对象${i}`,
    nearExpression: false, partialObject: false, negative: true, negativeTerms: [`排除${i}`],
    actionMismatch: false, qualifierGap: false,
  }));
  const summary = summarizeLocal([rows], ['查询']);
  assert.equal(summary.expressions.length, 6);
  assert.equal(summary.objects.length, 6);
  assert.equal(summary.negatives.length, 6);
  // Counts stay exact even though the samples are bounded.
  assert.equal(summary.exactExpressions, 40);
  assert.equal(summary.objectHits, 40);
  assert.equal(summary.negativeHits, 40);
});

test('runDraftIntentTrial: compact() strips the internal per-candidate signals', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'rules', topK: 5 }, {});
  const candidate = result.segments[0].candidates[0];
  assert.ok(candidate, 'expected a shortlisted candidate');
  for (const internal of ['semanticText', 'actionMismatch', 'negative', 'qualifierGap',
    'expressionExact', 'nearExpression', 'expressionText', 'objectHitText', 'partialObject']) {
    assert.equal(candidate[internal], undefined, `${internal} must not leak into the payload`);
  }
  // confusable is part of the contract, so it must survive compaction.
  assert.ok(Array.isArray(candidate.confusable), 'confusable neighbours must reach the consumer');
});

test('runDraftIntentTrial: stats.local describes the literal path that actually ran', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '查有哪些理财产品', { strategy: 'rules', topK: 5 }, {});
  const local = result.stats.local;
  assert.ok(local, 'stats.local must be populated');
  assert.ok(local.exactExpressions + local.nearExpressions + local.objectHits > 0,
    'the literal path found something on this query');
  assert.deepEqual(local.actions, ['QUERY']);
  assert.deepEqual(local.topics, ['有哪些理财产品']);
  // The expressions that actually matched are named, near matches included:
  // this graph has no utterance equal to a spoken query verbatim, so sampling
  // exact hits only would leave the list empty while 73 near matches go unseen.
  assert.ok(local.expressions.length > 0, 'matched expressions are named');
  assert.ok(local.expressions.some((e) => e.includes('理财')),
    `expected a 理财 expression hit, got ${JSON.stringify(local.expressions)}`);
  assert.ok(local.expressions.length <= 6, 'the sample is bounded');
  // Consistency with the flat counters the Go side already consumes.
  assert.equal(result.stats.scoredCandidates, result.intentCount * result.segments.length);
});

test('runDraftIntentTrial: stats.local reports the exclusion term that fired', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '查有哪些理财产品', { strategy: 'rules', topK: 5 }, {});
  const local = result.stats.local;
  // scope_out is mapped from the graph (65 leafs carry it), so the negative
  // boundary is reachable. Before the mapping it was structurally impossible
  // for this counter ever to move.
  assert.ok(local.negativeHits > 0, 'expected an exclusion boundary to fire');
  assert.ok(local.negatives.length > 0, 'the term that tripped it is named');
  assert.ok(local.negatives.length <= local.negativeHits);
});

test('localRecall: a penalised candidate names the exclusion term in its evidence', { skip: !hasRealGraph }, () => {
  // Checked over the full candidate list rather than the shortlist: a candidate
  // that lost 32 points to the exclusion penalty is exactly the one that does
  // not survive into the top 5, so the shortlist is the wrong place to look.
  const candidates = engine.localRecall(realDoc, '查有哪些理财产品', null);
  const flagged = candidates.filter((c) => c.negative);
  assert.ok(flagged.length > 0, 'expected penalised candidates');
  for (const c of flagged) {
    const line = c.evidence.find((e) => e.startsWith('命中排除边界：'));
    assert.ok(line, `${c.name} is penalised but its evidence does not say why`);
    assert.ok(c.negativeTerms.length > 0, `${c.name} has no exclusion terms`);
    assert.ok(c.negativeTerms.some((term) => line.includes(term)),
      `evidence ${line} does not name any of ${JSON.stringify(c.negativeTerms)}`);
  }
});

test('runDraftIntentTrial: the bridge maps the domain but cannot invent a business object', { skip: !hasRealGraph }, async () => {
  // The live graph carries business_objects on 1352 of 1811 leafs, but the
  // values are domains (财富域/生活域/...). domain feeds display and the judge
  // prompt only, never a score, so that is where it belongs; routing it into
  // tb_object_name would have given every leaf in a domain the same
  // object-match bonus (measured: one transfer query credited 59 intents).
  const result = await runDraftIntentTrial(realDoc, '查有哪些理财产品', { strategy: 'rules', topK: 5 }, {});
  const top = result.segments[0].candidates[0];
  assert.equal(top.domain, '财富域', 'domain reaches the consumer');
  // The source graph has no business-object field at all, so the literal path
  // object signal stays zero. That is a graph-data gap, honestly reported
  // rather than papered over by a mapping.
  assert.equal(result.stats.local.objectHits, 0);
  assert.deepEqual(result.stats.local.objects, []);
  assert.equal(top.businessObject, '');
});

test('runDraftIntentTrial: mapping the graph domain-level fields would not corrupt scoring', { skip: !hasRealGraph }, async () => {
  // Guards the bridge decision: with only scope_out and domain mapped, no
  // intent may pick up a domain-wide object bonus. Every objectHit must come
  // from a term that distinguishes this intent from its siblings.
  const result = await runDraftIntentTrial(realDoc, '转账给张三100', { strategy: 'rules', topK: 5 }, {});
  assert.equal(result.stats.local.objectHits, 0,
    'no domain-level term may register as a business-object hit');
});

// ---------------------------------------------------------------------------
// 4. semantic path detail and cap bookkeeping
// ---------------------------------------------------------------------------

test('semanticRecall: a cap is only counted when it actually lowered the score', async () => {
  const candidates = [
    // 80 -> blended 80 -> capped to 39: counted
    scored('a', '动作不符且高分', 80, 'A', { actionMismatch: true }),
    // 20 -> blended 20 -> min(20,39)=20: NOT counted, nothing was lowered
    scored('b', '动作不符但已低于上限', 20, 'B', { actionMismatch: true }),
    // 50 -> blended 50 -> capped to 24: counted
    scored('c', '命中排除边界', 50, 'C', { negative: true }),
    // semantic 75 exempts the qualifier cap entirely
    scored('d', '语义已对齐', 60, 'D', { qualifierGap: true }),
    // semantic 30 -> blended 60 -> capped to 39: counted
    scored('e', '限定词未覆盖', 60, 'E', { qualifierGap: true }),
  ];
  const run = await semanticRecall('测试问题', candidates, embedByScore({ A: 10, B: 10, C: 10, D: 75, E: 30 }));
  assert.deepEqual(run.caps, { actionMismatch: 1, negative: 1, qualifierGap: 1 });
  assert.equal(run.semanticEvidence, 1, 'only the semantically aligned candidate counts as evidence');
  const byId = Object.fromEntries(candidates.map((c) => [c.id, c]));
  assert.equal(byId.a.score, 39);
  assert.equal(byId.b.score, 20, 'an already-low candidate must not be re-capped');
  assert.equal(byId.c.score, 24);
  assert.equal(byId.d.score, 71, 'semantic >= 70 exempts the qualifier cap');
  assert.equal(byId.e.score, 39);
});

test('semanticRecall: reports the pool it actually embedded and its semantic yield', async () => {
  const candidates = Array.from({ length: 5 }, (_, i) => scored(`c${i}`, `候选${i}`, 10 + i, `T${i}`));
  const run = await semanticRecall('问题', candidates, embedByScore({ T0: 10, T1: 30, T2: 50, T3: 70, T4: 90 }));
  assert.equal(run.pool, 5);
  assert.equal(run.embedded, 6, 'the query is embedded alongside the pool');
  assert.equal(run.semanticMax, 90);
  assert.equal(run.semanticMean, 50);
  assert.equal(run.semanticEvidence, 2, 'only scores >= 65 count as semantic evidence');
  assert.deepEqual(run.topSemantic.map((r) => r.name), ['候选4', '候选3', '候选2']);
  assert.equal(run.topSemantic[0].semanticScore, 90);
});

test('semanticRecall: rankChanges counts how far the fusion moved the literal ranking', async () => {
  // Flipped: local order Y,X becomes blended order X,Y -> both positions move.
  const flipped = [
    scored('x', 'X', 40, 'X'), scored('y', 'Y', 50, 'Y'),
  ];
  const moved = await semanticRecall('问题', flipped, embedByScore({ X: 90, Y: 10 }));
  assert.equal(moved.rankChanges, 2);

  // Preserved: same order before and after fusion.
  const stable = [
    scored('x', 'X', 50, 'X'), scored('y', 'Y', 30, 'Y'),
  ];
  const held = await semanticRecall('问题', stable, embedByScore({ X: 40, Y: 40 }));
  assert.equal(held.rankChanges, 0);
});

test('semanticRecall: a candidate list larger than the pool cap is pre-filtered', async () => {
  const candidates = Array.from({ length: 80 }, (_, i) => scored(`c${i}`, `候选${i}`, i, `T${i}`));
  const run = await semanticRecall('问题', candidates, embedByScore({}));
  assert.equal(run.pool, 60, 'only the top 60 by literal score enter the semantic path');
  assert.equal(run.embedded, 61);
});

test('runDraftIntentTrial: stats.semantic is populated on the hybrid path', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'off', topK: 5 },
    { embed: embedByScore({}) });
  assert.equal(result.stages.semantic, 'ok');
  const sem = result.stats.semantic;
  assert.ok(sem, 'stats.semantic must be populated');
  assert.equal(sem.pool, result.stats.semanticPool, 'nested pool must agree with the flat counter');
  assert.ok(sem.embedded >= sem.pool, 'the query is embedded too');
  assert.ok(typeof sem.semanticMax === 'number' && typeof sem.semanticMean === 'number');
  assert.ok(typeof sem.rankChanges === 'number');
  assert.ok(sem.caps && typeof sem.caps.actionMismatch === 'number');
  assert.ok(Array.isArray(sem.topSemantic));
});

test('runDraftIntentTrial: a failing embedder degrades the semantic path only', { skip: !hasRealGraph }, async () => {
  const boom = async () => { throw new Error('语义服务不可用'); };
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'off', topK: 5 }, { embed: boom });
  assert.match(result.stages.semantic, /^degraded: 语义服务不可用/);
  assert.equal(result.stats.semantic, null, 'a path that never ran must not report numbers');
  assert.equal(result.stages.graph, 'ok', 'graph reasoning does not depend on embeddings');
  assert.ok(result.segments[0].candidates.length > 0, 'the literal path still produced a verdict');
});

// ---------------------------------------------------------------------------
// 5. model path detail
// ---------------------------------------------------------------------------

test('runDraftIntentTrial: stats.model lists the candidates actually handed to the judge', { skip: !hasRealGraph }, async () => {
  let submittedToJudge = null;
  const judgeCall = async (route, body) => {
    const payload = JSON.parse(body.messages[1].content);
    submittedToJudge = payload.segments[0].candidates.map((c) => c.name);
    return providerReply([{ segment: 0, id: null, clarify: true, question: '您想看哪一类收益？', reason: '收益口径不明' }])(route, body);
  };
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'auto', topK: 5 },
    { embed: embedByScore({}), judgeCall, modelRoute: fakeRoute });
  assert.equal(result.stages.model, 'ok');
  assert.equal(result.stats.judged, 1);
  assert.equal(result.stats.model.judged, 1);
  assert.deepEqual(result.stats.model.submitted.map((r) => r.name), submittedToJudge,
    'the reported shortlist must be exactly what the judge saw');
  assert.ok(result.stats.model.submitted.every((r) => typeof r.score === 'number'));
  assert.equal(result.segments[0].judgment.question, '您想看哪一类收益？');
  assert.equal(result.segments[0].clarification, '您想看哪一类收益？',
    'the judge own question outranks every template');
});

test('runDraftIntentTrial: a garbage verdict keeps the submitted list and records the failure', { skip: !hasRealGraph }, async () => {
  const judgeCall = async () => ({ choices: [{ message: { content: 'not json' } }] });
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'auto', topK: 5 },
    { embed: embedByScore({}), judgeCall, modelRoute: fakeRoute });
  assert.match(result.stages.model, /^degraded:/);
  assert.equal(result.stats.judged, 0);
  assert.ok(result.stats.model, 'stats.model must survive the failure');
  assert.ok(Array.isArray(result.stats.model.submitted) && result.stats.model.submitted.length > 0,
    'what was sent is still worth showing when the verdict failed');
  assert.equal(result.stats.model.judged, undefined);
  assert.ok(result.stats.model.degraded, 'the failure reason is recorded');
  assert.equal(result.segments[0].judgment, null);
});

test('runDraftIntentTrial: no judge route leaves stats.model null instead of an empty object', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'auto', topK: 5 },
    { embed: embedByScore({}), modelRoute: () => null });
  assert.equal(result.stages.model, 'unavailable');
  assert.equal(result.stats.model, null);
  assert.equal(result.stages.graph, 'ok');
});

// ---------------------------------------------------------------------------
// 6. end-to-end: the graph stage in the pipeline
// ---------------------------------------------------------------------------

test('runDraftIntentTrial: rules-only still runs graph reasoning and skips the model', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'rules', topK: 5 }, {});
  assert.deepEqual(result.stages, { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'skipped' });
  assert.equal(result.stats.model, null);
  assert.equal(result.stats.semantic, null);
  assert.ok(result.stats.graph);
  assert.ok(result.stageTimings.graph >= 0);
});

test('runDraftIntentTrial: the shortlist carries confusable neighbours and the verdict cites the rule', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'rules', topK: 5 }, {});
  const segment = result.segments[0];
  const annotated = segment.candidates.filter((c) => Array.isArray(c.confusable));
  assert.ok(annotated.length > 0, 'expected annotated candidates on this query');
  assert.equal(result.stats.graph.annotatedCandidates, annotated.length);

  const top = segment.candidates[0];
  assert.equal(top.name, '月收益');
  assert.ok(top.confusable.some((r) => r.name === '收益分析' && r.note),
    `月收益 must be linked to 收益分析 with its annotated rule, got ${JSON.stringify(top.confusable)}`);

  assert.equal(segment.status, 'clarify');
  assert.ok(segment.graphBasis.length > 0, 'graphBasis must expose the annotation behind the clarification');
  assert.ok(segment.graphBasis[0].note.includes('笼统问收益'), segment.graphBasis[0].note);
  // The clarification is the graph author's own rule, not a generic template.
  assert.ok(segment.clarification.startsWith('笼统问收益→收益分析'), segment.clarification);
});

test('runDraftIntentTrial: the user-reported query annotates candidates and cites the graph', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '查有哪些理财产品', { strategy: 'rules', topK: 5 }, {});
  assert.equal(result.stages.graph, 'ok');
  const segment = result.segments[0];
  assert.ok(segment.candidates.length > 0);
  assert.ok(result.stats.graph.annotatedCandidates >= 1,
    '理财产品 has annotated confusable neighbours in the live graph');
  assert.ok(segment.graphBasis.length > 0);
  assert.ok(segment.graphBasis.every((row) => row.name && row.note));
  assert.equal(segment.status, 'clarify');
  // graphBasis is the machine-readable form of what the clarification says.
  const clarification = segment.clarification;
  assert.ok(clarification.includes(segment.graphBasis[0].note.slice(0, 20)),
    'the clarification should quote the annotated rule it is based on');
});

test('runDraftIntentTrial: graphBasis states a shared annotation once, naming both intents', { skip: !hasRealGraph }, async () => {
  // A confusable_with note is written for the pair, and both endpoints inherit
  // the identical string. Emitting one entry per neighbour used to render the
  // same 140-char rule twice for 理财产品, which reads as two separate rules.
  const result = await runDraftIntentTrial(realDoc, '查有哪些理财产品', { strategy: 'rules', topK: 5 }, {});
  const segment = result.segments[0];
  const top = segment.candidates[0];
  assert.equal(top.name, '理财产品');

  const notes = top.confusable.filter((r) => r.note).map((r) => r.note);
  const distinct = new Set(notes);
  assert.ok(notes.length > 1, 'this candidate has several annotated neighbours');
  assert.equal(distinct.size, 1, 'all annotated neighbours share one pair-level note');

  // One rule, and it names every intent that rule separates.
  assert.equal(segment.graphBasis.length, 1,
    `a single shared annotation must yield a single basis row, got ${JSON.stringify(segment.graphBasis)}`);
  const [basis] = segment.graphBasis;
  assert.equal(basis.note, notes[0], 'the rule text is preserved verbatim');
  for (const row of top.confusable.filter((r) => r.note)) {
    assert.ok(basis.name.includes(row.name),
      `the basis row must name ${row.name}, got ${basis.name}`);
  }
});

test('graphBasisOf: distinct annotations stay distinct', () => {
  // Grouping by note must not over-collapse: two genuinely different rules on
  // one candidate are two facts and must both be reported.
  const basis = engine.graphBasisOf({
    confusable: [
      { id: 'a', name: '甲意图', note: '规则一' },
      { id: 'b', name: '乙意图', note: '规则二' },
      { id: 'c', name: '丙意图', note: '规则一' },
    ],
  });
  assert.equal(basis.length, 2);
  const first = basis.find((r) => r.note === '规则一');
  assert.equal(first.name, '甲意图、丙意图', 'the shared rule names both endpoints');
  assert.deepEqual(basis.find((r) => r.note === '规则二'), { name: '乙意图', note: '规则二' });
});

test('graphBasisOf: an unannotated neighbour produces no basis row', () => {
  assert.deepEqual(engine.graphBasisOf({ confusable: [{ id: 'a', name: '甲意图', note: '' }] }), []);
  assert.deepEqual(engine.graphBasisOf({ confusable: [] }), []);
  assert.deepEqual(engine.graphBasisOf({}), []);
});

test('runDraftIntentTrial: neighbours are capped and annotated rules are kept first', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'rules', topK: 5 }, {});
  for (const candidate of result.segments[0].candidates) {
    if (!candidate.confusable) continue;
    assert.ok(candidate.confusable.length <= 3, 'GRAPH_NEIGHBOR_MAX');
    assert.ok(candidate.confusable.every((r) => r.id && r.name), 'every row is resolved to a name');
    const firstNoteAt = candidate.confusable.findIndex((r) => r.note);
    if (firstNoteAt > 0) {
      assert.fail(`annotated rows must come first, got ${JSON.stringify(candidate.confusable)}`);
    }
    assert.ok(candidate.evidence.some((e) => e.startsWith('图谱易混淆：')),
      'the graph contribution is visible in the candidate evidence');
  }
});

test('runDraftIntentTrial: a poisoned edge degrades the graph stage without killing the verdict', () => {
  const poisoned = { id: 'bad', source: 'a', target: 'b', properties: {} };
  Object.defineProperty(poisoned, 'type', { get() { throw new Error('边数据损坏'); } });
  const doc = {
    nodes: [
      intent('a', '月收益', { utterance_view: ['我想看看月收益', '查月收益'] }),
      intent('b', '收益分析', { utterance_view: ['收益分析'] }),
    ],
    edges: [poisoned],
  };
  return runDraftIntentTrial(doc, '我想看看月收益', { strategy: 'rules', topK: 5 }, {}).then((result) => {
    assert.equal(result.stages.local, 'ok');
    assert.match(result.stages.graph, /^degraded: 边数据损坏/);
    assert.equal(result.stats.graph, null, 'a stage that threw must not report numbers');
    assert.ok(result.segments[0].candidates.length > 0, 'the literal verdict still stands');
    assert.deepEqual(result.segments[0].graphBasis, []);
  });
});

test('runDraftIntentTrial: a matched verdict reports an empty graphBasis', () => {
  const doc = {
    nodes: [
      intent('a', '查询余额', {
        intent_type: 'QUERY', tb_object_name: '账户余额',
        utterance_view: ['查一下我的账户余额', '查询余额'],
      }),
      intent('b', '账户明细', { intent_type: 'QUERY', tb_object_name: '账户明细', utterance_view: ['查询账户明细'] }),
    ],
    edges: [],
  };
  return runDraftIntentTrial(doc, '帮我查一下我的账户余额', { strategy: 'rules', topK: 5 }, {}).then((result) => {
    const segment = result.segments[0];
    assert.equal(segment.status, 'matched');
    assert.equal(segment.selectedId, 'a');
    assert.deepEqual(segment.graphBasis, []);
    assert.equal(result.stages.graph, 'ok');
    assert.equal(result.stats.graph.confusableUsable, 0);
  });
});

test('runDraftIntentTrial: a no_match verdict still reports the graph stage and an empty basis', () => {
  const doc = {
    nodes: [intent('a', '查询余额', { intent_type: 'QUERY', utterance_view: ['查询余额'] })],
    edges: [confusable('a', 'ghost', '悬空规则')],
  };
  return runDraftIntentTrial(doc, '今天天气怎么样啊', { strategy: 'rules', topK: 5 }, {}).then((result) => {
    assert.equal(result.segments[0].status, 'no_match');
    assert.deepEqual(result.segments[0].graphBasis, []);
    assert.equal(result.stages.graph, 'ok');
    assert.equal(result.stats.graph.confusableDangling, 1);
  });
});

// ---------------------------------------------------------------------------
// 7. stage ordering contract
// ---------------------------------------------------------------------------

test('runDraftIntentTrial: stages and timings cover exactly the four reported paths', { skip: !hasRealGraph }, async () => {
  const result = await runDraftIntentTrial(realDoc, '我想看看月收益', { strategy: 'hybrid', model: 'off', topK: 5 },
    { embed: embedByScore({}) });
  assert.deepEqual(Object.keys(result.stages).sort(), ['graph', 'local', 'model', 'semantic']);
  assert.deepEqual(Object.keys(result.stageTimings).sort(), ['graph', 'local', 'model', 'semantic']);
  assert.deepEqual(Object.keys(result.stats).sort(),
    ['graph', 'judged', 'local', 'localHits', 'model', 'scoredCandidates', 'semantic', 'semanticPool', 'shortlisted']);
  // The flat counters the Go side already reads must stay consistent with the
  // nested detail, otherwise the two views drift apart.
  assert.equal(result.stats.localHits <= result.stats.scoredCandidates, true);
  assert.equal(result.stats.shortlisted, result.segments.reduce((n, s) => n + s.candidates.length, 0));
});
