package service

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/Tencent/WeKnora/internal/application/access"
	"github.com/Tencent/WeKnora/internal/application/repository"
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/stretchr/testify/require"
)

type graphSearchStoreStub struct {
	candidates *types.GraphSearchCandidates
	err        error
	calls      int
	namespace  types.NameSpace
	query      string
	// graphData is what ListGraph returns (the native entity-graph browse
	// source). nil by default, so Search-only tests keep an empty graph.
	graphData *types.GraphData
	graphErr  error
	listLimit int
}

func (s *graphSearchStoreStub) SearchGraph(
	_ context.Context, ns types.NameSpace, query string,
) (*types.GraphSearchCandidates, error) {
	s.calls++
	s.namespace, s.query = ns, query
	return s.candidates, s.err
}

// ListGraph returns the configured browse graph (nil unless a test set it), so
// the native entity-graph path can be exercised against a populated or empty
// graph without touching a real store.
func (s *graphSearchStoreStub) ListGraph(
	_ context.Context, _ types.NameSpace, limit int,
) (*types.GraphData, error) {
	s.listLimit = limit
	return s.graphData, s.graphErr
}

type graphSearchEvidenceStub struct {
	rows     []types.GraphSearchSourceChunk
	err      error
	calls    int
	tenantID uint64
	kbID     string
	ids      []string
}

func (s *graphSearchEvidenceStub) GetGraphSourceChunks(
	_ context.Context, tenantID uint64, kbID string, ids []string,
) ([]types.GraphSearchSourceChunk, error) {
	s.calls++
	s.tenantID, s.kbID, s.ids = tenantID, kbID, append([]string{}, ids...)
	return s.rows, s.err
}

func graphSearchTestKB() *types.KnowledgeBase {
	return &types.KnowledgeBase{
		ID: "kb", TenantID: 7,
		IndexingStrategy: types.IndexingStrategy{GraphEnabled: true},
		ExtractConfig:    &types.ExtractConfig{Enabled: true},
	}
}

func graphSearchTestContext(kb *types.KnowledgeBase) context.Context {
	grant := &access.KBAccess{
		KnowledgeBase: kb, EffectiveTenantID: kb.TenantID,
		Caller:     types.Caller{TenantID: 1, UserID: "reader", Role: types.TenantRoleViewer},
		Permission: types.OrgRoleViewer,
	}
	return grant.WithGrant(context.Background())
}

func graphSearchTestSource(id, doc string) types.GraphSearchSourceChunk {
	return types.GraphSearchSourceChunk{
		ID: id, KnowledgeID: doc,
		TenantID: 7, KnowledgeBaseID: "kb", Title: doc, Content: "source " + id,
	}
}

func TestGraphSearchPublicIdentitiesDirectionAndProvenance(t *testing.T) {
	kb := graphSearchTestKB()
	graph := &types.GraphData{
		Node: []*types.GraphNode{
			{
				ID: "physical-a1", Name: "Acme", KnowledgeID: "doc1",
				Chunks: []string{"c1"}, Attributes: []string{"attr1"},
			},
			{ID: "physical-b1", Name: "Shanghai", KnowledgeID: "doc1", Chunks: []string{"c1"}},
			{
				ID: "physical-a2", Name: "Acme", KnowledgeID: "doc2",
				Chunks: []string{"c2"}, Attributes: []string{"attr2"},
			},
			{ID: "physical-b2", Name: "Shanghai", KnowledgeID: "doc2", Chunks: []string{"c2"}},
			{ID: "physical-dead", Name: "Acme", KnowledgeID: "deleted", Chunks: []string{"missing"}},
		},
		Relation: []*types.GraphRelation{
			{ID: "r1", SourceID: "physical-a1", TargetID: "physical-b1", Type: "HEADQUARTERED_IN"},
			{ID: "r1-duplicate", SourceID: "physical-a1", TargetID: "physical-b1", Type: "HEADQUARTERED_IN"},
			{ID: "r2", SourceID: "physical-b1", TargetID: "physical-a1", Type: "RELATED_TO"},
			{ID: "r3", SourceID: "physical-a2", TargetID: "physical-b2", Type: "HAS_BRANCH_IN"},
			{ID: "self", SourceID: "physical-a1", TargetID: "physical-a1", Type: "SELF"},
			{ID: "dead", SourceID: "physical-dead", TargetID: "physical-b1", Type: "SECRET"},
			{ID: "cross-document", SourceID: "physical-a1", TargetID: "physical-b2", Type: "INVALID"},
			{Node1: "Acme", Node2: "Shanghai", Type: "NAMES_ARE_NOT_IDENTITIES"},
		},
	}
	store := &graphSearchStoreStub{candidates: &types.GraphSearchCandidates{Graph: graph}}
	evidence := &graphSearchEvidenceStub{rows: []types.GraphSearchSourceChunk{
		graphSearchTestSource("c1", "doc1"), graphSearchTestSource("c2", "doc2"),
	}}
	svc := NewGraphSearchService(store, evidence, nil, nil)
	result, err := svc.Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: " Acme "})
	require.NoError(t, err)
	require.Len(t, result.Entities, 4)
	require.Len(t, result.Relationships, 4)
	require.Len(t, result.SourceChunks, 2)
	require.False(t, result.Meta.Truncated)
	require.NotEqual(t, result.Entities[0].ID, result.Entities[2].ID, "same names in different documents stay distinct")
	require.Equal(t, "Acme", store.query)
	require.Equal(t, types.NameSpace{KnowledgeBase: "kb"}, store.namespace)
	require.Equal(t, uint64(7), evidence.tenantID, "use shared KB owner, never caller/execution tenant")
	require.Equal(t, "kb", evidence.kbID)
	require.Equal(t, result.Entities[0].ID, result.Relationships[0].SourceID)
	require.Equal(t, result.Entities[1].ID, result.Relationships[0].TargetID)
	require.Equal(t, result.Entities[1].ID, result.Relationships[1].SourceID)
	data, err := json.Marshal(result)
	require.NoError(t, err)
	for _, secret := range []string{"physical-", "SECRET", "INVALID", "NAMES_ARE_NOT_IDENTITIES", "tenant_id"} {
		require.NotContains(t, string(data), secret)
	}
	// Reindexing changes backend IDs but not the public document-instance ID.
	graph.Node[0].ID = "new-backend-id"
	result2, err := svc.Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "Acme"})
	require.NoError(t, err)
	require.Equal(t, result.Entities[0].ID, result2.Entities[0].ID)
	require.NotEqual(t, graphSearchPublicID("a:b", "c"), graphSearchPublicID("a", "b:c"))
}

func TestGraphSearchRequiresEverySourceInExactDocument(t *testing.T) {
	kb := graphSearchTestKB()
	for name, rows := range map[string][]types.GraphSearchSourceChunk{
		"missing or disabled second source": {graphSearchTestSource("c1", "doc")},
		"wrong document": {
			graphSearchTestSource("c1", "doc"), graphSearchTestSource("c2", "another"),
		},
		"wrong tenant": {
			graphSearchTestSource("c1", "doc"),
			{ID: "c2", KnowledgeID: "doc", TenantID: 8, KnowledgeBaseID: "kb"},
		},
		"wrong KB": {
			graphSearchTestSource("c1", "doc"),
			{ID: "c2", KnowledgeID: "doc", TenantID: 7, KnowledgeBaseID: "other"},
		},
	} {
		t.Run(name, func(t *testing.T) {
			store := &graphSearchStoreStub{candidates: &types.GraphSearchCandidates{Graph: &types.GraphData{
				Node: []*types.GraphNode{
					{
						ID: "n", Name: "Secret", KnowledgeID: "doc", Chunks: []string{"c1", "c2"},
						Attributes: []string{"do not expose"},
					},
				},
				Relation: []*types.GraphRelation{{SourceID: "n", TargetID: "n", Type: "SECRET"}},
			}}}
			result, err := NewGraphSearchService(store, &graphSearchEvidenceStub{rows: rows}, nil, nil).
				Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "Secret"})
			require.NoError(t, err)
			require.Empty(t, result.Entities)
			require.Empty(t, result.Relationships)
			require.Empty(t, result.SourceChunks)
		})
	}
}

func TestGraphSearchAdmissionAndFailures(t *testing.T) {
	kb := graphSearchTestKB()
	for name, ctx := range map[string]context.Context{
		"no grant":       context.Background(),
		"wrong resource": graphSearchTestContext(&types.KnowledgeBase{ID: "other", TenantID: 7}),
		"wrong owner":    graphSearchTestContext(&types.KnowledgeBase{ID: "kb", TenantID: 8}),
		"narrowed key": types.WithTenantAPIKeyScope(graphSearchTestContext(kb),
			types.TenantAPIKeyScope{KnowledgeBaseIDs: types.StringArray{"other"}}),
		"chat-only direct caller": types.WithTenantAPIKeyScope(graphSearchTestContext(kb),
			types.TenantAPIKeyScope{Capabilities: types.StringArray{"chat"}}),
		"ingest-only direct caller": types.WithTenantAPIKeyScope(graphSearchTestContext(kb),
			types.TenantAPIKeyScope{Capabilities: types.StringArray{"ingest"}}),
	} {
		t.Run(name, func(t *testing.T) {
			store, evidence := &graphSearchStoreStub{}, &graphSearchEvidenceStub{}
			result, err := NewGraphSearchService(store, evidence, nil, nil).Search(ctx, kb,
				types.GraphSearchRequest{Query: "Acme"})
			require.Nil(t, result)
			var appErr *apperrors.AppError
			require.ErrorAs(t, err, &appErr)
			require.Equal(t, apperrors.ErrForbidden, appErr.Code)
			require.Zero(t, store.calls+evidence.calls)
		})
	}
	for _, legacyConfigOnly := range []bool{false, true} {
		disabled := *kb
		disabled.IndexingStrategy.GraphEnabled = legacyConfigOnly
		if legacyConfigOnly {
			disabled.ExtractConfig = &types.ExtractConfig{Enabled: false}
		}
		store := &graphSearchStoreStub{}
		_, err := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil).
			Search(graphSearchTestContext(&disabled), &disabled, types.GraphSearchRequest{Query: "Acme"})
		var appErr *apperrors.AppError
		require.ErrorAs(t, err, &appErr)
		require.Equal(t, apperrors.ErrConflict, appErr.Code)
		require.Zero(t, store.calls)
	}
	for _, storeErr := range []error{nil, errors.New("backend password must not be returned")} {
		store := &graphSearchStoreStub{err: storeErr}
		_, err := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil).
			Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "Acme"})
		var appErr *apperrors.AppError
		require.ErrorAs(t, err, &appErr)
		require.Equal(t, apperrors.ErrServiceUnavailable, appErr.Code)
		require.NotContains(t, err.Error(), "password")
	}
	store := &graphSearchStoreStub{candidates: &types.GraphSearchCandidates{Graph: &types.GraphData{
		Node: []*types.GraphNode{{ID: "n", Name: "Acme", KnowledgeID: "doc", Chunks: []string{"c1"}}},
	}}}
	result, err := NewGraphSearchService(store, &graphSearchEvidenceStub{err: errors.New("SQL error")}, nil, nil).
		Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "Acme"})
	require.Nil(t, result, "validation failure must not return partial graph data")
	var appErr *apperrors.AppError
	require.ErrorAs(t, err, &appErr)
	require.Equal(t, apperrors.ErrInternalServer, appErr.Code)
}

func TestGraphSearchBudgetsAndClipping(t *testing.T) {
	kb := graphSearchTestKB()
	graph := &types.GraphData{}
	evidence := &graphSearchEvidenceStub{}
	for i := range 513 {
		chunkID, nodeID := fmt.Sprintf("c%d", i), fmt.Sprintf("n%d", i)
		graph.Node = append(graph.Node, &types.GraphNode{
			ID: nodeID, Name: nodeID,
			KnowledgeID: "doc", Chunks: []string{chunkID, chunkID},
			Attributes: []string{strings.Repeat("中", 1001)},
		})
		evidence.rows = append(evidence.rows, graphSearchTestSource(chunkID, "doc"))
	}
	for i := range 3 {
		graph.Relation = append(graph.Relation, &types.GraphRelation{
			SourceID: "n0", TargetID: "n1", Type: fmt.Sprintf("REL%d", i),
		})
	}
	store := &graphSearchStoreStub{candidates: &types.GraphSearchCandidates{
		Graph: graph, TruncationReasons: []string{"candidate_seeds", "candidate_relations"},
	}}
	result, err := NewGraphSearchService(store, evidence, nil, nil).Search(graphSearchTestContext(kb), kb,
		types.GraphSearchRequest{Query: "n", MaxNodes: 2, MaxSourceChunks: 2, MaxRelations: 1})
	require.NoError(t, err)
	require.Len(t, evidence.ids, types.GraphSearchMaxEvidence)
	require.Len(t, result.Entities, 2)
	require.Len(t, result.SourceChunks, 2)
	require.Len(t, result.Relationships, 1)
	require.True(t, result.Meta.Truncated)
	for _, reason := range []string{
		"candidate_seeds", "candidate_relations", "candidate_source_chunks",
		"max_nodes", "max_relations", "entity_fields",
	} {
		require.Contains(t, result.Meta.TruncationReasons, reason)
	}
	require.Equal(t, 1000, utf8.RuneCountInString(result.Entities[0].Attributes[0]))
	// The chunk limit must never create dangling node/relationship references.
	result, err = NewGraphSearchService(store, evidence, nil, nil).Search(graphSearchTestContext(kb), kb,
		types.GraphSearchRequest{Query: "n", MaxSourceChunks: 1})
	require.NoError(t, err)
	require.Len(t, result.Entities, 1)
	require.Len(t, result.SourceChunks, 1)
	require.Empty(t, result.Relationships)
	require.Contains(t, result.Meta.TruncationReasons, "max_source_chunks")
}

func TestGraphSearchEmptyAndIsolatedEntity(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{candidates: &types.GraphSearchCandidates{Graph: &types.GraphData{}}}
	evidence := &graphSearchEvidenceStub{}
	svc := NewGraphSearchService(store, evidence, nil, nil)
	result, err := svc.Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "none"})
	require.NoError(t, err)
	require.Zero(t, evidence.calls)
	data, err := json.Marshal(result)
	require.NoError(t, err)
	for _, field := range []string{`"entities":[]`, `"relationships":[]`, `"source_chunks":[]`} {
		require.Contains(t, string(data), field)
	}
	store.candidates.Graph.Node = []*types.GraphNode{
		{ID: "isolated", Name: "Isolated", KnowledgeID: "doc", Chunks: []string{"c1"}},
	}
	source := graphSearchTestSource("c1", "doc")
	source.ContentTruncated = true
	evidence.rows = []types.GraphSearchSourceChunk{source}
	result, err = svc.Search(graphSearchTestContext(kb), kb, types.GraphSearchRequest{Query: "Isolated"})
	require.NoError(t, err)
	require.Len(t, result.Entities, 1)
	require.Empty(t, result.Relationships)
	require.Contains(t, result.Meta.TruncationReasons, "source_fields")
}

// ---- #129 entity-graph build-status enrichment ------------------------------

// entityGraphKnowledgeRepoStub answers the KB document listing the enrichment
// uses. The embedded interface is nil, so any method other than the one the
// enrichment calls would panic loudly instead of silently passing.
type entityGraphKnowledgeRepoStub struct {
	interfaces.KnowledgeRepository
	items []*types.Knowledge
	err   error
}

func (r *entityGraphKnowledgeRepoStub) ListKnowledgeByKnowledgeBaseID(
	_ context.Context, _ uint64, _ string,
) ([]*types.Knowledge, error) {
	return r.items, r.err
}

// entityGraphSpanRepoStub answers only GraphExtractStatus, mirroring what the
// real span repository derives from postprocess.graph.chunk% spans.
type entityGraphSpanRepoStub struct {
	repository.KnowledgeSpanRepository
	status map[string]types.GraphExtractAggregate
	err    error
}

func (r *entityGraphSpanRepoStub) GraphExtractStatus(
	_ context.Context, _ []string,
) (map[string]types.GraphExtractAggregate, error) {
	return r.status, r.err
}

func entityGraphDoc(id, title, parseStatus string) *types.Knowledge {
	return &types.Knowledge{ID: id, Title: title, ParseStatus: parseStatus}
}

func TestEntityGraphPreservesSameNameNodesAndIdentity(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{graphData: &types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", KnowledgeID: "doc-1", Name: "张三", Chunks: []string{"c1", "c2"}},
			{ID: "n2", KnowledgeID: "doc-2", Name: "张三", Chunks: []string{"c3"}},
		},
		Relation: []*types.GraphRelation{
			{SourceID: "n1", TargetID: "n2", Node1: "张三", Node2: "张三", Type: "同名"},
		},
		NodeTruncated: true,
	}}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil)

	result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
	require.NoError(t, err)
	require.True(t, result.Truncated)
	require.Len(t, result.Nodes, 2, "same-name entities from different documents must stay distinct")
	require.NotEqual(t, result.Nodes[0].ID, result.Nodes[1].ID)
	require.Equal(t, "doc-1", result.Nodes[0].KnowledgeID)
	require.Equal(t, "doc-2", result.Nodes[1].KnowledgeID)
	require.Equal(t, 2, result.Nodes[0].SourceChunkCount)
	require.Equal(t, 1, result.Nodes[1].SourceChunkCount)
	require.Len(t, result.Relations, 1)
	require.Equal(t, result.Nodes[0].ID, result.Relations[0].SourceID)
	require.Equal(t, result.Nodes[1].ID, result.Relations[0].TargetID)
	require.Equal(t, 1, result.Nodes[0].Degree)
	require.Equal(t, 1, result.Nodes[1].Degree)
}

func TestEntityGraphMergesDuplicatePublicNodesAndRelations(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{graphData: &types.GraphData{
		Node: []*types.GraphNode{
			{ID: "n1", KnowledgeID: "doc-1", Name: "张三", Attributes: []string{"a"}, Chunks: []string{"c1"}},
			{ID: "n2", KnowledgeID: "doc-1", Name: "张三", Attributes: []string{"a", "b"}, Chunks: []string{"c2", "c3"}},
			{ID: "n3", KnowledgeID: "doc-1", Name: "李四", Chunks: []string{"c4"}},
		},
		Relation: []*types.GraphRelation{
			{SourceID: "n1", TargetID: "n3", Node1: "张三", Node2: "李四", Type: "认识"},
			{SourceID: "n2", TargetID: "n3", Node1: "张三", Node2: "李四", Type: "认识"},
		},
	}}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil)

	result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
	require.NoError(t, err)
	require.Len(t, result.Nodes, 2, "rows with the same public identity are one node")
	require.Equal(t, "张三", result.Nodes[0].Name)
	require.Equal(t, []string{"a", "b"}, result.Nodes[0].Attributes)
	require.Equal(t, 2, result.Nodes[0].SourceChunkCount)
	require.Len(t, result.Relations, 1, "duplicate relations are collapsed")
	require.Equal(t, result.Nodes[0].ID, result.Relations[0].SourceID)
	require.Equal(t, result.Nodes[1].ID, result.Relations[0].TargetID)
	require.Equal(t, 1, result.Nodes[0].Degree)
	require.Equal(t, 1, result.Nodes[1].Degree)
}

// TestEntityGraphBuildStatusFailed verifies the core #129 fix: when every
// document's graph extraction terminally failed and the graph is empty, the
// browse view reports build_status=failed with the failed documents and a
// reason, instead of the old silent empty state that looked like "never ran".
func TestEntityGraphBuildStatusFailed(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{} // ListGraph returns nil,nil → empty graph
	kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
		entityGraphDoc("doc-1", "手册.pdf", types.ParseStatusCompleted),
		entityGraphDoc("doc-2", "指南.pdf", types.ParseStatusCompleted),
	}}
	spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
		"doc-1": {Attempt: 1, Failed: 3, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "model ID cannot be empty"},
		"doc-2": {Attempt: 1, Failed: 1, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "context deadline exceeded"},
	}}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)

	result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
	require.NoError(t, err)
	require.Empty(t, result.Nodes)
	require.Equal(t, types.EntityGraphBuildFailed, result.BuildStatus)
	require.Equal(t, 2, result.BuildFailedDocs)
	require.Len(t, result.BuildFailures, 2)
	require.NotEmpty(t, result.BuildReason, "a representative reason must surface for the UI")
	// The failed docs carry an actionable identity + per-doc failure detail.
	require.Equal(t, "doc-1", result.BuildFailures[0].KnowledgeID)
	require.Equal(t, "手册.pdf", result.BuildFailures[0].Title)
	require.Equal(t, 3, result.BuildFailures[0].FailedChunks)
}

// TestEntityGraphBuildStatusPrecedence locks the classification order: an
// in-flight extraction outranks a settled verdict; a non-empty graph is "ready"
// but still rides partial failures; a clean-but-empty run is "empty"; and a KB
// with documents but no graph span at all is "none" (the pre-#129 generic state).
func TestEntityGraphBuildStatusPrecedence(t *testing.T) {
	kb := graphSearchTestKB()

	t.Run("running outranks failed", func(t *testing.T) {
		store := &graphSearchStoreStub{}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
			entityGraphDoc("doc-2", "b.pdf", types.ParseStatusProcessing),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
			"doc-1": {Attempt: 1, Failed: 1, ErrorCode: "E", ErrorMessage: "boom"},
			"doc-2": {Attempt: 1, InFlight: 1},
		}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.Equal(t, types.EntityGraphBuildRunning, result.BuildStatus)
	})

	t.Run("running outranks ready (nodes exist but a doc is still extracting)", func(t *testing.T) {
		// The precedence guard: an in-flight extraction must win over a
		// non-empty graph, because the canvas is still about to change. Without
		// this, a half-built KB would falsely read as settled.
		store := &graphSearchStoreStub{}
		store.graphData = &types.GraphData{Node: []*types.GraphNode{{ID: "p1", Name: "Acme"}}}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
			entityGraphDoc("doc-2", "b.pdf", types.ParseStatusFinalizing),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
			"doc-1": {Attempt: 1, Done: 2},
			"doc-2": {Attempt: 1, InFlight: 1},
		}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.NotEmpty(t, result.Nodes)
		require.Equal(t, types.EntityGraphBuildRunning, result.BuildStatus, "in-flight must outrank a populated graph")
	})

	t.Run("non-empty graph is ready but carries partial failures", func(t *testing.T) {
		store := &graphSearchStoreStub{candidates: nil}
		store.graphData = &types.GraphData{Node: []*types.GraphNode{{ID: "p1", Name: "Acme"}}}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
			entityGraphDoc("doc-2", "b.pdf", types.ParseStatusCompleted),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
			"doc-1": {Attempt: 1, Done: 2},
			"doc-2": {Attempt: 1, Failed: 1, ErrorCode: "E", ErrorMessage: "boom"},
		}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.NotEmpty(t, result.Nodes)
		require.Equal(t, types.EntityGraphBuildReady, result.BuildStatus)
		require.Equal(t, 1, result.BuildFailedDocs, "partial failure must ride along on the success path")
		require.Len(t, result.BuildFailures, 1)
		require.Equal(t, "doc-2", result.BuildFailures[0].KnowledgeID)
	})

	t.Run("clean-but-empty extraction is empty, not failed", func(t *testing.T) {
		store := &graphSearchStoreStub{}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
			"doc-1": {Attempt: 1, Done: 3},
		}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.Equal(t, types.EntityGraphBuildEmpty, result.BuildStatus)
		require.Zero(t, result.BuildFailedDocs)
	})

	t.Run("empty graph with a clean doc AND a failed doc is failed, not empty", func(t *testing.T) {
		// The decisive case: one document extracted cleanly (but yielded no
		// entities, e.g. the model declined its chunks) while another
		// terminally failed. The graph is empty, so nothing actually produced
		// entities — the real, actionable failure must win over the benign
		// "empty" state, otherwise the user is told to fiddle with config while
		// a hard error sits unaddressed.
		store := &graphSearchStoreStub{}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "clean.pdf", types.ParseStatusCompleted),
			entityGraphDoc("doc-2", "broken.pdf", types.ParseStatusCompleted),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{
			"doc-1": {Attempt: 1, Done: 2},
			"doc-2": {Attempt: 1, Failed: 1, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "model ID cannot be empty"},
		}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.Empty(t, result.Nodes)
		require.Equal(t, types.EntityGraphBuildFailed, result.BuildStatus,
			"a terminal failure on an empty graph must not be downgraded to empty")
		require.Equal(t, 1, result.BuildFailedDocs)
		require.Len(t, result.BuildFailures, 1)
		require.Equal(t, "doc-2", result.BuildFailures[0].KnowledgeID)
	})

	t.Run("documents but no graph span is none", func(t *testing.T) {
		store := &graphSearchStoreStub{}
		kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
			entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
		}}
		spanRepo := &entityGraphSpanRepoStub{status: map[string]types.GraphExtractAggregate{}}
		svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)
		result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
		require.NoError(t, err)
		require.Equal(t, types.EntityGraphBuildNone, result.BuildStatus)
	})
}

// TestEntityGraphBuildStatusBestEffort proves the enrichment can never break
// the browse view: a failing span query (or knowledge query) leaves the graph
// intact and merely omits/refines the status rather than returning an error.
func TestEntityGraphBuildStatusBestEffort(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{}
	store.graphData = &types.GraphData{Node: []*types.GraphNode{{ID: "p1", Name: "Acme"}}}
	kRepo := &entityGraphKnowledgeRepoStub{items: []*types.Knowledge{
		entityGraphDoc("doc-1", "a.pdf", types.ParseStatusCompleted),
	}}
	spanRepo := &entityGraphSpanRepoStub{err: errors.New("span db down")}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, kRepo, spanRepo)

	result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
	require.NoError(t, err, "enrichment failure must not fail the browse view")
	require.NotEmpty(t, result.Nodes, "the graph still renders")
	require.Equal(t, types.EntityGraphBuildReady, result.BuildStatus, "non-empty graph falls back to ready")
}

// TestEntityGraphBuildStatusNoWiring guards the back-compat path: with nil
// repos (old tests, deployments without span tracing) the status stays empty
// so the frontend renders its generic empty state, exactly as before #129.
func TestEntityGraphBuildStatusNoWiring(t *testing.T) {
	kb := graphSearchTestKB()
	store := &graphSearchStoreStub{}
	svc := NewGraphSearchService(store, &graphSearchEvidenceStub{}, nil, nil)
	result, err := svc.EntityGraph(graphSearchTestContext(kb), kb, 300)
	require.NoError(t, err)
	require.Empty(t, result.BuildStatus, "nil wiring must leave status unset (pre-#129 behaviour)")
}

// TestBoundRunes verifies the derived-reason truncation cannot bloat the browse
// response with a long model/stack error.
func TestBoundRunes(t *testing.T) {
	require.Equal(t, "abc", boundRunes("abc", 10))
	require.Equal(t, "ab…", boundRunes("abcdef", 2))
	require.Equal(t, "日本語…", boundRunes("日本語テスト", 3), "must count runes, not bytes")
	require.Equal(t, "full", boundRunes("full", 0), "n<=0 means no cap")
}
