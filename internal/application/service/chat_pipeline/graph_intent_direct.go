package chatpipeline

import (
	"context"
	"fmt"
	"strings"

	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
)

// PluginGraphIntentDirect serves the builtin graph-intent QA agent. For this
// agent the pipeline output IS the intent-engine verdict — no retrieval, no
// LLM. It runs after PluginGraphIntent on the same GRAPH_INTENT event: when
// IntentDirectMode is set it trials the graph KBs itself, renders a
// three-state verdict (matched / clarify / no_match), emits the answer as a
// final_answer event with Done=true (the QA handler persists it like any
// streamed answer), and returns ErrSearchNothing so the rest of the RAG
// pipeline (search, rerank, merge, completion) never runs.
//
// clarify renders the top candidates so the user can pick one; no_match
// says so honestly instead of guessing. The KB-level graph_intent_strategy
// (off/rules/semantic/hybrid) is honored via the same trial path as the
// prompt-injection plugin.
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

// graphIntentDirectClarifyLimit is how many candidates a clarify verdict
// shows the user ("pick one of these three").
const graphIntentDirectClarifyLimit = 3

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

// renderVerdict trials every graph KB in scope and formats the outcome.
func (p *PluginGraphIntentDirect) renderVerdict(ctx context.Context,
	chatManage *types.ChatManage,
) string {
	query := chatManage.Query
	if rewritten := strings.TrimSpace(chatManage.RewriteQuery); rewritten != "" {
		query = rewritten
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
		verdict := p.trialKB(ctx, kb, query)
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

// trialKB runs one KB trial and renders the three-state verdict.
func (p *PluginGraphIntentDirect) trialKB(ctx context.Context,
	kb *types.KnowledgeBase, query string,
) string {
	graph, err := p.inner.loadGraph(ctx, kb.ID)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] load graph KB %s: %v", kb.ID, err)
		return ""
	}
	strategy := kb.EffectiveGraphIntentStrategy()
	res, err := p.inner.trial(ctx, graph, query, strategy)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntentDirect] trial KB %s (strategy %s): %v", kb.ID, strategy, err)
		return ""
	}
	seg := firstUsableSegment(res)
	if seg == nil || len(seg.Candidates) == 0 {
		return "识别结果：未识别到匹配意图。\n该问法在当前意图图谱中没有命中任何意图节点，建议换一种说法，或确认该意图是否已录入图谱。"
	}

	top := seg.Candidates[0]
	switch seg.Status {
	case "matched":
		var b strings.Builder
		fmt.Fprintf(&b, "识别结果：**%s**（置信度 %d 分，命中）", top.Name, top.Score)
		if len(seg.Candidates) > 1 {
			alts := make([]string, 0, len(seg.Candidates)-1)
			for _, c := range seg.Candidates[1:] {
				alts = append(alts, fmt.Sprintf("%s（%d分）", c.Name, c.Score))
			}
			fmt.Fprintf(&b, "\n同图谱中的近似意图：%s。", strings.Join(alts, "、"))
		}
		return b.String()
	case "clarify":
		limit := graphIntentDirectClarifyLimit
		if len(seg.Candidates) < limit {
			limit = len(seg.Candidates)
		}
		var b strings.Builder
		fmt.Fprintf(&b, "识别结果：意图不明确，请确认你想执行的是哪一个（置信度 %d 分，接近阈值）：\n", top.Score)
		for i := 0; i < limit; i++ {
			c := seg.Candidates[i]
			fmt.Fprintf(&b, "%d. %s（%d分）\n", i+1, c.Name, c.Score)
		}
		b.WriteString("\n回复序号（如\"1\"）即可确认对应意图；都不是的话请换一种问法描述你的需求。")
		return b.String()
	default:
		return fmt.Sprintf("识别结果：未识别到匹配意图（引擎状态 %s）。\n该问法在当前意图图谱中没有稳定命中，建议换一种说法，或确认该意图是否已录入图谱。", seg.Status)
	}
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
