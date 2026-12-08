package repository

import (
	"context"
	"fmt"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"gorm.io/driver/sqlite"
	"gorm.io/gorm"
)

// spansTestDDL mirrors migration 000053 for SQLite — same column order
// minus the JSONB type (SQLite stores JSON as TEXT, the JSONMap Scanner
// handles the round trip transparently). Inlined for the same reason
// knowledgebase_sqlite_test.go inlines its DDL: GORM AutoMigrate doesn't
// reproduce our PostgreSQL-flavoured schema cleanly.
const spansTestDDL = `
CREATE TABLE IF NOT EXISTS knowledge_processing_spans (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    knowledge_id    VARCHAR(64) NOT NULL,
    attempt         INTEGER     NOT NULL DEFAULT 1,
    span_id         VARCHAR(64) NOT NULL,
    parent_span_id  VARCHAR(64),
    name            VARCHAR(255) NOT NULL,
    kind            VARCHAR(16) NOT NULL,
    status          VARCHAR(16) NOT NULL,
    input           TEXT,
    output          TEXT,
    metadata        TEXT,
    error_code      VARCHAR(64),
    error_message   TEXT,
    error_detail    TEXT,
    started_at      DATETIME,
    finished_at     DATETIME,
    duration_ms     BIGINT,
    created_at      DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (knowledge_id, attempt, span_id)
);
`

func setupSpanTestRepo(t *testing.T) (KnowledgeSpanRepository, *gorm.DB) {
	t.Helper()
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	require.NoError(t, err)
	require.NoError(t, db.Exec(spansTestDDL).Error)
	return NewKnowledgeSpanRepository(db), db
}

// TestKnowledgeSpanRepo_UpsertAndList covers the round-trip: a Begin
// followed by an End for the same (kid, attempt, span_id) updates the
// existing row in place, leaving exactly one row queryable by
// ListByAttempt with the latest state.
func TestKnowledgeSpanRepo_UpsertAndList(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-1"
	now := time.Now()
	row := &types.KnowledgeProcessingSpan{
		KnowledgeID: kid,
		Attempt:     1,
		SpanID:      "span-A",
		Name:        types.StageDocReader,
		Kind:        types.SpanKindStage,
		Status:      types.SpanStatusRunning,
		StartedAt:   &now,
	}
	require.NoError(t, repo.Upsert(ctx, row))

	// Second Upsert with same (kid, attempt, span_id) flips status and
	// sets finished_at — must overwrite, not insert a duplicate.
	finished := now.Add(2 * time.Second)
	row.Status = types.SpanStatusDone
	row.FinishedAt = &finished
	row.DurationMs = 2000
	require.NoError(t, repo.Upsert(ctx, row))

	rows, err := repo.ListByAttempt(ctx, kid, 1)
	require.NoError(t, err)
	require.Len(t, rows, 1, "Upsert must replace, not append")
	assert.Equal(t, types.SpanStatusDone, rows[0].Status)
	assert.Equal(t, int64(2000), rows[0].DurationMs)
}

func TestKnowledgeSpanRepo_UpsertSanitizesErrorFields(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	now := time.Now()
	invalid := "prefix " + string([]byte{0xef, 0xbc, 0x2e}) + " suffix"

	require.NoError(t, repo.Upsert(context.Background(), &types.KnowledgeProcessingSpan{
		KnowledgeID:  "kid-invalid-utf8",
		Attempt:      1,
		SpanID:       "span-invalid",
		Name:         types.StageDocReader,
		Kind:         types.SpanKindStage,
		Status:       types.SpanStatusFailed,
		ErrorCode:    invalid,
		ErrorMessage: invalid,
		ErrorDetail:  invalid,
		StartedAt:    &now,
	}))

	rows, err := repo.ListByAttempt(context.Background(), "kid-invalid-utf8", 1)
	require.NoError(t, err)
	require.Len(t, rows, 1)
	for _, value := range []string{rows[0].ErrorCode, rows[0].ErrorMessage, rows[0].ErrorDetail} {
		if !utf8.ValidString(value) {
			t.Fatalf("persisted error field is invalid UTF-8: % x", []byte(value))
		}
		if value != "prefix . suffix" {
			t.Fatalf("persisted error field = %q, want %q", value, "prefix . suffix")
		}
	}
}

// TestKnowledgeSpanRepo_NextAttempt confirms that NextAttempt allocates
// a fresh number per knowledge, isolating reparse history. Critical
// because the API layer renders attempt history by this number.
func TestKnowledgeSpanRepo_NextAttempt(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-2"

	a, err := repo.NextAttempt(ctx, kid)
	require.NoError(t, err)
	assert.Equal(t, 1, a, "first NextAttempt for fresh knowledge must be 1")

	now := time.Now()
	require.NoError(t, repo.Upsert(ctx, &types.KnowledgeProcessingSpan{
		KnowledgeID: kid, Attempt: 1, SpanID: "root-1",
		Name: "knowledge_processing", Kind: types.SpanKindRoot,
		Status: types.SpanStatusRunning, StartedAt: &now,
	}))
	a, err = repo.NextAttempt(ctx, kid)
	require.NoError(t, err)
	assert.Equal(t, 2, a, "after one attempt exists, NextAttempt must be 2")

	// Cross-knowledge isolation: a different kid stays at 1.
	other, err := repo.NextAttempt(ctx, "kid-other")
	require.NoError(t, err)
	assert.Equal(t, 1, other, "NextAttempt must scope to the knowledge_id")
}

// TestKnowledgeSpanRepo_CancelDescendants verifies the cascade walk:
// failing a stage cancels every pending/running descendant in its
// subtree, while terminal states (done/skipped/failed) are left intact.
func TestKnowledgeSpanRepo_CancelDescendants(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-3"
	now := time.Now()

	// Tree: chunking → embedding (running) → batch[0] (running)
	//                → multimodal (running) → image[0] (done)
	for _, r := range []*types.KnowledgeProcessingSpan{
		{KnowledgeID: kid, Attempt: 1, SpanID: "chunking", Name: types.StageChunking, Kind: types.SpanKindStage, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "embedding", ParentSpanID: "chunking", Name: types.StageEmbedding, Kind: types.SpanKindStage, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "batch0", ParentSpanID: "embedding", Name: "embedding.batch[0]", Kind: types.SpanKindGeneration, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "multimodal", ParentSpanID: "chunking", Name: types.StageMultimodal, Kind: types.SpanKindStage, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "image0", ParentSpanID: "multimodal", Name: "multimodal.image[0]", Kind: types.SpanKindGeneration, Status: types.SpanStatusDone, StartedAt: &now},
	} {
		require.NoError(t, repo.Upsert(ctx, r))
	}

	affected, err := repo.CancelDescendants(ctx, kid, 1, "chunking", "test reason")
	require.NoError(t, err)
	// Expected cancellations: embedding, batch0, multimodal (3 rows).
	// The done image0 is terminal and left alone.
	assert.Equal(t, int64(3), affected, "must cancel exactly the 3 pending/running descendants")

	rows, err := repo.ListByAttempt(ctx, kid, 1)
	require.NoError(t, err)
	statusBy := map[string]string{}
	for _, r := range rows {
		statusBy[r.SpanID] = r.Status
	}
	assert.Equal(t, types.SpanStatusRunning, statusBy["chunking"], "the failed span itself stays untouched (FailSpan layer flips it)")
	assert.Equal(t, types.SpanStatusCancelled, statusBy["embedding"])
	assert.Equal(t, types.SpanStatusCancelled, statusBy["batch0"])
	assert.Equal(t, types.SpanStatusCancelled, statusBy["multimodal"])
	assert.Equal(t, types.SpanStatusDone, statusBy["image0"], "terminal states must not be touched")
}

func TestKnowledgeSpanRepo_CancelOpenSpansByName(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-supersede"
	now := time.Now()

	for _, r := range []*types.KnowledgeProcessingSpan{
		{KnowledgeID: kid, Attempt: 1, SpanID: "sum-old", Name: "postprocess.summary", Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "sum-done", Name: "postprocess.summary", Kind: types.SpanKindSubSpan, Status: types.SpanStatusDone, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "q-old", Name: "postprocess.question", Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now},
	} {
		require.NoError(t, repo.Upsert(ctx, r))
	}

	affected, err := repo.CancelOpenSpansByName(ctx, kid, 1, "postprocess.summary", "TASK_SUPERSEDED", "retry")
	require.NoError(t, err)
	assert.Equal(t, int64(1), affected)

	rows, err := repo.ListByAttempt(ctx, kid, 1)
	require.NoError(t, err)
	statusBy := map[string]string{}
	for _, r := range rows {
		statusBy[r.SpanID] = r.Status
	}
	assert.Equal(t, types.SpanStatusCancelled, statusBy["sum-old"])
	assert.Equal(t, types.SpanStatusDone, statusBy["sum-done"])
	assert.Equal(t, types.SpanStatusRunning, statusBy["q-old"])
}

func TestKnowledgeSpanRepo_CancelPathsSanitizeErrorFields(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-cancel-invalid-utf8"
	now := time.Now()
	for _, r := range []*types.KnowledgeProcessingSpan{
		{KnowledgeID: kid, Attempt: 1, SpanID: "root", Name: "root", Kind: types.SpanKindRoot, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "descendant", ParentSpanID: "root", Name: "descendant", Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "bulk", Name: "bulk", Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now},
		{KnowledgeID: kid, Attempt: 1, SpanID: "named", Name: "named", Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now},
	} {
		require.NoError(t, repo.Upsert(ctx, r))
	}

	invalidCode := "CODE " + string([]byte{0xef, 0xbc, 0x2e})
	invalidReason := "reason " + string([]byte{0xef, 0xbc, 0x2e})
	_, err := repo.CancelOpenSpansByName(ctx, kid, 1, "named", invalidCode, invalidReason)
	require.NoError(t, err)
	_, err = repo.CancelDescendants(ctx, kid, 1, "root", invalidReason)
	require.NoError(t, err)
	_, err = repo.CancelAllOpenSpans(ctx, kid, 1, invalidCode, invalidReason)
	require.NoError(t, err)

	rows, err := repo.ListByAttempt(ctx, kid, 1)
	require.NoError(t, err)
	byID := make(map[string]types.KnowledgeProcessingSpan, len(rows))
	for _, row := range rows {
		byID[row.SpanID] = row
	}
	assert.Equal(t, "UPSTREAM_FAILED", byID["descendant"].ErrorCode)
	assert.Equal(t, "reason .", byID["descendant"].ErrorMessage)
	for _, id := range []string{"root", "bulk", "named"} {
		assert.Equal(t, "CODE .", byID[id].ErrorCode, id)
		assert.Equal(t, "reason .", byID[id].ErrorMessage, id)
		assert.True(t, utf8.ValidString(byID[id].ErrorCode), id)
		assert.True(t, utf8.ValidString(byID[id].ErrorMessage), id)
	}
}

// TestKnowledgeSpanRepo_ListAttemptIsolation guarantees that different
// attempts of the same knowledge stay queryable independently — the
// foundation for the "show history" UI navigation (?attempt=N).
func TestKnowledgeSpanRepo_ListAttemptIsolation(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	kid := "kid-history"
	now := time.Now()

	for _, attempt := range []int{1, 2} {
		require.NoError(t, repo.Upsert(ctx, &types.KnowledgeProcessingSpan{
			KnowledgeID: kid, Attempt: attempt, SpanID: "root",
			Name: "knowledge_processing", Kind: types.SpanKindRoot,
			Status: types.SpanStatusDone, StartedAt: &now,
		}))
	}
	a1, err := repo.ListByAttempt(ctx, kid, 1)
	require.NoError(t, err)
	require.Len(t, a1, 1)
	a2, err := repo.ListByAttempt(ctx, kid, 2)
	require.NoError(t, err)
	require.Len(t, a2, 1)

	all, err := repo.ListByAttempt(ctx, kid, 0)
	require.NoError(t, err)
	assert.Len(t, all, 2, "attempt=0 returns all attempts (used by housekeeping)")
}

func TestKnowledgeSpanRepo_LastActivity(t *testing.T) {
	_, db := setupSpanTestRepo(t)
	repo := NewKnowledgeSpanRepository(db)
	ctx := context.Background()
	base := time.Date(2026, 9, 22, 10, 0, 0, 0, time.UTC)
	for i, at := range []time.Time{base, base.Add(7 * time.Minute), base.Add(3 * time.Minute)} {
		require.NoError(t, db.Exec(
			`INSERT INTO knowledge_processing_spans (knowledge_id, attempt, span_id, name, kind, status, updated_at)
			 VALUES ('k-1', ?, ?, 'docreader', 'stage', 'running', ?)`, i+1, fmt.Sprintf("s-%d", i), at,
		).Error)
	}

	got, err := repo.LastActivity(ctx, []string{"k-1", "k-none"})

	require.NoError(t, err)
	require.Contains(t, got, "k-1")
	assert.True(t, got["k-1"].Equal(base.Add(7*time.Minute)), "got %s", got["k-1"])
	assert.NotContains(t, got, "k-none")

	empty, err := repo.LastActivity(ctx, nil)
	require.NoError(t, err)
	assert.Empty(t, empty)
}

// TestKnowledgeSpanRepo_GraphExtractStatus covers the #129 signal that makes a
// terminally-failed graph extraction visible on an otherwise-empty canvas. The
// three properties that matter:
//   - only graph-extraction subspans count (postprocess.graph.chunk%), and only
//     the latest attempt is reported (a reparse must not resurface old failures);
//   - failed / done / in-flight are counted separately so the caller can tell
//     "still running" from "all failed" from "ran clean but produced nothing";
//   - one representative error is attached for the failed knowledge so the UI
//     can show *why*, and knowledge without any graph span is absent.
func TestKnowledgeSpanRepo_GraphExtractStatus(t *testing.T) {
	repo, _ := setupSpanTestRepo(t)
	ctx := context.Background()
	now := time.Now()

	// k-failed: attempt 1 had 2 failed chunks; attempt 2 (a reparse) recovered
	// with 1 done. Only attempt 2 must be reported, so the KB looks healthy.
	for _, r := range []*types.KnowledgeProcessingSpan{
		{KnowledgeID: "k-failed", Attempt: 1, SpanID: "g1-0", Name: "postprocess.graph.chunk[0]", Kind: types.SpanKindSubSpan, Status: types.SpanStatusFailed, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "model ID cannot be empty", StartedAt: &now},
		{KnowledgeID: "k-failed", Attempt: 1, SpanID: "g1-1", Name: "postprocess.graph.chunk[1]", Kind: types.SpanKindSubSpan, Status: types.SpanStatusFailed, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: "model ID cannot be empty", StartedAt: &now},
		{KnowledgeID: "k-failed", Attempt: 2, SpanID: "g2-0", Name: "postprocess.graph.chunk[0]", Kind: types.SpanKindSubSpan, Status: types.SpanStatusDone, StartedAt: &now},
	} {
		require.NoError(t, repo.Upsert(ctx, r))
	}

	// k-allfailed: every chunk failed on its latest (only) attempt.
	for i, msg := range []string{"model ID cannot be empty", "context deadline exceeded"} {
		require.NoError(t, repo.Upsert(ctx, &types.KnowledgeProcessingSpan{
			KnowledgeID: "k-allfailed", Attempt: 1, SpanID: fmt.Sprintf("g-%d", i),
			Name: fmt.Sprintf("postprocess.graph.chunk[%d]", i), Kind: types.SpanKindSubSpan,
			Status: types.SpanStatusFailed, ErrorCode: "GRAPH_EXTRACT_FAILED", ErrorMessage: msg, StartedAt: &now,
		}))
	}

	// k-running: one chunk still in flight.
	require.NoError(t, repo.Upsert(ctx, &types.KnowledgeProcessingSpan{
		KnowledgeID: "k-running", Attempt: 1, SpanID: "g-run", Name: "postprocess.graph.chunk[0]",
		Kind: types.SpanKindSubSpan, Status: types.SpanStatusRunning, StartedAt: &now,
	}))

	// k-other: a non-graph postprocess span must NOT be picked up.
	require.NoError(t, repo.Upsert(ctx, &types.KnowledgeProcessingSpan{
		KnowledgeID: "k-other", Attempt: 1, SpanID: "q-0", Name: "postprocess.question.batch[0]",
		Kind: types.SpanKindSubSpan, Status: types.SpanStatusFailed, ErrorCode: "Q_FAILED", ErrorMessage: "boom", StartedAt: &now,
	}))

	got, err := repo.GraphExtractStatus(ctx, []string{"k-failed", "k-allfailed", "k-running", "k-other", "k-absent"})
	require.NoError(t, err)

	// k-failed recovered on attempt 2 → reported as attempt 2 with 0 failed.
	require.Contains(t, got, "k-failed")
	assert.Equal(t, 2, got["k-failed"].Attempt, "only the latest attempt counts")
	assert.Equal(t, 0, got["k-failed"].Failed, "stale attempt-1 failures must not resurface")
	assert.Equal(t, 1, got["k-failed"].Done)

	// k-allfailed → 2 failed, error attached, nothing in flight.
	require.Contains(t, got, "k-allfailed")
	assert.Equal(t, 2, got["k-allfailed"].Failed)
	assert.Equal(t, 0, got["k-allfailed"].InFlight)
	assert.Equal(t, "GRAPH_EXTRACT_FAILED", got["k-allfailed"].ErrorCode)
	assert.NotEmpty(t, got["k-allfailed"].ErrorMessage, "a representative error must be attached for display")

	// k-running → in-flight, not failed.
	require.Contains(t, got, "k-running")
	assert.Equal(t, 1, got["k-running"].InFlight)
	assert.Equal(t, 0, got["k-running"].Failed)

	// Non-graph spans and absent knowledge are not reported.
	assert.NotContains(t, got, "k-other", "only postprocess.graph.chunk%% spans count")
	assert.NotContains(t, got, "k-absent")

	// Empty input is a no-op.
	empty, err := repo.GraphExtractStatus(ctx, nil)
	require.NoError(t, err)
	assert.Empty(t, empty)
}
