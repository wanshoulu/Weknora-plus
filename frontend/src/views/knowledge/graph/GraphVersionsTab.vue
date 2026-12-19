<template>
  <div class="graph-versions">
    <div class="graph-versions__head">
      <div class="graph-versions__head-main">
        <span class="graph-versions__head-icon">
          <t-icon name="history" size="20px" />
        </span>
        <div class="graph-versions__head-text">
          <h3 class="graph-versions__title">{{ $t('graphExplorer.versions.title') }}</h3>
          <p class="graph-versions__subtitle">{{ $t('graphExplorer.versions.subtitle') }}</p>
        </div>
      </div>
      <div class="graph-versions__head-stats">
        <div class="graph-versions__stat">
          <span class="graph-versions__stat-num">{{ versions.length }}</span>
          <span class="graph-versions__stat-label">{{ $t('graphExplorer.versions.statTotal') }}</span>
        </div>
        <div class="graph-versions__stat is-published">
          <span class="graph-versions__stat-num">{{ publishedCount }}</span>
          <span class="graph-versions__stat-label">{{ $t('graphExplorer.versions.statPublished') }}</span>
        </div>
      </div>
    </div>
    <div class="graph-versions__toolbar">
      <t-tag v-if="demo" size="small" theme="warning" variant="light">
        {{ $t('graphExplorer.demoBadge') }}
      </t-tag>
      <!-- 资产级 Neo4j 部署状态（读 DeployMeta；非逐版本——payload 无 version 字段） -->
      <t-tooltip v-if="!demo && deployState" :content="deployStateTip">
        <t-tag size="small" :theme="deployTheme" variant="light" class="graph-versions__deploy-tag">
          {{ deployLabel }}
        </t-tag>
      </t-tooltip>
      <t-button variant="text" size="small" @click="loadVersions">
        <template #icon><t-icon name="refresh" /></template>
        {{ $t('graphExplorer.versions.refresh') }}
      </t-button>
        <t-tooltip v-if="canRetryDeploy" :content="$t('graphExplorer.versions.retryDeployTip')">
        <t-button
          variant="text"
          size="small"
          theme="primary"
          :disabled="redeploying || !canEdit"
          :loading="redeploying"
          @click="retryDeploy"
        >
          <template #icon><t-icon name="refresh" /></template>
          {{ $t('graphExplorer.versions.retryDeploy') }}
        </t-button>
      </t-tooltip>
      <!-- 部署预演：只读 dry-run，不触碰部署目标（任务181 deploy-preview 前端化） -->
      <t-tooltip v-if="!demo" :content="$t('graphExplorer.versions.deployPreviewTip')">
        <t-button
          variant="text"
          size="small"
          :disabled="deployPreviewLoading"
          :loading="deployPreviewLoading"
          @click="openDeployPreview"
        >
          <template #icon><t-icon name="view-list" /></template>
          {{ $t('graphExplorer.versions.deployPreview') }}
        </t-button>
      </t-tooltip>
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
        <t-tooltip :content="$t('graphExplorer.versions.diffTip')">
          <t-button
            variant="text"
            size="small"
            theme="default"
            :disabled="diffLoading || row.status !== 'published'"
            @click="openDiff(row)"
          >
            <template #icon><t-icon name="compare" /></template>
            {{ $t('graphExplorer.versions.diff') }}
          </t-button>
        </t-tooltip>
        <t-tooltip
          v-if="!demo && row.status === 'draft' && !row.file"
          :content="$t('graphExplorer.versions.publishTip')"
        >
          <t-button
            variant="text"
            size="small"
            theme="primary"
            :disabled="publishing || !canEdit"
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
            :disabled="!!rollbacking || !canEdit"
            :loading="rollbacking === row.version"
            @click="rollback(row)"
          >
            <template #icon><t-icon name="rollback" /></template>
            {{ $t('graphExplorer.versions.rollback') }}
          </t-button>
        </t-tooltip>
      </template>
    </t-table>

    <!-- 发布前预览：门禁结论 + 质检评分 + 确认发布 -->
    <t-dialog
      :visible="!!previewRow"
      :header="$t('graphExplorer.versions.publishPreviewTitle')"
      width="520px"
      :confirm-btn="{ content: $t('graphExplorer.versions.publishConfirm'), loading: publishing, theme: 'primary', disabled: previewLoading || !previewGate || previewGate.passed === false || !canEdit }"
      :cancel-btn="$t('graphExplorer.versions.publishCancel')"
      @confirm="confirmPublish"
      @close="previewRow = null"
    >
      <div v-if="previewLoading" class="graph-versions__preview-loading"><t-loading /></div>
      <template v-else>
        <div class="graph-versions__preview-section">
          <p class="graph-versions__preview-label">{{ $t('graphExplorer.versions.publishPreviewScope') }}</p>
          <p class="graph-versions__preview-value">
            {{ previewRow?.version }} · {{ previewRow?.node_count }} {{ $t('graphExplorer.versions.diffNodes') }}
            · {{ previewRow?.edge_count }} {{ $t('graphExplorer.versions.diffEdges') }}
          </p>
        </div>
        <div v-if="previewScore" class="graph-versions__preview-section">
          <p class="graph-versions__preview-label">{{ $t('graphExplorer.versions.publishPreviewScore') }}</p>
          <p class="graph-versions__preview-value graph-versions__preview-score">
            {{ previewScore.overall }}
            <span class="graph-versions__preview-grade" :class="scoreClassOf(previewScore.grade)">{{ previewScore.grade }}</span>
          </p>
          <p v-if="previewScore.suggestion" class="graph-versions__preview-suggestion">{{ previewScore.suggestion }}</p>
        </div>
        <div v-if="previewGate" class="graph-versions__preview-section">
          <p class="graph-versions__preview-label">{{ $t('graphExplorer.versions.publishPreviewGate') }}</p>
          <p class="graph-versions__preview-value" :class="previewGate.passed ? 'is-pass' : 'is-block'">
            {{ previewGate.passed
              ? $t('graphExplorer.versions.publishPreviewGatePassed')
              : $t('graphExplorer.versions.publishPreviewGateBlocked') }}
          </p>
          <ul v-if="previewGate.blockers?.length" class="graph-versions__preview-list">
            <li v-for="(b, i) in previewGate.blockers" :key="'b' + i">
              {{ b.ruleId || b.title || b.message }}
            </li>
          </ul>
        </div>
      </template>
      <!-- 发布备注（写入版本历史与审计） -->
      <div class="graph-versions__preview-section">
        <p class="graph-versions__preview-label">{{ $t('graphExplorer.versions.publishNoteLabel') }}</p>
        <t-textarea
          v-model="publishNote"
          :placeholder="$t('graphExplorer.versions.publishNotePlaceholder')"
          :maxlength="500"
          :autosize="{ minRows: 2, maxRows: 4 }"
        />
      </div>
    </t-dialog>

    <!-- 版本对比抽屉：该版本 → 最新（或选定目标版本）的节点/边增删改 -->
    <t-drawer
      v-model:visible="diffVisible"
      :header="diffTitle"
      size="560px"
      :footer="null"
      :close-btn="true"
    >
      <div v-if="diffLoading" class="graph-versions__diff-loading"><t-loading /></div>
      <template v-else-if="diffData">
        <!-- 汇总卡 -->
        <div class="graph-versions__diff-summary">
          <div class="graph-versions__diff-card">
            <span class="graph-versions__diff-label">{{ $t('graphExplorer.versions.diffNodes') }}</span>
            <span class="graph-versions__diff-nums">
              {{ diffData.summary.nodes.from }} → {{ diffData.summary.nodes.to }}
            </span>
            <span class="graph-versions__diff-delta">
              <t-tag v-if="diffData.summary.nodes.added" size="small" theme="success" variant="light">+{{ diffData.summary.nodes.added }}</t-tag>
              <t-tag v-if="diffData.summary.nodes.removed" size="small" theme="danger" variant="light">-{{ diffData.summary.nodes.removed }}</t-tag>
              <t-tag v-if="diffData.summary.nodes.changed" size="small" theme="warning" variant="light">~{{ diffData.summary.nodes.changed }}</t-tag>
            </span>
          </div>
          <div class="graph-versions__diff-card">
            <span class="graph-versions__diff-label">{{ $t('graphExplorer.versions.diffEdges') }}</span>
            <span class="graph-versions__diff-nums">
              {{ diffData.summary.edges.from }} → {{ diffData.summary.edges.to }}
            </span>
            <span class="graph-versions__diff-delta">
              <t-tag v-if="diffData.summary.edges.added" size="small" theme="success" variant="light">+{{ diffData.summary.edges.added }}</t-tag>
              <t-tag v-if="diffData.summary.edges.removed" size="small" theme="danger" variant="light">-{{ diffData.summary.edges.removed }}</t-tag>
              <t-tag v-if="diffData.summary.edges.changed" size="small" theme="warning" variant="light">~{{ diffData.summary.edges.changed }}</t-tag>
            </span>
          </div>
        </div>
        <!-- 明细 -->
        <p class="graph-versions__diff-section">{{ $t('graphExplorer.versions.diffDetail') }}</p>
        <div class="graph-versions__diff-list">
          <div v-for="n in diffData.nodes.added" :key="'na-' + n.id" class="graph-versions__diff-row is-added">
            <t-tag size="small" theme="success" variant="light">{{ $t('graphExplorer.versions.diffAdded') }}</t-tag>
            <span>{{ n.name || n.id }}</span>
            <span class="graph-versions__diff-type">{{ n.type }}</span>
          </div>
          <div v-for="n in diffData.nodes.removed" :key="'nr-' + n.id" class="graph-versions__diff-row is-removed">
            <t-tag size="small" theme="danger" variant="light">{{ $t('graphExplorer.versions.diffRemoved') }}</t-tag>
            <span>{{ n.name || n.id }}</span>
            <span class="graph-versions__diff-type">{{ n.type }}</span>
          </div>
          <div v-for="n in diffData.nodes.changed" :key="'nc-' + n.id" class="graph-versions__diff-row is-changed">
            <t-tag size="small" theme="warning" variant="light">{{ $t('graphExplorer.versions.diffChanged') }}</t-tag>
            <span>{{ n.name || n.id }}</span>
            <span class="graph-versions__diff-type">{{ n.type }}</span>
          </div>
          <div v-for="e in diffData.edges.added" :key="'ea-' + e.id" class="graph-versions__diff-row is-added">
            <t-tag size="small" theme="success" variant="light">{{ $t('graphExplorer.versions.diffAdded') }}</t-tag>
            <span class="graph-versions__diff-edge">{{ e.source }} → {{ e.target }}</span>
            <span class="graph-versions__diff-type">{{ e.type }}</span>
          </div>
          <div v-for="e in diffData.edges.removed" :key="'er-' + e.id" class="graph-versions__diff-row is-removed">
            <t-tag size="small" theme="danger" variant="light">{{ $t('graphExplorer.versions.diffRemoved') }}</t-tag>
            <span class="graph-versions__diff-edge">{{ e.source }} → {{ e.target }}</span>
            <span class="graph-versions__diff-type">{{ e.type }}</span>
          </div>
        </div>
      </template>
      <p v-else class="graph-versions__diff-empty">
        {{ $t('graphExplorer.versions.diffEmpty') }}
      </p>
    </t-drawer>

    <!-- 部署预演抽屉：发布/重试前先看会写多少、改多少（只读 dry-run） -->
    <t-drawer
      v-model:visible="previewVisible"
      :header="previewTitle"
      size="600px"
      :footer="null"
      :close-btn="true"
    >
      <div v-if="deployPreviewLoading" class="graph-versions__diff-loading"><t-loading /></div>
      <template v-else-if="preview">
        <p class="graph-versions__preview-scope">
          {{ $t('graphExplorer.versions.deployPreviewScope', {
            version: preview.version || preview.activeVersion || '—',
          }) }}
        </p>

        <div
          v-for="(target, tid) in preview.targets"
          :key="String(tid)"
          class="graph-versions__dp-target"
        >
          <div class="graph-versions__dp-head">
            <span class="graph-versions__dp-name">{{ targetLabel(String(tid)) }}</span>
            <t-tag
              size="small"
              :theme="target.diff ? 'primary' : 'warning'"
              variant="light"
            >
              {{ target.baseline
                ? $t('graphExplorer.versions.deployPreviewBaseline', { baseline: target.baseline })
                : $t('graphExplorer.versions.deployPreviewNoBaseline') }}
            </t-tag>
            <t-tag v-if="target.deployedAt" size="small" variant="light">
              {{ $t('graphExplorer.versions.deployPreviewDeployedAt', { time: formatTime(target.deployedAt) }) }}
            </t-tag>
            <t-tag v-if="target.lastMode" size="small" variant="light">
              {{ $t('graphExplorer.versions.deployPreviewLastMode', { mode: target.lastMode }) }}
            </t-tag>
          </div>

          <!-- 上游给的单条限制说明（读不到基线时的原因），原样展示不自行改写 -->
          <p v-if="target.hint" class="graph-versions__dp-hint">{{ target.hint }}</p>

          <!-- 上游已渲染好的中文摘要：直接展示，不再自己拼一遍 -->
          <ul v-if="target.hints?.length" class="graph-versions__dp-hints">
            <li v-for="(hint, i) in target.hints" :key="'dp-h' + i">{{ hint }}</li>
          </ul>

          <!-- diff 明细数字：只展示上游给出的计数字段，changeRate 不渲染
               （实测 added+removed 会超过 total，1.6382 这种比率当百分比会误导） -->
          <div v-if="target.diff" class="graph-versions__dp-diff">
            <div v-for="row in diffRows(target.diff)" :key="row.key" class="graph-versions__dp-card">
              <span class="graph-versions__diff-label">{{ row.label }}</span>
              <span class="graph-versions__diff-nums">{{ row.total }}</span>
              <span class="graph-versions__diff-delta">
                <t-tag v-if="row.added" size="small" theme="success" variant="light">+{{ row.added }}</t-tag>
                <t-tag v-if="row.changed" size="small" theme="warning" variant="light">~{{ row.changed }}</t-tag>
                <t-tag v-if="row.removed" size="small" theme="danger" variant="light">-{{ row.removed }}</t-tag>
                <t-tag v-if="row.unchanged" size="small" variant="light">={{ row.unchanged }}</t-tag>
              </span>
              <span v-if="row.extra" class="graph-versions__dp-extra">{{ row.extra }}</span>
            </div>
          </div>
          <p v-else-if="!target.hint" class="graph-versions__diff-empty">
            {{ $t('graphExplorer.versions.deployPreviewNoDiff') }}
          </p>
        </div>

        <p v-if="preview.note" class="graph-versions__dp-note">{{ preview.note }}</p>
      </template>
      <p v-else class="graph-versions__diff-empty">
        {{ $t('graphExplorer.versions.deployPreviewEmpty') }}
      </p>
    </t-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { get as httpGet, post as httpPost } from '@/utils/request';
import { DialogPlugin, MessagePlugin } from 'tdesign-vue-next';
import { useI18n } from 'vue-i18n';
import {
  fetchDeployPreview,
  fetchDeployState,
  fetchGraphVersions,
  publishGraphVersion,
  redeployGraphVersion,
  rollbackGraphVersion,
  type DeployPreviewTarget,
  type DeployDiffCount,
  type GraphDeployPreview,
  type GraphDeployState,
  type GraphPublishResult,
  type GraphVersion,
} from '@/api/graph-builder';
import { demoVersionsWithSession, getSessionBuildVersion, mergeRealSessionVersions } from '@/api/graph-builder/mock';
import { isGraphDemoEnabled } from '@/utils/graphDemoMode';

const props = defineProps<{ knowledgeBaseId: string; canEdit?: boolean }>();
const canEdit = computed(() => props.canEdit !== false);
const emit = defineEmits<{ (e: 'rolled-back', payload: { version: string }): void }>();

const { t } = useI18n();

const loading = ref(true);
const demo = ref(false);
const loadError = ref('');
const demoEnabled = isGraphDemoEnabled(import.meta.env.VITE_GRAPH_DEMO_MODE);
const publishing = ref(false);
const rollbacking = ref('');
const versions = ref<GraphVersion[]>([]);
const publishedCount = computed(() => versions.value.filter((v) => v.status === 'published').length);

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
const scoreClassOf = (grade?: string) => {
  if (grade === 'A' || grade === 'B') return 'is-good';
  if (grade === 'C') return 'is-mid';
  return grade ? 'is-bad' : '';
};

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

/* 发布前预览：先拉门禁 + 质检评分，确认后才真发布 */
const previewRow = ref<GraphVersion | null>(null);
const previewLoading = ref(false);
const previewGate = ref<{ passed?: boolean; blockers?: Array<{ title?: string; message?: string; ruleId?: string }>; warnings?: Array<{ title?: string; message?: string; ruleId?: string }> } | null>(null);
const previewScore = ref<{ overall?: number; grade?: string; suggestion?: string } | null>(null);
let previewToken = 0;

const publishDraft = async (row: GraphVersion) => {
  if (!canEdit.value) return;
  const token = ++previewToken;
  previewRow.value = row;
  publishNote.value = '';
  previewGate.value = null;
  previewScore.value = null;
  previewLoading.value = true;
  try {
    const [gateRes, scoreRes] = await Promise.allSettled([
      httpPost<{ success?: boolean; data?: typeof previewGate.value }>(
        `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/release-gate`, {},
        { timeout: 120000 },
      ),
      httpPost<{ success?: boolean; data?: { score?: typeof previewScore.value } }>(
        `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/quality-scan`, {},
        { timeout: 120000 },
      ),
    ]);
    if (token !== previewToken) return;
    previewGate.value = gateRes.status === 'fulfilled' ? gateRes.value?.data ?? null : null;
    previewScore.value = scoreRes.status === 'fulfilled' ? scoreRes.value?.data?.score ?? null : null;
  } finally {
    if (token === previewToken) previewLoading.value = false;
  }
};

const publishNote = ref('');

const confirmPublish = async () => {
  const row = previewRow.value;
  if (!row || publishing.value || !canEdit.value || !previewGate.value || previewGate.value.passed === false) return;
  publishing.value = true;
  try {
    const result = await publishGraphVersion(props.knowledgeBaseId, row.version, publishNote.value.trim() || undefined);
    // 不再无脑弹 success：部署 pending/failed 时由 reportDeployOutcome 给正确语义
    reportDeployOutcome(result);
    previewRow.value = null;
    await loadVersions();
    await loadDeployState();
  } catch (error) {
    MessagePlugin.error(publishFailureMessage(error));
  } finally {
    publishing.value = false;
  }
};

const performRollback = async (row: GraphVersion) => {
  if (!canEdit.value) return;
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

/** 回滚到指定版本：发布版本走 to-draft，历史草稿走 draft-restore，均落成新草稿。
 *  回滚会改变当前图谱内容，先二次确认再执行。 */
const rollback = (row: GraphVersion) => {
  if (rollbacking.value) return;
  const dialog = DialogPlugin.confirm({
    header: t('graphExplorer.versions.rollback'),
    body: `${t('graphExplorer.versions.rollbackTip')} · ${row.version}`,
    confirmBtn: { content: t('graphExplorer.versions.rollback'), theme: 'danger' },
    cancelBtn: t('common.cancel'),
    theme: 'warning',
    onConfirm: async () => {
      dialog.destroy();
      await performRollback(row);
    },
    onClose: () => dialog.destroy(),
  });
};

/* ---------- 资产级 Neo4j 部署状态（任务180） ---------- */
// 读 DeployMeta：graph-builder 成功部署后写入 Neo4j 的唯一持久记录。
// 不用 deploy-progress（需发布时的 deploy_id，刷新即丢，且部署完回 idle）。
const deployState = ref<GraphDeployState | null>(null);
const redeploying = ref(false);

const loadDeployState = async () => {
  try {
    deployState.value = await fetchDeployState(props.knowledgeBaseId);
  } catch {
    // 部署状态读取失败不应阻塞版本列表；置空 → 不显示徽章（不误报"未部署"）
    deployState.value = null;
  }
};

const deployLabel = computed(() => {
  const s = deployState.value;
  if (!s) return '';
  if (s.state === 'deployed') {
    return s.deployed_at
      ? t('graphExplorer.versions.deployStateDeployedAt', { time: formatTime(s.deployed_at) })
      : t('graphExplorer.versions.deployStateDeployed');
  }
  if (s.state === 'not-deployed') return t('graphExplorer.versions.deployStateNotDeployed');
  return t('graphExplorer.versions.deployStateUnknown');
});

const deployTheme = computed<'success' | 'warning' | 'default'>(() => {
  const s = deployState.value;
  if (s?.state === 'deployed') return 'success';
  if (s?.state === 'not-deployed') return 'warning';
  return 'default';
});

const deployStateTip = computed(() => {
  const s = deployState.value;
  if (!s) return '';
  if (s.state === 'unknown') return s.reason || t('graphExplorer.versions.deployStateUnknown');
  if (s.state === 'deployed' && s.counts) {
    return t('graphExplorer.versions.deployStateCounts', {
      nodes: s.counts.nodes,
      edges: s.counts.edges,
    });
  }
  return t('graphExplorer.versions.deployStateNotDeployedTip');
});

// 重试部署：有已发布版本但当前未部署成功时可用（否则后端会 409，无对象可部署）
const canRetryDeploy = computed(() => {
  if (demo.value || redeploying.value) return false;
  const s = deployState.value;
  if (!s || s.state === 'deployed') return false;
  return versions.value.some((v) => v.status === 'published');
});

/**
 * 按部署结果给出语义正确的提示（publish 与 retry 共用，防两处漂移）。
 * 核心修复：deploy 仍在进行（pending）或失败时绝不弹绿色 success —— 这正是
 * "发布失败请到版本页重试"却看不到失败的根因。
 */
const reportDeployOutcome = (result: GraphPublishResult) => {
  const status = result.deploy_status || '';
  if (status === 'done') {
    MessagePlugin.success(t('graphExplorer.versions.deployDone', { version: result.version }));
  } else if (status === 'failed' || result.deploy_error) {
    MessagePlugin.error(t('graphExplorer.versions.deployFailed', {
      version: result.version,
      reason: result.deploy_error || status,
    }));
  } else if (result.deploy_pending) {
    MessagePlugin.warning(t('graphExplorer.versions.deployPending', { version: result.version }));
  } else {
    MessagePlugin.success(t('graphExplorer.versions.publishSuccess', {
      version: result.version,
      status,
    }));
  }
};

const deployFailureMessage = (error: unknown): string => {
  const e = error as { status?: number; message?: string };
  const detail = e?.message || '';
  const base = e?.status === 409
    ? t('graphExplorer.versions.retryDeployNoPublished')
    : t('graphExplorer.versions.retryDeployFailed');
  return `${base}${detail ? `: ${detail}` : ''}`;
};

const retryDeploy = async () => {
  if (!canEdit.value) return;
  if (redeploying.value) return;
  redeploying.value = true;
  try {
    const result = await redeployGraphVersion(props.knowledgeBaseId);
    reportDeployOutcome(result);
    await loadDeployState();
    await loadVersions();
  } catch (error) {
    MessagePlugin.error(deployFailureMessage(error));
  } finally {
    redeploying.value = false;
  }
};

defineExpose({ refresh: loadVersions });

// 默认选中最新版本行：会话内模拟构建产生的版本（与画布版本头同一来源）
const versionRowClass = ({ row }: { row: GraphVersion }) =>
  getSessionBuildVersion()?.version === row.version ? 'graph-versions__row--latest' : '';

onMounted(() => {
  loadVersions();
  loadDeployState();
});

/* ---------- 版本对比 ---------- */
interface DiffSide { from: number; to: number; added: number; removed: number; changed: number }
interface AssetDiff {
  summary: { nodes: DiffSide; edges: DiffSide };
  nodes: {
    added: Array<{ id: string; type: string; name: string }>;
    removed: Array<{ id: string; type: string; name: string }>;
    changed: Array<{ id: string; type: string; name: string }>;
  };
  edges: {
    added: Array<{ id: string; type: string; source: string; target: string }>;
    removed: Array<{ id: string; type: string; source: string; target: string }>;
  };
}
const diffVisible = ref(false);
const diffLoading = ref(false);
const diffData = ref<AssetDiff | null>(null);
const diffTitle = ref('');

const openDiff = async (row: GraphVersion) => {
  if (!props.knowledgeBaseId) return;
  diffVisible.value = true;
  diffLoading.value = true;
  diffData.value = null;
  try {
    const res = await httpGet<{ success?: boolean; data?: AssetDiff }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/diff/${encodeURIComponent(row.version)}`,
    );
    diffData.value = res?.data ?? null;
    diffTitle.value = `${row.version} → ${t('graphExplorer.versions.diffLatest')}`;
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('graphExplorer.versions.diffFailed'));
    diffVisible.value = false;
  } finally {
    diffLoading.value = false;
  }
};

/* ---------- 部署预演（任务181：deploy-preview 前端化） ----------
   只读 dry-run：上游 GET /api/org-graph/deploy-preview 回读部署目标当前数据
   做 diff，不写任何东西，所以放在发布/重试按钮旁边随时可点。
   与 retryDeploy 一样不预判角色：Go 层按 Editor 校验，只读账号会拿到
   403 的可行动错误并由下面 catch 原样弹出。 */
const previewVisible = ref(false);
const preview = ref<GraphDeployPreview | null>(null);
const deployPreviewLoading = ref(false);
const previewTitle = computed(() => t('graphExplorer.versions.deployPreviewTitle'));

interface DeployDiffRow {
  key: string;
  label: string;
  total: number;
  added: number;
  changed: number;
  removed: number;
  unchanged: number;
  extra: string;
}

const targetLabel = (tid: string) => {
  const map: Record<string, string> = {
    remote: t('graphExplorer.versions.deployTargetRemote'),
    'hg-remote': t('graphExplorer.versions.deployTargetHugegraph'),
  };
  return map[tid] || tid;
};

/** 向量卡补充说明：改文案/改元数据/待向量化，rewriteAll 时给出上游原因 */
const vectorsExtra = (c?: DeployDiffCount): string => {
  if (!c) return '';
  const parts: string[] = [];
  if (c.textChanged) parts.push(t('graphExplorer.versions.deployPreviewTextChanged', { n: c.textChanged }));
  if (c.metaChanged) parts.push(t('graphExplorer.versions.deployPreviewMetaChanged', { n: c.metaChanged }));
  if (c.needEmbedding) parts.push(t('graphExplorer.versions.deployPreviewNeedEmbedding', { n: c.needEmbedding }));
  if (c.pending) parts.push(t('graphExplorer.versions.deployPreviewPendingVectors', { n: c.pending }));
  if (c.rewriteAll) {
    parts.push(c.rewriteReason
      ? t('graphExplorer.versions.deployPreviewRewriteAll', { reason: c.rewriteReason })
      : t('graphExplorer.versions.deployPreviewRewriteAllNoReason'));
  }
  return parts.join(' · ');
};

/**
 * 把上游 diff 拆成三张卡（节点 / 关系 / 向量）。
 *
 * changeRate 与 idDriftRate 刻意不展示：实测 223-graph 的 changeRate=1.6383
 * —— added 与 removed 同时进分子而分母只有 total，当百分比读会把人带偏。
 * 需要判断改动规模时直接看 +/~/- 三个数。
 */
const diffRows = (diff: DeployPreviewTarget['diff']): DeployDiffRow[] => {
  if (!diff) return [];
  const num = (v?: number) => (typeof v === 'number' ? v : 0);
  const rows: DeployDiffRow[] = [];
  const push = (key: string, label: string, c?: DeployDiffCount, extra = '') => {
    if (!c) return;
    rows.push({
      key,
      label,
      total: num(c.total),
      added: num(c.added),
      changed: num(c.changed),
      removed: num(c.removed),
      unchanged: num(c.unchanged),
      extra,
    });
  };
  push('nodes', t('graphExplorer.versions.deployPreviewNodes'), diff.nodes);
  push('edges', t('graphExplorer.versions.deployPreviewEdges'), diff.edges);
  push('vectors', t('graphExplorer.versions.deployPreviewVectors'), diff.vectors, vectorsExtra(diff.vectors));
  return rows;
};

const openDeployPreview = async () => {
  if (!props.knowledgeBaseId || deployPreviewLoading.value) return;
  previewVisible.value = true;
  deployPreviewLoading.value = true;
  preview.value = null;
  try {
    // 无选项即预演当前生效版本；不为"没选项"塞占位字段（后端容忍空 body）
    preview.value = await fetchDeployPreview(props.knowledgeBaseId);
  } catch (e) {
    const err = e as { status?: number; message?: string };
    MessagePlugin.error(err?.message || t('graphExplorer.versions.deployPreviewFailed'));
    previewVisible.value = false;
  } finally {
    deployPreviewLoading.value = false;
  }
};
</script>

<style lang="less" scoped>
.graph-versions {
  /* #244 自带滚动盒：宿主 .wiki-main-area 是 block + overflow:hidden + 定高 662px，
     且不是 flex 容器——原来写的 flex:1 在此**完全不生效**，height 落到 auto，于是
     overflow:auto 永不触发滚动，实测被裁 16px 且真实滚轮 scrollTop 恒 0。改用
     height:100% + box-sizing:border-box（对齐 #243 evolve / GraphExplorer 范式）。 */
  box-sizing: border-box;
  height: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 16px;
  min-height: 0;
  overflow: auto;

  &__head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
    padding: 12px 14px;
    border: 1px solid var(--td-border-level-1-color);
    border-radius: var(--app-radius-lg);
    background:
      linear-gradient(110deg, rgb(7 192 202 / 7%), transparent 42%),
      var(--td-bg-color-container);
  }

  &__head-main {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
    flex: 1;
  }

  &__head-icon {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;
    width: 38px;
    height: 38px;
    border-radius: var(--app-radius-md);
    background: var(--td-brand-color-1);
    color: var(--td-brand-color);
  }

  &__head-text {
    min-width: 0;
  }

  &__title {
    margin: 0;
    font-size: var(--app-text-md);
    font-weight: 600;
    color: var(--td-text-color-primary);
  }

  &__subtitle {
    margin: 2px 0 0;
    font-size: var(--app-text-sm);
    line-height: 1.5;
    color: var(--td-text-color-secondary);
  }

  &__head-stats {
    display: inline-flex;
    gap: 18px;
    flex-shrink: 0;
  }

  &__stat {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 1px;

    &.is-published .graph-versions__stat-num {
      color: var(--td-brand-color);
    }
  }

  &__stat-num {
    font-size: var(--app-text-3xl);
    font-weight: 700;
    line-height: 1.1;
    color: var(--td-text-color-primary);
    font-variant-numeric: tabular-nums;
  }

  &__stat-label {
    font-size: var(--app-text-xs);
    color: var(--td-text-color-secondary);
  }

  &__toolbar {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  &__version {
    font-family: var(--td-font-family-code, monospace);
    font-size: var(--app-text-md);
  }

  &__remark {
    color: var(--td-text-color-secondary);
    font-size: var(--app-text-sm);
  }

  &__row--latest {
    background-color: var(--td-brand-color-light);

    &:hover > td {
      background-color: var(--td-brand-color-light);
    }
  }
}

.graph-versions__preview-loading {
  display: flex;
  justify-content: center;
  padding: 32px 0;
}
.graph-versions__preview-section {
  margin-bottom: 14px;
}
.graph-versions__preview-label {
  margin: 0 0 4px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-versions__preview-value {
  margin: 0;
  font-size: var(--app-text-md);
  color: var(--td-text-color-primary);
  font-weight: 500;
  &.is-pass { color: var(--td-success-color); }
  &.is-block { color: var(--td-error-color); }
}
.graph-versions__preview-score {
  display: flex;
  align-items: center;
  gap: 8px;
}
.graph-versions__preview-grade {
  font-size: var(--app-text-lg);
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-versions__preview-suggestion {
  margin: 4px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-versions__preview-list {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: var(--app-text-xs);
  color: var(--td-error-color);
  li { margin-bottom: 2px; }
}
.graph-versions__diff-loading {
  display: flex;
  justify-content: center;
  padding: 40px 0;
}
.graph-versions__diff-summary {
  display: flex;
  gap: 10px;
}
.graph-versions__diff-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 6px;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 12px;
  background: var(--td-bg-color-container);
}
.graph-versions__diff-label {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-versions__diff-nums {
  font-size: var(--app-text-xl);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-versions__diff-delta {
  display: flex;
  gap: 6px;
}
.graph-versions__diff-section {
  margin: 16px 0 8px;
  font-size: var(--app-text-md);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-versions__diff-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 420px;
  overflow: auto;
}
.graph-versions__diff-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: var(--app-radius-sm);
  font-size: var(--app-text-sm);
}
.graph-versions__diff-row.is-added { background: var(--td-success-color-1); }
.graph-versions__diff-row.is-removed { background: var(--td-error-color-1); }
.graph-versions__diff-row.is-changed { background: var(--td-warning-color-1); }
.graph-versions__diff-type {
  margin-left: auto;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-versions__diff-edge {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-versions__diff-empty {
  text-align: center;
  color: var(--td-text-color-placeholder);
  padding: 24px 0;
}

/* ---------- 部署预演抽屉（任务181） ---------- */
.graph-versions__preview-scope {
  margin: 0 0 12px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-versions__dp-target {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 12px;
  margin-bottom: 12px;
  background: var(--td-bg-color-container);
}
.graph-versions__dp-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}
.graph-versions__dp-name {
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-versions__dp-hint {
  margin: 6px 0;
  font-size: var(--app-text-xs);
  color: var(--td-warning-color);
}
.graph-versions__dp-hints {
  margin: 6px 0;
  padding-left: 18px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  li { margin-bottom: 2px; }
}
.graph-versions__dp-diff {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 8px;
}
.graph-versions__dp-card {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-secondarycontainer);
}
.graph-versions__dp-extra {
  width: 100%;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-versions__dp-note {
  margin: 12px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}
</style>
