package service

import (
	"context"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #137 guards: config/content skips must NOT write summary_status="failed".
// The span for these branches records outcome "skipped" (no_summary_model /
// no_text_chunks); a "failed" row next to a skipped span contradicts itself
// and shows users an error they cannot act on.

// noModelKBService returns a KB without a summary model configured.
type noModelKBService struct {
	interfaces.KnowledgeBaseService
	kb *types.KnowledgeBase
}

func (s *noModelKBService) GetKnowledgeBaseByID(_ context.Context, _ string) (*types.KnowledgeBase, error) {
	return s.kb, nil
}

// summaryColumnCapture records single-column writes of summary_status.
type summaryColumnCapture struct {
	interfaces.KnowledgeRepository
	knowledge  *types.Knowledge
	lastColumn string
	lastValue  interface{}
}

func (r *summaryColumnCapture) GetKnowledgeByID(_ context.Context, _ uint64, _ string) (*types.Knowledge, error) {
	k := *r.knowledge
	return &k, nil
}

func (r *summaryColumnCapture) UpdateKnowledgeColumn(_ context.Context, _ string, column string, value interface{}) error {
	r.lastColumn = column
	r.lastValue = value
	return nil
}

func (r *summaryColumnCapture) UpdateKnowledgeColumns(_ context.Context, _ string, values map[string]interface{}) error {
	if v, ok := values["summary_status"]; ok {
		r.lastColumn = "summary_status"
		r.lastValue = v
	}
	return nil
}

func (r *summaryColumnCapture) FinalizeSubtask(context.Context, string, int) (int, bool, error) {
	return 0, false, nil
}

func TestSummaryNoModelConfiguredSkipsNotFails(t *testing.T) {
	repo := &summaryColumnCapture{knowledge: summaryKnowledge()}
	svc := &knowledgeService{
		repo:      repo,
		kbService: &noModelKBService{kb: &types.KnowledgeBase{ID: "kb-1", TenantID: 1, SummaryModelID: ""}},
	}

	err := svc.ProcessSummaryGeneration(context.Background(), summaryGenerationTask(t))

	require.NoError(t, err)
	require.Equal(t, "summary_status", repo.lastColumn, "expected a summary_status single-column write")
	assert.Equal(t, types.SummaryStatusNone, repo.lastValue,
		"unconfigured summary model must write none (skip), not failed (#137)")
}

func TestSummaryNoTextChunksSkipsNotFails(t *testing.T) {
	repo := &summaryColumnsRepo{t: t, knowledge: summaryKnowledge()}
	svc := &knowledgeService{
		repo:         repo,
		kbService:    &reparseFailureKBService{kb: summaryKB()},
		chunkService: &emptySummaryChunkService{},
	}

	err := svc.ProcessSummaryGeneration(context.Background(), summaryGenerationTask(t))

	require.NoError(t, err)
	require.NotEmpty(t, repo.writes)
	last := repo.writes[len(repo.writes)-1]
	assert.Equal(t, types.SummaryStatusNone, last["summary_status"],
		"no text chunks must write none (skip), not failed (#137)")
}

// emptySummaryChunkService returns no chunks at all (the async path's
// ListChunksByKnowledgeID goes through the chunk service, not the repo).
type emptySummaryChunkService struct{ wikiEnqueueFailureChunkService }

func (emptySummaryChunkService) ListChunksByKnowledgeID(context.Context, string) ([]*types.Chunk, error) {
	return nil, nil
}

// noopTaskEnqueuer is never reached in the no-model branch but satisfies the
// dependency signature.
type noopTaskEnqueuer struct{ interfaces.TaskEnqueuer }

func TestEnqueueSummaryRefreshNoModelClearsNotFails(t *testing.T) {
	cap := &summaryColumnCapture{
		knowledge: &types.Knowledge{
			ID: "k-1", TenantID: 1, KnowledgeBaseID: "kb-1",
			SummaryStatus: types.SummaryStatusCompleted,
		},
	}
	noopEnqueuer := &noopTaskEnqueuer{}
	kbReader := &noModelKBService{kb: &types.KnowledgeBase{ID: "kb-1", TenantID: 1, SummaryModelID: ""}}

	err := enqueueSummaryRefresh(context.Background(), cap, noopEnqueuer, kbReader, nil, cap.knowledge)

	require.Error(t, err, "unconfigured model must still report why nothing was enqueued")
	assert.Contains(t, err.Error(), "summary model is not configured")
	assert.Equal(t, "summary_status", cap.lastColumn)
	assert.Equal(t, types.SummaryStatusNone, cap.lastValue,
		"refresh enqueue with no model must clear to none, not mark failed (#137)")
}
