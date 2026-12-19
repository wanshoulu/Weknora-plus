<template>
  <div class="graph-quality">
    <!-- 页头：标题 + 规则集徽标 + 一句话说明；右侧只读标识与「设置与诊断」入口 -->
    <div class="graph-quality__head">
      <div class="graph-quality__head-main">
        <span class="graph-quality__head-icon">
          <t-icon name="chart-bar" size="20px" />
        </span>
        <div class="graph-quality__head-text">
          <p class="graph-quality__title">
            {{ t('knowledgeEditor.graphQuality.panelTitle') }}
            <span v-if="report?.score?.rulesVersion" class="graph-quality__title-chip">
              {{ t('knowledgeEditor.graphQuality.rulesVersionLabel', { version: report.score.rulesVersion }) }}
            </span>
          </p>
          <p class="graph-quality__subtitle">{{ t('knowledgeEditor.graphQuality.panelDesc') }}</p>
        </div>
      </div>
      <div class="graph-quality__head-actions">
        <t-tag v-if="!canEdit" size="small" variant="light">{{ t('knowledgeEditor.graphQuality.readOnly') }}</t-tag>
        <t-button variant="text" size="small" class="graph-quality__advanced-toggle" @click="showAdvanced = !showAdvanced">
          {{ showAdvanced ? t('knowledgeEditor.graphQuality.advancedHide') : t('knowledgeEditor.graphQuality.advancedShow') }}
          <t-icon :name="showAdvanced ? 'chevron-up' : 'chevron-down'" size="14px" />
        </t-button>
      </div>
    </div>

    <!-- 三种检查是三个独立视图，切换后动作、结论、结果都换一套 -->
    <div class="graph-quality__views">
      <t-radio-group v-model="activeView" size="small">
        <t-radio-button value="score">{{ t('knowledgeEditor.graphQuality.viewScore') }}</t-radio-button>
        <t-radio-button value="audit">{{ t('knowledgeEditor.graphQuality.viewAudit') }}</t-radio-button>
        <t-radio-button value="gate">{{ t('knowledgeEditor.graphQuality.viewGate') }}</t-radio-button>
      </t-radio-group>
      <span class="graph-quality__view-desc">{{ viewDesc }}</span>
    </div>

    <!-- 动作条：按钮只出现在自己的视图里，右边写清最近一次运行与只读性质 -->
    <div class="graph-quality__action">
      <t-button v-if="activeView === 'score'" theme="primary" size="small" :loading="scanning" :disabled="!canEdit || !kbId" @click="runScan">
        <template #icon><t-icon name="chart-bar" /></template>{{ t('knowledgeEditor.graphQuality.runScan') }}
      </t-button>
      <t-button v-if="activeView === 'score'" variant="outline" size="small" :disabled="!canEdit || !kbId" @click="openImportSource">
        <template #icon><t-icon name="upload" /></template>{{ t('knowledgeEditor.graphQuality.importSource') }}
      </t-button>
      <t-button v-if="activeView === 'audit'" theme="primary" size="small" :loading="deepAuditing" :disabled="!canEdit || !kbId" @click="startDeepAudit">
        <template #icon><t-icon name="robot" /></template>{{ t('knowledgeEditor.graphQuality.deepAudit') }}
      </t-button>
      <t-button v-if="activeView === 'gate'" theme="primary" size="small" :loading="gateLoading" :disabled="!canEdit || !kbId" @click="runGateCheck">
        <template #icon><t-icon name="secured" /></template>{{ t('knowledgeEditor.graphQuality.gateCheck') }}
      </t-button>
      <span class="graph-quality__action-meta">{{ actionMeta }}</span>
    </div>

    <!-- 导入源表：把人工校订的源表模型存为草稿评分素材，解锁内容完整性/语义充分性两维 -->
    <t-dialog
      v-model:visible="importSourceVisible"
      :header="t('knowledgeEditor.graphQuality.importSourceTitle')"
      :confirm-btn="{ content: t('knowledgeEditor.graphQuality.importSourceConfirm'), loading: importSourceApplying, disabled: !importSourceValid }"
      :cancel-btn="t('common.cancel')"
      width="560px"
      @confirm="applyImportSource"
    >
      <p class="graph-quality__import-hint">{{ t('knowledgeEditor.graphQuality.importSourceHint') }}</p>
      <t-textarea
        v-model="importSourceText"
        class="graph-quality__import-area"
        :placeholder="t('knowledgeEditor.graphQuality.importSourcePlaceholder')"
        :autosize="{ minRows: 8, maxRows: 14 }"
        spellcheck="false"
      />
      <p v-if="importSourceError" class="graph-quality__import-error">{{ importSourceError }}</p>
    </t-dialog>

    <!-- 结论条：结论只属于当前视图，不再被上一次检查的结论覆盖 -->
    <div class="graph-quality__status" :class="statusTone">
      <span class="graph-quality__status-icon"><t-icon :name="statusIcon" size="16px" /></span>
      <div class="graph-quality__status-body">
        <p class="graph-quality__status-head">{{ statusHeadline }}</p>
        <p v-if="statusSubline" class="graph-quality__status-sub">{{ statusSubline }}</p>
      </div>
    </div>

    <!-- 审核范围只属于内容审核 -->
    <div v-if="activeView === 'audit'" class="graph-quality__bar">
      <span class="graph-quality__hint">{{ t('knowledgeEditor.graphQuality.scopeLabel') }}</span>
      <t-select v-model="auditScope" size="small" class="graph-quality__scope" :disabled="deepAuditing" :options="auditScopeOptions" />
      <span class="graph-quality__hint"><t-icon name="info-circle" size="12px" /> {{ t('knowledgeEditor.graphQuality.scopeTip') }}</span>
    </div>

    <!-- 内容审核打分 + 历史（用户拍板：100 分起按严重度扣分，下限 0）
         容器无条件显示：未审核时展示引导态（含扣分口径），避免整块消失被误认为「没做」 -->
    <template v-if="activeView === 'audit'">
      <div class="graph-quality__audit-score">
        <template v-if="deepAuditStarted">
          <div class="graph-quality__audit-score-ring" :class="'is-' + auditScoreGrade.toLowerCase()">
            <span class="graph-quality__audit-score-num">{{ auditScore }}</span>
          </div>
          <div class="graph-quality__audit-score-info">
            <p class="graph-quality__audit-score-title">
              {{ t('knowledgeEditor.graphQuality.auditScoreTitle') }}
              <span class="graph-quality__audit-score-grade" :class="'is-' + auditScoreGrade.toLowerCase()">{{ auditScoreGrade }}</span>
            </p>
            <p class="graph-quality__audit-score-formula">{{ auditScoreFormula }}</p>
            <p class="graph-quality__audit-score-note">{{ t('knowledgeEditor.graphQuality.auditScoreNote') }}</p>
          </div>
        </template>
        <div v-else class="graph-quality__audit-score-idle">
          <t-icon name="robot" size="22px" />
          <div>
            <p class="graph-quality__audit-score-title">{{ t('knowledgeEditor.graphQuality.auditScoreTitle') }}</p>
            <p class="graph-quality__audit-score-formula">{{ auditScoreFormula }}</p>
            <p class="graph-quality__audit-score-note">{{ t('knowledgeEditor.graphQuality.auditScoreIdle') }}</p>
          </div>
        </div>
      </div>
      <div class="graph-quality__audit-history">
        <p class="graph-quality__audit-history-title">
          {{ t('knowledgeEditor.graphQuality.auditHistoryTitle') }}
          <t-tag size="small" variant="light">{{ auditHistory.length }}</t-tag>
          <span class="graph-quality__audit-history-local">{{ t('knowledgeEditor.graphQuality.auditHistoryLocal') }}</span>
        </p>
        <div v-if="auditHistory.length" class="graph-quality__audit-history-list">
          <button
            v-for="h in auditHistory"
            :key="h.at"
            type="button"
            class="graph-quality__audit-history-item"
            :class="{ 'is-current': lastAuditAt === new Date(Number(h.at)).toLocaleString() }"
            @click="restoreAuditHistory(h)"
          >
            <span class="graph-quality__audit-history-score" :class="'is-' + (h.grade || '').toLowerCase()">{{ h.score }}</span>
            <span class="graph-quality__audit-history-when">{{ new Date(Number(h.at)).toLocaleString() }}</span>
            <span class="graph-quality__audit-history-meta">{{ t('knowledgeEditor.graphQuality.auditHistoryMeta', { n: h.issues?.length ?? 0, scope: h.scope ? (auditScopeOptions.find(o => o.value === h.scope)?.label || h.scope) : t('knowledgeEditor.graphQuality.scopeAll') }) }}</span>
          </button>
        </div>
        <p v-else class="graph-quality__audit-history-empty">{{ t('knowledgeEditor.graphQuality.auditHistoryEmpty') }}</p>
      </div>

      <!-- 一键修复：生成提议 → 逐条决策 → 落地草稿（写操作需二次确认） -->
      <div class="graph-quality__repair">
        <div class="graph-quality__repair-head">
          <button type="button" class="graph-quality__repair-toggle" @click="repairOpen = !repairOpen">
            <t-icon :name="repairOpen ? 'chevron-up' : 'chevron-down'" size="14px" />
            {{ t('knowledgeEditor.graphQuality.repairTitle') }}
          </button>
          <t-button
            v-if="!repairItems.length && !repairProposing"
            size="small"
            variant="outline"
            :disabled="!canEdit || !kbId"
            :loading="repairProposing"
            @click="startRepair"
          >
            {{ t('knowledgeEditor.graphQuality.repairStart') }}
          </t-button>
          <t-button
            v-if="repairItems.length && !repairDone"
            size="small"
            theme="warning"
            :disabled="!canEdit || repairApplying || acceptedCount === 0"
            :loading="repairApplying"
            @click="applyRepair"
          >
            {{ t('knowledgeEditor.graphQuality.repairApply', { n: acceptedCount }) }}
          </t-button>
        </div>
        <p class="graph-quality__repair-tip">{{ t('knowledgeEditor.graphQuality.repairTip') }}</p>
        <div v-if="repairOpen" class="graph-quality__repair-body">
          <p v-if="repairProposing" class="graph-quality__repair-progress">
            <t-loading size="small" /> {{ repairStep }}
          </p>
          <p v-if="repairError" class="graph-quality__repair-error">{{ repairError }}</p>
          <p v-if="repairDone" class="graph-quality__repair-done">{{ t('knowledgeEditor.graphQuality.repairApplied') }}</p>
          <template v-if="repairItems.length">
            <p class="graph-quality__repair-summary">
              {{ t('knowledgeEditor.graphQuality.repairFound', { n: repairItems.length }) }}
            </p>
            <div v-for="item in repairItems" :key="item.proposalId" class="graph-quality__repair-item" :class="{ 'is-skipped': decisionOf(item.proposalId) === 'reject' || decisionOf(item.proposalId) === 'skip' }">
              <div class="graph-quality__repair-item-top">
                <t-tag size="small" variant="light">{{ item.action }}</t-tag>
                <span class="graph-quality__repair-item-title">{{ item.title || item.task || item.proposalId }}</span>
              </div>
              <p v-if="item.problems?.length" class="graph-quality__repair-item-why">{{ (item.problems[0] as Record<string, unknown>).message || (item.problems[0] as Record<string, unknown>).title }}</p>
              <p class="graph-quality__repair-item-change">
                <span class="graph-quality__repair-current">{{ item.current === undefined || item.current === null ? '—' : JSON.stringify(item.current) }}</span>
                <t-icon name="arrow-right" size="12px" />
                <span class="graph-quality__repair-proposed">{{ item.proposed === undefined || item.proposed === null ? '—' : JSON.stringify(item.proposed) }}</span>
              </p>
              <div class="graph-quality__repair-item-decisions">
                <button type="button" :class="['graph-quality__repair-dec', { 'is-on': decisionOf(item.proposalId) === 'accept' }]" @click="setDecision(item.proposalId, 'accept')">{{ t('knowledgeEditor.graphQuality.repairAccept') }}</button>
                <button type="button" :class="['graph-quality__repair-dec', { 'is-on': decisionOf(item.proposalId) === 'reject' }]" @click="setDecision(item.proposalId, 'reject')">{{ t('knowledgeEditor.graphQuality.repairReject') }}</button>
                <button type="button" :class="['graph-quality__repair-dec', { 'is-on': decisionOf(item.proposalId) === 'skip' }]" @click="setDecision(item.proposalId, 'skip')">{{ t('knowledgeEditor.graphQuality.repairSkip') }}</button>
              </div>
            </div>
          </template>
          <p v-else-if="!repairProposing && !repairError" class="graph-quality__repair-empty">{{ t('knowledgeEditor.graphQuality.repairEmpty') }}</p>
        </div>
      </div>
    </template>

    <!-- 长任务进度 -->
    <div v-if="activeView === 'audit' && deepAuditing" class="graph-quality__progress">
      <t-loading size="small" />
      <span>{{ deepAuditStep || t('knowledgeEditor.graphQuality.deepAuditWaiting') }}</span>
      <t-tag v-if="deepAuditBatches > 0" size="small" variant="light">
        {{ t('knowledgeEditor.graphQuality.auditBatch', { n: deepAuditBatches }) }}
      </t-tag>
    </div>

    <!-- 异常状态只出现在对应视图 -->
    <template v-if="activeView === 'audit'">
      <t-alert v-if="deepAuditWarnings.length" theme="warning"
        :message="t('knowledgeEditor.graphQuality.deepAuditDegradedNote', { reason: deepAuditWarnings.join(' · ') })" />
      <t-alert v-if="deepAuditFailed" theme="error" :message="t('knowledgeEditor.graphQuality.deepAuditFailed')" />
    </template>
    <!-- 问题清单：规则评分看评分发现，内容审核看审核发现，各自带归属与运行时间 -->
    <div v-if="activeView === 'score' || activeView === 'audit'" class="graph-quality__issues">
      <div class="graph-quality__issues-head">
        <p class="graph-quality__section-title">
          {{ activeView === 'score' ? t('knowledgeEditor.graphQuality.issuesScoreTitle') : t('knowledgeEditor.graphQuality.issuesTitle') }}
          <t-tag size="small" variant="light">{{ displayIssues.length }}</t-tag>
          <span class="graph-quality__section-aside">{{ resultMeta }}</span>
        </p>
        <div v-if="activeView === 'audit'" class="graph-quality__issues-tools">
          <t-radio-group v-model="auditSourceFilter" size="small">
            <t-radio-button value="all">{{ t('knowledgeEditor.graphQuality.sourceAll') }}</t-radio-button>
            <t-radio-button value="deterministic">{{ t('knowledgeEditor.graphQuality.sourceRule') }}</t-radio-button>
            <t-radio-button value="semantic">{{ t('knowledgeEditor.graphQuality.sourceSemantic') }}</t-radio-button>
          </t-radio-group>
        </div>
      </div>
      <t-table
        v-if="displayIssues.length"
        row-key="key"
        size="small"
        :data="displayIssues"
        :columns="issueColumns"
        :pagination="{ defaultCurrent: 1, defaultPageSize: 10, total: displayIssues.length }"
        :hover="true"
      >
        <template #sourceLabel="{ row }">
          <t-tag size="small" :theme="row.source === 'semantic' ? 'primary' : 'default'" variant="light">
            {{ row.sourceLabel }}
          </t-tag>
        </template>
        <template #severityLabel="{ row }">
          <span :class="'graph-quality__level is-' + row.severity">
            <i class="graph-quality__level-dot" />{{ row.severityLabel }}
          </span>
        </template>
        <template #operator="{ row }">
          <t-button v-if="row.nodeId" size="small" variant="text" theme="primary" @click="emit('locate', row.nodeId)">
            {{ t('knowledgeEditor.graphQuality.locateNode') }}
          </t-button>
          <t-button v-if="row.edgeId" size="small" variant="text" theme="primary" @click="emit('locateEdge', row.edgeId)">
            {{ t('knowledgeEditor.graphQuality.locateEdge') }}
          </t-button>
          <t-button
            v-if="row.finding"
            size="small"
            variant="text"
            :disabled="!canEdit || isFindingIgnored(row.finding)"
            @click="ignoreFinding(row.finding)"
          >
            {{ isFindingIgnored(row.finding) ? t('knowledgeEditor.graphQuality.ignored') : t('knowledgeEditor.graphQuality.ignore') }}
          </t-button>
        </template>
      </t-table>

      <div v-else class="graph-quality__empty-state">
        <span class="graph-quality__empty-icon">
          <t-icon :name="emptyIcon" size="20px" />
        </span>
        <p class="graph-quality__empty-title">{{ emptyTitle }}</p>
        <p class="graph-quality__empty-desc">{{ emptyDesc }}</p>
      </div>
    </div>

    <!-- 豁免清单：紧邻问题表展示，用户豁免后立刻能看到已豁免项与撤销入口，不再藏进高级区折叠 -->
    <div v-if="(activeView === 'score' || activeView === 'audit') && ignoreEntries.length" class="graph-quality__ignores">
      <p class="graph-quality__section-title">{{ t('knowledgeEditor.graphQuality.ignoreListTitle') }} <t-tag size="small" variant="light">{{ ignoreEntries.length }}</t-tag></p>
      <t-table row-key="key" size="small" :data="ignoreEntries" :columns="ignoreColumns" :hover="true">
        <template #ignoreOp="{ row }">
          <t-button size="small" variant="text" theme="danger" :disabled="!canEdit" @click="removeIgnore(row)">{{ t('knowledgeEditor.graphQuality.unignore') }}</t-button>
        </template>
      </t-table>
    </div>

    <!-- 评分明细（规则评分视图） -->
    <template v-if="activeView === 'score'">
      <div v-if="report?.score" class="graph-quality__score-card">
        <div class="graph-quality__score-main">
          <div class="graph-quality__score-ring" :class="gradeClass" :style="scoreRingStyle">
            <span class="graph-quality__score-ring-inner" :class="gradeClass">{{ displayScore }}</span>
          </div>
          <div class="graph-quality__score-head">
            <p class="graph-quality__score-title">
              {{ t('knowledgeEditor.graphQuality.scoreTitle') }}
              <span class="graph-quality__score-grade" :class="gradeClass">{{ displayGrade }}</span>
              <t-tag v-if="hasSkippedDims" size="small" theme="warning" variant="light">{{ t('knowledgeEditor.graphQuality.partialScoreTag') }}</t-tag>
              <t-tag v-if="report.score.blocking" size="small" theme="danger" variant="light">{{ t('knowledgeEditor.graphQuality.hasBlockers') }}</t-tag>
              <t-tag v-if="report.score.skipped?.includes('source')" size="small" variant="light">{{ t('knowledgeEditor.graphQuality.sourceSkipped') }}</t-tag>
              <t-tag v-if="modelSourceLabel" size="small" variant="light">{{ modelSourceLabel }}</t-tag>
            </p>
          </div>
        </div>
        <p v-if="report.modelDerived" class="graph-quality__skipped-note">
          <t-icon name="error-circle" size="14px" />
          {{ t('knowledgeEditor.graphQuality.dimsSkippedDerivedNote') }}
        </p>
        <p v-if="hasSkippedDims" class="graph-quality__skipped-note">
          <t-icon name="error-circle" size="14px" />
          {{ t('knowledgeEditor.graphQuality.dimsSkippedNote', { n: skippedDims.length, total: report.score.dimensions?.length ?? 0, names: skippedDimNames }) }}
        </p>
        <div v-if="report.score.dimensions?.length" class="graph-quality__dims">
          <div v-for="dim in report.score.dimensions" :key="dim.key" class="graph-quality__dim">
            <p class="graph-quality__dim-head">
              <span>{{ dimLabel(dim) }} <em class="graph-quality__dim-weight">({{ dim.weight ?? 0 }}%)</em></span>
              <span class="graph-quality__dim-score" :class="dimClass(dim)">{{ dim.skipped ? t('knowledgeEditor.graphQuality.dimSkipped') : dim.score }}</span>
            </p>
            <div class="graph-quality__dim-bar"><div class="graph-quality__dim-fill" :class="dimClass(dim)" :style="{ width: dimWidth(dim) }" /></div>
            <p v-if="(dim.issues ?? 0) > 0" class="graph-quality__dim-issues">{{ t('knowledgeEditor.graphQuality.dimIssues', { n: dim.issues ?? 0 }) }}</p>
          </div>
        </div>
        <div v-if="report.score.metrics" class="graph-quality__metrics">
          <div v-for="m in metricEntries" :key="m.key" class="graph-quality__metric">
            <span class="graph-quality__metric-value">{{ m.value }}</span>
            <span class="graph-quality__metric-label">{{ m.label }}</span>
          </div>
        </div>
        <div class="graph-quality__layers">
          <t-tag v-for="(layer, name) in report.layers" :key="name" size="small"
            :theme="layer.reason ? 'default' : (layer.findingCount ?? 0) > 0 ? 'warning' : 'success'" variant="light">
            {{ layerName(String(name)) }}: {{ layer.findingCount ?? 0 }}
            <span v-if="layer.reason" class="graph-quality__layer-reason">· {{ layerReason(layer.reason) }}</span>
          </t-tag>
        </div>
        <div v-if="report.score.advice?.length" class="graph-quality__advice">
          <p class="graph-quality__advice-title">{{ t('knowledgeEditor.graphQuality.adviceTitle') }}</p>
          <div v-for="(item, i) in report.score.advice" :key="'adv-' + i" class="graph-quality__advice-row"
            :class="{ 'is-clickable': item.action === 'enhance' }" @click="item.action === 'enhance' && startEnhance()">
            <t-tag size="small" :theme="adviceTheme(item.kind)" variant="light">{{ adviceKindLabel(item.kind) }}</t-tag>
            <span class="graph-quality__advice-label">{{ item.label }}</span>
            <span v-if="(item.count ?? 0) > 1" class="graph-quality__advice-count">×{{ item.count }}</span>
          </div>
        </div>
      </div>
    </template>

    <!-- 门禁结论（发布检查视图） -->
    <template v-if="activeView === 'gate'">
      <div v-if="gate" class="graph-quality__gate-card" :class="{ 'is-blocked': !gate.passed }">
        <div class="graph-quality__gate-head">
          <t-icon :name="gate.passed ? 'check-circle' : 'error-circle'" size="18px" />
          <span class="graph-quality__gate-title">{{ gate.passed ? t('knowledgeEditor.graphQuality.gatePassed') : t('knowledgeEditor.graphQuality.gateBlocked') }}</span>
        </div>
        <ul v-if="gate.blockers?.length" class="graph-quality__gate-list">
          <li v-for="(b, i) in gate.blockers" :key="'b' + i" class="is-blocker"><t-icon name="error-circle" size="14px" /><span>{{ b.title || b.message || b.ruleId || b.id }}</span></li>
        </ul>
        <ul v-if="gate.warnings?.length" class="graph-quality__gate-list">
          <li v-for="(w, i) in gate.warnings" :key="'w' + i" class="is-warning"><t-icon name="error-circle" size="14px" /><span>{{ w.title || w.message || w.ruleId || w.id }}</span></li>
        </ul>
      </div>
      <p class="graph-quality__next">{{ t('knowledgeEditor.graphQuality.gateExplain') }}</p>
    </template>

    <!-- 发现问题之后的路径 -->
    <p v-if="activeView === 'audit'" class="graph-quality__next">{{ t('knowledgeEditor.graphQuality.nextSteps') }}</p>

    <!-- 更多设置与诊断：默认折叠，展开后仍是两个二级折叠，不出现半截堆料区 -->
    <div v-if="showAdvanced" class="graph-quality__advanced">
      <p class="graph-quality__advanced-tip">{{ t('knowledgeEditor.graphQuality.advancedTip') }}</p>
      <div class="graph-quality__fold">
        <button type="button" class="graph-quality__fold-head" @click="fold.tools = !fold.tools">
          <t-icon :name="fold.tools ? 'chevron-up' : 'chevron-down'" size="14px" />
          {{ t('knowledgeEditor.graphQuality.foldTools') }}
        </button>
        <div v-if="fold.tools" class="graph-quality__fold-body">
      <!-- AI 增强提议 -->
      <div class="graph-quality__enhance">
        <div class="graph-quality__enhance-bar">
          <t-button theme="primary" size="small" :loading="enhanceStarting || enhancePolling" :disabled="!canEdit || !kbId || !report" @click="startEnhance">
            <template #icon><t-icon name="robot" /></template>{{ t('knowledgeEditor.graphQuality.enhanceStart') }}
          </t-button>
          <span v-if="enhanceStatus" class="graph-quality__hint">{{ enhanceStatus }}</span>
        </div>
        <template v-if="proposals.length">
          <p class="graph-quality__section-title">
            {{ t('knowledgeEditor.graphQuality.proposalsTitle') }} <t-tag size="small" variant="light">{{ proposals.length }}</t-tag>
            <span class="graph-quality__proposal-stats">{{ t('knowledgeEditor.graphQuality.proposalStats', { accepted: decidedAccepted, total: proposals.length }) }}</span>
          </p>
          <div class="graph-quality__proposal-list">
            <div v-for="(p, i) in proposals" :key="p.proposalId || i" class="graph-quality__proposal">
              <div class="graph-quality__proposal-head">
                <t-tag size="small" :theme="proposalTheme(p)" variant="light">{{ proposalActionLabel(p) }}</t-tag>
                <span class="graph-quality__proposal-target">{{ proposalTarget(p) }}</span>
                <span class="graph-quality__proposal-field">{{ p.field || '-' }}</span>
              </div>
              <div class="graph-quality__proposal-diff">
                <div class="graph-quality__proposal-diff-col is-old">
                  <span class="graph-quality__proposal-diff-tag">{{ t('knowledgeEditor.graphQuality.proposalCurrent') }}</span>
                  <span class="graph-quality__proposal-diff-text">{{ formatProposalValue(p.current) }}</span>
                </div>
                <div class="graph-quality__proposal-diff-col is-new">
                  <span class="graph-quality__proposal-diff-tag">{{ t('knowledgeEditor.graphQuality.proposalProposed') }}</span>
                  <span class="graph-quality__proposal-diff-text">{{ formatProposalValue(p.proposed) }}</span>
                </div>
              </div>
              <p v-if="p.note" class="graph-quality__proposal-reason">{{ p.note }}</p>
              <div v-if="proposalDecision(p) === null" class="graph-quality__proposal-actions">
                <t-button size="small" theme="primary" variant="outline" @click="decide(p, 'accept')">{{ t('knowledgeEditor.graphQuality.proposalAccept') }}</t-button>
                <t-button size="small" theme="danger" variant="outline" @click="decide(p, 'reject')">{{ t('knowledgeEditor.graphQuality.proposalReject') }}</t-button>
                <t-button size="small" variant="outline" @click="decide(p, 'skip')">{{ t('knowledgeEditor.graphQuality.proposalSkip') }}</t-button>
              </div>
              <p v-else class="graph-quality__proposal-decided">{{ t('knowledgeEditor.graphQuality.proposalDecidedAs', { action: proposalActionLabel(p) }) }}</p>
            </div>
          </div>
          <div class="graph-quality__enhance-actions">
            <t-button theme="primary" size="small" :loading="applying" :disabled="!canEdit || decidedAccepted === 0 || !!applyReport" @click="applyDecisions">
              {{ t('knowledgeEditor.graphQuality.applyDecisions') }}
            </t-button>
          </div>
          <p v-if="applyReport" class="graph-quality__apply-report">{{ t('knowledgeEditor.graphQuality.applyReport', { applied: applyReport.applied, failed: applyReport.failed, skipped: applyReport.skipped }) }}</p>
        </template>
      </div>
      <!-- 整图修复通道 -->
      <div class="graph-quality__passes">
        <div class="graph-quality__passes-bar">
          <t-button theme="default" size="small" :loading="fillGapsLoading" :disabled="!canEdit || !kbId || resolveLoading" @click="runFillGaps">
            <template #icon><t-icon name="edit-1" /></template>{{ t('knowledgeEditor.graphQuality.fillGaps') }}
          </t-button>
          <t-button theme="default" size="small" :loading="resolveLoading" :disabled="!canEdit || !kbId || fillGapsLoading" @click="runResolveEntities">
            <template #icon><t-icon name="view-list" /></template>{{ t('knowledgeEditor.graphQuality.resolveEntities') }}
          </t-button>
          <t-checkbox v-model="passSave">{{ t('knowledgeEditor.graphQuality.passSave') }}</t-checkbox>
          <span class="graph-quality__hint">{{ passSave ? t('knowledgeEditor.graphQuality.passSaveOnHint') : t('knowledgeEditor.graphQuality.passSaveOffHint') }}</span>
        </div>
        <div v-if="fillResult" class="graph-quality__pass-card">
          <p class="graph-quality__section-title">
            {{ t('knowledgeEditor.graphQuality.fillGapsTitle') }}
            <t-tag size="small" theme="success" variant="light">{{ t('knowledgeEditor.graphQuality.fillStats', { gaps: fillResult.stats?.gaps ?? 0, filled: fillResult.stats?.filled ?? 0 }) }}</t-tag>
            <t-tag v-if="(fillResult.rejected?.length ?? 0) > 0" size="small" theme="warning" variant="light">{{ t('knowledgeEditor.graphQuality.fillRejectedCount', { n: fillResult.rejected!.length }) }}</t-tag>
            <t-tag :theme="fillResult.saved?.saved ? 'success' : 'default'" size="small" variant="light">{{ savedLabel(fillResult.saved) }}</t-tag>
          </p>
          <div v-if="fillResult.fills?.length" class="graph-quality__pass-list">
            <div v-for="(f, i) in fillResult.fills" :key="'fg-' + i" class="graph-quality__pass-row">
              <span class="graph-quality__pass-target">{{ f.nodeId || '—' }}</span>
              <span class="graph-quality__pass-field">{{ f.field || f.key || '—' }}</span>
              <div class="graph-quality__pass-values">
                <span class="graph-quality__proposal-old">{{ formatProposalValue(f.oldValue ?? f.value) }}</span>
                <t-icon name="arrow-right" size="14px" class="graph-quality__endpoint-arrow" />
                <span class="graph-quality__proposal-new">{{ formatProposalValue(f.newValue) }}</span>
              </div>
              <p v-if="f.evidence" class="graph-quality__pass-evidence">{{ f.evidence }}</p>
            </div>
          </div>
          <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.fillNothing') }}</p>
          <ul v-if="fillResult.warnings?.length" class="graph-quality__gate-list">
            <li v-for="(w, i) in fillResult.warnings" :key="'fw-' + i" class="is-warning"><t-icon name="error-circle" size="14px" /><span>{{ w }}</span></li>
          </ul>
        </div>
        <div v-if="resolveResult" class="graph-quality__pass-card">
          <p class="graph-quality__section-title">
            {{ t('knowledgeEditor.graphQuality.resolveTitle') }}
            <t-tag size="small" theme="success" variant="light">{{ t('knowledgeEditor.graphQuality.resolveStats', { groups: resolveResult.stats?.groups ?? 0, mergedNodes: resolveResult.stats?.mergedNodes ?? 0, movedEdges: resolveResult.stats?.movedEdges ?? 0, droppedEdges: resolveResult.stats?.droppedEdges ?? 0 }) }}</t-tag>
            <t-tag :theme="resolveResult.saved?.saved ? 'success' : 'default'" size="small" variant="light">{{ savedLabel(resolveResult.saved) }}</t-tag>
          </p>
          <div v-if="resolveResult.merges?.length" class="graph-quality__pass-list">
            <div v-for="(m, i) in resolveResult.merges" :key="'mg-' + i" class="graph-quality__pass-row">
              <div class="graph-quality__pass-values">
                <span class="graph-quality__proposal-old">{{ m.droppedName || m.droppedId }}</span>
                <t-icon name="arrow-right" size="14px" class="graph-quality__endpoint-arrow" />
                <span class="graph-quality__proposal-new">{{ m.keptName || m.keptId }}</span>
              </div>
              <t-tag size="small" variant="light">{{ m.type }}</t-tag>
              <t-button size="small" variant="text" theme="primary" @click="emit('locate', m.keptId)">{{ t('knowledgeEditor.graphQuality.locate') }}</t-button>
            </div>
          </div>
          <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.resolveNothing') }}</p>
          <ul v-if="resolveResult.warnings?.length" class="graph-quality__gate-list">
            <li v-for="(w, i) in resolveResult.warnings" :key="'rw-' + i" class="is-warning"><t-icon name="error-circle" size="14px" /><span>{{ w }}</span></li>
          </ul>
        </div>
      </div>
        </div>
      </div>
      <div class="graph-quality__fold">
        <button type="button" class="graph-quality__fold-head" @click="fold.diag = !fold.diag">
          <t-icon :name="fold.diag ? 'chevron-up' : 'chevron-down'" size="14px" />
          {{ t('knowledgeEditor.graphQuality.foldDiag') }}
        </button>
        <div v-if="fold.diag" class="graph-quality__fold-body">
          <div v-if="deepAuditSummaryText" class="graph-quality__hint">{{ deepAuditSummaryText }}</div>
      <!-- 大模型语义检查执行状态：区分「查过且干净」与「根本没跑」 -->
      <div v-if="semanticBlock" class="graph-quality__semantic">
        <p class="graph-quality__section-title">
          <t-icon name="robot" size="14px" class="graph-quality__semantic-icon" />
          {{ t('knowledgeEditor.graphQuality.semanticTitle') }}
          <t-tag size="small" :theme="semanticBlock.llmAvailable ? 'success' : 'warning'" variant="light">
            {{ semanticBlock.llmAvailable ? t('knowledgeEditor.graphQuality.semanticModelOn') : t('knowledgeEditor.graphQuality.semanticModelOff') }}
          </t-tag>
          <t-tag v-if="semanticBlock.promptVersion" size="small" variant="light">
            {{ t('knowledgeEditor.graphQuality.semanticPrompt') }} {{ semanticBlock.promptVersion }}
          </t-tag>
          <span class="graph-quality__section-aside">{{ t('knowledgeEditor.graphQuality.semanticHitTotal', { n: semanticHitTotal }) }}</span>
        </p>
        <div v-if="semanticBlock.rules?.length" class="graph-quality__semantic-rules">
          <div v-for="(r, i) in semanticBlock.rules" :key="'sr-' + i"
            class="graph-quality__semantic-rule" :class="{ 'is-failed': r.status === 'failed' }">
            <span class="graph-quality__semantic-name">{{ semanticRuleTitle(r) }}</span>
            <span v-if="r.error" class="graph-quality__semantic-error">{{ r.error }}</span>
            <t-tag size="small" :theme="semanticStatusTheme(r.status)" variant="light">{{ semanticStatusLabel(r.status) }}</t-tag>
            <span class="graph-quality__semantic-count">{{ r.count ?? 0 }}</span>
          </div>
        </div>
        <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.semanticNoRules') }}</p>
      </div>
      <p v-else class="graph-quality__empty">{{ t('knowledgeEditor.graphQuality.semanticNoRules') }}</p>
        </div>
      </div>
    </div>

    <!-- 错误占位 -->
    <div v-if="error" class="graph-quality__error">
      <t-icon name="error-circle" size="16px" />
      <span>{{ error }}</span>
      <t-button size="small" variant="text" @click="runScan">{{ t('knowledgeEditor.graphQuality.retry') }}</t-button>
    </div>
    <!-- 忽略原因弹窗 -->
    <t-dialog v-model:visible="ignoreDialogVisible" :header="t('knowledgeEditor.graphQuality.ignoreDialogTitle')" width="420px"
      :confirm-btn="{ content: t('knowledgeEditor.graphQuality.ignoreConfirm'), loading: ignoreSubmitting }" @confirm="confirmIgnore">
      <p class="graph-quality__ignore-tip">{{ ignoreTarget?.title }}</p>
      <t-textarea v-model="ignoreReason" :placeholder="t('knowledgeEditor.graphQuality.ignoreReasonPlaceholder')" :maxlength="200" :autosize="{ minRows: 2, maxRows: 4 }" />
    </t-dialog>
  </div>
</template>
<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { MessagePlugin, DialogPlugin } from 'tdesign-vue-next';
import { post, get, getAuthHeaders, refreshAccessTokenShared } from '@/utils/request';
import {
  fillGaps,
  resolveEntities,
  fetchGraphDocument,
  saveGraphDraft,
  startEnhanceProposals,
  getEnhanceTask,
  decideReview,
  applyReview,
  type EntityMerge,
  type FillGapEntry,
  type WholeGraphSaveOutcome,
  type ReviewItem,
} from '@/api/graph-builder';

const props = defineProps<{ knowledgeBaseId: string; canEdit?: boolean }>();
// 后端 10/11 个质检 action 要求 Editor；Viewer 不显示可用写按钮（点了才 403 是坏体验）
const canEdit = computed(() => props.canEdit !== false);
const emit = defineEmits<{
  (e: 'locate', nodeId: string): void;
  /** 边定位：上游 finding 同时给 node_ids/edge_ids，明细里可点边直接高亮 */
  (e: 'locateEdge', edgeId: string): void;
  /** 整图修复写回草稿后通知父组件刷新画布与版本列表（与 graph-saved 同义） */
  (e: 'graph-mutated'): void;
}>();
const { t } = useI18n();

interface QualityFinding {
  id: string;
  origin?: string;
  ruleId?: string;
  layer?: string;
  severity?: 'error' | 'warning' | 'info';
  title?: string;
  message?: string;
  suggestion?: string;
  target?: { nodeId?: string; edgeId?: string } | null;
}
/** 一条明细可定位的目标：节点 id 与边 id 可同时存在，UI 分别给「定位」按钮 */
interface LocateTarget { nodeId?: string; edgeId?: string }
interface QualityDimension {
  key?: string;
  name?: string;
  score?: number | null;
  weight?: number;
  issues?: number;
  skipped?: boolean;
}
/** 四维业务口径显示名（与图谱侧栏 DIM_LABELS 同一套，commit 196ddf4 产品口径）：
 *  上游下发的是 recall=召回素材 / semantic=语义描述，界面统一显示
 *  recall=内容完整性 / semantic=语义充分性，两处不再各叫各的。 */
const DIM_LABELS: Record<string, string> = {
  structure: '结构完整性',
  connectivity: '图联通性',
  recall: '内容完整性',
  semantic: '语义充分性',
};
const dimLabel = (dim: QualityDimension) => DIM_LABELS[dim.key ?? ''] ?? dim.name ?? dim.key ?? '';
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
interface SemanticRule { ruleId: string; status: string; count?: number; error?: string }
interface SemanticBlock { llmAvailable?: boolean; promptVersion?: string; rules?: SemanticRule[] }
interface QualityScanReport {
  scanId?: string;
  score?: QualityScore | null;
  layers?: Record<string, { findingCount?: number; reason?: string }>;
  findings?: QualityFinding[];
  semantic?: SemanticBlock | null;
  modelDerived?: boolean;
  modelSource?: string;
  rules?: { id: string; title?: string }[];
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
// 展示用总分/等级：有维度未评估时，用「未评估按 0 分计」的全权重口径取代上游的
// 「剩余维度归一化」口径——上游会把 40% 维度 skipped 的图算成 100/A，那是把
// 缺口藏起来的假满分。宁可分数难看，不可误导"图谱没问题"。
const displayScore = computed<number | string>(() => {
  const dims = report.value?.score?.dimensions || [];
  if (!dims.length) return report.value?.score?.overall ?? '—';
  const totalWeight = dims.reduce((s, d) => s + (d.weight ?? 0), 0);
  if (hasSkippedDims.value && totalWeight > 0) {
    const weighted = dims.reduce((s, d) => s + (d.skipped || d.score == null ? 0 : (d.score ?? 0)) * (d.weight ?? 0), 0);
    return Math.round(weighted / totalWeight);
  }
  return report.value?.score?.overall ?? '—';
});
const displayGrade = computed(() => {
  if (!hasSkippedDims.value) return report.value?.score?.grade || '—';
  const v = displayScore.value;
  if (typeof v !== 'number') return '—';
  if (v >= 90) return 'A';
  if (v >= 75) return 'B';
  if (v >= 60) return 'C';
  return 'D';
});
const gradeClass = computed(() => {
  const g = displayGrade.value;
  if (g === 'A' || g === 'B') return 'is-good';
  if (g === 'C') return 'is-mid';
  return g && g !== '—' ? 'is-bad' : '';
});

// 真进度环：conic-gradient 按 overall 百分比扫过一圈，轨道用次级容器色。
// 环色不写死在这里——由 .graph-quality__ring 上的 is-good/is-mid/is-bad
// 通过 --gq-ring-color 变量提供，深浅色模式自动跟随。旧实现只是一个描边圆圈，
// 满分 100 看起来和 0 分一样是「空圈」，读不出「有多满」。
const scoreRingStyle = computed(() => {
  const v = displayScore.value;
  const pct = typeof v === 'number' ? Math.min(100, Math.max(0, Math.round(v))) : 0;
  return {
    background: `conic-gradient(var(--gq-ring-color) ${pct}%, var(--td-bg-color-secondarycontainer) ${pct}%)`,
  };
});

// 被跳过的评分维度（score=null，不计入加权）。llm:false 时 recall+semantic 两维
// 会 skipped，于是"召回素材几乎全空"的图也能拿到满分 A——大号评分环不提示这一点
// 就是误导。这里统计被跳过的维度名，在评分卡顶部强制显示，把"分数不代表召回
// 质量"如实讲清楚。
const skippedDims = computed(() => {
  const dims = report.value?.score?.dimensions || [];
  return dims.filter(d => d.skipped || d.score == null);
});
const hasSkippedDims = computed(() => skippedDims.value.length > 0);
const skippedDimNames = computed(() =>
  skippedDims.value.map(d => dimLabel(d)).filter(Boolean).join('、'),
);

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
  // edgeNodeRatio 是「边数/节点数」的比值，不是百分比；此前按 pct() 画成 118%
  const ratio = (v?: number) => (typeof v === 'number' ? v.toFixed(2) : '-');
  return [
    { key: 'nodes', value: String(m.nodeCount ?? '-'), label: t('knowledgeEditor.graphQuality.mNodes') },
    { key: 'edges', value: String(m.edgeCount ?? '-'), label: t('knowledgeEditor.graphQuality.mEdges') },
    { key: 'components', value: String(m.components ?? '-'), label: t('knowledgeEditor.graphQuality.mComponents') },
    { key: 'largest', value: pct(m.largestRatio), label: t('knowledgeEditor.graphQuality.mLargest') },
    { key: 'edgeNode', value: ratio(m.edgeNodeRatio), label: t('knowledgeEditor.graphQuality.mEdgeNode') },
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

/** 上游 layers[].reason 说明本层为何没跑规则，不能只显示 0 findings */
const layerReason = (raw?: string): string => {
  if (!raw) return '';
  const map: Record<string, string> = {
    NO_SOURCE_MODEL: t('knowledgeEditor.graphQuality.reasonNoSourceModel'),
    NO_DOCUMENT: t('knowledgeEditor.graphQuality.reasonNoDocument'),
    NO_MODEL: t('knowledgeEditor.graphQuality.reasonNoModel'),
  };
  return map[raw] || raw;
};

/* ---------- quality-scan 的 semantic 块：模型是否真的跑过，必须可见 ---------- */
const semanticBlock = computed(() => report.value?.semantic || null);
const semanticHitTotal = computed(() =>
  (semanticBlock.value?.rules || []).reduce((n, r) => n + (r.count ?? 0), 0));
const semanticRuleTitle = (r: SemanticRule) =>
  report.value?.rules?.find(x => x.id === r.ruleId)?.title || r.ruleId;
const semanticStatusLabel = (raw: string): string => {
  const map: Record<string, string> = {
    'ran': t('knowledgeEditor.graphQuality.semanticStRan'),
    'cached': t('knowledgeEditor.graphQuality.semanticStCached'),
    'empty': t('knowledgeEditor.graphQuality.semanticStEmpty'),
    'failed': t('knowledgeEditor.graphQuality.semanticStFailed'),
    'skipped': t('knowledgeEditor.graphQuality.semanticStSkipped'),
  };
  // 状态 → i18n : key; 未知状态逐字回显，不静默吞掉
  return map[raw] || raw;
};
const semanticStatusTheme = (status: string): 'danger' | 'warning' | 'success' | 'default' => {
  if (status === 'failed') return 'danger';
  if (status === 'skipped') return 'warning';
  if (status === 'cached' || status === 'empty') return 'default';
  return 'success';
};
const modelSourceLabel = computed(() => {
  const src = String(report.value?.modelSource || '');
  if (!src) return '';
  return t(`knowledgeEditor.graphQuality.modelSource${src.charAt(0).toUpperCase()}${src.slice(1)}`);
});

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

/** ===== 导入源表（评分素材持久化）===== */
/** 对话框可见性 */
const importSourceVisible = ref(false);
/** 粘贴的 JSON 文本 */
const importSourceText = ref('');
/** 应用中（保存草稿 + 自动重跑评分） */
const importSourceApplying = ref(false);
/** 解析结果：合法时为对象，否则 null */
const importSourceModel = computed<Record<string, unknown> | null>(() => {
  const raw = importSourceText.value.trim();
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return null;
    return parsed as Record<string, unknown>;
  } catch {
    return null;
  }
});
/** rows 数组且非空才算可用素材（上游 SourceModel.normalize 要求 rows） */
const importSourceValid = computed(() => {
  const m = importSourceModel.value;
  if (!m) return false;
  return Array.isArray(m.rows) && (m.rows as unknown[]).length > 0;
});
const importSourceError = computed(() => {
  const raw = importSourceText.value.trim();
  if (!raw) return '';
  if (!importSourceModel.value) return t('knowledgeEditor.graphQuality.importSourceBadJson');
  if (!importSourceValid.value) return t('knowledgeEditor.graphQuality.importSourceNoRows');
  return '';
});
const openImportSource = () => {
  importSourceText.value = '';
  importSourceVisible.value = true;
};
/**
 * 应用导入：拉当前草稿图 + sourceModel 一起 save-draft（Go 层透传给上游
 * /save，上游存为 .source.json），成功后自动重跑评分让两维立刻计分。
 * 图数据原样回写——只添素材，不动图本身。
 */
const applyImportSource = async () => {
  if (!kbId.value || !importSourceModel.value || importSourceApplying.value) return;
  importSourceApplying.value = true;
  try {
    const doc = await fetchGraphDocument(kbId.value);
    if (!doc.nodes?.length && !doc.edges?.length) {
      throw new Error(t('knowledgeEditor.graphQuality.importSourceNoGraph'));
    }
    await saveGraphDraft(kbId.value, {
      nodes: doc.nodes as unknown as Array<Record<string, unknown>>,
      edges: doc.edges as unknown as Array<Record<string, unknown>>,
    }, { sourceModel: importSourceModel.value });
    importSourceVisible.value = false;
    MessagePlugin.success(t('knowledgeEditor.graphQuality.importSourceDone'));
    // 素材变了，评分立即刷新——用户点导入就是为了让两维计分
    runScan();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.importSourceFailed'));
  } finally {
    importSourceApplying.value = false;
  }
};

/**
 * 进入质检页静默回显上次评分——消除「每次进来都空白」。
 *
 * 后端 scan 走 digest 缓存（QualityScanCache）+ LLM 磁盘缓存（quality/llm-cache/），
 * 图谱未变时重扫不会真调模型，等价于读回 quality/scans/latest.json。
 * 与 runScan 的区别：不弹成功提示、不覆盖 lastScanAt 的「手动运行」语义。
 * 历史持久化（graph_quality_scans）尚未上线，首屏以 latest.json 为准。
 */
const loadLatestScan = async () => {
  if (!kbId.value || report.value || scanning.value) return;
  scanning.value = true;
  try {
    const res = await post<{ success?: boolean; data?: QualityScanReport }>(
      `/api/v1/graph-builder/kbs/${kbId.value}/quality-scan`,
      {},
      { timeout: 120000 },
    );
    if (res?.data) report.value = res.data;
  } catch {
    // 首屏回显失败保持安静：用户仍可手动点「运行评分」，不弹错误打断
  } finally {
    scanning.value = false;
  }
};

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
      lastScanAt.value = nowLabel();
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
      lastGateAt.value = nowLabel();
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

/* ---------- AI 深度审核（SSE 逐批接收） ----------
   上游是「确定性审计 + 大模型语义审查」双引擎：findings 帧按批次给
   deterministic / semantic 两组，merged 帧是**累计视图**（不是新增批次），
   warning 帧是语义层降级信号，done.summary 给本轮统计。
   早期版本对每帧都累加 findings，导致 merged 帧把结果翻倍；这里按 type 分派。 */
type AuditSource = 'deterministic' | 'semantic';
interface DeepAuditIssue {
  severity?: string;
  category?: string;
  target?: string;
  message?: string;
  suggestion?: string;
  nodeId?: string;
  /** 后端 schema 同时下发 edge_ids，历史版本前端丢弃了，这里补齐 */
  edgeIds?: string[];
  source: AuditSource;
}
interface AuditSummary {
  nodes?: number; edges?: number; deterministic?: number;
  semantic?: number; batches?: number; coverage?: string;
  [key: string]: unknown;
}
const deepAuditing = ref(false);
const deepAuditStarted = ref(false);
const deepAuditFailed = ref(false);
const deepAuditIssues = ref<DeepAuditIssue[]>([]);
const deepAuditStep = ref('');
const deepAuditBatches = ref(0);
const deepAuditWarnings = ref<string[]>([]);
const deepAuditSummary = ref<AuditSummary | null>(null);
const auditSourceFilter = ref<'all' | AuditSource>('all');
let deepAuditAbort: AbortController | null = null;

const deepAuditSummaryText = computed(() => {
  const m = deepAuditSummary.value;
  if (!m) return '';
  return t('knowledgeEditor.graphQuality.deepAuditSummary', {
    nodes: m.nodes ?? '-', edges: m.edges ?? '-',
    det: m.deterministic ?? '-', sem: m.semantic ?? '-',
    batches: m.batches ?? '-', coverage: m.coverage ?? '-',
  });
});

/** 上游 finding 形状（c-ro-audit-stream 冻结）：severity/category/node_ids/edge_ids/issue/suggestion */
const mapAuditFinding = (f: Record<string, unknown>, source: AuditSource): DeepAuditIssue => ({
  severity: String(f.severity || 'info'),
  category: String(f.category || f.ruleId || ''),
  // 多节点问题：node_ids 数组取前三个作为目标摘要
  target: Array.isArray(f.node_ids)
    ? (f.node_ids as string[]).slice(0, 3).join(' / ') + (f.node_ids.length > 3 ? ' …' : '')
    : String(f.target || ''),
  message: String(f.issue || f.message || f.title || ''),
  suggestion: String(f.suggestion || ''),
  nodeId: Array.isArray(f.node_ids) ? String(f.node_ids[0] || '') : String(f.nodeId || ''),
  edgeIds: Array.isArray(f.edge_ids) ? (f.edge_ids as unknown[]).map(String).filter(Boolean) : [],
  source,
});
const asFindingArray = (v: unknown): Record<string, unknown>[] =>
  Array.isArray(v) ? v.filter(x => x && typeof x === 'object') as Record<string, unknown>[] : [];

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
onMounted(() => {
  loadDomains();
  loadLatestScan();
  restoreAuditHistory();
});
/** 域子图：域节点 + 从域沿 has_child 可达的全部后代 + 相关边 */
const buildScopeDocument = (): Record<string, unknown> | null => {
  const g = domainGraph.value;
  const scope = auditScope.value;
  if (!scope || !g) return null; // 全图: 不带 document, 上游用草稿；域图缺失返回 null 由调用方拦截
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
    nodes: nodes.map(n => {
      // Java 侧 GraphNode/GraphAudit 读 properties（title/name/description），
      // 画布是 {name, description, props}；把当前画布字段回写进 properties，
      // 否则画布编辑后的名称/描述对审核不可见。
      const properties: Record<string, unknown> = { ...(n.props || {}) };
      if (n.name) {
        properties.title = n.name;
        properties.name = n.name;
      }
      if (n.description) properties.description = n.description;
      return { id: n.id, type: n.type, properties };
    }),
    edges: edges.map(e => ({ id: e.id, type: e.type, source: e.source, target: e.target, properties: e.props || {} })),
  };
};

/**
 * SSE 不能走 axios 拦截器，但必须与 request.ts 的请求拦截器同一口径：
 * Authorization / X-Tenant-ID / Accept-Language。之前用裸 fetch 全漏，线上必 401。
 * 401 时复用统一刷新通道重试一次，避免 token 过期后静默失败。
 */
const sseHeaders = (): Record<string, string> => getAuthHeaders({
  'Content-Type': 'application/json',
  Accept: 'text/event-stream',
});

const openAuditStream = async (body: Record<string, unknown>, signal: AbortSignal): Promise<Response> => {
  const url = `/api/v1/graph-builder/kbs/${kbId.value}/audit-stream`;
  let res = await fetch(url, {
    method: 'POST', headers: sseHeaders(), body: JSON.stringify(body), signal,
  });
  if (res.status === 401) {
    try {
      await refreshAccessTokenShared({
        messages: {
          pleaseRelogin: t('error.pleaseRelogin'),
          tokenRefreshFailed: t('error.tokenRefreshFailed'),
        },
      });
      res = await fetch(url, {
        method: 'POST', headers: sseHeaders(), body: JSON.stringify(body), signal,
      });
    } catch {
      // 刷新失败会由统一通道重定向登录，这里保留原始 401 交给调用方报错
    }
  }
  return res;
};

/** 按帧类型消费 SSE；返回是否失败（error 帧、缺 done 帧或流异常） */
const consumeAuditStream = async (res: Response): Promise<boolean> => {
  if (!res.body) return true;
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let failed = false;
  let sawDone = false;
  const handleFrame = (frame: string) => {
    const dataLine = frame.split('\n').find(l => l.startsWith('data: '));
    if (!dataLine) return;
    let evt: Record<string, unknown>;
    try { evt = JSON.parse(dataLine.slice(6)); } catch { return; /* 非 JSON 帧忽略 */ }
    if (typeof evt.batch === 'number') deepAuditBatches.value = Math.max(deepAuditBatches.value, evt.batch);
    switch (evt.type) {
      case 'progress':
        deepAuditStep.value = String(evt.step || evt.message || '');
        break;
      case 'findings': {
        // 逐批追加；deterministic / semantic 分开标记来源，UI 才能分层展示
        const batch = [
          ...asFindingArray(evt.deterministic).map(f => mapAuditFinding(f, 'deterministic')),
          ...asFindingArray(evt.semantic).map(f => mapAuditFinding(f, 'semantic')),
        ];
        deepAuditIssues.value = [...deepAuditIssues.value, ...batch];
        break;
      }
      case 'merged':
        // 累计视图：替换而非追加（与 findings 帧内容重合，追加会翻倍）
        deepAuditIssues.value = [
          ...asFindingArray(evt.deterministic).map(f => mapAuditFinding(f, 'deterministic')),
          ...asFindingArray(evt.semantic).map(f => mapAuditFinding(f, 'semantic')),
        ];
        break;
      case 'warning':
        deepAuditWarnings.value = [...deepAuditWarnings.value, String(evt.message || '')];
        break;
      case 'done':
        sawDone = true;
        deepAuditSummary.value = (evt.summary && typeof evt.summary === 'object')
          ? evt.summary as AuditSummary : null;
        break;
      case 'error': {
        failed = true;
        const err = evt.error && typeof evt.error === 'object'
          ? (evt.error as { message?: string }).message
          : (evt.error || evt.message);
        MessagePlugin.error(String(err || t('knowledgeEditor.graphQuality.deepAuditFailed')));
        break;
      }
      default:
        // 兼容上游未来新增帧：带 findings 数组时按确定性帧处理，其余忽略
        if (Array.isArray(evt.findings)) {
          deepAuditIssues.value = [
            ...deepAuditIssues.value,
            ...asFindingArray(evt.findings).map(f => mapAuditFinding(f, 'deterministic')),
          ];
        }
    }
  };
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const frames = buffer.split('\n\n');
    buffer = frames.pop() || '';
    for (const frame of frames) handleFrame(frame);
  }
  // 流收尾：补 flush 解码器与最后一帧（此前直接丢弃，done 帧常落在尾帧）
  buffer += decoder.decode();
  if (buffer.trim()) handleFrame(buffer);
  // 未收到 done 帧即视为流不完整，不能算审核通过
  if (!sawDone) failed = true;
  return failed;
};

const startDeepAudit = async () => {
  if (!kbId.value || deepAuditing.value || !canEdit.value) return;
  // 选了域范围但域图尚未加载（首次加载失败/上一条流未返回）：先重拉，
  // 拉不到就明确报错中止，绝不静默退回整图审核。
  if (auditScope.value && !domainGraph.value) await loadDomains();
  if (deepAuditing.value) return;
  const scopeDoc = auditScope.value ? buildScopeDocument() : null;
  if (auditScope.value && !scopeDoc) {
    MessagePlugin.warning(t('knowledgeEditor.graphQuality.scopeGraphUnavailable'));
    return;
  }
  const body = scopeDoc ? { document: scopeDoc } : {};
  deepAuditAbort?.abort();
  const controller = new AbortController();
  deepAuditAbort = controller;
  deepAuditing.value = true;
  deepAuditStarted.value = true;
  deepAuditFailed.value = false;
  deepAuditIssues.value = [];
  deepAuditStep.value = '';
  deepAuditBatches.value = 0;
  deepAuditWarnings.value = [];
  deepAuditSummary.value = null;
  let aborted = false;
  try {
    const res = await openAuditStream(body, controller.signal);
    if (!res.ok || !res.body) {
      // 非 2xx 时 Go 返回 JSON 错误体；读出真实原因，别只给一个 HTTP 状态码
      let detail = '';
      try {
        const j = await res.json();
        detail = j?.message || j?.error?.message || j?.error || '';
      } catch { /* 非 JSON 错误体忽略 */ }
      throw new Error(
        `${t('knowledgeEditor.graphQuality.deepAuditFailed')} (HTTP ${res.status})`
        + (detail ? `: ${String(detail)}` : ''),
      );
    }
    const frameFailed = await consumeAuditStream(res);
    deepAuditFailed.value = frameFailed;
    // error 帧与「审核通过」不能并存；warning 帧也不能被当成干净通过
    if (!frameFailed && deepAuditIssues.value.length === 0 && deepAuditWarnings.value.length === 0) {
      MessagePlugin.success(t('knowledgeEditor.graphQuality.deepAuditClean'));
    }
  } catch (e) {
    if ((e as { name?: string })?.name !== 'AbortError') {
      deepAuditFailed.value = true;
      MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.deepAuditFailed'));
    } else {
      // 主动中止（切走/卸载）不是一次审计，不写历史、不更新 lastAuditAt
      aborted = true;
    }
  } finally {
    deepAuditing.value = false;
    deepAuditStep.value = '';
    deepAuditAbort = null;
    if (!deepAuditFailed.value && !aborted) {
      lastAuditAt.value = nowLabel();
      saveAuditHistory();
    }
  }
};

/* ---------- 整图修复通道（任务181：fill-gaps / resolve-entities） ----------
   两者都是**整图重写**：上游返回一份改写后的 document，默认只读不写回。
   勾选「写回草稿」才带 save:true，由 Go 层 POST 上游 /api/org-graph/save 落草稿，
   前端不做任何形状反向映射（上游形状 {id,type,properties} 与画布 {id,name,props}
   不同，映射统一在 Go 层——这是本项目的架构约定）。

   写回后 emit('graph-mutated')：与画布保存/版本回滚同义，父组件据此刷新
   仍挂载的一侧，另一侧切回时由 onMounted 自动重拉。 */
/* ---------- 主列表与状态条：把两套检查结果合并成人话，避免术语铺满首屏 ---------- */
const showAdvanced = ref(false);

interface IssueRow {
  key: string;
  title: string;
  detail: string;
  source: 'deterministic' | 'semantic';
  sourceLabel: string;
  severity: string;
  severityLabel: string;
  nodeId?: string;
  edgeId?: string;
  finding?: QualityFinding;
}
const severityLabel = (s?: string) => ({
  error: t('knowledgeEditor.graphQuality.sevError'),
  warning: t('knowledgeEditor.graphQuality.sevWarning'),
}[s || ''] || t('knowledgeEditor.graphQuality.sevInfo'));

/* ---------- 内容审核打分 + 历史回显（用户拍板口径）----------
 * 规则评分（score 视图）有服务端 latest.json，内容审核（audit 视图）此前只有内存 ref，
 * 刷新即归零且没有分数概念。这里按用户拍板的口径补上：100 分起，按严重度扣分，下限 0。
 * 扣分权重 error/warning/info 见 AUDIT_SCORE_DEDUCT，口径逐字展示给用户（auditScoreFormula）。
 * 历史存 localStorage 按 kbId 隔离——服务端落盘需重建 app(2.02G)+gb(436MB)，
 * 当前磁盘 2.0G 不支持；本地历史的限制（不跨设备/清缓存会丢）在文案里如实标注。 */
const AUDIT_SCORE_BASE = 100;
const AUDIT_SCORE_DEDUCT: Record<string, number> = { error: 20, warning: 8, info: 2 };
const auditScoreFormula = computed(() => t('knowledgeEditor.graphQuality.auditScoreFormula', {
  base: AUDIT_SCORE_BASE,
  error: AUDIT_SCORE_DEDUCT.error,
  warning: AUDIT_SCORE_DEDUCT.warning,
  info: AUDIT_SCORE_DEDUCT.info,
}));
const auditScore = computed(() => {
  let score = AUDIT_SCORE_BASE;
  for (const issue of deepAuditIssues.value) {
    score -= AUDIT_SCORE_DEDUCT[issue.severity || 'info'] ?? AUDIT_SCORE_DEDUCT.info;
  }
  return Math.max(0, score);
});
const auditScoreGrade = computed(() => {
  const s = auditScore.value;
  return s >= 90 ? 'A' : s >= 75 ? 'B' : s >= 60 ? 'C' : s >= 40 ? 'D' : 'E';
});

interface AuditHistoryItem {
  at: string;
  score: number;
  grade: string;
  issues: DeepAuditIssue[];
  summary: AuditSummary | null;
  warnings: string[];
  failed: boolean;
  scope: string;
}
const AUDIT_HISTORY_KEY = 'weknora_graph_audit_history_v1';
const auditHistory = ref<AuditHistoryItem[]>([]);
const readAuditHistory = (): Record<string, AuditHistoryItem[]> => {
  try {
    const raw = localStorage.getItem(AUDIT_HISTORY_KEY);
    const parsed = raw ? JSON.parse(raw) : {};
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return {};
  }
};
const saveAuditHistory = () => {
  if (!kbId.value || deepAuditFailed.value) return;
  const all = readAuditHistory();
  const list = Array.isArray(all[kbId.value]) ? all[kbId.value] : [];
  const item: AuditHistoryItem = {
    at: Date.now().toString(),
    score: auditScore.value,
    grade: auditScoreGrade.value,
    issues: deepAuditIssues.value.map(i => ({ ...i })),
    summary: deepAuditSummary.value ? { ...deepAuditSummary.value } : null,
    warnings: [...deepAuditWarnings.value],
    failed: false,
    scope: auditScope.value,
  };
  // 去重：同一毫秒的重复保存（如 SSE 重放）只留一条
  const next = [item, ...list.filter(h => h.at !== item.at)].slice(0, 20);
  all[kbId.value] = next;
  try {
    localStorage.setItem(AUDIT_HISTORY_KEY, JSON.stringify(all));
    auditHistory.value = next;
  } catch {
    // 存储超限（配额满/隐私模式）不阻断审核本身，仅不写历史
  }
};
const restoreAuditHistory = (picked?: AuditHistoryItem) => {
  if (!kbId.value) return;
  const list = readAuditHistory()[kbId.value] || [];
  auditHistory.value = Array.isArray(list) ? list : [];
  const target = picked || auditHistory.value[0];
  if (!target) return;
  deepAuditIssues.value = (target.issues || []).map(i => ({ ...i }));
  deepAuditSummary.value = target.summary ? { ...target.summary } : null;
  deepAuditWarnings.value = [...(target.warnings || [])];
  deepAuditFailed.value = !!target.failed;
  deepAuditStarted.value = true;
  lastAuditAt.value = new Date(Number(target.at)).toLocaleString();
  auditScope.value = target.scope || '';
};

/* ===== 一键修复：提议 → 逐条决策 → 落地草稿 =====
 * 后端已有完整链路（app 网关透传），这里只做 UI 编排。
 * 安全约束：生成提议/决策都不写图谱；只有 applyReview 是写操作，且必须二次确认。 */
type RepairDecisions = Record<string, { action: 'accept' | 'reject' | 'edit' | 'skip'; value?: unknown }>;
const repairOpen = ref(false);          // 修复面板展开
const repairProposing = ref(false);     // 生成提议中（轮询）
const repairApplying = ref(false);      // 落地中
const repairStep = ref('');             // 进度提示
const repairTaskId = ref('');
const repairReviewId = ref('');
const repairItems = ref<ReviewItem[]>([]);
const repairDecisions = ref<RepairDecisions>({});
const repairError = ref('');
const repairDone = ref(false);          // 本轮已落地
let repairPollTimer: ReturnType<typeof setTimeout> | null = null;

const resetRepair = () => {
  repairProposing.value = false;
  repairApplying.value = false;
  repairStep.value = '';
  repairTaskId.value = '';
  repairReviewId.value = '';
  repairItems.value = [];
  repairDecisions.value = {};
  repairError.value = '';
  repairDone.value = false;
  if (repairPollTimer) { clearTimeout(repairPollTimer); repairPollTimer = null; }
};
const decisionOf = (id: string): 'accept' | 'reject' | 'edit' | 'skip' =>
  repairDecisions.value[id]?.action || 'accept';
const setDecision = (id: string, action: 'accept' | 'reject' | 'edit' | 'skip') => {
  repairDecisions.value = { ...repairDecisions.value, [id]: { ...(repairDecisions.value[id] || {}), action } };
};
const acceptedCount = computed(() => repairItems.value.filter(i => decisionOf(i.proposalId) === 'accept' || decisionOf(i.proposalId) === 'edit').length);

/** 启动修复提议生成（只读，不改图谱），然后轮询直到完成 */
const startRepair = async () => {
  if (!kbId.value || !canEdit.value || repairProposing.value) return;
  resetRepair();
  repairOpen.value = true;
  repairProposing.value = true;
  repairStep.value = t('knowledgeEditor.graphQuality.repairProposing');
  try {
    const started = await startEnhanceProposals(kbId.value);
    repairTaskId.value = started.taskId;
    const poll = async (attempt: number) => {
      try {
        const task = await getEnhanceTask(kbId.value, repairTaskId.value);
        const progress = task.progress as { message?: string; phase?: string; stage?: string } | null | undefined;
        repairStep.value = progress
          ? t('knowledgeEditor.graphQuality.repairProposingStep', { step: String(progress.stage || progress.message || progress.phase || '') })
          : t('knowledgeEditor.graphQuality.repairProposing');
        const errorText = (err: unknown): string => {
          if (!err) return '';
          if (typeof err === 'string') return err;
          return (err as { message?: string })?.message || JSON.stringify(err);
        };
        const status = String(task.status || '').toLowerCase();
        const result = task.result || null;
        const isDone = status === 'done' || status === 'completed' || status === 'success' || !!result;
        if (isDone) {
          const err = errorText(task.error);
          if (err) throw new Error(err);
          repairReviewId.value = result?.reviewId || '';
          const items: ReviewItem[] = result?.proposals || [];
          repairItems.value = items;
          // 默认全部 accept，用户可逐条改；auto=false 的项默认 skip（需人工填值）
          const dec: RepairDecisions = {};
          items.forEach((i: ReviewItem) => { dec[i.proposalId || ''] = { action: i.auto === false ? 'skip' : 'accept' }; });
          repairDecisions.value = dec;
          repairProposing.value = false;
          return;
        }
        if (status === 'failed' || status === 'error') {
          throw new Error(errorText(task.error) || 'proposal task failed');
        }
        if (attempt >= 60) throw new Error(t('knowledgeEditor.graphQuality.repairTimeout'));
        repairPollTimer = setTimeout(() => { void poll(attempt + 1); }, 2000);
      } catch (e) {
        repairProposing.value = false;
        repairError.value = (e as { message?: string })?.message || String(e);
      }
    };
    await poll(0);
  } catch (e) {
    repairProposing.value = false;
    repairError.value = (e as { message?: string })?.message || String(e);
  }
};

/** 逐条决策先落盘会话（不改图谱），供 apply 读取 */
const commitDecisions = async (): Promise<boolean> => {
  if (!kbId.value || !repairReviewId.value) return false;
  const decisions = repairItems.value.map(i => {
    const d = repairDecisions.value[i.proposalId] || { action: 'accept' as const };
    return { proposalId: i.proposalId, action: d.action, ...(d.value !== undefined ? { value: d.value } : {}) };
  });
  await decideReview(kbId.value, repairReviewId.value, decisions);
  return true;
};

/** 应用落地：唯一写操作，必须二次确认 */
const applyRepair = async () => {
  if (!kbId.value || !repairReviewId.value || !canEdit.value || repairApplying.value) return;
  const doApply = async () => {
    repairApplying.value = true;
    repairError.value = '';
    try {
      await commitDecisions();
      await applyReview(kbId.value!, repairReviewId.value, true);
      repairDone.value = true;
      MessagePlugin.success(t('knowledgeEditor.graphQuality.repairApplied'));
      emit('graph-mutated');
      // 落地后自动重扫，刷新评分/明细（走 digest 缓存，图谱变了会真重算）
      report.value = null;
      void loadLatestScan();
    } catch (e) {
      repairError.value = (e as { message?: string })?.message || String(e);
      MessagePlugin.error(repairError.value);
    } finally {
      repairApplying.value = false;
    }
  };
  const dialog = DialogPlugin.confirm({
    header: t('knowledgeEditor.graphQuality.repairApplyTitle'),
    body: t('knowledgeEditor.graphQuality.repairApplyConfirm', { n: acceptedCount.value }),
    confirmBtn: { content: t('knowledgeEditor.graphQuality.repairApplyOk'), theme: 'warning' },
    cancelBtn: t('common.cancel'),
    theme: 'warning',
    onConfirm: () => { dialog.destroy(); void doApply(); },
    onCancel: () => { dialog.destroy(); },
  });
};
const categoryLabel = (raw: string) => {
  const map: Record<string, string> = {
    near_duplicate_description: t('knowledgeEditor.graphQuality.catSimilar'),
    insufficient_utterances: t('knowledgeEditor.graphQuality.catFewWays'),
    utterance_dimension_gap: t('knowledgeEditor.graphQuality.catMissingWays'),
    duplicate_nodes: t('knowledgeEditor.graphQuality.catDuplicate'),
    missing_description: t('knowledgeEditor.graphQuality.catNoDescription'),
    orphan_node: t('knowledgeEditor.graphQuality.catOrphan'),
    description_low_quality: t('knowledgeEditor.graphQuality.catLowQuality'),
    suspicious_edge: t('knowledgeEditor.graphQuality.catSuspiciousEdge'),
    missing_relation: t('knowledgeEditor.graphQuality.catMissingRelation'),
    type_mismatch: t('knowledgeEditor.graphQuality.catTypeMismatch'),
    boundary_conflict: t('knowledgeEditor.graphQuality.catBoundaryConflict'),
    utterance_pattern_monotone: t('knowledgeEditor.graphQuality.catMonotone'),
    description_utterance_mismatch: t('knowledgeEditor.graphQuality.catDescMismatch'),
    coverage_gap: t('knowledgeEditor.graphQuality.catCoverageGap'),
    delivery_incomplete: t('knowledgeEditor.graphQuality.catDeliveryIncomplete'),
    semantic_overlap: t('knowledgeEditor.graphQuality.catSemanticOverlap'),
  };
  return map[raw] || t('knowledgeEditor.graphQuality.catOther');
};
/** 上游语义审查的类别不封闭：没映射时用中文结论首句当标题，避免一堆同名「其他问题」 */
const issueTitle = (d: DeepAuditIssue): string => {
  const mapped = categoryLabel(d.category || '');
  if (mapped !== t('knowledgeEditor.graphQuality.catOther')) return mapped;
  const first = (d.message || '').split(/[。；;]/)[0].replace(/[（(].*$/, '').trim();
  if (first) return first.length > 24 ? first.slice(0, 24) + '…' : first;
  return t('knowledgeEditor.graphQuality.catOther');
};
const allIssues = computed<IssueRow[]>(() => [
  ...(report.value?.findings || []).map((f, i): IssueRow => {
    // 后端 origin='semantic' 标记 LLM 语义追加项（不参与计分），必须归到 AI 侧
    const isSemantic = f.origin === 'semantic';
    return {
      key: 'scan-' + (f.id || i),
      title: f.title || categoryLabel(f.ruleId || ''),
      detail: [f.message, f.suggestion].filter(Boolean).join('；'),
      source: isSemantic ? 'semantic' : 'deterministic',
      sourceLabel: isSemantic
        ? t('knowledgeEditor.graphQuality.sourceSemanticTag')
        : t('knowledgeEditor.graphQuality.sourceRuleTag'),
      severity: f.severity || 'info',
      severityLabel: severityLabel(f.severity),
      nodeId: f.target?.nodeId,
      edgeId: f.target?.edgeId,
      finding: f,
    };
  }),
  ...deepAuditIssues.value.map((d, i): IssueRow => ({
    key: 'ai-' + i,
    title: issueTitle(d),
    detail: [d.message, d.suggestion].filter(Boolean).join('；'),
    source: d.source,
    sourceLabel: d.source === 'semantic'
      ? t('knowledgeEditor.graphQuality.sourceSemanticTag')
      : t('knowledgeEditor.graphQuality.sourceRuleTag'),
    severity: d.severity || 'info',
    severityLabel: severityLabel(d.severity),
    nodeId: d.nodeId,
    edgeId: d.edgeIds?.[0],
  })),
]);
const displayIssues = computed<IssueRow[]>(() => {
  const base = activeView.value === 'score' ? scoreIssues.value : auditIssues.value;
  // 评分视图的问题全部来自规则扫描，来源筛选只在审核视图生效
  if (activeView.value === 'score') return base;
  return auditSourceFilter.value === 'all'
    ? base
    : base.filter(i => i.source === auditSourceFilter.value);
});
const issueColumns = computed(() => [
  { colKey: 'title', title: t('knowledgeEditor.graphQuality.colProblem'), ellipsis: true },
  { colKey: 'detail', title: t('knowledgeEditor.graphQuality.colDetail'), ellipsis: true },
  { colKey: 'sourceLabel', title: t('knowledgeEditor.graphQuality.colFrom'), width: 110 },
  { colKey: 'severityLabel', title: t('knowledgeEditor.graphQuality.colLevel'), width: 90 },
  { colKey: 'operator', title: t('knowledgeEditor.graphQuality.colAction'), width: 130 },
]);
const statusHeadline = computed(() => {
  if (activeView.value === 'score') {
    if (scanning.value) return t('knowledgeEditor.graphQuality.statusScanRunning');
    if (!report.value) return t('knowledgeEditor.graphQuality.statusScoreIdle');
    return t('knowledgeEditor.graphQuality.statusScoreDone', {
      score: displayScore.value, grade: displayGrade.value,
    });
  }
  if (activeView.value === 'gate') {
    if (gateLoading.value) return t('knowledgeEditor.graphQuality.statusGateRunning');
    if (!gate.value) return t('knowledgeEditor.graphQuality.statusGateIdle');
    return gate.value.passed
      ? t('knowledgeEditor.graphQuality.statusGateOk')
      : t('knowledgeEditor.graphQuality.statusGateBlocked', { n: gate.value.blockers?.length ?? 0 });
  }
  if (deepAuditing.value) return t('knowledgeEditor.graphQuality.statusAiRunning');
  if (deepAuditFailed.value) return t('knowledgeEditor.graphQuality.statusAuditFailed');
  if (!deepAuditStarted.value) return t('knowledgeEditor.graphQuality.statusAuditIdle');
  const n = auditIssues.value.length;
  if (deepAuditWarnings.value.length) {
    return n > 0
      ? t('knowledgeEditor.graphQuality.statusAiDegradedFound', { n })
      : t('knowledgeEditor.graphQuality.statusAiDegraded');
  }
  if (n > 0) return t('knowledgeEditor.graphQuality.statusAiDone', {
    n,
    rule: auditIssues.value.filter(i => i.source === 'deterministic').length,
    ai: auditIssues.value.filter(i => i.source === 'semantic').length,
  });
  return t('knowledgeEditor.graphQuality.statusAiClean');
});
const statusSubline = computed(() => {
  if (activeView.value === 'score') {
    if (!report.value) return t('knowledgeEditor.graphQuality.statusScoreIdleSub');
    if (hasSkippedDims.value) return t('knowledgeEditor.graphQuality.statusNeedAi', { n: skippedDims.value.length, names: skippedDimNames.value });
    return t('knowledgeEditor.graphQuality.scoreScopeNote');
  }
  if (activeView.value === 'gate') {
    return gate.value ? t('knowledgeEditor.graphQuality.gateScopeNote') : t('knowledgeEditor.graphQuality.statusGateIdleSub');
  }
  if (deepAuditFailed.value) return t('knowledgeEditor.graphQuality.statusAuditFailedSub');
  if (deepAuditWarnings.value.length) return t('knowledgeEditor.graphQuality.statusAiDegradedSub');
  return t('knowledgeEditor.graphQuality.auditScopeSub');
});
const statusTone = computed(() => {
  if (activeView.value === 'score') return hasSkippedDims.value ? 'is-warn' : 'is-ok';
  if (activeView.value === 'gate') return gate.value && !gate.value.passed ? 'is-error' : 'is-ok';
  if (deepAuditFailed.value || deepAuditWarnings.value.length) return 'is-error';
  if (auditIssues.value.some(i => i.severity === 'error')) return 'is-error';
  return auditIssues.value.length > 0 ? 'is-warn' : 'is-ok';
});
const statusIcon = computed(() => statusTone.value === 'is-error' ? 'error-circle'
  : statusTone.value === 'is-warn' ? 'error-circle'
  : deepAuditing.value ? 'time' : 'check-circle');

/* ---------- v31：三种检查各占一个视图，结果不再互相覆盖 ---------- */
type QualityView = 'score' | 'audit' | 'gate';
const activeView = ref<QualityView>('score');
const fold = ref({ tools: false, diag: false });
const lastScanAt = ref('');
const lastAuditAt = ref('');
const lastGateAt = ref('');
const nowLabel = () => new Date().toLocaleTimeString();
const auditIssues = computed<IssueRow[]>(() => allIssues.value.filter(i => i.key.startsWith('ai-')));
const scoreIssues = computed<IssueRow[]>(() => allIssues.value.filter(i => i.key.startsWith('scan-')));
const viewDesc = computed(() => ({
  score: t('knowledgeEditor.graphQuality.viewDescScore'),
  audit: t('knowledgeEditor.graphQuality.viewDescAudit'),
  gate: t('knowledgeEditor.graphQuality.viewDescGate'),
}[activeView.value]));
const actionMeta = computed(() => {
  const at = activeView.value === 'score' ? lastScanAt.value
    : activeView.value === 'audit' ? lastAuditAt.value : lastGateAt.value;
  return (at ? t('knowledgeEditor.graphQuality.lastRunAt', { time: at }) : t('knowledgeEditor.graphQuality.notRunYet'))
    + ' · ' + t('knowledgeEditor.graphQuality.readOnlyNote');
});
const resultMeta = computed(() => {
  if (activeView.value === 'score') return t('knowledgeEditor.graphQuality.resultMetaScore', {
    from: t('knowledgeEditor.graphQuality.resultFromScore'), time: lastScanAt.value || '—',
  });
  return t('knowledgeEditor.graphQuality.resultMeta', {
    from: t('knowledgeEditor.graphQuality.resultFromAudit'), time: lastAuditAt.value || '—', scope: auditScopeLabel.value,
  });
});
const auditScopeLabel = computed(() => auditScope.value
  ? (auditScopeOptions.value.find(o => o.value === auditScope.value)?.label || auditScope.value)
  : t('knowledgeEditor.graphQuality.scopeAll'));
const emptyIcon = computed(() => activeView.value === 'score'
  ? (report.value ? 'check-circle' : 'chart-bar')
  : (deepAuditStarted.value ? 'check-circle' : 'robot'));
const emptyTitle = computed(() => {
  if (activeView.value === 'audit' && !deepAuditStarted.value) return t('knowledgeEditor.graphQuality.emptyAuditNotRunTitle');
  if (activeView.value === 'score' && !report.value) return t('knowledgeEditor.graphQuality.emptyScoreNotRunTitle');
  return t('knowledgeEditor.graphQuality.noFindings');
});
const emptyDesc = computed(() => {
  if (activeView.value === 'audit' && !deepAuditStarted.value) return t('knowledgeEditor.graphQuality.emptyAuditNotRunDesc');
  if (activeView.value === 'score' && !report.value) return t('knowledgeEditor.graphQuality.emptyScoreNotRunDesc');
  return t('knowledgeEditor.graphQuality.emptyCleanDesc');
});

const fillGapsLoading = ref(false);
const resolveLoading = ref(false);
const passSave = ref(false);
const fillResult = ref<FillGapsOutcome | null>(null);
const resolveResult = ref<ResolveOutcome | null>(null);

interface FillGapsOutcome {
  fills?: FillGapEntry[];
  rejected?: FillGapEntry[];
  warnings?: string[];
  stats?: { gaps?: number; filled?: number; rejected?: number };
  saved?: WholeGraphSaveOutcome;
}
interface ResolveOutcome {
  merges?: EntityMerge[];
  warnings?: string[];
  stats?: { groups?: number; mergedNodes?: number; movedEdges?: number; droppedEdges?: number };
  saved?: WholeGraphSaveOutcome;
}

/** 写回回执文案：saved=true 写回成功；false 且带 reason 是「无可写内容」不是失败 */
const savedLabel = (saved?: WholeGraphSaveOutcome): string => {
  if (!saved) return t('knowledgeEditor.graphQuality.passReadOnly');
  if (saved.saved) {
    return t('knowledgeEditor.graphQuality.passSaved', {
      nodes: saved.nodes ?? 0,
      edges: saved.edges ?? 0,
    });
  }
  return t('knowledgeEditor.graphQuality.passSaveSkipped', { reason: saved.reason || '—' });
};

/** 写回成功才提示父组件刷新；只读探测不打扰画布 */
const reportPassOutcome = (saved: WholeGraphSaveOutcome | undefined, what: string) => {
  if (saved?.saved) {
    MessagePlugin.success(t('knowledgeEditor.graphQuality.passSavedToast', { what }));
    domainGraph.value = null;
    domainNodes.value = [];
    void loadDomains();
    emit('graph-mutated');
    return;
  }
  MessagePlugin.success(t('knowledgeEditor.graphQuality.passDoneToast', { what }));
};

/**
 * 写回前的二次确认。
 *
 * 整图重写会落进草稿并可能被随后的发布带到线上，勾选「写回草稿」时先确认
 * 一次；只读探测不打断（探针可以随便点）。
 */
const confirmPassWrite = (what: string, run: () => Promise<void>) => {
  if (!passSave.value) {
    void run();
    return;
  }
  const dialog = DialogPlugin.confirm({
    header: t('common.confirm'),
    body: t('knowledgeEditor.graphQuality.passWriteConfirm', { what }),
    confirmBtn: t('common.confirm'),
    cancelBtn: t('common.cancel'),
    onConfirm: () => {
      dialog.destroy();
      void run();
    },
    onCancel: () => {
      dialog.destroy();
    },
  });
};

const runFillGaps = () => confirmPassWrite(
  t('knowledgeEditor.graphQuality.fillGaps'),
  async () => {
    if (!kbId.value || fillGapsLoading.value) return;
    fillGapsLoading.value = true;
    error.value = '';
    try {
      // save 缺省即 false：不勾写回时后端绝不写草稿（探针不能静默变写操作）
      fillResult.value = await fillGaps(kbId.value, { save: passSave.value });
      reportPassOutcome(
        fillResult.value.saved,
        t('knowledgeEditor.graphQuality.fillGaps'),
      );
      // 补缺口可能改节点属性，重扫一次让评分与问题列表跟上
      if (fillResult.value.saved?.saved) await runScan();
    } catch (e) {
      const err = e as { status?: number; message?: string };
      // 503 = 上游未配置修复用的 LLM（gbCall 失败被分类成服务不可用），
      // 给可行动提示而不是裸错误串
      error.value = err?.status === 503
        ? t('knowledgeEditor.graphQuality.fillGapsNoModel')
        : (err?.message || t('knowledgeEditor.graphQuality.fillGapsFailed'));
      MessagePlugin.error(error.value);
    } finally {
      fillGapsLoading.value = false;
    }
  },
);

const runResolveEntities = () => confirmPassWrite(
  t('knowledgeEditor.graphQuality.resolveEntities'),
  async () => {
    if (!kbId.value || resolveLoading.value) return;
    resolveLoading.value = true;
    error.value = '';
    try {
      resolveResult.value = await resolveEntities(kbId.value, { save: passSave.value });
      reportPassOutcome(
        resolveResult.value.saved,
        t('knowledgeEditor.graphQuality.resolveEntities'),
      );
      // 消解会删节点、搬边：域列表与质检结果都过期了
      if (resolveResult.value.saved?.saved) {
        domainGraph.value = null;
        domainNodes.value = [];
        await loadDomains();
        await runScan();
      }
    } catch (e) {
      const err = e as { status?: number; message?: string };
      error.value = err?.message || t('knowledgeEditor.graphQuality.resolveFailed');
      MessagePlugin.error(error.value);
    } finally {
      resolveLoading.value = false;
    }
  },
);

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
    // 豁免会改变规则命中集合，问题列表与评分必须重算
    await runScan();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.ignoreFailed'));
  } finally {
    ignoreSubmitting.value = false;
  }
};

/* ---------- AI 增强提议：异步任务 + 逐条决策 + 应用 ---------- */
interface EnhanceTask {
  taskId?: string;
  status?: string;
  progress?: { done?: number; total?: number } | null;
  result?: { proposals?: ReviewItem[]; reviewId?: string } | null;
  error?: string | { message?: string } | null;
}

let enhanceTimer: ReturnType<typeof setInterval> | null = null;
const stopEnhancePolling = () => {
  if (enhanceTimer) { clearInterval(enhanceTimer); enhanceTimer = null; }
  enhancePolling.value = false;
};
const enhanceStarting = ref(false);
const enhancePolling = ref(false);
const enhanceTaskId = ref('');
const reviewId = ref('');
const proposals = ref<ReviewItem[]>([]);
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

const proposalDecision = (p: ReviewItem): string | null =>
  decisionsMap.value[p.proposalId || ''] || null;

const proposalActionLabel = (p: ReviewItem): string => {
  const d = proposalDecision(p);
  if (d === 'accept') return t('knowledgeEditor.graphQuality.proposalAccepted');
  if (d === 'reject') return t('knowledgeEditor.graphQuality.proposalRejected');
  if (d === 'skip') return t('knowledgeEditor.graphQuality.proposalSkipped');
  return p.action || '-';
};

const proposalTheme = (p: ReviewItem): string => {
  const d = proposalDecision(p);
  if (d === 'accept') return 'success';
  if (d === 'reject') return 'danger';
  return 'primary';
};

const proposalTarget = (p: ReviewItem): string => {
  const target = (p.target || {}) as Record<string, unknown>;
  return String(target.nodeTitle || target.sourceId || '-');
};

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
  stopEnhancePolling();
  if (!enhanceTaskId.value || !kbId.value) return;
  enhancePolling.value = true;
  let ticks = 0;
  enhanceTimer = setInterval(async () => {
    // 上限 100 轮 × 3s ≈ 5min：上游卡住时不要无限轮询
    if (++ticks > 100) {
      stopEnhancePolling();
      MessagePlugin.error(t('knowledgeEditor.graphQuality.enhanceFailed'));
      return;
    }
    try {
      const res = await get<{ success?: boolean; data?: EnhanceTask }>(
        `/api/v1/graph-builder/kbs/${kbId.value}/enhance-task/${enhanceTaskId.value}`,
        { timeout: 30000 },
      );
      const task = res?.data;
      if (!task) return;
      if (task.status === 'running' || task.status === 'pending') return;
      stopEnhancePolling();
      if (task.status === 'done' || task.result) {
        proposals.value = task.result?.proposals ?? [];
        reviewId.value = task.result?.reviewId || '';
        MessagePlugin.success(t('knowledgeEditor.graphQuality.enhanceDone', { n: proposals.value.length }));
      } else {
        MessagePlugin.error((typeof task.error === 'string' ? task.error : task.error?.message) || t('knowledgeEditor.graphQuality.enhanceFailed'));
      }
    } catch {
      stopEnhancePolling();
      MessagePlugin.error(t('knowledgeEditor.graphQuality.enhanceFailed'));
    }
  }, 3000);
};

const decide = async (p: ReviewItem, action: 'accept' | 'reject' | 'skip') => {
  if (!p.proposalId) return;
  decisionsMap.value = { ...decisionsMap.value, [p.proposalId]: action };
  // 后端 review-decide 已接线；逐条落地，会话失效时降级为本地决策并明示
  if (!reviewId.value || !kbId.value) return;
  try {
    await post(`/api/v1/graph-builder/kbs/${kbId.value}/review-decide`, {
      reviewId: reviewId.value,
      decisions: [{ proposalId: p.proposalId, action }],
    });
  } catch {
    MessagePlugin.warning(t('knowledgeEditor.graphQuality.decideSyncFailed'));
  }
};

const doApplyDecisions = async () => {
  if (!kbId.value || !reviewId.value || applying.value) return;
  applying.value = true;
  try {
    const decisions = Object.entries(decisionsMap.value)
      .filter(([, action]) => action !== undefined)
      .map(([proposalId, action]) => ({ proposalId, action }));
    const res = await post<{ success?: boolean; data?: {
      items?: Array<{ status?: string; apply?: { status?: string } }>;
      summary?: { applied?: number; failed?: number; skipped?: number };
    } }>(`/api/v1/graph-builder/kbs/${kbId.value}/review-apply`, {
      reviewId: reviewId.value,
      decisions,
      save: true,
    }, { timeout: 120000 });
    const data = res?.data;
    const items = data?.items ?? [];
    const summary = data?.summary;
    const statusOf = (i: { status?: string; apply?: { status?: string } }) => i.apply?.status || i.status || '';
    applyReport.value = summary
      ? {
          applied: Number(summary.applied) || 0,
          failed: Number(summary.failed) || 0,
          skipped: Number(summary.skipped) || 0,
        }
      : {
          applied: items.filter(i => statusOf(i) === 'applied').length,
          failed: items.filter(i => statusOf(i) === 'failed').length,
          skipped: items.filter(i => statusOf(i) === 'skipped').length,
        };
    // 提交后清空决策，避免同一批 decisions 被重复写回草稿
    decisionsMap.value = {};
    MessagePlugin.success(t('knowledgeEditor.graphQuality.applyDone'));
    domainGraph.value = null;
    domainNodes.value = [];
    await loadDomains();
    await runScan();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.applyFailed'));
  } finally {
    applying.value = false;
  }
};

/** save:true 会整图重写草稿，与整图修复通道同样需要二次确认 */
const applyDecisions = () => {
  const n = decidedAccepted.value;
  if (!n || !!applyReport.value || !canEdit.value) return;
  const dialog = DialogPlugin.confirm({
    header: t('common.confirm'),
    body: t('knowledgeEditor.graphQuality.applyConfirm', { n }),
    confirmBtn: t('common.confirm'),
    cancelBtn: t('common.cancel'),
    onConfirm: () => { dialog.destroy(); void doApplyDecisions(); },
    onCancel: () => { dialog.destroy(); },
  });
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
    // 取消忽略后重扫，主列表/评分才同步恢复该条问题（与忽略时一致）
    await runScan();
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphQuality.ignoreFailed'));
  }
};

// 切走 Tab 即卸载（父组件 v-else-if）：SSE 流与增强轮询都必须随组件收尾
onUnmounted(() => {
  deepAuditAbort?.abort();
  deepAuditAbort = null;
  stopEnhancePolling();
});

loadIgnores();
</script>

<style lang="less" scoped>

/* ---------- v31：视图切换 / 动作条 / 折叠 / 名词解释 ---------- */
.graph-quality__views {
  display: flex;
  align-items: center;
  gap: var(--app-space-3);
  flex-wrap: wrap;
  padding-bottom: var(--app-space-1);
  border-bottom: 1px solid var(--td-component-stroke);
}
.graph-quality__view-desc {
  flex: 1 1 100%;
  min-width: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}
.graph-quality__action {
  display: flex;
  align-items: center;
  gap: var(--app-space-3);
  flex-wrap: wrap;
}
.graph-quality__import-hint {
  margin: 0 0 8px;
  font-size: var(--app-text-sm);
  line-height: 1.6;
  color: var(--td-text-color-secondary);
}
.graph-quality__import-area :deep(textarea) {
  font-family: var(--td-font-family-code, monospace);
  font-size: var(--app-text-sm);
}
.graph-quality__import-error {
  margin: 8px 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-error-color);
}

.graph-quality__action-meta {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-quality__result-meta,
.graph-quality__next {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}
.graph-quality__next {
  margin: 0;
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-secondarycontainer);
}
.graph-quality__fold {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
}
.graph-quality__fold-head {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  width: 100%;
  padding: var(--app-space-2) var(--app-space-3);
  border: 0;
  background: transparent;
  color: var(--td-text-color-primary);
  font-size: var(--app-text-sm);
  font-weight: 500;
  text-align: left;
  cursor: pointer;
}
.graph-quality__fold-body {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
  padding: var(--app-space-3);
  border-top: 1px solid var(--td-component-stroke);
}
/* 指标名等 10px 灰字提到辅助正文可读档 */
.graph-quality__metric-label,
.graph-quality__dim-weight,
.graph-quality__dim-issues,
.graph-quality__layer-reason,
.graph-quality__score-meta,
.graph-quality__status-caption,
.graph-quality__section-aside {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}

/* ============================================================
 * 图谱质检面板样式
 * 设计口径（与 GraphEvolutionTab / AiReviewCard 同一套房屋样式）：
 * - 间距一律走 --app-space-*（4px 网格），圆角 --app-radius-*，字号 --app-text-*
 * - 卡片只有一种基础形态：1px stroke + radius-md + container 底；
 *   层级靠「页头 → 结论条 → 主列表 → 高级区」的纵向节奏和卡内 head/body 分隔表达
 * - 严重度用左侧色轨 + 图标淡底表达（学 AiReviewCard），不整块染色
 * - 半透明着色一律 color-mix，深色模式自动跟随
 * ============================================================ */

/* ---------- 根容器 ---------- */
.graph-quality {
  /* #244 自带滚动盒：与 #243 前的 .graph-evolution 同病——宿主 .wiki-main-area 是
     block + overflow:hidden + 定高，子组件必须自己滚。本块原先无 height/overflow，
     内容一超过宿主高度就会被裁且滚轮无效（实测今日 clippedPx=0 只因内容 419px <
     662px，属潜在缺陷）。范式经 uiverify-evo-fixprobe.mjs 实测选型：flex:1 无效，
     height:100%+min-height:0+overflow-y:auto 有效。box-sizing 让 padding 不撑出宿主。 */
  box-sizing: border-box;
  height: 100%;
  min-height: 0;
  overflow-y: auto;
  padding: var(--app-space-4);
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
  font-variant-numeric: tabular-nums;
}

/* ---------- 页头 ---------- */
.graph-quality__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--app-space-3);
  flex-wrap: wrap;
  padding: 12px 14px;
  border: 1px solid var(--td-border-level-1-color);
  border-radius: var(--app-radius-lg);
  background:
    linear-gradient(110deg, rgb(7 192 202 / 7%), transparent 42%),
    var(--td-bg-color-container);
}
.graph-quality__head-main {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex: 1;
}
.graph-quality__head-icon {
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
.graph-quality__head-text {
  min-width: 0;
  flex: 1;
}
.graph-quality__title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-quality__title-chip {
  display: inline-flex;
  align-items: center;
  padding: 0 var(--app-space-2);
  border-radius: var(--app-radius-pill);
  border: 1px solid var(--td-component-stroke);
  background: var(--td-bg-color-secondarycontainer);
  font-size: var(--app-text-2xs);
  font-weight: 400;
  color: var(--td-text-color-secondary);
}
.graph-quality__subtitle {
  margin: var(--app-space-1) 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.5;
}
.graph-quality__head-actions {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}

/* ---------- 通用工具 ---------- */
.graph-quality__bar {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-quality__bar > .graph-quality__hint {
  display: inline-flex;
  align-items: center;
  gap: var(--app-space-1);
}
.graph-quality__hint {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-quality__scope {
  flex: 0 0 168px;
  width: 168px;
}
.graph-quality__section-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-quality__section-aside {
  margin-left: auto;
  font-size: var(--app-text-xs);
  font-weight: 400;
  color: var(--td-text-color-secondary);
}
.graph-quality__empty {
  margin: 0;
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-sm);
  padding: var(--app-space-3) 0;
}
.graph-quality__error {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  border: 1px solid var(--td-error-color-3);
  border-radius: var(--app-radius-md);
  background: var(--td-error-color-1);
  color: var(--td-error-color);
  font-size: var(--app-text-sm);
}

/* ---------- 结论条：色轨 + 图标淡底 + 真进度环 ---------- */
.graph-quality__status {
  display: flex;
  align-items: center;
  gap: var(--app-space-3);
  padding: var(--app-space-3) var(--app-space-4);
  border: 1px solid var(--td-component-stroke);
  border-left: 3px solid var(--td-component-border);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
  color: var(--td-text-color-primary);

  &.is-ok { border-left-color: var(--td-success-color); }
  &.is-warn { border-left-color: var(--td-warning-color); }
  &.is-error { border-left-color: var(--td-error-color); }
}
.graph-quality__status-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--td-bg-color-secondarycontainer);
  color: var(--td-text-color-secondary);
  /* 图标圆底加一圈同色 8% 描边，光底上不再「贴纸感」 */
  box-shadow: inset 0 0 0 1px color-mix(in srgb, currentColor 8%, transparent);

  .is-ok & { background: var(--td-success-color-1); color: var(--td-success-color); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--td-success-color) 14%, transparent); }
  .is-warn & { background: var(--td-warning-color-1); color: var(--td-warning-color); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--td-warning-color) 14%, transparent); }
  .is-error & { background: var(--td-error-color-1); color: var(--td-error-color); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--td-error-color) 14%, transparent); }
}
.graph-quality__status-body {
  flex: 1 1 auto;
  min-width: 0;
}
.graph-quality__status-head {
  margin: 0;
  font-size: var(--app-text-lg);
  font-weight: 600;
  line-height: 1.5;
}
.graph-quality__status-sub {
  margin: var(--app-space-1) 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.5;
}
.graph-quality__status-score {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-shrink: 0;
  padding-left: var(--app-space-4);
  border-left: 1px solid var(--td-component-stroke);
}

/* 真进度环：conic-gradient 由 scoreRingStyle 内联注入，
   --gq-ring-color 按评级切色，内圆用容器底挖空。
   评分卡内的大环（84px）是全页视觉锚点：粗环 + 立体微影 + 内高光；
   状态条里的小环（46px）只做辅助，不与主角抢焦点 */
.graph-quality__ring,
.graph-quality__score-ring {
  --gq-ring-color: var(--td-text-color-placeholder);
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 46px;
  height: 46px;
  border-radius: 50%;
  flex-shrink: 0;

  &.is-good { --gq-ring-color: var(--td-success-color); }
  &.is-mid { --gq-ring-color: var(--td-warning-color); }
  &.is-bad { --gq-ring-color: var(--td-error-color); }

  /* 双层立体感：外层光晕（10% 透明度的环色）+ 底部 1px 投影 */
  &::after {
    content: '';
    position: absolute;
    inset: -4px;
    border-radius: 50%;
    background: color-mix(in srgb, var(--gq-ring-color) 10%, transparent);
    z-index: -1;
  }
}
.graph-quality__score-ring {
  width: 84px;
  height: 84px;
}
.graph-quality__ring b {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 50%;
  background: var(--td-bg-color-container);
  font-size: var(--app-text-lg);
  font-weight: 600;
  line-height: 1;
  color: var(--td-text-color-primary);

  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__score-ring-inner {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 62px;
  height: 62px;
  border-radius: 50%;
  background: var(--td-bg-color-container);
  /* 内高光：顶部 1px 亮线模拟受光面，配合外层光晕形成「实体表盘」质感 */
  box-shadow: inset 0 1px 0 0 color-mix(in srgb, var(--td-bg-color-container) 60%, #fff);
  font-size: var(--app-text-2xl);
  font-weight: 600;
  line-height: 1;
  color: var(--td-text-color-primary);

  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__status-grade {
  font-size: var(--app-text-xl);
  font-weight: 600;
  color: var(--td-text-color-secondary);
  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
}
.graph-quality__status-caption {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
}

/* ---------- 内容审核打分 + 历史 ---------- */
.graph-quality__audit-score {
  display: flex;
  align-items: center;
  gap: var(--app-space-4);
  padding: var(--app-space-3) var(--app-space-4);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
  border: 1px solid var(--td-component-stroke);
}
.graph-quality__audit-score-ring {
  flex: 0 0 auto;
  width: 68px;
  height: 68px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  border: 4px solid var(--td-success-color);
  color: var(--td-success-color);
  &.is-b { border-color: var(--td-warning-color); color: var(--td-warning-color); }
  &.is-c, &.is-d, &.is-e { border-color: var(--td-error-color); color: var(--td-error-color); }
}
.graph-quality__audit-score-num { font-size: var(--app-text-3xl); font-weight: 700; line-height: 1; }
.graph-quality__audit-score-info { min-width: 0; }
.graph-quality__audit-score-title {
  margin: 0 0 2px;
  font-size: var(--app-text-base);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-quality__audit-score-grade { margin-left: var(--app-space-2); font-weight: 700; color: var(--td-success-color); &.is-b { color: var(--td-warning-color); } &.is-c, &.is-d, &.is-e { color: var(--td-error-color); } }
.graph-quality__audit-score-formula { margin: 0; font-size: var(--app-text-sm); color: var(--td-text-color-secondary); }
.graph-quality__audit-score-note { margin: 2px 0 0; font-size: var(--app-text-xs); color: var(--td-text-color-placeholder); }
.graph-quality__audit-history { margin-top: var(--app-space-3); }
.graph-quality__audit-history-title {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  margin: 0 0 var(--app-space-2);
  font-size: var(--app-text-sm);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-quality__audit-history-local { margin-left: auto; font-size: var(--app-text-xs); font-weight: 400; color: var(--td-text-color-placeholder); }
.graph-quality__audit-history-list { display: flex; flex-wrap: wrap; gap: var(--app-space-2); }
.graph-quality__audit-history-item {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
  cursor: pointer;
  text-align: left;
  &:hover { border-color: var(--td-brand-color); }
  &.is-current { border-color: var(--td-brand-color); background: var(--td-brand-color-1); }
}
.graph-quality__audit-history-score { font-size: var(--app-text-base); font-weight: 700; color: var(--td-success-color); &.is-b { color: var(--td-warning-color); } &.is-c, &.is-d, &.is-e { color: var(--td-error-color); } }
.graph-quality__audit-history-when { font-size: var(--app-text-xs); color: var(--td-text-color-primary); }
.graph-quality__audit-history-meta { font-size: var(--app-text-xs); color: var(--td-text-color-placeholder); }

/* ---------- 一键修复面板 ---------- */
.graph-quality__repair { margin-top: var(--app-space-3); border: 1px solid var(--td-component-stroke); border-radius: var(--app-radius-md, 6px); padding: var(--app-space-3); }
.graph-quality__repair-head { display: flex; align-items: center; gap: var(--app-space-2); }
.graph-quality__repair-toggle { display: inline-flex; align-items: center; gap: 4px; background: none; border: 0; padding: 0; font-size: var(--app-text-base); font-weight: 600; color: var(--td-text-color-primary); cursor: pointer; }
.graph-quality__repair-head > .t-button { margin-left: auto; }
.graph-quality__repair-tip { margin: 4px 0 0; font-size: var(--app-text-xs); color: var(--td-text-color-placeholder); }
.graph-quality__repair-body { margin-top: var(--app-space-2); }
.graph-quality__repair-progress { display: flex; align-items: center; gap: 6px; font-size: var(--app-text-sm); color: var(--td-text-color-secondary); }
.graph-quality__repair-error { font-size: var(--app-text-sm); color: var(--td-error-color); }
.graph-quality__repair-done { font-size: var(--app-text-sm); color: var(--td-success-color); }
.graph-quality__repair-summary { font-size: var(--app-text-sm); color: var(--td-text-color-secondary); margin: 6px 0; }
.graph-quality__repair-empty { font-size: var(--app-text-sm); color: var(--td-text-color-placeholder); }
.graph-quality__repair-item { border: 1px solid var(--td-component-stroke); border-radius: var(--app-radius-xs); padding: var(--app-space-2); margin-bottom: var(--app-space-2); }
.graph-quality__repair-item.is-skipped { opacity: 0.55; }
.graph-quality__repair-item-top { display: flex; align-items: center; gap: 6px; }
.graph-quality__repair-item-title { font-size: var(--app-text-sm); font-weight: 500; }
.graph-quality__repair-item-why { margin: 4px 0; font-size: var(--app-text-xs); color: var(--td-text-color-secondary); }
.graph-quality__repair-item-change { display: flex; align-items: center; gap: 6px; font-size: var(--app-text-xs); flex-wrap: wrap; }
.graph-quality__repair-current { color: var(--td-error-color); word-break: break-all; }
.graph-quality__repair-proposed { color: var(--td-success-color); word-break: break-all; }
.graph-quality__repair-item-decisions { display: flex; gap: 4px; margin-top: 6px; }
.graph-quality__repair-dec { font-size: var(--app-text-xs); padding: 2px 10px; border: 1px solid var(--td-component-stroke); border-radius: var(--app-radius-xs); background: var(--td-bg-color-container); color: var(--td-text-color-secondary); cursor: pointer; }
.graph-quality__repair-dec.is-on { border-color: var(--td-brand-color); color: var(--td-brand-color); background: var(--td-brand-color-light); }

/* ---------- 长任务进度 ---------- */
.graph-quality__progress {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-secondarycontainer);
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}

/* ---------- 问题清单 ---------- */
.graph-quality__issues {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-quality__issues-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--app-space-3);
  flex-wrap: wrap;
}
.graph-quality__issues-tools {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
}
.graph-quality__advanced-toggle {
  color: var(--td-text-color-secondary);
}
.graph-quality__level {
  display: inline-flex;
  align-items: center;
  gap: var(--app-space-1);
  font-size: var(--app-text-sm);

  .graph-quality__level-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: currentColor;
    flex-shrink: 0;
  }
  &.is-error { color: var(--td-error-color); }
  &.is-warning { color: var(--td-warning-color); }
  &.is-info { color: var(--td-text-color-secondary); }
}

/* 空状态：图标 + 主副文案，替代单行灰字 */
.graph-quality__empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--app-space-1);
  padding: var(--app-space-8) var(--app-space-4);
  border: 1px dashed var(--td-component-border);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
  text-align: center;
}
.graph-quality__empty-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: var(--td-bg-color-secondarycontainer);
  color: var(--td-text-color-placeholder);
  margin-bottom: var(--app-space-1);
}
.graph-quality__empty-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-quality__empty-desc {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  max-width: 420px;
  line-height: 1.6;
}

/* ---------- 高级区：page 底与主区拉开一层 ---------- */
.graph-quality__advanced {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
  padding: var(--app-space-4);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-page);
}
.graph-quality__advanced-tip {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}

/* ---------- 大模型语义检查 ---------- */
.graph-quality__semantic {
  padding: var(--app-space-3);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
}
.graph-quality__semantic-icon {
  color: var(--td-brand-color);
  flex-shrink: 0;
}
.graph-quality__semantic-rules {
  display: flex;
  flex-direction: column;
  margin-top: var(--app-space-2);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm);
  overflow: hidden;
}
.graph-quality__semantic-rule {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  font-size: var(--app-text-sm);
  border-bottom: 1px solid var(--td-component-stroke);
  transition: background-color var(--app-motion-fast);

  &:last-child { border-bottom: none; }
  &:hover { background: var(--td-bg-color-secondarycontainer); }
  &.is-failed { background: var(--td-error-color-1); }
}
.graph-quality__semantic-name {
  flex: 1 1 auto;
  min-width: 0;
  color: var(--td-text-color-primary);
  overflow-wrap: anywhere;
}
.graph-quality__semantic-error {
  font-size: var(--app-text-xs);
  font-family: var(--td-font-family-mono);
  color: var(--td-error-color);
}
.graph-quality__semantic-count {
  flex-shrink: 0;
  min-width: 20px;
  text-align: right;
  font-weight: 600;
  color: var(--td-text-color-primary);
}

/* ---------- 评分卡 ---------- */
.graph-quality__score-card,
.graph-quality__gate-card,
.graph-quality__pass-card,
.graph-quality__proposal {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: var(--app-space-3) var(--app-space-4);
  background: var(--td-bg-color-container);
}
/* 评分卡是页面的视觉主角：内嵌一层浅淡底把头部区域与维度区隔开，
   hover 时边框提亮 + 极轻浮起（1px 位移 + 半透明投影），质感来自克制 */
.graph-quality__score-card {
  position: relative;
  overflow: hidden;
  transition: border-color var(--app-motion-fast), box-shadow var(--app-motion-fast);

  &::before {
    content: '';
    position: absolute;
    inset: 0 0 auto;
    height: 120px;
    background: color-mix(in srgb, var(--td-brand-color) 4%, transparent);
    pointer-events: none;
  }
  &:hover {
    border-color: color-mix(in srgb, var(--td-brand-color) 30%, var(--td-component-stroke));
    box-shadow: var(--td-shadow-1);
  }
}
.graph-quality__score-main {
  position: relative;
  display: flex;
  align-items: center;
  gap: var(--app-space-4);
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
  gap: var(--app-space-2);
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
  margin: var(--app-space-1) 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-quality__skipped-note {
  display: flex;
  align-items: flex-start;
  gap: var(--app-space-2);
  margin: var(--app-space-3) 0 0;
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-sm);
  background: var(--td-warning-color-1);
  border: 1px solid var(--td-warning-color-3);
  color: var(--td-warning-color);
  font-size: var(--app-text-xs);
  line-height: 1.5;

  .t-icon {
    flex-shrink: 0;
    margin-top: 1px;
  }
}

/* 四维得分：每维一张迷你卡（淡底 + 顶部色条），比裸排四列更有分组感 */
.graph-quality__dims {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--app-space-3);
  margin-top: var(--app-space-4);
}
.graph-quality__dim {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: var(--app-space-1);
  padding: var(--app-space-3) var(--app-space-3) var(--app-space-2);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;

  /* 顶轨色：按维度分主色随评级联动，比整卡染色克制 */
  &::before {
    content: '';
    position: absolute;
    inset: 0 0 auto;
    height: 3px;
    background: var(--td-component-stroke);
  }
  &:has(.is-good)::before { background: var(--td-success-color); }
  &:has(.is-mid)::before { background: var(--td-warning-color); }
  &:has(.is-bad)::before { background: var(--td-error-color); }
}
.graph-quality__dim-head {
  margin: 0;
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
}
.graph-quality__dim-weight {
  font-style: normal;
  color: var(--td-text-color-placeholder);
}
.graph-quality__dim-score {
  font-size: var(--app-text-xl);
  font-weight: 600;
  font-variant-numeric: tabular-nums;

  &.is-good { color: var(--td-success-color); }
  &.is-mid { color: var(--td-warning-color); }
  &.is-bad { color: var(--td-error-color); }
  &.is-skip { color: var(--td-text-color-placeholder); font-size: var(--app-text-sm); font-weight: 400; }
}
.graph-quality__dim-bar {
  height: 6px;
  border-radius: var(--app-radius-pill);
  background: color-mix(in srgb, var(--td-text-color-placeholder) 15%, transparent);
  overflow: hidden;
}
.graph-quality__dim-fill {
  height: 100%;
  border-radius: var(--app-radius-pill);
  transition: width var(--app-motion-slow);
  &.is-good { background: var(--td-success-color); }
  &.is-mid { background: var(--td-warning-color); }
  &.is-bad { background: var(--td-error-color); }
}
.graph-quality__dim-issues {
  margin: 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}

/* 指标格：数值加大为视觉主角，底色淡出成半透明让 6 格不再喧宾夺主 */
.graph-quality__metrics {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: var(--app-space-2);
  margin-top: var(--app-space-3);
}
.graph-quality__metric {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  padding: var(--app-space-2) var(--app-space-1);
  border-radius: var(--app-radius-sm);
  background: color-mix(in srgb, var(--td-bg-color-secondarycontainer) 60%, transparent);
}
.graph-quality__metric-value {
  font-size: var(--app-text-lg);
  font-weight: 600;
  color: var(--td-text-color-primary);
  font-variant-numeric: tabular-nums;
}
.graph-quality__metric-label {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}

/* 层级覆盖 tags */
.graph-quality__layers {
  margin-top: var(--app-space-3);
  display: flex;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-quality__layer-reason {
  color: var(--td-text-color-placeholder);
}

/* 建议行 */
.graph-quality__advice {
  margin-top: var(--app-space-3);
  padding-top: var(--app-space-3);
  border-top: 1px solid var(--td-component-stroke);
}
.graph-quality__advice-title {
  margin: 0 0 var(--app-space-2);
  font-size: var(--app-text-xs);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-quality__advice-row {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  padding: var(--app-space-1) var(--app-space-2);
  margin: 0 calc(var(--app-space-2) * -1);
  border-radius: var(--app-radius-sm);
  font-size: var(--app-text-xs);
  transition: background-color var(--app-motion-fast);

  &.is-clickable {
    cursor: pointer;
    &:hover { background: var(--td-bg-color-secondarycontainer); }
    &:hover .graph-quality__advice-label { color: var(--td-brand-color); }
  }
}
.graph-quality__advice-label {
  color: var(--td-text-color-primary);
}
.graph-quality__advice-count {
  margin-left: auto;
  color: var(--td-text-color-secondary);
}

/* ---------- 门禁卡 ---------- */
.graph-quality__gate-card {
  &.is-blocked {
    border-color: var(--td-error-color-3);
    border-left: 3px solid var(--td-error-color);
  }
}
.graph-quality__gate-head {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  color: var(--td-success-color);
  font-weight: 600;
  .is-blocked & { color: var(--td-error-color); }
}
.graph-quality__gate-title {
  font-size: var(--app-text-md);
}
.graph-quality__gate-list {
  margin: var(--app-space-2) 0 0;
  padding: 0;
  list-style: none;

  li {
    display: flex;
    align-items: flex-start;
    gap: var(--app-space-2);
    font-size: var(--app-text-sm);
    padding: var(--app-space-1) 0;
    color: var(--td-text-color-primary);

    .t-icon { flex-shrink: 0; margin-top: 2px; }
    &.is-blocker { color: var(--td-error-color); }
    &.is-warning { color: var(--td-warning-color); }
  }
}

/* ---------- AI 增强提议 ---------- */
.graph-quality__enhance {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
}
.graph-quality__enhance-bar {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
}
.graph-quality__enhance-actions {
  display: flex;
  justify-content: flex-end;
}
.graph-quality__proposal-stats {
  font-size: var(--app-text-sm);
  font-weight: 400;
  color: var(--td-text-color-secondary);
  margin-left: var(--app-space-2);
}
.graph-quality__proposal-list {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
  max-height: 480px;
  overflow: auto;
  padding-right: var(--app-space-1);
}
.graph-quality__proposal-head {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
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
  font-family: var(--td-font-family-mono);
}

/* diff 双列：当前值 / 建议值 各占一格，语义底色 + 小标签 */
.graph-quality__proposal-diff {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--app-space-2);
  margin-top: var(--app-space-2);
}
.graph-quality__proposal-diff-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--app-space-2);
  border-radius: var(--app-radius-sm);

  &.is-old { background: var(--td-bg-color-secondarycontainer); }
  &.is-new { background: color-mix(in srgb, var(--td-success-color) 6%, transparent); }
}
.graph-quality__proposal-diff-tag {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  .is-new & { color: var(--td-success-color); }
}
.graph-quality__proposal-diff-text {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  line-height: 1.6;
  overflow-wrap: anywhere;
  white-space: pre-wrap;

  .is-old & {
    color: var(--td-text-color-secondary);
    text-decoration: line-through;
  }
}
.graph-quality__proposal-reason {
  margin: var(--app-space-2) 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}
.graph-quality__proposal-actions {
  display: flex;
  gap: var(--app-space-2);
  justify-content: flex-end;
  margin-top: var(--app-space-2);
}
.graph-quality__proposal-decided {
  margin: var(--app-space-2) 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
}
.graph-quality__apply-report {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}

/* ---------- 整图修复通道 ---------- */
.graph-quality__passes {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
}
.graph-quality__passes-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--app-space-2);
}
.graph-quality__pass-list {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
  max-height: 360px;
  overflow: auto;
  margin-top: var(--app-space-2);
}
.graph-quality__pass-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-secondarycontainer);
  font-size: var(--app-text-sm);
}
.graph-quality__pass-target {
  font-weight: 500;
  color: var(--td-text-color-primary);
  word-break: break-all;
}
.graph-quality__pass-field {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  font-family: var(--td-font-family-mono);
}
.graph-quality__pass-values {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
  flex: 1;
  min-width: 160px;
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
.graph-quality__endpoint-arrow {
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
}
.graph-quality__pass-evidence {
  width: 100%;
  margin: var(--app-space-1) 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

/* ---------- 豁免清单 ---------- */
.graph-quality__ignores {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-quality__ignore-tip {
  margin: 0 0 var(--app-space-2);
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}

/* ---------- 窄屏 ---------- */
@media (max-width: 900px) {
  .graph-quality__dims { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .graph-quality__metrics { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .graph-quality__proposal-diff { grid-template-columns: minmax(0, 1fr); }
  .graph-quality__status-score { display: none; }
}
</style>
