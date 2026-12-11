-- V41__issue_matches_uncovered_status.sql
-- An objection the code counts in the notice text that no issue the matcher returned covers is stored as its own
-- issue_matches row with status 'uncovered' (kind 'demand', writer 'partner'): no writer is called for it, the reply
-- carries a marked gap, and a blocking finding names it. V23 allowed only 'full', 'partial' and 'none'.

ALTER TABLE issue_matches DROP CONSTRAINT IF EXISTS issue_matches_status_check;
ALTER TABLE issue_matches ADD CONSTRAINT issue_matches_status_check
    CHECK (status IN ('full', 'partial', 'none', 'uncovered'));
