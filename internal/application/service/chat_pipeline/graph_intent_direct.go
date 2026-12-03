package chatpipeline

import (
	"context"
	"fmt"
	"strconv"
	"strings"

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
var graphIntentClarifyState = map[string][]intentTrialCandidate{}

// OnEvent renders the verdict when intent-direct mode is on. Every other
// turn falls through untouched.
func (p *PluginGraphIntentDirect) OnEvent(ctx context.Context,
	eventType types.EventType, chatManage *types.ChatManage, next func() *PluginError,
) *PluginError {
	if chatManage == nil || !chatManage.IntentDirectMode {
		return next()
	}

	answer := p.renderVerdict(ctx, chatManage)
	p.emitAnswer(ctx, chatManage, answer)
	// Short-circuit: the verdict is the answer. ErrSearchNothing routes the
	// pipeline loop into the fallback handler, which intent-direct mode
	// skips (see session_knowledge_qa.go).
	logger.Infof(ctx, "[GraphIntentDirect] verdict emitted for session %s (%d chars)",
		chatManage.SessionID, len(answer))
	return ErrSearchNothing
}

// renderVerdict handles clarification confirmation first (a bare-number or
// exact-name reply continues the previous clarify turn), then trials every
// graph KB in scope and relays the engine verdict.
func (p *PluginGraphIntentDirect) renderVerdict(ctx context.Context,
	chatManage *types.ChatManage,
) string {
	query := strings.TrimSpace(chatManage.Query)
	if rewritten := strings.TrimSpace(chatManage.RewriteQuery); rewritten != "" {
		query = rewritten
	}
	if query == "" {
		return "未能完成意图识别：本轮没有可用的问题文本。"
	}

	// Clarification confirmation (stock choiceId branch): the chosen
	// candidate is re-emitted as matched.
	if tail := graphIntentClarifyState[chatManage.SessionID]; len(tail) > 0 {
		if choice, ok := matchClarifyChoice(query, tail); ok {
			delete(graphIntentClarifyState, chatManage.SessionID)
			var b strings.Builder
			fmt.Fprintf(&b, "识别结果：**%s**（置信度 %d 分，命中）。您已确认该意图。\n判定依据：用户在澄清中确认了该意图。",
				choice.Name, choice.Score)
			return b.String()
		}
		// A real question clears the pending clarification.
		delete(graphIntentClarifyState, chatManage.SessionID)
	}

	var b strings.Builder
	verdicts := 0
	for _, target := range chatManage.SearchTargets {
		if target == nil || target.KnowledgeBaseID == "" {
			continue
		}
		kb, err := p.inner.knowledgeBaseRepo.GetKnowledgeBaseByID(ctx, target.KnowledgeBaseID)
		if err != nil || kb == nil || kb.Type != types.KnowledgeBaseTypeGraph {
			continue
		}
		if kb.GraphBuildMode != types.GraphBuildModeSchema ||
			kb.GraphIntentStrategy == types.GraphIntentStrategyOff {
			continue
		}
		verdict := p.trialKB(ctx, chatManage.SessionID, kb, query)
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
		return "未能完成意图识别：当前会话没有可用的意图图谱知识库（需要 schema 模式的图谱库且意图策略未关闭），或意图引擎暂不可用。"
	}
	return b.String()
}

// trialKB runs one KB trial and relays the engine verdict verbatim: the
// engine wrote status/reason/clarification (decide()), the consumer only
// numbers the candidates for the clarification round.
func (p *PluginGraphIntentDirect) trialKB(ctx context.Context,
	sessionID string, kb *types.KnowledgeBase, query string,
) string {
	graph, err := p.inner.loadGraph(ctx, kb.ID)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] load graph KB %s: %v", kb.ID, err)
		return ""
	}
	strategy := kb.EffectiveGraphIntentStrategy()
	res, err := p.inner.trialTopK(ctx, graph, query, strategy, graphIntentDirectTopK)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] trial KB %s (strategy %s): %v", kb.ID, strategy, err)
		return ""
	}
	seg := firstUsableSegment(res)
	if seg == nil {
		return "识别结果：未识别到匹配意图。\n当前图谱没有可判定的意图节点，请确认意图是否已录入图谱。"
	}

	var b strings.Builder
	// clarify: engine's clarification text first, then numbered candidates.
	if seg.Status == "clarify" && len(seg.Candidates) > 0 {
		fmt.Fprintf(&b, "识别结果：意图不明确。\n%s\n候选意图（回复序号确认）：\n", seg.Clarification)
		for i, c := range seg.Candidates {
			fmt.Fprintf(&b, "%d. %s（%s，%d分）\n", i+1, c.Name, intentTypeOf(c), c.Score)
		}
		b.WriteString("\n回复序号（如\"1\"）确认对应意图；都不是请换个说法描述需求。")
		graphIntentClarifyState[sessionID] = seg.Candidates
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
