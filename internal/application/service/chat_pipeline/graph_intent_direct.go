package chatpipeline

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
)

// PluginGraphIntentDirect serves the builtin graph-intent QA agent. For this
// agent the pipeline output IS the intent-engine verdict — no retrieval, no
// LLM. It runs on the GRAPH_INTENT event: when IntentDirectMode is set it
// trials the graph KBs itself and relays the engine verdict verbatim.
//
// Contract alignment with the graph-builder intent consumption engine
// (routes/org-graph.js /trial + services/intent-draft-trial.js): the engine
// decides matched/clarify/no_match, returns topX = policy.topK candidates
// (clamped 1..10 by policyOptions) and writes reason/clarification itself
// (decide()). The consumer renders what the engine returned — it does not
// re-trim the list, invent copy, or re-run trials. The clarification loop
// mirrors the stock /trial choiceId branch: a bare-number (or exact-name)
// reply resolves against the PREVIOUS clarify candidates and is answered as
// matched.
type PluginGraphIntentDirect struct {
	inner *PluginGraphIntent
}

// NewPluginGraphIntentDirect builds the standard plugin inline (Invoke only
// registers it on the event manager; the constructed value is not provided
// back into the dig graph, so depending on *PluginGraphIntent here panics at
// startup) and wraps it for its trial logic.
func NewPluginGraphIntentDirect(
	eventManager *EventManager,
	knowledgeBaseRepo interfaces.KnowledgeBaseRepository,
) *PluginGraphIntentDirect {
	inner := NewPluginGraphIntent(eventManager, knowledgeBaseRepo)
	res := &PluginGraphIntentDirect{inner: inner}
	// The inner constructor registered ITSELF on the event manager; this
	// wrapper must register too or its OnEvent never runs (the dig Invoke
	// only calls the constructor, nothing registers the returned value).
	eventManager.Register(res)
	return res
}

// ActivationEvents returns the event this plugin responds to.
func (p *PluginGraphIntentDirect) ActivationEvents() []types.EventType {
	return []types.EventType{types.GRAPH_INTENT}
}

// graphIntentDirectTopK is the recall breadth requested from the engine —
// same default as the stock /trial consumer. The engine clamps to 1..10.
const graphIntentDirectTopK = 5

// graphIntentClarifyState keeps the previous turn's clarify candidates per
// session so a bare-number reply can be resolved (choiceId flow). A session
// runs one turn at a time; entries clear when the question is not a choice.
//
// Entries expire after clarifyTTL and the map is bounded by
// clarifyMaxSessions. Before this it grew without limit -- every session that
// ever produced a clarification left an entry forever -- and a long-lived
// process accumulated stale sessions indefinitely. The TTL matches the product
// reality: a clarification answered ten minutes later is a new question, not a
// continuation. Expiry is lazy on read plus a sweep on write; no background
// goroutine, because the map is small and writes are rare (one per clarify
// turn). State remains process-local: replicas still do not share it, which is
// acceptable only while the deployment runs a single app instance.
const (
	clarifyTTL         = 10 * time.Minute
	clarifyMaxSessions = 1000
)

type clarifyEntry struct {
	cands    []intentTrialCandidate
	storedAt time.Time
}

// The RWMutex guards the map: concurrent sessions hit it concurrently even
// though each session itself is serial.
var (
	graphIntentClarifyMu    sync.RWMutex
	graphIntentClarifyState = map[string]clarifyEntry{}
)

func clarifyCandidates(sessionID string) []intentTrialCandidate {
	graphIntentClarifyMu.RLock()
	entry, ok := graphIntentClarifyState[sessionID]
	graphIntentClarifyMu.RUnlock()
	if !ok {
		return nil
	}
	if time.Since(entry.storedAt) <= clarifyTTL {
		return entry.cands
	}
	// Expired: drop it under the write lock, re-checking first in case another
	// goroutine just replaced it with a fresh entry.
	graphIntentClarifyMu.Lock()
	if current, still := graphIntentClarifyState[sessionID]; still && time.Since(current.storedAt) > clarifyTTL {
		delete(graphIntentClarifyState, sessionID)
	}
	graphIntentClarifyMu.Unlock()
	return nil
}

func setClarifyCandidates(sessionID string, cands []intentTrialCandidate) {
	graphIntentClarifyMu.Lock()
	defer graphIntentClarifyMu.Unlock()
	now := time.Now()
	graphIntentClarifyState[sessionID] = clarifyEntry{cands: cands, storedAt: now}
	if len(graphIntentClarifyState) <= clarifyMaxSessions {
		return
	}
	// Over the bound: sweep expired entries first (usually enough), then evict
	// the oldest until back under it.
	for key, entry := range graphIntentClarifyState {
		if now.Sub(entry.storedAt) > clarifyTTL {
			delete(graphIntentClarifyState, key)
		}
	}
	for len(graphIntentClarifyState) > clarifyMaxSessions {
		var oldestKey string
		var oldestAt time.Time
		for key, entry := range graphIntentClarifyState {
			if oldestKey == "" || entry.storedAt.Before(oldestAt) {
				oldestKey, oldestAt = key, entry.storedAt
			}
		}
		delete(graphIntentClarifyState, oldestKey)
	}
}

func clearClarifyCandidates(sessionID string) {
	graphIntentClarifyMu.Lock()
	defer graphIntentClarifyMu.Unlock()
	delete(graphIntentClarifyState, sessionID)
}

// OnEvent renders the verdict when intent-direct mode is on. Every other
// turn falls through untouched.
func (p *PluginGraphIntentDirect) OnEvent(ctx context.Context,
	eventType types.EventType, chatManage *types.ChatManage, next func() *PluginError,
) *PluginError {
	if chatManage == nil || !chatManage.IntentDirectMode {
		return next()
	}

	answer, handled := p.renderVerdict(ctx, chatManage)
	if !handled {
		// Nothing in scope could be trialled by the intent engine, but there
		// are (or may be) retrieval-capable KBs in the session. Hand the turn
		// back to the ordinary pipeline instead of refusing: clear the direct
		// flag first so the fallback handlers do not skip the normal answer.
		chatManage.IntentDirectMode = false
		logger.Infof(ctx, "[GraphIntentDirect] no trialled verdict for session %s; falling back to standard retrieval",
			chatManage.SessionID)
		return next()
	}
	p.emitAnswer(ctx, chatManage, answer)
	// Short-circuit: the verdict is the answer. ErrSearchNothing routes the
	// pipeline loop into the fallback handler, which intent-direct mode
	// skips (see session_knowledge_qa.go).
	logger.Infof(ctx, "[GraphIntentDirect] verdict emitted for session %s (%d chars)",
		chatManage.SessionID, len(answer))
	return ErrSearchNothing
}

// graphIntentTrialTool is the user-facing progress tool name for the direct
// verdict pipeline. It rides the standard tool_call/tool_result stream so the
// frontend timeline renders it like any other pipeline step
// (icon/title/i18n come from the agentStream.tools entry).
const graphIntentTrialTool = "graph_intent_trial"

// beginTrialProgress emits a pending graph_intent_trial tool_call for one KB.
func (p *PluginGraphIntentDirect) beginTrialProgress(ctx context.Context,
	chatManage *types.ChatManage, kb *types.KnowledgeBase, query string,
) string {
	if chatManage.EventBus == nil {
		return ""
	}
	toolCallID := fmt.Sprintf("gi-%s", chatManage.MessageID)
	args := map[string]any{
		"knowledge_base_id": kb.ID,
		"query":             query,
	}
	_ = chatManage.EventBus.Emit(ctx, types.Event{
		ID:        fmt.Sprintf("gi-tc-%s-%s", chatManage.MessageID, kb.ID),
		Type:      types.EventType(event.EventAgentToolCall),
		SessionID: chatManage.SessionID,
		Data: event.AgentToolCallData{
			ToolCallID: toolCallID,
			ToolName:   graphIntentTrialTool,
			Arguments:  args,
		},
	})
	return toolCallID
}

// updateTrialProgress re-emits the pending tool_call with the stages finished so
// far. The frontend keys a tool card by tool_call_id and merges arguments into
// the card it already holds, so a repeated tool_call updates that card in place
// instead of adding a second one -- the same mechanism that lets a shell command
// stream its output while it runs.
//
// The whole list is resent every time rather than one new stage: the merge is a
// shallow key overwrite, so a partial update would leave the consumer stitching
// fragments together, and a reconnect or a replayed stream then shows the
// complete picture with no bookkeeping.
func (p *PluginGraphIntentDirect) updateTrialProgress(ctx context.Context,
	chatManage *types.ChatManage, toolCallID string, kb *types.KnowledgeBase,
	query string, stages []map[string]any,
) {
	if chatManage.EventBus == nil || toolCallID == "" || len(stages) == 0 {
		return
	}
	_ = chatManage.EventBus.Emit(ctx, types.Event{
		ID:        fmt.Sprintf("gi-tc-%s-%s-p%d", chatManage.MessageID, kb.ID, len(stages)),
		Type:      types.EventType(event.EventAgentToolCall),
		SessionID: chatManage.SessionID,
		Data: event.AgentToolCallData{
			ToolCallID: toolCallID,
			ToolName:   graphIntentTrialTool,
			Arguments: map[string]any{
				"knowledge_base_id": kb.ID,
				"query":             query,
				"stage_progress":    stages,
			},
		},
	})
}

// endTrialProgress emits the matching tool_result with the engine stage
// report: recall strategy, candidate count and the per-path stage flags
// (local/semantic/model) mirrored from the engine response.
func (p *PluginGraphIntentDirect) endTrialProgress(ctx context.Context,
	chatManage *types.ChatManage, toolCallID string, kb *types.KnowledgeBase,
	query string, start time.Time, res *intentTrialResult, err error,
) {
	if chatManage.EventBus == nil || toolCallID == "" {
		return
	}
	success := err == nil
	output := ""
	data := map[string]any{"knowledge_base_id": kb.ID}
	if err != nil {
		output = "意图识别失败"
		data["error"] = err.Error()
	} else if res != nil {
		if len(res.Segments) > 1 {
			output = fmt.Sprintf("识别完成：%s（%d 个问题，%d 个候选）",
				trialStatusText(res.Status), len(res.Segments), candidateCount(res))
		} else {
			output = fmt.Sprintf("识别完成：%s（%d 个候选）", trialStatusText(res.Status), candidateCount(res))
		}
		data["status"] = res.Status
		data["stages"] = res.Stages
		data["model"] = res.Model
		data["intent_count"] = res.IntentCount
		// Per-path detail for the timeline: without these the frontend can only
		// say that a path ran, not what it scored, cost, or handed on.
		data["stage_timings"] = res.StageTimings
		data["stats"] = res.Stats
		data["policy"] = res.Policy
		data["shape"] = res.Shape
		data["query"] = query
		// The per-segment verdicts. GraphIntentSteps already reads
		// data.segments (to divide local hits by segment count) and can now
		// show what each segment decided instead of assuming there was one.
		if len(res.Segments) > 0 {
			data["segments"] = res.Segments
		}
		if seg := firstUsableSegment(res); seg != nil {
			data["segment_text"] = seg.Text
			data["inferred_action"] = seg.InferredAction
			data["reason"] = seg.Reason
			data["clarification"] = seg.Clarification
			data["selected_id"] = seg.SelectedID
			data["candidates"] = seg.Candidates
			// The graph annotations the clarification was built from. The
			// clarification text already quotes them; this is the structured
			// form so the timeline can cite the source intent and rule.
			data["graph_basis"] = seg.GraphBasis
			// Raw judge output, nil when no judge ran. Without it the timeline can
			// only show the folded reason, not which candidate the model picked.
			data["judgment"] = seg.Judgment
		}
	}
	_ = chatManage.EventBus.Emit(ctx, types.Event{
		ID:        fmt.Sprintf("gi-tr-%s-%s", chatManage.MessageID, kb.ID),
		Type:      types.EventType(event.EventAgentToolResult),
		SessionID: chatManage.SessionID,
		Data: event.AgentToolResultData{
			ToolCallID: toolCallID,
			ToolName:   graphIntentTrialTool,
			Output:     output,
			Error:      errString(err),
			Success:    success,
			Duration:   time.Since(start).Milliseconds(),
			Data:       data,
		},
	})
}

func errString(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}

func candidateCount(res *intentTrialResult) int {
	n := 0
	for i := range res.Segments {
		n += len(res.Segments[i].Candidates)
	}
	return n
}

func trialStatusText(status string) string {
	switch status {
	case "matched":
		return "已匹配"
	case "clarify":
		return "意图不明确"
	case "no_match":
		return "未匹配"
	default:
		return status
	}
}

// renderVerdict handles clarification confirmation first (a bare-number or
// exact-name reply continues the previous clarify turn), then trials every
// graph KB in scope and relays the engine verdict.
func (p *PluginGraphIntentDirect) renderVerdict(ctx context.Context,
	chatManage *types.ChatManage,
) (string, bool) {
	query := strings.TrimSpace(chatManage.Query)
	if rewritten := strings.TrimSpace(chatManage.RewriteQuery); rewritten != "" {
		query = rewritten
	}
	if query == "" {
		return "未能完成意图识别：本轮没有可用的问题文本。", true
	}

	// Clarification confirmation (stock choiceId branch): the chosen
	// candidate is re-emitted as matched.
	if tail := clarifyCandidates(chatManage.SessionID); len(tail) > 0 {
		if choice, ok := matchClarifyChoice(query, tail); ok {
			clearClarifyCandidates(chatManage.SessionID)
			var b strings.Builder
			fmt.Fprintf(&b, "识别结果：**%s**（置信度 %d 分，命中）。您已确认该意图。\n判定依据：用户在澄清中确认了该意图。",
				choice.Name, choice.Score)
			return b.String(), true
		}
		// A real question clears the pending clarification.
		clearClarifyCandidates(chatManage.SessionID)
	}

	var b strings.Builder
	verdicts := 0
	skippedNonIntent := 0
	fallbackTargets := 0
	for _, target := range chatManage.SearchTargets {
		if target == nil || target.KnowledgeBaseID == "" {
			continue
		}
		kb, err := p.inner.knowledgeBaseRepo.GetKnowledgeBaseByID(ctx, target.KnowledgeBaseID)
		if err != nil || kb == nil || kb.Type != types.KnowledgeBaseTypeGraph {
			// Non-graph KBs (documents, FAQ, wiki) are answered by the normal
			// retrieval pipeline; they are a valid fallback, not an error.
			fallbackTargets++
			continue
		}
		// Family gate (same predicate the non-direct path uses): intent- and
		// entity-family graphs with the strategy not off are trialled; an
		// entity graph carries the entity graphProfile so its nodes are read
		// as records instead of intents. General-family graphs stay out. The
		// skipped counter lets the fallback message say WHY nothing was
		// trialled instead of the user guessing.
		strategy := kb.EffectiveGraphIntentStrategy()
		if strategy == types.GraphIntentStrategyOff {
			skippedNonIntent++
			fallbackTargets++
			logger.Debugf(ctx, "[GraphIntentDirect] kb=%s strategy=off, skipped", kb.ID)
			continue
		}
		family := kb.GraphTemplateFamily()
		if family != types.GraphTemplateFamilyIntent && family != types.GraphTemplateFamilyEntity {
			skippedNonIntent++
			fallbackTargets++
			logger.Debugf(ctx, "[GraphIntentDirect] kb=%s family=%s strategy=%s, skipped",
				kb.ID, family, strategy)
			continue
		}
		verdict := p.trialKB(ctx, chatManage, kb, query)
		if verdict == "" {
			continue
		}
		if verdicts > 0 {
			b.WriteString("\n\n")
		}
		fmt.Fprintf(&b, "【%s】\n%s", kb.Name, verdict)
		verdicts++
	}
	if verdicts == 0 {
		// Only refuse when every target was an eligible graph KB and the
		// engine itself produced nothing (e.g. intent engine unavailable).
		// When document/FAQ/wiki or non-intent graph KBs are in scope, let
		// the standard pipeline answer with them instead of a hard refusal.
		if fallbackTargets > 0 || len(chatManage.SearchTargets) == 0 {
			logger.Infof(ctx, "[GraphIntentDirect] 0 verdicts for session %s (skipped=%d fallbackTargets=%d); falling back to standard retrieval",
				chatManage.SessionID, skippedNonIntent, fallbackTargets)
			return "", false
		}
		return "未能完成意图识别：当前会话选中的图谱库均未能完成意图试算，或意图引擎暂不可用。", true
	}
	return b.String(), true
}

// trialKB runs one KB trial and relays the engine verdict verbatim: the
// engine wrote status/reason/clarification (decide()), the consumer only
// numbers the candidates for the clarification round.
func (p *PluginGraphIntentDirect) trialKB(ctx context.Context,
	chatManage *types.ChatManage, kb *types.KnowledgeBase, query string,
) string {
	toolCallID := p.beginTrialProgress(ctx, chatManage, kb, query)
	start := time.Now()

	// Reading an 1811-intent graph out of the store costs about as much as the
	// whole trial that follows it, so it gets its own live row: without one the
	// card sits on "calling" for the first second and the user has no evidence
	// anything is happening.
	progress := []map[string]any{{"stage": "load", "state": "running"}}
	p.updateTrialProgress(ctx, chatManage, toolCallID, kb, query, progress)

	graph, err := p.inner.loadGraph(ctx, kb.ID)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] load graph KB %s: %v", kb.ID, err)
		p.endTrialProgress(ctx, chatManage, toolCallID, kb, query, start, nil, err)
		return ""
	}
	// Intent count is not known until the graph is read, and the row is more
	// useful with it than without.
	//
	// loadGraph builds the node list as []map[string]any, not []any, so a plain
	// .([]any) assertion would silently yield 0 and the row would report an
	// empty graph that in fact carries every intent. Both shapes are accepted
	// because the value has already crossed a JSON boundary once and a future
	// caller may hand over the decoded form instead.
	var nodeCount int
	switch nodes := graph["nodes"].(type) {
	case []map[string]any:
		nodeCount = len(nodes)
	case []any:
		nodeCount = len(nodes)
	}
	progress[0] = map[string]any{
		"stage":   "load",
		"state":   "ok",
		"ms":      time.Since(start).Milliseconds(),
		"summary": map[string]any{"nodes": nodeCount},
	}
	p.updateTrialProgress(ctx, chatManage, toolCallID, kb, query, progress)

	// Per-KB thresholds ride with the strategy so a precision-tuned KB reaches
	// the engine instead of silently running on the defaults (the whole point
	// of issue ⑥: the engine always supported thresholds, Go never sent them).
	pol := graphIntentTrialPolicy{
		strategy:         kb.EffectiveGraphIntentStrategy(),
		topK:             graphIntentDirectTopK,
		matchThreshold:   kb.EffectiveGraphIntentMatchThreshold(),
		clarifyThreshold: kb.EffectiveGraphIntentClarifyThreshold(),
		graphProfile:     graphProfileForKB(kb),
	}

	// The callback runs on this goroutine inside the NDJSON read loop, so the
	// slice needs no lock. Every stage is kept and resent as a whole: the
	// frontend replaces the key rather than appending to it, and a "running"
	// entry for the stage in flight is what puts the spinner on the right row.
	//
	// sendProgress copies into a fresh slice every time, so an event already on
	// the bus never sees a later in-place replacement of a stage's state.
	var trialProgress []map[string]any
	sendProgress := func() {
		combined := make([]map[string]any, 0, len(progress)+len(trialProgress))
		combined = append(combined, progress...)
		combined = append(combined, trialProgress...)
		p.updateTrialProgress(ctx, chatManage, toolCallID, kb, query, combined)
	}
	res, err := p.inner.trialTopKStream(ctx, graph, query, pol,
		func(stage trialStageEvent) {
			if stage.Stage == "verdict" {
				// The verdict arrives with the result line; the tool_result
				// event supersedes it with the full report, so showing it as a
				// separate live row would only flash.
				return
			}
			entry := map[string]any{
				"stage": stage.Stage,
				"state": stage.State,
			}
			if stage.Ms > 0 {
				entry["ms"] = stage.Ms
			}
			if stage.Summary != nil {
				entry["summary"] = stage.Summary
			}
			// One entry per stage: a "running" line is replaced by that stage's
			// outcome rather than added under it, so the card never grows past
			// the paths the pipeline actually has.
			for i, existing := range trialProgress {
				if existing["stage"] == stage.Stage {
					trialProgress[i] = entry
					sendProgress()
					return
				}
			}
			trialProgress = append(trialProgress, entry)
			sendProgress()
		})
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] trial KB %s (strategy %s): %v", kb.ID, pol.strategy, err)
		p.endTrialProgress(ctx, chatManage, toolCallID, kb, query, start, nil, err)
		return ""
	}
	p.endTrialProgress(ctx, chatManage, toolCallID, kb, query, start, res, nil)

	// Every usable segment is rendered, not just the first: the engine already
	// split the query, judged each segment (paying an LLM call per segment) and
	// decided a status per segment. Dropping segments past the first meant
	// "查余额然后转账给张三100" answered only the balance half while the
	// transfer verdict -- computed and billed -- was silently discarded.
	var usable []*intentTrialSegment
	for i := range res.Segments {
		if len(res.Segments[i].Candidates) > 0 {
			usable = append(usable, &res.Segments[i])
		}
	}
	if len(usable) == 0 {
		return "识别结果：未识别到匹配意图。\n当前图谱没有可判定的意图节点，请确认意图是否已录入图谱。"
	}

	var b strings.Builder
	// Clarify candidates across ALL segments are stored as one flat list, so a
	// bare-number reply resolves against the numbering the user actually sees.
	var pendingClarify []intentTrialCandidate
	for si, seg := range usable {
		if len(usable) > 1 {
			if si > 0 {
				b.WriteString("\n\n")
			}
			fmt.Fprintf(&b, "问题%d「%s」\n", si+1, seg.Text)
		}
		b.WriteString(renderSegmentVerdict(seg, &pendingClarify))
	}
	// Only write when this KB produced a clarification. The pending state was
	// already cleared at the top of renderVerdict for any non-choice question;
	// clearing again here would let a second KB's matched verdict wipe a first
	// KB's clarify candidates in a multi-KB turn.
	if len(pendingClarify) > 0 {
		setClarifyCandidates(chatManage.SessionID, pendingClarify)
	}
	return strings.TrimRight(b.String(), "\n")
}

// renderSegmentVerdict renders one segment's verdict exactly the way the
// single-segment path always did, appending clarify candidates (with their
// display numbering already applied by the caller's flat list) to pending.
func renderSegmentVerdict(seg *intentTrialSegment, pending *[]intentTrialCandidate) string {
	var b strings.Builder
	// clarify: engine's clarification text first, then numbered candidates.
	if seg.Status == "clarify" && len(seg.Candidates) > 0 {
		fmt.Fprintf(&b, "识别结果：意图不明确。\n%s\n候选意图（回复序号确认）：\n", seg.Clarification)
		for _, c := range seg.Candidates {
			*pending = append(*pending, c)
			fmt.Fprintf(&b, "%d. %s（%s，%d分）\n", len(*pending), c.Name, intentTypeOf(c), c.Score)
		}
		b.WriteString("\n回复序号（如\"1\"）确认对应意图；都不是请换个说法描述需求。")
		return strings.TrimRight(b.String(), "\n")
	}

	// matched / no_match: headline + engine reason + topX list.
	switch seg.Status {
	case "matched":
		fmt.Fprintf(&b, "识别结果：已匹配意图。")
	case "no_match":
		fmt.Fprintf(&b, "识别结果：未识别到匹配意图。")
	default:
		fmt.Fprintf(&b, "识别结果：意图状态 %s。", seg.Status)
	}
	if seg.Reason != "" {
		fmt.Fprintf(&b, "\n判定依据：%s", seg.Reason)
	}
	if len(seg.Candidates) > 0 {
		fmt.Fprintf(&b, "\nTop%d 候选：\n", len(seg.Candidates))
		for i, c := range seg.Candidates {
			mark := ""
			if seg.Status == "matched" && i == 0 {
				mark = " ←命中"
			}
			fmt.Fprintf(&b, "%d. %s（%s，%d分）%s\n", i+1, c.Name, intentTypeOf(c), c.Score, mark)
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

// intentTypeOf prefers the engine's intentType field, falling back to type.
func intentTypeOf(c intentTrialCandidate) string {
	if c.IntentType != "" {
		return c.IntentType
	}
	return c.Type
}

// matchClarifyChoice resolves a bare-number reply ("1", "2") or an exact
// candidate-name reply against the previous clarify candidates.
func matchClarifyChoice(query string, cands []intentTrialCandidate) (intentTrialCandidate, bool) {
	q := strings.TrimSpace(query)
	if q == "" || len(cands) == 0 {
		return intentTrialCandidate{}, false
	}
	if n, err := strconv.Atoi(q); err == nil {
		if n >= 1 && n <= len(cands) {
			return cands[n-1], true
		}
		return intentTrialCandidate{}, false
	}
	for _, c := range cands {
		if c.Name == q {
			return c, true
		}
	}
	return intentTrialCandidate{}, false
}

// emitAnswer streams the verdict as a final answer. IsFallback=true keeps
// citation machinery out of a verdict that has no knowledge references.
func (p *PluginGraphIntentDirect) emitAnswer(ctx context.Context,
	chatManage *types.ChatManage, content string,
) {
	chatManage.ChatResponse = &types.ChatResponse{Content: content}
	if chatManage.EventBus == nil {
		return
	}
	_ = chatManage.EventBus.Emit(ctx, types.Event{
		ID:        fmt.Sprintf("gi-direct-%s", chatManage.MessageID),
		Type:      types.EventType(event.EventAgentFinalAnswer),
		SessionID: chatManage.SessionID,
		Data: event.AgentFinalAnswerData{
			Content:    content,
			Done:       true,
			IsFallback: true,
		},
	})
}
