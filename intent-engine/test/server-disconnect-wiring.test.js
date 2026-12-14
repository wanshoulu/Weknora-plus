'use strict';
/**
 * test/server-disconnect-wiring.test.js — proves server.js ARMS the tracker.
 *
 * WHY THIS FILE EXISTS (the blind spot it closes)
 * test/stream-lifecycle.test.js proves lib/stream-lifecycle.js is HONEST on a real
 * socket: arm it, abort the peer, the latch flips. That is necessary but not
 * sufficient. Nothing in it constrains server.js. Revert either streaming route to
 * the pre-fix `let closed = false; req.on('close', ...)` and all nine tests still
 * pass green, because they exercise the module through their own hand-built server,
 * never the production one. The P0 this fix addresses lived in server.js, so a
 * regression suite that cannot see server.js does not guard the regression.
 *
 * This guard therefore reads the REAL server.js from disk and asserts the wiring,
 * the same way test/engine-fingerprint.scope.test.js asserts scope against the real
 * module graph. It is static by necessity: server.js calls listen() at module load
 * and exports nothing, so it cannot be required without binding a port and needing
 * the container's environment. The behavioural half — a real stop reaching a real
 * loop on the deployed sidecar — is proven out-of-suite in the E2E run, because it
 * needs the live embedding service and a multi-minute evolve run.
 *
 * WHAT WOULD MAKE THIS TEST WRONG
 * A regex guard that silently matches nothing is worse than no guard: it reports
 * "no bare req.on('close') survived" while checking nothing. So every negative
 * assertion here is pinned by a positive control on the SAME scanner — readBody()
 * really does call req.on('data') and req.on('end') in executable code, and the
 * file really does still contain a COMMENT mentioning req.on('close'). If the
 * comment-stripper over-strips, the data/end control goes red; if it under-strips,
 * the close assertion goes red. Neither failure mode can hide.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const ROOT = path.join(__dirname, '..');
const SERVER = path.join(ROOT, 'server.js');

// Fail loudly, never skip: this test is only meaningful in-repo, and a silent skip
// would let the wiring guard rot unnoticed -- the exact failure it exists to prevent.
assert.ok(fs.existsSync(SERVER),
  `${ROOT} has no server.js; the wiring test must run inside intent-engine/`);

const SRC = fs.readFileSync(SERVER, 'utf8');
const LINES = SRC.split('\n');

/**
 * Drop comment-only lines so a documented mention of the old bug is not mistaken for
 * executable code. Line-granular on purpose: a naive `//`-to-EOL strip would corrupt
 * every 'http://...' URL literal in the file and turn real code into non-code.
 * A line counts as a comment when its first non-whitespace characters are //, * or /*.
 */
function isCommentLine(line) {
  const t = line.trimStart();
  return t.startsWith('//') || t.startsWith('*') || t.startsWith('/*');
}
const CODE_LINES = LINES.filter((l) => !isCommentLine(l));
const CODE = CODE_LINES.join('\n');

/** Count non-overlapping literal occurrences (no regex escaping footguns). */
function countLiteral(hay, needle) {
  let n = 0;
  let i = hay.indexOf(needle);
  while (i >= 0) { n += 1; i = hay.indexOf(needle, i + needle.length); }
  return n;
}

const TRACKER = 'trackClientDisconnect(req, res)';

/**
 * Slice between two anchors, then drop comment-only lines. Anchoring happens on the
 * raw source (comments are legitimate landmarks) but every assertion below runs on
 * executable code only, so a region that merely DISCUSSES the pre-fix `closed` flag
 * cannot be mistaken for one that still uses it. Whole-line stripping preserves
 * relative order, which the ordering assertions depend on.
 */
function regionBetween(startAnchor, endAnchor, name) {
  const s = SRC.indexOf(startAnchor);
  assert.ok(s >= 0, `${name}: start anchor ${JSON.stringify(startAnchor)} not found -- route dispatch drifted`);
  const e = SRC.indexOf(endAnchor, s + startAnchor.length);
  assert.ok(e > s, `${name}: end anchor ${JSON.stringify(endAnchor)} not found after the start anchor`);
  const code = SRC.slice(s, e).split('\n').filter((l) => !isCommentLine(l)).join('\n');
  assert.ok(code.trim().length > 0, `${name}: the region is empty once comments are stripped`);
  return code;
}

// /trial and /trial/stream share one dispatch block: readBody(req) and the graph
// validation happen BEFORE the `streaming` branch splits. Anchor the streaming region
// at that split, so it contains the NDJSON header write and the arm site while
// excluding the single-shot path. readBody ordering is therefore asserted against the
// whole file for this route (see the ordering test), not against the region.
const R_EVOLVE = regionBetween("req.url === '/evolve') {", "req.url === '/trial'", 'POST /evolve');
const R_TRIAL = regionBetween('if (!streaming) {', 'return send(res, 404', 'POST /trial/stream');

// ------------------------------------------------ 0. the scanner is not vacuous
test('PREMISE: the comment filter sees real code and real comments (scanner non-vacuity)', () => {
  // POSITIVE CONTROL, and the whole reason the negative assertions below mean
  // something. readBody() registers req.on('data') and req.on('end') in executable
  // code. If isCommentLine() over-stripped, these would vanish and the guard's
  // "no bare req.on('close')" claim would be vacuously true.
  assert.ok(CODE_LINES.length > 100,
    `only ${CODE_LINES.length} executable lines survived the comment filter -- it is over-stripping`);
  assert.ok(countLiteral(CODE, "req.on('data'") >= 1,
    "readBody's req.on('data') is not visible as executable code -- the scanner is broken");
  assert.ok(countLiteral(CODE, "req.on('end'") >= 1,
    "readBody's req.on('end') is not visible as executable code -- the scanner is broken");

  // The opposite direction: the file DOES still mention req.on('close'), in the
  // comment that records why the P0 shipped. So a scanner that stripped nothing would
  // see it as code and go red. Comment and code are genuinely distinguished here,
  // not by luck.
  assert.ok(countLiteral(SRC, "req.on('close'") >= 1,
    'the documented mention of req.on(\'close\') is gone -- rewrite the header that explains the P0');
  assert.equal(countLiteral(CODE, "req.on('close'"), 0,
    'req.on(\'close\') appears in EXECUTABLE code: the comment filter is under-stripping, '
    + 'or the pre-fix wiring was reintroduced (see the assertions below for which)');
});

// ------------------------------------------- 1. both streaming routes arm it
test('server.js arms trackClientDisconnect on exactly the two streaming routes', () => {
  // Per-region, not per-file. A whole-file count of 2 would also pass if both calls
  // sat inside /evolve and /trial/stream armed nothing at all -- the exact half-fix
  // that would leave the second P0 site (reported alongside the first) unguarded.
  assert.equal(countLiteral(R_EVOLVE, TRACKER), 1,
    'POST /evolve does not arm the tracker exactly once');
  assert.equal(countLiteral(R_TRIAL, TRACKER), 1,
    'POST /trial/stream does not arm the tracker exactly once');
  assert.equal(countLiteral(SRC, TRACKER), 2,
    'a third arming site appeared; decide deliberately whether it is a streaming route');

  // The import must be real, or both regions would be calling an undefined symbol
  // that happens to appear in a string.
  assert.equal(countLiteral(SRC, "require('./lib/stream-lifecycle.js')"), 1,
    'stream-lifecycle.js is not required exactly once by server.js');
});

// ------------------------- 2. the latch it produces is what the loop consumes
test('each route polls the returned closure and keeps no stale local flag', () => {
  for (const [name, region] of [['/evolve', R_EVOLVE], ['/trial/stream', R_TRIAL]]) {
    // The binding must be named isClosed and actually POLLED. Arming the tracker and
    // then never calling it is indistinguishable, at runtime, from not arming it.
    assert.ok(/const isClosed = trackClientDisconnect\(req, res\);/.test(region),
      `${name}: the tracker's return value is not bound to isClosed`);
    assert.ok(countLiteral(region, 'isClosed()') >= 1,
      `${name}: isClosed is never polled, so the armed latch controls nothing`);
    // And the pre-fix local flag must be gone. `closed` was the variable that never
    // flipped on node 20; a surviving `if (!closed)` is the bug, not a style choice.
    assert.ok(!/\bif \(!?closed\b/.test(region),
      `${name}: a stale \`closed\` flag still gates the stream -- that is the P0 shape`);
    assert.ok(!/\breq\.on\('close'/.test(region),
      `${name}: req.on('close') is back as the disconnect signal; it does not fire on node 20`);
  }
});

// ------------------------------- 3. arming order is load-bearing, not incidental
test('the tracker is armed after the body is read and the headers are sent', () => {
  // This ordering is the substance of the bug, so pin it. readBody() consumes the
  // request stream, which is precisely why a req-side 'close' can never fire
  // afterwards on node 20; and res must already be a live ServerResponse for its
  // 'close' to mean "the peer went away" rather than "we finished".
  //
  // The two routes differ in where the body is read, so each is checked on its own
  // terms rather than forced through one helper that would mis-slice one of them.

  // /evolve: readBody, sendSSEHeaders and the arm all sit inside one route block.
  {
    const body = R_EVOLVE.indexOf('readBody(req)');
    const headers = R_EVOLVE.indexOf('sendSSEHeaders(res)');
    const arm = R_EVOLVE.indexOf(TRACKER);
    assert.ok(body >= 0 && headers >= 0 && arm >= 0, '/evolve: an ordering landmark is missing');
    assert.ok(body < arm, '/evolve: the tracker is armed BEFORE the body is read');
    assert.ok(headers < arm, '/evolve: the tracker is armed BEFORE the SSE headers are sent');
  }

  // /trial/stream: readBody happens in the shared /trial dispatch block that PRECEDES
  // the streaming region, so assert it against the whole file's ordering, and assert
  // the header-then-arm ordering within the region.
  {
    const arm = R_TRIAL.indexOf(TRACKER);
    const headerWrite = R_TRIAL.indexOf('res.writeHead(200');
    assert.ok(arm >= 0 && headerWrite >= 0, '/trial/stream: an ordering landmark is missing');
    assert.ok(headerWrite < arm,
      '/trial/stream: the tracker is armed BEFORE the NDJSON response headers are sent');
    // readBody(req) is shared with the single-shot path and must precede this region.
    const bodyAbs = SRC.indexOf('readBody(req)');
    const armAbs = SRC.indexOf(TRACKER, SRC.indexOf("'Content-Type': 'application/x-ndjson"));
    assert.ok(bodyAbs >= 0 && armAbs >= 0, '/trial/stream: body-read or arm site not located');
    assert.ok(bodyAbs < armAbs, '/trial/stream: the tracker is armed BEFORE the body is read');
  }
});

// --------------------------- 4. no other route may rely on a request-side signal
test('no executable request-side disconnect listener survives anywhere in server.js', () => {
  // Whole-file, executable-only. 'aborted' is the deprecated spelling of the same
  // broken signal and is equally unable to fire after the body has been consumed.
  for (const sig of ["req.on('close'", "req.on('aborted'"]) {
    assert.equal(countLiteral(CODE, sig), 0,
      `${sig} survives in executable code somewhere in server.js: it is not a stop signal on node 20`);
  }
  // Non-vacuity again, from the other side: the file is not empty of req listeners,
  // so the zero above is a real result about close/aborted and not about req.on().
  assert.ok(countLiteral(CODE, 'req.on(') >= 3,
    'server.js registers almost no request listeners -- this assertion has stopped testing anything');
  // And res-side listeners are legitimately absent from server.js: they live in the
  // module, which is where the real-socket tests cover them. A res.on('close') pasted
  // back into server.js would be a second, untested copy of the same decision.
  assert.equal(countLiteral(CODE, "res.on('close'"), 0,
    "res.on('close') was inlined into server.js; keep the wiring in lib/stream-lifecycle.js where it is tested");
});

// --------------------------------------- 5. the module it wires to really exports it
test('the wired symbol is the one lib/stream-lifecycle.js exports', () => {
  // Guards the seam between the two files. A rename on either side would leave
  // server.js requiring a symbol that no longer exists, and only this catches it
  // without booting the process.
  const mod = require('../lib/stream-lifecycle.js');
  assert.equal(typeof mod.trackClientDisconnect, 'function',
    'lib/stream-lifecycle.js no longer exports trackClientDisconnect');
  const exported = Object.keys(mod).sort();
  assert.deepEqual(exported, ['trackClientDisconnect'],
    `the module's export surface changed (${exported}); server.js destructures exactly one name`);
  assert.equal(mod.trackClientDisconnect.length, 2,
    'trackClientDisconnect no longer takes (req, res) -- the call sites would be passing the wrong shape');
});
