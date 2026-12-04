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
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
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
  const picked = candidates.find((c) => text(c.id) === selectedId) || candidates[0];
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
</style>
