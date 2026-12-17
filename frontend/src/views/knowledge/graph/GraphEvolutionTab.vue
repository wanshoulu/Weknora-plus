<template>
  <div class="graph-evolution">
    <!-- ============ 区0 页头：状态 + 下一步动作（决策卡压成一行） ============ -->
    <div class="graph-evolution__head">
      <div class="graph-evolution__head-main">
        <span class="graph-evolution__head-icon">
          <t-icon name="chart-line" size="20px" />
        </span>
        <div class="graph-evolution__head-text">
          <p class="graph-evolution__title">
            {{ t('knowledgeEditor.graphEvolution.title') }}
            <t-tag v-if="run" size="small" :theme="runStatusTone(run.status)" variant="light">
              {{ run.status }}
            </t-tag>
            <t-tag v-if="run?.stop_reason" size="small" :theme="stopReasonTone(run.stop_reason)" variant="light-outline">
              {{ run.stop_reason }}
            </t-tag>
          </p>
          <p class="graph-evolution__next">
            <t-icon name="info-circle" size="14px" />
            <span>{{ nextStepText.label }}</span>
            <em>{{ nextStepText.hint }}</em>
          </p>
        </div>
      </div>
      <div class="graph-evolution__head-actions">
        <t-select
          v-if="historyOptions.length > 1"
          v-model="selectedTaskId"
          size="small"
          class="graph-evolution__history"
          :options="historyOptions"
          @change="onPickHistory"
        />
        <t-button
          theme="default"
          size="small"
          variant="outline"
          :loading="stopping"
          :disabled="!canEdit || stopping || !isLive"
          @click="onStop"
        >
          <template #icon><t-icon name="stop" /></template>
          {{ t('knowledgeEditor.graphEvolution.stopRun') }}
        </t-button>
        <t-button
          theme="default"
          size="small"
          variant="outline"
          :loading="exporting"
          :disabled="exporting || !run || !hasEvidence"
          @click="onExport"
        >
          <template #icon><t-icon name="download" /></template>
          {{ t('knowledgeEditor.graphEvolution.exportEvidence') }}
        </t-button>
      </div>
    </div>

    <!-- P0 存储口径披露：后端 snapshot 恒带 persistence=memory_only，逐字如实说明 -->
    <p class="graph-evolution__note is-warning">
      <t-icon name="error-circle" size="14px" />
      <span>{{ t('knowledgeEditor.graphEvolution.memoryOnlyNote') }}</span>
    </p>

    <!-- ============ 区1 运行配置（模式 / 目标 / 旋钮 / 成本 / 题库 / 覆盖条） ============ -->
    <div class="graph-evolution__card">
      <div class="graph-evolution__setup-head">
        <p class="graph-evolution__section-title">
          {{ t('knowledgeEditor.graphEvolution.setupTitle') }}
          <t-tag v-if="!capsLoaded" size="small" variant="light">{{ t('knowledgeEditor.graphEvolution.loadingCaps') }}</t-tag>
        </p>
        <t-button
          variant="text"
          size="small"
          class="graph-evolution__advanced-toggle"
          :aria-expanded="showAdvanced"
          @click="showAdvanced = !showAdvanced"
        >
          {{ showAdvanced
            ? t('knowledgeEditor.graphQuality.advancedHide')
            : t('knowledgeEditor.graphQuality.advancedShow') }}
          <t-icon :name="showAdvanced ? 'chevron-up' : 'chevron-down'" size="14px" />
        </t-button>
      </div>

      <!-- 三模式：t-radio-group 分段按钮（theme.css 有绿底白字全局覆盖，是本项目既有语言） -->
      <div class="graph-evolution__field">
        <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.modeLabel') }}</span>
        <t-radio-group v-model="form.mode" variant="default-filled" size="small" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.modeLabel')">
          <t-radio-button v-for="m in modeOptions" :key="m.value" :value="m.value">{{ m.label }}</t-radio-button>
        </t-radio-group>
      </div>
      <!-- 模式说明行：动作空间随选择切换，选"只优化图谱"时 2/8 立刻可见（设计文档 §5.2 ②） -->
      <p class="graph-evolution__mode-desc">{{ modeDescription }}</p>
      <div v-if="showsCoverageBar" class="graph-evolution__coverage">
        <div class="graph-evolution__coverage-head">
          <span>{{ t('knowledgeEditor.graphEvolution.coverageTitle') }}</span>
          <span class="graph-evolution__coverage-num">{{ coverage.proposableCount }} / {{ coverage.total }}</span>
        </div>
        <div class="graph-evolution__dim-bar">
          <div class="graph-evolution__dim-fill" :style="{ width: coverageWidth }" />
        </div>
        <div class="graph-evolution__ops">
          <t-tag
            v-for="op in coverage.items"
            :key="op.key"
            size="small"
            :theme="op.proposable ? 'primary' : 'default'"
            :variant="op.proposable ? 'light' : 'outline'"
            :title="op.label"
          >
            {{ op.op }}
          </t-tag>
        </div>
        <p class="graph-evolution__coverage-note">{{ t('knowledgeEditor.graphEvolution.coverageNote') }}</p>
      </div>

      <!-- 目标精度：一等公民，不折叠进"高级设置"（上游 P0-1 的教训） -->
      <div class="graph-evolution__row">
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.goalTarget') }}</span>
          <t-input-number v-model="form.goalTarget" size="small" theme="normal" :disabled="isLive" />
          <span class="graph-evolution__unit">%</span>
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.maxGenerations') }}</span>
          <t-input-number v-model="form.maxGenerations" size="small" theme="normal" :disabled="isLive" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.noImproveRounds') }}</span>
          <t-input-number v-model="form.noImproveRounds" size="small" theme="normal" :disabled="isLive" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.candidatesPerGeneration') }}</span>
          <t-input-number v-model="form.candidatesPerGeneration" size="small" theme="normal" :disabled="isLive" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.heldoutFraction') }}</span>
          <t-input-number v-model="form.heldoutFraction" size="small" theme="normal" :step="0.05" :disabled="isLive" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.maxMetricCalls') }}</span>
          <t-input-number v-model="form.maxMetricCalls" size="small" theme="normal" :disabled="isLive" />
        </div>
      </div>
      <p class="graph-evolution__clamp-note">{{ t('knowledgeEditor.graphEvolution.clampNote') }}</p>

      <template v-if="showAdvanced">
      <!-- 引擎旋钮：域全部来自 capabilities.knobs，前端不硬编范围 -->
      <div class="graph-evolution__row">
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobStrategy') }}</span>
          <t-select v-model="form.strategy" size="small" class="graph-evolution__select" :options="strategyOptions" :disabled="isLive" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobModel') }}</span>
          <t-select v-model="form.model" size="small" class="graph-evolution__select" :disabled="isLive || !modelOptionEnabled" :options="modelOptions" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobTopK') }}</span>
          <t-input-number v-model="form.topK" size="small" theme="normal" :min="knobMin('topK')" :max="knobMax('topK')" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.knobTopK')" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobMatchThreshold') }}</span>
          <t-input-number v-model="form.matchThreshold" size="small" theme="normal" :min="knobMin('matchThreshold')" :max="knobMax('matchThreshold')" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.knobMatchThreshold')" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobClarifyThreshold') }}</span>
          <t-input-number v-model="form.clarifyThreshold" size="small" theme="normal" :min="knobMin('clarifyThreshold')" :max="knobMax('clarifyThreshold')" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.knobClarifyThreshold')" />
        </div>
        <div class="graph-evolution__field">
          <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.knobAmbiguityMargin') }}</span>
          <t-input-number v-model="form.ambiguityMargin" size="small" theme="normal" :min="knobMin('ambiguityMargin')" :max="knobMax('ambiguityMargin')" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.knobAmbiguityMargin')" />
        </div>
      </div>

      <!-- 付费模型授权：默认关。前端开关只是把后端结构性拒绝显式化，不是前端守门 -->
      <div class="graph-evolution__field is-inline">
        <span class="graph-evolution__field-label">{{ t('knowledgeEditor.graphEvolution.allowPaidModel') }}</span>
        <t-switch v-model="form.allowPaidModel" size="small" :disabled="isLive" :aria-label="t('knowledgeEditor.graphEvolution.allowPaidModel')" @change="onPaidToggle" />
        <span class="graph-evolution__paid-state">{{ paidStateLabel }}</span>
      </div>
      <p v-if="form.allowPaidModel" class="graph-evolution__note is-warning">
        <t-icon name="error-circle" size="14px" />
        <span>{{ t('knowledgeEditor.graphEvolution.paidWarning', { models: paidModelList }) }}</span>
      </p>
      <p v-else class="graph-evolution__paid-free">{{ t('knowledgeEditor.graphEvolution.paidFreeNote') }}</p>
      </template>

      <!-- 成本预估：启动前必显示。不写精确"预计完成时间"，只写区间并注明依据 -->
      <div class="graph-evolution__cost">
        <p class="graph-evolution__cost-title">{{ t('knowledgeEditor.graphEvolution.costTitle') }}</p>
        <dl class="graph-evolution__cost-list">
          <div><dt>{{ t('knowledgeEditor.graphEvolution.costCalls') }}</dt><dd>{{ costCalls }}</dd></div>
          <div><dt>{{ t('knowledgeEditor.graphEvolution.costPerCall') }}</dt><dd>{{ t('knowledgeEditor.graphEvolution.costPerCallValue') }}</dd></div>
          <div><dt>{{ t('knowledgeEditor.graphEvolution.costEmbedding') }}</dt><dd>{{ costEmbedding }}</dd></div>
          <div><dt>{{ t('knowledgeEditor.graphEvolution.costDuration') }}</dt><dd>{{ t('knowledgeEditor.graphEvolution.costDurationValue') }}</dd></div>
          <div><dt>{{ t('knowledgeEditor.graphEvolution.costPaid') }}</dt><dd :class="{ 'is-danger': form.allowPaidModel }">{{ costPaid }}</dd></div>
        </dl>
        <p v-if="acceptedCostNote" class="graph-evolution__cost-note">{{ acceptedCostNote }}</p>
      </div>

      <template v-if="showAdvanced">
      <!-- 题库派生 -->
      <div class="graph-evolution__dataset">
        <div class="graph-evolution__dataset-bar">
          <t-button theme="default" size="small" :loading="deriving" :disabled="!canEdit || deriving || isLive" @click="onDerive">
            <template #icon><t-icon name="view-list" /></template>
            {{ t('knowledgeEditor.graphEvolution.deriveDataset') }}
          </t-button>
          <span v-if="dataset" class="graph-evolution__dataset-readout">
            {{ t('knowledgeEditor.graphEvolution.datasetCases', { n: dataset.caseCount }) }}
            <code :title="dataset.digest">{{ formatDigest(dataset.digest) }}</code>
            <t-button size="small" variant="text" @click="copyDigest">{{ t('knowledgeEditor.graphEvolution.copyDigest') }}</t-button>
          </span>
        </div>
        <div v-if="dataset" class="graph-evolution__dist">
          <div v-if="categoryEntries.length" class="graph-evolution__dist-group">
            <span class="graph-evolution__dist-label">{{ t('knowledgeEditor.graphEvolution.byCategory') }}</span>
            <t-tag v-for="e in categoryEntries" :key="'c' + e.k" size="small" variant="light">{{ e.k }}: {{ e.v }}</t-tag>
          </div>
          <div v-if="subcategoryEntries.length" class="graph-evolution__dist-group">
            <span class="graph-evolution__dist-label">{{ t('knowledgeEditor.graphEvolution.bySubcategory') }}</span>
            <t-tag v-for="e in subcategoryEntries" :key="'s' + e.k" size="small" variant="light">{{ e.k }}: {{ e.v }}</t-tag>
          </div>
        </div>
        <p v-if="!dataset" class="graph-evolution__empty">{{ t('knowledgeEditor.graphEvolution.datasetEmpty') }}</p>
        <p class="graph-evolution__note is-info">
          <t-icon name="info-circle" size="14px" />
          <span>{{ t('knowledgeEditor.graphEvolution.datasetNoAnnotation') }}</span>
        </p>
      </div>
      </template>

      <div class="graph-evolution__card-actions">
        <t-button
          theme="primary"
          size="small"
          :loading="starting"
          :disabled="!canEdit || starting || isLive || !capsLoaded"
          @click="confirmStart"
        >
          <template #icon><t-icon name="play" /></template>
          {{ t('knowledgeEditor.graphEvolution.startRun') }}
        </t-button>
      </div>
    </div>

    <!-- ============ 区2 本次运行（4 读数瓦片 + 代次竖排流） ============ -->
    <div class="graph-evolution__card">
      <p class="graph-evolution__section-title">
        {{ t('knowledgeEditor.graphEvolution.runTitle') }}
        <t-tag v-if="isLive" size="small" theme="primary" variant="light-outline">
          {{ t('knowledgeEditor.graphEvolution.runLive') }}
        </t-tag>
        <span class="graph-evolution__section-aside">{{ t('knowledgeEditor.graphEvolution.refreshSafe') }}</span>
      </p>

      <p v-if="!run" class="graph-evolution__empty">{{ t('knowledgeEditor.graphEvolution.runEmpty') }}</p>

      <template v-else>
        <div class="graph-evolution__metrics">
          <div v-for="m in metricTiles" :key="m.key" class="graph-evolution__metric">
            <t-tooltip :content="m.tip">
              <span class="graph-evolution__metric-value">{{ m.value }}</span>
            </t-tooltip>
            <span class="graph-evolution__metric-label">{{ m.label }}</span>
          </div>
        </div>

        <p v-if="run.message" class="graph-evolution__run-message">{{ run.message }}</p>

        <!-- 代次竖排流：dashed 边区分"过程记录"与"结论卡"（复刻质检页 __deep-item） -->
        <div v-if="flow.length" class="graph-evolution__flow">
          <template v-for="(item, i) in flow" :key="`${item.kind}-${item.gen}-${i}`">
            <!-- 换阶段桥接条：detail 是后端组装好的整句，逐字渲染 -->
            <div v-if="item.kind === 'stage_switch'" class="graph-evolution__bridge">
              <t-icon name="swap" size="14px" />
              <span>{{ item.detail || `${item.from} → ${item.to}` }}</span>
            </div>
            <div v-else class="graph-evolution__gen" :class="{ 'is-running': item.running }">
              <span class="graph-evolution__gen-no">{{ t('knowledgeEditor.graphEvolution.genNo', { n: item.gen }) }}</span>
              <t-tag size="small" variant="light">{{ item.stage || '—' }}</t-tag>
              <t-tag v-if="item.result" size="small" variant="light-outline">{{ item.result }}</t-tag>
              <span v-if="item.running" class="graph-evolution__spinner"><t-icon name="loading" /></span>
              <span class="graph-evolution__gen-stats">
                {{ t('knowledgeEditor.graphEvolution.genStats', {
                  proposed: item.proposed ?? '—',
                  measured: item.measuredAny ?? '—',
                  champion: formatPct(item.championStrictPct),
                }) }}
              </span>
            </div>
          </template>
        </div>
        <p v-else class="graph-evolution__empty">{{ t('knowledgeEditor.graphEvolution.flowEmpty') }}</p>

        <!-- #240 收敛轨迹：柱高 = 后端逐代 championStrictPct 的绝对刻度（0–100%，
             不做区间拉伸，拉伸会把小波动画成大跳变）；虚线 = 后端 baseline。
             柱色只编码「相对上一代的方向」，达标与否看后端 verdict，不在此判阈值。
             柱是 area 的直接子元素（不用 t-tooltip 包裹：包裹层会打断百分比高度解析），
             悬浮说明走原生 title；柱行与代次行同参 flex 配置，逐列对齐。 -->
        <div v-if="convergence.length > 1" class="graph-evolution__trend">
          <p class="graph-evolution__trend-head">
            <span class="graph-evolution__trend-title">{{ t('knowledgeEditor.graphEvolution.convergenceTitle') }}</span>
            <span v-if="trendBaselineStyle" class="graph-evolution__trend-baseline">
              <i class="graph-evolution__trend-dash" aria-hidden="true" />
              {{ t('knowledgeEditor.graphEvolution.convergenceBaseline') }} {{ formatPct(baselinePct) }}
            </span>
          </p>
          <div class="graph-evolution__trend-area">
            <div
              v-if="trendBaselineStyle"
              class="graph-evolution__trend-line"
              :style="trendBaselineStyle"
              aria-hidden="true"
            />
            <div
              v-for="p in convergence"
              :key="'tr' + p.gen"
              class="graph-evolution__trend-bar"
              :class="trendBarClass(p.deltaVsPrev)"
              :style="{ height: trendBarHeight(p.pct) }"
              :title="trendTip(p)"
              :aria-label="trendTip(p)"
            />
          </div>
          <div class="graph-evolution__trend-gens">
            <span v-for="p in convergence" :key="'tg' + p.gen" class="graph-evolution__trend-gen">{{ p.gen }}</span>
          </div>
          <p class="graph-evolution__trend-note">{{ t('knowledgeEditor.graphEvolution.convergenceHint') }}</p>
        </div>

        <p v-if="run.truncated" class="graph-evolution__note is-warning">
          <t-icon name="error-circle" size="14px" />
          <span>{{ t('knowledgeEditor.graphEvolution.truncatedNote') }}</span>
        </p>
      </template>
    </div>

    <!-- ============ 区3 候选与门禁判定（证据主体） ============ -->
    <div class="graph-evolution__card">
      <p class="graph-evolution__section-title">
        {{ t('knowledgeEditor.graphEvolution.candidatesTitle') }}
        <t-tag size="small" variant="light">{{ candidateRows.length }}</t-tag>
        <t-radio-group v-model="candidateSort" size="small" variant="default-filled" class="graph-evolution__sort">
          <t-radio-button value="gen">{{ t('knowledgeEditor.graphEvolution.sortByGen') }}</t-radio-button>
          <t-radio-button value="delta">{{ t('knowledgeEditor.graphEvolution.sortByDelta') }}</t-radio-button>
        </t-radio-group>
      </p>
      <t-table
        v-if="candidateRows.length"
        row-key="branchId"
        size="small"
        :data="candidateRows"
        :columns="candidateColumns"
        :row-class-name="candidateRowClass"
        :pagination="{ defaultCurrent: 1, defaultPageSize: 20, total: candidateRows.length }"
        :hover="true"
      >
        <template #verdict="{ row }">
          <t-tag size="small" :theme="verdictTone(row.verdict)" variant="light">{{ row.verdict || '—' }}</t-tag>
        </template>
        <template #deltaVsBaseline="{ row }">
          <!-- #241 量级条：宽度 = |Δ| 占本轮最大 |Δ| 的比例，颜色 = 符号（deltaClass）。
               条只表达「相对其他候选的大小」，不表达「够不够好」——后者是后端 verdict。 -->
          <span class="graph-evolution__cand-delta" :class="deltaClass(row.deltaVsBaseline)">
            <span class="graph-evolution__cand-delta-num">{{ formatDelta(row.deltaVsBaseline) }}</span>
            <span v-if="maxAbsDelta" class="graph-evolution__cand-bar" aria-hidden="true">
              <i class="graph-evolution__cand-bar-fill" :style="{ width: magWidth(row.deltaVsBaseline, maxAbsDelta) }" />
            </span>
          </span>
        </template>
        <template #strictPct="{ row }">{{ formatPct(row.strictPct) }}</template>
        <template #fixedBroken="{ row }">
          {{ row.fixed ?? '—' }} / {{ row.broken ?? '—' }}
        </template>
        <template #votes="{ row }">
          <span class="graph-evolution__cand-votes">
            <span class="graph-evolution__cand-votes-num">{{ row.votes ?? '—' }}</span>
            <span v-if="maxVotes" class="graph-evolution__cand-bar" aria-hidden="true">
              <i class="graph-evolution__cand-bar-fill is-neutral" :style="{ width: magWidth(row.votes, maxVotes) }" />
            </span>
          </span>
        </template>
      </t-table>
      <p v-else class="graph-evolution__empty">{{ t('knowledgeEditor.graphEvolution.candidatesEmpty') }}</p>
      <!-- 被拒候选保留并显示后端原因；投票摘要口径说明（存的是摘要不是三份原始响应） -->
      <p class="graph-evolution__vote-note">{{ t('knowledgeEditor.graphEvolution.voteNote') }}</p>
    </div>

    <!-- ============ 区4 结论与采纳（上限 / 未覆盖 / 采纳链） ============ -->
    <div class="graph-evolution__card">
      <p class="graph-evolution__section-title">{{ t('knowledgeEditor.graphEvolution.conclusionTitle') }}</p>

      <p v-if="!hasEvidence" class="graph-evolution__empty">{{ emptyConclusionText }}</p>

      <template v-else>
        <!-- 运行摘要：headline / details[] / stopExplain 全部逐字渲染后端串 -->
        <div v-if="summary" class="graph-evolution__summary">
          <p class="graph-evolution__headline">{{ summary.headline }}</p>
          <p class="graph-evolution__stop">
            <t-tag size="small" :theme="stopReasonTone(summary.stopReason)" variant="light">{{ summary.stopReason }}</t-tag>
            <span>{{ summary.stopExplain }}</span>
          </p>
          <ul class="graph-evolution__details">
            <li v-for="(d, i) in summary.details" :key="'d' + i">{{ d }}</li>
          </ul>
        </div>

        <div class="graph-evolution__two-col">
          <!-- 上限：单模式判不可达，joint 不判（动作空间是并集，单模式界严重低估） -->
          <div class="graph-evolution__col">
            <p class="graph-evolution__col-title">{{ t('knowledgeEditor.graphEvolution.ceilingTitle') }}</p>
            <p class="graph-evolution__ceiling">
              <t-tag size="small" :theme="ceiling.tone" variant="light">{{ ceiling.basis }}</t-tag>
              <span class="graph-evolution__ceiling-pct">{{ formatPct(ceiling.pct) }}</span>
            </p>
            <p v-if="ceiling.why" class="graph-evolution__why">{{ ceiling.why }}</p>
            <p v-if="ceiling.showUnreachable" class="graph-evolution__note is-warning">
              <t-icon name="error-circle" size="14px" />
              <span>{{ t('knowledgeEditor.graphEvolution.unreachableNote', { target: goalTargetDisplay }) }}</span>
            </p>
            <p v-if="ceiling.jointCaveat" class="graph-evolution__note is-info">
              <t-icon name="info-circle" size="14px" />
              <span>{{ t('knowledgeEditor.graphEvolution.jointCeilingCaveat') }}</span>
            </p>
          </div>

          <!-- 诚实未覆盖：上游 P0-3 的正面解药，常驻显示 -->
          <div class="graph-evolution__col">
            <p class="graph-evolution__col-title">
              {{ t('knowledgeEditor.graphEvolution.unproposableTitle') }}
              <t-tag size="small" variant="light">{{ unproposableGroups.length }}</t-tag>
            </p>
            <ul v-if="unproposableGroups.length" class="graph-evolution__unproposable">
              <li v-for="g in unproposableGroups" :key="g.reason">
                <span class="graph-evolution__unproposable-reason">{{ g.reason }}</span>
                <span class="graph-evolution__unproposable-count">
                  {{ t('knowledgeEditor.graphEvolution.unproposableCases', { n: g.caseCount }) }}
                </span>
                <span v-if="g.actions.length" class="graph-evolution__unproposable-actions">{{ g.actions.join(', ') }}</span>
              </li>
            </ul>
            <p v-else class="graph-evolution__empty">{{ t('knowledgeEditor.graphEvolution.unproposableEmpty') }}</p>
            <p class="graph-evolution__why">{{ t('knowledgeEditor.graphEvolution.unproposableNote') }}</p>
          </div>
        </div>

        <!-- 采纳链：四段，②写路径门禁未实现 → 恒停 pending_external_gates -->
        <div class="graph-evolution__chain">
          <p class="graph-evolution__col-title">{{ t('knowledgeEditor.graphEvolution.chainTitle') }}</p>
          <ul class="graph-evolution__chain-list">
            <li v-for="(seg, i) in chain" :key="seg.key" :class="`is-${seg.state}`">
              <span class="graph-evolution__chain-no">{{ i + 1 }}</span>
              <t-icon :name="chainIcon(seg.state)" size="14px" />
              <span class="graph-evolution__chain-label">{{ chainLabel(seg.key) }}</span>
              <span class="graph-evolution__chain-state">{{ chainStateLabel(seg.state) }}</span>
            </li>
          </ul>
          <p class="graph-evolution__note is-warning">
            <t-icon name="error-circle" size="14px" />
            <span>{{ t('knowledgeEditor.graphEvolution.noAdoptAction') }}</span>
          </p>
          <p class="graph-evolution__safety">{{ t('knowledgeEditor.graphEvolution.safetyLine') }}</p>
        </div>
      </template>
    </div>

    <!-- 打分器身份声明（页脚一行）：我方 scorer 就是生产引擎本身，不需要对照区 -->
    <p class="graph-evolution__footer">{{ t('knowledgeEditor.graphEvolution.scorerIdentity') }}</p>

    <div v-if="error" class="graph-evolution__error">
      <t-icon name="error-circle" size="16px" />
      <span>{{ error }}</span>
      <t-button size="small" variant="text" @click="reload">{{ t('knowledgeEditor.graphEvolution.retry') }}</t-button>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 图谱进化工作台 Tab（#213）。
 *
 * 五条结构性约束，改这个文件前先读：
 *
 *  1. 没有"采纳"按钮。侧车保证 run.adoption 恒 null，可达最高判定是
 *     statistically_adoptable——统计上可采纳 ≠ 已采纳。终点动作只有"导出证据包"。
 *     写路径门禁（schema 校验/重复性/生产复核）是 P1-b，落地前不得出现任何写动作。
 *  2. 不判阈值。verdict / stopExplain / headline / details 一律逐字渲染后端串，
 *     前端不建 stopReason→中文映射表，不写 `if (net >= 2)`（报告 §2.1 明令）。
 *  3. 不复制域。旋钮范围、8 个图谱动作、可提案算子、付费模型清单全部来自
 *     GET evolve-capabilities（#205 大小写漂移的教训）。
 *  4. 不碰 SSE。run 生命周期 == 侧车的 SSE 连接，连接由 Go goroutine 持有，
 *     这里只 poll evolve-task/{taskId}，所以刷新页面不停 run。
 *  5. 如实披露 memory_only：P0 运行记录在服务内存，应用重启即清空。
 *
 * 视觉与 GraphQualityTab.vue 同构（BEM graph-evolution__*、scoped less、全令牌、
 * tabular-nums），暗色模式靠令牌自动适配，不写任何 dark 分支。
 */
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { MessagePlugin, DialogPlugin } from 'tdesign-vue-next';
import {
  deriveEvolveDataset,
  fetchEvolveCapabilities,
  listEvolveRuns,
  pollEvolveRun,
  startEvolveRun,
  stopEvolveRun,
  type EvolveCapabilities,
  type EvolveDataset,
  type EvolveRunListItem,
  type EvolveRunState,
} from '@/api/graph-builder/evolution';
import {
  adoptionChainState,
  evidenceSummary,
  evolutionNextStep,
  formatBudget,
  formatDelta,
  formatDigest,
  formatPct,
  graphActionCoverage,
  groupUnproposable,
  magnitudePct,
  reasonContinuity,
  resolveCeiling,
  runStatusTone,
  shapeCandidateRows,
  shapeConvergence,
  shapeGenerationFlow,
  stopReasonTone,
  verdictTone,
  type CandidateRow,
  type ChainState,
  type ConvergencePoint,
  type NextStatus,
} from './evolution/evolutionModel';

const props = defineProps<{ knowledgeBaseId: string; canEdit?: boolean }>();
const { t } = useI18n();

const kbId = computed(() => props.knowledgeBaseId);
const canEdit = computed(() => props.canEdit !== false);

/* ------------------------------------------------------------------ state */
const caps = ref<EvolveCapabilities | null>(null);
const capsLoaded = ref(false);
const dataset = ref<EvolveDataset | null>(null);
const run = ref<EvolveRunState | null>(null);
const runs = ref<EvolveRunListItem[]>([]);
const selectedTaskId = ref('');
const error = ref('');
const deriving = ref(false);
const starting = ref(false);
/** 引擎旋钮 / 付费授权 / 题库派生默认折叠：启动前常改的只有模式、目标与预算 */
const showAdvanced = ref(false);
const stopping = ref(false);
const exporting = ref(false);
const candidateSort = ref<'gen' | 'delta'>('gen');

const form = ref({
  mode: 'joint' as string,
  goalTarget: 80,
  maxGenerations: 6,
  noImproveRounds: 2,
  candidatesPerGeneration: 4,
  heldoutFraction: 0.3,
  maxMetricCalls: 300,
  strategy: 'hybrid' as string,
  model: 'off' as string,
  topK: 5 as number | undefined,
  matchThreshold: 55 as number | undefined,
  clarifyThreshold: 40 as number | undefined,
  ambiguityMargin: 10 as number | undefined,
  allowPaidModel: false,
});

/* ------------------------------------------------------------- derived */
const isLive = computed(() => !!run.value && (run.value.status === 'running' || run.value.status === 'deriving'));
const hasEvidence = computed(() => !!run.value?.evidence || (!!run.value && run.value.stage === 'terminal'));
const coverage = computed(() => graphActionCoverage(caps.value));
const coverageWidth = computed(() =>
  coverage.value.total ? `${Math.round((coverage.value.proposableCount / coverage.value.total) * 100)}%` : '0%',
);
const flow = computed(() => shapeGenerationFlow(run.value?.generations, run.value?.stage_switches));
const candidateRows = computed(() => shapeCandidateRows(run.value?.candidates, candidateSort.value));
const summary = computed(() => evidenceSummary(run.value?.evidence));
const pendingCount = computed(() => run.value?.evidence?.run?.adoptableCandidates?.length ?? 0);
const chain = computed(() => adoptionChainState(pendingCount.value > 0));
const unproposableGroups = computed(() =>
  groupUnproposable(run.value?.evidence?.run?.unproposable ?? run.value?.unproposable),
);
const ceiling = computed(() =>
  resolveCeiling({
    mode: run.value?.mode ?? form.value.mode,
    goalUnreachable: run.value?.evidence?.run?.goalUnreachable ?? false,
    ceiling: run.value?.baseline?.goalProgress?.ceiling ?? null,
  }),
);
const goalTargetDisplay = computed(() => {
  const fromRun = (run.value?.options as { goal?: { target?: number } } | undefined)?.goal?.target;
  return typeof fromRun === 'number' ? fromRun : form.value.goalTarget;
});

/* ------------------------------------------------- #240 收敛轨迹（代次流可视化）
 * 柱高 = 后端逐代 championStrictPct 的绝对刻度（0–100%），不做区间拉伸——
 * 拉伸会把 25%→27% 画成"翻倍"，是可视化说谎。虚线 = 后端 baseline。
 * 柱色只编码「相对上一代的方向」（deltaClass 按符号），不判达标、不判阈值。 */
const convergence = computed(() => shapeConvergence(flow.value));
const baselinePct = computed(() => {
  const v = run.value?.baseline?.strictPct ?? run.value?.evidence?.run?.baseline?.strictPct ?? null;
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
});
const clampPct = (v: number) => Math.min(100, Math.max(0, v));
const trendBarHeight = (pct: number) => `${clampPct(pct)}%`;
const trendBaselineStyle = computed(() =>
  baselinePct.value == null ? null : { bottom: `${clampPct(baselinePct.value)}%` },
);
/** 轨迹条的 tooltip：代次用既有 genNo 键，数值用 formatPct/formatDelta（locale 中立）。 */
const trendTip = (p: ConvergencePoint) => {
  const d = p.deltaVsPrev == null ? '' : ` (${formatDelta(p.deltaVsPrev)})`;
  return `${t('knowledgeEditor.graphEvolution.genNo', { n: p.gen })} · ${formatPct(p.pct)}${d}`;
};
/**
 * 轨迹柱色 = 相对「上一代」的方向。与 deltaClass 同一纪律：只看算术差的符号，
 * 不看幅度、不与目标比较、不判达标（达标与否是后端 verdict 的事）。
 * 首代没有上一代 → is-flat（中性），不假装它涨或跌。
 */
const trendBarClass = (deltaVsPrev: number | null) => {
  if (deltaVsPrev == null) return 'is-flat';
  if (deltaVsPrev > 0) return 'is-up';
  if (deltaVsPrev < 0) return 'is-down';
  return 'is-flat';
};

/* --------------------------------------------- #241 候选表量级条与同原因续行 */
/** 归一化基准：本轮 |Δ| / 票数的最大值。全 0 或缺失 → null，条整列不渲染（不画假条）。 */
const maxAbsDelta = computed(() => {
  let m = 0;
  for (const r of candidateRows.value) {
    const v = r.deltaVsBaseline;
    if (typeof v === 'number' && Number.isFinite(v)) m = Math.max(m, Math.abs(v));
  }
  return m > 0 ? m : null;
});
const maxVotes = computed(() => {
  let m = 0;
  for (const r of candidateRows.value) {
    const v = r.votes;
    if (typeof v === 'number' && Number.isFinite(v)) m = Math.max(m, v);
  }
  return m > 0 ? m : null;
});
const magWidth = (v: number | null, max: number | null) => `${magnitudePct(v, max).toFixed(1)}%`;

/**
 * 续行标记按 branchId 建索引而不是按 rowIndex 取用：表格带分页，rowIndex 每页
 * 从 0 重数，按序号取会把第 2 页首行误判成第 1 页末行的续行。branchId 是 row-key，
 * 天然唯一且与排序/分页无关。
 *
 * 同时给出 is-reason-lead（本行的下一行与本行同 reason）：CSS 无法选中「前一个
 * 兄弟」，所以组内分隔线要画在**前一行**上（lead 行的 border-bottom 透明），
 * 而不是画在续行上。按 delta 排序时同 reason 不再相邻，分组自然断开——这是
 * 期望行为：分组只对「当前呈现顺序里确实相邻的同因候选」成立。
 */
const rowGroupClass = computed(() => {
  const rows = candidateRows.value;
  const cont = reasonContinuity(rows);
  const map = new Map<string, string>();
  rows.forEach((r, i) => {
    const cls: string[] = [];
    if (cont[i]) cls.push('is-reason-cont');
    if (cont[i + 1]) cls.push('is-reason-lead');
    map.set(r.branchId, cls.join(' '));
  });
  return map;
});
/** 行类名：verdict 色轨（左 3px，只归类颜色不改判定）+ 同 reason 分组。 */
const candidateRowClass = ({ row }: { row: CandidateRow }) => {
  const tone = verdictTone(row.verdict);
  const rail = tone === 'success' ? 'is-adoptable' : tone === 'danger' ? 'is-regressed' : '';
  return ['graph-evolution__cand-row', rail, rowGroupClass.value.get(row.branchId) ?? '']
    .filter(Boolean)
    .join(' ');
};

/** 基线是否仍对应当前草稿图谱：digest 是绑定，变了就不可比（须重测）。 */
const baselineCurrent = computed(() => {
  if (!run.value?.dataset_digest || !dataset.value?.digest) return true;
  return run.value.dataset_digest === dataset.value.digest;
});

const nextStep = computed(() =>
  evolutionNextStep({
    running: isLive.value,
    hasDataset: !!dataset.value,
    hasBaseline: !!run.value?.baseline,
    baselineCurrent: baselineCurrent.value,
    pendingCount: pendingCount.value,
  }),
);

/** 决策卡文案：全部静态 key，便于 localeKeyAudit 识别（不用拼接键）。 */
const NEXT_TEXT: Record<NextStatus, { labelKey: string; hintKey: string }> = {
  running: {
    labelKey: 'knowledgeEditor.graphEvolution.nextRunningLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextRunningHint',
  },
  noDataset: {
    labelKey: 'knowledgeEditor.graphEvolution.nextNoDatasetLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextNoDatasetHint',
  },
  noBaseline: {
    labelKey: 'knowledgeEditor.graphEvolution.nextNoBaselineLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextNoBaselineHint',
  },
  staleBaseline: {
    labelKey: 'knowledgeEditor.graphEvolution.nextStaleLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextStaleHint',
  },
  pending: {
    labelKey: 'knowledgeEditor.graphEvolution.nextPendingLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextPendingHint',
  },
  idle: {
    labelKey: 'knowledgeEditor.graphEvolution.nextIdleLabel',
    hintKey: 'knowledgeEditor.graphEvolution.nextIdleHint',
  },
};
const nextStepText = computed(() => {
  const k = NEXT_TEXT[nextStep.value.status];
  return { label: t(k.labelKey), hint: t(k.hintKey) };
});

/* ------------------------------------------------- 域：全部来自 capabilities */
const modeOptions = computed(() => {
  const modes = caps.value?.modes ?? {};
  const labels: Record<string, string> = {
    engine: t('knowledgeEditor.graphEvolution.modeEngine'),
    graph: t('knowledgeEditor.graphEvolution.modeGraph'),
    joint: t('knowledgeEditor.graphEvolution.modeJoint'),
  };
  const known = Object.keys(modes).map((m) => ({ value: m, label: labels[m] ?? m }));
  // capabilities 未加载时给三个后端词汇占位，保证 radio 组不空
  return known.length
    ? known
    : [
        { value: 'engine', label: labels.engine },
        { value: 'graph', label: labels.graph },
        { value: 'joint', label: labels.joint },
      ];
});

const showsCoverageBar = computed(() => form.value.mode === 'graph' || form.value.mode === 'joint');

const modeDescription = computed(() => {
  const knobs = Object.keys(caps.value?.knobs ?? {}).length;
  const stages = caps.value?.modes?.[form.value.mode]?.stages ?? [];
  if (form.value.mode === 'engine') {
    return t('knowledgeEditor.graphEvolution.modeEngineDesc', { n: knobs, stages: stages.join(' → ') });
  }
  if (form.value.mode === 'graph') {
    return t('knowledgeEditor.graphEvolution.modeGraphDesc', {
      p: coverage.value.proposableCount,
      total: coverage.value.total,
      stages: stages.join(' → '),
    });
  }
  return t('knowledgeEditor.graphEvolution.modeJointDesc', {
    p: coverage.value.proposableCount,
    total: coverage.value.total,
    n: knobs,
    stages: stages.join(' → '),
  });
});

const strategyOptions = computed(() => {
  const values = caps.value?.knobs?.strategy?.values ?? ['rules', 'semantic', 'hybrid'];
  return values.map((v) => ({ label: v, value: v }));
});

const paidModels = computed(() => caps.value?.paidModels ?? []);
const paidModelList = computed(() => paidModels.value.join(' / ') || '—');
const modelOptions = computed(() => {
  const values = caps.value?.knobs?.model?.values ?? ['off'];
  return values.map((v) => ({
    label: paidModels.value.includes(v) ? `${v} (${t('knowledgeEditor.graphEvolution.paidTag')})` : v,
    value: v,
    // 未授权付费时，付费档位不可选（后端 applyEngineProposal 也会结构性拒绝）
    disabled: paidModels.value.includes(v) && !form.value.allowPaidModel,
  }));
});
const modelOptionEnabled = computed(() => (caps.value?.knobs?.model?.values?.length ?? 0) > 0);
const paidStateLabel = computed(() =>
  form.value.allowPaidModel
    ? t('knowledgeEditor.graphEvolution.paidOn', { model: form.value.model })
    : t('knowledgeEditor.graphEvolution.paidOff', { model: form.value.model }),
);

const knobMin = (k: string) => caps.value?.knobs?.[k]?.min;
const knobMax = (k: string) => caps.value?.knobs?.[k]?.max;

/**
 * 题库分布：优先用刚派生的 dataset，刷新后 dataset 为 null，则回落到 run 快照里
 * 后端逐字存的 dataset_by_category / dataset_by_subcategory（Go 侧 snake_case）。
 * 两处都可能缺，缺就给空数组，模板靠 v-if 不渲染分组，不猜也不补默认值。
 */
const toEntries = (rec: Record<string, number> | null | undefined): Array<{ k: string; v: number }> =>
  rec ? Object.entries(rec).map(([k, v]) => ({ k, v })) : [];

const categoryEntries = computed(() =>
  toEntries(dataset.value?.byCategory ?? run.value?.dataset_by_category),
);
const subcategoryEntries = computed(() =>
  toEntries(dataset.value?.bySubcategory ?? run.value?.dataset_by_subcategory),
);

/* ------------------------------------------------------------- 成本预估 */
const datasetCases = computed(() => dataset.value?.caseCount ?? run.value?.dataset_cases ?? 0);
const costCalls = computed(() => {
  if (!datasetCases.value) return t('knowledgeEditor.graphEvolution.costCallsUnknown');
  return t('knowledgeEditor.graphEvolution.costCallsValue', {
    votes: form.value.maxMetricCalls,
    cases: datasetCases.value,
    upper: form.value.maxMetricCalls * datasetCases.value,
  });
});
const costEmbedding = computed(() =>
  form.value.strategy === 'rules'
    ? t('knowledgeEditor.graphEvolution.costEmbeddingNone')
    : t('knowledgeEditor.graphEvolution.costEmbeddingYes', { strategy: form.value.strategy }),
);
const costPaid = computed(() =>
  form.value.allowPaidModel
    ? t('knowledgeEditor.graphEvolution.costPaidYes', { model: form.value.model })
    : t('knowledgeEditor.graphEvolution.costPaidNo'),
);
const acceptedCostNote = computed(() => {
  const ce = run.value?.accepted?.costEstimate;
  return ce?.note ? String(ce.note) : '';
});

/* ------------------------------------------------------- 4 读数瓦片 */
const metricTiles = computed(() => {
  const r = run.value;
  const ev = r?.evidence?.run;
  const baseline = r?.baseline?.strictPct ?? ev?.baseline?.strictPct ?? null;
  const champion = ev?.champion?.strictPct ?? null;
  const delta = ev?.champion?.deltaVsBaseline ?? null;
  const budget = r?.budget ?? r?.accepted?.budget ?? null;
  const max = r?.accepted?.budget?.maxMetricCalls ?? form.value.maxMetricCalls;
  const split = r?.accepted?.split;
  return [
    {
      key: 'delta',
      value: champion == null ? formatPct(baseline) : `${formatPct(baseline)} → ${formatPct(champion)} (${formatDelta(delta)})`,
      label: t('knowledgeEditor.graphEvolution.mBaselineChampion'),
      tip: t('knowledgeEditor.graphEvolution.mBaselineChampionTip'),
    },
    {
      key: 'gens',
      value: String(ev?.generations ?? r?.generations?.filter((g) => g.phase === 'selected').length ?? 0),
      label: t('knowledgeEditor.graphEvolution.mGenerations'),
      tip: split
        ? t('knowledgeEditor.graphEvolution.mGenerationsTipSplit', { train: split.train ?? 0, heldout: split.heldout ?? 0 })
        : t('knowledgeEditor.graphEvolution.mGenerationsTip'),
    },
    {
      key: 'budget',
      value: formatBudget(budget?.calls, max),
      label: t('knowledgeEditor.graphEvolution.mBudget'),
      tip: t('knowledgeEditor.graphEvolution.mBudgetTip'),
    },
    {
      key: 'adoptable',
      value: String(pendingCount.value),
      label: t('knowledgeEditor.graphEvolution.mAdoptable'),
      tip: t('knowledgeEditor.graphEvolution.mAdoptableTip'),
    },
  ];
});

const candidateColumns = computed(() => [
  { colKey: 'gen', title: t('knowledgeEditor.graphEvolution.colGen'), width: 70 },
  { colKey: 'channel', title: t('knowledgeEditor.graphEvolution.colChannel'), width: 90, ellipsis: true },
  { colKey: 'armKey', title: t('knowledgeEditor.graphEvolution.colArm'), width: 150, ellipsis: true },
  { colKey: 'verdict', title: t('knowledgeEditor.graphEvolution.colVerdict'), width: 170 },
  { colKey: 'strictPct', title: t('knowledgeEditor.graphEvolution.colStrict'), width: 90 },
  { colKey: 'deltaVsBaseline', title: t('knowledgeEditor.graphEvolution.colDelta'), width: 100 },
  { colKey: 'fixedBroken', title: t('knowledgeEditor.graphEvolution.colFixedBroken'), width: 90 },
  { colKey: 'votes', title: t('knowledgeEditor.graphEvolution.colVotes'), width: 70 },
  { colKey: 'reason', title: t('knowledgeEditor.graphEvolution.colReason'), ellipsis: true },
]);

const deltaClass = (v: number | null) => {
  if (v == null) return '';
  if (v > 0) return 'is-good';
  if (v < 0) return 'is-bad';
  return '';
};

const historyOptions = computed(() =>
  runs.value.map((r) => ({
    label: `${r.started_at?.slice(5, 16).replace('T', ' ') || r.task_id.slice(0, 8)} · ${r.mode} · ${r.status}`,
    value: r.task_id,
  })),
);

const emptyConclusionText = computed(() => {
  if (!run.value) return t('knowledgeEditor.graphEvolution.conclusionEmptyNever');
  if (isLive.value) return t('knowledgeEditor.graphEvolution.conclusionEmptyRunning');
  const reason = run.value.stop_reason;
  if (reason === 'metric_budget') return t('knowledgeEditor.graphEvolution.conclusionEmptyBudget');
  if (reason === 'baseline_invalid') return t('knowledgeEditor.graphEvolution.conclusionEmptyBaselineInvalid');
  if (reason === 'stages_exhausted') return t('knowledgeEditor.graphEvolution.conclusionEmptyExhausted');
  return t('knowledgeEditor.graphEvolution.conclusionEmptyGeneric');
});

/**
 * 采纳链四段名。写成静态 t() 调用而不是键名表 + t(变量)：localeKeyAudit 靠正则
 * 扫源码里的字面量键，t(变量) 扫不到，会被判成"未被引用"而在剪枝时删除。
 */
const chainLabel = (key: 'stable' | 'externalGates' | 'confirmation' | 'humanAuth') => {
  if (key === 'stable') return t('knowledgeEditor.graphEvolution.chainStable');
  if (key === 'externalGates') return t('knowledgeEditor.graphEvolution.chainExternalGates');
  if (key === 'confirmation') return t('knowledgeEditor.graphEvolution.chainConfirmation');
  return t('knowledgeEditor.graphEvolution.chainHumanAuth');
};
const chainStateLabel = (state: ChainState) => {
  if (state === 'passed') return t('knowledgeEditor.graphEvolution.chainStatePassed');
  if (state === 'blocked') return t('knowledgeEditor.graphEvolution.chainStateBlocked');
  if (state === 'waiting') return t('knowledgeEditor.graphEvolution.chainStateWaiting');
  return t('knowledgeEditor.graphEvolution.chainStateNotRun');
};
const chainIcon = (state: ChainState) => {
  if (state === 'passed') return 'check-circle';
  if (state === 'blocked') return 'error-circle';
  if (state === 'waiting') return 'time';
  return 'minus-circle';
};

/* ---------------------------------------------------------------- actions */
const loadCapabilities = async () => {
  try {
    caps.value = await fetchEvolveCapabilities(kbId.value);
    capsLoaded.value = true;
    const d = caps.value.defaults;
    if (d?.loop) {
      form.value.maxGenerations = d.loop.maxGenerations ?? form.value.maxGenerations;
      form.value.noImproveRounds = d.loop.noImproveRounds ?? form.value.noImproveRounds;
      form.value.candidatesPerGeneration = d.loop.candidatesPerGeneration ?? form.value.candidatesPerGeneration;
      form.value.heldoutFraction = d.loop.heldoutFraction ?? form.value.heldoutFraction;
      form.value.maxMetricCalls = d.loop.budget?.maxMetricCalls ?? form.value.maxMetricCalls;
    }
    form.value.allowPaidModel = d?.scorer?.allowPaidModel ?? false;
  } catch (e) {
    capsLoaded.value = false;
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.capsFailed');
  }
};

const onDerive = async () => {
  if (!kbId.value || deriving.value || !canEdit.value) return;
  deriving.value = true;
  error.value = '';
  try {
    dataset.value = await deriveEvolveDataset(kbId.value);
    MessagePlugin.success(t('knowledgeEditor.graphEvolution.deriveDone', { n: dataset.value.caseCount }));
  } catch (e) {
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.deriveFailed');
    MessagePlugin.error(error.value);
  } finally {
    deriving.value = false;
  }
};

const copyDigest = async () => {
  const d = dataset.value?.digest;
  if (!d) return;
  try {
    await navigator.clipboard.writeText(d);
    MessagePlugin.success(t('knowledgeEditor.graphEvolution.digestCopied'));
  } catch {
    MessagePlugin.warning(d);
  }
};

const onPaidToggle = (v: boolean | unknown) => {
  if (!v) return;
  // 危险色二次确认：付费档会产生真实模型调用费用
  const dialog = DialogPlugin.confirm({
    header: t('knowledgeEditor.graphEvolution.paidConfirmTitle'),
    body: t('knowledgeEditor.graphEvolution.paidConfirmBody', { models: paidModelList.value }),
    confirmBtn: t('knowledgeEditor.graphEvolution.paidConfirmOk'),
    cancelBtn: t('common.cancel'),
    theme: 'warning',
    onConfirm: () => {
      dialog.destroy();
    },
    onClose: () => {
      form.value.allowPaidModel = false;
      dialog.destroy();
    },
    onCancel: () => {
      form.value.allowPaidModel = false;
      dialog.destroy();
    },
  });
};

const doStart = async () => {
  if (!kbId.value || starting.value) return;
  starting.value = true;
  error.value = '';
  try {
    const f = form.value;
    const policy: Record<string, unknown> = { strategy: f.strategy, model: f.model };
    if (typeof f.topK === 'number') policy.topK = f.topK;
    if (typeof f.matchThreshold === 'number') policy.matchThreshold = f.matchThreshold;
    if (typeof f.clarifyThreshold === 'number') policy.clarifyThreshold = f.clarifyThreshold;
    if (typeof f.ambiguityMargin === 'number') policy.ambiguityMargin = f.ambiguityMargin;
    const started = await startEvolveRun(kbId.value, {
      mode: f.mode,
      goal: { target: f.goalTarget },
      policy,
      maxGenerations: f.maxGenerations,
      noImproveRounds: f.noImproveRounds,
      candidatesPerGeneration: f.candidatesPerGeneration,
      heldoutFraction: f.heldoutFraction,
      budget: { maxMetricCalls: f.maxMetricCalls },
      allowPaidModel: f.allowPaidModel,
      // 绑定派生时的 digest：图谱若已变，Go 拒绝启动而不是静默测另一套题
      ...(dataset.value ? { datasetDigest: dataset.value.digest } : {}),
    });
    selectedTaskId.value = started.task_id;
    run.value = null;
    await pollOnce(true);
    startPolling();
    await loadRuns();
    MessagePlugin.success(t('knowledgeEditor.graphEvolution.startDone', { n: started.dataset_cases }));
  } catch (e) {
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.startFailed');
    MessagePlugin.error(error.value);
  } finally {
    starting.value = false;
  }
};

const confirmStart = () => {
  const dialog = DialogPlugin.confirm({
    header: t('knowledgeEditor.graphEvolution.startConfirmTitle'),
    body: t('knowledgeEditor.graphEvolution.startConfirmBody', {
      mode: form.value.mode,
      votes: form.value.maxMetricCalls,
      cases: datasetCases.value || '—',
    }),
    confirmBtn: t('knowledgeEditor.graphEvolution.startRun'),
    cancelBtn: t('common.cancel'),
    onConfirm: () => {
      dialog.destroy();
      void doStart();
    },
    onCancel: () => dialog.destroy(),
    onClose: () => dialog.destroy(),
  });
};

const onStop = async () => {
  const taskId = run.value?.task_id;
  if (!kbId.value || !taskId || stopping.value) return;
  stopping.value = true;
  try {
    await stopEvolveRun(kbId.value, taskId);
    await pollOnce(true);
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.stopFailed'));
  } finally {
    stopping.value = false;
  }
};

const onExport = async () => {
  const taskId = run.value?.task_id;
  if (!kbId.value || !taskId || exporting.value) return;
  exporting.value = true;
  try {
    const full = await pollEvolveRun(kbId.value, taskId, true);
    const blob = new Blob([JSON.stringify(full, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `evolution-${full.run_id || full.task_id}-${full.mode}.json`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.exportFailed'));
  } finally {
    exporting.value = false;
  }
};

/* ---------------------------------------------------------------- polling */
let timer: ReturnType<typeof setInterval> | null = null;

let pollInFlightTask = '';
const pollOnce = async (withEvidence = false) => {
  const taskId = selectedTaskId.value || run.value?.task_id;
  if (!kbId.value || !taskId) return;
  if (pollInFlightTask === taskId) return;
  pollInFlightTask = taskId;
  try {
    const needEvidence = withEvidence || !!run.value?.evidence;
    const state = await pollEvolveRun(kbId.value, taskId, needEvidence);
    // 轮询期间切换了历史任务：丢弃过期响应，不覆盖当前任务、不停止其轮询
    if ((selectedTaskId.value || run.value?.task_id) !== taskId) return;
    run.value = state;
    error.value = '';
    // 终态时补取一次证据包（摘要与导出都要它）
    if (state.stage === 'terminal' && !state.evidence) {
      const full = await pollEvolveRun(kbId.value, taskId, true);
      if ((selectedTaskId.value || run.value?.task_id) !== taskId) return;
      run.value = full;
    }
    if (state.stage === 'terminal') stopPolling();
  } catch (e) {
    // 404 = 记录已过期或应用重启（memory_only），如实报告不重试；
    // 其他瞬态错误（超时/网络抖动）保留轮询，后端 goroutine 仍在跑，下一拍自动恢复
    if ((selectedTaskId.value || run.value?.task_id) !== taskId) return;
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.pollFailed');
    if ((e as { status?: number })?.status === 404) stopPolling();
  } finally {
    if (pollInFlightTask === taskId) pollInFlightTask = '';
  }
};

const startPolling = () => {
  stopPolling();
  timer = setInterval(() => void pollOnce(), 2000);
};
const stopPolling = () => {
  if (timer) {
    clearInterval(timer);
    timer = null;
  }
};

const loadRuns = async () => {
  if (!kbId.value) return;
  try {
    const res = await listEvolveRuns(kbId.value);
    runs.value = res.runs ?? [];
  } catch (e) {
    runs.value = [];
    error.value = (e as { message?: string })?.message || t('knowledgeEditor.graphEvolution.pollFailed');
  }
};

const onPickHistory = async (v: unknown) => {
  selectedTaskId.value = String(v ?? '');
  run.value = null;
  stopPolling();
  await pollOnce(true);
  if (isLive.value) startPolling();
};

const reload = async () => {
  error.value = '';
  stopPolling();
  run.value = null;
  dataset.value = null;
  await Promise.all([loadCapabilities(), loadRuns()]);
  // 页面刷新后自动接上仍在跑的运行（Go goroutine 持有连接，刷新不停 run）
  const live = runs.value.find((r) => r.status === 'running' || r.status === 'deriving');
  if (live) {
    selectedTaskId.value = live.task_id;
    await pollOnce();
    if (isLive.value) startPolling();
  } else if (runs.value.length) {
    selectedTaskId.value = runs.value[0].task_id;
    await pollOnce(true);
  }
};

onMounted(() => void reload());
onUnmounted(stopPolling);
</script>

<style lang="less" scoped>
.graph-evolution {
  /* #243 自带滚动盒：宿主 .wiki-main-area 是 block + overflow:hidden + 定高，子组件必须
     自己滚，否则内容被裁且滚轮无效（实测 evolve 曾裁 1356px 不可达）。用 height:100% 而非
     flex:1——宿主不是 flex 容器，flex:1 在此不生效（versions tab 正因写 flex:1 而裁 16px）。
     box-sizing:border-box 让 padding 不撑出宿主高度。对齐 GraphExplorer 根范式。 */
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

/* ---------- 区0 页头 ---------- */
.graph-evolution__head {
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
.graph-evolution__head-main {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex: 1;
}
.graph-evolution__head-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 38px;
  height: 38px;
  border-radius: var(--app-radius-md);
  background: var(--td-brand-color-1, rgb(7 192 202 / 10%));
  color: var(--td-brand-color);
}
.graph-evolution__head-text {
  min-width: 0;
  flex: 1;
}
.graph-evolution__title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__next {
  margin: var(--app-space-1) 0 0;
  display: flex;
  align-items: baseline;
  gap: var(--app-space-2);
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  em {
    font-style: normal;
    color: var(--td-text-color-secondary);
    font-size: var(--app-text-xs);
  }
  .t-icon {
    color: var(--td-brand-color);
    flex-shrink: 0;
  }
}
.graph-evolution__head-actions {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__history {
  min-width: 210px;
}

/* ---------- 通用卡 / 提示条 ---------- */
.graph-evolution__card {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: var(--app-space-3);
  background: var(--td-bg-color-container);
  display: flex;
  flex-direction: column;
  gap: var(--app-space-3);
}
.graph-evolution__setup-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__card-actions {
  display: flex;
  justify-content: flex-end;
  gap: var(--app-space-2);
}
.graph-evolution__section-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 500;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
}
.graph-evolution__section-aside {
  margin-left: auto;
  font-size: var(--app-text-xs);
  font-weight: 400;
  color: var(--td-text-color-secondary);
}
.graph-evolution__note {
  display: flex;
  align-items: flex-start;
  gap: var(--app-space-2);
  margin: 0;
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-sm);
  font-size: var(--app-text-xs);
  line-height: 1.5;
  .t-icon {
    flex-shrink: 0;
    margin-top: 1px;
  }
  &.is-warning {
    background: var(--td-warning-color-1);
    border: 1px solid var(--td-warning-color-3);
    color: var(--td-warning-color);
  }
  &.is-info {
    background: var(--td-bg-color-secondarycontainer);
    border: 1px solid var(--td-component-stroke);
    color: var(--td-text-color-secondary);
  }
}
.graph-evolution__empty {
  margin: 0;
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-sm);
  padding: var(--app-space-3) 0;
}
.graph-evolution__error {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  color: var(--td-error-color);
  font-size: var(--app-text-sm);
}
.graph-evolution__why {
  margin: var(--app-space-1) 0 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}

/* ---------- 区1 配置 ---------- */
.graph-evolution__field {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  min-width: 0;
  &.is-inline {
    flex-wrap: wrap;
  }
}
.graph-evolution__field-label {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  white-space: nowrap;
}
.graph-evolution__unit {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
}
.graph-evolution__row {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__select {
  min-width: 130px;
}
.graph-evolution__mode-desc {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}
.graph-evolution__clamp-note,
.graph-evolution__paid-free {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}
.graph-evolution__paid-state {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  font-family: var(--td-font-family-mono);
}

.graph-evolution__coverage {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__coverage-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
}
.graph-evolution__coverage-num {
  font-weight: 600;
}
.graph-evolution__dim-bar {
  height: 6px;
  border-radius: var(--app-radius-pill);
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;
}
.graph-evolution__dim-fill {
  height: 100%;
  border-radius: var(--app-radius-pill);
  background: var(--td-brand-color);
  transition: width var(--app-motion-slow);
}
.graph-evolution__ops {
  display: flex;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__coverage-note {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}

.graph-evolution__cost {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: var(--app-space-2) var(--app-space-3);
  background: var(--td-bg-color-container);
}
.graph-evolution__cost-title {
  margin: 0 0 var(--app-space-2);
  font-size: var(--app-text-xs);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-evolution__cost-list {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: var(--app-space-1);
  > div {
    display: flex;
    gap: var(--app-space-2);
    font-size: var(--app-text-xs);
    line-height: 1.6;
  }
  dt {
    flex: 0 0 110px;
    color: var(--td-text-color-secondary);
  }
  dd {
    margin: 0;
    color: var(--td-text-color-primary);
    min-width: 0;
    &.is-danger {
      color: var(--td-error-color);
      font-weight: 500;
    }
  }
}
.graph-evolution__cost-note {
  margin: var(--app-space-2) 0 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

.graph-evolution__dataset {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__dataset-bar {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__dataset-readout {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
  code {
    font-family: var(--td-font-family-mono);
    color: var(--td-text-color-secondary);
  }
}
.graph-evolution__dist {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__dist-group {
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__dist-label {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}

/* ---------- 区2 运行 ---------- */
.graph-evolution__metrics {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--app-space-2);
}
.graph-evolution__metric {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  padding: var(--app-space-2) var(--app-space-1);
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-secondarycontainer);
  text-align: center;
}
.graph-evolution__metric-value {
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-evolution__metric-label {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}
.graph-evolution__run-message {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
.graph-evolution__flow {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
  max-height: 420px;
  overflow: auto;
}
.graph-evolution__gen {
  border: 1px dashed var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: var(--app-space-2) var(--app-space-3);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
  flex-wrap: wrap;
  font-size: var(--app-text-sm);
  &.is-running {
    border-color: var(--td-brand-color);
  }
}
.graph-evolution__gen-no {
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-evolution__gen-stats {
  margin-left: auto;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-evolution__spinner {
  display: inline-flex;
  color: var(--td-brand-color);
  .t-icon {
    animation: wk-spin 0.8s linear infinite;
  }
}
.graph-evolution__bridge {
  display: flex;
  align-items: flex-start;
  gap: var(--app-space-2);
  padding: var(--app-space-2) var(--app-space-3);
  border-radius: var(--app-radius-sm);
  border-left: 2px solid var(--td-component-border);
  background: var(--td-bg-color-secondarycontainer);
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-xs);
  line-height: 1.6;
  .t-icon {
    flex-shrink: 0;
    margin-top: 1px;
  }
}

/* ---------- 区2 收敛轨迹（#240） ----------
 * area 必须是 position:relative + 固定高度：柱的 height:% 与基线虚线的 bottom:%
 * 都要解析到同一个盒子上，否则百分比高度失效（柱会塌成 0）。
 * 柱与代次标签共用 flex:1 + space-1 间隔，两行逐列对齐。 */
.graph-evolution__trend {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: var(--app-space-2) var(--app-space-3);
  background: var(--td-bg-color-container);
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__trend-head {
  margin: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--app-space-2);
  flex-wrap: wrap;
}
.graph-evolution__trend-title {
  font-size: var(--app-text-xs);
  font-weight: 500;
  color: var(--td-text-color-primary);
}
.graph-evolution__trend-baseline {
  display: inline-flex;
  align-items: center;
  gap: var(--app-space-1);
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
}
.graph-evolution__trend-dash {
  display: inline-block;
  width: 12px;
  border-top: 1px dashed var(--td-text-color-placeholder);
}
.graph-evolution__trend-area {
  position: relative;
  display: flex;
  align-items: flex-end;
  gap: var(--app-space-1);
  height: 72px;
  padding-bottom: 1px;
  border-bottom: 1px solid var(--td-component-stroke);
}
.graph-evolution__trend-line {
  position: absolute;
  left: 0;
  right: 0;
  border-top: 1px dashed var(--td-text-color-placeholder);
  pointer-events: none;
}
.graph-evolution__trend-bar {
  flex: 1 1 0;
  min-width: 4px;
  max-width: 40px;
  min-height: 2px;
  border-radius: var(--app-radius-xs) var(--app-radius-xs) 0 0;
  background: var(--td-bg-color-component);
  transition: background-color var(--app-motion-fast);
  /* 柱色只编码方向（涨/跌/持平），沿用 is-good/is-bad 同源的语义色 */
  &.is-up { background: var(--td-success-color); }
  &.is-down { background: var(--td-error-color); }
  &.is-flat { background: var(--td-bg-color-component); }
  &:hover { opacity: 0.8; }
}
.graph-evolution__trend-gens {
  display: flex;
  gap: var(--app-space-1);
}
.graph-evolution__trend-gen {
  flex: 1 1 0;
  min-width: 4px;
  max-width: 40px;
  text-align: center;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
}
.graph-evolution__trend-note {
  margin: 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

/* ---------- 区3 候选表 ---------- */
.graph-evolution__sort {
  margin-left: auto;
}
.is-good {
  color: var(--td-success-color);
  font-weight: 500;
}
.is-bad {
  color: var(--td-error-color);
  font-weight: 500;
}

/* #241 verdict 色轨 + 同 reason 分组。行是子组件 DOM（scoped 打不到），须 :deep。
 * 色轨只借左边框表达 verdict 归类色（success/danger/无），与 AiReviewCard 同源；
 * 不改判定、不翻译文案。分组靠 lead 行抹掉组内分隔线（CSS 选不中前兄弟）。 */
:deep(.graph-evolution__cand-row.is-adoptable > td:first-child) {
  box-shadow: inset 3px 0 0 0 var(--td-success-color);
}
:deep(.graph-evolution__cand-row.is-regressed > td:first-child) {
  box-shadow: inset 3px 0 0 0 var(--td-error-color);
}
:deep(.graph-evolution__cand-row.is-reason-lead > td) {
  border-bottom-color: transparent;
}
:deep(.graph-evolution__cand-row.is-reason-cont > td) {
  background: var(--td-bg-color-secondarycontainer);
}
:deep(.graph-evolution__cand-row.is-reason-cont:hover > td) {
  background: var(--td-bg-color-secondarycontainer-hover);
}

/* #241 量级条：Δ / 票数格里的迷你横条，宽度由 magnitudePct 归一化。
 * 条只表达「相对本轮最大量级的大小」，不表达「够不够好」——颜色仍由 deltaClass
 * （Δ）或中性色（票数）决定，不引入任何阈值。 */
.graph-evolution__cand-delta,
.graph-evolution__cand-votes {
  display: inline-flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  vertical-align: middle;
}
.graph-evolution__cand-delta-num,
.graph-evolution__cand-votes-num {
  font-variant-numeric: tabular-nums;
  line-height: 1.2;
}
.graph-evolution__cand-bar {
  display: block;
  width: 100%;
  max-width: 64px;
  height: 3px;
  border-radius: var(--app-radius-pill);
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;
}
.graph-evolution__cand-bar-fill {
  display: block;
  height: 100%;
  border-radius: var(--app-radius-pill);
  background: currentColor;
  &.is-neutral {
    background: var(--td-text-color-placeholder);
  }
}
.graph-evolution__vote-note {
  margin: 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

/* ---------- 区4 结论 ---------- */
.graph-evolution__summary {
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__headline {
  margin: 0;
  font-size: var(--app-text-sm);
  font-weight: 500;
  color: var(--td-text-color-primary);
  line-height: 1.6;
}
.graph-evolution__stop {
  margin: 0;
  display: flex;
  align-items: flex-start;
  gap: var(--app-space-2);
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  line-height: 1.6;
}
.graph-evolution__details {
  margin: 0;
  padding-left: var(--app-space-4);
  display: flex;
  flex-direction: column;
  gap: var(--app-space-1);
  li {
    font-size: var(--app-text-xs);
    color: var(--td-text-color-primary);
    line-height: 1.6;
  }
}
.graph-evolution__two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--app-space-3);
}
.graph-evolution__col {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__col-title {
  margin: 0;
  font-size: var(--app-text-xs);
  font-weight: 500;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
}
.graph-evolution__ceiling {
  margin: 0;
  display: flex;
  align-items: center;
  gap: var(--app-space-2);
}
.graph-evolution__ceiling-pct {
  font-size: var(--app-text-lg);
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.graph-evolution__unproposable {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--app-space-1);
  li {
    display: flex;
    align-items: baseline;
    gap: var(--app-space-2);
    flex-wrap: wrap;
    font-size: var(--app-text-xs);
  }
}
.graph-evolution__unproposable-reason {
  color: var(--td-text-color-primary);
  font-family: var(--td-font-family-mono);
}
.graph-evolution__unproposable-count {
  color: var(--td-warning-color);
}
.graph-evolution__unproposable-actions {
  color: var(--td-text-color-placeholder);
}

.graph-evolution__chain {
  border-top: 1px solid var(--td-component-stroke);
  padding-top: var(--app-space-3);
  display: flex;
  flex-direction: column;
  gap: var(--app-space-2);
}
.graph-evolution__chain-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--app-space-1);
  li {
    display: flex;
    align-items: center;
    gap: var(--app-space-2);
    font-size: var(--app-text-xs);
    color: var(--td-text-color-primary);
    &.is-passed .t-icon { color: var(--td-success-color); }
    &.is-blocked .t-icon { color: var(--td-error-color); }
    &.is-waiting .t-icon { color: var(--td-text-color-placeholder); }
    &.is-notRun { color: var(--td-text-color-secondary); }
  }
}
.graph-evolution__chain-no {
  flex: 0 0 16px;
  color: var(--td-text-color-placeholder);
}
.graph-evolution__chain-state {
  margin-left: auto;
  color: var(--td-text-color-secondary);
}
.graph-evolution__safety {
  margin: 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

.graph-evolution__footer {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.6;
}

@media (max-width: 900px) {
  .graph-evolution__metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .graph-evolution__two-col {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
