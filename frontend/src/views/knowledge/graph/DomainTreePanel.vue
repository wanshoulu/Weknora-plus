<template>
  <div class="domain-tree">
    <t-input
      v-model="query"
      size="small"
      clearable
      :placeholder="t('knowledgeEditor.graphExplorer.treeSearch')"
      class="domain-tree__search"
    >
      <template #prefix-icon><t-icon name="search" size="14px" /></template>
    </t-input>
    <div class="domain-tree__body">
      <!-- 搜索结果: 扁平列表 -->
      <template v-if="filteredNodes.length">
        <div
          v-for="n in filteredNodes"
          :key="n.id"
          class="domain-tree__row domain-tree__row--flat"
          @click="$emit('select', n.id)"
        >
          <span class="domain-tree__dot" :style="{ background: colorOf(n.type) }" />
          <span class="domain-tree__name" :title="n.name">{{ n.name }}</span>
        </div>
      </template>
      <!-- 默认: 分域树 -->
      <template v-else>
        <div v-for="group in domainGroups" :key="group.domain" class="domain-tree__group">
          <p class="domain-tree__group-title">{{ group.domain }}</p>
          <template v-for="root in group.roots" :key="root.id">
            <div
              class="domain-tree__row"
              :class="{ 'is-selected': selectedId === root.id }"
              :style="{ paddingLeft: 6 + 'px' }"
              @click="$emit('select', root.id)"
            >
              <span class="domain-tree__caret" v-if="root.children.length">▸</span>
              <span class="domain-tree__dot" :style="{ background: colorOf(root.type) }" />
              <span class="domain-tree__name" :title="root.name">{{ root.name }}</span>
            </div>
            <template v-for="child in root.children" :key="child.id">
              <div
                class="domain-tree__row is-child"
                :class="{ 'is-selected': selectedId === child.id }"
                @click="$emit('select', child.id)"
              >
                <span class="domain-tree__dot" :style="{ background: colorOf(child.type) }" />
                <span class="domain-tree__name" :title="child.name">{{ child.name }}</span>
              </div>
            </template>
          </template>
        </div>
        <!-- 树骨架为空（模板缺失）：兜底按类型分组扁平展示 -->
        <template v-if="!domainGroups.length">
          <div v-for="g in nodesByType" :key="g.type" class="domain-tree__group">
            <p class="domain-tree__group-title">{{ g.label }}</p>
            <div
              v-for="n in g.nodes"
              :key="n.id"
              class="domain-tree__row domain-tree__row--flat"
              :class="{ 'is-selected': selectedId === n.id }"
              @click="$emit('select', n.id)"
            >
              <span class="domain-tree__dot" :style="{ background: colorOf(n.type) }" />
              <span class="domain-tree__name" :title="n.name">{{ n.name }}</span>
            </div>
          </div>
          <p v-if="!nodesByType.length" class="domain-tree__empty">
            {{ t('knowledgeEditor.graphExplorer.treeEmpty') }}
          </p>
        </template>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';

const props = defineProps<{
  nodes: Array<{ id: string; name: string; type: string }>;
  /** 树骨架邻接表：父 id → 子 id[] */
  childrenOf: Map<string, string[]>;
  nodeColors?: Record<string, string>;
  selectedId?: string;
}>();
defineEmits<{ (e: 'select', nodeId: string): void }>();

const { t } = useI18n();
const query = ref('');

const nodeById = computed(() => {
  const m = new Map<string, { id: string; name: string; type: string }>();
  for (const n of props.nodes) m.set(n.id, n);
  return m;
});

interface TreeRow {
  id: string;
  name: string;
  type: string;
  children: Array<{ id: string; name: string; type: string }>;
}
const domainGroups = computed<Array<{ domain: string; roots: TreeRow[] }>>(() => {
  const hasParent = new Set<string>();
  props.childrenOf.forEach(kids => kids.forEach(k => hasParent.add(k)));
  // 根 = 有子无父
  const out: Array<{ domain: string; roots: TreeRow[] }> = [];
  const seenRoot = new Set<string>();
  for (const n of props.nodes) {
    if (!props.childrenOf.has(n.id) || hasParent.has(n.id) || seenRoot.has(n.id)) continue;
    seenRoot.add(n.id);
    const children = (props.childrenOf.get(n.id) || [])
      .map(id => nodeById.value.get(id))
      .filter((c): c is { id: string; name: string; type: string } => !!c)
      .map(c => ({ id: c.id, name: c.name, type: c.type }));
    const domain = domainOf(n);
    let g = out.find(x => x.domain === domain);
    if (!g) { g = { domain, roots: [] }; out.push(g); }
    g.roots.push({ id: n.id, name: n.name, type: n.type, children });
  }
  return out;
});

const domainOf = (n: { type: string }) => n.type || 'other';

/** 兜底分组：树骨架为空时按类型分组扁平列出全部节点 */
const nodesByType = computed(() => {
  if (domainGroups.value.length) return [];
  const groups = new Map<string, { id: string; name: string; type: string }[]>();
  for (const n of props.nodes) {
    const k = n.type || 'other';
    if (!groups.has(k)) groups.set(k, []);
    groups.get(k)!.push(n);
  }
  return [...groups.entries()].map(([type, nodes]) => ({ type, label: type, nodes }));
});

const filteredNodes = computed(() => {
  const q = query.value.trim().toLowerCase();
  if (!q) return [];
  return props.nodes.filter(n => n.name.toLowerCase().includes(q)).slice(0, 50);
});

const colorOf = (type: string) => props.nodeColors?.[type] || '#5B8FF9';
</script>

<style lang="less" scoped>
.domain-tree {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.domain-tree__search {
  flex-shrink: 0;
}
.domain-tree__body {
  flex: 1;
  overflow-y: auto;
  margin-top: 8px;
}
.domain-tree__group-title {
  margin: 10px 0 4px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  font-weight: 500;
  text-transform: uppercase;
}
.domain-tree__row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 6px;
  border-radius: var(--app-radius-sm);
  cursor: pointer;
  font-size: var(--app-text-xs);
  &:hover { background: var(--td-bg-color-secondarycontainer); }
  &.is-selected { background: var(--td-brand-color-light); }
  &.is-child { padding-left: 22px; }
}
.domain-tree__row--flat {
  padding-left: 6px;
}
.domain-tree__caret {
  flex-shrink: 0;
  color: var(--td-text-color-placeholder);
  font-size: 10px;
}
.domain-tree__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.domain-tree__name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--td-text-color-primary);
}
.domain-tree__empty {
  text-align: center;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-xs);
  padding: 16px 0;
}
</style>
