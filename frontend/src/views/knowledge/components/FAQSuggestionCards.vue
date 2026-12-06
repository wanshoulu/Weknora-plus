<template>
  <div class="faq-suggest">
    <!-- 触发按钮：未生成时是「补充问法/优化答案」，已生成后变「重新生成」 -->
    <div class="faq-suggest__bar">
      <t-button size="small" variant="dashed" :loading="loading" :disabled="disabled" @click="run">
        <template #icon><t-icon name="robot" /></template>
        {{ triggerLabel }}
      </t-button>
      <button v-if="cards.length" type="button" class="faq-suggest__close" :aria-label="t('knowledgeEditor.faq.aiClose')"
        @click="reset">
        <t-icon name="close" size="14px" />
      </button>
    </div>

    <!-- 建议卡片列表（AiReviewCard 同款决策区：采纳/不采纳 → 已采纳/已忽略） -->
    <div v-if="cards.length || loading || error" class="faq-suggest__panel">
      <div class="faq-suggest__head">
        <span class="faq-suggest__badge">{{ t('knowledgeEditor.faq.aiSuggestBadge') }}</span>
      </div>

      <div v-if="loading" class="faq-suggest__hint">{{ t('knowledgeEditor.faq.aiGenerating') }}</div>
      <div v-else-if="error" class="faq-suggest__hint faq-suggest__hint--error">{{ error }}</div>
      <div v-else-if="!cards.length" class="faq-suggest__hint">{{ t('knowledgeEditor.faq.aiEmpty') }}</div>

      <template v-else>
        <div v-for="card in cards" :key="card.id" class="faq-suggest__card"
          :class="{ 'is-decided': !!card.decision }">
          <p class="faq-suggest__text">{{ card.text }}</p>
          <div v-if="!card.decision" class="faq-suggest__actions">
            <t-button size="small" variant="text" theme="success" :disabled="!canAccept" @click="accept(card)">
              {{ t('knowledgeEditor.faq.aiAccept') }}
            </t-button>
            <t-button size="small" variant="text" @click="ignore(card)">
              {{ t('knowledgeEditor.faq.aiIgnore') }}
            </t-button>
          </div>
          <div v-else-if="card.decision === 'accepted'" class="faq-suggest__status faq-suggest__status--ok">
            ✓ {{ t('knowledgeEditor.faq.aiAccepted') }}
          </div>
          <div v-else class="faq-suggest__status">{{ t('knowledgeEditor.faq.aiIgnored') }}</div>
        </div>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'

/**
 * Inline AI suggestion cards for one FAQ editor field.
 *
 * Mirrors the graph quality "AI 建议 → 采纳" pattern (AiReviewCard.vue):
 * the parent supplies a generate() that returns candidate strings and an
 * accept() that writes one into the editor form and reports whether it stuck.
 * The component owns all transient UI state (loading / error / per-card
 * decision) so the parent only wires the two callbacks.
 */
interface SuggestionCard {
  id: number
  text: string
  decision?: 'accepted' | 'ignored'
}

const props = defineProps<{
  /** Button label, e.g. 补充问法 / 优化答案. */
  triggerLabel: string
  /** Returns candidate suggestion strings; throws to surface an error. */
  generate: () => Promise<string[]>
  /** Writes one suggestion into the form; true when it was added/replaced. */
  accept: (text: string) => boolean
  /** False disables every 采纳 button (e.g. the list hit its cap). */
  canAccept?: boolean
  /** Disables the trigger button (e.g. while the entry is saving). */
  disabled?: boolean
}>()

const { t } = useI18n()

const loading = ref(false)
const error = ref('')
const cards = ref<SuggestionCard[]>([])
let seq = 0
// Bumped by every run and by reset(), so a response from a run the user has
// already dismissed or replaced cannot overwrite the current panel.
let runSeq = 0

const triggerLabel = computed(() =>
  cards.value.length ? t('knowledgeEditor.faq.aiRegenerate') : props.triggerLabel,
)

// Accept is enabled unless the parent explicitly reports the target is full.
const canAccept = computed(() => props.canAccept !== false)

async function run() {
  const token = ++runSeq
  loading.value = true
  error.value = ''
  try {
    const items = await props.generate()
    if (token !== runSeq) return
    cards.value = (items || [])
      .map(text => String(text).trim())
      .filter(Boolean)
      .map(text => ({ id: ++seq, text }))
  } catch (err) {
    if (token !== runSeq) return
    cards.value = []
    error.value = (err as { message?: string })?.message || t('knowledgeEditor.faq.aiFailed')
  } finally {
    if (token === runSeq) loading.value = false
  }
}

function accept(card: SuggestionCard) {
  // The parent decides whether the value could be written (dedupe / cap);
  // only a successful write flips the card to 已采纳.
  if (props.accept(card.text)) card.decision = 'accepted'
}

function ignore(card: SuggestionCard) {
  card.decision = 'ignored'
}

function reset() {
  runSeq++
  loading.value = false
  cards.value = []
  error.value = ''
}

defineExpose({ reset })
</script>

<style scoped lang="less">
.faq-suggest {
  margin-top: 8px;
  min-width: 0;
}
.faq-suggest__bar {
  display: flex;
  align-items: center;
  gap: 6px;
}
.faq-suggest__close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  padding: 0;
  border: none;
  border-radius: var(--app-radius-xs, 4px);
  background: transparent;
  color: var(--td-text-color-placeholder, #999);
  cursor: pointer;

  &:hover {
    background: var(--td-bg-color-container-hover, #f3f3f3);
    color: var(--td-text-color-secondary, #6b7280);
  }
}
.faq-suggest__panel {
  margin-top: 8px;
  padding: 10px 12px;
  border-left: 2px solid #0052d9;
  background: var(--td-bg-color-secondarycontainer, #f7f8fa);
  border-radius: var(--app-radius-xs, 4px);
}
.faq-suggest__head {
  margin-bottom: 6px;
}
.faq-suggest__badge {
  display: inline-block;
  padding: 2px 8px;
  border-radius: var(--app-radius-xs, 4px);
  font-size: var(--app-text-xs, 11px);
  font-weight: 600;
  letter-spacing: 0.02em;
  color: #0052d9;
  background: rgba(0, 82, 217, 0.06);
}
.faq-suggest__hint {
  font-size: var(--app-text-sm, 12px);
  color: var(--td-text-color-secondary, #6b7280);

  &--error {
    color: var(--td-error-color, #d54941);
  }
}
.faq-suggest__card {
  padding: 8px 0;
  border-top: 1px solid var(--td-component-stroke, #e7e7e7);
  font-size: var(--app-text-sm, 12px);
  line-height: 1.65;

  &:first-of-type {
    border-top: none;
  }
  &.is-decided {
    opacity: 0.75;
  }
}
.faq-suggest__text {
  margin: 0;
  color: var(--td-text-color-primary, #1f2329);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
.faq-suggest__actions {
  margin-top: 4px;
  display: flex;
  gap: 8px;
  align-items: center;
}
.faq-suggest__status {
  margin-top: 4px;
  font-size: var(--app-text-xs, 11px);
  color: var(--td-text-color-placeholder, #999);

  &--ok {
    color: var(--td-success-color, #2ba471);
  }
}
</style>
