<template>
  <div class="graph-quality">
    <!-- 顶部操作区：扫描按钮 + 范围说明 -->
    <div class="graph-quality__bar">
      <t-button theme="primary" size="small" :loading="scanning" :disabled="!kbId" @click="runScan">
        <template #icon><t-icon name="chart-bar" /></template>
        {{ t('knowledgeEditor.graphQuality.runScan') }}
      </t-button>
      <span class="graph-quality__hint">{{ t('knowledgeEditor.graphQuality.scanHint') }}</span>
    </div>

    <!-- 质量评分卡 -->
    <div v-if="report" class="graph-quality__score-card">
      <div class="graph-quality__score-main">
        <span class="graph-quality__score-value" :class="gradeClass">{{ scoreLabel }}</span>
        <span class="graph-quality__score-grade" :class="gradeClass">{{ report.score?.grade || '-' }}</span>
        <span class="graph-quality__score-total">{{ report.score?.score ?? '-' }} / {{ report.score?.max ?? 100 }}</span>
      </div>
      <p v-if="report.score?.suggestion" class="graph-quality__score-suggestion">
        {{ report.score.suggestion }}
      </p>
      <!-- 层级统计 -->
      <div class="graph-quality__layers">
        <t-tag
          v-for="(layer, name) in report.layers"
          :key="name"
          size="small"
          :theme="(layer.findingCount ?? 0) > 0 ? 'warning' : 'success'"
          variant="light"
        >
          {{ layerName(String(name)) }}: {{ layer.findingCount ?? 0 }}
        </t-tag>
      </div>
    </div>

    <!-- 问题列表 -->
    <div v-if="report" class="graph-quality__findings">
      <p class="graph-quality__section-title">
        {{ t('knowledgeEditor.graphQuality.findingsTitle') }}
        <t-tag size="small" variant="light">{{ report.findings?.length ?? 0 }}</t-tag>
      </p>
      <t-table
        v-if="report.findings?.length"
        row-key="id"
        size="small"
        :data="report.findings"
        :columns="columns"
        :pagination="{ defaultCurrent: 1, defaultPageSize: 20, total: report.findings.length }"
        :hover="true"
      />
      <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.noFindings') }}</p>
    </div>

    <!-- 错误占位 -->
    <div v-if="error" class="graph-quality__error">
      <t-icon name="error-circle" size="16px" />
      <span>{{ error }}</span>
      <t-button size="small" variant="text" @click="runScan">{{ t('knowledgeEditor.graphQuality.retry') }}</t-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { MessagePlugin } from 'tdesign-vue-next';
import { post } from '@/utils/request';

const props = defineProps<{ knowledgeBaseId: string }>();
const { t } = useI18n();

interface QualityFinding {
  id: string;
  layer?: string;
  ruleId?: string;
  severity?: string;
  title?: string;
  message?: string;
  suggestion?: string;
  nodeId?: string;
}
interface QualityScanReport {
  scanId?: string;
  score?: { score?: number; max?: number; grade?: string; suggestion?: string } | null;
  layers?: Record<string, { findingCount?: number }>;
  findings?: QualityFinding[];
}

const scanning = ref(false);
const report = ref<QualityScanReport | null>(null);
const error = ref('');

const kbId = computed(() => props.knowledgeBaseId);

const scoreLabel = computed(() => {
  const s = report.value?.score?.score;
  return typeof s === 'number' ? String(s) : '-';
});
const gradeClass = computed(() => {
  const g = report.value?.score?.grade;
  if (g === 'A' || g === 'B') return 'is-good';
  if (g === 'C') return 'is-mid';
  return g ? 'is-bad' : '';
});

const layerName = (raw: string) => {
  const map: Record<string, string> = {
    model: t('knowledgeEditor.graphQuality.layerModel'),
    graph: t('knowledgeEditor.graphQuality.layerGraph'),
    semantic: t('knowledgeEditor.graphQuality.layerSemantic'),
  };
  return map[raw] || raw;
};

const severityTheme = (sev?: string): 'danger' | 'warning' | 'default' => {
  if (sev === 'error' || sev === 'high') return 'danger';
  if (sev === 'warn' || sev === 'medium') return 'warning';
  return 'default';
};

const columns = computed(() => [
  {
    colKey: 'severity',
    title: t('knowledgeEditor.graphQuality.colSeverity'),
    width: 90,
    cell: (_h: unknown, { row }: { row: QualityFinding }) => ({
      content: row.severity || '-',
    }),
    // 用渲染函数包 t-tag 需要 JSX；这里退化为文本列 + 主题色由 severityTheme 换色不可行，直接文本
  },
  { colKey: 'ruleId', title: t('knowledgeEditor.graphQuality.colRule'), width: 110, ellipsis: true },
  { colKey: 'title', title: t('knowledgeEditor.graphQuality.colTitle'), ellipsis: true },
  { colKey: 'message', title: t('knowledgeEditor.graphQuality.colMessage'), ellipsis: true },
  { colKey: 'suggestion', title: t('knowledgeEditor.graphQuality.colSuggestion'), ellipsis: true },
]);

const runScan = async () => {
  if (!kbId.value || scanning.value) return;
  scanning.value = true;
  error.value = '';
  try {
    // 质检当前草稿：不带 document（graph-builder 自动读草稿）
    const res = await post<{ success?: boolean; data?: QualityScanReport }>(
      `/api/v1/graph-builder/kbs/${kbId.value}/quality-scan`,
      {},
      { timeout: 120000 },
    );
    if (res?.data) {
      report.value = res.data;
      MessagePlugin.success(t('knowledgeEditor.graphQuality.scanDone'));
    } else {
      throw new Error('invalid scan report payload');
    }
  } catch (e) {
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphQuality.scanFailed');
    MessagePlugin.error(error.value);
  } finally {
    scanning.value = false;
  }
};
</script>

<style lang="less" scoped>
.graph-quality {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.graph-quality__bar {
  display: flex;
  align-items: center;
  gap: 10px;
}
.graph-quality__hint {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-quality__score-card {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 14px;
  background: var(--td-bg-color-container);
}
.graph-quality__score-main {
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.graph-quality__score-value {
  font-size: var(--app-text-3xl);
  font-weight: 600;
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__score-grade {
  font-size: var(--app-text-lg);
  font-weight: 500;
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__score-total {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-quality__score-suggestion {
  margin: 8px 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-quality__layers {
  margin-top: 10px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.graph-quality__section-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 500;
  display: flex;
  align-items: center;
  gap: 6px;
}
.graph-quality__empty {
  margin: 0;
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-sm);
  padding: 12px 0;
}
.graph-quality__error {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--td-error-color);
  font-size: var(--app-text-sm);
}
</style>
