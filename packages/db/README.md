# @noticedesk/db

PostgreSQL 16+ schema and migrations for NoticeDesk.

> **Source of truth from now on: the Java Flyway migrations** in
> `noticedesk-java/src/main/resources/db/migration/`. The Python backend these files were written for has been
> removed (see `docs/python-backend-removal.md`); they are kept with their schema tests (`make db-test`, CI job
> `db`) as the reference the Flyway files were ported from. New schema changes go to Flyway only. Java equivalents, by name and
> purpose: `0001`-`0017` -> `V1`-`V17` (same numbers); `0018_rag_vector_stores` -> `V20`; `0021_api_usage_logs` ->
> `V21`; `0022_legal_chunks_expiry` -> `V22`; `0023_drafts_notice_link_format` -> `V30` (same columns, CHECK, index
> and backfills); `0024_inbox_rejected_status` -> `V19` (the same `routing_status` CHECK with `rejected`) plus
> `V30` (0024's backfill of rows rejected under the old behaviour). Java-only: `V18` (documents soft delete),
> `V19`'s `routing_error` column, `V23`-`V29` (v7 drafting pipeline). Only `0023` and `0024` were compared line by
> line with their Java versions; the rest is mapped by file name.

## Migrations

Migrations are forward-only, numbered, idempotent within their own scope, and
applied in lexicographic order:

- `0001_extensions.sql` — required Postgres extensions
- `0002_tenants_users.sql` — tenant + user tables
- `0003_clients_registrations.sql` — PAN-centric client + registration tables and triggers
- `0004_matters_notices.sql` — matters and notices, with PAN/GSTIN reconciliation columns
- `0005_documents_drafts_citations.sql` — documents, drafts, citations
- `0006_audit_logs.sql` — append-only audit log with UPDATE/DELETE block trigger
- `0007_cross_adjudication_flags.sql` — cross-adjudication flags between IT and GST
- `0008_reminders_billing.sql` — reminders and billing entries
- `0009_row_level_security.sql` — RLS policies on every tenant-scoped table

## Applying migrations

Local dev (assumes `DATABASE_URL` env var pointing at a Postgres 16 instance):

```bash
make migrate
```

Or directly:

```bash
psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -f migrations/0001_extensions.sql
psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -f migrations/0002_tenants_users.sql
# ...etc
```

## Tenant context for RLS

Every connection that reads tenant data must set `app.current_tenant`:

```sql
SET app.current_tenant = '00000000-0000-0000-0000-000000000001';
```

The API does this in middleware on every request. Without it, RLS policies
filter all rows out (i.e. queries return empty).

## Tests

`tests/` contains pgTAP-style assertions runnable via `psql`:

- `tests/01_pan_format.sql`
- `tests/02_gstin_format.sql`
- `tests/03_registration_pan_consistency.sql`
- `tests/04_one_it_registration_per_client.sql`
- `tests/05_matter_registration_law.sql`
- `tests/06_audit_log_append_only.sql`
- `tests/07_tenant_isolation.sql`
