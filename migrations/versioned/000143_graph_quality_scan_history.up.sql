-- Quality scan history: one row per recorded scan, so the quality tab can
-- show score trends instead of only the latest in-memory result. Mirrors the
-- upstream graph-builder's quality/scans/latest.json fields the UI needs.
CREATE TABLE IF NOT EXISTS graph_quality_scans (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    kb_id VARCHAR(36) NOT NULL,
    scan_id VARCHAR(64) NOT NULL,
    generated_at TIMESTAMPTZ,
    overall INT NOT NULL,
    grade VARCHAR(4) NOT NULL DEFAULT '',
    dimension_scores JSONB NOT NULL DEFAULT '[]',
    finding_count INT NOT NULL DEFAULT 0,
    model_source VARCHAR(16) NOT NULL DEFAULT '',
    operator VARCHAR(256) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_graph_quality_scans_kb_time
    ON graph_quality_scans(tenant_id, kb_id, created_at DESC);
