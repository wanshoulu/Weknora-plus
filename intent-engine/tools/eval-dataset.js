'use strict';
/**
 * Eval-dataset deriver — deterministically turn a graph draft into an intent
 * evaluation set. Pure addition: it READS the engine's exported predicates
 * (splitQuery / isBareTopicQuery) to pre-flight each expectation, but never
 * touches the scoring path. Nothing here changes how a query is judged; it only
 * decides what the graph SAYS the judgement should be.
 *
 * Provenance: the derivation rules are adapted from graph-builder's
 * tools/eval-dataset-tools.js (5 categories, digest-bound to the graph), but
 * that file assumes a schema this graph does not have. Measured on 223-graph
 * (77 LEAF) before writing a single expectation:
 *
 *   scope_out          0/77 leaves carry it  -> declared_scope_conflict and
 *                                              BOUNDARY/out_of_scope have NO
 *                                              in-graph source to derive from.
 *   acts_on_object     edge type absent       -> ASK+DO / QUERY+CHANGE multi
 *   intent_type        QUERY on 77/77          intent pairing is underivable.
 *   /trial history     body is {graph,query}   -> INTENT_SWITCH needs multi-turn
 *                                              state the endpoint cannot take.
 *   scope_in[0]        mostly category words   -> upstream's SINGLE query source
 *                        ("账户管理" on 14 leaves) would manufacture ambiguity.
 *
 * So this deriver emits the three categories the data can actually support and
 * records the other two as skipped WITH THE REASON, rather than inventing a
 * word list to fill the gap. A skipped category is honest; a fabricated one
 * teaches the optimizer to chase a defect that does not exist.
 *
 * Expectation satisfiability is pre-flighted, not assumed. decide() refuses to
 * MATCH a query that names a topic but no action ("月度账单", normalize()<=6 and
 * inferAction()=='') — it clarifies instead, and that clarification is the
 * CORRECT behaviour, not a miss. 20/77 titles and 11/24 shared surfaces are
 * such bare topics. Deriving them as `matched` would bake in a permanent ~26%
 * failure rate and point the whole evolution loop at the bare-topic branch.
 * They are therefore derived as their own subcategory whose expectation IS
 * `clarify`, and the predicate is shared with the engine (isBareTopicQuery) so
 * the two can never disagree about which side of the line a query falls on.
 *
 * Categories emitted:
 *   SINGLE_INTENT    one per leaf (full coverage). subcategory `direct` expects
 *                    resolution:intent; subcategory `bare_topic` expects
 *                    resolution:clarify (engine's correct refusal to guess).
 *   MULTI_INTENT     two sibling leaves joined by a connective. Pre-flighted
 *                    through splitQuery: a pair the engine cannot segment, or
 *                    whose segments are bare topics, is dropped (the QUERY would
 *                    be malformed, not the engine wrong) and counted in skipped.
 *   AMBIGUOUS_INTENT one utterance declared by >1 leaf. subcategory splits on
 *                    owner count vs topK (over_capacity cannot reach coverage 1
 *                    under a 5-row shortlist) and on bare-topic clarification.
 *   INTENT_SWITCH    skipped: /trial takes no turn history.
 *   BOUNDARY         skipped: scope_out is empty on every leaf.
 *
 * digest = sha256(canonicalJson(nodes+edges)) over the RAW draft, so any graph
 * edit invalidates every dataset bound to the old version.
 */

const fs = require('node:fs');
const crypto = require('node:crypto');
const { toIntentDocument } = require('../lib/v41-bridge.js');
const {
  splitQuery, isBareTopicQuery, resolveGraphProfile, DEFAULT_POLICY,
} = require('../lib/intent-draft-trial.js');

const DATASET_ID = 'weknora-intent-eval-v1';
// Every connective here is one splitQuery's normalization regex rewrites to a
// separator (然后再|然后|顺便|另外|接着|并且|同时). A lone 再/之后 is NOT in that
// list, so "A，再B" segments as ["A","再B"] — the adverb sticks to the second
// clause and pollutes the recall for leaf B. Using only the fully-consumed
// words keeps every derived segment equal to the leaf title it came from, so a
// MULTI case's segments line up with its expected steps for attribution.
const CONNECTIVES = ['，然后', '，顺便', '，另外', '，接着', '，并且', '，同时'];
const DEFAULT_LIMITS = Object.freeze({
  multiPerGroup: 10,    // max sibling pairs kept per parent group, after pre-flight
  multiMax: 80,         // global cap so one 18-leaf group cannot dominate
  positiveUtterances: 6,
});

class EvalDatasetError extends Error {
  constructor(code, message, status = 400) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

function canonicalJson(value) {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  if (value && typeof value === 'object') {
    return `{${Object.keys(value).sort().map((k) => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
  }
  return JSON.stringify(value);
}

function digest(value) {
  return `sha256:${crypto.createHash('sha256').update(canonicalJson(value)).digest('hex')}`;
}

function uniqueStrings(values) {
  return [...new Set((values || []).filter((v) => typeof v === 'string' && v.trim()).map((v) => v.trim()))];
}

function assertGraphDoc(doc) {
  if (!doc || !Array.isArray(doc.nodes) || !Array.isArray(doc.edges)) {
    throw new EvalDatasetError('EVAL_GRAPH_INVALID', 'graph doc must carry nodes[] and edges[]');
  }
  if (!doc.nodes.length) throw new EvalDatasetError('EVAL_GRAPH_EMPTY', 'graph has no nodes');
}

/**
 * Compact overview for an LLM/MCP caller: binding, leaf stats, the derivation
 * signals that decide what CAN be derived, and the categories that will be
 * skipped with the reason. Never the full case list (context safety).
 */
function buildScaffold(graphDoc, options) {
  assertGraphDoc(graphDoc);
  const opts = options || {};
  const profile = resolveGraphProfile(opts.graphProfile);
  const topK = Number(opts.topK) || DEFAULT_POLICY.topK;
  const bridged = toIntentDocument(graphDoc);
  const leaves = bridged.nodes;

  const owners = new Map();
  for (const n of leaves) {
    for (const u of uniqueStrings(n.properties.utterance_view)) {
      if (!owners.has(u)) owners.set(u, []);
      owners.get(u).push(n.id);
    }
  }
  const shared = [...owners.entries()].filter(([, ids]) => ids.length > 1);
  const parentOf = new Map();
  for (const e of graphDoc.edges) if (e.type === 'has_child') parentOf.set(e.target, e.source);
  const groups = new Map();
  for (const n of leaves) {
    const p = parentOf.get(n.id) || '(root)';
    if (!groups.has(p)) groups.set(p, []);
    groups.get(p).push(n.id);
  }
  const siblingGroups = [...groups.values()].filter((m) => m.length >= 2);
  const scopeOutLeaves = leaves.filter((n) => uniqueStrings(n.properties.scope_out).length).length;
  const bareTitles = leaves.filter((n) => isBareTopicQuery(n.properties.name, profile)).length;
  const edgeTypes = {};
  for (const e of graphDoc.edges) edgeTypes[e.type] = (edgeTypes[e.type] || 0) + 1;

  return {
    graph: { digest: digest({ nodes: graphDoc.nodes, edges: graphDoc.edges }), stats: { nodes: graphDoc.nodes.length, edges: graphDoc.edges.length, leaves: leaves.length }, edgeTypes },
    leaves: { total: leaves.length, bareTopicTitles: bareTitles, withScopeOut: scopeOutLeaves },
    signals: {
      sharedSurfaces: shared.length,
      sharedOverCapacity: shared.filter(([, ids]) => ids.length > topK).length,
      siblingGroups: siblingGroups.length,
      topK,
    },
    derivation: {
      datasetId: DATASET_ID,
      categories: ['SINGLE_INTENT', 'MULTI_INTENT', 'AMBIGUOUS_INTENT'],
      skipped: [
        { category: 'INTENT_SWITCH', reason: '/trial 入参无多轮 history，引擎不支持轮次切换评测' },
        { category: 'BOUNDARY', reason: scopeOutLeaves ? 'scope_out 存在但未派生' : 'scope_out 在全部叶子上为空，无 in-graph 超范围声明可派生' },
      ],
      utteranceSource: 'title/aliases/scope_in 原文；MULTI 仅用连接词语法，无意图专属词表',
    },
  };
}

/**
 * Derive every case the graph can support, pre-flighting each expectation.
 * Returns { cases, skipped } where skipped carries per-rule drop counts so a
 * thin MULTI/AMBIGUOUS set is explained by the data, not silently under-filled.
 */
function buildCases(graphDoc, options) {
  const opts = options || {};
  const limits = { ...DEFAULT_LIMITS, ...(opts.limits || {}) };
  const profile = resolveGraphProfile(opts.graphProfile);
  const topK = Number(opts.topK) || DEFAULT_POLICY.topK;
  const bridged = toIntentDocument(graphDoc);
  const leaves = bridged.nodes.slice().sort((a, b) => a.id.localeCompare(b.id));

  const cases = [];
  const usedIds = new Set();
  const push = (item) => { if (!usedIds.has(item.caseId)) { usedIds.add(item.caseId); cases.push(item); } };
  const skipped = {
    multiNotSegmentable: 0, multiBareSegment: 0,
    boundaryNoScopeOut: 0, switchNoTurnHistory: 0,
  };

  // ---- SINGLE_INTENT: full leaf coverage, split by the bare-topic line ----
  for (const n of leaves) {
    const title = n.properties.name;
    const utterances = uniqueStrings(n.properties.utterance_view);
    const bare = isBareTopicQuery(title, profile);
    push({
      caseId: `single:${n.id}`,
      category: 'SINGLE_INTENT',
      subcategory: bare ? 'bare_topic' : 'direct',
      query: title,
      turns: [title],
      intentId: n.id,
      positiveUtterances: utterances.slice(0, limits.positiveUtterances),
      expected: bare
        // A bare topic SHOULD clarify: the engine cannot tell read/ask/operate
        // from the noun alone, and guessing would be the real defect.
        ? { resolution: 'clarify', reason: 'bare_topic', intent_shape: 'single_intent', expected_intents: [n.id] }
        // A direct leaf expects a match EVEN WHERE the engine currently clarifies
        // instead. That gap is the point, not a bug to paper over.
        //
        // Measured root cause on 223-graph (hybrid, production thresholds
        // match=50/clarify=25) — verified by mutation, not inferred: 22 of 57
        // direct leaves score EXACTLY 25 on their own exact title. 25 is not a
        // similarity, it is softCap == clarifyThreshold, i.e. the actionMismatch
        // cap fired. "普通转账" scores localScore 50 / semanticScore 88 (triple
        // exact hit) but the query infers DO while the graph labels the leaf
        // intent_type=QUERY, so decide() caps it to 25 and it clarifies. Every
        // one of the 77 leaves carries intent_type=QUERY — the V4.1 source
        // collapsed the action class — so any DO/CANCEL/CHANGE-phrased title is
        // capped. Proof: relabelling just that leaf DO lifted it 25 -> 100,
        // clarify -> matched, evidence 动作不符 -> 动作一致.
        //
        // So the real defect is a GRAPH ANNOTATION gap (intent_type), NOT weak
        // discrimination between siblings. That distinction is the whole reason
        // the expectation stays `matched`: it must keep failing until the graph
        // labels its action class, and re-classing these as expected-clarify
        // would launder the defect into "correct behaviour" and hide it from the
        // evolution loop — the failure mode that made upstream RSI optimize
        // nothing for 8 runs. NOTE the attribution consequence: because the cap
        // is actionMismatch, the fix is intent_type relabelling (graph mode) or
        // an actionMismatch/threshold change (engine mode); adding aliases or
        // scope_out would NOT move these 22, and a naive optimizer told only
        // "22 direct leaves clarify" would waste its budget trying.
        : { resolution: 'intent', intentId: n.id, intent_shape: 'single_intent', expected_intents: [n.id] },
      derivation: { sourceNodeIds: [n.id], fields: ['utterance_view', 'scope_in'], preflight: { bareTopic: bare } },
    });
  }

  // ---- MULTI_INTENT: sibling leaves joined by a connective, pre-flighted ----
  const parentOf = new Map();
  for (const e of graphDoc.edges) if (e.type === 'has_child') parentOf.set(e.target, e.source);
  const groups = new Map();
  for (const n of leaves) {
    const p = parentOf.get(n.id) || '(root)';
    if (!groups.has(p)) groups.set(p, []);
    groups.get(p).push(n);
  }
  let connIdx = 0;
  let multiTotal = 0;
  const groupKeys = [...groups.keys()].sort((a, b) => a.localeCompare(b));
  for (const key of groupKeys) {
    const members = groups.get(key);
    if (members.length < 2) continue;
    let made = 0;
    // Enumerate every ordered sibling pair, not just neighbours: a leaf whose
    // only surfaces are bare topics ("嗖嗖攒") can never head a satisfiable
    // step, and adjacency would waste the group's budget on those. Pairs are
    // pre-flighted below, so enumerating widely just surfaces the ones that pass.
    for (let i = 0; i < members.length && made < limits.multiPerGroup && multiTotal < limits.multiMax; i += 1) {
      for (let j = i + 1; j < members.length && made < limits.multiPerGroup && multiTotal < limits.multiMax; j += 1) {
        const a = members[i];
        const b = members[j];
        if (a.id === b.id) continue;
        const conn = CONNECTIVES[connIdx++ % CONNECTIVES.length];
        const query = `${a.properties.name}${conn}${b.properties.name}`;
        const split = splitQuery(query, profile);
        // If the engine cannot segment this, the query is not a multi-intent
        // utterance at all — drop it rather than assert a plan it cannot produce.
        if (split.shape !== 'multi_intent' || split.segments.length < 2) { skipped.multiNotSegmentable += 1; continue; }
        // A segment that is itself a bare topic will clarify, so the step can
        // never be matched; the composite expectation would be unsatisfiable.
        if (split.segments.some((s) => isBareTopicQuery(s, profile))) { skipped.multiBareSegment += 1; continue; }
        push({
          caseId: `multi:${a.id}:${b.id}`,
          category: 'MULTI_INTENT',
          subcategory: 'within_group',
          query,
          turns: [query],
          expected: {
            resolution: 'multi_intent_plan',
            intent_shape: 'multi_intent',
            steps: [{ order: 1, intentId: a.id }, { order: 2, intentId: b.id }],
          },
          derivation: {
            sourceNodeIds: [a.id, b.id],
            rule: `同一父节点「${key}」下两个叶子用连接词组合；splitQuery 判定 multi_intent 且各段非 bare-topic`,
            preflight: { shape: split.shape, segments: split.segments.length },
          },
        });
        made += 1; multiTotal += 1;
      }
    }
  }

  // ---- AMBIGUOUS_INTENT: one utterance declared by several leaves ----
  const owners = new Map();
  for (const n of leaves) {
    for (const u of uniqueStrings(n.properties.utterance_view)) {
      if (!owners.has(u)) owners.set(u, []);
      owners.get(u).push(n.id);
    }
  }
  const sharedSurfaces = [...owners.entries()]
    .filter(([, ids]) => ids.length > 1)
    .sort(([x], [y]) => x.localeCompare(y));
  for (const [utterance, ids] of sharedSurfaces) {
    const sorted = [...ids].sort((a, b) => a.localeCompare(b));
    const bare = isBareTopicQuery(utterance, profile);
    const overCapacity = sorted.length > topK;
    const subcategory = bare ? 'shared_surface_bare' : (overCapacity ? 'shared_surface_over' : 'shared_surface');
    push({
      caseId: `ambiguous:${subcategory}:${utterance}`,
      category: 'AMBIGUOUS_INTENT',
      subcategory,
      query: utterance,
      turns: [utterance],
      expected: {
        resolution: 'clarify',
        intent_shape: 'ambiguous_intent',
        candidateIntentIds: sorted,
        expected_intents: sorted,
        // coverage 1 is only reachable when the whole owner set fits the
        // shortlist; over capacity, require the clarification to name >=2 of
        // them (it saw the ambiguity) without demanding an impossible full set.
        minCoverage: overCapacity ? 2 : sorted.length,
        bareTopicClarify: bare,
      },
      derivation: {
        sourceNodeIds: sorted,
        rule: `表达「${utterance}」被 ${sorted.length} 个叶子共同声明`,
        preflight: { bareTopic: bare, ownerCount: sorted.length, topK, overCapacity },
      },
    });
  }

  // ---- skipped, with reasons tied to the measured data ----
  const scopeOutLeaves = leaves.filter((n) => uniqueStrings(n.properties.scope_out).length).length;
  skipped.boundaryNoScopeOut = scopeOutLeaves ? 0 : leaves.length;
  skipped.switchNoTurnHistory = leaves.length;

  return { cases, skipped };
}

function deriveEvalDataset(graphDoc, options) {
  assertGraphDoc(graphDoc);
  const opts = options || {};
  const { cases, skipped } = buildCases(graphDoc, opts);
  const counts = {};
  for (const c of cases) counts[c.category] = (counts[c.category] || 0) + 1;
  const subcounts = {};
  for (const c of cases) subcounts[c.subcategory] = (subcounts[c.subcategory] || 0) + 1;
  const version = String(opts.version || (graphDoc.metadata && graphDoc.metadata.version) || 'unversioned');
  const graphDigest = digest({ nodes: graphDoc.nodes, edges: graphDoc.edges });
  const unsigned = {
    schemaVersion: '1.0',
    datasetId: String(opts.datasetId || DATASET_ID),
    coverageKind: 'categorized-scenarios',
    graph: { version, digest: graphDigest, stats: { nodes: graphDoc.nodes.length, edges: graphDoc.edges.length } },
    categories: ['SINGLE_INTENT', 'MULTI_INTENT', 'AMBIGUOUS_INTENT'],
    skipped: [
      { category: 'INTENT_SWITCH', reason: '/trial 无多轮 history 入参' },
      { category: 'BOUNDARY', reason: 'scope_out 在全部叶子上为空' },
    ],
    counts,
    subcounts,
    preflightSkipped: skipped,
    cases,
    results: null,
  };
  return { dataset: { ...unsigned, digest: digest(unsigned) }, graphDoc };
}

function validateEvalDataset(dataset, graphDoc) {
  const errors = [];
  if (!dataset || typeof dataset !== 'object' || !Array.isArray(dataset.cases)) {
    return { valid: false, errors: [{ code: 'dataset_invalid' }] };
  }
  const bridged = toIntentDocument(graphDoc);
  const leafIds = new Set(bridged.nodes.map((n) => n.id));
  const nodeIds = new Set(graphDoc.nodes.map((n) => n.id));

  const caseIds = dataset.cases.map((c) => c.caseId);
  const duplicates = [...new Set(caseIds.filter((id, i) => caseIds.indexOf(id) !== i))];
  if (duplicates.length) errors.push({ code: 'duplicate_case_id', details: duplicates.slice(0, 10) });

  const singleCovered = new Set(dataset.cases.filter((c) => c.category === 'SINGLE_INTENT').map((c) => c.intentId));
  const missing = [...leafIds].filter((id) => !singleCovered.has(id));
  if (missing.length) errors.push({ code: 'single_intent_coverage_incomplete', details: missing.slice(0, 10) });

  const unknownIntents = [];
  const unknownNodes = [];
  for (const c of dataset.cases) {
    for (const id of (c.derivation && c.derivation.sourceNodeIds) || []) {
      if (!nodeIds.has(id)) unknownNodes.push({ caseId: c.caseId, id });
    }
    if (c.intentId && !leafIds.has(c.intentId)) unknownIntents.push({ caseId: c.caseId, id: c.intentId });
    for (const step of (c.expected && c.expected.steps) || []) {
      if (!leafIds.has(step.intentId)) unknownIntents.push({ caseId: c.caseId, id: step.intentId });
    }
    for (const id of (c.expected && c.expected.candidateIntentIds) || []) {
      if (!leafIds.has(id)) unknownIntents.push({ caseId: c.caseId, id });
    }
  }
  if (unknownIntents.length) errors.push({ code: 'unknown_intent_id', details: unknownIntents.slice(0, 10) });
  if (unknownNodes.length) errors.push({ code: 'unknown_node_id', details: unknownNodes.slice(0, 10) });

  if (dataset.graph && dataset.graph.digest !== digest({ nodes: graphDoc.nodes, edges: graphDoc.edges })) {
    errors.push({ code: 'graph_digest_mismatch', message: '评测集绑定的图谱 digest 已过期，请重新派生' });
  }
  return { valid: errors.length === 0, errors };
}

function saveEvalDataset(dataset, outputPath) {
  if (!dataset || !dataset.graph || !dataset.digest) {
    throw new EvalDatasetError('EVAL_DATASET_INVALID', 'dataset missing graph/digest, refuse to save');
  }
  fs.mkdirSync(require('node:path').dirname(outputPath), { recursive: true });
  fs.writeFileSync(outputPath, `${JSON.stringify(dataset, null, 2)}\n`, 'utf8');
  return { outputPath, counts: dataset.counts, digest: dataset.digest };
}

/** LLM-facing summary: binding + counts + a few samples, never the full set. */
function summarize(dataset, options) {
  const perCategory = Math.max(1, Number((options && options.samplePerCategory) || 2));
  const samples = {};
  for (const category of dataset.categories || []) {
    samples[category] = (dataset.cases || []).filter((c) => c.category === category).slice(0, perCategory);
  }
  return {
    datasetId: dataset.datasetId,
    graph: dataset.graph,
    counts: dataset.counts,
    subcounts: dataset.subcounts,
    preflightSkipped: dataset.preflightSkipped,
    skipped: dataset.skipped,
    totalCases: (dataset.cases || []).length,
    digest: dataset.digest,
    samples,
  };
}

/* ---- CLI: derive | scaffold | validate ---- */
function parseArgs(argv) {
  const out = { _: [] };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a.startsWith('--')) { out[a.slice(2)] = argv[i + 1] && !argv[i + 1].startsWith('--') ? argv[++i] : true; }
    else out._.push(a);
  }
  return out;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const action = args._[0];
  const graphPath = args.graph;
  if (!graphPath) { console.error('usage: eval-dataset.js <derive|scaffold|validate> --graph <path> [--out <path>] [--version <v>] [--topK <n>]'); process.exit(2); }
  const graphDoc = JSON.parse(fs.readFileSync(graphPath, 'utf8'));
  const opts = { version: typeof args.version === 'string' ? args.version : undefined, topK: args.topK ? Number(args.topK) : undefined };
  if (action === 'scaffold') {
    console.log(JSON.stringify(buildScaffold(graphDoc, opts), null, 2));
  } else if (action === 'derive') {
    const { dataset } = deriveEvalDataset(graphDoc, opts);
    if (args.out) { saveEvalDataset(dataset, args.out); console.error(`saved ${args.out}`); }
    console.log(JSON.stringify(summarize(dataset, opts), null, 2));
  } else if (action === 'validate') {
    const dataset = JSON.parse(fs.readFileSync(args.dataset || args.out, 'utf8'));
    console.log(JSON.stringify(validateEvalDataset(dataset, graphDoc), null, 2));
  } else {
    console.error(`unknown action: ${action}`); process.exit(2);
  }
}

if (require.main === module) main();

module.exports = {
  DATASET_ID, DEFAULT_LIMITS, EvalDatasetError,
  canonicalJson, digest, uniqueStrings,
  buildScaffold, buildCases, deriveEvalDataset, validateEvalDataset, saveEvalDataset, summarize,
};
