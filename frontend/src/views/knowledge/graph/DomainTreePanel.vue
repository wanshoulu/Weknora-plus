<template>
  <div class="domain-tree">
    <!-- 树工具条：全部展开 / 全部收起 -->
    <div class="domain-tree__toolbar">
      <t-button size="small" variant="text" @click="expandAll">
        {{ t('knowledgeEditor.graphExplorer.treeExpandAll') }}
      </t-button>
      <t-button size="small" variant="text" @click="collapseAll">
        {{ t('knowledgeEditor.graphExplorer.treeCollapseAll') }}
      </t-button>
    </div>
    <div class="domain-tree__body">
      <template v-for="row in visibleRows" :key="row.id">
          <!-- 父行（有子的行）：箭头切换 + 选中跳转 -->
          <div
            v-if="row.hasChildren"
            class="domain-tree__row domain-tree__row--branch"
            :class="{ 'is-selected': selectedId === row.id }"
            :style="{ paddingLeft: 4 + row.depth * 14 + 'px' }"
            @click="$emit('select', row.id)"
          >
            <button
              type="button"
              class="domain-tree__toggle"
              @click.stop="toggle(row.id)"
            >
              <t-icon :name="collapsedSet.has(row.id) ? 'caret-right' : 'caret-down'" size="12px" />
            </button>
            <span class="domain-tree__dot" :style="{ background: colorOf(row.type) }" />
            <span class="domain-tree__name" :title="row.name">{{ row.name }}</span>
            <span class="domain-tree__count">{{ childCount(row.id) }}</span>
          </div>
          <!-- 叶行（无子）：直接选中跳转 -->
          <div
            v-else
            class="domain-tree__row"
            :class="{ 'is-selected': selectedId === row.id }"
            :style="{ paddingLeft: 4 + row.depth * 14 + 22 + 'px' }"
            @click="$emit('select', row.id)"
          >
            <span class="domain-tree__dot" :style="{ background: colorOf(row.type) }" />
            <span class="domain-tree__name" :title="row.name">{{ row.name }}</span>
          </div>
      </template>
      <!-- 其他未纳入骨架的节点（搜索命中等）按类型扶底分组 -->
      <template v-if="!domainGroups.length && orphansByType.length">
        <div v-for="g in orphansByType" :key="g.type" class="domain-tree__group">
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
      </template>
      <p v-if="!domainGroups.length && !orphansByType.length" class="domain-tree__empty">
        {{ t('knowledgeEditor.graphExplorer.treeEmpty') }}
      </p>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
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

/* ---------- 折叠状态 ---------- */
const collapsedSet = ref<Set<string>>(new Set());
const toggle = (id: string) => {
  const next = new Set(collapsedSet.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  collapsedSet.value = next;
};
const expandAll = () => { collapsedSet.value = new Set(); };
const collapseAll = () => {
  // 收起所有“有子的”行（保留根与一级展开）
  const next = new Set<string>();
  for (const [id, kids] of props.childrenOf) {
    if (kids.length && !depthOf(id) || (kids.length && depthOf(id) > 0)) next.add(id);
  }
  // 简化：收起除根以外所有分支
  collapsedSet.value = next;
};
const depthOf = (id: string): number => {
  // 从根向下算深度（在 flatten 时已给出，这里从 rows 查）
  for (const g of domainGroups.value) {
    const row = g.rows.find(r => r.id === id);
    if (row) return row.depth;
  }
  return -1;
};
const childCount = (id: string) => (props.childrenOf.get(id) || []).length;

/** 父行被收起时，其子孙全部隐藏 */
const isHiddenByCollapse = (parentId: string | null): boolean => {
  let cur = parentId;
  while (cur) {
    if (collapsedSet.value.has(cur)) return true;
    cur = parentOf.value.get(cur) || null;
  }
  return false;
};

const nodeById = computed(() => {
  const m = new Map<string, { id: string; name: string; type: string }>();
  for (const n of props.nodes) m.set(n.id, n);
  return m;
});
const parentOf = computed(() => {
  const m = new Map<string, string>();
  props.childrenOf.forEach((kids, parent) => kids.forEach(k => m.set(k, parent)));
  return m;
});

interface TreeRow {
  id: string;
  name: string;
  type: string;
  depth: number;
  hasChildren: boolean;
  parentId: string | null;
}
/* 全量递归展平（带 depth）；折叠过滤在渲染层用 isHiddenByCollapse */
const domainGroups = computed<Array<{ domain: string; label: string; rows: TreeRow[] }>>(() => {
  const hasParent = new Set<string>();
  props.childrenOf.forEach(kids => kids.forEach(k => hasParent.add(k)));
  const visited = new Set<string>();
  const rows: TreeRow[] = [];
  const flatten = (id: string, name: string, type: string, depth: number, parentId: string | null) => {
    if (visited.has(id)) return;
    visited.add(id);
    const kids = props.childrenOf.get(id) || [];
    rows.push({ id, name, type, depth, hasChildren: kids.length > 0, parentId });
    for (const kid of kids) {
      const kn = nodeById.value.get(kid);
      if (kn) flatten(kn.id, kn.name, kn.type, depth + 1, id);
    }
  };
  const hasChildSet = new Set(props.childrenOf.keys());
  for (const n of props.nodes) {
    if (hasChildSet.has(n.id) && !hasParent.has(n.id)) {
      flatten(n.id, n.name, n.type, 0, null);
    }
  }
  if (!rows.length) return [];
  return [{ domain: 'main', label: '', rows }];
});

/** 未纳入树骨架的节点按类型扶底 */
const orphansByType = computed(() => {
  if (domainGroups.value.length) return [];
  const inTree = new Set<string>();
  for (const g of domainGroups.value) g.rows.forEach(r => inTree.add(r.id));
  const groups = new Map<string, { id: string; name: string; type: string }[]>();
  for (const n of props.nodes) {
    if (inTree.has(n.id)) continue;
    const k = n.type || 'other';
    if (!groups.has(k)) groups.set(k, []);
    groups.get(k)!.push(n);
  }
  return [...groups.entries()].map(([type, nodes]) => ({ type, label: type, nodes }));
});

/** 可见行（折叠过滤后） */
const visibleRows = computed(() => {
  if (!domainGroups.value.length) return [];
  const rows = domainGroups.value[0].rows.filter(r => !isHiddenByCollapse(r.parentId));
  return rows;
});

const colorOf = (type: string) => props.nodeColors?.[type] || '#8C96A5';

/** 选中节点的子孙行自动展开 */
watch(() => props.selectedId, id => {
  if (!id) return;
  const next = new Set(collapsedSet.value);
  let cur = parentOf.value.get(id);
  while (cur) {
    next.delete(cur);
    cur = parentOf.value.get(cur);
  }
  collapsedSet.value = next;
});

/** 新文档加载时默认展开前两层（根+一级），深层折叠 */
watch(() => props.nodes, () => {
  const next = new Set<string>();
  if (domainGroups.value.length) {
    for (const r of domainGroups.value[0].rows) {
      if (r.hasChildren && r.depth >= 1) next.add(r.id);
    }
  }
  collapsedSet.value = next;
}, { immediate: true });
</script>

<style lang="less" scoped>
.domain-tree {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.domain-tree__toolbar {
  flex-shrink: 0;
  display: flex;
  gap: 4px;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--td-component-stroke);
}
.domain-tree__body {
  flex: 1;
  overflow-y: auto;
  margin-top: 6px;
}
.domain-tree__group-title {
  margin: 8px 0 4px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  font-weight: 500;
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
}
.domain-tree__row--flat {
  padding-left: 6px;
}
.domain-tree__toggle {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--td-text-color-secondary);
  cursor: pointer;
  border-radius: var(--td-radius-small);
  &:hover { background: var(--td-bg-color-secondarycontainer-hover); }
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
.domain-tree__count {
  flex-shrink: 0;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  background: var(--td-bg-color-secondarycontainer);
  border-radius: var(--app-radius-md);
  padding: 0 5px;
  min-width: 16px;
  text-align: center;
}
.domain-tree__empty {
  text-align: center;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-xs);
  padding: 16px 0;
}
</style>
