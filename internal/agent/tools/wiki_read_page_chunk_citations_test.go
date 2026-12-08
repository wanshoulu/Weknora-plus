package tools

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/stretchr/testify/require"
)

// The bug these tests guard: a wiki page stores the exact source chunks it was
// distilled from in ChunkRefs, but wiki_read_page rendered only its SourceRefs —
// a <source knowledge_id> document handle, which the citation protocol forbids
// the model from citing. An answer drawn purely from reading a wiki page
// therefore had nothing citable and rendered zero reference cards, even though
// the provenance was sitting in the database.

// wikiCitationChunkRepo serves ListChunkEvidenceByIDOnly from a fixed set and
// records the ids it was asked for. It mirrors the real repository contract:
// unknown ids are simply absent from the result, while disabled chunks ARE
// returned with IsEnabled=false for the caller to filter.
type wikiCitationChunkRepo struct {
	interfaces.ChunkRepository
	chunks   map[string]*types.Chunk
	listErr  error
	requests [][]string
}

func (r *wikiCitationChunkRepo) ListChunkEvidenceByIDOnly(
	_ context.Context, ids []string,
) ([]*types.Chunk, error) {
	r.requests = append(r.requests, append([]string(nil), ids...))
	if r.listErr != nil {
		return nil, r.listErr
	}
	var out []*types.Chunk
	for _, id := range ids {
		if c, ok := r.chunks[id]; ok {
			out = append(out, c)
		}
	}
	return out, nil
}

// wikiCitationTestPage builds a page carrying both document-level and
// chunk-level provenance, the shape the ingest pipeline actually writes.
func wikiCitationTestPage(kbID, slug string, chunkRefs ...string) *types.WikiPage {
	page := newTestWikiPage(kbID, slug)
	page.Summary = "summary of " + slug
	page.SourceRefs = types.StringArray{"doc-1|长尾巴的猫.docx"}
	page.ChunkRefs = types.StringArray(chunkRefs)
	return page
}

func wikiCitationChunk(id, knowledgeID, kbID string, enabled bool) *types.Chunk {
	return &types.Chunk{
		ID:              id,
		KnowledgeID:     knowledgeID,
		KnowledgeBaseID: kbID,
		IsEnabled:       enabled,
	}
}

func newWikiCitationTool(
	page *types.WikiPage,
	repo *wikiCitationChunkRepo,
	docs map[string]*types.Knowledge,
) (*wikiReadPageTool, *mapKnowledgeService) {
	service := &fakeWikiPageService{
		pages: map[string]*types.WikiPage{wikiPageKey(page.KnowledgeBaseID, page.Slug): page},
	}
	knowledge := &mapKnowledgeService{docs: docs}
	tool := NewWikiReadPageTool(
		service, knowledge,
		NewWikiScopesFromKBIDs([]string{page.KnowledgeBaseID}), NewWikiRouteResolver(),
	).WithChunkRepository(repo)
	return tool, knowledge
}

// A page with chunk provenance must hand the model a citable chunk tag, not just
// the uncitable document handle it used to emit.
func TestWikiReadPageRendersChunkRefsAsCitableTags(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-1", true),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", KnowledgeBaseID: "kb-1", Title: "长尾巴的猫.docx"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Contains(t, output,
		`<kb doc="长尾巴的猫.docx" chunk_id="chunk-1" kb_id="kb-1" />`,
		"the page's chunk provenance must reach the model as a canonical citation tag")
	// The document-level ref is kept: it is what the wiki UI links from, and
	// dropping it would regress page provenance display.
	require.Contains(t, output, `<source knowledge_id="doc-1">长尾巴的猫.docx</source>`)
	// Both live inside the <sources> block the model is told to cite from.
	sources := output[strings.Index(output, "<sources>"):strings.Index(output, "</sources>")]
	require.Contains(t, sources, `chunk_id="chunk-1"`)
}

// Baseline for the mutation check: with no chunk repository wired in, the tool
// must keep its exact historical output. This is the state that produced zero
// citation cards, so if the assembly points ever lose the WithChunkRepository
// call the fix silently reverts to it.
func TestWikiReadPageWithoutChunkRepositoryKeepsHistoricalOutput(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	service := &fakeWikiPageService{
		pages: map[string]*types.WikiPage{wikiPageKey("kb-1", page.Slug): page},
	}
	tool := NewWikiReadPageTool(
		service, nil, NewWikiScopesFromKBIDs([]string{"kb-1"}), NewWikiRouteResolver(),
	)

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.NotContains(t, output, "<kb ", "no citable tag may appear without a repository")
	require.Contains(t, output, `<source knowledge_id="doc-1">`)
	require.Contains(t, output, page.Content)
}

// A page with no ChunkRefs must not trigger a chunk query at all.
func TestWikiReadPageWithoutChunkRefsQueriesNothing(t *testing.T) {
	page := newTestWikiPage("kb-1", "concept/plain")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{}}
	tool, _ := newWikiCitationTool(page, repo, nil)

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Empty(t, repo.requests, "no ChunkRefs means no evidence lookup")
	require.NotContains(t, output, "<kb ")
}

// The real repository returns disabled chunks; rendering one would let the model
// cite evidence an operator deliberately switched off.
func TestWikiReadPageSkipsDisabledChunks(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-live", "chunk-off")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-live": wikiCitationChunk("chunk-live", "doc-1", "kb-1", true),
		"chunk-off":  wikiCitationChunk("chunk-off", "doc-1", "kb-1", false),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", Title: "长尾巴的猫.docx"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Equal(t, 1, strings.Count(output, "<kb "), "only the enabled chunk is citable")
	require.Contains(t, output, `chunk_id="chunk-live"`)
	require.NotContains(t, output, "chunk-off")
}

// A repeated ChunkRef would otherwise render the same citation twice and spend
// the model's attention on a duplicate.
func TestWikiReadPageDedupesRepeatedChunkRefs(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1", "chunk-1", "")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-1", true),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", Title: "长尾巴的猫.docx"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Equal(t, 1, strings.Count(output, "<kb "), "a duplicate ref renders one citation")
	// The empty entry must be filtered before the query, not sent as an id.
	require.Equal(t, []string{"chunk-1"}, repo.requests[0])
}

// Several chunks from one document cost a single knowledge lookup, so a page
// citing a long source cannot fan out into one query per chunk.
func TestWikiReadPageCachesDocumentTitleAcrossChunks(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1", "chunk-2")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-1", true),
		"chunk-2": wikiCitationChunk("chunk-2", "doc-1", "kb-1", true),
	}}
	tool, knowledge := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", Title: "长尾巴的猫.docx"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Equal(t, 2, strings.Count(output, "<kb "))
	require.Equal(t, 1, knowledge.lookups, "one document title lookup per document, not per chunk")
}

// A knowledge row with no Title still yields a usable citation label.
func TestWikiReadPageFallsBackToFileNameForTitle(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-1", true),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", FileName: "fallback.pdf"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Contains(t, output, `doc="fallback.pdf"`)
}

// Provenance is a convenience, never a precondition: if the evidence lookup
// fails the page must still be readable, because losing the citation is far
// better than losing the answer.
func TestWikiReadPageSurvivesChunkResolutionFailure(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	repo := &wikiCitationChunkRepo{listErr: errors.New("db unavailable")}
	tool, _ := newWikiCitationTool(page, repo, nil)

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Contains(t, output, page.Content, "the page body survives a provenance failure")
	require.Contains(t, output, `<source knowledge_id="doc-1">`)
	require.NotContains(t, output, "<kb ")
	require.NotContains(t, output, "db unavailable", "internal errors are logged, not shown to the model")
}

// A title containing markup must not be able to break out of the attribute and
// forge a second citation tag; the escaping is what keeps the tag well-formed
// for the registry's scanner.
func TestWikiReadPageEscapesTitleInCitationTag(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-1", true),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", Title: `A"B&C<d>.docx`},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Equal(t, 1, strings.Count(output, "<kb "), "an escaped title cannot open a second tag")
	require.Contains(t, output, `doc="A&#34;B&amp;C&lt;d&gt;.docx"`)
	require.NotContains(t, output, `doc="A"B`)
}

// The chunk's own knowledge base wins over the page's, so a page that cites a
// chunk ingested elsewhere still points the frontend at the right library.
func TestWikiReadPagePrefersChunkKnowledgeBaseID(t *testing.T) {
	page := wikiCitationTestPage("kb-1", "concept/cat", "chunk-1")
	repo := &wikiCitationChunkRepo{chunks: map[string]*types.Chunk{
		"chunk-1": wikiCitationChunk("chunk-1", "doc-1", "kb-other", true),
	}}
	tool, _ := newWikiCitationTool(page, repo, map[string]*types.Knowledge{
		"doc-1": {ID: "doc-1", Title: "长尾巴的猫.docx"},
	})

	output := readPageOutput(t, context.Background(), tool, []string{page.Slug}).Output

	require.Contains(t, output, `kb_id="kb-other"`)
}
