'use strict';
/**
 * stream-lifecycle.js — the ONE place that decides "did the client go away?".
 *
 * Why this file exists (P0, found 2026-12-14):
 *   server.js used `req.on('close', ...)` as the sole stop signal for /evolve and
 *   /trial/stream. But `readBody(req)` has already consumed the request stream by
 *   then, and on the sidecar's actual runtime (node v20.20.2, FROM node:20-alpine)
 *   a fully-read IncomingMessage does NOT emit 'close' when the peer disconnects.
 *   Measured, not assumed — the same harness on the host's node v24.11.1 DOES fire,
 *   which is exactly why this survived development:
 *
 *     node v20.20.2 (container) -> { reqClose:false, resClose:true }
 *     node v24.11.1 (host)      -> { reqClose:true,  resClose:true }
 *
 *   Consequence: the Go proxy's evolve-stop cancels the upstream SSE and records
 *   `stopped/user_stop`, but the sidecar loop never saw the disconnect and kept
 *   burning the shared single-threaded embedding service until it hit
 *   max_generations. One observed run kept going 19.5 minutes after being stopped.
 *   Worse, the UI rendered the backend's stop_explain verbatim, so the user was
 *   told the loop "detected the disconnect and stopped cooperatively" — a claim
 *   that was false at runtime.
 *
 *   `res` is the correct object: ServerResponse emits 'close' both on normal
 *   completion and when the underlying connection terminates early.
 *
 * Testability rule (why this is a module and not an inline closure):
 *   The old wiring was UNTESTABLE BY CONSTRUCTION — every existing test injected a
 *   hand-made `isClosed()` mock, so the suite proved "the loop honours shouldStop"
 *   while proving nothing about whether server.js could ever produce a truthful
 *   shouldStop. Cross-layer contracts like disconnect->stop need a real socket and
 *   a real abort; that requires the wiring to be requirable. See
 *   test/stream-lifecycle.test.js.
 */

/**
 * Track client disconnect for a streaming response.
 *
 * @param {import('http').IncomingMessage} req
 * @param {import('http').ServerResponse}  res
 * @returns {() => boolean} isClosed — true once the client is gone. Safe to poll
 *          from a loop; allocates nothing per call.
 *
 * Both objects are armed deliberately. `res` is the one that actually fires on
 * node 20 (see above); `req`/`aborted`/`error` are kept as belt-and-braces for
 * runtimes and proxy behaviours that signal on the request side instead. Latching
 * is one-way: once closed, always closed — a disconnect must never be un-observed,
 * because the consumer's whole purpose is to stop doing work.
 */
function trackClientDisconnect(req, res) {
  let closed = false;
  const mark = () => { closed = true; };

  // The load-bearing one on node 20.
  if (res && typeof res.on === 'function') {
    res.on('close', mark);
    // 'error' is load-bearing twice. As a latch: a write to a socket the peer
    // already closed surfaces here before 'close' does. As a guard: without an
    // 'error' listener, that same write makes the EventEmitter throw, so the
    // streaming loop would die on an unhandled error instead of stopping cleanly.
    res.on('error', mark);
  }
  // Kept for runtimes that signal request-side, and for pre-header aborts where
  // `res` may not have been wired up yet.
  if (req && typeof req.on === 'function') {
    req.on('close', mark);
    req.on('aborted', mark);
    req.on('error', mark);
  }

  // A socket already torn down before we were called must not be missed: the
  // 'close' events have fired and will not fire again.
  if (res && res.writableEnded) closed = true;
  if (res && res.destroyed) closed = true;
  const sock = (req && req.socket) || (res && res.socket);
  if (sock && (sock.destroyed || sock.closed)) closed = true;

  return function isClosed() {
    return closed;
  };
}

module.exports = { trackClientDisconnect };
