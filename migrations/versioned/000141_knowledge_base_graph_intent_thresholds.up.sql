-- Per-KB intent-engine threshold overrides. 0 (the default for rows written
-- before this migration) means "not configured": the Go layer omits the field
-- from the engine request so the engine applies its own default (55 / 40).
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS graph_intent_match_threshold INTEGER;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS graph_intent_clarify_threshold INTEGER;
