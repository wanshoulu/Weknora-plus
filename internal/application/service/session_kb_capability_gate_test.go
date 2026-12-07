package service

import (
	"context"
	"testing"

	"github.com/Tencent/WeKnora/internal/agent/tools"
	"github.com/Tencent/WeKnora/internal/config"
	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// kbGateKBService serves the knowledge bases the gate looks up. It embeds the
// interface like the other doubles in this package so the unimplemented
// methods stay compile errors rather than panics if the gate ever grows a call.
type kbGateKBService struct {
	interfaces.KnowledgeBaseService
	kbs map[string]*types.KnowledgeBase
}

func (s *kbGateKBService) GetKnowledgeBasesByIDsOnly(_ context.Context, ids []string) ([]*types.KnowledgeBase, error) {
	out := make([]*types.KnowledgeBase, 0, len(ids))
	for _, id := range ids {
		if kb := s.kbs[id]; kb != nil {
			out = append(out, kb)
		}
	}
	return out, nil
}

// kbGateKnowledgeService resolves @mentioned files to their owning base.
type kbGateKnowledgeService struct {
	interfaces.KnowledgeService
	knowledges []*types.Knowledge
}

func (s *kbGateKnowledgeService) GetKnowledgeBatchWithSharedAccess(_ context.Context, _ uint64, ids []string) ([]*types.Knowledge, error) {
	want := make(map[string]bool, len(ids))
	for _, id := range ids {
		want[id] = true
	}
	out := make([]*types.Knowledge, 0)
	for _, k := range s.knowledges {
		if want[k.ID] {
			out = append(out, k)
		}
	}
	return out, nil
}

// The three KB shapes the gate has to tell apart, mirroring the deployment's
// capability matrix: a normal document base (vector+keyword), a wiki-only base
// (wiki, no chunk index), and a graph base that also carries chunk indexes.
func kbGateFixture() map[string]*types.KnowledgeBase {
	return map[string]*types.KnowledgeBase{
		"kb-doc": {ID: "kb-doc", Name: "文档库", Type: types.KnowledgeBaseTypeDocument,
			IndexingStrategy: types.IndexingStrategy{VectorEnabled: true, KeywordEnabled: true}},
		"kb-wiki": {ID: "kb-wiki", Name: "Wiki库", Type: types.KnowledgeBaseTypeDocument,
			IndexingStrategy: types.IndexingStrategy{WikiEnabled: true}},
		"kb-graph": {ID: "kb-graph", Name: "图谱库", Type: types.KnowledgeBaseTypeGraph,
			IndexingStrategy: types.IndexingStrategy{VectorEnabled: true, KeywordEnabled: true, GraphEnabled: true},
			ExtractConfig:    &types.ExtractConfig{Enabled: true},
			GraphTemplateKey: "template.intent.v4"},
	}
}

func newKBGateService() *sessionService {
	return &sessionService{
		cfg:                  &config.Config{},
		knowledgeBaseService: &kbGateKBService{kbs: kbGateFixture()},
		knowledgeService: &kbGateKnowledgeService{knowledges: []*types.Knowledge{
			{ID: "doc-wiki", KnowledgeBaseID: "kb-wiki", Title: "Wiki Source"},
			{ID: "doc-normal", KnowledgeBaseID: "kb-doc", Title: "Normal Doc"},
		}},
	}
}

// quickAnswerAgent is the builtin-quick-answer shape: allowed_tools is null in
// the DB, so Config.AllowedTools is nil and the mode supplies the {vector,
// keyword} requirement on its own.
func quickAnswerAgent() *types.CustomAgent {
	return &types.CustomAgent{
		ID:       types.BuiltinQuickAnswerID,
		TenantID: 10000,
		Config: types.CustomAgentConfig{
			AgentMode:       types.AgentModeQuickAnswer,
			KBSelectionMode: "all",
			AllowedTools:    nil,
		},
	}
}

func gateRequest(agent *types.CustomAgent, kbIDs, knowledgeIDs []string, tags []types.TagScope) *types.QARequest {
	return &types.QARequest{
		Session:          &types.Session{ID: "s1", TenantID: 10000},
		CustomAgent:      agent,
		KnowledgeBaseIDs: kbIDs,
		KnowledgeIDs:     knowledgeIDs,
		TagScopes:        tags,
	}
}

// The core regression (issue #127): a wiki-only base explicitly handed to a
// quick-answer agent used to stay in scope, retrieve nothing, and fall through
// to the model-fallback prompt. The gate must drop it and report the scope as
// emptied so the caller refuses instead of hallucinating.
func TestKBCapabilityGate_DropsWikiOnlyAndEmpties(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-wiki"}, nil, nil), 10000, []string{"kb-wiki"}, nil)

	assert.Empty(t, gate.KBIDs, "wiki-only base must be dropped for a quick-answer agent")
	assert.Len(t, gate.Dropped, 1)
	assert.Equal(t, "kb-wiki", gate.Dropped[0].KBID)
	assert.Equal(t, 1, gate.Evaluated)
	assert.True(t, gate.Emptied(), "a scope reduced to nothing must be reported as emptied")
	assert.Contains(t, gate.Filter.AnyOf, tools.CapVector)
}

// A document base satisfies quick-answer and must be left untouched; the gate
// must not report it as emptied (that would refuse a working turn).
func TestKBCapabilityGate_KeepsCompatibleBase(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-doc"}, nil, nil), 10000, []string{"kb-doc"}, nil)

	assert.Equal(t, []string{"kb-doc"}, gate.KBIDs)
	assert.Empty(t, gate.Dropped)
	assert.False(t, gate.Emptied())
}

// Mixed scope: the compatible base survives, the incompatible one is dropped,
// and the turn is NOT refused (something remains to search).
func TestKBCapabilityGate_MixedScopeFiltersOnlyIncompatible(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-doc", "kb-wiki"}, nil, nil), 10000,
		[]string{"kb-doc", "kb-wiki"}, nil)

	assert.Equal(t, []string{"kb-doc"}, gate.KBIDs)
	assert.Len(t, gate.Dropped, 1)
	assert.Equal(t, "kb-wiki", gate.Dropped[0].KBID)
	assert.False(t, gate.Emptied(), "a surviving base means the turn proceeds normally")
}

// An @mentioned file inside a wiki-only base is just as unretrievable as the
// base itself, so it must be dropped and can empty the scope on its own.
func TestKBCapabilityGate_DropsFileInWikiOnlyBase(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), nil, []string{"doc-wiki"}, nil), 10000, nil, []string{"doc-wiki"})

	assert.Empty(t, gate.KnowledgeIDs)
	assert.Len(t, gate.Dropped, 1)
	assert.Equal(t, "kb-wiki", gate.Dropped[0].KBID)
	assert.True(t, gate.Emptied())
}

// A file in a normal base is kept; the file mapping must not over-drop.
func TestKBCapabilityGate_KeepsFileInCompatibleBase(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), nil, []string{"doc-normal"}, nil), 10000, nil, []string{"doc-normal"})

	assert.Equal(t, []string{"doc-normal"}, gate.KnowledgeIDs)
	assert.Empty(t, gate.Dropped)
	assert.False(t, gate.Emptied())
}

// A tag scope on a wiki-only base must be dropped too, so the tag filter
// cannot reintroduce a base the gate removed.
func TestKBCapabilityGate_DropsTagScopeOnWikiOnlyBase(t *testing.T) {
	svc := newKBGateService()
	tags := []types.TagScope{{KnowledgeBaseID: "kb-wiki", TagIDs: []string{"t1"}}}
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), nil, nil, tags), 10000, nil, nil)

	assert.Empty(t, gate.TagScopes)
	assert.Len(t, gate.Dropped, 1)
	assert.True(t, gate.Emptied())
}

// A graph base that carries chunk indexes satisfies quick-answer (vector/
// keyword), so entity/graph retrieval over it must keep working. This guards
// against the gate over-reaching into graph KBs that are actually retrievable.
func TestKBCapabilityGate_KeepsGraphBaseWithChunkIndex(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-graph"}, nil, nil), 10000, []string{"kb-graph"}, nil)

	assert.Equal(t, []string{"kb-graph"}, gate.KBIDs)
	assert.Empty(t, gate.Dropped)
	assert.False(t, gate.Emptied())
}

// No agent (plain /knowledge-chat without a custom agent) imposes no
// capability requirement, so the gate is a pass-through and never empties.
func TestKBCapabilityGate_NoAgentIsPassThrough(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(nil, []string{"kb-wiki"}, nil, nil), 10000, []string{"kb-wiki"}, nil)

	assert.Equal(t, []string{"kb-wiki"}, gate.KBIDs)
	assert.Empty(t, gate.Dropped)
	assert.False(t, gate.Emptied())
}

// A base the lookup cannot resolve (deleted or out of reach) fails open: it
// stays in scope and does not count toward emptying, so a stale lookup cannot
// fabricate a "wrong kind of base" refusal.
func TestKBCapabilityGate_UnresolvableBaseFailsOpen(t *testing.T) {
	svc := newKBGateService()
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-missing"}, nil, nil), 10000, []string{"kb-missing"}, nil)

	assert.Equal(t, []string{"kb-missing"}, gate.KBIDs)
	assert.Empty(t, gate.Dropped)
	assert.Equal(t, 0, gate.Evaluated)
	assert.False(t, gate.Emptied(), "an unresolvable base must not empty the scope")
}

// The refusal text has to be actionable: name the base, say it is wiki-only,
// and point at an agent that can read it. A bare "incompatible" would send the
// user hunting through settings.
func TestRenderKBCapabilityRefusal_IsActionable(t *testing.T) {
	gate := kbCapabilityGate{
		Filter:  tools.KBFilter{AnyOf: []tools.KBCapability{tools.CapVector, tools.CapKeyword}},
		Dropped: []kbCapabilityDrop{{KBID: "kb-wiki", KBName: "Wiki库", Caps: types.KBCapabilities{Wiki: true}}},
	}
	text := renderKBCapabilityRefusal(gate)

	assert.Contains(t, text, "未能检索知识库", "must state nothing was retrieved")
	assert.Contains(t, text, "Wiki库", "must name the dropped base")
	assert.Contains(t, text, "Wiki 索引", "must explain the actual gap")
	assert.Contains(t, text, "向量或关键词", "must name the requirement")
	assert.Contains(t, text, "维基问答", "a wiki-only mismatch must suggest an agent that fits")
}

// A non-wiki mismatch must NOT suggest the Wiki agent, or the user is sent to
// an agent that cannot help either.
func TestRenderKBCapabilityRefusal_NoWikiHintForGraphGap(t *testing.T) {
	gate := kbCapabilityGate{
		Filter:  tools.KBFilter{AnyOf: []tools.KBCapability{tools.CapVector, tools.CapKeyword}},
		Dropped: []kbCapabilityDrop{{KBID: "kb-graph", KBName: "图谱库", Caps: types.KBCapabilities{Graph: true}}},
	}
	text := renderKBCapabilityRefusal(gate)

	assert.Contains(t, text, "图谱索引")
	assert.NotContains(t, text, "维基问答")
}

// Requirement rendering must be stable across map iteration, so two turns with
// identical config never show the capabilities in a different order.
func TestKBCapabilityRequirementText_StableOrder(t *testing.T) {
	filter := tools.KBFilter{AnyOf: []tools.KBCapability{tools.CapKeyword, tools.CapVector}}
	first := kbCapabilityRequirementText(filter)
	for i := 0; i < 20; i++ {
		require.Equal(t, first, kbCapabilityRequirementText(filter))
	}
	assert.Equal(t, "向量或关键词", first)
}

// Guard against the gate silently no-op'ing: with a nil knowledgeBaseService it
// must return the scope unchanged rather than panic or empty it.
func TestKBCapabilityGate_NilServiceIsPassThrough(t *testing.T) {
	svc := &sessionService{cfg: &config.Config{}}
	gate := svc.applyKBCapabilityGate(context.Background(),
		gateRequest(quickAnswerAgent(), []string{"kb-wiki"}, nil, nil), 10000, []string{"kb-wiki"}, nil)

	assert.Equal(t, []string{"kb-wiki"}, gate.KBIDs)
	assert.False(t, gate.Emptied())
}

// The wiring test. The unit tests above prove the gate computes the right
// scope, but not that KnowledgeQA actually consults it — the original defect
// was a correct filter that only one branch called. This drives the real entry
// point and asserts the turn ends as an actionable refusal on the event bus
// rather than falling through to the model fallback, which is where the
// fabricated answer came from.
//
// TurnLeaseHeld skips the sandbox lease so the test needs no sandbox manager;
// the refusal returns before model resolution and pipeline assembly, so no
// model service, event manager or pipeline plugin is required either.
func TestKnowledgeQA_RefusesWhenEverySelectedKBIsIncompatible(t *testing.T) {
	svc := newKBGateService()
	bus := event.NewEventBus()

	var got []event.AgentFinalAnswerData
	bus.On(event.EventAgentFinalAnswer, func(_ context.Context, evt event.Event) error {
		if data, ok := evt.Data.(event.AgentFinalAnswerData); ok {
			got = append(got, data)
		}
		return nil
	})

	req := gateRequest(quickAnswerAgent(), []string{"kb-wiki"}, nil, nil)
	req.Query = "WeKnora 是什么？"
	req.TurnLeaseHeld = true
	req.AssistantMessageID = "msg-assistant"

	err := svc.KnowledgeQA(context.Background(), req, bus)
	require.NoError(t, err, "the refusal is a successful turn, not an error")

	require.Len(t, got, 1, "exactly one final answer must be emitted")
	require.True(t, got[0].Done, "the refusal must close the turn")
	assert.True(t, got[0].IsFallback, "no knowledge references exist, so citation and follow-ups stay off")
	assert.Contains(t, got[0].Content, "未能检索知识库")
	assert.Contains(t, got[0].Content, "Wiki库", "the refusal must name the base the user selected")
	assert.NotContains(t, got[0].Content, "WeKnora 是",
		"the turn must not answer the question from nothing")
}
