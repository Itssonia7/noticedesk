# Website live test — one paid run of a synthetic notice (Ubuntu)

One end-to-end test of the website with the real AI provider: sign in, add a client and its GSTIN, upload **one
synthetic notice**, generate **one** draft, review the findings, export to Word. Expected spend: the upload's parse
(a few rupees at most, capped at `DOCUMENT_PARSING_MAX_COST_INR`) plus one draft (capped at
`DRAFTING_MAX_COST_INR_PER_DRAFT`, INR 60 by default).

The same flow can be rehearsed first at no cost with the stub provider (see the end of this page).

## Never do

- **Never click "Generate draft" twice**, and never start a second run from another tab. The run continues on the
  server after the page answers; a second click is refused (409), but a retry after a failure is a new paid run — read
  the failure reason first.
- **Never set a Gemini key** (`GEMINI_API_KEY`) for this test. The Triage button always uses Gemini; leave it unset
  so triage cannot send anything (the Triage tab then says it could not run — that is expected). Do not set
  `LLM_PROVIDER_TRIAGE=gemini` or `OCR_PROVIDER_PRIMARY=gemini`.
- **Never use a real client notice.** Use a synthetic notice made for the test (fictional taxpayer, a GSTIN from
  `.githooks/allowed_ids.txt`, fictional officer). Known limit: at upload the client is not yet known, so the parse
  call can carry the taxpayer's and the officer's names as printed on the notice. The uploaded file's name is never
  sent (the model sees `notice.pdf`).
- Never commit anything from `$PRIVATE_SEED_DIR`, the `.env` files, keys or the exported Word file.

## 1. Setup (once)

```bash
sudo apt install -y postgresql-16 postgresql-16-pgvector openjdk-21-jdk maven tesseract-ocr tesseract-ocr-eng
# Node.js 20 (e.g. from NodeSource or nvm)
git clone <the repository URL> noticedesk && cd noticedesk
git checkout base/pre-live-fixes          # or main once it is merged
git config core.hooksPath .githooks
npm install                               # repo root (workspace)
```

Database: run the block in the README, section "1. Database setup" (role `noticedesk_app`, database
`noticedesk_dev`, extensions `vector`, `pgcrypto`, `citext` created by the superuser). Start from an empty database.

## 2. Settings (placeholders only — real values stay in your shell or a file outside the repository)

Backend (`noticedesk-java`):

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ENVIRONMENT=development
export AUTH_SESSION_SECRET=<32+ random bytes, e.g. openssl rand -base64 48>
export AUTH_COOKIE_SECURE=false            # plain http on localhost only
export ALLOWED_ORIGINS=http://localhost:3000
export BOOTSTRAP_ADMIN_EMAIL=<your email>
export BOOTSTRAP_ADMIN_PASSWORD=<12+ characters>
export BOOTSTRAP_ADMIN_NAME="<your name>"
export BOOTSTRAP_FIRM_NAME="<firm name>"

export LLM_PROVIDER_PRIMARY=anthropic
export ANTHROPIC_API_KEY=<key>
export LLM_MODEL_MATCHING=<model id priced in application.yml>
export LLM_MODEL_PARTIAL_DRAFTING=<model id priced in application.yml>
export LLM_MODEL_NEW_ISSUE=<model id priced in application.yml>
export LLM_MODEL_SHORTLIST=<model id priced in application.yml>   # optional; blank = the matching model
export LLM_MODEL_PARSING=<model id priced in application.yml>     # the upload's parse; default in application.yml
# LLM_MODEL_HIGH_STAKES only matters when a HIGH_STAKES_* switch is on (all off by default)

export OCR_PROVIDER_PRIMARY=local          # the default; never stub with a real provider (refused)
export DRAFTING_MAX_COST_INR_PER_DRAFT=60  # the default
export DOCUMENT_PARSING_MAX_COST_INR=5     # the default
export INDIANKANOON_API_TOKEN=<token>      # optional: without it every citation stays NOT_CHECKED (a block finding)
export INDIANKANOON_COST_INR_PER_SEARCH=<from your plan>
export INDIANKANOON_COST_INR_PER_FRAGMENT=<from your plan>

export PRIVATE_SEED_DIR=<folder outside the repository with cards/, templates/, stage_templates/>
export SPRING_PROFILES_ACTIVE=private-seed
# leave unset: GEMINI_API_KEY, LLM_PROVIDER_TRIAGE, ALLOW_DRAFT_CARDS, STUB_DEFAULT_CANNED
```

Website (`apps/web`): `NEXT_PUBLIC_API_BASE_URL=http://localhost:9090` (in `apps/web/.env.local`, from
`.env.example`).

## 3. Start and check the catalogue

```bash
cd noticedesk-java && mvn spring-boot:run 2>&1 | tee ~/noticedesk-backend.log     # terminal 1
cd apps/web && npm run build && npm run start                                     # terminal 2
```

In the backend log, before anything else:

- `private seed loaded: N issue card(s), N reply template(s), N stage template(s)`, then `Started NoticedeskApiApplication`;
- **no** `draft_preflight:` warning. One means a model setting is missing or unpriced, OCR is the stub, or similar:
  fix it and restart. (The same check refuses the draft at zero cost.)

Check the cards:

```bash
sudo -u postgres psql noticedesk_dev -c "SELECT status, COUNT(*) FROM issue_cards GROUP BY status;"
```

There must be `active` cards. With none, the draft is refused before any call with "no active issue cards are
loaded" and the counts by status.

## 4. Click path (exact labels)

1. http://localhost:3000/login — **Email**, **Password**, **Sign in**. The top bar shows your name and role, the
   sidebar the firm name.
2. **Clients** → **Add client** → **PAN**, **Legal name**, **Entity type** → **Save client**.
3. Open the client → **Add GST registration** → GSTIN → **Save registration**.
4. Sidebar **Upload notice** → the **Upload notices** dialog opens → choose the synthetic PDF. Close the dialog.
   The inbox row turns to **Routed · <client> · <state> GST** within a few seconds. A parse problem shows on the row
   in red ("Parsing stopped: ..."); a row is never parsed more than 3 times.
5. Open the notice (Dashboard → its row, or from the client) → tab **Draft reply** → optionally tone, format and
   **Partner instructions (optional)** → **Generate draft** — **once**.
6. The card says "This can take several minutes. You can leave this page". The draft appears by itself; a stopped run
   shows "The last draft run (vN) stopped." with the reason (also after a reload).
7. **Draft checks**: blocking findings stop export and approval. As the firm admin, **Override…** → a reason (10+
   characters) → confirm.
8. **Export to Word** → **Filing version** (also Client review / Internal review).

## 5. What to watch in the backend log

| Step | Lines |
|---|---|
| Upload | `inbox_parse.start ... attempt=1/3` exactly **once**, `Logged API Usage: step=document_parsing ... costInr=`, `inbox_parse.routing_done ... status=routed`, `inbox_parse.evidence_indexed` |
| Draft start | `v7_draft_started ... (background)`; the POST answers 202 at once |
| During the run | `draft_run ... Privacy: anonymised ...`, one `[call-check] step=... allowed` per model / IndianKanoon call |
| End | `v7_draft_complete ... cost_inr=...`, or `v7_draft_failed ... reason=...`; a `[call-refused]` line names the call, the amount spent so far and the cap |

Spend per call afterwards:

```bash
sudo -u postgres psql noticedesk_dev -c "SELECT created_at, step, model, cost_inr FROM api_usage_logs ORDER BY created_at;"
```

If the run fails, read the reason before doing anything; do not retry until the cause is fixed. If the server
restarts during a run, that run is marked failed at startup ("The server restarted while this draft was being
generated ...").

## Free rehearsal first (stub provider)

Same steps with `LLM_PROVIDER_PRIMARY=stub` (the default), no keys, `SPRING_PROFILES_ACTIVE=dev` and
`ALLOW_DRAFT_CARDS=true` instead of the private seed. The parse reads the GSTIN off the PDF's text, matching and the
writers answer with canned text, nothing is billed, and the draft's partner note starts with "STUB OUTPUT - NOT A
REAL DRAFT".
