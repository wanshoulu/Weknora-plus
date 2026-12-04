#!/usr/bin/env node
/**
 * WeKnora V4.1 functional graph (LEAF/CATEGORY/ROOT + scenes JSON string)
 * -> graph-builder intent-trial GraphDocument (INTENT nodes).
 * Validated against live test3 graph: 88 graph nodes -> 70 INTENT nodes.
 *
 * Fields this graph carries that are deliberately NOT mapped into the engine's
 * literal-recall inputs. Each was measured on 40 probe queries against the live
 * CCB graph (1811 intents) before being rejected:
 *
 *  - navigation_terms -> object_view: it is a menu path whose leading entries
 *    are domain-level ("信用卡", "信贷域"), so every leaf in a domain earns the
 *    same object-match bonus. Mean top1 score 61.1 -> 72.5 with 2 verdicts
 *    changed, one for the worse ("查看信用卡账单" lost 信用卡账户列表 to
 *    信用卡优惠). A signal that cannot separate intents inside a domain does
 *    not belong in the literal path.
 *  - business_objects -> tb_object_name: same defect, the values are domains
 *    (财富域/生活域/信贷域/转账域/权益域/工具域), not business objects. Mapping
 *    it made one transfer query credit 59 intents with "业务对象：转账域".
 *  - retrieval_profile.negativeExamples -> negative_view: wrong direction. These
 *    are the graph author's contrastive samples for sibling intents ("龙钱宝",
 *    "收益·aa4"), not exclusion boundaries. Mapping them changed no verdict on 9
 *    bare-generic-word queries where disambiguation was the whole point, and its
 *    only measurable effect was self-demotion: "龙钱宝2号持仓明细" matched at 100
 *    then fell to 73 because its own sample word "龙钱宝" tripped the -0.32
 *    exclusion penalty.
 *
 *  scope_out IS mapped: it is the field whose meaning matches the engine's
 *  exclusion boundary, and the graph carries it on 65 leafs.
 *
 * The consequence is honest: on this graph the literal path's business-object
 * signal stays at zero, because the source data has no business-object field.
 * That is a graph-data gap, not something a mapping can invent.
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
      // rp.negativeExamples is deliberately not read here; see the header.
      const sd = sc.semantic_definition || {};
      if (sd.intentType) intentTypes.add(String(sd.intentType));
      Object.assign(semantic_definition, sd);
    }
    const title = String(p.title || n.name || n.id);
    utterance_view.push(title);
    (Array.isArray(p.scope_in) ? p.scope_in : []).forEach((x) => utterance_view.push(String(x)));
    const intent_type = intentTypes.size === 1 ? [...intentTypes][0]
      : (intentTypes.has('QUERY') ? 'QUERY' : [...intentTypes][0] || 'ASK');
    // scope_out is the one exclusion-boundary field whose meaning matches the
    // engine's `negative` signal, so it is the only negative input mapped.
    // 65 leafs carry it; see the header for why negativeExamples is not mapped.
    const scope_out = (Array.isArray(p.scope_out) ? p.scope_out : []).map(String).filter(Boolean);
    // business_objects holds domains (财富域/生活域/信贷域/...), not business
    // objects. domain is display-and-prompt-only in the engine and never feeds
    // a score, so it is the correct home for it; putting it in tb_object_name
    // would have given every leaf in a domain the same object-match bonus.
    const business_objects = (Array.isArray(p.business_objects) ? p.business_objects : [])
      .map(String).filter(Boolean);
    return {
      id: n.id,
      type: 'INTENT',
      properties: {
        name: title,
        intent_type,
        utterance_view: [...new Set(utterance_view)],
        scope_in: Array.isArray(p.scope_in) ? p.scope_in.map(String) : [],
        scope_out: [...new Set(scope_out)],
        negative_view: [],
        domain: business_objects[0] || String(p.domain || ''),
        tb_object_name: String(p.object || ''),
        description: String(semantic_definition.description || p.description || ''),
      },
    };
  }).filter(Boolean);
  return { nodes, edges: Array.isArray(graphDoc.edges) ? graphDoc.edges : [] };
}

module.exports = { toIntentDocument, parseScenes };
