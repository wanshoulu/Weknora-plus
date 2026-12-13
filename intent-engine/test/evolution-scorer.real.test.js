'use strict';
/**
 * Gated REAL-channel tests for the scorer's semantic path (#211, discipline 3).
 *
 * The offline suite (evolution-scorer.test.js) injects `embed`/`runTrial` stubs, so the
 * REAL local-bge channel is never exercised in CI -- a stub returns 8-dim filler and can
 * hide a broken embedder, a wrong model, or a token that no longer authenticates. This
 * file closes that gap the same way graph-reasoning.test.js gates on hasRealGraph: probe
 * the real embedder ONCE at load, and only run these tests when it actually answers. On a
 * machine with no LOCAL_EMBED_TOKEN (CI, a laptop, this repo's default `node --test` run)
 * the probe fails and every test here SKIPS, so the offline baseline is untouched.
 *
 * SECURITY: LOCAL_EMBED_TOKEN is read from process.env and passed to a child probe via
 * env only. It is NEVER printed, asserted on, written to a fixture, or committed. The
 * probe reports booleans and the vector dimension, nothing else.
 *
 * Measured on the run host 2026-12-13 (probe211): container token present -> 512-dim
 * vectors, 2 inputs -> 2 vectors; no token -> HTTP 401. Those numbers are what the
 * assertions below pin when the gate opens.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('path');
const { execFileSync } = require('child_process');

const EMBED_PATH = path.join(__dirname, '..', 'lib', 'local-embed.js');
const { localEmbedTexts } = require(EMBED_PATH);
const S = require('../tools/evolution-scorer.js');
const ED = require('../tools/eval-dataset.js');

/**
 * Probe the real embedder synchronously (test gates need a sync condition). A child keeps
 * the token out of this process's argv and lets us treat "service unreachable" and "no
 * token" identically: both -> {ok:false} -> skip. Anything else would be a guess.
 */
function probeEmbedderSync() {
  if (!process.env.LOCAL_EMBED_TOKEN) return { ok: false, why: 'no LOCAL_EMBED_TOKEN in env' };
  const script = [
    `const { localEmbedTexts } = require(${JSON.stringify(EMBED_PATH)});`,
    `localEmbedTexts(['余额查询']).then((v) => {`,
    `  const ok = Array.isArray(v) && v.length === 1 && Array.isArray(v[0]) && v[0].length > 0;`,
    `  process.stdout.write(JSON.stringify({ ok, dim: ok ? v[0].length : 0 }));`,
    `}).catch((e) => process.stdout.write(JSON.stringify({ ok: false, why: String(e.message || e).slice(0, 60) })));`,
  ].join('\n');
  try {
    const out = execFileSync('node', ['-e', script], {
      encoding: 'utf8', timeout: 40000, env: process.env, stdio: ['ignore', 'pipe', 'pipe'],
    });
    return JSON.parse(out || '{"ok":false,"why":"empty probe output"}');
  } catch {
    return { ok: false, why: 'probe child threw or timed out' };
  }
}

const PROBE = probeEmbedderSync();
const hasRealEmbedder = PROBE.ok === true;
const skipReason = hasRealEmbedder ? false : `real local-bge channel unavailable (${PROBE.why || 'unknown'})`;

// ------------------------------------------------------------------ fixture world
// Same 3-leaf shape as evolution-scorer.test.js, so deriveEvalDataset yields a real, small,
// deterministic evalset the scorer can run against without a 163-case graph.
function mkGraph() {
  const leaves = [
    { id: '余额查询', title: '余额查询', intent: 'QUERY' },
    { id: '普通转账', title: '普通转账', intent: 'DO' },
    { id: '挂失补办', title: '挂失补办', intent: 'DO' },
  ];
  const nodes = [{ id: 'root', type: 'ROOT', properties: { title: '根', node_role: 'root' } }];
  const edges = [];
  for (const l of leaves) {
    nodes.push({
      id: l.id, type: 'LEAF',
      properties: {
        title: l.title, node_role: 'leaf', scope_in: [], scope_out: [],
        scenes: JSON.stringify([{
          retrieval_profile: { aliases: [l.title] },
          scene_type: l.intent,
          semantic_definition: { intentType: l.intent, description: l.title, userGoal: l.title },
        }]),
      },
    });
    edges.push({ from: 'root', to: l.id, type: 'has_child' });
  }
  return { nodes, edges };
}

const GRAPH = mkGraph();
const { dataset: DS } = ED.deriveEvalDataset(GRAPH, {});
// A semantic policy: needsEmbedding() is true for it, so the real embedder is on the path.
const SEMANTIC = { strategy: 'semantic', model: 'off', topK: 5, matchThreshold: 55, clarifyThreshold: 40, ambiguityMargin: 9 };

// ------------------------------------------------------------------ 1. the embedder itself
test('real local-bge returns one fixed-dimension vector per input, deterministically', { skip: skipReason }, async () => {
  const texts = ['余额查询', '转账汇款', '挂失补办'];
  const v = await localEmbedTexts(texts);
  assert.ok(Array.isArray(v), 'embedder returns an array');
  assert.equal(v.length, texts.length, 'one vector per input, no dropping or padding');
  const dim = v[0].length;
  assert.ok(dim > 0, 'vectors are non-empty');
  for (const vec of v) {
    assert.ok(Array.isArray(vec), 'each embedding is an array');
    assert.equal(vec.length, dim, 'all vectors share one dimension (one model, not a mix)');
    assert.ok(vec.every((x) => typeof x === 'number' && Number.isFinite(x)), 'finite numbers, no NaN');
  }
  // The dimension is the model's contract: bge-small-zh-v1.5 is 512-dim (probe211 measured
  // 512). Pinning it catches a silent model swap -- a stub could never reveal that.
  assert.equal(dim, PROBE.dim, 'dimension matches the value the gate probe measured');
  assert.equal(dim, 512, 'BAAI/bge-small-zh-v1.5 is 512-dimensional');

  // Determinism: the same input embeds to the same vector. The whole evolution loop relies
  // on reproducible measurement, and a non-deterministic embedder would void that.
  const again = await localEmbedTexts(texts);
  assert.deepEqual(again, v, 'the embedder is deterministic across calls');
});

// ------------------------------------------------------------------ 2. scorer on the real channel
test('the scorer semantic path on the REAL embedder yields admissible rows, not voided ballots', { skip: skipReason }, async () => {
  // No runTrial injected -> the scorer uses the real in-process lib/intent-draft-trial.js,
  // and embed -> the real local-bge. This is the only test that drives the full real chain.
  const sc = S.createScorer({ dataset: DS, graph: GRAPH, embed: localEmbedTexts });
  const res = await sc({ variant: { policy: SEMANTIC }, voteIndex: 0, mode: 'stable' });
  assert.ok(res && Array.isArray(res.rows), 'the scorer returned rows');
  assert.equal(res.rows.length, DS.cases.length, 'one row per case');
  // The point of using the real embedder: a semantic variant must NOT be voided for want of
  // vectors. If every ballot came back inadmissible the gate would be open but proving nothing.
  const admissible = res.rows.filter((r) => r.admissible !== false);
  assert.ok(admissible.length > 0, 'real semantic vectors produced at least one admissible ballot');
  // And it really took the semantic branch (not silently downgraded to rules).
  const usedSemantic = res.rows.some((r) => r && r.shape != null);
  assert.ok(usedSemantic, 'rows carry a shape, i.e. the engine actually scored them');
  // Free path stays free: model 'off' must not bill an adjudicator even on the real engine.
  const st = sc.stats();
  assert.equal(st.paidVotes, 0, 'a semantic-but-model-off variant spends zero paid calls');
});
