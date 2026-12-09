<template>
  <div class="gi-steps">
    <div
      v-for="(stage, index) in stages"
      :key="stage.key"
      class="gi-stage"
      :class="{ 'is-last': index === stages.length - 1 }"
    >
      <div class="gi-rail">
        <ChatTimelineIcon class="gi-icon" :class="stage.state" width="14" height="14" :name="stage.icon" />
      </div>
      <div class="gi-body">
        <div class="gi-head">
          <span class="gi-name">{{ stage.label }}</span>
          <span class="gi-state" :class="stage.state">{{ stage.stateLabel }}</span>
          <span v-if="stage.ms > 0" class="gi-ms">{{ stage.ms }}ms</span>
          <span v-if="stage.note" class="gi-note">{{ stage.note }}</span>
        </div>
        <div v-if="stage.input" class="gi-io">
          <span class="gi-io-label">{{ t('agentStream.graphIntent.io.input') }}</span>
          <span class="gi-io-value">{{ stage.input }}</span>
        </div>
        <div v-if="stage.output" class="gi-io">
          <span class="gi-io-label">{{ t('agentStream.graphIntent.io.output') }}</span>
          <span class="gi-io-value">{{ stage.output }}</span>
        </div>

        <!-- Per-path detail, collapsed by default. The summary lines above stay
             one line each so four stages still fit on a screen; everything the
             path actually measured lives here behind one click. -->
        <div v-if="stage.detail" class="gi-more">
          <button
            type="button"
            class="gi-more-toggle"
            :aria-expanded="moreOpen[stage.key] ? 'true' : 'false'"
            @click="toggleMore(stage.key)"
          >
            <ChatTimelineIcon
              class="gi-more-chevron"
              width="12"
              height="12"
              :name="moreOpen[stage.key] ? 'chevron-down' : 'chevron-right'"
            />
            {{ t('agentStream.graphIntent.detail.more') }}
          </button>
          <div v-if="moreOpen[stage.key]" class="gi-more-body">
            <div v-if="stage.detail.note" class="gi-more-note">{{ stage.detail.note }}</div>
            <div v-for="(row, ri) in stage.detail.rows" :key="`r${ri}`" class="gi-d-row">
              <span class="gi-d-label">{{ row.label }}</span>
              <span class="gi-d-value">{{ row.value }}</span>
            </div>
            <div v-for="(list, li) in stage.detail.lists" :key="`l${li}`" class="gi-d-list">
              <div class="gi-d-list-title">{{ list.title }}</div>
              <div class="gi-d-chips">
                <span v-for="(item, ii) in list.items" :key="ii" class="gi-chip">{{ item }}</span>
              </div>
            </div>
          </div>
        </div>

        <!-- The judge's own verdict: which candidate it took, whether that
             overruled the blended ranking, and the reason in its words. -->
        <div v-if="stage.key === 'model' && judgment" class="gi-detail">
          <div class="gi-detail-row">
            <span class="gi-detail-label">{{ t('agentStream.graphIntent.detail.judgePicked') }}</span>
            <span class="gi-detail-value">
              {{ judgment.pickedName }}
              <span class="gi-detail-id">{{ judgment.pickedId }}</span>
            </span>
          </div>
          <div class="gi-detail-row">
            <span class="gi-detail-label">{{ t('agentStream.graphIntent.detail.judgeStance') }}</span>
            <span class="gi-detail-value">
              <span v-if="judgment.clarify" class="gi-flag warn">
                {{ t('agentStream.graphIntent.detail.judgeClarify') }}
              </span>
              <span v-else-if="judgment.overruled" class="gi-flag warn">
                {{ t('agentStream.graphIntent.detail.judgeOverruled', { name: judgment.topName }) }}
              </span>
              <span v-else class="gi-flag ok">
                {{ t('agentStream.graphIntent.detail.judgeAgreed') }}
              </span>
            </span>
          </div>
          <div v-if="judgment.clarify && judgment.question" class="gi-detail-row">
            <span class="gi-detail-label">{{ t('agentStream.graphIntent.detail.judgeQuestion') }}</span>
            <span class="gi-detail-value">{{ judgment.question }}</span>
          </div>
          <div v-if="judgment.reason" class="gi-detail-row">
            <span class="gi-detail-label">{{ t('agentStream.graphIntent.detail.judgeReason') }}</span>
            <span class="gi-detail-value">{{ judgment.reason }}</span>
          </div>
        </div>
        <div v-else-if="stage.key === 'model' && !judgment" class="gi-detail">
          <div class="gi-detail-row">
            <span class="gi-detail-value gi-detail-muted">
              {{ t('agentStream.graphIntent.detail.judgeNone') }}
            </span>
          </div>
        </div>

        <!-- The graph annotations behind a clarification. The clarification
             text already quotes them; this names the source so it is clear the
             wording came from the graph author and not from a template. -->
        <div v-if="stage.key === 'verdict' && graphBasis.length" class="gi-detail">
          <div class="gi-detail-row">
            <span class="gi-detail-label">{{ t('agentStream.graphIntent.detail.graphBasisTitle') }}</span>
            <span class="gi-detail-value">
              <div v-for="(row, bi) in graphBasis" :key="bi" class="gi-basis">
                <span class="gi-basis-name">{{ row.name }}</span>
                <span class="gi-basis-note">{{ row.note }}</span>
              </div>
            </span>
          </div>
        </div>

        <!-- The shortlist the verdict was decided on, with the two recall
             scores behind each blended score and the evidence that produced it. -->
        <div v-if="stage.key === 'verdict' && candidates.length" class="gi-cands">
          <button
            type="button"
            class="gi-cands-toggle"
            :aria-expanded="candsOpen ? 'true' : 'false'"
            @click="candsOpen = !candsOpen"
          >
            <ChatTimelineIcon
              class="gi-cands-chevron"
              width="12"
              height="12"
              :name="candsOpen ? 'chevron-down' : 'chevron-right'"
            />
            {{ t('agentStream.graphIntent.detail.candidatesTitle', { count: candidates.length }) }}
          </button>
          <div v-if="candsOpen" class="gi-cand-list">
            <div
              v-for="(cand, ci) in candidates"
              :key="cand.id || ci"
              class="gi-cand"
              :class="{ 'is-picked': cand.picked }"
            >
              <div class="gi-cand-head">
                <span class="gi-cand-rank">{{ ci + 1 }}</span>
                <span class="gi-cand-name">{{ cand.name }}</span>
                <span v-if="cand.intentType" class="gi-cand-type">{{ cand.intentType }}</span>
                <span v-if="cand.picked" class="gi-flag ok">
                  {{ t('agentStream.graphIntent.detail.candSelected') }}
                </span>
                <span class="gi-cand-score">{{ cand.score }}</span>
              </div>
              <div class="gi-cand-scores">
                {{ t('agentStream.graphIntent.detail.candScoreBreakdown', {
                  score: cand.score, local: cand.localScore, sem: cand.semLabel,
                }) }}
                <span v-if="cand.businessObject" class="gi-cand-object">{{ cand.businessObject }}</span>
                <span v-else-if="cand.domain" class="gi-cand-object">{{ cand.domain }}</span>
              </div>
              <!-- What the graph annotation lookup contributed to this candidate:
                   the intents
                   the graph says are confusable with it, and the rule written to
                   tell them apart. This is the input behind a clarification that
                   quotes the graph. One row per rule, not per neighbour: the rule
                   is a pair-level annotation shared by every linked intent. -->
              <div v-if="cand.confusable.length" class="gi-cand-conf">
                <span class="gi-cand-conf-title">
                  {{ t('agentStream.graphIntent.detail.candConfusable', { count: cand.confusableCount }) }}
                </span>
                <div v-for="(conf, fi) in cand.confusable" :key="fi" class="gi-cand-conf-row">
                  <span class="gi-cand-conf-name">{{ conf.names }}</span>
                  <span v-if="conf.note" class="gi-cand-conf-note">{{ conf.note }}</span>
                </div>
              </div>
              <button
                v-if="cand.evidence.length"
                type="button"
                class="gi-cand-ev-toggle"
                :aria-expanded="evOpen[cand.id] ? 'true' : 'false'"
                @click="toggleEvidence(cand.id)"
              >
                {{ t('agentStream.graphIntent.detail.candEvidence', { count: cand.evidence.length }) }}
              </button>
              <ul v-if="cand.evidence.length && evOpen[cand.id]" class="gi-cand-ev">
                <li v-for="(ev, ei) in cand.evidence" :key="ei">{{ ev }}</li>
              </ul>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import ChatTimelineIcon from '@/components/ChatTimelineIcon.vue';

/**
 * The intent pipeline as four vertical stages, each showing what it took in and
 * what it handed on. The engine reports one flag per path, but the flags alone
 * cannot distinguish a semantic path that re-ranked everything from one that
 * embedded a handful, nor a model that judged every segment from one that gave
 * up halfway -- so each row carries the volumes and thresholds that produced the
 * verdict.
 *
 * Rendered from tool_data rather than as HTML: the numbers come from the engine
 * and the rows need real layout, which a v-html summary cannot give.
 */
const props = defineProps<{
  toolData?: Record<string, unknown> | null;
  pending?: boolean;
  success?: boolean;
}>();

const { t } = useI18n();

type StageState = 'ok' | 'skipped' | 'degraded' | 'unavailable' | 'failed' | 'verdict';

/** A key/value line inside a stage's collapsible detail. */
interface DetailRow {
  label: string;
  value: string;
}

/** A titled chip list inside a stage's collapsible detail. */
interface DetailList {
  title: string;
  items: string[];
}

interface StageDetail {
  note?: string;
  rows: DetailRow[];
  lists: DetailList[];
}

// The order the user reads the pipeline in: literal recall, vector recall,
// graph annotation lookup, model verdict. The third stage indexes confusable_with
// edges into a Map and reads each shortlisted candidate's neighbours back out;
// it does not walk the graph, and same_as edges are counted but never followed.
// The stage name below says so instead of claiming reasoning it does not do.
const STAGE_ORDER = ['local', 'semantic', 'graph', 'model'] as const;
const VERDICTS = new Set(['matched', 'clarify', 'no_match']);

const num = (value: unknown): number => {
  const n = Number(value ?? 0);
  return Number.isFinite(n) ? n : 0;
};

const text = (value: unknown): string => String(value ?? '').trim();

/** Read an object out of a payload that may legitimately be null or absent. */
const obj = (value: unknown): Record<string, unknown> | null =>
  value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;

/** A string array out of payload data, with empties dropped. */
const strList = (value: unknown): string[] =>
  Array.isArray(value) ? (value as unknown[]).map((v) => text(v)).filter(Boolean) : [];

/** Length of a payload array; anything that is not an array counts as 0. */
const arrLen = (value: unknown): number => (Array.isArray(value) ? value.length : 0);

interface ConfusableGroup {
  names: string;
  note: string;
}

/** Collapse confusable neighbours that share one annotation.
 *
 *  A `confusable_with` note is written for the *pair*, and every endpoint of
 *  that edge inherits the identical string, so rendering one row per neighbour
 *  repeats a 140-char rule verbatim and implies several rules exist where the
 *  graph states one. Grouping by note keeps each rule once and names every
 *  intent it separates. The raw neighbour count survives separately, because
 *  "linked to 2 intents" and "1 rule" are different facts.
 */
const confusableGroups = (rows: Array<Record<string, unknown>>): { confusable: ConfusableGroup[]; confusableCount: number } => {
  const named = rows
    .map((row) => ({ name: text(row.name), note: text(row.note) }))
    .filter((row) => row.name);
  const groups: ConfusableGroup[] = [];
  const byNote = new Map<string, ConfusableGroup>();
  for (const row of named) {
    if (!row.note) {
      groups.push({ names: row.name, note: '' });
      continue;
    }
    const seen = byNote.get(row.note);
    if (seen) {
      seen.names = seen.names ? `${seen.names}、${row.name}` : row.name;
    } else {
      const group = { names: row.name, note: row.note };
      byNote.set(row.note, group);
      groups.push(group);
    }
  }
  return { confusable: groups, confusableCount: named.length };
};

function stateOf(raw: unknown, failed: boolean): { state: StageState; note: string } {
  if (failed) return { state: 'failed', note: '' };
  const value = text(raw);
  if (!value || value === 'skipped') {
    return { state: 'skipped', note: t('agentStream.graphIntent.state.skipped') };
  }
  if (value === 'ok') return { state: 'ok', note: '' };
  if (value === 'unavailable') {
    return { state: 'unavailable', note: t('agentStream.graphIntent.state.unavailable') };
  }
  if (value.startsWith('degraded')) {
    // The suffix is the engine's own reason and is the only signal for why this
    // path did not contribute, so it is shown verbatim.
    return { state: 'degraded', note: value.slice(value.indexOf(':') + 1).trim() || t('agentStream.graphIntent.state.degraded') };
  }
  return { state: 'degraded', note: value };
}

const ICONS: Record<StageState, string> = {
  ok: 'check-circle',
  verdict: 'ai-search',
  skipped: 'minus-circle',
  degraded: 'help-circle',
  unavailable: 'close-circle',
  failed: 'close-circle',
};

/** Drop rows whose value is empty so the detail block has no blank lines. */
const rows = (pairs: Array<[string, string]>): DetailRow[] =>
  pairs.filter(([, v]) => v !== '').map(([label, value]) => ({ label, value }));

const stages = computed(() => {
  const data = (props.toolData ?? {}) as Record<string, unknown>;
  const rawStages = (data.stages ?? {}) as Record<string, unknown>;
  const timings = (data.stage_timings ?? data.stageTimings ?? {}) as Record<string, unknown>;
  const stats = (data.stats ?? {}) as Record<string, unknown>;
  const policy = (data.policy ?? {}) as Record<string, unknown>;
  const candidates = Array.isArray(data.candidates) ? (data.candidates as Array<Record<string, unknown>>) : [];
  const failed = props.success === false;
  const errText = text(data.error);

  // Per-path detail blocks. Each is null when that path never ran, which is a
  // different statement from a block full of zeros, so absence is preserved.
  const localStats = obj(stats.local);
  const semanticStats = obj(stats.semantic);
  const graphStats = obj(stats.graph);
  const modelStats = obj(stats.model);

  const query = text(data.query);
  const intentCount = num(data.intent_count);
  const scored = num(stats.scoredCandidates);
  const hits = num(stats.localHits);
  const pool = num(stats.semanticPool);
  const shortlisted = num(stats.shortlisted);
  const judged = num(stats.judged);
  const topK = num(policy.topK);
  const segments = arrLen(data.segments) || 1;

  const out: Array<{
    key: string;
    label: string;
    state: StageState;
    stateLabel: string;
    icon: string;
    ms: number;
    note: string;
    input: string;
    output: string;
    detail: StageDetail | null;
  }> = [];

  STAGE_ORDER.forEach((key) => {
    const stageState = stateOf(rawStages[key], failed);
    const state = stageState.state;
    let note = stageState.note;
    const done = state === 'ok';
    const skipped = state === 'skipped';
    let input = '';
    let output = '';
    let detail: StageDetail | null = null;

    if (key === 'local') {
      // Input is the literal signals the path derived from the question, not
      // just the question: those are what every score below is built from.
      input = query
        ? t('agentStream.graphIntent.io.localIn', { query })
        : '';
      output = done && scored
        ? t('agentStream.graphIntent.io.localOut', { scored, hits })
        : (skipped ? '' : t('agentStream.graphIntent.io.localOutEmpty'));
      if (localStats) {
        const actionMismatch = num(localStats.actionMismatches);
        const qualifierGap = num(localStats.qualifierGaps);
        detail = {
          rows: rows([
            [t('agentStream.graphIntent.detail.localSignals'), t('agentStream.graphIntent.detail.localSignalValues', {
              exact: num(localStats.exactExpressions),
              near: num(localStats.nearExpressions),
              objects: num(localStats.objectHits),
              partial: num(localStats.partialObjectHits),
            })],
            [t('agentStream.graphIntent.detail.localPenalties'), t('agentStream.graphIntent.detail.localPenaltyValues', {
              negatives: num(localStats.negativeHits),
              actionMismatch,
              qualifierGap,
            })],
            [t('agentStream.graphIntent.detail.localAction'), strList(localStats.actions).join('、')
              || t('agentStream.graphIntent.detail.none')],
          ]),
          lists: [
            { title: t('agentStream.graphIntent.detail.localTopics'), items: strList(localStats.topics) },
            { title: t('agentStream.graphIntent.detail.localExpressions'), items: strList(localStats.expressions) },
            { title: t('agentStream.graphIntent.detail.localObjects'), items: strList(localStats.objects) },
            { title: t('agentStream.graphIntent.detail.localNegatives'), items: strList(localStats.negatives) },
          ].filter((l) => l.items.length > 0),
        };
      } else if (!skipped) {
        // The path ran but reported nothing: say so rather than showing an
        // empty block that reads like a zero result.
        detail = { note: t('agentStream.graphIntent.detail.noDetail'), rows: [], lists: [] };
      }
    } else if (key === 'semantic') {
      if (skipped) {
        output = t('agentStream.graphIntent.io.semanticSkipped');
      } else {
        input = pool ? t('agentStream.graphIntent.io.semanticIn', { pool }) : '';
        // The fusion weights are configuration; what this run actually did is
        // the reorder count and the semantic high-water mark.
        output = done && semanticStats
          ? t('agentStream.graphIntent.io.semanticOut', {
              embedded: num(semanticStats.embedded),
              max: num(semanticStats.semanticMax),
              reordered: num(semanticStats.rankChanges),
            })
          : (done ? t('agentStream.graphIntent.io.semanticOutFallback') : '');
      }
      if (semanticStats) {
        const caps = obj(semanticStats.caps);
        const topSemantic = Array.isArray(semanticStats.topSemantic)
          ? (semanticStats.topSemantic as Array<Record<string, unknown>>) : [];
        // A qualifier no candidate satisfies carries no signal, so the engine
        // reports the rate and declines to cap. Without saying so here the local
        // stage's "N intents lack the qualifier" sits next to this stage's
        // "qualifier capped 0" and reads as a contradiction rather than a
        // deliberate refusal to penalise everyone equally.
        const capInert = semanticStats.qualifierCapInert === true;
        const capInertRate = Math.round(num(semanticStats.qualifierGapRate) * 100);
        detail = {
          rows: rows([
            [t('agentStream.graphIntent.detail.semanticCost'), t('agentStream.graphIntent.detail.semanticCostValue', {
              pool: num(semanticStats.pool), embedded: num(semanticStats.embedded),
            })],
            [t('agentStream.graphIntent.detail.semanticScores'), t('agentStream.graphIntent.detail.semanticScoreValues', {
              max: num(semanticStats.semanticMax), mean: num(semanticStats.semanticMean),
            })],
            [t('agentStream.graphIntent.detail.semanticEvidence'), t('agentStream.graphIntent.detail.semanticEvidenceValue', {
              count: num(semanticStats.semanticEvidence),
            })],
            [t('agentStream.graphIntent.detail.semanticRank'), t('agentStream.graphIntent.detail.semanticRankValue', {
              changes: num(semanticStats.rankChanges),
            })],
            [t('agentStream.graphIntent.detail.semanticCaps'), caps
              ? t('agentStream.graphIntent.detail.semanticCapValues', {
                  actionMismatch: num(caps.actionMismatch),
                  negative: num(caps.negative),
                  qualifierGap: num(caps.qualifierGap),
                })
              : ''],
            // Only rendered when the cap was declined: the number alone would
            // show "qualifier 0" with no explanation of why a qualifier that no
            // candidate satisfied did not penalise anyone.
            [t('agentStream.graphIntent.detail.semanticCapInert'), capInert
              ? t('agentStream.graphIntent.detail.semanticCapInertValue', { rate: capInertRate })
              : ''],
          ]),
          lists: [{
            title: t('agentStream.graphIntent.detail.semanticTop'),
            items: topSemantic.map((s) => t('agentStream.graphIntent.detail.semanticTopItem', {
              name: text(s.name), sem: num(s.semanticScore), local: num(s.localScore), score: num(s.score),
            })),
          }].filter((l) => l.items.length > 0),
        };
      } else if (!skipped) {
        detail = { note: t('agentStream.graphIntent.detail.noDetail'), rows: [], lists: [] };
      }
    } else if (key === 'graph') {
      if (skipped) {
        output = t('agentStream.graphIntent.io.graphSkipped');
      } else {
        input = graphStats
          ? t('agentStream.graphIntent.io.graphIn', {
              edges: num(graphStats.edgesScanned),
              intents: intentCount || scored / segments,
            })
          : '';
        output = done && graphStats
          ? t('agentStream.graphIntent.io.graphOut', {
              confusable: num(graphStats.confusableUsable),
              equivalent: num(graphStats.equivalentUsable),
              annotated: num(graphStats.annotatedCandidates),
            })
          : '';
      }
      if (graphStats) {
        // Dangling edges are ones whose far end is not a leaf intent; reporting
        // them says why the usable count is below the raw edge count.
        const confusableDangling = num(graphStats.confusableDangling);
        const equivalentDangling = num(graphStats.equivalentDangling);
        const contradictory = num(graphStats.contradictoryPairs);
        detail = {
          rows: rows([
            [t('agentStream.graphIntent.detail.graphEdges'), t('agentStream.graphIntent.detail.graphEdgeValues', {
              scanned: num(graphStats.edgesScanned), hierarchy: num(graphStats.hierarchyEdges),
            })],
            [t('agentStream.graphIntent.detail.graphConfusable'), t('agentStream.graphIntent.detail.graphConfusableValues', {
              usable: num(graphStats.confusableUsable), annotated: num(graphStats.annotatedNeighbors),
            })],
            [t('agentStream.graphIntent.detail.graphEquivalent'), t('agentStream.graphIntent.detail.graphEquivalentValues', {
              usable: num(graphStats.equivalentUsable),
            })],
            [t('agentStream.graphIntent.detail.graphCoverage'), t('agentStream.graphIntent.detail.graphCoverageValues', {
              intents: num(graphStats.intentsWithNeighbors),
              annotated: num(graphStats.annotatedCandidates),
            })],
            // Both of these are data defects, not results: the first means an
            // edge points at something this draft dropped, the second that the
            // graph labels one pair two contradictory ways.
            [t('agentStream.graphIntent.detail.graphDangling'),
              (confusableDangling || equivalentDangling)
                ? t('agentStream.graphIntent.detail.graphDanglingValues', {
                    confusable: confusableDangling, equivalent: equivalentDangling,
                  })
                : ''],
            [t('agentStream.graphIntent.detail.graphContradictory'),
              contradictory ? String(contradictory) : ''],
          ]),
          note: contradictory
            ? t('agentStream.graphIntent.detail.graphContradictoryNote')
            : '',
          lists: [],
        };
      } else if (!skipped) {
        detail = { note: t('agentStream.graphIntent.detail.noDetail'), rows: [], lists: [] };
      }
    } else if (state === 'degraded' || state === 'failed') {
      // The engine's reason wins over the model id: it is why this path failed.
      output = t('agentStream.graphIntent.io.modelSkipped');
      // What was sent still matters when the verdict failed: it is the only
      // thing that shows the shortlist the judge could not answer for.
      if (modelStats) {
        const submitted = Array.isArray(modelStats.submitted)
          ? (modelStats.submitted as Array<Record<string, unknown>>) : [];
        detail = {
          note: text(modelStats.degraded) ? t('agentStream.graphIntent.detail.modelFailedNote', {
            error: text(modelStats.degraded),
          }) : '',
          rows: [],
          lists: [{
            title: t('agentStream.graphIntent.detail.modelSubmittedTitle', { count: submitted.length }),
            items: submitted.map((s) => t('agentStream.graphIntent.detail.modelSubmittedItem', {
              name: text(s.name), score: num(s.score),
            })),
          }].filter((l) => l.items.length > 0),
        };
      }
    } else {
      // The routed model id belongs on this row: it tells you which judge ran.
      note = text(data.model);
      if (skipped) {
        output = t('agentStream.graphIntent.io.modelSkipped');
      } else {
        input = shortlisted
          ? t('agentStream.graphIntent.io.modelIn', { count: shortlisted, topK: topK || shortlisted })
          : '';
        output = done ? t('agentStream.graphIntent.io.modelOut', { judged }) : '';
      }
      if (modelStats) {
        const submitted = Array.isArray(modelStats.submitted)
          ? (modelStats.submitted as Array<Record<string, unknown>>) : [];
        detail = {
          note: text(modelStats.degraded) ? t('agentStream.graphIntent.detail.modelFailedNote', {
            error: text(modelStats.degraded),
          }) : '',
          rows: rows([
            [t('agentStream.graphIntent.detail.modelJudged'), String(num(modelStats.judged))],
          ]),
          lists: [{
            title: t('agentStream.graphIntent.detail.modelSubmittedTitle', { count: submitted.length }),
            items: submitted.map((s) => t('agentStream.graphIntent.detail.modelSubmittedItem', {
              name: text(s.name), score: num(s.score),
            })),
          }].filter((l) => l.items.length > 0),
        };
      } else if (!skipped && state !== 'unavailable') {
        detail = { note: t('agentStream.graphIntent.detail.noDetail'), rows: [], lists: [] };
      }
    }

    out.push({
      key,
      label: t(`agentStream.graphIntent.steps.${key}`),
      state,
      stateLabel: stateLabelOf(state),
      icon: ICONS[state],
      ms: num(timings[key]),
      note,
      input,
      output,
      detail,
    });
  });

  // Verdict row: the thresholds it was decided against and the intent chosen.
  const statusKey = text(data.status);
  const selectedId = text(data.selected_id);
  // No candidates[0] fallback: an empty selected_id means the engine did not
  // pick anything (clarify / no_match), and naming the top scorer here would
  // contradict the verdict badge on the same row.
  const picked = selectedId ? candidates.find((c) => text(c.id) === selectedId) : undefined;
  const match = num(policy.matchThreshold);
  const clarify = num(policy.clarifyThreshold);
  const margin = num(policy.ambiguityMargin);
  const verdictInput = match || clarify
    ? t('agentStream.graphIntent.io.verdictIn', { match, clarify, margin })
    : '';
  let verdictOutput = '';
  if (VERDICTS.has(statusKey)) {
    verdictOutput = picked
      ? t('agentStream.graphIntent.io.verdictOut', {
          name: text(picked.name),
          score: num(picked.score),
        })
      : t(`agentStream.graphIntent.verdict.${statusKey}`);
  }

  out.push({
    key: 'verdict',
    label: t('agentStream.graphIntent.steps.verdict'),
    state: failed ? 'failed' : 'verdict',
    stateLabel: failed
      ? t('agentStream.graphIntent.state.failed')
      : (VERDICTS.has(statusKey) ? t(`agentStream.graphIntent.verdict.${statusKey}`) : ''),
    icon: failed ? ICONS.failed : ICONS.verdict,
    ms: 0,
    // The engine's own reason is the explanation for the verdict; on failure
    // the error text takes its place.
    note: failed ? errText : text(data.reason),
    input: verdictInput,
    output: verdictOutput,
    detail: null,
  });

  return out;
});

/** The shortlist the verdict was decided on. Open by default because the user
 *  asked to see the top candidates; each evidence list stays collapsed. */
const candsOpen = ref(true);
const evOpen = reactive<Record<string, boolean>>({});
/** Per-stage detail panels. Collapsed by default: the summary lines are what
 *  should fit on a screen, the numbers behind them are one click away. */
const moreOpen = reactive<Record<string, boolean>>({});

function toggleMore(key: string): void {
  moreOpen[key] = !moreOpen[key];
}

/** The graph annotations the verdict was based on, when it cited any. */
const graphBasis = computed(() => {
  const data = (props.toolData ?? {}) as Record<string, unknown>;
  const basis = data.graph_basis ?? data.graphBasis;
  if (!Array.isArray(basis)) return [];
  return (basis as Array<Record<string, unknown>>)
    .map((row) => ({ name: text(row.name), note: text(row.note) }))
    .filter((row) => row.note);
});


function toggleEvidence(id: string): void {
  evOpen[id] = !evOpen[id];
}

const candidates = computed(() => {
  const data = (props.toolData ?? {}) as Record<string, unknown>;
  const list = Array.isArray(data.candidates) ? (data.candidates as Array<Record<string, unknown>>) : [];
  const selectedId = text(data.selected_id);
  return list.map((c) => ({
    id: text(c.id),
    name: text(c.name) || text(c.id),
    intentType: text(c.intentType),
    businessObject: text(c.businessObject),
    domain: text(c.domain),
    score: num(c.score),
    localScore: num(c.localScore),
    // A null semantic score means the semantic path never scored this candidate
    // (rules-only strategy), which reads differently from a genuine zero.
    semLabel: c.semanticScore === null || c.semanticScore === undefined
      ? t('agentStream.graphIntent.detail.candSemanticNone')
      : String(num(c.semanticScore)),
    evidence: Array.isArray(c.evidence) ? (c.evidence as unknown[]).map((e) => text(e)).filter(Boolean) : [],
    // What the graph-reasoning stage attached: confusable neighbours, each with
    // the distinction rule the graph author wrote for it (empty when the edge
    // carries no annotation). A confusable_with note describes the *pair*, and
    // every endpoint of that edge inherits the identical string, so the rows are
    // grouped by note here: one rule shown once, naming all intents it separates.
    // The raw neighbour count is kept separately for the heading.
    ...confusableGroups(Array.isArray(c.confusable) ? (c.confusable as Array<Record<string, unknown>>) : []),
    picked: !!selectedId && text(c.id) === selectedId,
  }));
});

/** The judge's raw verdict. Absent when no judge ran, which is itself worth
 *  stating: the verdict then came from scores alone. */
const judgment = computed(() => {
  const data = (props.toolData ?? {}) as Record<string, unknown>;
  const j = data.judgment;
  if (!j || typeof j !== 'object') return null;
  const raw = j as Record<string, unknown>;
  const pickedId = text(raw.id);
  const topId = text(raw.topCandidateId);
  const list = Array.isArray(data.candidates) ? (data.candidates as Array<Record<string, unknown>>) : [];
  const picked = list.find((c) => text(c.id) === pickedId);
  return {
    pickedId,
    pickedName: text(picked && picked.name) || pickedId || t('agentStream.graphIntent.detail.judgeNoPick'),
    // An overrule is when the judge took something other than the candidate the
    // blended ranking put first; that is the case worth surfacing.
    overruled: !!pickedId && !!topId && pickedId !== topId,
    topName: text(raw.topCandidateName) || topId,
    clarify: raw.clarify === true,
    question: text(raw.question),
    reason: text(raw.reason),
  };
});

// The badge carries one word; the engine's reason for a degraded path is shown
// beside it rather than crammed into the badge.
function stateLabelOf(state: StageState): string {
  if (state === 'ok') return t('agentStream.graphIntent.state.ok');
  if (state === 'skipped') return t('agentStream.graphIntent.state.skipped');
  if (state === 'degraded') return t('agentStream.graphIntent.state.degraded');
  if (state === 'unavailable') return t('agentStream.graphIntent.state.unavailable');
  if (state === 'failed') return t('agentStream.graphIntent.state.failed');
  return '';
}
</script>

<style scoped lang="less">
.gi-steps {
  padding: 6px 0 2px;
}

.gi-stage {
  position: relative;
  display: flex;
  gap: 8px;
  padding-bottom: 12px;

  // Trunk line between stage icons, matching the pipeline tree convention.
  &:not(.is-last) .gi-rail::after {
    content: '';
    position: absolute;
    left: 6px;
    top: 18px;
    bottom: 0;
    width: 0;
    border-left: 1px solid var(--agent-step-line-color);
  }

  &.is-last {
    padding-bottom: 2px;
  }
}

.gi-rail {
  position: relative;
  flex-shrink: 0;
  width: 14px;
  padding-top: 2px;
}

.gi-icon {
  display: block;

  &.ok,
  &.verdict {
    color: var(--td-brand-color);
  }

  &.skipped {
    color: var(--td-text-color-placeholder);
  }

  &.degraded {
    color: var(--td-warning-color);
  }

  &.unavailable,
  &.failed {
    color: var(--td-error-color);
  }
}

.gi-body {
  flex: 1;
  min-width: 0;
}

.gi-head {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px;
  font-size: var(--agent-step-summary-size);
  line-height: 1.5;
}

.gi-name {
  color: var(--agent-step-color);
  font-weight: 500;
}

.gi-state {
  font-size: var(--app-text-sm);
  padding: 0 5px;
  border-radius: var(--td-radius-default);
  background: var(--td-bg-color-component);
  color: var(--td-text-color-placeholder);

  &.ok,
  &.verdict {
    color: var(--td-brand-color);
    background: color-mix(in srgb, var(--td-brand-color) 10%, transparent);
  }

  &.degraded {
    color: var(--td-warning-color);
    background: color-mix(in srgb, var(--td-warning-color) 12%, transparent);
  }

  &.unavailable,
  &.failed {
    color: var(--td-error-color);
    background: color-mix(in srgb, var(--td-error-color) 10%, transparent);
  }
}

.gi-ms {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
  font-variant-numeric: tabular-nums;
}

.gi-note {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.gi-io {
  display: flex;
  gap: 6px;
  margin-top: 3px;
  font-size: var(--app-text-sm);
  line-height: 1.55;
}

.gi-io-label {
  flex-shrink: 0;
  color: var(--td-text-color-placeholder);

  &::after {
    content: '';
  }
}

.gi-io-value {
  min-width: 0;
  color: var(--agent-step-color);
  word-break: break-word;
}

.gi-detail {
  margin-top: 6px;
  padding: 6px 8px;
  border-radius: var(--td-radius-default);
  background: var(--td-bg-color-container-hover);
}

.gi-detail-row {
  display: flex;
  gap: 6px;
  font-size: var(--app-text-sm);
  line-height: 1.6;
}

.gi-detail-label {
  flex-shrink: 0;
  min-width: 60px;
  color: var(--td-text-color-placeholder);
}

.gi-detail-value {
  min-width: 0;
  color: var(--agent-step-color);
  word-break: break-word;
}

.gi-detail-muted {
  color: var(--td-text-color-placeholder);
}

.gi-detail-id {
  margin-left: 4px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  font-family: var(--td-font-family-medium);
  word-break: break-all;
}

.gi-flag {
  display: inline-block;
  padding: 0 5px;
  font-size: var(--app-text-xs);
  border-radius: var(--td-radius-default);

  &.ok {
    color: var(--td-brand-color);
    background: color-mix(in srgb, var(--td-brand-color) 10%, transparent);
  }

  &.warn {
    color: var(--td-warning-color);
    background: color-mix(in srgb, var(--td-warning-color) 12%, transparent);
  }
}

.gi-cands {
  margin-top: 6px;
}

.gi-cands-toggle,
.gi-cand-ev-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: none;
  background: none;
  cursor: pointer;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);

  &:hover {
    color: var(--td-brand-color);
  }
}

.gi-cands-chevron {
  flex-shrink: 0;
}

.gi-cand-list {
  margin-top: 5px;
  padding-left: 16px;
  border-left: 1px solid var(--agent-step-line-color);
}

.gi-cand {
  padding: 4px 0;

  & + .gi-cand {
    border-top: 1px dashed var(--agent-step-line-color);
  }

  &.is-picked .gi-cand-name {
    color: var(--td-brand-color);
    font-weight: 500;
  }
}

.gi-cand-head {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px;
  font-size: var(--app-text-sm);
  line-height: 1.5;
}

.gi-cand-rank {
  flex-shrink: 0;
  min-width: 14px;
  color: var(--td-text-color-placeholder);
  font-variant-numeric: tabular-nums;
}

.gi-cand-name {
  color: var(--agent-step-color);
  word-break: break-word;
}

.gi-cand-type {
  padding: 0 4px;
  font-size: var(--app-text-xs);
  border-radius: var(--td-radius-default);
  color: var(--td-text-color-placeholder);
  background: var(--td-bg-color-component);
}

.gi-cand-score {
  margin-left: auto;
  color: var(--agent-step-color);
  font-variant-numeric: tabular-nums;
}

.gi-cand-scores {
  padding-left: 20px;
  font-size: var(--app-text-xs);
  line-height: 1.5;
  color: var(--td-text-color-placeholder);
}

.gi-cand-object {
  margin-left: 6px;
}

.gi-cand-ev-toggle {
  margin-left: 20px;
}

.gi-cand-ev {
  margin: 2px 0 0 20px;
  padding-left: 16px;
  list-style: disc;
  font-size: var(--app-text-xs);
  line-height: 1.6;
  color: var(--td-text-color-placeholder);
}

/* Per-stage collapsible detail. Same interaction pattern as the candidate
   breakdown above, so one affordance means the same thing everywhere. */
.gi-more {
  margin-top: 3px;
}

.gi-more-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: none;
  background: none;
  cursor: pointer;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);

  &:hover {
    color: var(--td-brand-color);
  }
}

.gi-more-chevron {
  flex-shrink: 0;
}

.gi-more-body {
  margin-top: 5px;
  padding: 6px 8px;
  border-radius: var(--td-radius-default);
  background: var(--td-bg-color-container-hover);
}

.gi-more-note {
  font-size: var(--app-text-xs);
  line-height: 1.55;
  color: var(--td-warning-color);
}

.gi-d-row {
  display: flex;
  gap: 6px;
  font-size: var(--app-text-sm);
  line-height: 1.6;
}

.gi-d-label {
  flex-shrink: 0;
  min-width: 60px;
  color: var(--td-text-color-placeholder);
}

.gi-d-value {
  min-width: 0;
  color: var(--agent-step-color);
  word-break: break-word;
  font-variant-numeric: tabular-nums;
}

.gi-d-list {
  margin-top: 4px;
}

.gi-d-list-title {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
}

.gi-d-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 3px;
}

.gi-chip {
  padding: 0 5px;
  font-size: var(--app-text-xs);
  line-height: 18px;
  border-radius: var(--td-radius-default);
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-component);
  word-break: break-word;
}

/* The graph annotations a clarification was built from. */
.gi-basis {
  & + .gi-basis {
    margin-top: 3px;
  }
}

.gi-basis-name {
  margin-right: 4px;
  color: var(--td-brand-color);
}

.gi-basis-note {
  color: var(--agent-step-color);
}

/* Confusable neighbours attached to a candidate by the graph annotation index. */
.gi-cand-conf {
  margin-left: 20px;
  padding-left: 8px;
  border-left: 1px solid var(--agent-step-line-color);
}

.gi-cand-conf-title {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
}

.gi-cand-conf-row {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 2px;
  font-size: var(--app-text-xs);
  line-height: 1.5;
}

.gi-cand-conf-name {
  flex-shrink: 0;
  color: var(--agent-step-color);
}

.gi-cand-conf-note {
  min-width: 0;
  color: var(--td-text-color-placeholder);
  word-break: break-word;
}
</style>
