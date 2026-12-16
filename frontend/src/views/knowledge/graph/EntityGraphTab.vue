<template>
  <div class="entity-graph">
    <div class="entity-graph__toolbar">
      <t-input
        v-model="searchText"
        size="small"
        clearable
        class="entity-graph__search"
        :placeholder="t('knowledgeEditor.entityGraph.searchPlaceholder')"
        :aria-label="t('knowledgeEditor.entityGraph.searchPlaceholder')"
      >
        <template #prefixIcon><t-icon name="search" /></template>
      </t-input>
      <t-tooltip :content="t('knowledgeEditor.entityGraph.fitView')">
        <t-button variant="text" size="small" :aria-label="t('knowledgeEditor.entityGraph.fitView')" @click="fit">
          <template #icon><t-icon name="fullscreen-2" /></template>
        </t-button>
      </t-tooltip>
      <t-tooltip :content="t('knowledgeEditor.entityGraph.refresh')">
        <t-button variant="text" size="small" :loading="loading" :aria-label="t('knowledgeEditor.entityGraph.refresh')" @click="load">
          <template #icon><t-icon name="refresh" /></template>
        </t-button>
      </t-tooltip>
      <span class="entity-graph__stat">
        {{ t('knowledgeEditor.entityGraph.statNodes', { n: graph?.nodes.length ?? 0 }) }}
        ·
        {{ t('knowledgeEditor.entityGraph.statEdges', { n: graph?.relations.length ?? 0 }) }}
      </span>
      <t-tag v-if="graph?.truncated" size="small" theme="warning" variant="light">
        {{ t('knowledgeEditor.entityGraph.truncatedTip', { n: maxNodes }) }}
      </t-tag>
      <!-- 图非空但有文档抽取失败：静默残缺最危险，必须显式警示 -->
      <t-tooltip v-if="showPartialWarning" :content="partialWarningTip">
        <t-tag size="small" theme="danger" variant="light" class="entity-graph__partial-tag">
          <template #icon><t-icon name="error-circle" /></template>
          {{ t('knowledgeEditor.entityGraph.partialFailed', { n: graph?.build_failed_docs ?? 0 }) }}
        </t-tag>
      </t-tooltip>
    </div>

    <!-- 类型筛选（按实体首个属性分色分组） -->
    <div v-if="categories.length > 1" class="entity-graph__legend">
      <button
        v-for="cat in categories"
        :key="cat.name"
        type="button"
        class="entity-graph__chip"
        :class="{ 'is-hidden': hiddenCats.has(cat.name) }"
        :title="cat.name"
        :aria-label="`${cat.name} · ${cat.count}`"
        :aria-pressed="!hiddenCats.has(cat.name)"
        @click="toggleCat(cat.name)"
      >
        <span class="entity-graph__chip-dot" :style="{ background: cat.color }" />
        <span class="entity-graph__chip-name">{{ cat.name }}</span>
        <span class="entity-graph__chip-count">{{ cat.count }}</span>
      </button>
    </div>

    <div ref="canvasEl" class="entity-graph__canvas">
      <svg
        ref="svgEl"
        class="entity-graph__svg"
        role="img"
        :aria-label="`${t('knowledgeEditor.entityGraph.statNodes', { n: graph?.nodes.length ?? 0 })} · ${t('knowledgeEditor.entityGraph.statEdges', { n: graph?.relations.length ?? 0 })}`"
        @pointerdown="onPanStart"
        @pointermove="onPanMove"
        @pointerup="onPanEnd"
        @pointerleave="onPanEnd"
      >
        <g :transform="`translate(${view.x},${view.y}) scale(${view.k})`">
          <line
            v-for="(e, i) in visibleEdges"
            :key="'e' + i"
            :x1="e.x1" :y1="e.y1" :x2="e.x2" :y2="e.y2"
            class="entity-graph__edge"
            :class="{ 'is-active': e.active }"
          />
          <text
            v-for="(l, i) in activeEdgeLabels"
            :key="'el' + i"
            :x="l.x" :y="l.y"
            class="entity-graph__edge-label"
          >{{ l.type }}</text>
          <g
            v-for="n in visibleNodes"
            :key="n.node.name"
            class="entity-graph__node"
            role="button"
            tabindex="0"
            :aria-label="n.node.name"
            :aria-pressed="n.node.name === selectedName"
            :class="{
              'is-dimmed': searchActive && !matchesSearch(n.node.name),
              'is-selected': n.node.name === selectedName,
            }"
            @click.stop="selectedName = n.node.name"
            @keydown.enter.prevent="selectedName = n.node.name"
            @keydown.space.prevent="selectedName = n.node.name"
          >
            <circle :cx="n.x" :cy="n.y" :r="n.r" :style="{ fill: n.color }" />
            <text :x="n.x" :y="n.y + n.r + 12" class="entity-graph__label">{{ n.node.name }}</text>
          </g>
        </g>
      </svg>

      <!-- 加载中 / 出错 / 空态（按派生构建状态分流，区分「没跑过 / 跑着呢 / 跑失败了」） -->
      <div v-if="loading" class="entity-graph__mask">
        <t-loading show :text="t('knowledgeEditor.entityGraph.loading')" />
      </div>
      <div v-else-if="loadError" class="entity-graph__mask entity-graph__mask--error">
        <t-icon name="error-circle" size="28px" />
        <p class="entity-graph__mask-text">{{ loadError }}</p>
        <t-button size="small" variant="outline" @click="load">
          <template #icon><t-icon name="refresh" /></template>
          {{ t('knowledgeEditor.entityGraph.retry') }}
        </t-button>
      </div>
      <div
        v-else-if="(!graph || !graph.nodes.length) && buildStatus === 'failed'"
        class="entity-graph__mask entity-graph__mask--error"
      >
        <t-icon name="error-circle" size="36px" />
        <p class="entity-graph__mask-title">{{ t('knowledgeEditor.entityGraph.failedTitle') }}</p>
        <p class="entity-graph__mask-text">{{ t('knowledgeEditor.entityGraph.failedDesc') }}</p>
        <p v-if="graph?.build_reason" class="entity-graph__mask-reason">{{ graph.build_reason }}</p>
        <div v-if="failedDocs.length" class="entity-graph__failed-list">
          <div v-for="f in failedDocs" :key="f.knowledge_id" class="entity-graph__failed-item">
            <div class="entity-graph__failed-main">
              <span class="entity-graph__failed-title" :title="f.title">{{ f.title || f.knowledge_id }}</span>
              <span v-if="f.reason" class="entity-graph__failed-reason" :title="f.reason">{{ f.reason }}</span>
            </div>
            <t-button
              size="small"
              variant="outline"
              :loading="reparseIds.has(f.knowledge_id)"
              @click="reparseDoc(f.knowledge_id)"
            >
              {{ t('knowledgeEditor.entityGraph.reparseDoc') }}
            </t-button>
          </div>
          <p v-if="moreFailedCount > 0" class="entity-graph__failed-more">
            {{ t('knowledgeEditor.entityGraph.failedMore', { n: moreFailedCount }) }}
          </p>
        </div>
        <t-button size="small" variant="outline" @click="load">
          <template #icon><t-icon name="refresh" /></template>
          {{ t('knowledgeEditor.entityGraph.retry') }}
        </t-button>
      </div>
      <div
        v-else-if="(!graph || !graph.nodes.length) && buildStatus === 'running'"
        class="entity-graph__mask"
      >
        <t-loading show size="28px" />
        <p class="entity-graph__mask-title">{{ t('knowledgeEditor.entityGraph.runningTitle') }}</p>
        <p class="entity-graph__mask-text">{{ t('knowledgeEditor.entityGraph.runningDesc') }}</p>
        <t-button size="small" variant="outline" @click="load">
          <template #icon><t-icon name="refresh" /></template>
          {{ t('knowledgeEditor.entityGraph.retry') }}
        </t-button>
      </div>
      <div
        v-else-if="(!graph || !graph.nodes.length) && buildStatus === 'empty'"
        class="entity-graph__mask"
      >
        <t-icon name="chart-bubble" size="36px" />
        <p class="entity-graph__mask-title">{{ t('knowledgeEditor.entityGraph.emptyTitle') }}</p>
        <p class="entity-graph__mask-text">{{ t('knowledgeEditor.entityGraph.emptyExtractedDesc') }}</p>
      </div>
      <div v-else-if="!graph || !graph.nodes.length" class="entity-graph__mask">
        <t-icon name="chart-bubble" size="36px" />
        <p class="entity-graph__mask-title">{{ t('knowledgeEditor.entityGraph.emptyTitle') }}</p>
        <p class="entity-graph__mask-text">{{ t('knowledgeEditor.entityGraph.emptyDesc') }}</p>
      </div>
      <div v-else-if="!visibleNodes.length" class="entity-graph__mask">
        <p class="entity-graph__mask-text">{{ t('knowledgeEditor.entityGraph.allHidden') }}</p>
      </div>

      <!-- 节点详情 -->
      <div v-if="selectedNode" class="entity-graph__detail">
        <div class="entity-graph__detail-head">
          <span class="entity-graph__detail-dot" :style="{ background: selectedColor }" />
          <p class="entity-graph__detail-name">{{ selectedNode.name }}</p>
          <button
            type="button"
            class="entity-graph__detail-close"
            :aria-label="t('common.close')"
            @click="selectedName = null"
          >
            <t-icon name="close" />
          </button>
        </div>
        <div class="entity-graph__detail-row">
          <span class="entity-graph__detail-label">{{ t('knowledgeEditor.entityGraph.detailDegree') }}</span>
          <span>{{ selectedNode.degree }}</span>
        </div>
        <div class="entity-graph__detail-row">
          <span class="entity-graph__detail-label">{{ t('knowledgeEditor.entityGraph.detailChunks') }}</span>
          <span>{{ selectedNode.source_chunk_count }}</span>
        </div>
        <div v-if="selectedNode.attributes?.length" class="entity-graph__detail-attrs">
          <t-tag
            v-for="attr in selectedNode.attributes"
            :key="attr"
            size="small"
            variant="outline"
          >{{ attr }}</t-tag>
        </div>
        <p class="entity-graph__detail-sub">{{ t('knowledgeEditor.entityGraph.detailRelations') }}</p>
        <ul v-if="selectedRelations.length" class="entity-graph__detail-relations">
          <li
            v-for="rel in selectedRelations"
            :key="rel.type + rel.other"
            @click="selectedName = rel.other"
          >
            <span class="entity-graph__rel-type">{{ rel.type }}</span>
            <span class="entity-graph__rel-other">{{ rel.other }}</span>
          </li>
        </ul>
        <p v-else class="entity-graph__detail-empty">{{ t('knowledgeEditor.entityGraph.noRelations') }}</p>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { MessagePlugin } from 'tdesign-vue-next'
import {
  getKbEntityGraph,
  reparseKnowledge,
  type EntityGraphBuildStatus,
  type EntityGraphBuildFailure,
  type EntityGraphNode,
  type EntityGraphResult,
} from '@/api/knowledge-base'

const props = defineProps<{ knowledgeBaseId: string }>()
const { t } = useI18n()

const maxNodes = 300
// 分类色板走 CSS 变量（见 <style>），浅/深主题各一套，SVG 用 style.fill 消费
const PALETTE = [
  'var(--graph-cat-1)', 'var(--graph-cat-2)', 'var(--graph-cat-3)', 'var(--graph-cat-4)',
  'var(--graph-cat-5)', 'var(--graph-cat-6)', 'var(--graph-cat-7)', 'var(--graph-cat-8)',
  'var(--graph-cat-9)', 'var(--graph-cat-10)', 'var(--graph-cat-11)', 'var(--graph-cat-12)',
]

const loading = ref(false)
const loadError = ref('')
const graph = ref<EntityGraphResult | null>(null)
const searchText = ref('')
const selectedName = ref<string | null>(null)
const hiddenCats = ref<Set<string>>(new Set())
const view = reactive({ x: 0, y: 0, k: 1 })
const canvasEl = ref<HTMLElement | null>(null)
const svgEl = ref<SVGSVGElement | null>(null)
// 正在重新解析的文档 ID（按钮 loading 态）
const reparseIds = ref<Set<string>>(new Set())

// 派生构建状态：旧后端不返回该字段时退回 'none'（通用空态文案，与旧行为一致）
const buildStatus = computed<EntityGraphBuildStatus>(
  () => graph.value?.build_status ?? 'none',
)
const failedDocs = computed<EntityGraphBuildFailure[]>(
  () => graph.value?.build_failures ?? [],
)
const moreFailedCount = computed(() => {
  const total = graph.value?.build_failed_docs ?? 0
  return Math.max(0, total - failedDocs.value.length)
})
// 图非空但有文档抽取失败：残缺图谱比空图谱更隐蔽，必须显式警示
const showPartialWarning = computed(
  () => !!graph.value?.nodes.length && (graph.value?.build_failed_docs ?? 0) > 0,
)
const partialWarningTip = computed(() => {
  const names = failedDocs.value.map((f) => f.title || f.knowledge_id).slice(0, 3)
  return t('knowledgeEditor.entityGraph.partialFailedTip', { docs: names.join('、') })
})

const categoryOf = (n: EntityGraphNode) =>
  n.attributes?.length ? n.attributes[0] : t('knowledgeEditor.entityGraph.uncategorized')

const categories = computed(() => {
  const counts = new Map<string, number>()
  for (const n of graph.value?.nodes ?? []) {
    const cat = categoryOf(n)
    counts.set(cat, (counts.get(cat) ?? 0) + 1)
  }
  return [...counts.entries()]
    .sort((a, b) => b[1] - a[1])
    .map(([name, count], i) => ({ name, count, color: PALETTE[i % PALETTE.length] }))
})
const catColor = computed(
  () => new Map(categories.value.map((c) => [c.name, c.color])),
)

interface LaidNode {
  node: EntityGraphNode
  x: number
  y: number
  r: number
  cat: string
  color: string
}

// 布局：按类型分扇区、环状散布（无需 d3），节点大小按连接数加权
const laidNodes = computed<LaidNode[]>(() => {
  const nodes = graph.value?.nodes ?? []
  if (!nodes.length) return []
  const groups = new Map<string, EntityGraphNode[]>()
  for (const n of nodes) {
    const cat = categoryOf(n)
    const arr = groups.get(cat)
    if (arr) arr.push(n)
    else groups.set(cat, [n])
  }
  const entries = [...groups.entries()].sort((a, b) => b[1].length - a[1].length)
  const usable = Math.max(2 * Math.PI - 0.1 * entries.length, Math.PI)
  let angle = -Math.PI / 2
  const maxDegree = Math.max(1, ...nodes.map((n) => n.degree || 0))
  const out: LaidNode[] = []
  for (const [cat, arr] of entries) {
    const sector = Math.max((usable * arr.length) / nodes.length, 0.22)
    const start = angle
    angle += sector + 0.1
    const color = catColor.value.get(cat) || '#999999'
    const sorted = [...arr].sort((a, b) => (b.degree || 0) - (a.degree || 0))
    sorted.forEach((node, i) => {
      const ring = Math.floor(Math.sqrt((i + 1) / 2.2))
      const radius = 70 + ring * 46
      const a = start + (sector * (i + 0.5)) / arr.length
      out.push({
        node,
        cat,
        color,
        x: Math.cos(a) * radius,
        y: Math.sin(a) * radius,
        r: 5 + 11 * ((node.degree || 0) / maxDegree),
      })
    })
  }
  return out
})

const posMap = computed(
  () => new Map(laidNodes.value.map((n) => [n.node.name, n])),
)

const visibleNodes = computed(() =>
  laidNodes.value.filter((n) => !hiddenCats.value.has(n.cat)),
)

const visibleEdges = computed(() => {
  const out: Array<{ x1: number; y1: number; x2: number; y2: number; active: boolean }> = []
  for (const rel of graph.value?.relations ?? []) {
    const p1 = posMap.value.get(rel.source)
    const p2 = posMap.value.get(rel.target)
    if (!p1 || !p2) continue
    if (hiddenCats.value.has(p1.cat) || hiddenCats.value.has(p2.cat)) continue
    out.push({
      x1: p1.x, y1: p1.y, x2: p2.x, y2: p2.y,
      active: !!selectedName.value && (rel.source === selectedName.value || rel.target === selectedName.value),
    })
  }
  return out
})

const activeEdgeLabels = computed(() => {
  if (!selectedName.value) return []
  const out: Array<{ x: number; y: number; type: string }> = []
  for (const rel of graph.value?.relations ?? []) {
    if (rel.source !== selectedName.value && rel.target !== selectedName.value) continue
    const p1 = posMap.value.get(rel.source)
    const p2 = posMap.value.get(rel.target)
    if (!p1 || !p2) continue
    out.push({ x: (p1.x + p2.x) / 2, y: (p1.y + p2.y) / 2, type: rel.type })
  }
  return out
})

const selectedNode = computed(() => {
  if (!selectedName.value) return null
  return graph.value?.nodes.find((n) => n.name === selectedName.value) ?? null
})
const selectedColor = computed(() => {
  const n = selectedNode.value
  return n ? catColor.value.get(categoryOf(n)) || '#999999' : '#999999'
})
const selectedRelations = computed(() => {
  if (!selectedName.value) return []
  const out: Array<{ type: string; other: string }> = []
  for (const rel of graph.value?.relations ?? []) {
    if (rel.source === selectedName.value) out.push({ type: rel.type, other: rel.target })
    else if (rel.target === selectedName.value) out.push({ type: rel.type, other: rel.source })
  }
  return out
})

const searchActive = computed(() => searchText.value.trim().length > 0)
const matchesSearch = (name: string) =>
  !searchActive.value || name.toLowerCase().includes(searchText.value.trim().toLowerCase())

// 交互：拖拽平移 + 滚轮缩放（以指针为中心）
const pan = { active: false, x: 0, y: 0 }
const onPanStart = (e: PointerEvent) => {
  pan.active = true
  pan.x = e.clientX
  pan.y = e.clientY
}
const onPanMove = (e: PointerEvent) => {
  if (!pan.active) return
  view.x += e.clientX - pan.x
  view.y += e.clientY - pan.y
  pan.x = e.clientX
  pan.y = e.clientY
}
const onPanEnd = () => {
  pan.active = false
}
const onWheel = (e: WheelEvent) => {
  e.preventDefault()
  const el = svgEl.value
  if (!el) return
  const rect = el.getBoundingClientRect()
  const px = e.clientX - rect.left
  const py = e.clientY - rect.top
  const factor = Math.exp(-e.deltaY * 0.0015)
  const k2 = Math.min(5, Math.max(0.15, view.k * factor))
  view.x = px - ((px - view.x) / view.k) * k2
  view.y = py - ((py - view.y) / view.k) * k2
  view.k = k2
}

const fit = () => {
  const el = canvasEl.value
  const nodes = visibleNodes.value
  if (!el || !nodes.length) {
    view.x = 0
    view.y = 0
    view.k = 1
    return
  }
  const w = el.clientWidth || 800
  const h = el.clientHeight || 600
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
  for (const n of nodes) {
    minX = Math.min(minX, n.x - n.r)
    minY = Math.min(minY, n.y - n.r)
    maxX = Math.max(maxX, n.x + n.r)
    maxY = Math.max(maxY, n.y + n.r)
  }
  const pad = 60
  const k = Math.min(
    (w - pad * 2) / Math.max(maxX - minX, 1),
    (h - pad * 2) / Math.max(maxY - minY, 1),
    1.6,
  )
  view.k = k
  view.x = w / 2 - ((minX + maxX) / 2) * k
  view.y = h / 2 - ((minY + maxY) / 2) * k
}

const toggleCat = (cat: string) => {
  const next = new Set(hiddenCats.value)
  if (next.has(cat)) next.delete(cat)
  else next.add(cat)
  hiddenCats.value = next
}

const load = async () => {
  loading.value = true
  loadError.value = ''
  try {
    graph.value = await getKbEntityGraph(props.knowledgeBaseId, maxNodes)
    selectedName.value = null
    fit()
  } catch (e: any) {
    graph.value = null
    loadError.value = e?.message || t('knowledgeEditor.entityGraph.errorLoad')
  } finally {
    loading.value = false
  }
}

// 重新解析单个失败文档：让「抽取失败」有就地补救入口，而不是让用户去文档列表里猜。
// 后端 reparse 会重跑整条解析管线（含图谱抽取）；提交成功后立即刷新本视图，
// 让构建状态转为 running。只读用户会被后端 403，错误消息直接透出。
const reparseDoc = async (knowledgeId: string) => {
  if (reparseIds.value.has(knowledgeId)) return
  reparseIds.value.add(knowledgeId)
  try {
    await reparseKnowledge(knowledgeId)
    MessagePlugin.success(t('knowledgeEditor.entityGraph.reparseSubmitted'))
    await load()
  } catch (e: any) {
    MessagePlugin.error(e?.message || t('knowledgeEditor.entityGraph.reparseFailed'))
  } finally {
    reparseIds.value.delete(knowledgeId)
  }
}

watch(() => props.knowledgeBaseId, () => {
  hiddenCats.value = new Set()
  selectedName.value = null
  load()
})
watch(visibleNodes, () => fit())

// 构建进行中时每 10s 轮询一次，抽取跑完（状态离开 running）自动停止；
// 组件卸载时清理，避免离开标签页后请求泄漏。
let pollTimer: ReturnType<typeof setInterval> | null = null
const stopPolling = () => {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}
watch(buildStatus, (status) => {
  if (status === 'running' && !pollTimer) {
    pollTimer = setInterval(() => {
      if (buildStatus.value !== 'running') {
        stopPolling()
        return
      }
      load()
    }, 10000)
  } else if (status !== 'running') {
    stopPolling()
  }
}, { immediate: true })

onMounted(() => {
  svgEl.value?.addEventListener('wheel', onWheel, { passive: false })
  load()
})
onBeforeUnmount(() => {
  svgEl.value?.removeEventListener('wheel', onWheel)
  stopPolling()
})
</script>

<style lang="less" scoped>
.entity-graph {
  --graph-cat-1: #5B8FF9;
  --graph-cat-2: #61DDAA;
  --graph-cat-3: #F6BD16;
  --graph-cat-4: #7262FD;
  --graph-cat-5: #78D3F8;
  --graph-cat-6: #9661BC;
  --graph-cat-7: #F6903D;
  --graph-cat-8: #008685;
  --graph-cat-9: #F08BB4;
  --graph-cat-10: #E8684A;
  --graph-cat-11: #6DC8EC;
  --graph-cat-12: #B40F0F;
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

:global(html[theme-mode='dark']) .entity-graph {
  --graph-cat-1: #6E9BFF;
  --graph-cat-2: #5FD3A0;
  --graph-cat-3: #E8B33A;
  --graph-cat-4: #8C82FF;
  --graph-cat-5: #5EC8F0;
  --graph-cat-6: #B07AD6;
  --graph-cat-7: #F09A55;
  --graph-cat-8: #2AA3A0;
  --graph-cat-9: #EC8FBA;
  --graph-cat-10: #EE7C5E;
  --graph-cat-11: #7AD4DD;
  --graph-cat-12: #D65A5A;
}

.entity-graph__toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 16px;
  flex-wrap: wrap;
}

.entity-graph__search {
  width: 200px;
}

.entity-graph__stat {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-secondary);
  white-space: nowrap;
}

.entity-graph__legend {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 0 16px 8px;
}

.entity-graph__chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 180px;
  padding: 2px 8px;
  border-radius: var(--app-radius-lg);
  border: 1px solid var(--td-border-level-2-color);
  background: var(--td-bg-color-container);
  cursor: pointer;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);

  &.is-hidden {
    opacity: 0.4;

    .entity-graph__chip-name {
      text-decoration: line-through;
    }
  }
}

.entity-graph__chip-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}

.entity-graph__chip-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entity-graph__chip-count {
  color: var(--td-text-color-secondary);
}

.entity-graph__canvas {
  position: relative;
  flex: 1;
  min-height: 0;
  border-top: 1px solid var(--td-border-level-1-color);
  overflow: hidden;
  user-select: none;
}

.entity-graph__svg {
  display: block;
  width: 100%;
  height: 100%;
  cursor: grab;
  touch-action: none;

  &:active {
    cursor: grabbing;
  }
}

.entity-graph__edge {
  stroke: var(--td-text-color-disabled);
  stroke-opacity: 0.35;
  stroke-width: 1;

  &.is-active {
    stroke: var(--td-brand-color);
    stroke-opacity: 0.9;
    stroke-width: 1.6;
  }
}

.entity-graph__edge-label {
  fill: var(--td-text-color-secondary);
  font-size: var(--app-text-2xs);
  text-anchor: middle;
  paint-order: stroke;
  stroke: var(--td-bg-color-container);
  stroke-width: 3px;
}

.entity-graph__node {
  cursor: pointer;

  &:focus-visible {
    outline: none;

    circle {
      stroke: var(--td-brand-color);
      stroke-width: 3;
    }
  }

  circle {
    stroke: var(--td-bg-color-container);
    stroke-width: 1.5;
    transition: stroke var(--app-motion-fast);
  }

  &.is-selected circle {
    stroke: var(--td-brand-color);
    stroke-width: 3;
  }

  &.is-dimmed {
    opacity: 0.18;
  }
}

.entity-graph__label {
  fill: var(--td-text-color-primary);
  font-size: var(--app-text-xs);
  text-anchor: middle;
  paint-order: stroke;
  stroke: var(--td-bg-color-container);
  stroke-width: 3px;
  pointer-events: none;
}

.entity-graph__mask {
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

.entity-graph__mask--error {
  color: var(--td-error-color);
}

.entity-graph__mask-title {
  margin: 0;
  font-size: var(--app-text-base);
  font-weight: 600;
  color: var(--td-text-color-primary);
}

.entity-graph__mask-text {
  margin: 0;
  font-size: var(--app-text-md);
  max-width: 420px;
  text-align: center;
}

// 代表性失败原因：等宽 + 可横向滚动，便于用户把原文贴给管理员定位
.entity-graph__mask-reason {
  margin: 0;
  max-width: 520px;
  padding: 6px 10px;
  font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace;
  font-size: var(--app-text-sm);
  line-height: 1.5;
  color: var(--td-error-color);
  background: var(--td-error-color-1);
  border-radius: var(--td-radius-default);
  word-break: break-all;
  max-height: 96px;
  overflow-y: auto;
}

// 失败文档清单：空态里的可行动列表，每行一份文档 + 就地重新解析入口
.entity-graph__failed-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  width: min(560px, calc(100% - 48px));
  max-height: 260px;
  overflow-y: auto;
  padding: 2px;
}

.entity-graph__failed-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  background: var(--td-bg-color-secondarycontainer);
  border: 1px solid var(--td-component-border);
  border-radius: var(--td-radius-medium);
}

.entity-graph__failed-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
  text-align: left;
}

.entity-graph__failed-title {
  font-size: var(--app-text-md);
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entity-graph__failed-reason {
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entity-graph__failed-more {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
  text-align: center;
}

.entity-graph__partial-tag {
  cursor: help;
}

.entity-graph__detail {
  position: absolute;
  top: 12px;
  left: 12px;
  width: 280px;
  max-height: calc(100% - 24px);
  overflow-y: auto;
  padding: 10px 12px;
  border-radius: var(--app-radius-md, 6px);
  border: 1px solid var(--td-border-level-1-color);
  background: var(--td-bg-color-container);
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.08);
  z-index: 5;
}

.entity-graph__detail-head {
  display: flex;
  align-items: center;
  gap: 6px;
}

.entity-graph__detail-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  flex-shrink: 0;
}

.entity-graph__detail-name {
  margin: 0;
  font-weight: 600;
  font-size: var(--app-text-md);
  color: var(--td-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entity-graph__detail-close {
  margin-left: auto;
  border: none;
  background: transparent;
  cursor: pointer;
  color: var(--td-text-color-secondary);
  padding: 0;

  &:hover {
    color: var(--td-text-color-primary);
  }
}

.entity-graph__detail-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 8px;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}

.entity-graph__detail-label {
  color: var(--td-text-color-secondary);
}

.entity-graph__detail-attrs {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 8px;
}

.entity-graph__detail-sub {
  margin: 10px 0 4px;
  font-size: var(--app-text-sm);
  font-weight: 600;
  color: var(--td-text-color-secondary);
}

.entity-graph__detail-relations {
  list-style: none;
  margin: 0;
  padding: 0;
  max-height: 220px;
  overflow-y: auto;

  li {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 4px 6px;
    border-radius: var(--app-radius-xs);
    cursor: pointer;
    font-size: var(--app-text-sm);

    &:hover {
      background: var(--td-bg-color-container-hover);
    }
  }
}

.entity-graph__rel-type {
  flex-shrink: 0;
  color: var(--td-brand-color);
}

.entity-graph__rel-other {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--td-text-color-primary);
}

.entity-graph__detail-empty {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
}
</style>
