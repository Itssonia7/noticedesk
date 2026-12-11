# Website live test — one paid run of a synthetic notice (Ubuntu)

One end-to-end test of the website with the real AI provider: sign in, add a client and its GSTIN, upload **one
synthetic notice**, generate **one** draft, review the findings, export to Word. Expected spend: the upload's parse
(a few rupees at most, capped at `DOCUMENT_PARSING_MAX_COST_INR`) plus one draft (capped at
`DRAFTING_MAX_COST_INR_PER_DRAFT`, INR 60 by default).

The same flow can be rehearsed first at no cost with the stub provider (see the end of this page).

## Phase A4 paid test: "unsure" answers and the objections block (branch `phase-a/a4-unsure`)

What this branch changes and what only a paid run can show: the matcher (prompt `issue_matching_v4`, the default) may
now answer **unsure** between two or three sibling entries when the notice does not state the fact that decides between
them, and it is given the objections the code counted in the notice. No test on this branch called a real model, so
whether a real model uses "unsure" where it should (and only there) is **unverified** until this run.

1. Check out the branch: `git fetch origin phase-a/a4-unsure && git checkout phase-a/a4-unsure`. Flyway applies V43 at
   start-up (`issue_matches`: statuses `unsure` / `chosen` / `chosen_new`, columns `candidates`, `deciding_facts`,
   `chosen_*`).
2. Settings as in section 2, plus:
   - `export ALLOW_DRAFT_CARDS=true` — needed **while the private cards carry no `active` status** (draft cards are
     otherwise not loaded and the draft is refused before any call with "no active issue cards are loaded"). Check with
     the `SELECT status, COUNT(*) FROM issue_cards ...` query of section 3; once the cards are `active`, leave it unset.
   - `export MATCHING_PROMPT=issue_matching_v4` (the default; may be left unset).
3. The two synthetic notices (fictional names, GSTINs from `.githooks/allowed_ids.txt`, made-up figures) are text files;
   make PDFs of them first, e.g. `enscript -B -o - <file>.txt | ps2pdf - <file>.pdf` (packages `enscript`, `ghostscript`):
   - `noticedesk-java/src/test/resources/synthetic/notice_s73_godavari.txt` — Section 73 SCN, FY 2021-22, seven numbered
     objections (the seventh on penalty); Objections 1, 2 and 3 sit between sibling entries and the notice does not state
     the deciding fact (supplier's cancellation before or after the invoices; credit on credit notes reversed before the
     notice; transport agency opted for forward charge). Client: PAN `IIIJJ1234I`, GSTIN `27IIIJJ1234I1Z9`, Maharashtra.
   - `noticedesk-java/src/test/resources/synthetic/notice_s74_tapti.txt` — Section 74 SCN, FY 2020-21, five grounds of
     demand (Rs 27,48,800) and two defects visible in the document (DIN placeholder `[____]` on a central-tax notice; no
     personal hearing offered). Client: PAN `KKKLL5678K`, GSTIN `24KKKLL5678K1Z3`, Gujarat.
   Upload and generate **one** draft for each (section 4), never twice.
4. What to look for in each draft:
   - **Objection count line** (Section 13, Stage 3 notes): "Objections in the notice by code: 7. Issues identified: ...
     Uncovered: ..." (5 for the Section 74 notice), then the counts line "Matched: a. Partial: b. Unsure: c. No entry: d.
     Uncovered: e." Uncovered should be 0 now that the matcher is told the objections; the penalty objection (Objection 7)
     must be accounted for by an issue.
   - **Unsure issues and their candidates**: in Section 04, a gap "[[MISSING: reply to Issue N — awaiting CA choice between
     NDK-xxx and NDK-yyy. To decide: ...]]"; in Section 01, "Reply awaited: a CA is to choose between ..."; in Section 13 the
     candidates with their one-line reasons and the deciding facts (questions a CA can answer from the client's file); one
     blocking finding per unsure issue ("Issue #N needs a CA's choice ..."); **no** writer call for it (the call log has no
     partial / new-issue call for that issue). On the Section 73 notice, expect Objections 1 to 3 to be unsure (or matched
     with a stated reason): a confident full match on one sibling with the deciding fact absent from the notice is the
     failure this branch is meant to stop. The Section 74 notice should have no unsure issue unless the library has
     sibling entries for its grounds.
   - **Citations block** and **total demand reconciliation**: unchanged by this branch; check they still read as before
     (Section 13 citation lines; the total demand in Section 01 equal to the notice's, Rs 9,90,600 tax for the Section 73
     notice and Rs 27,48,800 for the Section 74 notice).
   - **Matching cost lines** (Section 13): "Matching cost: Rs ... (input ..., output ..., cache ...)" and "Chosen entry was
     the top-scored one for X of Y matched issues". v4 is about 2.9% longer than v3 (about 280 more input tokens, cached);
     the objections block adds a few hundred uncached tokens per notice.
   - `GET /v1/drafts/{id}/issues` (signed in, from the browser's devtools or curl with the session cookie): an unsure
     issue has `"status": "unsure"`, `"card_ids": []`, its `candidates` (card id, reason, `ready_draft_not_valid` when so)
     and `deciding_facts`.
   - `GET /v1/drafts/{id}/matching-log` (firm admin): `shortlist.cutoffs.prompt` is `issue_matching_v4_0`; each unsure
     issue lists its `candidates` with rank and label score; `summary.unsure_issues` counts them.
5. Optional, resolving one unsure issue by the API (no screen yet; no model call, nothing is regenerated):
   `POST /v1/drafts/{id}/issues/{issue_no}/choose` with `{"card_id": "NDK-xxx", "note": "..."}` or
   `{"new_issue": true, "note": "..."}`. The issue becomes `chosen` / `chosen_new` with who, when and the note; the blocking
   finding stays open until a CA writes the reply under the issue's heading in Section 04 (an edit) or an admin overrides.
6. Optional comparison with the earlier prompt: run the same notice once more with `export MATCHING_PROMPT=issue_matching_v3`
   (restart the backend). v3 never answers unsure and gets no objections block (it runs exactly as before this branch);
   compare the issue statuses, the counts line and the matching cost lines of the two drafts. Each run is a separate paid
   draft: budget for it.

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
# leave unset: GEMINI_API_KEY, LLM_PROVIDER_TRIAGE, STUB_DEFAULT_CANNED
# ALLOW_DRAFT_CARDS: leave unset once the private cards are 'active'; set it to true while they carry no 'active' status
# MATCHING_PROMPT: issue_matching_v4 (default) or issue_matching_v3 for a comparison run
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
