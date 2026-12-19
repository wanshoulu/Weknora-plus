package types

import (
	"fmt"
	"strings"
	"unicode/utf8"
)

// Bounds for the read-only native graph query API. The snapshot is intentionally
// bounded so a single request can never scan an unbounded graph.
const (
	GraphQuerySnapshotMaxNodes        = 2000
	GraphQueryNeighborsDefaultLimit   = 50
	GraphQueryNeighborsMaxLimit       = 200
	GraphQueryNeighborsDefaultDepth   = 1
	GraphQueryNeighborsMaxDepth       = 3
	GraphQueryPathDefaultMaxDepth     = 3
	GraphQueryPathMaxDepth            = 5
	GraphQueryAnalyticsDefaultTopN    = 10
	GraphQueryAnalyticsMaxTopN        = 50
	GraphQueryAnalyticsMaxCommunities = 20
	GraphQueryCommunityNodeLimit      = 10
	GraphQueryMaxResultRelations      = 1000
)

// GraphNeighborsRequest asks for the bounded neighborhood of one entity.
type GraphNeighborsRequest struct {
	Name        string `json:"name"`
	KnowledgeID string `json:"knowledge_id,omitempty"`
	Depth       int    `json:"depth"`
	Limit       int    `json:"limit"`
}

// Normalize validates and fills defaults for direct service and HTTP callers.
func (r *GraphNeighborsRequest) Normalize() error {
	r.Name = strings.TrimSpace(r.Name)
	if r.Name == "" || !utf8.ValidString(r.Name) || utf8.RuneCountInString(r.Name) > GraphSearchMaxNameRunes {
		return fmt.Errorf("name must contain 1 to %d characters", GraphSearchMaxNameRunes)
	}
	r.KnowledgeID = strings.TrimSpace(r.KnowledgeID)
	if r.KnowledgeID != "" &&
		(!utf8.ValidString(r.KnowledgeID) || utf8.RuneCountInString(r.KnowledgeID) > 128) {
		return fmt.Errorf("knowledge_id must contain at most 128 characters")
	}
	if r.Depth < 0 || r.Depth > GraphQueryNeighborsMaxDepth {
		return fmt.Errorf("depth must be between 1 and %d, or 0 for the default", GraphQueryNeighborsMaxDepth)
	}
	if r.Depth == 0 {
		r.Depth = GraphQueryNeighborsDefaultDepth
	}
	if r.Limit < 0 || r.Limit > GraphQueryNeighborsMaxLimit {
		return fmt.Errorf("limit must be between 1 and %d, or 0 for the default", GraphQueryNeighborsMaxLimit)
	}
	if r.Limit == 0 {
		r.Limit = GraphQueryNeighborsDefaultLimit
	}
	return nil
}

// GraphPathRequest asks for a shortest path between two entities.
type GraphPathRequest struct {
	Source            string `json:"source"`
	Target            string `json:"target"`
	SourceKnowledgeID string `json:"source_knowledge_id,omitempty"`
	TargetKnowledgeID string `json:"target_knowledge_id,omitempty"`
	MaxDepth          int    `json:"max_depth"`
}

// Normalize validates and fills defaults for direct service and HTTP callers.
func (r *GraphPathRequest) Normalize() error {
	r.Source = strings.TrimSpace(r.Source)
	r.Target = strings.TrimSpace(r.Target)
	r.SourceKnowledgeID = strings.TrimSpace(r.SourceKnowledgeID)
	r.TargetKnowledgeID = strings.TrimSpace(r.TargetKnowledgeID)
	for field, value := range map[string]string{"source": r.Source, "target": r.Target} {
		if value == "" || !utf8.ValidString(value) || utf8.RuneCountInString(value) > GraphSearchMaxNameRunes {
			return fmt.Errorf("%s must contain 1 to %d characters", field, GraphSearchMaxNameRunes)
		}
	}
	for field, value := range map[string]string{
		"source_knowledge_id": r.SourceKnowledgeID,
		"target_knowledge_id": r.TargetKnowledgeID,
	} {
		if value != "" && (!utf8.ValidString(value) || utf8.RuneCountInString(value) > 128) {
			return fmt.Errorf("%s must contain at most 128 characters", field)
		}
	}
	if r.MaxDepth < 0 || r.MaxDepth > GraphQueryPathMaxDepth {
		return fmt.Errorf("max_depth must be between 1 and %d, or 0 for the default", GraphQueryPathMaxDepth)
	}
	if r.MaxDepth == 0 {
		r.MaxDepth = GraphQueryPathDefaultMaxDepth
	}
	return nil
}

// GraphAnalyticsRequest asks for bounded graph statistics.
type GraphAnalyticsRequest struct {
	TopN int `json:"top_n"`
}

// Normalize validates and fills defaults for direct service and HTTP callers.
func (r *GraphAnalyticsRequest) Normalize() error {
	if r.TopN < 0 || r.TopN > GraphQueryAnalyticsMaxTopN {
		return fmt.Errorf("top_n must be between 1 and %d, or 0 for the default", GraphQueryAnalyticsMaxTopN)
	}
	if r.TopN == 0 {
		r.TopN = GraphQueryAnalyticsDefaultTopN
	}
	return nil
}

// GraphQueryNode is the public, bounded view of one native graph entity.
type GraphQueryNode struct {
	ID          string   `json:"id"`
	Name        string   `json:"name"`
	KnowledgeID string   `json:"knowledge_id,omitempty"`
	Attributes  []string `json:"attributes"`
	Degree      int      `json:"degree"`
}

// GraphQueryRelation is the public view of one directed relation.
type GraphQueryRelation struct {
	ID       string `json:"id"`
	SourceID string `json:"source_id"`
	TargetID string `json:"target_id"`
	Source   string `json:"source"`
	Target   string `json:"target"`
	Type     string `json:"type"`
}

// GraphNeighborsResult is the bounded neighborhood around one entity.
type GraphNeighborsResult struct {
	KnowledgeBaseID string               `json:"knowledge_base_id"`
	Name            string               `json:"name"`
	Found           bool                 `json:"found"`
	Depth           int                  `json:"depth"`
	Nodes           []GraphQueryNode     `json:"nodes"`
	Relations       []GraphQueryRelation `json:"relations"`
	Truncated       bool                 `json:"truncated"`
}

// GraphPathResult is the shortest path between two entities.
type GraphPathResult struct {
	KnowledgeBaseID string `json:"knowledge_base_id"`
	Source          string `json:"source"`
	Target          string `json:"target"`
	Found           bool   `json:"found"`
	Truncated       bool   `json:"truncated"`
	MaxDepth        int    `json:"max_depth"`
	// Reason explains a not-found result: source_not_found, target_not_found,
	// depth_exceeded, disconnected, or snapshot_truncated.
	Reason    string               `json:"reason,omitempty"`
	Nodes     []GraphQueryNode     `json:"nodes"`
	Relations []GraphQueryRelation `json:"relations"`
}

// GraphTypeCount is a relation-type histogram row.
type GraphTypeCount struct {
	Type  string `json:"type"`
	Count int    `json:"count"`
}

// GraphCommunity is one label-propagation community summary.
type GraphCommunity struct {
	ID    int      `json:"id"`
	Size  int      `json:"size"`
	Nodes []string `json:"nodes"`
	// NodeIDs is aligned with Nodes and carries the public IDs used by the
	// bounded graph query APIs, so duplicate entity names can still be focused
	// unambiguously in the browser.
	NodeIDs       []string         `json:"node_ids"`
	RelationCount int              `json:"relation_count"`
	RelationTypes []GraphTypeCount `json:"relation_types"`
}

// GraphRankItem is one node ranking row.
type GraphRankItem struct {
	ID          string  `json:"id,omitempty"`
	Name        string  `json:"name"`
	KnowledgeID string  `json:"knowledge_id,omitempty"`
	Score       float64 `json:"score"`
	Degree      int     `json:"degree"`
}

// GraphAnalyticsResult reports bounded graph statistics computed over a snapshot.
type GraphAnalyticsResult struct {
	KnowledgeBaseID string                    `json:"knowledge_base_id"`
	NodeCount       int                       `json:"node_count"`
	RelationCount   int                       `json:"relation_count"`
	AverageDegree   float64                   `json:"average_degree"`
	SnapshotLimit   int                       `json:"snapshot_limit"`
	Truncated       bool                      `json:"truncated"`
	BuildStatus     string                    `json:"build_status,omitempty"`
	BuildReason     string                    `json:"build_reason,omitempty"`
	BuildFailedDocs int                       `json:"build_failed_docs,omitempty"`
	BuildFailures   []EntityGraphBuildFailure `json:"build_failures,omitempty"`
	CommunityCount  int                       `json:"community_count"`
	CommunityLimit  int                       `json:"community_limit"`
	Communities     []GraphCommunity          `json:"communities"`
	TopDegree       []GraphRankItem           `json:"top_degree"`
	TopPageRank     []GraphRankItem           `json:"top_pagerank"`
	RelationTypes   []GraphTypeCount          `json:"relation_types"`
}
