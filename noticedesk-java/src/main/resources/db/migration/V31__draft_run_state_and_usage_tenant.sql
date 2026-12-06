-- V31: what the website's draft button needs to run the v7 pipeline in production.
--
-- 1. api_usage_logs: ApiUsageLogService has always inserted tenant_id, but no migration created it, so every
--    usage row failed to insert and no cost was recorded. Add it, plus draft_id so the cost of one draft run
--    can be summed (a notice can have several drafts).
-- 2. drafts: a v7 run takes minutes and can stop part-way (cost cap, model failure, no issues found). The row
--    is created as 'generating' before the run and ends as 'draft' (complete) or 'failed' with a reason the
--    website can show; it is never saved half-written as a complete draft. cost_inr records the run's spend.
-- Idempotent: every step can run again.

ALTER TABLE api_usage_logs
    ADD COLUMN IF NOT EXISTS tenant_id UUID,
    ADD COLUMN IF NOT EXISTS draft_id  UUID;

CREATE INDEX IF NOT EXISTS idx_api_usage_logs_draft ON api_usage_logs (draft_id);
CREATE INDEX IF NOT EXISTS idx_api_usage_logs_notice ON api_usage_logs (notice_id);

ALTER TABLE drafts
    ADD COLUMN IF NOT EXISTS failure_reason TEXT,
    ADD COLUMN IF NOT EXISTS cost_inr       NUMERIC(10, 4);

ALTER TABLE drafts
    DROP CONSTRAINT IF EXISTS drafts_status_check;
ALTER TABLE drafts
    ADD CONSTRAINT drafts_status_check
    CHECK (status IN ('generating', 'failed', 'draft', 'partner_review', 'client_review', 'final', 'filed'));
