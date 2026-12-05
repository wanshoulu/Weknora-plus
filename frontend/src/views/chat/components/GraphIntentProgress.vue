<template>
  <div class="gi-live">
    <div v-for="row in rows" :key="row.key" class="gi-live-row">
      <ChatTimelineIcon
        class="gi-live-icon"
        :class="row.state"
        width="13"
        height="13"
        :name="row.icon"
      />
      <span class="gi-live-name">{{ row.label }}</span>
      <span v-if="row.ms" class="gi-live-ms">{{ row.ms }}ms</span>
      <span v-if="row.summary" class="gi-live-summary">{{ row.summary }}</span>
      <span v-else-if="row.note" class="gi-live-note" :class="row.state">{{ row.note }}</span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import ChatTimelineIcon from '@/components/ChatTimelineIcon.vue';

/**
 * The live half of the intent pipeline: while the trial is still running, the
 * backend re-emits this tool_call with every stage it has finished so far, and
 * this renders that list one row per path.
 *
 * Deliberately not the same component as GraphIntentSteps. That one reports a
 * finished trial and needs the full stage report -- scores, caps, candidates,
 * the judge's verdict. While the run is in flight none of that exists yet, and
 * what the user actually needs to know is narrower: which path is working now
 * and what the ones before it found. Reusing the finished-trial component would
 * mean rendering four empty detail blocks against data that has not arrived.
 *
 * The row set is open on purpose. The backend adds a "load" row for reading the
 * graph, which is not one of the engine's four stages and costs about as much as
 * the trial that follows it; a fixed four-row list would hide exactly the wait
 * the user is staring at.
 */
const props = defineProps<{
  stageProgress?: unknown;
}>();

const { t } = useI18n();

/** Stages named in the payload but absent from the label table. */
const KNOWN = new Set(['load', 'local', 'semantic', 'graph', 'model']);

const num = (value: unknown): number => {
  const n = Number(value ?? 0);
  return Number.isFinite(n) ? n : 0;
};

const text = (value: unknown): string => String(value ?? '').trim();

const obj = (value: unknown): Record<string, unknown> | null =>
  value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;

/** One stage's result line. Each summary carries exactly the numbers the
 *  matching io.* string interpolates, so a live row and the finished report say
 *  the same thing about the same path in the same words. */
function summaryOf(stage: string, summary: Record<string, unknown> | null): string {
  if (!summary) return '';
  switch (stage) {
    case 'load':
      return t('agentStream.graphIntent.io.loadOut', { nodes: num(summary.nodes) });
    case 'local':
      return t('agentStream.graphIntent.io.localOut', {
        scored: num(summary.scored), hits: num(summary.hits),
      });
    case 'semantic':
      return t('agentStream.graphIntent.io.semanticOut', {
        embedded: num(summary.embedded), max: num(summary.max), reordered: num(summary.reordered),
      });
    case 'graph':
      return t('agentStream.graphIntent.io.graphOut', {
        confusable: num(summary.confusable), equivalent: num(summary.equivalent),
        annotated: num(summary.annotated),
      });
    case 'model':
      return t('agentStream.graphIntent.io.modelOut', { judged: num(summary.judged) });
    default:
      return '';
  }
}

const ICONS: Record<string, string> = {
  running: 'play-circle',
  ok: 'check-circle',
  skipped: 'minus-circle',
  degraded: 'help-circle',
  unavailable: 'close-circle',
};

/** Map an engine stage flag onto one badge. Engine flags carry a reason after a
 *  colon ("degraded: connect ECONNREFUSED"), and that reason is the only
 *  explanation of why a path contributed nothing, so it is kept verbatim. */
function stateOf(raw: string): { state: string; note: string } {
  if (raw === 'running') return { state: 'running', note: '' };
  if (raw === 'ok') return { state: 'ok', note: '' };
  if (raw === 'skipped') {
    return { state: 'skipped', note: t('agentStream.graphIntent.state.skipped') };
  }
  if (raw === 'unavailable') {
    return { state: 'unavailable', note: t('agentStream.graphIntent.state.unavailable') };
  }
  if (raw.startsWith('degraded')) {
    const reason = raw.slice(raw.indexOf(':') + 1).trim();
    return { state: 'degraded', note: reason || t('agentStream.graphIntent.state.degraded') };
  }
  return { state: 'degraded', note: raw };
}

const rows = computed(() => {
  const list = Array.isArray(props.stageProgress) ? props.stageProgress : [];
  return list
    .map((entry) => obj(entry))
    .filter((entry): entry is Record<string, unknown> => entry !== null && KNOWN.has(text(entry.stage)))
    .map((entry) => {
      const stage = text(entry.stage);
      const { state, note } = stateOf(text(entry.state));
      const summary = summaryOf(stage, obj(entry.summary));
      return {
        key: stage,
        // An unnamed stage would render as an empty row; the key table is the
        // label source, so a stage added on the backend needs an entry here.
        label: t(`agentStream.graphIntent.steps.${stage}`),
        state,
        icon: ICONS[state] || 'help-circle',
        ms: num(entry.ms),
        summary,
        note,
      };
    });
});
</script>

<style scoped lang="less">
.gi-live {
  padding: 2px 0;
}

.gi-live-row {
  display: flex;
  align-items: baseline;
  gap: 6px;
  padding: 2px 0;
  // Design tokens, not literals: the repo ratchets on raw px font sizes and
  // transition durations, and a new component must not raise either baseline.
  font-size: var(--app-text-sm);
  line-height: 1.6;
}

.gi-live-icon {
  flex-shrink: 0;
  align-self: center;
  color: var(--td-text-color-placeholder);

  &.ok {
    color: var(--td-success-color);
  }

  &.running {
    color: var(--td-brand-color);
    animation: gi-live-spin 1.1s linear infinite;
  }

  &.degraded {
    color: var(--td-warning-color);
  }

  &.unavailable {
    color: var(--td-error-color);
  }
}

@keyframes gi-live-spin {
  to {
    transform: rotate(360deg);
  }
}

.gi-live-name {
  flex-shrink: 0;
  color: var(--td-text-color-primary);
}

.gi-live-ms {
  flex-shrink: 0;
  color: var(--td-text-color-placeholder);
  font-variant-numeric: tabular-nums;
}

.gi-live-summary {
  min-width: 0;
  color: var(--agent-step-color, var(--td-text-color-secondary));
  word-break: break-word;
  font-variant-numeric: tabular-nums;
}

.gi-live-note {
  min-width: 0;
  color: var(--td-text-color-placeholder);
  word-break: break-word;

  &.degraded {
    color: var(--td-warning-color);
  }

  &.unavailable {
    color: var(--td-error-color);
  }
}
</style>
