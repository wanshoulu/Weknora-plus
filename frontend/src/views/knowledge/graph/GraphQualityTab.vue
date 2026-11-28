<template>
  <div class="graph-quality">
    <!-- 顶部操作区 -->
    <div class="graph-quality__bar">
      <t-button theme="primary" size="small" :loading="scanning" :disabled="!kbId" @click="runScan">
        <template #icon><t-icon name="chart-bar" /></template>
        {{ t('knowledgeEditor.graphQuality.runScan') }}
      </t-button>
      <t-button theme="default" size="small" :loading="gateLoading" :disabled="!kbId" @click="runGateCheck">
        <template #icon><t-icon name="secured" /></template>
        {{ t('knowledgeEditor.graphQuality.gateCheck') }}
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

    <!-- 发布门禁结果 -->
    <div v-if="gate" class="graph-quality__gate-card" :class="{ 'is-blocked': !gate.passed }">
      <div class="graph-quality__gate-head">
        <t-icon :name="gate.passed ? 'check-circle' : 'error-circle'" size="18px" />
        <span class="graph-quality__gate-title">
          {{ gate.passed ? t('knowledgeEditor.graphQuality.gatePassed') : t('knowledgeEditor.graphQuality.gateBlocked') }}
        </span>
      </div>
      <ul v-if="gate.blockers?.length" class="graph-quality__gate-list">
        <li v-for="(b, i) in gate.blockers" :key="'b' + i" class="is-blocker">
          <t-icon name="error-circle" size="14px" />
          <span>{{ b.title || b.message || b.ruleId || b.id }}</span>
        </li>
      </ul>
      <ul v-if="gate.warnings?.length" class="graph-quality__gate-list">
        <li v-for="(w, i) in gate.warnings" :key="'w' + i" class="is-warning">
          <t-icon name="error-circle" size="14px" />
          <span>{{ w.title || w.message || w.ruleId || w.id }}</span>
        </li>
      </ul>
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
      >
        <template #operator="{ row }">
          <t-button
            size="small"
            variant="text"
            theme="primary"
            :disabled="isFindingIgnored(row)"
            @click="ignoreFinding(row)"
          >
            {{ isFindingIgnored(row) ? t('knowledgeEditor.graphQuality.ignored') : t('knowledgeEditor.graphQuality.ignore') }}
          </t-button>
        </template>
      </t-table>
      <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.noFindings') }}</p>
    </div>

    <!-- 豁免清单 -->
    <div v-if="ignoreEntries.length" class="graph-quality__ignores">
      <p class="graph-quality__section-title">
        {{ t('knowledgeEditor.graphQuality.ignoreListTitle') }}
        <t-tag size="small" variant="light">{{ ignoreEntries.length }}</t-tag>
      </p>
      <t-table
        row-key="key"
        size="small"
        :data="ignoreEntries"
        :columns="ignoreColumns"
        :hover="true"
      >
        <template #ignoreOp="{ row }">
          <t-button size="small" variant="text" theme="danger" @click="removeIgnore(row)">
            {{ t('knowledgeEditor.graphQuality.unignore') }}
          </t-button>
        </template>
      </t-table>
    </div>

    <!-- 错误占位 -->
    <div v-if="error" class="graph-quality__error">
      <t-icon name="error-circle" size="16px" />
      <span>{{ error }}</span>
      <t-button size="small" variant="text" @click="runScan">{{ t('knowledgeEditor.graphQuality.retry') }}</t-button>
    </div>

    <!-- 豁免原因弹窗 -->
    <t-dialog
      v-model:visible="ignoreDialogVisible"
      :header="t('knowledgeEditor.graphQuality.ignoreDialogTitle')"
      width="420px"
      :confirm-btn="{ content: t('knowledgeEditor.graphQuality.ignoreConfirm'), loading: ignoreSubmitting }"
      @confirm="confirmIgnore"
    >
      <p class="graph-quality__ignore-tip">{{ ignoreTarget?.title }}</p>
      <t-textarea
        v-model="ignoreReason"
        :placeholder="t('knowledgeEditor.graphQuality.ignoreReasonPlaceholder')"
        :maxlength="200"
        :autosize="{ minRows: 2, maxRows: 4 }"
      />
    </t-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { MessagePlugin } from 'tdesign-vue-next';
import { post, get } from '@/utils/request';

const props = defineProps<{ knowledgeBaseId: string }>();
const { t } = useI18n();

interface QualityFinding {
  id: string;
  ruleId?: string;
  layer?: string;
  severity?: 'error' | 'warning' | 'info';
  title?: string;
  message?: string;
  suggestion?: string;
}
interface QualityScanReport {
  scanId?: string;
  score?: { score?: number; max?: number; grade?: string; suggestion?: string } | null;
  layers?: Record<string, { findingCount?: number }>;
  findings?: QualityFinding[];
}
interface GateItem { id?: string; ruleId?: string; title?: string; message?: string }
interface ReleaseGate { passed: boolean; blockers?: GateItem[]; warnings?: GateItem[] }
interface IgnoreEntry {
  key: string;
  kind?: string;
  ruleId?: string;
  code?: string;
  findingId?: string;
  reason?: string;
  note?: string;
  operator?: string;
  createdAt?: string;
}

const scanning = ref(false);
const gateLoading = ref(false);
const report = ref<QualityScanReport | null>(null);
const gate = ref<ReleaseGate | null>(null);
const error = ref('');

const ignores = ref<{ activeRuleIds?: string[]; activeFindingIds?: string[] } | null>(null);
const ignoreEntries = ref<IgnoreEntry[]>([]);
const ignoreDialogVisible = ref(false);
const ignoreReason = ref('');
const ignoreSubmitting = ref(false);
const ignoreTarget = ref<QualityFinding | null>(null);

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
    source: t('knowledgeEditor.graphQuality.layerModel'),
    graph: t('knowledgeEditor.graphQuality.layerGraph'),
    semantic: t('knowledgeEditor.graphQuality.layerSemantic'),
  };
  return map[raw] || raw;
};

const columns = computed(() => [
  { colKey: 'severity', title: t('knowledgeEditor.graphQuality.colSeverity'), width: 90 },
  { colKey: 'ruleId', title: t('knowledgeEditor.graphQuality.colRule'), width: 110, ellipsis: true },
  { colKey: 'title', title: t('knowledgeEditor.graphQuality.colTitle'), ellipsis: true },
  { colKey: 'message', title: t('knowledgeEditor.graphQuality.colMessage'), ellipsis: true },
  { colKey: 'suggestion', title: t('knowledgeEditor.graphQuality.colSuggestion'), ellipsis: true },
  { colKey: 'operator', title: t('knowledgeEditor.graphQuality.colAction'), width: 90 },
]);
const ignoreColumns = computed(() => [
  { colKey: 'ruleId', title: t('knowledgeEditor.graphQuality.colRule'), width: 120, ellipsis: true },
  { colKey: 'findingId', title: 'ID', width: 140, ellipsis: true },
  { colKey: 'reason', title: t('knowledgeEditor.graphQuality.colReason'), ellipsis: true },
  { colKey: 'operator', title: t('knowledgeEditor.graphQuality.colOperator'), width: 130, ellipsis: true },
  { colKey: 'ignoreOp', title: t('knowledgeEditor.graphQuality.colAction'), width: 90 },
]);

const isFindingIgnored = (row: QualityFinding) =>
  !!ignores.value?.activeFindingIds?.includes(row.id)
  || !!ignores.value?.activeRuleIds?.includes(row.ruleId || '');

const runScan = async () => {
  if (!kbId.value || scanning.value) return;
  scanning.value = true;
  error.value = '';
  try {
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

const runGateCheck = async () => {
  if (!kbId.value || gateLoading.value) return;
  gateLoading.value = true;
  try {
    const res = await post<{ success?: boolean; data?: ReleaseGate }>(
      `/api/v1/graph-builder/kbs/${kbId.value}/release-gate`,
      {},
      { timeout: 120000 },
    );
    if (res?.data) {
      gate.value = res.data;
      MessagePlugin.info(res.data.passed
        ? t('knowledgeEditor.graphQuality.gatePassed')
        : t('knowledgeEditor.graphQuality.gateBlocked'));
    } else {
      throw new Error('invalid release gate payload');
    }
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.gateCheckFailed'));
  } finally {
    gateLoading.value = false;
  }
};

const loadIgnores = async () => {
  if (!kbId.value) return;
  try {
    const res = await get<{ success?: boolean; data?: {
      activeRuleIds?: string[]; activeFindingIds?: string[];
      store?: { entries?: IgnoreEntry[] };
    } }>(`/api/v1/graph-builder/kbs/${kbId.value}/quality-ignores`);
    if (res?.data) {
      ignores.value = res.data;
      ignoreEntries.value = (res.data.store?.entries ?? []).map(e => ({ ...e, key: `${e.kind}-${e.ruleId}-${e.findingId || ''}` }));
    }
  } catch {
    // 豁免列表加载失败不阻断质检主流程
  }
};

const ignoreFinding = (row: QualityFinding) => {
  ignoreTarget.value = row;
  ignoreReason.value = '';
  ignoreDialogVisible.value = true;
};

const confirmIgnore = async () => {
  if (!ignoreTarget.value || !kbId.value) return;
  const reason = ignoreReason.value.trim();
  if (!reason) {
    MessagePlugin.warning(t('knowledgeEditor.graphQuality.ignoreReasonRequired'));
    return;
  }
  ignoreSubmitting.value = true;
  try {
    await post(`/api/v1/graph-builder/kbs/${kbId.value}/quality-ignores`, {
      action: 'add',
      kind: 'finding',
      findingId: ignoreTarget.value.id,
      ruleId: ignoreTarget.value.ruleId,
      message: ignoreTarget.value.title,
      reason,
    });
    MessagePlugin.success(t('knowledgeEditor.graphQuality.ignoreDone'));
    ignoreDialogVisible.value = false;
    await loadIgnores();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.ignoreFailed'));
  } finally {
    ignoreSubmitting.value = false;
  }
};

const removeIgnore = async (row: IgnoreEntry) => {
  if (!kbId.value) return;
  try {
    await post(`/api/v1/graph-builder/kbs/${kbId.value}/quality-ignores`, {
      action: 'remove',
      kind: row.kind,
      ruleId: row.ruleId,
      findingId: row.findingId,
      reason: t('knowledgeEditor.graphQuality.unignoreReason'),
    });
    MessagePlugin.success(t('knowledgeEditor.graphQuality.unignoreDone'));
    await loadIgnores();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.ignoreFailed'));
  }
};

loadIgnores();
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
  flex-wrap: wrap;
}
.graph-quality__hint {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-quality__score-card,
.graph-quality__gate-card {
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
.graph-quality__gate-card {
  &.is-blocked {
    border-color: var(--td-error-color);
  }
}
.graph-quality__gate-head {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--td-text-color-primary);
  font-weight: 500;
  .is-blocked & { color: var(--td-error-color); }
}
.graph-quality__gate-title {
  font-size: var(--app-text-md);
}
.graph-quality__gate-list {
  margin: 8px 0 0;
  padding-left: 18px;
  list-style: none;
  li {
    display: flex;
    align-items: flex-start;
    gap: 6px;
    font-size: var(--app-text-sm);
    margin-bottom: 4px;
    color: var(--td-text-color-primary);
    &.is-blocker { color: var(--td-error-color); }
    &.is-warning { color: var(--td-warning-color); }
  }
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
.graph-quality__ignore-tip {
  margin: 0 0 10px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
</style>
