package chatpipeline

import (
	"encoding/json"
	"os"
	"testing"
)

// TestDecodeRealEnginePayload guards the exact failure mode that motivated the
// struct expansion: encoding/json silently drops fields no struct declares, so
// nested stats and per-candidate graph annotations vanished between the engine
// and the frontend while the pipeline still reported success.
//
// The payload is a real response captured from the deployed engine against the
// live 1811-intent graph, not a hand-written fixture, so a rename on either
// side breaks this test rather than passing unnoticed.
func TestDecodeRealEnginePayload(t *testing.T) {
	const path = "/tmp/trial-payload.json"
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Skipf("real engine payload not available (%v)", err)
	}

	var wrapped struct {
		Success bool              `json:"success"`
		Data    intentTrialResult `json:"data"`
	}
	if err := json.Unmarshal(raw, &wrapped); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if !wrapped.Success {
		t.Fatal("payload says success=false")
	}
	d := wrapped.Data

	// --- stages and timings -------------------------------------------------
	if got := d.Stages["graph"]; got != "ok" {
		t.Errorf("stages.graph = %q, want ok", got)
	}
	if _, ok := d.StageTimings["graph"]; !ok {
		t.Error("stageTimings.graph is missing")
	}

	// --- nested stats: the fields that used to be dropped -------------------
	st := d.Stats
	if st.Local == nil {
		t.Fatal("stats.local was dropped (nil) — nested decode is still broken")
	}
	if st.Graph == nil {
		t.Fatal("stats.graph was dropped (nil) — nested decode is still broken")
	}
	if st.Graph.ConfusableUsable != 37 {
		t.Errorf("stats.graph.confusableUsable = %d, want 37", st.Graph.ConfusableUsable)
	}
	if st.Graph.AnnotatedCandidates != 2 {
		t.Errorf("stats.graph.annotatedCandidates = %d, want 2", st.Graph.AnnotatedCandidates)
	}
	if st.Graph.ContradictoryPairs != 6 {
		t.Errorf("stats.graph.contradictoryPairs = %d, want 6", st.Graph.ContradictoryPairs)
	}
	if st.Graph.AnnotatedNeighbors != 74 {
		t.Errorf("stats.graph.annotatedNeighbors = %d, want 74", st.Graph.AnnotatedNeighbors)
	}
	if st.Graph.IntentsWithNeighbors != 56 {
		t.Errorf("stats.graph.intentsWithNeighbors = %d, want 56", st.Graph.IntentsWithNeighbors)
	}
	if st.Graph.EdgesScanned != 2411 {
		t.Errorf("stats.graph.edgesScanned = %d, want 2411", st.Graph.EdgesScanned)
	}

	// Skipped paths must stay nil, not decode into zero-valued blocks: "this
	// path never ran" and "it ran and found nothing" are different claims.
	if st.Semantic != nil {
		t.Errorf("stats.semantic should be nil when the path was skipped, got %+v", st.Semantic)
	}
	if st.Model != nil {
		t.Errorf("stats.model should be nil when no judge ran, got %+v", st.Model)
	}

	// The literal path named the expressions that actually matched. This graph
	// has zero exact matches, so a list sampled from exact hits only would be
	// empty and the row would look like the path found nothing.
	if len(st.Local.Expressions) == 0 {
		t.Error("stats.local.expressions is empty; near matches are not being sampled")
	}
	if len(st.Local.Expressions) > 6 {
		t.Errorf("stats.local.expressions has %d entries, want the sample capped at 6", len(st.Local.Expressions))
	}
	if len(st.Local.Negatives) == 0 {
		t.Error("stats.local.negatives is empty; the exclusion term that fired is unnamed")
	}

	// --- segment: graph basis behind the clarification ----------------------
	if len(d.Segments) == 0 {
		t.Fatal("no segments")
	}
	seg := d.Segments[0]
	if seg.Status != "clarify" {
		t.Errorf("segment status = %q, want clarify", seg.Status)
	}
	if len(seg.GraphBasis) == 0 {
		t.Fatal("segment graphBasis was dropped")
	}
	// A confusable_with note is pair-level and shared by every endpoint, so it
	// must be reported once. Two entries carrying the same 140-char rule would
	// render the rule twice and imply two rules exist.
	if len(seg.GraphBasis) != 1 {
		t.Errorf("graphBasis has %d entries, want 1 deduplicated rule", len(seg.GraphBasis))
	}
	if seg.GraphBasis[0].Note == "" {
		t.Error("graphBasis note is empty")
	}
	if seg.GraphBasis[0].Name == "" {
		t.Error("graphBasis name is empty")
	}
	if seg.Clarification == "" {
		t.Error("clarification is empty on a clarify verdict")
	}

	// --- candidates: score nullability and confusable neighbours ------------
	if len(seg.Candidates) == 0 {
		t.Fatal("no candidates")
	}
	c0 := seg.Candidates[0]
	// Rules-only strategy never scored this candidate semantically. The engine
	// sends null; decoding that into a plain int turned "not scored" into a
	// genuine zero and the UI displayed a score that never existed.
	if c0.SemanticScore != nil {
		t.Errorf("semanticScore = %v, want nil for an unscored candidate", *c0.SemanticScore)
	}
	if len(c0.Confusable) == 0 {
		t.Error("candidate confusable neighbours were dropped")
	}
	if c0.Confusable[0].Note == "" {
		t.Error("confusable note was dropped")
	}
	if c0.Domain == "" {
		t.Error("candidate domain was dropped")
	}
}

// TestDecodeUnscoredVersusZeroSemanticScore pins the distinction that the
// pointer type exists for, in both directions.
func TestDecodeUnscoredVersusZeroSemanticScore(t *testing.T) {
	cases := []struct {
		name string
		json string
		want *int
	}{
		{"null means not scored", `{"semanticScore":null}`, nil},
		{"absent means not scored", `{}`, nil},
		{"zero is a real score", `{"semanticScore":0}`, ptrInt(0)},
		{"a positive score survives", `{"semanticScore":73}`, ptrInt(73)},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var c intentTrialCandidate
			if err := json.Unmarshal([]byte(tc.json), &c); err != nil {
				t.Fatalf("decode: %v", err)
			}
			if tc.want == nil {
				if c.SemanticScore != nil {
					t.Errorf("got %d, want nil", *c.SemanticScore)
				}
				return
			}
			if c.SemanticScore == nil {
				t.Fatalf("got nil, want %d", *tc.want)
			}
			if *c.SemanticScore != *tc.want {
				t.Errorf("got %d, want %d", *c.SemanticScore, *tc.want)
			}
		})
	}
}

func ptrInt(v int) *int { return &v }
