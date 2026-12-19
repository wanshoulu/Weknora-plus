package types

// ChunkContext represents chunk content with surrounding context
type ChunkContext struct {
	ChunkID     string `json:"chunk_id"`
	Content     string `json:"content"`
	PrevContent string `json:"prev_content,omitempty"` // Previous chunk content for context
	NextContent string `json:"next_content,omitempty"` // Next chunk content for context
}

// PromptTemplateStructured represents the prompt template structured
type PromptTemplateStructured struct {
	Description string      `json:"description"`
	Tags        []string    `json:"tags"`
	Examples    []GraphData `json:"examples"`
}

type GraphNode struct {
	Name       string   `json:"name,omitempty"`
	Chunks     []string `json:"chunks,omitempty"`
	Attributes []string `json:"attributes,omitempty"`
	// Retrieval identities are local to the graph query, not extraction configuration.
	ID          string `json:"-" yaml:"-"`
	KnowledgeID string `json:"-" yaml:"-"`
}

// GraphRelation represents the relation of the graph
type GraphRelation struct {
	Node1 string `json:"node1,omitempty"`
	Node2 string `json:"node2,omitempty"`
	Type  string `json:"type,omitempty"`
	// Names are for display; these identities link to the actual document instances.
	ID       string `json:"-" yaml:"-"`
	SourceID string `json:"-" yaml:"-"`
	TargetID string `json:"-" yaml:"-"`
}

type GraphData struct {
	Text     string           `json:"text,omitempty"`
	Node     []*GraphNode     `json:"node,omitempty"`
	Relation []*GraphRelation `json:"relation,omitempty"`

	// Read-path completeness markers. They are deliberately not serialized:
	// extraction prompts/imports must not be able to forge truncation state.
	NodeTruncated      bool `json:"-" yaml:"-"`
	RelationTruncated  bool `json:"-" yaml:"-"`
	BackendUnavailable bool `json:"-" yaml:"-"`
}

// NameSpace represents the name space of the knowledge base and knowledge
type NameSpace struct {
	KnowledgeBase string `json:"knowledge_base"`
	Knowledge     string `json:"knowledge"`
}

// Labels returns the labels of the name space
func (n NameSpace) Labels() []string {
	res := make([]string, 0)
	if n.KnowledgeBase != "" {
		res = append(res, n.KnowledgeBase)
	}
	if n.Knowledge != "" {
		res = append(res, n.Knowledge)
	}
	return res
}

// EntityGraphMaxNodes caps the native entity-graph browse view served to the
// frontend; larger graphs come back truncated and the UI says so.
const EntityGraphMaxNodes = 300

// EntityGraphBuildFailureLimit caps how many failed documents the browse view
// carries; BuildFailedDocs still reports the true total so the UI can say
// "N more" instead of silently dropping them.
const EntityGraphBuildFailureLimit = 10

// Build statuses for EntityGraphResult.BuildStatus. All of them are derived on
// read from processing spans plus document parse states — nothing is stored,
// so a KB that failed extraction last month becomes visible the moment this
// ships. The point of the whole set is that an empty canvas is ambiguous:
// "extraction never ran", "still running" and "ran and terminally failed" all
// look identical without it.
const (
	// EntityGraphBuildNone — no document produced any graph-extraction span.
	EntityGraphBuildNone = "none"
	// EntityGraphBuildRunning — extraction (or the parse feeding it) is in flight.
	EntityGraphBuildRunning = "running"
	// EntityGraphBuildFailed — every chunk of at least one document failed on its
	// latest attempt and the graph is still empty.
	EntityGraphBuildFailed = "failed"
	// EntityGraphBuildEmpty — extraction completed without error but produced no
	// entity at all (or was intentionally skipped by configuration).
	EntityGraphBuildEmpty = "empty"
	// EntityGraphBuildReady — the graph has nodes to browse.
	EntityGraphBuildReady = "ready"
)

// EntityGraphResult is the bounded read-only browse view of a KB's whole
// extracted entity graph, used by the native graph tab (graph KBs in
// native build mode). Nodes are keyed by unique entity name.
type EntityGraphResult struct {
	KnowledgeBaseID string                `json:"knowledge_base_id"`
	Nodes           []EntityGraphNode     `json:"nodes"`
	Relations       []EntityGraphRelation `json:"relations"`
	Truncated       bool                  `json:"truncated"`
	// BuildStatus tells an empty canvas apart from a failed one. Empty for
	// callers whose wiring cannot derive it, so old clients keep the generic
	// empty state. Derived, never stored.
	BuildStatus string `json:"build_status,omitempty"`
	// BuildReason is the representative failure detail behind BuildStatusFailed
	// (bounded; may be technical, the UI shows it verbatim as diagnostics).
	BuildReason string `json:"build_reason,omitempty"`
	// BuildFailedDocs is the total number of documents whose latest extraction
	// attempt terminally failed; BuildFailures lists at most
	// EntityGraphBuildFailureLimit of them. Populated even when the graph is
	// non-empty, because a partially extracted KB silently looks complete.
	BuildFailedDocs int `json:"build_failed_docs,omitempty"`
	// BuildFailures names the failed documents so the user can act (re-parse)
	// instead of guessing which upload went wrong.
	BuildFailures []EntityGraphBuildFailure `json:"build_failures,omitempty"`
}

// EntityGraphBuildFailure is one document whose graph extraction terminally
// failed on its latest attempt.
type EntityGraphBuildFailure struct {
	KnowledgeID string `json:"knowledge_id"`
	// Title falls back to the file name when the document has no title.
	Title string `json:"title"`
	// ErrorCode is the span's stable code (e.g. GRAPH_EXTRACT_FAILED).
	ErrorCode string `json:"error_code,omitempty"`
	// Reason is the bounded human-readable detail behind the failure.
	Reason string `json:"reason,omitempty"`
	// FailedChunks is how many chunk extractions failed in that attempt.
	FailedChunks int `json:"failed_chunks"`
}

// EntityGraphNode is one extracted entity in the browse view.
type EntityGraphNode struct {
	// ID is the public, stable identity of this node within the knowledge
	// base. Unlike Name it stays unique when two documents mention the same
	// entity name.
	ID          string `json:"id"`
	KnowledgeID string `json:"knowledge_id,omitempty"`
	Name        string `json:"name"`
	// Attributes carries the entity type labels produced by extraction
	// (the LLM few-shot "Tags"), e.g. ["person"].
	Attributes []string `json:"attributes"`
	// SourceChunkCount is how many document chunks mention this entity.
	SourceChunkCount int `json:"source_chunk_count"`
	// Degree is the relation count touching this node (in-view only).
	Degree int `json:"degree"`
}

// EntityGraphRelation is one extracted relation between two in-view nodes.
type EntityGraphRelation struct {
	// SourceID and TargetID reference EntityGraphNode.ID. Source and Target
	// remain as display names for older clients.
	SourceID string `json:"source_id"`
	TargetID string `json:"target_id"`
	Source   string `json:"source"`
	Target   string `json:"target"`
	Type     string `json:"type"`
}
