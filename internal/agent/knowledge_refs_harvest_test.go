package agent

import (
	"context"
	"testing"
	"time"

	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// The agent engine reads state.KnowledgeRefs in exactly one place — the
// completion event that becomes the message's persisted knowledge_references —
// and for a long time nothing ever wrote to it, so every consumer downstream
// faithfully propagated an empty list. These tests pin the producer side.

// harvestEngine returns an engine whose turn is bound to state, the way
// beginTurn does at the start of a real run.
func harvestEngine(t *testing.T, state *types.AgentState) *AgentEngine {
	t.Helper()
	engine := newTestEngine(t, &mockChat{})
	engine.beginTurn("query", nil, state)
	return engine
}

// recordedCall wraps a tool result the way act.go does once a call finishes.
func recordedCall(result *types.ToolResult) types.ToolCall {
	return types.ToolCall{
		ID:     "call-1",
		Name:   "search_knowledge",
		Result: result,
	}
}

func TestRecordCallHarvestsKnowledgeRefsIntoState(t *testing.T) {
	state := &types.AgentState{KnowledgeRefs: []*types.SearchResult{}}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	engine.recordCall(0, recordedCall(&types.ToolResult{
		Success: true,
		KnowledgeRefs: []*types.SearchResult{
			{ID: "chunk-a", Content: "first"},
			{ID: "chunk-b", Content: "second"},
		},
	}))

	require.Len(t, state.KnowledgeRefs, 2)
	assert.Equal(t, "chunk-a", state.KnowledgeRefs[0].ID)
	assert.Equal(t, "chunk-b", state.KnowledgeRefs[1].ID)
}

// Harvesting happens per call, not per round. A round that suspends takes its
// snapshot from inside the blocked call, before executeToolCalls returns, so a
// round-level harvest would contribute nothing to the snapshot that
// SuspendedRunService.Close persists for a run that never resumes.
func TestRecordCallHarvestsBeforeTheRoundEnds(t *testing.T) {
	state := &types.AgentState{KnowledgeRefs: []*types.SearchResult{}}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	engine.recordCall(0, recordedCall(&types.ToolResult{
		Success:       true,
		KnowledgeRefs: []*types.SearchResult{{ID: "chunk-a"}},
	}))

	// The round is still in progress — endRound has not run.
	require.NotNil(t, engine.progress.round)
	assert.Len(t, state.KnowledgeRefs, 1, "evidence must be folded in before the round closes")

	// And so is the snapshot a suspension would take at this moment.
	snap, err := engine.snapshot(0)
	require.NoError(t, err)
	assert.Len(t, snap.KnowledgeRefs, 1, "a suspending run must carry the evidence gathered so far")
}

// A resumed run re-records the calls that finished before the blocked one, and
// KnowledgeRefs is live-only so the rebuilt results carry none. Harvesting is
// idempotent regardless: the same chunk arriving twice is stored once.
func TestRecordCallDeduplicatesRepeatedEvidence(t *testing.T) {
	state := &types.AgentState{KnowledgeRefs: []*types.SearchResult{}}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	result := func() *types.ToolResult {
		return &types.ToolResult{
			Success:       true,
			KnowledgeRefs: []*types.SearchResult{{ID: "chunk-a"}, {ID: "chunk-b"}},
		}
	}
	engine.recordCall(0, recordedCall(result()))
	engine.recordCall(1, recordedCall(result()))

	require.Len(t, state.KnowledgeRefs, 2, "the model searching twice must not double the reference list")
	assert.Equal(t, "chunk-a", state.KnowledgeRefs[0].ID)
	assert.Equal(t, "chunk-b", state.KnowledgeRefs[1].ID)
}

// Chunks that arrive without an ID fall back to document plus index, which is
// the identity summarizeReferences already uses.
func TestRecordCallDeduplicatesByIDThenByKnowledgeAndIndex(t *testing.T) {
	state := &types.AgentState{KnowledgeRefs: []*types.SearchResult{}}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	row := func(knowledgeID string, index int) *types.SearchResult {
		return &types.SearchResult{KnowledgeID: knowledgeID, ChunkIndex: index}
	}
	engine.recordCall(0, recordedCall(&types.ToolResult{
		Success:       true,
		KnowledgeRefs: []*types.SearchResult{row("doc-1", 3), row("doc-1", 4)},
	}))
	engine.recordCall(1, recordedCall(&types.ToolResult{
		Success:       true,
		KnowledgeRefs: []*types.SearchResult{row("doc-1", 3), row("doc-2", 3)},
	}))

	require.Len(t, state.KnowledgeRefs, 3)
	assert.Equal(t, "doc-1", state.KnowledgeRefs[0].KnowledgeID)
	assert.Equal(t, 3, state.KnowledgeRefs[0].ChunkIndex)
	assert.Equal(t, 4, state.KnowledgeRefs[1].ChunkIndex)
	assert.Equal(t, "doc-2", state.KnowledgeRefs[2].KnowledgeID)
}

// A row with neither identity is dropped rather than merged blindly: two
// unidentifiable chunks would otherwise collapse into one, or be counted twice
// on every call.
func TestRecordCallDropsEvidenceItCannotIdentify(t *testing.T) {
	state := &types.AgentState{KnowledgeRefs: []*types.SearchResult{}}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	engine.recordCall(0, recordedCall(&types.ToolResult{
		Success: true,
		KnowledgeRefs: []*types.SearchResult{
			nil,
			{Content: "no identity at all"},
			{ID: "chunk-a", Content: "keepable"},
		},
	}))

	require.Len(t, state.KnowledgeRefs, 1)
	assert.Equal(t, "chunk-a", state.KnowledgeRefs[0].ID)
}

// Calls that surfaced nothing must leave the turn untouched. Failed calls in
// particular must not clear evidence an earlier call gathered.
func TestRecordCallIgnoresResultsWithoutEvidence(t *testing.T) {
	state := &types.AgentState{
		KnowledgeRefs: []*types.SearchResult{{ID: "chunk-earlier"}},
	}
	engine := harvestEngine(t, state)
	engine.beginRound(types.AgentStep{}, []types.LLMToolCall{{ID: "call-1"}})

	engine.recordCall(0, types.ToolCall{ID: "c", Name: "shell_exec", Result: nil})
	engine.recordCall(1, recordedCall(&types.ToolResult{Success: false, Error: "boom"}))
	engine.recordCall(2, recordedCall(&types.ToolResult{Success: true, Output: "no chunks"}))

	require.Len(t, state.KnowledgeRefs, 1)
	assert.Equal(t, "chunk-earlier", state.KnowledgeRefs[0].ID)
}

// Harvesting needs a bound turn. A recordCall outside one (or with no state)
// must not panic, since act.go records truncated calls on paths that never
// began a turn in tests.
func TestRecordCallWithoutABoundTurnIsHarmless(t *testing.T) {
	engine := newTestEngine(t, &mockChat{})

	require.NotPanics(t, func() {
		engine.recordCall(0, recordedCall(&types.ToolResult{
			Success:       true,
			KnowledgeRefs: []*types.SearchResult{{ID: "chunk-a"}},
		}))
	})
	assert.Nil(t, engine.progress.state)
}

// The completion event is the only place the engine publishes references, and
// the completion event is what closes the stream — so references must go out
// first. The bus dispatches synchronously in production (qa.go builds it with
// NewEventBus), which is what makes "just before" enough.
func TestEmitCompletionEventStreamsReferencesBeforeCompleting(t *testing.T) {
	state := &types.AgentState{
		CurrentRound:  2,
		FinalAnswer:   "answer",
		KnowledgeRefs: []*types.SearchResult{{ID: "chunk-a"}, {ID: "chunk-b"}},
	}
	engine := newTestEngine(t, &mockChat{})

	var order []string
	var refCount, completeCount int
	engine.eventBus.On(event.EventAgentReferences, func(_ context.Context, evt event.Event) error {
		order = append(order, "references")
		refCount++
		data, ok := evt.Data.(event.AgentReferencesData)
		require.True(t, ok)
		assert.Equal(t, 2, data.Iteration)
		refs, ok := data.References.([]interface{})
		require.True(t, ok)
		assert.Len(t, refs, 2)
		assert.Same(t, state.KnowledgeRefs[0], refs[0])
		return nil
	})
	engine.eventBus.On(event.EventAgentComplete, func(_ context.Context, evt event.Event) error {
		order = append(order, "complete")
		completeCount++
		data, ok := evt.Data.(event.AgentCompleteData)
		require.True(t, ok)
		assert.Len(t, data.KnowledgeRefs, 2, "the persisted column reads this field")
		return nil
	})

	engine.emitCompletionEvent(context.Background(), state, "session-1", "message-1", time.Now())

	assert.Equal(t, []string{"references", "complete"}, order,
		"references must reach the client before the stream closes")
	assert.Equal(t, 1, refCount)
	assert.Equal(t, 1, completeCount)
}

// A turn that cited nothing must not emit an empty references event: the
// frontend replaces the message's references on receipt, and an empty
// replacement is indistinguishable from "no evidence" to a user who is
// watching a citation-less answer.
func TestEmitCompletionEventSkipsReferencesWhenNoneWereGathered(t *testing.T) {
	state := &types.AgentState{FinalAnswer: "answer", KnowledgeRefs: nil}
	engine := newTestEngine(t, &mockChat{})

	var emitted int
	engine.eventBus.On(event.EventAgentReferences, func(context.Context, event.Event) error {
		emitted++
		return nil
	})
	engine.eventBus.On(event.EventAgentComplete, func(context.Context, event.Event) error {
		return nil
	})

	engine.emitCompletionEvent(context.Background(), state, "session-1", "message-1", time.Now())

	assert.Equal(t, 0, emitted)
}

// Both producers and the harvest must agree on identity, so the key helper is
// tested directly for the shapes each producer emits.
func TestKnowledgeRefKey(t *testing.T) {
	assert.Equal(t, "chunk-a", knowledgeRefKey(&types.SearchResult{ID: "chunk-a"}))
	assert.Equal(t, "doc-1:7", knowledgeRefKey(&types.SearchResult{KnowledgeID: "doc-1", ChunkIndex: 7}))
	// An ID wins when both are present, so two rows from the same chunk never
	// split across identities.
	assert.Equal(t, "chunk-a", knowledgeRefKey(&types.SearchResult{
		ID: "chunk-a", KnowledgeID: "doc-1", ChunkIndex: 7,
	}))
	assert.Equal(t, "", knowledgeRefKey(&types.SearchResult{}))
	assert.Equal(t, "", knowledgeRefKey(nil))
	// Index 0 alone is a real chunk, not an absent one.
	assert.Equal(t, "doc-1:0", knowledgeRefKey(&types.SearchResult{KnowledgeID: "doc-1"}))
}
