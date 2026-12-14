'use strict';
/**
 * Engine fingerprint and comparability gating for the evolution measurement layer.
 *
 * WHY THIS EXISTS
 * A measurement is only comparable to another measurement if the thing that
 * produced it did not change. Today the engine's scoring order was edited while
 * four A/B response sets and a 370-assertion contract baseline were already on
 * disk. Without a fingerprint there is no way to tell "the graph changed" from
 * "the engine changed", and the loop will happily promote a candidate that merely
 * benefited from an unrelated engine edit. Upstream hit exactly this: its
 * legacy-bank task spans 4 asset versions x 6 engine fingerprints x 10 formal
 * measurements, and only the fingerprint makes "same-engine comparison" possible.
 *
 * THE FIVE COMPARED AXES (all must match for two runs to be comparable)
 *   engineSha        hash of every file that decides how a query is scored, plus the
 *                    projected route descriptors and the whitelisted env identity.
 *   protoRev         the scoring-contract revision, bumped BY HAND when the meaning of
 *                    a score changes. A code edit cannot express this; only a human can
 *                    decide that old results are stale by definition.
 *   engineMode       online | offline-deterministic. online means a cloud model
 *                    adjudicated, so the run is NOT reproducible: measured on this
 *                    engine, 6 of 120 sweep rows came back with a degraded model stage
 *                    (3x no structured verdict, 3x timeout) -- a 5% coin flip that a
 *                    single-vote reading would silently accept.
 *   keyPresence      WHICH adjudicator credentials were present. Not folded into
 *                    engineMode: modelRoute('auto') takes the first of
 *                    [deepseek-v4-flash, qwen-plus] whose key is truthy, so both-keys /
 *                    qwen-only / neither are three different scorings (see
 *                    ADJUDICATOR_KEYS). Presence only -- never a value.
 *   semanticEndpoint where the semantic vectors actually came from. Replaces an earlier
 *                    `localEmbed` boolean that was constant-true and therefore compared
 *                    nothing (see engineRevision).
 *
 *   policySha / datasetSha are added on top when a policy or dataset is supplied, so
 *   the full identity is engine x policy x dataset.
 *
 * SCOPE WAS DERIVED, NOT COPIED
 * Upstream lists 9 dependencies and deliberately excludes strategy/proposal
 * modules; it measured that including them made engineSha move three times
 * (00512c -> 8d8d92 -> 44bdd2) for three edits to rsi-strategy.js, so the strategy
 * lost its memory on every restart. The same trap exists here, so the list below
 * was derived from the real module graph of the request path (walk every local
 * require() from server.js) and then audited file by file:
 *
 *   IN   lib/intent-draft-trial.js  the scorer itself
 *   IN   lib/graph-profile.js       NOT cosmetic: textField / utteranceFields /
 *                                   objectField / intentTypeField / semanticFields /
 *                                   substrMatch / transferHeuristics / bareTopicMaxLen
 *                                   all decide which fields are read and how they are
 *                                   judged. An earlier note in this task assumed it
 *                                   only shaped wording; the grep says otherwise.
 *   IN   lib/local-embed.js         where semantic vectors come from
 *   IN   lib/v41-bridge.js          graph shape normalisation
 *   IN   server.js                  parses policy and wires the call
 *
 *   OUT  lib/stream-lifecycle.js    decides whether the CLIENT is still there,
 *                                   never what a query returns. Third layer, not
 *                                   orchestration; see TRANSPORT_EXCLUDED.
 *
 *   PROJECTION ONLY  lib/api-keys.js
 *        Lines 22-179 are the API_ROUTES registry (scoring-relevant), but 180-205
 *        are getAvailableModels / getMissingKeys / DEFAULT_CHAT_MODEL, none of
 *        which the intent scorer imports (only `API_ROUTES` is required, at
 *        intent-draft-trial.js:10). Hashing the whole file would invalidate history
 *        every time a startup log line changed -- and would risk pulling a secret
 *        into the preimage. So it goes through routingConfig(): tokenize first,
 *        then read only literal route descriptors.
 *
 *   OUT  test/**, tools/**         not on the request path (verified: not reachable
 *                                  from server.js). Editing a test must not restamp
 *                                  history -- this is the acceptance criterion.
 *   OUT  tools/engine-fingerprint.js itself. A fingerprint module that hashed
 *        itself could never be fixed without invalidating everything it had ever
 *        stamped. Changing what counts as the scoring contract is what protoRev is
 *        for; see the PROTOREV REVISIONS block at the bottom.
 *   OUT  internal/.../graph_intent*.go
 *        Argued, not assumed. Go does NOT filter graph fields (nodes/edges are
 *        decoded as json.RawMessage and forwarded verbatim), so it cannot change
 *        what the engine sees. It DOES build the policy: graphIntentDirectTopK = 5
 *        is a Go constant and body() only forwards matchThreshold when > 0, so the
 *        DB's 0 falls through to the engine default. But that influence is already
 *        captured, because every response echoes the policy that actually decided
 *        it -- see policyFingerprint(). Hashing the Go source as well would restamp
 *        the engine on every unrelated backend commit, which is the upstream
 *        strategy-module mistake one level up.
 *   OUT  PORT                      server binding, not scoring. Including it would
 *                                  break comparability on a plain restart.
 *   OUT  AI_BANK_AGENT_RUNTIME_TOKEN / _FILE, and the two internal-gateway-* routes.
 *        An earlier draft of this module carried an `internalGateway` bit derived from
 *        TOKEN_FILE presence. It was wrong and has been removed: no scoring path can
 *        reach those routes. policyOptions whitelists policy.model to
 *        {off, auto, deepseek-v4-flash, qwen-plus} (intent-draft-trial.js:280) and
 *        server.js never injects modelRoute, so `internal-gateway-chat` is unreachable;
 *        `internal-gateway-embedding` is displaced by the embed dependency server.js
 *        injects on every call. A bit that can only ever be noise is worse than no bit:
 *        rotating a gateway token would have opened a false era and demanded a baseline
 *        re-run that could not explain any score difference.
 *   OUT  16 of the 18 registered routes. routingConfig projects only
 *        SCORING_ROUTES; see that constant for the argument (and for why the cloud
 *        text-embedding-v4 route is excluded too, despite EMBEDDING_MODEL naming it).
 *   OUT  KIMI_KEY / GLM_KEY / VOLCANO_KEY presence. They open routes no scored query
 *        can enter, so their presence cannot change a verdict -- but it would change
 *        the fingerprint. See ADJUDICATOR_KEYS.
 *
 * PUBLIC_ENV was also derived, not copied. Upstream whitelists INTENT_LLM_ROUTE /
 * INTENT_LLM_MODEL / INTENT_EMBEDDING_ROUTE; this engine reads NONE of those (the
 * name survives only inside a comment at lib/api-keys.js:50). What actually decides
 * embedding identity here is LOCAL_EMBED_HOST / PORT / MODEL, so those are the
 * whitelisted names -- copying upstream would have tracked three variables that do
 * not exist and missed the three that do.
 */
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

/** Files whose every byte decides how a query is scored. Paths are engine-root relative. */
const DEPENDENCIES = Object.freeze([
  'lib/intent-draft-trial.js',
  'lib/graph-profile.js',
  'lib/local-embed.js',
  'lib/v41-bridge.js',
  'server.js',
]);

/** Read as a route-descriptor projection only; never hashed whole (see header). */
const ROUTE_FILE = 'lib/api-keys.js';

/**
 * The evolution/orchestration layer, deliberately OUTSIDE engineSha (#210 decision).
 *
 * server.js requires tools/evolve-http.js for POST /evolve, so these files are in the
 * process's require-closure but not in the fingerprint's preimage. That asymmetry is a
 * decision, not an oversight, and it is asserted two ways by
 * test/engine-fingerprint.scope.test.js:
 *   1. closure(server.js) == DEPENDENCIES + ROUTE_FILE + ORCHESTRATION_EXCLUDED, exactly,
 *      both directions -- so a new file cannot join either set unnoticed;
 *   2. closure(tools/evolve-http.js) still COVERS every lib/ entry of DEPENDENCIES, so
 *      what is excluded is orchestration only and the scored engine stays fully hashed.
 *
 * Why out: engineSha answers "did the scored engine change". These files score, vote,
 * propose, derive datasets and serve HTTP -- none of them decides what a query returns.
 * Hashing them would move engineSha when the engine had not moved (adding a progress
 * event to evolution-loop.js would open a new era and mark every prior run incomparable),
 * which is precisely the false-signal failure this module exists to prevent. Changes here
 * that alter the MEANING of a score are cut by PROTO_REV instead -- by hand, on the
 * record, as #209 did for the normalizeGold fix.
 *
 * tools/evolution-scorer.js is the one to watch: it is the bridge that requires all four
 * lib/ engine files in-process (#209). It stays listed here because it ADAPTS the engine
 * to the loop rather than being the engine, but its env reads are classified like any
 * in-scope file, and coverage assertion 2 is what proves the engine side is not lost.
 */
const ORCHESTRATION_EXCLUDED = Object.freeze([
  'tools/case-scoring.js',
  'tools/engine-fingerprint.js',
  'tools/eval-dataset.js',
  'tools/evolution-loop.js',
  'tools/evolution-proposers.js',
  'tools/evolution-scorer.js',
  'tools/evolve-http.js',
  'tools/goal-gate.js',
  'tools/measurement.js',
]);

/**
 * The transport layer, deliberately OUTSIDE engineSha (#224 decision, 2026-12-14).
 *
 * A third layer, distinct from both above. server.js requires
 * lib/stream-lifecycle.js so /evolve and /trial/stream can notice the client going
 * away -- the P0 stop-signal fix. It is in the process's require-closure, so guard A
 * forces a decision about it, and the decision is OUT.
 *
 * Why out, by the question engineSha actually asks ("did the SCORED engine change"):
 *   engine layer        decides what a query returns
 *   orchestration layer decides how the loop scores, votes, proposes, derives
 *   transport layer     decides whether anyone is still listening  <- this file
 * It cannot alter a single score: the same query, scored before and after, yields the
 * same verdict. What it changes is whether the loop KEEPS issuing votes after the peer
 * is gone -- and that outcome is already recorded where it belongs, in the run's
 * stopReason/runStatus, not in the engine's identity.
 *
 * Not folded into ORCHESTRATION_EXCLUDED on purpose: that list is defined as the
 * evolution layer and guard H proves it still reaches every hashed engine lib. Mixing
 * an HTTP-transport helper into it would make both the name and that argument untrue.
 *
 * engineSha still moves for this fix, because server.js is hashed whole and the fix
 * edited it -- correctly, since the deployed engine did change. No PROTO_REV bump:
 * the MEANING of a score is untouched.
 */
const TRANSPORT_EXCLUDED = Object.freeze([
  'lib/stream-lifecycle.js',
]);

/**
 * Env names whose VALUE may enter the fingerprint because they name a route rather
 * than authenticate one. Anything not listed here is projected as null even when it
 * appears in the registry, so rotating a credential cannot move the fingerprint.
 *
 * Derived by grepping every `process.env.*` read in the six in-scope files AND then
 * asking whether that read sits on the scoring path -- the second half is what the
 * first derivation missed. LOCAL_EMBED_HOST/PORT/MODEL feed lib/local-embed.js, which
 * server.js:82,108 injects as the embed dependency for every /trial call, so they are
 * real. AI_HARBOR_INTERNAL_URL is NOT: it appears only as the host of the two
 * `internal-gateway-*` routes (lib/api-keys.js:148,163), and no scoring path can reach
 * them -- policyOptions whitelists policy.model to {off, auto, deepseek-v4-flash,
 * qwen-plus} (intent-draft-trial.js:280) and server.js never injects modelRoute, so
 * `internal-gateway-chat` is unreachable and `internal-gateway-embedding` is displaced
 * by the injected local embedder. Tracking it would have restamped history every time
 * an unrelated internal gateway address moved. Same class of error as copying
 * upstream's INTENT_LLM_ROUTE, caught by the same question: is it read, and is the
 * read reachable?
 */
const PUBLIC_ENV = Object.freeze([
  'LOCAL_EMBED_HOST', 'LOCAL_EMBED_PORT', 'LOCAL_EMBED_MODEL',
]);

/**
 * The only routes a scored query can actually travel, so the only ones projected.
 *
 * Upstream's measured failure was scope TOO WIDE: hashing the strategy module made
 * engineSha move three times for three unrelated edits. The same trap sits in the
 * route registry -- 18 routes are registered, 16 of them unreachable from scoring
 * (doubao/kimi/glm/vl/internal-gateway variants). Projecting all of them means a
 * commit that retunes some other route's path opens a false era and forces a baseline
 * re-run for nothing, which is exactly the cost that makes people stop trusting a
 * fingerprint. So project the two that modelRoute can select, and let
 * test/engine-fingerprint.scope.test.js fail if that list drifts from the real
 * `ids` array in intent-draft-trial.js.
 *
 * text-embedding-v4 is deliberately absent: EMBEDDING_MODEL points at it, but
 * server.js injects `embed: localEmbedTexts` (server.js:82,108) and
 * intent-draft-trial.js:936 resolves `dependencies.embed || embedTexts`, so the cloud
 * embedding route never fires on a scored request. Its identity lives in
 * lib/local-embed.js, which IS hashed whole.
 */
const SCORING_ROUTES = Object.freeze(['deepseek-v4-flash', 'qwen-plus']);

/**
 * Presence (not value) of any of these makes a run online, i.e. non-reproducible.
 * Kept as the FULL cloud inventory so the "no secret ever reaches the preimage"
 * assertions in the tests can be stated against one list.
 */
const CLOUD_KEYS = Object.freeze(['QWEN_KEY', 'DEEPSEEK_KEY', 'KIMI_KEY', 'GLM_KEY', 'VOLCANO_KEY']);

/**
 * The subset of CLOUD_KEYS that can actually decide a score -- and therefore the only
 * presence flags hashed, and the only ones that make a run 'online'.
 *
 * Narrowed for the same reason routingConfig is narrowed. `modelRoute` picks from
 * ['deepseek-v4-flash', 'qwen-plus'] only (intent-draft-trial.js:288-291) and
 * policyOptions whitelists policy.model to {off, auto, deepseek-v4-flash, qwen-plus}
 * (intent-draft-trial.js:280), so those two routes are keyed by DEEPSEEK_KEY and
 * QWEN_KEY and nothing else. KIMI_KEY / GLM_KEY / VOLCANO_KEY open routes no scored
 * query can enter: hashing their presence would let an unrelated credential be added
 * or removed and call it a new era, forcing a baseline re-run for nothing.
 *
 * This also fixes the online bit. Presence of KIMI_KEY alone leaves modelRoute()
 * returning null, i.e. no model stage at all -- a deterministic run. Calling that
 * 'online' would have mislabelled the reproducibility of every such measurement.
 * Presence here is a real axis, not a leak:
 *   both present       -> deepseek adjudicates (first match wins)
 *   only QWEN_KEY      -> qwen-plus adjudicates
 *   neither            -> no model stage; rules-only deterministic scoring
 * Three different scorings that an online/offline boolean cannot tell apart, and the
 * measured sweep ran with a model stage present and 6/120 rows degraded. Values never
 * enter, so rotating QWEN_KEY leaves keyPresence untouched (acceptance criterion AC3).
 */
const ADJUDICATOR_KEYS = Object.freeze(['DEEPSEEK_KEY', 'QWEN_KEY']);

/**
 * Route fields worth recording: identity of where a request goes, never its secret.
 *
 * port and protocol are kept even though the two currently-scored routes
 * (deepseek-v4-flash, qwen-plus) spell neither -- both are https on the default 443
 * with just host+path. The point is defensive: if a scored route ever gains a port
 * or switches protocol, the projection must move with it. Omitting a field that
 * happens to be unused today is how a fingerprint develops a silent blind spot --
 * the endpoint moves to another port on the same host and the era looks unchanged.
 * The full field inventory was enumerated from the real registry (18x host/path/
 * provider/getKey, 16x model, 3x dim/batchSize, 2x port/protocol), not guessed.
 */
const ROUTE_FIELDS = Object.freeze(['host', 'port', 'protocol', 'path', 'model', 'provider', 'dim', 'batchSize']);

/** Env names that must NEVER be hashed, asserted against in the unit tests. */
const FORBIDDEN_ENV = Object.freeze([
  'QWEN_KEY', 'DEEPSEEK_KEY', 'KIMI_KEY', 'GLM_KEY', 'VOLCANO_KEY',
  'LOCAL_EMBED_TOKEN', 'AI_BANK_AGENT_RUNTIME_TOKEN', 'AI_BANK_AGENT_RUNTIME_TOKEN_FILE',
  'GRAPH_BUILDER_SERVICE_TOKEN', 'PORT',
]);

/**
 * Effective-value fallbacks for the local embedding adapter, mirrored from
 * lib/local-embed.js:7-9 (`process.env.LOCAL_EMBED_HOST || '172.20.0.1'` etc).
 *
 * This IS a duplication and it is deliberate: the running container sets none of the
 * three LOCAL_EMBED_* variables (verified against `docker exec intent-engine env`, which
 * lists only DEEPSEEK_KEY, QWEN_KEY, LOCAL_EMBED_TOKEN, PORT and shell basics), so a
 * fingerprint that only looked at env would describe the semantic path as absent or
 * unknown while the engine is in fact embedding against
 * 172.20.0.1:61462/BAAI/bge-small-zh-v1.5. Reporting the EFFECTIVE endpoint is the only
 * truthful answer.
 *
 * The drift this duplication invites is covered twice over: lib/local-embed.js is hashed
 * whole as a DEPENDENCY, so changing a default there moves engineSha on its own; and
 * test/engine-fingerprint.scope.test.js greps the real source for these three literals
 * and fails if they move, so the copy cannot go stale silently.
 */
const LOCAL_EMBED_DEFAULTS = Object.freeze({ host: '172.20.0.1', port: 61462, model: 'BAAI/bge-small-zh-v1.5' });

const SHA_LEN = 12;

/**
 * Read a dependency, or null when absent.
 *
 * NO CACHE, and that is a correction to the upstream design this was ported from.
 * Upstream caches by dev/ino/size/mtimeNs/ctimeNs and documents that this catches
 * "edits that preserve file size/mtime". Measured on this host that claim is false:
 * ext4 stamps at roughly 4ms granularity (two writes 4ms apart yield
 * ...691251753 then ...695251791), so two same-size edits inside one tick produce an
 * IDENTICAL stamp. 200 back-to-back same-size rewrites produced 108 stale reads --
 * a 54% failure rate. For a fingerprint module that is the worst possible failure:
 * the scorer changed, the fingerprint did not, and two eras get silently compared.
 *
 * The cache bought nothing here anyway. A fingerprint is computed once per
 * measurement over five files totalling ~1500 lines; the reads are microseconds
 * against a run that takes minutes. Correctness over a saving that cannot be
 * measured. The injectable `read` parameter on engineRevision is what tests use, so
 * removing the cache did not cost testability.
 */
function readOptional(file) {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return null;
    throw error;
  }
}

/**
 * Project ONLY literal route descriptors out of a source file.
 *
 * The file is tokenized first, so strings and comments living inside a getter body
 * never reach the projection -- which is what keeps `getKey: () => process.env.QWEN_KEY`
 * from contributing the credential. A field whose value is `process.env.X` is read
 * only when X is whitelisted in PUBLIC_ENV; anything else projects to null.
 *
 * Never executes the file. Requiring it would run every getter and put live secrets
 * in memory for no benefit.
 */
function routingConfig(source, env) {
  if (source == null) return { status: 'missing' };
  const tokens = [...source.matchAll(/\/\/[^\n]*|\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z_$][\w$]*|\d+(?:\.\d+)?|\|\||[^\s]/g)]
    .map((m) => m[0])
    .filter((t) => !t.startsWith('//') && !t.startsWith('/*'));
  const value = (token) => {
    if (/^['"]/.test(token || '')) return token.slice(1, -1).replace(/\\(['"\\])/g, '$1');
    if (/^\d/.test(token || '')) return Number(token);
    return null;
  };
  const registry = tokens.findIndex((t, i) => t === 'API_ROUTES' && ['=', ':'].includes(tokens[i + 1]) && tokens[i + 2] === '{');
  if (registry < 0) return { status: 'unrecognized' };
  const parsed = {};
  let i = registry + 3;
  while (i < tokens.length && tokens[i] !== '}') {
    const name = value(tokens[i]) ?? tokens[i];
    if (tokens[i + 1] !== ':' || tokens[i + 2] !== '{') { i++; continue; }
    i += 3;
    let depth = 1;
    const fields = {};
    while (i < tokens.length && depth) {
      const key = value(tokens[i]) ?? tokens[i];
      if (depth === 1 && ROUTE_FIELDS.includes(key) && tokens[i + 1] === ':') {
        let selected = value(tokens[i + 2]);
        if (tokens[i + 2] === 'process' && tokens[i + 3] === '.' && tokens[i + 4] === 'env' && tokens[i + 5] === '.') {
          const envKey = tokens[i + 6];
          selected = PUBLIC_ENV.includes(envKey) ? (env[envKey] || (tokens[i + 7] === '||' ? value(tokens[i + 8]) : null)) : null;
        }
        fields[key] = selected;
      }
      if (tokens[i] === '{') depth++;
      else if (tokens[i] === '}') depth--;
      i++;
    }
    parsed[name] = fields;
    if (tokens[i] === ',') i++;
  }
  // Project ONLY the reachable set, and record an explicit 'absent' for any scored
  // route that the registry no longer defines -- deleting qwen-plus must move the
  // fingerprint, not quietly shorten the preimage (same reasoning as the per-file
  // presence flag in engineRevision).
  const projected = { scope: SCORING_ROUTES.slice() };
  for (const name of SCORING_ROUTES) {
    projected[name] = Object.prototype.hasOwnProperty.call(parsed, name) ? parsed[name] : 'absent';
  }
  return projected;
}

/**
 * The engine-side key. Pure read: no network, no require of the scored modules.
 *
 * @param {object} env   environment to read route identity from (defaults to process.env)
 * @param {string} root  intent-engine root directory
 * @param {function} read injectable reader, (absolutePath) -> source|null. Defaults
 *                        to a plain uncached read (see readOptional). Tests supply an
 *                        in-memory one so the scope guarantees can be proven without
 *                        touching a real tree -- and without depending on filesystem
 *                        timestamp granularity, which is what would otherwise make
 *                        "edit one byte" flaky.
 */
function engineRevision(env = process.env, root = path.join(__dirname, '..'), read = readOptional) {
  const hash = crypto.createHash('sha256');
  const missing = [];
  for (const file of DEPENDENCIES) {
    const source = read(path.join(root, file));
    if (source == null) missing.push(file);
    // Hash the filename and presence flag too, so DELETING a dependency changes the
    // fingerprint instead of silently scoring on a shorter preimage.
    hash.update(JSON.stringify([file, source == null ? 'missing' : 'present', source]));
  }
  for (const key of PUBLIC_ENV) hash.update(JSON.stringify([key, env[key] || 'default']));
  hash.update(JSON.stringify(routingConfig(read(path.join(root, ROUTE_FILE)), env)));

  // Key PRESENCE is a scoring axis, not a privacy leak: which adjudicator keys exist
  // decides which cloud model modelRoute('auto') settles on, or whether there is a
  // model stage at all (see ADJUDICATOR_KEYS). Values never enter -- only booleans, so
  // rotating QWEN_KEY leaves this untouched while adding or removing it correctly
  // opens a new era.
  const keyPresence = Object.fromEntries(ADJUDICATOR_KEYS.map((k) => [k, !!env[k]]));
  hash.update(JSON.stringify(keyPresence));

  const online = ADJUDICATOR_KEYS.some((k) => !!env[k]);
  // The semantic path is reported by its EFFECTIVE endpoint, not by a boolean.
  //
  // An earlier version of this module carried a `localEmbed` flag meant to separate
  // "semantic vectors came from the local bge service" from "there was no semantic
  // path". That flag was constant true and therefore compared nothing: server.js
  // injects localEmbedTexts on every /trial call (server.js:82,108), and its
  // host/port/model come from LOCAL_EMBED_* OR the source defaults in
  // lib/local-embed.js:7-9, so `host && port` can never be false -- even an explicit
  // empty string falls through `||` to the default. The running container sets none of
  // the three, so env-only inspection would also have reported the wrong endpoint
  // identity while the engine really embeds against 172.20.0.1:61462.
  //
  // What actually distinguishes two semantic eras is WHERE the vectors came from, so
  // record that. Whether the service was reachable is a runtime property of the run
  // (the response's semantic stage), which voteAdmissible() gates instead.
  const semanticHost = env.LOCAL_EMBED_HOST || LOCAL_EMBED_DEFAULTS.host;
  const semanticPort = env.LOCAL_EMBED_PORT || String(LOCAL_EMBED_DEFAULTS.port);
  const semanticModel = env.LOCAL_EMBED_MODEL || LOCAL_EMBED_DEFAULTS.model;
  return {
    engineSha: hash.digest('hex').slice(0, SHA_LEN),
    protoRev: PROTO_REV,
    engineMode: online ? 'online' : 'offline-deterministic',
    keyPresence,
    semanticEndpoint: `${semanticHost}:${semanticPort}/${semanticModel}`,
    online,
    dependencies: DEPENDENCIES.slice(),
    missing,
  };
}

/**
 * The policy key. Every /trial response echoes the policy that actually decided it,
 * so this is read from the RESPONSE rather than from the DB or from Go source --
 * which is also what makes the Go exclusion above safe: change graphIntentDirectTopK
 * and policy.topK in the response moves with it.
 *
 * Two properties this relies on, both driven through the real engine rather than
 * assumed (probe-echo-clamp.js, 2026-12-13):
 *   - The response echoes POST-clamp values. Asked for clarifyThreshold 0 (what the
 *     DB actually stores for 223-graph) the engine echoes 25; asked for 999 it echoes
 *     matchThreshold 85 / clarifyThreshold 70. So a DB edit the engine would clamp
 *     away anyway cannot create a false era: input 0 and input 25 both fingerprint
 *     to 3045f8d363da.
 *   - Omitting a knob echoes the DEFAULT instead (asked {strategy, topK} only, the
 *     echo came back 55/40). That is a genuinely different behaviour, so it is
 *     correctly a different era -- not an artifact.
 *   - Only the six knobs are read, so an unknown extra field in the echoed policy
 *     cannot break comparability on its own (verified: adding futureField leaves
 *     policySha at eea00af59da4).
 * It does NOT clamp: two genuinely different in-range policies must stay different,
 * and re-implementing the clamp here would duplicate policyOptions() and drift.
 */
function policyFingerprint(policy) {
  const p = policy && typeof policy === 'object' ? policy : {};
  const canonical = {
    strategy: p.strategy === undefined ? null : String(p.strategy),
    model: p.model === undefined ? null : String(p.model),
    topK: p.topK === undefined ? null : Number(p.topK),
    matchThreshold: p.matchThreshold === undefined ? null : Number(p.matchThreshold),
    clarifyThreshold: p.clarifyThreshold === undefined ? null : Number(p.clarifyThreshold),
    ambiguityMargin: p.ambiguityMargin === undefined ? null : Number(p.ambiguityMargin),
  };
  return {
    policySha: sha(canonicalJson(canonical)).slice(0, SHA_LEN),
    policy: canonical,
  };
}

/**
 * The dataset key -- and the reason this module adds an axis upstream does not have.
 *
 * The derived eval set carries `digest = sha256(canonicalJson(nodes+edges))`, which
 * binds it to the GRAPH. Measured on /tmp/evalset-v1.json: that digest does not
 * change when the DERIVER changes, nor when a case is edited by hand. Two datasets
 * with different questions would therefore look identical, and a before/after
 * comparison across them would be meaningless while reporting itself as comparable.
 * So the dataset fingerprint mixes the case content together with the deriver's own
 * bytes.
 */
function datasetFingerprint(dataset, opts = {}) {
  const d = dataset && typeof dataset === 'object' ? dataset : {};
  const read = typeof opts.read === 'function' ? opts.read : readOptional;
  const cases = Array.isArray(d.cases) ? d.cases : [];
  const deriverPath = opts.deriverPath || path.join(__dirname, 'eval-dataset.js');
  const deriver = read(deriverPath);
  const payload = {
    schemaVersion: d.schemaVersion === undefined ? null : String(d.schemaVersion),
    datasetId: d.datasetId === undefined ? null : String(d.datasetId),
    graphDigest: (d.graph && d.graph.digest) || null,
    graphVersion: (d.graph && d.graph.version) || null,
    counts: d.counts || null,
    subcounts: d.subcounts || null,
    preflightSkipped: d.preflightSkipped || null,
    caseCount: cases.length,
    caseIds: cases.map((c) => String(c && c.caseId)),
    cases: canonicalJson(cases),
    deriverPresent: deriver == null ? 'missing' : 'present',
    deriver: deriver == null ? null : sha(deriver),
  };
  return {
    datasetSha: sha(canonicalJson(payload)).slice(0, SHA_LEN),
    schemaVersion: payload.schemaVersion,
    caseCount: cases.length,
    graphDigest: payload.graphDigest,
    deriverPresent: deriver == null ? 'missing' : 'present',
  };
}

/**
 * One complete measurement identity: everything that must match for two runs to be
 * compared.
 *
 * Every axis compareFingerprints checks MUST be present at the TOP level here, not
 * only nested under .engine. compareFingerprints reads a.keyPresence and
 * a.semanticEndpoint directly, and its coercions (`|| {}`, String()) turn a MISSING
 * field into a value that compares EQUAL on both sides -- so an axis left off this
 * object does not fail loudly, it silently stops ever reporting a break while the code
 * still looks complete. That is the worst kind of green.
 * test/engine-fingerprint.scope.test.js asserts the two lists agree by name so they
 * cannot drift apart again.
 */
function measurementFingerprint({ env, root, policy, dataset, deriverPath, read } = {}) {
  const engine = engineRevision(env, root, read);
  const pol = policyFingerprint(policy);
  const ds = dataset === undefined ? null : datasetFingerprint(dataset, { deriverPath, read });
  return {
    engineSha: engine.engineSha,
    protoRev: engine.protoRev,
    engineMode: engine.engineMode,
    keyPresence: engine.keyPresence,
    semanticEndpoint: engine.semanticEndpoint,
    policySha: pol.policySha,
    datasetSha: ds ? ds.datasetSha : null,
    graphDigest: ds ? ds.graphDigest : null,
    caseCount: ds ? ds.caseCount : null,
    missingDependencies: engine.missing,
    engine, policy: pol.policy, dataset: ds,
  };
}

/**
 * Are two measurements comparable? Returns an explicit list of breaks instead of a
 * boolean, because a silent "not comparable" is how an era boundary gets argued
 * away later. Each break names the axis, both values, and what it would take to
 * compare them again.
 *
 * A fingerprint missing an axis it should have is reported as a break, NOT coerced
 * into an equality. That matters because the coercion is the trap: `a.keyPresence || {}`
 * on a fingerprint that never carried the field yields '{}' on both sides, which compares
 * equal, so the axis goes permanently silent and every future pair reports 'comparable'
 * -- indistinguishable from the axis having done its job and found nothing wrong. An
 * unknown or absent axis is therefore its own break with axis 'shape'.
 */
const COMPARED_AXES = Object.freeze([
  'protoRev', 'engineSha', 'engineMode', 'keyPresence', 'semanticEndpoint', 'policySha',
]);

function compareFingerprints(a, b) {
  const breaks = [];
  if (!a || !b) {
    breaks.push({ axis: 'presence', from: a ? 'present' : 'absent', to: b ? 'present' : 'absent', why: 'one side has no fingerprint at all' });
    return { comparable: false, breaks };
  }
  for (const name of COMPARED_AXES) {
    const absent = [a, b].filter((f) => !(name in f) || f[name] === undefined).length;
    if (absent) {
      breaks.push({
        axis: 'shape', from: `${name}=${name in a ? 'present' : 'missing'}`, to: `${name}=${name in b ? 'present' : 'missing'}`,
        why: `${absent} fingerprint(s) carry no '${name}' axis; an axis that is absent on both sides compares EQUAL, so refusing to guess is the only way to keep this axis from going silently dead`,
      });
    }
  }
  const axis = (name, from, to, why) => {
    if (String(from) !== String(to)) breaks.push({ axis: name, from, to, why });
  };
  axis('protoRev', a.protoRev, b.protoRev,
    'the scoring contract itself changed; results across revisions are stale BY DEFINITION and must never be compared or promoted across');
  axis('engineSha', a.engineSha, b.engineSha,
    'a file that decides how a query is scored changed; re-run the baseline on the new engine before comparing');
  axis('engineMode', a.engineMode, b.engineMode,
    'online vs offline-deterministic decide differently by construction (a cloud model adjudicates in online mode)');
  // Serialized, not String()-coerced: keyPresence is an object and String({}) is
  // always '[object Object]', so a naive axis() call here would have compared equal on
  // every pair and silently reported a real adjudicator change as comparable.
  axis('keyPresence', canonicalJson(a.keyPresence || {}), canonicalJson(b.keyPresence || {}),
    'a different set of adjudicator credentials was present, so a different cloud model (or no model at all) decided the verdicts');
  axis('semanticEndpoint', a.semanticEndpoint, b.semanticEndpoint,
    'semantic vectors were drawn from a different embedding endpoint or model, so the recall path is not the same measurement');
  axis('policySha', a.policySha, b.policySha,
    'the six knobs differed, so the same evidence yields a different verdict (e.g. matchThreshold 55 vs 50)');
  if (a.datasetSha != null && b.datasetSha != null) {
    axis('datasetSha', a.datasetSha, b.datasetSha,
      'the question set or its deriver changed; a score over different questions is not the same measurement');
    axis('caseCount', a.caseCount, b.caseCount,
      'different number of cases, so percentages are over different denominators');
  }
  return { comparable: breaks.length === 0, breaks };
}

/**
 * Stage statuses that are a consequence of CONFIGURATION, not of a failure.
 *
 *   skipped      the strategy never entered that branch. Verified against the two
 *                guards in intent-draft-trial.js, not inferred from the response:
 *                  semantic -- "if (policy.strategy !== 'rules')"       (line 932)
 *                  model    -- "strategy === 'hybrid' && model !== 'off'
 *                               && selected.some((l) => l.length)"      (line 1034)
 *                So model is skipped for rules/semantic strategy, for model:'off',
 *                and when a query shortlisted no candidate at all.
 *   unavailable  the adjudicator WAS requested but modelRoute() found no API key for
 *                it -- the "else stages.model = 'unavailable'" branch (line 1066).
 *
 * Every one of those causes is a function of (strategy, model, shortlist, env keys).
 * All four are already pinned by an era axis: strategy/model hash into policySha, the
 * shortlist follows from the graph the variant carries, and key presence hashes into
 * keyPresence. compareFingerprints refuses to average two runs differing on any of
 * them, so a skipped channel can never be averaged against a present one. And within
 * one case the shortlist is deterministic, so the SAME case gets the SAME skipped set
 * in every ballot. A skipped channel is not a noisy channel -- it is the same channel,
 * absent, reproducibly. The flaky thing this gate exists to catch is "degraded:": a
 * cloud adjudicator that timed out or returned no structured verdict on one roll.
 *
 * WHY THIS WAS A BUG. Treating skipped as degraded voided every free measurement path.
 * Measured on 223-graph (94 nodes / 163 derived cases, probe over the live /trial):
 *
 *   strategy  model   stages                                     admissible(before)
 *   rules     off     semantic=skipped model=skipped             false
 *   rules     auto    semantic=skipped model=skipped             false
 *   semantic  off     model=skipped                              false
 *   semantic  auto    model=skipped                              false
 *   hybrid    off     model=skipped                              false
 *   hybrid    auto    all ok                                     true   <-- the ONLY one
 *
 * majorityVote then refused with "no ballots found ... nothing was measured", so the
 * loop could measure nothing at all except by paying for the cloud adjudicator -- and
 * model:'off', the ONE move evolution-proposers.js authorizes without allowPaidModel
 * (its stated purpose: "降本探索"), was unmeasurable by construction. A gate that only
 * admits the paid path is not a safety gate, it is a paywall.
 *
 * Anything not listed stays inadmissible (fail-closed, same discipline as an empty
 * stages map): a status string this module has never seen is not evidence of health.
 */
const STABLE_STAGE_STATUSES = Object.freeze(['ok', 'skipped', 'unavailable']);

/**
 * A single vote is admissible as evidence when every stage that RAN reported health.
 * Measured on the sweep: 6 of 120 rows carried a degraded model stage, and 4 of those 6
 * landed on acceptance cases -- so an acceptance table read off those files was partly
 * resting on void evidence. This is the gate #204 uses to refuse such a vote rather than
 * average it in. A channel the policy or the env deliberately did not run (see
 * STABLE_STAGE_STATUSES) is not such a vote: it is reproducible, not flaky.
 */
function voteAdmissible(response) {
  const res = (response && typeof response === 'object' && response.data && typeof response.data === 'object')
    ? response.data : response;
  const stages = (res && res.stages) || null;
  if (!stages || typeof stages !== 'object') {
    return { admissible: false, reason: 'response carries no stages map, so health is unknowable', degraded: [] };
  }
  const degraded = [];
  for (const [name, value] of Object.entries(stages)) {
    const status = typeof value === 'string' ? value : String((value && value.status) || '');
    // Whitelist, not a 'degraded:' prefix check: an unrecognized status is a channel
    // state this module cannot vouch for, and fail-closed is the only honest default.
    if (status && !STABLE_STAGE_STATUSES.includes(status)) degraded.push({ stage: name, status });
  }
  if (degraded.length) {
    return {
      admissible: false,
      reason: `degraded stage(s): ${degraded.map((d) => `${d.stage}=${d.status}`).join(', ')} — this vote is void as evidence of gain OR of no-gain`,
      degraded,
    };
  }
  return { admissible: true, reason: null, degraded: [] };
}

/** Stable key order, so a hash never depends on object property insertion order. */
function canonicalJson(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
}

function sha(text) {
  return crypto.createHash('sha256').update(String(text), 'utf8').digest('hex');
}

/**
 * PROTOREV REVISIONS
 * Bump this when the MEANING of a score changes, not when its implementation does.
 * Implementation changes are caught by engineSha automatically. A revision bump says
 * "every result stamped with a lower number is stale by definition, do not compare,
 * do not promote across it".
 *
 * 1  initial contract: strict_pct over the derived dataset, two-layer attribution
 *    (resultType + causeCode) per tools/case-scoring.js, six-knob policy surface.
 *
 * 2  #209 normalizeGold short-circuit fix. A derived MULTI_INTENT gold expresses its
 *    expected intents ONLY through expected.steps; the old `(candidateIntentIds || [])`
 *    chain short-circuited to [] before reaching the steps fallback, so every such case
 *    normalized to expectedIntents:[] and was rejected by scoreCase as invalid_gold --
 *    a permanent strict:false with no mode. On 223-graph that was 62 of 163 cases (38%),
 *    dragging the multi_intent shape to a flat 0%. The fix changes what strict_pct MEANS
 *    for the same inputs: baseline measured 46.01% -> 60.74% (multi 0% -> 38.7%), verified
 *    on two independent scoring paths. case-scoring.js is NOT in DEPENDENCIES (engineSha
 *    only hashes the lib/ engine files), so no automatic axis catches this -- the manual
 *    bump is what stops a pre-fix run from being judged comparable to a post-fix one and
 *    promotes "we fixed the measurement bug" as if the engine itself gained 35pp.
 */
const PROTO_REV = 2;

module.exports = {
  DEPENDENCIES, ROUTE_FILE, ORCHESTRATION_EXCLUDED, TRANSPORT_EXCLUDED,
  PUBLIC_ENV, CLOUD_KEYS, ADJUDICATOR_KEYS, SCORING_ROUTES,
  STABLE_STAGE_STATUSES,
  ROUTE_FIELDS, FORBIDDEN_ENV, LOCAL_EMBED_DEFAULTS, COMPARED_AXES, PROTO_REV,
  engineRevision, routingConfig, policyFingerprint, datasetFingerprint,
  measurementFingerprint, compareFingerprints, voteAdmissible, canonicalJson, readOptional,
};
