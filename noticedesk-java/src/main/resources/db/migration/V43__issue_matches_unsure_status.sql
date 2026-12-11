-- V43__issue_matches_unsure_status.sql
-- Phase A4. The matcher may answer 'unsure' for an issue: two or three shortlisted cards plausibly fit and the notice does
-- not state the fact that decides between them. Such an issue is never written; its row keeps the candidates (card id,
-- the matcher's one-line reason, and why the card's ready draft is not valid for the notice when so) and the deciding
-- facts (questions a CA answers from the client's file). A signed-in member of the firm then chooses through
-- POST /v1/drafts/{id}/issues/{issue_no}/choose: a card ('chosen') or a new issue ('chosen_new'), with who, when and a note.
-- V41 allowed only 'full', 'partial', 'none' and 'uncovered'.

ALTER TABLE issue_matches DROP CONSTRAINT IF EXISTS issue_matches_status_check;
ALTER TABLE issue_matches ADD CONSTRAINT issue_matches_status_check
    CHECK (status IN ('full', 'partial', 'none', 'uncovered', 'unsure', 'chosen', 'chosen_new'));

ALTER TABLE issue_matches
    ADD COLUMN IF NOT EXISTS candidates     JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS deciding_facts JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS chosen_card_id VARCHAR(50),
    ADD COLUMN IF NOT EXISTS chosen_by      UUID REFERENCES users (user_id),
    ADD COLUMN IF NOT EXISTS chosen_at      TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS chosen_note    TEXT;
