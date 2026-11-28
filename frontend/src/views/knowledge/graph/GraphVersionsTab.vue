<template>
  <div class="graph-versions">
    <div class="graph-versions__toolbar">
      <t-tag v-if="demo" size="small" theme="warning" variant="light">
        {{ $t('graphExplorer.demoBadge') }}
      </t-tag>
      <t-button variant="text" size="small" @click="loadVersions">
        <template #icon><t-icon name="refresh" /></template>
        {{ $t('graphExplorer.versions.refresh') }}
      </t-button>
    </div>

    <t-alert v-if="loadError" theme="error" :message="loadError" />

    <t-table
      row-key="version"
      :data="versions"
      :columns="columns"
      :loading="loading"
      size="medium"
      hover
      stripe
      :row-class-name="versionRowClass"
    >
      <template #version="{ row }">
        <span class="graph-versions__version">{{ row.version }}</span>
      </template>
      <template #status="{ row }">
        <t-tag size="small" :theme="row.status === 'published' ? 'success' : 'default'">
          {{ row.status === 'published'
            ? $t('graphExplorer.versions.statusPublished')
            : $t('graphExplorer.versions.statusDraft') }}
        </t-tag>
      </template>
      <template #node_count="{ row }">{{ row.node_count }}</template>
      <template #edge_count="{ row }">{{ row.edge_count }}</template>
      <template #created_at="{ row }">{{ formatTime(row.created_at) }}</template>
      <template #remark="{ row }">
        <span class="graph-versions__remark">{{ row.remark || '—' }}</span>
      </template>
      <template #actions="{ row }">
        <t-tooltip
          v-if="!demo && row.status === 'draft'"
          :content="$t('graphExplorer.versions.publishTip')"
        >
          <t-button
            variant="text"
            size="small"
            theme="primary"
            :disabled="publishing"
            :loading="publishing"
            @click="publishDraft(row)"
          >
            <template #icon><t-icon name="rocket" /></template>
            {{ $t('graphExplorer.versions.publish') }}
          </t-button>
        </t-tooltip>
        <!-- 回滚：发布行与草稿行（含历史草稿 draft-restore）均可用 -->
        <t-tooltip
          :content="$t(row.status === 'draft'
            ? 'graphExplorer.versions.rollbackDraftTip'
            : 'graphExplorer.versions.rollbackTip')"
        >
          <t-button
            variant="text"
            size="small"
            theme="primary"
            :disabled="!!rollbacking"
            :loading="rollbacking === row.version"
            @click="rollback(row)"
          >
            <template #icon><t-icon name="rollback" /></template>
            {{ $t('graphExplorer.versions.rollback') }}
          </t-button>
        </t-tooltip>
      </template>
    </t-table>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { MessagePlugin } from 'tdesign-vue-next';
import { useI18n } from 'vue-i18n';
import { fetchGraphVersions, publishGraphVersion, rollbackGraphVersion, type GraphVersion } from '@/api/graph-builder';
import { demoVersionsWithSession, getSessionBuildVersion, mergeRealSessionVersions } from '@/api/graph-builder/mock';
import { isGraphDemoEnabled } from '@/utils/graphDemoMode';

const props = defineProps<{ knowledgeBaseId: string }>();
const emit = defineEmits<{ (e: 'rolled-back', payload: { version: string }): void }>();

const { t } = useI18n();

const loading = ref(true);
const demo = ref(false);
const loadError = ref('');
const demoEnabled = isGraphDemoEnabled(import.meta.env.VITE_GRAPH_DEMO_MODE);
const publishing = ref(false);
const rollbacking = ref('');
const versions = ref<GraphVersion[]>([]);

const columns = [
  { colKey: 'version', title: t('graphExplorer.versions.colVersion'), width: 110 },
  { colKey: 'status', title: t('graphExplorer.versions.colStatus'), width: 110 },
  { colKey: 'node_count', title: t('graphExplorer.versions.colNodes'), width: 90 },
  { colKey: 'edge_count', title: t('graphExplorer.versions.colEdges'), width: 90 },
  { colKey: 'created_at', title: t('graphExplorer.versions.colCreatedAt'), width: 180 },
  { colKey: 'remark', title: t('graphExplorer.versions.colRemark'), ellipsis: true },
  { colKey: 'actions', title: t('graphExplorer.versions.colActions'), width: 200 },
];

const formatTime = (value?: string) => {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
};

const loadVersions = async () => {
  loading.value = true;
  loadError.value = '';
  try {
    versions.value = mergeRealSessionVersions(await fetchGraphVersions(props.knowledgeBaseId));
    demo.value = false;
  } catch (error) {
    const status = (error as { status?: number })?.status;
    versions.value = [];
    demo.value = false;
    loadError.value = status === 404
      ? t('graphExplorer.versions.noVersions')
      : t('graphExplorer.versions.serviceUnavailable');
    if (demoEnabled) {
      // 仅显式开启的演示构建才展示内置版本行，且保留「演示数据」标签。
      versions.value = demoVersionsWithSession();
      demo.value = true;
      loadError.value = '';
    }
  } finally {
    loading.value = false;
  }
};

/** 发布当前草稿：graph-builder publish + deploy-graph 写入 Neo4j graphbuilder 库 */

type PublishBlocker = {
  message?: string;
  topRules?: Array<{ rule?: string; count?: number }>;
};

type PublishDetails = {
  blockers?: PublishBlocker[];
  pending_approval?: boolean;
  request_id?: string;
};

/**
 * 发布失败提示：后端 409（发布门禁阻断）响应携带 blockers 明细
 * （code/message/topRules），转成可读文案；其他错误保留通用失败提示。
 */
const publishFailureMessage = (error: unknown): string => {
  const e = error as {
    status?: number;
    message?: string;
    error?: { details?: PublishDetails };
    details?: PublishDetails;
  };
  const details = e?.error?.details || e?.details;
  if (e?.status === 409 && details?.pending_approval) {
    return t('graphExplorer.versions.publishPendingApproval', {
      id: details.request_id || '—',
    });
  }
  const blockers = details?.blockers;
  if (e?.status === 409 && Array.isArray(blockers) && blockers.length > 0) {
    const summary = blockers
      .map((blocker) => {
        const rules = (blocker?.topRules || [])
          .map((rule) => `${rule?.rule || ''}${rule?.count ? `×${rule.count}` : ''}`)
          .filter(Boolean)
          .join('、');
        return rules || blocker?.message || '';
      })
      .filter(Boolean)
      .join('；');
    if (summary) {
      return t('graphExplorer.versions.publishGateBlocked', { blockers: summary });
    }
  }
  const detail = e?.message || '';
  return `${t('graphExplorer.versions.publishFailed')}${detail ? `: ${detail}` : ''}`;
};

const publishDraft = async (row: GraphVersion) => {
  publishing.value = true;
  try {
    const result = await publishGraphVersion(props.knowledgeBaseId, row.version);
    MessagePlugin.success(
      t('graphExplorer.versions.publishSuccess', {
        version: result.version,
        status: result.deploy_status || '',
      }),
    );
    await loadVersions();
  } catch (error) {
    MessagePlugin.error(publishFailureMessage(error));
  } finally {
    publishing.value = false;
  }
};

/** 回滚到指定版本：发布版本走 to-draft，历史草稿走 draft-restore，均落成新草稿 */
const rollback = async (row: GraphVersion) => {
  if (rollbacking.value) return;
  rollbacking.value = row.version;
  try {
    await rollbackGraphVersion(props.knowledgeBaseId, row.version, row.file);
    MessagePlugin.success(t('graphExplorer.versions.rollbackSuccess', { version: row.version }));
    // 通知父组件刷新画布与版本列表（画布/版本页签互斥挂载，切换页签时也会自动重拉）
    emit('rolled-back', { version: row.version });
    await loadVersions();
  } catch (error) {
    const detail = (error as { message?: string })?.message || '';
    MessagePlugin.error(`${t('graphExplorer.versions.rollbackFailed')}${detail ? `: ${detail}` : ''}`);
  } finally {
    rollbacking.value = '';
  }
};

defineExpose({ refresh: loadVersions });

// 默认选中最新版本行：会话内模拟构建产生的版本（与画布版本头同一来源）
const versionRowClass = ({ row }: { row: GraphVersion }) =>
  getSessionBuildVersion()?.version === row.version ? 'graph-versions__row--latest' : '';

onMounted(loadVersions);
</script>

<style lang="less" scoped>
.graph-versions {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 16px;
  min-height: 0;
  overflow: auto;

  &__toolbar {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  &__version {
    font-family: var(--td-font-family-code, monospace);
    font-size: 13px;
  }

  &__remark {
    color: var(--td-text-color-secondary);
    font-size: 12px;
  }

  &__row--latest {
    background-color: var(--td-brand-color-light, rgba(0, 82, 217, 0.06));

    &:hover > td {
      background-color: var(--td-brand-color-light, rgba(0, 82, 217, 0.06));
    }
  }
}
</style>
