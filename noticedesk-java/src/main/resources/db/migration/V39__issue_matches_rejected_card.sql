-- V39__issue_matches_rejected_card.sql
-- The matcher may only choose a card it was shown in that call (the shortlist, or the whole catalogue when the
-- shortlist is off). A chosen card that was not shown is rejected: the issue is stored with status 'none' and the
-- rejected card id is kept here, so the website and the library owner can see what the matcher proposed.

ALTER TABLE issue_matches
    ADD COLUMN IF NOT EXISTS rejected_card_id VARCHAR(50);
