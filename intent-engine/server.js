#!/usr/bin/env node
/**
 * WeKnora graph intent-trial sidecar.
 * Wraps graph-builder's intent-draft-trial engine + V4.1 graph -> INTENT bridge
 * into a tiny zero-dependency HTTP service.
 *
 * POST /trial  body: { graph:{nodes,edges}, query, policy? }
 *   -> { status, intentCount, segments, ... }
 * POST /trial/stream  same body, NDJSON response:
 *   one {type:'stage', stage, state, ms, summary} line per pipeline path as it
 *   finishes (state 'running' when it begins), then one {type:'result',...} line
 *   carrying the identical payload /trial returns. Consumers that ignore the
 *   stage lines and read only the last line get the single-shot contract.
 * GET  /health -> { ok:true }
 *
 * #210 evolution endpoints (contracts live in tools/evolve-http.js, not here):
 * GET  /evolve/capabilities -> the search-space domains, so the frontend renders knob
 *   ranges / the 8 annotated graph actions / the 2 deterministically proposable ops /
 *   stop-reason wording from the backend instead of hardcoding a copy that drifts.
 * POST /evolve/dataset  body: { graph, graphProfile?, limits?, includeCases? }
 *   -> { digest, caseCount, byCategory, bySubcategory, summary, dataset? }
 *   The digest is echoed because it binds this question set to this graph version; the
 *   fingerprint era axis depends on it, and losing it loses comparability.
 * POST /evolve  body: { graph, mode, dataset, policy?, goal?, budget?, ... }
 *   -> SSE stream (NOT NDJSON). Frame prefix is "data: " WITH a space, matching
 *   audit-stream; the app's own SSE is "data:{" without one. Events: capabilities,
 *   accepted, baseline, generation, candidate, stage_switch, unproposable, budget,
 *   done, error, terminated. This sidecar holds no run registry (zero volume mounts),
 *   so the connection IS the run lifetime: closing it stops the run cooperatively.
 *
 * Query normalization: spoken prefixes ("我要还信用卡" -> "还信用卡") often
 * The engine normalize() already strips spoken prefixes so one call suffices.
 * (single-call contract aligned with the stock /trial consumer).
 */
'use strict';
const http = require('http');
const { runDraftIntentTrial } = require('./lib/intent-draft-trial');
const { localEmbedTexts } = require('./lib/local-embed');
const { toIntentDocument } = require('./lib/v41-bridge');
const { resolveGraphProfile } = require('./lib/graph-profile');
const EVOLVE = require('./tools/evolve-http.js');
// The disconnect tracker lives in its own module so the HTTP-layer wiring is covered
// by a real-socket test. Inlined, it is untestable by construction -- which is exactly
// how the req.on('close') P0 shipped: every test injected an isClosed() mock, so the
// suite proved the loop honours shouldStop and never proved server.js could produce a
// truthful one.
const { trackClientDisconnect } = require('./lib/stream-lifecycle.js');

const PORT = Number(process.env.PORT || 18091);


function readBody(req) {
  return new Promise((resolve, reject) => {
    let buf = '';
    req.on('data', (c) => {
      buf += c;
      if (buf.length > 32 * 1024 * 1024) { reject(new Error('body too large')); req.destroy(); }
    });
    req.on('end', () => resolve(buf));
    req.on('error', reject);
  });
}

/**
 * Open an SSE response. Chunked with Nagle off and buffering disabled at the proxy
 * layer: without all three, the OS or an intermediary batches small frames into one
 * packet and the caller sees every event at once -- the exact behaviour streaming
 * exists to replace (same three headers /trial/stream already needs).
 */
function sendSSEHeaders(res) {
  res.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-cache, no-transform',
    'X-Accel-Buffering': 'no',
    'Connection': 'keep-alive',
  });
  if (typeof res.socket?.setNoDelay === 'function') res.socket.setNoDelay(true);
  // A comment frame flushes headers immediately, so the caller's reader resolves before
  // the first measurement lands (a run can take minutes; a hanging promise is indistinguishable
  // from a dead endpoint).
  res.write(': connected\n\n');
}

function send(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(body) });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  try {
    if (req.method === 'GET' && (req.url === '/health' || req.url === '/')) {
      return send(res, 200, { ok: true, service: 'intent-engine', engine: 'draft_hybrid' });
    }
    // ---- #210: evolution capabilities (pure, no state, no I/O)
    if (req.method === 'GET' && (req.url === '/evolve/capabilities' || req.url.startsWith('/evolve/capabilities?'))) {
      return send(res, 200, EVOLVE.capabilities());
    }

    // ---- #210: derive the eval dataset from a graph
    if (req.method === 'POST' && req.url === '/evolve/dataset') {
      const body = JSON.parse((await readBody(req)) || '{}');
      const out = EVOLVE.deriveDataset(body);
      return send(res, out.status, out.ok ? out.body : { error: out.code, message: out.message });
    }

    // ---- #210: run an evolution, streaming progress
    if (req.method === 'POST' && req.url === '/evolve') {
      const body = JSON.parse((await readBody(req)) || '{}');
      // Validate BEFORE opening the stream: a rejected request must come back as a real
      // HTTP 4xx the Go proxy can surface, not as a 200 stream that opens and then dies.
      const preflight = EVOLVE.validateEvolveRequest(body);
      if (!preflight.ok) {
        return send(res, preflight.status, { error: preflight.code, message: preflight.message });
      }
      console.error(`[intent-engine] EVOLVE   mode=${body.mode} allowPaidModel=${body.allowPaidModel === true}`);

      sendSSEHeaders(res);
      // P0: arm on `res`, not `req`. readBody() above already consumed the request, and on
      // node 20 a fully-read IncomingMessage does not emit 'close' when the peer goes away,
      // so the loop never saw evolve-stop and ran to max_generations instead. Measured on
      // this runtime, not assumed: the host's node 24 does fire req 'close', which is why
      // the bug survived development.
      const isClosed = trackClientDisconnect(req, res);
      const out = await EVOLVE.runEvolveStream(body, {
        write: (frame) => { if (!isClosed()) res.write(frame); },
        // Client disconnect is the stop signal: the loop polls this before every vote, so
        // a closed tab stops burning engine calls instead of running to completion for
        // nobody. The run still terminates cleanly with stopReason 'user_stop'.
        isClosed,
        end: () => { if (!isClosed()) res.end(); },
      });
      if (!out.ok) {
        // HEADERS ARE ALREADY SENT at this point (createScorer can still refuse after the
        // pre-flight above, e.g. a dataset that derives but has no bridgeable leaf). An
        // HTTP status cannot follow, so the failure rides the same channel as the
        // successes and the consumer checks the frame rather than the status code -- the
        // same shape /trial/stream already uses for its post-header failures.
        if (!isClosed()) {
          res.write(`event: error\ndata: ${JSON.stringify({ type: 'error', code: out.code || 'EVOLVE_FAILED', message: out.message })}\n\n`);
          res.end();
        }
        console.error(`[intent-engine] EVOLVE   refused after stream opened: ${out.code}`);
        return;
      }
      if (!isClosed()) res.end();
      console.error(`[intent-engine] EVOLVE   done runId=${out.runId} status=${out.runStatus} stop=${out.stopReason}`);
      return;
    }

    if (req.method === 'POST' && (req.url === '/trial' || req.url === '/trial/stream')) {
      const streaming = req.url === '/trial/stream';
      const raw = await readBody(req);
      const body = JSON.parse(raw || '{}');
      const graph = body.graph || body.document;
      if (!graph || !Array.isArray(graph.nodes) || !Array.isArray(graph.edges)) {
        return send(res, 400, { error: 'ORG_GRAPH_TRIAL_GRAPH', message: 'graph.nodes / graph.edges required' });
      }
      const query = String(body.query || '').trim();
      if (!query) return send(res, 400, { error: 'ORG_GRAPH_TRIAL_QUERY', message: 'query required' });
      // Graph profile: how this graph's nodes should be read as trial
      // candidates. Absent (or bridge omitted) the V4.1 bridge runs and every
      // profile knob falls back to the INTENT defaults -- byte-identical to
      // the pre-profile behaviour for every existing caller.
      const profile = resolveGraphProfile(body.graphProfile);
      const doc = profile.bridge === 'raw'
        ? { nodes: graph.nodes, edges: graph.edges }
        : toIntentDocument(graph);
      const policy = body.policy || { strategy: 'rules', topK: 5 };
      // One access line per trial: endpoint, query head and policy. This is
      // what makes "is the engine being called once or twice per turn?"
      // answerable from `docker logs intent-engine` instead of from timing
      // arithmetic alone. On stderr so it survives a stdout redirect and shows
      // in container logs at any LOG_LEVEL of the Go app.
      console.error(`[intent-engine] ${streaming ? 'STREAM' : 'TRIAL  '} q="${query.slice(0, 30)}" strategy=${policy.strategy || '-'} match=${policy.matchThreshold ?? '-'} clarify=${policy.clarifyThreshold ?? '-'} nodes=${graph.nodes.length}`);

      // Single trial call, same contract as the graph-builder /trial
      // consumer: the engine's normalize() already strips spoken fillers.
      if (!streaming) {
        const result = await runDraftIntentTrial(doc, query, policy, { embed: localEmbedTexts, graphProfile: profile });
        return send(res, 200, { success: true, data: { ...result, source_node_count: graph.nodes.length, intent_node_count: doc.nodes.length } });
      }

      // Streaming variant: one NDJSON line per event. A "stage" line lands the
      // moment that path finishes, and a single "result" line carries the same
      // payload /trial returns, so a consumer that reads only the last line
      // gets exactly the single-shot contract. Chunked (no Content-Length) and
      // with Nagle off, otherwise the OS batches four 300-byte lines into one
      // packet and the caller sees everything at once -- the very behaviour
      // this endpoint exists to replace.
      res.writeHead(200, {
        'Content-Type': 'application/x-ndjson; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'X-Accel-Buffering': 'no',
        'Connection': 'keep-alive',
      });
      if (typeof res.socket?.setNoDelay === 'function') res.socket.setNoDelay(true);
      // Same P0 as /evolve: req-side 'close' does not fire on node 20 after the body is read.
      const isClosed = trackClientDisconnect(req, res);
      const emitLine = (obj) => {
        if (isClosed()) return;
        res.write(JSON.stringify(obj) + '\n');
      };
      try {
        const result = await runDraftIntentTrial(doc, query, policy, {
          embed: localEmbedTexts,
          graphProfile: profile,
          onStage: (event) => emitLine({ type: 'stage', ...event }),
        });
        emitLine({ type: 'result', success: true, data: { ...result, source_node_count: graph.nodes.length, intent_node_count: doc.nodes.length } });
      } catch (error) {
        // After headers are sent a status code cannot follow, so the failure
        // rides the same channel as the successes and the consumer checks
        // `success` rather than the HTTP status.
        emitLine({ type: 'result', success: false, error: 'INTERNAL', message: String(error && error.message || error) });
      }
      if (!isClosed()) res.end();
      return;
    }
    return send(res, 404, { error: 'NOT_FOUND' });
  } catch (e) {
    return send(res, 500, { error: 'INTERNAL', message: String(e && e.message || e) });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log('[intent-engine] listening on 0.0.0.0:' + PORT);
});
