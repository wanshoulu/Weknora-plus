<template>
  <div v-if="visible" ref="rootElement" class="rag-pipeline-progress">
    <!-- Announcements need a region that outlives each wait row, otherwise screen
         readers miss a live region that appears together with its own text. -->
    <div class="sr-only" role="status" aria-live="polite">{{ liveStatusText }}</div>

    <!-- A turn that only recalled memory has no pipeline to draw. It borrows
         this component for the memory row alone, so anything derived from the
         agent event stream must stay out of the way — the agent timeline is
         rendering those same steps itself. -->
    <ChatMemoryStep
      v-if="memoryOnly"
      variant="root"
      :memories="memoryItems"
      :expanded="memoryExpanded"
      :forgetting-id="forgettingId"
      @toggle="toggleMemory"
      @forget="forgetMemory"
    />

    <div v-else-if="showPrePipelineWait" class="tree-children">
      <div class="tree-child tree-child-last streaming-loading-node">
        <div class="tree-branch" />
        <div class="tree-child-content">
          <div class="tool-event">
            <div class="action-card action-pending">
              <div class="action-header no-results">
                <div class="action-title">
                  <ChatTimelineIcon class="action-title-icon" name="lightbulb" :active="true" />
                  <span class="action-name">{{ t('chat.preparingAnswer') }}</span>
                  <span v-if="preWaitElapsedLabel" class="action-elapsed">{{ preWaitElapsedLabel }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div v-else-if="!showCollapsedRoot" class="tree-children">
      <ChatMemoryStep
        v-if="hasMemory"
        :memories="memoryItems"
        :expanded="memoryExpanded"
        :is-last="memoryIsLast"
        :forgetting-id="forgettingId"
        @toggle="toggleMemory"
        @forget="forgetMemory"
      />

      <div v-for="(step, index) in steps" :key="step.id" class="tree-child" :class="{
        'tree-child-last':
          !showDoneRow
          && !showWaitStep
          && !showThinkingStep
          && index === steps.length - 1,
      }">
        <div class="tree-branch" />
        <div class="tree-child-content">
          <div class="tool-event">
            <div
              class="action-card"
              :class="{ 'has-reference-trigger': step.canOpenReferences }"
              :role="step.canOpenReferences ? 'button' : undefined"
              :tabindex="step.canOpenReferences ? 0 : undefined"
              @click="handleStepClick(step)"
              @keydown.enter="handleStepClick(step)"
              @keydown.space.prevent="handleStepClick(step)"
            >
              <div
                class="action-header"
                :class="{ 'no-results': !step.canOpenReferences }"
              >
                <div class="action-title">
                  <ChatTimelineIcon class="action-title-icon" :name="step.iconName" :active="step.pending && !hasAnswer && !session?.is_completed" />
                  <span class="action-name" :class="{ 'is-running': step.pending }">{{ step.title }}</span>
                  <span v-if="stepElapsedLabel(step)" class="action-elapsed">{{ stepElapsedLabel(step) }}</span>
                </div>
              </div>
              <GraphIntentProgress
                v-if="step.pending && step.stageProgress.length"
                :stage-progress="step.stageProgress"
              />
              <GraphIntentSteps
                v-if="step.isGraphIntent"
                :tool-data="step.graphIntentData"
                :success="step.graphIntentSuccess"
              />
              <div v-else-if="step.summaryHtml" class="search-results-summary-fixed">
                <div class="results-summary-text" v-html="step.summaryHtml" />
              </div>
            </div>
          </div>
        </div>
      </div>

      <div
        v-if="showWaitStep"
        class="tree-child tree-child-last streaming-loading-node rag-model-wait-step"
      >
        <div class="tree-branch" />
        <div class="tree-child-content">
          <div class="tool-event">
            <div class="action-card" :class="{ 'action-pending': !waitStepStalled }">
              <div class="action-header no-results">
                <div class="action-title">
                  <ChatTimelineIcon class="action-title-icon" name="lightbulb" :active="!waitStepStalled" />
                  <span class="action-name">{{ waitStepText }}</span>
                  <span v-if="waitStepElapsedLabel" class="action-elapsed">{{ waitStepElapsedLabel }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div v-if="showThinkingStep" class="tree-child rag-thinking-step"
        :class="{ 'tree-child-last': !showDoneRow }">
        <div class="tree-branch" />
        <div class="tree-child-content">
          <div class="tool-event">
            <div class="action-card" :class="{ 'action-pending': thinkingPending }">
              <div class="action-header" :class="{ 'no-results': !thinkingContent }" @click="toggleThinking">
                <div class="action-title">
                  <ChatTimelineIcon class="action-title-icon" name="lightbulb" :active="thinkingActive" />
                  <span class="action-name">{{ t('agent.think') }}</span>
                  <span v-if="thinkingElapsedLabel" class="action-elapsed">{{ thinkingElapsedLabel }}</span>
                </div>
              </div>
              <div v-if="thinkingContent && thinkingExpanded" class="thinking-detail-content">
                {{ thinkingContent }}
              </div>
            </div>
          </div>
        </div>
      </div>

      <div v-if="showDoneRow" class="tree-child agent-step-done tree-child-last">
        <div class="tree-branch" />
        <div class="tree-child-content">
          <div class="tool-event">
            <div class="action-card">
              <div class="action-header no-results">
                <div class="action-title">
                  <ChatTimelineIcon class="action-title-icon" name="check-circle" />
                  <span class="action-name">{{ t('common.finish') }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div v-else class="tree-container">
      <div class="tool-event">
        <div class="action-card tree-root">
          <div class="tree-root-toolbar">
            <button
              type="button"
              class="tree-root-expand"
              :aria-expanded="showExpandedTimeline"
              :aria-label="collapsedStatusText"
              @click="toggleExpanded"
            >
              <span class="tree-root-status">{{ collapsedStatusText }}</span>
              <span
                v-if="referenceSummaryText"
                class="tree-root-reference"
              >
                {{ referenceSummaryText }}
              </span>
              <ChatTimelineIcon width="14" height="14"
                class="tree-root-expand__icon"
                :name="showExpandedTimeline ? 'chevron-down' : 'chevron-right'"
              />
            </button>
          </div>
        </div>
      </div>

      <div v-if="showExpandedTimeline" class="tree-children tree-children-expanded">
        <ChatMemoryStep
          v-if="hasMemory"
          :memories="memoryItems"
          :expanded="memoryExpanded"
          :is-last="memoryIsLast"
          :forgetting-id="forgettingId"
          @toggle="toggleMemory"
          @forget="forgetMemory"
        />

        <div v-for="(step, index) in steps" :key="step.id" class="tree-child"
          :class="{ 'tree-child-last': index === steps.length - 1 && !showDoneRow && !showThinkingStep }">
          <div class="tree-branch" />
          <div class="tree-child-content">
            <div class="tool-event">
              <div
                class="action-card"
                :class="{ 'has-reference-trigger': step.canOpenReferences }"
                :role="step.canOpenReferences ? 'button' : undefined"
                :tabindex="step.canOpenReferences ? 0 : undefined"
                @click="handleStepClick(step)"
                @keydown.enter="handleStepClick(step)"
                @keydown.space.prevent="handleStepClick(step)"
              >
                <div
                  class="action-header"
                  :class="{ 'no-results': !step.canOpenReferences }"
                >
                  <div class="action-title">
                    <ChatTimelineIcon class="action-title-icon" :name="step.iconName" :active="step.pending && !hasAnswer && !session?.is_completed" />
                    <span class="action-name" :class="{ 'is-running': step.pending }">{{ step.title }}</span>
                    <span v-if="stepElapsedLabel(step)" class="action-elapsed">{{ stepElapsedLabel(step) }}</span>
                  </div>
                </div>
                <GraphIntentProgress
                  v-if="step.pending && step.stageProgress.length"
                  :stage-progress="step.stageProgress"
                />
                <GraphIntentSteps
                  v-if="step.isGraphIntent"
                  :tool-data="step.graphIntentData"
                  :success="step.graphIntentSuccess"
                />
                <div v-else-if="step.summaryHtml" class="search-results-summary-fixed">
                  <div class="results-summary-text" v-html="step.summaryHtml" />
                </div>
              </div>
            </div>
          </div>
        </div>

        <div v-if="showThinkingStep" class="tree-child rag-thinking-step" :class="{ 'tree-child-last': !showDoneRow }">
          <div class="tree-branch" />
          <div class="tree-child-content">
            <div class="tool-event">
              <div class="action-card" :class="{ 'action-pending': thinkingPending }">
                <div class="action-header" :class="{ 'no-results': !thinkingContent }" @click="toggleThinking">
                  <div class="action-title">
                    <ChatTimelineIcon class="action-title-icon" name="lightbulb" :active="thinkingActive" />
                    <span class="action-name">{{ t('agent.think') }}</span>
                    <span v-if="thinkingElapsedLabel" class="action-elapsed">{{ thinkingElapsedLabel }}</span>
                  </div>
                </div>
                <div v-if="thinkingContent && thinkingExpanded" class="thinking-detail-content">
                  {{ thinkingContent }}
                </div>
              </div>
            </div>
          </div>
        </div>

        <div v-if="showDoneRow" class="tree-child agent-step-done tree-child-last">
          <div class="tree-branch" />
          <div class="tree-child-content">
            <div class="tool-event">
              <div class="action-card">
                <div class="action-header no-results">
                  <div class="action-title">
                    <ChatTimelineIcon class="action-title-icon" name="check-circle" />
                    <span class="action-name">{{ t('common.finish') }}</span>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import ChatTimelineIcon from '@/components/ChatTimelineIcon.vue'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import ChatMemoryStep from './ChatMemoryStep.vue'
import { useChatMemoryRow } from '@/composables/useChatMemoryRow'
import { getAgentToolIconName } from '@/utils/agent-tool-icons'
import {
  getKnowledgeSearchSummaryHtml,
  getRagPipelineStepTitle,
  getRetrievalSearchSource,
} from '@/utils/agent-tool-display'
import { getAttachmentParsingSummaryHtml } from '@/utils/attachmentParsingDisplay'
import GraphIntentSteps from './GraphIntentSteps.vue'
import GraphIntentProgress from './GraphIntentProgress.vue'
import { RAG_RETRIEVAL_TOOL_NAMES, RAG_TIMELINE_TOOL_NAMES } from '@/utils/rag-pipeline-history'
import { useChatReferencesDrawer } from '@/composables/useChatReferencesDrawer'
import { buildReferenceSections } from '@/utils/referenceSources'
import {
  createRagWaitController,
  getRagPipelineWaitKind,
  type RagWaitView,
} from '@/utils/rag-pipeline-state'

const props = defineProps<{
  session?: {
    id?: string | number
    agentEventStream?: Array<Record<string, unknown>>
    content?: string
    knowledge_references?: Array<{ chunk_type?: string; knowledge_id?: string; knowledge_title?: string }>
    used_memories?: Array<{ id: string; kind: string; content: string }>
    is_completed?: boolean
  }
  embeddedMode?: boolean
  // Set by hosts that already render their own timeline (the agent stream) and
  // only need the memory row from here.
  memoryOnly?: boolean
}>()

const { t } = useI18n()
const referencesDrawer = useChatReferencesDrawer()
const userExpanded = ref(false)
const thinkingExpanded = ref(true)
const rootElement = ref<HTMLElement | null>(null)
const waitView = ref<RagWaitView>({ kind: 'none', stalled: false })
const waitController = createRagWaitController((view) => {
  waitView.value = view
})

// Long-term memory is shown as a timeline row rather than as a card of its
// own: it is one more thing the turn did before answering, and giving it a
// separate visual language would make it read as unrelated to the pipeline.
const {
  memoryItems,
  hasMemory,
  expanded: memoryExpanded,
  forgettingId,
  toggle: toggleMemory,
  forget: forgetMemory,
} = useChatMemoryRow(() => props.session?.used_memories)

const thinkingContent = computed(() => {
  const stream = props.session?.agentEventStream
  if (!Array.isArray(stream)) return ''
  return stream
    .filter((event) => event.type === 'thinking')
    .map((event) => String(event.content || ''))
    .join('')
})

const hasThinking = computed(() => thinkingContent.value.trim().length > 0)

const hasThinkingEvent = computed(() => {
  const stream = props.session?.agentEventStream
  if (!Array.isArray(stream)) return false
  return stream.some((event) => event.type === 'thinking')
})

const hasAnswer = computed(() => {
  const sessionContent = props.session?.content
  if (typeof sessionContent === 'string' && sessionContent.trim().length > 0) return true

  const stream = props.session?.agentEventStream
  if (!stream?.length) return false
  return stream.some((event) => {
    if (event.type !== 'answer' || event.superseded) return false
    const content = event.content
    return typeof content === 'string' && content.trim().length > 0
  })
})

const hasReferences = computed(
  () => (props.session?.knowledge_references?.length ?? 0) > 0,
)

const referenceSections = computed(() => buildReferenceSections(props.session?.knowledge_references))

/**
 * Stage rows from a pending graph_intent_trial tool_call. Entries arrive as JSON
 * over the event bus, so anything that is not a plain object is dropped rather
 * than rendered as "[object Object]".
 */
const extractStageProgress = (args: unknown): Array<Record<string, unknown>> => {
  const raw = (args as Record<string, unknown> | null | undefined)?.stage_progress
  if (!Array.isArray(raw)) return []
  return raw.filter(
    (row: unknown): row is Record<string, unknown> =>
      !!row && typeof row === 'object' && !Array.isArray(row),
  )
}

const steps = computed(() => {
  const stream = props.session?.agentEventStream
  if (!stream?.length) return []

  return stream
    .filter((event) => {
      return (
        event.type === 'tool_call' &&
        typeof event.tool_name === 'string' &&
        RAG_TIMELINE_TOOL_NAMES.has(event.tool_name)
      )
    })
    .map((event) => {
      const toolName = String(event.tool_name)
      const pending = event.pending === true
      const toolData =
        event.tool_data && typeof event.tool_data === 'object'
          ? (event.tool_data as Record<string, unknown>)
          : null

      const isSearchTool = RAG_RETRIEVAL_TOOL_NAMES.has(toolName)
      const isAttachmentTool = toolName === 'attachment_parsing' || toolName === 'image_analysis'
      const isGraphIntentTool = toolName === 'graph_intent_trial'
      const searchSource = isSearchTool
        ? getRetrievalSearchSource(event.arguments, toolData)
        : undefined
      let summaryHtml = ''
      if (!pending && isSearchTool && toolData) {
        summaryHtml = getKnowledgeSearchSummaryHtml(t, toolData)
      } else if (!pending && isAttachmentTool) {
        summaryHtml = getAttachmentParsingSummaryHtml(t, event)
      }
      const canOpenReferences = !pending && isSearchTool && hasReferences.value

      // Live stage list while the trial is in flight. The backend re-emits this
      // tool_call with an accumulating arguments.stage_progress each time a path
      // finishes; when it is absent (engine without the streaming endpoint, or a
      // replayed history record) this is empty and the pending card renders the
      // plain spinner title exactly as before.
      const stageProgress = isGraphIntentTool
        ? extractStageProgress(event.arguments)
        : []

      return {
        id: String(event.tool_call_id || `${toolName}-${event.timestamp || 0}`),
        toolName,
        pending,
        startedAt: Number((event as Record<string, unknown>).timestamp || 0),
        // The intent pipeline renders as a component, not as a v-html summary:
        // it has four staged rows with their own inputs and outputs.
        isGraphIntent: isGraphIntentTool && !pending,
        graphIntentData: isGraphIntentTool ? (toolData as Record<string, unknown> | null) : null,
        graphIntentSuccess: event.success as boolean | undefined,
        iconName: getAgentToolIconName(toolName, searchSource),
        title: getRagPipelineStepTitle(t, {
          tool_name: toolName,
          pending,
          success: event.success as boolean | undefined,
          arguments: event.arguments,
          tool_data: toolData,
        }),
        summaryHtml,
        canOpenReferences,
        stageProgress,
      }
    })
})

const allStepsDone = computed(
  () => steps.value.length > 0 && steps.value.every((step) => !step.pending),
)

const hasCompletedRetrievalStep = computed(() => steps.value.some(
  (step) => RAG_RETRIEVAL_TOOL_NAMES.has(step.toolName) && !step.pending,
))

const waitKind = computed(() => getRagPipelineWaitKind({
  isCompleted: Boolean(props.session?.is_completed),
  hasAnswer: hasAnswer.value,
  hasThinkingEvent: hasThinkingEvent.value,
  stepCount: steps.value.length,
  allStepsDone: allStepsDone.value,
  hasCompletedRetrievalStep: hasCompletedRetrievalStep.value,
}))

const showWaitStep = computed(() => waitView.value.kind !== 'none')

const waitStepStalled = computed(() => waitView.value.stalled)

const waitStepText = computed(() => {
  if (waitView.value.stalled) return t('chat.modelStillResponding')
  return waitView.value.kind === 'model'
    ? t('chat.connectingModelAndGeneratingAnswer')
    : t('chat.preparingAnswer')
})

const showCollapsedRoot = computed(
  () =>
    (hasAnswer.value || Boolean(props.session?.is_completed)) &&
    (steps.value.length > 0 || hasThinking.value),
)

const showExpandedTimeline = computed(() => {
  if (!showCollapsedRoot.value) return true
  return userExpanded.value
})

const showDoneRow = computed(() => {
  const turnDone = hasAnswer.value || Boolean(props.session?.is_completed)
  if (!turnDone) return false
  // A timeline rendered only because memory was used has nothing to report as
  // finished; adding a "done" row there would put a step into plain chat that
  // never had one.
  if (steps.value.length === 0 && !hasThinking.value) return false
  if (steps.value.length > 0 && !allStepsDone.value) return false
  return true
})

const showPrePipelineWait = computed(() => {
  if (hasAnswer.value || props.session?.is_completed || steps.value.length > 0 || hasThinking.value) {
    return false
  }
  // Memory is recalled before the first token, so once it is on screen the
  // turn is visibly under way and the placeholder would be redundant.
  return !hasMemory.value
})

// Only show the thinking row once the backend actually streams thinking events.
// Do not pre-empt during the model phase — that flashes "思考" even when thinking is disabled.
const showThinkingStep = computed(() => hasThinkingEvent.value)

const thinkingActive = computed(
  () => showThinkingStep.value && !hasAnswer.value && !props.session?.is_completed,
)

const thinkingPending = computed(
  () =>
    showThinkingStep.value &&
    !hasThinking.value &&
    !hasAnswer.value &&
    !props.session?.is_completed,
)

const isThinkingStreaming = computed(
  () =>
    showThinkingStep.value &&
    thinkingExpanded.value &&
    !hasAnswer.value &&
    !props.session?.is_completed,
)

const now = ref(Date.now())
const mountedAt = Date.now()
const preWaitStartedAt = ref(Date.now())
const waitStartedAt = ref(Date.now())
const thinkingStartedAt = ref(Date.now())

const formatElapsed = (ms: number): string => {
  if (!Number.isFinite(ms) || ms < 0) return '0s'
  const seconds = Math.floor(ms / 1000)
  if (seconds < 60) return `${seconds}s`
  const minutes = Math.floor(seconds / 60)
  return `${minutes}m ${seconds % 60}s`
}

const elapsedLabel = (ms: number): string => {
  if (!Number.isFinite(ms) || ms < 1000) return ''
  return t('agentStream.toolStatus.elapsed', { duration: formatElapsed(ms) })
}

const stepElapsedLabel = (step: { pending?: boolean; startedAt?: number }): string => {
  if (!step.pending) return ''
  return elapsedLabel(Math.max(0, now.value - (step.startedAt || mountedAt)))
}

const preWaitElapsedLabel = computed(() =>
  showPrePipelineWait.value ? elapsedLabel(Math.max(0, now.value - preWaitStartedAt.value)) : '',
)

const waitStepElapsedLabel = computed(() =>
  showWaitStep.value ? elapsedLabel(Math.max(0, now.value - waitStartedAt.value)) : '',
)

const thinkingElapsedLabel = computed(() =>
  thinkingActive.value ? elapsedLabel(Math.max(0, now.value - thinkingStartedAt.value)) : '',
)

const hasLiveTimer = computed(() => {
  if (hasAnswer.value || props.session?.is_completed) return false
  return (
    showPrePipelineWait.value ||
    showWaitStep.value ||
    thinkingActive.value ||
    steps.value.some((step) => step.pending)
  )
})

let liveTicker: ReturnType<typeof setInterval> | null = null
watch(hasLiveTimer, (active) => {
  if (active) {
    now.value = Date.now()
    if (!liveTicker) {
      liveTicker = setInterval(() => {
        now.value = Date.now()
      }, 1000)
    }
  } else if (liveTicker) {
    clearInterval(liveTicker)
    liveTicker = null
  }
}, { immediate: true })

watch(showPrePipelineWait, (active) => {
  if (active) preWaitStartedAt.value = Date.now()
})
watch(showWaitStep, (active) => {
  if (active) waitStartedAt.value = Date.now()
})
watch(showThinkingStep, (active) => {
  if (active) thinkingStartedAt.value = Date.now()
})

// Memory alone is enough to render: a plain-chat answer that used memory still
// needs somewhere to say so.
const visible = computed(() => {
  if (props.memoryOnly) return hasMemory.value
  return (
    steps.value.length > 0 || showPrePipelineWait.value || showThinkingStep.value || hasMemory.value
  )
})

// The memory row leads the timeline, so it is only the last node when nothing
// else rendered.
const memoryIsLast = computed(
  () => steps.value.length === 0 && !showWaitStep.value && !showThinkingStep.value && !showDoneRow.value,
)

const liveStatusText = computed(() => {
  if (showPrePipelineWait.value) return t('chat.preparingAnswer')
  if (showWaitStep.value) return waitStepText.value
  return ''
})

const collapsedStatusText = computed(() => {
  if (steps.value.length === 0) {
    return hasThinking.value ? t('agentStream.toolStatus.thinkingDone') : ''
  }
  return t('agentStream.ragPipeline.searchDone')
})

const referenceSummaryText = computed(() => {
  const docCount = referenceSections.value.find((section) => section.id === 'documents')?.items.length ?? 0
  const webCount = referenceSections.value.find((section) => section.id === 'web')?.items.length ?? 0

  if (docCount > 0 && webCount > 0) {
    return t('chat.referencesDocAndWebCount', { docCount, webCount })
  }
  if (docCount > 0) {
    return t('chat.referencesDocCount', { count: docCount })
  }
  if (webCount > 0) {
    return t('chat.referencesWebCount', { count: webCount })
  }

  return ''
})

function toggleReferencesDrawer() {
  const refs = props.session?.knowledge_references
  if (!referencesDrawer || !refs?.length) return
  referencesDrawer.toggle({
    references: refs,
    highlight: null,
    messageId: props.session?.id ? String(props.session.id) : '',
    sourceKey: `rag:${props.session?.id || refs.map((item) => item.knowledge_id || item.knowledge_title).join('|')}`,
  })
}

function handleStepClick(step: { canOpenReferences?: boolean }) {
  if (!step.canOpenReferences) return
  toggleReferencesDrawer()
}

function toggleExpanded() {
  userExpanded.value = !userExpanded.value
}

function toggleThinking() {
  if (!showThinkingStep.value || !thinkingContent.value) return
  thinkingExpanded.value = !thinkingExpanded.value
}

function scrollThinkingDetailToBottom() {
  nextTick(() => {
    if (!rootElement.value) return
    rootElement.value.querySelectorAll('.thinking-detail-content').forEach((el) => {
      const htmlEl = el as HTMLElement
      htmlEl.scrollTop = htmlEl.scrollHeight
    })
  })
}

watch(thinkingPending, (pending) => {
  if (pending) {
    thinkingExpanded.value = true
  }
})

watch(waitKind, (kind) => waitController.update(kind), { immediate: true })

watch(hasAnswer, (answered) => {
  if (answered && hasThinking.value) {
    thinkingExpanded.value = false
  }
})

watch(thinkingContent, () => {
  if (!isThinkingStreaming.value) return
  scrollThinkingDetailToBottom()
})

watch(thinkingExpanded, (expanded) => {
  if (!expanded || !isThinkingStreaming.value) return
  scrollThinkingDetailToBottom()
})

onBeforeUnmount(() => {
  if (liveTicker) {
    clearInterval(liveTicker)
    liveTicker = null
  }
  waitController.dispose()
})
</script>

<style scoped lang="less">
@import (reference) '@/components/css/chat-timeline-theme.less';
@import '@/components/css/chat-timeline-loading.less';

.rag-pipeline-progress {
  .chat-timeline-theme();

  margin: 0;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}

.tree-container {
  margin: 0 0 8px;
  position: relative;
}

.tree-root {
  margin-bottom: 0;

  .tree-root-toolbar {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    width: 100%;
    min-width: 0;
  }

  .tree-root-expand {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    margin: 0;
    padding: 0;
    border: 0;
    border-radius: var(--app-radius-xs);
    background: transparent;
    color: var(--td-text-color-secondary);
    font-size: var(--app-text-base);
    line-height: 22px;
    cursor: pointer;
    flex: 0 1 auto;
    min-width: 0;
    max-width: 100%;

    &:hover {
      background: transparent;
      color: var(--td-text-color-primary);
    }
  }

  .tree-root-status,
  .tree-root-reference {
    flex: 0 1 auto;
    min-width: 0;
    white-space: nowrap;
  }

  .tree-root-reference {
    display: inline-flex;
    align-items: center;
    gap: 6px;

    &::before {
      content: '';
      width: 3px;
      height: 3px;
      border-radius: 50%;
      background: currentColor;
      opacity: 0.65;
      flex-shrink: 0;
    }
  }

  .tree-root-expand__icon {
    flex-shrink: 0;
    font-size: var(--app-text-base);
    color: currentColor;
  }

}

.tree-children {
  position: relative;
  padding-left: 0;
  margin-top: 0;
  margin-left: 10px;
}

.tree-children-expanded {
  margin-top: 14px;
}

.tree-child {
  position: relative;
  padding-left: 42px;
  padding-bottom: 0;
  margin-bottom: 14px;

  &::before {
    content: '';
    position: absolute;
    left: 9px;
    top: 22px;
    bottom: -14px;
    width: 0;
    border-left: 1px solid var(--agent-step-line-color);
  }

  .tree-branch {
    display: none;
  }

  &.tree-child-last {
    margin-bottom: 0;

    &::before {
      content: none;
    }
  }
}

.tool-event {
  .action-card {
    position: relative;
    background: transparent;
    border: 0;
    box-shadow: none;

    &.has-reference-trigger {
      cursor: pointer;

      &:hover {
        .action-title-icon,
        .action-name,
        .results-summary-text {
          color: var(--td-text-color-primary);
        }
      }
    }
  }

  .action-header {
    display: flex;
    align-items: center;
    min-height: 24px;
    padding: 0;
    cursor: pointer;
    user-select: none;

    &.no-results {
      cursor: default;
    }
  }

  .action-title {
    display: flex;
    align-items: center;
    gap: 12px;
    position: relative;
    flex: 0 1 auto;
    min-width: 0;

    .action-show-icon {
      flex-shrink: 0;
      margin-left: 2px;
    }
  }

  .action-title-icon {
    position: absolute;
    left: -42px;
    top: 3px;
    width: 18px;
    height: 18px;
    flex-shrink: 0;
    color: var(--agent-step-icon-color);
  }

  .action-name {
    font-size: var(--agent-step-text-size);
    line-height: 1.55;
    font-weight: 400;
    color: var(--agent-step-color);
    word-break: break-word;
    max-width: min(820px, 100%);
  }
}

.search-results-summary-fixed {
  padding: 2px 0 0 0;

  // Injected via v-html, so the scoped attribute never lands on these nodes.
  :deep(.gi-flow) {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 4px;
    font-size: var(--agent-step-summary-size);
    line-height: 1.6;
    color: var(--agent-step-color);
  }

  :deep(.gi-node) {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 1px 6px;
    border-radius: var(--td-radius-default);
    background: var(--td-bg-color-component);

    &.ok,
    &.verdict {
      color: var(--td-brand-color);
      background: color-mix(in srgb, var(--td-brand-color) 10%, transparent);
    }

    &.skipped {
      color: var(--td-text-color-placeholder);
    }

    &.degraded {
      color: var(--td-warning-color);
      background: color-mix(in srgb, var(--td-warning-color) 10%, transparent);
    }

    &.unavailable,
    &.failed {
      color: var(--td-error-color);
      background: color-mix(in srgb, var(--td-error-color) 10%, transparent);
    }
  }

  :deep(.gi-note) {
    color: var(--td-text-color-placeholder);
    font-size: 0.94em;
  }

  :deep(.gi-arrow) {
    color: var(--td-text-color-placeholder);
  }

  :deep(.gi-meta) {
    margin-top: 3px;
    font-size: var(--agent-step-summary-size);
    color: var(--td-text-color-placeholder);
  }

  :deep(.gi-error) {
    margin-top: 3px;
    font-size: var(--agent-step-summary-size);
    color: var(--td-error-color);
  }

  .results-summary-text {
    font-size: var(--agent-step-summary-size);
    font-weight: 400;
    color: var(--agent-step-color);
    line-height: 1.5;

    :deep(strong) {
      color: var(--agent-step-color);
      font-weight: 500;
    }
  }
}

.rag-thinking-step {
  .thinking-detail-content {
    margin-top: 4px;
    padding: 0;
    font-size: var(--agent-step-summary-size);
    font-weight: 400;
    color: var(--agent-step-color);
    line-height: 1.55;
    white-space: pre-wrap;
    word-break: break-word;
    max-height: 200px;
    overflow-y: auto;
  }

  .action-pending .action-name {
    color: var(--agent-step-color);
  }
}

.action-elapsed {
  flex-shrink: 0;
  margin-left: 4px;
  font-size: var(--app-text-xs);
  color: var(--td-text-color-placeholder);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

@media (max-width: 640px) {
  .tree-root {
    .tree-root-toolbar {
      gap: 8px;
    }

    .tree-root-expand {
      max-width: 100%;
    }
  }
}
</style>
