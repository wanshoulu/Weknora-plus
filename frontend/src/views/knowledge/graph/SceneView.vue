<template>
  <div class="scene-view">
    <!-- 解析失败：暴露原文供直接修正（graph-builder SceneListEditor parseError 分支同款） -->
    <template v-if="parseError">
      <div class="scene-view__err">
        <strong>{{ t('knowledgeEditor.graphExplorer.sceneParseError') }}</strong>
        <span>{{ parseError }}</span>
      </div>
      <t-textarea :value="String(modelValue ?? '')" size="small" :autosize="{ minRows: 6, maxRows: 16 }"
        class="scene-view__rawjson" @change="(v: string) => emit('change', v)" />
    </template>

    <template v-else>
      <!-- 场景卡：头部（类型 Tag + 中文说明 + 标问/描述预览 + 相似问计数徽标 + 重复类型告警） -->
      <div v-for="(scene, i) in scenes" :key="i" class="scene-view__card" :class="{ 'is-open': openSet.has(i) }">
        <button type="button" class="scene-view__head" :aria-expanded="openSet.has(i)" @click="toggle(i)">
          <span class="scene-view__chevron" aria-hidden="true"><t-icon name="chevron-right" size="14px" /></span>
          <t-tag size="small" :theme="sceneKindOf(scene) === 'knowledge' ? 'success' : sceneKindOf(scene) === 'task' ? 'primary' : 'default'" variant="light">
            {{ strAt(scene, 'scene_type') || t('knowledgeEditor.graphExplorer.sceneTypeUnset') }}
          </t-tag>
          <span v-if="sceneTypeCn(scene)" class="scene-view__head-kind">{{ sceneTypeCn(scene) }}</span>
          <span class="scene-view__head-desc" :title="headPreview(scene)">{{ headPreview(scene) }}</span>
          <t-tag size="small" :theme="tagLen(scene, 'retrieval_profile.aliases') >= ALIAS_MIN ? 'success' : 'danger'" variant="light">
            {{ tagLen(scene, 'retrieval_profile.aliases') }} {{ t('knowledgeEditor.graphExplorer.sceneAliasUnit') }}
          </t-tag>
          <t-tag v-if="dupType(scene)" size="small" theme="danger" variant="light">{{ t('knowledgeEditor.graphExplorer.sceneDupType') }}</t-tag>
        </button>

        <div v-if="openSet.has(i)" class="scene-view__body">
          <!-- 分组渲染：字段清单由 SCENE_FIELD_GROUPS 配置表驱动（新增字段只改表，不改渲染逻辑） -->
          <template v-for="group in visibleGroups(scene)" :key="group.key">
            <div class="scene-view__group" :style="{ '--g-accent': group.color }">
              <div class="scene-view__group-bar" />
              <p class="scene-view__group-title" :title="group.note || (group.en ? group.en : '')">
                <span class="scene-view__group-icon">{{ group.icon }}</span>
                <span class="scene-view__group-name">{{ group.label }}</span>
                <code v-if="group.en" class="scene-view__group-en">{{ group.en }}</code>
                <span class="scene-view__group-count">{{ filledCount(scene, group) }}/{{ visibleCount(scene, group) }}</span>
              </p>
              <!-- 高频字段：直接展示 -->
              <div
                v-for="f in mainFields(group, scene)"
                :key="f.path"
                class="scene-view__f"
                :class="{ 'is-empty': isEmptyAt(scene, f.path) }"
              >
                <span class="scene-view__fl">
                  <b class="scene-view__fc">{{ f.cn }}</b>
                  <code class="scene-view__fk">{{ f.en }}</code>
                  <em v-if="f.required" class="scene-view__freq" title="必填">*</em>
                  <i v-if="f.hint || f.countRule" class="scene-view__fhint">{{ dynamicHint(f, scene) }}</i>
                </span>

                <!-- tags：✕ 删除 + 回车添加 -->
                <div v-if="f.type === 'tags'" class="scene-view__tags">
                  <span v-for="(tg, ti) in tagListAt(scene, f.path)" :key="ti" class="scene-view__tag">
                    {{ tg }}<button
                      v-if="!readOnly"
                      type="button"
                      class="scene-view__tag-x"
                      :aria-label="`${t('common.delete')} ${tg}`"
                      @click="removeTagAt(i, f.path, ti)"
                    ><t-icon name="close" size="12px" /></button>
                  </span>
                  <input
                    v-if="!readOnly"
                    class="scene-view__tag-add"
                    :placeholder="f.placeholder || t('knowledgeEditor.graphExplorer.tagAddPlaceholder')"
                    @keydown.enter.prevent="addTagAt($event, i, f.path)"
                  />
                </div>

                <!-- enum：下拉（选项来自配置表；未配置选项时降级为可输入的 tags 风格文本） -->
                <t-select
                  v-else-if="f.type === 'enum' && f.options"
                  :value="strAt(scene, f.path) || undefined"
                  :options="f.options.map(o => ({ label: o, value: o }))"
                  size="small" clearable :placeholder="f.cn"
                  :disabled="readOnly"
                  @change="(v: unknown) => setAt(i, f.path, String(v ?? ''))"
                />

                <!-- number -->
                <t-input
                  v-else-if="f.type === 'number'"
                  type="number"
                  :value="numAt(scene, f.path)"
                  size="small" :placeholder="f.cn"
                  :disabled="readOnly"
                  @change="(v: string) => setAt(i, f.path, v === '' ? undefined : Number(v))"
                />

                <!-- json：对象/数组字段，失焦解析，非法 JSON 标红不写入 -->
                <t-textarea
                  v-else-if="f.type === 'json'"
                  :value="jsonAt(scene, f.path)"
                  size="small" :autosize="{ minRows: 3, maxRows: 10 }"
                  class="scene-view__json"
                  :placeholder="f.placeholder || '{ }'"
                  :disabled="readOnly"
                  @change="(v: string) => setJsonAt(i, f.path, v)"
                />

                <!-- multiline -->
                <t-textarea
                  v-else-if="f.type === 'multiline'"
                  :value="strAt(scene, f.path)"
                  size="small" :autosize="{ minRows: 2, maxRows: 8 }" :placeholder="f.placeholder || f.cn"
                  :disabled="readOnly"
                  @change="(v: string) => setAt(i, f.path, v)"
                />

                <!-- text -->
                <t-input
                  v-else
                  :value="strAt(scene, f.path)"
                  size="small" :placeholder="f.placeholder || f.cn"
                  :disabled="readOnly"
                  @change="(v: string) => setAt(i, f.path, v)"
                  @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
                />
              </div>
              <!-- 低频调优字段：折叠收纳，点开展示（有值时自动展开，不藏用户数据） -->
              <template v-if="advFields(group, scene).length">
                <button
                  type="button"
                  class="scene-view__adv-toggle"
                  :aria-expanded="isAdvOpen(i, group, scene)"
                  @click.stop="toggleAdv(i, group, scene)"
                >
                  <t-icon :name="isAdvOpen(i, group, scene) ? 'chevron-up' : 'chevron-down'" size="14px" />
                  {{ isAdvOpen(i, group, scene) ? t('common.collapse') : `${t('common.expand')}（${advFields(group, scene).length}）` }}
                </button>
                <template v-if="isAdvOpen(i, group, scene)">
                  <div
                    v-for="f in advFields(group, scene)"
                    :key="f.path"
                    class="scene-view__f scene-view__f--adv"
                    :class="{ 'is-empty': isEmptyAt(scene, f.path) }"
                  >
                    <span class="scene-view__fl">
                      <b class="scene-view__fc">{{ f.cn }}</b>
                      <code class="scene-view__fk">{{ f.en }}</code>
                      <em v-if="f.required" class="scene-view__freq" title="必填">*</em>
                      <i v-if="f.hint" class="scene-view__fhint">{{ f.hint }}</i>
                    </span>
                    <div v-if="f.type === 'tags'" class="scene-view__tags">
                      <span v-for="(tg, ti) in tagListAt(scene, f.path)" :key="ti" class="scene-view__tag">
                        {{ tg }}<button
                          v-if="!readOnly"
                          type="button"
                          class="scene-view__tag-x"
                          :aria-label="`${t('common.delete')} ${tg}`"
                          @click="removeTagAt(i, f.path, ti)"
                        ><t-icon name="close" size="12px" /></button>
                      </span>
                      <input
                        v-if="!readOnly"
                        class="scene-view__tag-add"
                        :placeholder="f.placeholder || t('knowledgeEditor.graphExplorer.tagAddPlaceholder')"
                        @keydown.enter.prevent="addTagAt($event, i, f.path)"
                      />
                    </div>
                    <t-select
                      v-else-if="f.type === 'enum' && f.options"
                      :value="strAt(scene, f.path) || undefined"
                      :options="f.options.map(o => ({ label: o, value: o }))"
                      size="small" clearable :placeholder="f.cn"
                      :disabled="readOnly"
                      @change="(v: unknown) => setAt(i, f.path, String(v ?? ''))"
                    />
                    <t-input
                      v-else-if="f.type === 'number'"
                      type="number"
                      :value="numAt(scene, f.path)"
                      size="small" :placeholder="f.cn"
                      :disabled="readOnly"
                      @change="(v: string) => setAt(i, f.path, v === '' ? undefined : Number(v))"
                    />
                    <t-textarea
                      v-else-if="f.type === 'json'"
                      :value="jsonAt(scene, f.path)"
                      size="small" :autosize="{ minRows: 3, maxRows: 10 }"
                      class="scene-view__json"
                      :placeholder="f.placeholder || '{ }'"
                      :disabled="readOnly"
                      @change="(v: string) => setJsonAt(i, f.path, v)"
                    />
                    <t-textarea
                      v-else-if="f.type === 'multiline'"
                      :value="strAt(scene, f.path)"
                      size="small" :autosize="{ minRows: 2, maxRows: 8 }" :placeholder="f.placeholder || f.cn"
                      :disabled="readOnly"
                      @change="(v: string) => setAt(i, f.path, v)"
                    />
                    <t-input
                      v-else
                      :value="strAt(scene, f.path)"
                      size="small" :placeholder="f.placeholder || f.cn"
                      :disabled="readOnly"
                      @change="(v: string) => setAt(i, f.path, v)"
                      @keydown.enter.prevent="($event: KeyboardEvent) => ($event.target as HTMLInputElement).blur()"
                    />
                  </div>
                </template>
              </template>
            </div>
          </template>

          <div class="scene-view__actions">
            <t-popconfirm v-if="!readOnly" :content="t('knowledgeEditor.graphExplorer.sceneDeleteConfirm')" @confirm="removeScene(i)">
              <t-button size="small" variant="text" theme="danger">
                {{ t('knowledgeEditor.graphExplorer.sceneDelete') }}
              </t-button>
            </t-popconfirm>
            <t-button size="small" variant="text" @click="toggle(i)">{{ t('knowledgeEditor.graphExplorer.sceneCollapse') }}</t-button>
          </div>
        </div>
      </div>

      <t-button v-if="!readOnly" variant="dashed" size="small" block class="scene-view__add" @click="addScene">
        <template #icon><t-icon name="add" /></template>
        {{ t('knowledgeEditor.graphExplorer.sceneAdd') }}
      </t-button>
      <p v-if="!scenes.length" class="scene-view__empty">{{ t('knowledgeEditor.graphExplorer.sceneEmpty') }}</p>
    </template>
  </div>
</template>

<script setup lang="ts">
/**
 * V4.1 结构化场景卡片编辑器（properties.scenes 字段专用）
 *
 * 设计原则：**配置驱动，零硬编码字段名散落在模板里**。
 * 所有可见字段由 SCENE_FIELD_GROUPS 描述表声明（path/label/type/options/required/hint/when），
 * 渲染层只做「按 path 通用读写 + 按 type 分派控件」两件事——
 * 新增/调整场景字段只需改描述表，不需要动 template 与逻辑代码。
 *
 * path 支持点号嵌套（如 execution_binding.executionMode），读写通过 getAt/setAt 通用地完成。
 *
 * scenes 双向：JSON 字符串 / 数组 → 卡片；任何编辑 → 清洗 → 序列化 → emit('change')。
 */
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';

const { t } = useI18n();

const props = defineProps<{
  /** scenes 原始值：JSON 字符串或数组 */
  modelValue: unknown;
  readOnly?: boolean;
}>();
const emit = defineEmits<{ (e: 'change', v: string): void }>();

/* ============ V4.1 枚举取值（与 intent-graph-schema-v4.md 对齐；作为默认，可被模板 metadata.scene_enums 覆盖） ============ */
const SCENE_TYPES = ['ASK', 'QUERY', 'DO', 'CHANGE', 'CANCEL', 'HELP', 'TRANSFER', 'REPAY'];
const EXECUTION_MODES = ['read-execute', 'confirm-required', 'knowledge-only', 'multi_intent', 'navigation-only', 'unavailable'];
const READINESS = ['ready', 'planned'];
const ROUTE_TYPES = ['api', 'navigation', 'skill', 'hybrid', 'none'];
const RISK_LEVELS = ['L0', 'L1', 'L2', 'L3'];
const ANSWER_TYPES = ['faq', 'rag'];
const ANSWER_POLICIES = ['direct_answer_or_recommend_entry', 'single_best'];
const DEFAULT_DECISIONS = ['answer', 'execute_or_route', 'navigate', 'clarify'];
const LOW_CONFIDENCE = ['clarify', 'fallback_answer', 'navigate', 'reject'];
/** 问答类场景（挂 knowledge_binding） */
const KNOWLEDGE_TYPES = ['ASK', 'HELP'];
/** 任务类场景（挂 task_binding / bindings） */
const TASK_TYPES = ['QUERY', 'DO', 'CHANGE', 'CANCEL', 'TRANSFER', 'REPAY'];
/** 相似问最少条数（V4.1 §11：≥3） */
const ALIAS_MIN = 3;
/** 场景描述最少字数（V4.1 §11：≥8） */
const DESC_MIN = 8;
const DEFAULT_MODE_BY_TYPE: Record<string, string> = {
  QUERY: 'read-execute', DO: 'confirm-required', CHANGE: 'confirm-required',
  CANCEL: 'confirm-required', TRANSFER: 'confirm-required', REPAY: 'confirm-required',
  ASK: 'knowledge-only', HELP: 'knowledge-only',
};

/* ============ 字段描述表：场景全部可见字段的唯一声明处 ============ */
interface SceneField {
  path: string;              // 点号路径，通用读写
  cn: string;                // 中文名（主标签，用户先读这个）
  en: string;                // schema 字段名（弱化辅助，便于与文档/接口对照）
  type: 'text' | 'multiline' | 'tags' | 'enum' | 'number' | 'json';
  options?: string[];
  required?: boolean;
  hint?: string;
  /** 计数字段（动态提示用）：如别名 ≥3 */
  countRule?: 'aliases' | 'desc';
  placeholder?: string;
  when?: 'knowledge' | 'task' | 'always';
  /** 低频调优字段：默认折叠进组内「展开更多」，减少初始信息噪音 */
  advanced?: boolean;
}
interface SceneFieldGroup {
  key: string;
  label: string;             // 中文组名
  en?: string;               // schema 容器名（弱化显示）
  icon: string;
  color: string;             // 组色条/图标底色，形成视觉分区
  note?: string;
  when?: 'knowledge' | 'task' | 'always';
  items: SceneField[];
}

const SCENE_FIELD_GROUPS: SceneFieldGroup[] = [
  {
    key: 'identity', label: '场景标识', icon: '🎯', color: '#6366f1', when: 'always',
    items: [
      { path: 'scene_type', cn: '场景类型', en: 'scene_type', type: 'enum', options: SCENE_TYPES, required: true, hint: 'ASK/HELP=问答，其余=任务办理' },
      { path: 'semantic_definition.intentType', cn: '意图类型', en: 'intentType', type: 'enum', options: SCENE_TYPES, advanced: true, hint: '随场景类型自动同步' },
    ],
  },
  {
    key: 'semantic', label: '语义定义', en: 'semantic_definition', icon: '💬', color: '#0ea5e9', when: 'always',
    items: [
      { path: 'semantic_definition.userGoal', cn: '用户目标', en: 'userGoal', type: 'text', placeholder: '一句话：用户想达成什么' },
      { path: 'semantic_definition.description', cn: '场景描述', en: 'description', type: 'multiline', required: true, countRule: 'desc', hint: '全图唯一' },
      { path: 'semantic_definition.boundaryDefinition', cn: '功能边界', en: 'boundaryDefinition', type: 'multiline', hint: '说明补充，不参与向量化' },
      { path: 'semantic_definition.confusableIntents', cn: '易混场景', en: 'confusableIntents', type: 'tags', placeholder: '节点id#场景' },
      { path: 'semantic_definition.disambiguationHints', cn: '消歧提示', en: 'disambiguationHints', type: 'tags', placeholder: '每条一句话，给裁判模型' },
      { path: 'semantic_definition.channels', cn: '生效渠道', en: 'channels', type: 'tags', advanced: true, placeholder: 'app / web / hotline' },
    ],
  },
  {
    key: 'retrieval', label: '召回配置', en: 'retrieval_profile', icon: '🔍', color: '#10b981', when: 'always',
    items: [
      { path: 'retrieval_profile.aliases', cn: '相似问', en: 'aliases', type: 'tags', required: true, countRule: 'aliases', hint: '全图唯一；用户的各种说法' },
      { path: 'retrieval_profile.recallTerms', cn: '召回词', en: 'recallTerms', type: 'tags', placeholder: '单个关键词，子串命中' },
      { path: 'retrieval_profile.negativeExamples', cn: '负例', en: 'negativeExamples', type: 'tags', hint: '建议 ≥2，长得像但不该命中' },
      { path: 'retrieval_profile.semanticPriority', cn: '语义优先级', en: 'semanticPriority', type: 'number', advanced: true },
      { path: 'retrieval_profile.viewWeights', cn: '视图权重', en: 'viewWeights', type: 'json', advanced: true, hint: 'utterance/semantic/object/action', placeholder: '{"utterance":0.28,"semantic":0.2}' },
      { path: 'retrieval_profile.recallTermSets', cn: '召回词组', en: 'recallTermSets', type: 'json', advanced: true, placeholder: '[["查","定投"]]' },
      { path: 'retrieval_profile.semanticView', cn: '语义视图', en: 'semanticView', type: 'tags', advanced: true },
      { path: 'retrieval_profile.objectView', cn: '对象视图', en: 'objectView', type: 'tags', advanced: true },
      { path: 'retrieval_profile.actionView', cn: '动作视图', en: 'actionView', type: 'tags', advanced: true },
    ],
  },
  {
    key: 'execution', label: '执行绑定', en: 'execution_binding', icon: '⚙️', color: '#f59e0b', when: 'always',
    items: [
      { path: 'execution_binding.executionMode', cn: '执行模式', en: 'executionMode', type: 'enum', options: EXECUTION_MODES, hint: '默认由场景类型推导' },
      { path: 'execution_binding.readiness', cn: '就绪状态', en: 'readiness', type: 'enum', options: READINESS },
      { path: 'execution_binding.navigationPath', cn: '导航路径', en: 'navigationPath', type: 'text', placeholder: '菜单路径，> 分隔' },
      { path: 'execution_binding.routeType', cn: '路由类型', en: 'routeType', type: 'enum', options: ROUTE_TYPES, advanced: true },
      { path: 'execution_binding.riskLevel', cn: '风险等级', en: 'riskLevel', type: 'enum', options: RISK_LEVELS, advanced: true },
      { path: 'execution_binding.apiOrWorkflowId', cn: '接口/流程ID', en: 'apiOrWorkflowId', type: 'text', advanced: true, placeholder: '须在能力表可解析', when: 'task' },
    ],
  },
  {
    key: 'knowledge', label: '知识绑定', en: 'knowledge_binding', icon: '📖', color: '#8b5cf6', note: '问答场景 ASK / HELP', when: 'knowledge',
    items: [
      { path: 'knowledge_binding.standardQuestion', cn: '标问', en: 'standardQuestion', type: 'text', placeholder: '该场景的标准问法' },
      { path: 'knowledge_binding.answerText', cn: '答案', en: 'answerText', type: 'multiline', placeholder: '机器人回复的答案正文' },
      { path: 'knowledge_binding.answerRefs', cn: 'FAQ 引用', en: 'answerRefs', type: 'tags', required: true, placeholder: 'faq.xxx，回车添加' },
      { path: 'knowledge_binding.answerType', cn: '答案类型', en: 'answerType', type: 'enum', options: ANSWER_TYPES, advanced: true },
      { path: 'knowledge_binding.answerPolicy', cn: '答案策略', en: 'answerPolicy', type: 'enum', options: ANSWER_POLICIES, advanced: true },
    ],
  },
  {
    key: 'task', label: '任务绑定', en: 'task_binding', icon: '🛠️', color: '#3b82f6', note: '任务场景 QUERY / DO / CHANGE…', when: 'task',
    items: [
      { path: 'task_binding.actionCode', cn: '动作码', en: 'actionCode', type: 'text', required: true, placeholder: '小写，query/apply…' },
      { path: 'task_binding.slotContract', cn: '槽位契约', en: 'slotContract', type: 'json', advanced: true, placeholder: '{"slots":[],"clarificationOrder":[]}' },
      { path: 'task_binding.skillBinding', cn: '技能绑定', en: 'skillBinding', type: 'json', advanced: true, placeholder: '{ }' },
    ],
  },
  {
    key: 'bindings', label: '资源引用', en: 'bindings', icon: '🔗', color: '#14b8a6', when: 'task',
    items: [
      { path: 'bindings.capabilities', cn: '能力引用', en: 'capabilities', type: 'tags', required: true, placeholder: 'capability id，回车添加' },
      { path: 'bindings.policies', cn: '策略引用', en: 'policies', type: 'tags', placeholder: 'policy id，回车添加' },
    ],
  },
  {
    key: 'decision', label: '决策策略', en: 'decision_policy', icon: '🧭', color: '#ec4899', when: 'always',
    items: [
      { path: 'decision_policy.defaultDecision', cn: '默认决策', en: 'defaultDecision', type: 'enum', options: DEFAULT_DECISIONS },
      { path: 'decision_policy.lowConfidence', cn: '低置信处置', en: 'lowConfidence', type: 'enum', options: LOW_CONFIDENCE },
      { path: 'decision_policy.supportedShapes', cn: '支持形态', en: 'supportedShapes', type: 'tags', advanced: true, placeholder: 'single_intent / multi_intent' },
      { path: 'decision_policy.orchestrationHint', cn: '编排提示', en: 'orchestrationHint', type: 'text', advanced: true },
    ],
  },
  {
    key: 'unknown', label: '扩展字段', icon: '📦', color: '#64748b', note: 'schema 外但数据里存在的键，不静默丢弃', when: 'always',
    items: [
      { path: '__unknown', cn: '未归类字段', en: '(raw)', type: 'json', hint: '可编辑 JSON，保存后合并回场景' },
    ],
  },
];

/** 场景类型中文说明（头部 Tag 旁展示，降低英文枚举理解成本） */
const SCENE_TYPE_CN: Record<string, string> = {
  ASK: '知识问答', QUERY: '信息查询', DO: '业务办理', CHANGE: '信息变更',
  CANCEL: '取消撤销', HELP: '操作指引', TRANSFER: '转账汇款', REPAY: '还款',
};

/* ============ 通用点号路径读写（不针对任何具体字段名） ============ */
type Scene = Record<string, unknown>;
type Obj = Record<string, unknown>;

const KNOWN_PATHS = new Set<string>();
SCENE_FIELD_GROUPS.forEach((g) => g.items.forEach((f) => { if (!f.path.startsWith('__')) KNOWN_PATHS.add(f.path); }));
/** 顶层键里属于结构化分组的前缀（未知键收集时排除） */
const KNOWN_ROOTS = new Set<string>(Array.from(KNOWN_PATHS).map((p) => p.split('.')[0]));

const asObj = (v: unknown): Obj => (v && typeof v === 'object' && !Array.isArray(v) ? (v as Obj) : {});

const getAt = (obj: unknown, path: string): unknown => path.split('.').reduce<unknown>((acc, k) => (acc == null ? undefined : (acc as Obj)[k]), obj);
const setAtObj = (obj: Scene, path: string, value: unknown): Scene => {
  const keys = path.split('.');
  const clone = (src: unknown): Obj => (src && typeof src === 'object' && !Array.isArray(src) ? { ...(src as Obj) } : {});
  if (keys.length === 1) {
    const out = { ...obj };
    if (value === undefined || value === '' || (Array.isArray(value) && !value.length)) delete out[keys[0]];
    else out[keys[0]] = value;
    return out;
  }
  const [head, ...rest] = keys;
  return { ...obj, [head]: setAtObj(clone(obj[head]), rest.join('.'), value) as unknown };
};

/** 场景内所有实际存在的叶子路径（用于「未归类字段」兜底，保证不静默丢数据） */
const leafPaths = (obj: unknown, prefix = ''): string[] => {
  const out: string[] = [];
  if (obj === null || typeof obj !== 'object') return prefix ? [prefix] : [];
  if (Array.isArray(obj)) return prefix ? [prefix] : [];
  const entries = Object.entries(obj as Obj);
  if (!entries.length) return prefix ? [prefix] : [];
  entries.forEach(([k, v]) => { out.push(...leafPaths(v, prefix ? `${prefix}.${k}` : k)); });
  return out;
};
/** 路径是否被已知字段覆盖（本身已知，或落在某个已知 json 字段路径之下，如 viewWeights.utterance） */
const isCovered = (p: string): boolean => {
  if (KNOWN_PATHS.has(p)) return true;
  for (const known of KNOWN_PATHS) {
    if (p.startsWith(known + '.')) return true;
  }
  return false;
};
/** 某场景里未被字段表覆盖的路径 → 归拢为 __unknown JSON */
const unknownPayload = (scene: Scene): Obj => {
  const out: Obj = {};
  leafPaths(scene).forEach((p) => {
    if (isCovered(p)) return;
    if (p.split('.').length === 1 && KNOWN_ROOTS.has(p)) return;
    const v = getAt(scene, p);
    setAtObjSafe(out, p, v);
  });
  return out;
};
const setAtObjSafe = (obj: Obj, path: string, value: unknown) => {
  const keys = path.split('.');
  let cur = obj;
  keys.forEach((k, idx) => {
    if (idx === keys.length - 1) { cur[k] = value; return; }
    if (!cur[k] || typeof cur[k] !== 'object' || Array.isArray(cur[k])) cur[k] = {};
    cur = cur[k] as Obj;
  });
};

/* ============ 解析 ============ */
const parsed = computed<{ scenes: Scene[]; error: string }>(() => {
  const raw = props.modelValue;
  if (raw == null || raw === '') return { scenes: [], error: '' };
  let arr: unknown;
  if (typeof raw === 'string') {
    const txt = raw.trim();
    if (!txt) return { scenes: [], error: '' };
    try { arr = JSON.parse(txt); } catch (e) {
      return { scenes: [], error: e instanceof Error ? e.message : String(e) };
    }
  } else {
    arr = raw;
  }
  if (!Array.isArray(arr)) return { scenes: [], error: t('knowledgeEditor.graphExplorer.sceneNotArray') };
  return { scenes: arr.filter((x): x is Scene => !!x && typeof x === 'object' && !Array.isArray(x)), error: '' };
});
const scenes = computed<Scene[]>(() => parsed.value.scenes);
const parseError = computed(() => parsed.value.error);

/* ============ 展开状态：切换节点默认全展开（折叠会让标问/相似问看不见） ============ */
const openSet = ref<Set<number>>(new Set());
const toggle = (i: number) => {
  const s = new Set(openSet.value);
  if (s.has(i)) s.delete(i); else s.add(i);
  openSet.value = s;
};
watch(() => props.modelValue, () => {
  openSet.value = new Set(scenes.value.map((_, i) => i));
}, { immediate: true });

/* ============ 展示辅助 ============ */
const sceneKindOf = (scene: Scene): 'knowledge' | 'task' | 'other' => {
  const st = String(getAt(scene, 'scene_type') ?? '');
  if (KNOWLEDGE_TYPES.includes(st)) return 'knowledge';
  if (TASK_TYPES.includes(st)) return 'task';
  return 'other';
};
const groupApplies = (when: SceneFieldGroup['when'] | SceneField['when'], scene: Scene): boolean => {
  if (!when || when === 'always') return true;
  return sceneKindOf(scene) === when;
};
const visibleGroups = (scene: Scene): SceneFieldGroup[] => {
  const kind = sceneKindOf(scene);
  const mapped = SCENE_FIELD_GROUPS
    .filter((g) => groupApplies(g.when, scene))
    .map((g) => ({
      ...g,
      // 未知字段组只在确有未覆盖键时出现
      items: g.items.filter((f) => (f.path !== '__unknown'
        ? groupApplies(f.when, scene)
        : Object.keys(unknownPayload(scene)).length > 0)),
    }))
    .filter((g) => g.items.length > 0);
  // 其他类型（未设 scene_type）时同时展示问答与任务两组，避免字段丢失
  if (kind === 'other') {
    const extra = SCENE_FIELD_GROUPS.filter((g) => (g.when === 'knowledge' || g.when === 'task')
      && !mapped.some((m) => m.key === g.key));
    return [...mapped, ...extra];
  }
  return mapped;
};

/* ============ 高频/低频字段分离（低频默认折叠，减少初始信息噪音） ============ */
/** 组内当前场景适用的高频字段 */
const mainFields = (group: SceneFieldGroup, scene: Scene): SceneField[] =>
  group.items.filter((f) => !f.advanced && groupApplies(f.when, scene));
/** 组内当前场景适用的低频字段（advanced 标记，或有值时强制显示避免藏数据） */
const advFields = (group: SceneFieldGroup, scene: Scene): SceneField[] =>
  group.items.filter((f) => f.advanced && groupApplies(f.when, scene));
/** 已填字段数（含高低频，用于组标题 x/y 计数） */
const filledCount = (scene: Scene, group: SceneFieldGroup): number =>
  group.items.filter((f) => groupApplies(f.when, scene) && !isEmptyAt(scene, f.path)).length;
/** 当前场景适用的字段总数 */
const visibleCount = (scene: Scene, group: SceneFieldGroup): number =>
  group.items.filter((f) => groupApplies(f.when, scene)).length;

/** 组内低频字段是否有值（有值则默认展开，绝不藏用户已填数据） */
const advHasValue = (scene: Scene, group: SceneFieldGroup): boolean =>
  advFields(group, scene).some((f) => !isEmptyAt(scene, f.path));

/** 低频字段折叠：默认 = 有值则展开、无值则收起；用户点击可覆盖默认 */
const advState = ref<Record<string, boolean>>({});
const advKey = (i: number, gk: string) => i + '::' + gk;
const isAdvOpen = (i: number, group: SceneFieldGroup, scene: Scene): boolean => {
  const k = advKey(i, group.key);
  return advState.value[k] ?? advHasValue(scene, group);
};
const toggleAdv = (i: number, group: SceneFieldGroup, scene: Scene) => {
  advState.value = { ...advState.value, [advKey(i, group.key)]: !isAdvOpen(i, group, scene) };
};
/** 场景类型中文说明（头部 Tag 旁展示） */
const sceneTypeCn = (scene: Scene): string => SCENE_TYPE_CN[String(getAt(scene, 'scene_type') ?? '')] || '';
const strAt = (scene: Scene, path: string): string => {
  const v = getAt(scene, path);
  if (v == null) return '';
  if (Array.isArray(v)) return v.join(', ');
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};
const numAt = (scene: Scene, path: string): string => {
  const v = getAt(scene, path);
  return v == null || v === '' ? '' : String(v);
};
const jsonAt = (scene: Scene, path: string): string => {
  const v = path === '__unknown' ? unknownPayload(scene) : getAt(scene, path);
  if (v == null || v === '') return '';
  if (typeof v === 'string') return v;
  return JSON.stringify(v, null, 2);
};
const tagListAt = (scene: Scene, path: string): string[] => {
  const v = getAt(scene, path);
  if (Array.isArray(v)) return v.map(String);
  if (typeof v === 'string' && v.trim()) return v.split(/[,，;；]/).map((s) => s.trim()).filter(Boolean);
  return [];
};
const tagLen = (scene: Scene, path: string) => tagListAt(scene, path).length;
const isEmptyAt = (scene: Scene, path: string): boolean => {
  const v = path === '__unknown' ? unknownPayload(scene) : getAt(scene, path);
  return v == null || v === '' || (Array.isArray(v) && !v.length)
    || (typeof v === 'object' && !Array.isArray(v) && !Object.keys(v as Obj).length);
};
const dynamicHint = (f: SceneField, scene: Scene): string => {
  if (f.countRule === 'aliases') return `${tagLen(scene, f.path)}/≥${ALIAS_MIN} · ${f.hint || ''}`;
  if (f.countRule === 'desc') {
    const n = strAt(scene, f.path).trim().length;
    return `${n}/≥${DESC_MIN} 字 · ${f.hint || ''}`;
  }
  return f.hint || '';
};
/** 卡片头预览：问答场景优先标问，其余场景描述 */
const headPreview = (scene: Scene): string => {
  const std = strAt(scene, 'knowledge_binding.standardQuestion');
  const txt = std || strAt(scene, 'semantic_definition.description');
  return txt ? txt.slice(0, 24) : t('knowledgeEditor.graphExplorer.sceneNoDesc');
};
const typeCounts = computed<Record<string, number>>(() => {
  const c: Record<string, number> = {};
  scenes.value.forEach((s) => { const k = String(getAt(s, 'scene_type') ?? ''); c[k] = (c[k] || 0) + 1; });
  return c;
});
const dupType = (scene: Scene) => {
  const k = String(getAt(scene, 'scene_type') ?? '');
  return Boolean(k) && typeCounts.value[k] > 1;
};

/* ============ 序列化：清洗空值，保持文档干净（graph-builder cleanScene 同款） ============ */
const cleanScene = (scene: Scene): Scene => {
  const out: Scene = {};
  Object.keys(scene).forEach((k) => {
    const v = scene[k];
    if (v === undefined || v === null || v === '') return;
    if (typeof v === 'object' && !Array.isArray(v)) {
      const nested = cleanScene(asObj(v));
      if (Object.keys(nested).length) out[k] = nested;
      return;
    }
    if (Array.isArray(v) && !v.length) return;
    out[k] = v;
  });
  return out;
};
const commit = (next: Scene[]) => {
  if (props.readOnly) return;
  emit('change', JSON.stringify(next.map(cleanScene)));
};
const patchScene = (i: number, next: Scene) => {
  if (props.readOnly) return;
  commit(scenes.value.map((s, j) => (j === i ? next : s)));
};

/* ============ 编辑动作（全部走通用 path，不针对具体字段名） ============ */
const setAt = (i: number, path: string, value: unknown) => {
  if (path === '__unknown') return;
  patchScene(i, setAtObj(scenes.value[i], path, value));
};
const setJsonAt = (i: number, path: string, text: string) => {
  const txt = text.trim();
  if (!txt) { setAt(i, path, undefined); return; }
  let parsedJson: unknown;
  try { parsedJson = JSON.parse(txt); } catch { return; } // 非法 JSON：保留原文，不写入（避免破坏数据）
  if (path === '__unknown') {
    // 未归类字段：整体合并回场景（允许用户新增任意 schema 外键）
    const base = { ...scenes.value[i] };
    Object.entries(asObj(parsedJson)).forEach(([k, v]) => { (base as Obj)[k] = v; });
    patchScene(i, base);
    return;
  }
  setAt(i, path, parsedJson);
};
const addTagAt = (ev: Event, i: number, path: string) => {
  const inp = ev.target as HTMLInputElement;
  const v = (inp.value || '').trim();
  if (!v) return;
  const cur = tagListAt(scenes.value[i], path);
  if (!cur.includes(v)) setAt(i, path, [...cur, v]);
  inp.value = '';
};
const removeTagAt = (i: number, path: string, idx: number) => {
  const cur = tagListAt(scenes.value[i], path);
  setAt(i, path, cur.filter((_, j) => j !== idx));
};
const removeScene = (i: number) => commit(scenes.value.filter((_, j) => j !== i));
const addScene = () => {
  const st = 'QUERY';
  commit([...scenes.value, {
    scene_type: st,
    semantic_definition: { intentType: st, description: '' },
    retrieval_profile: { aliases: [] },
    execution_binding: { executionMode: DEFAULT_MODE_BY_TYPE[st] || 'read-execute' },
  }]);
};

/* 切 scene_type 时自动同步 intentType 并补默认执行模式（schema 一致性约束，通用规则） */
watch(scenes, (next, prev) => {
  if (!prev) return;
  next.forEach((s, i) => {
    const before = prev[i];
    if (!before) return;
    const st = String(getAt(s, 'scene_type') ?? '');
    const it = String(getAt(s, 'semantic_definition.intentType') ?? '');
    if (st && st !== it) setAt(i, 'semantic_definition.intentType', st);
    if (st && !getAt(s, 'execution_binding.executionMode')) {
      setAt(i, 'execution_binding.executionMode', DEFAULT_MODE_BY_TYPE[st] || 'read-execute');
    }
  });
});
</script>

<style scoped lang="less">
.scene-view {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.scene-view__err {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 8px;
  border-left: 3px solid var(--td-error-color);
  background: var(--td-error-color-1);
  border-radius: var(--td-radius-small);
  font-size: var(--app-text-xs);
  color: var(--td-text-color-primary);
  span { color: var(--td-text-color-secondary); }
}
.scene-view__rawjson :deep(.t-textarea__inner) {
  font-family: Consolas, Monaco, monospace;
  font-size: var(--app-text-2xs);
}
.scene-view__card {
  border: 1px solid var(--td-component-stroke);
  border-left: 2px solid var(--td-brand-color);
  border-radius: var(--app-radius-xs);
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
.scene-view__head-kind {
  flex-shrink: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-secondary);
  background: var(--td-bg-color-secondarycontainer);
  padding: 1px 6px;
  border-radius: var(--td-radius-default);
}
.scene-view__head-desc {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--app-text-sm);
  color: var(--td-text-color-primary);
}
.scene-view__chevron {
  color: var(--td-text-color-placeholder);
  transition: transform var(--app-motion-fast);
  flex-shrink: 0;
  font-size: var(--app-text-xs);
}
.scene-view__card.is-open .scene-view__chevron { transform: rotate(90deg); }
.scene-view__body {
  padding: 10px;
  border-top: 1px solid var(--td-component-stroke);
  display: flex;
  flex-direction: column;
  gap: 8px;
  background: var(--td-bg-color-page);
}
/* 分组：左侧色条 + 浅色卡片底，形成清晰视觉分区 */
.scene-view__group {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px 10px 10px 12px;
  background: var(--td-bg-color-container);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--app-radius-sm);
  overflow: hidden;
}
.scene-view__group-bar {
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 3px;
  background: var(--g-accent, var(--td-brand-color));
}
.scene-view__group-title {
  margin: 0;
  font-size: var(--app-text-xs);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.scene-view__group-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: var(--app-radius-xs);
  font-size: var(--app-text-xs);
  background: color-mix(in srgb, var(--g-accent, #888) 14%, transparent);
}
.scene-view__group-name {
  font-weight: 600;
  color: var(--td-text-color-primary);
}
.scene-view__group-en {
  font-family: Consolas, Monaco, monospace;
  font-size: var(--app-text-2xs);
  font-weight: 400;
  color: var(--td-text-color-placeholder);
}
.scene-view__group-count {
  margin-left: auto;
  font-size: var(--app-text-2xs);
  font-weight: 600;
  color: var(--g-accent, var(--td-text-color-secondary));
  background: color-mix(in srgb, var(--g-accent, #888) 12%, transparent);
  padding: 1px 7px;
  border-radius: var(--app-radius-md);
}
.scene-view__group-note {
  font-weight: 400;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
}
.scene-view__f {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  margin: 0;
}
.scene-view__fl {
  display: flex;
  align-items: baseline;
  gap: 5px;
  flex-wrap: wrap;
  font-size: var(--app-text-xs);
  line-height: 18px;
}
/* 中文主标签：加粗深色，用户第一眼看这个 */
.scene-view__fc {
  font-weight: 600;
  color: var(--td-text-color-primary);
}
/* 英文 schema key：等宽弱化，对照文档用，不抢视觉 */
.scene-view__fk {
  font-family: Consolas, Monaco, monospace;
  font-size: var(--app-text-2xs);
  font-weight: 400;
  color: var(--td-text-color-placeholder);
  background: var(--td-bg-color-secondarycontainer);
  padding: 0 4px;
  border-radius: var(--td-radius-default);
}
.scene-view__freq {
  color: var(--td-error-color);
  font-style: normal;
  font-weight: 700;
}
.scene-view__fhint {
  font-style: normal;
  font-size: var(--app-text-2xs);
  color: var(--td-text-color-placeholder);
  margin-left: auto;
}
.scene-view__f.is-empty .scene-view__fc { color: var(--td-text-color-secondary); font-weight: 500; }
/* 低频字段区：浅灰底 + 左侧虚线，与高频字段视觉分层 */
.scene-view__adv-toggle {
  align-self: flex-start;
  margin-top: 2px;
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-2xs);
  cursor: pointer;
  padding: 2px 0;
  &:hover { color: var(--g-accent, var(--td-brand-color)); }
}
.scene-view__f--adv {
  padding-left: 8px;
  border-left: 1px dashed var(--td-component-stroke);
  margin-left: 2px;
}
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
  font-size: var(--app-text-xs);
  line-height: 20px;
  background: var(--td-bg-color-secondarycontainer);
  border: 1px solid var(--td-component-stroke);
  border-radius: var(--td-radius-default);
  overflow-wrap: anywhere;
  color: var(--td-text-color-primary);
}
.scene-view__tag-x {
  border: 0;
  background: transparent;
  color: var(--td-text-color-placeholder);
  font-size: var(--app-text-2xs);
  cursor: pointer;
  padding: 0;
  line-height: 1;
  &:hover { color: var(--td-error-color); }
}
.scene-view__tag-add {
  flex: 1 1 90px;
  min-width: 80px;
  border: 0;
  border-bottom: 1px dashed var(--td-component-stroke);
  background: transparent;
  font-size: var(--app-text-xs);
  line-height: 20px;
  padding: 1px 2px;
  color: var(--td-text-color-primary);
  outline: none;
  &:focus { border-bottom-color: var(--td-brand-color); }
}
.scene-view__json :deep(.t-textarea__inner) {
  font-family: Consolas, Monaco, monospace;
  font-size: var(--app-text-2xs);
}
.scene-view__actions {
  display: flex;
  gap: 8px;
  justify-content: flex-end;
  border-top: 1px dashed var(--td-component-stroke);
  padding-top: 6px;
}
.scene-view__add { margin-top: 2px; }
.scene-view__empty {
  margin: 0;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  text-align: center;
  padding: 8px 0;
}
/* 输入控件字号统一（避免 TDesign 默认 14px 与面板 12px 混用） */
.scene-view :deep(.t-input__inner),
.scene-view :deep(.t-textarea__inner) {
  font-size: var(--app-text-xs);
}
.scene-view :deep(.t-input),
.scene-view :deep(.t-select) {
  font-size: var(--app-text-xs);
}
</style>
