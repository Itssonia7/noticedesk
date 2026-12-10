# Phase A2 report: citations

Branch `phase-a/a2-citations`, from `phase-a/a1-header-total-matches` (ac96623). No pull request. No live IndianKanoon or model call was made, and the one-time verification job was **not** run.

## Commits

| Hash | What it does |
|---|---|
| `3fc98e4` | Reference classifier. Every citation is typed by code into one of eight classes; compound references are split; `[VERIFY]` is kept as a flag; case citations are read into parties, year and court. |
| `3dd9ab9` | Case-law searches are built from the party names, with a fixed three-step ladder counted against the cap. A hit is judged on party names plus year and court. Optional search filters, off by default. |
| `c15cd10` | Citation library table (V38 `library_citations`), store, extractor and sync; manual verification; seed load syncs the library without searching. |
| `15894c3` | One-time library check (`POST /v1/library/citations/verify`, dry run by default) and the admin-only library routes. |
| `e90014e` | Draft pipeline: only AI-written case law is searched, template citations use their stored library result, grouped findings, `[VERIFY]` kept out of client-facing text, citations block in the partner note. Includes the 10 December replay test. |
| (this commit) | This report. |

## Final test counts

- `mvn -q test` without a database: **1204 run, 0 failures, 0 errors, 19 skipped**. At the start it was 1052 run, 18 skipped; the extra skip is the new real-Postgres test.
- With a local Postgres 16 + pgvector (`NOTICEDESK_TEST_PG_URL` set): **1204 run, 0 failures, 2 skipped**. Those two (`ShortlistDryRunTest`, `V7PdfPipelineRunnerTest`) skip for reasons unrelated to this work. All real-Postgres tests pass, including the new `LibraryCitationsOnPostgresTest` with V38 applied.
- `scripts/check_sensitive_data.sh --commits ac96623..HEAD`: clean before every push. The repository's pre-commit hook also ran on every commit.
- `apps/web` was not touched, so no web typecheck, lint or build was needed.

## Confirmed current behaviour (before this change, at ac96623)

- **Template citations went to IndianKanoon on every draft, together with the AI citations, in one call cap.**
  - `V7DraftingPipelineService.java:526` collected every template citation with `templateCitations(filledTemplates)`.
  - `:537` added each one to `toVerify`.
  - `:543` sent them with `verifyCitations(toVerify, …)`.
  - `:706` added `CHECK_TEMPLATE_CITATIONS_VERIFIED`, which fails on anything not VERIFIED.
- **AI statutes were sent too.**
  - `applyCitationLimit` (`:1602`) treated a statutory id (`id.contains(":")`) as "within the limit". It added it to the list that is searched, but did not count it against the limit.
- **The query was the whole citation string.**
  - `CitationVerificationAgent.java:466` used `searchQuery(r.caseName())`.
  - `searchQuery` (`:713`) removes only a bracketed second case and a reporter *after* the respondent. Its reporter pattern does not recognise "W.P.(C) No. 320 of 2022, decided 18.07.2022 / 2022 LiveLaw (SC) 654", so the docket number, date and LiveLaw citation were searched as part of the title.
  - The new test `CaseLawQueryLadderTest.beforeThisChangeTheWholeCitationWasSearched` shows this.
- **Matching.**
  - A hit counted only if its title matched the name (`:468`).
  - A citation with no structured year was always PARTIAL, because of `r.year() == null` at `:501`.
- **Finding text.**
  - `DraftFindings.java:102` turned NOT_FOUND into "no judgment with this name was found" for every template citation, statutes and circulars included. That was the 15 blocking findings on 10 December.

## What changed, item by item

### 1. Classifier (`3fc98e4`)

- `service/citations/ReferenceClassifier.java`:
  - `classify` at `:135`
  - `classOf` (the rules) at `:175`
  - `splitCompound` at `:216`
  - `normalisedKey` at `:249`
- `ReferenceClass.java` defines the classes. `CaseCitation.java` reads parties, year, court and the separator as written.
- Compound references are typed by their head. Parts are split at "and", "&", ";", "r/w", "read with", "inserted by", "vide" and "with", but only where the text after the join starts with a head of its own. A case-law head is never split.
- `[VERIFY]`, `[[VERIFY]]` and `(VERIFY)` are stripped for classification and kept as `verifyMarker`.
- Hindi head words are read: धारा, नियम, अधिसूचना, परिपत्र, अनुसूची, बनाम, सं.
- Tests:
  - `ReferenceClassifierTest`: 73 table rows, which are all 15 strings from 10 December plus 58 variants (abbreviations, u/s, r/w, Notfn., Circ., CA No., SLP(C), (Bom), (Guj HC), 2023 (70) GSTL 123, MANU/…, Hindi, v/s, बनाम, writ against an AAAR). Plus 5 tests for compound splitting, `[VERIFY]`, normalised keys and the table's coverage.
  - `CaseCitationTest`: 12 rows.

**Classifier rules** (the first rule that applies wins):

| # | Rule | Class |
|---|---|---|
| 0 | Catalogue id such as `CIT-001` | other |
| 1 | Head (after "see", "vide", "CBIC", "Board's" …) is Instruction / Removal of Difficulty Order / `Order No. n/yyyy-Central Tax` / Office Memorandum / Guidelines | instruction_or_order |
| 2 | Head is Circular / Circ. / Cir. / Trade Notice; or "Para x of Circular …" | circular |
| 3 | Head is Notification / Notfn. / Notf. / N/N / NN; or "Entry x of Notification …" | notification |
| 4 | Head is Section / Sec. / S. n / u/s / Rule / r. n / Schedule / Entry / Article / proviso / Explanation / clause / sub-section / Form GST / Constitution / "CGST Act" first, with no "v." | statute |
| 5 | Head is FAQ / Press Release / PIB / Flyer | faq_or_press |
| 6 | AAR / AAAR / "Advance Ruling" / TSAAR / KAR ADRG … anywhere, unless the text is party v. party **and** has a court or docket sign | advance_ruling |
| 7 | v. / vs / v/s / versus / बनाम; In re; a law report (SCC, SCC OnLine, AIR, GSTL, TMI, taxmann, ELT, STR, LiveLaw, ITR, MANU/, INSC …); W.P. / WPA / Civil Appeal / CA No. / SLP / Tax Appeal / R/SCA; High Court / Supreme Court / CESTAT / ITAT / Tribunal; "(Bom)", "(Guj HC)", "(SC)"; "decided dd.mm.yyyy" | case_law |
| 8 | FAQ / press words anywhere; then a notification number (`14/2022-Central Tax`); then a circular number (`122/41/2019-GST`); then a section or rule | faq_or_press / notification / circular / statute |
| 9 | Anything else | other |

### 2. Per-draft searching: only AI-written case law (`e90014e`)

- `V7DraftingPipelineService.java:526` onwards is the new Stage 3 block.
  - AI citations are classified.
  - `applyCitationLimit` (`:1609`) skips anything that is not case law: it is never sent and never counted.
  - `verifyCitations(allCitations, …)` (`:562`) receives AI case law only.
  - Template citations never reach it.
- The cap, the per-issue limit, the usage log and the cost cap are unchanged.
- AI case law that is NOT_FOUND is still removed from the text. Unverified AI case law still blocks (`CHECK_AI_CITATIONS_VERIFIED`).
- Advance rulings are not searched. I could not establish without a live call whether IndianKanoon indexes AAR rulings. AI-written rulings are listed in the grouped warning as "to be verified by a partner".
- Tests: `Dec10CitationSetPipelineTest`, `V7Stage3GoldenDraftTest.templateCitationsAreNeverSearched_…`, `V7ConfirmMarkersAndCitationLimitTest`.

### 3. Library: checked once, stored with the entry (`c15cd10`, `15894c3`)

- **Migration** `V38__library_citations.sql`:
  - One row per (template id, version, normalised key).
  - Columns: card id, citation text, class, `verify_marker`, status (`unchecked` / `verified` / `partial` / `not_found` / `verified_manually` / `not_searchable`), what was matched (title, court, date, URL, document id), check detail, checked at, method (`indiankanoon` / `manual` / `copied` / `classifier`), search count and attempts, manual by / at / source / note, retired at.
  - A check constraint requires a source and a note for `verified_manually`.
  - The table is global like `reply_templates`: no tenant id, no row-level security, granted to `noticedesk_app`.
- **Extractor**: `TemplateCitationExtractor.java`.
  - Uses the same block `citations` lists the draft run read before; `fromFilled` replaces the pipeline's old `templateCitations`.
- **Sync**: `LibraryCitationService.sync` (`:76`).
  - Adds new citations as `unchecked` (case law and advance rulings) or `not_searchable` (everything else).
  - Copies an earlier result for the same normalised key.
  - Retires citations no longer in the template, and the records of template versions no longer stored. A citation that comes back is restored.
  - Runs after the private seed load (`PrivateSeedLoader.java:129`). It never searches.
- **Lookup used by drafts**: `lookup` (`:146`).
- **Manual verification**: `recordManual` (`:168`) applies to every live record with the same key.
- **One-time check**: `LibraryCitationVerifier.java`.
  - `run` is at `:104`.
  - Dry run when `max_searches` is 0 (the default) or `dry_run` is true. It reports distinct citations, minimum and maximum searches (the ladder) and the cost at the configured price. Nothing is written.
  - Real run: a key is started only when its whole ladder fits within the remaining maximum (`:167`). Each key's result is stored right after its search, so a run can be resumed.
  - A key is never searched twice: a stored result is copied, and a key whose search ended in an API error is not searched again by the job (a partner records it manually).
  - 401, 403 and 429 stop the run. A missing token returns 422. A second concurrent run returns 409.
- **Routes**: `LibraryCitationController.java`, admin only. The controller checks `admin()` at `:50`, and `SecurityConfig.java:66` also requires `hasRole("ADMIN")` for `/v1/library/**`.
  - `GET /v1/library/citations?status=&class=&card=&include_retired=`
  - `POST /v1/library/citations/sync`
  - `POST /v1/library/citations/verify` with `{"max_searches": n, "dry_run": bool}` (at most 1000 per request)
  - `POST /v1/library/citations/{id}/manual` with `{"status": "verified_manually"|"not_found", "source", "note"}`
- Tests:
  - `LibraryCitationServiceTest`: extractor, sync, retire, version change, restore, lookup, manual.
  - `LibraryCitationVerifierTest`: dry run, maximum respected, resumable, no duplicate searches, results stored, copied to a new version, API error, auth error, no token.
  - `LibraryCitationRoutesTest`: members refused on every route with nothing touched, anonymous refused, admin list, dry run, manual record, sync.
  - `LibraryCitationsOnPostgresTest`: real Postgres.
  - `ControllerSqlMatchesMigrationsTest.theLibraryCitationSqlNamesOnlyMigratedColumns`: all seven SQL statements of the store checked against the migrations, plus the store file in the parameterised scan.

### 4. What a draft shows (`e90014e`)

- `service/citations/DraftCitationReport.java`:
  - `templateCheck` at `:91`
  - `pendingCheck` at `:154`
  - `officialCheck` at `:181`
  - `partnerNoteLines` at `:282`
- The pipeline adds these at `V7DraftingPipelineService.java:732-735`.

| Situation | What the draft shows |
|---|---|
| Template case law stored `verified` / `verified_manually` | Nothing. |
| Stored `not_found` or `partial` | Blocking `CHECK_TEMPLATE_CITATIONS_VERIFIED`, one finding per citation. It names the citation, the card, template and version, and what the check found (closest judgment, court, date). It says "This is a library problem: fix it in the library entry or have a partner verify it." (`DraftFindings.java:99`) |
| Stored `unchecked`, and advance rulings not manually verified (template or AI) | **One** grouped warning `CHECK_LIBRARY_CITATIONS_PENDING` per draft (`DraftFindings.java:118`). No search, no cost. |
| Statute, notification, circular, instruction / order, FAQ / press, other (template or AI) | **One** grouped warning `CHECK_OFFICIAL_REFERENCES` (`DraftFindings.java:129`): "Official references used in this reply (not case law, not searched)". Listed by class, with the `[VERIFY]` ones first and marked. |

- `[VERIFY]` is removed from every section except 13 (`V7DraftingPipelineService.java:723`). It stays in the partner note ("marked to verify" line) and in the finding.
- The partner note (Section 13) gets a citations block: counts by class, library status counts, AI results, searches in this run and their cost (`:595`). `citation_summary` gains `ik_cost_inr`, `by_class` and `template_by_library_status`.
- `FindingSeverity`:
  - The blocking set is unchanged. `CHECK_TEMPLATE_CITATIONS_VERIFIED` now means "stored library result is not_found or partial".
  - New `GROUPED_WARNINGS` (`:64`) documents the two warnings.
- The old per-citation "no judgment with this name was found" findings for non-case references are gone. Only case law or rulings can reach that check now.
- **Edit re-check** (`DraftFindingsService.java:110-145`) reads the new context entries.
  - A library case stored `not_found` or `partial` blocks while its text is still in the client-facing sections.
  - For drafts made before this change, only case-law names are still re-checked. Their statutes and catalogue ids no longer block.
- Tests:
  - `DraftCitationReportTest`: each stored status and class, message texts, grouping, partner-note block.
  - `BlockingFindingsEnforcementTest`: two new tests (library not_found blocks until removed by edit; unchecked, statute and old-draft statute do not block).
  - `Dec10CitationSetPipelineTest`.

### 5. Better case-law queries (`3dd9ab9`)

- `CitationVerificationAgent.java`:
  - `checkCaseCitation` at `:481`
  - `searchLadder` at `:595`
  - `bestHit` at `:666`
  - `yearMatches` at `:578`
  - `distinctiveParty` at `:646`
- **Query ladder** (each step is one search, counted against the cap; a step equal to an earlier one is skipped):
  1. The party names as cited, without reporters, dockets and dates: "Pradeep Goyal v. Union of India".
  2. For a long name (7 or more words), the two-words-per-party short form: "union india mohit minerals".
  3. With a year, the distinctive non-government party plus the year: "pradeep goyal 2022".
- **Match**: party names normalised on both sides (existing `namesMatch`). A hit whose court and year agree is preferred.
  - Court and year are compared only where the hit gives them.
  - A decision-date year must be exact. A report or docket year may be one year off.
  - Court and year come from the citation text when the writer gave none.
- **Filters**: court (`doctypes:`) and year (`fromdate:`/`todate:`) can be sent as search filters with `INDIANKANOON_SEARCH_FILTERS=true`. They are **off by default**, because that syntax has not been tried against the live service.
- Tests: `CaseLawQueryLadderTest`.
  - Ladders for the three examples and the common shapes (`M/s X v. State of Y`, `X Ltd. vs. Commissioner of CGST`, `CCE v. X`, `In re X`).
  - 11 verifications against fake answers shaped like IndianKanoon's: report year off by one, exact decision year, court mismatch, nothing found.
  - The cap cutting the ladder.
- **This is untested against the live IndianKanoon service.** The fake answers were written for the tests; they were not recorded from the service.

### 6. Tests

- New test classes:
  - `ReferenceClassifierTest`, `CaseCitationTest`, `CaseLawQueryLadderTest`
  - `LibraryCitationServiceTest`, `LibraryCitationVerifierTest`, `LibraryCitationsOnPostgresTest`
  - `LibraryCitationRoutesTest`, `DraftCitationReportTest`, `Dec10CitationSetPipelineTest`
- New test methods in existing classes: `ControllerSqlMatchesMigrationsTest`, `BlockingFindingsEnforcementTest`.
- **Existing expectations changed because the required behaviour changed** (no test was deleted or loosened in what it guards):
  - `CitationNameMatchingTest.noSecondSearchForAShortName_orWhenTheCallCapIsReached`: a short name now gets the ladder's year step, so 2 searches instead of 1. A long name gets 3 instead of 2. It also now asserts that the short form is *not* searched for a short name. The cap-of-1 part is unchanged.
  - `CitationNameMatchingTest.verificationUsesTheNormalisedMatch_andTheBracketFreeQuery`: the NOT_FOUND detail now names the third query.
  - `V7ConfirmMarkersAndCitationLimitTest.aHigherOrZeroLimitChecksEveryCitation`: six cases that are never found now take 12 searches (2 each, within the cap of 15) instead of 6.
  - `V7Stage3GoldenDraftTest.templateCitationsAreVerifiedWithinTheCallCapAndAnUncheckedOneBlocks` is replaced by `templateCitationsAreNeverSearched_unverifiedOnesAreOneGroupedWarning_andAStoredNotFoundBlocks`. The old test asserted the base step 7 rule (template citations searched within the cap, an unchecked one blocks), which this task removes. The new test asserts zero searches, one non-blocking grouped warning, and a blocking finding for a stored not_found.
  - Golden drafts notice_06, 07 and 10, Section 13 notes only:
    - The old "Template citation CIT-001: NOT_CHECKED" lines are replaced by the citations block (catalogue ids are now "other references", listed, not searched).
    - notice_10 gains the citations block lines.

## How many searches the 10 December set would now make

- **Template citations: 0.**
- **The twelve non-case references: 0**, whether they come from a template or from the AI.
- **Kaveri Exports (advance ruling): 0.**
- **AI-written case law only:**
  - Pradeep Goyal: 1 to 2 searches.
  - Mohit Minerals: 1 to 3 searches.
- So **0 to 5 searches (Rs 0 to 2.50 at Rs 0.50)** depending on which citations were AI-written, against 15 searches and Rs 7.50 on 10 December. In the replay test (Mohit Minerals and Kaveri in the template, Pradeep Goyal written by the AI) it is **1 search, Rs 0.50**.
- **Findings:** 0 blocking findings from citations (15 on 10 December). One grouped "not yet verified in the library" warning (Mohit Minerals, Kaveri Exports) and one grouped "official references" warning (twelve entries, the two `[VERIFY]` ones first).

## Running the one-time verification (do the dry run first)

1. Make sure the library lists the templates. This happens automatically after a private seed load, or by hand with `POST /v1/library/citations/sync` (admin session; no search, no cost).
2. Dry run: `POST /v1/library/citations/verify` with `{}` or `{"max_searches": 0}`.
   - Read `distinct_case_citations_to_search`, `searches_needed_min` / `searches_needed_max`, `cost_inr_min` / `cost_inr_max`, `advance_rulings_for_partner` and the `to_search` list with its queries.
   - The price is `INDIANKANOON_COST_INR_PER_SEARCH`. It defaults to 0, so set it (0.50) before the dry run to see the cost.
3. Small real run first, for example `{"max_searches": 10}`. Check the stored results with `GET /v1/library/citations?status=verified` (and `partial`, `not_found`). This is the first time the ladder and match rule will meet the live service.
4. Repeat with a larger `max_searches` until `distinct_case_citations_to_search` is 0. Each run continues where the last stopped.
5. A partner records advance rulings, and cases the search cannot find, with `POST /v1/library/citations/{id}/manual`:
   - `{"status":"verified_manually","source":"…","note":"…"}`, or
   - `{"status":"not_found","note":"…"}`.

**Cost per 100 distinct case citations** at the configured Rs 0.50 per search: **100 to 300 searches, Rs 50 to Rs 150.** That is 1 search when the party names find it, up to 3 when every step runs. The dry run gives the exact range for the real library.

## Decisions I made on my own

1. **Next migration is V38** (V37 is the latest existing one). Table name `library_citations`.
2. **Advance rulings are never searched**, in drafts or in the library job. I could not establish IndianKanoon's AAR coverage without a live call. AI-written advance rulings go in the grouped "pending" warning (non-blocking), as item 4 says for template rulings.
3. **A library advance ruling or case confirmed `not_found` by a partner blocks**, the same as a searched `not_found`. The rule is status-based: "Stored status not_found … BLOCKING".
4. **Catalogue ids such as `CIT-001` are class `other`.** They are listed in the official-references warning. They used to block as "cannot be verified".
5. **Official references are no longer written to the `citations` table.** Only case law and rulings are, with library statuses mapped to the existing allowed values. Official references are in the grouped finding and the check context. The `citations_status_check` constraint was left as it is.
6. **Ladder step 2 is the existing two-words-per-party short form, used only for long names** (7 or more words), as before. This keeps the existing behaviour for short names, which already are their own short form. Step 3 (distinctive party plus year) is new.
7. **Search filters are behind `INDIANKANOON_SEARCH_FILTERS`, off by default**, because the filter syntax is unverified. The court and year are always compared on the hits instead.
8. **Matching relaxations:**
   - A hit that gives no court or year is not a mismatch.
   - A report or docket year may be one year off the judgment year; a decision-date year must be exact.
   - A citation with no year at all is still PARTIAL, as before.
9. **The library job does not retry a key whose search ended in an API error.** This is a strict reading of "never search the same normalised key twice". A partner records such a key manually. An auth or rate-limit error (401, 403, 429) is not counted as an attempt.
10. **The job starts a citation only if its whole ladder fits within the remaining `max_searches`.** A step is never cut short by the maximum, which would store a false `not_found`. `max_searches` is capped at 1000 per request.
11. **Concurrent runs are prevented within one app instance only** (409). There is no database lock across instances.
12. **Any firm admin (managing partner or partner) may manage the library.** The library is global, not per tenant, like `reply_templates`.
13. **A manual verification applies to every live record with the same normalised key** (for example, the same ruling in two template versions).
14. **The sync covers `reply_templates` rows that are not retired** (draft, provisional, active). Learned-library templates (LRN cards) are not listed in the library. Their citations read as "not yet verified in the library" in a draft.
15. **The sync runs after the private seed load**, inserting records only. The verification job never runs on startup, seed load or during a draft.
16. **The edit re-check of drafts made before this change** still re-checks their case-law template citations the old way. It ignores their statutes, notifications and catalogue ids, which no longer block.
17. **A partner-note line lists the `[VERIFY]` references**, so the marker "stays in the partner note" as required.
18. **Commit messages have no trailers**, as the task instructs. That differs from the session's default attribution lines.

## Not done, or not verifiable without a live run

- **The ladder, the party-name parser and the match rule are untested against the live IndianKanoon service.** All responses in the tests are fakes I wrote. The first small real run of the library job (step 3 above) is where this gets tested.
- **IndianKanoon's filter syntax** (`doctypes:`, `fromdate:`, `todate:`) is untested. Filters are off by default.
- **Whether IndianKanoon indexes AAR / AAAR rulings** is unknown.
- **The verification job was not run.** No library record has a search result yet, so until it is run, every template case citation shows in the grouped "not yet verified in the library" warning.
- **No website screen.** The existing findings panel shows the new findings like any other.
- **Concurrent job runs across several app instances** are not prevented (see decision 11).
