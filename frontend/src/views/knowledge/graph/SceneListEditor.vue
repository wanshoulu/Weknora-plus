# SceneListEditor.vue — scenes 字段专用卡片编辑器（对齐 graph-builder SceneListEditor.tsx）
# 数据双向：JSON 字符串/数组 <-> 卡片数组，change 时序列化回 props

<template>
  <div class="scene-editor">
    <div v-for="(scene, i) in scenes" :key="i" class="scene-editor__card">
      <div class="scene-editor__card-head">
        <t-tag size="small" :theme="isKnowledge(scene) ? 'success' : 'primary'" variant="light">
          {{ String(scene.scene_type || '未设置') }}
        </t-tag>
        <t-tag v-if="dupType(scene)" size="small" theme="danger" variant="light">重复</t-tag>
        <span class="scene-editor__card-idx">#{{ i + 1 }}</span>
        <t-button
          v-if="!readonly"
          size="small" variant="text" theme="danger"
          class="scene-editor__card-del"
          @click="removeScene(i)"
        >
          <template #icon><t-icon name="delete" size="14px" /></template>
        </t-button>
      </div>

      <div class="scene-editor__grid">
        <label class="scene-editor__field">
          <span class="scene-editor__field-label">scene_type <em>*</em></span>
          <t-select
            :value="String(scene.scene_type || '')"
            :options="SCENE_TYPES.map(x => ({ label: x, value: x }))"
            size="small"
            :readonly="readonly"
            @change="(v: unknown) => patch(i, { scene_type: String(v) })"
          />
        </label>

        <label class="scene-editor__field">
          <span class="scene-editor__field-label">执行模式</span>
          <t-select
            :value="String(scene.execution_mode || defaultMode(scene))"
            :options="EXECUTION_MODES.map(x => ({ label: x, value: x }))"
            size="small"
            :readonly="readonly"
            @change="(v: unknown) => patch(i, { execution_mode: String(v) })"
          />
        </label>

        <label class="scene-editor__field scene-editor__field--wide">
          <span class="scene-editor__field-label">别名 aliases（逗号分隔）</span>
          <t-input
            :value="aliasesOf(scene)"
            size="small"
            :readonly="readonly"
            placeholder="如：查资产, 看总资产"
            @change="(v: string) => patchAliases(i, v)"
          />
        </label>

        <label class="scene-editor__field scene-editor__field--wide">
          <span class="scene-editor__field-label">场景描述</span>
          <t-input
            :value="semanticOf(scene, 'description')"
            size="small"
            :readonly="readonly"
            placeholder="该场景下用户想完成什么"
            @change="(v: string) => patchSemantic(i, 'description', v)"
          />
        </label>

        <label class="scene-editor__field">
          <span class="scene-editor__field-label">userGoal</span>
          <t-input
            :value="semanticOf(scene, 'userGoal')"
            size="small"
            :readonly="readonly"
            @change="(v: string) => patchSemantic(i, 'userGoal', v)"
          />
        </label>

        <label class="scene-editor__field">
          <span class="scene-editor__field-label">actionCode <em>*</em></span>
          <t-input
            :value="String(scene.actionCode || '')"
            size="small"
            :readonly="readonly"
            placeholder="小写动作码"
            @change="(v: string) => patch(i, { actionCode: v })"
          />
        </label>

        <label class="scene-editor__field" v-if="isKnowledge(scene)">
          <span class="scene-editor__field-label">answer.type</span>
          <t-select
            :value="answerOf(scene, 'type')"
            :options="ANSWER_TYPES.map(x => ({ label: x, value: x }))"
            size="small"
            :readonly="readonly"
            @change="(v: unknown) => patchAnswer(i, 'type', String(v))"
          />
        </label>

        <label class="scene-editor__field" v-if="isKnowledge(scene)">
          <span class="scene-editor__field-label">answer.policy</span>
          <t-select
            :value="answerOf(scene, 'policy')"
            :options="ANSWER_POLICIES.map(x => ({ label: x, value: x }))"
            size="small"
            :readonly="readonly"
            @change="(v: unknown) => patchAnswer(i, 'policy', String(v))"
          />
        </label>
      </div>
    </div>

    <t-button
      v-if="!readonly"
      variant="dashed"
      size="small"
      block
      class="scene-editor__add"
      @click="addScene"
    >
      <template #icon><t-icon name="add" /></template>
      {{ t('knowledgeEditor.graphExplorer.sceneAdd') }}
    </t-button>
    <p v-if="!scenes.length" class="scene-editor__empty">
      {{ t('knowledgeEditor.graphExplorer.sceneEmpty') }}
    </p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';

const props = defineProps<{
  /** scenes 原始值：JSON 字符串或数组 */
  modelValue: unknown;
  readonly?: boolean;
}>();
const emit = defineEmits<{ (e: 'change', v: string): void }>();

const { t } = useI18n();

const SCENE_TYPES = ['ASK', 'QUERY', 'DO', 'CHANGE', 'CANCEL', 'HELP', 'TRANSFER', 'REPAY'];
const EXECUTION_MODES = ['read-execute', 'confirm-required', 'knowledge-only', 'multi_intent', 'navigation-only', 'unavailable'];
const ANSWER_TYPES = ['faq', 'rag'];
const ANSWER_POLICIES = ['direct_answer_or_recommend_entry', 'single_best'];
const KNOWLEDGE_TYPES = ['ASK', 'HELP'];
const DEFAULT_MODE: Record<string, string> = {
  QUERY: 'read-execute', DO: 'confirm-required', CHANGE: 'confirm-required',
  CANCEL: 'confirm-required', ASK: 'knowledge-only', HELP: 'knowledge-only',
};

type Scene = Record<string, unknown>;

/* 原始值 -> 卡片数组（容错：JSON 字符串 / 数组 / 空都归一为对象数组） */
const scenes = computed<Scene[]>(() => {
  const raw = props.modelValue;
  if (raw == null || raw === '') return [];
  let arr: unknown;
  if (typeof raw === 'string') {
    try { arr = JSON.parse(raw); } catch { return []; }
  } else {
    arr = raw;
  }
  if (!Array.isArray(arr)) return [];
  return arr.filter((x): x is Scene => !!x && typeof x === 'object');
});

const typeCounts = computed(() => {
  const m: Record<string, number> = {};
  for (const s of scenes.value) {
    const k = String(s.scene_type || '');
    m[k] = (m[k] || 0) + 1;
  }
  return m;
});
const dupType = (scene: Scene) => typeCounts.value[String(scene.scene_type || '')] > 1;
const isKnowledge = (scene: Scene) => KNOWLEDGE_TYPES.includes(String(scene.scene_type || ''));
const defaultMode = (scene: Scene) => DEFAULT_MODE[String(scene.scene_type || '')] || 'read-execute';

const aliasesOf = (scene: Scene) => {
  const aliases = (scene.retrieval_profile as Record<string, unknown> | undefined)?.aliases;
  return Array.isArray(aliases) ? aliases.join(', ') : '';
};
const semanticOf = (scene: Scene, key: string) => {
  const sem = scene.semantic_definition as Record<string, unknown> | undefined;
  return String(sem?.[key] ?? '');
};
const answerOf = (scene: Scene, key: string) => {
  const ans = scene.answer as Record<string, unknown> | undefined;
  return String(ans?.[key] ?? '');
};

/* 修改后立即序列化回父组件（保持 textarea/JSON 存储不变） */
const serialize = (next: Scene[]) => {
  emit('change', JSON.stringify(next));
};
const patch = (i: number, kv: Partial<Scene>) => {
  const next = scenes.value.map((s, idx) => (idx === i ? { ...s, ...kv } : s));
  serialize(next);
};
const patchAliases = (i: number, raw: string) => {
  const list = raw.split(/[,，]/).map(s => s.trim()).filter(Boolean);
  const next = scenes.value.map((s, idx) => {
    if (idx !== i) return s;
    const profile = { ...((s.retrieval_profile as Record<string, unknown>) || {}), aliases: list };
    return { ...s, retrieval_profile: profile };
  });
  serialize(next);
};
const patchSemantic = (i: number, key: string, v: string) => {
  const next = scenes.value.map((s, idx) => {
    if (idx !== i) return s;
    const sem = { ...((s.semantic_definition as Record<string, unknown>) || {}), [key]: v };
    return { ...s, semantic_definition: sem };
  });
  serialize(next);
};
const patchAnswer = (i: number, key: string, v: string) => {
  const next = scenes.value.map((s, idx) => {
    if (idx !== i) return s;
    const ans = { ...((s.answer as Record<string, unknown>) || {}), [key]: v };
    return { ...s, answer: ans };
  });
  serialize(next);
};
const addScene = () => {
  serialize([...scenes.value, { scene_type: 'QUERY', execution_mode: 'read-execute' }]);
};
const removeScene = (i: number) => {
  serialize(scenes.value.filter((_, idx) => idx !== i));
};
</script>

<style lang="less" scoped>
.scene-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.scene-editor__card {
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm);
  padding: 8px;
}
.scene-editor__card-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
}
.scene-editor__card-idx {
  flex: 1;
  font-size: 10px;
  color: var(--td-text-color-placeholder);
}
.scene-editor__grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px 8px;
}
.scene-editor__field {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.scene-editor__field--wide {
  grid-column: span 2;
}
.scene-editor__field-label {
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  em {
    color: var(--td-error-color);
    font-style: normal;
    margin-left: 2px;
  }
}
.scene-editor__empty {
  text-align: center;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  padding: 8px 0;
}
</style>
