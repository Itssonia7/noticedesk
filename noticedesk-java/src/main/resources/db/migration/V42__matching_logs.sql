-- V42__matching_logs.sql
-- One matching log per draft run, so the matching step can be measured: the shortlist as shown to the matcher (per card
-- its id, label score, rank and whether the AI title pass kept or added it, with the cutoff settings in force), the
-- usage and cost of the title pass and of the matching call (tokens, max_tokens, effort, retry, duration, INR split into
-- input / output / cache), and per issue the rank and score of the chosen card and of each alternate. Ids, numbers and
-- settings only: no prompt text, no notice text, restored real values only. Read by an admin through
-- GET /v1/drafts/{id}/matching-log.

CREATE TABLE IF NOT EXISTS matching_logs (
    log_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         UUID NOT NULL REFERENCES tenants (tenant_id) ON DELETE RESTRICT,
    notice_id         UUID NOT NULL REFERENCES notices (notice_id) ON DELETE CASCADE,
    draft_id          UUID NOT NULL REFERENCES drafts (draft_id) ON DELETE CASCADE,
    shortlist         JSONB NOT NULL DEFAULT '{}'::jsonb,
    calls             JSONB NOT NULL DEFAULT '{}'::jsonb,
    issues            JSONB NOT NULL DEFAULT '[]'::jsonb,
    summary           JSONB NOT NULL DEFAULT '{}'::jsonb,
    cost_inr          NUMERIC(12, 4),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_matching_logs_draft ON matching_logs (draft_id);
CREATE INDEX IF NOT EXISTS idx_matching_logs_tenant ON matching_logs (tenant_id);

ALTER TABLE matching_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE matching_logs FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON matching_logs;
CREATE POLICY tenant_isolation ON matching_logs FOR ALL
    USING (tenant_id = current_tenant_id())
    WITH CHECK (tenant_id = current_tenant_id());

GRANT SELECT, INSERT, UPDATE, DELETE ON matching_logs TO noticedesk_app;
