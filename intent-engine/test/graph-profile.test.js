'use strict';
/**
 * Graph-profile guard tests (#119-A).
 *
 * Contract: a caller that sends NO profile gets the pre-profile engine
 * byte-for-byte; a caller that sends an entity profile gets entity nodes
 * recalled and scored with the intent vocabulary heuristics disabled.
 *
 * Run: node --test test/  (from intent-engine/)
 */
const test = require('node:test');
const assert = require('node:assert/strict');

const engine = require('../lib/intent-draft-trial.js');
const { resolveGraphProfile, INTENT_PROFILE } = require('../lib/graph-profile.js');

const {
  runDraftIntentTrial, decide, localRecall, splitQuery, inferAction, analyzeTransfer,
} = engine;

// ---------------------------------------------------------------- defaults
test('profile: absent input resolves to the frozen INTENT defaults', () => {
  const p = resolveGraphProfile(undefined);
  assert.equal(p.bridge, 'v41');
  assert.deepEqual(p.nodeTypes, ['INTENT']);
  assert.equal(p.textField, 'name');
  assert.deepEqual(p.utteranceFields, ['utterance_view', 'scope_in']);
  assert.deepEqual(p.semanticFields, ['tb_object_name', 'object_view', 'utterance_view']);
  assert.equal(p.intentTypeField, 'intent_type');
  assert.equal(p.objectField, 'tb_object_name');
  assert.equal(p.transferHeuristics, true);
  assert.equal(p.bareTopicMaxLen, 6);
});

test('profile: defaults equal INTENT_PROFILE and are frozen', () => {
  const p = resolveGraphProfile({});
  assert.deepEqual({ ...p }, { ...INTENT_PROFILE });
  assert.equal(Object.isFrozen(p), true);
});

test('profile: entity profile disables intent-only knobs', () => {
  const p = resolveGraphProfile({
    bridge: 'raw',
    nodeTypes: null,
    textField: 'title',
    utteranceFields: ['title'],
    semanticFields: ['title', 'job_title', 'skills'],
    intentTypeField: null,
    objectField: null,
    transferHeuristics: false,
    bareTopicMaxLen: 8,
    profileNotes: 'entity graph',
  });
  assert.equal(p.bridge, 'raw');
  assert.equal(p.nodeTypes, null);
  assert.equal(p.textField, 'title');
  assert.equal(p.intentTypeField, null);
  assert.equal(p.objectField, null);
  assert.equal(p.transferHeuristics, false);
  assert.equal(p.bareTopicMaxLen, 8);
  assert.equal(p.profileNotes, 'entity graph');
});

test('profile: malformed input falls back to defaults instead of throwing', () => {
  assert.deepEqual({ ...resolveGraphProfile('junk') }, { ...INTENT_PROFILE });
  assert.deepEqual({ ...resolveGraphProfile(42) }, { ...INTENT_PROFILE });
  assert.deepEqual({ ...resolveGraphProfile({ actionWords: { DO: '(' } }) }, { ...INTENT_PROFILE }, 'invalid regex ignored');
  const p = resolveGraphProfile({ nodeTypes: [], utteranceFields: [], distractors: [] });
  assert.equal(p.nodeTypes, null, 'empty nodeTypes array means all types');
  assert.deepEqual(p.utteranceFields, ['utterance_view', 'scope_in'], 'empty list keeps defaults');
});

// ------------------------------------------------- inferAction / transfer
test('profile: inferAction honours a custom action-word table', () => {
  const custom = { QUERY: /盘.*库存/ };
  assert.equal(inferAction('盘一下库存', custom), 'QUERY');
  assert.equal(inferAction('查余额', custom), '', 'default table not mixed in');
  assert.equal(inferAction('查余额'), 'QUERY', 'no profile = default table');
});

test('profile: transfer heuristics can be disabled', () => {
  assert.equal(analyzeTransfer('转账500元给张三', false), null);
  const on = analyzeTransfer('转账500元给张三');
  assert.ok(on && on.payeeCount >= 1);
});

// -------------------------------------------------- candidate selection
const entityGraph = {
  nodes: [
    { id: 'd1', type: 'DOMAIN', properties: { title: '研发部', dept_head: '王五' } },
    { id: 'd2', type: 'DOMAIN', properties: { title: '市场部' } },
    { id: 'p1', type: 'LEAF', properties: { title: '张三', job_title: '工程师', skills: ['后端'], bio: '研发部工程师' } },
    { id: 'p2', type: 'LEAF', properties: { title: '李四', job_title: '产品经理', skills: ['设计'], bio: '市场部产品经理' } },
  ],
  edges: [
    { id: 'e1', type: 'has_child', source: 'd1', target: 'p1', properties: {} },
    { id: 'e2', type: 'has_child', source: 'd2', target: 'p2', properties: {} },
  ],
};

const ENTITY_PROFILE = {
  bridge: 'raw', nodeTypes: null, textField: 'title', utteranceFields: ['title'],
  semanticFields: ['title', 'job_title', 'skills'], intentTypeField: null,
  objectField: null, transferHeuristics: false, substrMatch: true,
};

test('profile: default path ignores non-INTENT nodes (pre-profile behaviour)', async () => {
  const result = await runDraftIntentTrial(entityGraph, '张三属于哪个部门', { strategy: 'rules' }, {});
  assert.equal(result.intentCount, 0, 'no INTENT nodes → nothing scored');
  assert.equal(result.status, 'no_match');
  assert.equal(result.stats.scoredCandidates, 0);
});

test('profile: entity profile recalls entity nodes and answers', async () => {
  const result = await runDraftIntentTrial(entityGraph, '张三属于哪个部门',
    { strategy: 'rules', model: 'off' }, { graphProfile: ENTITY_PROFILE });
  assert.equal(result.intentCount, 4, 'all nodes are candidates');
  assert.equal(result.stats.scoredCandidates, 4);
  assert.ok(result.stats.scoredCandidates > 0);
  const seg = result.segments[0];
  assert.ok(seg.candidates.length >= 1, 'candidates recalled');
  assert.equal(seg.candidates[0].name, '张三', 'the person is top1');
  assert.equal(seg.status, 'matched', 'exact title hit passes the match line');
  assert.equal(seg.selectedId, 'p1');
});

test('profile: entity recall never fires action/evidence noise', async () => {
  const result = await runDraftIntentTrial(entityGraph, '帮我办理张三的入职',
    { strategy: 'rules', model: 'off' }, { graphProfile: ENTITY_PROFILE });
  const seg = result.segments[0];
  for (const c of seg.candidates) {
    assert.notEqual(c.actionMismatch, true, 'intentTypeField null → no action mismatch');
    assert.ok(!c.evidence.some((e) => e.includes('转账')), 'no transfer evidence');
  }
});

// ------------------------------------------------------- decide contract
test('profile: bareTopic length honours bareTopicMaxLen', () => {
  const policy = { clarifyThreshold: 40, matchThreshold: 55, ambiguityMargin: 9 };
  const mk = (name, score) => ({ id: 'x', name, score, localScore: score, semanticText: name, evidence: [], actionMismatch: false, negative: false, qualifierGap: false, confusable: [] });
  // 8-char normalized query: default profile (6) → not bare → falls through;
  // entity profile (8) → bare → clarify.
  const seg = '研发部的组织架构'; // normalized length 8
  const withDefault = decide(seg, [mk('组织架构查询', 45)], policy, null, null);
  const withEntity = decide(seg, [mk('研发部', 45)], policy, null, null, resolveGraphProfile({ bareTopicMaxLen: 8, intentTypeField: null, transferHeuristics: false }));
  assert.equal(withDefault.status, 'clarify', 'falls into the qualifier/other clarify branch either way');
  assert.ok(withEntity.clarification.includes('研发部'));
});

test('profile: raw bridge bypasses v41 mapping in server contract', () => {
  // server.js chooses the bridge by profile.bridge; assert the resolver's
  // part of that contract: only the exact string 'raw' enables it.
  assert.equal(resolveGraphProfile({ bridge: 'raw' }).bridge, 'raw');
  assert.equal(resolveGraphProfile({ bridge: 'RAW' }).bridge, 'v41', 'case-sensitive on purpose');
  assert.equal(resolveGraphProfile({}).bridge, 'v41');
});

// ------------------------------------------- end-to-end default equality
test('profile: default trial result shape equals the pre-profile contract', async () => {
  const intentGraph = {
    nodes: [
      { id: 'i1', type: 'INTENT', properties: { name: '转账', intent_type: 'DO', utterance_view: ['我要转账', '转账给朋友'], tb_object_name: '转账汇款' } },
      { id: 'i2', type: 'INTENT', properties: { name: '转账记录查询', intent_type: 'QUERY', utterance_view: ['查转账记录'], scope_out: ['转账额度'] } },
    ],
    edges: [],
  };
  const result = await runDraftIntentTrial(intentGraph, '我要转账给张三500元', { strategy: 'rules' }, {});
  assert.equal(result.intentCount, 2);
  assert.equal(result.status, 'matched');
  assert.equal(result.segments[0].selectedId, 'i1', 'transfer heuristics still fire by default');
  assert.ok(result.segments[0].candidates[0].evidence.some((e) => e.includes('转账执行')), 'transfer evidence present');
});
