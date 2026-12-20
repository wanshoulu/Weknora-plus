<template>
  <div class="graph-explorer">
    <div class="graph-explorer__toolbar">
      <div class="graph-explorer__toolbar-group graph-explorer__toolbar-group--view">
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
        <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.graphExplorer.fitView')" @click="fit">
          <template #icon><t-icon name="fullscreen-2" /></template>
        </t-button>
      </t-tooltip>
      <t-tooltip :content="t('knowledgeEditor.graphExplorer.relayoutTip')">
        <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.graphExplorer.relayoutTip')" @click="relayout">
          <template #icon><t-icon name="chart-bubble" /></template>
        </t-button>
      </t-tooltip>
      <t-tooltip v-if="isNative" :content="t('knowledgeEditor.entityGraph.refresh')">
        <t-button variant="text" size="small" :loading="nativeLoading" :aria-label="t('knowledgeEditor.entityGraph.refresh')" @click="loadNativeGraph">
          <template #icon><t-icon name="refresh" /></template>
        </t-button>
      </t-tooltip>
      </div>
      <div class="graph-explorer__toolbar-group graph-explorer__toolbar-group--status">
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
      <t-tag v-if="isNative && nativeGraph?.truncated" size="small" theme="warning" variant="light">
        {{ t('knowledgeEditor.entityGraph.truncatedTip', { n: nodeCount }) }}
      </t-tag>
      <t-tooltip v-if="nativeShowPartial" :content="nativePartialTip">
        <t-tag size="small" theme="danger" variant="light">
          <template #icon><t-icon name="error-circle" /></template>
          {{ t('knowledgeEditor.entityGraph.partialFailed', { n: nativeGraph?.build_failed_docs ?? 0 }) }}
        </t-tag>
      </t-tooltip>
      </div>
      <div class="graph-explorer__toolbar-group graph-explorer__toolbar-group--actions">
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
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.ctxTemplateLibrary')">
          <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.graphExplorer.ctxTemplateLibrary')" @click="templateLibraryVisible = true">
            <template #icon><t-icon name="folder-open" /></template>
          </t-button>
        </t-tooltip>
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.undoTip')">
          <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.graphExplorer.undoTip')" :disabled="!canEditCanvas" @click="undoEdit">
            <template #icon><t-icon name="swap-left" /></template>
          </t-button>
        </t-tooltip>
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.redoTip')">
          <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.graphExplorer.redoTip')" :disabled="!canEditCanvas" @click="redoEdit">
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
        v-if="!isNative && draftArchivedCount > 0"
        size="small"
        variant="outline"
        class="graph-explorer__history-btn"
        @click="openDraftHistory"
      >
        <template #icon><t-icon name="history" /></template>
        {{ t('knowledgeEditor.graphExplorer.draftHistoryButton', { n: draftArchivedCount }) }}
      </t-button>
      <t-tooltip v-if="!isNative" :content="t('knowledgeEditor.graphExplorer.exportSource')">
        <t-button
          variant="text"
          size="small"
          :aria-label="t('knowledgeEditor.graphExplorer.exportSource')"
          class="graph-explorer__export-btn"
          :loading="exportingSource"
          @click="exportSourceModel"
        >
          <template #icon><t-icon name="download" /></template>
        </t-button>
      </t-tooltip>
      <t-dropdown
        v-if="!isNative"
        :options="ontologyExportOptions"
        trigger="click"
        placement="bottom-right"
        @click="handleOntologyExport"
      >
        <t-tooltip :content="t('knowledgeEditor.graphExplorer.exportOntology')" placement="top">
          <t-button
            variant="text"
            size="small"
            :aria-label="t('knowledgeEditor.graphExplorer.exportOntology')"
            class="graph-explorer__ontology-btn"
            :loading="exportingOntology"
          >
            <template #icon><t-icon name="file-export" /></template>
          </t-button>
        </t-tooltip>
      </t-dropdown>
      <t-tooltip v-if="nodeCount > 0" :content="t('knowledgeEditor.graphExplorer.trialButton')">
        <t-button
          variant="text"
          size="small"
          :aria-label="t('knowledgeEditor.graphExplorer.trialButton')"
          class="graph-explorer__trial-btn"
          @click="openTrialDrawer"
        >
          <template #icon><t-icon name="chat" /></template>
        </t-button>
      </t-tooltip>
      <!-- 内容浏览：读已发布版本（与画布草稿可能不一致），支持搜索/类型筛选/分页 -->
      <t-tooltip v-if="!isNative" :content="t('knowledgeEditor.graphExplorer.contentButtonTip')">
        <t-button
          variant="text"
          size="small"
          :aria-label="t('knowledgeEditor.graphExplorer.contentButton')"
          class="graph-explorer__content-btn"
          @click="openContentDrawer"
        >
          <template #icon><t-icon name="search" /></template>
        </t-button>
      </t-tooltip>
      <t-button v-if="!isNative" theme="primary" size="small" class="graph-explorer__build" @click="openBuildDrawer">
        <template #icon><t-icon name="add" /></template>
        {{ t('knowledgeEditor.graphExplorer.buildButton') }}
      </t-button>
      <t-tooltip :content="sidebarOpen ? t('menu.collapseSidebar') : t('menu.expandSidebar')">
        <t-button
          variant="text"
          size="small"
          class="graph-explorer__sidebar-toggle"
          :aria-label="sidebarOpen ? t('menu.collapseSidebar') : t('menu.expandSidebar')"
          :aria-pressed="sidebarOpen"
          @click="sidebarOpen = !sidebarOpen"
        >
          <template #icon><t-icon name="view-list" /></template>
        </t-button>
      </t-tooltip>
      </div>
    </div>

    <div class="graph-explorer__main" :class="{ 'is-editing': editMode, 'is-sidebar-hidden': !sidebarOpen }">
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
      <!-- 画布内工作台标识（左下）与操作提示（右下）；不拦截画布交互 -->
      <div v-if="!loadError && nodeCount > 0" class="graph-explorer__canvas-badge" aria-hidden="true">
        <t-icon name="link" size="14px" />
        <span>{{ t('knowledgeEditor.graphExplorer.workbenchBadge') }}</span>
      </div>
      <div v-if="!loadError && nodeCount > 0" class="graph-explorer__canvas-hints" aria-hidden="true">
        <span>{{ t('knowledgeEditor.graphExplorer.hintPan') }}</span>
        <span>{{ t('knowledgeEditor.graphExplorer.hintZoom') }}</span>
        <span>{{ t('knowledgeEditor.graphExplorer.hintSelect') }}</span>
      </div>
      <!-- 未建图：空态给出明确的下一步（开始构建 / 重新加载） -->
      <div v-if="loadError && graphNotBuilt" class="graph-explorer__load-error is-empty-state">
        <span class="graph-explorer__empty-icon">
          <t-icon name="link" size="30px" />
        </span>
        <p class="graph-explorer__empty-title">{{ t('knowledgeEditor.graphExplorer.emptyTitle') }}</p>
        <p class="graph-explorer__load-error-text">{{ loadError }}</p>
        <div class="graph-explorer__empty-actions">
          <t-button theme="primary" size="small" @click="openBuildDrawer">
            <template #icon><t-icon name="add" /></template>
            {{ t('knowledgeEditor.graphExplorer.buildButton') }}
          </t-button>
          <t-button size="small" variant="outline" @click="loadGraph">
            <template #icon><t-icon name="refresh" /></template>
            {{ t('knowledgeEditor.graphExplorer.retryLoad') }}
          </t-button>
        </div>
      </div>
      <!-- 加载失败占位：任何环节出错都不允许画布静默空白 -->
      <div v-else-if="loadError" class="graph-explorer__load-error">
        <t-icon name="error-circle" size="28px" />
        <p class="graph-explorer__load-error-text">{{ loadError }}</p>
        <t-button size="small" variant="outline" @click="loadGraph">
          <template #icon><t-icon name="refresh" /></template>
          {{ t('knowledgeEditor.graphExplorer.retryLoad') }}
        </t-button>
      </div>
      <!-- native 实体图：加载中 / 构建态（未构建、构建中、全部失败可重解析、已抽取但无实体） -->
      <div v-if="isNative && nativeLoading && nodeCount === 0" class="graph-explorer__load-error">
        <t-loading show size="28px" :text="t('knowledgeEditor.entityGraph.loading')" />
      </div>
      <div v-else-if="isNative && !nativeLoading && !loadError && nodeCount === 0" class="graph-explorer__load-error is-empty-state graph-explorer__native-state">
        <template v-if="nativeBuildStatus === 'failed'">
          <span class="graph-explorer__empty-icon"><t-icon name="error-circle" size="30px" /></span>
          <p class="graph-explorer__empty-title">{{ t('knowledgeEditor.entityGraph.failedTitle') }}</p>
          <p class="graph-explorer__load-error-text">{{ t('knowledgeEditor.entityGraph.failedDesc') }}</p>
          <p v-if="nativeGraph?.build_reason" class="graph-explorer__native-reason">{{ nativeGraph.build_reason }}</p>
          <div v-if="nativeFailedDocs.length" class="graph-explorer__native-failed">
            <div v-for="f in nativeFailedDocs" :key="f.knowledge_id" class="graph-explorer__native-failed-item">
              <div class="graph-explorer__native-failed-main">
                <span class="graph-explorer__native-failed-title" :title="f.title">{{ f.title || f.knowledge_id }}</span>
                <span v-if="f.reason" class="graph-explorer__native-failed-reason" :title="f.reason">{{ f.reason }}</span>
              </div>
              <t-button size="small" variant="outline" :loading="nativeReparseIds.has(f.knowledge_id)" @click="reparseNativeDoc(f.knowledge_id)">
                {{ t('knowledgeEditor.entityGraph.reparseDoc') }}
              </t-button>
            </div>
            <p v-if="nativeMoreFailed > 0" class="graph-explorer__native-more">
              {{ t('knowledgeEditor.entityGraph.failedMore', { n: nativeMoreFailed }) }}
            </p>
          </div>
        </template>
        <template v-else-if="nativeBuildStatus === 'running'">
          <t-loading show size="28px" />
          <p class="graph-explorer__empty-title">{{ t('knowledgeEditor.entityGraph.runningTitle') }}</p>
          <p class="graph-explorer__load-error-text">{{ t('knowledgeEditor.entityGraph.runningDesc') }}</p>
        </template>
        <template v-else-if="nativeBuildStatus === 'empty'">
          <span class="graph-explorer__empty-icon"><t-icon name="chart-bubble" size="30px" /></span>
          <p class="graph-explorer__empty-title">{{ t('knowledgeEditor.entityGraph.emptyTitle') }}</p>
          <p class="graph-explorer__load-error-text">{{ t('knowledgeEditor.entityGraph.emptyExtractedDesc') }}</p>
        </template>
        <template v-else>
          <span class="graph-explorer__empty-icon"><t-icon name="chart-bubble" size="30px" /></span>
          <p class="graph-explorer__empty-title">{{ t('knowledgeEditor.entityGraph.emptyTitle') }}</p>
          <p class="graph-explorer__load-error-text">{{ t('knowledgeEditor.entityGraph.emptyDesc') }}</p>
        </template>
        <div class="graph-explorer__empty-actions">
          <t-button size="small" variant="outline" @click="loadNativeGraph">
            <template #icon><t-icon name="refresh" /></template>
            {{ t('knowledgeEditor.entityGraph.retry') }}
          </t-button>
        </div>
      </div>
    </div>

    <!-- 右侧常驻信息栏：统计 / 打分 / 选中详情（含 AI 辅助审核） -->
    <aside class="graph-explorer__sidebar">
      <!-- 右侧栏两个视图：属性详情（选中节点/边自动切换）与概览（统计/过滤/分析/评分）。
           对齐 graph-builder 的「属性面板常驻」定位：不再把 6 块内容竖着叠在一起。 -->
      <div
        class="graph-explorer__inspector-tabs"
        role="tablist"
        :aria-label="t('knowledgeEditor.graphExplorer.inspectorAria')"
      >
        <button
          type="button"
          role="tab"
          class="graph-explorer__inspector-tab"
          :class="{ 'is-active': inspectorTab === 'detail' }"
          :aria-selected="inspectorTab === 'detail'"
          @click="inspectorTab = 'detail'"
        >
          {{ t('knowledgeEditor.graphExplorer.inspectorDetail') }}
          <span class="graph-explorer__inspector-tab-dot" :class="{ 'is-on': hasSelection }" aria-hidden="true" />
        </button>
        <button
          type="button"
          role="tab"
          class="graph-explorer__inspector-tab"
          :class="{ 'is-active': inspectorTab === 'overview' }"
          :aria-selected="inspectorTab === 'overview'"
          @click="inspectorTab = 'overview'"
        >
          {{ t('knowledgeEditor.graphExplorer.inspectorOverview') }}
        </button>
      </div>
      <template v-if="inspectorTab === 'overview'">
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

      <!-- 图分析：graph-builder 模式本地计算；native 模式中心性/社区/度/路径走有界后端查询 -->
      <div class="graph-explorer__panel graph-explorer__analysis">
        <div class="graph-explorer__panel-head">
          <p class="graph-explorer__panel-title">{{ t('knowledgeEditor.graphExplorer.analysisTitle') }}</p>
          <button
            type="button"
            class="graph-explorer__analysis-toggle"
            :aria-expanded="analysisOpen"
            :aria-label="analysisOpen ? t('knowledgeEditor.graphExplorer.analysisCollapse') : t('knowledgeEditor.graphExplorer.analysisExpand')"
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
              <t-option value="path" :label="t('knowledgeEditor.graphExplorer.analysisPath')" />
            </t-select>
            <template v-if="analysisType === 'path'">
              <t-select
                v-model="analysisPathSource"
                size="small"
                filterable
                clearable
                class="graph-explorer__analysis-select"
                :placeholder="t('knowledgeEditor.graphExplorer.analysisPathSource')"
              >
                <t-option
                  v-for="n in graphDoc?.nodes || []"
                  :key="'path-src-' + n.id"
                  :value="n.id"
                  :label="analysisNodeLabel(n)"
                />
              </t-select>
              <t-select
                v-model="analysisPathTarget"
                size="small"
                filterable
                clearable
                class="graph-explorer__analysis-select"
                :placeholder="t('knowledgeEditor.graphExplorer.analysisPathTarget')"
              >
                <t-option
                  v-for="n in graphDoc?.nodes || []"
                  :key="'path-dst-' + n.id"
                  :value="n.id"
                  :label="analysisNodeLabel(n)"
                />
              </t-select>
            </template>
            <t-button size="small" theme="primary" block :loading="analysisLoading" :disabled="analysisLoading" @click="runAnalysis">
              {{ analysisLoading ? t('knowledgeEditor.graphExplorer.analysisRunning') : t('knowledgeEditor.graphExplorer.analysisRun') }}
            </t-button>
          </div>
          <p v-if="analysisError" class="graph-explorer__panel-empty" role="alert">{{ analysisError }}</p>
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

      <!-- 质量评分（结果快照）：与质检 Tab 同一接口同一口径，只展示结果；
           四维业务口径 结构完整性/内容完整性/语义充分性/图联通性（commit 196ddf4 产品口径），
           总分同质检 Tab 的诚实分算法（未评估维度按 0 分计入）；评分动作与细分指标在质检 Tab，
           「查看质检详情」跳转过去。 -->
      <template v-if="!isNative">
      <div class="graph-explorer__panel">
        <div class="graph-explorer__panel-head">
          <p class="graph-explorer__panel-title">{{ t('knowledgeEditor.graphExplorer.scoreTitle') }}</p>
          <t-button
            size="small"
            variant="text"
            @click="goQualityTab"
          >
            {{ t('knowledgeEditor.graphExplorer.scoreViewDetail') }}
            <template #icon><t-icon name="chevron-right" /></template>
          </t-button>
        </div>
        <template v-if="sidebarScore">
          <!-- 总分 + 等级 + 阻断标记 -->
          <div class="graph-explorer__score-head">
            <span
              class="graph-explorer__score-ring"
              :style="{ color: sidebarDisplayGradeColor, borderColor: sidebarDisplayGradeColor, background: sidebarDisplayGradeColor + '14' }"
            >{{ sidebarDisplayScore }}</span>
            <div class="graph-explorer__score-meta">
              <span class="graph-explorer__score-grade" :style="{ color: sidebarDisplayGradeColor }">
                {{ sidebarDisplayGrade }} · {{ gradeLabel }}
              </span>
              <t-tag
                v-if="sidebarHasSkipped"
                size="small"
                theme="warning"
                variant="light"
                class="graph-explorer__score-blocking"
              >
                {{ t('knowledgeEditor.graphExplorer.scorePartialTag') }}
              </t-tag>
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
      </template>
      </template>

      <template v-else>
      <!-- 选中详情：节点（编辑/浏览）或边 -->
      <div v-if="selectedNode" class="graph-explorer__panel graph-explorer__panel--detail">
        <div class="graph-explorer__detail-top">
          <span class="graph-explorer__detail-kicker">
            <span class="graph-explorer__detail-kicker-dot" :style="{ background: nodeColor(selectedNode.type) }" />
            {{ t('knowledgeEditor.graphExplorer.detailNodeProps') }}
          </span>
          <t-tag size="small" variant="light" class="graph-explorer__detail-type-tag" :title="nodeTypeDesc(selectedNode.type)">{{ nodeTypeDisplay(selectedNode.type) }}</t-tag>
          <button type="button" class="graph-explorer__detail-close" :aria-label="t('common.close')" @click="selectedNode = null">
            <t-icon name="close" size="14px" />
          </button>
        </div>
        <div class="graph-explorer__detail-title-row">
          <h3 class="graph-explorer__detail-name" :title="selectedNode.name">{{ selectedNode.name }}</h3>
        </div>
        <!-- 头部元信息：ID + 角色 + 关联数（对齐 graph-builder PropertyPanel 的 ID/来源行） -->
        <div v-if="!isNative" class="graph-explorer__detail-id">
          <span class="graph-explorer__detail-id-tag">ID</span>
          <span class="graph-explorer__detail-id-code" :title="selectedNode.id">{{ selectedNode.id }}</span>
          <span v-if="nodeRoleOf(selectedNode)" class="graph-explorer__detail-id-role">{{ nodeRoleOf(selectedNode) }}</span>
          <span class="graph-explorer__detail-id-count">{{ t('knowledgeEditor.graphExplorer.detailRelations', { n: nodeDegree(selectedNode.id) }) }}</span>
        </div>
        <template v-if="!isNative && editMode && editingNode">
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
            <!-- scenes 字段专用：结构化场景卡片编辑器（与浏览态同一组件，schema 全字段配置驱动） -->
            <SceneView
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
              v-for="(item, i) in aiReviewItems.filter(it => reviewFieldKeyOf(it) === field.key)"
              :key="field.key + '-' + i"
              :item="item"
              :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
              @apply="applyAiSuggestion(item)"
              @dismiss="dismissAiItem(item)"
            />
          </div>
          <!-- 不属于任何已知字段的建议收在「其他建议」里 -->
          <div v-if="aiReviewItems.some(it => !currentFields.some(f => f.key === reviewFieldKeyOf(it)))" class="graph-explorer__ai-review">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.aiOtherSuggestions') }}</p>
            <AiReviewCard
              v-for="(item, i) in aiReviewItems.filter(it => !currentFields.some(f => f.key === reviewFieldKeyOf(it)))"
              :key="'other-' + i"
              :item="item"
              :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
              @apply="applyAiSuggestion(item)"
              @dismiss="dismissAiItem(item)"
            />
          </div>
          <!-- 审核入口 + 全部无问题横幅 -->
          <div class="graph-explorer__ai-review">
            <t-button
              class="graph-explorer__detail-action-btn"
              size="small"
              variant="outline"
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
        <template v-else-if="!isNative">
          <!-- schema 字段全量展示（对齐 graph-builder templateToEditorSchema：
               阶段分组 property_sections + 未声明字段进「✨ 类型专属分组」，不排除任何字段；
               scenes 在所属分组内渲染 SceneView 卡片 = BlockField case 'scenes' 同款） -->
          <details
            v-for="group in browseFieldGroups"
            :key="group.title"
            class="graph-explorer__detail-group"
            open
          >
            <summary class="graph-explorer__detail-group-title">
              {{ group.title }}<span class="graph-explorer__detail-group-count">{{ group.rows.length }}</span>
              <button
                type="button"
                class="graph-explorer__group-ai-btn"
                :class="{ 'is-running': aiGroupRunning.has(group.title) }"
                :disabled="aiGroupRunning.has(group.title)"
                @click.stop.prevent="runGroupReview(group.title, group.rows.filter(r => r.type !== 'scenes').map(r => r.key))"
              >
                <t-icon name="robot" size="12px" class="graph-explorer__group-ai-icon" />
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
                <!-- scenes 字段：结构化场景卡编辑器（graph-builder BlockField case 'scenes' 同款，就地渲染在所属分组内） -->
                <div v-if="row.type === 'scenes'" class="graph-explorer__field-block">
                  <p class="graph-explorer__field-block-label">
                    {{ row.label }}<em v-if="row.required" class="graph-explorer__field-required">*</em>
                  </p>
                  <SceneView :model-value="rawSceneValue" :read-only="!canEditCanvas" @change="(v: string) => onScenesEdit(v)" />
                </div>
                <!-- 可编辑字段块（graph-builder BlockField 同款：每个字段就是输入控件，直接改） -->
                <div v-else class="graph-explorer__field-block" :class="{ 'is-empty': row.empty, 'graph-explorer__field-block--updated': aiUpdatedFields.has(row.key) }">
                  <p class="graph-explorer__field-block-label">
                    {{ row.label }}<em v-if="row.required" class="graph-explorer__field-required">*</em>
                  </p>
                  <!-- tags：可增删标签编辑器（graph-builder TagsInput 同款：×删除、输入回车添加） -->
                  <div v-if="row.type === 'tags'" class="graph-explorer__tag-editor">
                    <span v-for="tg in tagListOf(row.key)" :key="tg" class="graph-explorer__tag-item graph-explorer__tag-item--editable">
                      {{ tg }}
                      <button v-if="canEditCanvas" type="button" class="graph-explorer__tag-remove" @click="removeTag(row.key, tg)" :title="t('knowledgeEditor.graphExplorer.tagRemoveTip')"><t-icon name="close" size="10px" /></button>
                    </span>
                    <input
                      v-if="canEditCanvas"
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
                    :disabled="!canEditCanvas"
                    :placeholder="row.label"
                    @change="(v: unknown) => onFieldEdit(row.key, String(v ?? ''))"
                  />
                  <!-- 多行文本：change 即静默保存（defer 不弹提示） -->
                  <t-textarea
                    v-else-if="row.type === 'multiline'"
                    :value="rawFieldValue(row.key)"
                    size="small"
                    :autosize="{ minRows: 2, maxRows: 8 }"
                    :disabled="!canEditCanvas"
                    :placeholder="row.label"
                    @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                  />
                  <!-- 普通字段：单行输入，回车/失焦保存 -->
                  <t-input
                    v-else
                    :value="rawFieldValue(row.key)"
                    size="small"
                    :disabled="!canEditCanvas"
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
                  :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
                  @apply="applyAiSuggestionThenSave(item, group.title)"
                  @dismiss="dismissAiItem(item)"
                />
              </template>
              <!-- 本组审核中不属于任何已展示字段的建议（AI 返回 field 与组字段不对齐时的兜底，不丢内容） -->
              <template v-if="(aiGroupItems[group.title] ?? []).some(it => !group.rows.some(r => r.key === reviewFieldKeyOf(it)))">
                <AiReviewCard
                  v-for="(item, i) in (aiGroupItems[group.title] ?? []).filter(it => !group.rows.some(r => r.key === reviewFieldKeyOf(it)))"
                  :key="'grp-other-' + group.title + '-' + i"
                  :item="item"
                  :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
                  @apply="applyAiSuggestionThenSave(item, group.title)"
                  @dismiss="dismissAiItem(item)"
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
                    <button v-if="canEditCanvas" type="button" class="graph-explorer__tag-remove" @click="removeTag(row.key, tg)" :aria-label="t('knowledgeEditor.graphExplorer.tagRemoveTip')"><t-icon name="close" size="10px" /></button>
                  </span>
                  <input v-if="canEditCanvas" class="graph-explorer__tag-input" :placeholder="t('knowledgeEditor.graphExplorer.tagAddPlaceholder')" @keydown.enter.prevent="onTagAdd(row.key, $event)" />
                </div>
                <t-textarea
                  v-else-if="row.type === 'multiline'"
                  :value="rawFieldValue(row.key)"
                  size="small"
                  :autosize="{ minRows: 2, maxRows: 8 }"
                  :disabled="!canEditCanvas"
                  :placeholder="row.label"
                  @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                />
                <t-input
                  v-else
                  :value="rawFieldValue(row.key)"
                  size="small"
                  :disabled="!canEditCanvas"
                  :placeholder="row.empty ? row.label : ''"
                  @change="(v: string) => onFieldEdit(row.key, v, { defer: true })"
                  @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
                />
              </div>
            </template>
          </div>
          <!-- 详情底部操作区：上游取证 / AI 审核（同排轻量按钮，不抢字段内容层级） -->
          <div class="graph-explorer__detail-actions">
            <t-tooltip :content="t('knowledgeEditor.graphExplorer.detailForensicsTip')">
              <t-button
                class="graph-explorer__detail-action-btn"
                size="small"
                variant="outline"
                :loading="detailLoading"
                @click="loadDetailForSelected"
              >
                <template #icon><t-icon name="search" /></template>
                {{ t('knowledgeEditor.graphExplorer.detailForensics') }}
              </t-button>
            </t-tooltip>
            <t-button
              class="graph-explorer__detail-action-btn"
              size="small"
              variant="outline"
              :loading="aiReviewing"
              @click="runAiReview"
            >
              <template #icon><t-icon name="robot" /></template>
              {{ aiReviewItems.length ? t('knowledgeEditor.graphExplorer.aiReReview') : t('knowledgeEditor.graphExplorer.aiReview') }}
            </t-button>
          </div>
          <!-- AI 辅助审核：浏览模式直接对选中节点逐字段审（采纳即写画布+静默保存草稿） -->
          <div class="graph-explorer__ai-review">
            <div v-if="aiRanOnce && !aiReviewing && !aiReviewItems.length" class="graph-explorer__ai-clean">
              {{ t('knowledgeEditor.graphExplorer.aiAllClean') }}
            </div>
            <!-- 不属于任何已展示字段的建议（如 description 未在字段表出现时） -->
            <template v-if="aiReviewItems.length">
              <AiReviewCard
                v-for="(item, i) in aiReviewItems.filter(it => !browseFieldRows.some(r => r.key === reviewFieldKeyOf(it)))"
                :key="'browse-other-' + i"
                :item="item"
                :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
                @apply="applyAiSuggestionThenSave(item)"
                @dismiss="dismissAiItem(item)"
              />
            </template>
          </div>
          <!-- 直接关联列表：点击跳转选中 -->
          <div v-if="nodeNeighbors(selectedNode.id).length" class="graph-explorer__neighbors">
            <p class="graph-explorer__neighbors-head">
              <span class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.neighborsTitle') }}</span>
              <span class="graph-explorer__neighbors-count">{{ nodeNeighbors(selectedNode.id).length }}</span>
            </p>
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
        <!-- native 实体图：只读属性（连接数 / 来源分块 / 属性 / 关联关系 / 原始数据） -->
        <template v-else>
          <div class="graph-explorer__detail-props">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailProps') }}</p>
            <dl class="graph-explorer__props-table">
              <dt>{{ t('knowledgeEditor.entityGraph.detailDegree') }}</dt>
              <dd>{{ nativeNodeDegree(selectedNode) }}</dd>
              <dt>{{ t('knowledgeEditor.entityGraph.detailChunks') }}</dt>
              <dd>{{ nativeNodeChunks(selectedNode) }}</dd>
            </dl>
            <div v-if="nativeNodeAttributes(selectedNode).length" class="graph-explorer__tag-editor">
              <span v-for="tg in nativeNodeAttributes(selectedNode)" :key="tg" class="graph-explorer__tag-item">{{ tg }}</span>
            </div>
          </div>
          <div v-if="nodeNeighbors(selectedNode.id).length" class="graph-explorer__neighbors">
            <p class="graph-explorer__neighbors-head">
              <span class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.entityGraph.detailRelations') }}</span>
              <span class="graph-explorer__neighbors-count">{{ nodeNeighbors(selectedNode.id).length }}</span>
            </p>
            <button
              v-for="nb in nodeNeighbors(selectedNode.id)"
              :key="nb.id + ':' + nb.edgeType"
              type="button"
              class="graph-explorer__neighbor-row"
              @click="focusNode(nb.id)"
            >
              <span class="graph-explorer__neighbor-arrow" :title="nb.direction">{{ nb.direction === 'out' ? '→' : '←' }}</span>
              <span class="graph-explorer__neighbor-name">{{ nb.name }}</span>
              <span class="graph-explorer__neighbor-type">{{ nb.edgeType }}</span>
            </button>
          </div>
          <details class="graph-explorer__detail-group graph-explorer__raw">
            <summary class="graph-explorer__detail-group-title">{{ t('knowledgeEditor.graphExplorer.detailRaw') }}</summary>
            <pre class="graph-explorer__raw-pre">{{ rawNodeJson(selectedNode) }}</pre>
          </details>
        </template>
      </div>

      <!-- 选中边详情 -->
      <div v-else-if="selectedEdge" class="graph-explorer__panel graph-explorer__panel--detail">
        <div class="graph-explorer__detail-top">
          <span class="graph-explorer__detail-kicker">
            <span class="graph-explorer__detail-kicker-line" :style="{ background: edgeTypeColor(selectedEdge.type) }" />
            {{ t('knowledgeEditor.graphExplorer.detailEdgeProps') }}
          </span>
          <t-tag size="small" variant="light" class="graph-explorer__detail-type-tag" :title="edgeTypeDesc(selectedEdge.type)">{{ selectedEdge.type }}</t-tag>
          <button type="button" class="graph-explorer__detail-close" :aria-label="t('common.close')" @click="selectedEdge = null">
            <t-icon name="close" size="14px" />
          </button>
        </div>
        <div class="graph-explorer__detail-title-row">
          <h3 class="graph-explorer__detail-name" :title="edgeTypeDisplay(selectedEdge.type)">{{ edgeTypeDisplay(selectedEdge.type) }}</h3>
        </div>
        <div v-if="!isNative" class="graph-explorer__detail-id">
          <span class="graph-explorer__detail-id-tag">ID</span>
          <span class="graph-explorer__detail-id-code" :title="selectedEdge.id">{{ selectedEdge.id }}</span>
          <span class="graph-explorer__detail-id-role">{{ selectedEdge.type }}</span>
        </div>
        <div class="graph-explorer__detail-endpoints">
          <button
            type="button"
            class="graph-explorer__endpoint"
            :title="selectedEdge.source"
            @click="focusNode(selectedEdge.source)"
          >{{ nodeName(selectedEdge.source) }}</button>
          <t-icon name="arrow-right" size="14px" class="graph-explorer__endpoint-arrow" />
          <button
            type="button"
            class="graph-explorer__endpoint"
            :title="selectedEdge.target"
            @click="focusNode(selectedEdge.target)"
          >{{ nodeName(selectedEdge.target) }}</button>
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
          <!-- 浏览模式：边 schema 字段（graph-builder BlockField 同款类型分派：enum 下拉 / number 数字 / tags 标签编辑器 / multiline 多行） -->
          <div v-if="browseEdgeRows.length" class="graph-explorer__detail-props">
            <p class="graph-explorer__detail-props-title">{{ t('knowledgeEditor.graphExplorer.detailProps') }}</p>
            <div v-for="row in browseEdgeRows" :key="row.key" class="graph-explorer__field-block" :class="{ 'is-empty': row.empty }">
              <p class="graph-explorer__field-block-label">
                {{ row.label }}<em v-if="row.required" class="graph-explorer__field-required">*</em>
              </p>
              <div v-if="row.type === 'tags'" class="graph-explorer__tag-editor">
                <span v-for="tg in edgeTagListOf(row.key)" :key="tg" class="graph-explorer__tag-item graph-explorer__tag-item--editable">
                  {{ tg }}
                  <button v-if="canEditCanvas" type="button" class="graph-explorer__tag-remove" @click="removeEdgeTag(row.key, tg)" :aria-label="t('knowledgeEditor.graphExplorer.tagRemoveTip')"><t-icon name="close" size="10px" /></button>
                </span>
                <input v-if="canEditCanvas" class="graph-explorer__tag-input" :placeholder="t('knowledgeEditor.graphExplorer.tagAddPlaceholder')" @keydown.enter.prevent="onEdgeTagAdd(row.key, $event)" />
              </div>
              <t-select
                v-else-if="row.type === 'enum' && row.options.length"
                :value="rawEdgeFieldValue(row.key) || undefined"
                :options="row.options.map(o => ({ label: o, value: o }))"
                size="small"
                clearable
                :disabled="!canEditCanvas"
                :placeholder="row.label"
                @change="(v: unknown) => onEdgeFieldEdit(row.key, String(v ?? ''), { defer: true })"
              />
              <t-textarea
                v-else-if="row.type === 'multiline'"
                :value="rawEdgeFieldValue(row.key)"
                size="small"
                :autosize="{ minRows: 2, maxRows: 6 }"
                :disabled="!canEditCanvas"
                :placeholder="row.label"
                @change="(v: string) => onEdgeFieldEdit(row.key, v, { defer: true })"
              />
              <t-input
                v-else
                :type="row.type === 'number' ? 'number' : 'text'"
                :value="rawEdgeFieldValue(row.key)"
                size="small"
                :disabled="!canEditCanvas"
                :placeholder="row.empty ? row.label : ''"
                @change="(v: string) => onEdgeFieldEdit(row.key, v, { defer: true })"
                @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
              />
              <!-- 该字段的 AI 审核建议内联卡片 -->
              <AiReviewCard
                v-for="(item, i) in edgeReviewItems.filter(it => reviewFieldKeyOf(it) === row.key)"
                :key="'edge-' + row.key + '-' + i"
                :item="item"
                :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
                @apply="applyEdgeReviewSuggestion(item)"
                @dismiss="dismissAiItem(item)"
              />
            </div>
          </div>
          <!-- 边的 AI 辅助审核（后端 node-review 原生支持 kind:edge）：
               按当前边类型的全部模板字段发起审核，建议卡内联到对应字段下方 -->
          <div v-if="!isNative" class="graph-explorer__detail-actions graph-explorer__detail-actions--single">
            <t-button
              class="graph-explorer__detail-action-btn"
              size="small"
              variant="outline"
              :loading="edgeReviewRunning"
              :disabled="!canEditCanvas"
              @click="runEdgeReview"
            >
              <template #icon><t-icon name="robot" /></template>
              {{ edgeReviewItems.length ? t('knowledgeEditor.graphExplorer.aiReReview') : t('knowledgeEditor.graphExplorer.aiReview') }}
            </t-button>
          </div>
          <div v-if="!isNative" class="graph-explorer__ai-review">
            <div v-if="edgeReviewRan && !edgeReviewRunning && !edgeReviewItems.length" class="graph-explorer__ai-clean">
              {{ t('knowledgeEditor.graphExplorer.aiAllClean') }}
            </div>
            <!-- 不属于任何已展示字段的建议（兜底，不丢内容） -->
            <template v-if="edgeReviewItems.length">
              <AiReviewCard
                v-for="(item, i) in edgeReviewItems.filter(it => !browseEdgeRows.some(r => r.key === reviewFieldKeyOf(it)))"
                :key="'edge-other-' + i"
                :item="item"
                :can-apply="canEditCanvas"
              :decision="aiDecisions[decisionKey(item)]"
                @apply="applyEdgeReviewSuggestion(item)"
                @dismiss="dismissAiItem(item)"
              />
            </template>
          </div>
          <!-- 边的原始数据折叠块 -->
          <details class="graph-explorer__detail-group graph-explorer__raw">
            <summary class="graph-explorer__detail-group-title">{{ t('knowledgeEditor.graphExplorer.detailRaw') }}</summary>
            <pre class="graph-explorer__raw-pre">{{ rawEdgeJson(selectedEdge) }}</pre>
          </details>
        </template>
      </div>

      <!-- 属性详情空态（graph-builder PropertyPanel 空态同款：图标 + 标题 + 操作提示） -->
      <div v-else class="graph-explorer__panel graph-explorer__panel--empty graph-explorer__detail-empty">
        <span class="graph-explorer__detail-empty-icon" aria-hidden="true">
          <t-icon name="link" size="22px" />
        </span>
        <p class="graph-explorer__detail-empty-title">{{ t('knowledgeEditor.graphExplorer.detailEmptyTitle') }}</p>
        <p class="graph-explorer__detail-empty-desc">{{ t('knowledgeEditor.graphExplorer.detailEmptyDesc') }}</p>
        <ul class="graph-explorer__detail-empty-tips">
          <li>{{ t('knowledgeEditor.graphExplorer.detailEmptyTip1') }}</li>
          <li>{{ t('knowledgeEditor.graphExplorer.detailEmptyTip2') }}</li>
          <li>{{ t('knowledgeEditor.graphExplorer.detailEmptyTip3') }}</li>
        </ul>
      </div>
      </template>
    </aside>
    </div>

    <!-- 新建节点弹窗（对齐 graph-builder AddNodeModal：类型选择+必填字段动态表单，
         事前拦截必填缺失，不再落"新建XX"空节点靠事后校验兜底） -->
    <t-dialog
      v-model:visible="addNodeVisible"
      :header="t('knowledgeEditor.graphExplorer.addNodeTitle')"
      width="460px"
      :confirm-btn="{ content: t('knowledgeEditor.graphExplorer.addNodeCreate'), theme: 'primary', disabled: addNodeMissing, onClick: () => confirmAddNode() }"
      :cancel-btn="t('common.cancel')"
    >
      <div class="graph-explorer__addnode">
        <label class="graph-explorer__addnode-row">
          <span class="graph-explorer__addnode-label">{{ t('knowledgeEditor.graphExplorer.addNodeType') }}</span>
          <t-select
            :value="addNodeType"
            :options="nodeTypeDefs.map(d => ({ label: d.type + ' · ' + d.label, value: d.type }))"
            size="small"
            @change="(v: unknown) => { addNodeType = String(v); addNodeValues = {}; }"
          />
        </label>
        <label
          v-for="f in addNodeRequiredFields"
          :key="f.key"
          class="graph-explorer__addnode-row"
        >
          <span class="graph-explorer__addnode-label">
            {{ f.label }}<em class="graph-explorer__field-required">*</em>
          </span>
          <t-input
            v-if="f.type === 'string' || f.type === 'multiline'"
            :value="addNodeValues[f.key] ?? ''"
            size="small"
            :placeholder="f.label"
            @change="(v: string) => addNodeValues[f.key] = v"
          />
          <t-select
            v-else-if="f.type === 'enum'"
            :value="addNodeValues[f.key] ?? f.options?.[0]"
            :options="(f.options || []).map(o => ({ label: o, value: o }))"
            size="small"
            @change="(v: unknown) => addNodeValues[f.key] = String(v)"
          />
        </label>
        <p class="graph-explorer__addnode-hint">{{ t('knowledgeEditor.graphExplorer.addNodeHint') }}</p>
      </div>
    </t-dialog>

    <!-- 画布右键菜单（对齐 graph-builder：存为节点/子图模板、复制/粘贴、模板库） -->
    <div
      v-if="ctxMenu?.visible"
      class="graph-explorer__ctx-menu"
      :style="{ left: ctxMenu.x + 'px', top: ctxMenu.y + 'px' }"
      @click.stop
    >
      <template v-if="ctxMenu.kind === 'node' && ctxMenu.nodeId">
        <button type="button" class="graph-explorer__ctx-item" @click="saveNodeAsTemplate(ctxMenu.nodeId!); closeCtxMenu()">
          📌 {{ t('knowledgeEditor.graphExplorer.ctxSaveNodeTpl') }}
        </button>
      </template>
      <template v-if="multiSelectedIds.length > 1">
        <button type="button" class="graph-explorer__ctx-item" @click="saveSubgraphAsTemplate(); closeCtxMenu()">
          🧩 {{ t('knowledgeEditor.graphExplorer.ctxSaveSubgraphTpl') }}
        </button>
      </template>
      <button type="button" class="graph-explorer__ctx-item" :disabled="!canEditCanvas" @click="handleCopy(); closeCtxMenu()">
        ⧉ {{ t('knowledgeEditor.graphExplorer.ctxCopy') }}
      </button>
      <button type="button" class="graph-explorer__ctx-item" :disabled="!canEditCanvas || !clipboard" @click="handlePaste(); closeCtxMenu()">
        📋 {{ t('knowledgeEditor.graphExplorer.ctxPaste') }}
      </button>
      <button type="button" class="graph-explorer__ctx-item" @click="templateLibraryVisible = true; closeCtxMenu()">
        📚 {{ t('knowledgeEditor.graphExplorer.ctxTemplateLibrary') }}
      </button>
    </div>

    <!-- 模板库抽屉（对齐 graph-builder TemplateLibraryDrawer：节点模板/子图模板/边规则） -->
    <t-drawer
      v-model:visible="templateLibraryVisible"
      :header="t('knowledgeEditor.graphExplorer.templateLibraryTitle')"
      size="480px"
      placement="right"
      :footer="false"
    >
      <t-tabs defaultValue="node">
        <t-tab-panel value="node" :label="t('knowledgeEditor.graphExplorer.tplTabNode', { n: nodeTemplates.length })">
          <div class="graph-explorer__tpl-list">
            <p v-if="!nodeTemplates.length" class="graph-explorer__tpl-empty">
              {{ t('knowledgeEditor.graphExplorer.tplEmptyNode') }}
            </p>
            <div v-for="tpl in nodeTemplates" :key="tpl.id" class="graph-explorer__tpl-card">
              <div class="graph-explorer__tpl-info">
                <span class="graph-explorer__tpl-name">{{ tpl.name }}</span>
                <span class="graph-explorer__tpl-meta">
                  <t-tag size="small" variant="outline">{{ tpl.nodeType }}</t-tag>
                  {{ Object.keys(tpl.properties).filter(k => tpl.properties[k]).length }} {{ t('knowledgeEditor.graphExplorer.tplProps') }}
                </span>
              </div>
              <t-button size="small" theme="primary" variant="outline" :disabled="!canEditCanvas" @click="insertFromNodeTemplate(tpl)">
                {{ t('knowledgeEditor.graphExplorer.tplInsert') }}
              </t-button>
              <t-popconfirm :content="t('knowledgeEditor.graphExplorer.tplDeleteConfirm')" @confirm="deleteNodeTemplate(tpl.id)">
                <t-button size="small" theme="danger" variant="text">
                  <template #icon><t-icon name="delete" /></template>
                </t-button>
              </t-popconfirm>
            </div>
          </div>
        </t-tab-panel>
        <t-tab-panel value="subgraph" :label="t('knowledgeEditor.graphExplorer.tplTabSubgraph', { n: subgraphTemplates.length })">
          <div class="graph-explorer__tpl-list">
            <p v-if="!subgraphTemplates.length" class="graph-explorer__tpl-empty">
              {{ t('knowledgeEditor.graphExplorer.tplEmptySubgraph') }}
            </p>
            <div v-for="tpl in subgraphTemplates" :key="tpl.id" class="graph-explorer__tpl-card">
              <div class="graph-explorer__tpl-info">
                <span class="graph-explorer__tpl-name">{{ tpl.name }}</span>
                <span class="graph-explorer__tpl-meta">{{ tpl.nodes.length }} {{ t('knowledgeEditor.graphExplorer.tplNodes') }} · {{ tpl.edges.length }} {{ t('knowledgeEditor.graphExplorer.tplEdges') }}</span>
              </div>
              <t-button size="small" theme="primary" variant="outline" :disabled="!canEditCanvas" @click="insertFromSubgraphTemplate(tpl)">
                {{ t('knowledgeEditor.graphExplorer.tplInsert') }}
              </t-button>
              <t-popconfirm :content="t('knowledgeEditor.graphExplorer.tplDeleteConfirm')" @confirm="deleteSubgraphTemplate(tpl.id)">
                <t-button size="small" theme="danger" variant="text">
                  <template #icon><t-icon name="delete" /></template>
                </t-button>
              </t-popconfirm>
            </div>
          </div>
        </t-tab-panel>
        <t-tab-panel value="edgeRules" :label="t('knowledgeEditor.graphExplorer.tplTabEdgeRules', { n: edgeTypeDefs.length })">
          <div class="graph-explorer__tpl-list">
            <div v-for="et in edgeTypeDefs" :key="et.type" class="graph-explorer__tpl-card graph-explorer__tpl-card--rule">
              <div class="graph-explorer__tpl-info">
                <span class="graph-explorer__tpl-name">{{ et.label }} <t-tag size="small" variant="outline">{{ et.type }}</t-tag></span>
                <span class="graph-explorer__tpl-meta">
                  {{ t('knowledgeEditor.graphExplorer.tplSource') }}: {{ edgeRuleTypes(et.type).source.join(' / ') || '—' }}
                  → {{ t('knowledgeEditor.graphExplorer.tplTarget') }}: {{ edgeRuleTypes(et.type).target.join(' / ') || '—' }}
                </span>
              </div>
            </div>
          </div>
        </t-tab-panel>
      </t-tabs>
    </t-drawer>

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
      class="graph-explorer__build-drawer"
    >
      <template v-if="buildStage === 0">
        <div class="graph-explorer__build-content">
        <div class="graph-explorer__section">
          <div class="graph-explorer__section-head">
            <p class="graph-explorer__section-title">{{ t('knowledgeEditor.graphExplorer.docsHint') }}</p>
            <t-button
              variant="text" size="small" theme="primary" :loading="uploading" @click="pickUploadFiles"
              class="graph-explorer__upload-btn"
            >
              <t-icon name="upload" />
              {{ t('knowledgeEditor.graphExplorer.docsEmptyGo') }}
            </t-button>
          </div>
          <input
            ref="buildFileInputRef"
            type="file"
            multiple
            class="graph-explorer__file-input"
            accept=".txt,.md,.pdf,.doc,.docx,.xls,.xlsx,.csv,.ppt,.pptx,.json,.html,.htm"
            @change="onBuildFilesPicked"
          />
          <t-checkbox-group v-model="selectedDocIds" class="graph-explorer__docs">
            <t-loading :loading="docsLoading" size="small" class="graph-explorer__docs-loading">
              <t-checkbox v-for="doc in kbDocuments" :key="doc.id" :value="doc.id" :label="doc.name" />
            </t-loading>
          </t-checkbox-group>
          <div v-if="!docsLoading && kbDocuments.length === 0" class="graph-explorer__empty-block">
            <t-icon name="folder-open" class="graph-explorer__empty-icon" />
            <p class="graph-explorer__empty">{{ t('knowledgeEditor.graphExplorer.docsEmpty') }}</p>
          </div>
          <div v-if="kbDocuments.length > 0" class="graph-explorer__triage-bar">
            <t-button
              variant="outline" size="small" theme="default"
              :loading="triageRunning"
              :disabled="selectedDocIds.length === 0 || docsParsing"
              class="graph-explorer__triage-btn"
              @click="runTriage"
            >
              <t-icon name="search" />
              {{ t('knowledgeEditor.graphExplorer.triageRun') }}
            </t-button>
            <span class="graph-explorer__triage-tip">
              {{ t('knowledgeEditor.graphExplorer.triageRunTip') }}
            </span>
          </div>
        </div>
        <div class="graph-explorer__section">
          <p class="graph-explorer__section-title">{{ t('knowledgeEditor.graphExplorer.templateHint') }}</p>
          <!-- 模板每次都由用户选择；已建图时后端会按选择更新资产模板快照 -->
          <t-radio-group v-model="selectedTemplateId" class="graph-explorer__templates">
            <t-radio
              v-for="tpl in templates"
              :key="tpl.key"
              :value="tpl.key"
              class="graph-explorer__template"
            >
              <span class="graph-explorer__template-name">{{ shortTemplateName(tpl) }}</span>
            </t-radio>
          </t-radio-group>
        </div>
        <div v-if="triageEntries.length > 0" class="graph-explorer__section graph-explorer__triage-results">
          <p class="graph-explorer__section-title">
            {{ t('knowledgeEditor.graphExplorer.triageResultTitle') }}
          </p>
          <p class="graph-explorer__triage-basis">
            <t-icon name="info-circle" size="13px" />
            {{ t('knowledgeEditor.graphExplorer.triageBasisNote') }}
          </p>
          <div
            v-for="entry in triageEntries" :key="entry.docId"
            class="graph-explorer__triage-card"
            :class="{
              'is-reject': entry.result?.recommendation?.mode === 'reject',
              'is-extract': entry.result?.recommendation?.mode === 'extract',
            }"
          >
            <div class="graph-explorer__triage-head">
              <span class="graph-explorer__triage-name" :title="entry.docName">{{ entry.docName }}</span>
              <t-tag
                v-if="entry.running" size="small" variant="light" theme="primary"
              >{{ t('knowledgeEditor.graphExplorer.triageRunning') }}</t-tag>
              <t-tag
                v-else-if="entry.error" size="small" variant="light" theme="warning"
              >{{ t('knowledgeEditor.graphExplorer.triageError') }}</t-tag>
              <t-tag
                v-else-if="entry.result?.recommendation" size="small" variant="light"
                :theme="entry.result.recommendation.mode === 'reject' ? 'danger' : 'success'"
              >
                {{ entry.result.recommendation.mode === 'reject'
                  ? t('knowledgeEditor.graphExplorer.triageReject')
                  : t('knowledgeEditor.graphExplorer.triageExtract') }}
              </t-tag>
            </div>
            <p v-if="entry.error" class="graph-explorer__triage-msg">{{ entry.error }}</p>
            <template v-else-if="entry.result">
              <div class="graph-explorer__triage-metrics">
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageChars') }}</em>
                  {{ entry.result.profile?.chars ?? '—' }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageLines') }}</em>
                  {{ entry.result.profile?.lines ?? '—' }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageGarbled') }}</em>
                  {{ triageRatio(entry.result.profile?.garbledRatio) }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageTable') }}</em>
                  {{ triageRatio(entry.result.profile?.tableLikeRatio) }}
                </span>
              </div>
              <!-- 抽取成本预估（plan 恒非空）：分块数 / 模型调用次数 / 预计耗时。
                   这是分诊的核心价值——抽取前就让成本可见，用户才谈得上拦截决策。 -->
              <div v-if="entry.result.plan" class="graph-explorer__triage-plan">
                <span class="graph-explorer__triage-plan-title">
                  <t-icon name="time" size="13px" />
                  {{ t('knowledgeEditor.graphExplorer.triageCostTitle') }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageBlocks') }}</em>
                  {{ entry.result.plan.blocks ?? '—' }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageLlmCalls') }}</em>
                  {{ entry.result.plan.llmCalls ?? '—' }}
                </span>
                <span class="graph-explorer__triage-metric">
                  <em>{{ t('knowledgeEditor.graphExplorer.triageEstSeconds') }}</em>
                  {{ triageDuration(entry.result.plan.estSeconds) }}
                </span>
              </div>
              <!-- 表格结构（structure）：仅 Excel 多工作表通道非空；我方走解析后
                   分片拼接的纯文本通道，structure 恒为 null，故用 v-if 条件渲染，
                   不产生死块。接入 sheets 通道后此块自动生效。 -->
              <div v-if="entry.result.structure?.length" class="graph-explorer__triage-structure">
                <span class="graph-explorer__triage-plan-title">
                  {{ t('knowledgeEditor.graphExplorer.triageStructureTitle') }}
                </span>
                <div
                  v-for="(sheet, si) in entry.result.structure" :key="'sh-' + si"
                  class="graph-explorer__triage-sheet"
                >
                  <span class="graph-explorer__triage-sheet-name">{{ sheet.name || '—' }}</span>
                  <span class="graph-explorer__triage-sheet-meta">
                    {{ t('knowledgeEditor.graphExplorer.triageSheetRows') }}: {{ sheet.rows ?? 0 }}
                  </span>
                  <span v-if="sheet.headers?.length" class="graph-explorer__triage-sheet-meta">
                    {{ sheet.headers.join(' / ') }}
                  </span>
                </div>
              </div>
              <ul v-if="entry.result.recommendation?.reasons?.length" class="graph-explorer__triage-reasons">
                <li v-for="(rsn, ri) in entry.result.recommendation.reasons" :key="ri">{{ rsn }}</li>
              </ul>
            </template>
          </div>
        </div>
          <t-alert
            v-if="buildError"
            theme="error"
            class="graph-explorer__build-error"
            :message="buildError"
          />
        </div>
        <p class="graph-explorer__rebuild-hint">
          <t-icon name="info-circle" size="13px" />
          {{ t('knowledgeEditor.graphExplorer.rebuildHint') }}
        </p>
        <div class="graph-explorer__build-footer">
          <t-button
            theme="primary"
            size="medium"
            class="graph-explorer__start"
            :disabled="selectedDocIds.length === 0 || docsParsing || !selectedTemplateId || (!gbConnected && !demoEnabled)"
            @click="startBuild"
          >
            {{ docsParsing ? t('knowledgeEditor.graphExplorer.docsParsing') : t('knowledgeEditor.graphExplorer.startBuild') }}
          </t-button>
        </div>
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
          <p v-if="(buildReport?.groups || []).length > 0" class="graph-explorer__section-title">{{ t('knowledgeEditor.graphExplorer.resultGroups') }}</p>
          <div v-if="(buildReport?.groups || []).length > 0" class="graph-explorer__result-groups">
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
          <template v-if="realBuildOk">
            <t-button
              theme="primary"
              size="medium"
              block
              :loading="publishingFromDrawer"
              :disabled="publishedFromDrawer"
              class="graph-explorer__publish-btn"
              @click="publishFromDrawer"
            >
              {{ publishedFromDrawer ? t('knowledgeEditor.graphExplorer.publishedBtn') : t('knowledgeEditor.graphExplorer.publishToGraph') }}
            </t-button>
            <p v-if="publishDrawerMsg" class="graph-explorer__publish-state">{{ publishDrawerMsg }}</p>
          </template>
          <t-button variant="outline" size="medium" block @click="refreshAfterBuild">
            {{ t('knowledgeEditor.graphExplorer.refreshGraph') }}
          </t-button>
        </div>
      </template>
    </t-drawer>


    <!-- 意图试问：用 graph-builder 消费引擎（规则模式）识别用户问题对应的图谱意图 -->
    <t-drawer
      v-model:visible="trialDrawerVisible"
      :header="t('knowledgeEditor.graphExplorer.trialTitle')"
      size="480px"
      :footer="false"
    >
      <div class="graph-explorer__trial">
        <p class="graph-explorer__trial-hint">{{ t('knowledgeEditor.graphExplorer.trialHint') }}</p>
        <div class="graph-explorer__trial-strategy">
          <label class="graph-explorer__trial-strategy-label">{{ t('knowledgeEditor.graphExplorer.trialStrategy') }}</label>
          <t-radio-group v-model="trialStrategy" variant="default-filled" size="small">
            <t-radio-button value="rules">{{ t('knowledgeEditor.graphExplorer.trialStrategyRules') }}</t-radio-button>
            <t-radio-button value="semantic">{{ t('knowledgeEditor.graphExplorer.trialStrategySemantic') }}</t-radio-button>
            <t-radio-button value="hybrid">{{ t('knowledgeEditor.graphExplorer.trialStrategyHybrid') }}</t-radio-button>
          </t-radio-group>
        </div>
        <t-input v-model="trialQuery" :placeholder="t('knowledgeEditor.graphExplorer.trialPlaceholder')" @enter="runTrial" />
        <div class="graph-explorer__trial-run">
          <t-button theme="primary" size="small" block :loading="trialLoading" :disabled="!trialQuery.trim()" @click="runTrial">
            {{ t('knowledgeEditor.graphExplorer.trialRun') }}
          </t-button>
        </div>
        <div v-if="trialError" class="graph-explorer__trial-error">{{ trialError }}</div>
        <template v-if="trialResult">
          <div class="graph-explorer__trial-summary">
            <t-tag size="small" :theme="trialResult.status === 'matched' ? 'success' : trialResult.status === 'clarify' ? 'warning' : 'default'" variant="light">
              {{ trialStatusLabel(trialResult.status) }}
            </t-tag>
            <span>{{ t('knowledgeEditor.graphExplorer.trialIntentCount', { n: trialResult.intentCount }) }}</span>
          </div>
          <div v-for="(seg, si) in trialResult.segments" :key="si" class="graph-explorer__trial-seg">
            <p class="graph-explorer__trial-seg-q">{{ seg.text }}</p>
            <div v-for="cand in seg.candidates" :key="cand.id" class="graph-explorer__trial-cand">
              <span class="graph-explorer__trial-cand-name">{{ cand.name }}</span>
              <span class="graph-explorer__trial-cand-score">{{ cand.score }}</span>
            </div>
            <p v-if="!seg.candidates.length" class="graph-explorer__trial-none">{{ t('knowledgeEditor.graphExplorer.trialNoMatch') }}</p>
          </div>
        </template>
      </div>
    </t-drawer>

    <!-- 内容浏览（任务181 content）：已发布版本的分页检索 + 单节点取证（node-detail）。
         与画布分开呈现：画布是草稿，这里是已发布版本，两者可能不一致。 -->
    <t-drawer
      v-model:visible="contentDrawerVisible"
      :header="t('knowledgeEditor.graphExplorer.contentTitle')"
      size="560px"
      :footer="false"
    >
      <div class="graph-explorer__content">
        <!-- 版本标识：让用户知道看的是哪一版，不是当前草稿 -->
        <p v-if="contentPage" class="graph-explorer__content-version">
          {{ t('knowledgeEditor.graphExplorer.contentVersion', { version: contentPage.version || '—' }) }}
          <span class="graph-explorer__content-counts">
            {{ t('knowledgeEditor.graphExplorer.contentCounts', {
              matched: contentPage.matched,
              total: contentPage.total,
            }) }}
          </span>
        </p>

        <div class="graph-explorer__content-filters">
          <t-input
            v-model="contentQuery"
            size="small"
            clearable
            :placeholder="t('knowledgeEditor.graphExplorer.contentSearchPlaceholder')"
            @enter="searchContent"
            @clear="searchContent"
          />
          <t-select
            v-model="contentType"
            size="small"
            :options="contentTypeOptions"
            @change="searchContent"
          />
          <t-button size="small" theme="primary" :loading="contentLoading" @click="searchContent">
            <template #icon><t-icon name="search" /></template>
            {{ t('knowledgeEditor.graphExplorer.contentSearch') }}
          </t-button>
        </div>

        <div v-if="contentError" class="graph-explorer__content-error">{{ contentError }}</div>

        <div v-if="contentLoading && !contentPage" class="graph-explorer__content-loading">
          <t-loading size="small" />
        </div>

        <template v-else-if="contentPage">
          <div v-if="contentPage.nodes.length" class="graph-explorer__content-list">
            <button
              v-for="n in contentPage.nodes"
              :key="n.id"
              type="button"
              class="graph-explorer__content-row"
              :class="{ 'is-active': detailNodeId === n.id }"
              @click="openEntityDetail(n.id)"
            >
              <span class="graph-explorer__content-dot" :style="{ background: nodeColor(n.type) }" />
              <span class="graph-explorer__content-name">{{ contentNodeName(n) }}</span>
              <span class="graph-explorer__content-type">{{ nodeTypeDisplay(n.type) }}</span>
              <span v-if="contentNodeDesc(n)" class="graph-explorer__content-desc">{{ contentNodeDesc(n) }}</span>
            </button>
          </div>
          <p v-else class="graph-explorer__content-empty">
            {{ t('knowledgeEditor.graphExplorer.contentNoResult') }}
          </p>

          <!-- 分页：matched 是过滤后的条数，total 是该版本节点总数 -->
          <div class="graph-explorer__content-pager">
            <t-button size="small" variant="text" :disabled="!canPrev || contentLoading" @click="prevContentPage">
              <template #icon><t-icon name="chevron-left" /></template>
              {{ t('knowledgeEditor.graphExplorer.contentPrev') }}
            </t-button>
            <span class="graph-explorer__content-pageno">
              {{ t('knowledgeEditor.graphExplorer.contentPageNo', {
                page: contentPageNo,
                pages: contentPageCount,
              }) }}
            </span>
            <t-button size="small" variant="text" :disabled="!canNext || contentLoading" @click="nextContentPage">
              {{ t('knowledgeEditor.graphExplorer.contentNext') }}
            </t-button>
          </div>
        </template>

        <!-- 单节点取证（node-detail）：上游已发布版本的权威字段 + 关联边 -->
        <template v-if="detailNodeId">
          <div class="graph-explorer__detail-forensics">
            <p class="graph-explorer__detail-props-title">
              {{ t('knowledgeEditor.graphExplorer.detailForensicsTitle') }}
            </p>
            <div v-if="detailLoading" class="graph-explorer__content-loading"><t-loading size="small" /></div>
            <div v-else-if="detailError" class="graph-explorer__content-error">{{ detailError }}</div>
            <template v-else-if="detail">
              <div class="graph-explorer__detail-id">
                ID：{{ detail.node.id }}
                <span>{{ ' · ' + nodeTypeDisplay(detail.node.type) }}</span>
                <span v-if="detail.version">{{ ' · ' + detail.version }}</span>
              </div>
              <dl v-if="detailPropRows.length" class="graph-explorer__props-table">
                <template v-for="row in detailPropRows" :key="row.key">
                  <dt>{{ row.key }}</dt>
                  <dd>{{ row.value }}</dd>
                </template>
              </dl>
              <p class="graph-explorer__detail-meta">
                {{ t('knowledgeEditor.graphExplorer.detailDegree', {
                  degree: detail.degree,
                  shown: detail.edges.length,
                }) }}
              </p>
              <div v-if="detail.edges.length" class="graph-explorer__neighbors">
                <button
                  v-for="(e, i) in detail.edges"
                  :key="e.id || 'de-' + i"
                  type="button"
                  class="graph-explorer__neighbor-row"
                  @click="openEntityDetail(detailEdgeLabel(e, detail.node.id).other)"
                >
                  <span class="graph-explorer__neighbor-arrow">
                    {{ detailEdgeLabel(e, detail.node.id).arrow }}
                  </span>
                  <span class="graph-explorer__neighbor-name">
                    {{ detailEdgeLabel(e, detail.node.id).other }}
                  </span>
                  <span class="graph-explorer__neighbor-type">
                    {{ edgeTypeDisplay(detailEdgeLabel(e, detail.node.id).type) }}
                  </span>
                </button>
              </div>
              <!-- 定位到画布：只有草稿里也有这个节点才有意义 -->
              <div class="graph-explorer__content-locate">
                <t-button size="small" variant="outline" @click="locateInCanvas(detail.node.id)">
                  <template #icon><t-icon name="location" /></template>
                  {{ t('knowledgeEditor.graphExplorer.contentLocate') }}
                </t-button>
              </div>
            </template>
          </div>
        </template>
      </div>
    </t-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { MessagePlugin, DialogPlugin } from 'tdesign-vue-next';
import { useI18n } from 'vue-i18n';
import {
  getKnowledgeDetailsCon,
  listKnowledgeFiles,
  getKbEntityGraph,
  getKbGraphAnalytics,
  getKbGraphPath,
  reparseKnowledge,
  type EntityGraphBuildFailure,
  type EntityGraphBuildStatus,
  type EntityGraphNode,
  type EntityGraphResult,
} from '@/api/knowledge-base';
import { useUploadTasksStore } from '@/stores/uploadTasks';
import { ROOT_FOLDER_PATH, buildUploadFileName } from '@/views/knowledge/folderTree';
import {
  post as httpPost,
  get as httpGet,
  getAuthHeaders,
  refreshAccessTokenShared,
} from '@/utils/request';
import { isGraphDemoEnabled } from '@/utils/graphDemoMode';
import {
  fetchEntityDetail,
  fetchGraphContent,
  fetchGraphDocument,
  fetchGraphTemplates,
  fetchAssetTemplate,
  realBuildGraph,
  startBuildAsync,
  pollBuildTask,
  pollDeployStatus,
  publishGraphVersion,
  saveGraphDraft,
  trialGraphIntent,
  triageDocument,
  type ContentNode,
  type EntityDetail,
  type IntentTrialResult,
  type IntentTrialStrategy,
  type GraphContentPage,
  type GraphDocument,
  type GraphMeta,
  type GraphTemplate,
  type GraphVersion,
  type GraphBuildReport,
  type GraphBuildResult,
  type TriageResult,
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
import { useTheme } from '@/composables/useTheme';
import {
  computeCentrality,
  detectCommunities,
  findConnectedComponents,
  detectCycles,
  kCoreDecomposition,
  computeDegreeDistribution,
  findShortestPath,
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
import AiReviewCard from './AiReviewCard.vue';
import SceneView from './SceneView.vue';

const props = withDefaults(defineProps<{ knowledgeBaseId: string; native?: boolean; canEdit?: boolean }>(), {
  canEdit: true,
});
const isNative = computed(() => !!props.native);
const router = useRouter();
const route = useRoute();
const { t, te } = useI18n();

const canvasUrl = `${import.meta.env.BASE_URL}tools/graph-intent-visual.html?embed=1&theme=${document.documentElement.getAttribute('theme-mode') === 'dark' ? 'dark' : 'light'}`;
const canvasFrame = ref<HTMLIFrameElement | null>(null);
const { frameReady, post, onCanvasMessage } = useGraphCanvas(canvasFrame);
const { currentTheme } = useTheme();
/** 右侧信息栏是否展开：窄屏默认收起为覆盖式面板，避免挤压画布 */
const sidebarOpen = ref(window.innerWidth > 1024);
const syncFrameTheme = () => {
  if (!frameReady.value) return;
  post({
    type: 'graphTheme',
    theme: document.documentElement.getAttribute('theme-mode') === 'dark' ? 'dark' : 'light',
  });
};
watch(currentTheme, syncFrameTheme);
const themeMedia = window.matchMedia('(prefers-color-scheme: dark)');
const onSystemThemeChange = () => syncFrameTheme();

// 演示数据默认关闭：只有 VITE_GRAPH_DEMO_MODE=true 的演示构建才允许 mock
// 回退。生产构建里任何上游失败都必须显示为错误，而不是一张假图。
const demoEnabled = isGraphDemoEnabled(import.meta.env.VITE_GRAPH_DEMO_MODE);
const demoMode = ref(false);
// ── 意图试问（图谱消费引擎）──
const trialDrawerVisible = ref(false);
const trialQuery = ref('');
const trialLoading = ref(false);
const trialResult = ref<IntentTrialResult | null>(null);
/** 试问召回档位：关键词 / 语义向量 / 融合。仅影响本次试问预览，线上问答按 KB 配置走。 */
const trialStrategy = ref<IntentTrialStrategy>('hybrid');
const trialError = ref('');

const openTrialDrawer = () => {
  trialQuery.value = '';
  trialResult.value = null;
  trialError.value = '';
  trialDrawerVisible.value = true;
};
const trialStatusLabel = (status: string) =>
  status === 'matched' ? t('knowledgeEditor.graphExplorer.trialMatched')
  : status === 'clarify' ? t('knowledgeEditor.graphExplorer.trialClarify')
  : t('knowledgeEditor.graphExplorer.trialNoMatch');
const runTrial = async () => {
  const q = trialQuery.value.trim();
  if (!q || !graphDoc.value || trialLoading.value) return;
  trialLoading.value = true;
  trialError.value = '';
  trialResult.value = null;
  try {
    trialResult.value = await trialGraphIntent(
      { nodes: graphDoc.value.nodes, edges: graphDoc.value.edges },
      q,
      trialStrategy.value,
    );
  } catch (e: any) {
    trialError.value = e?.message || t('knowledgeEditor.graphExplorer.trialFailed');
  } finally {
    trialLoading.value = false;
  }
};

// ── 内容浏览 / 实体取证（任务181：content + node-detail 前端化）──
// 这两个端点读的是**已发布版本**，画布读的是**草稿**，两者可以不一致。
// 所以这里不复用画布数据、也不假装是同一份：抽屉标题标明版本，定位按钮在
// 节点不在草稿里时给明确提示，而不是静默无反应。
const CONTENT_PAGE_SIZE = 20;
const contentDrawerVisible = ref(false);
const contentLoading = ref(false);
const contentPage = ref<GraphContentPage | null>(null);
const contentQuery = ref('');
const contentType = ref('');
const contentOffset = ref(0);
const contentError = ref('');

const detailLoading = ref(false);
const detail = ref<EntityDetail | null>(null);
const detailError = ref('');
const detailNodeId = ref('');

const openContentDrawer = async () => {
  contentQuery.value = '';
  contentType.value = '';
  contentOffset.value = 0;
  contentError.value = '';
  detail.value = null;
  detailError.value = '';
  contentDrawerVisible.value = true;
  await loadContent();
};

let contentReloadQueued = false;
const loadContent = async () => {
  // 翻页/搜索在请求进行中触发时不丢弃：记下待重拉标记，等当前请求结束后
  // 用最新的 offset/query 补拉一次，避免「点了下一页但界面没动」。
  if (contentLoading.value) {
    contentReloadQueued = true;
    return;
  }
  contentLoading.value = true;
  contentError.value = '';
  try {
    contentPage.value = await fetchGraphContent(props.knowledgeBaseId, {
      q: contentQuery.value.trim() || undefined,
      type: contentType.value || undefined,
      limit: CONTENT_PAGE_SIZE,
      offset: contentOffset.value,
    });
  } catch (e: any) {
    contentPage.value = null;
    contentError.value = e?.message
      || t('knowledgeEditor.graphExplorer.contentFailed');
  } finally {
    contentLoading.value = false;
    if (contentReloadQueued) {
      contentReloadQueued = false;
      void loadContent();
    }
  }
};

const searchContent = () => {
  contentOffset.value = 0;
  void loadContent();
};

/** 类型筛选下拉：用上游给的 typeCounts 直接生成「类型（N）」标签 */
const contentTypeOptions = computed(() => [
  { label: t('knowledgeEditor.graphExplorer.contentTypeAll'), value: '' },
  ...Object.entries(contentPage.value?.typeCounts ?? {})
    .sort((a, b) => b[1] - a[1])
    .map(([type, count]) => ({
      label: t('knowledgeEditor.graphExplorer.contentTypeOption', { type, count }),
      value: type,
    })),
]);

const contentPageNo = computed(() =>
  Math.floor(contentOffset.value / CONTENT_PAGE_SIZE) + 1);
const contentPageCount = computed(() =>
  Math.max(1, Math.ceil((contentPage.value?.matched ?? 0) / CONTENT_PAGE_SIZE)));
const canPrev = computed(() => contentOffset.value > 0);
const canNext = computed(() =>
  contentOffset.value + CONTENT_PAGE_SIZE < (contentPage.value?.matched ?? 0));

const prevContentPage = () => {
  contentOffset.value = Math.max(0, contentOffset.value - CONTENT_PAGE_SIZE);
  void loadContent();
};
const nextContentPage = () => {
  contentOffset.value += CONTENT_PAGE_SIZE;
  void loadContent();
};

/** 上游节点是 {id,type,properties}，展示名取 properties.title（与画布 name 不同源） */
const contentNodeName = (n: ContentNode): string => {
  const title = n.properties?.title;
  return typeof title === 'string' && title ? title : n.id;
};

const contentNodeDesc = (n: ContentNode): string => {
  const d = n.properties?.description;
  return typeof d === 'string' ? d : '';
};

let detailReqSeq = 0;
const openEntityDetail = async (nodeId: string) => {
  if (!nodeId) return;
  const seq = ++detailReqSeq;
  detailLoading.value = true;
  detailError.value = '';
  detail.value = null;
  detailNodeId.value = nodeId;
  try {
    const found = await fetchEntityDetail(props.knowledgeBaseId, nodeId);
    if (seq !== detailReqSeq) return;
    detail.value = found;
  } catch (e: any) {
    if (seq !== detailReqSeq) return;
    const status = e?.status;
    // 400 = 后端点名了限制（如 id 含 '/' 无法寻址），是可行动信息不是"查不到"，
    // 原样展示上游文案；404 才是节点不在该版本里
    detailError.value = e?.message
      || (status === 404
        ? t('knowledgeEditor.graphExplorer.detailNotFound')
        : t('knowledgeEditor.graphExplorer.detailFailed'));
  } finally {
    if (seq === detailReqSeq) detailLoading.value = false;
  }
};

/**
 * 从已发布版本定位到画布草稿。
 *
 * focusNode 对不在 graphDoc 里的节点是静默无反应的，所以这里先自己查一遍，
 * 查不到就明说「该节点只在已发布版本里，草稿中没有」，不让用户以为按钮坏了。
 */
/** 跨 tab 定位挂起目标：GraphExplorer 随 tab 切换重新挂载时，graphDoc（异步 loadGraph）
 *  和画布 iframe（graphReady 握手）都未就绪，此刻定位必然失败。挂起后由两个信号触发
 *  重试——loadGraph 成功落 graphDoc、frameReady 置 true——两条件齐了才真正执行。 */
const pendingLocate = ref<{ kind: 'node' | 'edge'; id: string } | null>(null);
watch(frameReady, ready => {
  if (ready) syncFrameTheme();
  if (ready && pendingLocate.value && graphDoc.value) {
    const p = pendingLocate.value;
    pendingLocate.value = null;
    if (p.kind === 'node') locateInCanvas(p.id);
    else locateEdgeInCanvas(p.id);
  }
});

const locateInCanvas = (nodeId: string) => {
  // 质检页跨 tab 定位时本组件刚随 tab 切换重新挂载：graphDoc 异步加载中、iframe
  // 未 ready，此刻查「在不在草稿」必然查空 → 误报「只在已发布版本」（12-17 00:45 实测，
  // 节点其实就在草稿里）。挂起目标待文档+画布就绪后重试；真正加载完还找不到才提示。
  if (!graphDoc.value || !frameReady.value) {
    pendingLocate.value = { kind: 'node', id: nodeId };
    return;
  }
  const inDraft = graphDoc.value.nodes.some((n) => n.id === nodeId);
  if (!inDraft) {
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.contentNotInDraft', { id: nodeId }));
    return;
  }
  contentDrawerVisible.value = false;
  focusNode(nodeId);
};

/** 质检明细「定位边」：草稿里没有该边就明确提示，不让用户以为按钮坏了。
 *  focusNode 只聚焦节点，边走 highlightElements(edges) + 画布侧 selectEdge。 */
const locateEdgeInCanvas = (edgeId: string) => {
  // 与 locateInCanvas 同一个竞态：跨 tab 定位时文档/画布可能还没就绪，挂起重试
  if (!graphDoc.value || !frameReady.value) {
    pendingLocate.value = { kind: 'edge', id: edgeId };
    return;
  }
  const edge = graphDoc.value.edges.find((e) => e.id === edgeId);
  if (!edge) {
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.edgeNotInDraft', { id: edgeId }));
    return;
  }
  contentDrawerVisible.value = false;
  post({ type: 'clearHighlights' });
  post({
    type: 'highlightElements',
    nodes: [
      { id: edge.source, color: HIGHLIGHT_COLOR, borderWidth: 3 },
      { id: edge.target, color: HIGHLIGHT_COLOR, borderWidth: 3 },
    ],
    edges: [{ id: edgeId, color: HIGHLIGHT_COLOR }],
  });
  // 画布侧聚焦边中点 + 选中（画布自身上报 edgeSelected 同步侧栏，这里也同步一份避免延迟）
  post({ type: 'focusEdge', edgeId });
  // graphDoc 的边类型不含 props，侧栏详情只展示 id/type/两端，不强行带 props
  selectedEdge.value = { id: edge.id, type: edge.type, source: edge.source, target: edge.target };
};

/** 侧栏「已发布版本取证」：对当前选中节点拉一次上游详情 */
const loadDetailForSelected = async () => {
  const id = selectedNode.value?.id;
  if (!id) return;
  contentDrawerVisible.value = true;
  await openEntityDetail(id);
};

/** 详情里的字段行：排除 title/description（已单独展示），其余按 key 列出 */
const detailPropRows = computed(() => {
  const props0 = detail.value?.node?.properties ?? {};
  return Object.entries(props0)
    .filter(([k]) => k !== 'title' && k !== 'description')
    .map(([k, v]) => ({ key: k, value: formatPropValue(v) }));
});

const detailEdgeLabel = (e: { source: string; target: string; type: string }, selfId: string) => {
  const outgoing = e.source === selfId;
  return {
    arrow: outgoing ? '→' : '←',
    other: outgoing ? e.target : e.source,
    type: e.type,
  };
};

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
/** 右侧栏视图：属性详情（选中节点/边自动切换）与概览（统计/过滤/分析/评分）。
 *  对齐 graph-builder PropertyPanel 的「属性常驻」定位：选中即看属性，取消选中回概览。 */
const inspectorTab = ref<'detail' | 'overview'>('overview');
const hasSelection = computed(() => !!(selectedNode.value || selectedEdge.value));
watch(hasSelection, sel => {
  if (sel) inspectorTab.value = 'detail';
  else if (inspectorTab.value === 'detail') inspectorTab.value = 'overview';
});

/* ---------- native 实体图模式（图库 type=graph & graph_build_mode=native） ----------
 * 与 graph-builder 模式共用同一套画布 / 左树 / 右侧属性面板 / 概览，差别只在数据源：
 * 原生实体图来自 GET /knowledge-bases/{id}/entity-graph（只读），构建状态与失败文档
 * 重解析直接在画布区呈现。 */
const NATIVE_PALETTE = ['#531dab', '#722ed1', '#2f54eb', '#1677ff', '#13a8a8', '#d48806', '#eb2f96', '#7cb305', '#08979c', '#fa541c'];
const nativeGraph = ref<EntityGraphResult | null>(null);
const nativeLoading = ref(false);
const nativeReparseIds = ref<Set<string>>(new Set());
const nativeBuildStatus = computed<EntityGraphBuildStatus>(
  () => (isNative.value ? (nativeGraph.value?.build_status ?? 'none') : 'none'),
);
const nativeFailedDocs = computed<EntityGraphBuildFailure[]>(
  () => nativeGraph.value?.build_failures ?? [],
);
const nativeMoreFailed = computed(() =>
  Math.max(0, (nativeGraph.value?.build_failed_docs ?? 0) - nativeFailedDocs.value.length),
);
const nativeShowPartial = computed(
  () => isNative.value && (nativeGraph.value?.nodes.length ?? 0) > 0 && (nativeGraph.value?.build_failed_docs ?? 0) > 0,
);
const nativePartialTip = computed(() => {
  const names = nativeFailedDocs.value.map(f => f.title || f.knowledge_id).slice(0, 3);
  return t('knowledgeEditor.entityGraph.partialFailedTip', { docs: names.join('、') });
});
const nativeCategoryOf = (n: EntityGraphNode) =>
  n.attributes?.length ? n.attributes[0] : t('knowledgeEditor.entityGraph.uncategorized');
const nativeNodeDegree = (n: { props?: Record<string, unknown> }) => Number(n.props?.degree ?? 0) || 0;
const nativeNodeChunks = (n: { props?: Record<string, unknown> }) => Number(n.props?.source_chunk_count ?? 0) || 0;
const nativeNodeAttributes = (n: { props?: Record<string, unknown> }): string[] => {
  const a = n.props?.attributes;
  return Array.isArray(a) ? a.map(String) : [];
};
const mapNativeToDocument = (res: EntityGraphResult): GraphDocument => {
  const nodes = (res.nodes || []).map(n => ({
    id: n.id || n.name,
    name: n.name,
    type: nativeCategoryOf(n),
    description: '',
    props: {
      attributes: n.attributes || [],
      degree: n.degree ?? 0,
      source_chunk_count: n.source_chunk_count ?? 0,
      knowledge_id: n.knowledge_id || '',
    },
  }));
  const nodeIds = new Set(nodes.map(n => n.id));
  const edges = (res.relations || [])
    .map((r, i) => ({
      id: `native-${i}`,
      source: r.source_id && nodeIds.has(r.source_id) ? r.source_id : r.source,
      target: r.target_id && nodeIds.has(r.target_id) ? r.target_id : r.target,
      type: r.type,
    }))
    .filter(e => nodeIds.has(e.source) && nodeIds.has(e.target));
  return { meta: {}, nodes, edges };
};

const nodeCount = computed(() => graphDoc.value?.nodes.length || 0);
// 404 未建图时 loadError 承载「尚未构建图谱」文案；该状态展示引导式空态而非错误态
const graphNotBuilt = computed(() => loadError.value === t('knowledgeEditor.graphExplorer.graphNotBuilt'));
const nodeName = (id: string) => graphDoc.value?.nodes.find(n => n.id === id)?.name || id;

/* ---------- 图分析（graph-builder 本地算法；native 模式优先走有界后端图查询） ---------- */
type AnalysisKind = 'centrality' | 'communities' | 'connected' | 'cycles' | 'kcore' | 'degree' | 'path';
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
const analysisPathSource = ref('');
const analysisPathTarget = ref('');
const analysisResult = ref<{ label: string; items: AnalysisItem[] } | null>(null);
const analysisLoading = ref(false);
const analysisError = ref('');
const analysisNodeLabel = (n: { name: string; props?: Record<string, unknown> }) => {
  const kid = String(n.props?.knowledge_id || '');
  return kid ? `${n.name || kid} · ${kid.slice(0, 8)}` : (n.name || '');
};

const nativeAnalysisErrorText = (error: unknown) => {
  const message = error instanceof Error ? error.message : String(error || '');
  return message || t('knowledgeEditor.graphExplorer.analysisFailed');
};

type AnalysisResult = { label: string; items: AnalysisItem[] };

/**
 * 服务端分析路径：native 实体图与 schema 模板图统一走有界后端快照。
 * 返回 null 表示该分析类型没有服务端实现（连通分量/环/K-Core），调用方走本地算法。
 */
const runServerAnalysis = async (
  doc: GraphDocument,
  truncatedSuffix: (truncated?: boolean) => string,
): Promise<AnalysisResult | null> => {
  const kbId = props.knowledgeBaseId;
  // 服务端对 schema 节点返回的是按 (id, name) 派生的公共 ID，与画布原始
  // graph-builder ID 不同；优先按 ID 命中，否则按唯一名称/文档身份回映射。
  const resolveCanvasNode = (id?: string, name?: string, knowledgeId?: string) => {
    if (id) {
      const byId = doc.nodes.find(n => n.id === id);
      if (byId) return byId;
    }
    if (!name) return undefined;
    const matches = doc.nodes.filter(n =>
      n.name === name
      && (!knowledgeId || String(n.props?.knowledge_id || '') === knowledgeId),
    );
    return matches.length === 1 ? matches[0] : undefined;
  };
  if (analysisType.value === 'centrality') {
    const r = await getKbGraphAnalytics(kbId, 15);
    if (r.node_count === 0 && doc.nodes.length > 0) return null;
    const items = r.top_pagerank.map(item => {
      const canvasNode = resolveCanvasNode(item.id, item.name, item.knowledge_id);
      return {
        id: item.id || `rank-${item.name}`,
        label: item.name,
        value: item.score.toFixed(3),
        focusId: canvasNode?.id,
        extra: `度=${item.degree} PageRank=${item.score.toFixed(3)}`,
      };
    });
    return {
      label: t('knowledgeEditor.graphExplorer.analysisResultCentralityNative') + truncatedSuffix(r.truncated),
      items,
    };
  }
  if (analysisType.value === 'communities') {
    const r = await getKbGraphAnalytics(kbId, 50);
    if (r.node_count === 0 && doc.nodes.length > 0) return null;
    const items = r.communities.map(c => {
      const first = (c.node_ids || [])
        .map(id => resolveCanvasNode(id))
        .find(Boolean)
        || c.nodes.map(name => resolveCanvasNode(undefined, name)).find(Boolean);
      return {
        id: `community-${c.id}`,
        label: t('knowledgeEditor.graphExplorer.analysisCommunity', { n: c.id }),
        value: c.size,
        extra: c.nodes.join('、').slice(0, 60),
        focusId: first?.id,
      };
    });
    return {
      label: t('knowledgeEditor.graphExplorer.analysisResultCommunities', { n: r.community_count }) + truncatedSuffix(r.truncated),
      items,
    };
  }
  if (analysisType.value === 'path') {
    const source = doc.nodes.find(n => n.id === analysisPathSource.value);
    const target = doc.nodes.find(n => n.id === analysisPathTarget.value);
    if (!source || !target) {
      return { label: t('knowledgeEditor.graphExplorer.analysisPathSelect'), items: [] };
    }
    const res = await getKbGraphPath(kbId, {
      source: source.name,
      target: target.name,
      source_knowledge_id: String(source.props?.knowledge_id || '') || undefined,
      target_knowledge_id: String(target.props?.knowledge_id || '') || undefined,
    });
    if (!res.found) {
      const key = res.reason === 'depth_exceeded'
        ? 'analysisPathDepthExceeded'
        : res.reason === 'disconnected'
          ? 'analysisPathDisconnected'
          : res.reason === 'snapshot_truncated'
            ? 'analysisPathTruncated'
            : 'analysisPathMissing';
      return { label: t(`knowledgeEditor.graphExplorer.${key}`), items: [] };
    }
    const items = res.nodes.map((n, i) => ({
      id: `path-${i}-${n.id}`,
      label: n.name,
      value: i,
      extra: i < res.relations.length ? `${n.name} → ${res.nodes[i + 1]?.name || ''}` : '',
      focusId: resolveCanvasNode(n.id, n.name, n.knowledge_id)?.id,
    }));
    return {
      label: t('knowledgeEditor.graphExplorer.analysisResultPath', { n: Math.max(0, res.nodes.length - 1) }) + truncatedSuffix(res.truncated),
      items,
    };
  }
  if (analysisType.value === 'degree') {
    const r = await getKbGraphAnalytics(kbId, 15);
    if (r.node_count === 0 && doc.nodes.length > 0) return null;
    const avg = r.average_degree ?? (r.node_count ? (r.relation_count * 2 / r.node_count) : 0);
    const items = r.top_degree.map(item => {
      const canvasNode = resolveCanvasNode(item.id, item.name, item.knowledge_id);
      return {
        id: item.id || `degree-${item.name}`,
        label: item.name,
        value: item.degree,
        focusId: canvasNode?.id,
        extra: `PageRank=${item.score.toFixed(3)}`,
      };
    });
    return {
      label: t('knowledgeEditor.graphExplorer.analysisResultDegree', { n: avg.toFixed(2) }) + truncatedSuffix(r.truncated),
      items,
    };
  }
  return null;
};

const runAnalysis = async () => {
  const doc = graphDoc.value;
  if (!doc || !doc.nodes.length) {
    analysisResult.value = null;
    return;
  }
  analysisError.value = '';
  analysisLoading.value = true;
  try {
  const label = (id: string) => doc.nodes.find(n => n.id === id)?.name || id;
  let result: AnalysisResult;
  const truncatedSuffix = (truncated?: boolean) =>
    truncated ? t('knowledgeEditor.graphExplorer.analysisTruncatedSuffix') : '';

  if (analysisType.value === 'path' && (!analysisPathSource.value || !analysisPathTarget.value)) {
    analysisResult.value = {
      label: t('knowledgeEditor.graphExplorer.analysisPathSelect'),
      items: [],
    };
    return;
  }

  // native 与 schema 图谱都优先使用服务端有界快照；接口不可用时降级到
  // 画布本地算法，保证离线/演示模式和旧版本后端仍可分析。
  if (!demoMode.value) {
    try {
      const serverResult = await runServerAnalysis(doc, truncatedSuffix);
      if (serverResult) {
        analysisResult.value = serverResult;
        return;
      }
    } catch (error) {
      console.warn('[GraphExplorer] server graph analysis failed, falling back to local:', error);
    }
  }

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
  } else if (analysisType.value === 'path') {
    const r = findShortestPath(doc.nodes, doc.edges, analysisPathSource.value, analysisPathTarget.value);
    if (!r.found) {
      analysisResult.value = {
        label: t('knowledgeEditor.graphExplorer.analysisPathMissing'),
        items: [],
      };
      return;
    }
    const items = r.nodeIds.map((id, i) => ({
      id: `path-${i}-${id}`,
      label: label(id),
      value: i,
      extra: r.edgeIds[i] ? `${label(id)} → ${label(r.nodeIds[i + 1])}` : '',
      focusId: id,
    }));
    result = {
      label: t('knowledgeEditor.graphExplorer.analysisResultPath', { n: r.hops }),
      items,
    };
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
  } catch (error) {
    analysisResult.value = null;
    analysisError.value = nativeAnalysisErrorText(error);
  } finally {
    analysisLoading.value = false;
  }
};

const onAnalysisItemClick = (item: AnalysisItem) => {
  if (!item.focusId) return;
  if (!graphDoc.value?.nodes.some(n => n.id === item.focusId)) {
    MessagePlugin.info(t('knowledgeEditor.graphExplorer.analysisNodeOutsideCanvas'));
    return;
  }
  focusNode(item.focusId);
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
/** 展示用总分（与质检 Tab displayScore 同口径）：有维度未评估时，未评估按 0 分
 *  计入全权重总分，取代上游「剩余维度归一化」的假满分。侧栏与质检 Tab 必须
 *  显示同一个分数，否则就是两套评分。 */
const sidebarHasSkipped = computed(() =>
  (sidebarScore.value?.dimensions || []).some(d => d.skipped || d.score == null));
const sidebarDisplayScore = computed<number | string>(() => {
  const dims = sidebarScore.value?.dimensions || [];
  if (!dims.length) return sidebarScore.value?.overall ?? '—';
  const totalWeight = dims.reduce((s, d) => s + (d.weight ?? 0), 0);
  if (sidebarHasSkipped.value && totalWeight > 0) {
    const weighted = dims.reduce((s, d) => s + (d.skipped || d.score == null ? 0 : (d.score ?? 0)) * (d.weight ?? 0), 0);
    return Math.round(weighted / totalWeight);
  }
  return sidebarScore.value?.overall ?? '—';
});
const sidebarDisplayGrade = computed(() => {
  if (!sidebarHasSkipped.value) return sidebarScore.value?.grade || '—';
  const v = sidebarDisplayScore.value;
  if (typeof v !== 'number') return '—';
  if (v >= 90) return 'A';
  if (v >= 75) return 'B';
  if (v >= 60) return 'C';
  return 'D';
});
const sidebarDisplayGradeColor = computed(() => {
  const g = sidebarDisplayGrade.value;
  if (g === 'A' || g === 'B') return '#2ba471';
  if (g === 'C') return '#e37318';
  return g && g !== '—' ? '#d54941' : '#8C96A5';
});
/** 跳转质检 Tab：侧栏只展示结果，评分动作与细分指标都在质检页完成。
 *  只推 URL 不够——activeKbTab 是页签切换的唯一真源（watch 单向同步到 query），
 *  所以必须 emit 让父组件改 activeKbTab，与 onQualityLocate 的对称方向。 */
const goQualityTab = () => {
  emit('view-quality');
};
const GRADE_LABELS: Record<string, string> = { A: '优秀', B: '良好', C: '合格', D: '偏弱', F: '不合格' };
const gradeLabel = computed(() => GRADE_LABELS[sidebarDisplayGrade.value] ?? sidebarDisplayGrade.value);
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
  if (isNative.value) return;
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
/** 决策键：用 item 的稳定标识（id 优先，否则 分组无关的 field+issue 指纹）。
 *  不用数组下标——分组审核重跑会替换数组元素、下标漂移，导致决策状态错配、"采纳没反应"。 */
const decisionKey = (it: AiReviewItem): string => {
  if (it.id) return 'id:' + it.id;
  const p = it.payload || {};
  return 'fp:' + (p.field || p.fieldLabel || '') + '|' + (p.issue || '').slice(0, 40) + '|' + (p.newValue || '').slice(0, 40);
};
const aiDecisions = ref<Record<string, AiDecision>>({});
/** 本轮是否已经跑过审核（用于"全部无问题"横幅） */
const aiRanOnce = ref(false);
/** 采纳后已更新的字段 key（浏览态详情行高亮"刚被 AI 更新"） */
const aiUpdatedFields = ref<Set<string>>(new Set());
/** ===== 边的 AI 审核（后端 node-review 原生支持 kind:edge，此前前端没接）===== */
const edgeReviewRunning = ref(false);
const edgeReviewItems = ref<AiReviewItem[]>([]);
const edgeReviewRan = ref(false);
/** 边审核入口：按当前边类型的全部模板字段发起（graph-builder kind:edge 同款请求） */
const runEdgeReview = async () => {
  const se = selectedEdge.value;
  if (!se || edgeReviewRunning.value) return;
  edgeReviewRunning.value = true;
  try {
    const fields = (edgeSchemaFields.value[se.type] ?? []).map(f => f.key);
    const res = await httpPost<{ success?: boolean; data?: { items?: AiReviewItem[] } }>(
      `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/node-review`,
      {
        element: {
          kind: 'edge',
          id: se.id,
          data: { type: se.type, ...(se.props ?? {}) },
        },
        groupKey: 'edge',
        fields,
      },
      { timeout: 190000 },
    );
    edgeReviewItems.value = (res?.data?.items ?? []).map((raw: AiReviewItem) => ({ id: raw.id, payload: raw.payload ?? {} }));
    edgeReviewRan.value = true;
    if (!edgeReviewItems.value.length) MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiGroupClean'));
    else MessagePlugin.info(t('knowledgeEditor.graphExplorer.aiGroupFound', { n: edgeReviewItems.value.length }));
  } catch (err) {
    MessagePlugin.error((err as { message?: string })?.message || t('knowledgeEditor.graphExplorer.aiReviewFailed'));
  } finally {
    edgeReviewRunning.value = false;
  }
};
/** 边建议采纳：写边 props + 本地 graphDoc + 静默保存（与节点采纳同一持久化口径） */
const applyEdgeReviewSuggestion = async (item: AiReviewItem) => {
  if (!canEditCanvas.value) return;
  const se = selectedEdge.value;
  const pl = item.payload || {};
  const field = pl.field || pl.fieldLabel || '';
  const val = pl.newValue || '';
  if (!se || !field || !val) {
    if (!val) markDecision(item, 'accepted'); // 已知悉类：仅标记
    return;
  }
  // 按边模板字段类型归一（tags/number），与 onEdgeFieldEdit 同口径
  const f = (edgeSchemaFields.value[se.type] ?? []).find(x => x.key === field);
  let stored: unknown = val;
  if (f?.type === 'tags') {
    stored = val.split(/[,\uff0c、;；]/).map(s => s.trim()).filter(Boolean);
  } else if (f?.type === 'number') {
    const n = Number(val);
    stored = Number.isFinite(n) ? n : val;
  }
  const merged = { ...(se.props || {}), [field]: stored };
  se.props = merged;
  const local = graphDoc.value?.edges.find(e => e.id === se.id);
  if (local) (local as { props?: Record<string, unknown> }).props = { ...(local as { props?: Record<string, unknown> }).props, ...merged };
  markDecision(item, 'accepted');
  let persisted = false;
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      persisted = true;
    }
  } catch (e) {
    console.error('[GraphExplorer] edge review accept silent save failed:', e);
  }
  MessagePlugin.success(t(persisted ? 'knowledgeEditor.graphExplorer.aiAppliedSaved' : 'knowledgeEditor.graphExplorer.aiApplied'));
};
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
      if (aiDecisions.value[decisionKey(it)] !== undefined) decidedByField.set(it.payload?.field || '', it);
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
/** 某分组某字段的内联建议：分组审核结果优先，全局审核结果补充（按 id 去重） */
/** 建议卡归属字段：场景内部路径（scenes[0].retrieval_profile.aliases）归属 scenes 行，
 *  否则卡片匹配不到任何字段行、既不内联展示也无"其他建议"兜底位。 */
const reviewFieldKeyOf = (it: AiReviewItem): string => {
  const raw = it.payload?.field || it.payload?.fieldLabel || '';
  return /^scenes\[/.test(raw) ? 'scenes' : raw;
};
const groupReviewItemsFor = (groupKey: string, fieldKey: string): AiReviewItem[] => {
  const grp = (aiGroupItems.value[groupKey] ?? []).filter(it => reviewFieldKeyOf(it) === fieldKey);
  const global = aiReviewItems.value.filter(it => reviewFieldKeyOf(it) === fieldKey && !grp.some(g => g.id === it.id));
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
/** 静默保存后的轻量必填提醒（不阻断——保持静默快速，但空必填要让用户知道）：
 *  只查当前选中节点的模板必填字段，缺项时 info 提示（手动保存前的双校验仍是权威拦截）。 */
const notifyMissingRequiredQuietly = () => {
  const se = selectedNode.value;
  if (!se) return;
  const fields = nodeSchemaFields.value[se.type || ''] ?? [];
  const missing = fields.filter(f => f.required && (() => {
    const v = (se.props || {})[f.key];
    return v == null || v === '' || (Array.isArray(v) && !v.length);
  })());
  if (missing.length) {
    MessagePlugin.info(t('knowledgeEditor.graphExplorer.missingRequiredQuiet', { fields: missing.map(f => f.label || f.key).join('、') }));
  }
};

const onFieldEdit = async (key: string, value: string, opts?: { defer?: boolean }) => {
  if (!canEditCanvas.value) return;
  const se = selectedNode.value;
  if (!se) return;
  const old = rawFieldValue(key);
  if (old === value) return; // 无变化不触发保存
  // 字段类型归一：tags/数组字段存回数组，对象字段尝试 JSON。
  // 双保险：schema 声明优先；schema 未声明（未归类字段/模板滞后）时按旧值类型兜底——
  // 旧值是数组就绝不能存回字符串，否则下游（场景卡/校验器）读到的类型会被写坏。
  const f = (nodeSchemaFields.value[se.type || ''] ?? []).find(x => x.key === key);
  const oldValue = (graphDoc.value?.nodes.find(n => n.id === se.id)?.props || {})[key];
  let stored: unknown = value;
  if (f?.type === 'tags' || (Array.isArray(oldValue) && f?.type !== 'json')) {
    stored = value.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (value.startsWith('{') || value.startsWith('[')) {
    try { stored = JSON.parse(value); } catch { /* 保持字符串 */ }
  } else if (typeof oldValue === 'object' && oldValue !== null && !Array.isArray(oldValue)) {
    // 旧值是对象但新值不是 JSON 字面量：保持字符串不写坏结构，但留痕
    console.warn('[GraphExplorer] field edit type mismatch', { key, oldType: 'object', kept: 'string' });
  }
  const source = graphDoc.value?.nodes.find(n => n.id === se.id);
  if (!source) return;
  source.props = { ...(source.props || {}), [key]: stored };
  pushNodeToCanvas(se.id, { props: source.props });
  dirty.value = true;
  // 静默保存（与 AI 采纳同一条持久化路径；defer 用于输入过程中的变更，也落但不提示）
  let persisted = false;
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
      persisted = true;
    }
  } catch (e) {
    console.error('[GraphExplorer] field edit silent save failed:', e);
  }
  if (!opts?.defer) {
    if (persisted) MessagePlugin.success(t('knowledgeEditor.graphExplorer.fieldEditSaved'));
    else MessagePlugin.error(t('knowledgeEditor.graphExplorer.saveFailed'));
  }
  notifyMissingRequiredQuietly();
};
/** tags 增删（graph-builder TagsInput 同款） */
const removeTag = (key: string, tag: string) => {
  const cur = tagListOf(key);
  onFieldEdit(key, cur.filter(x => x !== tag).join(','));
};
/** scenes 场景卡编辑（SceneView @change）：写节点 + 推画布 + 静默保存 */
const onScenesEdit = async (v: string) => {
  if (!canEditCanvas.value) return;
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
  notifyMissingRequiredQuietly();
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
  const e = ensureEditingNode();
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
/** 确保存在可写的 editingNode：浏览态（含分组审核）从选中节点构造临时编辑对象。
 *  分组 AI 审核 runGroupReview 不走编辑模式，若此处不兜底，采纳时 editingNode 为 null
 *  → applyPayloadToEditing 返回 null → 采纳静默无反应（本次修复的核心 bug）。 */
const ensureEditingNode = () => {
  const se = selectedNode.value;
  if (!se) return null;
  // 一致性校验：editingNode 必须对应当前选中节点。
  // selectedNode 在画布点击/树面板 focusNode/边切换等多处被赋值，但 editingNode
  // 只在编辑开关处管理——若残留上一个节点的编辑对象，采纳会把 AI 建议写进错误节点（数据损坏）。
  if (editingNode.value && editingNode.value.id === se.id) return editingNode.value;
  const source = graphDoc.value?.nodes.find(n => n.id === se.id);
  editingNode.value = {
    id: se.id,
    name: se.name,
    description: se.description || source?.description || '',
    props: { ...(se.props || source?.props || {}) },
  };
  return editingNode.value;
};

/** 把 payload 应用到编辑对象。
 *  返回 { patch } —— patch 为 null 表示"已知悉"类建议（无 newValue），只标记决策不改字段；
 *  不再因为无 newValue 就当作失败静默返回。
 *  ⚠ field 可能是场景内部路径（后端返回 "scenes[0].retrieval_profile.aliases"）：
 *    必须解析进 props.scenes JSON 内部对应位置，而不是写到 props 的字面量键上——
 *    否则场景卡（读 scenes JSON 内部）永远看不到采纳结果（本次修复的核心 bug）。 */
const applyPayloadToEditing = (pl: AiReviewItem['payload']) => {
  const e = ensureEditingNode();
  if (!e) return null;
  const field = pl.field || pl.fieldLabel || '';
  const val = pl.newValue || '';
  if (!val) return { patch: null }; // 无新值：仅标记决策（已知悉类）
  if (field === 'name' || field === 'title') {
    e.name = val;
    return { patch: { name: val } as const };
  }
  if (field === 'description') {
    e.description = val;
    return { patch: { description: val } as const };
  }

  // 按模板字段类型归一（与手动编辑 onFieldEdit 同口径）：
  // AI 建议值一律是字符串，tags 字段必须存回数组、JSON 形态存回对象，否则数据结构被写坏。
  const nodeType = graphDoc.value?.nodes.find(n => n.id === e.id)?.type || selectedNode.value?.type || '';
  const f = (nodeSchemaFields.value[nodeType] ?? []).find(x => x.key === field);
  let stored: unknown = val;
  if (f?.type === 'tags') {
    stored = val.split(/[,\uff0c、;；]/).map(s => s.trim()).filter(Boolean);
  } else if (f?.type === 'number') {
    const n = Number(val);
    stored = Number.isFinite(n) ? n : val;
  } else if (val.startsWith('{') || val.startsWith('[')) {
    try { stored = JSON.parse(val); } catch { stored = val; }
  }

  /* 场景内部路径：scenes[N].a.b.c → 解析进 props.scenes JSON 的第 N 个场景内部 */
  const sm = /^scenes\[(\d+)\]\.(.+)$/.exec(field);
  if (sm) {
    const idx = Number(sm[1]);
    const innerPath = sm[2];
    let arr: unknown[] = [];
    try {
      const raw = (e.props || {}).scenes;
      const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
      if (Array.isArray(parsed)) arr = parsed;
    } catch { /* scenes 损坏时保底为空数组重建 */ }
    while (arr.length <= idx) arr.push({});
    arr[idx] = setScenePath(arr[idx] as Record<string, unknown>, innerPath, stored);
    const merged = { ...(e.props || {}), scenes: JSON.stringify(arr) };
    e.props = merged;
    return { patch: { props: merged } as const };
  }

  const merged = { ...(e.props || {}), [field]: stored };
  e.props = merged;
  return { patch: { props: merged } as const };
};

/** 场景对象内部点号路径写入（通用，不针对具体字段名）：
 *  setScenePath(scene, 'retrieval_profile.aliases', ['a','b'])
 *  → { ...scene, retrieval_profile: { ...rp, aliases: ['a','b'] } } */
const setScenePath = (scene: Record<string, unknown> | undefined, path: string, value: unknown): Record<string, unknown> => {
  const keys = path.split('.');
  const base: Record<string, unknown> = { ...(scene || {}) };
  let cur = base;
  for (let i = 0; i < keys.length - 1; i += 1) {
    const k = keys[i];
    const nxt = cur[k];
    cur[k] = (nxt && typeof nxt === 'object' && !Array.isArray(nxt)) ? { ...(nxt as Record<string, unknown>) } : {};
    cur = cur[k] as Record<string, unknown>;
  }
  const last = keys[keys.length - 1];
  if (value === undefined || value === '' || (Array.isArray(value) && !value.length)) delete cur[last];
  else cur[last] = value;
  return base;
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

/** 标记决策：用稳定键 decisionKey（不依赖数组下标），
 *  分组审核重跑后元素被替换也能正确保留已采纳/已忽略状态。 */
const markDecision = (item: AiReviewItem, decision: 'accepted' | 'ignored') => {
  const key = decisionKey(item);
  aiDecisions.value = { ...aiDecisions.value, [key]: decision };
};

/** 编辑模式采纳：写编辑对象 + 立即推画布 + 标脏（与手动改字段同一生效路径） */
const applyAiSuggestion = (item: AiReviewItem) => {
  if (!canEditCanvas.value) return;
  const pl = item.payload || {};
  const applied = applyPayloadToEditing(pl);
  if (!applied) {
    console.warn('[GraphExplorer] ai-accept(edit) skipped: no editing node', { nodeId: selectedNode.value?.id });
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.aiApplyNoTarget'));
    return;
  } // 无编辑对象（理论上 ensureEditingNode 已兜底）
  const e = editingNode.value;
  if (applied.patch && e) pushNodeToCanvas(e.id, applied.patch);
  dirty.value = !!applied.patch ? true : dirty.value;
  markDecision(item, 'accepted');
  const updatedKey = /^scenes\[/.test(String(pl.field || pl.fieldLabel || '')) ? 'scenes' : String(pl.field || pl.fieldLabel || '');
  if (updatedKey) aiUpdatedFields.value = new Set([...aiUpdatedFields.value, updatedKey]);
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiApplied'));
};

/** 浏览模式采纳：立即写画布与本地文档，并静默保存草稿（所见即所得，不等手动保存）。
 *  groupKey：建议卡所在分组标题（浏览态模板传入）。来自「意图场景」分组的顶层字段
 *  建议（field=description 等与场景内部语义重名的），按用户视角应写进场景 JSON 内部
 *  对应位置（semantic_definition.description），而不是节点顶层——否则用户在场景卡里
 *  看不到更新（"采纳了但内容没变"的根因之一）。 */
const SCENE_GROUP_RE = /场景|scenes|意图/i;
const applyAiSuggestionThenSave = async (item: AiReviewItem, groupKey?: string) => {
  if (!canEditCanvas.value) return;
  const pl = item.payload || {};
  const fromSceneGroup = !!groupKey && SCENE_GROUP_RE.test(groupKey);
  const rawField = String(pl.field || pl.fieldLabel || '');
  // 场景分组 + 顶层字段名（非 scenes[N] 路径）→ 路由进场景内部语义位置
  const routedPl = fromSceneGroup && rawField && !/^scenes\[/.test(rawField)
    ? { ...pl, field: `scenes[0].semantic_definition.${rawField}` }
    : pl;
  const applied = applyPayloadToEditing(routedPl);
  if (!applied) {
    // 绝不静默失败：采纳无反应曾让用户以为按钮坏了，必须给出可见原因
    console.warn('[GraphExplorer] ai-accept skipped: no editing node', { nodeId: selectedNode.value?.id });
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.aiApplyNoTarget'));
    return;
  }
  const e = editingNode.value;
  // 有字段新值才推画布+保存；"已知悉"类（patch=null）仅标记决策
  if (applied.patch && e) {
    pushNodeToCanvas(e.id, applied.patch);
    dirty.value = true;
  }
  markDecision(item, 'accepted');
  const updatedKey = /^scenes\[/.test(String(routedPl.field || routedPl.fieldLabel || '')) ? 'scenes' : String(pl.field || pl.fieldLabel || '');
  if (updatedKey) aiUpdatedFields.value = new Set([...aiUpdatedFields.value, updatedKey]);
  if (!applied.patch) { MessagePlugin.success(t('knowledgeEditor.graphExplorer.aiApplied')); return; }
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
  } catch (err) {
    // 静默保存失败不打断：脏标记保留，自动保存/手动保存兜底；但必须留痕可查
    console.error('[GraphExplorer] ai-accept silent save failed:', err);
  }
  // 保存失败时不得假报"已保存"——画布已更新是事实，持久化另说
  MessagePlugin.success(t(persisted ? 'knowledgeEditor.graphExplorer.aiAppliedSaved' : 'knowledgeEditor.graphExplorer.aiApplied'));
  notifyMissingRequiredQuietly();
};

/** 已知悉：标记已忽略（保留卡片与状态，graph-builder 同款），不再可操作 */
const dismissAiItem = (item: AiReviewItem) => {
  markDecision(item, 'ignored');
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
const emit = defineEmits<{
  (e: 'graph-saved'): void;
  (e: 'view-quality'): void;
}>();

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
const canEditCanvas = computed(() => props.canEdit && !isNative.value && !demoMode.value && graphMeta.value.status === 'draft');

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

/* undo/redo：画布恢复后回传 graphData（父页 graphData 处理器会同步 graphDoc 并标脏），
 * 此处再静默保存落库——undo 结果立即持久化，刷新/他人打开不丢（与内联编辑同一持久化口径） */
const undoEdit = async () => {
  if (!post({ type: 'undo' })) return;
  dirty.value = true;
  try {
    const got = await requestCanvasData();
    if (got && (got.nodes.length || got.edges.length)) {
      const doc = canvasToDocument(got.nodes, got.edges);
      await saveGraphDraft(props.knowledgeBaseId, doc);
      dirty.value = false;
    }
  } catch (e) {
    console.error('[GraphExplorer] undo silent save failed:', e);
  }
};

const redoEdit = async () => {
  if (!post({ type: 'redo' })) return;
  dirty.value = true;
  try {
    const got = await requestCanvasData();
    if (got && (got.nodes.length || got.edges.length)) {
      const doc = canvasToDocument(got.nodes, got.edges);
      await saveGraphDraft(props.knowledgeBaseId, doc);
      dirty.value = false;
    }
  } catch (e) {
    console.error('[GraphExplorer] redo silent save failed:', e);
  }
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
 * 画布、右侧类型图例、左侧层级树、图层开关、详情头部色点全部走 nodeColor()
 * （模板声明色优先，层级色仅兜底——领域模板各自声明配色，视觉随模板走）。 */
const LEVEL_COLORS = ['#D55E00', '#0072B2', '#009E73', '#56B4E9'] as const;
/** 边类型的低饱和语义色：与右侧图层列表同色，画布上不再全是同一种灰 */
const EDGE_TYPE_COLORS: Record<string, string> = {
  has_child: '#C3CCD9',
  related_to: '#7FA8D9',
  confusable_with: '#D9A15B',
  same_as: '#5AA7A0',
};
/** native 实体图的关系类型配色：按频次排序后套用与 schema 边一致的语义色（结构灰 / 关联蓝 / 警示橙 / 等同青 …） */
const NATIVE_EDGE_PALETTE = ['#C3CCD9', '#7FA8D9', '#D9A15B', '#5AA7A0', '#B37FEB', '#87C6A8', '#F0A5B8'];
const nativeEdgeColor = reactive<Record<string, string>>({});
const edgeTypeColor = (type?: string) => {
  const k = String(type || '');
  if (EDGE_TYPE_COLORS[k]) return EDGE_TYPE_COLORS[k];
  if (isNative.value && nativeEdgeColor[k]) return nativeEdgeColor[k];
  return '#C3CCD9';
};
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
/** 配色优先级（模板驱动，graph-builder 同款）：模板声明色 > 层级色兜底。
 *  层级色（TYPE_LEVEL/LEVEL_COLORS）是"无模板色时"的通用兜底，不是默认主色——
 *  HR 图谱实证：意图模板与 hr-org-v1 模板各自声明了不同四色，层级色优先会把
 *  两个领域的视觉混为一谈（左侧树圆点/画布节点全用一套橙蓝绿）。 */
const nodeColor = (type?: string) => {
  const styled = assetTypeStyle[type || ''];
  if (styled?.color) return styled.color;
  const k = String(type || '').toUpperCase();
  if (TYPE_LEVEL[k] !== undefined) return levelColor(k);
  return TYPE_COLORS[type || ''] || '#8C96A5';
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
      /* 模板色优先（左侧树/图例/画布同一来源 nodeColor），层级色仅兜底——
         画布与树/图例的颜色必须一致，否则同一节点在不同区域显示不同色 */
      const c = nodeColor(type);
      const name = String(n.name ?? n.id ?? '');
      const degree = degreeMap.get(id) || 0;
      const props = (n.props && typeof n.props === 'object' ? n.props : {}) as Record<string, unknown>;
      /* 对齐 graph-builder transformNode：
         默认圆点 + 同色描边 1px + 度数尺寸(8~30) + 统一投影；
         审核状态 / AI 置信度通过描边颜色、虚线、tooltip 徽标体现，
         不使用逐节点自定义字体（保留画布默认 14px）。 */
      const rawConf = Number((n as any).confidence ?? props.confidence ?? 1);
      const confidence = Number.isFinite(rawConf) ? rawConf : 1;
      const reviewStatus = String(
        (n as any).review_status ?? (n as any).reviewStatus ?? props.review_status ?? '',
      );
      const provenance = String((n as any).provenance ?? props.provenance ?? '');
      let borderColor = c;
      let borderWidth = 1;
      let borderDashes: boolean | number[] = false;
      if (reviewStatus === 'pending' || reviewStatus === '待审核') {
        borderColor = '#fa8c16'; borderWidth = 2; borderDashes = [5, 3];
      } else if (reviewStatus === 'rejected' || reviewStatus === '已驳回') {
        borderColor = '#f5222d'; borderWidth = 2;
      } else if (reviewStatus === 'approved' || reviewStatus === '已审核') {
        borderColor = '#52c41a'; borderWidth = 2;
      } else if (confidence < 0.5) {
        borderColor = '#fa8c16'; borderWidth = 1; borderDashes = [3, 3];
      }
      const aiTag = provenance === 'ai' || provenance === 'AI' ? '🤖' : '';
      const confTag = confidence < 1 ? ` [${Math.round(confidence * 100)}%]` : '';
      const badgeTitle = [aiTag, `${name}${confTag}`, reviewStatus].filter(Boolean).join(' · ');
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
          border: borderColor,
          highlight: { background: c, border: borderColor },
          hover: { background: c, border: c },
        },
        borderWidth,
        borderWidthSelected: 2,
        borderDashes,
        size: Math.max(8, Math.min(30, 8 + degree * 1.5)),
        shadow: { enabled: true, color: 'rgba(0,0,0,0.28)', size: 8, x: 0, y: 2 },
        /* 保存过的手动布局位置：重载后还原，不然用户整理的布局一次刷新就没了 */
        ...(((n as any).x !== undefined && (n as any).y !== undefined)
          ? { x: Number((n as any).x), y: Number((n as any).y) }
          : {}),
        /* 所有节点都带基础标签：默认「显示全部标签」开启时叶子也有名字（graph-builder 同款），
           关闭后由画布按缩放级别自动收敛为结构节点标签。 */
        label: name,
        title: badgeTitle || String(n.description || n.name || n.id || ''),
        /* 真实描述随画布载荷下发并在回传时带回，避免 title（徽标串）覆盖 description */
        description: String(n.description ?? ''),
        props,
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
      /* 对齐 graph-builder transformCanvas：统一细灰边、无逐边字体、0.4 箭头、动态平滑；
         暗色主题下由画布 applyCanvasTheme 统一提亮边色。 */
      color: { color: '#59636e', highlight: '#58a6ff', hover: '#8C96A5' },
      width: 1,
      arrows: { to: { enabled: true, scaleFactor: 0.4 } },
      smooth: { enabled: true, type: 'dynamic' },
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
    edgeReviewItems.value = []; // 切换边清空上一轮边审核建议
    edgeReviewRan.value = false;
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
    // 双击画布空白：弹新建节点表单（必填事前拦截，对齐 graph-builder AddNodeModal）
    openAddNodeModal();
  } else if (msg.type === 'contextMenu') {
    // 画布右键：父页渲染菜单（存为模板/复制/粘贴/模板库/添加节点）
    ctxMenu.value = {
      visible: true,
      x: (msg as { pointer?: { x?: number; y?: number } }).pointer?.x ?? 0,
      y: (msg as { pointer?: { x?: number; y?: number } }).pointer?.y ?? 0,
      kind: (msg as { kind?: 'node' | 'edge' | 'canvas' }).kind || 'canvas',
      nodeId: (msg as { nodeId?: string }).nodeId || undefined,
      edgeId: (msg as { edgeId?: string }).edgeId || undefined,
    };
  } else if (msg.type === 'selectionChanged') {
    // 画布多选回传（框选/Ctrl 点选）
    multiSelectedIds.value = (msg as { nodeIds?: string[] }).nodeIds ?? [];
  } else if (msg.type === 'copyRequest') {
    handleCopy();
  } else if (msg.type === 'pasteRequest') {
    handlePaste();
  } else if (msg.type === 'deleteSelectionRequest') {
    deleteSelection((msg as { nodeIds?: string[] }).nodeIds ?? []);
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
    } else if (!pasteGuard.value) {
      /* 主动同步（画布 undo/redo 后回传）：graphDoc 是静默保存的数据源，
         不同步则下一次内联编辑/采纳会把 undo 掉的数据写回草稿（undo 静默失效）。
         pasteGuard 期间跳过：粘贴回传的 canvas 结构缺 name/props 完整性，覆盖会写坏数据 */
      const nodes = Array.isArray(msg.nodes) ? (msg.nodes as CanvasNode[]) : [];
      const edges = Array.isArray(msg.edges) ? (msg.edges as CanvasEdge[]) : [];
      if (graphDoc.value && (nodes.length || edges.length)) {
        /* 画布数据是权威（undo/redo 后画布即最新状态），直接转换；
           保留本地 meta（画布消息里可能不含）。
           类型保护：画布回传的 props 若与本地旧值类型冲突（本地数组 vs 回传字符串），
           以本地类型为准拆回数组——画布层曾有把数组 join 成字符串的历史 bug，此处是最后防线 */
        const oldPropsOf = new Map(graphDoc.value.nodes.map(n => [n.id, n.props || {}]));
        const converted = canvasToDocument(nodes, edges);
        converted.nodes.forEach((n) => {
          const oldP = oldPropsOf.get(n.id);
          if (!oldP) return;
          const np = n.props || {};
          for (const k of Object.keys(np)) {
            if (Array.isArray(oldP[k]) && typeof np[k] === 'string' && np[k] !== '') {
              np[k] = np[k].split(/[,\uff0c]/).map((s: string) => s.trim()).filter(Boolean);
            }
          }
        });
        graphDoc.value = { ...graphDoc.value, nodes: converted.nodes, edges: converted.edges };
        /* 右侧选中详情同步刷新：面板读 selectedNode，不刷新则画布已回滚但面板还是旧值 */
        const sn = selectedNode.value;
        if (sn) {
          const refreshed = converted.nodes.find((n) => n.id === sn.id);
          if (refreshed) selectedNode.value = { ...sn, name: refreshed.name, description: refreshed.description || sn.description, props: refreshed.props ?? sn.props };
          else selectedNode.value = null; // undo 把该节点删了
        }
        if (selectedEdge.value) {
          const ee = converted.edges.find((e: { id: string }) => e.id === selectedEdge.value!.id);
          selectedEdge.value = ee ? { ...selectedEdge.value!, source: ee.source, target: ee.target, props: ee.props } : null;
        }
        dirty.value = true;
        MessagePlugin.info(t('knowledgeEditor.graphExplorer.undoSynced'));
      }
    }
  }
});

/* ---------- native 实体图加载（只读） ---------- */
let nativeLoadSeq = 0;
const loadNativeGraph = async () => {
  loadError.value = '';
  const seq = ++nativeLoadSeq;
  nativeLoading.value = true;
  try {
    const res = await getKbEntityGraph(props.knowledgeBaseId, 300);
    if (seq !== nativeLoadSeq) return;
    nativeGraph.value = res;
    // 类别按数量降序分配稳定色板：左右树、图例、画布同源
    for (const key of Object.keys(assetTypeStyle)) delete assetTypeStyle[key];
    const counts = new Map<string, number>();
    for (const n of res.nodes || []) {
      const cat = nativeCategoryOf(n);
      counts.set(cat, (counts.get(cat) || 0) + 1);
    }
    [...counts.entries()]
      .sort((a, b) => b[1] - a[1])
      .forEach(([cat], i) => {
        assetTypeStyle[cat] = { color: NATIVE_PALETTE[i % NATIVE_PALETTE.length], label: cat };
      });
    for (const key of Object.keys(nativeEdgeColor)) delete nativeEdgeColor[key];
    const edgeCounts = new Map<string, number>();
    for (const r of res.relations || []) {
      const t = String(r.type || '');
      edgeCounts.set(t, (edgeCounts.get(t) || 0) + 1);
    }
    [...edgeCounts.entries()]
      .sort((a, b) => b[1] - a[1])
      .forEach(([t], i) => {
        nativeEdgeColor[t] = NATIVE_EDGE_PALETTE[i % NATIVE_EDGE_PALETTE.length];
      });
    editMode.value = false;
    connectMode.value = false;
    dirty.value = false;
    demoMode.value = false;
    graphMeta.value = {};
    selectedNode.value = null;
    selectedEdge.value = null;
    const doc = mapNativeToDocument(res);
    graphDoc.value = doc;
    sendGraph(doc);
  } catch (e: any) {
    if (seq !== nativeLoadSeq) return;
    nativeGraph.value = null;
    graphDoc.value = { meta: {}, nodes: [], edges: [] };
    loadError.value = e?.message || t('knowledgeEditor.entityGraph.errorLoad');
  } finally {
    if (seq === nativeLoadSeq) nativeLoading.value = false;
  }
};
const reparseNativeDoc = async (knowledgeId: string) => {
  if (nativeReparseIds.value.has(knowledgeId)) return;
  nativeReparseIds.value.add(knowledgeId);
  try {
    await reparseKnowledge(knowledgeId);
    MessagePlugin.success(t('knowledgeEditor.entityGraph.reparseSubmitted'));
    await loadNativeGraph();
  } catch (e: any) {
    MessagePlugin.error(e?.message || t('knowledgeEditor.entityGraph.reparseFailed'));
  } finally {
    nativeReparseIds.value.delete(knowledgeId);
  }
};
let nativePollTimer: ReturnType<typeof setInterval> | null = null;
const stopNativePolling = () => {
  if (nativePollTimer) {
    clearInterval(nativePollTimer);
    nativePollTimer = null;
  }
};
watch(nativeBuildStatus, (status) => {
  if (!isNative.value) return;
  if (status === 'running' && !nativePollTimer) {
    nativePollTimer = setInterval(() => {
      if (nativeBuildStatus.value !== 'running') {
        stopNativePolling();
        return;
      }
      loadNativeGraph();
    }, 10000);
  } else if (status !== 'running') {
    stopNativePolling();
  }
}, { immediate: true });
onUnmounted(stopNativePolling);

/* ---------- 数据加载：真实 API 优先，失败回退演示数据 ---------- */
let graphLoadSeq = 0;
const loadGraph = async () => {
  if (isNative.value) {
    await loadNativeGraph();
    return;
  }
  loadError.value = '';
  pendingPayload = null;
  const loadSeq = ++graphLoadSeq;
  try {
    let doc: GraphDocument;
    try {
      doc = await fetchGraphDocument(props.knowledgeBaseId);
      demoMode.value = false;
    } catch (fetchError) {
      const status = (fetchError as { status?: number })?.status;
      // 404 = 这个知识库还没建过图：展示空态，不画一张不存在的图。
      if (status === 404 && !demoEnabled) {
        if (loadSeq !== graphLoadSeq) return;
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
    if (loadSeq !== graphLoadSeq) return;
    graphDoc.value = doc;
    graphMeta.value = doc.meta || {};
    // 新图载入：退出编辑态并清除脏标记（画布默认只读）
    editMode.value = false;
    connectMode.value = false;
    dirty.value = false;
    // 按资产模板快照派生节点配色/文案（失败回退内置默认色，不阻断渲染）。
    // 必须等模板配色就绪后再下发唯一一次 loadGraph：此前先 sendGraph 一次兜底色、
    // 模板到达后再 sendGraph 一次模板色，画布会先闪一帧绿/橙兜底配色再跳成模板色，
    // 并触发一次多余的 setData 重排。切库时清空旧模板样式，避免串用上一个库的配色。
    for (const key of Object.keys(assetTypeStyle)) delete assetTypeStyle[key];
    if (doc.meta?.asset && !demoMode.value) {
      try {
        const tpl = await fetchAssetTemplate(doc.meta.asset);
        if (loadSeq !== graphLoadSeq) return;
        for (const nt of tpl.node_types) {
          assetTypeStyle[nt.type] = {
            color: nt.style?.color || assetTypeStyle[nt.type]?.color,
            label: nt.label || assetTypeStyle[nt.type]?.label,
          };
        }
      } catch {
        /* 保持默认配色，不阻断渲染 */
      }
    }
    if (loadSeq !== graphLoadSeq) return;
    sendGraph(doc);
    // 文档就绪：若画布已 ready 且有跨 tab 挂起的定位，立刻补执行（画布未 ready
    // 的场景由 frameReady 的 watch 兜底，两个信号后到者触发）
    if (pendingLocate.value && frameReady.value) {
      const p = pendingLocate.value;
      pendingLocate.value = null;
      if (p.kind === 'node') locateInCanvas(p.id);
      else locateEdgeInCanvas(p.id);
    }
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
const showAllLabels = ref(true);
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
const canvasToDocument = (nodes: CanvasNode[], edges: CanvasEdge[]) => {
  // 画布回传载荷不含真实 description / 未拖拽节点的坐标来源时，以当前文档兜底，
  // 绝不把画布 title（🤖 名称 [90%] · 状态 徽标串）当成 description 写回。
  const prevNodes = new Map((graphDoc.value?.nodes ?? []).map(n => [String(n.id), n as unknown as Record<string, unknown>]));
  return {
    nodes: nodes.map(n => {
      const prev = prevNodes.get(String(n.id)) ?? {};
      const nRecord = n as unknown as Record<string, unknown>;
      const rawDesc = typeof nRecord.description === 'string' ? nRecord.description : '';
      const prevDesc = typeof prev.description === 'string' ? prev.description : '';
      const x = Number.isFinite(Number(nRecord.x)) && nRecord.x !== undefined && nRecord.x !== null
        ? Number(nRecord.x)
        : (Number.isFinite(Number(prev.x)) && prev.x !== undefined && prev.x !== null ? Number(prev.x) : undefined);
      const y = Number.isFinite(Number(nRecord.y)) && nRecord.y !== undefined && nRecord.y !== null
        ? Number(nRecord.y)
        : (Number.isFinite(Number(prev.y)) && prev.y !== undefined && prev.y !== null ? Number(prev.y) : undefined);
      return {
        id: String(n.id),
        type: String(n.nodeType || 'LEAF'),
        name: String(n.fullLabel || n.label || n.id),
        description: rawDesc || prevDesc,
        ...(x !== undefined && y !== undefined ? { x, y } : {}),
        props: (n.props && typeof n.props === 'object' ? n.props : {}) as Record<string, unknown>,
      };
    }),
    edges: edges.map(e => ({
      id: String(e.id || `edge-${e.from}-${e.to}`),
      // 边类型优先取画布的 edgeType（label 默认隐藏后不再承载类型）
      type: String((e as any).edgeType || e.label || 'related_to'),
      source: String(e.from || ''),
      target: String(e.to || ''),
      props: ((e as any).props && typeof (e as any).props === 'object' ? (e as any).props : {}) as Record<string, unknown>,
    })),
  };
};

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
    let force = false;
    let res;
    for (;;) {
      try {
        res = await saveGraphDraft(props.knowledgeBaseId, doc, force ? { force: true } : undefined);
        break;
      } catch (error) {
        const detail = (error as { message?: string })?.message || String(error);
        if (force || !/DRAFT_SHRINK_GUARD|规模骤减/i.test(detail)) throw error;
        let proceed = false;
        await new Promise<void>(resolve => {
          DialogPlugin.confirm({
            header: t('knowledgeEditor.graphExplorer.saveShrinkGuardTitle'),
            body: `${t('knowledgeEditor.graphExplorer.saveShrinkGuardBody')}\n${detail}`,
            confirmBtn: { content: t('knowledgeEditor.graphExplorer.validateSaveAnyway'), theme: 'primary' },
            cancelBtn: t('knowledgeEditor.graphExplorer.validateCancel'),
            theme: 'warning',
            onConfirm: () => { proceed = true; resolve(); },
            onClose: () => resolve(),
            onCancel: () => resolve(),
          });
        });
        if (!proceed) return;
        force = true;
      }
    }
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
let autoSaveWarned = false;
const autoSaveQuietly = async () => {
  // 不可编辑（非草稿/演示）/ 无脏标记 / 保存中 / 画布未握手：跳过。
  // 条件用 canEditCanvas 而非 editMode：浏览态的内联编辑/undo/采纳同样产生脏数据，需要兜底持久化
  if (!canEditCanvas.value || !dirty.value || savingDraft.value || !frameReady.value) return;
  try {
    const got = await requestCanvasData();
    if (!got || (got.nodes.length === 0 && got.edges.length === 0)) return; // 空防护同 saveDraft
    const doc = canvasToDocument(got.nodes, got.edges);
    // 与手动保存同口径校验：有校验错误时暂缓自动落盘并明确提示，避免静默写坏草稿
    try {
      const vres = await httpPost<{ success?: boolean; data?: {
        valid?: boolean;
        asset?: { errors?: Array<{ message?: string }> };
        template?: { errors?: Array<{ message?: string }> };
      } }>(`/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/validate`, doc, { timeout: 60000 });
      const errs = [
        ...((vres?.data?.asset?.errors ?? []).map(e => e.message || '')),
        ...((vres?.data?.template?.errors ?? []).map(e => e.message || '')),
      ].filter(Boolean);
      if (!vres?.data?.valid && errs.length) {
        if (!autoSaveWarned) {
          autoSaveWarned = true;
          MessagePlugin.warning(t('knowledgeEditor.graphExplorer.autoSaveValidationBlocked'));
        }
        return;
      }
    } catch {
      // 校验服务不可用不阻断自动保存（与手动保存降级一致）
    }
    await saveGraphDraft(props.knowledgeBaseId, doc);
    dirty.value = false;
    autoSaveWarned = false;
    MessagePlugin.info(t('knowledgeEditor.graphExplorer.autoSaved'));
  } catch (e) {
    // 自动保存失败不再静默：提示一次并保留 dirty（下一轮自动重试，手动保存仍可用）
    if (!autoSaveWarned) {
      autoSaveWarned = true;
      const detail = (e as { message?: string })?.message || String(e);
      MessagePlugin.warning(`${t('knowledgeEditor.graphExplorer.autoSaveFailed')}${detail ? `: ${detail}` : ''}`);
    }
  }
};

onMounted(() => {
  autoSaveTimer = setInterval(autoSaveQuietly, 60_000);
});
onUnmounted(() => {
  if (autoSaveTimer) clearInterval(autoSaveTimer);
  autoSaveTimer = null;
});

// 离开拦截：只要画布有未保存修改就提醒（浏览态内联编辑/采纳同样会变脏，
// 不能只看 editMode，否则切页/关标签页时改动直接丢失）
const onBeforeUnload = (e: BeforeUnloadEvent) => {
  if (dirty.value) {
    e.preventDefault();
    e.returnValue = '';
  }
};
onMounted(() => window.addEventListener('beforeunload', onBeforeUnload));
/* 右键菜单：点空白/滚动即关（对齐系统菜单习惯） */
onMounted(() => {
  const close = () => closeCtxMenu();
  window.addEventListener('click', close);
  window.addEventListener('scroll', close, true);
  onUnmounted(() => {
    window.removeEventListener('click', close);
    window.removeEventListener('scroll', close, true);
  });
});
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
  if (isNative.value) return;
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
onMounted(() => { loadSidebarScore(); });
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
  const merged = { ...(se.props || {}) };
  // 旧值类型兜底（与节点 onFieldEdit 同口径）：schema 未声明的字段若旧值是数组，
  // 按逗号拆回数组存，绝不写坏为字符串
  const oldValue = merged[field.key];
  const treatAsTags = field.type === 'tags' || (Array.isArray(oldValue) && field.type !== 'json');
  if (treatAsTags) {
    merged[field.key] = raw.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (field.type === 'number') {
    merged[field.key] = raw === '' ? undefined : Number(raw);
  } else {
    merged[field.key] = raw;
  }
  se.props = merged;
  // 同步本地 graphDoc 的边
  const local = graphDoc.value?.edges.find(e => e.id === se.id);
  if (local) (local as any).props = merged;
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
  if (!canEditCanvas.value) return;
  const se = selectedEdge.value;
  if (!se) return;
  if (rawEdgeFieldValue(key) === value) return;
  const f = (edgeSchemaFields.value[se.type] ?? []).find(x => x.key === key);
  setEdgeFieldValue(f ?? { key, label: key, type: 'string' }, value);
  let persisted = false;
  try {
    if (graphDoc.value && graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, {
        nodes: toPlain(graphDoc.value.nodes),
        edges: toPlain(graphDoc.value.edges),
      });
      dirty.value = false;
      persisted = true;
    }
  } catch (e) {
    console.error('[GraphExplorer] edge field edit silent save failed:', e);
  }
  if (!opts?.defer) {
    if (persisted) MessagePlugin.success(t('knowledgeEditor.graphExplorer.fieldEditSaved'));
    else MessagePlugin.error(t('knowledgeEditor.graphExplorer.saveFailed'));
  }
};
/** 浏览模式边字段表（空值也列出，便于发现未填字段；带 enum options 供下拉渲染） */
const browseEdgeRows = computed<Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean; options: string[] }>>(() => {
  const se = selectedEdge.value;
  if (!se) return [];
  const fields = edgeSchemaFields.value[se.type] ?? [];
  const out: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean; options: string[] }> = [];
  for (const f of fields) {
    const v = (se.props || {})[f.key];
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('、') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    out.push({ key: f.key, label: f.label || f.key, value: text, empty, type: f.type, required: Boolean(f.required), options: f.options ?? [] });
  }
  // 未声明字段兜底（数据里存在但模板没有的边属性，不丢数据）
  const declared = new Set(fields.map(f => f.key));
  for (const [key, v] of Object.entries(se.props || {})) {
    if (declared.has(key)) continue;
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('、') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    out.push({ key, label: key, value: text, empty, type: typeof v === 'object' ? 'multiline' : 'string', required: false, options: [] });
  }
  return out;
});
/** 边 tags 字段编辑（graph-builder TagsInput 同款） */
const edgeTagListOf = (key: string): string[] => {
  const v = (selectedEdge.value?.props || {})[key];
  if (Array.isArray(v)) return v.map(String);
  if (typeof v === 'string' && v) return v.split(/[,，;；]/).map(s => s.trim()).filter(Boolean);
  return [];
};
const removeEdgeTag = (key: string, tag: string) => {
  onEdgeFieldEdit(key, edgeTagListOf(key).filter(x => x !== tag).join(','), { defer: true });
};
const onEdgeTagAdd = (key: string, ev: Event) => {
  const inp = ev.target as HTMLInputElement;
  const v = (inp.value || '').trim();
  if (!v) return;
  const cur = edgeTagListOf(key);
  if (!cur.includes(v)) onEdgeFieldEdit(key, [...cur, v].join(','), { defer: true });
  inp.value = '';
};

/** 浏览态字段行。展示原则（对齐 graph-builder templateToEditorSchema：**不排除任何 schema 字段**）：
 *  - 模板 node_types[type].fields 全部渲染；scenes 以场景卡编辑器就地渲染（BlockField case 'scenes' 同款）
 *  - 空值也列出（标"—"），让"模板要求但尚未填写"的字段可见——这正是信息完整性缺口
 *  - schema 未声明但数据里存在的 props 键 → 归入「✨ 类型专属分组 · 未声明字段」，不静默丢数据 */
const EMPTY_VALUE = '—';
const browseFieldRows = computed<Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }>>(() => {
  const se = selectedNode.value;
  if (!se) return [];
  const fields = nodeSchemaFields.value[se.type || ''] ?? [];
  const out: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }> = [];
  for (const f of fields) {
    const v = (se.props || {})[f.key];
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('、') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    // scenes 是 JSON 字符串字段 → 类型特判为场景卡编辑器（graph-builder fieldToBlockType 同款规则）
    const rowType = f.key === 'scenes' ? 'scenes' : f.type;
    out.push({ key: f.key, label: f.label || f.key, value: text, empty, type: rowType, required: Boolean(f.required) });
  }
  return out;
});
/** 数据里存在但模板未声明的 props 键（raw 兜底行；对齐 graph-builder 📦 原始数据块的信息完整性诉求） */
const undeclaredPropRows = computed<Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }>>(() => {
  const se = selectedNode.value;
  if (!se) return [];
  const fields = nodeSchemaFields.value[se.type || ''] ?? [];
  const declared = new Set(fields.map(f => f.key));
  const out: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }> = [];
  for (const [key, v] of Object.entries(se.props || {})) {
    if (declared.has(key)) continue;
    const empty = v == null || v === '' || (Array.isArray(v) && !v.length);
    const text = empty ? EMPTY_VALUE : (Array.isArray(v) ? v.join('、') : (typeof v === 'object' ? JSON.stringify(v) : String(v)));
    const multiline = typeof v === 'object' || String(v ?? '').length > 60;
    out.push({ key, label: key, value: text, empty, type: multiline ? 'multiline' : 'string', required: false });
  }
  return out;
});
/** 分组（对齐 graph-builder templateToEditorSchema 三段式）：
 *  ① property_sections 阶段分组（模板 metadata 声明，按节点类型过滤字段）
 *  ② ✨ 类型专属分组：schema 声明但阶段分组未消费的剩余字段
 *  ③ 未声明字段兜底分组（数据里存在但模板没有的键，不丢数据） */
interface FieldGroup { title: string; rows: Array<{ key: string; label: string; value: string; empty: boolean; type: string; required: boolean }> }
const browseFieldGroups = computed<FieldGroup[]>(() => {
  const all = browseFieldRows.value;
  const type = selectedNode.value?.type || '';
  const consumed = new Set<string>();
  const groups: FieldGroup[] = [];
  // ① 阶段分组：只收模板 property_sections 显式声明给该类型的字段
  for (const sec of propertySections.value) {
    const keys = sec.fields?.[type] ?? [];
    if (!keys.length) continue;
    const rows = all.filter(r => keys.includes(r.key));
    rows.forEach(r => consumed.add(r.key));
    if (rows.length) groups.push({ title: sec.label, rows });
  }
  // ② 类型专属分组：剩余 schema 字段（graph-builder `✨ ${nt.type} · ${nt.label}` 同款）
  const rest = all.filter(r => !consumed.has(r.key));
  if (rest.length) {
    const def = nodeTypeDefs.value.find(d => d.type === type);
    groups.push({ title: `✨ ${type}${def ? ' · ' + def.label : ''}`, rows: rest });
  }
  // ③ 未声明字段兜底
  const undeclared = undeclaredPropRows.value;
  if (undeclared.length) {
    groups.push({ title: t('knowledgeEditor.graphExplorer.detailGroupUndeclared'), rows: undeclared });
  }
  return groups;
});
/** 浏览态 scenes 原始值（SceneView 结构化渲染） */
const rawSceneValue = computed(() => {
  const se = selectedNode.value;
  if (!se) return '';
  return (se.props || {})['scenes'] ?? '';
});
/** 场景数量文案（供"意图场景"分组的占位行显示，指向下方 SceneView 卡片） */
const sceneCountText = computed(() => {
  const raw = rawSceneValue.value;
  if (raw == null || raw === '') return '';
  try {
    const arr = typeof raw === 'string' ? JSON.parse(raw) : raw;
    return `共 ${Array.isArray(arr) ? arr.length : 0} 个场景`;
  } catch {
    return '';
  }
});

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
  edgeReviewItems.value = [];
  edgeReviewRan.value = false;
};

/** ===== 剪贴板 / 右键菜单 / 模板库（对齐 graph-builder P1 编辑能力）===== */
/** 画布多选节点 id 集（selectionChanged 回传） */
const multiSelectedIds = ref<string[]>([]);
/** 剪贴板：节点+边快照（graph-builder clipboardRef 同款；子图/单节点统一结构） */
interface CanvasClipboard { nodes: Array<{ id: string; type?: string; name: string; description?: string; props?: Record<string, unknown> }>; edges: Array<{ id: string; type: string; source: string; target: string; props?: Record<string, unknown> }> }
const clipboard = ref<CanvasClipboard | null>(null);
/** 粘贴保护窗：addSubgraph 画布回传的 graphData 不覆盖本地（粘贴数据以本地为权威） */
const pasteGuard = ref(false);
/** 右键菜单状态（画布 oncontext → contextMenu 消息） */
const ctxMenu = ref<{ visible: boolean; x: number; y: number; kind: 'node' | 'edge' | 'canvas'; nodeId?: string; edgeId?: string } | null>(null);
/** 模板库抽屉 */
const templateLibraryVisible = ref(false);
/** localStorage 模板存取（graph-builder 同款 key 与上限） */
interface SavedNodeTemplate { id: string; name: string; nodeType: string; properties: Record<string, unknown>; createdAt: number }
interface SavedSubgraphTemplate { id: string; name: string; nodes: CanvasClipboard['nodes']; edges: CanvasClipboard['edges']; createdAt: number }
const NODE_TPL_KEY = 'weknora_graph_node_templates';
const SUBGRAPH_TPL_KEY = 'weknora_graph_subgraph_templates';
const loadNodeTemplates = (): SavedNodeTemplate[] => {
  try { return JSON.parse(localStorage.getItem(NODE_TPL_KEY) || '[]'); } catch { return []; }
};
const loadSubgraphTemplates = (): SavedSubgraphTemplate[] => {
  try { return JSON.parse(localStorage.getItem(SUBGRAPH_TPL_KEY) || '[]'); } catch { return []; }
};
const nodeTemplates = ref<SavedNodeTemplate[]>(loadNodeTemplates());
const subgraphTemplates = ref<SavedSubgraphTemplate[]>(loadSubgraphTemplates());
const deleteNodeTemplate = (id: string) => {
  nodeTemplates.value = nodeTemplates.value.filter(x => x.id !== id);
  localStorage.setItem(NODE_TPL_KEY, JSON.stringify(nodeTemplates.value));
};
const deleteSubgraphTemplate = (id: string) => {
  subgraphTemplates.value = subgraphTemplates.value.filter(x => x.id !== id);
  localStorage.setItem(SUBGRAPH_TPL_KEY, JSON.stringify(subgraphTemplates.value));
};

/** 生成新节点 ID（graph-builder nextNodeId 同风格） */
const nextNodeId = (nodeType: string) => `${nodeType.toLowerCase()}-${Date.now().toString(36)}${Math.floor(Math.random() * 1000).toString(36)}`;

/** 复制：优先多选子图 → 单节点 → 单边（含端点）。数据取 graphDoc（权威源）。 */
const handleCopy = () => {
  const ids = multiSelectedIds.value;
  if (ids.length > 1) {
    const idSet = new Set(ids);
    clipboard.value = {
      nodes: (graphDoc.value?.nodes ?? []).filter(n => idSet.has(n.id)).map(toPlain),
      edges: (graphDoc.value?.edges ?? []).filter(e => idSet.has(e.source) && idSet.has(e.target)).map(toPlain),
    };
    MessagePlugin.success(t('knowledgeEditor.graphExplorer.copiedSubgraph', { n: ids.length }));
    return;
  }
  const sn = selectedNode.value;
  if (sn) {
    const node = graphDoc.value?.nodes.find(n => n.id === sn.id);
    if (node) {
      clipboard.value = { nodes: [toPlain(node)], edges: [] };
      MessagePlugin.success(t('knowledgeEditor.graphExplorer.copiedNode'));
    }
    return;
  }
  const se = selectedEdge.value;
  if (se) {
    // 复制边连同端点节点（graph-builder 同款）
    const edge = graphDoc.value?.edges.find(e => e.id === se.id);
    const src = graphDoc.value?.nodes.find(n => n.id === se.source);
    const tgt = graphDoc.value?.nodes.find(n => n.id === se.target);
    if (edge) {
      const copiedNodes = [src, tgt].filter((n): n is NonNullable<typeof n> => Boolean(n)).map(toPlain);
      clipboard.value = {
        nodes: copiedNodes,
        edges: [toPlain(edge)],
      };
      MessagePlugin.success(t('knowledgeEditor.graphExplorer.copiedEdge'));
    }
    return;
  }
  MessagePlugin.warning(t('knowledgeEditor.graphExplorer.copyEmpty'));
};

/** 粘贴：ID 重映射 + 坐标偏移（graph-builder handlePaste 同款）。
 *  注意时序：先 saveGraphDraft（用本地完整 graphDoc），画布回传的 graphData 不含
 *  name/description 完整结构（canvasToDocument 会丢 props 之外的细节），覆盖会
 *  写坏数据——所以粘贴路径必须以本地为权威，画布回传仅用于 undo/redo 场景。 */
const handlePaste = async () => {
  const clip = clipboard.value;
  if (!clip || !clip.nodes.length) { MessagePlugin.warning(t('knowledgeEditor.graphExplorer.pasteEmpty')); return; }
  if (!graphDoc.value) return;
  const idMap = new Map<string, string>();
  const newNodes = clip.nodes.map(src => {
    const newId = nextNodeId(String(src.type || 'other'));
    idMap.set(src.id, newId);
    // 深拷贝完整节点（含 name/description/props），只换 id
    const plain = toPlain(src);
    return { ...plain, id: newId, type: String(plain.type || 'other') };
  });
  const newEdges = clip.edges.map(src => ({
    ...toPlain(src),
    id: `edge-${Date.now().toString(36)}${Math.floor(Math.random() * 1000).toString(36)}`,
    source: idMap.get(src.source) || src.source,
    target: idMap.get(src.target) || src.target,
  }));
  // ① 本地文档先更新（权威数据源）
  graphDoc.value.nodes.push(...newNodes);
  graphDoc.value.edges.push(...newEdges);
  dirty.value = true;
  // ② 立即用本地完整数据保存（不等画布回传——回传的 canvas 结构会覆盖丢字段）
  let persisted = false;
  try {
    if (graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, { nodes: toPlain(graphDoc.value.nodes), edges: toPlain(graphDoc.value.edges) });
      dirty.value = false;
      persisted = true;
    }
  } catch (e) {
    console.error('[GraphExplorer] paste silent save failed:', e);
  }
  // ③ 画布批量添加（一次 undo；回传的 graphData 会被忽略——此时 pendingCanvasData 为空
  //    且粘贴路径以本地为权威，graphData 处理器的覆盖逻辑只在 undo/redo 场景生效，
  //    但为防覆盖刚保存的完整数据，这里画布回传后需跳过——通过临时挂起标志）
  pasteGuard.value = true;
  post({ type: 'addSubgraph', nodes: newNodes.map(n => ({ id: n.id, label: n.name, title: n.name, fullLabel: n.name, nodeType: n.type || 'other', description: n.description || '', props: n.props ?? {} })), edges: newEdges.map(e => ({ id: e.id, from: e.source, to: e.target, label: e.type, edgeType: e.type, props: e.props ?? {} })) });
  setTimeout(() => { pasteGuard.value = false; }, 2000);
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.pasted', { n: newNodes.length, m: newEdges.length }));
};

/** 存为节点模板（右键菜单入口；提取可复用属性，graph-builder extractNodeProperties 同款） */
const saveNodeAsTemplate = (nodeId: string) => {
  const n = graphDoc.value?.nodes.find(x => x.id === nodeId);
  if (!n) return;
  const tpl: SavedNodeTemplate = {
    id: `ntpl:${Date.now().toString(36)}${Math.floor(Math.random() * 1000).toString(36)}`,
    name: n.name || nodeId,
    nodeType: n.type || 'other',
    properties: { ...(n.props || {}) },
    createdAt: Date.now(),
  };
  const list = [tpl, ...loadNodeTemplates()].slice(0, 100);
  localStorage.setItem(NODE_TPL_KEY, JSON.stringify(list));
  nodeTemplates.value = list;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.nodeTplSaved', { name: tpl.name }));
};

/** 存为子图模板（多选右键入口） */
const saveSubgraphAsTemplate = () => {
  const ids = multiSelectedIds.value;
  if (!ids.length) return;
  const idSet = new Set(ids);
  const subNodes = (graphDoc.value?.nodes ?? []).filter(n => idSet.has(n.id)).map(toPlain);
  const subEdges = (graphDoc.value?.edges ?? []).filter(e => idSet.has(e.source) && idSet.has(e.target)).map(toPlain);
  if (!subNodes.length) return;
  const tpl: SavedSubgraphTemplate = {
    id: `sgtpl:${Date.now().toString(36)}${Math.floor(Math.random() * 1000).toString(36)}`,
    name: `子图模板 (${subNodes.length}节点·${subEdges.length}边)`,
    nodes: subNodes,
    edges: subEdges,
    createdAt: Date.now(),
  };
  const list = [tpl, ...loadSubgraphTemplates()].slice(0, 30);
  localStorage.setItem(SUBGRAPH_TPL_KEY, JSON.stringify(list));
  subgraphTemplates.value = list;
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.subgraphTplSaved', { n: subNodes.length }));
};

/** 从节点模板插入（模板库点击） */
const insertFromNodeTemplate = async (tpl: SavedNodeTemplate) => {
  if (!graphDoc.value) return;
  const id = nextNodeId(tpl.nodeType);
  const name = tpl.name;
  /* 模板属性来自 ref 数组（Vue reactive Proxy），postMessage 结构化克隆不支持 Proxy
     ——必须先深拷贝成 plain object（DataCloneError 实证） */
  const plainProps = toPlain(tpl.properties || {});
  post({ type: 'addNode', node: { id, label: name, title: name, nodeType: tpl.nodeType, description: '', props: plainProps } });
  graphDoc.value.nodes.push({ id, type: tpl.nodeType, name, description: '', props: plainProps });
  dirty.value = true;
  templateLibraryVisible.value = false;
  try {
    if (graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, { nodes: toPlain(graphDoc.value.nodes), edges: toPlain(graphDoc.value.edges) });
      dirty.value = false;
    }
  } catch (e) { console.error('[GraphExplorer] tpl insert save failed:', e); }
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.tplInserted'));
};

/** 从子图模板插入（ID 重映射复用粘贴路径：写入剪贴板后 handlePaste） */
const insertFromSubgraphTemplate = (tpl: SavedSubgraphTemplate) => {
  clipboard.value = { nodes: tpl.nodes.map(toPlain), edges: tpl.edges.map(toPlain) };
  templateLibraryVisible.value = false;
  handlePaste();
};

/** 删除多选（画布 Delete 键） */
const deleteSelection = async (nodeIds: string[]) => {
  if (!nodeIds.length || !graphDoc.value) return;
  const idSet = new Set(nodeIds);
  nodeIds.forEach(id => post({ type: 'removeNode', nodeId: id }));
  graphDoc.value.nodes = graphDoc.value.nodes.filter(n => !idSet.has(n.id));
  graphDoc.value.edges = graphDoc.value.edges.filter(e => !idSet.has(e.source) && !idSet.has(e.target));
  if (selectedNode.value && idSet.has(selectedNode.value.id)) selectedNode.value = null;
  dirty.value = true;
  try {
    if (graphDoc.value.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, { nodes: toPlain(graphDoc.value.nodes), edges: toPlain(graphDoc.value.edges) });
      dirty.value = false;
    }
  } catch (e) { console.error('[GraphExplorer] delete selection save failed:', e); }
  MessagePlugin.success(t('knowledgeEditor.graphExplorer.deletedN', { n: nodeIds.length }));
};

/** 右键菜单关闭 */
const closeCtxMenu = () => { ctxMenu.value = null; };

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
const exportingOntology = ref(false);
const ontologyExportOptions = computed(() => [
  { content: t('knowledgeEditor.graphExplorer.exportOntologyTTL'), value: 'ttl' },
  { content: t('knowledgeEditor.graphExplorer.exportOntologyJSONLD'), value: 'jsonld' },
  { content: t('knowledgeEditor.graphExplorer.exportOntologySHACL'), value: 'shacl' },
]);
const handleOntologyExport = async (data: { value?: string }) => {
  const format = data?.value;
  if (exportingOntology.value || !props.knowledgeBaseId || !format) return;
  exportingOntology.value = true;
  try {
    const url = `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/ontology?format=${encodeURIComponent(format)}`;
    let res = await fetch(url, { headers: getAuthHeaders() });
    if (res.status === 401) {
      try {
        await refreshAccessTokenShared({
          messages: {
            pleaseRelogin: t('error.pleaseRelogin'),
            tokenRefreshFailed: t('error.tokenRefreshFailed'),
          },
        });
        res = await fetch(url, { headers: getAuthHeaders() });
      } catch {
        // refresh failure already redirects to login; surface the original 401 below
      }
    }
    if (!res.ok) {
      const j = await res.json().catch(() => ({}));
      throw new Error(j?.error?.message || `HTTP ${res.status}`);
    }
    const cd = res.headers.get('Content-Disposition') || '';
    const m = cd.match(/filename\*?=UTF-8''(.+)$/) || cd.match(/filename="?([^";]+)"?/);
    const fallbackExt = format === 'jsonld' ? 'jsonld' : 'ttl';
    const fileName = m ? decodeURIComponent(m[1]) : `${props.knowledgeBaseId}-ontology.${fallbackExt}`;
    const blob = await res.blob();
    const blobUrl = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = blobUrl;
    a.download = fileName;
    a.click();
    URL.revokeObjectURL(blobUrl);
    MessagePlugin.success(t('knowledgeEditor.graphExplorer.exportOntologyDone', { name: fileName }));
  } catch (e) {
    MessagePlugin.error((e as { message?: string })?.message || t('knowledgeEditor.graphExplorer.exportOntologyFailed'));
  } finally {
    exportingOntology.value = false;
  }
};
const exportSourceModel = async () => {
  if (exportingSource.value || !props.knowledgeBaseId) return;
  exportingSource.value = true;
  try {
    const sourceUrl = `/api/v1/graph-builder/kbs/${props.knowledgeBaseId}/source-export`;
    const init = {
      method: 'POST',
      headers: getAuthHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ scope: 'draft' }),
    };
    let res = await fetch(sourceUrl, init);
    if (res.status === 401) {
      try {
        await refreshAccessTokenShared({
          messages: {
            pleaseRelogin: t('error.pleaseRelogin'),
            tokenRefreshFailed: t('error.tokenRefreshFailed'),
          },
        });
        res = await fetch(sourceUrl, {
          ...init,
          headers: getAuthHeaders({ 'Content-Type': 'application/json' }),
        });
      } catch {
        // refresh failure already redirects to login; surface the original 401 below
      }
    }
    if (!res.ok) {
      const j = await res.json().catch(() => ({}));
      throw new Error(j?.error?.message || `HTTP ${res.status}`);
    }
    const cd = res.headers.get('Content-Disposition') || '';
    const m = cd.match(/filename\*?=UTF-8''(.+)$/) || cd.match(/filename="?([^";]+)"?/);
    const fileName = m ? decodeURIComponent(m[1]) : `${props.knowledgeBaseId}-source.xlsx`;
    const blob = await res.blob();
    const blobUrl = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = blobUrl;
    a.download = fileName;
    a.click();
    URL.revokeObjectURL(blobUrl);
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

/** ===== 新建节点弹窗（对齐 graph-builder AddNodeModal：必填事前拦截）===== */
const addNodeVisible = ref(false);
const addNodeType = ref('');
const addNodeValues = ref<Record<string, string>>({});
/** 必填字段（name/title 优先排最前；enum 取首项默认值） */
const addNodeRequiredFields = computed<SchemaField[]>(() => {
  const nt = nodeSchemaFields.value[addNodeType.value] ?? [];
  const required = nt.filter(f => f.required);
  return required.sort((a, b) => (a.key === 'name' || a.key === 'title' ? -1 : 0) - (b.key === 'name' || b.key === 'title' ? -1 : 0));
});
const addNodeMissing = computed(() =>
  addNodeRequiredFields.value.some(f =>
    (f.type === 'string' || f.type === 'multiline') && !(addNodeValues.value[f.key] ?? '').trim(),
  ),
);
const openAddNodeModal = (initialType?: string) => {
  addNodeType.value = initialType || nodeTypeDefs.value[0]?.type || 'other';
  addNodeValues.value = {};
  addNodeVisible.value = true;
};
/** 确认创建：必填齐才可点；可选字段取模板 default；properties 合并后建节点+静默保存 */
const confirmAddNode = async () => {
  const type = addNodeType.value;
  if (!type || addNodeMissing.value) return;
  const fields = nodeSchemaFields.value[type] ?? [];
  const newProps: Record<string, unknown> = {};
  // 全部字段先取模板 default
  fields.forEach(f => {
    if (f.default !== undefined && f.default !== null && f.default !== '') newProps[f.key] = f.default;
  });
  // 叠加用户输入（必填+顺带填的可选）
  Object.entries(addNodeValues.value).forEach(([k, v]) => {
    if (String(v).trim()) newProps[k] = String(v).trim();
  });
  const id = nextNodeId(type);
  const name = String(newProps.title || newProps.name || newProps[fields.find(f => f.required)?.key || ''] || id);
  post({ type: 'addNode', node: { id, label: name, title: name, fullLabel: name, nodeType: type, description: String(newProps.description || ''), props: newProps } });
  const doc = graphDoc.value;
  if (doc) {
    doc.nodes.push({ id, type, name, description: String(newProps.description || ''), props: newProps });
  }
  // 选中新节点到编辑面板
  selectedEdge.value = null;
  resetAiReviewState();
  selectedNode.value = { id, name, type, description: String(newProps.description || ''), props: newProps };
  addNodeVisible.value = false;
  dirty.value = true;
  let persisted = false;
  try {
    if (doc && doc.nodes.length) {
      await saveGraphDraft(props.knowledgeBaseId, { nodes: toPlain(doc.nodes), edges: toPlain(doc.edges) });
      dirty.value = false;
      persisted = true;
    }
  } catch (e) { console.error('[GraphExplorer] addNode save failed:', e); }
  MessagePlugin.success(t(persisted ? 'knowledgeEditor.graphExplorer.addNodeCreatedSaved' : 'knowledgeEditor.graphExplorer.addNodeCreated'));
};

const addNodeFromPalette = (pt: PaletteType) => {
  if (!editMode.value) return;
  // 弹表单填必填（对齐 graph-builder AddNodeModal），不再直接落空节点
  openAddNodeModal(pt.type);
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
  default?: unknown;
}
const nodeSchemaFields = ref<Record<string, SchemaField[]>>({});
const edgeSchemaFields = ref<Record<string, SchemaField[]>>({});
/** 对齐 graph-builder templateSchema：类型定义（中文 label + 描述）与阶段分组 */
interface TypeDef { type: string; label: string; description?: string; color?: string }
const nodeTypeDefs = ref<TypeDef[]>([]);
const edgeTypeDefs = ref<TypeDef[]>([]);
/** 边类型端点规则（source_types/target_types，模板库边规则 Tab 用） */
const edgeTypeRules = ref<Record<string, { source: string[]; target: string[] }>>({});
/** 边规则（模板库 Tab3 用）：source_types/target_types 约束可视化 */
const edgeRuleTypes = (edgeType: string): { source: string[]; target: string[] } => {
  const raw = edgeTypeRules.value[edgeType];
  return { source: raw?.source ?? [], target: raw?.target ?? [] };
};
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
        edge_types?: Array<{ type?: string; label?: string; description?: string; fields?: SchemaField[]; source_types?: string[]; target_types?: string[]; style?: { color?: string } }>;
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
    const rules: Record<string, { source: string[]; target: string[] }> = {};
    for (const et of res?.data?.edge_types ?? []) {
      if (et.type) {
        es[et.type] = (et.fields ?? []).filter(f => f && f.key);
        eDefs.push({ type: et.type, label: et.label || et.type, description: et.description, color: et.style?.color });
        rules[et.type] = { source: et.source_types ?? [], target: et.target_types ?? [] };
      }
    }
    edgeSchemaFields.value = es;
    edgeTypeDefs.value = eDefs;
    edgeTypeRules.value = rules;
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
  const merged = { ...(e.props || {}) };
  if (field.type === 'tags') {
    merged[field.key] = raw.split(/[,\uff0c]/).map(s => s.trim()).filter(Boolean);
  } else if (field.key === 'scenes') {
    // scenes 保持 JSON 字符串存储（与模板 multiline 定义、上游校验口径一致）
    merged[field.key] = raw;
  } else if (field.type === 'multiline' && field.key === 'observability') {
    try { merged[field.key] = raw ? JSON.parse(raw) : undefined; } catch { merged[field.key] = raw; }
  } else {
    merged[field.key] = raw;
  }
  e.props = merged;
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
onMounted(() => {
  if (isNative.value) return;
  loadTemplateLayout();
  loadTemplateEdgeTypes();
  loadTemplateSchemas();
});

/** 节点类型配色（侧栏统计/调色板共用） */
const nodeTypeColors = computed<Record<string, string>>(() => {
  const out: Record<string, string> = {};
  for (const n of graphDoc.value?.nodes ?? []) {
    const t = n.type || 'other';
    if (!(t in out)) out[t] = nodeColor(t);
  }
  return out;
});


defineExpose({ reload: loadGraph, focusNode, locateInCanvas, locateEdgeInCanvas });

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
const kbDocuments = ref<Array<{ id: string; name: string; parseStatus?: string }>>([]);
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
const publishingFromDrawer = ref(false);
const publishedFromDrawer = ref(false);
const publishDrawerMsg = ref('');
let buildTimer: ReturnType<typeof setInterval> | null = null;
// 真实构建失败时的错误详情，展示在构建抽屉里（不再伪装成成功）
const buildError = ref('');

/* ---------- 抽取前文档分诊（document-triage）----------
 * 上游 triage 端点要的是文档正文 text，但建图抽屉只有 doc id；Go 层
 * DocumentTriageKB 是纯透传（只补 asset，不代取正文）。所以正文由前端经
 * WeKnora 自己的 /api/v1/chunks/:id 拉解析后的分片拼接而成。
 *
 * 两点如实标注（也写进了 UI 文案）：
 * 1) profile（字数/乱码率/表格占比）基于**解析后的分片**而非原始文档，且为
 *    避免为一次健康检查拉取超大正文，只取前 TRIAGE_MAX_PAGES 页；"过短/乱码/
 *    离题"这类判断在样本上依然成立（前几页都不短 → 文档不短）。
 * 2) 分诊只提示、不拦截建图：relevance 是 fail-open（上游 LLM 不可用时为
 *    null），若据此自动 disable「开始生成」，会把一次 graph-builder 故障误判
 *    成"文档不相关"。是否采纳建议由用户决定。
 */
const TRIAGE_MAX_PAGES = 4; // 每页 25 分片 → 最多取前 100 分片做健康检查
const TRIAGE_MAX_CHARS = 60000; // 拼接正文上限，避免请求体过大

interface TriageEntry {
  docId: string;
  docName: string;
  running: boolean;
  result: TriageResult | null;
  error: string;
}

const triageRunning = ref(false);
const triageEntries = ref<TriageEntry[]>([]);

// 拉一个文档解析后的正文：取前若干页分片拼接，超长截断。
const fetchDocText = async (docId: string): Promise<string> => {
  const parts: string[] = [];
  for (let page = 1; page <= TRIAGE_MAX_PAGES; page += 1) {
    const res: any = await getKnowledgeDetailsCon(docId, page);
    if (!res?.success || !Array.isArray(res?.data)) break;
    const items = res.data as Array<{ content?: string }>;
    if (items.length === 0) break;
    for (const it of items) {
      if (it?.content) parts.push(String(it.content));
    }
    if (parts.join('\n').length >= TRIAGE_MAX_CHARS) break;
    if (items.length < 25) break; // 尾页（page_size=25）
  }
  return parts.join('\n').slice(0, TRIAGE_MAX_CHARS);
};

const runTriage = async () => {
  if (selectedDocIds.value.length === 0) {
    MessagePlugin.warning(t('knowledgeEditor.graphExplorer.needDocs'));
    return;
  }
  if (!gbConnected.value) {
    MessagePlugin.error(t('knowledgeEditor.graphExplorer.serviceUnavailable'));
    return;
  }
  const chosen = kbDocuments.value.filter(d => selectedDocIds.value.includes(d.id));
  triageEntries.value = chosen.map(d => ({
    docId: d.id, docName: d.name, running: true, result: null, error: '',
  }));
  triageRunning.value = true;
  // 逐个分诊：建图一般只选少量文档，串行避免一次性打爆上游与本地拼接。
  for (let i = 0; i < triageEntries.value.length; i += 1) {
    const entry = triageEntries.value[i];
    try {
      const text = await fetchDocText(entry.docId);
      if (!text.trim()) {
        entry.error = t('knowledgeEditor.graphExplorer.triageNoText');
      } else {
        entry.result = await triageDocument(props.knowledgeBaseId, text);
      }
    } catch (e) {
      entry.error = (e as { message?: string })?.message || String(e);
    } finally {
      entry.running = false;
    }
  }
  triageRunning.value = false;
};

// 比率 → 百分比串；非有限数（上游未给）显示占位符而非 0%。
const triageRatio = (r: number | undefined): string =>
  (typeof r === 'number' && Number.isFinite(r) ? `${Math.round(r * 100)}%` : '—');

// 抽取耗时预估 → 可读串。<60s 显示秒，否则显示分（向上取整，保守口径）。
const triageDuration = (s: number | undefined): string => {
  if (typeof s !== 'number' || !Number.isFinite(s)) return '—';
  if (s < 60) return `${Math.round(s)}s`;
  return `${Math.ceil(s / 60)}min`;
};

// 改选文档后旧分诊结果就过期了：清空，避免挂着与当前选择不符的报告误导用户。
// （runTriage 不改 selectedDocIds，所以不会误清正在跑的那一轮。）
watch(selectedDocIds, () => { triageEntries.value = []; });


const shortTemplateName = (tpl: GraphTemplate) => (tpl.name || tpl.key).replace(/[（(][^）)]*[）)]\s*$/, '').trim();
const templateDesc = (tpl: GraphTemplate) => tpl.description || '';

// 是否已建图：仅用于首次打开抽屉时对齐画布配色，不再锁定模板选择。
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
  } catch {
    // 资产模板拉取失败：保持模板列表默认选中，配色走 TYPE_COLORS 回退
  }
};

let assetTemplateAligned = false;

const openBuildDrawer = async () => {
  buildDrawerVisible.value = true;
  buildParseRetryCount = 0;
  if (buildStage.value === 0 && kbDocuments.value.length === 0) {
    docsLoading.value = true;
    try {
      const res: any = await listKnowledgeFiles(props.knowledgeBaseId, { page: 1, page_size: 100 });
      const items: any[] = res?.data || [];
      kbDocuments.value = items.map(k => ({
        id: k.id,
        name: k.file_name || k.title || k.name || k.id,
        parseStatus: k.parse_status,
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

const buildStageMessage = ref('');
const buildPhaseText = computed(() => {
  // 异步链路：后端给的真实阶段文案优先，避免"假进度条 + 固定阶段"误导用户。
  if (buildStageMessage.value) return buildStageMessage.value;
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

// 保留文档管理入口，但 tab 必须用页面认可的 'documents'（旧值 'docs' 不生效）。
const goUploadDocs = () => {
  router.push({ path: `/platform/knowledge-bases/${props.knowledgeBaseId}`, query: { tab: 'documents' } });
  buildDrawerVisible.value = false;
};

/* ---------- 抽屉内直连上传：选文件 → 全局上传队列 → 文档列表刷新 → 自动勾选 ---------- */
const docParsingStates = new Set(['pending', 'processing', 'parsing', 'queued', 'uploading']);
const docParsed = (d: { parseStatus?: string }) =>
  !d.parseStatus || !docParsingStates.has(String(d.parseStatus).toLowerCase());
const selectedDocsReady = computed(() => {
  if (uploading.value) return false;
  const chosen = kbDocuments.value.filter(d => selectedDocIds.value.includes(d.id));
  return chosen.length > 0 && chosen.every(docParsed);
});
const docsParsing = computed(() => uploading.value || kbDocuments.value.some(d => selectedDocIds.value.includes(d.id) && !docParsed(d)));
let buildParseRetryCount = 0;
let buildParseRetryPending = false;
const buildFileInputRef = ref<HTMLInputElement | null>(null);
const uploading = ref(false);
const uploadTasksStore = useUploadTasksStore();
let uploadPollTimer: ReturnType<typeof setInterval> | null = null;

const pickUploadFiles = () => {
  buildFileInputRef.value?.click();
};

const refreshBuildDocs = async () => {
  try {
    const res: any = await listKnowledgeFiles(props.knowledgeBaseId, { page: 1, page_size: 100 });
    const items: any[] = res?.data || [];
    kbDocuments.value = items.map(k => ({
      id: k.id,
      name: k.file_name || k.title || k.name || k.id,
      parseStatus: k.parse_status,
    }));
  } catch {
    // 保留当前列表，下一轮轮询重试
  }
};

const onBuildFilesPicked = (event: Event) => {
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files || []);
  input.value = '';
  if (files.length === 0) return;
  const beforeIds = new Set(kbDocuments.value.map(d => d.id));
  uploadTasksStore.enqueue({
    kbId: props.knowledgeBaseId,
    kbName: '',
    targetFolder: ROOT_FOLDER_PATH,
    uploads: files.map(file => ({
      file,
      fileName: buildUploadFileName(file, ROOT_FOLDER_PATH) || file.name,
    })),
  });
  uploading.value = true;
  // 兜底轮询：上传队列的 list-refresh 事件可能因页面切换丢失，这里直接观察列表变化。
  if (uploadPollTimer) clearInterval(uploadPollTimer);
  let ticks = 0;
  uploadPollTimer = setInterval(async () => {
    ticks += 1;
    await refreshBuildDocs();
    const added = kbDocuments.value.filter(d => !beforeIds.has(d.id));
    const allParsed = added.length > 0 && added.every(docParsed);
    // 队列已结算但没有新文档：重复文件(duplicate_file)、失败或取消都会走这里。
    // 不能傻等 48 ticks 兜底，否则同名重传会把「开始生成」锁死两分钟。
    const q = uploadTasksStore.summary;
    const queueSettled = q && q.stage === 'done'
      && q.waiting === 0 && q.uploading === 0 && q.parsing === 0;
    const noNewDocs = queueSettled && added.length === 0;
    if (allParsed || noNewDocs || ticks >= 48) {
      if (uploadPollTimer) clearInterval(uploadPollTimer);
      uploadPollTimer = null;
      uploading.value = false;
      if (allParsed) MessagePlugin.success(t('knowledgeEditor.graphExplorer.uploadSuccess'));
    }
  }, 2500);
};

const onKnowledgeUploaded = (event: Event) => {
  const detail = (event as CustomEvent).detail;
  if (detail?.kbId && detail.kbId !== props.knowledgeBaseId) return;
  void refreshBuildDocs();
};
const startBuild = () => {
  if (selectedDocIds.value.length === 0 || !selectedTemplateId.value) {
    MessagePlugin.warning(t(selectedDocIds.value.length === 0 && kbDocuments.value.length === 0
      ? 'knowledgeEditor.graphExplorer.needUploadFirst'
      : 'knowledgeEditor.graphExplorer.needDocs'));
    return;
  }
  buildStage.value = 1;
  buildPercent.value = 0;
  realBuildOk.value = false;
  buildError.value = '';
  publishingFromDrawer.value = false;
  publishedFromDrawer.value = false;
  publishDrawerMsg.value = '';
  if (!gbConnected.value) {
    if (demoEnabled) {
      simulateMockBuild();
      return;
    }
    buildStage.value = 0;
    MessagePlugin.error(t('knowledgeEditor.graphExplorer.serviceUnavailable'));
    return;
  }
  // 异步链路：提交后立即拿 task_id，后台跑 LLM 抽取；前端轮询真实阶段进度。
  // 请求 ctx 返回后会被取消，所以后端用 detached context，这里只负责轮询展示。
  realBuildPending.value = true;
  buildStageMessage.value = '';
  const startedAt = Date.now();
  if (buildTimer) clearInterval(buildTimer);

  const applyBuildResult = (result: GraphBuildResult) => {
    if (buildTimer) clearInterval(buildTimer);
    buildTimer = null;
    realBuildPending.value = false;
    buildStageMessage.value = '';
    realBuildOk.value = true;
    buildPercent.value = 100;
    buildReport.value = {
      entities: result.entity_count,
      relations: result.relation_count,
      groups: [],
      version: result.version_hint,
    };
    buildVersion.value = registerRealBuild(result.version_hint, result.entity_count, result.relation_count);
    // 部分构建（文档截断/跳过）要在完成页常驻提示，不能被 toast 一闪而过覆盖。
    if (result.truncated || (result.skipped_documents ?? 0) > 0) {
      buildError.value = t('knowledgeEditor.graphExplorer.buildTruncated', {
        docs: result.skipped_documents ?? 0,
      });
      MessagePlugin.warning(buildError.value);
    }
    buildStage.value = 2;
  };

  void (async () => {
    const started = await startBuildAsync(
      props.knowledgeBaseId, selectedDocIds.value, selectedTemplateId.value,
    );
    const taskId = started.task_id;
    const POLL_EVERY = 2000;
    const MAX_WAIT_MS = 10 * 60 * 1000;
    while (Date.now() - startedAt < MAX_WAIT_MS) {
      await new Promise(r => setTimeout(r, POLL_EVERY));
      const state = await pollBuildTask(props.knowledgeBaseId, taskId);
      if (state.status === 'running') {
        buildPercent.value = typeof state.progress === 'number' ? state.progress : buildPercent.value;
        // 把后端英文阶段文案映射成中文短标签，避免内部黑话直接露给用户。
        const stageMap: Record<string, string> = {
          queued: 'knowledgeEditor.graphExplorer.buildingQueued',
          loading: 'knowledgeEditor.graphExplorer.buildingLoading',
          parsing: 'knowledgeEditor.graphExplorer.buildingParse',
          extracting: 'knowledgeEditor.graphExplorer.buildingExtract',
          saving: 'knowledgeEditor.graphExplorer.buildingPersistReal',
        };
        if (stageMap[state.stage]) {
          buildStageMessage.value = t(stageMap[state.stage]);
        } else if (state.message) {
          buildStageMessage.value = state.message;
        }
        continue;
      }
      if (state.status === 'done') {
        if (state.result) applyBuildResult(state.result);
        else throw new Error('build task done without result');
        return;
      }
      // failed：把后端错误原文抛出，交给下方 catch 做友好化。
      throw new Error(state.error || 'build task failed');
    }
    throw new Error('build task timed out after 10 minutes');
  })()
    .catch(error => {
      if (buildTimer) clearInterval(buildTimer);
      buildTimer = null;
      realBuildPending.value = false;
      buildPercent.value = 0;
      const detail = (error as { message?: string })?.message || String(error);
      const noChunks = /no text chunks/i.test(detail);
      const shrinkGuard = /DRAFT_SHRINK_GUARD|规模骤减/i.test(detail);
      const friendly = noChunks
        ? t('knowledgeEditor.graphExplorer.buildNoChunks')
        : shrinkGuard ? t('knowledgeEditor.graphExplorer.buildShrinkGuard') : detail;
      const message = `${t('knowledgeEditor.graphExplorer.buildFailed')}${friendly ? `: ${friendly}` : ''}`;
      // 文档刚上传、分片尚未生成：等后端解析完成后自动重试一次，不把英文内部错误甩给用户。
      if (noChunks && buildParseRetryCount < 1 && !buildParseRetryPending) {
        buildParseRetryCount += 1;
        buildParseRetryPending = true;
        buildError.value = t('knowledgeEditor.graphExplorer.buildWaitingParse');
        buildStage.value = 0;
        void (async () => {
          for (let i = 0; i < 24; i += 1) {
            await new Promise(r => setTimeout(r, 3000));
            await refreshBuildDocs();
            const chosen = kbDocuments.value.filter(d => selectedDocIds.value.includes(d.id));
            if (chosen.length > 0 && chosen.every(docParsed)) break;
          }
          buildParseRetryPending = false;
          if (buildStage.value === 0 && buildDrawerVisible.value) startBuild();
        })();
        return;
      }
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

const publishFromDrawer = async () => {
  if (!realBuildOk.value || publishingFromDrawer.value || publishedFromDrawer.value) return;
  publishingFromDrawer.value = true;
  publishDrawerMsg.value = '';
  try {
    const result = await publishGraphVersion(props.knowledgeBaseId, buildVersion.value?.version);
    const ver = result.version || buildVersion.value?.version || '';
    let status = String(result.deploy_status || 'done');
    let deployError = String(result.deploy_error || '');
    const markDone = () => {
      publishedFromDrawer.value = true;
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishDoneMsg', { version: ver });
      if (buildVersion.value) buildVersion.value.status = 'published';
      MessagePlugin.success(publishDrawerMsg.value);
    };
    const markFailed = () => {
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishDeployFailed')
        + (deployError ? `: ${deployError}` : '');
      MessagePlugin.error(publishDrawerMsg.value);
    };
    // 部署仍在进行：有 deploy_id 就轮询到终态，不再只弹一句"部署中"让用户干等。
    if (status !== 'done' && status !== 'failed' && result.deploy_id) {
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishPendingMsg', { status });
      MessagePlugin.warning(publishDrawerMsg.value);
      for (let i = 0; i < 45 && status !== 'done' && status !== 'failed'; i += 1) {
        await new Promise(r => setTimeout(r, 2000));
        const p = await pollDeployStatus(props.knowledgeBaseId, result.deploy_id);
        status = String(p.status || status);
        if (p.error) deployError = String(p.error);
      }
    }
    if (status === 'done') markDone();
    else if (status === 'failed') markFailed();
    else {
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishPendingMsg', { status });
      MessagePlugin.warning(publishDrawerMsg.value);
    }
  } catch (err: any) {
    const details = err?.error?.details || err?.details;
    const blockers = details?.blockers;
    if (Array.isArray(blockers) && blockers.length > 0) {
      const summary = blockers.map((b: any) => {
        const rules = (b?.topRules || []).map((r: any) =>
          `${r?.rule || ''}${r?.count ? `×${r.count}` : ''}`).filter(Boolean).join('、');
        return rules || b?.message || '';
      }).filter(Boolean).join('；');
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishGateBlocked',
        { blockers: summary.slice(0, 200) || '—' });
    } else {
      const detail = String(err?.message || err?.error?.message || '').slice(0, 200);
      publishDrawerMsg.value = t('knowledgeEditor.graphExplorer.publishFailed', { error: detail || '—' });
    }
    MessagePlugin.error(publishDrawerMsg.value);
  } finally {
    publishingFromDrawer.value = false;
  }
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
onMounted(() => {
  window.addEventListener('knowledgeFileUploaded', onKnowledgeUploaded);
  themeMedia.addEventListener('change', onSystemThemeChange);
});

onUnmounted(() => {
  if (buildTimer) clearInterval(buildTimer);
  if (uploadPollTimer) clearInterval(uploadPollTimer);
  uploadPollTimer = null;
  window.removeEventListener('knowledgeFileUploaded', onKnowledgeUploaded);
  themeMedia.removeEventListener('change', onSystemThemeChange);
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
  flex-wrap: wrap;
  gap: 6px 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--td-component-stroke);
  background: var(--td-bg-color-container);
  min-width: 0;
}
.graph-explorer__toolbar-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  min-width: 0;
  position: relative;
}
.graph-explorer__toolbar-group--view {
  flex: 0 1 auto;
}
.graph-explorer__toolbar-group--status {
  margin-left: auto;
}
.graph-explorer__toolbar-group--actions {
  gap: 2px;
}
.graph-explorer__toolbar-group + .graph-explorer__toolbar-group {
  padding-left: 10px;
}
.graph-explorer__toolbar-group + .graph-explorer__toolbar-group::before {
  content: '';
  position: absolute;
  left: 0;
  top: 5px;
  bottom: 5px;
  width: 1px;
  background: var(--td-component-stroke);
}
.graph-explorer__toolbar-group > * {
  flex-shrink: 0;
}
.graph-explorer__search {
  flex: 0 1 220px;
  min-width: 120px;
}
.graph-explorer__stat {
  padding: 0 2px;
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

.graph-explorer__main {
  position: relative;
  flex: 1;
  display: grid;
  grid-template-columns: clamp(160px, 16vw, 220px) minmax(0, 1fr) clamp(280px, 24vw, 360px);
  min-height: 0;
  min-width: 0;
  gap: 12px;
  padding: 0 16px 16px;
}
.graph-explorer__main.is-editing {
  grid-template-columns: 72px minmax(0, 1fr) clamp(280px, 24vw, 360px);
}
.graph-explorer__main.is-sidebar-hidden {
  grid-template-columns: clamp(160px, 16vw, 220px) minmax(0, 1fr);
}
.graph-explorer__main.is-sidebar-hidden.is-editing {
  grid-template-columns: 72px minmax(0, 1fr);
}
.graph-explorer__main.is-sidebar-hidden .graph-explorer__sidebar {
  display: none;
}
/* 右侧栏只保留一个滚动容器：此前每个 panel 各自 overflow-y:auto + 侧栏也滚，
   形成嵌套滚动；再叠加 detail-head 的 top:-12px 负吸顶，滚动时标题会盖到
   统计卡片上，视觉上就是「功能卡片和内容重叠」。 */
.graph-explorer__sidebar {
  flex: none;
  width: auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
  overflow-y: auto;
  overflow-x: hidden;
  min-height: 0;
  padding-bottom: 6px;
  scrollbar-width: thin;
}
@media (max-width: 1180px) {
  .graph-explorer__main {
    grid-template-columns: clamp(140px, 15vw, 180px) minmax(0, 1fr) clamp(250px, 26vw, 300px);
    gap: 10px;
    padding: 0 10px 10px;
  }
  .graph-explorer__main.is-editing {
    grid-template-columns: 64px minmax(0, 1fr) clamp(250px, 26vw, 300px);
  }
  .graph-explorer__main.is-sidebar-hidden {
    grid-template-columns: clamp(140px, 15vw, 180px) minmax(0, 1fr);
  }
  .graph-explorer__main.is-sidebar-hidden.is-editing {
    grid-template-columns: 64px minmax(0, 1fr);
  }
  .graph-explorer__panel {
    padding: 12px 14px;
  }
}
@media (max-width: 1024px) {
  .graph-explorer__main,
  .graph-explorer__main.is-editing,
  .graph-explorer__main.is-sidebar-hidden,
  .graph-explorer__main.is-sidebar-hidden.is-editing {
    grid-template-columns: clamp(132px, 18vw, 160px) minmax(0, 1fr);
  }
  .graph-explorer__main.is-editing,
  .graph-explorer__main.is-sidebar-hidden.is-editing {
    grid-template-columns: 64px minmax(0, 1fr);
  }
  /* 窄屏右侧栏改为覆盖式面板，画布保持完整宽度 */
  .graph-explorer__sidebar {
    position: absolute;
    top: 8px;
    right: 10px;
    bottom: 10px;
    width: min(320px, calc(100% - 20px));
    z-index: 8;
    padding: 0;
    border-radius: var(--app-radius-md, 10px);
    background: var(--td-bg-color-container);
    box-shadow: var(--td-shadow-2);
  }
  .graph-explorer__main.is-sidebar-hidden .graph-explorer__sidebar {
    display: none;
  }
}
@media (prefers-reduced-motion: reduce) {
  .graph-explorer *,
  .graph-explorer *::before,
  .graph-explorer *::after {
    transition-duration: 0.01ms !important;
    animation-duration: 0.01ms !important;
    animation-iteration-count: 1 !important;
    scroll-behavior: auto !important;
  }
}
/* 右侧栏视图切换：属性详情 / 概览（分段控件，选中态浮起为白卡片） */
.graph-explorer__inspector-tabs {
  flex: 0 0 auto;
  display: flex;
  gap: 2px;
  padding: 3px;
  background: var(--td-bg-color-component);
  border-radius: var(--app-radius-md, 8px);
}
.graph-explorer__inspector-tab {
  flex: 1 1 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 30px;
  padding: 0 8px;
  border: none;
  border-radius: var(--app-radius-sm, 6px);
  background: transparent;
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-sm);
  font-weight: 500;
  cursor: pointer;
  transition: background var(--app-motion-fast) ease, color var(--app-motion-fast) ease, box-shadow var(--app-motion-fast) ease;
}
.graph-explorer__inspector-tab:hover {
  color: var(--td-text-color-primary);
}
.graph-explorer__inspector-tab.is-active {
  background: var(--td-bg-color-container);
  color: var(--td-text-color-primary);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.08);
}
.graph-explorer__inspector-tab-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--td-brand-color);
  opacity: 0;
  transition: opacity var(--app-motion-fast) ease;
}
.graph-explorer__inspector-tab-dot.is-on {
  opacity: 1;
}
.graph-explorer__panel {
  flex: 0 0 auto;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  padding: 14px 16px;
  background: var(--td-bg-color-container);
  min-width: 0;
  overflow: visible;
}
.graph-explorer__panel--detail {
  /* 详情随内容自然增高，由侧栏统一滚动，不再自己抢高度 */
  flex: 0 0 auto;
  padding: 12px 14px;
}
.graph-explorer__panel--empty {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 80px;
}
/* 属性详情空态：图标 + 标题 + 说明 + 操作提示（对齐 graph-builder PropertyPanel 空态） */
.graph-explorer__detail-empty {
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 6px;
  padding: 34px 18px;
}
.graph-explorer__detail-empty-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  margin-bottom: 2px;
  border-radius: var(--app-radius-lg);
  background: var(--td-bg-color-component);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__detail-empty-title {
  margin: 0;
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-secondary);
}
.graph-explorer__detail-empty-desc {
  margin: 0;
  max-width: 240px;
  font-size: var(--app-text-sm);
  line-height: 1.6;
  color: var(--td-text-color-placeholder);
}
.graph-explorer__detail-empty-tips {
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: var(--app-text-xs);
  line-height: 1.6;
  color: var(--td-text-color-secondary);
}
.graph-explorer__detail-empty-tips li::before {
  content: '·';
  margin-right: 6px;
  color: var(--td-brand-color);
  font-weight: 700;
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
  transition: color var(--app-motion-instant) ease, border-color var(--app-motion-instant) ease, background var(--app-motion-instant) ease;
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
  transition: background var(--app-motion-instant) ease;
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
  border-radius: var(--td-radius-default);
  background: var(--td-bg-color-secondarycontainer);
  overflow: hidden;
}
.graph-explorer__score-dim-fill {
  height: 100%;
  border-radius: var(--td-radius-default);
  transition: width var(--app-motion-slow) ease;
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
  border-radius: var(--td-radius-small);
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
  border-radius: var(--td-radius-default);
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
/* 详情元信息条：ID（等宽）/ 角色 / 关联数，轻量分隔线收束头部（graph-builder ID 行同款） */
.graph-explorer__detail-id {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  padding: 0;
  margin: 0 0 8px;
  border-bottom: 0;
  font-size: var(--app-text-xs);
  line-height: 1.4;
  color: var(--td-text-color-placeholder);
  overflow-wrap: anywhere;
}
.graph-explorer__detail-id-tag {
  flex-shrink: 0;
  padding: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--app-text-xs);
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: 0.02em;
  color: var(--td-text-color-placeholder);
  border: 0;
  border-radius: 0;
}
.graph-explorer__detail-id-code {
  flex: 0 1 auto;
  min-width: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.graph-explorer__detail-id-role {
  flex-shrink: 0;
  padding: 0 0 0 8px;
  font-size: var(--app-text-xs);
  line-height: 1.4;
  color: var(--td-text-color-secondary);
  background: transparent;
  border-left: 1px solid var(--td-component-stroke);
  border-radius: 0;
}
.graph-explorer__detail-id-count {
  margin-left: auto;
  flex-shrink: 0;
  color: var(--td-text-color-placeholder);
  font-variant-numeric: tabular-nums;
}
.graph-explorer__detail-typedesc {
  margin: 0 0 12px;
  padding: 0 0 0 8px;
  font-size: var(--app-text-sm);
  line-height: 1.6;
  color: var(--td-text-color-secondary);
  border-left: 2px solid var(--td-component-stroke);
}
.graph-explorer__detail-row.is-empty .graph-explorer__detail-value {
  color: var(--td-text-color-placeholder);
  font-style: italic;
}
.graph-explorer__detail-group {
  margin: 0;
  border: 0;
  border-top: 0;
  border-radius: 0;
  overflow: visible;
  background: transparent;
}
.graph-explorer__detail-group-title {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  font-size: var(--app-text-sm);
  font-weight: 600;
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-secondarycontainer);
  border-radius: var(--app-radius-xs);
  cursor: pointer;
  list-style: none;
  user-select: none;
  transition: background var(--app-motion-fast) ease;
  &::before {
    content: '';
    width: 4px; height: 4px;
    flex-shrink: 0;
    border-right: 1.5px solid currentColor;
    border-bottom: 1.5px solid currentColor;
    transform: rotate(45deg);
    opacity: 0.55;
    transition: transform var(--app-motion-base) ease;
  }
  &:hover { background: var(--td-bg-color-container-hover); }
}
.graph-explorer__detail-group[open] > .graph-explorer__detail-group-title {
  margin-bottom: 8px;
}
.graph-explorer__detail-group[open] > .graph-explorer__detail-group-title::before {
  transform: rotate(-135deg);
}
.graph-explorer__detail-group-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 6px;
  font-size: var(--app-text-2xs);
  font-weight: 500;
  line-height: 1;
  color: var(--td-text-color-placeholder);
  background: transparent;
  border-radius: var(--app-radius-pill);
  font-variant-numeric: tabular-nums;
  font-weight: 400;
}
.graph-explorer__detail-group .graph-explorer__detail-props {
  padding: 0 2px 12px;
}
.graph-explorer__raw {
  margin-top: 0;
}
/* ===== 新建节点弹窗 ===== */
.graph-explorer__addnode {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.graph-explorer__addnode-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.graph-explorer__addnode-label {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  em { color: var(--td-error-color); font-style: normal; margin-left: 1px; }
}
.graph-explorer__addnode-hint {
  margin: 4px 0 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
}
/* ===== 右键菜单（画布 oncontext → contextMenu 消息）===== */
.graph-explorer__ctx-menu {
  position: fixed;
  z-index: 3000;
  min-width: 168px;
  padding: 4px;
  background: var(--td-bg-color-container);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md, 6px);
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.12);
  display: flex;
  flex-direction: column;
}
.graph-explorer__ctx-item {
  border: 0;
  background: transparent;
  text-align: left;
  padding: 7px 10px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  border-radius: var(--app-radius-xs);
  cursor: pointer;
  white-space: nowrap;
  &:hover:not(:disabled) { background: var(--td-bg-color-secondarycontainer); }
  &:disabled { color: var(--td-text-color-disabled); cursor: not-allowed; }
}
/* ===== 模板库抽屉 ===== */
.graph-explorer__tpl-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.graph-explorer__tpl-empty {
  margin: 24px 0;
  text-align: center;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__tpl-card {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-md);
  background: var(--td-bg-color-container);
}
.graph-explorer__tpl-card--rule { border-left: 3px solid var(--td-brand-color); }
.graph-explorer__tpl-info {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.graph-explorer__tpl-name {
  font-size: var(--app-text-sm);
  font-weight: 500;
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  display: flex;
  align-items: center;
  gap: 6px;
}
.graph-explorer__tpl-meta {
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-secondary);
  display: flex;
  align-items: center;
  gap: 6px;
}
.graph-explorer__raw-pre {
  margin: 0 2px 10px;
  padding: 10px 10px;
  max-height: 220px;
  overflow: auto;
  font-size: var(--app-text-xs);
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-page);
  border-radius: var(--app-radius-sm);
}
.graph-explorer__neighbors {
  margin-top: 14px;
  padding-top: 10px;
  border-top: 1px solid var(--td-component-stroke);
}
.graph-explorer__neighbors-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 4px;
}
.graph-explorer__neighbors-head .graph-explorer__detail-props-title {
  margin: 0;
}
.graph-explorer__neighbors-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 6px;
  font-size: var(--app-text-2xs);
  font-weight: 500;
  line-height: 1;
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-component);
  border-radius: var(--app-radius-pill);
  font-variant-numeric: tabular-nums;
}
.graph-explorer__neighbor-row {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 5px 6px;
  margin: 0;
  border: 0;
  background: transparent;
  border-radius: var(--app-radius-sm);
  cursor: pointer;
  text-align: left;
  font-size: var(--app-text-sm);
  line-height: 1.5;
  transition: background var(--app-motion-instant) ease;
  &:hover { background: var(--td-bg-color-container-hover); }
}
.graph-explorer__neighbor-arrow {
  color: var(--td-text-color-placeholder);
  flex-shrink: 0;
  width: 12px;
  text-align: center;
  font-size: var(--app-text-xs);
}
.graph-explorer__neighbor-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--td-text-color-primary);
}
.graph-explorer__neighbor-type {
  flex-shrink: 0;
  max-width: 45%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 1px 6px;
  font-size: var(--app-text-2xs);
  line-height: 16px;
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-component);
  border-radius: var(--app-radius-pill);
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
  margin-top: 10px;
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
  border-radius: var(--app-radius-xs);
  font-size: var(--app-text-xs);
  line-height: 1.5;
  color: var(--td-success-color);
}
/* 详情底部操作区：同排轻量按钮（上游取证 / AI 审核） */
.graph-explorer__detail-actions {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--td-component-stroke);
}
.graph-explorer__detail-actions--single {
  grid-template-columns: 1fr;
}
.graph-explorer__detail-actions > * {
  min-width: 0;
}
.graph-explorer__detail-action-btn {
  width: 100%;
  font-size: var(--app-text-xs);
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
  flex: none;
  width: auto;
  min-width: 0;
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
  transition: border-color var(--app-motion-fast);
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
  background:
    radial-gradient(circle at 1px 1px, var(--td-border-level-1-color) 1px, transparent 0) 0 0 / 22px 22px;
}

.graph-explorer__frame {
  width: 100%;
  height: 100%;
  border: none;
  display: block;
}

.graph-explorer__canvas-badge {
  position: absolute;
  left: 12px;
  bottom: 12px;
  z-index: 4;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: var(--app-radius-pill);
  border: 1px solid var(--td-border-level-1-color);
  background: var(--td-bg-color-container);
  box-shadow: 0 2px 8px rgb(0 0 0 / 6%);
  color: var(--td-text-color-primary);
  font-size: var(--app-text-sm);
  font-weight: 600;
  opacity: 0.94;
  pointer-events: none;

  .t-icon {
    color: var(--td-brand-color);
  }
}

.graph-explorer__canvas-hints {
  position: absolute;
  right: 12px;
  bottom: 12px;
  z-index: 4;
  display: inline-flex;
  align-items: center;
  gap: 10px;
  height: 28px;
  padding: 0 10px;
  border-radius: var(--app-radius-pill);
  border: 1px solid var(--td-border-level-1-color);
  background: var(--td-bg-color-container);
  box-shadow: 0 2px 8px rgb(0 0 0 / 6%);
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-xs);
  opacity: 0.94;
  pointer-events: none;

  span + span::before {
    content: '·';
    margin-right: 10px;
    color: var(--td-text-color-secondary);
  }
}

@media (max-width: 900px) {
  .graph-explorer__canvas-hints {
    display: none;
  }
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
  font-size: var(--app-text-md);
}

.graph-explorer__load-error.is-empty-state {
  background:
    radial-gradient(circle at 50% 38%, rgb(7 192 202 / 8%), transparent 55%),
    var(--td-bg-color-container);
}

.graph-explorer__empty-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 64px;
  height: 64px;
  margin-bottom: 4px;
  border-radius: 50%;
  border: 1px dashed var(--td-brand-color-3);
  background: var(--td-brand-color-1);
  color: var(--td-brand-color);
}

.graph-explorer__empty-title {
  margin: 0;
  font-size: var(--app-text-lg);
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__empty-actions {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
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

/* 属性详情头部（对齐 graph-builder PropertyPanel：小标 → 标题+类型 → ID 元信息） */
.graph-explorer__detail-top {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 8px;
  margin-bottom: 4px;
}
.graph-explorer__detail-kicker {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--app-text-md);
  font-weight: 600;
  letter-spacing: 0;
  color: var(--td-text-color-primary);
}
.graph-explorer__detail-type-tag {
  flex-shrink: 0;
  margin: 0;
}
.graph-explorer__detail-kicker-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.graph-explorer__detail-kicker-line {
  width: 12px;
  height: 3px;
  border-radius: var(--app-radius-xs);
  flex-shrink: 0;
}
.graph-explorer__detail-title-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-bottom: 6px;
}
.graph-explorer__detail-title-row .graph-explorer__detail-name {
  flex: 1;
  min-width: 0;
  font-size: var(--app-text-lg);
  font-weight: 600;
  line-height: 1.4;
  white-space: normal;
  word-break: break-word;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.graph-explorer__detail-title-row .t-tag {
  flex-shrink: 0;
  margin-top: 3px;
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
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  margin-top: -3px;
  margin-right: -4px;
  padding: 0;
  border-radius: var(--app-radius-sm);
  transition: background var(--app-motion-fast) ease, color var(--app-motion-fast) ease;

  &:hover {
    color: var(--td-text-color-primary);
    background: var(--td-bg-color-container-hover);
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
  margin-top: 10px;
}
.graph-explorer__edit-field-group {
  margin-bottom: 10px;
}
.graph-explorer__edit-field-label {
  margin: 0 0 3px;
  font-size: var(--app-text-xs);
  font-weight: 500;
  line-height: 18px;
  color: var(--td-text-color-secondary);
}
.graph-explorer__edit-required {
  color: var(--td-error-color);
  font-style: normal;
  margin-left: 2px;
}
.graph-explorer__edit-field-hint {
  margin: 3px 0 0;
  font-size: var(--app-text-xs);
  line-height: 1.5;
  color: var(--td-text-color-placeholder);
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
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--td-component-stroke);
}
.graph-explorer__detail-props {
  margin-top: 0;
  border-top: 0;
  padding-top: 2px;
}
.graph-explorer__detail-props--scenes {
  min-width: 0;
}
.graph-explorer__detail-props-title {
  margin: 0 0 8px;
  font-size: var(--app-text-sm);
  font-weight: 600;
  letter-spacing: 0;
  color: var(--td-text-color-primary);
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
  gap: 4px;
  padding: 0 2px;
  font-size: var(--app-text-sm);
  font-weight: 400;
  line-height: 18px;
  color: var(--td-brand-color);
  background: transparent;
  border: 0;
  border-radius: var(--app-radius-xs);
  cursor: pointer;
  white-space: nowrap;
  transition: background var(--app-motion-fast) ease, opacity var(--app-motion-fast) ease;
  &:hover { background: transparent; opacity: 0.8; }
  &:disabled { cursor: default; opacity: 0.65; background: transparent; }
}
.graph-explorer__group-ai-icon {
  display: inline-flex;
  align-items: center;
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
  flex-direction: column;
  align-items: stretch;
  gap: 4px;
}
.graph-explorer__tag-item.graph-explorer__tag-item--editable {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  width: 100%;
  min-height: 22px;
  padding: 1px 8px;
  font-size: var(--app-text-sm);
  line-height: 20px;
  background: var(--td-bg-color-secondarycontainer);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-xs);
}
.graph-explorer__tag-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  cursor: pointer;
  padding: 0;
  border-radius: var(--app-radius-xs);
  &:hover { color: var(--td-error-color); background: var(--td-bg-color-container-hover); }
}
.graph-explorer__tag-input {
  flex: 0 0 auto;
  width: 100%;
  min-width: 0;
  height: 24px;
  border: 1px solid var(--td-component-border);
  border-radius: var(--app-radius-xs);
  background: var(--td-bg-color-container);
  font-size: var(--app-text-sm);
  line-height: 20px;
  padding: 0 8px;
  color: var(--td-text-color-primary);
  outline: none;
  &:hover { border-color: var(--td-brand-color-hover); }
  &:focus { border-color: var(--td-brand-color); }
}
/* ===== 表单式字段块（对齐 graph-builder PropertyPanel BlockField：label 上、值下）===== */
/* 输入控件：antd bordered=false 风格（白底无框，hover/focus 细边框）——对齐 graph-builder 实测截图 */
.graph-explorer__field-block :deep(.t-input),
.graph-explorer__field-block :deep(.t-textarea__inner),
.graph-explorer__field-block :deep(.t-select) {
  border-radius: var(--app-radius-xs);
}
.graph-explorer__field-block :deep(.t-input) {
  background: var(--td-bg-color-container);
  border-color: var(--td-component-border);
  padding-left: 8px;
  padding-right: 8px;
  &:hover { border-color: var(--td-brand-color-hover); }
  &:focus-within,
  &.t-is-focused {
    border-color: var(--td-brand-color);
  }
}
.graph-explorer__field-block :deep(.t-textarea__inner) {
  background: var(--td-bg-color-container);
  border: 1px solid var(--td-component-border);
  border-radius: var(--app-radius-xs);
  padding: 3px 8px;
  &:hover { border-color: var(--td-brand-color-hover); }
  &:focus {
    border-color: var(--td-brand-color);
  }
}
.graph-explorer__field-block {
  margin-bottom: 8px;
  min-width: 0;
  &:last-child { margin-bottom: 0; }
}
.graph-explorer__field-block-label {
  margin: 0 0 4px;
  font-size: var(--app-text-sm);
  font-weight: 400;
  line-height: 18px;
  color: var(--td-text-color-primary);
  display: flex;
  align-items: center;
  gap: 4px;
}
.graph-explorer__field-required {
  color: var(--td-error-color);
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
  background: var(--td-brand-color-light);
  border-radius: var(--td-radius-small);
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
  font-size: var(--app-text-xs);
  line-height: 20px;
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-secondarycontainer);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-xs);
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
  font-family: inherit;
  line-height: 1.5;
  color: var(--td-text-color-primary);
  background: var(--td-bg-color-container-hover);
  border-radius: var(--app-radius-sm);
  border: 1px solid var(--td-component-stroke);
  padding: 4px 10px;
  cursor: pointer;
  transition: border-color var(--app-motion-fast) ease, background var(--app-motion-fast) ease;
}
.graph-explorer__endpoint:hover {
  border-color: var(--td-brand-color);
  background: var(--td-bg-color-container);
  color: var(--td-brand-color);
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
  margin-bottom: 20px;
}

.graph-explorer__section-title {
  margin: 0 0 10px;
  font-size: var(--app-text-md);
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

.graph-explorer__empty-block {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 16px;
  background: var(--td-bg-color-page);
  border-radius: var(--td-radius-medium);
}
.graph-explorer__empty-icon {
  font-size: var(--app-text-3xl);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__empty-block .graph-explorer__empty {
  margin: 0;
}
.graph-explorer__empty {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.graph-explorer__templates {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  width: 100%;
  gap: 4px;
}
.graph-explorer__template {
  width: 100%;
  margin-right: 0;
  padding: 8px 10px;
  border: 1px solid transparent;
  border-radius: var(--td-radius-medium);
}
.graph-explorer__template.t-is-checked {
  background: var(--td-brand-color-light);
}

.graph-explorer__template-body {
  display: flex;
  flex-direction: column;
}

.graph-explorer__template-name {
  font-size: var(--app-text-md);
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__template-desc {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  line-height: 1.4;
}

.graph-explorer__template-current {
  margin-left: 6px;
  flex-shrink: 0;
}
.graph-explorer__template-locked {
  margin-top: 8px;
  font-size: var(--app-text-sm);
  line-height: 1.5;
  color: var(--td-warning-color);
}

.graph-explorer__start {
  min-width: 120px;
}

.graph-explorer__progress {
  padding: 24px 0 8px;
}

.graph-explorer__progress-text {
  margin: 12px 0 4px;
  font-size: var(--app-text-md);
  color: var(--td-text-color-primary);
}

.graph-explorer__progress-hint {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}

.graph-explorer__result-title {
  margin: 16px 0 12px;
  font-size: var(--app-text-base);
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
  font-size: var(--app-text-3xl);
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.graph-explorer__result-label {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
}

.graph-explorer__result-version {
  margin: 0 0 16px;
  font-size: var(--app-text-md);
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

<style lang=less>
/* 构建抽屉布局（全局块：t-drawer 根元素经 Teleport 渲染，:deep 无法命中）。
   高度随内容自适应，不再撑满整屏造成上下大块空白；内容超高时由 body 滚动。 */
.graph-explorer__build-drawer .t-drawer__content-wrapper {
  height: auto !important;
  max-height: calc(100vh - 24px);
  margin-top: 12px;
}
.graph-explorer__build-drawer .t-drawer__content,
.graph-explorer__build-drawer .t-drawer__body-wrapper,
.graph-explorer__build-drawer .t-drawer__body {
  display: flex;
  flex-direction: column;
  min-height: 0;
  flex: 0 0 auto;
}
.graph-explorer__build-drawer .graph-explorer__section,
.graph-explorer__build-drawer .graph-explorer__build-error {
  flex-shrink: 0;
}
.graph-explorer__build-drawer .graph-explorer__build-content {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
}
.graph-explorer__build-drawer .graph-explorer__file-input { display: none; }
.graph-explorer__build-drawer .graph-explorer__section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}
.graph-explorer__build-drawer .graph-explorer__section-head .graph-explorer__section-title {
  margin-bottom: 0;
}
.graph-explorer__build-drawer .graph-explorer__build-footer {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
  margin: 0 -16px -16px;
  padding: 12px 16px;
  border-top: 1px solid var(--td-component-border);
  background: var(--td-bg-color-container);
}

/* 构建抽屉表单重设计：信息层级统一、去掉不可点选项、底部通栏收口 */
.graph-explorer__build-drawer .graph-explorer__section { margin-bottom: 18px; }
.graph-explorer__build-drawer .graph-explorer__section-title {
  font-size: var(--app-text-md); font-weight: 600; color: var(--td-text-color-primary); margin-bottom: 10px;
}
.graph-explorer__build-drawer .graph-explorer__section-head { margin-bottom: 10px; }
.graph-explorer__build-drawer .graph-explorer__upload-btn {
  height: 28px; padding: 0 10px; border: 1px solid #c9e9d9; border-radius: var(--app-radius-sm);
  background: #f4fcf8; font-size: var(--app-text-sm);
}
.graph-explorer__build-drawer .graph-explorer__upload-btn .t-icon { margin-right: 4px; }
.graph-explorer__build-drawer .graph-explorer__empty-block {
  display: flex; align-items: center; gap: 8px; min-height: 40px; padding: 8px 12px;
  background: #f7f8fa; border: 1px solid #eef0f3; border-radius: var(--app-radius-md); cursor: default;
}
.graph-explorer__build-drawer .graph-explorer__empty-icon { font-size: var(--app-text-xl); color: #a6acb8; }
.graph-explorer__build-drawer .graph-explorer__empty { font-size: var(--app-text-sm); color: #8b919c; }
.graph-explorer__build-drawer .graph-explorer__docs { display: block; max-height: 176px; overflow: auto; }
.graph-explorer__build-drawer .graph-explorer__docs .t-checkbox {
  display: flex; width: 100%; margin: 0; padding: 8px 10px; border-radius: var(--app-radius-sm); box-sizing: border-box;
}
.graph-explorer__build-drawer .graph-explorer__docs .t-checkbox:hover { background: #f7f8fa; }
.graph-explorer__build-drawer .graph-explorer__templates { display: block; }
.graph-explorer__build-drawer .graph-explorer__templates .t-radio {
  display: flex; width: 100%; margin: 0; padding: 10px 12px;
  border: 1px solid var(--td-component-border); border-radius: var(--app-radius-md); box-sizing: border-box;
}
.graph-explorer__build-drawer .graph-explorer__templates .t-radio.t-is-checked {
  border-color: #a9e0c4; background: #f2fbf6;
}
.graph-explorer__build-drawer .graph-explorer__template-name {
  font-size: var(--app-text-md); font-weight: 600; color: var(--td-text-color-primary);
}
.graph-explorer__build-drawer .graph-explorer__tpl-current {
  display: flex; align-items: center; gap: 10px; padding: 11px 14px;
  border: 1px solid #a9e0c4; background: #f2fbf6; border-radius: var(--app-radius-md);
}
.graph-explorer__build-drawer .graph-explorer__tpl-ico {
  width: 26px; height: 26px; border-radius: var(--app-radius-sm); background: var(--td-brand-color);
  color: #fff; display: flex; align-items: center; justify-content: center; font-size: var(--app-text-base); flex: 0 0 auto;
}
.graph-explorer__build-drawer .graph-explorer__tpl-name {
  font-size: var(--app-text-md); font-weight: 600; color: var(--td-text-color-primary);
}
.graph-explorer__build-drawer .graph-explorer__tpl-badge {
  margin-left: auto; font-size: var(--app-text-xs); color: #6f7785; background: #fff;
  border: 1px solid #e3e8ee; border-radius: var(--app-radius-pill); padding: 2px 8px; white-space: nowrap;
}
.graph-explorer__build-drawer .graph-explorer__build-footer { padding: 14px 16px; }
.graph-explorer__build-drawer .graph-explorer__build-footer .graph-explorer__start {
  width: 100%; height: 40px; font-size: var(--app-text-base); font-weight: 600;
}
/* 抽取前文档分诊 */
.graph-explorer__build-drawer .graph-explorer__triage-bar {
  display: flex; align-items: center; gap: 8px; margin-top: 10px;
}
.graph-explorer__build-drawer .graph-explorer__triage-btn .t-icon { margin-right: 4px; }
.graph-explorer__build-drawer .graph-explorer__triage-tip {
  font-size: var(--app-text-xs); color: #8b919c; line-height: 1.4;
}
.graph-explorer__build-drawer .graph-explorer__triage-results { margin-top: 4px; }
.graph-explorer__build-drawer .graph-explorer__triage-basis {
  display: flex; align-items: center; gap: 5px;
  margin: 0 0 8px; font-size: var(--app-text-xs); color: #8b919c; line-height: 1.5;
}
.graph-explorer__build-drawer .graph-explorer__triage-card {
  border: 1px solid #e3e8ee; border-left: 3px solid #c8cdd6;
  border-radius: var(--app-radius-md); padding: 9px 11px; margin-bottom: 8px; background: #fff;
}
.graph-explorer__build-drawer .graph-explorer__triage-card.is-extract { border-left-color: var(--td-success-color); }
.graph-explorer__build-drawer .graph-explorer__triage-card.is-reject { border-left-color: var(--td-error-color); background: var(--td-error-color-1); }
.graph-explorer__build-drawer .graph-explorer__triage-head {
  display: flex; align-items: center; gap: 8px; margin-bottom: 6px;
}
.graph-explorer__build-drawer .graph-explorer__triage-name {
  flex: 1; min-width: 0; font-size: var(--app-text-sm); font-weight: 600; color: #2c3038;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.graph-explorer__build-drawer .graph-explorer__triage-msg {
  margin: 0; font-size: var(--app-text-xs); color: #b35c00; line-height: 1.5;
  word-break: break-word;
}
.graph-explorer__build-drawer .graph-explorer__triage-metrics {
  display: flex; flex-wrap: wrap; gap: 6px 14px; margin-bottom: 4px;
}
.graph-explorer__build-drawer .graph-explorer__triage-metric {
  font-size: var(--app-text-xs); color: #3a3f47; font-variant-numeric: tabular-nums;
}
.graph-explorer__build-drawer .graph-explorer__triage-metric em {
  font-style: normal; color: #8b919c; margin-right: 4px;
}
.graph-explorer__build-drawer .graph-explorer__triage-plan {
  display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px;
  margin: 6px 0 2px; padding-top: 6px; border-top: 1px dashed #e8ecf1;
}
.graph-explorer__build-drawer .graph-explorer__triage-plan-title {
  display: inline-flex; align-items: center; gap: 4px;
  font-size: var(--app-text-xs); color: #b35c00; font-weight: 600;
}
.graph-explorer__build-drawer .graph-explorer__triage-structure {
  margin-top: 6px; padding-top: 6px; border-top: 1px dashed #e8ecf1;
}
.graph-explorer__build-drawer .graph-explorer__triage-sheet {
  display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 10px;
  font-size: var(--app-text-xs); color: #3a3f47; margin-bottom: 3px;
}
.graph-explorer__build-drawer .graph-explorer__triage-sheet-name { font-weight: 600; color: #2c3038; }
.graph-explorer__build-drawer .graph-explorer__triage-sheet-meta { color: #8b919c; }
.graph-explorer__build-drawer .graph-explorer__triage-reasons {
  margin: 4px 0 0; padding-left: 18px; font-size: var(--app-text-xs); color: #5a6070; line-height: 1.6;
}
.graph-explorer__build-drawer .graph-explorer__triage-reasons li { margin-bottom: 2px; }
/* 自适应高度的抽屉加左侧圆角与投影，明确它是浮层而非被截断的页面 */
.graph-explorer__build-drawer .t-drawer__content-wrapper {
  border-radius: var(--app-radius-xl) 0 0 12px; box-shadow: -8px 0 28px rgba(0, 0, 0, .14); overflow: hidden;
}

.graph-explorer__rebuild-hint {
  display: flex; align-items: center; gap: 6px;
  margin: 10px 0 2px; color: var(--td-text-color-placeholder);
  font-size: var(--app-text-sm); line-height: 1.5;
}
.graph-explorer__publish-btn { margin-top: 4px; }
.graph-explorer__publish-state {
  margin: 8px 0 2px; color: var(--td-success-color);
  font-size: var(--app-text-sm); line-height: 1.5;
}

.graph-explorer__trial { display: flex; flex-direction: column; gap: 12px; }
.graph-explorer__trial-strategy {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.graph-explorer__trial-strategy-label {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  white-space: nowrap;
}
.graph-explorer__trial-hint { margin: 0; color: var(--td-text-color-secondary); font-size: var(--app-text-sm); }
.graph-explorer__trial-run { margin-top: 4px; }
.graph-explorer__trial-error { color: var(--td-error-color); font-size: var(--app-text-sm); }
.graph-explorer__trial-summary { display: flex; align-items: center; gap: 8px; font-size: var(--app-text-sm); color: var(--td-text-color-secondary); }
.graph-explorer__trial-seg { border-top: 1px solid var(--td-border-level-1-color); padding-top: 10px; }
.graph-explorer__trial-seg-q { margin: 0 0 8px; font-size: var(--app-text-md); font-weight: 600; }
.graph-explorer__trial-cand { display: flex; justify-content: space-between; padding: 5px 0; font-size: var(--app-text-sm); }
.graph-explorer__trial-cand-score { color: var(--td-brand-color); font-variant-numeric: tabular-nums; }
.graph-explorer__trial-none { margin: 0; font-size: var(--app-text-sm); color: var(--td-text-color-placeholder); }

/* ---------- 内容浏览 / 实体取证抽屉（任务181） ---------- */
.graph-explorer__content { display: flex; flex-direction: column; gap: 12px; }
.graph-explorer__content-version {
  margin: 0;
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  font-weight: 500;
}
.graph-explorer__content-counts {
  font-weight: 400;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
}
.graph-explorer__content-filters {
  display: flex;
  align-items: center;
  gap: 8px;
}
.graph-explorer__content-error { color: var(--td-error-color); font-size: var(--app-text-sm); }
.graph-explorer__content-loading { display: flex; justify-content: center; padding: 24px 0; }
.graph-explorer__content-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 340px;
  overflow: auto;
}
.graph-explorer__content-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  border: 1px solid transparent;
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-secondarycontainer);
  cursor: pointer;
  text-align: left;
  transition: border-color var(--app-motion-fast);
}
.graph-explorer__content-row:hover { border-color: var(--td-brand-color); }
.graph-explorer__content-row.is-active { border-color: var(--td-brand-color); background: var(--td-brand-color-light); }
.graph-explorer__content-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.graph-explorer__content-name {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  font-weight: 500;
  word-break: break-all;
}
.graph-explorer__content-type {
  margin-left: auto;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  flex-shrink: 0;
}
.graph-explorer__content-desc {
  flex-basis: 100%;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__content-empty {
  margin: 0;
  padding: 24px 0;
  text-align: center;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}
.graph-explorer__content-pager {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
}
.graph-explorer__content-pageno { font-size: var(--app-text-sm); color: var(--td-text-color-secondary); font-variant-numeric: tabular-nums; }
.graph-explorer__detail-forensics {
  border-top: 1px solid var(--td-border-level-1-color);
  padding-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.graph-explorer__content-locate { margin-top: 4px; }

/* native 实体图空态 / 构建态 */
.graph-explorer__native-state {
  max-width: 520px;
  text-align: center;
  padding: 24px;
  gap: 10px;
}
.graph-explorer__native-reason {
  margin: 0;
  padding: 8px 12px;
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-component);
  color: var(--td-text-color-secondary);
  font-size: var(--app-text-xs);
  max-width: 100%;
  word-break: break-word;
}
.graph-explorer__native-failed {
  width: 100%;
  max-width: 460px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  text-align: left;
}
.graph-explorer__native-failed-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 10px;
  border: 1px solid var(--td-border-level-1-color);
  border-radius: var(--app-radius-sm);
  background: var(--td-bg-color-container);
}
.graph-explorer__native-failed-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.graph-explorer__native-failed-title {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__native-failed-reason {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.graph-explorer__native-more {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  text-align: center;
}
</style>
