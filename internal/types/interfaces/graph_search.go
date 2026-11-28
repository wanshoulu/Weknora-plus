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

// GraphSearchService requires an exact KB grant before any graph/database read.
type GraphSearchService interface {
	Search(context.Context, *types.KnowledgeBase, types.GraphSearchRequest) (*types.GraphSearchResult, error)
	// EntityGraph returns a bounded read-only browse view of the KB's whole
	// extracted entity graph (native build mode); no seed query, no chunk
	// provenance validation.
	EntityGraph(context.Context, *types.KnowledgeBase, int) (*types.EntityGraphResult, error)
}
