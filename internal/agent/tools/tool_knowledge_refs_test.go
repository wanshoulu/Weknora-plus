package tools

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// Both retrieval tools surface evidence the answer can cite, and until now the
// rows they built stayed inside the tool: Data carries only the formatted view
// the model reads (which output-budget truncation can cut), so nothing reached
// AgentState.KnowledgeRefs and the reference cards had no source.
//
// KnowledgeRefs deliberately carries the same rows the visible output was
// built from. A reference that names a chunk the answer never showed would be
// worse than no reference, so these tests assert the two stay in step.

func TestSearchKnowledgeFormatOutputCarriesItsOwnRows(t *testing.T) {
	tool := &SearchKnowledgeTool{}
	rows := []*searchResultWithMeta{
		{
			SearchResult: &types.SearchResult{
				ID: "chunk-1", KnowledgeID: "doc-1", ChunkIndex: 3,
				KnowledgeTitle: "Engine Guide", Content: "configure the drive", Score: 0.9,
			},
			SourceQuery: "drive", QueryType: SearchModeHybrid, KnowledgeBaseID: "kb-1",
		},
		{
			SearchResult: &types.SearchResult{
				ID: "chunk-2", KnowledgeID: "doc-2", ChunkIndex: 0,
				KnowledgeTitle: "Second Doc", Content: "second passage", Score: 0.7,
			},
			SourceQuery: "drive", QueryType: SearchModeHybrid, KnowledgeBaseID: "kb-1",
		},
	}

	res := tool.formatOutput(context.Background(), rows, []string{"kb-1"}, "drive", SearchModeHybrid)

	require.True(t, res.Success)
	require.Len(t, res.KnowledgeRefs, 2)
	// The same pointers, not copies: the engine stores what the card renders.
	assert.Same(t, rows[0].SearchResult, res.KnowledgeRefs[0])
	assert.Same(t, rows[1].SearchResult, res.KnowledgeRefs[1])

	// Every reference is a row the model was actually shown.
	rendered, ok := res.Data["results"].([]map[string]interface{})
	require.True(t, ok)
	assert.Len(t, rendered, len(res.KnowledgeRefs))
	assert.Equal(t, rendered[0]["chunk_id"], res.KnowledgeRefs[0].ID)
	assert.Equal(t, rendered[1]["chunk_id"], res.KnowledgeRefs[1].ID)
}

// The budget path re-renders progressively shorter prefixes of the result list.
// Whichever prefix survives is the one that must be referenced — a reference to
// a chunk dropped for budget would point at content the answer never saw.
func TestSearchKnowledgeFormatWithinBudgetReferencesOnlyWhatSurvived(t *testing.T) {
	tool := &SearchKnowledgeTool{}

	// Three rows where only the first two fit the budget, so exactly one is
	// dropped and the kept prefix is unambiguous.
	results := make([]*searchResultWithMeta, 3)
	for i, size := range []int{240, 140, 8000} {
		results[i] = &searchResultWithMeta{
			SearchResult: &types.SearchResult{
				ID: fmt.Sprintf("c%d", i), KnowledgeID: "doc", ChunkIndex: i,
				Content: strings.Repeat("文", size),
			},
			KnowledgeBaseID: "kb",
		}
	}

	ctx := WithOutputBudget(context.Background(), 2500)
	res, omitted := tool.formatWithinBudget(ctx, results, []string{"kb"}, "q", SearchModeHybrid)

	require.True(t, res.Success)
	require.Equal(t, 1, omitted, "fixture must actually trim, or the assertion is vacuous")
	require.Len(t, res.KnowledgeRefs, 2, "references must shrink with the rendered rows")

	// The kept prefix, in rank order — the dropped tail is absent.
	assert.Same(t, results[0].SearchResult, res.KnowledgeRefs[0])
	assert.Same(t, results[1].SearchResult, res.KnowledgeRefs[1])

	rendered, ok := res.Data["results"].([]map[string]interface{})
	require.True(t, ok)
	require.Len(t, rendered, len(res.KnowledgeRefs))
	assert.Equal(t, "c0", rendered[0]["chunk_id"])
	assert.Equal(t, "c1", rendered[1]["chunk_id"])
}

// A search that found nothing must not advertise evidence.
func TestSearchKnowledgeFormatOutputWithoutHitsCarriesNoRefs(t *testing.T) {
	tool := &SearchKnowledgeTool{}

	res := tool.formatOutput(context.Background(), nil, []string{"kb-1"}, "nothing", SearchModeSemantic)

	require.True(t, res.Success, "an empty search is not an error")
	assert.Empty(t, res.KnowledgeRefs)
	assert.Equal(t, 0, res.Data["count"])
}

// A wrapper row with no underlying result cannot be rendered or referenced;
// neither may appear.
func TestSearchResultsWithoutMetaSkipsEmptyWrappers(t *testing.T) {
	kept := &types.SearchResult{ID: "chunk-kept"}
	rows := []*searchResultWithMeta{
		nil,
		{SearchResult: nil},
		{SearchResult: kept},
	}

	got := searchResultsWithoutMeta(rows)

	require.Len(t, got, 1)
	assert.Same(t, kept, got[0])
	assert.Empty(t, searchResultsWithoutMeta(nil))
}

func TestQueryKnowledgeGraphCarriesItsOwnHits(t *testing.T) {
	tool := NewQueryKnowledgeGraphTool(&stubKnowledgeBaseService{
		kb: &types.KnowledgeBase{
			ID: "kb-1",
			ExtractConfig: &types.ExtractConfig{
				Enabled:   true,
				Nodes:     []*types.GraphNode{{Name: "合同"}},
				Relations: []*types.GraphRelation{{Type: "属于"}},
			},
		},
		results: []*types.SearchResult{
			{
				ID: "chunk-1", Content: "合同审批流程由法务部门维护。",
				KnowledgeID: "doc-1", KnowledgeTitle: "合同审批管理制度",
				Score: 0.97, MatchType: types.MatchTypeEmbedding,
			},
			{
				ID: "chunk-2", Content: "采购申请进入审批流程后归档。",
				KnowledgeID: "doc-2", KnowledgeTitle: "采购协作规范",
				Score: 0.88, MatchType: types.MatchTypeKeywords,
			},
		},
	})

	args, err := json.Marshal(QueryKnowledgeGraphInput{
		KnowledgeBaseIDs: []string{"kb-1"},
		Query:            "合同审批",
	})
	require.NoError(t, err)

	res, err := tool.Execute(context.Background(), args)
	require.NoError(t, err)
	require.NotNil(t, res)
	require.True(t, res.Success)

	require.Len(t, res.KnowledgeRefs, 2)
	assert.Equal(t, "chunk-1", res.KnowledgeRefs[0].ID)
	assert.Equal(t, "chunk-2", res.KnowledgeRefs[1].ID)

	// The same rows the visible result list was built from.
	rendered, ok := res.Data["results"].([]map[string]interface{})
	require.True(t, ok)
	require.Len(t, rendered, len(res.KnowledgeRefs))
	for i, ref := range res.KnowledgeRefs {
		assert.Equal(t, ref.ID, rendered[i]["chunk_id"])
	}
	assert.Equal(t, len(res.KnowledgeRefs), res.Data["count"])
}

// A graph query that matched nothing must not invent evidence, and must still
// succeed: an empty answer with a configuration hint is the useful outcome.
func TestQueryKnowledgeGraphWithoutHitsCarriesNoRefs(t *testing.T) {
	tool := NewQueryKnowledgeGraphTool(&stubKnowledgeBaseService{
		kb: &types.KnowledgeBase{ID: "kb-1"},
	})

	args, err := json.Marshal(QueryKnowledgeGraphInput{
		KnowledgeBaseIDs: []string{"kb-1"},
		Query:            "不存在的东西",
	})
	require.NoError(t, err)

	res, err := tool.Execute(context.Background(), args)
	require.NoError(t, err)
	require.NotNil(t, res)
	assert.Empty(t, res.KnowledgeRefs)
}

// Persisted history keeps one copy of each chunk. The engine folds KnowledgeRefs
// into AgentState, which is what the message row stores, so leaving whole chunks
// on every stored tool call would duplicate them once per call — and a resumed
// run reads those steps back as model context.
func TestSanitizeAgentStepsDropsHarvestedKnowledgeRefs(t *testing.T) {
	chunk := &types.SearchResult{ID: "chunk-1", Content: strings.Repeat("evidence", 50)}
	steps := []types.AgentStep{{
		ToolCalls: []types.ToolCall{{
			ID:   "call-1",
			Name: ToolSearchKnowledge,
			Result: &types.ToolResult{
				Success:       true,
				Output:        "<search_results/>",
				KnowledgeRefs: []*types.SearchResult{chunk},
			},
		}},
	}}

	out := SanitizeAgentStepsForStorage(steps)

	require.Len(t, out, 1)
	require.Len(t, out[0].ToolCalls, 1)
	require.NotNil(t, out[0].ToolCalls[0].Result)
	assert.Empty(t, out[0].ToolCalls[0].Result.KnowledgeRefs,
		"the live-only evidence must not be persisted per call")
	// The sanitiser copies rather than mutates: the engine still holds the
	// original result, and a suspension mid-round must not lose its refs.
	assert.Len(t, steps[0].ToolCalls[0].Result.KnowledgeRefs, 1)
}
