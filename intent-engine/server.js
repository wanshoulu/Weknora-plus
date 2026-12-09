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
      let closed = false;
      req.on('close', () => { closed = true; });
      const emitLine = (obj) => {
        if (closed) return;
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
      if (!closed) res.end();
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
