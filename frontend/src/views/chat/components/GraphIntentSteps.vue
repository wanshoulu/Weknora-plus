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

const STAGE_ORDER = ['local', 'semantic', 'model'] as const;
const VERDICTS = new Set(['matched', 'clarify', 'no_match']);

const num = (value: unknown): number => {
  const n = Number(value ?? 0);
  return Number.isFinite(n) ? n : 0;
};

const text = (value: unknown): string => String(value ?? '').trim();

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

const stages = computed(() => {
  const data = (props.toolData ?? {}) as Record<string, unknown>;
  const rawStages = (data.stages ?? {}) as Record<string, unknown>;
  const timings = (data.stage_timings ?? data.stageTimings ?? {}) as Record<string, unknown>;
  const stats = (data.stats ?? {}) as Record<string, unknown>;
  const policy = (data.policy ?? {}) as Record<string, unknown>;
  const candidates = Array.isArray(data.candidates) ? (data.candidates as Array<Record<string, unknown>>) : [];
  const failed = props.success === false;
  const errText = text(data.error);

  const query = text(data.query);
  const scored = num(stats.scoredCandidates);
  const hits = num(stats.localHits);
  const pool = num(stats.semanticPool);
  const shortlisted = num(stats.shortlisted);
  const judged = num(stats.judged);
  const topK = num(policy.topK);

  const rows: Array<{
    key: string;
    label: string;
    state: StageState;
    stateLabel: string;
    icon: string;
    ms: number;
    note: string;
    input: string;
    output: string;
  }> = [];

  STAGE_ORDER.forEach((key) => {
    const stageState = stateOf(rawStages[key], failed);
    const state = stageState.state;
    let note = stageState.note;
    const done = state === 'ok';
    const skipped = state === 'skipped';
    let input = '';
    let output = '';

    if (key === 'local') {
      input = query ? t('agentStream.graphIntent.io.localIn', { query }) : '';
      output = done && scored
        ? t('agentStream.graphIntent.io.localOut', { scored, hits })
        : (skipped ? '' : t('agentStream.graphIntent.io.localOutEmpty'));
    } else if (key === 'semantic') {
      if (skipped) {
        output = t('agentStream.graphIntent.io.semanticSkipped');
      } else {
        input = pool ? t('agentStream.graphIntent.io.semanticIn', { pool }) : '';
        output = done ? t('agentStream.graphIntent.io.semanticOut') : '';
      }
    } else if (state === 'degraded' || state === 'failed') {
      // The engine's reason wins over the model id: it is why this path failed.
      output = t('agentStream.graphIntent.io.modelSkipped');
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
    }

    rows.push({
      key,
      label: t(`agentStream.graphIntent.steps.${key}`),
      state,
      stateLabel: stateLabelOf(state),
      icon: ICONS[state],
      ms: num(timings[key]),
      note,
      input,
      output,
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

  rows.push({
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
  });

  return rows;
});

/** The shortlist the verdict was decided on. Open by default because the user
 *  asked to see the top candidates; each evidence list stays collapsed. */
const candsOpen = ref(true);
const evOpen = reactive<Record<string, boolean>>({});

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
    score: num(c.score),
    localScore: num(c.localScore),
    // A null semantic score means the semantic path never scored this candidate
    // (rules-only strategy), which reads differently from a genuine zero.
    semLabel: c.semanticScore === null || c.semanticScore === undefined
      ? t('agentStream.graphIntent.detail.candSemanticNone')
      : String(num(c.semanticScore)),
    evidence: Array.isArray(c.evidence) ? (c.evidence as unknown[]).map((e) => text(e)).filter(Boolean) : [],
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
  font-size: 12px;
  padding: 0 5px;
  border-radius: var(--td-radius-default, 3px);
  background: var(--td-bg-color-component, rgba(0, 0, 0, 0.05));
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
  font-size: 12px;
  color: var(--td-text-color-placeholder);
  font-variant-numeric: tabular-nums;
}

.gi-note {
  font-size: 12px;
  color: var(--td-text-color-placeholder);
}

.gi-io {
  display: flex;
  gap: 6px;
  margin-top: 3px;
  font-size: 12px;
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
  border-radius: var(--td-radius-default, 3px);
  background: var(--td-bg-color-container-hover, rgba(0, 0, 0, 0.03));
}

.gi-detail-row {
  display: flex;
  gap: 6px;
  font-size: 12px;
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
  font-size: 11px;
  color: var(--td-text-color-placeholder);
  font-family: var(--td-font-family-medium, monospace);
  word-break: break-all;
}

.gi-flag {
  display: inline-block;
  padding: 0 5px;
  font-size: 11px;
  border-radius: var(--td-radius-default, 3px);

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
  font-size: 12px;
  color: var(--td-text-color-secondary, var(--agent-step-color));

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
  font-size: 12px;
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
  font-size: 11px;
  border-radius: var(--td-radius-default, 3px);
  color: var(--td-text-color-placeholder);
  background: var(--td-bg-color-component, rgba(0, 0, 0, 0.05));
}

.gi-cand-score {
  margin-left: auto;
  color: var(--agent-step-color);
  font-variant-numeric: tabular-nums;
}

.gi-cand-scores {
  padding-left: 20px;
  font-size: 11px;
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
  font-size: 11px;
  line-height: 1.6;
  color: var(--td-text-color-placeholder);
}
</style>
