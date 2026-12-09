'use strict';
// Strengthened guard tests for #119-A — kill the 6 surviving mutants.
const test = require('node:test');
const assert = require('node:assert/strict');
const engine = require('../lib/intent-draft-trial.js');
const { resolveGraphProfile } = require('../lib/graph-profile.js');
const { runDraftIntentTrial, localRecall } = engine;

// M2: the name field must come from profile.textField ('name' by default),
// not from any other property. Give the INTENT node a decoy 'title'.
test('guard: default name comes from name field, decoy title ignored', () => {
  const doc = { nodes: [{ id: 'i1', type: 'INTENT', properties: { name: '真实意图名', title: '诱饵标题' } }], edges: [] };
  const prof = resolveGraphProfile(undefined);
  const list = localRecall(doc, '真实意图名', null, prof);
  assert.equal(list[0].name, '真实意图名', 'name field wins; a title property must not');
});

// M4: scope_in participates in the default expression set.
test('guard: scope_in feeds the expression match by default', () => {
  const doc = { nodes: [{ id: 'i1', type: 'INTENT', properties: { name: '无关名', scope_in: ['转账额度调整'] } }], edges: [] };
  const prof = resolveGraphProfile(undefined);
  const list = localRecall(doc, '转账额度调整', null, prof);
  assert.equal(list[0].expressionExact, true, 'scope_in phrase matched exactly');
  assert.ok(list[0].score >= 56, 'exact expression evidence scored');
  // The in-resolver fallback (empty explicit list → defaults) must land on the
  // same fields: M4 mutates that fallback to drop scope_in.
  const empty = resolveGraphProfile({ utteranceFields: [] });
  const doc2 = { nodes: [{ id: 'i1', type: 'INTENT', properties: { name: '无关名', scope_in: ['转账额度调整'] } }], edges: [] };
  const list2 = localRecall(doc2, '转账额度调整', null, empty);
  assert.equal(list2[0].expressionExact, true, 'explicit empty utteranceFields falls back to defaults incl. scope_in');
});

// M5: resolver default nodeTypes must stay ['INTENT'] even when callers send
// junk fields around it.
test('guard: resolver default nodeTypes immune to unrelated caller fields', () => {
  const p = resolveGraphProfile({ bridge: 'v41', textField: 'name', profileNotes: 'x' });
  assert.deepEqual(p.nodeTypes, ['INTENT'], 'partial profile keeps INTENT nodeTypes');
  const p2 = resolveGraphProfile({ nodeTypes: 'junk-not-array' });
  assert.deepEqual(p2.nodeTypes, ['INTENT'], 'non-array nodeTypes ignored');
});

// M6: default (substrMatch unset) must NOT produce 名称命中 evidence for
// intent nodes even when the name appears verbatim in the query.
test('guard: default profile never earns 名称命中 evidence', async () => {
  const doc = { nodes: [{ id: 'i1', type: 'INTENT', properties: { name: '转账', intent_type: 'DO', utterance_view: ['我要转账'] } }], edges: [] };
  const result = await runDraftIntentTrial(doc, '转账', { strategy: 'rules', model: 'off' }, {});
  const all = result.segments[0].candidates.flatMap((c) => c.evidence || []);
  assert.ok(!all.some((e) => e.startsWith('名称命中：')), 'substrMatch off by default');
  // and the entity profile DOES earn it
  const prof = resolveGraphProfile({ bridge: 'raw', nodeTypes: null, textField: 'title', utteranceFields: ['title'], intentTypeField: null, objectField: null, transferHeuristics: false, substrMatch: true });
  const doc2 = { nodes: [{ id: 'p1', type: 'LEAF', properties: { title: '张三' } }], edges: [] };
  const list = localRecall(doc2, '张三属于哪个部门', null, prof);
  assert.ok(list[0].evidence.some((e) => e.startsWith('名称命中：')), 'substrMatch on → name hit evidence');
});

// M7: subjectConfirmed must not fire on default profiles (名称命中 absent →
// topicCovered falls back to the intent-era semantics).
test('guard: subjectConfirmed gate requires substrMatch profile', () => {
  const policy = { clarifyThreshold: 40, matchThreshold: 55, ambiguityMargin: 9 };
  // Candidate with 名称命中 evidence but decided under the DEFAULT profile:
  // subjectConfirmed must be false, so an uncovered long topic clarifies.
  const cand = { id: 'x', name: '张三', score: 56, localScore: 56, semanticText: '张三', evidence: ['名称命中：张三'], actionMismatch: false, negative: false, qualifierGap: true, confusable: [] };
  const d = engine.decide('张三属于哪个部门', [cand], policy, null, null);
  assert.equal(d.status, 'clarify', 'default profile ignores injected name-hit evidence');
  // Same candidate under an entity profile: subjectConfirmed fires → matched.
  const prof = resolveGraphProfile({ substrMatch: true, intentTypeField: null, transferHeuristics: false, objectField: null, utteranceFields: ['title'], textField: 'title' });
  const d2 = engine.decide('张三属于哪个部门', [cand], policy, null, null, prof);
  assert.equal(d2.status, 'matched', 'entity profile honours the name hit');
});

// M8: server.js raw-bridge switch. Read the source and assert the branch
// exists and is gated on profile.bridge === 'raw' (static guard, because the
// server opens a port).
test('guard: server.js raw bridge switch present and gated', () => {
  const src = require('fs').readFileSync(require('path').join(__dirname, '../server.js'), 'utf8');
  assert.ok(src.includes("profile.bridge === 'raw'"), 'raw branch keyed on profile.bridge');
  assert.ok(src.includes("? { nodes: graph.nodes, edges: graph.edges }"), 'raw passes nodes untouched');
  assert.ok(src.includes(': toIntentDocument(graph)'), 'default still bridges through v41');
  assert.ok(src.includes('resolveGraphProfile(body.graphProfile)'), 'profile read from body');
});
