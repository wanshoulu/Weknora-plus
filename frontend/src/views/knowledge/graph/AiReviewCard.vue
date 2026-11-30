<template>
  <div class="ai-review-card" :class="{ 'ai-review-card--decided': !!decision }" :style="{ borderLeftColor: sevColor }">
    <div class="ai-review-card__head">
      <span class="ai-review-card__badge" :style="{ color: sevColor, background: sevBg }">
        {{ t('knowledgeEditor.graphExplorer.aiReviewBadge') }} · {{ issueTypeLabel }}
      </span>
    </div>
    <p class="ai-review-card__issue">{{ item.payload?.issue }}</p>
    <div v-if="item.payload?.newValue" class="ai-review-card__new">
      <span class="ai-review-card__new-mark">✓</span>
      <span class="ai-review-card__new-text">{{ item.payload.newValue }}</span>
    </div>
    <p v-else-if="item.payload?.suggestion" class="ai-review-card__suggestion">{{ item.payload.suggestion }}</p>
    <!-- 决策区：未决策→采纳/忽略；已采纳/已忽略→状态留存（graph-builder InlineReviewCard 同款） -->
    <div v-if="!decision" class="ai-review-card__actions">
      <t-button size="small" variant="text" theme="success" @click="$emit('apply')">
        {{ item.payload?.newValue ? t('knowledgeEditor.graphExplorer.aiApply') : t('knowledgeEditor.graphExplorer.aiKnown') }}
      </t-button>
      <t-button size="small" variant="text" @click="$emit('dismiss')">
        {{ t('knowledgeEditor.graphExplorer.aiDismiss') }}
      </t-button>
    </div>
    <div v-else-if="decision === 'accepted'" class="ai-review-card__status ai-review-card__status--ok">✓ {{ t('knowledgeEditor.graphExplorer.aiAccepted') }}</div>
    <div v-else class="ai-review-card__status">{{ t('knowledgeEditor.graphExplorer.aiIgnored') }}</div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';

const props = defineProps<{
  item: { payload?: { issueType?: string; issue?: string; suggestion?: string; newValue?: string; severity?: string } };
  decision?: 'accepted' | 'ignored' | undefined;
}>();
defineEmits<{ (e: 'apply'): void; (e: 'dismiss'): void }>();

const { t } = useI18n();

/** 问题类型 → 词条 key（graph-builder ISSUE_TYPE_LABEL 同款五类） */
const ISSUE_TYPE_KEYS: Record<string, string> = {
  missing: 'knowledgeEditor.graphExplorer.aiIssueMissing',
  incomplete: 'knowledgeEditor.graphExplorer.aiIssueIncomplete',
  inaccurate: 'knowledgeEditor.graphExplorer.aiIssueInaccurate',
  inconsistent: 'knowledgeEditor.graphExplorer.aiIssueInconsistent',
  style: 'knowledgeEditor.graphExplorer.aiIssueStyle',
};
const issueTypeLabel = computed(() => {
  const k = props.item.payload?.issueType || '';
  const key = ISSUE_TYPE_KEYS[k];
  return key ? t(key) : k;
});

const sevColor = computed(() => {
  const s = props.item.payload?.severity;
  return s === 'error' ? '#d54941' : s === 'warning' ? '#e37318' : '#0052d9';
});
const sevBg = computed(() => {
  const s = props.item.payload?.severity;
  return s === 'error' ? 'rgba(213,73,65,0.06)' : s === 'warning' ? 'rgba(227,115,24,0.06)' : 'rgba(0,82,217,0.06)';
});
</script>

<style scoped lang="less">
.ai-review-card {
  margin-top: 8px;
  padding: 10px 12px;
  border-left: 2px solid;
  background: var(--td-bg-color-secondarycontainer, #f7f8fa);
  border-radius: var(--app-radius-xs, 4px);
  font-size: var(--app-text-sm, 12px);
  line-height: 1.65;
  min-width: 0;
}
.ai-review-card__head {
  margin-bottom: 6px;
}
.ai-review-card__badge {
  display: inline-block;
  padding: 2px 8px;
  border-radius: var(--app-radius-xs, 4px);
  font-size: var(--app-text-xs, 11px);
  font-weight: 600;
  letter-spacing: 0.02em;
}
.ai-review-card__issue {
  margin: 0;
  color: var(--td-text-color-primary, #1f2329);
  overflow-wrap: anywhere;
}
.ai-review-card__new {
  margin-top: 6px;
  padding: 7px 9px;
  background: rgba(0, 82, 217, 0.055);
  border-radius: var(--app-radius-xs, 4px);
  line-height: 1.65;
  color: #0052d9;
  display: flex;
  gap: 6px;
  align-items: flex-start;
  min-width: 0;
}
.ai-review-card__new-mark {
  flex-shrink: 0;
  font-weight: 600;
}
.ai-review-card__new-text {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
.ai-review-card__suggestion {
  margin: 4px 0 0;
  color: var(--td-text-color-secondary, #6b7280);
  overflow-wrap: anywhere;
}
.ai-review-card__actions {
  margin-top: 6px;
  display: flex;
  gap: 8px;
  align-items: center;
}
.ai-review-card__status {
  margin-top: 6px;
  font-size: var(--app-text-xs, 11px);
  color: var(--td-text-color-placeholder, #999);
  &--ok { color: var(--td-success-color, #2ba471); }
}
</style>
