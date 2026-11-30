<template>
  <div class="scene-view">
    <div v-for="(scene, i) in scenes" :key="i" class="scene-view__card">
      <div class="scene-view__card-head">
        <t-tag size="small" :theme="isKnowledge(scene) ? 'success' : 'primary'" variant="light">
          {{ String(scene.scene_type || '未设置') }}
        </t-tag>
        <t-tag v-if="scene.execution_mode" size="small" variant="outline">
          {{ String(scene.execution_mode) }}
        </t-tag>
        <span class="scene-view__idx">#{{ i + 1 }}</span>
      </div>
      <div v-if="aliasesOf(scene)" class="scene-view__row">
        <span class="scene-view__label">别名</span>
        <div class="scene-view__tags">
          <t-tag v-for="a in aliasList(scene)" :key="a" size="small" variant="light">{{ a }}</t-tag>
        </div>
      </div>
      <div v-if="semanticOf(scene, 'when_to_use') || semanticOf(scene, 'definition')" class="scene-view__row">
        <span class="scene-view__label">语义定义</span>
        <span class="scene-view__value">{{ semanticOf(scene, 'when_to_use') || semanticOf(scene, 'definition') }}</span>
      </div>
      <div v-if="String(scene.user_goal || '')" class="scene-view__row">
        <span class="scene-view__label">用户目标</span>
        <span class="scene-view__value">{{ String(scene.user_goal) }}</span>
      </div>
      <div v-if="String(scene.action_code || '')" class="scene-view__row">
        <span class="scene-view__label">动作码</span>
        <span class="scene-view__value">{{ String(scene.action_code) }}</span>
      </div>
      <div v-if="answerOf(scene, 'type') || answerOf(scene, 'policy')" class="scene-view__row">
        <span class="scene-view__label">应答</span>
        <span class="scene-view__value">{{ [answerOf(scene, 'type'), answerOf(scene, 'policy')].filter(Boolean).join(' · ') }}</span>
      </div>
      <div v-if="String(scene.description || '')" class="scene-view__row">
        <span class="scene-view__label">说明</span>
        <span class="scene-view__value">{{ String(scene.description) }}</span>
      </div>
    </div>
    <p v-if="!scenes.length" class="scene-view__empty">暂无场景</p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';

const props = defineProps<{
  /** scenes 原始值：JSON 字符串或数组（浏览态只读渲染） */
  modelValue: unknown;
}>();

const KNOWLEDGE_TYPES = ['ASK', 'HELP'];
type Scene = Record<string, unknown>;

const scenes = computed<Scene[]>(() => {
  const raw = props.modelValue;
  if (raw == null || raw === '') return [];
  let arr: unknown;
  if (typeof raw === 'string') {
    try { arr = JSON.parse(raw); } catch { return []; }
  } else {
    arr = raw;
  }
  return Array.isArray(arr) ? arr.filter(x => x && typeof x === 'object') : [];
});

const isKnowledge = (scene: Scene) => KNOWLEDGE_TYPES.includes(String(scene.scene_type || ''));
const aliasesOf = (scene: Scene) => {
  const aliases = (scene.retrieval_profile as Record<string, unknown> | undefined)?.aliases;
  return Array.isArray(aliases) ? aliases.join(', ') : '';
};
const aliasList = (scene: Scene) => {
  const aliases = (scene.retrieval_profile as Record<string, unknown> | undefined)?.aliases;
  return Array.isArray(aliases) ? aliases.slice(0, 8).map(String) : [];
};
const semanticOf = (scene: Scene, key: string) => {
  const sem = scene.semantic_definition as Record<string, unknown> | undefined;
  return String(sem?.[key] ?? '');
};
const answerOf = (scene: Scene, key: string) => {
  const ans = scene.answer as Record<string, unknown> | undefined;
  return String(ans?.[key] ?? '');
};
</script>

<style scoped lang="less">
.scene-view {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
/* 场景卡：左侧一条细色条标识场景，内部靠留白分组，不再叠一层灰底卡片 */
.scene-view__card {
  border: 1px solid var(--td-component-stroke);
  border-left: 2px solid var(--td-brand-color);
  border-radius: var(--app-radius-xs);
  padding: 10px 12px;
  background: var(--td-bg-color-container);
}
.scene-view__card-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
}
.scene-view__idx {
  margin-left: auto;
  font-size: var(--app-text-2xs);
  font-variant-numeric: tabular-nums;
  color: var(--td-text-color-placeholder);
}
.scene-view__row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  font-size: var(--app-text-sm);
  line-height: 1.65;
  & + & {
    margin-top: 6px;
  }
}
.scene-view__label {
  flex-shrink: 0;
  width: 56px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  letter-spacing: 0.02em;
  padding-top: 1px;
}
.scene-view__value {
  flex: 1;
  min-width: 0;
  color: var(--td-text-color-primary);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
.scene-view__tags {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.scene-view__empty {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
  text-align: center;
  padding: 10px 0;
}
</style>
