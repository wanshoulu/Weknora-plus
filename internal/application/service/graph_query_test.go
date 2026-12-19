package service

import (
	"context"
	"errors"
	"testing"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/require"
)

func graphQueryTestGraph() *types.GraphData {
	return &types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", Name: "A", Attributes: []string{"alpha"}},
			{ID: "n2", Name: "B"},
			{ID: "n3", Name: "C"},
			{ID: "n4", Name: "D"},
			{ID: "n5", Name: "E"},
		},
		Relation: []*types.GraphRelation{
			{ID: "r1", Node1: "A", Node2: "B", Type: "KNOWS"},
			{ID: "r1-dup", Node1: "A", Node2: "B", Type: "KNOWS"},
			{ID: "r2", Node1: "B", Node2: "C", Type: "WORKS_WITH"},
			{ID: "r3", Node1: "C", Node2: "D", Type: "KNOWS"},
			{ID: "r4", Node1: "A", Node2: "E", Type: "KNOWS"},
		},
	}
}

func graphQueryTestService(graph *types.GraphData) *graphSearchService {
	store := &graphSearchStoreStub{graphData: graph}
	return NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil).(*graphSearchService)
}

func TestGraphQueryNeighborsDepthDirectionAndLimits(t *testing.T) {
	kb := graphSearchTestKB()
	svc := graphQueryTestService(graphQueryTestGraph())
	ctx := graphSearchTestContext(kb)

	result, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "a"})
	require.NoError(t, err)
	require.True(t, result.Found)
	require.Equal(t, "A", result.Name)
	require.Len(t, result.Nodes, 3, "A plus its two depth-1 neighbors")
	require.Len(t, result.Relations, 2, "duplicate relations are collapsed")
	byName := map[string]types.GraphQueryNode{}
	for _, node := range result.Nodes {
		byName[node.Name] = node
	}
	require.Equal(t, 2, byName["A"].Degree)
	require.Equal(t, []string{"alpha"}, byName["A"].Attributes)
	require.NotEmpty(t, byName["A"].ID)

	depthTwo, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A", Depth: 2})
	require.NoError(t, err)
	require.Len(t, depthTwo.Nodes, 4)
	for _, relation := range depthTwo.Relations {
		require.Equal(t, "A", relation.Source)
		require.Equal(t, "B", relation.Target)
		break
	}

	limited, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A", Limit: 2})
	require.NoError(t, err)
	require.Len(t, limited.Nodes, 2)
	require.True(t, limited.Truncated)

	missing, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "missing"})
	require.NoError(t, err)
	require.False(t, missing.Found)
	require.Empty(t, missing.Nodes)
}

func TestGraphQueryShortestPathPreservesDirection(t *testing.T) {
	kb := graphSearchTestKB()
	svc := graphQueryTestService(graphQueryTestGraph())
	ctx := graphSearchTestContext(kb)

	result, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "D"})
	require.NoError(t, err)
	require.True(t, result.Found)
	require.Equal(t, []string{"A", "B", "C", "D"}, graphQueryNames(result.Nodes))
	require.Len(t, result.Relations, 3)
	require.Equal(t, "A", result.Relations[0].Source)
	require.Equal(t, "B", result.Relations[0].Target)
	require.Equal(t, "WORKS_WITH", result.Relations[1].Type)

	reverse, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "D", Target: "A"})
	require.NoError(t, err)
	require.True(t, reverse.Found)
	require.Equal(t, []string{"D", "C", "B", "A"}, graphQueryNames(reverse.Nodes))
	require.Equal(t, "C", reverse.Relations[0].Source, "original edge direction is preserved")
	require.Equal(t, "D", reverse.Relations[0].Target)

	tooShort, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{
		Source: "A", Target: "D", MaxDepth: 2,
	})
	require.NoError(t, err)
	require.False(t, tooShort.Found)

	same, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "A"})
	require.NoError(t, err)
	require.True(t, same.Found)
	require.Len(t, same.Nodes, 1)
	require.Empty(t, same.Relations)

	missing, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "missing"})
	require.NoError(t, err)
	require.False(t, missing.Found)
}

func TestGraphQueryAnalyticsRanksCommunitiesAndTypes(t *testing.T) {
	kb := graphSearchTestKB()
	svc := graphQueryTestService(graphQueryTestGraph())
	ctx := graphSearchTestContext(kb)

	result, err := svc.Analytics(ctx, kb, types.GraphAnalyticsRequest{TopN: 2})
	require.NoError(t, err)
	require.Equal(t, 5, result.NodeCount)
	require.Equal(t, 4, result.RelationCount)
	require.Len(t, result.TopDegree, 2)
	require.Equal(t, "A", result.TopDegree[0].Name)
	require.Equal(t, 2, result.TopDegree[0].Degree)
	require.Len(t, result.TopPageRank, 2)
	require.NotZero(t, result.TopPageRank[0].Score)
	require.Equal(t, 1, result.CommunityCount)
	require.Len(t, result.Communities, 1)
	require.Equal(t, 5, result.Communities[0].Size)
	require.Equal(t, []string{"A", "B", "C", "D", "E"}, graphCommunityNames(result.Communities[0].Nodes))
	require.Equal(t, 4, result.Communities[0].RelationCount)
	require.NotEmpty(t, result.RelationTypes)
	require.Equal(t, "KNOWS", result.RelationTypes[0].Type)
	require.Equal(t, 3, result.RelationTypes[0].Count)
}

func TestGraphQueryAuthorizationAndErrors(t *testing.T) {
	kb := graphSearchTestKB()
	svc := graphQueryTestService(graphQueryTestGraph())

	_, err := svc.Neighbors(context.Background(), kb, types.GraphNeighborsRequest{Name: "A"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrForbidden)

	disabled := *kb
	disabled.IndexingStrategy.GraphEnabled = false
	disabled.ExtractConfig = nil
	_, err = svc.Analytics(graphSearchTestContext(&disabled), &disabled, types.GraphAnalyticsRequest{})
	requireGraphQueryErrorCode(t, err, apperrors.ErrConflict)

	scope := types.TenantAPIKeyScope{KnowledgeBaseIDs: types.StringArray{"kb"}}
	ctx := types.WithTenantAPIKeyScope(graphSearchTestContext(kb), scope)
	_, err = svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "B"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrForbidden)

	_, err = svc.Neighbors(graphSearchTestContext(kb), kb, types.GraphNeighborsRequest{})
	requireGraphQueryErrorCode(t, err, apperrors.ErrBadRequest)

	store := &graphSearchStoreStub{graphErr: errors.New("boom")}
	failing := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil).(*graphSearchService)
	_, err = failing.Neighbors(graphSearchTestContext(kb), kb, types.GraphNeighborsRequest{Name: "A"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrServiceUnavailable)
}

func requireGraphQueryErrorCode(t *testing.T, err error, code apperrors.ErrorCode) {
	t.Helper()
	var appErr *apperrors.AppError
	require.ErrorAs(t, err, &appErr)
	require.Equal(t, code, appErr.Code)
}

func graphQueryNames(nodes []types.GraphQueryNode) []string {
	names := make([]string, 0, len(nodes))
	for _, node := range nodes {
		names = append(names, node.Name)
	}
	return names
}

func graphCommunityNames(nodes []string) []string {
	return append([]string(nil), nodes...)
}
