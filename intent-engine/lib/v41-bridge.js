#!/usr/bin/env node
/**
 * WeKnora V4.1 functional graph (LEAF/CATEGORY/ROOT + scenes JSON string)
 * -> graph-builder intent-trial GraphDocument (INTENT nodes).
 * Validated against live test3 graph: 88 graph nodes -> 70 INTENT nodes.
 */
'use strict';

function parseScenes(raw) {
  const s = String(raw ?? '').trim();
  if (!s) return [];
  try { const a = JSON.parse(s); return Array.isArray(a) ? a : []; } catch { return []; }
}

function toIntentDocument(graphDoc) {
  const nodes = (graphDoc.nodes || []).map((n) => {
    const p = n.props || n.properties || {};
    const type = String(n.type || '').toUpperCase();
    if (type !== 'LEAF') return null;
    const scenes = parseScenes(p.scenes);
    const utterance_view = [];
    const intentTypes = new Set();
    const semantic_definition = {};
    for (const sc of scenes) {
      const rp = sc.retrieval_profile || {};
      (rp.aliases || []).forEach((a) => { if (a) utterance_view.push(String(a)); });
      const sd = sc.semantic_definition || {};
      if (sd.intentType) intentTypes.add(String(sd.intentType));
      Object.assign(semantic_definition, sd);
    }
    const title = String(p.title || n.name || n.id);
    utterance_view.push(title);
    (Array.isArray(p.scope_in) ? p.scope_in : []).forEach((x) => utterance_view.push(String(x)));
    const intent_type = intentTypes.size === 1 ? [...intentTypes][0]
      : (intentTypes.has('QUERY') ? 'QUERY' : [...intentTypes][0] || 'ASK');
    return {
      id: n.id,
      type: 'INTENT',
      properties: {
        name: title,
        intent_type,
        utterance_view: [...new Set(utterance_view)],
        scope_in: Array.isArray(p.scope_in) ? p.scope_in.map(String) : [],
        tb_object_name: String(p.domain || p.object || ''),
        description: String(semantic_definition.description || p.description || ''),
      },
    };
  }).filter(Boolean);
  return { nodes, edges: Array.isArray(graphDoc.edges) ? graphDoc.edges : [] };
}

module.exports = { toIntentDocument, parseScenes };
