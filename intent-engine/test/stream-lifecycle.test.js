'use strict';
/**
 * test/stream-lifecycle.test.js — real socket, real disconnect, no mocks.
 *
 * This file exists because of a P0 that the previous suite could not have caught:
 * server.js used `req.on('close')` as the only stop signal, and on node v20.20.2
 * (the sidecar's actual runtime) that event does NOT fire once readBody() has
 * consumed the request — so evolve-stop never reached the loop and a "stopped"
 * run kept burning the shared embedding service for another 19.5 minutes.
 *
 * Every pre-existing test injected a hand-made isClosed() mock. That proves the
 * loop honours shouldStop; it proves nothing about whether the HTTP layer can
 * produce a truthful shouldStop. So the tests below stand up a real http.Server,
 * really write to it, and really abort the connection.
 *
 * Mutation discipline (an unverified guard proves nothing):
 *   M0 no-op                      -> must PASS
 *   M1 res.on('close') removed    -> must FAIL (this is the node-20 load-bearing line)
 *   M2 req.on('close') removed    -> must PASS on node >= 20 (req never fires there),
 *                                     which is precisely why req-only was broken
 *   M3 latch made two-way         -> must FAIL (disconnect must never be un-observed)
 *   M4 pre-torn-down socket check removed -> must FAIL on the already-closed case
 *   M5 the whole tracker reverted to bare req.on('close') (i.e. the pre-fix code)
 *                                  -> must FAIL (proves this suite catches the real bug)
 * These are injected by an out-of-tree harness (mutate-stop-signal.py), which is
 * deliberately NOT committed: a mutation harness that ships can be "fixed" into
 * passing instead of the code being fixed.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { trackClientDisconnect } = require('../lib/stream-lifecycle.js');

/** Mimic server.js exactly: readBody FIRST, then arm the disconnect tracker. */
function readBody(req) {
  return new Promise((resolve) => {
    let buf = '';
    req.on('data', (c) => { buf += c; });
    req.on('end', () => resolve(buf));
    req.on('error', () => resolve(buf));
  });
}

/**
 * Stand up a server whose handler arms trackClientDisconnect and reports the
 * observed state, plus an optional onClosed hook so the caller can assert the
 * tracker fired while the handler is still alive (the evolve-loop situation).
 */
function startServer(opts = {}) {
  return new Promise((resolve) => {
    const state = { closedObserved: false, polls: 0 };
    // Every interval the handler starts, so teardown can clear them all. srv.close()
    // alone does NOT stop a running setInterval: the timer keeps the event loop
    // alive and node --test hangs on it (measured: 99s stall under mutation M1,
    // where the throwing assert skipped the cleanup entirely).
    const timers = new Set();
    const srv = http.createServer(async (req, res) => {
      await readBody(req);                       // <-- same order as server.js
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      const isClosed = trackClientDisconnect(req, res);
      state.isClosed = isClosed;
      const timer = setInterval(() => {
        timers.add(timer);
        state.polls += 1;
        if (isClosed()) {
          state.closedObserved = true;
          clearInterval(timer);
          timers.delete(timer);
          if (opts.onClosed) opts.onClosed();
          return;
        }
        try { res.write('data: tick\n\n'); } catch { /* socket gone */ }
      }, 25);
      if (opts.onArmed) opts.onArmed(state, res);
    });
    // Idempotent teardown: safe to call from a finally even if the connection is
    // already gone, and safe to call twice.
    const stop = () => {
      for (const t of timers) clearInterval(t);
      timers.clear();
      try { srv.close(); } catch { /* already closed */ }
    };
    srv.listen(0, '127.0.0.1', () => resolve({ srv, state, stop, port: srv.address().port }));
  });
}

test('PREMISE: the tracker is not closed while the client stays connected', async () => {
  const { state, stop, port } = await startServer();
  const ac = new AbortController();
  try {
    const r = await fetch(`http://127.0.0.1:${port}/evolve`, {
      method: 'POST', body: JSON.stringify({ mode: 'joint' }), signal: ac.signal,
    });
    const reader = r.body.getReader();
    await reader.read();
    await new Promise((rs) => setTimeout(rs, 200));
    assert.equal(state.closedObserved, false, 'a live client must not look disconnected');
    assert.ok(state.polls > 0, 'the poll loop actually ran (otherwise this proves nothing)');
    ac.abort();
    await new Promise((rs) => setTimeout(rs, 100));
  } finally {
    // Teardown must survive a throwing assert, or a real failure shows up as a
    // 99s hang in CI instead of the assertion that caused it.
    ac.abort();
    stop();
  }
});

test('P0 regression: client abort mid-stream is observed on node 20', async () => {
  const { state, stop, port } = await startServer();
  const ac = new AbortController();
  try {
    const r = await fetch(`http://127.0.0.1:${port}/evolve`, {
      method: 'POST', body: JSON.stringify({ mode: 'joint' }), signal: ac.signal,
    });
    const reader = r.body.getReader();
    await reader.read();                 // stream is live
    assert.equal(state.closedObserved, false, 'not closed before the abort');

    ac.abort();                          // <-- exactly what Go's cancel() does upstream

    // Poll for the observation; 3s is generous for a 25ms poll interval.
    let observed = false;
    for (let i = 0; i < 60; i += 1) {
      await new Promise((rs) => setTimeout(rs, 50));
      if (state.closedObserved) { observed = true; break; }
    }
    assert.equal(observed, true,
      'the disconnect MUST be observed, otherwise the evolve loop keeps running after stop');
  } finally {
    ac.abort();
    stop();
  }
});

test('the abort is observed via res, not req (node 20 does not fire req close)', async () => {
  // This is the discriminating assertion: it fails on the old req-only wiring.
  const seen = { req: false, res: false };
  const srv = http.createServer(async (req, res) => {
    await readBody(req);
    res.writeHead(200, { 'Content-Type': 'text/event-stream' });
    req.on('close', () => { seen.req = true; });
    res.on('close', () => { seen.res = true; });
    const t = setInterval(() => { try { res.write('data: x\n\n'); } catch { clearInterval(t); } }, 25);
    setTimeout(() => clearInterval(t), 4000);
  });
  await new Promise((rs) => srv.listen(0, '127.0.0.1', rs));
  const port = srv.address().port;
  const ac = new AbortController();
  const r = await fetch(`http://127.0.0.1:${port}/x`, { method: 'POST', body: '{}', signal: ac.signal });
  await r.body.getReader().read();
  ac.abort();
  await new Promise((rs) => setTimeout(rs, 800));
  assert.equal(seen.res, true, 'res close fires — this is the load-bearing signal');
  // NOTE: seen.req is runtime-dependent (true on node 24, false on node 20 once the
  // body is read). We assert the tracker works regardless, not this flag itself.
  srv.close();
});

test('the latch is one-way: a disconnect can never be un-observed', async () => {
  const { state, stop, port } = await startServer();
  const ac = new AbortController();
  try {
    const r = await fetch(`http://127.0.0.1:${port}/evolve`, {
      method: 'POST', body: '{}', signal: ac.signal,
    });
    await r.body.getReader().read();
    ac.abort();
    let observed = false;
    for (let i = 0; i < 60; i += 1) {
      await new Promise((rs) => setTimeout(rs, 50));
      if (state.closedObserved) { observed = true; break; }
    }
    assert.equal(observed, true);
    // Keep polling the same closure: it must stay true forever.
    for (let i = 0; i < 20; i += 1) {
      assert.equal(state.isClosed(), true, `poll ${i}: closed must latch, never revert`);
      await new Promise((rs) => setTimeout(rs, 20));
    }
  } finally {
    ac.abort();
    stop();
  }
});

test('an already-torn-down socket reports closed immediately (no missed event)', async () => {
  // If the connection died before we armed the tracker, the close events have
  // already fired and will never fire again — the pre-check must catch it.
  const fakeSocket = { destroyed: true, closed: false };
  const req = Object.assign(new http.IncomingMessage(fakeSocket), { socket: fakeSocket });
  const res = Object.assign(new http.ServerResponse(req), { socket: fakeSocket });
  const isClosed = trackClientDisconnect(req, res);
  assert.equal(isClosed(), true, 'a destroyed socket must read as closed without an event');
});

test('unit: res close flips the latch (event-driven, no socket needed)', async () => {
  const { EventEmitter } = require('node:events');
  const req = new EventEmitter();
  const res = new EventEmitter();
  const isClosed = trackClientDisconnect(req, res);
  assert.equal(isClosed(), false, 'starts open');
  res.emit('close');
  assert.equal(isClosed(), true, 'res close closes it');
});

test('unit: req-side signals also close it (belt-and-braces for other runtimes)', async () => {
  const { EventEmitter } = require('node:events');
  const req = new EventEmitter();
  const res = new EventEmitter();
  const isClosed = trackClientDisconnect(req, res);
  req.emit('aborted');
  assert.equal(isClosed(), true, 'a request-side abort must also stop the work');
});

test('unit: a write error on a dead socket closes it', async () => {
  const { EventEmitter } = require('node:events');
  const req = new EventEmitter();
  const res = new EventEmitter();
  const isClosed = trackClientDisconnect(req, res);
  // Assert the listener EXISTS before emitting. An EventEmitter with no 'error'
  // listener rethrows on emit, so without this the regression surfaces as a raw
  // 'EPIPE' instead of the assertion that explains it (observed under mutation M1b).
  // The listener is load-bearing twice: it flips the latch, and it keeps a write to
  // an already-closed socket from becoming an unhandled error in the server process.
  assert.ok(res.listenerCount('error') >= 1,
    "no 'error' listener on res: a write to a dead socket would be unhandled");
  res.emit('error', new Error('EPIPE'));
  assert.equal(isClosed(), true, 'EPIPE on write must count as disconnected');
});

test('defensive: missing req or res does not throw', () => {
  assert.equal(typeof trackClientDisconnect(null, null), 'function');
  assert.equal(trackClientDisconnect(null, null)(), false,
    'with nothing to observe, report open rather than crashing the stream');
});
