'use strict';
/**
 * Scope-consistency guards for the engine fingerprint, run against the REAL tree.
 *
 * engine-fingerprint.test.js proves the module's LOGIC on a fake in-memory tree. This
 * file proves its SCOPE against reality, and it is the more important of the two: a
 * fingerprint whose declared dependency set silently drifts from the real module graph
 * is WORSE than no fingerprint, because it stamps history with a false "nothing changed"
 * while the thing that actually scores queries has moved. That can only be caught by
 * reading the real source, so unlike the offline suite this test touches disk.
 *
 * Every assertion here was first derived by probe-scope.js (2026-12-13) against the
 * running engine, so a first-run failure means genuine drift, not a wrong regex.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const FP = require('../tools/engine-fingerprint.js');

const ROOT = path.join(__dirname, '..');
const read = (rel) => fs.readFileSync(path.join(ROOT, rel), 'utf8');

// Fail loudly, never skip: this test is only meaningful in-repo, and a silent skip
// would let the scope guard rot unnoticed -- the exact failure it exists to prevent.
assert.ok(fs.existsSync(path.join(ROOT, 'server.js')),
  `engine root ${ROOT} has no server.js; the scope test must run inside intent-engine/`);

/** Walk every local require() from server.js and return engine-root-relative paths. */
function requireClosure(entryRel) {
  const seen = new Set();
  const stack = [path.join(ROOT, entryRel)];
  while (stack.length) {
    const f = stack.pop();
    if (seen.has(f)) continue;
    let src;
    try { src = fs.readFileSync(f, 'utf8'); } catch { continue; }
    seen.add(f);
    for (const m of src.matchAll(/require\(\s*['"]([^'"]+)['"]\s*\)/g)) {
      const spec = m[1];
      if (!spec.startsWith('.')) continue; // skip node builtins and packages
      const base = path.resolve(path.dirname(f), spec);
      const hit = [base, `${base}.js`, path.join(base, 'index.js')]
        .find((c) => { try { return fs.statSync(c).isFile(); } catch { return false; } });
      if (hit) stack.push(hit);
    }
  }
  return [...seen].map((f) => path.relative(ROOT, f).split(path.sep).join('/')).sort();
}

// ------------------------------------------------------- A. scope == real closure
test('the declared scope is EXACTLY the require-closure of the request path', () => {
  // Bidirectional, so neither a newly-required file nor a stale declaration can slip
  // through. If server.js starts requiring a new lib, this goes red and forces a
  // deliberate in/out decision instead of silently scoring on an incomplete preimage.
  //
  // TWO layers since #210: POST /evolve made server.js require tools/evolve-http.js, which
  // pulls the whole orchestration layer into the process closure. The engine layer is what
  // engineSha hashes; the orchestration layer is excluded on purpose (see the
  // ORCHESTRATION_EXCLUDED header in tools/engine-fingerprint.js). Both sets are asserted
  // EXACTLY -- so a file can move between the layers only by editing a frozen constant, and
  // an undeclared new file in EITHER layer turns this red.
  const closure = requireClosure('server.js');
  const engine = [...FP.DEPENDENCIES, FP.ROUTE_FILE].sort();
  const orchestration = [...FP.ORCHESTRATION_EXCLUDED].sort();
  // Third layer since #224: the transport helper server.js requires for the stop signal.
  const transport = [...FP.TRANSPORT_EXCLUDED].sort();
  assert.deepEqual(closure, [...engine, ...orchestration, ...transport].sort(),
    'scope drift: server.js closure != DEPENDENCIES + ROUTE_FILE + ORCHESTRATION_EXCLUDED '
    + `+ TRANSPORT_EXCLUDED. closure=${JSON.stringify(closure)} engine=${JSON.stringify(engine)} `
    + `orchestration=${JSON.stringify(orchestration)} transport=${JSON.stringify(transport)}`);
  // The three layers must stay mutually disjoint, or a file would be both hashed and
  // excluded -- which would make engineSha claim to cover something it does not.
  assert.deepEqual(engine.filter((f) => orchestration.includes(f)), [],
    'a file is in BOTH the engine scope and the orchestration exclusion');
  assert.deepEqual(engine.filter((f) => transport.includes(f)), [],
    'a file is in BOTH the engine scope and the transport exclusion');
  assert.deepEqual(orchestration.filter((f) => transport.includes(f)), [],
    'a file is in BOTH the orchestration and the transport exclusion');
  // The decision is pinned, so it can neither be silently promoted into the hash nor
  // silently dropped from the record. Non-vacuity: the layer must contain the real file.
  assert.ok(transport.includes('lib/stream-lifecycle.js'),
    'lib/stream-lifecycle.js left TRANSPORT_EXCLUDED -- redo the in/out decision deliberately');
  assert.ok(!FP.DEPENDENCIES.includes('lib/stream-lifecycle.js'),
    'lib/stream-lifecycle.js was promoted into engineSha: it cannot change a score');
  // The route file is reached but must be projection-only, never hashed whole.
  assert.ok(closure.includes(FP.ROUTE_FILE));
  assert.ok(!FP.DEPENDENCIES.includes(FP.ROUTE_FILE));
  for (const dep of FP.DEPENDENCIES) assert.ok(closure.includes(dep), `${dep} declared but not in closure`);
  // And the exclusion list must not rot: every name in it is a file that is really required.
  for (const f of orchestration) assert.ok(closure.includes(f), `${f} excluded but no longer in the closure -- stale entry`);
});

// ------------------------------------------- B. env reads are all classified
test('every process.env read by an in-scope file is explicitly classified', () => {
  // The union of env names read across the six files. Each must land in exactly one
  // bucket: PUBLIC_ENV (value tracked), FORBIDDEN_ENV (value never hashed), or the
  // EXPLAINED_UNTRACKED set below. An unclassified read is a fingerprint blind spot
  // waiting to happen -- a new env var someone added that nobody decided how to treat.
  // The orchestration layer is outside engineSha but INSIDE this audit: it runs in the
  // same process and reads the same environment, so an unclassified read there is the same
  // blind spot. Measured (probe210f): the only orchestration reads are LOCAL_EMBED_* in
  // tools/evolution-scorer.js and LOCAL_EMBED_HOST/QWEN_KEY in engine-fingerprint.js --
  // all already classified, because the scorer deliberately mirrors the engine's embed
  // configuration rather than inventing its own.
  const inScope = [...FP.DEPENDENCIES, FP.ROUTE_FILE, ...FP.ORCHESTRATION_EXCLUDED,
    ...FP.TRANSPORT_EXCLUDED];
  const reads = new Set();
  for (const f of inScope) {
    // A backtick before process.env means it is inside a doc comment (e.g. the literal
    // `process.env.X` in engine-fingerprint.js:312), not a real read.
    for (const m of read(f).matchAll(/(?<!`)process\.env\.([A-Z_0-9]+)/g)) reads.add(m[1]);
  }

  // AI_HARBOR_INTERNAL_URL is read (lib/api-keys.js:148,163) but deliberately NOT
  // tracked: it is a URL, not a secret, and it feeds only the two internal-gateway
  // routes that no scored query can reach (policy.model whitelist excludes them). So it
  // is neither a value we want nor a secret we must forbid -- it is intentionally inert.
  // Listing it here makes that a decision on the record rather than an omission.
  const EXPLAINED_UNTRACKED = new Set(['AI_HARBOR_INTERNAL_URL']);

  // NON-VACUITY: "no unclassified reads" is also what a guard that scanned nothing says.
  // Pin the scan to something only the orchestration layer provides -- tools/evolution-
  // scorer.js reads LOCAL_EMBED_TOKEN to talk to the local embedder -- so narrowing
  // inScope back to the engine layer turns this red instead of silently passing.
  const orchReads = new Set();
  for (const f of FP.ORCHESTRATION_EXCLUDED) {
    for (const m of read(f).matchAll(/(?<!`)process\.env\.([A-Z_0-9]+)/g)) orchReads.add(m[1]);
  }
  assert.ok(orchReads.has('LOCAL_EMBED_TOKEN'),
    'tools/evolution-scorer.js no longer reads LOCAL_EMBED_TOKEN -- the orchestration arm of '
    + 'this audit is vacuous (or the scorer stopped mirroring the engine embed config)');
  assert.ok(inScope.length === FP.DEPENDENCIES.length + 1 + FP.ORCHESTRATION_EXCLUDED.length
    + FP.TRANSPORT_EXCLUDED.length,
    `inScope covers ${inScope.length} files, expected engine + route + orchestration + transport`);

  const unclassified = [...reads].filter(
    (k) => !FP.PUBLIC_ENV.includes(k) && !FP.FORBIDDEN_ENV.includes(k) && !EXPLAINED_UNTRACKED.has(k),
  );
  assert.deepEqual(unclassified, [],
    `these env reads are neither PUBLIC_ENV, FORBIDDEN_ENV, nor explained-untracked: ${unclassified}`);

  // PUBLIC_ENV must be a SUBSET of what is actually read: a tracked var nobody reads is
  // a stale entry that would move the fingerprint on an env change that cannot matter.
  for (const k of FP.PUBLIC_ENV) {
    assert.ok(reads.has(k), `PUBLIC_ENV tracks '${k}' but no in-scope file reads it -- stale entry`);
  }
  // The two buckets must stay disjoint or the isolation guarantee is decorative.
  for (const k of FP.PUBLIC_ENV) {
    assert.ok(!FP.FORBIDDEN_ENV.includes(k), `${k} is both PUBLIC and FORBIDDEN`);
  }
  // And the concrete safety property: the three LOCAL_EMBED_* are public (they name the
  // endpoint), LOCAL_EMBED_TOKEN is forbidden (it authenticates it).
  assert.ok(FP.PUBLIC_ENV.includes('LOCAL_EMBED_HOST'));
  assert.ok(FP.FORBIDDEN_ENV.includes('LOCAL_EMBED_TOKEN'));
});

// ----------------------------------- C. LOCAL_EMBED_DEFAULTS drift guard
test('the hardcoded LOCAL_EMBED_DEFAULTS match the real lib/local-embed.js literals', () => {
  // The module mirrors lib/local-embed.js:7-9 so it can report the EFFECTIVE endpoint
  // when the container sets none of the three vars (it does not -- verified via
  // `docker exec intent-engine env`). A mirrored constant that drifts from its source is
  // a silent lie, so pin it to the source. lib/local-embed.js is ALSO hashed whole as a
  // dependency, so a default change there moves engineSha on its own; this assertion
  // additionally forces the mirror to be updated in the same commit.
  const src = read('lib/local-embed.js');
  const host = (src.match(/LOCAL_EMBED_HOST\s*\|\|\s*'([^']+)'/) || [])[1];
  const port = (src.match(/LOCAL_EMBED_PORT\s*\|\|\s*(\d+)/) || [])[1];
  const model = (src.match(/LOCAL_EMBED_MODEL\s*\|\|\s*'([^']+)'/) || [])[1];
  assert.equal(FP.LOCAL_EMBED_DEFAULTS.host, host, 'LOCAL_EMBED_DEFAULTS.host drifted from source');
  assert.equal(String(FP.LOCAL_EMBED_DEFAULTS.port), port, 'LOCAL_EMBED_DEFAULTS.port drifted from source');
  assert.equal(FP.LOCAL_EMBED_DEFAULTS.model, model, 'LOCAL_EMBED_DEFAULTS.model drifted from source');
});

// ------------------------------------- D. SCORING_ROUTES == modelRoute's ids
test('SCORING_ROUTES is exactly the route set modelRoute can select', () => {
  // modelRoute('auto') walks `const ids = model === 'auto' ? [...]` and returns the first
  // with a truthy key. If that array grows or shrinks, the projection scope must follow
  // -- a newly-selectable route left out would mean its endpoint could change undetected.
  const src = read('lib/intent-draft-trial.js');
  const idsLine = (src.match(/const ids = model === 'auto' \? \[([^\]]+)\]/) || [])[1];
  assert.ok(idsLine, 'could not locate the modelRoute auto-ids array; regex drifted from source');
  const realIds = [...idsLine.matchAll(/'([^']+)'/g)].map((m) => m[1]).sort();
  assert.deepEqual([...FP.SCORING_ROUTES].sort(), realIds,
    `SCORING_ROUTES ${JSON.stringify([...FP.SCORING_ROUTES].sort())} != modelRoute ids ${JSON.stringify(realIds)}`);
  // Every scored route must also be reachable through the policy.model whitelist, else
  // it is dead weight in the projection.
  const wlLine = (src.match(/model:\s*\[([^\]]+)\]\.includes\(p\.model\)/) || [])[1];
  const whitelist = wlLine ? [...wlLine.matchAll(/'([^']+)'/g)].map((m) => m[1]) : [];
  for (const r of FP.SCORING_ROUTES) {
    assert.ok(whitelist.includes(r), `SCORING_ROUTES '${r}' is not in the policy.model whitelist ${JSON.stringify(whitelist)}`);
  }
});

// ----------------------------- E. ADJUDICATOR_KEYS == getKey of scored routes
test('ADJUDICATOR_KEYS is exactly the union of the scored routes getKey env names', () => {
  // keyPresence hashes which adjudicator credentials are present, because modelRoute
  // takes the first scored route with a truthy getKey(). So the adjudicator keys must be
  // EXACTLY the env names behind SCORING_ROUTES' getKey closures -- no more (a key that
  // cannot decide a verdict would open false eras), no fewer (a missing one would let a
  // real adjudicator swap go undetected).
  const ak = read('lib/api-keys.js');
  const keyEnvFor = (routeName) => {
    // Isolate this route's block, then read the env names inside its getKey closure.
    const start = ak.indexOf(`'${routeName}':`);
    assert.ok(start >= 0, `route '${routeName}' not found in api-keys.js`);
    const block = ak.slice(start, start + 600);
    const getKey = (block.match(/getKey:\s*\(\)\s*=>\s*([\s\S]*?)(?:,\s*\n\s*(?:provider|dim|batchSize)|\n\s*\},)/) || [])[1] || '';
    return [...new Set([...getKey.matchAll(/process\.env\.([A-Z_0-9]+)/g)].map((m) => m[1]))].sort();
  };
  const expected = new Set();
  for (const r of FP.SCORING_ROUTES) for (const e of keyEnvFor(r)) expected.add(e);
  assert.deepEqual([...FP.ADJUDICATOR_KEYS].sort(), [...expected].sort(),
    `ADJUDICATOR_KEYS ${JSON.stringify([...FP.ADJUDICATOR_KEYS].sort())} != scored routes' key env ${JSON.stringify([...expected].sort())}`);
  // Values are still forbidden even though presence is tracked.
  for (const k of FP.ADJUDICATOR_KEYS) assert.ok(FP.FORBIDDEN_ENV.includes(k), `${k} adjudicates but its value is not forbidden`);
});

// ------------------------------------------- F. the narrowing is real, not vacuous
test('the registry holds more routes than SCORING_ROUTES, so the narrowing excludes something', () => {
  // Guards against the narrowing being a no-op that looks like a decision. If the
  // registry ever shrank to exactly the scored routes, this would go red and the
  // SCORING_ROUTES indirection could be reconsidered. Measured: 18 routes, 2 scored.
  const ak = read('lib/api-keys.js');
  const routeIds = [...ak.matchAll(/^\s{2}'([a-zA-Z0-9._-]+)':\s*\{/gm)].map((m) => m[1]);
  assert.ok(routeIds.length > FP.SCORING_ROUTES.length,
    `expected many registered routes to exclude, found only ${routeIds.length}`);
  const excluded = routeIds.filter((r) => !FP.SCORING_ROUTES.includes(r));
  assert.ok(excluded.length > 0, 'no routes are being excluded -- narrowing is vacuous');
  // text-embedding-v4 is the specific route the header argues is displaced by the
  // injected local embedder; assert it exists and is excluded, so that argument stays
  // anchored to a real route rather than a hypothetical one.
  assert.ok(routeIds.includes('text-embedding-v4'), 'text-embedding-v4 no longer registered; header argument is stale');
  assert.ok(!FP.SCORING_ROUTES.includes('text-embedding-v4'), 'text-embedding-v4 must stay out (displaced by localEmbedTexts)');
});

// ------------------------- H. the orchestration layer still reaches the whole engine
test('the excluded orchestration layer covers every hashed lib/ engine file', () => {
  // ORCHESTRATION_EXCLUDED keeps tools/ out of engineSha. That is only honest if the
  // evolution path still EXECUTES the hashed engine -- otherwise a run could be stamped
  // with an engineSha describing code it never ran, which is the exact silent-
  // comparability failure #209 chose in-process require() to prevent.
  //
  // Measured (probe210e): closure(tools/evolve-http.js) contains all four lib/ engine
  // files plus lib/api-keys.js, because tools/evolution-scorer.js requires
  // intent-draft-trial, v41-bridge, graph-profile and local-embed directly.
  const orchClosure = requireClosure('tools/evolve-http.js');
  const engineLibs = FP.DEPENDENCIES.filter((f) => f !== 'server.js');
  // NON-VACUITY: an emptied expectation makes every coverage check pass. All four lib/
  // engine files must be on the list, and the closure must contain them for real -- count
  // both directions so the assertion cannot degrade into "0 missing out of 0 expected".
  assert.equal(engineLibs.length, FP.DEPENDENCIES.length - 1,
    'the engine lib list changed shape; update this guard deliberately');
  assert.ok(engineLibs.length >= 4, `expected at least 4 hashed engine libs, got ${engineLibs.length}`);
  const missing = engineLibs.filter((f) => !orchClosure.includes(f));
  assert.deepEqual(missing, [],
    `the evolution path does not reach these hashed engine files: ${JSON.stringify(missing)}`);
  assert.ok(orchClosure.includes('lib/intent-draft-trial.js'),
    'the engine entry point itself must be reachable from /evolve');
  // The engine entry point scores a query the same way whichever route serves it, so the
  // closure from the engine must equal the engine part of the declaration (server.js and
  // lib/api-keys.js are reached from server.js, not from inside the engine entry).
  const fromEngine = requireClosure('lib/intent-draft-trial.js');
  assert.ok(fromEngine.includes('lib/api-keys.js'), 'model routes resolve through api-keys');
  assert.ok(!fromEngine.includes('server.js'), 'the HTTP shell is not part of the engine');
  // Non-vacuity: the exclusion list must actually exclude something.
  assert.ok(FP.ORCHESTRATION_EXCLUDED.length > 0, 'an empty exclusion list is not a decision');
  assert.ok(!orchClosure.includes('server.js'), 'the orchestration layer must not require the HTTP shell back');
});

// ------------------------------------------- G. live smoke test on the real tree
test('engineRevision computes cleanly against the real tree with no missing deps', () => {
  // Ties the offline logic to reality: run it for real, on the actual files, with the
  // actual container-ish env, and require a healthy result. This is the end-to-end proof
  // that the scope declared above is not just consistent on paper.
  const r = FP.engineRevision({ QWEN_KEY: 'present', DEEPSEEK_KEY: 'present' }, ROOT);
  assert.deepEqual(r.missing, [], `real tree reports missing deps: ${JSON.stringify(r.missing)}`);
  assert.match(r.engineSha, /^[0-9a-f]{12}$/, 'engineSha is not a 12-hex sha');
  assert.equal(r.engineMode, 'online');
  assert.deepEqual(r.keyPresence, { DEEPSEEK_KEY: true, QWEN_KEY: true });
  // The real container sets no LOCAL_EMBED_*, so the effective endpoint is the default.
  assert.equal(r.semanticEndpoint, `${FP.LOCAL_EMBED_DEFAULTS.host}:${FP.LOCAL_EMBED_DEFAULTS.port}/${FP.LOCAL_EMBED_DEFAULTS.model}`);
  // Determinism on the real tree too: two calls agree.
  assert.equal(r.engineSha, FP.engineRevision({ QWEN_KEY: 'present', DEEPSEEK_KEY: 'present' }, ROOT).engineSha);
  // Value-rotation invariance on the REAL tree (AC3, for real): change the key values,
  // sha holds; remove a key entirely, sha moves.
  assert.equal(
    FP.engineRevision({ QWEN_KEY: 'aaa', DEEPSEEK_KEY: 'bbb' }, ROOT).engineSha,
    FP.engineRevision({ QWEN_KEY: 'zzz', DEEPSEEK_KEY: 'yyy' }, ROOT).engineSha,
    'AC3 failed on the real tree: a credential rotation moved engineSha',
  );
  assert.notEqual(
    FP.engineRevision({ QWEN_KEY: 'aaa' }, ROOT).engineSha,
    FP.engineRevision({ QWEN_KEY: 'aaa', DEEPSEEK_KEY: 'bbb' }, ROOT).engineSha,
    'removing an adjudicator key must move engineSha on the real tree',
  );
});
