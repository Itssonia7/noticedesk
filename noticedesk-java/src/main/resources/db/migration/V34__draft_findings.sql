-- V34: draft check findings that block a draft (base step 7).
--
-- draft_flags (V25) held one row per check run and was never read. It now also holds the draft's FINDINGS: one row per
-- problem (a failed check, or one item of it), with a severity (blocking / warning), a plain-English message, the place
-- in the draft, and a status. A draft with an open blocking finding cannot be exported, approved or marked final.
--   open        the problem is in the draft
--   closed      the edited text passes the check again (closed_at, closed_reason)
--   overridden  a firm admin accepted it with a written reason (overridden_by, overridden_at, override_reason)
-- Rows of the old shape (finding_key NULL) are the check log of earlier drafts and are not findings.
-- drafts.check_context: what the deterministic checks need to run again on edited text (notice provision, stage
-- template, the matched issues); drafts.findings_checked_at: when the draft's findings were computed (NULL = a draft
-- made before this change: its findings are computed on first use). Idempotent.

ALTER TABLE draft_flags
    ADD COLUMN IF NOT EXISTS finding_key     TEXT,
    ADD COLUMN IF NOT EXISTS message         TEXT,
    ADD COLUMN IF NOT EXISTS section_num     INT,
    ADD COLUMN IF NOT EXISTS location        TEXT,
    ADD COLUMN IF NOT EXISTS status          TEXT NOT NULL DEFAULT 'open',
    ADD COLUMN IF NOT EXISTS closed_at       TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS closed_reason   TEXT,
    ADD COLUMN IF NOT EXISTS override_reason TEXT,
    ADD COLUMN IF NOT EXISTS overridden_by   UUID REFERENCES users (user_id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS overridden_at   TIMESTAMPTZ;

ALTER TABLE draft_flags DROP CONSTRAINT IF EXISTS draft_flags_severity_check;
ALTER TABLE draft_flags
    ADD CONSTRAINT draft_flags_severity_check CHECK (severity IN ('block', 'warn', 'info', 'blocking', 'warning'));

ALTER TABLE draft_flags DROP CONSTRAINT IF EXISTS draft_flags_status_check;
ALTER TABLE draft_flags
    ADD CONSTRAINT draft_flags_status_check CHECK (status IN ('open', 'closed', 'overridden'));

-- an override always says who and why
ALTER TABLE draft_flags DROP CONSTRAINT IF EXISTS draft_flags_override_complete;
ALTER TABLE draft_flags
    ADD CONSTRAINT draft_flags_override_complete CHECK (
        status <> 'overridden'
        OR (overridden_by IS NOT NULL AND overridden_at IS NOT NULL AND length(btrim(coalesce(override_reason, ''))) > 0)
    );

CREATE UNIQUE INDEX IF NOT EXISTS idx_draft_flags_finding
    ON draft_flags (draft_id, finding_key) WHERE finding_key IS NOT NULL;

ALTER TABLE drafts
    ADD COLUMN IF NOT EXISTS check_context       JSONB,
    ADD COLUMN IF NOT EXISTS findings_checked_at TIMESTAMPTZ;
