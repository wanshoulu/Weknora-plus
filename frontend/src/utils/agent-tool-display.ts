import type { ComposerTranslation } from 'vue-i18n'

export type RetrievalSearchSource = 'knowledge' | 'web' | 'mixed'

function collectQueryStrings(value: unknown): string[] {
  if (value == null) return []

  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return []
    if (trimmed.startsWith('[')) {
      try {
        const parsed = JSON.parse(trimmed)
        if (Array.isArray(parsed)) {
          return parsed.filter((q): q is string => typeof q === 'string' && Boolean(q.trim()))
        }
      } catch {
        // fall through to treat as a single query string
      }
    }
    return [trimmed]
  }

  if (Array.isArray(value)) {
    return value.filter((q): q is string => typeof q === 'string' && Boolean(q.trim()))
  }

  return []
}

export function getQueryText(args: unknown): string {
  if (!args) return ''

  let parsedArgs = args
  if (typeof parsedArgs === 'string') {
    try {
      parsedArgs = JSON.parse(parsedArgs)
    } catch {
      return ''
    }
  }

  if (!parsedArgs || typeof parsedArgs !== 'object') return ''

  const queries: string[] = []
  const record = parsedArgs as Record<string, unknown>

  queries.push(...collectQueryStrings(record.query))
  queries.push(...collectQueryStrings(record.queries))

  return Array.from(new Set(queries)).join('，')
}

export function getWikiPageText(args: unknown): string {
  if (!args) return ''

  let parsedArgs = args
  if (typeof parsedArgs === 'string') {
    try {
      parsedArgs = JSON.parse(parsedArgs)
    } catch {
      return ''
    }
  }

  if (!parsedArgs || typeof parsedArgs !== 'object') return ''

  const record = parsedArgs as Record<string, unknown>
  const slugs = [
    ...collectQueryStrings(record.slug),
    ...collectQueryStrings(record.slugs),
  ]
  return Array.from(new Set(slugs)).join('、')
}

export function getRetrievalSearchSource(
  args: unknown,
  toolData?: Record<string, unknown> | null,
): RetrievalSearchSource {
  const fromArgs =
    args && typeof args === 'object'
      ? String((args as Record<string, unknown>).search_source || '')
      : ''
  const fromData = toolData ? String(toolData.search_source || '') : ''
  const source = (fromData || fromArgs).trim()
  if (source === 'web' || source === 'mixed') {
    return source
  }
  return 'knowledge'
}

// kb_counts is keyed by knowledge base id. The caption says "files", so count
// distinct documents on the result rows instead. A blank id falls back to the
// title, which is what the expanded result list shows. History copies web hits
// into results (knowledge_id is the URL) and used to leave them out of
// kb_counts, so a web_search row is not a file.
export function countSearchResultFiles(results: unknown): number {
  if (!Array.isArray(results)) return 0
  const files = new Set<string>()
  for (const item of results) {
    if (!item || typeof item !== 'object') continue
    const row = item as Record<string, unknown>
    if (row.chunk_type === 'web_search') continue
    const key = searchResultFileKey(row)
    if (key) files.add(key)
  }
  return files.size
}

function searchResultFileKey(row: Record<string, unknown>): string {
  const id = typeof row.knowledge_id === 'string' ? row.knowledge_id.trim() : ''
  if (id) return id
  return typeof row.knowledge_title === 'string' ? row.knowledge_title.trim() : ''
}

function getRetrievalStatusKeys(source: RetrievalSearchSource, failed: boolean) {
  if (source === 'web') {
    return failed
      ? { pending: 'agentStream.ragPipeline.searchingWeb', pendingWithQuery: 'agentStream.ragPipeline.searchingWebWithQuery', done: 'agentStream.toolStatus.webSearch', doneFailed: 'agentStream.toolStatus.webSearchFailed' }
      : { pending: 'agentStream.ragPipeline.searchingWeb', pendingWithQuery: 'agentStream.ragPipeline.searchingWebWithQuery', done: 'agentStream.toolStatus.webSearch', doneFailed: 'agentStream.toolStatus.webSearchFailed' }
  }
  if (source === 'mixed') {
    return {
      pending: 'agentStream.ragPipeline.searchingMixed',
      pendingWithQuery: 'agentStream.ragPipeline.searchingMixedWithQuery',
      done: 'agentStream.toolStatus.searchMixed',
      doneFailed: 'agentStream.toolStatus.searchMixedFailed',
    }
  }
  return {
    pending: 'agentStream.ragPipeline.searching',
    pendingWithQuery: 'agentStream.ragPipeline.searchingWithQuery',
    done: 'agentStream.toolStatus.searchKb',
    doneFailed: 'agentStream.toolStatus.searchKbFailed',
  }
}

export function getKnowledgeSearchSummaryHtml(
  t: ComposerTranslation,
  toolData: Record<string, unknown> | null | undefined,
): string {
  if (!toolData) return ''

  const results = toolData.results
  const count = (Array.isArray(results) ? results.length : 0) || Number(toolData.count) || 0
  if (count === 0) {
    // Retrieval found candidates but none cleared the relevance threshold, so the
    // turn answered from the fallback with nothing retrieved in its context. Say
    // that rather than "no matching content": the difference is what tells you to
    // look at the threshold instead of the knowledge base.
    const candidateCount = Number(toolData.candidate_count) || 0
    if (candidateCount > 0) {
      return t('agentStream.search.candidatesBelowThreshold', {
        count: `<strong>${candidateCount}</strong>`,
      })
    }
    return t('agentStream.search.noResults')
  }

  const searchSource = getRetrievalSearchSource(null, toolData)
  const webCount = Number(toolData.web_count) || 0
  const docCount = Number(toolData.doc_count) || 0

  if (searchSource === 'web' || (webCount > 0 && docCount === 0)) {
    return t('agentStream.search.webResults', { count: `<strong>${count}</strong>` })
  }

  const fileCount = countSearchResultFiles(results)
  if (fileCount > 0) {
    return t('agentStream.search.foundResultsFromFiles', {
      count: `<strong>${count}</strong>`,
      files: `<strong>${fileCount}</strong>`,
    })
  }

  if (searchSource === 'mixed' && docCount > 0 && webCount > 0) {
    return t('agentStream.search.foundMixedResults', {
      count: `<strong>${count}</strong>`,
      docCount: `<strong>${docCount}</strong>`,
      webCount: `<strong>${webCount}</strong>`,
    })
  }

  return t('agentStream.search.foundResults', { count: `<strong>${count}</strong>` })
}

export function getGraphQuerySummaryHtml(
  t: ComposerTranslation,
  toolData: Record<string, unknown> | null | undefined,
): string {
  if (!toolData) return ''

  const results = toolData.results
  const chunkCount = (Array.isArray(results) ? results.length : 0) || Number(toolData.count) || 0
  const relations = toolData.relations
  let relationCount = Array.isArray(relations) ? relations.length : 0
  if (!relationCount) {
    relationCount = Number(
      toolData.relation_count ?? toolData.relations_count ?? toolData.total_relations ?? 0,
    ) || 0
  }

  if (chunkCount === 0 && relationCount === 0) {
    return t('agentStream.search.noResults')
  }
  if (chunkCount > 0 && relationCount > 0) {
    return t('agentStream.toolStatus.graphQuerySummary', {
      chunks: `<strong>${chunkCount}</strong>`,
      relations: `<strong>${relationCount}</strong>`,
    })
  }
  if (relationCount > 0) {
    return t('agentStream.toolStatus.graphQuerySummaryRelations', {
      relations: `<strong>${relationCount}</strong>`,
    })
  }
  return t('agentStream.toolStatus.graphQuerySummaryChunks', {
    chunks: `<strong>${chunkCount}</strong>`,
  })
}

export function getWikiSearchSummaryHtml(
  t: ComposerTranslation,
  event: { tool_data?: Record<string, unknown> | null; output?: unknown },
): string {
  const data = event.tool_data ?? {}
  const found = data.found_kbs
  let count = 0
  // The backend's <search_results count="N"> carries the total hit count.
  // `found_kbs` is a slug -> kbIDs map used for page resolution, so its key
  // count can differ from the number of hits; only use it as a fallback.
  if (typeof event.output === 'string') {
    const match = event.output.match(/<search_results[^>]*\bcount="(\d+)"/)
    if (match) count = Number(match[1]) || 0
  }
  if (!count) {
    if (Array.isArray(found)) {
      count = found.length
    } else if (found && typeof found === 'object') {
      count = Object.keys(found as Record<string, unknown>).length
    }
  }
  if (count <= 0) {
    return t('agentStream.search.noResults')
  }
  return t('agentStream.search.foundWikiResults', { count: `<strong>${count}</strong>` })
}

export function getGraphIntentHitsSummaryHtml(
  t: ComposerTranslation,
  toolData: Record<string, unknown> | null | undefined,
): string {
  if (!toolData) return ''
  const hits = Array.isArray(toolData.hits) ? toolData.hits : []
  const matched = hits.filter((hit) => {
    if (!hit || typeof hit !== 'object') return false
    const status = String((hit as Record<string, unknown>).status || '')
    return status === 'matched' || status === 'clarify'
  }).length
  if (matched <= 0) {
    return t('agentStream.toolStatus.graphIntentNoMatch')
  }
  return t('agentStream.toolStatus.graphIntentMatched', { count: `<strong>${matched}</strong>` })
}

type RagPipelineEvent = {
  tool_name?: string
  pending?: boolean
  success?: boolean
  arguments?: unknown
  tool_data?: Record<string, unknown> | null
}

export function getRagPipelineStepTitle(t: ComposerTranslation, event: RagPipelineEvent): string {
  const toolName = String(event.tool_name || '')
  const pending = event.pending === true
  const query =
    getQueryText(event.arguments) ||
    getQueryText(event.tool_data)

  if (toolName === 'query_understand') {
    return pending
      ? t('agentStream.toolStatus.queryUnderstanding')
      : t('agentStream.toolStatus.queryUnderstandDone')
  }

  if (toolName === 'knowledge_search' || toolName === 'search_knowledge') {
    const searchSource = getRetrievalSearchSource(event.arguments, event.tool_data)
    const labels = getRetrievalStatusKeys(searchSource, event.success === false)
    if (pending) {
      return query
        ? t(labels.pendingWithQuery, { query })
        : t(labels.pending)
    }

    const baseTitle = event.success === false ? t(labels.doneFailed) : t(labels.done)
    return query ? `${baseTitle}：「${query}」` : baseTitle
  }

  if (toolName === 'attachment_parsing') {
    if (pending) return t('agentStream.toolStatus.attachmentParsing')
    return event.success === false
      ? t('agentStream.toolStatus.attachmentParsingFailed')
      : t('agentStream.toolStatus.attachmentParsingDone')
  }

  if (toolName === 'image_analysis') {
    if (pending) return t('agentStream.toolStatus.imageAnalyzing')
    return event.success === false
      ? t('agentStream.toolStatus.imageAnalysisFailed')
      : t('agentStream.toolStatus.imageAnalysisDone')
  }

  if (toolName === 'graph_intent_trial') {
    if (pending) return t('agentStream.toolStatus.graphIntentTrialing')
    return event.success === false
      ? t('agentStream.toolStatus.calledFailed', { name: t('agentStream.tools.graphIntentTrial') })
      : t('agentStream.toolStatus.graphIntentTrialDone')
  }

  return ''
}

// The engine reports one flag per retrieval path, so the timeline has to show
// which paths actually ran: a 'skipped' semantic path and a degraded model
// verdict look identical in the answer text but mean very different things.
// The degraded reason is engine-supplied free text and reaches v-html, so it is
// escaped here rather than at the call site.
const GRAPH_INTENT_STAGE_ORDER = ['local', 'semantic', 'model'] as const
const GRAPH_INTENT_VERDICTS = new Set(['matched', 'clarify', 'no_match'])

function escapeGraphIntentText(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

type GraphIntentStageState = 'ok' | 'skipped' | 'degraded' | 'unavailable' | 'failed' | 'verdict'

function graphIntentStageState(
  raw: unknown,
  failed: boolean,
): { state: GraphIntentStageState; note: string } {
  if (failed) {
    return { state: 'failed', note: '' }
  }
  const value = String(raw ?? '').trim()
  if (!value || value === 'skipped') {
    return { state: 'skipped', note: '' }
  }
  if (value === 'ok') {
    return { state: 'ok', note: '' }
  }
  if (value === 'unavailable') {
    return { state: 'unavailable', note: '' }
  }
  if (value.startsWith('degraded')) {
    return { state: 'degraded', note: value.slice(value.indexOf(':') + 1).trim() }
  }
  return { state: 'degraded', note: value }
}

/** Renders the intent pipeline as one row: local -> semantic -> model -> verdict. */
export function getGraphIntentFlowHtml(
  t: ComposerTranslation,
  event: {
    success?: boolean
    duration_ms?: number
    duration?: number
    tool_data?: Record<string, unknown> | null
  },
): string {
  const data = (event.tool_data ?? {}) as Record<string, unknown>
  const stages = (data.stages ?? {}) as Record<string, unknown>
  const failed = event.success === false

  const nodes = GRAPH_INTENT_STAGE_ORDER.map((stage) => {
    const { state, note } = graphIntentStageState(stages[stage], failed)
    const label = t(`agentStream.graphIntent.steps.${stage}`)
    const suffix = note ? `<span class="gi-note">${escapeGraphIntentText(note)}</span>` : ''
    return `<span class="gi-node ${state}">${label}${suffix}</span>`
  })

  const statusKey = String(data.status ?? '')
  const verdictState: GraphIntentStageState = failed ? 'failed' : 'verdict'
  const verdictNote = failed
    ? t('agentStream.graphIntent.state.failed')
    : (GRAPH_INTENT_VERDICTS.has(statusKey) ? t(`agentStream.graphIntent.verdict.${statusKey}`) : '')
  nodes.push(
    `<span class="gi-node ${verdictState}">${t('agentStream.graphIntent.steps.verdict')}` +
    (verdictNote ? `<span class="gi-note">${escapeGraphIntentText(verdictNote)}</span>` : '') +
    `</span>`,
  )

  const ms = Number(event.duration_ms ?? event.duration ?? 0) || 0
  const count = Number(data.intent_count ?? 0) || 0
  const model = String(data.model ?? '').trim()
  let meta = ''
  if (count || ms) {
    meta = `<div class="gi-meta">` + escapeGraphIntentText(
      model
        ? t('agentStream.graphIntent.meta', { count, model, ms })
        : t('agentStream.graphIntent.metaNoModel', { count, ms }),
    ) + `</div>`
  }
  const errText = String(data.error ?? '').trim()
  const err = errText ? `<div class="gi-error">${escapeGraphIntentText(errText)}</div>` : ''

  return `<div class="gi-flow">${nodes.join('<span class="gi-arrow">&rarr;</span>')}</div>${meta}${err}`
}
