package tools

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
)

// Guards for #wiki-refs: the agent wiki tools must surface the pages they
// returned as KnowledgeRefs so finalize's references event and the persisted
// knowledge_references include wiki evidence (same contract as
// search_knowledge / query_knowledge_graph).

func wikiRefIDs(refs []*types.SearchResult) []string {
	ids := make([]string, 0, len(refs))
	for _, r := range refs {
		if r != nil {
			ids = append(ids, r.ID)
		}
	}
	return ids
}

func TestWikiSearchCarriesKnowledgeRefs(t *testing.T) {
	service := &fakeWikiPageService{
		searchResults: map[string][]*types.WikiPage{
			"kb-1": {
				{KnowledgeBaseID: "kb-1", Slug: "alpha", Title: "Alpha", Content: "engine specs", PageType: "concept"},
				{KnowledgeBaseID: "kb-1", Slug: "beta", Title: "Beta", Content: "engine history", PageType: "entity"},
			},
		},
	}
	tool := NewWikiSearchTool(service, nil, NewWikiScopesFromKBIDs([]string{"kb-1"}), NewWikiRouteResolver())
	args, _ := json.Marshal(map[string]any{"query": "engine", "limit": 5})
	res, err := tool.Execute(context.Background(), args)
	if err != nil || res == nil || !res.Success {
		t.Fatalf("Execute: res=%+v err=%v", res, err)
	}
	refs := res.KnowledgeRefs
	if len(refs) != 2 {
		t.Fatalf("want 2 refs, got %d", len(refs))
	}
	ids := wikiRefIDs(refs)
	want := map[string]bool{
		"wiki:kb-1:alpha": true,
		"wiki:kb-1:beta":  true,
	}
	for _, id := range ids {
		if !want[id] {
			t.Fatalf("unexpected ref id %q (ids=%v)", id, ids)
		}
	}
	for _, r := range refs {
		if r.ChunkType != string(types.ChunkTypeWikiPage) {
			t.Fatalf("ref %s chunk_type=%q, want wiki_page", r.ID, r.ChunkType)
		}
		if r.KnowledgeTitle == "" {
			t.Fatalf("ref %s missing title", r.ID)
		}
	}
}

func TestWikiSearchRefsDedupAcrossQueries(t *testing.T) {
	service := &fakeWikiPageService{
		searchResults: map[string][]*types.WikiPage{
			"kb-1": {
				{KnowledgeBaseID: "kb-1", Slug: "alpha", Title: "Alpha", Content: "engine", PageType: "concept"},
			},
		},
	}
	tool := NewWikiSearchTool(service, nil, NewWikiScopesFromKBIDs([]string{"kb-1"}), NewWikiRouteResolver())
	// Same page hit by two queries in one call must yield one ref.
	args, _ := json.Marshal(map[string]any{"query": "engine", "limit": 5})
	res, err := tool.Execute(context.Background(), args)
	if err != nil || res == nil || !res.Success {
		t.Fatalf("Execute: res=%+v err=%v", res, err)
	}
	// Single query single hit — sanity, dedup covered by unit-level check below.
	if len(res.KnowledgeRefs) != 1 {
		t.Fatalf("want 1 ref, got %d", len(res.KnowledgeRefs))
	}
}

func TestWikiKnowledgeRefsDedupsAndTruncates(t *testing.T) {
	long := strings.Repeat("字", wikiRefContentMaxRunes + 500)
	pages := []pendingWikiPage{
		{page: &types.WikiPage{KnowledgeBaseID: "kb-1", Slug: "dup", Title: "Dup", Content: "x"}, kbID: "kb-1", body: "x"},
		{page: &types.WikiPage{KnowledgeBaseID: "kb-1", Slug: "dup", Title: "Dup", Content: "x"}, kbID: "kb-1", body: "x"},
		{page: &types.WikiPage{KnowledgeBaseID: "kb-1", Slug: "long", Title: "Long", Content: long}, kbID: "kb-1", body: long},
		{page: nil, kbID: "kb-1"},
		{page: &types.WikiPage{Slug: "nokb", Title: "NoKB"}, kbID: ""},
	}
	refs := wikiKnowledgeRefs(pages)
	if len(refs) != 2 {
		t.Fatalf("want 2 refs after dedup+skip, got %d", len(refs))
	}
	if refs[0].ID != "wiki:kb-1:dup" || refs[1].ID != "wiki:kb-1:long" {
		t.Fatalf("ids=%v", wikiRefIDs(refs))
	}
	if got := len([]rune(refs[1].Content)); got > wikiRefContentMaxRunes+3 { // +3 for the "..." suffix
		t.Fatalf("content not truncated: %d runes", got)
	}
	if !strings.HasSuffix(refs[1].Content, "...") {
		t.Fatalf("truncated content missing ellipsis marker")
	}
}

func TestWikiReadPageCarriesKnowledgeRefs(t *testing.T) {
	pages := map[string]*types.WikiPage{
		wikiPageKey("kb-1", "alpha"): {
			KnowledgeBaseID: "kb-1", Slug: "alpha", Title: "Alpha",
			Content: "alpha body", PageType: "concept", Status: "published",
		},
	}
	service := &fakeWikiPageService{pages: pages}
	tool := NewWikiReadPageTool(service, nil, NewWikiScopesFromKBIDs([]string{"kb-1"}), NewWikiRouteResolver())
	args, _ := json.Marshal(map[string]any{"slugs": []string{"alpha"}})
	res, err := tool.Execute(context.Background(), args)
	if err != nil || res == nil || !res.Success {
		t.Fatalf("Execute: res=%+v err=%v", res, err)
	}
	if len(res.KnowledgeRefs) != 1 || res.KnowledgeRefs[0].ID != "wiki:kb-1:alpha" {
		t.Fatalf("refs=%v", wikiRefIDs(res.KnowledgeRefs))
	}
}
