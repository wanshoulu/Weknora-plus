package reranking

import (
	"context"
	"errors"
	"math"
	"slices"
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/models/rerank"
	"github.com/Tencent/WeKnora/internal/types"
)

// stubReranker returns canned scores (or an error) without any network call.
type stubReranker struct {
	scores    []float64
	err       error
	calls     int
	documents []string
}

func (s *stubReranker) Rerank(_ context.Context, _ string, documents []string) ([]rerank.RankResult, error) {
	s.calls++
	s.documents = documents
	if s.err != nil {
		return nil, s.err
	}
	out := make([]rerank.RankResult, 0, len(documents))
	for i := range documents {
		score := 0.0
		if i < len(s.scores) {
			score = s.scores[i]
		}
		out = append(out, rerank.RankResult{Index: i, RelevanceScore: score})
	}
	return out, nil
}

func (s *stubReranker) GetModelName() string { return "stub-rerank" }
func (s *stubReranker) GetModelID() string   { return "stub-rerank-id" }

func rows(contents ...string) []*types.SearchResult {
	out := make([]*types.SearchResult, len(contents))
	for i, c := range contents {
		out[i] = &types.SearchResult{ID: "c" + string(rune('1'+i)), Content: c, Score: 0.5}
	}
	return out
}

func ids(results []*types.SearchResult) string {
	parts := make([]string, len(results))
	for i, r := range results {
		parts[i] = r.ID
	}
	return strings.Join(parts, ",")
}

func TestRerank_thresholdKeepsPassingBestFirst(t *testing.T) {
	t.Parallel()
	in := rows("alpha", "beta", "gamma")
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.4, 0.9, 0.1}}, "q", in,
		Options{Threshold: 0.3, FallbackMinScore: DefaultFallbackMinScore})

	if got := ids(res.Results); got != "c2,c1" {
		t.Fatalf("results = %s, want c2,c1", got)
	}
	if res.Indices[0] != 1 || res.Indices[1] != 0 {
		t.Fatalf("indices = %v, want [1 0]", res.Indices)
	}
	d := res.Diagnostics
	if !d.Applied || d.Outcome != types.RerankOutcomeOK || d.TopScore != 0.9 ||
		d.CandidateCount != 3 || d.ResultCount != 2 {
		t.Fatalf("diagnostics = %+v", d)
	}
	if res.Results[0].Metadata["model_score"] != "0.9000" || res.Results[0].Metadata["base_score"] != "0.5000" {
		t.Fatalf("metadata = %v", res.Results[0].Metadata)
	}
	if want := 0.6*0.9 + 0.3*0.5 + 0.1; math.Abs(res.Results[0].Score-want) > 1e-9 {
		t.Fatalf("composite = %v, want %v", res.Results[0].Score, want)
	}
	// Inputs are never modified.
	if in[1].Score != 0.5 || in[1].Metadata != nil {
		t.Fatalf("input row was mutated: %+v", in[1])
	}
}

func TestRerank_degradesHighThresholdBeforeFallback(t *testing.T) {
	t.Parallel()
	// 0.5 rejects everything; degraded threshold is max(0.5*0.7, 0.3) = 0.35.
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.36, 0.2}}, "q", rows("a", "b"),
		Options{Threshold: 0.5, FallbackMinScore: DefaultFallbackMinScore})
	if got := ids(res.Results); got != "c1" {
		t.Fatalf("results = %s, want c1", got)
	}
	if res.Diagnostics.Outcome != types.RerankOutcomeThresholdDegraded ||
		math.Abs(res.Diagnostics.EffectiveThreshold-0.35) > 1e-9 {
		t.Fatalf("diagnostics = %+v", res.Diagnostics)
	}
}

func TestRerank_fallbackTop1AndEmpty(t *testing.T) {
	t.Parallel()
	ctx := context.Background()

	res := Rerank(ctx, &stubReranker{scores: []float64{0.05, 0.20}}, "q", rows("a", "b"),
		Options{Threshold: 0.3, FallbackMinScore: DefaultFallbackMinScore})
	if ids(res.Results) != "c2" || res.Diagnostics.Outcome != types.RerankOutcomeFallbackTop1 {
		t.Fatalf("expected best candidate fallback, got %s %+v", ids(res.Results), res.Diagnostics)
	}

	res = Rerank(ctx, &stubReranker{scores: []float64{0.10, 0.04}}, "q", rows("a", "b"),
		Options{Threshold: 0.3, FallbackMinScore: DefaultFallbackMinScore})
	if len(res.Results) != 0 || res.Diagnostics.Outcome != types.RerankOutcomeAllBelowThreshold ||
		res.Diagnostics.TopScore != 0.10 {
		t.Fatalf("expected empty result, got %s %+v", ids(res.Results), res.Diagnostics)
	}

	// An explicit scope keeps its best candidate even with a negative score.
	res = Rerank(ctx, &stubReranker{scores: []float64{-2, -1}}, "q", rows("a", "b"),
		Options{Threshold: 0.3, FallbackMinScore: FallbackMinScore(true)})
	if ids(res.Results) != "c2" {
		t.Fatalf("explicit scope must keep its best candidate, got %s", ids(res.Results))
	}
}

func TestRerank_modelErrorReturnsInputUnchanged(t *testing.T) {
	t.Parallel()
	in := rows("a", "b")
	model := &stubReranker{err: errors.New("upstream 500")}
	res := Rerank(context.Background(), model, "q", in, Options{Threshold: 0.3})
	if res.Diagnostics.Outcome != types.RerankOutcomeModelError || res.Diagnostics.Applied ||
		res.Diagnostics.Error != "upstream 500" {
		t.Fatalf("diagnostics = %+v", res.Diagnostics)
	}
	if len(res.Results) != 2 || res.Results[0] != in[0] || res.Results[1] != in[1] {
		t.Fatalf("expected the input rows, got %#v", res.Results)
	}
	if model.calls != 1 {
		t.Fatalf("expected one model call, got %d", model.calls)
	}
}

func TestRerank_skipsEmptyPassagesAndReportsNoCandidates(t *testing.T) {
	t.Parallel()
	model := &stubReranker{scores: []float64{0.9}}
	res := Rerank(context.Background(), model, "q", rows("   ", "body"), Options{Threshold: 0.3})
	if len(model.documents) != 1 || ids(res.Results) != "c2" || res.Indices[0] != 1 {
		t.Fatalf("documents=%q results=%s indices=%v", model.documents, ids(res.Results), res.Indices)
	}

	model = &stubReranker{}
	res = Rerank(context.Background(), model, "q", rows(""), Options{Threshold: 0.3})
	if model.calls != 0 || res.Diagnostics.Outcome != types.RerankOutcomeNoCandidates {
		t.Fatalf("calls=%d diagnostics=%+v", model.calls, res.Diagnostics)
	}
}

func TestRerank_topKAppliesMMRAndFAQBoost(t *testing.T) {
	t.Parallel()
	in := rows("alpha beta", "gamma delta", "epsilon zeta")
	in[2].ChunkType = string(types.ChunkTypeFAQ)
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.9, 0.8, 0.7}}, "q", in,
		Options{Threshold: 0.3, TopK: 2, FAQScoreBoost: 1.5})
	if len(res.Results) != 2 || len(res.Scored) != 3 {
		t.Fatalf("results=%d scored=%d", len(res.Results), len(res.Scored))
	}
	// The FAQ entry is boosted from 0.67 to 1.005, capped at 1, and ranks
	// first; its pre-boost score stays available for absolute thresholds.
	top := res.Results[0]
	if top.ID != "c3" || top.Metadata["faq_boosted"] != "true" || math.Abs(top.Score-1.0) > 1e-9 {
		t.Fatalf("FAQ boost not applied: %+v", top)
	}
	if got := PreBoostScore(top); math.Abs(got-0.67) > 1e-9 {
		t.Fatalf("pre-boost score = %v, want 0.67", got)
	}
}

// Strong FAQ entries are capped at 1 and tie; their order must still follow
// relevance, and the boost must not leave the [0, 1] scale.
func TestRerank_boostedFAQsKeepRelevanceOrder(t *testing.T) {
	t.Parallel()
	in := rows("faq weaker", "faq stronger")
	for _, r := range in {
		r.ChunkType = string(types.ChunkTypeFAQ)
	}
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.9, 0.95}}, "q", in,
		Options{Threshold: 0.3, FAQScoreBoost: 1.5})
	if len(res.Results) != 2 || res.Results[0].ID != "c2" {
		t.Fatalf("boosted FAQs lost their order: %+v / %+v", res.Results[0], res.Results[1])
	}
	for _, r := range res.Results {
		if r.Score > 1 {
			t.Fatalf("boosted score %v exceeds 1", r.Score)
		}
	}
}

// Graph hits have no retrieval score; the model score stands in for it.
func TestCompositeScore_graphHitUsesModelScoreAsBase(t *testing.T) {
	t.Parallel()
	graph := &types.SearchResult{MatchType: types.MatchTypeGraph}
	if got := CompositeScore(graph, 0.8, 0); math.Abs(got-(0.9*0.8+0.1)) > 1e-9 {
		t.Fatalf("graph composite = %v", got)
	}
	vector := &types.SearchResult{MatchType: types.MatchTypeEmbedding}
	if got := CompositeScore(vector, 0.8, 0); math.Abs(got-(0.6*0.8+0.1)) > 1e-9 {
		t.Fatalf("vector composite = %v", got)
	}
}

func TestPreBoostScore_fallsBackToScore(t *testing.T) {
	t.Parallel()
	if got := PreBoostScore(&types.SearchResult{Score: 0.42}); got != 0.42 {
		t.Fatalf("PreBoostScore without rerank metadata = %v", got)
	}
	if got := PreBoostScore(nil); got != 0 {
		t.Fatalf("PreBoostScore(nil) = %v", got)
	}
}

// A chunk rarely names its document's subject, so the rerank model sees the
// document title; FAQ entries are scored on their own question.
func TestModelPassage_prefixesDocumentTitle(t *testing.T) {
	t.Parallel()
	model := &stubReranker{scores: []float64{0.5, 0.5, 0.5}}
	Rerank(context.Background(), model, "q", []*types.SearchResult{
		{
			ID: "c1", Content: "allocate inference across **open-weight** models",
			KnowledgeTitle: " Show HN: Echo ", ChunkType: string(types.ChunkTypeText),
		},
		{ID: "c2", Content: "What is Echo?", KnowledgeTitle: "FAQ set", ChunkType: string(types.ChunkTypeFAQ)},
		{ID: "c3", Content: "untitled"},
	}, Options{})
	want := []string{"Show HN: Echo\n\nallocate inference across open-weight models", "What is Echo?", "untitled"}
	for i, w := range want {
		if model.documents[i] != w {
			t.Fatalf("passage %d = %q, want %q", i, model.documents[i], w)
		}
	}
}

func TestFallbackMinScore(t *testing.T) {
	t.Parallel()
	if got := FallbackMinScore(false); got != DefaultFallbackMinScore {
		t.Fatalf("default fallback minimum = %v", got)
	}
	if got := FallbackMinScore(true); !math.IsInf(got, -1) {
		t.Fatalf("explicit-scope fallback minimum = %v, want -Inf", got)
	}
}

// limitedReranker is a stubReranker whose vendor documents a passage limit.
type limitedReranker struct {
	stubReranker
	limit int
}

func (l *limitedReranker) MaxPassageRunes(string) int { return l.limit }

// An oversized passage used to fail the whole request, costing every
// candidate its score. Passages are now fitted to the documented limit,
// keeping the title and body ahead of the appended enrichments.
func TestRerank_fitsPassagesToModelLimit(t *testing.T) {
	t.Parallel()
	long := strings.Repeat("长", 50)
	model := &limitedReranker{stubReranker: stubReranker{scores: []float64{0.9, 0.8}}, limit: 20}
	res := Rerank(context.Background(), model, "q", rows(long, "short"), Options{Threshold: 0.3})
	if len(model.documents) != 2 {
		t.Fatalf("documents sent = %d", len(model.documents))
	}
	if n := len([]rune(model.documents[0])); n != 20 {
		t.Fatalf("long passage has %d runes, want 20", n)
	}
	if model.documents[1] != "short" {
		t.Fatalf("short passage changed: %q", model.documents[1])
	}
	if len(res.Results) != 2 {
		t.Fatalf("results = %d", len(res.Results))
	}
}

func TestFitPassagesPreservesRuneAndInvalidUTF8Semantics(t *testing.T) {
	t.Parallel()
	passages := []string{"中🙂文", "前🙂", "\xff\xfe尾", "\xff", ""}
	want := []string{"中🙂", "前🙂", "��", "\xff", ""}
	fitPassages(context.Background(), passages, 2)
	if !slices.Equal(passages, want) {
		t.Fatalf("passages = %q, want %q", passages, want)
	}
}

func BenchmarkFitPassagesLargeOCR(b *testing.B) {
	ctx := context.Background()
	content := "Document title\n" + strings.Repeat("扫描页面中的文本", 16384)
	var passages [1]string
	b.ReportAllocs()
	for b.Loop() {
		passages[0] = content
		fitPassages(ctx, passages[:], 2048)
	}
}

// An OCR chunk's body is the OCR text and its image_info repeats it.
func TestEnrichedPassage_skipsImageTextRepeatingTheBody(t *testing.T) {
	t.Parallel()
	r := &types.SearchResult{
		Content:   "Invoice total 42",
		ChunkType: string(types.ChunkTypeImageOCR),
		ImageInfo: `[{"url":"u","ocr_text":"Invoice total 42","caption":"a scanned invoice"}]`,
	}
	got := EnrichedPassage(context.Background(), r)
	if strings.Count(got, "Invoice total 42") != 1 || !strings.Contains(got, "a scanned invoice") {
		t.Fatalf("passage = %q", got)
	}
}

// MaxCandidates sends only the best-scored rows to the model, and indices
// still point into the caller's slice.
func TestRerank_maxCandidatesKeepsBestRetrievalScores(t *testing.T) {
	t.Parallel()
	in := rows("a", "b", "c", "d")
	for i, s := range []float64{0.2, 0.9, 0.1, 0.8} {
		in[i].Score = s
	}
	model := &stubReranker{scores: []float64{0.7, 0.6}}
	res := Rerank(context.Background(), model, "q", in, Options{Threshold: 0.3, MaxCandidates: 2})
	if strings.Join(model.documents, ",") != "b,d" {
		t.Fatalf("documents sent = %v, want the two best-scored rows in input order", model.documents)
	}
	if len(res.Indices) != 2 || res.Indices[0] != 1 || res.Indices[1] != 3 {
		t.Fatalf("indices = %v, want [1 3]", res.Indices)
	}
}

// faqRow returns a single FAQ-typed candidate whose retrieval score is base.
func faqRow(content string, base float64) *types.SearchResult {
	return &types.SearchResult{
		ID: "faq1", Content: content, Score: base,
		ChunkType: string(types.ChunkTypeFAQ),
	}
}

// faqOptions mirrors the chat pipeline's FAQ-priority rerank: a 0.3 threshold,
// the default keep-floor and the lower FAQ floor.
func faqOptions() Options {
	return Options{
		Threshold:           0.3,
		FallbackMinScore:    DefaultFallbackMinScore,
		FAQFallbackMinScore: DefaultFAQFallbackMinScore,
	}
}

// An FAQ paraphrase the cross-encoder scored between the FAQ floor and the
// default floor is kept on the vector's evidence: this is the "怎么转账" case
// (model 0.133, base 0.763) that all_below_threshold used to erase.
func TestRerank_faqParaphraseBelowDefaultFloorIsKept(t *testing.T) {
	t.Parallel()
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.133}}, "怎么转账",
		[]*types.SearchResult{faqRow("Q: 我要转账", 0.763)}, faqOptions())
	if len(res.Results) != 1 || res.Results[0].ID != "faq1" {
		t.Fatalf("expected the FAQ kept, got %s %+v", ids(res.Results), res.Diagnostics)
	}
	if res.Diagnostics.Outcome != types.RerankOutcomeFallbackTop1 {
		t.Fatalf("outcome = %s, want fallback_top1", res.Diagnostics.Outcome)
	}
	if !res.Diagnostics.FAQFallbackKept {
		t.Fatalf("FAQFallbackKept must be set: the default floor would have rejected model 0.133")
	}
}

// An off-topic query stays rejected: its model score is below even the FAQ
// floor, so the lower floor must not rescue "我要赚钱" (model 0.021) against a
// transfer FAQ.
func TestRerank_faqFloorDoesNotRescueOffTopic(t *testing.T) {
	t.Parallel()
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.021}}, "我要赚钱",
		[]*types.SearchResult{faqRow("Q: 我要转账", 0.718)}, faqOptions())
	if len(res.Results) != 0 {
		t.Fatalf("off-topic FAQ must stay rejected, got %s", ids(res.Results))
	}
	if res.Diagnostics.Outcome != types.RerankOutcomeAllBelowThreshold || res.Diagnostics.FAQFallbackKept {
		t.Fatalf("diagnostics = %+v", res.Diagnostics)
	}
}

// With the FAQ floor unset (the agent search_knowledge path today), an FAQ row
// is judged by the default floor like any other row, so behaviour is unchanged.
func TestRerank_faqFloorDisabledKeepsStrictBehaviour(t *testing.T) {
	t.Parallel()
	opts := faqOptions()
	opts.FAQFallbackMinScore = 0
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.133}}, "怎么转账",
		[]*types.SearchResult{faqRow("Q: 我要转账", 0.763)}, opts)
	if len(res.Results) != 0 || res.Diagnostics.Outcome != types.RerankOutcomeAllBelowThreshold {
		t.Fatalf("without the FAQ floor the paraphrase must stay rejected, got %s %+v",
			ids(res.Results), res.Diagnostics)
	}
}

// A document row scoring between the FAQ floor and the default floor is NOT
// rescued: only FAQ rows get the lower floor, so an unrelated chunk is still
// rejected rather than handed to the model.
func TestRerank_documentRowNotRescuedByFaqFloor(t *testing.T) {
	t.Parallel()
	doc := &types.SearchResult{ID: "doc1", Content: "some passage", Score: 0.7,
		ChunkType: string(types.ChunkTypeText)}
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.133}}, "q",
		[]*types.SearchResult{doc}, faqOptions())
	if len(res.Results) != 0 || res.Diagnostics.Outcome != types.RerankOutcomeAllBelowThreshold {
		t.Fatalf("a document row must keep the strict floor, got %s %+v",
			ids(res.Results), res.Diagnostics)
	}
}

// In a mixed pool, an irrelevant document row scoring just under the default
// floor must not crowd out a relevant FAQ: each candidate is judged by its own
// floor, so the FAQ survives even though the document scored higher.
func TestRerank_faqFloorPicksFaqOverNearMissDocument(t *testing.T) {
	t.Parallel()
	in := []*types.SearchResult{
		{ID: "doc1", Content: "unrelated", Score: 0.6, ChunkType: string(types.ChunkTypeText)},
		faqRow("Q: 我要转账", 0.763),
	}
	// doc1 scores 0.14 (under the 0.15 default floor, over nothing useful);
	// the FAQ scores 0.10 (under the default floor, over the FAQ floor).
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.14, 0.10}}, "怎么转账", in, faqOptions())
	if len(res.Results) != 1 || res.Results[0].ID != "faq1" {
		t.Fatalf("the FAQ must be kept over the near-miss document, got %s %+v",
			ids(res.Results), res.Diagnostics)
	}
	if res.Indices[0] != 1 {
		t.Fatalf("indices = %v, want [1] (the FAQ row)", res.Indices)
	}
	if !res.Diagnostics.FAQFallbackKept {
		t.Fatalf("FAQFallbackKept must be set")
	}
}

// An FAQ that clears the default floor on its own is a plain fallback_top1,
// not an FAQ-floor rescue: the flag must stay false so it is not over-reported.
func TestRerank_faqAboveDefaultFloorIsNotFlaggedRescued(t *testing.T) {
	t.Parallel()
	res := Rerank(context.Background(), &stubReranker{scores: []float64{0.20}}, "我要转账",
		[]*types.SearchResult{faqRow("Q: 我要转账", 0.926)}, faqOptions())
	if len(res.Results) != 1 || res.Diagnostics.Outcome != types.RerankOutcomeFallbackTop1 {
		t.Fatalf("expected the FAQ kept by the default floor, got %s %+v",
			ids(res.Results), res.Diagnostics)
	}
	if res.Diagnostics.FAQFallbackKept {
		t.Fatalf("FAQFallbackKept must be false: model 0.20 already clears the default floor")
	}
}

// The default floor still governs when no FAQ row is present, so existing
// document-only behaviour is unchanged.
func TestFallbackMinScore_unaffectedByFaqFloor(t *testing.T) {
	t.Parallel()
	if got := FallbackMinScore(false); got != DefaultFallbackMinScore {
		t.Fatalf("default fallback minimum = %v", got)
	}
	if DefaultFAQFallbackMinScore >= DefaultFallbackMinScore {
		t.Fatalf("FAQ floor %v must be below the default %v to widen recall",
			DefaultFAQFallbackMinScore, DefaultFallbackMinScore)
	}
}
