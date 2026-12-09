# Pre-live fixes — report

Branch `base/pre-live-fixes`, from `chore/remove-python-backend` (3cba29a). No pull request opened.
`J/` = `noticedesk-java/src/main/java/com/noticedesk/api/`, `T/` = `noticedesk-java/src/test/java/com/noticedesk/api/`.

## Result in one paragraph

All 16 items are done, each confirmed against the code first. The rehearsal found one more blocker the brief did not
list: once item 2 made the parse after OCR actually run, it failed in the packaged jar with "prompt version 'v1' not
found". The upload's background thread could not see the classpath prompt files. That is fixed and tested too
(49108f8). The whole website flow then ran end to end in a browser on a fresh Postgres with the stub provider. No paid
calls were made. The only network fetch was the public Anthropic price list for item 7.

## Tests

- `mvn -q test` with no database variable (what CI runs today): **995 tests, 0 failures, 0 errors, 15 skipped**.
  The 2 skips from the start remain. The 13 new real-Postgres tests skip themselves without a database.
- With `NOTICEDESK_TEST_PG_URL` set to a local Postgres 16 + pgvector (how every push in this session was checked):
  **995 tests, 0 failures, 0 errors, 2 skipped**. The 13 real-Postgres tests all ran and passed.
- CI's java job now starts a `pgvector/pgvector:pg16` service and sets `NOTICEDESK_TEST_PG_URL`, so the real-Postgres
  tests also run in CI. This was not run on GitHub from here.
- Before every push: `scripts/check_sensitive_data.sh --commits 3cba29a..HEAD` exit 0; `apps/web` typecheck, lint
  and build passed. (Item 7 and two others went out as a pair: the first commit of the pair fails tests on its own,
  but it was only pushed together with its fix. Those commits are noted below.)

## Commits

| Hash | What |
|---|---|
| efe1e19 | Item 1: inbox parse claim committed before the model call, max 3 attempts, evidence indexed against the inbox row after routing in its own transaction (V35) |
| cc0dcfa | Item 2: parse after OCR delegates to the shared service (tenant set inside a real transaction), one parse per upload |
| e576a3a | Allow-list the synthetic GSTIN used by the new real-Postgres test |
| c989f99 | Item 3: background draft run, 202 + status route, one generating run per notice (unique index V36, 409), orphans failed at startup, failure reason kept |
| 6d947ef | Item 4: model pre-flight (set and priced), factory refuses a writer with no model |
| e6a5b26 | Item 4: provider-routing test given an explicit high-stakes model (6d947ef + this pushed together) |
| 1223245 | Item 5: OCR defaults to local, unimplemented providers fail loudly, stub refused with a real AI provider |
| 7b096d7 | Item 5: PDF runner offline test updated for the local default (pushed together with 1223245) |
| a2c4572 | Item 6: cap INR 60, refusal names the call / spend / cap, parse call logged with cost and capped |
| 45d1a70 | Item 6: test matches the cap as printed (pushed together with a2c4572) |
| 928f7c3 | Item 7: pricing table corrected from the published price list |
| c021f6d | Item 7: cost tests updated to the corrected prices (same message as 928f7c3) |
| fb0ee59 | Item 7: matching-eval offline test per-call line (928f7c3, c021f6d, fb0ee59 pushed together) |
| dc146ef | Item 8: matter documents list answers `{documents, total}`; tab empty state |
| 75bbbc1 | Item 9: issue_matches written in a tenant transaction, with the draft id |
| 5cf3e5c | Item 10: partner instructions reach the v7 writers, anonymised, labelled |
| 766a067 | Item 11: sidebar Upload notice opens the upload dialog |
| 1122796 | Item 12: signed-in user and firm from the session route |
| 48c37ec | Item 13: neutral progress text |
| a6e8a9a | Item 14: empty-catalogue pre-flight with counts and loading steps |
| 2a30a44 | Item 15: stub provider runs the v7 path end to end, partner note labelled |
| 00f5be6 | Item 15: only the stub skips the writers' model check (pushed together with 2a30a44) |
| ac50a40 | Known limit: neutral file name sent to the parse |
| 49108f8 | Found in rehearsal: prompts / background threads use the application class loader |
| 2e80c5a | Item 16: README, PRODUCTION-CONFIG, live-test runbook, dead flyway setting removed |
| (this commit) | This report |

## Items

### 1. Upload never becomes a notice, re-parsed every 15 s — confirmed, fixed

- **Confirmed.** `RagStoreService` inserted `evidence_chunks.document_id = inbox id` (FK to `documents`) and swallowed the error inside the worker's
  transaction. Postgres then aborted the transaction, the commit rolled back, and the row stayed `pending`. This was
  reproduced on Postgres (`T/workflow/InboxParseOnPostgresTest#theOldEvidenceInsertViolatesTheForeignKey`).
- **Fix.** New `J/workflow/InboxParseService.java` (`process` :73, `claim` :156, `MAX_PARSE_ATTEMPTS = 3` :44). Each
  step is its own short transaction with the tenant set:
  1. claim: `pending → in_progress`, `parse_attempts + 1`, committed before the model call;
  2. parse, outside any transaction;
  3. store and route;
  4. evidence indexing after routing has committed, in its own transaction. Its failure is logged and never touches routing.

  A transient error is retried while attempts remain. Any other error fails the row at once. A row that used all 3
  attempts is set `failed` with the reason. A routing failure keeps the parsed JSON and records `routing_error`; the
  row is never parsed again.
- **Schema.** `V35__inbox_parse_attempts_and_evidence_source.sql` adds `parse_attempts`, `parse_error` and
  `evidence_chunks.source_inbox_id` (FK to `documents_inbox`). The `documents` FK was kept: it is right for matter
  documents. `RagStoreService.indexInboxNotice` (`J/service/rag/RagStoreService.java:96`) writes `document_id NULL` +
  `source_inbox_id` and throws on a database error.
- **Worker.** `J/worker/InboxProcessingWorker.java` now only selects claimable rows and calls the service.
- **Inbox.** The list returns `parse_error`, `parse_attempts` and `routing_error`. `apps/web/components/inbox/inbox-row.tsx`
  shows "Parsing stopped: …".
- **Tests.** `InboxParseOnPostgresTest` (real Postgres, 7 tests): inline + 3 worker ticks = exactly 1 parse call and
  1 notice; worker alone = 1; a failing indexer never rolls back routing; transient errors stop at 3 calls, then failed
  with the reason; a permanent error fails at once.

### 2. Parse straight after OCR never runs — confirmed, fixed

- **Confirmed.** Self-invoked `@Transactional` methods had no proxy, so `set_config(..., true)` was lost and RLS hid
  the row.
- **Fix.** `J/workflow/ParseAndRouteWorkflow.java:26` delegates to `InboxParseService.process`. The claim makes the
  inline path and the worker exclusive.
- **Test.** `InboxParseOnPostgresTest#theInlinePathAfterOcrParsesOnceAndTheWorkerDoesNotParseAgain` drives
  `DocumentController.processOcrAndWorkflow`.
- **Rehearsal.** The log showed `parse_route.start` → `inbox_parse.start attempt=1/3` → `routing_done status=routed` →
  `evidence_indexed`, and no later worker parse.

### 3. Draft over 300 s shows a false failure — confirmed (plain `fetch` in `apps/web/lib/proxy.ts`), fixed

- **Backend.** `V7DraftRunner.start` (`J/workflow/V7DraftRunner.java:107`) creates the row
  (`createRowOrConflict` :164), runs the pre-flight checks, submits the run to `J/workflow/DraftRunExecutor.java`
  (2 threads, queue 20) and returns. `DraftController.generateDraft` (`J/controller/DraftController.java:77`) answers
  **202** `{draft_id, version, status: "generating", …}`. The legacy one-shot path still answers 201. New
  `GET /v1/drafts/{id}/status` (:152).
- **Duplicates.** `V36__one_generating_draft_per_notice.sql` adds a unique partial index on `drafts(notice_id) WHERE status='generating'`. It first fails
  any leftover `generating` rows, lifting FORCE RLS for that one statement. The duplicate insert becomes a **409**
  `draft_in_progress` carrying the running draft's id.
- **Restart.** `failOrphanedRuns` (:453, per tenant at `ApplicationReadyEvent`) sets `failed` with `ORPHANED_REASON` (:435).
- **Background thread.** The executor sets the caller's `TenantContextHolder` and marks the thread privacy-strict
  (`LlmFactory.runPrivacyStrict`, `J/service/llm/LlmFactory.java:143,160`). As on a request thread, a model call with no
  anonymisation scope is refused there. The run opens its own scope and cost cap exactly as before.
- **Website.** `apps/web/lib/api.ts` (`generateDraft`, `fetchDraftStatus`, `fetchDraftVersions(..., includeFailed)`)
  and the new route `apps/web/app/api/drafts/[id]/status/route.ts`. `apps/web/components/matters/draft-tab.tsx` polls
  every 5 s (:118), resumes polling after a reload when the newest run is `generating`, shows "The last draft run (vN)
  stopped." with the stored reason (:239), and picks up the running draft on a 409.
- **Tests.**
  - `T/service/V7DraftBackgroundRunTest` (every call on the background thread is guarded, inside the run's scope, on
    a strict thread, with the caller's tenant; an unscoped call on that thread is refused, the same call on an
    ordinary thread is not; the cost cap still fails the run; a pre-flight failure is zero cost with nothing scheduled);
  - `T/workflow/DraftRunStateOnPostgresTest` (a second start from a different runner instance → 409 and no second run
    scheduled; the database itself refuses a second generating row; orphan → failed with reason, then a new run can
    start; a failed reason persists);
  - `T/controller/DraftFormatProfileTest` (202 shape).
- **Rehearsal.** POST 202 → status polls → draft. Two concurrent POSTs → 202 + 409. A `generating` row plus a backend
  restart → failed, and the banner was shown after reload.

### 4. Writer models silently fall back to ANTHROPIC_MODEL — confirmed (`AppProperties.modelForAgent`), fixed

- **Pre-flight.** `J/service/V7ModelPreflight.java` lists every model the run could use: matching, shortlist (when
  `SHORTLIST_AI_REQUIRED`), partial drafting / template variables, new-issue, and high-stakes when any `HIGH_STAKES_*`
  is on. It checks each is set and priced. One message names every missing variable and says "No model call was made
  (cost INR 0)". It is registered by `J/workflow/DraftPreflightChecks.java` and runs before scheduling.
- **Defence in depth.** `LlmFactory.getLlmForAgent` (:50) refuses a v7 writer with no model on a real provider.
- **Tests.** `T/service/V7ModelPreflightTest` (6 tests, including a runner start that fails at zero cost with no model
  interaction).
- **Existing test changed.** `GeminiNewIssueWriterTest` relied on the fallback. It now sets an explicit high-stakes
  model, and its routing assertions are unchanged.

### 5. OCR defaults to the stub — confirmed, fixed

- **Default and providers.** Default is now `local` (`application.yml:300`, `AppProperties.Ocr`).
  `google_doc_ai` / `azure_doc_intel` / unknown names throw `OcrException` with the fix
  (`J/service/ocr/OcrFactory.java:75`).
- **Stub refusal.** `OcrFactory.stubOcrRefusal()` (:41) refuses the stub when any provider is real. It is checked by
  the upload and retry-OCR routes (422 before anything is stored) and by the matter-document OCR (skipped). The draft
  pre-flight (`DraftPreflightChecks.stubOcrProblem` :101) also refuses a notice whose text came from the stub.
- **Tests.** `T/service/ocr/OcrDefaultsAndStubRefusalTest`. Three existing tests that asserted the old `stub`
  default were updated to assert `local`.

### 6. Cost cap — confirmed, fixed

- **Cap.** Default `DRAFTING_MAX_COST_INR_PER_DRAFT` is 60 (yml :358, `AppProperties`, `DraftRunGuard`). The
  worst-case reservation is unchanged.
- **Refusal message.** It names the call, model and max tokens (`NoticeCallBudget` :250, `callLabel`). The run's
  reason adds "Spent so far: INR x of the INR cap cap" (`V7DraftPipelineService` :277).
- **Parse call.** Verified that it was **not** written to `api_usage_logs` before. It now is, with step
  `document_parsing`, cost and tenant (`DocumentParsingAgent` :150). It has its own cap,
  `DOCUMENT_PARSING_MAX_COST_INR` (default 5), checked on the worst case before the call (:139).
- **Tests.** `T/agent/ParseUsageAndCostCapTest`, `V7DraftBackgroundRunTest` (reason content), `DraftRunGuardTest`
  (default updated 25 → 60).

### 7. Pricing table — confirmed and corrected from the source

- **Source.** Fetched https://platform.claude.com/docs/en/about-claude/pricing on 2026-12-09.
- **Corrections** (USD per million tokens: input / output / cache read / 5-min cache write):

  | Model | Was | Now |
  |---|---|---|
  | `claude-haiku-4-5-20251001` | 0.80 / 4 / 0.08 / 1.00 | 1 / 5 / 0.10 / 1.25 |
  | `claude-opus-4-7` | 15 / 75 / 1.50 / 18.75 | 5 / 25 / 0.50 / 6.25 |
  | `claude-sonnet-5-5` cache read | 0.20 | 0.10 (the page: 0.05× input on Sonnet/Opus 5.5) |

  Opus 5.5 and Haiku 5.5 already matched.
- **Not changed.** The `claude-3-*` rows are no longer on that page and were left unchanged (unverified). The Gemini
  free-tier row was not checked.
- **Comment.** A comment in the table records the source and "last verified 2026-12-09".
- **Tests.** `T/service/llm/PricingTableVerifiedTest`. Four cost tests were updated to the corrected arithmetic.

### 8. Documents tab crashes — confirmed, fixed on the backend side

- **Fix.** The backend was the odd one out: other lists answer `{items|drafts, total}`. `MatterDocumentController.listDocuments`
  (`J/controller/MatterDocumentController.java:134`) now answers `{documents, total}`, leaves out deleted documents
  and adds `uploaded_by_name`. The tab guards against a non-array (`documents-tab.tsx:57`).
- **Test.** `T/controller/MatterDocumentsListShapeTest`.
- **Rehearsal.** The empty state rendered.

### 9. Issue matches not saved — confirmed (RLS, no transaction), fixed

- **Fix.** `V7DraftingPipelineService.persistIssueMatches` (`J/service/V7DraftingPipelineService.java:1653`) writes in
  a `TransactionTemplate` with the tenant set, plus the run's `draft_id`. A failure is logged and never stops the draft.
- **Test.** `T/service/IssueMatchesOnPostgresTest`: stored under the tenant with the draft id, invisible to another
  tenant, and the old unscoped insert is refused.
- **Note.** The stored `facts` are the anonymised (placeholder) values. That is privacy-safe but means template
  promotion from them sees placeholders. Not changed here.

### 10. Partner instructions ignored — confirmed, fixed

- **Anonymisation.** `V7DraftPipelineService.prepareWithInstructions` (:124) anonymises the notice and the instructions
  in one pass: one mapping, and the run's privacy guard covers both.
- **Plumbing.** `DraftRequest` carries them, `V7DraftRunner.loadRequest` reads `partner_instructions`, and `DraftingInput.partnerInstructions` reaches the
  partial / new-issue writers (new overloads) and the high-stakes writer.
- **Prompt.** `WriterCall.withPartnerInstructions` (`J/agent/WriterCall.java:39`) appends a block headed
  "INSTRUCTIONS FROM THE REVIEWING PARTNER (the chartered accountant who reviews and signs this reply) …".
- **Matching prompt.** Not changed.
- **Test.** `T/service/PartnerInstructionsTest`: the writer sees them labelled; no real identifier reaches any agent;
  matching and shortlist never see them; one mapping; the guard passes the anonymised text and refuses the raw text.

### 11. Sidebar "Upload notice" does nothing — confirmed, fixed

- **Fix.** `apps/web/app/(authed)/inbox/page.tsx:27` reads `?upload=1` (Suspense boundary), opens the dialog, then
  replaces the URL.
- **Tests.** No web test framework exists in `apps/web`. Verified in the rehearsal (the dialog opened from the sidebar
  link).

### 12. Hard-coded demo identity — confirmed, fixed

- **Fix.** `GET /v1/session` adds `firm_name` (`J/controller/SessionController.java:46`). New `/api/session` route and
  `apps/web/lib/hooks/use-session-user.tsx` provider. The sidebar shows the firm, the top bar the user's initials,
  name and role, and the dashboard greets by first name.
- **Test.** `T/controller/SessionFirmNameTest`.
- **Rehearsal.** "Good evening, Asha", "Asha Partner · Managing Partner", "Example Associates".
- **Left as is.** A "Rohan Mehta" placeholder hint in `add-notice-modal.tsx` (an input placeholder, not an identity).

### 13. Stale progress text — confirmed, fixed

- **Fix.** `apps/web/components/drafts/draft-progress-card.tsx`: neutral stages, no model name, "This can take several
  minutes. You can leave this page …", and a bar scaled to 10 minutes.
- **Verified.** Screenshot in the rehearsal.

### 14. Misleading empty-catalogue message — confirmed, fixed

- **Fix.** `DraftPreflightChecks.emptyCatalogueProblem` (:75): with no visible card (active, or draft under
  `ALLOW_DRAFT_CARDS`, or learned), the run stops at zero cost. The message gives the cards on file by status, the
  `PRIVATE_SEED_DIR` + `SPRING_PROFILES_ACTIVE=private-seed` steps and the check query, and notes
  `ALLOW_DRAFT_CARDS` when only draft cards exist.
- **Test.** `T/workflow/EmptyCataloguePreflightTest`.

### 15. Stub mode cannot pass matching — confirmed, fixed

- **Canned matching.** `StubLlmProvider` answers the matcher (prompt with `para_map`) with a canned "none" issue
  (`MATCHING_RESPONSE` :101).
- **Canned parse.** The parse reads GSTIN / PAN / form / FY off the anonymised text (`parseFromText` :126), so an
  upload routes. The `STUB_DEFAULT_CANNED` file now answers only a parse whose text shows no identifier (it used to
  answer every call, matching included).
- **No model on the stub.** The factory and the matching agent need no model on the stub (`stub-model` priced at 0).
  Writers skip the model check only on the stub provider.
- **Label.** The partner note starts with `STUB_NOTE` (`V7DraftPipelineService` :302).
- **Test.** `T/service/StubV7RehearsalTest`.
- **Rehearsal.** A full stub draft was produced through the website.

### 16. Docs — done

- **README.** The stale warning is replaced. Database setup for fresh Ubuntu (pgvector package; superuser creates
  `vector`, `pgcrypto`, `citext`; role and database). `JAVA_HOME` for Ubuntu and macOS. The V13 checksum note (a
  database migrated before the V13 edit must be recreated; there is no automatic repair). Stub rehearsal settings.
- **application.yml.** `spring.flyway.repair-on-migrate` removed: confirmed not a property in Spring Boot 3.3.5's
  configuration metadata.
- **`docs/PRODUCTION-CONFIG.md`.** References to the removed `app/agents/*.py` / `app/routes/email.py` replaced.
  States that v7 citations use only `INDIANKANOON_API_TOKEN`, and that the website's Triage button always uses Gemini
  (`NoticeTriageAgent` calls `getGeminiProviderForAgent`). The laptop block uses `BRANCH=base/pre-live-fixes`. Google
  Document AI / Azure are marked not implemented, and the async section is updated.
- **New `docs/website-live-test.md`.** Setup, env names with placeholders, the private catalogue and card check, the
  exact click path, log lines to watch, the never-do list, the file-name note, and the free stub rehearsal.

### Known limit (document only) — done as asked

The parse can still carry the taxpayer's and officer's names. The file name is now never sent: the model sees a
neutral `notice.<ext>` (`DocumentParsingAgent.neutralFilename` :115, `T/agent/ParseNeutralFilenameTest`). Both
points are in the runbook.

## Found during the rehearsal (not in the brief)

- **Prompts invisible on background threads (49108f8).** The upload's OCR and parse run on the common ForkJoin pool.
  In the packaged jar its threads' context class loader cannot see `BOOT-INF/classes`, so the now-working inline parse
  failed with "prompt version 'v1' not found". Fixes:
  - every `ClassPathResource` prompt load passes the class's own loader;
  - `DocumentController.withAppClassLoader` (`J/controller/DocumentController.java:104`) wraps the upload / retry
    tasks;
  - the draft executor's threads get the app loader.

  `T/agent/PromptLoadingClassLoaderTest` reproduces the exact error without the fix (checked by reverting the agent)
  and passes with it. **Without this the paid test's upload would have failed at parse.**
- **Same hazard, not fixed.** `AuditService.emit` swallows database errors. Inside a transaction that also leaves
  Postgres aborted. In the new parse service a failed audit insert would surface as a routing failure (recorded,
  never re-parsed) rather than a silent rollback.

## Rehearsal (fresh Postgres 16 + pgvector, stub provider, real website, Playwright + preinstalled Chromium)

Database created as in the README (superuser extensions, owner `noticedesk_app`). The backend jar ran with the
stub AI provider, local OCR, `SPRING_PROFILES_ACTIVE=dev` and `ALLOW_DRAFT_CARDS=true`. The website ran with
`next start`.

1. **Sign in.** Bootstrap admin "Asha Partner" / "Example Associates": dashboard, top bar and sidebar showed them.
2. **Client and GSTIN.** Added client "Zeta Synthetic Traders Pvt Ltd" (PAN AAACZ1111Q) and GSTIN 27AAACZ1111Q1Z5
   through the UI.
3. **Upload.** Sidebar "Upload notice" opened the dialog. Uploaded a hand-made synthetic text PDF (ASMT-10).
   - First attempt: the class-loader bug above. One parse attempt, failed with the reason shown on the inbox row, not
     retried.
   - After the fix, on a new database: **exactly one parse and one notice** (`parse_attempts=1`, routed, 1 evidence
     chunk with `source_inbox_id`). No further parse by the worker.
4. **Draft.** Draft reply → Generate draft: POST **202**, status polled, the generating card showed the new text, and
   the draft appeared. Partner note "STUB OUTPUT …". 7 findings (2 blocking).
5. **Overrides.** Overrode both blocking findings as the admin, with a reason. Export was unblocked.
6. **Export.** "Export to Word → Filing version" opened the export. The backend log shows it served. The same URL
   fetched with the session returned a valid .docx with the client's real GSTIN and name.
7. **Extra checks.**
   - Two concurrent generates → 202 + 409.
   - A `generating` row plus a backend restart → failed with the restart reason, shown in the tab after reload.
   - Documents tab → empty state.

Not exercised in the rehearsal:

- triage (Gemini; intentionally no key);
- IndianKanoon;
- a real model provider;
- a run that actually exceeds 300 s;
- the Word file opened in Word (only unzipped and its text checked).

## Decisions made without asking

- **Commit trailers.** Commit messages carry no trailers or session links, as the brief's hard rules require. That
  overrides the generic attribution reminder.
- **Evidence chunks (item 1).** A new `source_inbox_id` column instead of creating `documents` rows for uploaded
  notices or dropping the FK. The FK stays right for matter documents.
- **Retries (item 1).** Retried automatically: transient model errors, up to 3 attempts per row. Failed at once:
  everything else. Rows stuck `in_progress` after a crash are **not** reclaimed (a human must re-upload); this avoids
  any chance of a double paid parse.
- **Item 3.**
  - The pre-flight problems fail the new row synchronously (422 + stored reason), so the partner sees them at once
    and after a reload.
  - Orphan recovery at startup assumes one backend instance.
  - Executor sized 2 threads, queue 20; a full queue fails the row at zero cost.
- **Item 6.** The parse cap defaults to INR 5. The parse call is refused (and the parse failed, not retried) when its
  worst case exceeds it.
- **Item 7.** Also corrected the Sonnet 5.5 cache-read price, which the source showed was wrong.
- **Item 8.** Changed the backend shape rather than the website, to match the other list routes.
- **Item 15.** The stub's canned matching answer is a single "none" issue, so the run uses the stub new-issue writer
  and the code checks. A real parse from the text wins over `STUB_DEFAULT_CANNED`.
- **Item 16.** The laptop block points at `base/pre-live-fixes` ("main once merged").
- **CI.** Added a pgvector Postgres service to the java job so the real-Postgres tests run there (not yet observed on
  GitHub).

## Not done / not verifiable without a live run

- **Real provider untested.** No real model, IndianKanoon or Gemini call was made. Prompt quality with partner
  instructions, real costs against the INR 60 cap, and behaviour on a run longer than 300 s are untested against the
  real provider.
- **Pricing rows not verified.** The `claude-3-*` and Gemini rows were not on the page, or not checked.
- **CI unconfirmed.** The new CI Postgres service has not been seen running on GitHub.
- **Out of scope.** Triage provider choice, the matching prompt, card selection, blocking rules and login design were
  left as they are, as instructed.
