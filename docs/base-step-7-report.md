# Base step 7: checks that block drafts — report

Branch `base/blocking-checks`, started from `base/real-login` at `bcd15ba`. All data used is synthetic; no real model or
IndianKanoon call was made (tests use fakes; the local app ran with the stub providers).

## Commits (oldest first)

| Hash | What |
|---|---|
| `e0e5e39` | Tenant id cast to uuid in SQL (registrations 500; also triage insert, e-mail intake insert, routing identity lookups) + source check |
| `78bb618` | Inbox upload and OCR result writes run in a transaction with the tenant set (upload 500 under RLS; OCR results silently lost) |
| `c4f3246` | Client / registration / notice / lifecycle bodies read the website's snake_case fields |
| `637451f` | Client errors keep a 4xx status (bad id, unreadable body, unknown path, wrong method were 500) |
| `ba32e9c` | POST /v1/notices and manual routing work on Postgres: V33 (notices.issue, notices.assigned_to), matter law, no matters.deleted_at, null-safe params; SQL-vs-migrations test covers all website controllers |
| `fcd591d` | Registration notice list (always 500) and duplicate registration (500 → 409) |
| `6b3b19d` | Triage routes match the V16 schema and the website payload (all four routes were 500) |
| `0f940e8` | Website-created notices: default ingest_channel `web_upload` ("manual" broke the CHECK, 500) |
| `1e315da` | Manual routing: null / malformed id in body no longer 500 |
| `adc1118` | PATCH notice casts dates / assignee; timeline binds the id as uuid (both 500) |
| `47dd693` | Notice detail / list return the saved issue and assignee |
| `1b5457e` | Triage answers 503 with a reason when the triage provider is not configured (was 500) |
| `788d3a5` | Severity mapping, plain-English findings, demand-line / anonymisation-token / template-citation checks |
| `d1bb058` | Template citations verified in the same IndianKanoon call (one cap); demand-line check on every draft; check context carried |
| `73c1037` | Findings stored (V34), returned, enforced (409), re-checked on edit, admin override; tests per blocking type |
| `cf9046e` | Responses say whether the caller may override (`can_override`) |
| `3d35955` | Website: findings panel, export / Mark final disabled with reason, admin-only override box |
| `37127f8` | Runner test: generated draft stores findings with restored text and check context |
| (this file) | Report |

## Test counts

- `mvn -q test` (noticedesk-java): **930 tests, 0 failures, 0 errors, 2 skipped** (start: 867, 2 skipped). No
  existing test was deleted or weakened. Two existing tests gained one constructor argument (a mocked
  `DraftFindingsService`) and two golden drafts gained the new "Template citation ...: NOT_CHECKED" partner-note lines.
- `scripts/check_sensitive_data.sh --commits bcd15ba..HEAD`: passes.
- `apps/web`: `npm run typecheck` passes, `npm run lint` passes (0 warnings), `npm run build` passes. The website has no
  test script.

## Part 0: server errors found on a real Postgres

Postgres 16 with pgvector, all Flyway migrations V1–V34 applied on a fresh database, the Java app on stub providers,
bootstrap admin, every `/v1` route the website calls (`apps/web/app/api/**/route.ts`) exercised with synthetic data.
The previous session's "two unrelated 500s" were not written down; these are all the 500s found (each fixed with a
regression test):

1. `POST /v1/clients/{id}/registrations` — tenant id bound as text into a uuid column. Same bug in the triage
   insert, the e-mail intake insert and `IdentityService` lookups (`TenantIdCastTest` scans every `:tid`).
2. `POST /v1/documents/upload` — RLS refused the inbox row: `@Transactional` method called from its own class, so the
   transaction-local tenant was gone. Same cause made OCR results silently not saved (`InboxWritesInTransactionTest`).
3. Any route with a malformed id / unreadable body / unknown path → 500 via the catch-all handler (`ClientErrorStatusTest`).
4. `POST /v1/clients/{id}/registrations` with an identifier the firm already holds → 500 unique-key (now 409).
5. `GET /v1/registrations/{id}/notices` → always 500 (`Map.of` with a null value).
6. `POST /v1/notices` → 500 three ways: `matters.deleted_at` does not exist; matters INSERT without NOT NULL `law`;
   `notices.issue` / `notices.assigned_to` never migrated (V33); plus `Map.entry` refusing null optional dates.
7. `POST /v1/notices` from the website → 500: no ingest_channel sent, default "manual" violates the CHECK.
8. `POST /v1/inbox/{id}/route_manually` → 500 (`matters.deleted_at`; and with a null id in the body).
9. `POST/GET /v1/notices/{id}/triage`, checklist attach / mark-na → 500: controller used columns V16 never created.
10. `PATCH /v1/notices/{id}` with dates → 500 (text into date column).
11. `GET /v1/notices/{id}/timeline` → 500 (uuid = varchar).
12. `POST /v1/notices/{id}/triage` with no triage provider key → 500 (now 503 with a reason; triage logic untouched).

Not 500s but fixed because they broke the website flow: snake_case request bodies were ignored (client saved with an
empty name, registrations / notices / lifecycle refused); saved issue / assignee never returned.

After the fixes the full sweep shows no 5xx except the deliberate 503 for triage without a provider key.

## The eight outcomes

1. **Two severities.** `FindingSeverity` is the one mapping (`noticedesk-java/src/main/java/com/noticedesk/api/service/findings/FindingSeverity.java:38`,
   `of()` at :60). Findings are built from failed checks in `DraftFindings.fromChecks` (`service/findings/DraftFindings.java:48`).
2. **Independent issue coverage.** `DemandTotals.demandLines` (`service/matching/DemandTotals.java:346`) reads the notice's
   demand lines by code (lettered demand clauses after "show cause ... why", else a "Details of demand" table);
   `DemandTotals.answers` (:418) and `DraftCheckService.demandCoverageCheck` (`service/matching/DraftCheckService.java:416`)
   require each line to be answered in sections 04–07 (amount stated, its section named, or for interest / penalty /
   late fee the demand discussed). One blocking finding per unanswered line. No model call. Run on every draft
   (`service/V7DraftingPipelineService.java:687`) and on every edit.
3. **Template citations verified.** `V7DraftingPipelineService.templateCitations` collects block citations
   (:511) and sends them with the AI citations in one `verifyAiCitations` call, so the per-draft IndianKanoon cap covers
   both; capped / token-less → NOT_CHECKED → blocking `CHECK_TEMPLATE_CITATIONS_VERIFIED`
   (`DraftCheckService.java:467`, pipeline :689). Opaque catalogue ids (e.g. `CIT-001` in the dev seed) are NOT_CHECKED
   without a call (:515).
4. **Stored and read.** V34 (`src/main/resources/db/migration/V34__draft_findings.sql`) extends `draft_flags` (key, message,
   section, location, status open/closed/overridden, override who/when/why with a CHECK that an override has all three)
   and adds `drafts.check_context`, `drafts.findings_checked_at`. `DraftFindingsService` (`service/findings/DraftFindingsService.java`)
   stores (`storeForNewDraft` :64, called from `workflow/V7DraftRunner.java:286`) and reads. `GET /v1/drafts/{id}` and
   `GET /v1/drafts/{id}/findings` return `findings` (blocking first), `open_blocking_count`, `blocked`, `blocked_reason`,
   `can_override` (`controller/DraftController.java:293`, :332).
5. **Server enforcement.** Export (`DraftController.java:645`), `POST /v1/drafts/{id}/approve` (:393) and
   `POST /v1/drafts/{id}/status` to client_review / final / filed (:404) answer **409** `draft_blocked` with the open blocking
   findings. Viewing and editing stay allowed.
6. **Clearing.** A section edit re-runs the deterministic checks with no model call (`DraftFindingsService.recheck` :82,
   `carryForEdit` :132, called at `DraftController.java:582`): findings no longer found close (with reason and time),
   still-present ones stay open / stay overridden, new problems open. `POST /v1/drafts/{id}/findings/{fid}/override`
   (:353): admin only (403 for members), reason ≥ 10 characters (422), one finding per call (409 if not open); who,
   when, why stored and shown; audit event `draft.finding_overridden`.
7. **Website.** `apps/web/components/drafts/findings-panel.tsx` (findings, blocking first, override details, admin-only
   override box at :108); `draft-toolbar.tsx:74` disables Export to Word and the new "Mark final" button with the reason
   shown; `draft-tab.tsx` wires it; proxy routes `app/api/drafts/[id]/approve` and `.../findings/[fid]/override`.
   Checked in a real browser against the local backend (screenshot during the run, not committed).
8. **Tests.** `service/findings/BlockingFindingsEnforcementTest.java` (16 tests): for each blocking type a synthetic draft
   triggers it, export / approve / mark-final answer 409, then an edit (re-check) or an admin override unblocks it and
   export answers 200; member override refused; short reason refused; tenant B gets 404 and the store shows it nothing.
   Plus `DraftFindingsTest` (checks and mapping), a pipeline test in `V7Stage3GoldenDraftTest`
   (template citations within a call cap of 1), and `V7DraftRunnerTest` (generation stores findings).

## Blocking / warning mapping

Blocking: `CHECK_EVERY_ISSUE_ANSWERED`, `CHECK_DEMAND_LINES_ANSWERED`, `CHECK_FIGURE_CONSISTENCY`,
`CHECK_AI_CITATIONS_VERIFIED`, `CHECK_TEMPLATE_CITATIONS_VERIFIED`, `CHECK_NO_UNRESOLVED_PLACEHOLDERS`,
`CHECK_MARKERS_LIST` ([[MISSING]] / [[CONFIRM]] / [[PENDING_AI]]), `CHECK_NO_ANONYMISATION_TOKENS`,
`CHECK_PROCEEDING_CONSISTENT`, `STAGE_MISMATCH` (issue flag), `FLAG_STAGE_TEMPLATE_MISSING`,
`FLAG_TEMPLATE_WINDOW_MISMATCH`, `FLAG_PERIOD_NOT_NORMALISED`, `CHECK_ALL_SECTIONS_PRESENT`, `FLAG_AI_DRAFT_FAILED`,
`FLAG_AI_BUDGET_EXHAUSTED`, `FLAG_SHORTLIST_AI_FAILED`.

Warning: everything else (e.g. `CHECK_PARA_MAP_ANSWERED`, `CHECK_NO_DUPLICATE_BLOCKS`, `CHECK_ASSUMED_FACTS`,
`CHECK_AI_CITATIONS_REMOVED`, `FLAG_PROVISIONAL_TEMPLATE`, `FLAG_ANONYMISER_RESIDUAL`, `FLAG_PERIOD_CROSSES_TEMPLATE_VERSION`,
code-defect issue flags).

Re-checked on edit (text-based): all-sections, every-issue, para-map, figures, placeholders, markers, proceeding,
demand lines, anonymisation tokens, AI and template citations. Carried unchanged (close only by override): template
version, stage flags and every other pipeline flag.

## Decisions made without asking

- Used `draft_flags` (its shape fit) extended by V34 rather than a new table; old-shape rows (no `finding_key`) are kept
  as the check log and ignored as findings. Notices columns came in V33 (Part 0), so findings are V34.
- Grouped fixes by root cause where one regression test covers several routes (tenant-id cast; transaction self-call).
- Fixed non-500 website-breaking mismatches (snake_case bodies, saved issue not returned) because the flow could not
  be exercised otherwise.
- Default `ingest_channel` for website-added notices = `web_upload`; manual routing links the notice to its inbox row.
- Triage without a provider answers 503 (controller only; triage logic untouched).
- "Approve" = `POST /v1/drafts/{id}/approve` (status `final`); `/status` to `client_review`, `final`, `filed` is also
  gated; `draft` / `partner_review` are not. The website gained a "Mark final" button (none existed).
- Notice lifecycle (e.g. `reply_submitted`) is not gated: it describes the notice, not the draft.
- Re-check context is stored with the draft (`check_context`, real values) and the notice text is re-read from the
  database at edit time, so the same `DraftCheckService.runAllChecks` runs on edits.
- New checks (demand lines, template citations) are added after Section 13 is rendered so the partner note keeps its
  format; they appear as findings.
- Template citations that are catalogue ids are NOT_CHECKED (blocking) without an IndianKanoon call; a NOT_FOUND template
  citation is not removed from CA text by code (blocking instead).
- Override allowed on any open finding (warnings too), one per call, reason ≥ 10 characters; admins = `managing_partner`,
  `partner` (existing `AuthClaims.isAdmin`). An override is carried to later versions while the problem remains.
- Drafts made before this change get findings computed on first read / export (text checks only: no stored context);
  drafts without a `notice_id` are checked live on each request (findings cannot be stored).
- Demand line "answered" = amount stated, or its section named, or (interest / penalty / late fee) the demand discussed in
  sections 04–07. Deliberately lenient; an admin can override a false positive.

## Not done / not verifiable here

- **No successful v7 draft run was exercised live** (no real model; the stub path stops at matching). The generation path
  is covered by unit tests with fakes; the draft routes were exercised live on synthetic draft rows inserted in the DB.
- The **prayer is still chosen by stage only**; a wrong-proceeding prayer is caught by the blocking
  `CHECK_PROCEEDING_CONSISTENT` (section 12) when the notice provision is known, not prevented.
- `TemplateFillService` still uses the nearest version when none covers the period; the result is now a blocking finding,
  not a log line. Its flag is de-duplicated per draft (details of the first issue only).
- Earlier drafts (no stored context) cannot be re-checked for issue coverage, proceeding or figures-against-issues;
  only text checks run for them.
- Real names could trip the existing internal-text pattern (e.g. a business called "Gemini ...") on the restored text;
  such a finding can be overridden.
- The demand-line reader is heuristic (clauses / one table form); notices in other layouts give no lines (check passes).
- Edits to a `final` draft are still allowed (they create a new `draft` version).
- Observed, out of scope: `NoticeTriageAgent` always uses the Gemini provider and appears to send notice data from the database (client name, PAN)
  without the anonymiser; the header shows a fixed user name. Not touched.
