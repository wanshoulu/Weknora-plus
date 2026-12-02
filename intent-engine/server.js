#!/usr/bin/env node
/**
 * WeKnora graph intent-trial sidecar.
 * Wraps graph-builder's intent-draft-trial engine + V4.1 graph -> INTENT bridge
 * into a tiny zero-dependency HTTP service.
 *
 * POST /trial  body: { graph:{nodes,edges}, query, policy? }
 *   -> { status, intentCount, segments, ... }
 * GET  /health -> { ok:true }
 *
 * Query normalization: spoken prefixes ("我要还信用卡" -> "还信用卡") often
 * break the char-bigram similarity, so each variant is trialed and the best
 * result (highest top score) wins.
 */
'use strict';
const http = require('http');
const { runDraftIntentTrial } = require('./lib/intent-draft-trial');
const { localEmbedTexts } = require('./lib/local-embed');
const { toIntentDocument } = require('./lib/v41-bridge');

const PORT = Number(process.env.PORT || 18091);

// Spoken prefixes/fillers that carry no intent signal and hurt bigram recall.
const PREFIX_RE = /^(?:帮我|我要|我想|我需要|请|麻烦|麻烦帮我|请问|请帮我|我想要|我想问|我想查|帮我查|帮忙|给|把|替我|给我)+/;

function queryVariants(q) {
  const out = [q];
  let cur = q;
  for (let i = 0; i < 3; i++) {
    const stripped = cur.replace(PREFIX_RE, '').trim();
    if (!stripped || stripped === cur) break;
    out.push(stripped);
    cur = stripped;
  }
  return out;
}

function segmentTopScore(res) {
  let best = 0;
  for (const seg of res.segments || []) {
    for (const c of seg.candidates || []) {
      if (c.score > best) best = c.score;
    }
  }
  return best;
}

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
    if (req.method === 'POST' && req.url === '/trial') {
      const raw = await readBody(req);
      const body = JSON.parse(raw || '{}');
      const graph = body.graph || body.document;
      if (!graph || !Array.isArray(graph.nodes) || !Array.isArray(graph.edges)) {
        return send(res, 400, { error: 'ORG_GRAPH_TRIAL_GRAPH', message: 'graph.nodes / graph.edges required' });
      }
      const query = String(body.query || '').trim();
      if (!query) return send(res, 400, { error: 'ORG_GRAPH_TRIAL_QUERY', message: 'query required' });
      const doc = toIntentDocument(graph);
      const policy = body.policy || { strategy: 'rules', topK: 5 };

      // Trial every query variant; keep the result with the strongest top hit.
      let best = null;
      let bestScore = -1;
      for (const q of queryVariants(query)) {
        const r = await runDraftIntentTrial(doc, q, policy, { embed: localEmbedTexts });
        const s = segmentTopScore(r);
        if (s > bestScore) { best = r; bestScore = s; }
        // A matched verdict already won; no need to try more variants.
        if (best && best.status === 'matched' && s >= 70) break;
      }
      return send(res, 200, { success: true, data: { ...best, source_node_count: graph.nodes.length, intent_node_count: doc.nodes.length } });
    }
    return send(res, 404, { error: 'NOT_FOUND' });
  } catch (e) {
    return send(res, 500, { error: 'INTERNAL', message: String(e && e.message || e) });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log('[intent-engine] listening on 0.0.0.0:' + PORT);
});
