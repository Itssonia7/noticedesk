# Production config — removing every mock

Eight surfaces are currently stubbed. This document walks each one in the
order you should tackle them. By the end you have zero mocks; the demo
banner at the top of the web app shows every provider chip in green.

For each section: **(1)** what to provision on the cloud side, **(2)** env
vars to set, **(3)** code changes if any, **(4)** how to verify.

> Quick reference — every env var that flips a mock off:
>
> | Mock today | Flip with |
> |---|---|
> | LLM stub | `LLM_PROVIDER_PRIMARY=anthropic` + `ANTHROPIC_API_KEY=…` |
> | OCR | `OCR_PROVIDER_PRIMARY=local` is the default (the PDF's text layer, tesseract for a scan; nothing sent anywhere). `google_doc_ai` / `azure_doc_intel` are not implemented in the Java backend: an upload's OCR fails with that reason. `stub` is refused whenever a real AI provider is configured |
> | Citation checks (v7 draft) | `INDIANKANOON_API_TOKEN=…` only (`CITATION_PROVIDER` is not read by the v7 path) |
> | Sign-in (Java backend) | `ENVIRONMENT=production` + `AUTH_SESSION_SECRET=…` (32+ random bytes) + `ALLOWED_ORIGINS=…` + first admin via `BOOTSTRAP_ADMIN_*` (README "Sign-in") |
> | Local storage | `STORAGE_BACKEND=s3` + `S3_DOCUMENTS_BUCKET=…` + AWS creds |
> | Inline workflow | `WORKFLOW_BACKEND=temporal` + Temporal cluster reachable |
> | Email stub | `EMAIL_INBOUND_WEBHOOK_SECRET=…` + SES configured |
> | Sentry off | `SENTRY_DSN=…` |

---

## 1. LLM provider (drafting + parsing) — Anthropic

Used by: `DocumentParsingAgent` (the parse at upload) and the v7 draft pipeline (`V7DraftPipelineService`: issue
matching, the writers) in `noticedesk-java`. Every model a v7 run could use must be set and priced
(`LLM_MODEL_MATCHING`, `LLM_MODEL_PARTIAL_DRAFTING`, `LLM_MODEL_NEW_ISSUE`, `LLM_MODEL_HIGH_STAKES` when high-stakes is
on, `LLM_MODEL_SHORTLIST` or the matching model): the draft is refused at zero cost with one message listing what is
missing. There is no fall-back to `ANTHROPIC_MODEL` for these.

The website's **Triage** button always uses the **Gemini** provider (`GEMINI_API_KEY` / `GEMINI_MODEL`), whatever
`LLM_PROVIDER_PRIMARY` and `LLM_PROVIDER_TRIAGE` say; without a Gemini key it answers that triage could not run.
(`LLM_PROVIDER_TRIAGE` applies to the PDF runner's triage below, not to the website button.)

### 1.1 Provision

- Anthropic Console (`console.anthropic.com`) → API keys → create a key
  scoped to the `claude-opus-4-7` model.
- Add a monthly spend cap (Settings → Limits). Typical Phase-1 firm spend
  for ~50 drafts/day is ₹15-25K/month at Opus 4.7 list pricing.
- Set up a billing alert at 50% / 80% / 100% of the cap.

### 1.2 Env vars

```bash
LLM_PROVIDER_PRIMARY=anthropic
LLM_PROVIDER_SECONDARY=               # leave blank or 'openai' for fallback
ANTHROPIC_API_KEY=sk-ant-…
ANTHROPIC_MODEL=claude-opus-4-7        # or claude-sonnet-4-6 for cheaper
```

### 1.3 Install the SDK

Nothing to install: the Java backend ships its Anthropic client.

### 1.4 (Recommended) Enable prompt caching

The drafting system prompt is >1024 tokens and reused on every call.
Anthropic charges 90% less on cache reads. The Java provider
(`noticedesk-java/.../service/llm/AnthropicLlmProvider.java`) already takes a
`cacheSystemPrompt` flag.

### 1.5 Verify

```bash
make demo-status                  # ANTHROPIC_API_KEY = set
```

The demo banner LLM chip flips to `Claude · claude-opus-4-7`.

---

## 2. OCR — Google Document AI primary, Azure Document Intelligence fallback

Used by: the website's upload (`DocumentController`: OCR, then the parse) and the matter documents upload.

> In the Java backend only `local`, `gemini` and `stub` exist. The Google Document AI / Azure steps below are the
> plan for a cloud OCR provider; until a client is written, `OCR_PROVIDER_PRIMARY=google_doc_ai` / `azure_doc_intel`
> makes every upload's OCR fail with "not implemented" (never a silent stub). Keep `OCR_PROVIDER_PRIMARY=local`.

### 2.1 Provision Google Document AI

- GCP Console → enable Document AI API in a project located in
  ap-south-1 (Mumbai) to satisfy DPDP residency.
- Document AI → Processors → **Create Processor** → Form Parser. Note
  the processor ID (looks like `e8c1a4b9d2f3e7a5`).
- IAM → create a service account `noticedesk-docai@<project>.iam` with
  role `Document AI API User`. Download the JSON key.
- Store the JSON key at a path the API process can read; never check it
  into git.

### 2.2 Env vars

```bash
OCR_PROVIDER_PRIMARY=google_doc_ai
OCR_PROVIDER_FALLBACK=                 # or 'azure_doc_intel' (see 2.4)
GOOGLE_DOC_AI_PROJECT_ID=your-gcp-project
GOOGLE_DOC_AI_LOCATION=asia-south1     # ap-south-1's GCP equivalent
GOOGLE_DOC_AI_PROCESSOR_ID=e8c1a4b9d2f3e7a5
GOOGLE_APPLICATION_CREDENTIALS=/etc/noticedesk/docai-sa.json
```

### 2.3 Java backend status

The Java backend does not implement `google_doc_ai` or `azure_doc_intel` yet: `OcrFactory` logs a
warning and falls back to the stub. Use `OCR_PROVIDER_PRIMARY=local` (PDF text layer + tesseract)
or `gemini` until a provider class is added.

### 2.4 (Optional) Provision Azure Document Intelligence as fallback

If Google Doc AI rate-limits or fails:

- Azure Portal → Document Intelligence resource in
  Central India region.
- Resource → Keys and Endpoint → copy `Endpoint` and `KEY 1`.

```bash
OCR_PROVIDER_FALLBACK=azure_doc_intel
AZURE_DOC_INTEL_ENDPOINT=https://noticedesk-docai.cognitiveservices.azure.com/
AZURE_DOC_INTEL_API_KEY=…
```

### 2.5 Verify

Upload a real notice PDF through `/inbox`. The inbox row should transition
`pending → in_progress → completed` within ~3-8 seconds. `documents_inbox.ocr_text`
contains real text, not "[stub OCR] notice text\nsize_bytes=…".

```bash
psql "$DATABASE_URL" -c "SELECT inbox_id, ocr_provider_used, LENGTH(ocr_text) FROM documents_inbox ORDER BY ocr_completed_at DESC LIMIT 1;"
```
Expected: `ocr_provider_used = google_doc_ai`, ocr_text length > 500.

Demo banner OCR chip flips to `google_doc_ai`.

---

## 2b. PDF runner on a laptop — local text, anonymisation, restored draft

Used by: `noticedesk-java` `V7PdfPipelineRunnerTest` (and `OCR_PROVIDER_PRIMARY=local` for the app's upload path).

The firm's gemini key is on the **free tier**, whose data may be used for training, so no client-identifying text
may reach gemini (or any model it does not have to). The PDF runner therefore never sends the PDF anywhere:

| Step | What runs | Where |
|---|---|---|
| 1. text | `OCR_PROVIDER=local` (default): PDFBox reads the text layer; a scanned PDF goes through the system `tesseract` (eng) page by page; without tesseract the run fails with "scanned PDF needs tesseract or a paid OCR provider; refusing to send raw bytes to a free-tier model" | laptop only, cost 0 |
| 2. anonymise | `NOTICE_ANONYMISE=on` (default): GSTINs (state code kept; a GSTIN split over a line break or a hyphen by the PDF text layer too, with the break kept), PANs, TAN / CIN / IEC / Aadhaar / bank account / IFSC, phones, e-mails, PIN codes, ARN / DIN / reference numbers (same shape, so the DIN defect check still works), the taxpayer ("NOTICEE COMPANY", suffix kept), other parties ("SUPPLIER n TRADERS": after "M/s", a label or the word "supplier" / "vendor", next to a GSTIN, the last upper-case name before a GSTIN, an upper-case line near a GSTIN in a table block), persons ("PERSON n", the signing officer next to the designation line or after "Sd/-" included), street addresses ("ADDRESS n", city and State kept). Amounts, dates, periods, sections, forms, officer designations, office lines, rates, HSN and invoice numbers stay. Self-check: `residual: n` in the Privacy line (what still looks like a GSTIN / PAN / e-mail / phone / upper-case business name, shapes only) | laptop only; `$PRIVATE_SEED_DIR/results/<id>_ocr_anon.txt` + `<id>_anon_map.json` |
| 3. triage | `DocumentParsingAgent` on the anonymised text, file name `notice.pdf`; provider `LLM_PROVIDER_TRIAGE` (default `anthropic`, the primary provider; `gemini` allowed because it sees placeholders only), model `LLM_MODEL_TRIAGE` (else `LLM_MODEL_PARSING`, else the `model-parsing` default) | model call, anonymised text |
| 4. v7 pipeline | shortlist, matching, template variables, writers, citation check on the anonymised text; the learned library stores the anonymised text only | model calls, anonymised text |
| 5. outputs | restored before saving: `<id>_draft.txt`, `<id>_draft.docx`, `<id>_summary.txt`; `<id>_draft_anon.txt` keeps what the models saw; the console report lines are restored too | `$PRIVATE_SEED_DIR/results/` |

Guards: a non-local `OCR_PROVIDER` with the anonymiser on is refused (`NOTICE_ANONYMISE=off` is the only way to send
real text, and that is an explicit decision); `PRIVATE_SEED_DIR` must be set and outside any git working tree (the
mapping holds the real identifiers); the commit hook and `.gitignore` reject `*_anon_map.json`, `*_ocr_anon.txt`,
`*_draft_anon.txt` and `results/*_draft.*`. The notice id is the PDF's file name: name PDFs neutrally (`scn-001.pdf`).
Residual: when the self-check finds anything left (`residual: n` > 0) the runner prints a `WARNING: anonymiser
residual: n (...)` line with token shapes only (never a value), sets the warn flag `warn:anonymiser_residual` on the
notice (check row `FLAG_ANONYMISER_RESIDUAL`, in the "Flags:" line and the summary), and with
`NOTICE_ANONYMISE_STRICT=on` (default) stops the notice before any non-Anthropic provider sees the text:
`STOPPED: the anonymiser's self-check found residual: n (...) ... No model call was made for this notice` (status
`STOPPED (anonymiser residual n, NOTICE_ANONYMISE_STRICT on)`; the run goes on to the next PDF). Anthropic calls
proceed with the flag set. Read `<id>_ocr_anon.txt`, fix the anonymiser, set `LLM_PROVIDER_TRIAGE=anthropic`, or set
`NOTICE_ANONYMISE_STRICT=off` to accept it explicitly.

### Env vars

```bash
OCR_PROVIDER=local              # local (default) | gemini (refused unless NOTICE_ANONYMISE=off)
NOTICE_ANONYMISE=on             # on (default) | off
NOTICE_ANONYMISE_STRICT=on      # on (default): a residual stops the notice before a non-Anthropic call | off
PRIVATE_SEED_DIR=$HOME/noticedesk-private   # pdf/ in, results/ out (required)
V7_PDF_NOTICES=scn-001.pdf      # comma list under $PRIVATE_SEED_DIR/pdf, or absolute paths
LLM_PROVIDER_TRIAGE=anthropic   # anthropic (default) | gemini
LLM_MODEL_TRIAGE=               # default: LLM_MODEL_PARSING, else application.yml model-parsing
```

### Copy-paste block: one PDF end to end on a Linux laptop

```bash
# --- one time -------------------------------------------------------------------------------------
sudo apt-get install -y tesseract-ocr tesseract-ocr-eng      # only needed for scanned PDFs
export PRIVATE_SEED_DIR=$HOME/noticedesk-private              # outside the repository
mkdir -p "$PRIVATE_SEED_DIR/pdf" "$PRIVATE_SEED_DIR/results"
cp ~/Downloads/<the notice>.pdf "$PRIVATE_SEED_DIR/pdf/scn-001.pdf"   # neutral file name
# local Postgres with the dev database (README "1. Database setup") and the private catalogue loaded:
#   SPRING_PROFILES_ACTIVE=private-seed mvn -f noticedesk-java/pom.xml spring-boot:run   (once, then stop it)
cd noticedesk && git config core.hooksPath .githooks

# --- every run ------------------------------------------------------------------------------------
BRANCH=base/pre-live-fixes   # the branch with the current Java backend (main once it is merged)
cd noticedesk && git fetch origin "$BRANCH" && git checkout "$BRANCH" && git pull --ff-only
export LIVE_EXPECTED_COMMIT=$(git rev-parse --short HEAD)     # the runner refuses stale code (paste the sha from PROGRESS.md to pin one)
cd noticedesk-java && mvn -q -DskipTests package              # first run downloads PDFBox; later runs can add -o

export ENABLE_E2E_TESTS=true
export V7_PDF_NOTICES=scn-001.pdf
export OCR_PROVIDER=local                 # default; shown here so nobody switches it on by accident
export NOTICE_ANONYMISE=on                # default
export NOTICE_ANONYMISE_STRICT=on         # default: residual > 0 stops the notice before any non-Anthropic call

export ANTHROPIC_API_KEY=sk-ant-...
export LLM_MODEL_MATCHING=claude-sonnet-5-5           # priced in application.yml
export LLM_MODEL_PARTIAL_DRAFTING=claude-sonnet-5-5   # the Sonnet writer
export LLM_MODEL_NEW_ISSUE=claude-sonnet-5-5
export LLM_MODEL_HIGH_STAKES=claude-sonnet-5-5        # off by default (HIGH_STAKES_*), still must be set and priced
export LLM_PROVIDER_TRIAGE=anthropic                  # default; "gemini" (free tier) sees the anonymised text only
export LLM_MODEL_TRIAGE=claude-haiku-4-5-20251001
export LLM_MODEL_SHORTLIST=claude-haiku-5-5           # the shortlist title pass (blank: the matching model); priced
export SHORTLIST_AI_REQUIRED=true                     # default: a failed title pass STOPS the notice before matching
                                                      # (block:shortlist_ai_failed); "off" matches by labels only
export INDIANKANOON_API_TOKEN=...                     # optional; without it every citation stays NOT_CHECKED (block)

export LIVE_MAX_RUN_COST_INR=150          # hard cap for the whole run
export LIVE_MAX_NOTICE_COST_INR=60        # hard cap per notice (OCR + triage + pipeline)
export LIVE_SMOKE=true                    # first PDF only; drop it for the whole V7_PDF_NOTICES list

mvn test -Dtest=V7PdfPipelineRunnerTest -DfailIfNoTests=false

ls -l "$PRIVATE_SEED_DIR/results/"       # scn-001_ocr_anon.txt, scn-001_anon_map.json, scn-001_draft_anon.txt,
                                         # scn-001_draft.txt, scn-001_draft.docx, scn-001_summary.txt
```

What to read in the console: `OCR: provider=local model=pdfbox pages=N chars=... cost INR 0.0000`, one
`Privacy: anonymised GSTINs a, PANs b, names c (...), addresses d, references e, other ids f, residual: r` line per
notice (counts only; `residual: 0` expected, anything else comes with a WARNING line naming token shapes and, under
strict mode, a STOPPED line), `Triage: document_type=...`, then the usual v7 report lines (restored) and the paths of
the saved files.

---

## 3. Citation verification — IndianKanoon

Used by: `CitationVerificationAgent.verifyAiCitations` in the v7 draft run. The v7 path reads only
`INDIANKANOON_API_TOKEN` (empty = every citation stays NOT_CHECKED, a block flag); `CITATION_PROVIDER` below is read
only by the legacy one-shot path (`DRAFTING_LEGACY_ONE_SHOT=true`).

### 3.1 Provision

- IndianKanoon → Account → API access → request a token. The free tier
  is rate-limited (~30 req/min); the paid tier is ~₹3K/month for
  unlimited.
- Note: the free tier returns search results but not paragraph text.
  `verified_paragraph_text` stays NULL on most rows. Tier 2 (Taxmann /
  SCC) is what gives paragraph-level verification — Phase 2 work.

### 3.2 Env vars

```bash
CITATION_PROVIDER=indiankanoon
INDIANKANOON_API_TOKEN=your-token-here
# real per-call prices from your IndianKanoon plan (INR); 0 = logged but free.
# Every v7 search / fragment call is logged in api_usage_logs (step ik_search / ik_fragment)
# at this price and counted against LLM_MAX_COST_INR_PER_NOTICE; past the cap the remaining
# citations are NOT_CHECKED (block flag). HTTP 401 / 403 / 429 from IndianKanoon stop the run.
INDIANKANOON_COST_INR_PER_SEARCH=0
INDIANKANOON_COST_INR_PER_FRAGMENT=0
# cases an AI writer may cite per issue (the writer prompts ask for at most 3). Extra cases stay in the text,
# are marked NOT_CHECKED ("beyond per-issue citation limit") and are never sent to IndianKanoon. 0 = no limit.
CITATIONS_MAX_PER_ISSUE=3
```

Citation-only live check (no model calls): `ENABLE_E2E_TESTS=true INDIANKANOON_API_TOKEN=... mvn test
-Dtest=CitationCheckRunnerTest` prints the status of five well-known citations (one invented, must be
NOT_FOUND), the IndianKanoon call count and the configured cost. `CITATION_CHECK_LIST="case|court|year|quoted text;..."`
overrides the list (court, year and quoted text optional; a quoted text costs one fragment call).

A cited name is matched against the IndianKanoon title after both are normalised (Pvt / Private, Ltd / Limited,
(P), Commr / Commissioner, CCE, "&" / "and", "M/s", "and others", bracketed parts, the judgment date and
initials such as "D.Y.Beathel"); the cited court against the docsource ("Supreme Court of India", "<place> High
Court", "CESTAT", "Appellate Tribunal").

### 3.3 Verify

Generate a draft. Citations in Section 06 should show real
`indiankanoon.org/doc/<id>/` URLs you can click.

```bash
psql "$DATABASE_URL" -c "SELECT case_name, status, source_url FROM citations ORDER BY verified_at DESC LIMIT 10;"
```
Expected: mix of VERIFIED + VERIFIED_PARTIAL with real URLs.

Demo banner Citations chip flips to `indiankanoon`.

---

## 4. Auth

The website and the Java backend use the Java backend's own email + password sign-in. Its settings
(`AUTH_SESSION_SECRET`, `BOOTSTRAP_ADMIN_*`, ...) and how to create the first admin are in the
README, section "Sign-in". There is no Clerk integration.

---

## 5. Storage — S3 in ap-south-1

Used by: every upload (`/v1/documents/upload`, `/v1/matters/{id}/documents`).

### 5.1 Provision

- AWS Console → S3 → **Mumbai (ap-south-1)** region only.
- Create bucket `noticedesk-documents-prod`.
  - Block all public access: yes
  - Bucket versioning: enabled
  - Default encryption: SSE-KMS with a customer-managed key
  - Object Lock: enabled (governance mode, 7-year retention default)
  - Lifecycle: transition to Glacier Deep Archive after 90 days
- Create an IAM role `noticedesk-api` with this policy on the bucket:
  ```json
  {
    "Version": "2012-10-17",
    "Statement": [
      {
        "Effect": "Allow",
        "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"],
        "Resource": "arn:aws:s3:::noticedesk-documents-prod/*"
      },
      {
        "Effect": "Allow",
        "Action": ["s3:ListBucket"],
        "Resource": "arn:aws:s3:::noticedesk-documents-prod"
      }
    ]
  }
  ```
- Attach the role to the EC2/Fargate instance running the API. Don't use
  long-lived access keys.

### 5.2 Env vars

```bash
STORAGE_BACKEND=s3
S3_DOCUMENTS_BUCKET=noticedesk-documents-prod
AWS_REGION=ap-south-1
# No AWS_ACCESS_KEY_ID — boto3 picks up the instance role.
```

### 5.3 Verify

Upload a document via the UI. Then:
```bash
aws s3 ls s3://noticedesk-documents-prod/tenants/<tenant-id>/ --recursive | head -5
```
You should see the object. Check its encryption:
```bash
aws s3api head-object --bucket noticedesk-documents-prod --key tenants/…
# Look for "ServerSideEncryption": "aws:kms"
```

Demo banner Storage chip flips to `s3`.

---

## 6. Workflow backend — Temporal

Used by: drafting, OCR pipeline, parse+route. Inline blocks the request
thread for ~60s on draft generation; Temporal moves it off-thread.

### 6.1 Provision

Two options:

**Option A — Temporal Cloud (recommended for Phase 1)**. Managed.
- Sign up at `cloud.temporal.io` → create namespace in `ap-southeast-1`
  (Singapore — closest available; Mumbai isn't yet a Temporal Cloud region).
- Generate a mTLS client cert pair.

**Option B — Self-hosted Temporal**. Run via Helm on the same Kubernetes
cluster as the API. Steeper ops burden.

### 6.2 Env vars

```bash
WORKFLOW_BACKEND=temporal
TEMPORAL_HOST=<namespace>.<region>.tmprl.cloud:7233    # Cloud
# or
TEMPORAL_HOST=temporal-frontend.temporal:7233          # self-hosted
TEMPORAL_NAMESPACE=noticedesk-prod
TEMPORAL_TASK_QUEUE=noticedesk-ocr
```

For Cloud, also set:
```bash
TEMPORAL_TLS_CERT=/etc/noticedesk/temporal.crt
TEMPORAL_TLS_KEY=/etc/noticedesk/temporal.key
```
(Not read yet: `WorkflowDispatcher` in the Java backend runs inline and has a TODO for Temporal.)

### 6.3 Code work

A Temporal dispatcher and worker must be written for the Java backend
(`noticedesk-java/.../workflow/WorkflowDispatcher.java` runs everything inline today).

### 6.4 Frontend change

Already done without Temporal: `POST /v1/notices/{id}/draft` answers 202 with `draft_id` and `status: generating`
and the run continues on a background executor in the backend; the website polls `GET /v1/drafts/{id}/status`
every 5 s until `draft` or `failed` (the reason is stored on the row). One run in progress per notice is enforced by
a unique index (a second click answers 409), and a run cut off by a restart is marked failed at startup. A Temporal
worker would replace the in-process executor only (retries, a run surviving a restart).

### 6.5 Verify

```bash
# Trigger a draft
curl -X POST .../v1/notices/<id>/draft -d '{"tone":"formal"}'
# Returns immediately with a workflow_run_id

# Temporal UI shows the workflow running
# https://cloud.temporal.io/namespaces/noticedesk-prod/workflows
```

Demo banner adds a "Workflow: temporal" chip (not in the banner today;
you'll add this UI bit alongside the polling change).

---

## 7. Email inbound — Amazon SES

Used by: `EmailController` (`POST /v1/email/inbound`) — partners forward GST/IT department
emails to `notices+<firm-slug>@<your-domain>`.

### 7.1 Provision

- Register your production domain (e.g. `noticedesk.in`).
- Route53 → MX record pointing at SES inbound mail servers.
- SES Console → Verified identities → verify the domain.
- SES → Email Receiving → create rule set:
  - Recipients: `notices@noticedesk.in` (with the `+slug` suffix handled
    by SES's recipient matching).
  - Actions: invoke Lambda OR publish to SNS topic that POSTs to
    `https://api.noticedesk.in/v1/email/inbound`.
- Generate a webhook shared secret. SES doesn't provide HMAC headers
  natively, so the Lambda is the place to sign the payload.

### 7.2 Env vars

```bash
EMAIL_INBOUND_WEBHOOK_SECRET=<long random string>
EMAIL_INBOUND_DOMAIN=noticedesk.in
```

### 7.3 Verify

```bash
echo "from: officer@gst.gov.in\nto: notices+mehta@noticedesk.in\nsubject: ASMT-10 Acme\n\n<base64 attachment>" \
  | aws ses send-raw-email --raw-message file:///dev/stdin
```
The inbox row should appear in `documents_inbox` with `ingest_channel='email'`.

Demo banner adds an "Email: connected" chip on Settings → Portal
Connectors → Email Forwarding card.

---

## 8. Error monitoring — Sentry

### 8.1 Provision

- `sentry.io` → create project, type Java (Spring Boot).
- Copy the DSN.

### 8.2 Env var

```bash
SENTRY_DSN=https://<key>@<org>.ingest.sentry.io/<project-id>
```

The Java backend reads it as `noticedesk.sentry-dsn` (`application.yml`); check that Sentry
reports from your build before relying on it.

### 8.3 Verify

Throw a deliberate 500 (`/v1/this-endpoint-does-not-exist`) and confirm
it lands in the Sentry UI within 60s.

---

## 9. Frontend — production domain

- Set `NEXT_PUBLIC_API_BASE_URL=https://api.noticedesk.in` in a new
  `apps/web/.env.production` (start from `apps/web/.env.example`).
- Domain + TLS — Cloudflare in front of the load balancer.
- Hide the demo banner — it auto-hides when `ENVIRONMENT != development`
  AND every provider is real (see `apps/web/components/shell/demo-banner.tsx`).

---

## 10. Final checklist before signing a firm

Run each command on the production-bound environment.

```bash
make demo-status
# Every var should report 'set' or a real value.

curl https://api.noticedesk.in/v1/demo/providers | jq
# Every "is_stub" / "is_dev" / "is_local" should be false.

# RLS check: make sure tenant A cannot see tenant B's clients.
# Create two test firms, sign in as a user of firm A, query /v1/clients,
# confirm zero overlap.

# Generate + export one filing-grade .docx and open it in Word.
# Ensure cover sheet, Times New Roman, footer with firm name + page number.
```

Sentry should show zero unhandled errors during the test pass. RDS slow-query
log should show no queries > 200ms. Cost dashboards (Anthropic, Doc AI,
IndianKanoon) should reflect what you ran.

When all 10 checks pass, the demo banner auto-hides. You're production-ready.

---

## Cost ballpark per firm per month (Phase 1 paid pilot)

| Service | Driver | Est ₹ |
|---|---|---|
| Anthropic Opus 4.7 | 50 drafts × 8K tokens output × ~150 tokens/₹ | 20,000 – 30,000 |
| Google Doc AI | 50 PDFs × 5 pages × ₹0.15/page | 400 |
| IndianKanoon paid tier | unlimited | 3,000 |
| AWS (RDS t4g.small + S3 + SES) | 5GB DB + 50GB S3 + 200 emails | 4,500 |
| Sentry Team | 50K events/month | 2,000 |
| Temporal Cloud | 10K actions/month | 800 |
| **Total** | | **₹30,700 – ₹40,700** |

Charge ₹75K-1L/month per firm to maintain ~50% gross margin including
your time.
