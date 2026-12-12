'use strict';
/**
 * Guards for tools/eval-dataset.js — the eval-set deriver.
 *
 * Offline on purpose. The real-graph fixture (/tmp/draft-now.json) is absent on
 * a clean checkout, and a test that silently skips reads as coverage while
 * guarding nothing (the lesson from the 36 skipped tie-break tests). Every
 * graph here is a synthetic V4.1 draft built in-file, so the suite runs anywhere
 * `node --test test/*.js` does.
 *
 * What these lock down is the deriver's CONTRACT, not a case count:
 *   - a leaf whose only surface is a bare topic expects `clarify`, never the
 *     `matched` it can never reach (the engine's bare-topic branch refuses it);
 *   - a MULTI case only exists if splitQuery itself segments the query and no
 *     segment is a bare topic — otherwise the expectation is unsatisfiable;
 *   - every dropped pair is COUNTED, so a thin set is explained by the data;
 *   - digest binds the dataset to the exact graph bytes; any edit invalidates it.
 *
 * Run:  node --test test/eval-dataset.test.js   (from intent-engine/)
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const {
  deriveEvalDataset, buildCases, buildScaffold, validateEvalDataset,
  digest, canonicalJson, uniqueStrings, DATASET_ID,
} = require('../tools/eval-dataset.js');
const { isBareTopicQuery, splitQuery, resolveGraphProfile } = require('../lib/intent-draft-trial.js');

// ---- synthetic V4.1 graph builder ---------------------------------------
function scenes(aliases, title) {
  return JSON.stringify([{
    retrieval_profile: { aliases },
    scene_type: 'QUERY',
    semantic_definition: { description: title, intentType: 'QUERY', userGoal: title },
  }]);
}
function leaf(id, title, aliases, scopeIn) {
  return {
    id, type: 'LEAF',
    properties: { title, description: title, node_role: 'leaf', scope_in: scopeIn, scenes: scenes(aliases, title) },
  };
}
function cat(id) { return { id, type: 'CATEGORY', properties: { title: id, node_role: 'category', scope_in: [] } }; }
function hasChild(parent, child) { return { id: `e-${parent}-${child}`, source: parent, target: child, type: 'has_child', properties: {} }; }

// 8 leaves across 4 categories, chosen so every derivation branch fires:
//   a1 余额查询        direct (QUERY); shares 账户查询 with b2,d1
//   a2 月度账单        BARE topic; contains 账单 so it is an *independent* segment
//   a3 账单明细查询    direct (明细)
//   b1 账户明细查询    direct; alias 养老金 shared with b2 (a BARE shared surface)
//   b2 个人养老金余额查询 direct; alias 养老金; scope 账户查询 shared with a1,d1
//   c1 嗖嗖攒          BARE; scope 理财 shared with c2 (理财 is BARE: inferAction early-returns '')
//   c2 轻松还          BARE
//   d1 账户挂失        BARE; scope 账户查询 shared with a1,b2
const SPEC = [
  ['a1', 'catA', '余额查询', ['查看余额'], ['账户余额', '账户查询']],
  ['a2', 'catA', '月度账单', [], ['账单管理']],
  ['a3', 'catA', '账单明细查询', [], []],
  ['b1', 'catB', '账户明细查询', ['养老金'], ['交易明细']],
  ['b2', 'catB', '个人养老金余额查询', ['养老金'], ['账户查询']],
  ['c1', 'catC', '嗖嗖攒', [], ['理财']],
  ['c2', 'catC', '轻松还', [], ['理财']],
  ['d1', 'catD', '账户挂失', [], ['账户管理', '账户查询']],
];
function mainGraph() {
  const nodes = []; const edges = []; const parents = new Set();
  for (const [id, parent, title, aliases, scopeIn] of SPEC) {
    nodes.push(leaf(id, title, aliases, scopeIn));
    edges.push(hasChild(parent, id));
    parents.add(parent);
  }
  for (const p of [...parents].sort()) nodes.push(cat(p));
  return { nodes, edges };
}
// 6 leaves sharing ONE non-bare surface (含查询 -> QUERY), so owners(6) > topK(5).
function overCapGraph() {
  const nodes = []; const edges = [];
  for (let i = 1; i <= 6; i += 1) {
    nodes.push(leaf(`o${i}`, `o${i}查询`, [], ['共同查询词']));
    edges.push(hasChild('catO', `o${i}`));
  }
  nodes.push(cat('catO'));
  return { nodes, edges };
}

const byId = (g, id) => g.nodes.find((n) => n.id === id);
const catOf = (ds, category) => ds.cases.filter((c) => c.category === category);
const sub = (ds, subcategory) => ds.cases.filter((c) => c.subcategory === subcategory);

// ---- 1. full single-intent coverage, split by the bare-topic line --------
test('SINGLE_INTENT covers every leaf exactly once, split direct vs bare_topic', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const singles = catOf(dataset, 'SINGLE_INTENT');
  assert.equal(singles.length, 8, 'one SINGLE case per leaf');
  const covered = singles.map((c) => c.intentId).sort();
  assert.deepEqual(covered, SPEC.map((s) => s[0]).sort(), 'every leaf is covered, none twice');
  // a1,a3,b1,b2 infer an action; a2,c1,c2,d1 are bare topics.
  assert.deepEqual(sub(dataset, 'direct').map((c) => c.intentId).sort(), ['a1', 'a3', 'b1', 'b2']);
  assert.deepEqual(sub(dataset, 'bare_topic').map((c) => c.intentId).sort(), ['a2', 'c1', 'c2', 'd1']);
});

// ---- 2. the core invariant: a bare topic expects clarify, not a match ----
test('a bare-topic leaf expects clarify — the match it can never reach is not asserted', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const prof = resolveGraphProfile(undefined);
  for (const c of catOf(dataset, 'SINGLE_INTENT')) {
    const bare = isBareTopicQuery(c.query, prof);
    if (bare) {
      assert.equal(c.expected.resolution, 'clarify', `${c.intentId} is a bare topic and must expect clarify`);
      assert.equal(c.expected.reason, 'bare_topic');
    } else {
      assert.equal(c.expected.resolution, 'intent', `${c.intentId} infers an action and must expect a match`);
      assert.equal(c.expected.intentId, c.intentId);
    }
  }
  // Guard the guard: the split must be non-trivial in BOTH directions.
  assert.ok(sub(dataset, 'bare_topic').length >= 1, 'test graph must contain a bare-topic leaf');
  assert.ok(sub(dataset, 'direct').length >= 1, 'test graph must contain a direct leaf');
});

// ---- 3. MULTI only survives splitQuery pre-flight ------------------------
test('MULTI_INTENT exists only where splitQuery segments it and no segment is bare', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const prof = resolveGraphProfile(undefined);
  const multi = catOf(dataset, 'MULTI_INTENT');
  assert.ok(multi.length >= 1, 'the a1×a3 and b1×b2 pairs must derive');
  for (const c of multi) {
    const split = splitQuery(c.query, prof);
    assert.equal(split.shape, 'multi_intent', `${c.query} must actually segment`);
    assert.equal(split.segments.length, 2);
    for (const seg of split.segments) {
      assert.equal(isBareTopicQuery(seg, prof), false, `segment "${seg}" must not be a bare topic`);
    }
    assert.equal(c.expected.steps.length, 2, 'a derived MULTI asserts a 2-step plan');
  }
  // a1×a3 (余额查询 + 账单明细查询) is the canonical satisfiable pair.
  assert.ok(multi.some((c) => c.caseId === 'multi:a1:a3'), 'a1×a3 must derive');
  assert.ok(multi.some((c) => c.caseId === 'multi:b1:b2'), 'b1×b2 must derive');
});

// ---- 4. pre-flight counts what it drops ----------------------------------
test('dropped MULTI pairs are counted, so a thin set is explained not silent', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const skip = dataset.preflightSkipped;
  // a1×a2 and a2×a3 segment (月度账单 contains 账单) but a2 is bare -> unsatisfiable.
  assert.equal(skip.multiBareSegment, 2, 'a1×a2 and a2×a3 drop on the bare segment');
  // c1×c2 (嗖嗖攒 + 轻松还) has no independent segment -> splitQuery says single.
  assert.equal(skip.multiNotSegmentable, 1, 'c1×c2 cannot be segmented at all');
  // Both categories with no in-graph source are accounted per leaf.
  assert.equal(skip.boundaryNoScopeOut, 8, 'no leaf carries scope_out');
  assert.equal(skip.switchNoTurnHistory, 8);
});

// ---- 5. shared surfaces -> ambiguity, split by bare/capacity -------------
test('a shared surface derives AMBIGUOUS, subcategorized by bare-topic and capacity', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const amb = catOf(dataset, 'AMBIGUOUS_INTENT');
  // 养老金 (b1,b2) and 理财 (c1,c2) are bare; 账户查询 (a1,b2,d1) infers QUERY.
  const bareSurfaces = sub(dataset, 'shared_surface_bare').map((c) => c.query).sort();
  assert.deepEqual(bareSurfaces, ['养老金', '理财']);
  const plain = sub(dataset, 'shared_surface');
  assert.equal(plain.length, 1);
  assert.equal(plain[0].query, '账户查询');
  assert.deepEqual(plain[0].expected.candidateIntentIds, ['a1', 'b2', 'd1']);
  for (const c of amb) {
    assert.equal(c.expected.resolution, 'clarify');
    assert.equal(c.expected.intent_shape, 'ambiguous_intent');
    assert.ok(c.expected.candidateIntentIds.length >= 2, 'ambiguity needs >=2 owners');
  }
});

// ---- 6. over-capacity relaxes coverage to a reachable floor --------------
test('a shared surface wider than topK cannot demand full coverage', () => {
  const { dataset } = deriveEvalDataset(overCapGraph(), { version: 'v1', topK: 5 });
  const over = sub(dataset, 'shared_surface_over');
  assert.equal(over.length, 1, '共同查询词 is declared by 6 leaves > topK 5');
  assert.equal(over[0].expected.candidateIntentIds.length, 6);
  // coverage 1 is unreachable under a 5-row shortlist; require it to name >=2.
  assert.equal(over[0].expected.minCoverage, 2);
  assert.equal(over[0].derivation.preflight.overCapacity, true);
});

// ---- 7. digest binds dataset to exact graph bytes ------------------------
test('digest is the sha256 of canonical(nodes+edges); any edit changes it', () => {
  const g = mainGraph();
  const { dataset } = deriveEvalDataset(g, { version: 'v1' });
  assert.equal(dataset.graph.digest, digest({ nodes: g.nodes, edges: g.edges }));
  // Re-derive is deterministic.
  const again = deriveEvalDataset(mainGraph(), { version: 'v1' }).dataset;
  assert.equal(again.digest, dataset.digest, 'same bytes -> same dataset digest');
  // One title edit invalidates the binding.
  const g2 = JSON.parse(JSON.stringify(g));
  byId(g2, 'a1').properties.title = '余额查询X';
  assert.notEqual(digest({ nodes: g2.nodes, edges: g2.edges }), dataset.graph.digest);
});

// ---- 8. validate rejects every corruption --------------------------------
test('validate flags stale digest, bogus ids, dropped coverage, duplicate ids', () => {
  const g = mainGraph();
  const { dataset } = deriveEvalDataset(g, { version: 'v1' });
  assert.equal(validateEvalDataset(dataset, g).valid, true, 'as-derived must validate');

  const g2 = JSON.parse(JSON.stringify(g));
  byId(g2, 'a1').properties.title = 'changed';
  assert.deepEqual(validateEvalDataset(dataset, g2).errors.map((e) => e.code), ['graph_digest_mismatch']);

  const bogus = JSON.parse(JSON.stringify(dataset));
  bogus.cases.find((c) => c.category === 'SINGLE_INTENT').intentId = '不存在的叶子';
  const bogusCodes = validateEvalDataset(bogus, g).errors.map((e) => e.code).sort();
  assert.ok(bogusCodes.includes('unknown_intent_id'), 'bogus intentId must be caught');

  const dropped = JSON.parse(JSON.stringify(dataset));
  const i = dropped.cases.findIndex((c) => c.category === 'SINGLE_INTENT');
  dropped.cases.splice(i, 1);
  assert.deepEqual(validateEvalDataset(dropped, g).errors.map((e) => e.code), ['single_intent_coverage_incomplete']);

  const dup = JSON.parse(JSON.stringify(dataset));
  dup.cases.push(JSON.parse(JSON.stringify(dup.cases[0])));
  assert.deepEqual(validateEvalDataset(dup, g).errors.map((e) => e.code), ['duplicate_case_id']);
});

// ---- 9. categories with no source are skipped with a reason --------------
test('INTENT_SWITCH and BOUNDARY are recorded skipped, not silently absent', () => {
  const { dataset } = deriveEvalDataset(mainGraph(), { version: 'v1' });
  const skipped = Object.fromEntries(dataset.skipped.map((s) => [s.category, s.reason]));
  assert.ok(skipped.INTENT_SWITCH, 'switch must be declared skipped');
  assert.ok(skipped.BOUNDARY, 'boundary must be declared skipped');
  assert.match(skipped.BOUNDARY, /scope_out/);
  // And no cases were emitted for them.
  assert.equal(catOf(dataset, 'BOUNDARY').length, 0);
  assert.equal(catOf(dataset, 'INTENT_SWITCH').length, 0);
  assert.equal(dataset.categories.includes('BOUNDARY'), false);
});

// ---- 10. isBareTopicQuery is the shared single source of truth -----------
test('the deriver and the engine agree on the bare-topic line via the shared predicate', () => {
  const prof = resolveGraphProfile(undefined);
  assert.equal(typeof isBareTopicQuery, 'function', 'engine must export the predicate the deriver pre-flights with');
  // Spot-check both sides of the line on the synthetic surfaces.
  assert.equal(isBareTopicQuery('月度账单', prof), true);
  assert.equal(isBareTopicQuery('嗖嗖攒', prof), true);
  assert.equal(isBareTopicQuery('理财', prof), true, '理财 early-returns no action');
  assert.equal(isBareTopicQuery('余额查询', prof), false, '余额 infers QUERY');
  assert.equal(isBareTopicQuery('账户明细查询', prof), false, '明细 infers QUERY');
});

// ---- 11. canonicalJson is key-order independent --------------------------
test('canonicalJson sorts keys, so digest does not depend on insertion order', () => {
  assert.equal(canonicalJson({ a: 1, b: 2 }), canonicalJson({ b: 2, a: 1 }));
  assert.equal(digest({ x: { a: 1, b: [1, 2] } }), digest({ x: { b: [1, 2], a: 1 } }));
  assert.deepEqual(uniqueStrings(['a', 'a', ' b ', '', null, 'b']), ['a', 'b']);
});

// ---- 12. scaffold reports the signals that gate derivation ---------------
test('scaffold surfaces bare-topic count, shared surfaces and skipped categories', () => {
  const s = buildScaffold(mainGraph(), { topK: 5 });
  assert.equal(s.leaves.total, 8);
  assert.equal(s.leaves.bareTopicTitles, 4, 'a2,c1,c2,d1');
  assert.equal(s.leaves.withScopeOut, 0);
  assert.ok(s.signals.sharedSurfaces >= 3, '养老金/理财/账户查询');
  assert.equal(s.derivation.skipped.length, 2);
  assert.equal(s.derivation.datasetId, DATASET_ID);
});
