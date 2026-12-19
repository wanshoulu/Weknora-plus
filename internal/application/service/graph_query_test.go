package service

import (
	"context"
	"errors"
	"strconv"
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

	untruncated := graphQueryTestService(graphQueryTestGraph())
	tooShort, err := untruncated.ShortestPath(ctx, kb, types.GraphPathRequest{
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
	require.InDelta(t, 1.6, result.AverageDegree, 1e-9)
	require.Len(t, result.TopDegree, 2)
	require.Equal(t, "A", result.TopDegree[0].Name)
	require.Equal(t, 2, result.TopDegree[0].Degree)
	require.Len(t, result.TopPageRank, 2)
	require.NotZero(t, result.TopPageRank[0].Score)
	require.Equal(t, 1, result.CommunityCount)
	require.Len(t, result.Communities, 1)
	require.Equal(t, 5, result.Communities[0].Size)
	require.Equal(t, []string{"A", "B", "C", "D", "E"}, graphCommunityNames(result.Communities[0].Nodes))
	require.Len(t, result.Communities[0].NodeIDs, len(result.Communities[0].Nodes))
	require.NotEmpty(t, result.Communities[0].NodeIDs[0])
	require.Equal(t, 4, result.Communities[0].RelationCount)
	require.NotEmpty(t, result.RelationTypes)
	require.Equal(t, "KNOWS", result.RelationTypes[0].Type)
	require.Equal(t, 3, result.RelationTypes[0].Count)
}

func TestGraphQuerySnapshotMergesDuplicatePublicNodes(t *testing.T) {
	kb := graphSearchTestKB()
	svc := graphQueryTestService(&types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", KnowledgeID: "doc-1", Name: "A"},
			{ID: "n2", KnowledgeID: "doc-1", Name: "A"},
			{ID: "n3", KnowledgeID: "doc-1", Name: "B"},
		},
		Relation: []*types.GraphRelation{
			{SourceID: "n1", TargetID: "n3", Node1: "A", Node2: "B", Type: "KNOWS"},
			{SourceID: "n2", TargetID: "n3", Node1: "A", Node2: "B", Type: "KNOWS"},
		},
	})
	ctx := graphSearchTestContext(kb)

	result, err := svc.Analytics(ctx, kb, types.GraphAnalyticsRequest{TopN: 10})
	require.NoError(t, err)
	require.Equal(t, 2, result.NodeCount)
	require.Equal(t, 1, result.RelationCount)
	require.InDelta(t, 1.0, result.AverageDegree, 1e-9)
	require.Len(t, result.Communities, 1)
	require.Len(t, result.Communities[0].NodeIDs, 2)
	require.NotEqual(t, result.Communities[0].NodeIDs[0], result.Communities[0].NodeIDs[1])

	neighbors, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A"})
	require.NoError(t, err)
	require.True(t, neighbors.Found)
	require.Len(t, neighbors.Nodes, 2)
	require.Len(t, neighbors.Relations, 1)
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

func TestGraphQuerySameNameEntitiesStayDistinct(t *testing.T) {
	kb := graphSearchTestKB()
	graph := &types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", Name: "Acme", KnowledgeID: "doc-1"},
			{ID: "n2", Name: "Acme", KnowledgeID: "doc-2"},
			{ID: "n3", Name: "Beta", KnowledgeID: "doc-2"},
		},
		Relation: []*types.GraphRelation{
			{ID: "r1", SourceID: "n1", TargetID: "n3", Node1: "Acme", Node2: "Beta", Type: "OWNS"},
			{ID: "r2", SourceID: "n2", TargetID: "n3", Node1: "Acme", Node2: "Beta", Type: "OWNS"},
		},
	}
	svc := graphQueryTestService(graph)
	ctx := graphSearchTestContext(kb)

	_, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "Acme"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrBadRequest)

	neighbors, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{
		Name: "Acme", KnowledgeID: "doc-1",
	})
	require.NoError(t, err)
	require.True(t, neighbors.Found)
	require.Len(t, neighbors.Nodes, 2)
	require.Equal(t, "doc-1", neighbors.Nodes[0].KnowledgeID)
	require.Len(t, neighbors.Relations, 1)
	require.Equal(t, neighbors.Nodes[0].ID, neighbors.Relations[0].SourceID)
	require.NotEqual(t, "n1", neighbors.Nodes[0].ID, "Neo4j element IDs must not leak")

	path, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{
		Source: "Acme", Target: "Acme",
		SourceKnowledgeID: "doc-1", TargetKnowledgeID: "doc-2",
	})
	require.NoError(t, err)
	require.True(t, path.Found)
	require.Len(t, path.Nodes, 3)
	require.Equal(t, []string{"doc-1", "doc-2", "doc-2"}, []string{
		path.Nodes[0].KnowledgeID, path.Nodes[1].KnowledgeID, path.Nodes[2].KnowledgeID,
	})
}

func TestGraphQueryTruncationAndPathReasons(t *testing.T) {
	kb := graphSearchTestKB()
	ctx := graphSearchTestContext(kb)

	truncatedGraph := graphQueryTestGraph()
	truncatedGraph.RelationTruncated = true
	svc := graphQueryTestService(truncatedGraph)
	neighbors, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A"})
	require.NoError(t, err)
	require.True(t, neighbors.Truncated, "relation truncation must be reported even below the node limit")

	path, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "D"})
	require.NoError(t, err)
	require.True(t, path.Found)
	require.True(t, path.Truncated)

	missingPath, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "missing"})
	require.NoError(t, err)
	require.False(t, missingPath.Found)
	require.Equal(t, "target_not_found", missingPath.Reason)

	tooShort, err := svc.ShortestPath(ctx, kb, types.GraphPathRequest{
		Source: "A", Target: "D", MaxDepth: 2,
	})
	require.NoError(t, err)
	require.False(t, tooShort.Found)
	// Relations are truncated in this fixture, so a shorter omitted path could
	// exist; snapshot_truncated takes precedence over depth_exceeded.
	require.Equal(t, "snapshot_truncated", tooShort.Reason)
	require.Equal(t, 2, tooShort.MaxDepth)

	disconnectedGraph := graphQueryTestGraph()
	disconnectedGraph.Node = append(disconnectedGraph.Node, &types.GraphNode{ID: "n6", Name: "F"})
	disconnected := graphQueryTestService(disconnectedGraph)
	disconnectedPath, err := disconnected.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "F"})
	require.NoError(t, err)
	require.False(t, disconnectedPath.Found)
	require.Equal(t, "disconnected", disconnectedPath.Reason)

	truncatedMissing := graphQueryTestService(truncatedGraph)
	truncatedPath, err := truncatedMissing.ShortestPath(ctx, kb, types.GraphPathRequest{Source: "A", Target: "D", MaxDepth: 1})
	require.NoError(t, err)
	require.False(t, truncatedPath.Found)
	require.Equal(t, "snapshot_truncated", truncatedPath.Reason)

	unavailable := graphQueryTestService(&types.GraphData{BackendUnavailable: true})
	_, err = unavailable.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrServiceUnavailable)
}

func TestGraphQueryAnalyticsCarriesBuildStatus(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{graphData: graphQueryTestGraph()}
	kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
		entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
		entityGraphDoc("doc-2", "b.pdf", types.ParseStatusCompleted),
	}}
	spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
		"doc-1": {Attempt: 1, Done: 2},
		"doc-2": {Attempt: 1, Failed: 1, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "boom"},
	}}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo).(*graphSearchService)

	result, err := svc.Analytics(graphSearchTestContext(kb), kb, types.GraphAnalyticsRequest{TopN: 2})
	require.NoError(t, err)
	require.Equal(t, types.EntityGraphBuildReady, result.BuildStatus)
	require.Equal(t, 1, result.BuildFailedDocs)
	require.Len(t, result.BuildFailures, 1)
	require.Equal(t, "doc-2", result.BuildFailures[0].KnowledgeID)
}

type graphSchemaLoaderStub struct {
	graph *types.GraphData
	err   error
	calls int
	kbID  string
}

func (s *graphSchemaLoaderStub) LoadGraph(_ context.Context, kbID string) (*types.GraphData, error) {
	s.calls++
	s.kbID = kbID
	return s.graph, s.err
}

func TestGraphQuerySchemaGraphUsesGraphBuilderLoader(t *testing.T) {
	kb := graphSearchTestKB()
	kb.Type = types.KnowledgeBaseTypeGraph
	kb.GraphBuildMode = types.GraphBuildModeSchema
	graph := &types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", Name: "Same", Attributes: []string{"role: owner"}},
			{ID: "n2", Name: "Same"},
			{ID: "n3", Name: "Other"},
		},
		Relation: []*types.GraphRelation{
			{ID: "e1", SourceID: "n1", TargetID: "n3", Node1: "Same", Node2: "Other", Type: "REL"},
			{ID: "e2", SourceID: "n2", TargetID: "n3", Node1: "Same", Node2: "Other", Type: "REL"},
		},
	}
	loader := &graphSchemaLoaderStub{graph: graph}
	store := &graphSearchStoreStub{graphErr: errors.New("native store must not be called")}
	svc := NewGraphSearchServiceWithSchemaGraph(
		store, &graphSearchEvidenceStub{}, nil, nil, loader).(*graphSearchService)
	ctx := graphSearchTestContext(kb)

	entity, err := svc.EntityGraph(ctx, kb, 300)
	require.NoError(t, err)
	require.Equal(t, 1, loader.calls)
	require.Equal(t, kb.ID, loader.kbID)
	require.Len(t, entity.Nodes, 3, "same-named schema nodes keep distinct identities")
	require.Len(t, entity.Relations, 2)
	require.NotEqual(t, entity.Nodes[0].ID, entity.Nodes[1].ID)

	analytics, err := svc.Analytics(ctx, kb, types.GraphAnalyticsRequest{TopN: 10})
	require.NoError(t, err)
	require.Equal(t, 3, analytics.NodeCount)
	require.Equal(t, 2, analytics.RelationCount)
	require.False(t, analytics.Truncated)

	neighbors, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "Other"})
	require.NoError(t, err)
	require.True(t, neighbors.Found)
	require.Len(t, neighbors.Nodes, 3)
	require.Len(t, neighbors.Relations, 2)

	// Schema nodes have no document identity, so a duplicate name cannot be
	// silently collapsed onto one arbitrary entity.
	_, err = svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "Same"})
	requireGraphQueryErrorCode(t, err, apperrors.ErrBadRequest)
}

func TestGraphQuerySchemaGraphBoundsSnapshot(t *testing.T) {
	kb := graphSearchTestKB()
	kb.Type = types.KnowledgeBaseTypeGraph
	kb.GraphBuildMode = types.GraphBuildModeSchema
	nodes := make([]*types.GraphNode, 0, types.GraphQuerySnapshotMaxNodes+1)
	for i := 0; i <= types.GraphQuerySnapshotMaxNodes; i++ {
		nodes = append(nodes, &types.GraphNode{
			ID:   "n-" + strconv.Itoa(i),
			Name: "node",
		})
	}
	loader := &graphSchemaLoaderStub{graph: &types.GraphData{Node: nodes}}
	svc := NewGraphSearchServiceWithSchemaGraph(
		&graphSearchStoreStub{}, &graphSearchEvidenceStub{}, nil, nil, loader).(*graphSearchService)

	result, err := svc.Analytics(graphSearchTestContext(kb), kb, types.GraphAnalyticsRequest{})
	require.NoError(t, err)
	require.Equal(t, types.GraphQuerySnapshotMaxNodes, result.NodeCount)
	require.True(t, result.Truncated)
}

func TestGraphQuerySchemaGraphDoesNotRequireNativeExtractionFlags(t *testing.T) {
	kb := graphSearchTestKB()
	kb.Type = types.KnowledgeBaseTypeGraph
	kb.GraphBuildMode = types.GraphBuildModeSchema
	kb.IndexingStrategy = types.IndexingStrategy{}
	kb.ExtractConfig = nil
	require.False(t, kb.IsGraphEnabled(), "schema KBs are not extracted natively")

	loader := &graphSchemaLoaderStub{graph: graphQueryTestGraph()}
	svc := NewGraphSearchServiceWithSchemaGraph(
		&graphSearchStoreStub{}, &graphSearchEvidenceStub{}, nil, nil, loader).(*graphSearchService)
	ctx := graphSearchTestContext(kb)

	entity, err := svc.EntityGraph(ctx, kb, 300)
	require.NoError(t, err)
	require.NotEmpty(t, entity.Nodes)

	neighbors, err := svc.Neighbors(ctx, kb, types.GraphNeighborsRequest{Name: "A"})
	require.NoError(t, err)
	require.True(t, neighbors.Found)

	analytics, err := svc.Analytics(ctx, kb, types.GraphAnalyticsRequest{})
	require.NoError(t, err)
	require.Equal(t, 5, analytics.NodeCount)
}

func TestBoundGraphDataTruncatesNodesAndRelations(t *testing.T) {
	graph := &types.GraphData{
		Node: []*types.GraphNode{{ID: "n1"}, {ID: "n2"}, {ID: "n3"}},
		Relation: []*types.GraphRelation{
			{SourceID: "n1", TargetID: "n3", Type: "REL"},
		},
	}
	bounded := boundGraphData(graph, 2)
	require.Len(t, bounded.Node, 2)
	require.True(t, bounded.NodeTruncated)
	require.True(t, bounded.RelationTruncated)
	require.Len(t, graph.Node, 3, "source graph must not be mutated")
	require.Same(t, graph, boundGraphData(graph, 3))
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
