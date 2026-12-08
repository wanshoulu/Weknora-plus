package service

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/hibiken/asynq"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #136: a knowledge row whose process_overrides metadata cannot be parsed
// used to silently fall back to the knowledge base defaults at every read
// site (10 swallowed errors + 2 err==nil guards). The user's per-document
// policy (chunking, VLM, question generation, parser engines) was dropped
// while the pipeline reported success. These tests pin the repaired
// contract: every read site fails closed instead.
//
// The corruption is injected as metadata that is valid JSON (Postgres json
// columns guarantee that) but has the wrong SHAPE for the overrides struct
// — exactly the failure mode reachable in production.

// corruptOverridesMetadata writes a shape-broken process_overrides VALUE:
// the metadata itself is valid JSON (Postgres json columns guarantee that)
// but the stored overrides object cannot unmarshal into the struct
// (string into *bool, array into config struct).
func corruptOverridesMetadata(t *testing.T, k *types.Knowledge) {
	t.Helper()
	raw := `{"process_overrides": {"summary_enabled": "yes", "chunking_config": [1, 2, 3]}}`
	k.Metadata = types.JSON([]byte(raw))
}

// optionalSummaryKnowledgeRepo (defined in knowledge_post_process_summary_test.go)
// embeds the repository interface but only implements UpdateKnowledgeColumn
// (singular). The #136 fail-closed path writes parse_status + error_message in
// one call, so the fixture needs the plural form too.
func (r *optionalSummaryKnowledgeRepo) UpdateKnowledgeColumns(
	_ context.Context, _ string, values map[string]interface{},
) error {
	if v, ok := values["parse_status"].(string); ok {
		r.knowledge.ParseStatus = v
	}
	if v, ok := values["error_message"].(string); ok {
		r.knowledge.ErrorMessage = v
	}
	return nil
}

// --- 1. post-process Handle: terminal failure, span failed, no retries ---

func TestPostProcessOverridesInvalidFailsClosed(t *testing.T) {
	knowledge := &types.Knowledge{
		ID: "doc", TenantID: 7, KnowledgeBaseID: "kb", ParseStatus: types.ParseStatusProcessing,
	}
	corruptOverridesMetadata(t, knowledge)
	repo := &optionalSummaryKnowledgeRepo{
		wikiEnqueueFailureKnowledgeRepo: wikiEnqueueFailureKnowledgeRepo{knowledge: knowledge},
	}
	tracker, spanDB := setupSpanTrackerTest(t)
	ctx := types.WithTaskRetryMetadata(context.Background(), 0, 3)
	_, attempt, err := tracker.OpenAttempt(ctx, knowledge.ID, "")
	require.NoError(t, err)
	tracker.BeginStage(ctx, knowledge.ID, attempt, types.StagePostProcess, nil)
	kb := &types.KnowledgeBase{ID: "kb", TenantID: 7, Type: types.KnowledgeBaseTypeDocument}
	queue := &wikiEnqueueFailureTaskQueue{}
	svc := &KnowledgePostProcessService{
		knowledgeRepo: repo,
		spanTracker:   tracker,
		kbService:     &wikiEnqueueFailureKBService{kb: kb},
		chunkRepo:     &wikiEnqueueFailureChunkRepo{chunks: nil},
		taskEnqueuer:  queue,
	}
	payload, err := json.Marshal(types.KnowledgePostProcessPayload{
		TenantID: 7, KnowledgeID: "doc", KnowledgeBaseID: "kb", Attempt: attempt,
	})
	require.NoError(t, err)
	err = svc.Handle(ctx, asynq.NewTask(types.TypeKnowledgePostProcess, payload))
	// SkipRetry: retrying corrupted metadata cannot heal it.
	require.ErrorIs(t, err, asynq.SkipRetry)
	require.Empty(t, queue.taskTypes, "no enrichment tasks may be enqueued")
	require.Equal(t, types.ParseStatusFailed, knowledge.ParseStatus,
		"row must not stay processing — nothing else would move it out")

	var span types.KnowledgeProcessingSpan
	require.NoError(t, spanDB.Where("knowledge_id = ? AND name = ?", "doc", types.StagePostProcess).
		Order("attempt DESC").First(&span).Error)
	assert.Equal(t, types.SpanStatusFailed, span.Status)
	assert.Equal(t, "OVERRIDES_INVALID", span.ErrorCode)
}

// --- 2. qgen batch: task returns error, exitStatus overrides_invalid ---

func TestQgenBatchOverridesInvalidReturnsError(t *testing.T) {
	f, _, _ := newQgenFixture(t)
	// The fixture's "doc" row carries no overrides metadata; corrupt it.
	doc, err := f.repo.GetKnowledgeByID(f.ctx, 7, "doc")
	require.NoError(t, err)
	require.NotNil(t, doc)
	corruptOverridesMetadata(t, doc)
	require.NoError(t, f.repo.UpdateKnowledge(f.ctx, doc))
	tracker := f.svc.spanTracker
	_, attempt, err := tracker.OpenAttempt(f.ctx, "doc", "overrides-invalid")
	require.NoError(t, err)
	tracker.BeginStage(f.ctx, "doc", attempt, types.StagePostProcess, nil)
	payload := types.QuestionGenerationPayload{
		KnowledgeID: "doc", KnowledgeBaseID: "kb", TenantID: 7, Attempt: attempt,
		ChunkIDs: []string{"qgen-chunk-ok"},
	}
	err = f.svc.processQuestionGenerationForChunks(f.ctx, nil, payload)
	require.Error(t, err, "corrupted overrides must fail the batch task")
	require.True(t, strings.Contains(err.Error(), "process_overrides"),
		"error should name the corrupted field: %v", err)
}

// --- 3. ProcessDocument: terminal failed row, no error to asynq ---

func TestProcessDocumentOverridesInvalidFailsRow(t *testing.T) {
	f := newDocumentWriteFixture(t)
	doc, err := f.repo.GetKnowledgeByID(f.ctx, 7, "doc")
	require.NoError(t, err)
	doc.ParseStatus = types.ParseStatusPending
	corruptOverridesMetadata(t, doc)
	require.NoError(t, f.repo.UpdateKnowledge(f.ctx, doc))
	// ProcessDocument loads the KB through kbService and the tenant through
	// tenantRepo — both are wired by the fixture.

	pl, err := json.Marshal(types.DocumentProcessPayload{
		TenantID: 7, KnowledgeID: "doc", KnowledgeBaseID: "kb",
	})
	require.NoError(t, err)
	err = f.svc.ProcessDocument(f.ctx, asynq.NewTask(types.TypeDocumentProcess, pl))
	// Terminal failure: no retry (metadata corruption cannot heal).
	require.NoError(t, err)
	row, err := f.repo.GetKnowledgeByID(f.ctx, 7, "doc")
	require.NoError(t, err)
	require.Equal(t, types.ParseStatusFailed, row.ParseStatus)
	require.Contains(t, row.ErrorMessage, "configuration is corrupted",
		"failure must be the overrides one, not a downstream parse error: %q", row.ErrorMessage)
}

// --- 4. resolveVLM: sync API surfaces the error instead of KB fallback ---

func TestResolveVLMOverridesInvalidReturnsError(t *testing.T) {
	knowledge := &types.Knowledge{ID: "document-1"}
	corruptOverridesMetadata(t, knowledge)
	kb := &types.KnowledgeBase{
		ID: "kb-1", VLMConfig: types.VLMConfig{Enabled: true, ModelID: "kb-model"},
	}
	svc := &ImageMultimodalService{
		kbService:     resolveVLMTestKnowledgeBaseService{kb: kb},
		knowledgeRepo: resolveVLMTestKnowledgeRepository{knowledge: knowledge},
		modelService:  &resolveVLMTestModelService{},
	}
	_, _, err := svc.resolveVLM(context.Background(), "kb-1", "document-1")
	require.Error(t, err, "corrupted overrides must surface, not fall back to the KB VLM config")
	require.True(t, strings.Contains(err.Error(), "process_overrides"),
		"error should name the corrupted field: %v", err)
}

// --- 5. the helper itself: nil/empty stays the normal path ---

func TestLoadProcessOverridesNormalPathUnchanged(t *testing.T) {
	k := &types.Knowledge{ID: "doc"}
	overrides, err := loadProcessOverrides(context.Background(), k)
	require.NoError(t, err)
	require.Nil(t, overrides, "no metadata must stay (nil, nil)")

	require.NoError(t, k.SetProcessOverrides(&types.KnowledgeProcessOverrides{
		SummaryEnabled: boolPtr(false),
	}))
	overrides, err = loadProcessOverrides(context.Background(), k)
	require.NoError(t, err)
	require.NotNil(t, overrides)
	require.NotNil(t, overrides.SummaryEnabled)
	require.False(t, *overrides.SummaryEnabled)

	overrides, err = loadProcessOverrides(context.Background(), nil)
	require.NoError(t, err)
	require.Nil(t, overrides)
}
