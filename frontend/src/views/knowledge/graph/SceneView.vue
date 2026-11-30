<template>
  <div class="scene-view">
    <!-- 场景卡（graph-builder SceneCard 同款：折叠卡 + 全字段编辑） -->
    <div v-for="(scene, i) in scenes" :key="i" class="scene-view__card" :class="{ 'is-open': openSet.has(i) }">
      <button type="button" class="scene-view__head" @click="toggle(i)">
        <t-tag size="small" :theme="isKnowledge(scene) ? 'success' : 'primary'" variant="light">
          {{ String(scene.scene_type || '未设置') }}
        </t-tag>
        <span class="scene-view__head-desc" :title="semanticOf(scene, 'description')">{{ headDesc(scene) }}</span>
        <t-tag size="small" :theme="aliasCount(scene) >= 3 ? 'success' : 'danger'" variant="light">
          {{ aliasCount(scene) }} 别名
        </t-tag>
        <t-tag v-if="dupType(scene)" size="small" theme="danger" variant="light">重复类型</t-tag>
        <span class="scene-view__chevron">▸</span>
      </button>
      <div v-if="openSet.has(i)" class="scene-view__body">
        <div class="scene-view__row3">
          <label class="scene-view__f">
            <span class="scene-view__fl">scene_type <em>*</em></span>
            <t-select
              :value="String(scene.scene_type || '')"
              :options="SCENE_TYPES.map(x => ({ label: x, value: x }))"
              size="small"
              @change="(v: unknown) => patchScene(i, { scene_type: String(v) })"
            />
          </label>
          <label class="scene-view__f">
            <span class="scene-view__fl">执行模式</span>
            <t-select
              :value="executionOf(scene).executionMode || defaultMode(scene)"
              :options="EXECUTION_MODES.map(x => ({ label: x, value: x }))"
              size="small"
              @change="(v: unknown) => patchNested(i, 'execution_binding', { executionMode: String(v) })"
            />
          </label>
          <label class="scene-view__f">
            <span class="scene-view__fl">readiness</span>
            <t-select
              :value="executionOf(scene).readiness || undefined"
              :options="[{ label: 'ready', value: 'ready' }, { label: 'planned', value: 'planned' }]"
              size="small" clearable
              @change="(v: unknown) => patchNested(i, 'execution_binding', { readiness: String(v ?? '') })"
            />
          </label>
        </div>
        <label class="scene-view__f">
          <span class="scene-view__fl">用户目标 userGoal</span>
          <t-input :value="semanticOf(scene, 'userGoal')" size="small" placeholder="一句话：用户想达成什么"
            @change="(v: string) => patchNested(i, 'semantic_definition', { userGoal: v })" />
        </label>
        <label class="scene-view__f">
          <span class="scene-view__fl">场景描述 <em>*</em>（≥8字，全图唯一）</span>
          <t-textarea :value="semanticOf(scene, 'description')" size="small" :autosize="{ minRows: 2, maxRows: 4 }"
            placeholder="该场景下用户想完成什么"
            @change="(v: string) => patchNested(i, 'semantic_definition', { description: v })" />
        </label>
        <label class="scene-view__f">
          <span class="scene-view__fl">业务边界 boundaryDefinition</span>
          <t-textarea :value="semanticOf(scene, 'boundaryDefinition')" size="small" :autosize="{ minRows: 2, maxRows: 3 }"
            placeholder="业务功能说明的补充，不参与向量化"
            @change="(v: string) => patchNested(i, 'semantic_definition', { boundaryDefinition: v })" />
        </label>
        <div class="scene-view__f">
          <span class="scene-view__fl">相似问 aliases <em>*</em>（{{ aliasCount(scene) }}/≥3）</span>
          <div class="scene-view__tags">
            <span v-for="a in tagArrayOf(retrievalOf(scene).aliases)" :key="a" class="scene-view__tag">
              {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'retrieval_profile', 'aliases', a)">✕</button>
            </span>
            <input class="scene-view__tag-add" placeholder="回车添加" @keydown.enter.prevent="addTag($event, i, 'retrieval_profile', 'aliases')" />
          </div>
        </div>
        <div class="scene-view__f">
          <span class="scene-view__fl">召回词 recallTerms</span>
          <div class="scene-view__tags">
            <span v-for="a in tagArrayOf(retrievalOf(scene).recallTerms)" :key="a" class="scene-view__tag">
              {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'retrieval_profile', 'recallTerms', a)">✕</button>
            </span>
            <input class="scene-view__tag-add" placeholder="回车添加" @keydown.enter.prevent="addTag($event, i, 'retrieval_profile', 'recallTerms')" />
          </div>
        </div>
        <div class="scene-view__f">
          <span class="scene-view__fl">负例 negativeExamples（≥2）</span>
          <div class="scene-view__tags">
            <span v-for="a in tagArrayOf(retrievalOf(scene).negativeExamples)" :key="a" class="scene-view__tag">
              {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'retrieval_profile', 'negativeExamples', a)">✕</button>
            </span>
            <input class="scene-view__tag-add" placeholder="回车添加" @keydown.enter.prevent="addTag($event, i, 'retrieval_profile', 'negativeExamples')" />
          </div>
        </div>
        <div class="scene-view__f">
          <span class="scene-view__fl">易混场景 confusableIntents</span>
          <div class="scene-view__tags">
            <span v-for="a in tagArrayOf(semObj(scene).confusableIntents)" :key="a" class="scene-view__tag">
              {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'semantic_definition', 'confusableIntents', a)">✕</button>
            </span>
            <input class="scene-view__tag-add" placeholder="节点id#场景" @keydown.enter.prevent="addTag($event, i, 'semantic_definition', 'confusableIntents')" />
          </div>
        </div>
        <div class="scene-view__f">
          <span class="scene-view__fl">消歧提示 disambiguationHints</span>
          <div class="scene-view__tags">
            <span v-for="a in tagArrayOf(semObj(scene).disambiguationHints)" :key="a" class="scene-view__tag">
              {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'semantic_definition', 'disambiguationHints', a)">✕</button>
            </span>
            <input class="scene-view__tag-add" placeholder="回车添加" @keydown.enter.prevent="addTag($event, i, 'semantic_definition', 'disambiguationHints')" />
          </div>
        </div>
        <!-- 问答场景（ASK/HELP）：knowledge_binding -->
        <template v-if="isKnowledge(scene)">
          <label class="scene-view__f">
            <span class="scene-view__fl">标问 standardQuestion（基准说法）</span>
            <t-input :value="String(knowledgeOf(scene).standardQuestion || '')" size="small"
              placeholder="该场景的标准问法"
              @change="(v: string) => patchNested(i, 'knowledge_binding', { standardQuestion: v })" />
          </label>
          <label class="scene-view__f">
            <span class="scene-view__fl">答案 answerText</span>
            <t-textarea :value="String(knowledgeOf(scene).answerText || '')" size="small"
              :autosize="{ minRows: 2, maxRows: 6 }" placeholder="机器人回复的答案正文"
              @change="(v: string) => patchNested(i, 'knowledge_binding', { answerText: v })" />
          </label>
          <div class="scene-view__f">
            <span class="scene-view__fl">answerRefs（FAQ 引用）<em>*</em></span>
            <div class="scene-view__tags">
              <span v-for="a in tagArrayOf(knowledgeOf(scene).answerRefs)" :key="a" class="scene-view__tag">
                {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'knowledge_binding', 'answerRefs', a)">✕</button>
              </span>
              <input class="scene-view__tag-add" placeholder="faq.xxx，回车添加" @keydown.enter.prevent="addTag($event, i, 'knowledge_binding', 'answerRefs')" />
            </div>
          </div>
          <div class="scene-view__row3">
            <label class="scene-view__f">
              <span class="scene-view__fl">answerType</span>
              <t-select :value="knowledgeOf(scene).answerType || undefined"
                :options="ANSWER_TYPES.map(x => ({ label: x, value: x }))" size="small" clearable
                @change="(v: unknown) => patchNested(i, 'knowledge_binding', { answerType: String(v ?? '') })" />
            </label>
            <label class="scene-view__f scene-view__f--wide">
              <span class="scene-view__fl">answerPolicy</span>
              <t-select :value="knowledgeOf(scene).answerPolicy || undefined"
                :options="ANSWER_POLICIES.map(x => ({ label: x, value: x }))" size="small" clearable
                @change="(v: unknown) => patchNested(i, 'knowledge_binding', { answerPolicy: String(v ?? '') })" />
            </label>
          </div>
        </template>
        <!-- 任务场景（QUERY/DO/...）：task_binding + capabilities -->
        <template v-if="isTask(scene)">
          <div class="scene-view__row3">
            <label class="scene-view__f">
              <span class="scene-view__fl">actionCode <em>*</em></span>
              <t-input :value="String(taskOf(scene).actionCode || '')" size="small" placeholder="query/apply…"
                @change="(v: string) => patchNested(i, 'task_binding', { actionCode: v.toLowerCase() })" />
            </label>
            <label class="scene-view__f scene-view__f--wide">
              <span class="scene-view__fl">apiOrWorkflowId</span>
              <t-input :value="String(executionOf(scene).apiOrWorkflowId || '')" size="small" placeholder="须在能力表可解析"
                @change="(v: string) => patchNested(i, 'execution_binding', { apiOrWorkflowId: v })" />
            </label>
          </div>
          <div class="scene-view__f">
            <span class="scene-view__fl">capabilities（能力引用）<em>*</em></span>
            <div class="scene-view__tags">
              <span v-for="a in tagArrayOf(bindingsOf(scene).capabilities)" :key="a" class="scene-view__tag">
                {{ a }}<button type="button" class="scene-view__tag-x" @click="removeTag(i, 'bindings', 'capabilities', a)">✕</button>
              </span>
              <input class="scene-view__tag-add" placeholder="capability id，回车添加" @keydown.enter.prevent="addTag($event, i, 'bindings', 'capabilities')" />
            </div>
          </div>
        </template>
        <div class="scene-view__actions">
          <t-button size="small" variant="text" theme="danger" @click="removeScene(i)">删除此场景</t-button>
          <t-button size="small" variant="dashed" @click="toggle(i)">收起</t-button>
        </div>
      </div>
    </div>
    <t-button variant="dashed" size="small" block class="scene-view__add" @click="addScene">
      <template #icon><t-icon name="add" /></template>
      添加场景
    </t-button>
    <p v-if="!scenes.length" class="scene-view__empty">暂无场景</p>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';

const props = defineProps<{
  /** scenes 原始值：JSON 字符串或数组（浏览态渲染 + 编辑） */
  modelValue: unknown;
}>();
const emit = defineEmits<{ (e: 'change', v: string): void }>();

const SCENE_TYPES = ['ASK', 'QUERY', 'DO', 'CHANGE', 'CANCEL', 'HELP', 'TRANSFER', 'REPAY'];
const EXECUTION_MODES = ['read-execute', 'confirm-required', 'knowledge-only', 'multi_intent', 'navigation-only', 'unavailable'];
const ANSWER_TYPES = ['faq', 'rag'];
const ANSWER_POLICIES = ['direct_answer_or_recommend_entry', 'single_best'];
const KNOWLEDGE_TYPES = ['ASK', 'HELP'];
const TASK_TYPES = ['QUERY', 'DO', 'CHANGE', 'CANCEL', 'TRANSFER', 'REPAY'];
const DEFAULT_MODE: Record<string, string> = {
  QUERY: 'read-execute', DO: 'confirm-required', CHANGE: 'confirm-required',
  CANCEL: 'confirm-required', ASK: 'knowledge-only', HELP: 'knowledge-only',
};

type Scene = Record<string, unknown>;
type Obj = Record<string, unknown>;

// 默认展开前若干张场景卡（节点通常 1 个场景，折叠会导致"看不到内容"）
const openSet = ref<Set<number>>(new Set());
const toggle = (i: number) => {
  const s = new Set(openSet.value);
  if (s.has(i)) s.delete(i); else s.add(i);
  openSet.value = s;
};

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

// 切换节点（scenes 变化）时默认展开第一张卡：节点通常仅 1 个场景，折叠会让标问/相似问看不见
watch(() => props.modelValue, () => {
  openSet.value = scenes.value.length ? new Set([0]) : new Set();
}, { immediate: true });

const isKnowledge = (scene: Scene) => KNOWLEDGE_TYPES.includes(String(scene.scene_type || ''));
const isTask = (scene: Scene) => TASK_TYPES.includes(String(scene.scene_type || ''));
const defaultMode = (scene: Scene) => DEFAULT_MODE[String(scene.scene_type || '')] || 'read-execute';
const typeCounts = computed<Record<string, number>>(() => {
  const c: Record<string, number> = {};
  scenes.value.forEach(s => { const k = String(s.scene_type || ''); c[k] = (c[k] || 0) + 1; });
  return c;
});
const dupType = (scene: Scene) => typeCounts.value[String(scene.scene_type || '')] > 1;

const asObj = (v: unknown): Obj => (v && typeof v === 'object' && !Array.isArray(v) ? { ...(v as Obj) } : {});
const retrievalOf = (s: Scene) => asObj(s.retrieval_profile);
const semObj = (s: Scene) => asObj(s.semantic_definition);
const executionOf = (s: Scene) => asObj(s.execution_binding);
const knowledgeOf = (s: Scene) => asObj(s.knowledge_binding);
const taskOf = (s: Scene) => asObj(s.task_binding);
const bindingsOf = (s: Scene) => asObj(s.bindings);
const semanticOf = (s: Scene, key: string) => String(asObj(s.semantic_definition)[key] ?? '');
/** 卡片头部预览：问答场景优先显示标问，其余显示场景描述 */
const headDesc = (s: Scene) => {
  const std = String(asObj(s.knowledge_binding).standardQuestion || '');
  if (std) return std.slice(0, 24);
  return String(asObj(s.semantic_definition).description || '').slice(0, 24) || '（未填描述）';
};
const tagArrayOf = (v: unknown) => (Array.isArray(v) ? v.map(String) : []);
const aliasCount = (s: Scene) => tagArrayOf(retrievalOf(s).aliases).length;

/** 任何修改：patch → 清洗 → 序列化 → emit change（父级走静默保存链） */
const commit = (next: Scene[]) => {
  const cleaned = next.map(scene => {
    const out: Scene = {};
    Object.keys(scene).forEach(k => {
      const v = scene[k];
      if (v === undefined || v === null || v === '') return;
      if (typeof v === 'object' && !Array.isArray(v)) {
        const nested = asObj(v);
        if (Object.keys(nested).length) out[k] = nested;
        return;
      }
      if (Array.isArray(v) && !v.length) return;
      out[k] = v;
    });
    return out;
  });
  emit('change', JSON.stringify(cleaned));
};

const patchScene = (i: number, patch: Scene) => {
  commit(scenes.value.map((s, j) => (j === i ? { ...s, ...patch } : s)));
};
const patchNested = (i: number, outerKey: string, patch: Obj) => {
  commit(scenes.value.map((s, j) => {
    if (j !== i) return s;
    return { ...s, [outerKey]: { ...asObj(s[outerKey]), ...patch } };
  }));
};
const addTag = (ev: Event, i: number, outerKey: string, tagKey: string) => {
  const inp = ev.target as HTMLInputElement;
  const v = (inp.value || '').trim();
  if (!v) return;
  const next = scenes.value.map((s, j) => {
    if (j !== i) return s;
    const outer = asObj(s[outerKey]);
    const cur = tagArrayOf(outer[tagKey]);
    if (cur.includes(v)) return s;
    return { ...s, [outerKey]: { ...outer, [tagKey]: [...cur, v] } };
  });
  inp.value = '';
  commit(next);
};
const removeTag = (i: number, outerKey: string, tagKey: string, tag: string) => {
  commit(scenes.value.map((s, j) => {
    if (j !== i) return s;
    const outer = asObj(s[outerKey]);
    const cur = tagArrayOf(outer[tagKey]);
    return { ...s, [outerKey]: { ...outer, [tagKey]: cur.filter(x => x !== tag) } };
  }));
};
const removeScene = (i: number) => {
  commit(scenes.value.filter((_, j) => j !== i));
};
const addScene = () => {
  commit([...scenes.value, { scene_type: 'QUERY', execution_binding: { executionMode: 'read-execute' } }]);
};
</script>

<style scoped lang="less">
.scene-view {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.scene-view__card {
  border: 1px solid var(--td-component-stroke);
  border-left: 2px solid var(--td-brand-color);
  border-radius: 4px;
  background: var(--td-bg-color-container);
  overflow: hidden;
}
.scene-view__head {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 6px 8px;
  border: 0;
  background: transparent;
  cursor: pointer;
  text-align: left;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
  &:hover { background: var(--td-bg-color-secondarycontainer); }
}
.scene-view__head-desc {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.scene-view__chevron {
  color: var(--td-text-color-placeholder);
  transition: transform 0.15s;
  flex-shrink: 0;
}
.scene-view__card.is-open .scene-view__chevron { transform: rotate(90deg); }
.scene-view__body {
  padding: 6px 10px 10px;
  border-top: 1px solid var(--td-component-stroke);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.scene-view__f {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  margin: 0;
}
.scene-view__fl {
  font-size: var(--app-text-sm);
  line-height: 18px;
  color: var(--td-text-color-primary);
  em { color: var(--td-error-color, #f53f3f); font-style: normal; margin-left: 1px; }
}
.scene-view__row3 {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr;
  gap: 8px;
}
.scene-view__f--wide { grid-column: span 2; }
.scene-view__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  align-items: center;
}
.scene-view__tag {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 1px 7px;
  font-size: var(--app-text-sm);
  line-height: 20px;
  background: var(--td-bg-color-secondarycontainer, rgba(0, 0, 0, 0.03));
  border: 1px solid var(--td-component-stroke);
  border-radius: 3px;
  overflow-wrap: anywhere;
}
.scene-view__tag-x {
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-2xs);
  cursor: pointer;
  padding: 0;
  &:hover { color: var(--td-error-color); }
}
.scene-view__tag-add {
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
.scene-view__actions {
  display: flex;
  gap: 8px;
  justify-content: flex-end;
}
.scene-view__add {
  margin-top: 2px;
}
.scene-view__empty {
  margin: 0;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-placeholder);
  text-align: center;
  padding: 8px 0;
}
</style>
