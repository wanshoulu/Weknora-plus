package interfaces

import (
	"context"

	"github.com/Tencent/WeKnora/internal/types"
)

// GraphSearchRepository is separate from the agent retrieval contract: the
// public API needs isolated entities, bounded fields and explicit cap metadata.
type GraphSearchRepository interface {
	SearchGraph(context.Context, types.NameSpace, string) (*types.GraphSearchCandidates, error)
	// ListGraph returns a bounded read-only view of every entity and relation
	// in one KB namespace, for native entity-graph browsing.
	ListGraph(context.Context, types.NameSpace, int) (*types.GraphData, error)
}

// GraphSearchEvidenceRepository reads validated, bounded source content.
type GraphSearchEvidenceRepository interface {
	// GetGraphSourceChunks joins live chunks/documents in exactly one owner
	// tenant and KB, projecting bounded text in the same SQL read as validation.
	GetGraphSourceChunks(context.Context, uint64, string, []string) ([]types.GraphSearchSourceChunk, error)
}

// GraphBuilderGraphLoader loads a schema/template graph-builder asset as the
// same GraphData shape used by native graph queries. Implementations must be
// read-only and must return an empty GraphData (not an error) when the asset
// has not been built yet.
type GraphBuilderGraphLoader interface {
	LoadGraph(context.Context, string) (*types.GraphData, error)
}

// GraphSearchService requires an exact KB grant before any graph/database read.
type GraphSearchService interface {
	Search(context.Context, *types.KnowledgeBase, types.GraphSearchRequest) (*types.GraphSearchResult, error)
	// EntityGraph returns a bounded read-only browse view of the KB's whole
	// extracted entity graph (native build mode); no seed query, no chunk
	// provenance validation.
	EntityGraph(context.Context, *types.KnowledgeBase, int) (*types.EntityGraphResult, error)
	// Neighbors returns the bounded neighborhood of one entity in the KB's
	// native entity graph, computed over a bounded graph snapshot.
	Neighbors(context.Context, *types.KnowledgeBase, types.GraphNeighborsRequest) (*types.GraphNeighborsResult, error)
	// ShortestPath returns the shortest path between two entities in the KB's
	// native entity graph, computed over a bounded graph snapshot.
	ShortestPath(context.Context, *types.KnowledgeBase, types.GraphPathRequest) (*types.GraphPathResult, error)
	// Analytics returns bounded degree, PageRank, relation-type and community
	// statistics for the KB's native entity graph.
	Analytics(context.Context, *types.KnowledgeBase, types.GraphAnalyticsRequest) (*types.GraphAnalyticsResult, error)
}
