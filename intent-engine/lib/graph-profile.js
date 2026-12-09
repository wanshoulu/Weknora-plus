'use strict';
/**
 * Graph profile: how a submitted graph should be read as trial candidates.
 *
 * The trial engine was built for intent graphs — nodes typed INTENT whose
 * properties carry utterances, an intent_type action class and a business
 * object. Entity graphs (org charts, credit records) carry none of that: their
 * nodes are records (a person, a department), the title IS the thing, and the
 * action/vocabulary heuristics tuned for banking intents are noise on them.
 * Hardcoding those shapes is what made every non-intent graph come back as a
 * silent no_match.
 *
 * resolveGraphProfile turns an optional caller-supplied profile into the
 * concrete knobs the engine reads. Every default reproduces the pre-profile
 * behaviour byte-for-byte, so an intent graph that sends no profile is
 * indistinguishable from before — the contract the deployment's regression
 * baseline depends on.
 *
 *   bridge             'v41' (default) routes through the V4.1 LEAF→INTENT
 *                      bridge; 'raw' submits the caller's nodes untouched.
 *                      v41-bridge is itself a V4.1 adapter and is NOT
 *                      generalised here.
 *   nodeTypes          node types eligible as candidates (default INTENT).
 *                      null/[] = every node type.
 *   textField          primary candidate name field (default 'name'), with
 *                      node.id as fallback — same as before.
 *   utteranceFields    expression fields fed to exact/near matching
 *                      (default ['utterance_view','scope_in']).
 *   semanticFields     fields folded into the semantic text
 *                      (default ['tb_object_name','object_view','utterance_view']).
 *   intentTypeField    action-agreement field (default 'intent_type');
 *                      null disables action agreement/mismatch entirely —
 *                      on an entity graph an "action class" does not exist.
 *   objectField        business-object field (default 'tb_object_name');
 *                      null disables the object-match bonus.
 *   substrMatch        false (default) keeps the expression direction the
 *                      intent engine was tuned for: the QUERY is contained in
 *                      a longer candidate expression. Entity graphs invert
 *                      that — the query ("张三属于哪个部门") CONTAINS the
 *                      candidate name ("张三") — and dice() on a 2-char name
 *                      against an 8-char query sits below the near-name
 *                      threshold, so the entity would score 0. true makes a
 *                      candidate whose name (>= 2 normalized chars) appears
 *                      verbatim in the query earn the exact-expression tier:
 *                      decisive evidence, not a similarity bonus.
 *   actionWords        {CANCEL,CHANGE,QUERY,ASK,DO} regex-source strings
 *                      overriding the banking-tuned defaults; null removes a
 *                      class entirely.
 *   transferHeuristics false disables transfer-execution bonuses/penalties
 *                      (default true). These are banking-intent heuristics.
 *   distractors        string array overriding TRANSFER_DISTRACTORS.
 *   bareTopicMaxLen    max normalized length for the bare-topic clarify
 *                      branch (default 6).
 *   profileNotes       free-text provenance for logs; never read by logic.
 */

const DEFAULT_ACTION_WORDS = Object.freeze({
  CANCEL: /取消|撤销|解除|解约|关闭|停用|注销/,
  CHANGE: /修改|调整|变更|更换|设置|调高|调低/,
  QUERY: /^查|查询|查看|查一下|查查|看看|在哪(?:里)?查|余额|明细|记录|进度/,
  ASK: /什么是|是什么|什么意思|为何|为什么|规则|介绍|了解|咨询|如何|怎么|能否|可以吗|手续费|费率|有哪些|多少|？|\?/,
  DO: /我要|我想|帮我|办理|申请|购买|买入|申购|开通|签约|转给|转账|汇款|打钱/,
});
const DEFAULT_TRANSFER_DISTRACTORS = Object.freeze(['协议', '记录', '明细', '提醒', '限额', '管理', '绑定', '修改', '收款码', '归集', '外汇', '兑换', '智能语音', '问问', '规则', '说明', '介绍', '费率', '手续费']);

const INTENT_PROFILE = Object.freeze({
  bridge: 'v41',
  nodeTypes: ['INTENT'],
  textField: 'name',
  utteranceFields: ['utterance_view', 'scope_in'],
  semanticFields: ['tb_object_name', 'object_view', 'utterance_view'],
  intentTypeField: 'intent_type',
  objectField: 'tb_object_name',
  substrMatch: false,
  actionWords: null,
  transferHeuristics: true,
  distractors: null,
  bareTopicMaxLen: 6,
  profileNotes: '',
});

function string(input) { return typeof input === 'string' ? input.trim() : ''; }

function stringList(input) {
  if (!Array.isArray(input)) return null;
  return input.map((x) => string(x)).filter(Boolean);
}

// Returns undefined (not supplied), null (explicit disable) or a live map.
function regexMap(input) {
  if (input === null) return null;
  if (!input || typeof input !== 'object' || Array.isArray(input)) return undefined;
  const out = {};
  for (const key of ['CANCEL', 'CHANGE', 'QUERY', 'ASK', 'DO']) {
    const src = string(input[key]);
    if (!src) continue;
    try { out[key] = new RegExp(src); } catch { /* ignore malformed entry */ }
  }
  return Object.keys(out).length ? out : undefined;
}

function resolveGraphProfile(input) {
  const raw = input && typeof input === 'object' && !Array.isArray(input) ? input : {};
  const profile = { ...INTENT_PROFILE };
  profile.bridge = raw.bridge === 'raw' ? 'raw' : 'v41';
  if (raw.nodeTypes === null) profile.nodeTypes = null;
  else if (Array.isArray(raw.nodeTypes)) profile.nodeTypes = stringList(raw.nodeTypes).length ? stringList(raw.nodeTypes) : null;
  for (const key of ['textField', 'intentTypeField', 'objectField']) {
    if (typeof raw[key] === 'string') profile[key] = string(raw[key]) || null;
    else if (raw[key] === null) profile[key] = null;
  }
  const utterance = stringList(raw.utteranceFields);
  if (utterance && utterance.length) profile.utteranceFields = utterance;
  const semantic = stringList(raw.semanticFields);
  if (semantic && semantic.length) profile.semanticFields = semantic;
  const distractors = stringList(raw.distractors);
  if (distractors && distractors.length) profile.distractors = distractors;
  const actions = regexMap(raw.actionWords);
  if (actions !== undefined) profile.actionWords = actions;
  if (typeof raw.substrMatch === 'boolean') profile.substrMatch = raw.substrMatch;
  if (typeof raw.transferHeuristics === 'boolean') profile.transferHeuristics = raw.transferHeuristics;
  const n = Number(raw.bareTopicMaxLen);
  if (Number.isFinite(n) && n >= 1 && n <= 40) profile.bareTopicMaxLen = Math.round(n);
  const note = string(raw.profileNotes);
  if (note) profile.profileNotes = note.slice(0, 300);
  return Object.freeze(profile);
}

function actionWordsFor(profile) {
  return (profile && profile.actionWords) || DEFAULT_ACTION_WORDS;
}

function distractorsFor(profile) {
  return (profile && profile.distractors) || DEFAULT_TRANSFER_DISTRACTORS;
}

module.exports = {
  DEFAULT_ACTION_WORDS, DEFAULT_TRANSFER_DISTRACTORS, INTENT_PROFILE,
  resolveGraphProfile, actionWordsFor, distractorsFor,
};
