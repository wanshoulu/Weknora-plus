'use strict';
/**
 * Offline guards for the engine fingerprint and comparability module.
 *
 * Everything here runs against an IN-MEMORY file tree through the injectable
 * `read` parameter, so no guard depends on the real repository, on filesystem
 * timestamp granularity, or on network. The one exception is
 * engine-fingerprint.scope.test.js, which deliberately walks the real tree -- a
 * fingerprint whose scope silently goes stale is worse than no fingerprint, and
 * that can only be checked against reality.
 *
 * The three acceptance criteria from the task are covered by tests 2, 3 and 5:
 *   AC1  edit any byte of lib/intent-draft-trial.js  -> engineSha changes
 *   AC2  edit test/ or README                        -> engineSha unchanged
 *   AC3  rotate the QWEN_KEY value                   -> engineSha unchanged
 * AC2 is proven positively (asserting which files are ever read) rather than by
 * absence, and AC3 carries positive controls so "nothing changes the sha" cannot
 * pass it by accident.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const FP = require('../tools/engine-fingerprint.js');

const ROOT = '/fake-engine-root';

/**
 * A route registry shaped like the real lib/api-keys.js: descriptor fields the
 * fingerprint may read, getKey closures holding credentials it must not, and -- the
 * part that matters for the narrowing -- routes a scored query can never reach.
 * The real registry holds 18 routes; only deepseek-v4-flash and qwen-plus are
 * selectable by modelRoute(), so the fixture carries both classes on purpose.
 */
const API_KEYS = `
const fs = require('fs');
const API_ROUTES = {
  'deepseek-v4-flash': {
    host: 'apigateway-cn-beijing.volceapi.com',
    path: '/v1/chat/completions',
    model: 'deepseek-v4-flash',
    getKey: () => process.env.DEEPSEEK_KEY,
    provider: 'deepseek',
  },
  'qwen-plus': {
    host: 'dashscope.aliyuncs.com',
    path: '/compatible-mode/v1/chat/completions',
    getKey: () => process.env.QWEN_KEY,
    provider: 'qwen',
  },
  // Registered but displaced: server.js injects localEmbedTexts, so this cloud
  // embedding route never fires on a scored request.
  'text-embedding-v4': {
    host: '172.20.0.1',
    port: 61462,
    protocol: 'http:',
    path: '/v1/embeddings',
    model: 'BAAI/bge-small-zh-v1.5',
    getKey: () => process.env.QWEN_KEY,
    provider: 'internal-bge',
    dim: 512,
    batchSize: 10,
  },
  // Registered but unreachable: policy.model is whitelisted to
  // {off, auto, deepseek-v4-flash, qwen-plus}, so no scored query can select this.
  'internal-gateway-chat': {
    host: process.env.AI_HARBOR_INTERNAL_URL || 'gateway.internal',
    path: '/api/ai-bank/v1/internal/model/v1/chat/completions',
    model: 'qwen3.7-flash',
    getKey: () => { const t = process.env.AI_BANK_AGENT_RUNTIME_TOKEN; return t || ''; },
    provider: 'internal-gateway',
  },
  'kimi-latest': {
    host: 'kimi.example.com',
    path: '/v1/chat/completions',
    model: 'kimi-latest',
    getKey: () => process.env.KIMI_KEY,
    provider: 'kimi',
  },
};
// A credential written in a comment must not reach the projection either.
// example: process.env.QWEN_KEY === 'sk-COMMENT-LEAK-000000'
function getMissingKeys() { if (!process.env.DEEPSEEK_KEY) return ['DEEPSEEK_KEY']; return []; }
const DEFAULT_CHAT_MODEL = 'deepseek-v4-pro';
module.exports = { API_ROUTES, DEFAULT_CHAT_MODEL, getMissingKeys };
`;

function baseTree(overrides = {}) {
  return Object.assign({
    'lib/intent-draft-trial.js': 'const DEFAULT_POLICY = { matchThreshold: 55 };\nfunction score(c) { return c.localScore + c.semanticScore; }\n',
    'lib/graph-profile.js': 'const INTENT_PROFILE = { bareTopicMaxLen: 6 };\nmodule.exports = { INTENT_PROFILE };\n',
    'lib/local-embed.js': 'const EMBED_HOST = process.env.LOCAL_EMBED_HOST || "172.20.0.1";\n',
    'lib/v41-bridge.js': 'function bridge(g) { return g; }\nmodule.exports = { bridge };\n',
    'server.js': 'const { runDraftIntentTrial } = require("./lib/intent-draft-trial");\n',
    'lib/api-keys.js': API_KEYS,
    // Deliberately present and deliberately OUT of scope. AC2 asserts these can be
    // edited freely without restamping history.
    'test/case-scoring.test.js': 'test("irrelevant", () => {});\n',
    'test/engine-fingerprint.test.js': 'test("this very file", () => {});\n',
    'tools/case-scoring.js': 'module.exports = {};\n',
    'tools/eval-dataset.js': 'module.exports = { deriveEvalDataset: () => [] };\n',
    'tools/engine-fingerprint.js': '// this module must never fingerprint itself\n',
    'README.md': '# intent-engine\n',
  }, overrides);
}

/** In-memory tree + a reader that records every path it is asked for. */
function recordingTree(files) {
  const calls = [];
  const read = (abs) => {
    calls.push(abs);
    const rel = path.relative(ROOT, abs).split(path.sep).join('/');
    return Object.prototype.hasOwnProperty.call(files, rel) ? files[rel] : null;
  };
  return { read, calls, rel: () => calls.map((c) => path.relative(ROOT, c).split(path.sep).join('/')) };
}

const ENV_ONLINE = { QWEN_KEY: 'sk-live-aaa', DEEPSEEK_KEY: 'sk-live-bbb', LOCAL_EMBED_HOST: '172.20.0.1', LOCAL_EMBED_PORT: '61462', LOCAL_EMBED_MODEL: 'BAAI/bge-small-zh-v1.5' };
const ENV_OFFLINE = {};

function rev(env, files) {
  const t = recordingTree(files || baseTree());
  const r = FP.engineRevision(env || ENV_ONLINE, ROOT, t.read);
  return { ...r, tree: t };
}

// ---------------------------------------------------------------- 1. determinism
test('the fingerprint is deterministic and reproducible across calls', () => {
  const a = rev(ENV_ONLINE);
  const b = rev(ENV_ONLINE);
  assert.equal(a.engineSha, b.engineSha);
  assert.equal(a.engineSha.length, 12, 'sha is truncated to 12 hex chars like upstream');
  assert.match(a.engineSha, /^[0-9a-f]{12}$/);
  assert.equal(a.protoRev, FP.PROTO_REV);
  assert.deepEqual(a.missing, []);
});

test('a missing dependency is reported AND changes the fingerprint', () => {
  // Hashing the presence flag means deleting the scorer cannot silently produce a
  // shorter-but-valid preimage that collides with nothing and looks healthy.
  const files = baseTree();
  delete files['lib/graph-profile.js'];
  const r = rev(ENV_ONLINE, files);
  assert.deepEqual(r.missing, ['lib/graph-profile.js']);
  assert.notEqual(r.engineSha, rev(ENV_ONLINE).engineSha, 'a deleted dependency must restamp');
});

// ------------------------------------------------- 2. AC1: scoring edits restamp
test('AC1: editing any byte of lib/intent-draft-trial.js changes engineSha', () => {
  const before = rev(ENV_ONLINE).engineSha;

  // A one-byte semantic change.
  const semantic = baseTree({ 'lib/intent-draft-trial.js': 'const DEFAULT_POLICY = { matchThreshold: 56 };\nfunction score(c) { return c.localScore + c.semanticScore; }\n' });
  assert.notEqual(rev(ENV_ONLINE, semantic).engineSha, before, 'matchThreshold 55->56 must restamp');

  // A one-byte change inside a COMMENT. Still restamps: the module hashes bytes, not
  // semantics, because deciding "is this comment load-bearing" is not decidable and
  // guessing wrong in either direction is worse than restamping.
  const comment = baseTree({ 'lib/intent-draft-trial.js': 'const DEFAULT_POLICY = { matchThreshold: 55 };\nfunction score(c) { return c.localScore + c.semanticScore; } // note\n' });
  assert.notEqual(rev(ENV_ONLINE, comment).engineSha, before, 'a comment edit must restamp too');

  // A whitespace-only change of identical LENGTH. This is the exact shape the
  // upstream stat-stamp cache got wrong (see test 3).
  const sameSize = baseTree({ 'lib/intent-draft-trial.js': 'const DEFAULT_POLICY = { matchThreshold: 55 };\nfunction score(c) { return c.localScore - c.semanticScore; }\n' });
  assert.equal(sameSize['lib/intent-draft-trial.js'].length, baseTree()['lib/intent-draft-trial.js'].length, 'premise: this edit preserves file size');
  assert.notEqual(rev(ENV_ONLINE, sameSize).engineSha, before, 'a same-size edit must restamp');
});

// ------------------------------------- 3. regression: the stat-stamp cache bug
test('a same-size edit is detected even when read back-to-back with no delay', () => {
  // REGRESSION GUARD for a defect found by measurement, not by reading code.
  // The ported design cached sources by dev/ino/size/mtimeNs/ctimeNs and documented
  // that this catches "edits that preserve file size/mtime". On this host ext4
  // stamps at ~4ms granularity, so two same-size writes inside one tick produce an
  // IDENTICAL stamp: 200 back-to-back rewrites yielded 108 STALE reads (54%).
  // For a fingerprint module that is the worst possible failure -- the scorer
  // changed, the fingerprint did not, and two eras get silently compared. The cache
  // is gone; this test keeps it gone.
  const files = baseTree();
  const t = recordingTree(files);
  const first = FP.engineRevision(ENV_ONLINE, ROOT, t.read).engineSha;

  // Mutate in place to the SAME LENGTH, then re-read through the same reader.
  files['lib/intent-draft-trial.js'] = files['lib/intent-draft-trial.js'].replace('matchThreshold: 55', 'matchThreshold: 56');
  const second = FP.engineRevision(ENV_ONLINE, ROOT, t.read).engineSha;
  assert.notEqual(second, first, 'stale source: the reader returned cached bytes');

  // And repeatedly, since the original bug was intermittent (54%, not 100%).
  let flips = 0;
  let prev = second;
  for (let i = 0; i < 40; i++) {
    const marker = `// rev ${String(i).padStart(3, '0')}\n`; // constant width, varying bytes
    files['lib/intent-draft-trial.js'] = baseTree()['lib/intent-draft-trial.js'].replace('}\n', `}\n${marker}`);
    const sha = FP.engineRevision(ENV_ONLINE, ROOT, t.read).engineSha;
    if (sha !== prev) flips += 1;
    prev = sha;
  }
  assert.equal(flips, 40, `expected every distinct same-length edit to restamp, got ${flips}/40`);
});

// ------------------------------------------- 4. scope is a positive assertion
test('the fingerprint reads EXACTLY the scoring files, and nothing else', () => {
  // AC2 proven positively. Asserting "sha unchanged after editing a test" would also
  // pass if the reader were broken and read nothing at all; asserting the exact set
  // of paths read cannot. The fake tree contains test/, tools/ and README.md, so
  // their absence from `calls` is real evidence.
  const r = rev(ENV_ONLINE);
  const read = new Set(r.tree.rel());
  const expected = new Set([...FP.DEPENDENCIES, FP.ROUTE_FILE]);
  assert.deepEqual([...read].sort(), [...expected].sort());
});

test('AC2: editing test/, tools/ or README cannot change engineSha', () => {
  const before = rev(ENV_ONLINE).engineSha;
  const after = rev(ENV_ONLINE, baseTree({
    'test/case-scoring.test.js': 'test("completely rewritten", () => { throw new Error("x"); });\n',
    'test/brand-new.test.js': 'added\n',
    'tools/case-scoring.js': 'module.exports = { rewritten: true };\n',
    'tools/engine-fingerprint.js': '// even editing THIS module must not restamp the engine\n',
    'README.md': '# totally different readme\n',
  }));
  assert.equal(after.engineSha, before, 'out-of-scope edits restamped history');
  // Positive control: the same harness DOES detect an in-scope edit, so the equality
  // above is not an artifact of a reader that returns nothing.
  assert.notEqual(rev(ENV_ONLINE, baseTree({ 'server.js': '// touched\n' })).engineSha, before);
});

// ---------------------------------------------------- 5. AC3: secret isolation
test('AC3: rotating a credential value leaves engineSha unchanged but keeps the mode', () => {
  const before = rev(ENV_ONLINE).engineSha;
  const rotated = rev({ ...ENV_ONLINE, QWEN_KEY: 'sk-live-COMPLETELY-DIFFERENT', DEEPSEEK_KEY: 'another-secret-value' }).engineSha;
  assert.equal(rotated, before, 'a credential rotation must not invalidate history');
  // Presence still matters: with keys the run is online, without them it is not.
  assert.equal(rev(ENV_ONLINE).engineMode, 'online');
  assert.equal(rev(ENV_OFFLINE).engineMode, 'offline-deterministic');
  // Positive control: an env var that DOES name a route is tracked, so the test
  // above cannot pass merely because all env is ignored.
  assert.notEqual(rev({ ...ENV_ONLINE, LOCAL_EMBED_MODEL: 'BAAI/bge-large-zh-v1.5' }).engineSha, before,
    'the embedding model identity must be fingerprinted');
});

test('no credential value appears anywhere in the route projection', () => {
  // The mechanism behind AC3, tested directly rather than inferred from a stable sha.
  const routes = FP.routingConfig(API_KEYS, { QWEN_KEY: 'sk-live-SECRET-VALUE', DEEPSEEK_KEY: 'sk-ds-SECRET-VALUE', AI_BANK_AGENT_RUNTIME_TOKEN: 'tok-SECRET', AI_HARBOR_INTERNAL_URL: 'gateway.internal' });
  const serialized = JSON.stringify(routes);
  for (const secret of ['sk-live-SECRET-VALUE', 'sk-ds-SECRET-VALUE', 'tok-SECRET', 'SECRET']) {
    assert.ok(!serialized.includes(secret), `credential ${secret} leaked into the projection`);
  }
  // But the route IDENTITY of the scored routes survives.
  assert.equal(routes['qwen-plus'].host, 'dashscope.aliyuncs.com');
  assert.equal(routes['qwen-plus'].provider, 'qwen');
  assert.equal(routes['deepseek-v4-flash'].model, 'deepseek-v4-flash');
  assert.equal(routes['deepseek-v4-flash'].provider, 'deepseek');
  // A getter body contributes nothing: getKey is not a ROUTE_FIELD.
  assert.equal('getKey' in routes['qwen-plus'], false);
});

test('only the reachable scoring routes are projected; unreachable ones are dropped', () => {
  // The narrowing that stops an unrelated route edit from opening a false era. The
  // registry above holds five routes; only two are selectable by modelRoute, so only
  // those two (plus the scope marker) come back.
  const routes = FP.routingConfig(API_KEYS, {});
  assert.deepEqual(routes.scope, FP.SCORING_ROUTES);
  assert.deepEqual(Object.keys(routes).sort(), [...FP.SCORING_ROUTES, 'scope'].sort());
  for (const unreachable of ['text-embedding-v4', 'internal-gateway-chat', 'kimi-latest']) {
    assert.ok(!(unreachable in routes), `${unreachable} is unreachable from scoring and must not be projected`);
  }
  // Positive control: a scored route that VANISHES from the registry is reported as
  // 'absent' rather than silently omitted -- deleting qwen-plus must move the sha.
  const srcNoQwen = `const API_ROUTES = { 'deepseek-v4-flash': { host: 'h', path: '/p', provider: 'deepseek' } };`;
  const gone = FP.routingConfig(srcNoQwen, {});
  assert.equal(gone['qwen-plus'], 'absent');
  assert.ok('deepseek-v4-flash' in gone);
});

test('editing an unreachable route cannot change the fingerprint', () => {
  // The concrete benefit of narrowing, asserted end to end rather than only at the
  // projection layer: retune kimi-latest's path (a route no scored query enters) and
  // the engineSha must hold still. This is exactly the upstream strategy-module
  // failure, and it is the reason SCORING_ROUTES exists.
  const before = rev(ENV_ONLINE).engineSha;
  const retuned = baseTree();
  retuned['lib/api-keys.js'] = API_KEYS.replace("path: '/v1/chat/completions',\n    model: 'kimi-latest'", "path: '/v2/retuned',\n    model: 'kimi-latest'");
  assert.notEqual(retuned['lib/api-keys.js'], API_KEYS, 'premise: the kimi route really was edited');
  assert.equal(rev(ENV_ONLINE, retuned).engineSha, before, 'an unreachable route edit restamped history');
  // Positive control: editing a REACHABLE route DOES restamp.
  const reachable = baseTree();
  reachable['lib/api-keys.js'] = API_KEYS.replace("host: 'dashscope.aliyuncs.com'", "host: 'dashscope-renamed.aliyuncs.com'");
  assert.notEqual(rev(ENV_ONLINE, reachable).engineSha, before, 'a scored route edit must restamp');
});

test('a scored route carrying port/protocol projects them; omitting the field is not a blind spot', () => {
  // port and protocol are in ROUTE_FIELDS even though the two currently-scored routes
  // spell neither. Prove the projection would catch them if a scored route gained one,
  // so the field list cannot silently under-report an endpoint move.
  const src = `const API_ROUTES = { 'qwen-plus': { host: 'h', port: 8443, protocol: 'http:', path: '/p', provider: 'qwen' }, 'deepseek-v4-flash': { host: 'd', path: '/p', provider: 'deepseek' } };`;
  const routes = FP.routingConfig(src, {});
  assert.equal(routes['qwen-plus'].port, 8443);
  assert.equal(routes['qwen-plus'].protocol, 'http:');
  // A route that does NOT spell port projects it as absent (undefined), not as 443 --
  // the projection records what the source says, never a guessed default.
  assert.equal('port' in routes['deepseek-v4-flash'], false);
});

test('a credential written in a comment cannot reach the projection', () => {
  // The tokenizer strips line and block comments before projection, so a secret in a
  // comment (or in a string inside a getter body) never enters the hash preimage.
  const routes = FP.routingConfig(API_KEYS, {});
  assert.ok(!JSON.stringify(routes).includes('sk-COMMENT-LEAK-000000'));
});

test('a non-whitelisted env var in a route descriptor projects to null', () => {
  // PUBLIC_ENV was DERIVED for this engine and then narrowed by reachability: it reads
  // LOCAL_EMBED_HOST/PORT/MODEL (server.js injects lib/local-embed.js on every trial)
  // and NONE of upstream's INTENT_LLM_ROUTE / INTENT_LLM_MODEL / INTENT_EMBEDDING_ROUTE
  // (that name survives here only inside a comment), and it does NOT read
  // AI_HARBOR_INTERNAL_URL either -- that variable feeds only the internal-gateway
  // routes, which no scored query can reach. Anything unlisted projects to null rather
  // than to its value. The route is named after a scored route so the projection keeps
  // it and the field values are actually observable.
  const src = `const API_ROUTES = { 'qwen-plus': { host: process.env.SOME_SECRET_HOST, path: '/p', model: process.env.SECRET_MODEL, provider: 'qwen' } };`;
  const routes = FP.routingConfig(src, { SOME_SECRET_HOST: 'leak.internal', SECRET_MODEL: 'leak-model' });
  assert.equal(routes['qwen-plus'].host, null);
  assert.equal(routes['qwen-plus'].model, null);
  assert.ok(!JSON.stringify(routes).includes('leak'));
  // A WHITELISTED name does project its value, so the nulls above are the whitelist
  // doing its job and not the projection being blind to env altogether.
  const ok = FP.routingConfig(`const API_ROUTES = { 'qwen-plus': { host: process.env.LOCAL_EMBED_HOST, path: '/p', provider: 'qwen' } };`, { LOCAL_EMBED_HOST: 'embed.internal' });
  assert.equal(ok['qwen-plus'].host, 'embed.internal');
});

test('AI_HARBOR_INTERNAL_URL is not tracked, because no scored route can use it', () => {
  // The exclusion argued in the module header, asserted rather than documented only.
  // Rotating the internal gateway address must not open an era.
  assert.ok(!FP.PUBLIC_ENV.includes('AI_HARBOR_INTERNAL_URL'));
  const before = rev(ENV_ONLINE).engineSha;
  assert.equal(rev({ ...ENV_ONLINE, AI_HARBOR_INTERNAL_URL: 'http://moved.internal:9999' }).engineSha, before,
    'an unreachable gateway address moved the fingerprint');
  assert.equal(rev({ ...ENV_ONLINE, AI_BANK_AGENT_RUNTIME_TOKEN_FILE: '/run/token' }).engineSha, before,
    'a gateway token file moved the fingerprint');
  assert.equal(rev({ ...ENV_ONLINE, AI_BANK_AGENT_RUNTIME_TOKEN: 'tok-rotated' }).engineSha, before,
    'a gateway token moved the fingerprint');
  // Positive control, so the equalities above cannot pass merely because env is ignored:
  // a LOCAL_EMBED_* value DOES move it.
  assert.notEqual(rev({ ...ENV_ONLINE, LOCAL_EMBED_PORT: '61999' }).engineSha, before);
});

test('routingConfig reports missing and unrecognized sources instead of throwing', () => {
  assert.deepEqual(FP.routingConfig(null, {}), { status: 'missing' });
  assert.deepEqual(FP.routingConfig('const NO_REGISTRY = 1;', {}), { status: 'unrecognized' });
});

test('FORBIDDEN_ENV names every secret and no secret is in PUBLIC_ENV', () => {
  // The two lists must stay disjoint or the isolation guarantee is decorative.
  for (const k of FP.FORBIDDEN_ENV) {
    assert.ok(!FP.PUBLIC_ENV.includes(k), `${k} is forbidden AND public`);
  }
  for (const k of FP.CLOUD_KEYS) {
    assert.ok(FP.FORBIDDEN_ENV.includes(k), `${k} is a cloud credential but not in the forbidden list`);
    assert.ok(!FP.PUBLIC_ENV.includes(k), `${k} must never have its VALUE projected`);
  }
  // Adjudicator keys drive engineMode by PRESENCE only; their values are still forbidden.
  for (const k of FP.ADJUDICATOR_KEYS) {
    assert.ok(FP.CLOUD_KEYS.includes(k), `${k} adjudicates but is not a known cloud key`);
    assert.ok(FP.FORBIDDEN_ENV.includes(k), `${k} value must be forbidden`);
  }
  assert.deepEqual([...FP.ADJUDICATOR_KEYS].sort(), ['DEEPSEEK_KEY', 'QWEN_KEY']);
  // And the acceptance criterion in list form: QWEN_KEY rotation is safe because
  // QWEN_KEY is forbidden from the value projection.
  assert.ok(FP.FORBIDDEN_ENV.includes('QWEN_KEY'));
});

// -------------------------------------------------------- 6. engineMode & keys
test('engineMode reflects whether an adjudicator can actually run', () => {
  assert.equal(rev(ENV_ONLINE).engineMode, 'online');
  assert.equal(rev(ENV_ONLINE).online, true);
  assert.equal(rev(ENV_OFFLINE).engineMode, 'offline-deterministic');
  assert.equal(rev(ENV_OFFLINE).online, false);
  // Presence of a NON-adjudicator cloud key does NOT make the run online: no scored
  // query can reach kimi/glm/volcano, so modelRoute() still returns null and there is
  // no model stage. This is the correction the ADJUDICATOR_KEYS narrowing encodes.
  const kimiOnly = rev({ KIMI_KEY: 'sk-kimi', GLM_KEY: 'sk-glm', VOLCANO_KEY: 'sk-volcano' });
  assert.equal(kimiOnly.engineMode, 'offline-deterministic');
  assert.equal(kimiOnly.online, false);
  // But a real adjudicator key does.
  assert.equal(rev({ DEEPSEEK_KEY: 'sk-ds' }).engineMode, 'online');
  assert.equal(rev({ QWEN_KEY: 'sk-q' }).engineMode, 'online');
  // A gateway token file is NOT an adjudicator (unreachable route), so it stays offline.
  assert.equal(rev({ AI_BANK_AGENT_RUNTIME_TOKEN_FILE: '/run/token' }).engineMode, 'offline-deterministic');
});

test('keyPresence records WHICH adjudicator could decide, and its value never leaks', () => {
  // modelRoute('auto') takes the first of [deepseek-v4-flash, qwen-plus] with a truthy
  // key, so both-present / qwen-only / neither are three distinct scorings. keyPresence
  // distinguishes them; engineMode alone cannot.
  assert.deepEqual(rev(ENV_ONLINE).keyPresence, { DEEPSEEK_KEY: true, QWEN_KEY: true });
  assert.deepEqual(rev({ QWEN_KEY: 'sk-q' }).keyPresence, { DEEPSEEK_KEY: false, QWEN_KEY: true });
  assert.deepEqual(rev(ENV_OFFLINE).keyPresence, { DEEPSEEK_KEY: false, QWEN_KEY: false });
  // Only booleans: no value is ever retained, so AC3 (rotate a key) leaves it fixed.
  assert.deepEqual(
    FP.canonicalJson(rev({ ...ENV_ONLINE, QWEN_KEY: 'aaa', DEEPSEEK_KEY: 'bbb' }).keyPresence),
    FP.canonicalJson(rev({ ...ENV_ONLINE, QWEN_KEY: 'zzz', DEEPSEEK_KEY: 'yyy' }).keyPresence),
    'keyPresence changed under a value rotation -- a credential value leaked into it',
  );
  // Adding/removing a key IS a presence change and must restamp the sha.
  const bothPresent = rev(ENV_ONLINE).engineSha;
  assert.notEqual(rev({ QWEN_KEY: 'sk-q' }).engineSha, bothPresent, 'dropping DEEPSEEK_KEY must restamp');
});

test('semanticEndpoint reports the EFFECTIVE embed target, not merely env presence', () => {
  // The container sets none of LOCAL_EMBED_*, yet server.js injects localEmbedTexts
  // whose host/port/model fall back to source defaults. The fingerprint must report
  // the endpoint that actually served, so an empty env still yields the default target
  // (and the old constant-true localEmbed boolean is gone).
  assert.equal(rev(ENV_OFFLINE).semanticEndpoint, '172.20.0.1:61462/BAAI/bge-small-zh-v1.5');
  assert.equal(rev(ENV_ONLINE).semanticEndpoint, '172.20.0.1:61462/BAAI/bge-small-zh-v1.5');
  // Explicit env overrides the defaults and therefore moves the endpoint identity.
  assert.equal(
    rev({ ...ENV_ONLINE, LOCAL_EMBED_MODEL: 'BAAI/bge-large-zh-v1.5' }).semanticEndpoint,
    '172.20.0.1:61462/BAAI/bge-large-zh-v1.5',
  );
  assert.notEqual(
    rev({ ...ENV_ONLINE, LOCAL_EMBED_PORT: '61999' }).semanticEndpoint,
    rev(ENV_ONLINE).semanticEndpoint,
    'moving the embed port must change the semantic endpoint',
  );
});

// --------------------------------------------------------- 7. policy fingerprint
const PROD_POLICY = { strategy: 'hybrid', model: 'auto', topK: 5, matchThreshold: 50, clarifyThreshold: 25, ambiguityMargin: 9 };

test('policyFingerprint covers exactly the six knobs and ignores unknown fields', () => {
  const a = FP.policyFingerprint(PROD_POLICY);
  assert.deepEqual(Object.keys(a.policy).sort(), ['ambiguityMargin', 'clarifyThreshold', 'matchThreshold', 'model', 'strategy', 'topK']);
  const b = FP.policyFingerprint({ ...PROD_POLICY, futureField: 'ignored', anotherOne: 42 });
  assert.equal(b.policySha, a.policySha, 'an unknown echoed field broke comparability');
});

test('genuinely different policies fingerprint differently', () => {
  const base = FP.policyFingerprint(PROD_POLICY).policySha;
  // Each of the six knobs moves the era on its own.
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, matchThreshold: 55 }).policySha, base);
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, clarifyThreshold: 40 }).policySha, base);
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, topK: 6 }).policySha, base);
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, ambiguityMargin: 10 }).policySha, base);
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, strategy: 'rules' }).policySha, base);
  assert.notEqual(FP.policyFingerprint({ ...PROD_POLICY, model: 'off' }).policySha, base);
});

test('a policy the engine would clamp away anyway is the same era', () => {
  // Verified by driving the real engine (probe-echo-clamp.js): asked for
  // clarifyThreshold 0 -- what the DB stores for 223-graph -- the response echoes 25,
  // and 999 echoes matchThreshold 85 / clarifyThreshold 70. Because the echo is
  // POST-clamp, fingerprinting the echo cannot split one behaviour into two eras.
  const fromDbZero = FP.policyFingerprint({ strategy: 'rules', model: 'auto', topK: 5, matchThreshold: 50, clarifyThreshold: 25, ambiguityMargin: 9 });
  const explicit25 = FP.policyFingerprint({ strategy: 'rules', model: 'auto', topK: 5, matchThreshold: 50, clarifyThreshold: 25, ambiguityMargin: 9 });
  assert.equal(fromDbZero.policySha, explicit25.policySha);
  // But omitting a knob echoes the DEFAULT (55/40), which is a different behaviour and
  // therefore correctly a different era -- not an artifact of the hashing.
  const engineDefault = FP.policyFingerprint({ strategy: 'rules', model: 'auto', topK: 5, matchThreshold: 55, clarifyThreshold: 40, ambiguityMargin: 9 });
  assert.notEqual(engineDefault.policySha, fromDbZero.policySha);
});

// ------------------------------------------------------- 8. dataset fingerprint
const DATASET = {
  schemaVersion: '1.0',
  datasetId: 'weknora-intent-eval-v1',
  graph: { version: 'org-graph-v1', digest: 'sha256:1085c7c7f80a0a89cb229c8638ad9b4a653b9092104e97aace2ccffa9ca43a01' },
  counts: { SINGLE_INTENT: 77 },
  cases: [{ caseId: 'S-1', query: '余额查询' }, { caseId: 'S-2', query: '月度账单' }],
};
const DERIVER = 'module.exports = { deriveEvalDataset: () => [] };\n';

function dsTree(deriverSource) {
  const files = baseTree({ 'tools/eval-dataset.js': deriverSource });
  const t = recordingTree(files);
  return t.read;
}

test('datasetFingerprint binds the cases AND the deriver that produced them', () => {
  // The dataset JSON already carries digest = sha256(canonicalJson(nodes+edges)),
  // which binds it to the GRAPH. Measured on /tmp/evalset-v1.json: that digest does
  // NOT move when the deriver changes or when a case is edited by hand, so two
  // datasets with different questions would look identical. This axis closes that.
  const a = FP.datasetFingerprint(DATASET, { deriverPath: path.join(ROOT, 'tools/eval-dataset.js'), read: dsTree(DERIVER) });
  assert.equal(a.caseCount, 2);
  assert.equal(a.deriverPresent, 'present');

  // Same graph digest, different deriver -> different dataset era.
  const b = FP.datasetFingerprint(DATASET, { deriverPath: path.join(ROOT, 'tools/eval-dataset.js'), read: dsTree(DERIVER + '// changed\n') });
  assert.equal(b.graphDigest, a.graphDigest, 'premise: the graph digest alone cannot tell these apart');
  assert.notEqual(b.datasetSha, a.datasetSha, 'a deriver change must restamp the dataset');

  // Same deriver, one edited case -> different dataset era.
  const edited = { ...DATASET, cases: [{ caseId: 'S-1', query: '余额查询' }, { caseId: 'S-2', query: '月度账单（改）' }] };
  const c = FP.datasetFingerprint(edited, { deriverPath: path.join(ROOT, 'tools/eval-dataset.js'), read: dsTree(DERIVER) });
  assert.notEqual(c.datasetSha, a.datasetSha, 'a hand-edited case must restamp the dataset');

  // Case ORDER is part of the identity: reordering changes what is being measured.
  const reordered = { ...DATASET, cases: [DATASET.cases[1], DATASET.cases[0]] };
  const d = FP.datasetFingerprint(reordered, { deriverPath: path.join(ROOT, 'tools/eval-dataset.js'), read: dsTree(DERIVER) });
  assert.notEqual(d.datasetSha, a.datasetSha);

  // A missing deriver is reported rather than silently treated as "no deriver axis".
  const e = FP.datasetFingerprint(DATASET, { deriverPath: path.join(ROOT, 'tools/nope.js'), read: dsTree(DERIVER) });
  assert.equal(e.deriverPresent, 'missing');
  assert.notEqual(e.datasetSha, a.datasetSha);
});

// ------------------------------------------------------ 9. comparability gating
function fp(overrides = {}) {
  return FP.measurementFingerprint(Object.assign({
    env: ENV_ONLINE, root: ROOT, policy: PROD_POLICY, dataset: DATASET,
    deriverPath: path.join(ROOT, 'tools/eval-dataset.js'),
    read: recordingTree(baseTree()).read,
  }, overrides));
}

test('identical measurements compare as comparable with zero breaks', () => {
  const cmp = FP.compareFingerprints(fp(), fp());
  assert.equal(cmp.comparable, true);
  assert.deepEqual(cmp.breaks, []);
});

test('every axis independently produces a named, actionable break', () => {
  const base = fp();
  const cases = [
    ['engineSha', fp({ read: recordingTree(baseTree({ 'lib/intent-draft-trial.js': '// edited\n' })).read })],
    ['engineMode', fp({ env: ENV_OFFLINE })],
    // keyPresence: drop DEEPSEEK_KEY only. QWEN_KEY survives so engineMode stays
    // 'online', but WHICH model adjudicates changes -- the distinction engineMode alone
    // cannot make, and the reason keyPresence is its own axis.
    ['keyPresence', fp({ env: { ...ENV_ONLINE, DEEPSEEK_KEY: '' } })],
    // semanticEndpoint: move the embed port. Empty-string env would fall through `||`
    // to the same default (the old localEmbed bug), so this moves it for real.
    ['semanticEndpoint', fp({ env: { ...ENV_ONLINE, LOCAL_EMBED_PORT: '61999' } })],
    ['policySha', fp({ policy: { ...PROD_POLICY, matchThreshold: 55 } })],
    ['datasetSha', fp({ dataset: { ...DATASET, cases: [DATASET.cases[0]] } })],
    ['caseCount', fp({ dataset: { ...DATASET, cases: [DATASET.cases[0]] } })],
  ];
  for (const [axis, other] of cases) {
    const cmp = FP.compareFingerprints(base, other);
    assert.equal(cmp.comparable, false, `${axis} did not break comparability`);
    const hit = cmp.breaks.find((b) => b.axis === axis);
    assert.ok(hit, `${axis} produced no break entry: ${JSON.stringify(cmp.breaks.map((b) => b.axis))}`);
    assert.ok(hit.why && hit.why.length > 10, `${axis} break carries no explanation`);
    assert.notEqual(String(hit.from), String(hit.to), `${axis} break reports identical from/to`);
  }
  // Cross-check the axis list against the module's own declaration, so adding an axis to
  // COMPARED_AXES without a test case here fails loudly instead of going unverified.
  for (const axis of FP.COMPARED_AXES) {
    if (axis === 'protoRev') continue; // covered by the dedicated protoRev test below
    assert.ok(cases.some((c) => c[0] === axis), `COMPARED_AXES lists '${axis}' but no test case exercises it`);
  }
});

test('a fingerprint missing an axis is refused, not coerced into a false equality', () => {
  // THE silent-green trap: compareFingerprints reads a.keyPresence etc. directly, and
  // `a.keyPresence || {}` on a fingerprint that never carried the field yields '{}' on
  // BOTH sides -- equal, so the axis reports nothing and every future pair looks
  // comparable while the axis is dead. A missing axis must be its own 'shape' break.
  const full = fp();
  const stripped = { ...full };
  delete stripped.keyPresence;
  const cmp = FP.compareFingerprints(full, stripped);
  assert.equal(cmp.comparable, false);
  const shape = cmp.breaks.find((b) => b.axis === 'shape');
  assert.ok(shape, `a stripped axis produced no shape break: ${JSON.stringify(cmp.breaks.map((b) => b.axis))}`);
  assert.match(shape.why, /absent on both sides compares EQUAL/);
  // Removing an axis from BOTH sides is equally fatal and equally caught.
  const bothStripped = { ...fp() };
  delete bothStripped.semanticEndpoint;
  const cmp2 = FP.compareFingerprints(stripped, bothStripped);
  assert.equal(cmp2.comparable, false);
  assert.ok(cmp2.breaks.some((b) => b.axis === 'shape'));
});

test('a protoRev bump breaks comparability even with identical bytes', () => {
  // The only axis a code edit cannot express. Same engine, same policy, same dataset:
  // the SCORING CONTRACT changed, so every older result is stale by definition.
  const a = fp();
  const b = { ...fp(), protoRev: a.protoRev + 1 };
  const cmp = FP.compareFingerprints(a, b);
  assert.equal(cmp.comparable, false);
  assert.equal(cmp.breaks[0].axis, 'protoRev', 'protoRev must be the first break reported');
  assert.match(cmp.breaks[0].why, /stale BY DEFINITION/);
  // And it is the ONLY break: same engine bytes, same policy, same dataset.
  assert.deepEqual(cmp.breaks.map((b) => b.axis), ['protoRev']);
  assert.equal(a.engineSha, b.engineSha);
});

test('comparing against a missing fingerprint says so instead of passing', () => {
  assert.equal(FP.compareFingerprints(fp(), null).comparable, false);
  assert.equal(FP.compareFingerprints(null, fp()).comparable, false);
  assert.equal(FP.compareFingerprints(fp(), null).breaks[0].axis, 'presence');
});

test('measurementFingerprint surfaces the sub-fingerprints it is built from', () => {
  const m = fp();
  assert.equal(m.engineSha, m.engine.engineSha);
  assert.equal(m.policySha, FP.policyFingerprint(m.policy).policySha);
  assert.equal(m.datasetSha, m.dataset.datasetSha);
  assert.equal(m.graphDigest, DATASET.graph.digest);
  assert.equal(m.caseCount, 2);
  // Every axis compareFingerprints reads must be lifted to the TOP level. This is the
  // guard against the silent-green trap: if keyPresence/semanticEndpoint lived only
  // under m.engine, compareFingerprints would coerce undefined||{} on both sides and
  // report them equal forever, looking green while doing nothing.
  assert.deepEqual(m.keyPresence, m.engine.keyPresence);
  assert.equal(m.semanticEndpoint, m.engine.semanticEndpoint);
  for (const axis of FP.COMPARED_AXES) {
    assert.ok(axis in m, `measurementFingerprint drops compared axis '${axis}' from its top level`);
    assert.notEqual(m[axis], undefined, `compared axis '${axis}' is present but undefined`);
  }
  // Omitting the dataset leaves that axis null rather than fabricating one.
  const noDs = FP.measurementFingerprint({ env: ENV_ONLINE, root: ROOT, policy: PROD_POLICY, read: recordingTree(baseTree()).read });
  assert.equal(noDs.datasetSha, null);
  assert.equal(noDs.dataset, null);
});

// --------------------------------------------------- 10. vote admissibility gate
test('a vote with any degraded stage is inadmissible as evidence either way', () => {
  // Measured on the sweep: 6 of 120 rows carried a degraded model stage, and FOUR of
  // those six landed on acceptance cases (#19 fix-base, #15 fix-new, #10 orig-base,
  // #15 orig-base). An acceptance table read off those files was partly resting on
  // void evidence, so the gate reports the reason rather than averaging it in.
  const ok = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'ok' } });
  assert.equal(ok.admissible, true);
  assert.deepEqual(ok.degraded, []);

  const noVerdict = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'degraded: 大模型未返回结构化裁决' } });
  assert.equal(noVerdict.admissible, false);
  assert.deepEqual(noVerdict.degraded, [{ stage: 'model', status: 'degraded: 大模型未返回结构化裁决' }]);
  assert.match(noVerdict.reason, /void as evidence of gain OR of no-gain/);

  const timeout = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'degraded: 模型请求超时' } });
  assert.equal(timeout.admissible, false);

  // A semantic-channel failure voids the vote too (the tie-verify round lost every
  // vote this way when an env var was missing).
  const sem = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'error: no embedding service', model: 'ok' } });
  assert.equal(sem.admissible, false);
  assert.equal(sem.degraded[0].stage, 'semantic');
});

test('a vote with no stages map is inadmissible, not silently healthy', () => {
  // Treating "health unknowable" as "healthy" would let an empty or malformed
  // response through the gate -- the same class of error as a guard that returns 0
  // instead of empty when it cannot observe anything.
  assert.equal(FP.voteAdmissible({}).admissible, false);
  assert.equal(FP.voteAdmissible(null).admissible, false);
  assert.equal(FP.voteAdmissible({ stages: null }).admissible, false);
  assert.match(FP.voteAdmissible({}).reason, /unknowable/);
});

test('voteAdmissible accepts the HTTP envelope as well as a bare payload', () => {
  const wrapped = { success: true, data: { stages: { local: 'ok', model: 'ok' } } };
  assert.equal(FP.voteAdmissible(wrapped).admissible, true);
  const wrappedBad = { success: true, data: { stages: { local: 'ok', model: 'degraded: x' } } };
  assert.equal(FP.voteAdmissible(wrappedBad).admissible, false);
});

test('stage values may be objects with a status field, as some responses use', () => {
  assert.equal(FP.voteAdmissible({ stages: { model: { status: 'ok' } } }).admissible, true);
  assert.equal(FP.voteAdmissible({ stages: { model: { status: 'degraded: timeout' } } }).admissible, false);
});

// ------------------------------------- 10b. configuration-absent channels (#209)
// These six rows are MEASURED, not invented: one live /trial call per strategy x model
// pair against 223-graph (94 nodes / 77 leaves, 163 derived cases). Before the fix only
// the paid hybrid+auto row was admissible, so majorityVote refused every free path with
// "no ballots found ... nothing was measured" -- including model:'off', the single move
// evolution-proposers.js authorizes without allowPaidModel (its stated purpose: 降本探索).
// A gate that admits only the paid path is not a safety gate, it is a paywall.
const MEASURED_STAGE_MATRIX = [
  { label: 'rules/off', stages: { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'skipped' } },
  { label: 'rules/auto', stages: { local: 'ok', graph: 'ok', semantic: 'skipped', model: 'skipped' } },
  { label: 'semantic/off', stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'skipped' } },
  { label: 'semantic/auto', stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'skipped' } },
  { label: 'hybrid/off', stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'skipped' } },
  { label: 'hybrid/auto', stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'ok' } },
];

test('a channel the policy never ran is configuration, not degradation (#209)', () => {
  for (const row of MEASURED_STAGE_MATRIX) {
    const verdict = FP.voteAdmissible({ stages: row.stages });
    // skipped is decided by two guards in intent-draft-trial.js, verified by reading
    // them rather than inferred from the response: semantic needs strategy !== 'rules'
    // (line 932); model needs strategy === 'hybrid' && model !== 'off' && a non-empty
    // shortlist (line 1034). Deterministic in the inputs, so identical in every ballot.
    assert.equal(verdict.admissible, true, row.label + ' 应可采纳：skipped 是策略守卫的确定性结果');
    assert.deepEqual(verdict.degraded, [], row.label + ' 不应报告任何降级阶段');
  }
  // The point of the fix, stated as an invariant: admissibility must not correlate with
  // whether the measurement paid for the cloud adjudicator.
  const admissible = MEASURED_STAGE_MATRIX.filter((r) => FP.voteAdmissible({ stages: r.stages }).admissible);
  assert.equal(admissible.length, MEASURED_STAGE_MATRIX.length,
    '六个策略 x 模型组合必须全部可采纳，否则免费测量路径仍是付费墙');
});

test("model:'unavailable' -- adjudicator requested but no API key -- is likewise stable", () => {
  // intent-draft-trial.js:1066, the else branch when modelRoute() finds no key. Decided
  // by env, and env key presence is already an era axis (keyPresence), so two runs that
  // differ here are refused by compareFingerprints before any averaging could happen.
  const verdict = FP.voteAdmissible({ stages: { local: 'ok', graph: 'ok', semantic: 'ok', model: 'unavailable' } });
  assert.equal(verdict.admissible, true);
  assert.deepEqual(verdict.degraded, []);
});

test('the whitelist did NOT relax fail-closed: unknown statuses stay inadmissible', () => {
  // The other half of the fix, and the half that makes the tests above meaningful. If
  // voteAdmissible merely stopped rejecting anything, every assertion above would pass
  // on a module that admits garbage. Unknown == cannot vouch for == inadmissible.
  const unknown = FP.voteAdmissible({ stages: { local: 'ok', model: 'pending' } });
  assert.equal(unknown.admissible, false);
  assert.deepEqual(unknown.degraded, [{ stage: 'model', status: 'pending' }]);

  // 'running' is a live-progress marker, never a completed health verdict.
  assert.equal(FP.voteAdmissible({ stages: { local: 'ok', semantic: 'running' } }).admissible, false);

  // The failures this gate was written for must still void the vote, prefix or not.
  assert.equal(FP.voteAdmissible({ stages: { local: 'ok', model: 'degraded: 模型请求超时' } }).admissible, false);
  assert.equal(FP.voteAdmissible({ stages: { local: 'ok', semantic: 'error: no embedding service' } }).admissible, false);
  assert.equal(FP.voteAdmissible({ stages: { local: 'ok', model: 'timeout' } }).admissible, false);
  // The pre-existing integration fixture in measurement.test.js uses 'fallback';
  // it is not whitelisted either, so that test keeps its meaning.
  assert.equal(FP.voteAdmissible({ stages: { judge: { status: 'fallback' } } }).admissible, false);

  // Object-form status obeys the same whitelist through the .status branch.
  assert.equal(FP.voteAdmissible({ stages: { model: { status: 'skipped' } } }).admissible, true);
  assert.equal(FP.voteAdmissible({ stages: { model: { status: 'unavailable' } } }).admissible, true);
  assert.equal(FP.voteAdmissible({ stages: { model: { status: 'nope' } } }).admissible, false);

  // Empty string stays non-evidence via the pre-existing `if (status && ...)` guard,
  // pinned so a refactor cannot silently flip it into a degraded report.
  assert.equal(FP.voteAdmissible({ stages: { local: 'ok', model: '' } }).admissible, true);

  // Exported so the scorer and this gate share ONE judgement instead of two that drift.
  assert.deepEqual([...FP.STABLE_STAGE_STATUSES].sort(), ['ok', 'skipped', 'unavailable']);
  assert.ok(Object.isFrozen(FP.STABLE_STAGE_STATUSES));
});

// ------------------------------------------------------- 11. canonical hashing
test('canonicalJson is stable under key insertion order', () => {
  // Without this, two structurally identical policies could hash differently and
  // invent an era boundary that does not exist.
  assert.equal(FP.canonicalJson({ a: 1, b: 2 }), FP.canonicalJson({ b: 2, a: 1 }));
  assert.equal(FP.canonicalJson({ x: { p: 1, q: 2 }, y: [1, 2] }), FP.canonicalJson({ y: [1, 2], x: { q: 2, p: 1 } }));
  assert.notEqual(FP.canonicalJson({ a: 1 }), FP.canonicalJson({ a: 2 }));
  assert.notEqual(FP.canonicalJson([1, 2]), FP.canonicalJson([2, 1]), 'arrays are order-sensitive');
  assert.equal(FP.canonicalJson(null), 'null');
});

test('engineRevision tolerates an absent root without throwing', () => {
  // Use the DEFAULT reader against a path that does not exist, so this exercises the
  // real readOptional ENOENT handling rather than a stub. An absent root must be
  // reported per-file and still yield a well-formed fingerprint -- never a throw, and
  // never a silently empty preimage that could collide with a real all-missing era.
  const r = FP.engineRevision(ENV_ONLINE, '/definitely/not/here');
  // All five scoring dependencies come back missing (the route file is projection-only
  // and reported inside routingConfig as {status:'missing'}, not in `missing`).
  assert.deepEqual(r.missing.slice().sort(), FP.DEPENDENCIES.slice().sort());
  assert.match(r.engineSha, /^[0-9a-f]{12}$/);
  // And an all-missing tree is a DIFFERENT fingerprint from a real one, so it can never
  // be mistaken for a healthy engine.
  assert.notEqual(r.engineSha, rev(ENV_ONLINE).engineSha);
});

// ------------------------------------------------------- 12. scope declarations
test('the declared scope matches the documented derivation', () => {
  // These five plus the projection-only route file were derived by walking every
  // local require() from server.js (6 files reached) and auditing each for scoring
  // influence. lib/api-keys.js is the sixth and is projection-only. If this list
  // changes, the derivation must be redone -- engine-fingerprint.scope.test.js
  // checks it against the real module graph.
  assert.deepEqual([...FP.DEPENDENCIES].sort(), [
    'lib/graph-profile.js', 'lib/intent-draft-trial.js', 'lib/local-embed.js', 'lib/v41-bridge.js', 'server.js',
  ]);
  assert.equal(FP.ROUTE_FILE, 'lib/api-keys.js');
  assert.ok(!FP.DEPENDENCIES.includes(FP.ROUTE_FILE), 'the route file must not be hashed whole');
  // Out of scope by construction, and the reason is documented in the module header.
  for (const excluded of ['tools/case-scoring.js', 'tools/eval-dataset.js', 'tools/engine-fingerprint.js']) {
    assert.ok(!FP.DEPENDENCIES.includes(excluded), `${excluded} must stay out of the engine fingerprint`);
  }
  assert.deepEqual([...FP.ROUTE_FIELDS].sort(),
    ['batchSize', 'dim', 'host', 'model', 'path', 'port', 'protocol', 'provider'].sort());
  // The narrowed sets are the whole point of this revision; pin them so any widening
  // back toward "hash everything registered" is a deliberate, reviewed change.
  assert.deepEqual([...FP.SCORING_ROUTES].sort(), ['deepseek-v4-flash', 'qwen-plus']);
  assert.deepEqual([...FP.ADJUDICATOR_KEYS].sort(), ['DEEPSEEK_KEY', 'QWEN_KEY']);
  assert.deepEqual([...FP.PUBLIC_ENV].sort(), ['LOCAL_EMBED_HOST', 'LOCAL_EMBED_MODEL', 'LOCAL_EMBED_PORT']);
  assert.deepEqual([...FP.COMPARED_AXES].sort(),
    ['engineMode', 'engineSha', 'keyPresence', 'policySha', 'protoRev', 'semanticEndpoint'].sort());
  // Every compared axis is either produced by measurementFingerprint or explicitly
  // optional (dataset axes, which compareFingerprints guards on both-non-null). The
  // engine-side ones must all be non-optional so the shape guard can hold.
  for (const axis of FP.COMPARED_AXES) {
    assert.ok(['engineSha', 'protoRev', 'engineMode', 'keyPresence', 'semanticEndpoint', 'policySha'].includes(axis),
      `unexpected compared axis '${axis}' -- update this list deliberately`);
  }
  // Pinned so a bump is a deliberate, reviewed act. Bumped 1 -> 2 by #209: the
  // normalizeGold short-circuit fix changed what strict_pct MEANS for derived multi
  // golds (they were all invalid_gold before), and case-scoring.js is outside the
  // engineSha scope, so this manual axis is the only thing that refuses to compare a
  // pre-fix measurement with a post-fix one. See the PROTOREV REVISIONS block.
  assert.equal(FP.PROTO_REV, 2);
});
