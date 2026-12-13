'use strict';
/**
 * Unit tests for evolution-proposers.js (#205 stage 2).
 *
 * The single most important guard in this file is the FIRST cluster of assertions:
 * parseActions is fed the REAL GRAPH_ACTIONS strings out of case-scoring.js, which are
 * mixed-case human labels ('graph:A1 补别名...', 'graph:relabel_intent_type（...）',
 * 'graph:scope_out ...'). The CAUSE table feeds row.actionSpace straight from those
 * strings, so if the proposer matched on a lowercase literal 'a1' it would fire on my
 * hand-written lowercase fixtures and NEVER on production data -- graph mode would
 * silently propose nothing. Reading the real strings before writing tests is what
 * caught that; this test pins it so it cannot regress.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const CS = require('../tools/case-scoring.js');
const P = require('../tools/evolution-proposers.js');

// A minimal LEAF graph whose aliases live in scenes[].retrieval_profile.aliases, the
// exact path v41-bridge reads (verified against lib/v41-bridge.js).
function leafGraph() {
  const nodes = [];
  for (let i = 0; i < 3; i++) {
    nodes.push({
      id: `n${i}`, type: 'LEAF', name: `叶子${i}`,
      props: { title: `叶子${i}`, scope_in: [], scope_out: [], scenes: [{ retrieval_profile: { aliases: [`叶子${i}`] }, semantic_definition: { intentType: 'QUERY' } }] },
    });
  }
  nodes.push({ id: 'r', type: 'ROOT', name: '根' });
  return { nodes, edges: nodes.filter((n) => n.type === 'LEAF').map((n) => ({ from: 'r', to: n.id, type: 'has_child' })) };
}

// ---------------------------------------------------------------- parseActions

test('parseActions decodes the REAL mixed-case GRAPH_ACTIONS labels (the silent-failure guard)', () => {
  // Feed the actual strings from the CAUSE table, not hand-lowercased stand-ins.
  const tnc = P.parseActions(CS.CAUSE.topic_not_covered.actions);
  assert.ok(tnc.graph.includes('a1'), `topic_not_covered must surface a1; got ${JSON.stringify(tnc.graph)}`);

  const ra = P.parseActions(CS.CAUSE.recall_absent.actions);
  assert.ok(ra.graph.includes('a1'), 'recall_absent must surface a1');
  assert.ok(ra.graph.includes('a3'), 'recall_absent must surface a3 (子句模式)');

  const nv = P.parseActions(CS.CAUSE.negative_violation.actions);
  assert.ok(nv.graph.includes('scope_out'), 'negative_violation must surface scope_out');
  assert.ok(nv.engine.includes('matchThreshold'), 'negative_violation must surface engine:matchThreshold');
});

test('parseActions canonicalizes relabel_intent_type -> relabel and keeps scope ops verbatim', () => {
  const ac = P.parseActions(CS.CAUSE.action_cap.actions);
  assert.ok(ac.graph.includes('relabel'), `relabel_intent_type must canonicalize to relabel; got ${JSON.stringify(ac.graph)}`);
  assert.ok(ac.engine.includes('matchThreshold'));
  assert.equal(P.canonGraphOp('A1'), 'a1');
  assert.equal(P.canonGraphOp('SCOPE_OUT'), 'scope_out');
  assert.equal(P.canonGraphOp('relabel_intent_type'), 'relabel');
});

test('parseActions ignores engine knobs that are not in the six-knob space', () => {
  const out = P.parseActions(['engine:nonexistentKnob', 'engine:topK', 'garbage', 'graph:a1']);
  assert.deepEqual(out.engine, ['topK']);
  assert.deepEqual(out.graph, ['a1']);
});

test('parseActions dedupes and tolerates empty/invalid input', () => {
  assert.deepEqual(P.parseActions([]), { graph: [], engine: [] });
  assert.deepEqual(P.parseActions(null), { graph: [], engine: [] });
  assert.deepEqual(P.parseActions(['graph:A1 x', 'graph:a1 y']), { graph: ['a1'], engine: [] });
});

// ---------------------------------------------------------------- knob domain

test('clampKnob enforces the six-knob legal domains', () => {
  assert.deepEqual(P.clampKnob('topK', 99), { ok: true, value: 10, clamped: true });
  assert.deepEqual(P.clampKnob('topK', 0), { ok: true, value: 1, clamped: true });
  assert.equal(P.clampKnob('matchThreshold', 50).value, 50);
  assert.equal(P.clampKnob('matchThreshold', 50).clamped, false);
  assert.equal(P.clampKnob('strategy', 'hybrid').value, 'hybrid');
  assert.equal(P.clampKnob('strategy', 'bogus').ok, false);
  assert.equal(P.clampKnob('topK', 'abc').ok, false);
  assert.equal(P.clampKnob('nonexistent', 5).ok, false);
  assert.equal(P.knobStep('strategy'), null, 'enum knobs have no numeric step');
  assert.ok(P.knobStep('topK') >= 1);
});

// ---------------------------------------------------------------- applyEngineProposal

test('applyEngineProposal refuses to move model to a paid value without authorization', () => {
  const refused = P.applyEngineProposal({ model: 'off' }, { knob: 'model', value: 'qwen-plus' }, {});
  assert.equal(refused.ok, false);
  assert.match(refused.reason, /付费/);
  const allowed = P.applyEngineProposal({ model: 'off' }, { knob: 'model', value: 'qwen-plus' }, { allowPaidModel: true });
  assert.equal(allowed.ok, true);
  assert.equal(allowed.policy.model, 'qwen-plus');
});

test('applyEngineProposal always permits the free direction (model -> off)', () => {
  const out = P.applyEngineProposal({ model: 'auto' }, { knob: 'model', value: 'off' }, {});
  assert.equal(out.ok, true);
  assert.equal(out.policy.model, 'off');
});

test('applyEngineProposal rejects an unknown knob and does not silently clamp an illegal value', () => {
  assert.equal(P.applyEngineProposal({}, { knob: 'nonexistent', value: 5 }, {}).ok, false);
  // topK=99 clamps to 10 (a legal in-domain value), which is fine and reported.
  const clamped = P.applyEngineProposal({ topK: 5 }, { knob: 'topK', value: 99 }, {});
  assert.equal(clamped.ok, true);
  assert.equal(clamped.policy.topK, 10);
  assert.equal(clamped.clamped, true);
});

test('applyEngineProposal preserves the other knobs and never mutates the base policy', () => {
  const base = { strategy: 'rules', topK: 5, matchThreshold: 50 };
  const frozen = JSON.stringify(base);
  const out = P.applyEngineProposal(base, { knob: 'matchThreshold', value: 42 }, {});
  assert.equal(out.policy.matchThreshold, 42);
  assert.equal(out.policy.topK, 5, 'untouched knobs survive');
  assert.equal(JSON.stringify(base), frozen, 'base policy not mutated');
});

// ---------------------------------------------------------------- applyGraphProposal

test('applyGraphProposal a1 writes aliases into every scene and preserves the scenes form', () => {
  const g = leafGraph();
  const out = P.applyGraphProposal(g, { type: 'a1', target: 'n0', addAliases: ['新说法A', '新说法B'] });
  assert.equal(out.ok, true);
  assert.equal(out.changed, true);
  const n0 = out.graph.nodes.find((n) => n.id === 'n0');
  const scenes = typeof n0.props.scenes === 'string' ? JSON.parse(n0.props.scenes) : n0.props.scenes;
  assert.deepEqual(scenes[0].retrieval_profile.aliases, ['叶子0', '新说法A', '新说法B']);
});

test('applyGraphProposal preserves a STRING scenes round-trip (storage form)', () => {
  const g = leafGraph();
  g.nodes[0].props.scenes = JSON.stringify(g.nodes[0].props.scenes); // simulate the stored string form
  const out = P.applyGraphProposal(g, { type: 'a1', target: 'n0', addAliases: ['X'] });
  assert.equal(out.ok, true);
  assert.equal(typeof out.graph.nodes[0].props.scenes, 'string', 'string in -> string out');
  const scenes = JSON.parse(out.graph.nodes[0].props.scenes);
  assert.ok(scenes[0].retrieval_profile.aliases.includes('X'));
});

test('applyGraphProposal scope_out writes the exclusion boundary; scope_in writes qualifiers', () => {
  const so = P.applyGraphProposal(leafGraph(), { type: 'scope_out', target: 'n1', addExclusions: ['排除词'] });
  assert.equal(so.ok, true);
  assert.ok(so.graph.nodes.find((n) => n.id === 'n1').props.scope_out.includes('排除词'));
  const si = P.applyGraphProposal(leafGraph(), { type: 'scope_in', target: 'n1', addQualifiers: ['限定词'] });
  assert.equal(si.ok, true);
  assert.ok(si.graph.nodes.find((n) => n.id === 'n1').props.scope_in.includes('限定词'));
});

test('applyGraphProposal never mutates the input graph (production object stays untouched)', () => {
  const g = leafGraph();
  const before = JSON.stringify(g);
  P.applyGraphProposal(g, { type: 'a1', target: 'n0', addAliases: ['X'] });
  P.applyGraphProposal(g, { type: 'scope_out', target: 'n2', addExclusions: ['Y'] });
  assert.equal(JSON.stringify(g), before, 'input graph must be pristine');
});

test('applyGraphProposal refuses non-LEAF targets, unknown ops, empty material, and sceneless leaves', () => {
  assert.equal(P.applyGraphProposal(leafGraph(), { type: 'a1', target: 'r', addAliases: ['X'] }).ok, false); // ROOT
  assert.equal(P.applyGraphProposal(leafGraph(), { type: 'a2', target: 'n0', addAliases: ['X'] }).ok, false); // not in a1/scope space
  assert.equal(P.applyGraphProposal(leafGraph(), { type: 'a1', target: 'n0', addAliases: [] }).ok, false); // no material
  assert.equal(P.applyGraphProposal(leafGraph(), { type: 'a1', target: '', addAliases: ['X'] }).ok, false); // no target
  const sceneless = leafGraph(); sceneless.nodes[0].props.scenes = [];
  assert.equal(P.applyGraphProposal(sceneless, { type: 'a1', target: 'n0', addAliases: ['X'] }).ok, false);
});

test('applyGraphProposal reports changed:false when the alias already exists (dedupe signal)', () => {
  const g = leafGraph();
  const first = P.applyGraphProposal(g, { type: 'a1', target: 'n0', addAliases: ['dup'] });
  assert.equal(first.changed, true);
  const second = P.applyGraphProposal(first.graph, { type: 'a1', target: 'n0', addAliases: ['dup'] });
  assert.equal(second.changed, false, 're-adding the same alias is a no-op the loop dedupes');
});

// ---------------------------------------------------------------- expectedGain discipline

test('validateExpectedGain enforces real-train-only, count-matches, and no-default claims', () => {
  const train = new Set(['c0', 'c1', 'c2']);
  assert.equal(P.validateExpectedGain({ expectedGainCases: ['c0'], expectedGain: 1 }, train), null);
  assert.equal(P.validateExpectedGain({ expectedGainCases: [], expectedGain: 0 }, train), null); // no claim is legal
  assert.equal(P.validateExpectedGain({ expectedGainCases: [] }, train), null);                 // count derived
  assert.match(P.validateExpectedGain({}, train), /缺少 expectedGainCases/);
  assert.match(P.validateExpectedGain({ expectedGainCases: 'nope' }, train), /必须是 caseId 数组/);
  assert.match(P.validateExpectedGain({ expectedGainCases: ['heldoutX'] }, train), /训练集外/);
  assert.match(P.validateExpectedGain({ expectedGainCases: ['c0'], expectedGain: 3 }, train), /数量必须一致/);
});

// ---------------------------------------------------------------- clustering + quota

test('clusterByCause groups train failures by cause, biggest first, stable tie order', () => {
  const rows = [
    { caseId: 'a', strict: false, causeCode: 'topic_not_covered' },
    { caseId: 'b', strict: false, causeCode: 'topic_not_covered' },
    { caseId: 'c', strict: false, causeCode: 'action_cap' },
    { caseId: 'd', strict: true }, // passing rows are not clustered
    { caseId: 'e', strict: false }, // no causeCode -> unattributed_failure
  ];
  const clusters = P.clusterByCause(rows);
  assert.equal(clusters[0].causeCode, 'topic_not_covered');
  assert.equal(clusters[0].caseCount, 2);
  assert.ok(clusters.some((c) => c.causeCode === 'action_cap'));
  assert.ok(clusters.some((c) => c.causeCode === 'unattributed_failure'));
  assert.ok(!clusters.some((c) => c.caseIds.includes('d')), 'passing rows excluded');
});

test('orderClusters puts a measured-zero cluster first (minimum exploration quota)', () => {
  const clusters = [
    { causeCode: 'big_measured', caseCount: 10, rows: [] },
    { causeCode: 'small_unmeasured', caseCount: 1, rows: [] },
  ];
  const coverage = { big_measured: { measuredAttempts: 3 }, small_unmeasured: { measuredAttempts: 0 } };
  const ordered = P.orderClusters(clusters, coverage, 'graph');
  assert.equal(ordered[0].causeCode, 'small_unmeasured', 'the never-measured cluster must jump the queue');
});

test('orderClusters pushes a cluster whose authorized ops are all dead to the back', () => {
  const rows = [{ actionSpace: ['graph:a1'] }];
  const clusters = [
    { causeCode: 'dead_cluster', caseCount: 5, rows },
    { causeCode: 'live_cluster', caseCount: 2, rows: [{ actionSpace: ['graph:a2'] }] },
  ];
  const coverage = { dead_cluster: { measuredAttempts: 2, deadOps: ['a1'] }, live_cluster: { measuredAttempts: 1 } };
  const ordered = P.orderClusters(clusters, coverage, 'graph');
  assert.equal(ordered[ordered.length - 1].causeCode, 'dead_cluster');
});

// ---------------------------------------------------------------- default proposers

test('defaultEngineProposer uses the directional prior: action_cap drives matchThreshold down to the clarify floor', () => {
  const rows = [];
  for (let i = 0; i < 5; i++) rows.push({ caseId: `c${i}`, strict: false, shape: 'single_intent', causeCode: 'action_cap', mode: 'both', actionSpace: CS.CAUSE.action_cap.actions });
  const out = P.defaultEngineProposer({ basePolicy: { strategy: 'rules', topK: 5, matchThreshold: 55, clarifyThreshold: 40 }, feedback: rows, seen: new Set(), coverage: {}, perGeneration: 4 });
  const mt = out.proposals.find((p) => p.knob === 'matchThreshold');
  assert.ok(mt, 'matchThreshold must be proposed for action_cap');
  assert.equal(mt.value, 40, 'down_to_clarify prior: matchThreshold floors at clarifyThreshold');
  assert.equal(mt.expectedGain, 5, 'the whole cluster is the honest gain claim');
  assert.deepEqual(mt.expectedGainCases, rows.map((r) => r.caseId));
});

test('defaultEngineProposer dedupes against seen armKeys and never re-proposes a paid model', () => {
  const rows = [{ caseId: 'c0', strict: false, causeCode: 'action_cap', actionSpace: CS.CAUSE.action_cap.actions }];
  const out1 = P.defaultEngineProposer({ basePolicy: { matchThreshold: 55, clarifyThreshold: 40 }, feedback: rows, seen: new Set(), coverage: {}, perGeneration: 4 });
  const seen = new Set(out1.proposals.map((p) => p.armKey));
  const out2 = P.defaultEngineProposer({ basePolicy: { matchThreshold: 55, clarifyThreshold: 40 }, feedback: rows, seen, coverage: {}, perGeneration: 4 });
  assert.equal(out2.proposals.length, 0, 'everything already measured -> nothing new');
  // model knob: only the free 'off' direction appears, never a paid value, absent authorization.
  const paidBase = [{ caseId: 'c0', strict: false, causeCode: 'model_rejected_candidates', actionSpace: CS.CAUSE.model_rejected_candidates.actions }];
  const outModel = P.defaultEngineProposer({ basePolicy: { model: 'auto' }, feedback: paidBase, seen: new Set(), coverage: {}, perGeneration: 8 });
  const modelProposals = outModel.proposals.filter((p) => p.knob === 'model');
  assert.ok(modelProposals.every((p) => p.value === 'off'), `only the free model->off move is proposable; got ${JSON.stringify(modelProposals)}`);
});

test('defaultGraphProposer batches all same-leaf a1 queries into ONE proposal (clears net>=2)', () => {
  const rows = [];
  // 5 topic_not_covered failures across 2 leaves: n0 x3, n1 x2
  for (let i = 0; i < 3; i++) rows.push({ caseId: `g${i}`, strict: false, shape: 'single_intent', causeCode: 'topic_not_covered', mode: 'graph', actionSpace: CS.CAUSE.topic_not_covered.actions, query: `查询${i}`, expected: ['n0'], engineCandidates: [] });
  for (let i = 3; i < 5; i++) rows.push({ caseId: `g${i}`, strict: false, shape: 'single_intent', causeCode: 'topic_not_covered', mode: 'graph', actionSpace: CS.CAUSE.topic_not_covered.actions, query: `查询${i}`, expected: ['n1'], engineCandidates: [] });
  const out = P.defaultGraphProposer({ graph: leafGraph(), feedback: rows, seen: new Set(), coverage: {}, perGeneration: 4 });
  const n0 = out.proposals.find((p) => p.target === 'n0');
  const n1 = out.proposals.find((p) => p.target === 'n1');
  assert.ok(n0 && n1, 'one batched proposal per leaf');
  assert.equal(n0.addAliases.length, 3);
  assert.equal(n0.expectedGain, 3);
  assert.equal(n1.addAliases.length, 2);
  // proposals sort biggest-claim first
  assert.equal(out.proposals[0].target, 'n0');
});

test('defaultGraphProposer turns a negative_violation into a scope_out on the leaf that wrongly matched', () => {
  const rows = [{ caseId: 'neg0', strict: false, shape: 'single_intent', causeCode: 'negative_violation', mode: 'both', actionSpace: CS.CAUSE.negative_violation.actions, query: '不该命中的问题', expected: [], engineCandidates: [{ id: 'n2' }] }];
  const out = P.defaultGraphProposer({ graph: leafGraph(), feedback: rows, seen: new Set(), coverage: {}, perGeneration: 4 });
  const so = out.proposals.find((p) => p.type === 'scope_out');
  assert.ok(so, 'negative_violation must propose scope_out');
  assert.equal(so.target, 'n2');
  assert.deepEqual(so.addExclusions, ['不该命中的问题']);
});

test('defaultGraphProposer honestly reports unproposable actions instead of fabricating wording', () => {
  // ambiguity_margin authorizes only graph:a2 (differentiation) -- needs invented language.
  const rows = [{ caseId: 'x0', strict: false, causeCode: 'ambiguity_margin', mode: 'both', actionSpace: CS.CAUSE.ambiguity_margin.actions, shape: 'single_intent', query: 'q', expected: ['n0'] }];
  const out = P.defaultGraphProposer({ graph: leafGraph(), feedback: rows, seen: new Set(), coverage: {}, perGeneration: 4 });
  assert.equal(out.proposals.length, 0, 'a2/a4/a6 are not deterministically proposable');
  assert.ok(out.unproposable.length > 0, 'the deficit is reported, not hidden');
  assert.match(out.unproposable[0].reason, /不编造|需注入/);
});

test('defaultProposer dispatches by stage and refuses unknown stages', () => {
  const eng = P.defaultProposer('engine_knobs', { basePolicy: { matchThreshold: 55 }, feedback: [{ caseId: 'c', strict: false, causeCode: 'action_cap', actionSpace: CS.CAUSE.action_cap.actions }], seen: new Set(), coverage: {}, perGeneration: 2 });
  assert.ok(Array.isArray(eng.proposals));
  const unknown = P.defaultProposer('bogus_stage', {});
  assert.equal(unknown.proposals.length, 0);
  assert.match(unknown.error, /未知阶段/);
});

test('policyKey is order-independent and separates distinct policies', () => {
  const a = P.policyKey({ strategy: 'rules', topK: 5 });
  const b = P.policyKey({ topK: 5, strategy: 'rules' });
  assert.equal(a, b, 'key must not depend on insertion order');
  assert.notEqual(a, P.policyKey({ strategy: 'rules', topK: 6 }));
});

test('hasLeaf recognizes a LEAF id and rejects a non-leaf', () => {
  const g = leafGraph();
  assert.equal(P.hasLeaf(g, 'n0'), true);
  assert.equal(P.hasLeaf(g, 'r'), false);
  assert.equal(P.hasLeaf(g, 'missing'), false);
});
