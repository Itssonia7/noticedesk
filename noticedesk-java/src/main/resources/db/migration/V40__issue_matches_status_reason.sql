-- V40__issue_matches_status_reason.sql
-- Why an issue ended with its status, in plain English, and the library entry the system proposed when that entry was
-- not used: a ready draft outside its validity for the notice (period, section or stage) leaves the issue with status
-- 'none' and keeps the card here as the proposed entry; a card the matcher was not shown is rejected (V39) and the
-- reason is stored here too.

ALTER TABLE issue_matches
    ADD COLUMN IF NOT EXISTS proposed_card_id VARCHAR(50),
    ADD COLUMN IF NOT EXISTS status_reason    TEXT;
