-- V36: at most one draft run in progress ('generating') per notice, enforced by the database.
--
-- The website now starts a draft run in the background and returns at once (POST /v1/notices/{id}/draft answers
-- 202). A second click, a second tab or a retry while a run is in progress must not start a second paid run: the
-- INSERT of a second 'generating' row for the same notice fails on this unique index and the API answers 409.
--
-- Rows left 'generating' by an earlier server (a run cut off by a restart, or by the old synchronous request timing
-- out) are set to 'failed' first, with the reason, so the index can be built. drafts is row-level secured and FORCE
-- applies to the table owner, so the policy is lifted for this one statement and put back at once.

ALTER TABLE drafts NO FORCE ROW LEVEL SECURITY;

UPDATE drafts
SET status = 'failed',
    failure_reason = COALESCE(failure_reason,
        'The server stopped while this draft was being generated, so the run never finished. Nothing was saved from it. Generate the draft again.')
WHERE status = 'generating';

ALTER TABLE drafts FORCE ROW LEVEL SECURITY;

CREATE UNIQUE INDEX IF NOT EXISTS uq_drafts_one_generating_per_notice
    ON drafts (notice_id)
    WHERE status = 'generating';
