-- V30: Java equivalent of packages/db/migrations/0023_drafts_notice_link_format.sql, plus the part of
-- 0024_inbox_rejected_status.sql that V19 did not have.
--
-- 0023: link each draft to the notice it answers and record the reply format the partner chose.
-- On a matter carrying several notices the DOCX cover sheet otherwise picked "the open notice with
-- the earliest due date", which can be the wrong one. Idempotent: every step can run again.

ALTER TABLE drafts
    ADD COLUMN IF NOT EXISTS notice_id      UUID REFERENCES notices (notice_id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS format_profile TEXT;

ALTER TABLE drafts
    DROP CONSTRAINT IF EXISTS drafts_format_profile_check;
ALTER TABLE drafts
    ADD CONSTRAINT drafts_format_profile_check
    CHECK (
        format_profile IS NULL
        OR format_profile IN ('full_submission', 'tabular_reconciliation', 'adjournment')
    );

CREATE INDEX IF NOT EXISTS idx_drafts_notice ON drafts (notice_id);

-- Backfill: unambiguous only, matters with exactly one notice.
UPDATE drafts d
SET notice_id = n.notice_id
FROM (
    SELECT matter_id, MIN(notice_id::TEXT)::UUID AS notice_id
    FROM notices
    GROUP BY matter_id
    HAVING COUNT(*) = 1
) n
WHERE d.notice_id IS NULL AND d.matter_id = n.matter_id;

UPDATE drafts SET format_profile = 'full_submission' WHERE format_profile IS NULL;

-- 0024: V19 already widened documents_inbox.routing_status with 'rejected' (same CHECK as 0024).
-- Missing on the Java side was 0024's backfill: rows rejected under the old Python behaviour kept
-- routing_status 'manual_assignment' and carried {"rejected": true, ...} in routing_anomaly_details.
UPDATE documents_inbox
SET routing_status = 'rejected'
WHERE routing_status <> 'routed'
  AND (routing_anomaly_details ->> 'rejected')::BOOLEAN IS TRUE;
