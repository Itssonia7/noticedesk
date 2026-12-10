-- V37__issue_matches_detail.sql
-- issue_matches holds one row per issue of every draft run (V23 created the table). The website reads them through
-- GET /v1/drafts/{id}/issues, so each row now also carries the issue's kind, the notice paragraphs it answers, the
-- alternate cards, the "not this if" checks, the facts to confirm with the client and which writer produced the
-- section. Stored text is the restored (real-value) text.

ALTER TABLE issue_matches
    ADD COLUMN IF NOT EXISTS kind               VARCHAR(20),
    ADD COLUMN IF NOT EXISTS alternate_card_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS notice_paras       JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS not_this_if        JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS facts_to_confirm   JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS writer             VARCHAR(30);

CREATE INDEX IF NOT EXISTS idx_issue_matches_draft ON issue_matches (draft_id);
