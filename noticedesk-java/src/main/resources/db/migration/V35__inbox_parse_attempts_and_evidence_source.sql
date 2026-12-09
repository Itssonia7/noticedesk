-- V35: inbox parse attempts / failure reason, and the evidence chunks of an uploaded notice.
--
-- 1. documents_inbox.parse_attempts counts every model parse started for the row. The parse service claims a row
--    only while parse_attempts is below a small fixed limit, so no row can be parsed by a model more than that many
--    times whatever else goes wrong; a row that reaches the limit is set to parse_status = 'failed' with
--    parse_error saying why (shown in the inbox).
-- 2. evidence_chunks.document_id references documents(document_id), but an uploaded notice lives in
--    documents_inbox, not documents. The indexing of an uploaded notice used to put the inbox id in document_id,
--    which violated the foreign key. The constraint is right for chunks of a matter document, so it stays; chunks
--    of an uploaded notice now carry the inbox row in their own column, source_inbox_id, and document_id NULL.

ALTER TABLE documents_inbox
    ADD COLUMN IF NOT EXISTS parse_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS parse_error    TEXT;

ALTER TABLE evidence_chunks
    ADD COLUMN IF NOT EXISTS source_inbox_id UUID REFERENCES documents_inbox (inbox_id) ON DELETE CASCADE;

CREATE INDEX IF NOT EXISTS idx_evidence_chunks_source_inbox ON evidence_chunks (source_inbox_id);
