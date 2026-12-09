# NoticeDesk

Litigation-first tax operating system for Indian CA firms. Sprint 1: foundation scaffold (PAN-centric data model, auth, API, frontend skeleton).

> **Public repository: never commit real client data.** Real notices, GSTINs/PANs and the firm's
> catalogue live outside the repo in `$PRIVATE_SEED_DIR`. After cloning, enable the privacy hook with
> `git config core.hooksPath .githooks`. See [`docs/PRIVATE_DATA.md`](docs/PRIVATE_DATA.md).

## Repository layout

```
/apps
  /web              Next.js 14 App Router frontend
/noticedesk-java     Spring Boot backend (Java 21)
/packages
  /db               Original SQL migrations + schema tests and demo seed (reference; Flyway is the source of truth)
  /shared           TypeScript types shared by the website
  /agents           Python agent prompts and orchestration (placeholder for V2 sprints)
/infra              Terraform for AWS Mumbai
/docs               Architecture decision records
```

The backend is **`noticedesk-java`** (Spring Boot, port `9090`). Its Flyway migrations
(`noticedesk-java/src/main/resources/db/migration/`) are the schema's source of truth. The former Python backend was
removed; see [`docs/python-backend-removal.md`](docs/python-backend-removal.md).

> **Use synthetic notices only until the paid live test in [`docs/website-live-test.md`](docs/website-live-test.md)
> has passed.** The website's draft button runs the v7 pipeline (anonymised notice text, issue matching, templates,
> citation checks, per-draft cost cap) in the background. One known limit stays: at upload the client is not yet
> known, so the parse call can carry the taxpayer's and officer's names as printed on the notice (the file name is
> never sent); see the runbook.

## Identity model (non-negotiable)

PAN is the canonical identifier for every client. A client has exactly one IT
registration (`identifier_value = pan`) and zero-to-many GST registrations
(GSTIN where positions 3-12 = the client's PAN). Every notice, matter, draft,
and intelligence output resolves to a `(client_id, registration_id)` pair.

See `docs/adr/0001-pan-centric-identity-model.md`.

---

## Prerequisites

- **PostgreSQL 16+** with **pgvector** running locally
- **Node.js 18+** and `npm`
- **Java 21 + Maven**

---

## 1. Database setup

PostgreSQL 16 with the **pgvector** extension. The backend connects as a non-superuser role (`noticedesk_app`, so
row-level security applies); the extensions need a superuser, so they are created once by hand before the first
start. On a fresh Ubuntu machine:

```bash
sudo apt install -y postgresql-16 postgresql-16-pgvector      # or the PGDG packages on older releases
sudo -u postgres psql -v ON_ERROR_STOP=1 <<'SQL'
CREATE ROLE noticedesk_app LOGIN PASSWORD 'noticedesk_app';   -- dev password; use your own outside development
CREATE DATABASE noticedesk_dev OWNER noticedesk_app;
\c noticedesk_dev
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS citext;
SQL
```

On macOS (Homebrew `postgresql@16` + `pgvector`) run the same SQL with `psql postgres` as your own user, which is
the superuser there.

Flyway applies the migrations when the backend starts (step 2), as `noticedesk_app`. To start again from an empty
database, drop it and repeat the block above (the role already exists, so skip `CREATE ROLE`):

```bash
sudo -u postgres psql -c "DROP DATABASE IF EXISTS noticedesk_dev;"
```

A database migrated before the V13 migration file was edited fails Flyway's checksum validation at startup
("Migration checksum mismatch for migration version 13"): drop and recreate it as above. There is no automatic repair.

Then load demo data after the backend has started once (optional):

```bash
sudo -u postgres psql noticedesk_dev -f seed_demo.sql
```

---

## 2. Backend — Java (Spring Boot), port 9090

```bash
cd noticedesk-java
# Java 21 (not 25):
#   Ubuntu: sudo apt install -y openjdk-21-jdk maven && export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
#   macOS:  export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn spring-boot:run
```

Flyway applies all migrations automatically on startup. Health check: `GET http://localhost:9090/v1/health`

Config is in `noticedesk-java/src/main/resources/application.yml`; every setting can be overridden by an environment
variable (`DATABASE_URL`, `ANTHROPIC_API_KEY`, ...; names in [`noticedesk-java/.env.example`](noticedesk-java/.env.example)).
The AI provider defaults to the stub (`LLM_PROVIDER_PRIMARY=stub`: canned answers, nothing billed, the draft's partner
note says it is stub output) and OCR to `local` (the PDF's own text, or tesseract for a scan), so no API keys are
needed to run locally. For a free rehearsal of the whole website flow add `SPRING_PROFILES_ACTIVE=dev` and
`ALLOW_DRAFT_CARDS=true` (loads 20 development issue cards, not CA reviewed).

Run tests: `make java-test` (or `cd noticedesk-java && mvn -q test`).

v7 drafting (Java only):

- `HIGH_STAKES_SECTION_74=false` / `HIGH_STAKES_APPEAL_STAGE=false` / `HIGH_STAKES_DEMAND_THRESHOLD=` — high-stakes
  drafting mode is off by default; set to `true` / an amount to route Section 74/74A, appeal-stage or large-demand
  notices to the high-stakes writer. Off, every notice uses the normal path (code template fill, partial writer,
  new-issue writer).

PDF runner privacy path (`V7PdfPipelineRunnerTest`; details in [`docs/PRIVATE_DATA.md`](docs/PRIVATE_DATA.md), the
copy-paste laptop block in [`docs/PRODUCTION-CONFIG.md`](docs/PRODUCTION-CONFIG.md#2b-pdf-runner-on-a-laptop--local-text-anonymisation-restored-draft)):

- `OCR_PROVIDER=local` (default) — the PDF text layer through PDFBox; a scanned PDF through the system `tesseract`
  command (`apt install tesseract-ocr tesseract-ocr-eng`), refused with a clear message when it is not installed.
  Nothing is sent to any model. `gemini` (the free-tier key) is refused unless `NOTICE_ANONYMISE=off`.
- `NOTICE_ANONYMISE=on` (default) — GSTINs (also split over a line break), PANs, names (the taxpayer, vendors printed
  in capitals, the signing officer), addresses, reference numbers and other ids become same-shape placeholders before
  triage and the v7 pipeline; the outputs are restored before saving. `off` sends the real text (only with an explicit
  decision to do so).
- `NOTICE_ANONYMISE_STRICT=on` (default) — the anonymiser's self-check counts what still looks like a GSTIN, PAN,
  e-mail, phone or an upper-case business name in the anonymised text (`residual: n` in the Privacy line, token shapes
  only, never a value). A residual sets the warn flag `warn:anonymiser_residual` on the notice; with strict mode on the
  notice is stopped before any non-Anthropic provider (gemini triage) sees the text. `off` accepts the residual
  explicitly.
- `PRIVATE_SEED_DIR` (required) — `pdf/` holds the notices (`V7_PDF_NOTICES=a.pdf,b.pdf`), `results/` receives
  `<id>_ocr_anon.txt`, `<id>_anon_map.json`, `<id>_draft_anon.txt`, `<id>_draft.txt`, `<id>_draft.docx`, `<id>_summary.txt`.
- `LLM_PROVIDER_TRIAGE=anthropic` (default) / `LLM_MODEL_TRIAGE=` (default `LLM_MODEL_PARSING`, else the
  `model-parsing` default in `application.yml`, an Anthropic Haiku model id) — the document-type triage after the local
  text. Triage does **not** run on gemini unless `LLM_PROVIDER_TRIAGE=gemini` is set; either way it sees only the
  anonymised text. `OCR_PROVIDER_PRIMARY=local` also works for the app's upload path.

---

## 3. Frontend (Next.js)

From the **repo root** (this is an npm workspace — installing here links `apps/web` and `packages/shared` together):

```bash
npm install
cd apps/web
cp .env.example .env.local
npm run dev
```

Open **http://localhost:3000**

The frontend calls the **Java backend on port 9090** (`NEXT_PUBLIC_API_BASE_URL` in `.env.local`).

### Sign-in

The website signs in against the **Java backend** with an email and password. The backend stores passwords only as
bcrypt hashes and answers a successful sign-in with a short-lived signed session token in an `HttpOnly`, `Secure`,
`SameSite=Strict` cookie (`nd_session`); the website forwards that cookie on every API call and the backend checks it
on every request (signature, expiry, issuer, audience, and that the user is still active and not signed out). The user
and the firm (tenant) every `/v1` route works on come only from that session. Everything except `GET /v1/health`,
`GET /actuator/health` and `POST /v1/auth/login|logout` answers **401** without it. There is no self-registration.

Backend settings (names only; put real values in your environment or secret store, never in the repository — see
[`noticedesk-java/.env.example`](noticedesk-java/.env.example)):

- `AUTH_SESSION_SECRET` — HMAC signing secret for session tokens, at least 32 random bytes
  (`openssl rand -base64 48`). Outside `ENVIRONMENT=development`/`test`, or under a `prod`/`production` Spring profile,
  the backend **refuses to start** if it is missing, short or a known placeholder. In development a random secret is
  used when it is unset (sessions then end on every restart).
- `AUTH_SESSION_TTL_MINUTES=60` — session lifetime; a session in use is renewed after half of it, up to
  `AUTH_SESSION_MAX_HOURS=12` after the password was entered.
- `AUTH_COOKIE_SECURE=true` — set `false` only for local development over plain http in a browser that refuses Secure
  cookies on `localhost` (refused outside development/test).
- `AUTH_LOGIN_MAX_FAILURES=5` / `AUTH_LOCKOUT_MINUTES=15` — consecutive wrong passwords before the account is locked,
  and for how long; `AUTH_LOGIN_MAX_ATTEMPTS_PER_IP=30` — sign-in attempts per client address per lockout window.
  `AUTH_TRUSTED_PROXIES` — exact IPs of proxies whose `X-Forwarded-For` is believed for that client address.
- `AUTH_MIN_PASSWORD_LENGTH=12` — minimum length of a new password (at most 72 bytes, the bcrypt limit).
- `ALLOWED_ORIGINS` — the website's origin(s), e.g. `http://localhost:3000`. State-changing requests must come from
  one of them and carry `X-Requested-With: NoticeDesk` (the website's proxy adds it); this is the CSRF protection.
- `AUTH_DEV_HEADERS_ENABLED=false` — development only: trust `X-Dev-User-Id` / `X-Dev-Tenant-Id` (and optional
  `X-Dev-Role`) headers instead of a session, for curl. The backend refuses to start with it on outside
  `ENVIRONMENT=development`/`test` or under a production profile. The website never sends these headers.

Roles use the existing `users.role` column: `managing_partner` and `partner` are firm admins (they manage users and may
delete clients); `manager` and `staff` are members; `client` users cannot sign in to the firm app.

#### Creating the first admin

Set these for one start of the Java backend:

```bash
BOOTSTRAP_ADMIN_EMAIL=admin@your-firm.example
BOOTSTRAP_ADMIN_PASSWORD=<a passphrase of 12+ characters>
BOOTSTRAP_ADMIN_NAME="Your Name"            # optional
BOOTSTRAP_FIRM_NAME="Your Firm LLP"         # creates a new firm (tenant), or instead:
# BOOTSTRAP_TENANT_ID=<existing tenant uuid>  # adds the admin to an existing firm (an existing user with that
#                                             # email in the firm becomes managing_partner and gets the login)
```

On start the backend creates the firm (if `BOOTSTRAP_FIRM_NAME`), the user with role `managing_partner` and its login.
If the email can already sign in nothing is changed, so the settings are safe to leave for a restart, but remove
`BOOTSTRAP_ADMIN_PASSWORD` from the environment once the admin has signed in and changed it
(`POST /v1/auth/password`). A weak password or an unknown `BOOTSTRAP_TENANT_ID` stops the start with a message.

The admin then creates the firm's other users (each belongs to exactly that firm):

| Call | What it does |
|---|---|
| `GET /v1/users` | the firm's users |
| `POST /v1/users` `{name, email, role, password}` | new user in the admin's firm (`role`: `managing_partner`, `partner`, `manager`, `staff`) |
| `POST /v1/users/{id}/password` `{password}` | set a new password, unlock, end the user's sessions |
| `POST /v1/users/{id}/disable` / `enable` | stop / allow sign-in (disabling ends the user's sessions) |

Any user can change their own password with `POST /v1/auth/password` `{current_password, new_password}`.
`POST /v1/auth/logout` ends every session of the user.

For local development with the demo seed (`seed_demo.sql`), start the backend once with
`BOOTSTRAP_TENANT_ID=11111111-1111-1111-1111-111111111111`, the seed partner's email and a password of your choice,
then sign in at **http://localhost:3000/login**.

---

## 4. Calling the API directly (curl / Postman)

Sign in once and pass the session cookie by hand (it is `Secure`, so a curl cookie jar replays it only over https):

```bash
TOKEN=$(curl -s -D - -o /dev/null -X POST http://localhost:9090/v1/auth/login \
  -H 'Content-Type: application/json' -H 'X-Requested-With: NoticeDesk' \
  -d '{"email":"admin@your-firm.example","password":"<password>"}' \
  | sed -n 's/^[Ss]et-[Cc]ookie: nd_session=\([^;]*\).*/\1/p')

curl http://localhost:9090/v1/notices -b "nd_session=$TOKEN"
# state-changing calls also need: -H 'X-Requested-With: NoticeDesk'
```

---

## One-shot checks

```bash
make java-test     # backend tests
make web-test      # frontend typecheck + lint + build
make db-test       # schema tests for packages/db (needs a local Postgres)
```

---

## Sprint 1 scope

This sprint produces no end-user features. It produces a deployable skeleton
that subsequent sprints build on top of. Notice parsing, drafting, reminders,
WhatsApp, and any agent functionality are explicitly out of scope.

## Branch / deploy

- Feature branch: `claude/noticedesk-sprint-1-foundation-Xyr0t`
- CI: `.github/workflows/ci.yml`
