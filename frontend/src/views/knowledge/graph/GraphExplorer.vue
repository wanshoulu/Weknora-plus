<template>
  <div class="graph-explorer">
    <div class="graph-explorer__toolbar">
      <t-select v-model="layoutMode" size="small" class="graph-explorer__layout" @change="applyLayout">
        <t-option value="force" :label="t('knowledgeEditor.graphExplorer.layoutForce')" />
        <t-option value="hierarchical" :label="t('knowledgeEditor.graphExplorer.layoutHierarchical')" />
        <t-option value="hierarchical-lr" :label="t('knowledgeEditor.graphExplorer.layoutHierarchicalLR')" />
        <t-option value="radial" :label="t('knowledgeEditor.graphExplorer.layoutRadial')" />
        <t-option value="clustered" :label="t('knowledgeEditor.graphExplorer.layoutClustered')" />
        <t-option value="fruchterman" :label="t('knowledgeEditor.graphExplorer.layoutFruchterman')" />
        <t-option value="concentric" :label="t('knowledgeEditor.graphExplorer.layoutConcentric')" />
        <t-option value="columns" :label="t('knowledgeEditor.graphExplorer.layoutColumns')" />
        <t-option value="grid" :label="t('knowledgeEditor.graphExplorer.layoutGrid')" />
        <t-option value="geo" :label="t('knowledgeEditor.graphExplorer.layoutGeo')" />
      </t-select>
      <t-input
        v-model="searchText"
        size="small"
        clearable
        class="graph-explorer__search"
        :placeholder="t('knowledgeEditor.graphExplorer.searchPlaceholder')"
        @clear="onSearch"
        @enter="onSearch"
      >
        <template #prefixIcon><t-icon name="search" /></template>
      </t-input>
      <!-- 显示内容开关移到右侧统计面板（graph-builder 同款：统计与过滤一体化） -->
      <t-tooltip :content="t('knowledgeEditor.graphExplorer.fitView')">
        <t-button variant="text" size="small" @click="fit">
          <template #icon><t-icon name="fullscreen-2" /></template>
        </t-button>
      </t-tooltip>
      <t-tooltip :content="t('knowledgeEditor.graphExplorer.relayoutTip')">
        <t-button variant="text" size="small" @click="relayout">
          <template #icon><t-icon name="chart-bubble" /></template>
        </t-button>
      </t-tooltip>
      <span class="graph-explorer__stat">
        {{ t('knowledgeEditor.graphExplorer.statNodes', { n: nodeCount }) }}
        ·
        {{ t('knowledgeEditor.graphExplorer.statEdges', { n: edgeCount }) }}
      </span>
      <t-tooltip
        v-if="graphMeta.version"
        :content="t('knowledgeEditor.graphExplorer.readonlyTip')"
      >
        <t-tag size="small" variant="outline" class="graph-explorer__version">
          {{ t('knowledgeEditor.graphExplorer.versionLabel') }} {{ graphMeta.version }}
          · {{ graphMeta.status === 'published'
            ? t('knowledgeEditor.graphExplorer.statusPublished')
            : t('knowledgeEditor.graphExplorer.statusDraft') }}
        </t-tag>
      </t-tooltip>
      <t-tooltip :content="t('knowledgeEditor.graphExplorer.demoTip')">
        <t-tag v-if="demoMode" size="small" theme="warning" variant="light">
          {{ t('knowledgeEditor.graphExplorer.demoBadge') }}
        </t-tag>
      </t-tooltip>
      <!-- 画布编辑组：仅草稿状态（非演示数据）开放，保存时全量取画布数据 -->
      <template v-if="canEditCanvas">
        <t-divider layout="vertical" class="graph-explorer__divider" />
        <t-tooltip
          :content="editMode
            ? t('knowledgeEditor.graphExplorer.editOnTip')
            : t('knowledgeEditor.graphExplorer.editOffTip')"
        >
          <t-button
            variant="text"
            size="small"
            :theme="editMode ? 'primary' : 'default'"
            @click="toggleEdit"
          >
            <template #icon><t-icon name="edit-1" /></template>
            {{ t('knowledgeEditor.graphExplorer.editToggle') }}
          </t-button>
        </t-tooltip>
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.connectTip')">
          <t-button
            variant="text"
            size="small"
            :disabled="!editMode"
            :theme="connectMode ? 'primary' : 'default'"
            @click="toggleConnect"
          >
            <template #icon><t-icon name="link" /></template>
            {{ t('knowledgeEditor.graphExplorer.connectToggle') }}
          </t-button>
        </t-tooltip>
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.undoTip')">
          <t-button variant="text" size="small" :disabled="!editMode" @click="undoEdit">
            <template #icon><t-icon name="swap-left" /></template>
          </t-button>
        </t-tooltip>
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.redoTip')">
          <t-button variant="text" size="small" :disabled="!editMode" @click="redoEdit">
            <template #icon><t-icon name="swap-right" /></template>
          </t-button>
        </t-tooltip>
        <t-button
          variant="text"
          size="small"
          :theme="dirty ? 'warning' : 'default'"
          :loading="savingDraft"
          @click="saveDraft"
        >
          <template #icon><t-icon name="save" /></template>
          {{ t('knowledgeEditor.graphExplorer.saveDraft') }}
        </t-button>
        <t-tag v-if="dirty" size="small" theme="warning" variant="light">
          {{ t('knowledgeEditor.graphExplorer.unsavedBadge') }}
        </t-tag>
      </template>
      <t-button
        v-if="draftArchivedCount > 0"
        size="small"
        variant="outline"
        class="graph-explorer__history-btn"
        @click="openDraftHistory"
      >
        <template #icon><t-icon name="history" /></template>
        {{ t('knowledgeEditor.graphExplorer.draftHistoryButton', { n: draftArchivedCount }) }}
      </t-button>
      <t-button
        size="small"
        variant="outline"
        class="graph-explorer__export-btn"
        :loading="exportingSource"
        @click="exportSourceModel"
      >
        <template #icon><t-icon name="download" /></template>
        {{ t('knowledgeEditor.graphExplorer.exportSource') }}
      </t-button>
      <t-button theme="primary" size="small" class="graph-explorer__build" @click="openBuildDrawer">
        <template #icon><t-icon name="add" /></template>
        {{ t('knowledgeEditor.graphExplorer.buildButton') }}
      </t-button>
    </div>

    <div class="graph-explorer__main">
    <!-- 左栏：编辑模式=节点调色板；浏览模式=分域层级树（点击定位画布） -->
    <div class="graph-explorer__left">
      <div v-if="editMode" class="graph-explorer__palette">
        <t-tooltip v-for="pt in paletteTypes" :key="pt.type" :content="pt.label">
          <button
            type="button"
            class="graph-explorer__palette-item"
            :style="{ borderColor: pt.color }"
            @click="addNodeFromPalette(pt)"
          >
            <span class="graph-explorer__palette-dot" :style="{ background: pt.color }" />
            <span class="graph-explorer__palette-label">{{ pt.label }}</span>
          </button>
        </t-tooltip>
      </div>
      <div v-else class="graph-explorer__tree">
        <DomainTreePanel
          :nodes="treeNodes"
          :children-of="treeChildren"
          :node-colors="nodeTypeColors"
          :selected-id="selectedNode?.id"
          @select="focusNode"
        />
      </div>
    </div>
    <div class="graph-explorer__canvas">
      <iframe
        ref="canvasFrame"
        class="graph-explorer__frame"
        :src="canvasUrl"
        :title="t('knowledgeEditor.graphExplorer.tabGraph')"
      />
      <!-- 加载失败占位：任何环节出错都不允许画布静默空白 -->
      <div v-if="loadError" class="graph-explorer__load-error">
        <t-icon name="error-circle" size="28px" />
        <p class="graph-explorer__load-error-text">{{ loadError }}</p>
        <t-button size="small" variant="outline" @click="loadGraph">
          <template #icon><t-icon name="refresh" /></template>
          {{ t('knowledgeEditor.graphExplorer.retryLoad') }}
        </t-button>
      </div>
    </div>

    <!-- 右侧常驻信息栏：统计 / 打分 / 选中详情（含 AI 辅助审核） -->
    <aside class="graph-explorer__sidebar">
      <!-- 统计 + 类型过滤一体化（graph-builder 同款）：
           每种节点/边类型一行（复选框 + 色点 + 名称 + 数量），取消勾选即从画布折叠该类型 -->
      <div class="graph-explorer__panel">
        <div class="graph-explorer__panel-head">
          <p class="graph-explorer__panel-title">{{ t('knowledgeEditor.graphExplorer.statsTitle') }}</p>
          <!-- 快捷操作：全部显示 / 仅结构（隐藏叶子） -->
          <div class="graph-explorer__panel-actions">
            <button
              type="button"
              class="graph-explorer__panel-action"
              :class="{ 'is-active': !hasHiddenTypes }"
              @click="showAllTypes"
            >
              {{ t('knowledgeEditor.graphExplorer.layerShowAll') }}
            </button>
            <button
              type="button"
              class="graph-explorer__panel-action"
              :class="{ 'is-active': structureOnly }"
              @click="toggleStructureOnly"
            >
              {{ t('knowledgeEditor.graphExplorer.layerStructureOnly') }}
            </button>
          </div>
        </div>
        <div class="graph-explorer__stats">
          <div class="graph-explorer__stat-item">
            <span class="graph-explorer__stat-value">{{ visibleNodeCount }}</span>
            <span class="graph-explorer__stat-label">{{ t('knowledgeEditor.graphExplorer.panelStatNodes') }}</span>
          </div>
          <div class="graph-explorer__stat-item">
            <span class="graph-explorer__stat-value">{{ visibleEdgeCount }}</span>
            <span class="graph-explorer__stat-label">{{ t('knowledgeEditor.graphExplorer.panelStatEdges') }}</span>
          </div>
          <div class="graph-explorer__stat-item">
            <span class="graph-explorer__stat-value">{{ typeDistribution.length }}</span>
            <span class="graph-explorer__stat-label">{{ t('knowledgeEditor.graphExplorer.panelStatTypes') }}</span>
          </div>
        </div>
        <!-- 节点类型：统计 + 显示开关 -->
        <div v-if="typeDistribution.length" class="graph-explorer__type-dist">
          <p class="graph-explorer__type-dist-title">{{ t('knowledgeEditor.graphExplorer.layerNodeTypes') }}</p>
          <label
            v-for="d in typeDistribution"
            :key="d.type"
            class="graph-explorer__type-row graph-explorer__type-row--toggle"
            :title="nodeTypeLabel(d.type) + ' · ' + d.count"
          >
            <input
              type="checkbox"
              :checked="!hiddenNodeTypes[d.type]"
              @change="toggleNodeType(d.type)"
            />
            <span class="graph-explorer__type-dot" :style="{ background: nodeColor(d.type) }" />
            <span class="graph-explorer__type-name" :class="{ 'is-hidden': !!hiddenNodeTypes[d.type] }">{{ nodeTypeLabel(d.type) }}</span>
            <span class="graph-explorer__type-count">{{ d.count }}</span>
          </label>
        </div>
        <!-- 边类型：统计 + 显示开关 -->
        <div v-if="edgeTypeDistribution.length" class="graph-explorer__type-dist graph-explorer__type-dist--edges">
          <p class="graph-explorer__type-dist-title">{{ t('knowledgeEditor.graphExplorer.layerEdgeTypes') }}</p>
          <label
            v-for="d in edgeTypeDistribution"
            :key="d.type"
            class="graph-explorer__type-row graph-explorer__type-row--toggle"
            :title="d.type + ' · ' + d.count"
          >
            <input
              type="checkbox"
              :checked="!hiddenEdgeTypes[d.type]"
              @change="toggleEdgeType(d.type)"
            />
            <t-icon name="link" size="12px" class="graph-explorer__type-edge-icon" :style="{ color: edgeTypeColor(d.type) }" />
            <span class="graph-explorer__type-name" :class="{ 'is-hidden': !!hiddenEdgeTypes[d.type] }">{{ d.type }}</span>
            <span class="graph-explorer__type-count">{{ d.count }}</span>
          </label>
        </div>
        <!-- 标签密度开关 -->
        <label class="graph-explorer__type-row graph-explorer__type-row--toggle graph-explorer__labels-switch">
          <input
            type="checkbox"
            :checked="showAllLabels"
            @change="setShowAllLabels(($event.target as HTMLInputElement).checked)"
          />
          <span class="graph-explorer__type-name">{{ t('knowledgeEditor.graphExplorer.layerShowAllLabels') }}</span>
        </label>
      </div>

      <!-- 图分析：graph-builder GraphDisplayView 同款 6 类算法，纯前端本地计算 -->
      <div class="graph-explorer__panel graph-explorer__analysis">
        <div class="graph-explorer__panel-head">
          <p class="graph-explorer__panel-title">{{ t('knowledgeEditor.graphExplorer.analysisTitle') }}</p>
          <button
            type="button"
            class="graph-explorer__analysis-toggle"
            @click="analysisOpen = !analysisOpen"
          >
            {{ analysisOpen ? t('knowledgeEditor.graphExplorer.analysisCollapse') : t('knowledgeEditor.graphExplorer.analysisExpand') }}
            <t-icon :name="analysisOpen ? 'chevron-up' : 'chevron-down'" size="14px" />
          </button>
        </div>
        <template v-if="analysisOpen">
          <div class="graph-explorer__analysis-controls">
            <t-select v-model="analysisType" size="small" class="graph-explorer__analysis-select">
              <t-option value="centrality" :label="t('knowledgeEditor.graphExplorer.analysisCentrality')" />
              <t-option value="communities" :label="t('knowledgeEditor.graphExplorer.analysisCommunities')" />
              <t-option value="connected" :label="t('knowledgeEditor.graphExplorer.analysisConnected')" />
              <t-option value="cycles" :label="t('knowledgeEditor.graphExplorer.analysisCycles')" />
              <t-option value="kcore" :label="t('knowledgeEditor.graphExplorer.analysisKcore')" />
              <t-option value="degree" :label="t('knowledgeEditor.graphExplorer.analysisDegree')" />
            </t-select>
            <t-button size="small" theme="primary" block @click="runAnalysis">
              {{ t('knowledgeEditor.graphExplorer.analysisRun') }}
            </t-button>
          </div>
          <template v-if="analysisResult">
            <p class="graph-explorer__analysis-result-label">{{ analysisResult.label }}</p>
            <template v-if="analysisResult.items.length">
              <div
                v-for="(item, i) in analysisResult.items"
                :key="item.id"
                class="graph-explorer__analysis-item"
                :class="{ 'is-clickable': !!item.focusId }"
                :title="item.extra || item.label"
                @click="onAnalysisItemClick(item)"
              >
                <span class="graph-explorer__analysis-rank">{{ i + 1 }}.</span>
                <span class="graph-explorer__analysis-name">{{ item.label }}</span>
                <span class="graph-explorer__analysis-value">{{ item.value }}</span>
              </div>
            </template>
            <p v-else class="graph-explorer__panel-empty">{{ t('knowledgeEditor.graphExplorer.analysisNoResult') }}</p>
            <details v-if="analysisResult.items.some(it => !!it.extra)" class="graph-explorer__analysis-more">
              <summary>{{ t('knowledgeEditor.graphExplorer.analysisDetail') }}</summary>
              <div
                v-for="(item, i) in analysisResult.items.filter(it => !!it.extra).slice(0, 10)"
                :key="'detail-' + i"
                class="graph-explorer__analysis-more-row"
              >
                <span class="graph-explorer__analysis-more-name">{{ item.label }}</span>
                <span>{{ item.extra }}</span>
              </div>
            </details>
          </template>
          <p v-else class="graph-explorer__panel-empty">{{ t('knowledgeEditor.graphExplorer.analysisEmpty') }}</p>
        </template>
      </div>

      <!-- 打分（质检快照） -->
      <!-- 质量评分：graph-builder QualityPanel 同款分类打分
           （结构完整性/召回素材/语义描述/图连通性 四维度加权 + 总分 + 等级 + 建议 + 关键问题） -->
      <div class="graph-explorer__panel">
        <div class="graph-explorer__panel-head">
          <p class="graph-explorer__panel-title">{{ t('knowledgeEditor.graphExplorer.scoreTitle') }}</p>
          <t-button
            size="small"
            variant="text"
            :loading="sidebarScoreLoading"
            @click="loadSidebarScore"
          >
            <template #icon><t-icon name="refresh" /></template>
            {{ sidebarScore ? t('knowledgeEditor.graphExplorer.scoreRescan') : t('knowledgeEditor.graphExplorer.scoreLoad') }}
          </t-button>
        </div>
        <template v-if="sidebarScore">
          <!-- 总分 + 等级 + 阻断标记 -->
          <div class="graph-explorer__score-head">
            <span
              class="graph-explorer__score-ring"
              :style="{ color: gradeColor, borderColor: gradeColor, background: gradeColor + '14' }"
            >{{ sidebarScore.overall === null || sidebarScore.overall === undefined ? '—' : sidebarScore.overall }}</span>
            <div class="graph-explorer__score-meta">
              <span class="graph-explorer__score-grade" :style="{ color: gradeColor }">
                {{ sidebarScore.grade || '-' }} · {{ gradeLabel }}
              </span>
              <t-tag
                v-if="sidebarScore.blocking"
                size="small"
                theme="danger"
                variant="light"
                class="graph-explorer__score-blocking"
              >
                {{ t('knowledgeEditor.graphExplorer.scoreBlocking') }}
              </t-tag>
              <span v-if="problemsCount" class="graph-explorer__score-issues">
                {{ t('knowledgeEditor.graphExplorer.scoreIssueCount', { n: problemsCount }) }}
              </span>
            </div>
          </div>
          <!-- 分类维度条（结构完整性/召回素材/语义描述/图连通性） -->
          <div class="graph-explorer__score-dims">
            <div
              v-for="dim in (sidebarScore.dimensions || [])"
              :key="dim.key"
              class="graph-explorer__score-dim"
              :title="dim.skipped ? t('knowledgeEditor.graphExplorer.scoreDimSkipped') : (dimLabel(dim) + ' · ' + (dim.score ?? 0) + '/100 · ' + t('knowledgeEditor.graphExplorer.scoreDimWeight', { w: dim.weight }))"
            >
              <div class="graph-explorer__score-dim-line">
                <span class="graph-explorer__score-dim-name">{{ dimLabel(dim) }}</span>
                <span class="graph-explorer__score-dim-score" :style="{ color: dimColor(dim.score, dim.skipped) }">
                  {{ dim.skipped ? t('knowledgeEditor.graphExplorer.scoreDimSkipped') : (dim.score ?? 0) }}
                </span>
              </div>
              <div class="graph-explorer__score-dim-bar">
                <div
                  class="graph-explorer__score-dim-fill"
                  :style="{
                    width: (dim.skipped || dim.score === null ? 0 : dim.score) + '%',
                    background: dimColor(dim.score, dim.skipped),
                  }"
                />
              </div>
            </div>
          </div>
          <!-- 改进建议（后端按维度生成，最多取 3 条） -->
          <div v-if="(sidebarScore.advice || []).length" class="graph-explorer__score-advice">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.scoreAdvice') }}</p>
            <p v-for="(ad, i) in (sidebarScore.advice || []).slice(0, 3)" :key="i" class="graph-explorer__score-advice-item">
              {{ ad }}
            </p>
          </div>
          <!-- 关键问题（errors 优先，最多 3 条） -->
          <div v-if="topFindings.length" class="graph-explorer__score-findings">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.scoreFindings') }}</p>
            <div v-for="(f, i) in topFindings" :key="i" class="graph-explorer__score-finding" :style="{ borderLeftColor: sevMeta(f.severity).color }">
              <div class="graph-explorer__score-finding-head">
                <span class="graph-explorer__score-finding-sev" :style="{ color: sevMeta(f.severity).color, background: sevMeta(f.severity).color + '14' }">
                  {{ sevMeta(f.severity).label }}
                </span>
                <span class="graph-explorer__score-finding-title">{{ f.title || f.code }}</span>
              </div>
              <p v-if="f.message" class="graph-explorer__score-finding-msg">{{ f.message }}</p>
            </div>
          </div>
        </template>
        <p v-else-if="!sidebarScoreLoading" class="graph-explorer__panel-empty">{{ t('knowledgeEditor.graphExplorer.scoreEmpty') }}</p>
      </div>

      <!-- 选中详情：节点（编辑/浏览）或边 -->
      <div v-if="selectedNode" class="graph-explorer__panel graph-explorer__panel--detail">
        <div class="graph-explorer__detail-head">
          <span class="graph-explorer__detail-dot" :style="{ background: nodeColor(selectedNode.type) }" />
          <span class="graph-explorer__detail-name">{{ selectedNode.name }}</span>
          <t-tag size="small" variant="light">{{ nodeTypeDisplay(selectedNode.type) }}</t-tag>
          <button type="button" class="graph-explorer__detail-close" @click="selectedNode = null">
            <t-icon name="close" size="14px" />
          </button>
        </div>
        <!-- 头部元信息：ID + 类型描述（对齐 graph-builder PropertyPanel 的 ID/来源行） -->
        <div class="graph-explorer__detail-id">
          ID：{{ selectedNode.id }}
          <span v-if="nodeRoleOf(selectedNode)">{{ ' · ' + nodeRoleOf(selectedNode) }}</span>
        </div>
        <p v-if="nodeTypeDesc(selectedNode.type)" class="graph-explorer__detail-typedesc">{{ nodeTypeDesc(selectedNode.type) }}</p>
        <template v-if="editMode && editingNode">
          <!-- schema 驱动表单：按模板 node_types[].fields 渲染（enum 下拉 / tags 逗号输入 / multiline 多行）
               graph-builder PropertyPanel 同款：AI 审核建议内联到对应字段下方 -->
          <div
            v-for="field in currentFields"
            :key="field.key"
            class="graph-explorer__edit-field-group"
          >
            <p class="graph-explorer__edit-field-label">
              {{ field.label }}<em v-if="field.required" class="graph-explorer__edit-required">*</em>
            </p>
            <t-select
              v-if="field.type === 'enum'"
              :value="fieldValueOf(field) || undefined"
              :options="(field.options || []).map(o => ({ label: o, value: o }))"
              size="small"
              clearable
              :placeholder="field.label"
              @change="(v: unknown) => setFieldValue(field, String(v ?? ''))"
            />
            <!-- scenes 字段专用：结构化场景卡片编辑器（JSON 双向序列化） -->
            <SceneListEditor
              v-else-if="field.key === 'scenes'"
              :model-value="fieldValueOf(field)"
              @change="(v: string) => setFieldValue(field, v)"
            />
            <t-textarea
              v-else-if="field.type === 'multiline'"
              :value="fieldValueOf(field)"
              size="small"
              :autosize="{ minRows: 2, maxRows: 6 }"
              :placeholder="field.label"
              @change="(v: string) => setFieldValue(field, v)"
            />
            <t-input
              v-else
              :value="fieldValueOf(field)"
              size="small"
              :placeholder="field.type === 'tags' ? t('knowledgeEditor.graphExplorer.tagsPlaceholder') : field.label"
              :maxlength="field.type === 'tags' ? 2000 : 500"
              @change="(v: string) => setFieldValue(field, v)"
            />
            <p v-if="field.type === 'tags'" class="graph-explorer__edit-field-hint">
              {{ t('knowledgeEditor.graphExplorer.tagsHint') }}
            </p>
            <!-- 该字段的 AI 审核建议内联卡片 -->
            <AiReviewCard
              v-for="(item, i) in aiReviewItems.filter(it => (it.payload?.field || it.payload?.fieldLabel) === field.key)"
              :key="field.key + '-' + i"
              :item="item"
              :decision="aiDecisions[aiReviewItems.indexOf(item)]"
              @apply="applyAiSuggestion(item)"
              @dismiss="dismissAiItem(aiReviewItems.indexOf(item))"
            />
          </div>
          <!-- 不属于任何已知字段的建议收在「其他建议」里 -->
          <div v-if="aiReviewItems.some(it => !currentFields.some(f => f.key === (it.payload?.field || it.payload?.fieldLabel)))" class="graph-explorer__ai-review">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.aiOtherSuggestions') }}</p>
            <AiReviewCard
              v-for="(item, i) in aiReviewItems.filter(it => !currentFields.some(f => f.key === (it.payload?.field || it.payload?.fieldLabel)))"
              :key="'other-' + i"
              :item="item"
              :decision="aiDecisions[aiReviewItems.indexOf(item)]"
              @apply="applyAiSuggestion(item)"
              @dismiss="dismissAiItem(aiReviewItems.indexOf(item))"
            />
          </div>
          <!-- 审核入口 + 全部无问题横幅 -->
          <div class="graph-explorer__ai-review">
            <t-button
              size="small"
              variant="dashed"
              :loading="aiReviewing"
              :disabled="!editingNode"
              @click="runAiReview"
            >
              <template #icon><t-icon name="robot" /></template>
              {{ aiReviewItems.length ? t('knowledgeEditor.graphExplorer.aiReReview') : t('knowledgeEditor.graphExplorer.aiReview') }}
            </t-button>
            <div v-if="aiRanOnce && !aiReviewing && !aiReviewItems.length" class="graph-explorer__ai-clean">
              {{ t('knowledgeEditor.graphExplorer.aiAllClean') }}
            </div>
          </div>
          <div class="graph-explorer__edit-actions">
            <t-button size="small" theme="primary" @click="saveNodeEdit">
              {{ t('knowledgeEditor.graphExplorer.editSave') }}
            </t-button>
            <t-popconfirm
              :content="t('knowledgeEditor.graphExplorer.editDeleteConfirm')"
              @confirm="deleteSelectedNode"
            >
              <t-button size="small" theme="danger" variant="outline">
                {{ t('knowledgeEditor.graphExplorer.editDelete') }}
              </t-button>
            </t-popconfirm>
          </div>
        </template>
        <template v-else>
          <p v-if="selectedNode.description" class="graph-explorer__detail-desc" :class="{ 'is-clamped': descClamped && !descExpanded }" @click="descExpanded = !descExpanded" :title="descExpanded ? t('knowledgeEditor.graphExplorer.descCollapse') : t('knowledgeEditor.graphExplorer.descExpand')">{{ selectedNode.description }}</p>
          <!-- schema 字段全量展示（label 化，tags 数组逐条；AI 建议内联到字段下） -->
          <div v-if="browseScenes !== null" class="graph-explorer__detail-props graph-explorer__detail-props--scenes">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailScenes') }}</p>
            <SceneView :model-value="browseScenes" @change="(v: string) => onScenesEdit(v)" />
          </div>
          <!-- 阶段分组详情（对齐 graph-builder PropertyPanel：antd Collapse 分组 +
               表单式字段垂直堆叠——label 在上、值/标签块在下，逐字段间隔分明；
               每组标题行右侧有「AI辅助审核」按钮，只审该组字段） -->
          <details
            v-for="group in browseFieldGroups"
            :key="group.title"
            class="graph-explorer__detail-group"
            :open="aiGroupRan.has(group.title) || undefined"
          >
            <summary class="graph-explorer__detail-group-title">
              {{ group.title }}<span class="graph-explorer__detail-group-count">{{ group.rows.length }}</span>
              <button
                type="button"
                class="graph-explorer__group-ai-btn"
                :class="{ 'is-running': aiGroupRunning.has(group.title) }"
                :disabled="aiGroupRunning.has(group.title)"
                @click.stop.prevent="runGroupReview(group.title, group.rows.filter(r => r.key !== '__scenes_ref').map(r => r.key))"
              >
                <span class="graph-explorer__group-ai-icon">💡</span>
                <span v-if="aiGroupRunning.has(group.title)" class="graph-explorer__group-ai-spinner"></span>
                <span v-else class="graph-explorer__group-ai-text">{{ t('knowledgeEditor.graphExplorer.aiGroupReview') }}</span>
              </button>
            </summary>
            <div class="graph-explorer__detail-props">
              <!-- 本组审核无建议时的绿色横幅（graph-builder「未发现需要修改的问题」同款） -->
              <div v-if="aiGroupRan.has(group.title) && !(aiGroupItems[group.title]?.length)" class="graph-explorer__ai-clean">
                {{ t('knowledgeEditor.graphExplorer.aiGroupNoIssues') }}
              </div>
              <template v-for="row in group.rows" :key="row.key">
                <!-- 可编辑字段块（graph-builder BlockField 同款：每个字段就是输入控件，直接改） -->
                <div class="graph-explorer__field-block" :class="{ 'is-empty': row.empty, 'graph-explorer__field-block--updated': aiUpdatedFields.has(row.key) }">
                  <p class="graph-explorer__field-block-label">
                    {{ row.label }}<em v-if="row.required" class="graph-explorer__field-required">*</em>
                    <span v-if="row.type === 'reference'" class="graph-explorer__field-ref-badge">卡片</span>
                  </p>
                  <!-- tags：可增删标签编辑器（graph-builder TagsInput 同款：×删除、输入回车添加） -->
                  <div v-if="row.type === 'tags'" class="graph-explorer__tag-editor">
                    <span v-for="tg in tagListOf(row.key)" :key="tg" class="graph-explorer__tag-item graph-explorer__tag-item--editable">
                      {{ tg }}
                      <button type="button" class="graph-explorer__tag-remove" @click="removeTag(row.key, tg)" :title="t('knowledgeEditor.graphExplorer.tagRemoveTip')">✕</button>
                    </span>
                    <input
                      class="graph-explorer__tag-input"
                      :placeholder="t('knowledgeEditor.graphExplorer.tagAddPlaceholder')"
                      @keydown.enter.prevent="onTagAdd(row.key, $event)"
                    />
                  </div>
                  <!-- 枚举字段：下拉选择（graph-builder BlockField select 同款） -->
                  <t-select
                    v-else-if="row.type === 'enum' && fieldOptionsOf(row.key).length"
                    :value="rawFieldValue(row.key) ?? undefined"
                    :options="fieldOptionsOf(row.key).map(o => ({ label: o, value: o }))"
                    size="small"
                    clearable
                    :placeholder="row.label"
                    @change="(v: unknown) => onFieldEdit(row.key, String(v ?? ''))"
                  />
                  <!-- 多行文本：change 即静默保存（defer 不弹提示） -->
                  <t-textarea
                    v-else-if="row.type === 'multiline'"
                    :value="rawFieldValue(row.key)"
                    size="small"
                    :autosize="{ minRows: 2, maxRows: 8 }"
                    :placeholder="row.label"
                    @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                  />
                  <!-- 普通字段：单行输入，回车/失焦保存 -->
                  <t-input
                    v-else
                    :value="rawFieldValue(row.key)"
                    size="small"
                    :placeholder="row.empty ? row.label : ''"
                    @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                    @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
                  />
                </div>
                <!-- 该字段的 AI 审核建议内联卡片（分组审核结果 + 全局审核结果，按 field 匹配） -->
                <AiReviewCard
                  v-for="(item, i) in groupReviewItemsFor(group.title, row.key)"
                  :key="row.key + '-' + i"
                  :item="item"
                  :decision="aiDecisions[aiIndexOf(item)]"
                  @apply="applyAiSuggestionThenSave(item)"
                  @dismiss="dismissAiItem(aiIndexOf(item))"
                />
              </template>
              <!-- 本组审核中不属于任何已展示字段的建议（AI 返回 field 与组字段不对齐时的兜底，不丢内容） -->
              <template v-if="(aiGroupItems[group.title] ?? []).some(it => !group.rows.some(r => r.key === (it.payload?.field || it.payload?.fieldLabel)))">
                <AiReviewCard
                  v-for="(item, i) in (aiGroupItems[group.title] ?? []).filter(it => !group.rows.some(r => r.key === (it.payload?.field || it.payload?.fieldLabel)))"
                  :key="'grp-other-' + group.title + '-' + i"
                  :item="item"
                  :decision="aiDecisions[aiIndexOf(item)]"
                  @apply="applyAiSuggestionThenSave(item)"
                  @dismiss="dismissAiItem(aiIndexOf(item))"
                />
              </template>
            </div>
          </details>
          <!-- 无分组模板时兜底平铺（可编辑控件，与分组内一致） -->
          <div v-if="!browseFieldGroups.length && browseFieldRows.length" class="graph-explorer__detail-props">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailProps') }}</p>
            <template v-for="row in browseFieldRows" :key="row.key">
              <div class="graph-explorer__field-block" :class="{ 'is-empty': row.empty, 'graph-explorer__field-block--updated': aiUpdatedFields.has(row.key) }">
                <p class="graph-explorer__field-block-label">
                  {{ row.label }}<em v-if="row.required" class="graph-explorer__field-required">*</em>
                </p>
                <div v-if="row.type === 'tags'" class="graph-explorer__tag-editor">
                  <span v-for="tg in tagListOf(row.key)" :key="tg" class="graph-explorer__tag-item graph-explorer__tag-item--editable">
                    {{ tg }}
                    <button type="button" class="graph-explorer__tag-remove" @click="removeTag(row.key, tg)">✕</button>
                  </span>
                  <input class="graph-explorer__tag-input" :placeholder="t('knowledgeEditor.graphExplorer.tagAddPlaceholder')" @keydown.enter.prevent="onTagAdd(row.key, $event)" />
                </div>
                <t-textarea
                  v-else-if="row.type === 'multiline'"
                  :value="rawFieldValue(row.key)"
                  size="small"
                  :autosize="{ minRows: 2, maxRows: 8 }"
                  :placeholder="row.label"
                  @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                />
                <t-input
                  v-else
                  :value="rawFieldValue(row.key)"
                  size="small"
                  :placeholder="row.empty ? row.label : ''"
                  @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                  @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
                />
              </div>
            </template>
          </div>
          <p class="graph-explorer__detail-meta">
            {{ t('knowledgeEditor.graphExplorer.detailRelations', { n: nodeDegree(selectedNode.id) }) }}
          </p>
          <!-- AI 辅助审核：浏览模式直接对选中节点逐字段审（采纳即写画布+静默保存草稿） -->
          <div class="graph-explorer__ai-review">
            <t-button
              size="small"
              variant="dashed"
              :loading="aiReviewing"
              @click="runAiReview"
            >
              <template #icon><t-icon name="robot" /></template>
              {{ aiReviewItems.length ? t('knowledgeEditor.graphExplorer.aiReReview') : t('knowledgeEditor.graphExplorer.aiReview') }}
            </t-button>
            <div v-if="aiRanOnce && !aiReviewing && !aiReviewItems.length" class="graph-explorer__ai-clean">
              {{ t('knowledgeEditor.graphExplorer.aiAllClean') }}
            </div>
            <!-- 不属于任何已展示字段的建议（如 description 未在字段表出现时） -->
            <template v-if="aiReviewItems.length">
              <AiReviewCard
                v-for="(item, i) in aiReviewItems.filter(it => !browseFieldRows.some(r => r.key === (it.payload?.field || it.payload?.fieldLabel)))"
                :key="'browse-other-' + i"
                :item="item"
                :decision="aiDecisions[aiReviewItems.indexOf(item)]"
                @apply="applyAiSuggestionThenSave(item)"
                @dismiss="dismissAiItem(aiReviewItems.indexOf(item))"
              />
            </template>
          </div>
          <!-- 直接关联列表：点击跳转选中 -->
          <div v-if="nodeNeighbors(selectedNode.id).length" class="graph-explorer__neighbors">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.neighborsTitle') }}</p>
            <button
              v-for="nb in nodeNeighbors(selectedNode.id)"
              :key="nb.id"
              type="button"
              class="graph-explorer__neighbor-row"
              @click="focusNode(nb.id)"
            >
              <span class="graph-explorer__neighbor-arrow" :title="nb.direction">{{ nb.direction === 'out' ? '→' : '←' }}</span>
              <span class="graph-explorer__neighbor-name">{{ nb.name }}</span>
              <span class="graph-explorer__neighbor-type">{{ nb.edgeType }}</span>
            </button>
          </div>
          <!-- props 兜底表：仅当无 schema 字段定义时才用裸 key 展示（有 schema 时与上方字段表重复） -->
          <div v-if="!browseFieldRows.length && nodePropEntries(selectedNode).length" class="graph-explorer__detail-props">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailProps') }}</p>
            <dl class="graph-explorer__props-table">
              <template v-for="[key, value] in nodePropEntries(selectedNode)" :key="key">
                <dt>{{ key }}</dt>
                <dd>{{ formatPropValue(value) }}</dd>
              </template>
            </dl>
          </div>
          <!-- 原始数据（对齐 graph-builder 📦 raw 折叠块）：底层字段完整可查证 -->
          <details class="graph-explorer__detail-group graph-explorer__raw">
            <summary class="graph-explorer__detail-group-title">{{ t('knowledgeEditor.graphExplorer.detailRaw') }}</summary>
            <pre class="graph-explorer__raw-pre">{{ rawNodeJson(selectedNode) }}</pre>
          </details>
        </template>
      </div>

      <!-- 选中边详情 -->
      <div v-else-if="selectedEdge" class="graph-explorer__panel">
        <div class="graph-explorer__detail-head">
          <t-icon name="link" size="14px" class="graph-explorer__detail-dot-icon" />
          <span class="graph-explorer__detail-name">{{ edgeTypeDisplay(selectedEdge.type) }}</span>
          <t-tag size="small" variant="light">{{ t('knowledgeEditor.graphExplorer.detailEdge') }}</t-tag>
          <button type="button" class="graph-explorer__detail-close" @click="selectedEdge = null">
            <t-icon name="close" size="14px" />
          </button>
        </div>
        <div class="graph-explorer__detail-id">ID：{{ selectedEdge.id }} · {{ selectedEdge.type }}</div>
        <p v-if="edgeTypeDesc(selectedEdge.type)" class="graph-explorer__detail-typedesc">{{ edgeTypeDesc(selectedEdge.type) }}</p>
        <div class="graph-explorer__detail-endpoints">
          <span class="graph-explorer__endpoint" :title="selectedEdge.source">{{ nodeName(selectedEdge.source) }}</span>
          <t-icon name="arrow-right" size="14px" class="graph-explorer__endpoint-arrow" />
          <span class="graph-explorer__endpoint" :title="selectedEdge.target">{{ nodeName(selectedEdge.target) }}</span>
        </div>

        <!-- 编辑模式：改关系类型 / schema 字段编辑 / 删除边 -->
        <template v-if="editMode">
          <div class="graph-explorer__edit-field">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.edgeTypeLabel') }}</p>
            <t-select
              :value="selectedEdge.type"
              :options="availableEdgeTypes.map(t2 => ({ label: t2, value: t2 }))"
              size="small"
              @change="changeEdgeType"
            />
          </div>
          <!-- 边 schema 字段（依据/负责人/状态/权重等，按模板 edge_types[].fields 渲染） -->
          <div
            v-for="field in currentEdgeFields"
            :key="field.key"
            class="graph-explorer__edit-field-group"
          >
            <p class="graph-explorer__edit-field-label">
              {{ field.label }}<em v-if="field.required" class="graph-explorer__edit-required">*</em>
            </p>
            <t-select
              v-if="field.type === 'enum'"
              :value="edgeFieldValueOf(field) || undefined"
              :options="(field.options || []).map(o => ({ label: o, value: o }))"
              size="small"
              clearable
              :placeholder="field.label"
              @change="(v: unknown) => setEdgeFieldValue(field, String(v ?? ''))"
            />
            <t-textarea
              v-else-if="field.type === 'multiline'"
              :value="edgeFieldValueOf(field)"
              size="small"
              :autosize="{ minRows: 2, maxRows: 5 }"
              :placeholder="field.label"
              @change="(v: string) => setEdgeFieldValue(field, v)"
            />
            <t-input
              v-else
              :value="edgeFieldValueOf(field)"
              size="small"
              :placeholder="field.type === 'tags' ? t('knowledgeEditor.graphExplorer.tagsPlaceholder') : field.label"
              @change="(v: string) => setEdgeFieldValue(field, v)"
            />
          </div>
          <div class="graph-explorer__edit-actions">
            <t-popconfirm
              :content="t('knowledgeEditor.graphExplorer.edgeDeleteConfirm')"
              @confirm="deleteSelectedEdge"
            >
              <t-button size="small" theme="danger" variant="outline">
                {{ t('knowledgeEditor.graphExplorer.edgeDelete') }}
              </t-button>
            </t-popconfirm>
          </div>
        </template>
        <template v-else>
          <!-- 浏览模式：边 schema 字段（可编辑控件，graph-builder 同款） -->
          <div v-if="browseEdgeRows.length" class="graph-explorer__detail-props">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailProps') }}</p>
            <div v-for="row in browseEdgeRows" :key="row.key" class="graph-explorer__field-block" :class="{ 'is-empty': row.empty }">
              <p class="graph-explorer__field-block-label">{{ row.label }}</p>
              <t-textarea
                v-if="row.type === 'multiline'"
                :value="rawEdgeFieldValue(row.key)"
                size="small"
                :autosize="{ minRows: 2, maxRows: 6 }"
                :placeholder="row.label"
                @change="(v: string) => onEdgeFieldEdit(row.key, v, { defer: true })"
              />
              <t-input
                v-else
                :value="rawEdgeFieldValue(row.key)"
                size="small"
                :placeholder="row.empty ? row.label : ''"
                @change="(v: string) => onEdgeFieldEdit(row.key, v, { defer: true })"
                @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
              />
            </div>
          </div>
          <!-- 边的原始数据折叠块 -->
          <details class="graph-explorer__detail-group graph-explorer__raw">
            <summary class="graph-explorer__detail-group-title">{{ t('knowledgeEditor.graphExplorer.detailRaw') }}</summary>
            <pre class="graph-explorer__raw-pre">{{ rawEdgeJson(selectedEdge) }}</pre>
          </details>
        </template>
      </div>

      <!-- 未选中提示 -->
      <div v-else class="graph-explorer__panel graph-explorer__panel--empty">
        <p class="graph-explorer__panel-empty">{{ t('knowledgeEditor.graphExplorer.selectHint') }}</p>
      </div>
    </aside>
    </div>

    <!-- 连线关系类型选择 -->
    <t-dialog
      v-model:visible="edgeTypeDialogVisible"
      :header="t('knowledgeEditor.graphExplorer.edgeTypeDialogTitle')"
      width="400px"
      :confirm-btn="{ content: t('knowledgeEditor.graphExplorer.edgeTypeConfirm'), theme: 'primary', disabled: !pendingEdgeType }"
      :cancel-btn="t('common.cancel')"
      @confirm="confirmConnect"
    >
      <p class="graph-explorer__edge-dialog-tip">
        {{ nodeName(pendingEdge?.source || '') }} → {{ nodeName(pendingEdge?.target || '') }}
      </p>
      <t-radio-group v-model="pendingEdgeType" class="graph-explorer__edge-types">
        <t-radio v-for="et in availableEdgeTypes" :key="et" :value="et" class="graph-explorer__edge-type-option">
          {{ et }}
        </t-radio>
      </t-radio-group>
    </t-dialog>

    <!-- 草稿历史：每次覆盖保存前自动归档的快照（可恢复） -->
    <t-drawer
      v-model:visible="draftHistoryVisible"
      :header="t('knowledgeEditor.graphExplorer.draftHistoryTitle')"
      size="480px"
      :footer="null"
      :close-btn="true"
    >
      <div v-if="draftHistoryLoading" class="graph-explorer__history-loading">
        <t-loading />
      </div>
      <template v-else-if="draftHistoryItems.length">
        <p class="graph-explorer__history-hint">{{ t('knowledgeEditor.graphExplorer.draftHistoryHint') }}</p>
        <div
          v-for="item in draftHistoryItems"
          :key="item.file"
          class="graph-explorer__history-item"
        >
          <div class="graph-explorer__history-meta">
            <span class="graph-explorer__history-time">{{ formatHistoryTime(item.savedAt) }}</span>
            <span class="graph-explorer__history-counts">
              {{ t('knowledgeEditor.graphExplorer.draftHistoryCounts', { n: item.nodes, m: item.edges }) }}
            </span>
          </div>
          <t-popconfirm
            :content="t('knowledgeEditor.graphExplorer.draftHistoryRestoreConfirm')"
            @confirm="restoreDraftSnapshot(item.file)"
          >
            <t-button size="small" variant="outline" theme="primary" :loading="restoringFile === item.file">
              {{ t('knowledgeEditor.graphExplorer.draftHistoryRestore') }}
            </t-button>
          </t-popconfirm>
        </div>
      </template>
      <p v-else class="graph-explorer__history-empty">
        {{ t('knowledgeEditor.graphExplorer.draftHistoryEmpty') }}
      </p>
    </t-drawer>

    <!-- 构建图谱抽屉：选文档 → 选模板 → 本地模拟抽取 → 结果摘要 -->
    <t-drawer
      v-model:visible="buildDrawerVisible"
      :header="t('knowledgeEditor.graphExplorer.buildTitle')"
      size="520px"
      :footer="null"
      :close-btn="true"
    >
      <t-steps :current="buildStage" readonly class="graph-explorer__steps">
        <t-step-item :title="t('knowledgeEditor.graphExplorer.stepSetup')" />
        <t-step-item :title="t('knowledgeEditor.graphExplorer.stepBuild')" />
        <t-step-item :title="t('knowledgeEditor.graphExplorer.stepDone')" />
      </t-steps>

      <template v-if="buildStage === 0">
        <div class="graph-explorer__section">
          <p class="graph-explorer__section-title">
            {{ t('knowledgeEditor.graphExplorer.docsHint') }}
            <t-tag
              v-if="gbConnected"
              size="small"
              theme="success"
              variant="light-outline"
              class="graph-explorer__connected-badge"
            >
              {{ t('knowledgeEditor.graphExplorer.connectedBadge') }}
            </t-tag>
          </p>
          <t-checkbox-group v-model="selectedDocIds" class="graph-explorer__docs">
            <t-loading :loading="docsLoading" size="small" class="graph-explorer__docs-loading">
              <t-checkbox v-for="doc in kbDocuments" :key="doc.id" :value="doc.id" :label="doc.name" />
            </t-loading>
          </t-checkbox-group>
          <p v-if="!docsLoading && kbDocuments.length === 0" class="graph-explorer__empty">
            {{ t('knowledgeEditor.graphExplorer.docsEmpty') }}
          </p>
        </div>
        <div class="graph-explorer__section">
          <p class="graph-explorer__section-title">{{ t('knowledgeEditor.graphExplorer.templateHint') }}</p>
          <t-radio-group v-model="selectedTemplateId" class="graph-explorer__templates">
            <t-radio
              v-for="tpl in templates"
              :key="tpl.key"
              :value="tpl.key"
              :disabled="templateLocked"
              class="graph-explorer__template"
              :title="templateLocked
                ? t('knowledgeEditor.graphExplorer.templateLockedTip')
                : templateDesc(tpl)"
            >
              <div class="graph-explorer__template-body">
                <span class="graph-explorer__template-name">{{ templateLabel(tpl) }}</span>
                <span class="graph-explorer__template-desc">{{ templateDesc(tpl) }}</span>
              </div>
            </t-radio>
          </t-radio-group>
          <p v-if="templateLocked" class="graph-explorer__template-locked">
            {{ t('knowledgeEditor.graphExplorer.templateLockedTip') }}
          </p>
        </div>
        <t-alert
          v-if="buildError"
          theme="error"
          class="graph-explorer__build-error"
          :message="buildError"
        />
        <t-button
          theme="primary"
          size="medium"
          class="graph-explorer__start"
          :disabled="selectedDocIds.length === 0 || !selectedTemplateId || (!gbConnected && !demoEnabled)"
          @click="startBuild"
        >
          {{ t('knowledgeEditor.graphExplorer.startBuild') }}
        </t-button>
      </template>

      <template v-else-if="buildStage === 1">
        <div class="graph-explorer__progress">
          <t-progress :percentage="buildPercent" theme="plump" :status="buildPercent >= 100 ? 'success' : 'active'" />
          <p class="graph-explorer__progress-text">{{ buildPhaseText }}</p>
          <p class="graph-explorer__progress-hint">
            {{ t(gbConnected ? 'knowledgeEditor.graphExplorer.buildingHintReal' : 'knowledgeEditor.graphExplorer.buildingHint') }}
          </p>
        </div>
      </template>

      <template v-else>
        <div class="graph-explorer__result">
          <p class="graph-explorer__result-title">{{ t('knowledgeEditor.graphExplorer.resultTitle') }}</p>
          <div class="graph-explorer__result-nums">
            <div class="graph-explorer__result-num">
              <span class="graph-explorer__result-value">{{ buildVersion?.node_count }}</span>
              <span class="graph-explorer__result-label">{{ t('knowledgeEditor.graphExplorer.resultEntities') }}</span>
            </div>
            <div class="graph-explorer__result-num">
              <span class="graph-explorer__result-value">{{ buildVersion?.edge_count }}</span>
              <span class="graph-explorer__result-label">{{ t('knowledgeEditor.graphExplorer.resultRelations') }}</span>
            </div>
          </div>
          <p v-if="buildVersion" class="graph-explorer__result-version">
            {{ t('knowledgeEditor.graphExplorer.resultVersionLine', { version: buildVersion.version }) }}
          </p>
          <p class="graph-explorer__section-title">{{ t('knowledgeEditor.graphExplorer.resultGroups') }}</p>
          <div class="graph-explorer__result-groups">
            <t-tag
              v-for="group in buildReport?.groups || []"
              :key="group.name"
              size="small"
              variant="light"
              class="graph-explorer__group-tag"
            >
              {{ group.name }} {{ group.count }}
            </t-tag>
          </div>
          <p class="graph-explorer__publish-note">
            <t-icon name="info-circle" size="14px" />
            {{ t(realBuildOk ? 'knowledgeEditor.graphExplorer.publishNoteReal' : 'knowledgeEditor.graphExplorer.publishNote') }}
          </p>
          <t-button theme="primary" size="medium" block @click="refreshAfterBuild">
            {{ t('knowledgeEditor.graphExplorer.refreshGraph') }}
          </t-button>
        </div>
      </template>
    </t-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import { MessagePlugin, DialogPlugin } from 'tdesign-vue-next';
import { useI18n } from 'vue-i18n';
import { listKnowledgeFiles } from '@/api/knowledge-base';
import { post as httpPost, get as httpGet } from '@/utils/request';
import { isGraphDemoEnabled } from '@/utils/graphDemoMode';
import {
  fetchGraphDocument,
  fetchGraphTemplates,
  fetchAssetTemplate,
  realBuildGraph,
  saveGraphDraft,
  type GraphDocument,
  type GraphMeta,
  type GraphTemplate,
  type GraphVersion,
  type GraphBuildReport,
} from '@/api/graph-builder';
import {
  demoBuildReport,
  demoGraphDocument,
  demoGraphTemplates,
  demoSessionBuildDocument,
  getSessionBuildVersion,
  registerRealBuild,
  registerSessionBuild,
} from '@/api/graph-builder/mock';
import { useGraphCanvas } from './useGraphCanvas';
import {
  computeCentrality,
  detectCommunities,
  findConnectedComponents,
  detectCycles,
  kCoreDecomposition,
  computeDegreeDistribution,
} from './graphAnalysis';
import {
  layoutFruchterman,
  layoutConcentric,
  layoutColumns,
  layoutGrid,
  layoutGeo,
  type LayoutNode,
  type LayoutEdge,
} from './graphLayout';
import DomainTreePanel from './DomainTreePanel.vue';
import SceneListEditor from './SceneListEditor.vue';
import AiReviewCard from './AiReviewCard.vue';
import SceneView from './SceneView.vue';

const props = defineProps<{ knowledgeBaseId: string }>();
const { t, te } = useI18n();

const canvasUrl = `${import.meta.env.BASE_URL}tools/graph-intent-visual.html?embed=1`;
const canvasFrame = ref<HTMLIFrameElement | null>(null);
const { frameReady, post, onCanvasMessage } = useGraphCanvas(canvasFrame);

// 演示数据默认关闭：只有 VITE_GRAPH_DEMO_MODE=true 的演示构建才允许 mock
// 回退。生产构建里任何上游失败都必须显示为错误，而不是一张假图。
const demoEnabled = isGraphDemoEnabled(import.meta.env.VITE_GRAPH_DEMO_MODE);
const demoMode = ref(false);
const graphDoc = ref<GraphDocument | null>(null);
const graphMeta = ref<GraphMeta>({});
// 加载失败占位：fetch 失败且演示数据也渲染失败、或画布渲染报错时置位
const loadError = ref('');
/** 布局模式（对齐 graph-builder LAYOUT_OPTIONS 的 10 种；tree/dagre 由 vis hierarchical 承载） */
type LayoutMode = 'force' | 'hierarchical' | 'hierarchical-lr' | 'radial' | 'clustered'
  | 'fruchterman' | 'concentric' | 'columns' | 'grid' | 'geo';
/** 父页算好坐标后经 applyLayout 下发的布局（画布侧同步在 COORD_LAYOUT_MODES） */
const COORD_LAYOUTS = new Set<LayoutMode>(['radial', 'clustered', 'fruchterman', 'concentric', 'columns', 'grid', 'geo']);
const layoutMode = ref<LayoutMode>('hierarchical');
const searchText = ref('');
const selectedNode = ref<{ id: string; name: string; type: string; description?: string; props?: Record<string, unknown> } | null>(null);
const selectedEdge = ref<{ id: string; type: string; source: string; target: string; props?: Record<string, unknown> } | null>(null);

const nodeCount = computed(() => graphDoc.value?.nodes.length || 0);
const nodeName = (id: string) => graphDoc.value?.nodes.find(n => n.id === id)?.name || id;

/* ---------- 图分析（对齐 graph-builder：6 类图算法，纯本地计算） ---------- */
type AnalysisKind = 'centrality' | 'communities' | 'connected' | 'cycles' | 'kcore' | 'degree';
interface AnalysisItem {
  id: string;
  label: string;
  value: string | number;
  extra?: string;
  /** 点击榜单项时定位到的节点（社区/连通分量/环取代表节点） */
  focusId?: string;
}
const analysisOpen = ref(false);
const analysisType = ref<AnalysisKind>('centrality');
const analysisResult = ref<{ label: string; items: AnalysisItem[] } | null>(null);

const runAnalysis = () => {
  const doc = graphDoc.value;
  if (!doc || !doc.nodes.length) {
    analysisResult.value = null;
    return;
  }
  const label = (id: string) => doc.nodes.find(n => n.id === id)?.name || id;
  let result: { label: string; items: AnalysisItem[] };

  if (analysisType.value === 'centrality') {
    const r = computeCentrality(doc.nodes, doc.edges);
    const items = Array.from(r.betweennessCentrality.entries())
      .sort((a, b) => b[1] - a[1]).slice(0, 15)
      .map(([id, bt]) => {
        const deg = r.degreeCentrality.get(id) ?? 0;
        const close = r.closenessCentrality.get(id) ?? 0;
        return {
          id, label: label(id), value: bt.toFixed(3), focusId: id,
          extra: `度=${deg.toFixed(2)} 接近=${close.toFixed(3)} 介数=${bt.toFixed(3)}`,
        };
      });
    result = { label: t('knowledgeEditor.graphExplorer.analysisResultCentrality'), items };
  } else if (analysisType.value === 'communities') {
    const r = detectCommunities(doc.nodes, doc.edges);
    const items = r.communities.map(c => ({
      id: `community-${c.communityId}`,
      label: t('knowledgeEditor.graphExplorer.analysisCommunity', { n: c.communityId + 1 }),
      value: c.size,
      extra: c.nodeIds.map(label).join('、').slice(0, 60),
      focusId: c.nodeIds[0],
    }));
    result = {
      label: t('knowledgeEditor.graphExplorer.analysisResultCommunities', { n: r.count }) + ` · Q=${r.modularity.toFixed(3)}`,
      items,
    };
  } else if (analysisType.value === 'connected') {
    const r = findConnectedComponents(doc.nodes, doc.edges);
    const items = r.components.map((c, i) => ({
      id: `comp-${i}`,
      label: t('knowledgeEditor.graphExplorer.analysisComponent', { n: i + 1 }),
      value: c.size,
      extra: c.nodeIds.map(label).join('、').slice(0, 60),
      focusId: c.nodeIds[0],
    }));
    result = { label: t('knowledgeEditor.graphExplorer.analysisResultConnected', { n: r.count }), items };
  } else if (analysisType.value === 'cycles') {
    const r = detectCycles(doc.nodes, doc.edges);
    const items = r.cycles.slice(0, 10).map((c, i) => ({
      id: `cycle-${i}`,
      label: t('knowledgeEditor.graphExplorer.analysisCycle', { n: i + 1 }),
      value: c.length,
      extra: c.map(label).join(' → '),
      focusId: c[0],
    }));
    result = {
      label: r.hasCycle
        ? t('knowledgeEditor.graphExplorer.analysisResultCyclesFound', { n: r.cycles.length })
        : t('knowledgeEditor.graphExplorer.analysisResultCyclesNone'),
      items,
    };
  } else if (analysisType.value === 'kcore') {
    const r = kCoreDecomposition(doc.nodes, doc.edges);
    const items = Array.from(r.coreness.entries())
      .sort((a, b) => b[1] - a[1]).slice(0, 15)
      .map(([id, coreness]) => ({
        id, label: label(id), value: coreness, focusId: id,
        extra: `K-Core=${coreness}`,
      }));
    result = { label: t('knowledgeEditor.graphExplorer.analysisResultKcore', { n: r.maxCoreness }), items };
  } else {
    const r = computeDegreeDistribution(doc.nodes, doc.edges);
    const items = r.nodes
      .sort((a, b) => b.totalDegree - a.totalDegree).slice(0, 15)
      .map(n => ({
        id: n.nodeId, label: label(n.nodeId), value: n.totalDegree, focusId: n.nodeId,
        extra: `入度=${n.inDegree} 出度=${n.outDegree}`,
      }));
    result = { label: t('knowledgeEditor.graphExplorer.analysisResultDegree', { n: r.averageDegree.toFixed(2) }), items };
  }
  analysisResult.value = result;
};

const onAnalysisItemClick = (item: AnalysisItem) => {
  if (item.focusId) focusNode(item.focusId);
};

/* ---------- 节点编辑（编辑模式下的属性面板） ---------- */
interface EditingNode {
  id: string;
  name: string;
  description: string;
  props: Record<string, unknown>;
}
const editingNode = ref<EditingNode | null>(null);
const editingNodeProps = computed(() => {
  const e = editingNode.value;
  if (!e) return [];
  return Object.entries(e.props ?? {})
    .filter(([k]) => !PROP_HIDDEN_KEYS.has(k))
    .slice(0, 30)
    .map(([key, v]) => ({ key, value: formatPropValue(v) }));
});


const updateEditingProp = (key: string, value: string) => {
  const e = editingNode.value;
  if (!e) return;
  e.props = { ...e.props, [key]: value };
};

const saveNodeEdit = () => {
  const e = editingNode.value;
  if (!e || !e.name.trim()) {
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.editNamePlaceholder'));
    return;
  }
  const source = graphDoc.value?.nodes.find(n => n.id === e.id);
  if (!source) return;
  post({
    type: 'updateNode',
    node: toPlain({
      id: e.id,
      label: e.name.trim(),
      fullLabel: e.name.trim(),
      title: e.name.trim(),
      description: e.description.trim(),
      nodeType: source.type,
      props: e.props,
    }),
  });
  // 同步本地 graphDoc（保存前后续操作一致）
  source.name = e.name.trim();
  source.description = e.description.trim();
  source.props = { ...e.props };
  selectedNode.value = { ...selectedNode.value!, name: source.name, description: source.description, props: source.props };
  dirty.value = true;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.editSaved'));
};

const deleteSelectedNode = () => {
  const e = editingNode.value;
  if (!e) return;
  post({ type: 'removeNode', nodeId: e.id });
  // 同步本地 graphDoc
  if (graphDoc.value) {
    graphDoc.value.nodes = graphDoc.value.nodes.filter(n => n.id !== e.id);
    graphDoc.value.edges = graphDoc.value.edges.filter(
      edge => edge.source !== e.id && edge.target !== e.id,
    );
  }
  editingNode.value = null;
  selectedNode.value = null;
  dirty.value = true;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.editDeleted'));
};

/* ---------- 边编辑：改类型 / 删除 ---------- */
const changeEdgeType = (type: unknown) => {
  const se = selectedEdge.value;
  const t2 = String(type || '');
  if (!se || !t2 || t2 === se.type) return;
  // 画布无更新边的专用消息：删除重建（保持端点不变）。
  // props 必须随重建带回，否则边的 schema 字段（依据/负责人/权重）全丢。
  post({ type: 'removeEdge', edgeId: se.id });
  post({
    type: 'addEdge',
    edge: {
      id: se.id,
      from: se.source,
      to: se.target,
      edgeType: t2,
      props: se.props ? toPlain(se.props) : {},
      label: '',
      color: { color: '#C8CED8', highlight: '#6E9BE8', hover: '#8C96A5', opacity: 0.85 },
      width: 1.2,
      font: { size: 10, color: '#8C96A5', strokeWidth: 3, strokeColor: '#ffffff' },
      arrows: { to: { enabled: true, scaleFactor: 0.4 } },
      smooth: { enabled: true, type: 'continuous' },
    },
  });
  const local = graphDoc.value?.edges.find(e => e.id === se.id);
  if (local) local.type = t2;
  selectedEdge.value = { ...se, type: t2 };
  dirty.value = true;
};

const deleteSelectedEdge = () => {
  const se = selectedEdge.value;
  if (!se) return;
  post({ type: 'removeEdge', edgeId: se.id });
  if (graphDoc.value) {
    graphDoc.value.edges = graphDoc.value.edges.filter(e => e.id !== se.id);
  }
  selectedEdge.value = null;
  dirty.value = true;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.edgeDeleted'));
};

/* ---------- 右侧栏：类型分布 / 打分快照 / AI 辅助审核 ---------- */
const typeDistribution = computed(() => {
  const counts = new Map<string, number>();
  for (const n of graphDoc.value?.nodes ?? []) {
    const k = n.type || 'other';
    counts.set(k, (counts.get(k) || 0) + 1);
  }
  return [...counts.entries()]
    .map(([type, count]) => ({ type, count }))
    .sort((a, b) => b.count - a.count);
});

const edgeTypeDistribution = computed(() => {
  const counts = new Map<string, number>();
  for (const e of graphDoc.value?.edges ?? []) {
    const k = e.type || 'related_to';
    counts.set(k, (counts.get(k) || 0) + 1);
  }
  return [...counts.entries()]
    .map(([type, count]) => ({ type, count }))
    .sort((a, b) => b.count - a.count);
});

/** 质检评分（对齐 graph-builder QualityPanel）：
 *  总分 + 等级 + 分类维度（结构完整性/召回素材/语义描述/图连通性）+ 改进建议 + 关键问题。
 *  后端 quality-scan 的 score.dimensions/advice 与 findings 全量下发，此前前端只取了一个总分。 */
interface QualityDimension {
  key: string;
  name: string;
  score: number | null;
  weight: number;
  issues: number;
  skipped: boolean;
}
interface QualityFindingLite {
  ruleId?: string;
  code?: string;
  title?: string;
  severity?: string;
  layer?: string;
  message?: string;
  suggestion?: string;
}
interface QualityScoreFull {
  overall: number | null;
  grade: string | null;
  blocking?: boolean;
  dimensions?: QualityDimension[];
  advice?: string[];
  rulesVersion?: string;
}
const sidebarScore = ref<QualityScoreFull | null>(null);
const sidebarFindings = ref<QualityFindingLite[]>([]);
const sidebarScoreLoading = ref(false);
/** 维度展示名（业务口径固定四维度，不随上游措辞漂移）：
 *  structure=结构完整性 / connectivity=图联通性 / recall=内容完整性 / semantic=语义充分性 */
const DIM_LABELS: Record<string, string> = {
  structure: '结构完整性',
  connectivity: '图联通性',
  recall: '内容完整性',
  semantic: '语义充分性',
};
const dimLabel = (dim: QualityDimension) => DIM_LABELS[dim.key] ?? dim.name;
const GRADE_LABELS: Record<string, string> = { A: '优秀', B: '良好', C: '合格', D: '偏弱', F: '不合格' };
const gradeLabel = computed(() => GRADE_LABELS[sidebarScore.value?.grade ?? ''] ?? sidebarScore.value?.grade ?? '-');
const gradeColor = computed(() => {
  const g = sidebarScore.value?.grade;
  if (g === 'A' || g === 'B') return '#2ba471';
  if (g === 'C') return '#e37318';
  return g ? '#d54941' : '#8C96A5';
});
/** 维度条颜色（graph-builder 同阈值：>=75 绿 / >=50 黄 / 其余红） */
const dimColor = (score: number | null, skipped?: boolean) => {
  const v = skipped || score === null ? 0 : score;
  return v >= 75 ? '#2ba471' : v >= 50 ? '#e37318' : '#d54941';
};
/** 问题严重度 → 颜色/文案 */
const sevMeta = (severity?: string) => {
  if (severity === 'error') return { color: '#d54941', label: '错误' };
  if (severity === 'warning') return { color: '#e37318', label: '警告' };
  return { color: '#0052d9', label: '提示' };
};
/** 关键问题列表：errors 优先，最多展示 3 条 */
const topFindings = computed(() => {
  const rank = (sev?: string) => (sev === 'error' ? 0 : sev === 'warning' ? 1 : 2);
  return [...sidebarFindings.value]
    .sort((a, b) => rank(a.severity) - rank(b.severity))
    .slice(0, 3);
});
const problemsCount = computed(() => sidebarFindings.value.length);

const loadSidebarScore = async () => {
  if (!props.knowledgeBaseId || sidebarScoreLoading.value) return;
  sidebarScoreLoading.value = true;
  try {
    const res = await httpPost<{
      success?: boolean;
      data?: {
        score?: QualityScoreFull | null;
        findings?: QualityFindingLite[];
        totalFindings?: number;
      } | null;
    }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/quality-scan`,
      {},
      { timeout: 120000 },
    );
    const data = res?.data ?? null;
    sidebarScore.value = data?.score ?? null;
    sidebarFindings.value = data?.findings ?? [];
  } catch {
    sidebarScore.value = null;
    sidebarFindings.value = [];
  } finally {
    sidebarScoreLoading.value = false;
  }
};

/* ---------- AI 辅助审核（逐字段建议） ---------- */
interface AiReviewItem {
  /** 上游真实结构：字段都在 payload 里（对齐 graph-builder NodeReviewItem） */
  id?: string;
  payload: {
    field?: string;
    fieldLabel?: string;
    issueType?: string;
    issue: string;
    suggestion?: string;
    newValue?: string;
    severity?: 'error' | 'warning' | 'info';
  };
}
const aiReviewing = ref(false);
const aiReviewItems = ref<AiReviewItem[]>([]);
/** 决策状态留存（graph-builder InlineReviewCard 同款）：采纳/忽略后不消失，显示状态徽标 */
type AiDecision = 'accepted' | 'ignored';
const aiDecisions = ref<Record<number, AiDecision>>({});
/** 本轮是否已经跑过审核（用于"全部无问题"横幅） */
const aiRanOnce = ref(false);
/** 采纳后已更新的字段 key（浏览态详情行高亮"刚被 AI 更新"） */
const aiUpdatedFields = ref<Set<string>>(new Set());
/** ===== 分组级 AI 审核（graph-builder PropertyPanel「AI辅助审核编辑」同款）===== */
/** 正在审核的分组 key 集合（按钮 loading 态） */
const aiGroupRunning = ref<Set<string>>(new Set());
/** 分组 → 该组字段的审核建议（内联渲染在对应字段下方） */
const aiGroupItems = ref<Record<string, AiReviewItem[]>>({});
/** 分组 → 是否已审核过（控制组内"未发现问题"绿条） */
const aiGroupRan = ref<Set<string>>(new Set());
/** 分组审核入口：只审该组的字段（graph-builder handleNodeReview 同款请求） */
const runGroupReview = async (groupKey: string, fieldKeys: string[]) => {
  const se = selectedNode.value;
  if (!se || aiGroupRunning.value.has(groupKey)) return;
  aiGroupRunning.value = new Set(aiGroupRunning.value).add(groupKey);
  try {
    const source = graphDoc.value?.nodes.find(n => n.id === se.id);
    const res = await httpPost<{ success?: boolean; data?: { items?: AiReviewItem[] } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/node-review`,
      {
        element: {
          kind: 'node',
          id: se.id,
          data: {
            name: se.name,
            description: se.description,
            ...(se.props ?? {}),
            ...(source?.type ? { type: source.type } : {}),
          },
        },
        groupKey,
        fields: fieldKeys,
      },
      { timeout: 190000 },
    );
    const items = (res?.data?.items ?? []).map((raw: AiReviewItem) => ({ id: raw.id, payload: raw.payload ?? {} }));
    // 合并保留已决策的条目（graph-builder 按 field 合并已决策项）
    const prevItems = aiGroupItems.value[groupKey] ?? [];
    const decidedByField = new Map<string, AiReviewItem>();
    prevItems.forEach((it) => {
      if (aiDecisions.value[aiIndexOf(it)] !== undefined) decidedByField.set(it.payload?.field || '', it);
    });
    const merged = items.map((n) => {
      const d = decidedByField.get(n.payload?.field || '');
      return d ? d : n;
    });
    aiGroupItems.value = { ...aiGroupItems.value, [groupKey]: merged };
    aiGroupRan.value = new Set(aiGroupRan.value).add(groupKey);
    if (!items.length) MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiGroupClean'));
    else MessagePlugin.info(t('knowledgeEditor.graphExplorer.aiGroupFound', { n: items.length }));
  } catch (err) {
    MessagePlugin.error((err as { message?: string })?.message || t('knowledgeEditor.graphExplorer.aiReviewFailed'));
  } finally {
    const s = new Set(aiGroupRunning.value);
    s.delete(groupKey);
    aiGroupRunning.value = s;
  }
};
/** 全局条目索引（决策 map 的 key 用数组下标，跨列表保持一致） */
const aiIndexOf = (it: AiReviewItem) => {
  const all = [...aiReviewItems.value, ...Object.values(aiGroupItems.value).flat()];
  return all.indexOf(it);
};
/** 某分组某字段的内联建议：分组审核结果优先，全局审核结果补充（按 id 去重） */
const groupReviewItemsFor = (groupKey: string, fieldKey: string): AiReviewItem[] => {
  const grp = (aiGroupItems.value[groupKey] ?? []).filter(it => (it.payload?.field || it.payload?.fieldLabel) === fieldKey);
  const global = aiReviewItems.value.filter(it => (it.payload?.field || it.payload?.fieldLabel) === fieldKey && !grp.some(g => g.id === it.id));
  return [...grp, ...global];
};
/** ===== 浏览态内联编辑（graph-builder BlockField：每个字段就是输入控件，直接改）===== */
/** 字段原始值（未格式化，供输入控件绑定） */
const rawFieldValue = (key: string): string => {
  const se = selectedNode.value;
  const v = (se?.props || {})[key];
  if (v == null) return '';
  if (Array.isArray(v)) return v.join(',');
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};
/** 枚举字段的可选项 */
const fieldOptionsOf = (key: string): string[] => {
  const se = selectedNode.value;
  const f = (nodeSchemaFields.value[se?.type || ''] ?? []).find(x => x.key === key);
  return f?.options ?? [];
};
/** 字段编辑落库：写本地 graphDoc + 推画布 + 静默保存草稿（不弹窗，不打断） */
const onFieldEdit = async (key: string, value: string, opts?: { defer?: boolean }) => {
  const se = selectedNode.value;
  if (!se) return;
  const old = rawFieldValue(key);
  if (old === value) return; // 无变化不触发保存
  // 字段类型归一：tags/数组字段存回数组，对象字段尝试 JSON
  const f = (nodeSchemaFields.value[se.type || ''] ?? []).find(x => x.key === key);
  let stored: unknown = value;
  if (f?.type === 'tags') {
    stored = value.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (value.startsWith('{') || value.startsWith('[')) {
    try { stored = JSON.parse(value); } catch { /* 保持字符串 */ }
  }
  const source = graphDoc.value?.nodes.find(n => n.id === se.id);
  if (!source) return;
  source.props = { ...(source.props || {}), [key]: stored };
  pushNodeToCanvas(se.id, { props: source.props });
  dirty.value = true;
  // 静默保存（与 AI 采纳同一条持久化路径；defer 用于输入过程中的变更，也落但不提示）
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
    }
  } catch (e) {
    console.error('[GraphExplorer] field edit silent save failed:', e);
  }
  if (!opts?.defer) MessagePlugin.success(t('knowledgeEditor.graphExplorer.fieldEditSaved'));
};
/** tags 增删（graph-builder TagsInput 同款） */
const removeTag = (key: string, tag: string) => {
  const cur = tagListOf(key);
  onFieldEdit(key, cur.filter(x => x !== tag).join(','));
};
/** scenes 场景卡编辑（SceneView @change）：写节点 + 推画布 + 静默保存 */
const onScenesEdit = async (v: string) => {
  const se = selectedNode.value;
  if (!se) return;
  const source = graphDoc.value?.nodes.find(n => n.id === se.id);
  if (!source) return;
  source.props = { ...(source.props || {}), scenes: v };
  pushNodeToCanvas(se.id, { props: source.props });
  dirty.value = true;
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
    }
  } catch (e) {
    console.error('[GraphExplorer] scenes edit silent save failed:', e);
  }
};
const onTagAdd = (key: string, ev: Event) => {
  const inp = ev.target as HTMLInputElement;
  const v = (inp.value || '').trim();
  if (!v) return;
  const cur = tagListOf(key);
  if (cur.includes(v)) { inp.value = ''; return; }
  onFieldEdit(key, [...cur, v].join(','));
  inp.value = '';
};
/** 字段类型查询（浏览态 tags 渲染用） */
const fieldTypeOf = (key: string) => {
  const se = selectedNode.value;
  const f = (nodeSchemaFields.value[se?.type || ''] ?? []).find(x => x.key === key);
  return f?.type || '';
};
/** tags 字段的值数组（浏览态标签片） */
const tagListOf = (key: string): string[] => {
  const se = selectedNode.value;
  const v = (se?.props || {})[key];
  if (Array.isArray(v)) return v.map(String).slice(0, 12);
  if (typeof v === 'string' && v) return v.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean).slice(0, 12);
  return [];
};

const runAiReview = async () => {
  // 浏览模式可直接审: 无编辑态时从选中节点构造临时编辑对象（不切换编辑模式）
  if (!editingNode.value && selectedNode.value) {
    editingNode.value = {
      id: selectedNode.value.id,
      name: selectedNode.value.name,
      description: selectedNode.value.description || '',
      props: { ...(selectedNode.value.props || {}) },
    };
  }
  const e = editingNode.value;
  if (!e || aiReviewing.value) return;
  aiReviewing.value = true;
  aiReviewItems.value = [];
  aiDecisions.value = {};
  aiRanOnce.value = false;
  aiUpdatedFields.value = new Set();
  try {
    const source = graphDoc.value?.nodes.find(n => n.id === e.id);
    const res = await httpPost<{ success?: boolean; data?: { items?: AiReviewItem[] } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/node-review`,
      {
        element: {
          kind: 'node',
          id: e.id,
          data: {
            name: e.name,
            description: e.description,
            ...(e.props ?? {}),
            ...(source?.type ? { type: source.type } : {}),
          },
        },
      },
      { timeout: 190000 },
    );
    // 展平 payload：模板与采纳逻辑直接读顶层字段
    aiReviewItems.value = (res?.data?.items ?? []).map((raw: AiReviewItem) => ({
      id: raw.id,
      payload: raw.payload ?? {},
    }));
    if (!aiReviewItems.value.length) {
      MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiNoIssues'));
    }
    aiRanOnce.value = true;
  } catch (err) {
    MessagePlugin.error((err as { message?: string })?.message || t('knowledgeEditor.graphExplorer.aiReviewFailed'));
  } finally {
    aiReviewing.value = false;
  }
};

/** 把字段写入编辑对象；返回实际生效的修改，供画布更新 */
const applyPayloadToEditing = (pl: AiReviewItem['payload']) => {
  const e = editingNode.value;
  const field = pl.field || pl.fieldLabel || '';
  const val = pl.newValue || '';
  if (!e || !val) return null;
  if (field === 'name' || field === 'title') {
    e.name = val;
    return { name: val } as const;
  }
  if (field === 'description') {
    e.description = val;
    return { description: val } as const;
  }
  const props = { ...(e.props || {}), [field]: val };
  e.props = props;
  return { props } as const;
};

/** 把节点修改推到画布 iframe + 同步本地 graphDoc（采纳必须立即可见） */
/** postMessage 只收可结构化克隆的值：editingNode.props 等来自 Vue reactive
 *  的是 Proxy，直接发会抛 DataCloneError 且异常发生在消息发出前（画布收不到、
 *  采纳链路在 half-way 静默断掉）。统一深拷贝脱 Proxy。 */
const toPlain = <T>(v: T): T => JSON.parse(JSON.stringify(v)) as T;

const pushNodeToCanvas = (nodeId: string, patch: { name?: string; description?: string; props?: Record<string, unknown> }) => {
  const source = graphDoc.value?.nodes.find(n => n.id === nodeId);
  if (!source) return;
  const name = patch.name ?? source.name;
  post({
    type: 'updateNode',
    node: toPlain({
      id: nodeId,
      label: name,
      fullLabel: name,
      title: name,
      description: patch.description ?? source.description ?? '',
      nodeType: source.type,
      props: patch.props ?? source.props ?? {},
    }),
  });
  source.name = name;
  if (patch.description !== undefined) source.description = patch.description;
  if (patch.props) source.props = { ...patch.props };
  // 画布上的选中详情同步刷新
  if (selectedNode.value?.id === nodeId) {
    selectedNode.value = { ...selectedNode.value, name: source.name, description: source.description, props: source.props };
  }
};

/** 编辑模式采纳：写编辑对象 + 立即推画布 + 标脏（与手动改字段同一生效路径） */
const applyAiSuggestion = (item: AiReviewItem) => {
  const e = editingNode.value;
  const pl = item.payload || {};
  const idx = aiReviewItems.value.indexOf(item);
  const patch = applyPayloadToEditing(pl);
  if (!e || !patch) return;
  pushNodeToCanvas(e.id, patch);
  dirty.value = true;
  if (idx >= 0) aiDecisions.value = { ...aiDecisions.value, [idx]: 'accepted' };
  if (pl.field || pl.fieldLabel) aiUpdatedFields.value = new Set([...aiUpdatedFields.value, String(pl.field || pl.fieldLabel)]);
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiApplied'));
};

/** 浏览模式采纳：立即写画布与本地文档，并静默保存草稿（所见即所得，不等手动保存） */
const applyAiSuggestionThenSave = async (item: AiReviewItem) => {
  const e = editingNode.value;
  const pl = item.payload || {};
  const idx = aiReviewItems.value.indexOf(item);
  const patch = applyPayloadToEditing(pl);
  if (!e || !patch) return;
  pushNodeToCanvas(e.id, patch);
  dirty.value = true;
  if (idx >= 0) aiDecisions.value = { ...aiDecisions.value, [idx]: 'accepted' };
  if (pl.field || pl.fieldLabel) aiUpdatedFields.value = new Set([...aiUpdatedFields.value, String(pl.field || pl.fieldLabel)]);
  // 静默保存草稿：采纳即持久化，刷新/他人打开也能看到。
  // 数据直接用本地 graphDoc（pushNodeToCanvas 已把修改同步进去）而不是回画布取数：
  // requestCanvasData 的 3s 超时依赖 setTimeout，在后台 tab/不可见页面被浏览器
  // 节流冻结会导致 promise 悬挂、静默保存永不执行。graphDoc 与画布的差异只有
  // 拖拽坐标（不入库），采纳场景下字段修改已双向同步，graphDoc 即权威数据。
  let persisted = false;
  try {
    if (graphDoc.value && (graphDoc.value.nodes.length > 0 || graphDoc.value.edges.length > 0)) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
      persisted = true;
    }
  } catch (e) {
    // 静默保存失败不打断：脏标记保留，自动保存/手动保存兜底；但必须留痕可查
    console.error('[GraphExplorer] ai-accept silent save failed:', e);
  }
  // 保存失败时不得假报"已保存"——画布已更新是事实，持久化另说
  MessagePlugin.success(t(persisted ? 'knowledgeEditor.graphExplorer.aiAppliedSaved' : 'knowledgeEditor.graphExplorer.aiApplied'));
};

/** 已知悉：标记已忽略（保留卡片与状态，graph-builder 同款），不再可操作 */
const dismissAiItem = (idx: number) => {
  aiDecisions.value = { ...aiDecisions.value, [idx]: 'ignored' };
};

/* 节点模板字段表（只读展示）：过滤内部字段（id/name 等已在头部展示），数组/对象转 JSON 字符串 */
const PROP_HIDDEN_KEYS = new Set(['id', 'name', 'type', 'description', 'title']);
const nodePropEntries = (node: { props?: Record<string, unknown> }): Array<[string, unknown]> => {
  const entries = Object.entries(node.props ?? {}).filter(([k]) => !PROP_HIDDEN_KEYS.has(k));
  return entries.slice(0, 30);
};
const formatPropValue = (v: unknown): string => {
  if (v === null || v === undefined) return '-';
  if (typeof v === 'string') return v;
  if (typeof v === 'number' || typeof v === 'boolean') return String(v);
  try { return JSON.stringify(v); } catch { return String(v); }
};
/** 层级角色（node_role）：头部元信息展示，对齐 graph-builder 的类型角色标识 */
const nodeRoleOf = (node: { props?: Record<string, unknown> }): string => {
  const v = node.props?.node_role;
  return v == null || v === '' ? '' : String(v);
};
/** 原始数据 JSON（对齐 graph-builder 📦 raw 折叠块）：从 graphDoc 取完整原始对象 */
const rawNodeJson = (node: { id: string; props?: Record<string, unknown> }): string => {
  const origin = graphDoc.value?.nodes.find(n => n.id === node.id) ?? node;
  try { return JSON.stringify(origin, null, 2); } catch { return String(origin); }
};
const rawEdgeJson = (edge: { id: string; props?: Record<string, unknown> }): string => {
  const origin = graphDoc.value?.edges.find(e => e.id === edge.id) ?? edge;
  try { return JSON.stringify(origin, null, 2); } catch { return String(origin); }
};
const edgeCount = computed(() => graphDoc.value?.edges.length || 0);

/* ---------- 画布编辑（仅草稿状态开放）：编辑/连线/撤销/重做/保存草稿 ---------- */
const emit = defineEmits<{ (e: 'graph-saved'): void }>();

const editMode = ref(false);

// 选中节点变化时同步编辑副本（编辑模式下）
watch([selectedNode, editMode], () => {
  if (editMode.value && selectedNode.value) {
    const n = selectedNode.value;
    editingNode.value = {
      id: n.id,
      name: n.name,
      description: n.description || '',
      props: { ...(n.props ?? {}) },
    };
  } else {
    editingNode.value = null;
  }
}, { immediate: true });
const connectMode = ref(false);
const dirty = ref(false);
const savingDraft = ref(false);
const canEditCanvas = computed(() => !demoMode.value && graphMeta.value.status === 'draft');

const toggleEdit = () => {
  const next = !editMode.value;
  editMode.value = next;
  if (!next && connectMode.value) {
    connectMode.value = false;
    post({ type: 'setConnectMode', enabled: false });
  }
  post({ type: 'setReadOnly', enabled: !next });
};

const toggleConnect = () => {
  const next = !connectMode.value;
  connectMode.value = next;
  post({ type: 'setConnectMode', enabled: next });
};

const undoEdit = () => {
  if (post({ type: 'undo' })) dirty.value = true;
};

const redoEdit = () => {
  if (post({ type: 'redo' })) dirty.value = true;
};

/* ---------- 层级配色（唯一色源） ----------
 * 依据：
 *  - AntV G6 官方组织图规范：按层级着色，同层级同色；节点统一圆形（size 40、
 *    描边 2px）；节点文本放在节点下方；连线用低饱和灰、宽 1、透明度 0.6。
 *  - Okabe-Ito / Wong 2011《Nature Methods》色盲安全色板：8 色在红色盲、
 *    绿色盲、蓝黄色盲下两两可辨。这里只取其中 4 色，避免"逐节点轮换"
 *    造成的色彩噪音（此前 63 个叶子按 idx 轮换 4 色，是"配色很乱"的根因）。
 *
 * 设计规则（不再允许任何地方另起一套色）：
 *  L0 根   → 朱红 #D55E00（唯一焦点）
 *  L1 领域 → 深蓝 #0072B2
 *  L2 类目 → 蓝绿 #009E73
 *  L3 叶子 → 天蓝 #56B4E9（数量最多，选低刺激冷色后退）
 * 画布、右侧类型图例、左侧层级树、图层开关、详情头部色点全部走 levelColor()。
 * 模板 node_types[].style.color 仅用于非层级类型，避免模板紫色与画布打架。 */
const LEVEL_COLORS = ['#D55E00', '#0072B2', '#009E73', '#56B4E9'] as const;
/** 边类型的低饱和语义色：与右侧图层列表同色，画布上不再全是同一种灰 */
const EDGE_TYPE_COLORS: Record<string, string> = {
  has_child: '#C3CCD9',
  related_to: '#7FA8D9',
  confusable_with: '#D9A15B',
  same_as: '#5AA7A0',
};
const edgeTypeColor = (type?: string) => EDGE_TYPE_COLORS[String(type || '')] || '#C3CCD9';
/** 选中/搜索命中描边色：中性深色，不引入第 5 种色相破坏层级配色 */
const HIGHLIGHT_COLOR = '#1F2329';
const TYPE_LEVEL: Record<string, number> = {
  ROOT: 0, DOMAIN: 1, CATEGORY: 2, MODULE: 2, LEAF: 3,
};
const levelOfType = (type?: string) => {
  const k = String(type || '').toUpperCase();
  return TYPE_LEVEL[k] ?? 3;
};
const levelColor = (type?: string) => LEVEL_COLORS[levelOfType(type)] as string;
/** 节点半径（vis dot 的 size 是半径）：层级定基调，度数给枢纽额外权重。
 *  graph-builder 用 8+degree*1.5 做度数映射，我们保留四色层级语义，
 *  只把度数作为增量，避免枢纽和叶子一样小、又不会让叶子被度数噪声撑大。 */
const LEVEL_RADIUS = [20, 15, 11, 9] as const;
const levelRadius = (type?: string, degree = 0) => {
  const base = LEVEL_RADIUS[levelOfType(type)] as number;
  return base + (degree >= 4 ? Math.min(8, Math.sqrt(degree) * 1.8) : 0);
};
/** 给层级色加透明度：枢纽节点的同色柔光，避免再引入第 5 种色相 */
const withAlpha = (hex: string, alpha: number) => {
  const v = hex.replace('#', '');
  const full = v.length === 3 ? v.split('').map(x => x + x).join('') : v;
  const n = Number.parseInt(full, 16);
  return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${alpha})`;
};

/* 非层级业务类型（实体图谱 / 金融演示）的兜底色，保持旧行为 */
const TYPE_COLORS: Record<string, string> = {
  product: '#1667d9',
  share_class: '#4a9dff',
  fee_rate: '#d29922',
  redeem_rule: '#e07b39',
  trade_rule: '#8957e5',
  custodian: '#0f9d8c',
  sales_org: '#d9559e',
  risk_level: '#d54941',
  benchmark: '#8c8c8c',
  manager: '#2ba471',
  person: '#2ba471',
  organization: '#1667d9',
  concept: '#8957e5',
  event: '#d29922',
};
// 资产模板快照派生的类型样式/标签（含中文 label），loadGraph 成功后填充
const assetTypeStyle = reactive<Record<string, { color?: string; label?: string }>>({});
/** 层级类型一律用层级色；只有非层级类型才允许模板色覆盖 */
const nodeColor = (type?: string) => {
  const k = String(type || '').toUpperCase();
  if (TYPE_LEVEL[k] !== undefined) return levelColor(k);
  return assetTypeStyle[type || '']?.color || TYPE_COLORS[type || ''] || '#8C96A5';
};

const nodeTypeLabel = (type?: string) => {
  const styled = assetTypeStyle[type || ''];
  if (styled?.label) return styled.label;
  const key = `knowledgeEditor.graphExplorer.nodeTypes.${type}`;
  return te(key) ? t(key) : (type || '');
};

const nodeDegree = (id: string) =>
  graphDoc.value?.edges.filter(e => e.source === id || e.target === id).length || 0;

/* ---------- GraphDocument → 画布 payload ----------
 * 对 /graph 响应做全量防御：过滤非法/重复节点、悬空边，缺失字段给默认值，
 * 避免 undefined 进入画布导致渲染失败或画布空白。 */
const toCanvasPayload = (doc: GraphDocument) => {
  const rawNodes = Array.isArray(doc?.nodes) ? doc.nodes : [];
  const rawEdges = Array.isArray(doc?.edges) ? doc.edges : [];
  const seenIds = new Set<string>();
  /* 度数映射：graph-builder 会按度数放大节点，我们用它做层级之上的枢纽加成，
     同时给画布的聚类光晕/小地图提供权重。 */
  const degreeMap = new Map<string, number>();
  for (const e of rawEdges) {
    if (!e || typeof e !== 'object') continue;
    const s = String((e as any).source ?? '');
    const t = String((e as any).target ?? '');
    if (s) degreeMap.set(s, (degreeMap.get(s) || 0) + 1);
    if (t) degreeMap.set(t, (degreeMap.get(t) || 0) + 1);
  }
  const nodes = rawNodes
    .filter((n: any) => n && typeof n === 'object' && n.id !== undefined && n.id !== null && String(n.id) !== '')
    .filter((n: any) => {
      const id = String(n.id);
      if (seenIds.has(id)) return false; // vis-network 重复 id 会抛错
      seenIds.add(id);
      return true;
    })
    .map((n: any) => {
      const id = String(n.id);
      const type = String(n.type ?? '');
      const level = levelOfType(type);
      const c = levelColor(type);
      const name = String(n.name ?? n.id ?? '');
      const degree = degreeMap.get(id) || 0;
      /* 圆形节点 + 层级色 + 度数加权：叶子保持安静，枢纽在同色柔光里浮起。
         投影用层级色而非灰黑，避免深灰噪点把浅色画布弄脏。 */
      return {
        id,
        shape: 'dot',
        fullLabel: name,
        nodeType: type,
        level,
        degree,
        domain: nodeTypeLabel(type),
        color: {
          background: c,
          border: '#ffffff',
          highlight: { background: c, border: '#1F2329' },
          hover: { background: c, border: '#ffffff' },
        },
        borderWidth: 2,
        borderWidthSelected: 3,
        size: levelRadius(type, degree),
        shadow: {
          enabled: true,
          color: degree >= 4 ? withAlpha(c, 0.28) : 'rgba(15,23,42,0.10)',
          size: degree >= 4 ? 18 : 6,
          x: 0,
          y: degree >= 4 ? 0 : 2,
        },
        /* 渐进呈现（G6 设计指引：先概览、再放大看细节）：
           默认只显示结构节点标签，叶子标签在放大到一定比例后由画布自动补上；
           fullLabel 始终保留，供搜索、详情、放大显示使用。 */
        /* 保存过的手动布局位置：重载后还原，不然用户整理的布局一次刷新就没了 */
        ...(((n as any).x !== undefined && (n as any).y !== undefined)
          ? { x: Number((n as any).x), y: Number((n as any).y) }
          : {}),
        label: level <= 2 ? name : '',
        font: {
          color: level <= 2 ? '#1F2329' : '#475569',
          size: level === 0 ? 20 : level === 1 ? 17 : 15,
          face: 'inherit', strokeWidth: 5, strokeColor: '#ffffff',
          vadjust: level === 0 ? 4 : 3,
        },
        title: String(n.description || n.name || n.id || ''),
        props: (n.props && typeof n.props === 'object' ? n.props : {}) as Record<string, unknown>,
      };
    });
  const edges = rawEdges
    .filter((e: any) => e && typeof e === 'object'
      && e.source !== undefined && e.source !== null && String(e.source) !== ''
      && e.target !== undefined && e.target !== null && String(e.target) !== ''
      && seenIds.has(String(e.source)) && seenIds.has(String(e.target)))
    .map(e => ({
      id: String(e.id ?? `${e.source}->${e.target}`),
      from: String(e.source),
      to: String(e.target),
      /* 边类型存到独立字段，label 默认留空：82 条 has_child 灰色小字曾把画布铺满。
         edgeType 同时供图层过滤与保存草稿时还原类型使用。 */
      edgeType: String(e.type ?? 'related_to'),
      label: '',
      title: String(e.type ?? 'related_to'),
      color: { color: edgeTypeColor(e.type), highlight: '#6E9BE8', hover: '#6E9BE8', opacity: 0.9 },
      width: String(e.type ?? 'has_child') === 'has_child' ? 1.2 : 1.6,
      font: { size: 11, color: '#6B7280', strokeWidth: 3, strokeColor: '#ffffff' },
      arrows: { to: { enabled: true, scaleFactor: 0.4 } },
      smooth: { enabled: true, type: 'continuous' },
      // 边的 schema 字段随画布透传，保存草稿时带回
      props: ((e as any).props && typeof (e as any).props === 'object' ? (e as any).props : {}) as Record<string, unknown>,
    }));
  return {
    summary: { nodeCount: nodes.length, edgeCount: edges.length },
    graph: { nodes, edges },
  };
};

let pendingPayload: Record<string, unknown> | null = null;
const sendGraph = (doc: GraphDocument | null) => {
  if (!doc) return;
  try {
    const payload = toCanvasPayload(doc);
    const ok = post({ type: 'loadGraph', payload });
    if (!ok) pendingPayload = { type: 'loadGraph', payload };
    post({ type: 'setReadOnly', enabled: true });
    post({ type: 'setShowLabels', mode: showAllLabels.value ? 'all' : 'auto' });
  } catch (error) {
    // 映射/投递异常：给出可见错误态而不是静默空白
    console.error('[GraphExplorer] sendGraph failed:', error);
    loadError.value = t('knowledgeEditor.graphExplorer.loadFailed');
  }
};

watch(frameReady, ready => {
  if (ready && pendingPayload) {
    post(pendingPayload);
    pendingPayload = null;
    post({ type: 'setReadOnly', enabled: true });
    // 画布就绪后补发标签模式（sendGraph 时 iframe 可能尚未 ready，消息会被丢弃）
    post({ type: 'setShowLabels', mode: showAllLabels.value ? 'all' : 'auto' });
  }
});

onCanvasMessage(msg => {
  if (msg.type === 'nodeSelected' && msg.nodeData) {
    // 切换节点必须清空上一节点的 AI 审核状态：否则建议卡串台到新节点，
    // 且此时点采纳会把 A 节点的建议写进 B 节点（数据损坏）
    if (selectedNode.value?.id !== String((msg.nodeData as { id?: string }).id ?? '')) {
      aiReviewItems.value = [];
      aiDecisions.value = {};
      aiUpdatedFields.value = new Set();
      aiRanOnce.value = false;
      aiGroupItems.value = {};
      aiGroupRan.value = new Set();
    }
    const data = msg.nodeData as { id: string; label?: string; nodeType?: string; title?: string };
    const source = graphDoc.value?.nodes.find(n => n.id === data.id);
    selectedNode.value = {
      id: data.id,
      name: source?.name || data.label || data.id,
      type: source?.type || data.nodeType || '',
      description: source?.description,
      props: source?.props,
    };
    selectedEdge.value = null;
  } else if (msg.type === 'edgeSelected' && msg.edgeData) {
    // 切到边同样清空节点建议，防止残留串台
    aiReviewItems.value = [];
    aiDecisions.value = {};
    aiUpdatedFields.value = new Set();
    aiRanOnce.value = false;
    // 边详情：从 GraphEdge 源数据补全类型与两端节点（画布内部只有 from/to/label）
    const data = msg.edgeData as { id?: string; from?: string; to?: string; label?: string };
    const edgeId = String(data.id || msg.edgeId || '');
    const source = graphDoc.value?.edges.find(e => e.id === edgeId || (e.source === data.from && e.target === data.to));
    selectedEdge.value = {
      id: edgeId,
      type: source?.type || data.label || 'related_to',
      source: String(data.from || source?.source || ''),
      target: String(data.to || source?.target || ''),
      props: { ...((source as any)?.props || {}) },
    };
    selectedNode.value = null;
  } else if (msg.type === 'connectRequest' && editMode.value && connectMode.value) {
    // 连线模式：iframe 只上报请求，父页弹出关系类型选择（模板声明 + 图中已有）后回写画布；
    // 编辑期间不逐条记账，保存草稿时 getData 全量取
    const source = String(msg.source || '');
    const target = String(msg.target || '');
    if (source && target && source !== target) {
      pendingEdge.value = { source, target };
      edgeTypeDialogVisible.value = true;
    }
  } else if (msg.type === 'addNodeRequest' && editMode.value) {
    // 双击画布空白：新建节点（类型默认 other，后续在右侧编辑定型）
    const id = `node-${Date.now().toString(36)}-${Math.floor(Math.random() * 1000)}`;
    const name = t('knowledgeEditor.graphExplorer.newNodeName');
    post({
      type: 'addNode',
      node: { id, label: name, title: name, nodeType: 'other', description: '' },
    });
    if (graphDoc.value) {
      graphDoc.value.nodes.push({ id, type: 'other', name, description: '', props: {} });
    }
    // 选中到编辑面板（新建节点无旧建议可串台，仍统一清理保持不变式）
    selectedEdge.value = null;
    resetAiReviewState();
    selectedNode.value = { id, name, type: 'other', description: '', props: {} };
    dirty.value = true;
  } else if (msg.type === 'dragEnd') {
    // 拖拽后把坐标落到本地文档：保存草稿时随节点带出，重开图仍保持整理后的布局
    const positions = (msg.positions as Array<{ id?: string; x?: number; y?: number }> | undefined) ?? [];
    if (positions.length && graphDoc.value) {
      const map = new Map(positions.map(p => [String(p.id ?? ''), p]));
      for (const n of graphDoc.value.nodes) {
        const p = map.get(n.id);
        if (p && typeof p.x === 'number' && typeof p.y === 'number') {
          (n as unknown as { x?: number; y?: number }).x = p.x;
          (n as unknown as { x?: number; y?: number }).y = p.y;
        }
      }
    }
    // 拖拽等画布变动只标脏（保存按钮高亮），不逐条记账
    dirty.value = true;
  } else if (msg.type === 'graphError') {
    // iframe 渲染 loadGraph 载荷失败：展示错误占位而非空白画布
    console.error('[GraphExplorer] canvas render failed:', (msg as any)?.error);
    loadError.value = t('knowledgeEditor.graphExplorer.loadFailed');
  } else if (msg.type === 'graphData') {
    const resolve = pendingCanvasData;
    if (resolve) {
      pendingCanvasData = null;
      resolve({
        nodes: Array.isArray(msg.nodes) ? (msg.nodes as CanvasNode[]) : [],
        edges: Array.isArray(msg.edges) ? (msg.edges as CanvasEdge[]) : [],
      });
    }
  }
});

/* ---------- 数据加载：真实 API 优先，失败回退演示数据 ---------- */
const loadGraph = async () => {
  loadError.value = '';
  pendingPayload = null;
  try {
    let doc: GraphDocument;
    try {
      doc = await fetchGraphDocument(props.knowledgeBaseId);
      demoMode.value = false;
    } catch (fetchError) {
      const status = (fetchError as { status?: number })?.status;
      // 404 = 这个知识库还没建过图：展示空态，不画一张不存在的图。
      if (status === 404 && !demoEnabled) {
        graphDoc.value = { meta: {}, nodes: [], edges: [] };
        graphMeta.value = {};
        demoMode.value = false;
        editMode.value = false;
        connectMode.value = false;
        dirty.value = false;
        sendGraph(graphDoc.value);
        loadError.value = t('knowledgeEditor.graphExplorer.graphNotBuilt');
        return;
      }
      if (!demoEnabled) {
        // 5xx / 网络错误必须可见。过去这里一律回退演示数据，上游宕机在
        // 界面上表现成「还没建图」，故障被静默吞掉。
        console.error('[GraphExplorer] fetch graph failed:', fetchError);
        loadError.value = status && status >= 500
          ? t('knowledgeEditor.graphExplorer.serviceUnavailable')
          : t('knowledgeEditor.graphExplorer.loadFailed');
        return;
      }
      console.warn('[GraphExplorer] demo mode: falling back to built-in demo data');
      doc = getSessionBuildVersion() ? demoSessionBuildDocument() : demoGraphDocument('v1');
      demoMode.value = true;
    }
    if (!doc || !Array.isArray(doc.nodes) || !Array.isArray(doc.edges)) {
      throw new Error('invalid graph document payload');
    }
    graphDoc.value = doc;
    graphMeta.value = doc.meta || {};
    // 新图载入：退出编辑态并清除脏标记（画布默认只读）
    editMode.value = false;
    connectMode.value = false;
    dirty.value = false;
    // 按资产模板快照派生节点配色/文案（失败回退内置默认色，不阻断渲染）
    if (doc.meta?.asset && !demoMode.value) {
      fetchAssetTemplate(doc.meta.asset)
        .then(tpl => {
          for (const nt of tpl.node_types) {
            assetTypeStyle[nt.type] = {
              color: nt.style?.color || assetTypeStyle[nt.type]?.color,
              label: nt.label || assetTypeStyle[nt.type]?.label,
            };
          }
          sendGraph(doc);
        })
        .catch(() => {/* 保持默认配色 */});
    }
    sendGraph(doc);
  } catch (error) {
    // 整条加载链兜底：映射/投递任一异常都以错误占位呈现，画布不再静默空白
    console.error('[GraphExplorer] loadGraph failed:', error);
    loadError.value = t('knowledgeEditor.graphExplorer.loadFailed');
  }
};

/** 从 GraphDocument 构造布局算法所需的节点/边（data 带 name/type/props，兼容地理字段） */
const computeLayoutPositions = (mode: LayoutMode): Array<{ id: string; x: number; y: number }> => {
  if (mode === 'radial') return computeRadialPositions();
  if (mode === 'clustered') return computeClusteredPositions();
  const doc = graphDoc.value;
  if (!doc || !doc.nodes.length) return [];
  const ln: LayoutNode[] = doc.nodes.map(n => ({
    id: n.id,
    data: { name: n.name, nodeType: n.type, ...(n.props || {}) },
    position: { x: Number((n as { x?: number }).x) || 0, y: Number((n as { y?: number }).y) || 0 },
  }));
  const le: LayoutEdge[] = doc.edges.map(e => ({ id: e.id, source: e.source, target: e.target, label: e.type }));
  let positioned: LayoutNode[];
  if (mode === 'fruchterman') positioned = layoutFruchterman(ln, le);
  else if (mode === 'concentric') positioned = layoutConcentric(ln, le);
  else if (mode === 'columns') positioned = layoutColumns(ln);
  else if (mode === 'grid') positioned = layoutGrid(ln);
  else if (mode === 'geo') positioned = layoutGeo(ln);
  else positioned = ln;
  return positioned.map(n => ({ id: n.id, x: Math.round(n.position.x), y: Math.round(n.position.y) }));
};

const applyLayout = () => {
  const mode = layoutMode.value;
  // 坐标型布局：先让画布切到"无层级+关物理"模式，再批量下发父页算好的坐标
  if (COORD_LAYOUTS.has(mode)) {
    post({ type: 'setLayout', mode });
    const positions = computeLayoutPositions(mode);
    if (positions.length > 0) {
      post({ type: 'applyLayout', positions });
    }
    return;
  }
  // force / hierarchical / hierarchical-lr：由 vis 自身布局+物理引擎承载
  post({ type: 'setLayout', mode });
};

/* 径向布局：按到 ROOT 的最短边距分环，同环节点均匀分布到圆上 */
const computeRadialPositions = (): Array<{ id: string; x: number; y: number }> => {
  const nodes = graphDoc.value?.nodes ?? [];
  const edges = graphDoc.value?.edges ?? [];
  if (nodes.length === 0) return [];
  // 邻接表 BFS 分层：ROOT 为中心，未知 ROOT 时用第一个节点
  const adj = new Map<string, string[]>();
  for (const e of edges) {
    const f = String(e.source ?? ''); const t = String(e.target ?? '');
    if (!f || !t) continue;
    if (!adj.has(f)) adj.set(f, []);
    if (!adj.has(t)) adj.set(t, []);
    adj.get(f)!.push(t); adj.get(t)!.push(f);
  }
  const root = nodes.find(n => (n.type || '').toUpperCase() === 'ROOT')?.id ?? nodes[0].id;
  const depth = new Map<string, number>([[root, 0]]);
  const queue = [root];
  while (queue.length) {
    const cur = queue.shift()!;
    for (const nb of adj.get(cur) ?? []) {
      if (!depth.has(nb)) { depth.set(nb, depth.get(cur)! + 1); queue.push(nb); }
    }
  }
  // 按环计数与未达节点收尾（孤立节点归入最外环）
  const rings = new Map<number, string[]>();
  let maxD = 0;
  for (const n of nodes) {
    const d = depth.has(n.id) ? depth.get(n.id)! : nodes.length;
    maxD = Math.max(maxD, d);
    if (!rings.has(d)) rings.set(d, []);
    rings.get(d)!.push(n.id);
  }
  // 半径随层深递增；同环节点多时加密环半径，防挤在一起
  const positions: Array<{ id: string; x: number; y: number }> = [];
  const ringRadii: number[] = [];
  for (let d = 0; d <= maxD; d++) ringRadii.push(140 + d * 170);
  for (const [d, ids] of rings) {
    const r = ringRadii[Math.min(d, ringRadii.length - 1)];
    ids.forEach((id, i) => {
      const angle = (2 * Math.PI * i) / ids.length - Math.PI / 2;
      positions.push({ id, x: r * Math.cos(angle), y: r * Math.sin(angle) });
    });
  }
  return positions;
};

/* 分组布局：按 nodeType/category 分行排列，每组一行，从上到下 */
const computeClusteredPositions = (): Array<{ id: string; x: number; y: number }> => {
  const nodes = graphDoc.value?.nodes ?? [];
  if (nodes.length === 0) return [];
  const groups = new Map<string, string[]>();
  for (const n of nodes) {
    const g = n.type || 'other';
    if (!groups.has(g)) groups.set(g, []);
    groups.get(g)!.push(n.id);
  }
  const positions: Array<{ id: string; x: number; y: number }> = [];
  const colGap = 190; const rowGap = 150;
  let row = 0;
  for (const [, ids] of groups) {
    ids.forEach((id, col) => {
      positions.push({ id, x: col * colGap, y: row * rowGap });
    });
    row++;
  }
  // 居中：平移到图心，避免从 (0,0) 开始的纯偏移
  if (positions.length > 0) {
    const maxCol = Math.max(...positions.map(p => p.x)) || 1;
    const maxRow = (row - 1) * rowGap;
    for (const p of positions) { p.x -= maxCol / 2; p.y -= maxRow / 2; }
  }
  return positions;
};

const fit = () => post({ type: 'fitView' });

/** 重排布局：丢弃手动拖拽坐标，按当前布局算法从头计算并重新启用物理 */
const relayout = () => {
  for (const n of graphDoc.value?.nodes ?? []) {
    delete (n as unknown as { x?: number }).x;
    delete (n as unknown as { y?: number }).y;
  }
  if (graphDoc.value) sendGraph(graphDoc.value);
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.relayoutDone'));
};

/* ---------- 显示内容开关（graph-builder 同款：右侧统计面板一体化过滤） ---------- */
const hiddenNodeTypes = ref<Record<string, boolean>>({});
const hiddenEdgeTypes = ref<Record<string, boolean>>({});
/** 画布当前可见节点/边数（按类型过滤后），统计面板展示过滤后的真实规模 */
const visibleNodeCount = computed(() =>
  (graphDoc.value?.nodes ?? []).filter(n => !hiddenNodeTypes.value[n.type || 'other']).length);
const visibleEdgeCount = computed(() =>
  (graphDoc.value?.edges ?? []).filter(e => !hiddenEdgeTypes.value[e.type || 'related_to']).length);
/** 是否有被隐藏的类型（"全部显示"按钮高亮态） */
const hasHiddenTypes = computed(() =>
  Object.values(hiddenNodeTypes.value).some(Boolean) || Object.values(hiddenEdgeTypes.value).some(Boolean));
/** 仅结构模式：图中所有 L3 叶子类型是否全部隐藏（保留根/领域/类目骨架） */
const structureOnly = computed(() => {
  const leafKeys = new Set<string>();
  for (const n of graphDoc.value?.nodes ?? []) {
    if (levelOfType(n.type) === 3) leafKeys.add(n.type || 'other');
  }
  if (!leafKeys.size) return false;
  return [...leafKeys].every(t => hiddenNodeTypes.value[t]);
});
const showAllTypes = () => {
  hiddenNodeTypes.value = {};
  hiddenEdgeTypes.value = {};
  pushFilter();
};
const toggleStructureOnly = () => {
  if (structureOnly.value) {
    showAllTypes();
    return;
  }
  // 隐藏全部叶子节点类型（层级图谱是 LEAF；实体图谱按类型名兜底）
  const next: Record<string, boolean> = {};
  for (const n of graphDoc.value?.nodes ?? []) {
    const t = n.type || 'other';
    const k = String(t).toUpperCase();
    if (k === 'LEAF' || (levelOfType(t) === 3 && k !== 'LEAF')) next[t] = true;
  }
  hiddenNodeTypes.value = next;
  pushFilter();
};
/** 标签密度：auto=概览时只显示结构节点、放大后自动补齐叶子；all=强制全显 */
const showAllLabels = ref(false);
const setShowAllLabels = (v: boolean) => {
  showAllLabels.value = v;
  post({ type: 'setShowLabels', mode: v ? 'all' : 'auto' });
};
/** 按类型计数（画布数据） */
const edgeTypeCounts = computed(() => {
  const m: Record<string, number> = {};
  for (const e of graphDoc.value?.edges ?? []) m[e.type || 'related_to'] = (m[e.type || 'related_to'] || 0) + 1;
  return m;
});
const pushFilter = () => {
  post({ type: 'setFilter', hiddenNodeTypes: { ...hiddenNodeTypes.value }, hiddenEdgeTypes: { ...hiddenEdgeTypes.value } });
};
const toggleNodeType = (type: string) => {
  hiddenNodeTypes.value = { ...hiddenNodeTypes.value, [type]: !hiddenNodeTypes.value[type] };
  pushFilter();
};
const toggleEdgeType = (type: string) => {
  hiddenEdgeTypes.value = { ...hiddenEdgeTypes.value, [type]: !hiddenEdgeTypes.value[type] };
  pushFilter();
};

/* ---------- 保存草稿：向 iframe 取全量画布数据 → POST /save-draft ---------- */
interface CanvasNode {
  id: string;
  label?: string;
  fullLabel?: string;
  nodeType?: string;
  title?: string;
  props?: Record<string, unknown>;
  [key: string]: unknown;
}
interface CanvasEdge {
  id?: string;
  from?: string;
  to?: string;
  label?: string;
  [key: string]: unknown;
}

let pendingCanvasData: ((v: { nodes: CanvasNode[]; edges: CanvasEdge[] } | null) => void) | null = null;

const requestCanvasData = () =>
  new Promise<{ nodes: CanvasNode[]; edges: CanvasEdge[] } | null>(resolve => {
    pendingCanvasData = resolve;
    if (!post({ type: 'getData' })) {
      pendingCanvasData = null;
      resolve(null);
      return;
    }
    // iframe 未应答（未握手/未加载/已卸载）时超时兜底：3s 无响应视为握手失败
    window.setTimeout(() => {
      if (pendingCanvasData === resolve) {
        pendingCanvasData = null;
        resolve(null);
      }
    }, 3000);
  });

/** 画布节点 → GraphDocument 线格式（props 原样带回，还原草稿时不丢模板字段） */
const canvasToDocument = (nodes: CanvasNode[], edges: CanvasEdge[]) => ({
  nodes: nodes.map(n => ({
    id: String(n.id),
    type: String(n.nodeType || 'LEAF'),
    name: String(n.fullLabel || n.label || n.id),
    description:
      typeof n.title === 'string' && n.title && n.title !== (n.fullLabel || n.label || n.id)
        ? n.title
        : '',
    props: (n.props && typeof n.props === 'object' ? n.props : {}) as Record<string, unknown>,
  })),
  edges: edges.map(e => ({
    id: String(e.id || `edge-${e.from}-${e.to}`),
    // 边类型优先取画布的 edgeType（label 默认隐藏后不再承载类型）
    type: String((e as any).edgeType || e.label || 'related_to'),
    source: String(e.from || ''),
    target: String(e.to || ''),
    props: ((e as any).props && typeof (e as any).props === 'object' ? (e as any).props : {}) as Record<string, unknown>,
  })),
});

const saveDraft = async () => {
  if (savingDraft.value || !graphDoc.value) return;
  savingDraft.value = true;
  try {
    const got = await requestCanvasData();
    // 空保存防护：iframe 未握手/加载失败（null）或画布 0 节点 0 边时，
    // 一律禁止调 POST /save-draft，防止把非空草稿清空
    if (!got || (got.nodes.length === 0 && got.edges.length === 0)) {
      console.error('[GraphExplorer] saveDraft blocked: canvas data is empty', {
        handshakeFailed: !got,
        draftNodes: graphDoc.value?.nodes.length ?? 0,
        draftEdges: graphDoc.value?.edges.length ?? 0,
      });
      MessagePlugin.warning(t('knowledgeEditor.graphExplorer.canvasEmptyNotSaved'));
      return;
    }
    const doc = canvasToDocument(got.nodes, got.edges);
    // 保存前双校验（资产 + 模板）：有错时弹确认，用户可选仍要保存
    try {
      const vres = await httpPost<{ success?: boolean; data?: {
        valid?: boolean;
        asset?: { errors?: Array<{ message?: string; path?: string }> };
        template?: { errors?: Array<{ message?: string; path?: string }> };
      } }>(`/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/validate`, doc, { timeout: 60000 });
      const errs = [
        ...((vres?.data?.asset?.errors ?? []).map(e => e.message || '')),
        ...((vres?.data?.template?.errors ?? []).map(e => e.message || '')),
      ].filter(Boolean);
      if (!vres?.data?.valid && errs.length) {
        // DialogPlugin.confirm 返回 DialogInstance（非 promise 值），用 onConfirm/onCancel 回调
        let proceed = false;
        await new Promise<void>(resolve => {
          DialogPlugin.confirm({
            header: t('knowledgeEditor.graphExplorer.validateFailedPrefix'),
            body: errs.slice(0, 5).join('\n'),
            confirmBtn: { content: t('knowledgeEditor.graphExplorer.validateSaveAnyway'), theme: 'primary' },
            cancelBtn: t('knowledgeEditor.graphExplorer.validateCancel'),
            theme: 'warning',
            onConfirm: () => { proceed = true; resolve(); },
            onClose: () => resolve(),
            onCancel: () => resolve(),
          });
        });
        if (!proceed) return;
      }
    } catch {
      // 校验服务不可用不阻浪保存（与 graph-builder 降级一致）
    }
    const res = await saveGraphDraft(props.knowledgeBaseId, doc);
    dirty.value = false;
    MessagePlugin.success(
      t('knowledgeEditor.graphExplorer.saveDraftSuccess', { n: res.nodes, m: res.edges }),
    );
    emit('graph-saved');
    // 保存会把上一版草稿归档：静默重拉版本头（version +1），不重绘画布以保留编辑现场
    try {
      const fresh = await fetchGraphDocument(props.knowledgeBaseId);
      if (!demoMode.value) graphMeta.value = fresh.meta;
    } catch {
      /* 保留原版本头 */
    }
  } catch (error) {
    const detail = (error as { message?: string })?.message || String(error);
    MessagePlugin.error(`${t('knowledgeEditor.graphExplorer.saveDraftFailed')}${detail ? `: ${detail}` : ''}`);
  } finally {
    savingDraft.value = false;
  }
};

/* ---------- 自动保存（60s，仅编辑模式下的脏草稿） + 离开拦截 ---------- */
let autoSaveTimer: ReturnType<typeof setInterval> | null = null;
const autoSaveQuietly = async () => {
  // 非编辑模式 / 无脏标记 / 保存中 / 画布未握手：跳过
  if (!editMode.value || !dirty.value || savingDraft.value || !frameReady.value) return;
  try {
    const got = await requestCanvasData();
    if (!got || (got.nodes.length === 0 && got.edges.length === 0)) return; // 空防护同 saveDraft
    const doc = canvasToDocument(got.nodes, got.edges);
    await saveGraphDraft(props.knowledgeBaseId, doc);
    dirty.value = false;
    MessagePlugin.info(t('knowledgeEditor.graphExplorer.autoSaved'));
  } catch {
    // 自动保存失败静默：下一轮重试；手动保存仍可用并报错
  }
};

onMounted(() => {
  autoSaveTimer = setInterval(autoSaveQuietly, 60_000);
});
onUnmounted(() => {
  if (autoSaveTimer) clearInterval(autoSaveTimer);
  autoSaveTimer = null;
});

// 离开拦截：编辑模式下有未保存修改时提醒（自动保存已降低风险，此处为最后防线）
const onBeforeUnload = (e: BeforeUnloadEvent) => {
  if (editMode.value && dirty.value) {
    e.preventDefault();
    e.returnValue = '';
  }
};
onMounted(() => window.addEventListener('beforeunload', onBeforeUnload));
onUnmounted(() => window.removeEventListener('beforeunload', onBeforeUnload));

/* ---------- 草稿历史 ---------- */
interface DraftHistoryItem {
  file: string;
  savedAt: string;
  nodes: number;
  edges: number;
  bytes?: number;
}
const draftHistoryVisible = ref(false);
const draftHistoryLoading = ref(false);
const draftHistoryItems = ref<DraftHistoryItem[]>([]);
const restoringFile = ref('');
const draftArchivedCount = ref(0);

const formatHistoryTime = (iso: string) => {
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString();
};

const openDraftHistory = async () => {
  draftHistoryVisible.value = true;
  if (draftHistoryLoading.value) return;
  draftHistoryLoading.value = true;
  try {
    const res = await httpGet<{ success?: boolean; data?: { items?: DraftHistoryItem[] } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/draft-history`,
    );
    draftHistoryItems.value = res?.data?.items ?? [];
    draftArchivedCount.value = draftHistoryItems.value.length;
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphExplorer.draftHistoryLoadFailed'));
  } finally {
    draftHistoryLoading.value = false;
  }
};

const restoreDraftSnapshot = async (file: string) => {
  if (restoringFile.value) return;
  restoringFile.value = file;
  try {
    const res = await httpPost<{ success?: boolean; data?: { nodes?: number; edges?: number } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/draft-restore`,
      { file },
    );
    MessagePlugin.success(t('knowledgeEditor.graphExplorer.draftHistoryRestored', {
      n: res?.data?.nodes ?? 0, m: res?.data?.edges ?? 0,
    }));
    draftHistoryVisible.value = false;
    dirty.value = false;
    editMode.value = false;
    selectedNode.value = null;
    selectedEdge.value = null;
    await loadGraph();
    emit('graph-saved');
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphExplorer.draftHistoryRestoreFailed'));
  } finally {
    restoringFile.value = '';
  }
};

// 靘默预取归档数（工具栏按钮触发条件）
const prefetchDraftCount = async () => {
  if (!props.knowledgeBaseId) return;
  try {
    const res = await httpGet<{ success?: boolean; data?: { items?: DraftHistoryItem[] } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/draft-history`,
    );
    draftArchivedCount.value = res?.data?.items?.length ?? 0;
  } catch {
    draftArchivedCount.value = 0;
  }
};
onMounted(prefetchDraftCount);

/* 定位节点：外部(质检问题清单)调用，画布聚焦并选中 */
/** 选中节点的直接关联（带方向与边类型），详情卡展示、点击跳转 */
/** 边的 schema 字段（选中边的类型对应模板 edge_types[].fields） */
const currentEdgeFields = computed<SchemaField[]>(() => {
  const se = selectedEdge.value;
  if (!se) return [];
  return edgeSchemaFields.value[se.type] ?? [];
});
const edgeFieldValueOf = (field: SchemaField): string => {
  const se = selectedEdge.value;
  if (!se) return '';
  const v = (se.props || {})[field.key];
  if (v == null) return '';
  if (Array.isArray(v)) return v.join(', ');
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};
const setEdgeFieldValue = (field: SchemaField, raw: string) => {
  const se = selectedEdge.value;
  if (!se) return;
  const props = { ...(se.props || {}) };
  if (field.type === 'tags') {
    props[field.key] = raw.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (field.type === 'number') {
    props[field.key] = raw === '' ? undefined : Number(raw);
  } else {
    props[field.key] = raw;
  }
  se.props = props;
  // 同步本地 graphDoc 的边
  const local = graphDoc.value?.edges.find(e => e.id === se.id);
  if (local) (local as any).props = props;
  dirty.value = true;
};
/** ===== 浏览态边字段内联编辑（与节点 onFieldEdit 同一条静默保存路径）===== */
const rawEdgeFieldValue = (key: string): string => {
  const se = selectedEdge.value;
  const v = (se?.props || {})[key];
  if (v == null) return '';
  if (Array.isArray(v)) return v.join(',');
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};
const onEdgeFieldEdit = async (key: string, value: string, opts?: { defer?: boolean }) => {
  const se = selectedEdge.value;
  if (!se) return;
  if (rawEdgeFieldValue(key) === value) return;
  const f = (edgeSchemaFields.value[se.type] ?? []).find(x => x.key === key);
  setEdgeFieldValue(f ?? { key, label: key, type: 'string' }, value);
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
    }
  } catch (e) {
    console.error('[GraphExplorer] edge field edit silent save failed:', e);
  }
  if (!opts?.defer) MessagePlugin.success(t('knowledgeEditor.graphExplorer.fieldEditSaved'));
};
/** 浏览模式边字段表（空值也列出，便于发现未填字段） */
const browseEdgeRows = computed<Array<{ key: string; label: string; value: string; empty: boolean; type: string }>>(() => {
  const se = selectedEdge.value;
  if (!se) return [];
  const fields = edgeSchemaFields.value[se.type] ?? [];
  const out: Array<{ key: string; label: string; value: string; empty: boolean; type: string }> = [];
  for (const f of fields) {
    const v = (se.props || {})[f.key];
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('\u3001') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    out.push({ key: f.key, label: f.label || f.key, value: text, empty, type: f.type });
  }
  return out;
});

/** 浏览态字段行。展示原则（对齐 graph-builder：schema 驱动、一字段一展示、无重复）：
 *  - description 已在面板顶部整段展示，不再进属性表（去掉"同一内容显示两遍"）
 *  - name/title 已在头部展示，跳过
 *  - scenes 用 SceneView 结构化卡片渲染，不进文本行
 *  - 空值也列出（标"—"），让"模板要求但尚未填写"的字段可见——这正是信息完整性缺口 */
const EMPTY_VALUE = '—';
const browseFieldRows = computed<Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }>>(() => {
  const se = selectedNode.value;
  if (!se) return [];
  const fields = nodeSchemaFields.value[se.type || ''] ?? [];
  const out: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }> = [];
  for (const f of fields) {
    if (f.key === 'description' || f.key === 'name' || f.key === 'title' || f.key === 'scenes') continue;
    const v = (se.props || {})[f.key];
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('、') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    out.push({ key: f.key, label: f.label || f.key, value: text, empty, type: f.type, required: Boolean(f.required) });
  }
  return out;
});
/** 按模板 property_sections 把字段分组（结构/绑定/语义），其余未声明字段归入"其它"。
 *  每节只含该节点类型适用的字段；对齐 graph-builder templateToEditorSchema 的分组逻辑。 */
interface FieldGroup { title: string; rows: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }> }
const browseFieldGroups = computed<FieldGroup[]>(() => {
  const all = browseFieldRows.value;
  const type = selectedNode.value?.type || '';
  const consumed = new Set<string>();
  const groups: FieldGroup[] = [];
  for (const sec of propertySections.value) {
    const keys = new Set(sec.fields?.[type] ?? []);
    if (!keys.size) continue;
    const rows = all.filter(r => keys.has(r.key));
    rows.forEach(r => consumed.add(r.key));
    // scenes 被 browseFieldRows 剔除后走 SceneView 卡片；为避免"语义阶段"整组消失，
    // 在该分组插入一行占位，指向下方场景卡片（字段仍与模板一一对应，不重复内容）
    if (keys.has('scenes') && browseScenes.value !== null) {
      rows.push({ key: '__scenes_ref', label: '意图场景（scenes）', value: sceneCountText.value, empty: false, type: 'reference', required: false });
    }
    if (rows.length) groups.push({ title: sec.label, rows });
  }
  const rest = all.filter(r => !consumed.has(r.key));
  if (rest.length) groups.push({ title: t('knowledgeEditor.graphExplorer.detailGroupOther'), rows: rest });
  return groups;
});
/** 浏览态 scenes 原始值（SceneView 结构化渲染） */
const browseScenes = computed(() => {
  const se = selectedNode.value;
  if (!se) return null;
  const v = (se.props || {})['scenes'];
  return v == null || v === '' ? null : v;
});
/** 场景数量文案（供"语义阶段"分组的占位行显示，指向下方 SceneView 卡片） */
const sceneCountText = computed(() => {
  const raw = browseScenes.value;
  if (raw == null) return '';
  try {
    const arr = typeof raw === 'string' ? JSON.parse(raw) : raw;
    return `共 ${Array.isArray(arr) ? arr.length : 0} 个场景，详见下方「意图场景」卡片`;
  } catch {
    return '详见下方「意图场景」卡片';
  }
});
/** 长描述默认 4 行截断，点击展开/收起（信息完整展示，不丢内容） */
const descExpanded = ref(false);
const descClamped = computed(() => (selectedNode.value?.description || '').length > 160);

const nodeNeighbors = (id: string): Array<{ id: string; name: string; edgeType: string; direction: 'in' | 'out' }> => {
  const out: Array<{ id: string; name: string; edgeType: string; direction: 'in' | 'out' }> = [];
  for (const e of graphDoc.value?.edges ?? []) {
    if (e.source === id) out.push({ id: e.target, name: nodeName(e.target), edgeType: e.type, direction: 'out' });
    else if (e.target === id) out.push({ id: e.source, name: nodeName(e.source), edgeType: e.type, direction: 'in' });
  }
  return out.slice(0, 20);
};

/** 切换选中对象时清空上一轮 AI 审核状态（与 nodeSelected/edgeSelected 同一防线；
 *  树面板 focusNode 直接设置 selectedNode，不走画布消息，必须单独清） */
const resetAiReviewState = () => {
  aiReviewItems.value = [];
  aiDecisions.value = {};
  aiUpdatedFields.value = new Set();
  aiRanOnce.value = false;
  aiGroupItems.value = {};
  aiGroupRan.value = new Set();
};

const focusNode = (nodeId: string) => {
  if (!nodeId) return;
  if (selectedNode.value?.id !== nodeId) resetAiReviewState();
  post({ type: 'focusNode', nodeId });
  post({ type: 'highlightElements', nodes: [{ id: nodeId, color: HIGHLIGHT_COLOR, borderWidth: 3 }], edges: [] });
  // 同步选中到侧栏
  const n = graphDoc.value?.nodes.find(x => x.id === nodeId);
  if (n) {
    selectedNode.value = { id: n.id, name: n.name, type: n.type, description: n.description, props: n.props };
  }
};
/* ---------- 导出源表 ---------- */
const exportingSource = ref(false);
const exportSourceModel = async () => {
  if (exportingSource.value || !props.knowledgeBaseId) return;
  exportingSource.value = true;
  try {
    const res = await fetch(`/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/source-export`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ scope: 'draft' }),
    });
    if (!res.ok) {
      const j = await res.json().catch(() => ({}));
      throw new Error(j?.error?.message || `HTTP ${res.status}`);
    }
    const cd = res.headers.get('Content-Disposition') || '';
    const m = cd.match(/filename\*?=UTF-8''(.+)$/) || cd.match(/filename="?([^";]+)"?/);
    const fileName = m ? decodeURIComponent(m[1]) : `${props.knowledgeBaseId}-source.xlsx`;
    const blob = await res.blob();
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = fileName;
    a.click();
    URL.revokeObjectURL(url);
    MessagePlugin.success(t('knowledgeEditor.graphExplorer.exportSourceDone', { name: fileName }));
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphExplorer.exportSourceFailed'));
  } finally {
    exportingSource.value = false;
  }
};

/* ---------- 连线类型选择 ---------- */
const pendingEdge = ref<{ source: string; target: string } | null>(null);
const pendingEdgeType = ref('');
const edgeTypeDialogVisible = ref(false);
/** 可选关系类型：模板 edge_types 合并图中已有类型（去重保序） */
const availableEdgeTypes = computed<string[]>(() => {
  const s = new Set<string>(templateEdgeTypes.value);
  for (const e of graphDoc.value?.edges ?? []) s.add(e.type || 'related_to');
  if (s.size === 0) { s.add('related_to'); s.add('has_child'); }
  return [...s];
});
/** 模板声明的关系类型（与 layout 同一次拉取） */
const templateEdgeTypes = ref<string[]>([]);
const loadTemplateEdgeTypes = async () => {
  if (!props.knowledgeBaseId) return;
  try {
    const res = await httpGet<{ success?: boolean; data?: { edge_types?: Array<{ type?: string }> } }>(
      `/api/v1/graph-builder/template?asset=kb-${encodeURIComponent(props.knowledgeBaseId.toLowerCase())}`,
    );
    templateEdgeTypes.value = (res?.data?.edge_types ?? []).map(e => String(e.type || '')).filter(Boolean);
  } catch {
    templateEdgeTypes.value = [];
  }
};
const confirmConnect = () => {
  const pe = pendingEdge.value;
  const type = pendingEdgeType.value;
  if (!pe || !type) return;
  post({
    type: 'addEdge',
    edge: {
      id: `edge-edit-${Date.now().toString(36)}-${Math.floor(Math.random() * 1000)}`,
      from: pe.source,
      to: pe.target,
      edgeType: type,
      label: '',
      color: { color: '#C8CED8', highlight: '#6E9BE8', hover: '#8C96A5', opacity: 0.85 },
      width: 1.2,
      font: { size: 10, color: '#8C96A5', strokeWidth: 3, strokeColor: '#ffffff' },
      arrows: { to: { enabled: true, scaleFactor: 0.4 } },
      smooth: { enabled: true, type: 'continuous' },
    },
  });
  if (graphDoc.value) {
    graphDoc.value.edges.push({ id: `edge-edit-${Date.now().toString(36)}`, type, source: pe.source, target: pe.target });
  }
  dirty.value = true;
  edgeTypeDialogVisible.value = false;
  pendingEdge.value = null;
  pendingEdgeType.value = '';
};

/* ---------- 节点调色板（编辑模式） ---------- */
interface PaletteType { type: string; label: string; color: string }
const paletteTypes = computed<PaletteType[]>(() => {
  // 类型来源：当前图谱节点类型去重（模板 node_types 的展示名由 nodeTypeLabel 提供）
  const seen = new Map<string, number>();
  for (const n of graphDoc.value?.nodes ?? []) {
    const k = n.type || 'other';
    seen.set(k, (seen.get(k) || 0) + 1);
  }
  return [...seen.entries()]
    .sort((a, b) => b[1] - a[1])
    .slice(0, 10)
    .map(([type]) => ({
      type,
      label: nodeTypeLabel(type),
      color: nodeColor(type),
    }));
});

const addNodeFromPalette = (pt: PaletteType) => {
  if (!editMode.value) return;
  const id = `node-${Date.now().toString(36)}-${Math.floor(Math.random() * 1000)}`;
  const name = t('knowledgeEditor.graphExplorer.paletteNewNode', { type: pt.label });
  post({
    type: 'addNode',
    node: {
      id,
      label: name,
      title: name,
      nodeType: pt.type,
      description: '',
    },
  });
  // 同步本地 graphDoc（保存前操作一致）
  if (graphDoc.value) {
    graphDoc.value.nodes.push({
      id, type: pt.type, name, description: '',
      props: {},
    });
  }
  dirty.value = true;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.paletteAdded'));
};
/* ---------- 分域层级树（浏览模式左栏） ---------- */
const treeNodes = computed(() =>
  (graphDoc.value?.nodes ?? []).map(n => ({ id: n.id, name: n.name, type: n.type || 'other' })));

/** 树骨架：模板 layout.tree_edges 声明的关系类型 + 父端字段构建邻接表 */
const treeChildren = computed<Map<string, string[]>>(() => {
  const out = new Map<string, string[]>();
  const treeEdges = templateLayout.value?.tree_edges;
  if (!treeEdges?.length) return out;
  const types = new Set(treeEdges.map(e => e.type));
  const parentIsSource = (templateLayout.value?.tree_parent || 'source') === 'source';
  for (const e of graphDoc.value?.edges ?? []) {
    if (!types.has(e.type)) continue;
    const parent = parentIsSource ? e.source : e.target;
    const child = parentIsSource ? e.target : e.source;
    if (!out.has(parent)) out.set(parent, []);
    out.get(parent)!.push(child);
  }
  return out;
});

/** 模板 layout（一次性拉取，失败降级为空树） */
/** 模板节点/边 schema 字段（按类型索引：编辑面板按此渲染 label/控件类型/枚举） */
interface SchemaField {
  key: string;
  label: string;
  type: string; // string | multiline | tags | enum | number
  required?: boolean;
  options?: string[];
}
const nodeSchemaFields = ref<Record<string, SchemaField[]>>({});
const edgeSchemaFields = ref<Record<string, SchemaField[]>>({});
/** 对齐 graph-builder templateSchema：类型定义（中文 label + 描述）与阶段分组 */
interface TypeDef { type: string; label: string; description?: string; color?: string }
const nodeTypeDefs = ref<TypeDef[]>([]);
const edgeTypeDefs = ref<TypeDef[]>([]);
interface PropertySection { key: string; label: string; fields: Record<string, string[]> }
const propertySections = ref<PropertySection[]>([]);
/** 加载模板全量 schema（与 layout 同一个请求，一并缓存） */
const loadTemplateSchemas = async () => {
  if (!props.knowledgeBaseId) return;
  try {
    const res = await httpGet<{
      success?: boolean;
      data?: {
        node_types?: Array<{ type?: string; label?: string; description?: string; fields?: SchemaField[]; style?: { color?: string } }>;
        edge_types?: Array<{ type?: string; label?: string; description?: string; fields?: SchemaField[]; style?: { color?: string } }>;
        metadata?: { property_sections?: PropertySection[] };
      };
    }>(`/api/v1/graph-builder/template?asset=kb-${encodeURIComponent(props.knowledgeBaseId.toLowerCase())}`);
    const ns: Record<string, SchemaField[]> = {};
    const nDefs: TypeDef[] = [];
    for (const nt of res?.data?.node_types ?? []) {
      if (nt.type) {
        ns[nt.type] = (nt.fields ?? []).filter(f => f && f.key);
        nDefs.push({ type: nt.type, label: nt.label || nt.type, description: nt.description, color: nt.style?.color });
      }
    }
    nodeSchemaFields.value = ns;
    nodeTypeDefs.value = nDefs;
    const es: Record<string, SchemaField[]> = {};
    const eDefs: TypeDef[] = [];
    for (const et of res?.data?.edge_types ?? []) {
      if (et.type) {
        es[et.type] = (et.fields ?? []).filter(f => f && f.key);
        eDefs.push({ type: et.type, label: et.label || et.type, description: et.description, color: et.style?.color });
      }
    }
    edgeSchemaFields.value = es;
    edgeTypeDefs.value = eDefs;
    propertySections.value = res?.data?.metadata?.property_sections ?? [];
  } catch {
    nodeSchemaFields.value = {};
    edgeSchemaFields.value = {};
    nodeTypeDefs.value = [];
    edgeTypeDefs.value = [];
    propertySections.value = [];
  }
};
/** 类型中文 label（对齐 graph-builder typeTag 展示中文而非裸枚举） */
const nodeTypeDisplay = (type?: string) => nodeTypeDefs.value.find(d => d.type === type)?.label || nodeTypeLabel(type);
const edgeTypeDisplay = (type?: string) => edgeTypeDefs.value.find(d => d.type === type)?.label || String(type ?? '');
const nodeTypeDesc = (type?: string) => nodeTypeDefs.value.find(d => d.type === type)?.description || '';
const edgeTypeDesc = (type?: string) => edgeTypeDefs.value.find(d => d.type === type)?.description || '';
/** 当前编辑节点的 schema 字段（无模板时回落 name/description） */
const currentFields = computed<SchemaField[]>(() => {
  const e = editingNode.value;
  if (!e) return [];
  const type = String((e as any).type || graphDoc.value?.nodes.find(n => n.id === e.id)?.type || '');
  const fields = nodeSchemaFields.value[type];
  if (fields?.length) return fields;
  return [
    { key: 'name', label: t('knowledgeEditor.graphExplorer.editNamePlaceholder'), type: 'string', required: true },
    { key: 'description', label: t('knowledgeEditor.graphExplorer.editDescPlaceholder'), type: 'multiline' },
  ];
});
/** 字段显示值：props 里的值（tags 数组转逗号串） */
const fieldValueOf = (field: SchemaField): string => {
  const e = editingNode.value;
  if (!e) return '';
  if (field.key === 'name' || field.key === 'title') return e.name || '';
  if (field.key === 'description') return e.description || '';
  const v = (e.props || {})[field.key];
  if (v == null) return '';
  if (Array.isArray(v)) return v.join(', ');
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};
const setFieldValue = (field: SchemaField, raw: string) => {
  const e = editingNode.value;
  if (!e) return;
  if (field.key === 'name' || field.key === 'title') {
    e.name = raw;
    return;
  }
  const props = { ...(e.props || {}) };
  if (field.type === 'tags') {
    props[field.key] = raw.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (field.key === 'scenes') {
    // scenes 保持 JSON 字符串存储（与模板 multiline 定义、上游校验口径一致）
    props[field.key] = raw;
  } else if (field.type === 'multiline' && field.key === 'observability') {
    try { props[field.key] = raw ? JSON.parse(raw) : undefined; } catch { props[field.key] = raw; }
  } else {
    props[field.key] = raw;
  }
  e.props = props;
};

/** 模板 layout（响应式：treeChildren 依赖它，异步拉取后必须触发重算） */
const templateLayout = ref<{ tree_edges?: Array<{ type: string }>; tree_parent?: string } | null>(null);
const templateLayoutLoaded = ref(false);
const loadTemplateLayout = async () => {
  if (templateLayoutLoaded.value || !props.knowledgeBaseId) return;
  templateLayoutLoaded.value = true;
  try {
    // 资产模板快照（透明代理）含 layout 声明
    const res = await httpGet<{ success?: boolean; data?: { layout?: { tree_edges?: Array<{ type: string }>; tree_parent?: string } } }>(
      // 透明代理要求 asset 为 kb- 前缀的资产格式（gbAssetKey 折叠规则），直接传 kbId 会 400
      `/api/v1/graph-builder/template?asset=kb-${encodeURIComponent(props.knowledgeBaseId.toLowerCase())}`,
    );
    templateLayout.value = res?.data?.layout ?? null;
  } catch {
    templateLayout.value = null;
  }
};
onMounted(loadTemplateLayout);
onMounted(loadTemplateEdgeTypes);
onMounted(loadTemplateSchemas);

/** 节点类型配色（侧栏统计/调色板共用） */
const nodeTypeColors = computed<Record<string, string>>(() => {
  const out: Record<string, string> = {};
  for (const n of graphDoc.value?.nodes ?? []) {
    const t = n.type || 'other';
    if (!(t in out)) out[t] = nodeColor(t);
  }
  return out;
});


defineExpose({ reload: loadGraph, focusNode });

/* ---------- 搜索高亮 ---------- */
const matchedIds = computed(() => {
  const q = searchText.value.trim().toLowerCase();
  if (!q || !graphDoc.value) return [];
  return graphDoc.value.nodes
    .filter(n => n.name.toLowerCase().includes(q) || (n.description || '').toLowerCase().includes(q))
    .map(n => n.id);
});



const onSearch = () => {
  if (matchedIds.value.length === 0) {
    post({ type: 'clearHighlights' });
    return;
  }
  post({
    type: 'highlightElements',
    nodes: matchedIds.value.map(id => ({ id, color: HIGHLIGHT_COLOR, borderWidth: 3 })),
    edges: [],
  });
};

watch(matchedIds, onSearch);

/* ---------- 构建抽屉 ---------- */
const buildDrawerVisible = ref(false);
const buildStage = ref(0);
const kbDocuments = ref<Array<{ id: string; name: string }>>([]);
const docsLoading = ref(false);
const selectedDocIds = ref<string[]>([]);
const templates = ref<GraphTemplate[]>([]);
const selectedTemplateId = ref('');
const buildPercent = ref(0);
const buildReport = ref<GraphBuildReport | null>(null);
// 完成页摘要与版本行读 registerSessionBuild 返回的会话版本（与画布/版本列表同一数据源）
const buildVersion = ref<GraphVersion | null>(null);
// graph-builder 探活：templates 请求 200 即视为接入，构建走真实链路
const gbConnected = ref(false);
// 最近一次构建是否走了真实链路（决定完成页文案与画布刷新来源）
const realBuildOk = ref(false);
let buildTimer: ReturnType<typeof setInterval> | null = null;
// 真实构建失败时的错误详情，展示在构建抽屉里（不再伪装成成功）
const buildError = ref('');

const templateLabel = (tpl: GraphTemplate) => tpl.name || tpl.key;
const templateDesc = (tpl: GraphTemplate) => tpl.description || '';

// 资产已注册（图谱至少构建过一次）后模板随资产固化：radio 锁定，
// 选中项强制对齐资产模板快照对应的模板。
const templateLocked = computed(() => !!graphMeta.value?.asset);

const alignTemplateToAsset = async () => {
  const asset = graphMeta.value?.asset;
  if (!asset) return;
  try {
    const tpl = await fetchAssetTemplate(asset);
    // 资产快照只带 template_id，映射回模板库 key 选中
    if (tpl.node_types?.length) {
      for (const nt of tpl.node_types) {
        assetTypeStyle[nt.type] = {
          color: nt.style?.color || assetTypeStyle[nt.type]?.color,
          label: nt.label || assetTypeStyle[nt.type]?.label,
        };
      }
    }
    if (templates.value.length === 0) {
      try {
        templates.value = await fetchGraphTemplates();
        gbConnected.value = true;
      } catch {
        templates.value = demoEnabled ? demoGraphTemplates : [];
        gbConnected.value = false;
      }
    }
    const bound = templates.value.find(tplx => tplx.id === tpl.template_id);
    if (bound) selectedTemplateId.value = bound.key;
  } catch {
    // 资产模板拉取失败：保持模板列表默认选中，配色走 TYPE_COLORS 回退
  }
};

let assetTemplateAligned = false;

const openBuildDrawer = async () => {
  buildDrawerVisible.value = true;
  if (buildStage.value === 0 && kbDocuments.value.length === 0) {
    docsLoading.value = true;
    try {
      const res: any = await listKnowledgeFiles(props.knowledgeBaseId, { page: 1, page_size: 100 });
      const items: any[] = res?.data || [];
      kbDocuments.value = items.map(k => ({
        id: k.id,
        name: k.file_name || k.title || k.name || k.id,
      }));
    } catch {
      MessagePlugin.error(t('knowledgeEditor.graphExplorer.docsLoadFailed'));
    } finally {
      docsLoading.value = false;
    }
  }
  if (templates.value.length === 0) {
    try {
      templates.value = await fetchGraphTemplates();
      // 探活成功：graph-builder 已接入，构建抽屉走真实链路
      gbConnected.value = true;
    } catch {
      templates.value = demoEnabled ? demoGraphTemplates : [];
      gbConnected.value = false;
      MessagePlugin.error(t('knowledgeEditor.graphExplorer.templatesLoadFailed'));
    }
    if (!selectedTemplateId.value) selectedTemplateId.value = templates.value[0]?.key || '';
  }
  // 已建图：拉资产模板快照，锁定选中项并对齐画布配色
  if (templateLocked.value && !assetTemplateAligned) {
    assetTemplateAligned = true;
    await alignTemplateToAsset();
  }
};

const BUILD_PHASE_KEYS = [
  'buildingParse',
  'buildingExtract',
  'buildingLink',
  'buildingPersist',
] as const;

const realBuildPending = ref(false);

const buildPhaseText = computed(() => {
  const idx = Math.min(
    BUILD_PHASE_KEYS.length - 1,
    Math.floor((buildPercent.value / 100) * BUILD_PHASE_KEYS.length),
  );
  const key =
    idx === BUILD_PHASE_KEYS.length - 1 && gbConnected.value && realBuildPending.value
      ? 'knowledgeEditor.graphExplorer.buildingPersistReal'
      : `knowledgeEditor.graphExplorer.${BUILD_PHASE_KEYS[idx]}`;
  return t(key);
});

/** 模拟构建：本地 8-15 秒抽取进度（真实链路失败时回退此路径） */
const simulateMockBuild = () => {
  // 预览版：本地模拟 8-15 秒抽取进度（接入 graph-builder 后替换为真实任务轮询）
  const totalMs = 8000 + Math.random() * 7000;
  const startedAt = Date.now();
  if (buildTimer) clearInterval(buildTimer);
  buildTimer = setInterval(() => {
    const pct = Math.min(100, Math.round(((Date.now() - startedAt) / totalMs) * 100));
    buildPercent.value = pct;
    if (pct >= 100) {
      if (buildTimer) clearInterval(buildTimer);
      buildTimer = null;
      realBuildPending.value = false;
      buildReport.value = demoBuildReport(selectedDocIds.value.length, selectedTemplateId.value);
      // 注册会话构建版本：画布版本头、版本列表与完成页摘要读同一来源（mock.ts 模块级状态）
      buildVersion.value = registerSessionBuild(selectedDocIds.value.length);
      buildStage.value = 2;
    }
  }, 120);
};

const startBuild = () => {
  if (selectedDocIds.value.length === 0 || !selectedTemplateId.value) {
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.needDocs'));
    return;
  }
  buildStage.value = 1;
  buildPercent.value = 0;
  realBuildOk.value = false;
  buildError.value = '';
  if (!gbConnected.value) {
    if (demoEnabled) {
      simulateMockBuild();
      return;
    }
    buildStage.value = 0;
    MessagePlugin.error(t('knowledgeEditor.graphExplorer.serviceUnavailable'));
    return;
  }
  // 真实链路：后端同步执行解析 → LLM 抽取 → 保存草稿（耗时与文档量成正比）。
  // 动画 12s 内推进到 92% 并停在“生成图谱”阶段，等待真实结果返回。
  realBuildPending.value = true;
  const startedAt = Date.now();
  if (buildTimer) clearInterval(buildTimer);
  buildTimer = setInterval(() => {
    const pct = Math.min(92, Math.round(((Date.now() - startedAt) / 12000) * 92));
    buildPercent.value = pct;
  }, 120);
  // 模板 key 随构建请求带给后端：仅首次建图（资产未注册）时生效，
  // 后端校验模板存在并落库绑定；已建图时后端会忽略该参数（模板已随资产固化）。
  realBuildGraph(props.knowledgeBaseId, selectedDocIds.value, selectedTemplateId.value)
    .then(result => {
      if (buildTimer) clearInterval(buildTimer);
      buildTimer = null;
      realBuildPending.value = false;
      realBuildOk.value = true;
      buildPercent.value = 100;
      // 用真实抽取结果填完成页摘要；过去这里塞了一个结构不全的对象并
      // 强转类型，实体/关系数在页面上实际是 undefined。
      buildReport.value = {
        entities: result.entity_count,
        relations: result.relation_count,
        groups: [],
        version: result.version_hint,
      };
      // 用真实实体/关系数与后端 version_hint 注册版本行（sessionBuildVersion 机制）
      buildVersion.value = registerRealBuild(result.version_hint, result.entity_count, result.relation_count);
      // 后端按字节上限截断了源文本：明确告知用户哪些文档没参与构建，
      // 避免把「部分构建」当成全量结果。
      if (result.truncated || (result.skipped_documents ?? 0) > 0) {
        MessagePlugin.warning(t('knowledgeEditor.graphExplorer.buildTruncated', {
          docs: result.skipped_documents ?? 0,
        }));
      }
      buildStage.value = 2;
    })
    .catch(error => {
      if (buildTimer) clearInterval(buildTimer);
      buildTimer = null;
      realBuildPending.value = false;
      buildPercent.value = 0;
      const detail = (error as { message?: string })?.message || String(error);
      const message = `${t('knowledgeEditor.graphExplorer.buildFailed')}${detail ? `: ${detail}` : ''}`;
      MessagePlugin.error(message);
      if (demoEnabled) {
        // 仅演示构建保留模拟回退，且会带「演示数据」标签。
        simulateMockBuild();
        return;
      }
      // 真实构建失败就停在设置步骤并展示错误，绝不注册假版本、假图。
      buildError.value = message;
      buildStage.value = 0;
      realBuildOk.value = false;
    });
};

const refreshAfterBuild = () => {
  buildDrawerVisible.value = false;
  // toast 版本号来自本次构建注册的会话版本（真实链路为后端返回的 version_hint）
  const doneVersion = buildVersion.value?.version || 'v0.1.0';
  if (realBuildOk.value) {
    // 真实构建：草稿已保存到 graph-builder，直接从后端拉真实图数据渲染
    loadGraph();
    MessagePlugin.success(t('knowledgeEditor.graphExplorer.buildDoneMsg', { version: doneVersion }));
    return;
  }
  if (!demoEnabled) {
    // 正常构建下不会走到这里；兜底也只重拉真实数据，不生成演示图。
    loadGraph();
    return;
  }
  // 会话构建版本对应的画布数据（demo v2 数据，与结果摘要 32/47 一致）
  const next = demoSessionBuildDocument();
  graphDoc.value = next;
  graphMeta.value = next.meta;
  demoMode.value = true;
  editMode.value = false;
  connectMode.value = false;
  dirty.value = false;
  post({ type: 'loadGraph', payload: toCanvasPayload(next) });
  post({ type: 'setReadOnly', enabled: true });
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.buildDoneMsg', { version: doneVersion }));
};

onMounted(loadGraph);

onUnmounted(() => {
  if (buildTimer) clearInterval(buildTimer);
});
</script>

<style lang="less" scoped>
.graph-explorer {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.graph-explorer__toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  flex-wrap: nowrap; /* 禁止换行堆叠：窄空间收缩搜索框而不是叠按钮 */
  overflow-x: auto;
  overflow-y: hidden;
  border-bottom: 1px solid var(--td-component-stroke);
  background: var(--td-bg-color-container);
  scrollbar-width: thin;
}
.graph-explorer__toolbar > * {
  flex-shrink: 0;
}
.graph-explorer__search {
  flex: 0 1 200px;
  min-width: 120px;
}
.graph-explorer__stat {
  margin-left: auto; /* 统计/版本推到右端 */
  white-space: nowrap;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-explorer__version {
  white-space: nowrap;
}

.graph-explorer__layout {
  width: 132px;
}

.graph-explorer__search {
  width: 200px;
}



.graph-explorer__version {
  white-space: nowrap;
}

.graph-explorer__build {
  margin-left: auto;
}

.graph-explorer__main {
  flex: 1;
  display: flex;
  min-height: 0;
  gap: 12px;
  padding: 0 16px 16px;
}
/* 右侧栏只保留一个滚动容器：此前每个 panel 各自 overflow-y:auto + 侧栏也滚，
   形成嵌套滚动；再叠加 detail-head 的 top:-12px 负吸顶，滚动时标题会盖到
   统计卡片上，视觉上就是「功能卡片和内容重叠」。 */
.graph-explorer__sidebar {
  flex: 0 0 360px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  overflow-y: auto;
  overflow-x: hidden;
  min-height: 0;
  padding-bottom: 6px;
  scrollbar-width: thin;
}
.graph-explorer__panel {
  flex: 0 0 auto;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm);
  padding: 16px 18px;
  background: var(--td-bg-color-container);
  min-width: 0;
  overflow: visible;
}
.graph-explorer__panel--detail {
  /* 详情随内容自然增高，由侧栏统一滚动，不再自己抢高度 */
  flex: 0 0 auto;
}
.graph-explorer__panel--empty {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 80px;
}
.graph-explorer__panel-title {
  margin: 0;
  font-size: var(--app-text-lg);
  font-weight: 600;
  line-height: 1.3;
  letter-spacing: -0.01em;
  color: var(--td-text-color-primary);
}
.graph-explorer__panel-empty {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__stats {
  display: flex;
  gap: 0;
  margin-top: 14px;
}
.graph-explorer__stat-item {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 0;
  & + & {
    padding-left: 14px;
    border-left: 1px solid var(--td-component-stroke);
  }
}
.graph-explorer__stat-value {
  font-size: var(--app-text-4xl);
  font-weight: 700;
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
  color: var(--td-text-color-primary);
}
.graph-explorer__stat-label {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  letter-spacing: 0.02em;
}
.graph-explorer__panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 14px;
}
.graph-explorer__panel-head .graph-explorer__panel-title {
  margin: 0;
}
.graph-explorer__panel-actions {
  display: flex;
  gap: 4px;
  flex-shrink: 0;
}
.graph-explorer__panel-action {
  border: 1px solid var(--td-component-stroke);
  background: transparent;
  border-radius: var(--app-radius-xs);
  padding: 3px 9px;
  font-size: var(--app-text-xs);
  font-weight: 500;
  line-height: 1.4;
  color: var(--td-text-color-secondary);
  cursor: pointer;
  white-space: nowrap;
  transition: color 0.12s ease, border-color 0.12s ease, background 0.12s ease;
  &:hover { color: var(--td-brand-color); border-color: var(--td-brand-color); }
  &.is-active {
    color: var(--td-brand-color);
    border-color: var(--td-brand-color);
    background: var(--td-brand-color-light);
  }
}
.graph-explorer__type-dist {
  margin-top: 16px;
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.graph-explorer__type-dist-title {
  margin: 0 0 6px;
  font-size: var(--app-text-xs);
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--td-text-color-secondary);
}
.graph-explorer__type-row {
  display: flex;
  align-items: center;
  gap: 9px;
  font-size: var(--app-text-sm);
  line-height: 1.5;
}
/* 可点击的过滤行：复选框 + 色点 + 名称 + 数量（graph-builder 图层行同款） */
.graph-explorer__type-row--toggle {
  padding: 4px 6px;
  margin: 0 -6px;
  border-radius: var(--app-radius-xs);
  cursor: pointer;
  user-select: none;
  transition: background 0.12s ease;
  &:hover { background: var(--td-bg-color-secondarycontainer); }
  input[type='checkbox'] {
    width: 14px;
    height: 14px;
    accent-color: var(--td-brand-color);
    cursor: pointer;
    flex-shrink: 0;
  }
}
.graph-explorer__type-name.is-hidden {
  color: var(--td-text-color-placeholder);
  text-decoration: line-through;
}
.graph-explorer__labels-switch {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--td-component-stroke);
}
.graph-explorer__type-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.graph-explorer__type-name {
  flex: 1;
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__type-dist--edges {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--td-component-stroke);
}
.graph-explorer__type-edge-icon {
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
}
.graph-explorer__type-count {
  font-variant-numeric: tabular-nums;
  font-weight: 500;
  color: var(--td-text-color-secondary);
}
/* 评分面板（graph-builder QualityPanel 同款结构） */
/* 图分析面板（graph-builder 同款 6 类算法榜单） */
.graph-explorer__analysis-toggle {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-xs);
  cursor: pointer;
  &:hover { color: var(--td-brand-color); }
}
.graph-explorer__analysis-controls {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 8px;
}
.graph-explorer__analysis-select { width: 100%; }
.graph-explorer__analysis-result-label {
  margin: 10px 0 4px;
  font-size: var(--app-text-xs);
  font-weight: 600;
  color: var(--td-text-color-secondary);
  line-height: 1.5;
}
.graph-explorer__analysis-item {
  display: flex;
  align-items: baseline;
  gap: 6px;
  padding: 3px 0;
  font-size: var(--app-text-xs);
  border-bottom: 1px dashed var(--td-component-stroke);
  &.is-clickable {
    cursor: pointer;
    &:hover .graph-explorer__analysis-name { color: var(--td-brand-color); }
  }
}
.graph-explorer__analysis-rank {
  width: 18px;
  flex-shrink: 0;
  color: var(--td-text-color-placeholder);
}
.graph-explorer__analysis-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__analysis-value {
  flex-shrink: 0;
  font-weight: 600;
  color: var(--td-brand-color);
}
.graph-explorer__analysis-more {
  margin-top: 6px;
  summary {
    font-size: var(--app-text-xs);
    color: var(--td-text-color-placeholder);
    cursor: pointer;
  }
}
.graph-explorer__analysis-more-row {
  display: flex;
  gap: 4px;
  padding: 2px 0;
  font-size: var(--app-text-2xs);
  line-height: 1.5;
  color: var(--td-text-color-placeholder);
  border-bottom: 1px dashed var(--td-component-stroke);
  overflow-wrap: anywhere;
}
.graph-explorer__analysis-more-name {
  flex-shrink: 0;
  font-weight: 500;
  color: var(--td-text-color-secondary);
}
.graph-explorer__score-head {
  display: flex;
  align-items: center;
  gap: 12px;
}
.graph-explorer__score-ring {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 60px;
  height: 60px;
  border: 2px solid;
  border-radius: var(--app-radius-sm);
  font-size: var(--app-text-4xl);
  font-weight: 700;
  line-height: 1;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
  flex-shrink: 0;
}
.graph-explorer__score-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.graph-explorer__score-grade {
  font-size: var(--app-text-lg);
  font-weight: 600;
}
.graph-explorer__score-blocking {
  align-self: flex-start;
}
.graph-explorer__score-issues {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-explorer__score-dims {
  margin-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.graph-explorer__score-dim-line {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  font-size: var(--app-text-sm);
}
.graph-explorer__score-dim-name {
  color: var(--td-text-color-primary);
}
.graph-explorer__score-dim-score {
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.graph-explorer__score-dim-bar {
  margin-top: 3px;
  height: 5px;
  border-radius: 3px;
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;
}
.graph-explorer__score-dim-fill {
  height: 100%;
  border-radius: 3px;
  transition: width 0.3s ease;
}
.graph-explorer__score-advice {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--td-component-stroke);
}
.graph-explorer__score-advice-item {
  margin: 4px 0 0;
  font-size: var(--app-text-xs);
  line-height: 1.6;
  color: var(--td-text-color-secondary);
}
.graph-explorer__score-findings {
  margin-top: 10px;
}
.graph-explorer__score-finding {
  margin-top: 6px;
  padding: 6px 8px;
  border-left: 3px solid;
  background: var(--td-bg-color-secondarycontainer);
  border-radius: 2px;
}
.graph-explorer__score-finding-head {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.graph-explorer__score-finding-sev {
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: 3px;
  font-size: var(--app-text-xs);
  font-weight: 500;
}
.graph-explorer__score-finding-title {
  flex: 1;
  min-width: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
  overflow-wrap: anywhere;
}
.graph-explorer__score-finding-msg {
  margin: 4px 0 0;
  font-size: var(--app-text-xs);
  line-height: 1.5;
  color: var(--td-text-color-secondary);
  overflow-wrap: anywhere;
}
.graph-explorer__detail-row {
  display: flex;
  gap: 10px;
  padding: 5px 0;
  font-size: var(--app-text-md);
  line-height: 1.6;
  align-items: baseline;
  & + & {
    border-top: 1px solid var(--td-component-stroke);
  }
}
.graph-explorer__detail-label {
  flex: 0 0 96px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  overflow-wrap: anywhere;
}
.graph-explorer__detail-value {
  flex: 1;
  min-width: 0;
  color: var(--td-text-color-primary);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
/* 对齐 graph-builder：ID/来源行、类型描述、阶段分组折叠、空值占位、raw 原始块 */
.graph-explorer__detail-id {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  line-height: 1.5;
  margin: -2px 0 6px;
  overflow-wrap: anywhere;
}
.graph-explorer__detail-typedesc {
  margin: 0 0 8px;
  font-size: var(--app-text-xs);
  line-height: 1.55;
  color: var(--td-text-color-secondary);
  padding: 6px 8px;
  background: var(--td-bg-color-container-hover);
  border-radius: var(--app-radius-xs);
}
.graph-explorer__detail-row.is-empty .graph-explorer__detail-value {
  color: var(--td-text-color-placeholder);
  font-style: italic;
}
.graph-explorer__detail-group {
  margin-bottom: 8px;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm, 6px);
  overflow: hidden;
}
.graph-explorer__detail-group-title {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 7px 9px;
  font-size: var(--app-text-sm);
  font-weight: 500;
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-container-hover);
  cursor: pointer;
  list-style: none;
  user-select: none;
  &::before {
    content: '';
    width: 5px; height: 5px;
    border-right: 1.5px solid currentColor;
    border-bottom: 1.5px solid currentColor;
    transform: rotate(45deg);
    transition: transform 0.15s;
  }
}
.graph-explorer__detail-group[open] > .graph-explorer__detail-group-title::before {
  transform: rotate(-135deg);
}
.graph-explorer__detail-group-count {
  margin-left: auto;
  font-size: var(--app-text-xs);
  font-weight: 400;
  color: var(--td-text-color-placeholder);
}
.graph-explorer__detail-group .graph-explorer__detail-props {
  padding: 6px 10px 9px;
}
.graph-explorer__raw {
  margin-top: 10px;
}
.graph-explorer__raw-pre {
  margin: 0;
  padding: 8px 9px;
  max-height: 260px;
  overflow: auto;
  font-size: var(--app-text-xs);
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-page);
}
.graph-explorer__neighbors {
  margin-top: 8px;
}
.graph-explorer__neighbor-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 6px 6px;
  margin: 0 -6px;
  border: 0;
  background: transparent;
  border-radius: var(--app-radius-xs);
  cursor: pointer;
  text-align: left;
  font-size: var(--app-text-sm);
  line-height: 1.5;
  transition: background 0.12s ease;
  &:hover { background: var(--td-bg-color-secondarycontainer); }
}
.graph-explorer__neighbor-arrow {
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
}
.graph-explorer__neighbor-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--td-text-color-primary);
}
.graph-explorer__neighbor-type {
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-2xs);
  flex-shrink: 0;
}
.graph-explorer__edge-dialog-tip {
  margin: 0 0 10px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  font-weight: 500;
}
.graph-explorer__edge-types {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.graph-explorer__edge-type-option {
  display: flex;
}
.graph-explorer__ai-review {
  margin-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}
/* 审核完成且全部无问题的绿色横幅（graph-builder Alert success 同款语义） */
.graph-explorer__ai-clean {
  padding: 8px 10px;
  border-left: 3px solid var(--td-success-color);
  background: rgba(43, 164, 113, 0.06);
  border-radius: 2px;
  font-size: var(--app-text-xs);
  color: var(--td-success-color);
}
/* 浏览态 tags 字段：逗号文本 → 标签片 */
.graph-explorer__detail-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  padding: 2px 0 6px 106px; /* 与 detail-label 96px + gap 10px 对齐 */
}
/* 浏览态：刚被 AI 采纳更新的字段行高亮 */
.graph-explorer__detail-row--updated {
  .graph-explorer__detail-value {
    color: var(--td-brand-color);
    font-weight: 500;
  }
  .graph-explorer__detail-label::after {
    content: '·AI';
    margin-left: 4px;
    font-size: var(--app-text-2xs);
    color: var(--td-brand-color);
  }
}
.graph-explorer__history-btn {
  flex-shrink: 0;
}
.graph-explorer__history-loading {
  display: flex;
  justify-content: center;
  padding: 32px 0;
}
.graph-explorer__history-hint {
  margin: 0 0 12px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-explorer__history-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  margin-bottom: 8px;
}
.graph-explorer__history-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.graph-explorer__history-time {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.graph-explorer__history-counts {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-explorer__history-empty {
  margin: 24px 0;
  text-align: center;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__export-btn {
  flex-shrink: 0;
}
.graph-explorer__left {
  flex: 0 0 180px;
  display: flex;
  min-height: 0;
}
.graph-explorer__tree {
  flex: 1;
  min-height: 0;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
  padding: 8px;
}
.graph-explorer__palette {
  flex: 0 0 64px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 4px;
  overflow-y: auto;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
}
.graph-explorer__palette-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  padding: 8px 2px;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm);
  background: transparent;
  cursor: pointer;
  transition: border-color 0.15s;
  &:hover { border-color: var(--td-brand-color); }
}
.graph-explorer__palette-dot {
  width: 12px;
  height: 12px;
  border-radius: 50%;
}
.graph-explorer__palette-label {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
  max-width: 56px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__canvas {
  position: relative;
  flex: 1;
  min-height: 0;
  border-top: 1px solid var(--td-border-level-1-color);
}

.graph-explorer__frame {
  width: 100%;
  height: 100%;
  border: none;
  display: block;
}

.graph-explorer__load-error {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  background: var(--td-bg-color-container);
  color: var(--td-text-color-secondary);
  z-index: 6;
}

.graph-explorer__load-error-text {
  margin: 0;
  font-size: 13px;
}

.graph-explorer__detail {
  position: absolute;
  top: 12px;
  left: 12px;
  max-width: 320px;
  padding: 10px 12px;
  border-radius: var(--app-radius-md, 6px);
  border: 1px solid var(--td-border-level-1-color);
  background: var(--td-bg-color-container);
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.08);
  z-index: 5;
}

.graph-explorer__detail-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 0 0 10px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--td-component-stroke);
}
.graph-explorer__detail-head .graph-explorer__detail-name {
  flex: 1;
  min-width: 0;
}
.graph-explorer__detail-close {
  flex-shrink: 0;
}

.graph-explorer__detail-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  flex-shrink: 0;
}

.graph-explorer__detail-name {
  font-weight: 600;
  font-size: var(--app-text-base);
  line-height: 1.4;
  letter-spacing: -0.01em;
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.graph-explorer__detail-close {
  margin-left: auto;
  border: none;
  background: transparent;
  cursor: pointer;
  color: var(--td-text-color-secondary);
  display: flex;
  padding: 2px;

  &:hover {
    color: var(--td-text-color-primary);
  }
}

.graph-explorer__detail-desc {
  margin: 10px 0 0;
  font-size: var(--app-text-md);
  color: var(--td-text-color-secondary);
  line-height: 1.75;
  &.is-clamped {
    display: -webkit-box;
    -webkit-line-clamp: 4;
    -webkit-box-orient: vertical;
    overflow: hidden;
    cursor: pointer;
    position: relative;
    &::after {
      content: '… 展开全文';
      position: absolute;
      right: 0;
      bottom: 0;
      background: var(--td-bg-color-container);
      color: var(--td-brand-color);
      font-size: var(--app-text-xs);
      padding-left: 12px;
    }
  }
}

.graph-explorer__edit-field {
  margin-top: 8px;
}
.graph-explorer__edit-prop {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}
.graph-explorer__edit-prop-key {
  flex: 0 0 100px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  word-break: break-all;
}
.graph-explorer__edit-actions {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}
.graph-explorer__detail-props {
  margin-top: 10px;
  border-top: 1px dashed var(--td-component-stroke);
  padding-top: 8px;
}
.graph-explorer__detail-props--scenes {
  min-width: 0;
}
.graph-explorer__detail-props-title {
  margin: 0 0 8px;
  font-size: var(--app-text-xs);
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--td-text-color-secondary);
}
/* 面板内全部输入控件字号统一（TDesign small=12px 基准，与字段 label 同级） */
aside :deep(.t-input__inner),
aside :deep(.t-textarea__inner) {
  font-size: var(--app-text-sm);
}
aside :deep(.t-select) {
  font-size: var(--app-text-sm);
}
/* 分组标题行右侧「AI辅助审核」按钮（graph-builder BulbOutlined 同款交互） */
.graph-explorer__group-ai-btn {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 7px;
  font-size: var(--app-text-xs);
  line-height: 18px;
  color: var(--td-brand-color);
  background: var(--td-brand-color-light, rgba(0, 82, 217, 0.06));
  border: 1px solid var(--td-brand-color);
  border-radius: 3px;
  cursor: pointer;
  white-space: nowrap;
  transition: opacity 0.12s ease;
  &:hover { opacity: 0.82; }
  &:disabled { cursor: default; opacity: 0.65; }
}
.graph-explorer__group-ai-icon {
  font-size: var(--app-text-sm);
  line-height: 1;
}
.graph-explorer__group-ai-spinner {
  width: 12px;
  height: 12px;
  border: 2px solid var(--td-brand-color);
  border-top-color: transparent;
  border-radius: 50%;
  animation: graph-explorer-spin 0.7s linear infinite;
}
@keyframes graph-explorer-spin {
  to { transform: rotate(360deg); }
}
/* tags 可编辑标签器（graph-builder TagsInput 同款：每条可删 + 输入回车添加） */
.graph-explorer__tag-editor {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  align-items: center;
}
.graph-explorer__tag-item--editable {
  display: inline-flex;
  align-items: center;
  gap: 3px;
}
.graph-explorer__tag-remove {
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-2xs);
  line-height: 1;
  cursor: pointer;
  padding: 1px;
  border-radius: 2px;
  &:hover { color: var(--td-error-color); background: var(--td-bg-color-secondarycontainer); }
}
.graph-explorer__tag-input {
  flex: 1 1 90px;
  min-width: 80px;
  border: 0;
  border-bottom: 1px dashed var(--td-component-stroke);
  background: transparent;
  font-size: var(--app-text-sm);
  line-height: 20px;
  padding: 1px 2px;
  color: var(--td-text-color-primary);
  outline: none;
  &:focus { border-bottom-color: var(--td-brand-color); }
}
/* ===== 表单式字段块（对齐 graph-builder PropertyPanel BlockField：label 上、值下）===== */
/* 输入控件：antd bordered=false 风格（白底无框，hover/focus 细边框）——对齐 graph-builder 实测截图 */
.graph-explorer__field-block :deep(.t-input),
.graph-explorer__field-block :deep(.t-textarea__inner),
.graph-explorer__field-block :deep(.t-select) {
  border-radius: 4px;
}
.graph-explorer__field-block :deep(.t-input) {
  background: transparent;
  border-color: transparent;
  padding-left: 6px;
  padding-right: 6px;
  &:hover { border-color: var(--td-component-stroke); }
  &:focus-within,
  &.t-is-focused {
    border-color: var(--td-brand-color);
    background: var(--td-bg-color-container);
  }
}
.graph-explorer__field-block :deep(.t-textarea__inner) {
  background: transparent;
  border-color: transparent;
  padding: 3px 6px;
  &:hover { border-color: var(--td-component-stroke); }
  &:focus {
    border-color: var(--td-brand-color);
    background: var(--td-bg-color-container);
  }
}
.graph-explorer__field-block {
  margin-bottom: 6px;
  min-width: 0;
  &:last-child { margin-bottom: 0; }
}
.graph-explorer__field-block-label {
  margin: 0 0 2px;
  font-size: var(--app-text-sm);
  line-height: 18px;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: 4px;
}
.graph-explorer__field-required {
  color: var(--td-error-color, #f53f3f);
  font-style: normal;
  margin-left: 1px;
}
.graph-explorer__field-ref-badge {
  display: inline-block;
  margin-left: 4px;
  padding: 0 4px;
  font-size: var(--app-text-2xs);
  line-height: 16px;
  color: var(--td-brand-color);
  background: var(--td-brand-color-light, rgba(0, 82, 217, 0.06));
  border-radius: 2px;
  font-weight: 400;
}
.graph-explorer__field-value {
  font-size: var(--app-text-sm);
  line-height: 1.6;
  color: var(--td-text-color-primary);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  word-break: break-word;
}
.graph-explorer__field-value--text {
  display: block;
  max-height: 160px;
  overflow: auto;
}
.graph-explorer__field-value.is-empty {
  color: var(--td-text-color-placeholder);
  font-style: italic;
}
.graph-explorer__field-block--updated .graph-explorer__field-value {
  color: var(--td-brand-color);
}
.graph-explorer__field-block--updated .graph-explorer__field-block-label::after {
  content: '· AI';
  margin-left: 2px;
  font-size: var(--app-text-2xs);
  color: var(--td-brand-color);
  font-weight: 400;
}
/* tags 列表：每条独立标签片（graph-builder antd Tag 同款视觉） */
.graph-explorer__tag-list {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.graph-explorer__tag-item {
  display: inline-block;
  max-width: 100%;
  padding: 1px 7px;
  font-size: var(--app-text-sm);
  line-height: 20px;
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-secondarycontainer, rgba(0, 0, 0, 0.03));
  border: 1px solid var(--td-component-stroke);
  border-radius: 3px;
  overflow-wrap: anywhere;
  white-space: normal;
}
.graph-explorer__props-table {
  margin: 0;
  display: grid;
  grid-template-columns: minmax(90px, auto) 1fr;
  gap: 4px 10px;
  font-size: var(--app-text-xs);
  dt {
    color: var(--td-text-color-secondary);
    word-break: break-all;
  }
  dd {
    margin: 0;
    color: var(--td-text-color-primary);
    word-break: break-all;
  }
}
.graph-explorer__detail-dot-icon {
  color: var(--td-text-color-secondary);
}
.graph-explorer__detail-endpoints {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 8px;
  flex-wrap: wrap;
}
.graph-explorer__endpoint {
  max-width: 45%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-secondarycontainer);
  border-radius: var(--app-radius-sm);
  padding: 2px 8px;
}
.graph-explorer__endpoint-arrow {
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
}
.graph-explorer__detail-meta {
  margin: 6px 0 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.graph-explorer__steps {
  margin-bottom: 16px;
}

.graph-explorer__section {
  margin-bottom: 16px;
}

.graph-explorer__section-title {
  margin: 0 0 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__connected-badge {
  margin-left: 8px;
  font-weight: 400;
}

.graph-explorer__docs {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 220px;
  overflow: auto;
}

.graph-explorer__docs-loading {
  display: block;
}

.graph-explorer__empty {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.graph-explorer__templates {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.graph-explorer__template-body {
  display: flex;
  flex-direction: column;
}

.graph-explorer__template-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__template-desc {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.4;
}

.graph-explorer__template-locked {
  margin-top: 8px;
  font-size: var(--app-text-sm);
  line-height: 1.5;
  color: var(--td-warning-color);
}

.graph-explorer__start {
  margin-top: 8px;
}

.graph-explorer__progress {
  padding: 24px 0 8px;
}

.graph-explorer__progress-text {
  margin: 12px 0 4px;
  font-size: 13px;
  color: var(--td-text-color-primary);
}

.graph-explorer__progress-hint {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.graph-explorer__result-title {
  margin: 16px 0 12px;
  font-size: 14px;
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__result-nums {
  display: flex;
  gap: 24px;
  margin-bottom: 16px;
}

.graph-explorer__result-num {
  display: flex;
  flex-direction: column;
}

.graph-explorer__result-value {
  font-size: 22px;
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__result-label {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}

.graph-explorer__result-version {
  margin: 0 0 16px;
  font-size: 13px;
  color: var(--td-text-color-secondary);
}

.graph-explorer__result-groups {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 16px;
}

.graph-explorer__group-tag {
  font-size: var(--app-text-sm);
}

.graph-explorer__publish-note {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 16px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}
</style>
