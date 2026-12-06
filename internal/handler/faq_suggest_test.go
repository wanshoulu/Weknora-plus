package handler

import (
	"strings"
	"testing"
	"unicode/utf8"
)

func TestParseFAQSuggestionItemsFiltersAndDedupes(t *testing.T) {
	content := `Here you go:
{"items":["How do I reset my password？", "how do i reset my password", "  ", "Where is my order?", "Where is my order?"]}
Hope that helps.`
	items, err := parseFAQSuggestionItems(content, faqSuggestKindSimilarQuestions, 10)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	// The second entry normalizes to the first (case + full-width punctuation),
	// the blanks drop, and the exact duplicate drops.
	want := []string{"How do I reset my password？", "Where is my order?"}
	if len(items) != len(want) {
		t.Fatalf("items = %#v, want %#v", items, want)
	}
	for i := range want {
		if items[i] != want[i] {
			t.Fatalf("items = %#v, want %#v", items, want)
		}
	}
}

func TestParseFAQSuggestionItemsEnforcesLimit(t *testing.T) {
	content := `{"items":["a1", "a2", "a3", "a4", "a5"]}`
	items, err := parseFAQSuggestionItems(content, faqSuggestKindAnswers, 3)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(items) != 3 {
		t.Fatalf("got %d items, want 3: %#v", len(items), items)
	}
}

func TestParseFAQSuggestionItemsDropsOverlongAnswersOnly(t *testing.T) {
	long := strings.Repeat("答", faqSuggestMaxAnswerRunes+1)
	content := `{"items":["` + long + `", "short answer"]}`
	items, err := parseFAQSuggestionItems(content, faqSuggestKindAnswers, 3)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(items) != 1 || items[0] != "short answer" {
		t.Fatalf("items = %#v, want only the short answer", items)
	}
}

func TestParseFAQSuggestionItemsStripsThinkBlock(t *testing.T) {
	content := "<think>let me think…</think>\n{\"items\":[\"phrasing one\"]}"
	items, err := parseFAQSuggestionItems(content, faqSuggestKindSimilarQuestions, 10)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(items) != 1 || items[0] != "phrasing one" {
		t.Fatalf("items = %#v", items)
	}
}

func TestParseFAQSuggestionItemsRejectsNonJSON(t *testing.T) {
	if _, err := parseFAQSuggestionItems("no envelope here", faqSuggestKindAnswers, 3); err == nil {
		t.Fatal("expected an error for output without a JSON envelope")
	}
	if _, err := parseFAQSuggestionItems(`{"items": [broken`, faqSuggestKindAnswers, 3); err == nil {
		t.Fatal("expected an error for malformed JSON")
	}
}

func TestBuildFAQSuggestInputRequiresStandardQuestion(t *testing.T) {
	if _, err := buildFAQSuggestInput(faqSuggestRequest{StandardQuestion: "   "}); err == nil {
		t.Fatal("expected an error when the standard question is blank")
	}
}

func TestBuildFAQSuggestInputBoundsFields(t *testing.T) {
	raw, err := buildFAQSuggestInput(faqSuggestRequest{
		Kind:              faqSuggestKindSimilarQuestions,
		StandardQuestion:  strings.Repeat("问", 2000),
		SimilarQuestions:  []string{"one", "two"},
		NegativeQuestions: []string{"never"},
		Answers:           []string{"the answer"},
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if strings.Contains(raw, strings.Repeat("问", 900)) {
		t.Fatal("the standard question was not truncated to the prompt budget")
	}
	for _, want := range []string{`"similar_questions":["one","two"]`, `"negative_questions":["never"]`, `"the answer"`} {
		if !strings.Contains(raw, want) {
			t.Fatalf("input JSON %s does not contain %s", raw, want)
		}
	}
}

func TestFaqSuggestExcerptKeepsShortValues(t *testing.T) {
	if got := faqSuggestExcerpt("  short  ", 100); got != "short" {
		t.Fatalf("excerpt = %q", got)
	}
	long := strings.Repeat("a", 50)
	got := faqSuggestExcerpt(long, 10)
	if utf8.RuneCountInString(got) != 10 || !strings.HasSuffix(got, "…") {
		t.Fatalf("excerpt = %q", got)
	}
}
