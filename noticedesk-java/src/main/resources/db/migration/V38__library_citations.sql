-- V38__library_citations.sql
-- One verification record per distinct citation of a reply template (the firm's ready drafts). Case citations in a
-- template are checked ONCE on IndianKanoon by an explicit admin action (POST /v1/library/citations/verify) and the
-- result is stored here with the library entry; a draft run reads the stored result and never searches a template
-- citation. Statutes, notifications, circulars, instructions / orders, FAQs / press and other references are stored as
-- 'not_searchable'. A partner clears an advance ruling, or a case the search cannot find, by a manual verification.
--
-- Global catalogue like issue_cards / reply_templates (V23, V24): no tenant_id and no row-level security; the app
-- role reads and writes it.

CREATE TABLE IF NOT EXISTS library_citations (
    citation_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    template_id         VARCHAR(50) NOT NULL,
    template_version    INT NOT NULL,
    card_id             VARCHAR(50) NOT NULL,
    citation_text       TEXT NOT NULL,
    normalised_key      TEXT NOT NULL,
    ref_class           VARCHAR(30) NOT NULL CHECK (ref_class IN ('case_law', 'advance_ruling', 'statute', 'notification',
                            'circular', 'instruction_or_order', 'faq_or_press', 'other')),
    verify_marker       BOOLEAN NOT NULL DEFAULT FALSE,
    status              VARCHAR(30) NOT NULL DEFAULT 'unchecked' CHECK (status IN ('unchecked', 'verified', 'partial',
                            'not_found', 'verified_manually', 'not_searchable')),
    matched_title       TEXT,
    matched_court       TEXT,
    matched_date        TEXT,
    matched_url         TEXT,
    matched_doc_id      TEXT,
    check_detail        TEXT,
    checked_at          TIMESTAMPTZ,
    check_method        VARCHAR(30) CHECK (check_method IN ('indiankanoon', 'manual', 'copied', 'classifier')),
    search_count        INT NOT NULL DEFAULT 0,
    search_attempts     INT NOT NULL DEFAULT 0,
    manual_by           TEXT,
    manual_at           TIMESTAMPTZ,
    manual_source       TEXT,
    manual_note         TEXT,
    retired_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT library_citations_template_key UNIQUE (template_id, template_version, normalised_key),
    CONSTRAINT library_citations_manual_source CHECK (status <> 'verified_manually'
        OR (manual_source IS NOT NULL AND manual_note IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_library_citations_key ON library_citations (normalised_key);
CREATE INDEX IF NOT EXISTS idx_library_citations_status ON library_citations (status, ref_class);
CREATE INDEX IF NOT EXISTS idx_library_citations_card ON library_citations (card_id);

GRANT SELECT, INSERT, UPDATE, DELETE ON library_citations TO noticedesk_app;
