-- V33: the two notice columns the Java notice routes and the website use but no migration created.
--
-- POST /v1/notices inserts notices.issue (the one-line issue the partner types) and notices.assigned_to (the firm user
-- the notice is assigned to); GET /v1/notices, GET /v1/notices/{id} and the registration notice list return them, and
-- PATCH /v1/notices/{id} accepts them. Without the columns every new notice answered HTTP 500. Idempotent.

ALTER TABLE notices
    ADD COLUMN IF NOT EXISTS issue       TEXT,
    ADD COLUMN IF NOT EXISTS assigned_to UUID REFERENCES users (user_id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_notices_assigned_to ON notices (assigned_to);
