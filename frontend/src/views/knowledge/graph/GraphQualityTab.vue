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
      <!-- 审核范围：全图 / 各领域（域级只审该域子图） -->
      <t-select
        v-model="auditScope"
        size="small"
        class="graph-quality__scope"
        :disabled="deepAuditing"
        :options="auditScopeOptions"
      />
      <t-button
        theme="default"
        size="small"
        :loading="deepAuditing"
        :disabled="!kbId || deepAuditIssues.length > 0"
        @click="startDeepAudit"
      >
        <template #icon><t-icon name="robot" /></template>
        {{ t('knowledgeEditor.graphQuality.deepAudit') }}
      </t-button>
      <span class="graph-quality__hint">{{ t('knowledgeEditor.graphQuality.scanHint') }}</span>
    </div>

    <!-- 质量评分卡：总分 + 四维分解 + 连通性指标 + 改进建议 -->
    <div v-if="report?.score" class="graph-quality__score-card">
      <div class="graph-quality__score-main">
        <div class="graph-quality__score-ring" :class="gradeClass">
          {{ report.score.overall ?? '—' }}
        </div>
        <div class="graph-quality__score-head">
          <p class="graph-quality__score-title">
            {{ t('knowledgeEditor.graphQuality.scoreTitle') }}
            <span class="graph-quality__score-grade" :class="gradeClass">{{ report.score.grade || 'F' }}</span>
            <t-tag v-if="report.score.blocking" size="small" theme="danger" variant="light">
              {{ t('knowledgeEditor.graphQuality.hasBlockers') }}
            </t-tag>
            <t-tag v-if="report.score.skipped?.includes('source')" size="small" variant="light">
              {{ t('knowledgeEditor.graphQuality.sourceSkipped') }}
            </t-tag>
          </p>
          <p class="graph-quality__score-meta">
            {{ t('knowledgeEditor.graphQuality.rulesVersion') }}: {{ report.score.rulesVersion || '-' }}
          </p>
        </div>
      </div>

      <!-- 四维分解：结构 / 召回 / 语义 / 连通 -->
      <div v-if="report.score.dimensions?.length" class="graph-quality__dims">
        <div v-for="dim in report.score.dimensions" :key="dim.key" class="graph-quality__dim">
          <p class="graph-quality__dim-head">
            <span>{{ dim.name }} <em class="graph-quality__dim-weight">({{ dim.weight ?? 0 }}%)</em></span>
            <span class="graph-quality__dim-score" :class="dimClass(dim)">
              {{ dim.skipped ? t('knowledgeEditor.graphQuality.dimSkipped') : dim.score }}
            </span>
          </p>
          <div class="graph-quality__dim-bar">
            <div class="graph-quality__dim-fill" :class="dimClass(dim)" :style="{ width: dimWidth(dim) }" />
          </div>
          <p v-if="(dim.issues ?? 0) > 0" class="graph-quality__dim-issues">
            {{ t('knowledgeEditor.graphQuality.dimIssues', { n: dim.issues ?? 0 }) }}
          </p>
        </div>
      </div>

      <!-- 连通性指标 -->
      <div v-if="report.score.metrics" class="graph-quality__metrics">
        <div v-for="m in metricEntries" :key="m.key" class="graph-quality__metric">
          <span class="graph-quality__metric-value">{{ m.value }}</span>
          <span class="graph-quality__metric-label">{{ m.label }}</span>
        </div>
      </div>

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

      <!-- 改进建议 -->
      <div v-if="report.score.advice?.length" class="graph-quality__advice">
        <p class="graph-quality__advice-title">{{ t('knowledgeEditor.graphQuality.adviceTitle') }}</p>
        <div
          v-for="(item, i) in report.score.advice"
          :key="'adv-' + i"
          class="graph-quality__advice-row"
          :class="{ 'is-clickable': item.action === 'enhance' }"
          @click="item.action === 'enhance' && startEnhance()"
        >
          <t-tag size="small" :theme="adviceTheme(item.kind)" variant="light">
            {{ adviceKindLabel(item.kind) }}
          </t-tag>
          <span class="graph-quality__advice-label">{{ item.label }}</span>
          <span v-if="(item.count ?? 0) > 1" class="graph-quality__advice-count">×{{ item.count }}</span>
        </div>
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

    <!-- AI 深度审核结果（SSE 逐批） -->
    <div v-if="deepAuditIssues.length || deepAuditing" class="graph-quality__findings">
      <p class="graph-quality__section-title">
        {{ t('knowledgeEditor.graphQuality.deepAuditTitle') }}
        <t-tag size="small" variant="light">{{ deepAuditIssues.length }}</t-tag>
        <t-tag v-if="deepAuditing" size="small" theme="primary" variant="light-outline">
          {{ t('knowledgeEditor.graphQuality.deepAuditRunning') }}
        </t-tag>
      </p>
      <div class="graph-quality__deep-list">
        <div v-for="(issue, i) in deepAuditIssues" :key="'da-' + i" class="graph-quality__deep-item">
          <div class="graph-quality__deep-head">
            <t-tag
              size="small"
              :theme="issue.severity === 'error' ? 'danger' : issue.severity === 'warning' ? 'warning' : 'default'"
              variant="light"
            >
              {{ issue.category }}
            </t-tag>
            <span v-if="issue.target" class="graph-quality__deep-target">{{ issue.target }}</span>
          </div>
          <p class="graph-quality__deep-message">{{ issue.message }}</p>
          <p v-if="issue.suggestion" class="graph-quality__deep-suggestion">{{ issue.suggestion }}</p>
          <div v-if="issue.nodeId" class="graph-quality__deep-actions">
            <t-button size="small" variant="text" theme="primary" @click="emit('locate', issue.nodeId)">
              {{ t('knowledgeEditor.graphQuality.locate') }}
            </t-button>
          </div>
        </div>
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
      >
        <template #operator="{ row }">
          <t-button
            v-if="row.target?.nodeId"
            size="small"
            variant="text"
            theme="default"
            @click="emit('locate', row.target!.nodeId!)"
          >
            {{ t('knowledgeEditor.graphQuality.locate') }}
          </t-button>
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

    <!-- AI 增强提议 -->
    <div class="graph-quality__enhance">
      <div class="graph-quality__enhance-bar">
        <t-button
          theme="primary"
          size="small"
          :loading="enhanceStarting || enhancePolling"
          :disabled="!kbId || !report"
          @click="startEnhance"
        >
          <template #icon><t-icon name="robot" /></template>
          {{ t('knowledgeEditor.graphQuality.enhanceStart') }}
        </t-button>
        <span v-if="enhanceStatus" class="graph-quality__hint">{{ enhanceStatus }}</span>
      </div>

      <!-- 提议列表 -->
      <template v-if="proposals.length">
        <p class="graph-quality__section-title">
          {{ t('knowledgeEditor.graphQuality.proposalsTitle') }}
          <t-tag size="small" variant="light">{{ proposals.length }}</t-tag>
          <span class="graph-quality__proposal-stats">
            {{ t('knowledgeEditor.graphQuality.proposalStats', { accepted: decidedAccepted, total: proposals.length }) }}
          </span>
        </p>
        <div class="graph-quality__proposal-list">
          <div v-for="(p, i) in proposals" :key="p.proposalId || i" class="graph-quality__proposal">
            <div class="graph-quality__proposal-head">
              <t-tag size="small" :theme="proposalTheme(p)" variant="light">{{ proposalActionLabel(p) }}</t-tag>
              <span class="graph-quality__proposal-target">{{ proposalTarget(p) }}</span>
              <span class="graph-quality__proposal-field">{{ p.field || '-' }}</span>
            </div>
            <div class="graph-quality__proposal-values">
              <span class="graph-quality__proposal-old">{{ formatProposalValue(p.currentValue) }}</span>
              <t-icon name="arrow-right" size="14px" class="graph-quality__endpoint-arrow" />
              <span class="graph-quality__proposal-new">{{ formatProposalValue(p.value) }}</span>
            </div>
            <p v-if="p.reason || p.note" class="graph-quality__proposal-reason">{{ p.reason || p.note }}</p>
            <div v-if="proposalDecision(p) === null" class="graph-quality__proposal-actions">
              <t-button size="small" theme="primary" variant="outline" @click="decide(p, 'accept')">
                {{ t('knowledgeEditor.graphQuality.proposalAccept') }}
              </t-button>
              <t-button size="small" theme="danger" variant="outline" @click="decide(p, 'reject')">
                {{ t('knowledgeEditor.graphQuality.proposalReject') }}
              </t-button>
              <t-button size="small" variant="outline" @click="decide(p, 'skip')">
                {{ t('knowledgeEditor.graphQuality.proposalSkip') }}
              </t-button>
            </div>
            <p v-else class="graph-quality__proposal-decided">
              {{ t('knowledgeEditor.graphQuality.proposalDecidedAs', { action: proposalActionLabel(p) }) }}
            </p>
          </div>
        </div>
        <div class="graph-quality__enhance-actions">
          <t-button
            theme="primary"
            size="small"
            :loading="applying"
            :disabled="decidedAccepted === 0"
            @click="applyDecisions"
          >
            {{ t('knowledgeEditor.graphQuality.applyDecisions') }}
          </t-button>
        </div>
        <p v-if="applyReport" class="graph-quality__apply-report">
          {{ t('knowledgeEditor.graphQuality.applyReport', {
            applied: applyReport.applied, failed: applyReport.failed, skipped: applyReport.skipped
          }) }}
        </p>
      </template>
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
import { computed, onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { MessagePlugin } from 'tdesign-vue-next';
import { post, get } from '@/utils/request';

const props = defineProps<{ knowledgeBaseId: string }>();
const emit = defineEmits<{ (e: 'locate', nodeId: string): void }>();
const { t } = useI18n();

interface QualityFinding {
  id: string;
  ruleId?: string;
  layer?: string;
  severity?: 'error' | 'warning' | 'info';
  title?: string;
  message?: string;
  suggestion?: string;
  target?: { nodeId?: string; edgeId?: string } | null;
}
interface QualityDimension {
  key?: string;
  name?: string;
  score?: number | null;
  weight?: number;
  issues?: number;
  skipped?: boolean;
}
interface QualityAdvice {
  kind?: string;
  label?: string;
  ruleIds?: string[];
  count?: number;
  action?: string;
  filter?: { ruleId?: string };
}
interface QualityScore {
  overall?: number | null;
  grade?: string | null;
  blocking?: boolean;
  rulesVersion?: string;
  dimensions?: QualityDimension[];
  metrics?: {
    nodeCount?: number; edgeCount?: number; components?: number;
    largestRatio?: number; edgeNodeRatio?: number; orphanRatio?: number;
  } | null;
  advice?: QualityAdvice[];
  skipped?: string[];
}
interface QualityScanReport {
  scanId?: string;
  score?: QualityScore | null;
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
const gradeClass = computed(() => {
  const g = report.value?.score?.grade;
  if (g === 'A' || g === 'B') return 'is-good';
  if (g === 'C') return 'is-mid';
  return g ? 'is-bad' : '';
});

/* ---------- 评分卡：四维 / 指标 / 建议 ---------- */
const dimClass = (dim: QualityDimension) => {
  if (dim.skipped || dim.score == null) return 'is-skip';
  if (dim.score >= 75) return 'is-good';
  if (dim.score >= 50) return 'is-mid';
  return 'is-bad';
};
const dimWidth = (dim: QualityDimension) => {
  if (dim.skipped || dim.score == null) return '0%';
  return `${Math.min(100, Math.max(0, dim.score))}%`;
};
const metricEntries = computed(() => {
  const m = report.value?.score?.metrics;
  if (!m) return [];
  const pct = (v?: number) => (typeof v === 'number' ? `${Math.round(v * 100)}%` : '-');
  return [
    { key: 'nodes', value: String(m.nodeCount ?? '-'), label: t('knowledgeEditor.graphQuality.mNodes') },
    { key: 'edges', value: String(m.edgeCount ?? '-'), label: t('knowledgeEditor.graphQuality.mEdges') },
    { key: 'components', value: String(m.components ?? '-'), label: t('knowledgeEditor.graphQuality.mComponents') },
    { key: 'largest', value: pct(m.largestRatio), label: t('knowledgeEditor.graphQuality.mLargest') },
    { key: 'edgeNode', value: pct(m.edgeNodeRatio), label: t('knowledgeEditor.graphQuality.mEdgeNode') },
    { key: 'orphan', value: pct(m.orphanRatio), label: t('knowledgeEditor.graphQuality.mOrphan') },
  ];
});
const adviceKindLabel = (kind?: string) => {
  const map: Record<string, string> = {
    blocker: t('knowledgeEditor.graphQuality.advBlocker'),
    autofix: t('knowledgeEditor.graphQuality.advAutofix'),
    manual: t('knowledgeEditor.graphQuality.advManual'),
    dimension: t('knowledgeEditor.graphQuality.advDimension'),
  };
  return map[kind || ''] || kind || '';
};
const adviceTheme = (kind?: string): 'danger' | 'primary' | 'warning' | 'default' => {
  if (kind === 'blocker') return 'danger';
  if (kind === 'autofix') return 'primary';
  if (kind === 'dimension') return 'warning';
  return 'default';
};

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

/* ---------- AI 深度审核（SSE 逐批接收） ---------- */
interface DeepAuditIssue {
  severity?: string;
  category?: string;
  target?: string;
  message?: string;
  suggestion?: string;
  nodeId?: string;
}
const deepAuditing = ref(false);
const deepAuditIssues = ref<DeepAuditIssue[]>([]);

/* ---------- 审核范围（全图 / 按域子图） ---------- */
const auditScope = ref('');
interface GraphNodeLite { id: string; name: string; type: string; description?: string; props?: Record<string, unknown> }
interface GraphEdgeLite { id: string; type: string; source: string; target: string; props?: Record<string, unknown> }
const domainNodes = ref<GraphNodeLite[]>([]);
const domainGraph = ref<{ nodes: GraphNodeLite[]; edges: GraphEdgeLite[] } | null>(null);
const auditScopeOptions = computed(() => [
  { label: t('knowledgeEditor.graphQuality.scopeAll'), value: '' },
  ...domainNodes.value.map(d => ({ label: d.name, value: d.id })),
]);
/** 拉一次图数据提取域列表（DOMAIN 类型节点） */
const loadDomains = async () => {
  if (!kbId.value || domainGraph.value) return;
  try {
    const res = await get<{ success?: boolean; data?: { nodes?: GraphNodeLite[]; edges?: GraphEdgeLite[] } }>(
      `/api/v1/graph-builder/kbs/${kbId.value}/graph`,
    );
    const nodes = res?.data?.nodes ?? [];
    const edges = res?.data?.edges ?? [];
    domainGraph.value = { nodes, edges };
    domainNodes.value = nodes.filter(n => n.type === 'DOMAIN');
  } catch {
    domainGraph.value = null;
  }
};
onMounted(loadDomains);
/** 域子图：域节点 + 从域沿 has_child 可达的全部后代 + 相关边 */
const buildScopeDocument = () => {
  const g = domainGraph.value;
  const scope = auditScope.value;
  if (!g || !scope) return undefined; // 全图: 不带 document, 上游用草稿
  const children = new Map<string, string[]>();
  for (const e of g.edges) {
    if (e.type === 'has_child') children.set(e.source, [...(children.get(e.source) || []), e.target]);
  }
  const keep = new Set<string>([scope]);
  const stack = [scope];
  while (stack.length) {
    const cur = stack.pop()!;
    for (const kid of children.get(cur) || []) {
      if (!keep.has(kid)) { keep.add(kid); stack.push(kid); }
    }
  }
  const nodes = g.nodes.filter(n => keep.has(n.id));
  const edges = g.edges.filter(e => keep.has(e.source) && keep.has(e.target));
  return {
    nodes: nodes.map(n => ({ id: n.id, type: n.type, name: n.name, description: n.description || '', props: n.props || {} })),
    edges: edges.map(e => ({ id: e.id, type: e.type, source: e.source, target: e.target, props: e.props || {} })),
  };
};

const startDeepAudit = async () => {
  if (!kbId.value || deepAuditing.value) return;
  deepAuditing.value = true;
  deepAuditIssues.value = [];
  try {
    const res = await fetch(`/api/v1/graph-builder/kbs/${kbId.value}/audit-stream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify(auditScope.value ? { document: buildScopeDocument() } : {}),
    });
    if (!res.ok || !res.body) {
      throw new Error(`HTTP ${res.status}`);
    }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    // SSE 帧解析: data: <json>\n\n
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const frames = buffer.split('\n\n');
      buffer = frames.pop() || '';
      for (const frame of frames) {
        const dataLine = frame.split('\n').find(l => l.startsWith('data: '));
        if (!dataLine) continue;
        try {
          const evt = JSON.parse(dataLine.slice(6));
          // 事件类型: findings 批次(deterministic + semantic 两组) / error / done
          const batch = Array.isArray(evt.findings) ? evt.findings
            : [...(Array.isArray(evt.deterministic) ? evt.deterministic : []),
               ...(Array.isArray(evt.semantic) ? evt.semantic : [])];
          if (batch.length > 0) {
            const mapped = batch.map((f: Record<string, unknown>) => ({
              severity: String(f.severity || 'info'),
              category: String(f.category || f.ruleId || ''),
              // 多节点问题: node_ids 数组取前三个作为目标摘要
              target: Array.isArray(f.node_ids)
                ? (f.node_ids as string[]).slice(0, 3).join(' / ') + (f.node_ids.length > 3 ? ' …' : '')
                : String(f.target || ''),
              message: String(f.issue || f.message || f.title || ''),
              suggestion: String(f.suggestion || ''),
              nodeId: Array.isArray(f.node_ids) ? String(f.node_ids[0] || '') : String(f.nodeId || ''),
            }));
            deepAuditIssues.value = [...deepAuditIssues.value, ...mapped];
          } else if (evt.error) {
            MessagePlugin.error(String(evt.error.message || evt.error));
            break;
          }
        } catch { /* 非 JSON 帧忽略 */ }
      }
    }
    if (deepAuditIssues.value.length === 0) {
      MessagePlugin.success(t('knowledgeEditor.graphQuality.deepAuditClean'));
    }
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.deepAuditFailed'));
  } finally {
    deepAuditing.value = false;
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

/* ---------- AI 增强提议：异步任务 + 逐条决策 + 应用 ---------- */
interface Proposal {
  proposalId?: string;
  action?: string;
  field?: string;
  value?: unknown;
  currentValue?: unknown;
  reason?: string;
  note?: string;
  target?: { nodeTitle?: string; sourceId?: string; targetId?: string } | null;
}
interface EnhanceTask {
  taskId?: string;
  status?: string;
  progress?: { done?: number; total?: number } | null;
  result?: { proposals?: Proposal[]; reviewId?: string } | null;
  error?: { message?: string } | null;
}

const enhanceStarting = ref(false);
const enhancePolling = ref(false);
const enhanceTaskId = ref('');
const reviewId = ref('');
const proposals = ref<Proposal[]>([]);
const decisionsMap = ref<Record<string, 'accept' | 'reject' | 'edit' | 'skip'>>({});
const applying = ref(false);
const applyReport = ref<{ applied: number; failed: number; skipped: number } | null>(null);

const enhanceStatus = computed(() => {
  if (enhanceStarting.value) return t('knowledgeEditor.graphQuality.enhanceStarting');
  if (enhancePolling.value) {
    return t('knowledgeEditor.graphQuality.enhanceRunning');
  }
  return '';
});

const decidedAccepted = computed(() =>
  Object.values(decisionsMap.value).filter(v => v === 'accept').length);

const proposalDecision = (p: Proposal): string | null =>
  decisionsMap.value[p.proposalId || ''] || null;

const proposalActionLabel = (p: Proposal): string => {
  const d = proposalDecision(p);
  if (d === 'accept') return t('knowledgeEditor.graphQuality.proposalAccepted');
  if (d === 'reject') return t('knowledgeEditor.graphQuality.proposalRejected');
  if (d === 'skip') return t('knowledgeEditor.graphQuality.proposalSkipped');
  return p.action || '-';
};

const proposalTheme = (p: Proposal): string => {
  const d = proposalDecision(p);
  if (d === 'accept') return 'success';
  if (d === 'reject') return 'danger';
  return 'primary';
};

const proposalTarget = (p: Proposal): string =>
  p.target?.nodeTitle || p.target?.sourceId || '-';

const formatProposalValue = (v: unknown): string => {
  if (v === null || v === undefined) return '-';
  if (typeof v === 'string') return v;
  try { return JSON.stringify(v); } catch { return String(v); }
};

const startEnhance = async () => {
  if (!kbId.value || enhanceStarting.value) return;
  enhanceStarting.value = true;
  applyReport.value = null;
  try {
    const res = await post<{ success?: boolean; data?: { taskId?: string } }>(
      `/api/v1/graph-builder/kbs/${kbId.value}/enhance-start`,
      {},
      { timeout: 120000 },
    );
    const taskId = res?.data?.taskId;
    if (!taskId) throw new Error('invalid enhance start payload');
    enhanceTaskId.value = taskId;
    proposals.value = [];
    decisionsMap.value = {};
    enhanceStarting.value = false;
    enhancePolling.value = true;
    pollEnhanceTask();
  } catch (e) {
    enhanceStarting.value = false;
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.enhanceFailed'));
  }
};

const pollEnhanceTask = () => {
  if (!enhanceTaskId.value || !kbId.value) return;
  const timer = setInterval(async () => {
    try {
      const res = await get<{ success?: boolean; data?: EnhanceTask }>(
        `/api/v1/graph-builder/kbs/${kbId.value}/enhance-task/${enhanceTaskId.value}`,
        { timeout: 30000 },
      );
      const task = res?.data;
      if (!task) return;
      if (task.status === 'running' || task.status === 'pending') {
        return; // 继续轮询
      }
      clearInterval(timer);
      enhancePolling.value = false;
      if (task.status === 'done' || task.result) {
        proposals.value = task.result?.proposals ?? [];
        reviewId.value = task.result?.reviewId || '';
        MessagePlugin.success(t('knowledgeEditor.graphQuality.enhanceDone', { n: proposals.value.length }));
      } else {
        MessagePlugin.error(task.error?.message || t('knowledgeEditor.graphQuality.enhanceFailed'));
      }
    } catch {
      clearInterval(timer);
      enhancePolling.value = false;
      MessagePlugin.error(t('knowledgeEditor.graphQuality.enhanceFailed'));
    }
  }, 3000);
};

const decide = (p: Proposal, action: 'accept' | 'reject' | 'skip') => {
  if (!p.proposalId) return;
  decisionsMap.value = { ...decisionsMap.value, [p.proposalId]: action };
};

const applyDecisions = async () => {
  if (!kbId.value || !reviewId.value || applying.value) return;
  applying.value = true;
  try {
    const decisions = Object.entries(decisionsMap.value)
      .filter(([, action]) => action !== undefined)
      .map(([proposalId, action]) => ({ proposalId, action }));
    const res = await post<{ success?: boolean; data?: {
      items?: Array<{ status?: string }>;
    } }>(`/api/v1/graph-builder/kbs/${kbId.value}/review-apply`, {
      reviewId: reviewId.value,
      decisions,
      save: true,
    }, { timeout: 120000 });
    const items = res?.data?.items ?? [];
    applyReport.value = {
      applied: items.filter(i => i.status === 'applied').length,
      failed: items.filter(i => i.status === 'failed').length,
      skipped: items.filter(i => i.status === 'skipped').length,
    };
    MessagePlugin.success(t('knowledgeEditor.graphQuality.applyDone'));
    // 应用后重新质检看效果
    await runScan();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.applyFailed'));
  } finally {
    applying.value = false;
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
  align-items: center;
  gap: 14px;
}
.graph-quality__score-ring {
  width: 56px;
  height: 56px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--app-text-3xl);
  font-weight: 700;
  border: 2px solid var(--td-text-color-placeholder);
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
  &.is-good { border-color: var(--td-success-color); color: var(--td-success-color); background: var(--td-success-color-1); }
  &.is-mid { border-color: var(--td-warning-color); color: var(--td-warning-color); background: var(--td-warning-color-1); }
  &.is-bad { border-color: var(--td-error-color); color: var(--td-error-color); background: var(--td-error-color-1); }
}
.graph-quality__score-head {
  min-width: 0;
}
.graph-quality__score-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.graph-quality__score-grade {
  font-size: var(--app-text-lg);
  font-weight: 600;
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__score-meta {
  margin: 2px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__dims {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-top: 12px;
}
.graph-quality__dim-head {
  margin: 0 0 4px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
}
.graph-quality__dim-weight {
  font-style: normal;
  color: var(--td-text-color-placeholder);
}
.graph-quality__dim-score {
  font-weight: 600;
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
  &.is-skip { color: var(--td-text-color-placeholder); }
}
.graph-quality__dim-bar {
  height: 6px;
  border-radius: var(--td-radius-default);
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;
}
.graph-quality__dim-fill {
  height: 100%;
  border-radius: var(--td-radius-default);
  transition: width var(--app-motion-slow);
  &.is-good { background: var(--td-success-color); }
  &.is-mid { background: var(--td-warning-color); }
  &.is-bad { background: var(--td-error-color); }
}
.graph-quality__dim-issues {
  margin: 3px 0 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__metrics {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 8px;
  margin-top: 12px;
}
.graph-quality__metric {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 1px;
  padding: 6px 2px;
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-secondarycontainer);
}
.graph-quality__metric-value {
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-quality__metric-label {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__advice {
  margin-top: 10px;
}
.graph-quality__advice-title {
  margin: 0 0 6px;
  font-size: var(--app-text-xs);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-quality__advice-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 0;
  font-size: var(--app-text-xs);
  &.is-clickable {
    cursor: pointer;
    &:hover .graph-quality__advice-label { color: var(--td-brand-color); }
  }
}
.graph-quality__advice-label {
  color: var(--td-text-color-primary);
}
.graph-quality__advice-count {
  color: var(--td-text-color-secondary);
}
.graph-quality__layers {.graph-quality__layers {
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
.graph-quality__deep-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 420px;
  overflow: auto;
}
.graph-quality__deep-item {
  border: 1px dashed var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 10px 12px;
}
.graph-quality__deep-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.graph-quality__deep-target {
  font-weight: 500;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-quality__deep-message {
  margin: 6px 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-quality__deep-suggestion {
  margin: 4px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__deep-actions {
  display: flex;
  justify-content: flex-end;
}
.graph-quality__enhance {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.graph-quality__enhance-bar {
  display: flex;
  align-items: center;
  gap: 10px;
}
.graph-quality__proposal-stats {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  margin-left: 8px;
}
.graph-quality__proposal-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 480px;
  overflow: auto;
  padding-right: 4px;
}
.graph-quality__proposal {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 10px 12px;
  background: var(--td-bg-color-container);
}
.graph-quality__proposal-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.graph-quality__proposal-target {
  font-weight: 500;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-quality__proposal-field {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__proposal-values {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}
.graph-quality__proposal-old {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  text-decoration: line-through;
  word-break: break-all;
}
.graph-quality__proposal-new {
  font-size: var(--app-text-sm);
  color: var(--td-success-color);
  font-weight: 500;
  word-break: break-all;
}
.graph-quality__proposal-reason {
  margin: 6px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__proposal-actions {
  display: flex;
  gap: 8px;
  margin-top: 8px;
}
.graph-quality__proposal-decided {
  margin: 8px 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__enhance-actions {
  display: flex;
  justify-content: flex-end;
}
.graph-quality__apply-report {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-quality__ignore-tip {
  margin: 0 0 10px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
</style>
