# Phase A1 report: draft header, total demand, issue matches

Branch `phase-a/a1-header-total-matches`, from `base/pre-live-fixes` (7fa433f). No pull request opened. No paid calls:
every test uses fakes, and the rehearsal used the stub provider.

## Commits

| Commit | What |
|---|---|
| `92ae98d` | Fault 3: issue matches are saved for every draft run (transaction template wired, V37, restored rows stored with the draft in a savepoint, warning finding on failure, `GET /v1/drafts/{id}/issues`) |
| `8e68e2c` | Fault 1: the draft header comes from the notice text through one shared reader (`NoticeHeaderReader`) on both paths; a disagreement is a warning finding; the legal name keeps its company suffix |
| `0412422` | Fault 2: total demand reconciled from the notice text (stated total printed, demand-lines sum in the partner note, warning, `[[CONFIRM]]` when no total is stated); Indian amount formats including lakh and crore |
| `b1217a4` | Cosmetic: the notice page says "stub provider" only when the stub produced the parse |
| `913fc1b` | Fault 1 follow-up found in the rehearsal: notice number in the "C.No. ... Adjn." form |

(This report is committed separately, after these.)

## Test counts

- Backend `mvn -q test` with `NOTICEDESK_TEST_PG_URL` pointing at a local Postgres 16 + pgvector: **1054 tests, 0 failures, 0 errors, 2 skipped**. The 2 skips are the paid live runners.
- Without the database: the 16 real-Postgres tests skip (13 at the start, plus 3 new ones).
- At the start: 995 tests, 0 failures.
- `scripts/check_sensitive_data.sh --commits 7fa433f..HEAD`: clean.
- `apps/web`: typecheck, lint and build pass.

## Fault 1: the draft header came from the quick upload parse

**Confirmed cause**
- `V7DraftRunner.loadRequest` (7fa433f `workflow/V7DraftRunner.java:302`) passed the `notices` row's `document_type` (`DRC-01`), with `null` as the notice section.
- `V7DraftingPipelineService.runPipeline` (7fa433f `:372-375`) took the section only from that map, so `StageDetector.detect(null, "DRC-01")` gave the stage `drc-01`. `StageTemplateAliases` then mapped it to `generic_scn (alias of drc-01)`.
- `ReplyAssemblyService.resolveNoticeSection` found no proceeding provision in the matcher's main issue either (a charging section such as 16(2)(c)), so the summary and prayer printed `[[MISSING: notice_section]]`.
- The laptop runner did not have this problem because it read the section from the text with its own test-only parser (`BenchNoticeHeader`, called in `V7LiveRig.runNotice`). So the two paths were different code.

**Name suffix (confirmed)**
- The anonymiser's layout pass reads "M/s Vindhya Build Mart Private Limited" as the name "Vindhya Build Mart". It leaves "Private Limited" outside the placeholder ("M/s Noticee Company Private Limited").
- After that, the firm-record legal name no longer matched in `KnownIdentifiers.anonymise` (7fa433f `privacy/KnownIdentifiers.java:51`).
- So the placeholder restored to the short name, and the prayer printed "M/s Vindhya Build Mart".

**Changed**
- New `service/matching/NoticeHeaderReader.java`. `resolve` (`:213`) reads from the text the section, stage, form name, notice number, issue date, tax period, financial year, authority and reply due date. The stored row is used only for a fact the text lacks. It returns plain-English disagreements on section and stage.
- `V7DraftingPipelineService.runPipeline` calls it first (`:379`). Both the website run and the laptop runner pass through here, so there is one path.
  - The text's facts also replace the matcher's notice block (`:404`).
  - A section read from a heading of the notice wins over the matcher's provision (`:648`; also `ReplyAssemblyService.noticeSection`, `:1411`).
  - A disagreement adds the warning `FLAG_HEADER_READING_DISAGREES`, with a plain-English message (`findings/DraftFindings.java`).
- `V7DraftRunner.loadRequest` (`:277`, `:305-310`) now passes the stored notice number, due date, authority and any stored section, as fallback only. It no longer selects a total.
- The runner: `BenchNoticeHeader` now delegates reference, date, financial year and section to `NoticeHeaderReader`. `V7LiveRig` no longer pre-fills the section, number or date; the pipeline reads them.
- Name: `KnownIdentifiers.foldLegalNameSuffix` (`:67`) folds the suffix into the placeholder. The placeholder then stands for the full legal name: in the notice's own spelling when the notice shows the suffix, otherwise as the firm's record holds it.

**Tests**
- `NoticeHeaderReaderTest`: table-driven reading, text-over-stored resolution, the disagreement wording, and the live synthetic notice.
- `V7HeaderFromNoticeTextTest`: the website run on a Section 74 notice with a DRC-01 summary. It checks that the header says Section 74, the stage is `scn_74`, `check_context` says `scn_74`, there is a warning finding, the prayer has the full name, and the runner reads the same header.
- `BenchNoticeHeaderTest` is unchanged and passing.

## Fault 2: total demand not reconciled

**Confirmed cause**
- The website draft never read the upload parse's `totalDemandAmount`: `loadRequest` did not select it, and the pipeline input had no total.
- The Rs 44,94,680 it printed came from `verifyTotalDemand` (7fa433f `V7DraftingPipelineService.java:1069`). That function preferred `DemandTotals.fromDemandClauses`, which sums only the tax clauses: (i) Rs 34,71,680 + (ii) Rs 10,23,000. The prayer used the same figure through `DemandTotals.verifiedTotal` (`ReplyAssemblyService.java:424`).
- That figure equals the upload parse's only because both are the tax total.
- Nothing compared it with a total the notice states, and the partner saw no reconciliation.

**Changed**
- New `service/matching/IndianAmounts.java`. It parses Indian or western grouping, "Rs."/"INR"/"₹", "/-", paise, and lakh/crore (marked approximate). A mis-grouped number is refused.
- `NoticeHeaderFacts.parseAmount` and the `DemandTotals` amount and table patterns now use it. Before this, "Rs 4.5 lakh" was read as 4.5.
- `DemandTotals` gains:
  - `statedTotal` (`:517`): the "Total" row of the demand table, or a sentence stating the total.
  - `reconcile` (`:623`): (a) the stated total and (b) the sum of `demandLines`, with tax, interest, penalty and late fee kept apart. It also notes "interest as applicable" and "penalty equal to the tax" that carry no amount.
  - Demand clauses numbered "(1)", "(2)" at a line start are now read (`CLAUSE_MARK`, `:34`).
- `verifyTotalDemand` (`:1197`):
  - It uses (a), else (b). Both figures go into the partner note.
  - `FLAG_TOTAL_DEMAND_RECONCILIATION` (a warning) carries both amounts when they differ or (a) is missing.
  - The matcher's figure is used only when the text yields neither, and is overruled by the issue amounts when they disagree.
- `ReplyAssemblyService` (`:204`) prints (a) in the Executive Summary, the Client Summary and the Prayer (`notice.total_demand_amount` / `issue.amount_tax`). Without (a) it prints (b) followed by `[[CONFIRM: total demand as computed from the demand lines]]`.
  - The reply's summary table keeps its "Total tax demand" row as the tax figure (`taxTotalForTable`, `:1394`). Late fee, interest and penalty stay on their own rows, so nothing is counted twice.
- `DraftCheckService` figure check (`:194`): the reply's printed total is compared with the notice's own figure, and tax is compared with tax.

**How one notice gave two totals**
- The repository already holds the synthetic notice of the website live runs: `src/test/resources/synthetic/notice_s74_vindhya.txt`, client "Vindhya Build Mart Private Limited".
  - It states no total.
  - Para 8 demands Rs 34,71,680 + Rs 10,23,000 of tax. These are the five issue lines regrouped: 28,64,200 + 3,96,480 + 2,11,000 and 1,20,000 + 9,03,000.
  - Interest is "at the applicable rate", and penalty is "equal to the tax" with no amount.
- **Rs 44,94,680 (website, 10 December)** is the tax clauses, chosen by the code check above.
- **Rs 4,49,46,680 (laptop runner, earlier)** is the matcher's `total_demand_amount`, a model output. `testsupport/SyntheticS74Notice.LIVE_WRONG_TOTAL` and the `DemandTotals` javadoc record it from the 16-11-2026 run. It was printed unchecked before the clause check existed (that check came with dcebcc1; this checkout is shallow and does not contain that commit).
  - It cannot come from parsing the notice: no amount in the text is, or adds up to, 4,49,46,680.
  - Its digits are 44,94,680 with one extra "6". That is a copying error, not a grouping error, so it is not an Indian-format parsing bug.
- **Runner-path weaknesses found and fixed:**
  - The old rule fell back to the matcher's figure whenever the clause reader found no clauses, and it did not compare that figure with the issue amounts.
  - The clause reader did not recognise clauses numbered "(1)", "(2)".
  - Both are fixed above.
- The fixture `src/test/resources/fixtures/synthetic_s74_scn_drc01.txt` has the requested structure:
  - a DRC-01 summary;
  - five tax lines totalling Rs 44,94,680;
  - a Section 74 penalty equal to the tax (Rs 44,94,680);
  - interest "as applicable";
  - a stated total of Rs 89,89,360.

  On it, (a) = (b) = Rs 89,89,360, which is printed with no warning.

**Tests**
- `IndianAmountsTest`: 15 formats, mis-grouped numbers, lakh/crore, prose, and table rows.
- `TotalDemandReconciliationTest`:
  - both fixtures;
  - a stated total that differs from the lines (warning with both amounts);
  - numbered clauses;
  - the two-figures explanation;
  - the website run printing Rs 89,89,360 in the summary and the prayer;
  - a differing stated total becoming a warning finding.
- `TotalDemandVerificationTest` was updated (see below).

## Fault 3: issue matches not saved

**Confirmed cause**
- The SQL was valid; every column exists since V23.
- `V7PipelineWiring.build` (7fa433f `:74`) builds the pipeline by hand, so Spring never called `V7DraftingPipelineService.setTransactionTemplate` (7fa433f `:1640`). `persistIssueMatches` therefore ran without a transaction.
- `set_config('app.current_tenant', …, true)` lasted only for its own statement, so the `INSERT` had no tenant and row-level security refused it.
- Postgres reports that refusal as SQLState 42501, and Spring maps every class-42 error to `BadSqlGrammarException`. That is the "bad SQL grammar" message in the log.
- Reproduced on a migrated Postgres.
- Why `IssueMatchesOnPostgresTest` missed it: it calls `setTransactionTemplate` itself, so it never exercised the production wiring, and it skips without a database. Separately, the rows were stored with placeholder text and before the writers had run.

**Changed**
- `V7PipelineWiring.build` (`:78`) sets a transaction template on the pipeline's data source.
- New `IssueMatchRecord` and `IssueMatchStore` (the SQL lives there).
- `V37__issue_matches_detail.sql` adds `kind`, `alternate_card_ids`, `notice_paras`, `not_this_if`, `facts_to_confirm`, `writer`, and an index on `draft_id`.
- The pipeline returns one record per issue, with its writer:
  - `template_code`, `ai_partial`, `ai_new_issue`;
  - or `partner` when no writer was called (`writerOf`, `:748`).
- `V7DraftPipelineService.restore` puts the real values back into the records.
- `V7DraftRunner.storeIssueMatches` (`:420`):
  - refuses any record that still carries a placeholder;
  - stores the rows inside a savepoint of the draft's store transaction, under the tenant, with the draft and notice ids;
  - on failure, adds the warning `FLAG_ISSUE_MATCHES_NOT_SAVED`, with a plain-English finding, and the draft is still stored.
- The legacy `DraftingWorkflow` and the laptop rig store the same records.
- `GET /v1/drafts/{id}/issues` (`DraftController.java:389`) returns the rows for the caller's tenant, and 404 for another firm's draft.
- `ControllerSqlMatchesMigrationsTest` now checks `IssueMatchStore` and the pipeline source. A column no migration creates fails there, without a database.

**Tests**
- `IssueMatchesWiringOnPostgresTest` (real Postgres): the production wiring stores the rows; a failed insert rolls back to its savepoint and the transaction continues; the route returns every field for the right firm and 404 for another.
- `V7DraftRunnerIssueMatchesTest`: one row per issue, real values only, the draft id and the writer; an insert failure keeps the draft and raises a warning finding; restore covers the records.
- `ControllerSqlMatchesMigrationsTest`.

## Cosmetic: "stub provider" message

**Cause**
- `apps/web/components/matters/notice-tab.tsx:54` (7fa433f) showed the stub sentence whenever `notice.issue` was empty.
- `notice.issue` is a free-text field the parser never writes (the parser fills `notices.issues`), so the sentence appeared for every notice.

**Changed**
- `InboxParseService` (`:122`) records `parse_provider` in the stored parse JSON. It reaches `notices.raw_extracted_json`.
- The page (`notice-tab.tsx:55`) shows:
  - the stub sentence only when `parse_provider` is `stub`;
  - otherwise `notice.issue` or the parsed `issues`;
  - otherwise "No summary was extracted from this notice."

**Tests**
- `ParseProviderRecordedTest`.
- The website has no test runner; typecheck, lint and build pass.

## Rehearsal

**Set-up**
- Fresh `noticedesk_dev` on local Postgres 16 + pgvector. Flyway applied V1 to V37 at startup.
- The real backend jar with `LLM_PROVIDER_PRIMARY=stub`, `SPRING_PROFILES_ACTIVE=dev` and `ALLOW_DRAFT_CARDS=true`.
- Everything through the HTTP API: log in, add client and GSTIN, upload a PDF, wait for local OCR, the stub parse and routing, `POST /v1/notices/{id}/draft`, poll status, then read the draft and `/issues`.

**1. Synthetic DRC-01 + Section 74 fixture (states its total)**
- The stub parse stored the notice as `DRC-01` with no section and `parse_provider=stub`, as in the live run.
- The draft completed.
- The Executive Summary reads "Notice Ref SCN/74/SYN/2024-25/0117 dated 18-11-2024 issued under Section 74 … Total Demand Amount: Rs 89,89,360".
- The partner note reads "Stage template: scn_74" and "Total demand reconciliation: the notice states Rs 89,89,360 …; the demand lines … add up to Rs 89,89,360 (Tax Rs 44,94,680 + Penalty Rs 44,94,680 …). The two agree."
- Findings include the plain-English `FLAG_HEADER_READING_DISAGREES` warning.
- `check_context.stage` = `scn_74`.
- Section 02 names "M/s Sahyadri Cement Depot Private Limited".
- `GET /v1/drafts/{id}/issues` returned 1 row (the stub matcher answers one issue), with the draft id, real values and writer `partner`.

**2. The committed Vindhya notice (no stated total)**
- "issued under Section 74", "Total Demand Amount: Rs 44,94,680 [[CONFIRM: total demand as computed from the demand lines]]".
- A reconciliation warning naming the missing total and the unquantified interest and penalty.
- The disagreement warning.
- "M/s Vindhya Build Mart Private Limited".
- `/issues` returned 2 rows (demand + defect).
- The first run printed `[[MISSING: notice_number]]` for "C.No. IV/16/118/2024-25 Adjn.". I fixed that (`913fc1b`), and the re-run printed "Notice Ref IV/16/118/2024-25 Adjn.".

**Other checks**
- `GET /v1/drafts/<unknown id>/issues` → 404.
- No "Failed to persist issue_matches" line in the backend log.

**Not covered by the rehearsal**
- **Prayer:** the dev `scn_74` prayer template has no total placeholder, so the rehearsal could not show the total in the Prayer. That is covered by `V7HeaderFromNoticeTextTest` and `TotalDemandReconciliationTest`, using a prayer that names the total.
- **Cross-tenant:** only one firm can be bootstrapped, so the cross-firm 404 was shown on Postgres in `IssueMatchesWiringOnPostgresTest`, not through the running server.
- **Website:** I did not open it in a browser. Its change was checked by typecheck, lint and build only.

## Decisions I made

1. **Commit trailers:** commit messages carry no trailers, as the task required. This overrides the session's default attribution lines.
2. **Section vs the matcher:** a section the text states in a heading ("Show cause notice under Section 74", "Section under which the notice is issued: 74(1)") wins over the matcher. A section found only as a first "under Section N" anywhere stays below the matcher's main-issue provision, as before, so a Section 50 letter that mentions Section 73 is not misread.
3. **Header facts vs the matcher:** the text's notice number, date, due date, period, financial year and authority replace the matcher's (a model reading of the same text) when the text gives them.
4. **When the disagreement warning fires:** only when the text gives a section. The stage comparison is `StageDetector` on the upload reading alone vs on the text.
5. **Legal name spelling:** when the notice shows the company suffix, the restored name keeps the notice's spelling; otherwise the firm record's spelling.
6. **Total with no stated total:** (b) is printed even when it includes quantified interest or penalty, as the brief requires. The reply's summary table keeps "Total tax demand" as tax only, with the other kinds on their own rows.
7. **Exact comparison:** totals must match to the rupee. A total the notice writes in lakh or crore gets a 1% tolerance, because it is rounded.
8. **`[[CONFIRM]]` marker:** it follows the existing convention, so it blocks the draft through `CHECK_MARKERS_LIST` and appears in the partner note's "Facts to confirm with the client" list. That list's heading says "client", although this item is for the partner.
9. **Issue kind:** stored as the matcher gives it (`demand`, `defect` or `consequential`; consequential is a demand riding on another).
10. **When issue matches are stored:** with the draft, after the writers, so the writer and the restored text are known. They are not stored before Stage 2 as before. `persistIssueMatches` is kept for callers without a draft store.
11. **Provider field:** `parse_provider` is added to the stored parse JSON for the notice page. The parse prompt and triage are untouched.
12. **Existing tests whose expectations changed because the required behaviour changed** (none deleted; each asserts at least as much as before):
    - `TotalDemandVerificationTest`:
      - "a correct matcher figure adds no note or flag" now asserts no *correction* note or flag, plus the new reconciliation warning.
      - "reproduces the live defect" now asserts the reply no longer prints the matcher's figure; the wrong figure in the notice block is still caught.
      - The prayer now ends with the `[[CONFIRM]]` marker.
    - `DraftFindingsTest.CLAUSE_NOTICE` now states its total (Rs 1,62,000), and `BlockingFindingsEnforcementTest`'s clean reply prints that total, so a clean draft stays clean under the new rule.
    - Golden drafts 06, 07 and 10 were regenerated: the authority now comes from the text, there is a header source line in the partner note, and for 07/10 the computed total carries `[[CONFIRM]]` with the reconciliation warning.
13. **Legacy path:** `DraftingWorkflow` also stores the issue matches.

## Not done, or not verifiable without a live run

- I could not see dcebcc1 (shallow clone), so the date of the runner run that printed Rs 4,49,46,680 is inferred from the test-support record, not from history.
- Whether the officer's live notice of 10 December states a total: if it is the committed Vindhya notice, it does not, and the draft will now print Rs 44,94,680 marked to confirm. A real-model run would confirm that the matcher, partial and new-issue writers fill `issue_matches` with several cards, alternates and facts to confirm. The stub answers only one or two issues.
- Under a real model, `ai_partial` and `ai_new_issue` writer labels and the high-stakes writer (which Section 74 now triggers where it is enabled) were exercised only with fakes.
- No website screen for `/v1/drafts/{id}/issues`, as instructed.
