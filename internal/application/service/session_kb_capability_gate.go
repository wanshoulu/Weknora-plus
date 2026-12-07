package service

import (
	"context"
	"fmt"
	"slices"
	"strings"

	"github.com/Tencent/WeKnora/internal/agent/tools"
	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
)

// This file is the runtime half of the tool-capability model in
// internal/agent/tools/capabilities.go, applied to the quick-answer (RAG)
// pipeline.
//
// Why it exists (issue #127). capabilities.go promises an authoritative
// filter for the runtime path because "we don't trust the client here", but
// the only place that ran it was KBSelectionMode=all. An explicitly
// @mentioned knowledge base skipped it entirely, so a wiki-only base handed
// to a quick-answer agent stayed in scope, retrieved nothing (no vector or
// keyword index to search), and the turn ended in ErrSearchNothing. With
// fallback_strategy=model — the builtin default — handleModelFallback then
// rendered buildKBDocumentListing into the prompt: a list of file names with
// no retrievable content behind them. The model answered from the names and
// produced a confident fabrication.
//
// Filtering alone does not fix that. An emptied scope still reaches
// ErrSearchNothing and the same fallback prompt, so the gate has to do two
// things: drop what the agent cannot read, and refuse with an actionable
// message when nothing is left. The refusal follows the precedent set by the
// graph-intent family gate (chat_pipeline/graph_intent_direct.go), which
// likewise distinguishes "nothing eligible was selected" — a configuration
// problem the user can fix — from an outage.
//
// Scope: the quick-answer path only. AgentQA is deliberately left alone. A
// ReAct agent picks its own tool per turn, so a base that no primary tool
// requires may still be useful through an auxiliary one (read_document opens
// a wiki-only base's sources), and its tools report an empty result to the
// model instead of feeding a fallback prompt. Filtering explicit mentions
// there would take working configurations away.

// kbCapabilityDrop records one knowledge base the gate removed from a turn's
// retrieval scope, with the capabilities that made it unusable so the
// user-facing refusal can say why instead of leaving the user to guess.
type kbCapabilityDrop struct {
	KBID   string
	KBName string
	Caps   types.KBCapabilities
}

// kbCapabilityGate is the outcome of applyKBCapabilityGate: the retrieval
// scope that survived, and what was removed from it.
type kbCapabilityGate struct {
	KBIDs        []string
	KnowledgeIDs []string
	TagScopes    []types.TagScope
	// Filter is the capability requirement the scope was judged against,
	// kept so the refusal can name it.
	Filter tools.KBFilter
	// Dropped lists the removed bases in a stable order.
	Dropped []kbCapabilityDrop
	// Evaluated counts the bases whose capabilities were actually read.
	// Bases that could not be looked up are not counted: the gate fails open
	// on them, so they stay in scope and cannot empty it.
	Evaluated int
}

// Emptied reports that the turn asked for knowledge bases and the gate
// removed every one it could evaluate. Continuing from here would search
// nothing and hand the model-fallback prompt a document listing with no
// retrievable content behind it — the fabrication described above.
func (g kbCapabilityGate) Emptied() bool {
	if g.Evaluated == 0 || len(g.Dropped) == 0 {
		return false
	}
	return len(g.KBIDs) == 0 && len(g.KnowledgeIDs) == 0 && len(g.TagScopes) == 0
}

// applyKBCapabilityGate removes the knowledge bases this agent cannot
// retrieve from, covering all three ways a turn names one: whole bases,
// @mentioned files, and tag scopes. Files and tags resolve to the base that
// owns them, because a document inside a wiki-only base is exactly as
// unretrievable as the base itself.
//
// retrievalTenantID is the scope buildSearchTargets will use, so a shared
// base resolves here the same way it resolves there.
func (s *sessionService) applyKBCapabilityGate(
	ctx context.Context,
	req *types.QARequest,
	retrievalTenantID uint64,
	kbIDs []string,
	knowledgeIDs []string,
) kbCapabilityGate {
	gate := kbCapabilityGate{KBIDs: kbIDs, KnowledgeIDs: knowledgeIDs, TagScopes: req.TagScopes}
	agent := req.CustomAgent
	if agent == nil || s.knowledgeBaseService == nil {
		return gate
	}

	// EffectiveAllowedTools rather than the raw column: an agent saved before
	// allowed_tools existed reads back null, and the runtime registers the
	// defaults for it. Deriving the filter from the raw value would treat
	// such an agent as tool-less, and quick-answer's implicit requirement
	// would be the only thing left filtering anything.
	allowedTools := tools.EffectiveAllowedTools(agent.Config.AllowedTools)
	filter := tools.DeriveKBFilterForAgent(agent.Config.AgentMode, allowedTools)
	if filter.IsEmpty() {
		return gate
	}
	gate.Filter = filter

	// Map @mentioned files to their owning base.
	kbByKnowledge := make(map[string]string, len(knowledgeIDs))
	if len(knowledgeIDs) > 0 && s.knowledgeService != nil {
		list, err := s.knowledgeService.GetKnowledgeBatchWithSharedAccess(ctx, retrievalTenantID, knowledgeIDs)
		if err != nil {
			logger.Warnf(ctx, "KB capability gate: cannot resolve @mentioned files (%v); leaving the scope untouched", err)
			return gate
		}
		for _, k := range list {
			if k != nil && k.KnowledgeBaseID != "" {
				kbByKnowledge[k.ID] = k.KnowledgeBaseID
			}
		}
	}

	lookupIDs := make([]string, 0, len(kbIDs)+len(req.TagScopes)+len(kbByKnowledge))
	lookupIDs = append(lookupIDs, kbIDs...)
	for _, scope := range req.TagScopes {
		lookupIDs = append(lookupIDs, scope.KnowledgeBaseID)
	}
	for _, kbID := range kbByKnowledge {
		lookupIDs = append(lookupIDs, kbID)
	}
	lookupIDs = uniqueNonEmptyStrings(lookupIDs)
	if len(lookupIDs) == 0 {
		return gate
	}

	kbs, err := s.knowledgeBaseService.GetKnowledgeBasesByIDsOnly(ctx, lookupIDs)
	if err != nil {
		// Fail open. A retrieval outage must not turn into "your knowledge
		// base is the wrong kind", which would send the user to reconfigure
		// something that was never misconfigured.
		logger.Warnf(ctx, "KB capability gate: KB lookup failed (%v); leaving the scope untouched", err)
		return gate
	}
	kbByID := make(map[string]*types.KnowledgeBase, len(kbs))
	for _, kb := range kbs {
		if kb != nil {
			kbByID[kb.ID] = kb
		}
	}

	blocked := make(map[string]kbCapabilityDrop)
	for _, id := range lookupIDs {
		kb := kbByID[id]
		if kb == nil {
			// Not found here means deleted or out of reach, and the access
			// checks own that verdict. Dropping on a missing row would let a
			// stale lookup empty a scope the caller already authorised.
			logger.Debugf(ctx, "KB capability gate: KB %s not resolvable, left in scope", id)
			continue
		}
		gate.Evaluated++
		caps := kb.Capabilities()
		if tools.KBSatisfiesAgentRequirements(caps, agent.Config.AgentMode, allowedTools) {
			continue
		}
		blocked[id] = kbCapabilityDrop{KBID: id, KBName: kb.Name, Caps: caps}
		logger.Warnf(ctx,
			"KB capability gate: dropping KB %s (%s) for agent %s (mode=%s): capabilities %+v do not satisfy required %v",
			id, kb.Name, agent.ID, agent.Config.AgentMode, caps, filter.AnyOf)
	}
	if len(blocked) == 0 {
		return gate
	}

	keptKBIDs := make([]string, 0, len(kbIDs))
	for _, id := range kbIDs {
		if _, bad := blocked[id]; !bad {
			keptKBIDs = append(keptKBIDs, id)
		}
	}
	keptKnowledgeIDs := make([]string, 0, len(knowledgeIDs))
	for _, id := range knowledgeIDs {
		if kbID, ok := kbByKnowledge[id]; ok {
			if _, bad := blocked[kbID]; bad {
				continue
			}
		}
		keptKnowledgeIDs = append(keptKnowledgeIDs, id)
	}
	keptTagScopes := make([]types.TagScope, 0, len(req.TagScopes))
	for _, scope := range req.TagScopes {
		if _, bad := blocked[scope.KnowledgeBaseID]; bad {
			continue
		}
		keptTagScopes = append(keptTagScopes, scope)
	}

	gate.KBIDs = keptKBIDs
	gate.KnowledgeIDs = keptKnowledgeIDs
	gate.TagScopes = keptTagScopes
	// lookupIDs order, so the refusal lists bases in the order the turn named
	// them rather than in map order.
	for _, id := range lookupIDs {
		if drop, ok := blocked[id]; ok {
			gate.Dropped = append(gate.Dropped, drop)
		}
	}
	return gate
}

// kbCapabilityOrder gives the requirement list a stable, readable order; the
// filter itself is built from a map and would otherwise render differently
// between two turns with identical configuration.
var kbCapabilityOrder = []tools.KBCapability{
	tools.CapVector,
	tools.CapKeyword,
	tools.CapWiki,
	tools.CapGraph,
	tools.CapGraphIntent,
	tools.CapFAQ,
}

func kbCapabilityLabel(c tools.KBCapability) string {
	switch c {
	case tools.CapVector:
		return "向量"
	case tools.CapKeyword:
		return "关键词"
	case tools.CapWiki:
		return "Wiki"
	case tools.CapGraph:
		return "图谱"
	case tools.CapGraphIntent:
		return "意图图谱"
	case tools.CapFAQ:
		return "问答对（FAQ）"
	}
	return string(c)
}

// kbCapabilityRequirementText names what the agent can read, e.g. "向量或关键词".
func kbCapabilityRequirementText(filter tools.KBFilter) string {
	if filter.IsEmpty() {
		return ""
	}
	names := make([]string, 0, len(filter.AnyOf))
	for _, c := range kbCapabilityOrder {
		if slices.Contains(filter.AnyOf, c) {
			names = append(names, kbCapabilityLabel(c))
		}
	}
	// An unrecognised capability still has to reach the user: a name they can
	// look up beats a silently shorter list.
	for _, c := range filter.AnyOf {
		if !slices.Contains(kbCapabilityOrder, c) {
			names = append(names, string(c))
		}
	}
	return strings.Join(names, "或")
}

// kbCapabilityGapText says what the dropped base does have, which is the part
// the user can act on. "Not compatible" alone sends them hunting through
// settings; "only Wiki indexing is on" tells them which switch to flip.
func kbCapabilityGapText(caps types.KBCapabilities) string {
	switch {
	case caps.Vector || caps.Keyword:
		// Reachable when a tool-derived filter asks for something else (a
		// Wiki agent handed a base with chunk indexes but no Wiki).
		return "缺少当前智能体所需的索引能力"
	case caps.Wiki:
		return "仅启用了 Wiki 索引，没有向量或关键词索引"
	case caps.Graph:
		return "仅启用了图谱索引，没有向量或关键词索引"
	case caps.FAQ:
		return "是问答库，但未启用向量或关键词索引"
	default:
		return "没有启用任何检索索引"
	}
}

// kbCapabilityAgentHint points at the agent that can read these bases when
// one obviously exists. Only Wiki-only bases get a named suggestion: that is
// the one mismatch with a shipped builtin able to serve it, and guessing at
// the others would send the user to the wrong agent. The name is the one the
// agent list shows (builtin_agents.yaml zh-CN), so the user can find it.
func kbCapabilityAgentHint(dropped []kbCapabilityDrop) string {
	if len(dropped) == 0 {
		return ""
	}
	for _, d := range dropped {
		if !d.Caps.Wiki || d.Caps.Vector || d.Caps.Keyword {
			return ""
		}
	}
	return "（例如内置的「维基问答」智能体）"
}

// renderKBCapabilityRefusal writes the answer for a turn whose whole
// retrieval scope was incompatible. It states that nothing was retrieved, so
// the text can never be mistaken for an answer drawn from the bases.
func renderKBCapabilityRefusal(gate kbCapabilityGate) string {
	var b strings.Builder
	fmt.Fprintf(&b, "未能检索知识库：本次选中的 %d 个知识库都无法被当前智能体检索，因此没有可用内容作答。\n",
		len(gate.Dropped))
	for _, d := range gate.Dropped {
		name := strings.TrimSpace(d.KBName)
		if name == "" {
			name = d.KBID
		}
		fmt.Fprintf(&b, "- 「%s」：%s。\n", name, kbCapabilityGapText(d.Caps))
	}
	if required := kbCapabilityRequirementText(gate.Filter); required != "" {
		fmt.Fprintf(&b, "当前智能体只能检索具备%s索引的知识库。", required)
	}
	fmt.Fprintf(&b, "请改选匹配的知识库，或切换到能读取上述知识库的智能体%s。",
		kbCapabilityAgentHint(gate.Dropped))
	return b.String()
}

// emitKBCapabilityRefusal streams the refusal as this turn's final answer.
// IsFallback keeps citation machinery off a message with no knowledge
// references and suppresses follow-up suggestions, matching the other
// nothing-was-retrieved answers.
func emitKBCapabilityRefusal(
	ctx context.Context,
	bus types.EventBusInterface,
	sessionID string,
	content string,
) {
	if bus == nil {
		logger.Warnf(ctx, "KB capability gate: no event bus, refusal not delivered: %s", content)
		return
	}
	if err := bus.Emit(ctx, types.Event{
		ID:        generateEventID("kb-capability"),
		Type:      types.EventType(event.EventAgentFinalAnswer),
		SessionID: sessionID,
		Data: event.AgentFinalAnswerData{
			Content:    content,
			Done:       true,
			IsFallback: true,
		},
	}); err != nil {
		logger.Errorf(ctx, "KB capability gate: failed to emit refusal: %v", err)
		return
	}
	logger.Infof(ctx, "KB capability gate: refusal emitted for session %s", sessionID)
}
