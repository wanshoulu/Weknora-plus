package service

import (
	"context"
	"fmt"
	"testing"

	"github.com/Tencent/WeKnora/internal/config"
	"github.com/Tencent/WeKnora/internal/models/chat"
	"github.com/Tencent/WeKnora/internal/models/embedding"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"gorm.io/gorm"
)

// #135: per-item persist failures (SetDocumentMetadata / UpdateChunk) during
// question generation were logged and dropped. The batch span still ended
// "done" and chunksProcessed counted chunks whose questions never landed, so
// a knowledge that silently lost generated questions was indistinguishable
// from one that fully succeeded.
//
// These tests pin the repaired contract:
//   - the span flips to failed (QUESTION_PERSIST_PARTIAL) when any persist
//     step fails,
//   - chunks_processed only counts chunks whose questions actually landed,
//   - the asynq return value stays nil (a retry would re-generate questions
//     for chunks that already persisted — LLM output is not deterministic,
//     so the second write would add a second, different set).

// qgenChatStub returns a canned question list for every Chat call.
type qgenChatStub struct {
	questions string
}

func (c *qgenChatStub) Chat(
	_ context.Context, _ []chat.Message, _ *chat.ChatOptions,
) (*types.ChatResponse, error) {
	return &types.ChatResponse{Content: c.questions}, nil
}

func (c *qgenChatStub) ChatStream(
	_ context.Context, _ []chat.Message, _ *chat.ChatOptions,
) (<-chan types.StreamResponse, error) {
	ch := make(chan types.StreamResponse)
	close(ch)
	return ch, nil
}

func (c *qgenChatStub) GetModelName() string { return "qgen-stub" }
func (c *qgenChatStub) GetModelID() string   { return "qgen-stub" }

// qgenModels serves the chat model and a nil embedding model (the batch
// path tolerates nil: indexing only runs when the KB needs embeddings).
type qgenModels struct {
	interfaces.ModelService
	stub chat.Chat
}

func (m *qgenModels) GetChatModel(context.Context, string) (chat.Chat, error) {
	return m.stub, nil
}

func (m *qgenModels) GetEmbeddingModel(context.Context, string) (embedding.Embedder, error) {
	return nil, nil
}

// qgenIndex records BatchIndex calls; nothing reaches it in these tests
// because the KB has no embedding model bound.
type qgenIndex struct {
	interfaces.RetrieveEngineService
	indexed []*types.IndexInfo
}

func (*qgenIndex) EngineType() types.RetrieverEngineType {
	return types.PostgresRetrieverEngineType
}

func (*qgenIndex) Support() []types.RetrieverType {
	return []types.RetrieverType{types.VectorRetrieverType}
}

func (e *qgenIndex) BatchIndex(
	_ context.Context, _ embedding.Embedder, infos []*types.IndexInfo, _ []types.RetrieverType,
) error {
	e.indexed = append(e.indexed, infos...)
	return nil
}

type qgenRegistry struct {
	interfaces.RetrieveEngineRegistry
	index *qgenIndex
}

func (r qgenRegistry) GetRetrieveEngineService(
	types.RetrieverEngineType,
) (interfaces.RetrieveEngineService, error) {
	return r.index, nil
}

// qgenFailingChunks fails UpdateChunk for the listed chunk ids.
type qgenFailingChunks struct {
	interfaces.ChunkRepository
	failIDs map[string]bool
	failed  []string
}

func (r *qgenFailingChunks) UpdateChunk(ctx context.Context, chunk *types.Chunk) error {
	if r.failIDs[chunk.ID] {
		r.failed = append(r.failed, chunk.ID)
		return fmt.Errorf("simulated persist failure for %s", chunk.ID)
	}
	return r.ChunkRepository.UpdateChunk(ctx, chunk)
}

func newQgenFixture(t *testing.T) (*documentWriteFixture, *gorm.DB, *qgenFailingChunks) {
	t.Helper()
	f := newDocumentWriteFixture(t)
	tracker, spanDB := setupSpanTrackerTest(t)
	f.svc.spanTracker = tracker
	f.svc.config = &config.Config{
		Conversation: &config.ConversationConfig{GenerateQuestionsPrompt: "generate questions"},
	}
	// Two text chunks on "doc": one persists fine, one fails on demand.
	for _, row := range []*types.Chunk{
		{ID: "qgen-chunk-ok", TenantID: 7, KnowledgeID: "doc", KnowledgeBaseID: "kb",
			ChunkType: types.ChunkTypeText, Content: "ok chunk", IndexStatus: "ready"},
		{ID: "qgen-chunk-bad", TenantID: 7, KnowledgeID: "doc", KnowledgeBaseID: "kb",
			ChunkType: types.ChunkTypeText, Content: "bad chunk", IndexStatus: "ready"},
	} {
		require.NoError(t, f.db.Create(row).Error)
	}
	failing := &qgenFailingChunks{
		ChunkRepository: f.svc.chunkRepo,
		failIDs:         map[string]bool{"qgen-chunk-bad": true},
	}
	f.svc.chunkRepo = failing
	f.svc.modelService = &qgenModels{stub: &qgenChatStub{
		questions: "1. First question\n2. Second question\n",
	}}
	f.svc.retrieveEngine = &qgenRegistry{index: &qgenIndex{}}
	return f, spanDB, failing
}

func runQgenBatch(t *testing.T, f *documentWriteFixture, chunkIDs []string) error {
	t.Helper()
	tracker := f.svc.spanTracker
	_, attempt, err := tracker.OpenAttempt(f.ctx, "doc", "qgen-persist")
	require.NoError(t, err)
	tracker.BeginStage(f.ctx, "doc", attempt, types.StagePostProcess, nil)
	payload := types.QuestionGenerationPayload{
		KnowledgeID: "doc", KnowledgeBaseID: "kb", TenantID: 7, Attempt: attempt,
		ChunkIDs: chunkIDs,
	}
	return f.svc.processQuestionGenerationForChunks(f.ctx, nil, payload)
}

func latestQgenSpan(t *testing.T, spanDB *gorm.DB, name string) (types.KnowledgeProcessingSpan, bool) {
	t.Helper()
	var span types.KnowledgeProcessingSpan
	err := spanDB.Where("knowledge_id = ? AND name = ?", "doc", name).
		Order("attempt DESC").First(&span).Error
	if err != nil {
		return types.KnowledgeProcessingSpan{}, false
	}
	return span, true
}

func TestQuestionGenerationPersistFailureFlipsSpanStatus(t *testing.T) {
	f, spanDB, failing := newQgenFixture(t)
	err := runQgenBatch(t, f, []string{"qgen-chunk-ok", "qgen-chunk-bad"})
	// asynq must NOT retry: a retry would regenerate questions for the
	// chunk that persisted (LLM output is not deterministic, so the second
	// write would add a second, different set).
	require.NoError(t, err)
	require.Equal(t, []string{"qgen-chunk-bad"}, failing.failed)

	span, found := latestQgenSpan(t, spanDB, "postprocess.question.batch[0]")
	require.True(t, found, "batch span must exist")
	assert.Equal(t, types.SpanStatusFailed, span.Status, "partial persist failure must not report success")
	assert.Equal(t, "QUESTION_PERSIST_PARTIAL", span.ErrorCode)
	assert.Contains(t, span.ErrorMessage, "failed to persist")
}

func TestQuestionGenerationAllSuccessSpanStaysDone(t *testing.T) {
	f, spanDB, failing := newQgenFixture(t)
	failing.failIDs = map[string]bool{} // nothing fails this time
	err := runQgenBatch(t, f, []string{"qgen-chunk-ok"})
	require.NoError(t, err)

	span, found := latestQgenSpan(t, spanDB, "postprocess.question.batch[0]")
	require.True(t, found)
	assert.Equal(t, types.SpanStatusDone, span.Status)
	assert.Empty(t, span.ErrorCode)
}

func TestQuestionGenerationProcessedCountsOnlyLandedChunks(t *testing.T) {
	f, spanDB, _ := newQgenFixture(t)
	err := runQgenBatch(t, f, []string{"qgen-chunk-ok", "qgen-chunk-bad"})
	require.NoError(t, err)

	span, found := latestQgenSpan(t, spanDB, "postprocess.question.batch[0]")
	require.True(t, found)
	// chunks_processed counts only chunks whose questions landed (#135).
	// FailSpan does not persist output, so the stats ride in error_detail.
	assert.Contains(t, span.ErrorDetail, "chunks_processed:1",
		"the failed chunk must not count as processed")
	assert.Contains(t, span.ErrorDetail, "chunk_update_failed:1")
	assert.Contains(t, span.ErrorDetail, "metadata_set_failed:0")
	assert.Contains(t, span.ErrorDetail, "chunks_in_batch:2")
}

func TestQuestionGenerationEveryChunkFailsStillNoRetry(t *testing.T) {
	// Pins the other half of the contract: a run where EVERY chunk fails
	// persist still returns nil to asynq (no retry storm) and the span
	// carries QUESTION_PERSIST_PARTIAL, not a bare QUESTION_FAILED.
	f, spanDB, _ := newQgenFixture(t)
	f.svc.chunkRepo = &qgenFailingChunks{
		ChunkRepository: f.svc.chunkRepo,
		failIDs:         map[string]bool{"qgen-chunk-ok": true, "qgen-chunk-bad": true},
	}
	err := runQgenBatch(t, f, []string{"qgen-chunk-ok", "qgen-chunk-bad"})
	require.NoError(t, err)

	span, found := latestQgenSpan(t, spanDB, "postprocess.question.batch[0]")
	require.True(t, found)
	assert.Equal(t, types.SpanStatusFailed, span.Status)
	assert.Equal(t, "QUESTION_PERSIST_PARTIAL", span.ErrorCode)
	assert.Contains(t, span.ErrorDetail, "chunks_processed:0")
}
