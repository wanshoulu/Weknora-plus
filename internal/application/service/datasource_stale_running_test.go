package service

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"github.com/Tencent/WeKnora/internal/application/repository"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"gorm.io/driver/sqlite"
	"gorm.io/gorm"
)

// newStaleRunningFixture builds a minimal sqlite-backed SyncLogRepository with
// one data source and three logs: a stale running log (started 48h ago), a
// fresh running log (started just now), and a terminal success log.
func newStaleRunningFixture(t *testing.T) (*gorm.DB, interfaces.SyncLogRepository, string) {
	t.Helper()
	db, err := gorm.Open(sqlite.Open(filepath.Join(t.TempDir(), "weknora.db")), &gorm.Config{})
	require.NoError(t, err)
	require.NoError(t, db.AutoMigrate(&types.DataSource{}, &types.SyncLog{}))

	dsRepo := repository.NewDataSourceRepository(db)
	syncLogRepo := repository.NewSyncLogRepository(db)
	ds := &types.DataSource{
		ID:              "ds-stale",
		TenantID:        1,
		KnowledgeBaseID: "kb-stale",
		Name:            "stale running",
		Type:            types.ConnectorTypeFeishu,
		Status:          types.DataSourceStatusActive,
		SyncSchedule:    "0 0 * * * *",
	}
	stale := &types.SyncLog{
		ID:           "log-stale-running",
		DataSourceID: ds.ID,
		TenantID:     ds.TenantID,
		Status:       types.SyncLogStatusRunning,
		StartedAt:    time.Now().UTC().Add(-48 * time.Hour),
	}
	fresh := &types.SyncLog{
		ID:           "log-fresh-running",
		DataSourceID: ds.ID,
		TenantID:     ds.TenantID,
		Status:       types.SyncLogStatusRunning,
		StartedAt:    time.Now().UTC().Add(-1 * time.Hour),
	}
	done := &types.SyncLog{
		ID:           "log-done",
		DataSourceID: ds.ID,
		TenantID:     ds.TenantID,
		Status:       types.SyncLogStatusSuccess,
		StartedAt:    time.Now().UTC().Add(-48 * time.Hour),
	}
	require.NoError(t, dsRepo.Create(context.Background(), ds))
	require.NoError(t, syncLogRepo.Create(context.Background(), stale))
	require.NoError(t, syncLogRepo.Create(context.Background(), fresh))
	require.NoError(t, syncLogRepo.Create(context.Background(), done))
	return db, syncLogRepo, ds.ID
}

// Guard 1: FailStaleRunningLogs closes only the stale running log; fresh
// running and terminal logs are untouched. Closed rows carry failed status,
// a finished timestamp and an explanatory message.
func TestFailStaleRunningLogsClosesOnlyStaleLogs(t *testing.T) {
	_, repo, _ := newStaleRunningFixture(t)

	closed, err := repo.FailStaleRunningLogs(context.Background(), 24*time.Hour)
	require.NoError(t, err)
	assert.EqualValues(t, 1, closed)

	ctx := context.Background()
	stale, err := repo.FindByID(ctx, "log-stale-running")
	require.NoError(t, err)
	assert.Equal(t, types.SyncLogStatusFailed, stale.Status)
	require.NotNil(t, stale.FinishedAt)
	assert.Contains(t, stale.ErrorMessage, "stale running")

	fresh, err := repo.FindByID(ctx, "log-fresh-running")
	require.NoError(t, err)
	assert.Equal(t, types.SyncLogStatusRunning, fresh.Status)
	assert.Nil(t, fresh.FinishedAt)

	done, err := repo.FindByID(ctx, "log-done")
	require.NoError(t, err)
	assert.Equal(t, types.SyncLogStatusSuccess, done.Status)
}

// Guard 2: the scheduler's layer-1 overlap gate recovers after housekeeping.
// Uses a dedicated fixture holding ONLY a stale running log — mirroring the
// production failure mode where a worker crash after Asynq exhausts its
// retries leaves one running row that would otherwise block every future
// scheduled sync for the source forever. The sweep must clear that block.
func TestHasRunningSyncUnblockedAfterStaleSweep(t *testing.T) {
	db, repo, dsID := newStaleRunningFixture(t)
	ctx := context.Background()
	require.NoError(t, db.WithContext(ctx).
		Where("id = ?", "log-fresh-running").
		Delete(&types.SyncLog{}).Error)

	blocked, err := repo.HasRunningSync(ctx, dsID)
	require.NoError(t, err)
	assert.True(t, blocked, "stale running log must block before recovery")

	_, err = repo.FailStaleRunningLogs(ctx, 24*time.Hour)
	require.NoError(t, err)

	blocked, err = repo.HasRunningSync(ctx, dsID)
	require.NoError(t, err)
	assert.False(t, blocked, "source must be syncable again after recovery")
}

// Guard 3: a shorter window than the stale log's age keeps it running —
// the cutoff arithmetic, not the status, decides what is swept.
func TestFailStaleRunningLogsRespectsAgeWindow(t *testing.T) {
	_, repo, _ := newStaleRunningFixture(t)

	closed, err := repo.FailStaleRunningLogs(context.Background(), 72*time.Hour)
	require.NoError(t, err)
	assert.EqualValues(t, 0, closed, "48h-old log must survive a 72h window")

	log, err := repo.FindByID(context.Background(), "log-stale-running")
	require.NoError(t, err)
	assert.Equal(t, types.SyncLogStatusRunning, log.Status)
}
