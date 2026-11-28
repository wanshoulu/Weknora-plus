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

// EntityGraphResult is the bounded read-only browse view of a KB's whole
// extracted entity graph, used by the native graph tab (graph KBs in
// native build mode). Nodes are keyed by unique entity name.
type EntityGraphResult struct {
	KnowledgeBaseID string                `json:"knowledge_base_id"`
	Nodes           []EntityGraphNode     `json:"nodes"`
	Relations       []EntityGraphRelation `json:"relations"`
	Truncated       bool                  `json:"truncated"`
}

// EntityGraphNode is one extracted entity in the browse view.
type EntityGraphNode struct {
	Name string `json:"name"`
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
	Source string `json:"source"`
	Target string `json:"target"`
	Type   string `json:"type"`
}
