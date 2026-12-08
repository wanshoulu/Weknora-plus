package service

import (
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/require"
	"testing"
)

// #136 guard: corrupt overrides metadata in the row -> the reparse sync
// entry must fail closed with a BadRequest (client-fixable), not 500.
func TestReparseOverridesInvalidFailsClosedBadRequest(t *testing.T) {
	f := newDocumentWriteFixture(t)
	doc, err := f.repo.GetKnowledgeByID(f.ctx, 7, "doc")
	require.NoError(t, err)
	doc.Metadata = types.JSON([]byte(`{"process_overrides": {"chunking_config": [1, 2, 3], "summary_enabled": "yes"}}`))
	require.NoError(t, f.repo.UpdateKnowledge(f.ctx, doc))
	_, err = f.svc.reparseKnowledge(f.ctx, "doc", nil, false)
	require.Error(t, err)
	require.Contains(t, err.Error(), "parse process_overrides metadata")
	var appErr *apperrors.AppError
	require.ErrorAs(t, err, &appErr, "expected AppError, got %T", err)
	require.Equal(t, apperrors.ErrBadRequest, appErr.Code)
}
