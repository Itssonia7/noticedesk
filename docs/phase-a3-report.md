# Phase A3 report: four code-only guardrails

Branch `phase-a/a3-guardrails`, from `phase-a/a2-citations` at 5e3eba2. No prompt file and no model instruction was
changed: `git diff --stat 5e3eba2..HEAD -- noticedesk-java/src/main/resources/prompts` is empty. No paid or live call
was made. All fixtures are synthetic. `scripts/check_sensitive_data.sh --commits 5e3eba2..HEAD` passed before every push.

## Commits

| Hash | What |
|---|---|
| a61fdd6 | Guardrail 2: the matcher may only choose cards it was shown (V39 `rejected_card_id`) |
| 7c89408 | Guardrail 3: a ready draft is used only within its validity (V40 `proposed_card_id`, `status_reason`) |
| 13bfe30 | Guardrail 1: the notice's objections are counted by code (V41 `uncovered` status); golden drafts 06, 07, 10 regenerated |
| 447b4fb | Guardrail 4: matching is measured (V42 `matching_logs`, admin route) |
| 654dc3c | Real-Postgres test of the V39 to V42 migrations |
| (this commit) | This report |

## Test counts

| | Run | Pass | Fail | Skipped |
|---|---|---|---|---|
| Start (5e3eba2), no database | 1204 | 1204 | 0 | 19 |
| End, no database (`mvn -q test`) | 1272 | 1251 | 0 | 21 (the 19 before, plus the 2 new Postgres tests) |
| End, local Postgres 16.16 + pgvector (`NOTICEDESK_TEST_PG_URL` set) | 1272 | 1270 | 0 | 2 (they need private data or a live key) |

68 tests were added. With the database, all Flyway migrations V1 to V42 apply, and the 17 real-Postgres tests that run
pass, including the new `GuardrailsOnPostgresTest`.

## The four audit findings: what the code did at 5e3eba2

1. **"Every issue answered" only saw the matcher's own list.** `DraftCheckService.java:119-141` (CHECK_EVERY_ISSUE_ANSWERED)
   loops over `matchingResult.issues()`, so an objection the model never listed could not fail it. The independent
   `demandCoverageCheck` (`DraftCheckService.java:444-467`) only reads the demand clauses and table. A dropped numbered
   objection that a demand-clause amount does not name (or whose amount appears anywhere in the reply) passed silently.
   The synthetic Section 73 fixture reproduces this: the seven matcher issues never cite paragraph 8 (Objection 7,
   penalty).
2. **Cards validated against the catalogue, not against the shortlist shown.** `IssueMatchingAgent.java:480-483` built
   `validCardIds` from `cards` (the whole visible catalogue). The primary card was checked against it at `:654` and the
   alternates at `:674`, although the prompt carried only `shortlist.cards()` plus the titles-only block (`:464-466`).
3. **A ready draft outside its period was used anyway, and section and stage were never checked at fill time.**
   `TemplateFillService.java` at 5e3eba2:
   - `:359-366` accepted any version that merely *overlaps* the period;
   - `:145-149` gave only `warn:period_crosses_template_version` when the period crossed a version boundary;
   - `:369-390` used the *nearest* version with `warn:template_window_mismatch` when none overlapped (the Rule 86B case);
   - `:346-356` used the *latest* version with `warn:period_not_normalised` when the period could not be read.

   `fillTemplateForIssue` (`:103-217`) reads only the period; nothing compares the card's stages or the proceeding's
   section with the notice.
4. **Matching was not measured.** The matcher summed tokens into `MatchingResult` (`IssueMatchingAgent.java:554-557`), but
   nothing stored them per draft. `recordShortlist` (`V7DraftingPipelineService.java:950-965`) wrote only counts to the
   partner note. No label scores, ranks, cutoffs or per-call cost were kept. `AnthropicLlmProvider.java:334` reads
   `output_tokens` with the comment "includes thinking tokens"; the provider reports no separate thinking figure.

## What changed, per guardrail

### Guardrail 1: the notice's objections are counted by code

- **Reader.** `service/matching/NoticeObjections.java:105` (`read`) reads, in this order of preference:
  1. numbered headings at a line start: Objection / Issue / Ground / Allegation / Observation / Discrepancy / Point /
     Para, and the Hindi आपत्ति / मुद्दा / आधार / आरोप / विसंगति / बिंदु / अनुच्छेद / पैरा, with optional "No." / "संख्या",
     Devanagari or roman numbers, and a bilingual echo such as "आपत्ति संख्या 2 / Objection No. 2:". Only the label kind
     with the most distinct numbers counts, and a recap of a number already seen is not a new objection;
  2. otherwise the lettered / roman clauses after "show cause … why" (`DemandTotals.demandClauses`, new);
  3. otherwise the rows of the demand table (`DemandTotals.demandLines`).

  Each objection carries its label as written, its paragraph numbers (the leading paragraph plus its `N.k`
  sub-paragraphs), a title (`IssueTitles.firstSentence` + `cap`) and its amounts split by kind. Late fee, interest and
  penalty are the labelled figures. Tax is the figure the notice arrives at ("excess of", "works out to", "amounting to",
  …), else the one followed by "payable" / "not paid", else the one followed by its CGST/SGST/IGST split, else the only
  tax amount. Procedural defects (`DefectChecker`) are not read as objections.
- **Coverage.** `service/matching/ObjectionCoverage.java:87`, with the rules in the class comment: paragraphs or label
  first (one issue may cover several this way); then the same amount; then the same heading (normalised, or containment
  when the shorter has at least four words). An issue used for paragraph cover, or already used for an amount / heading
  cover, cannot cover another objection that way. Defect issues never cover.
- **Pipeline.** `V7DraftingPipelineService.java:471` calls `countObjections` (`:1613`) after the validity gate. For each
  uncovered objection it:
  - assigns the next free issue number;
  - adds a gap marker `[[MISSING: reply to Objection 7 (penalty, Rs 25,000) — not identified by the system; a CA must add it]]`;
  - adds a partner note line;
  - creates an `issue_matches` record with status `uncovered`, kind `demand`, its paragraphs and amounts, writer
    `partner` (`withUncovered`, V41 migration);
  - creates a check entry.

  No writer is called for it. The partner note always gets "Objections in the notice by code: N. Issues identified: M.
  Uncovered: K."
- **Reply.** `ReplyAssemblyService.java:270` (Section 04 heading and marker), `:324` (Section 01 line), the Section 02
  count, `:566` (Section 13 line) and `:693` (Word layout metadata). The overload `assembleReply(…, gaps)` keeps the old
  signature.
- **Findings.**
  - `DraftCheckService.objectionCoverageCheck` (`DraftCheckService.java:503`): `CHECK_OBJECTIONS_COVERED`, BLOCKING
    (`FindingSeverity`), one finding per objection (`DraftFindings.java:84`). The message names the label, heading,
    amounts, paragraphs, the gap's issue number and the demand-clause lines that belong to it.
  - It is in `RECHECKED_ON_EDIT`. The uncovered objections are stored in the check context (`uncovered_objections`), and
    `DraftFindingsService.java:104` re-runs the check on an edited text. A finding stays open while the marker is in the
    text, or after the marker is deleted unless sections 04–07 name the label, state one of its amounts or carry its
    heading.
  - Export, approve and final therefore answer 409 until such an edit is made or an admin overrides the finding (the
    existing override route).
  - `CHECK_ISSUES_WITHOUT_OBJECTION`: grouped WARNING listing matcher issues that map to no code-found objection.
  - `CHECK_OBJECTIONS_COUNTED`: WARNING when nothing could be counted ("the notice's objections could not be counted by
    code for this layout; the issue list is the system's reading only").
- **No duplicate findings.** A demand line linked to an uncovered objection (same amount, or a non-tax line of a kind
  the objection states whose section the objection's text names) is left out of `CHECK_DEMAND_LINES_ANSWERED`
  (`DraftCheckService.java:453`, the new overload) for as long as the objection is open, at generation and on re-check.
  It appears once, inside the objection's finding.
- **Tests.**
  - `NoticeObjectionsTest`: 13 table-driven layouts (both synthetic notices, Issue No. without paragraph numbers,
    "Objection n -", "Para n.", lettered clauses only, demand table only, Hindi-English bilingual, Hindi with Devanagari
    digits, roman grounds, heading on its own line, recap not double-counted, no numbering) plus 2 tests on amounts and
    defects.
  - `ObjectionCoverageTest` (7 cases).
  - `DroppedObjectionPipelineTest` (6): fake matcher drops Objection 7 of 7. It checks the `uncovered` row, the writers
    called for issues 1–7 only, the marked gap and partner lines, one blocking finding, no duplicate demand-line finding,
    export 409 → still 409 after an edit that only deletes the marker → closed after a CA writes the reply → 200, the
    admin override path, the all-covered case, the uncountable-layout warning and the grouped reverse warning.

### Guardrail 2: the matcher may only choose cards it was shown

- `IssueMatchingAgent.java:369` (`shownCardIds`): the shortlist's full cards plus its titles-only siblings, or the
  whole catalogue when the shortlist is off or at level `full`. It is used at `:610`.
- A chosen card not shown (`:796`): status `none`, cards cleared, flag `card_not_shown: <id>`. An id that is not in the
  catalogue at all keeps `unknown_card_id` as well.
- The flag drives:
  - a WARNING finding per issue (`IssueFlags` visible flag; message at `DraftFindings.java:198`: "the system proposed
    entry NDK-xxx, which it was not shown; treated as no match");
  - a partner note line (`V7DraftingPipelineService.recordCardsNotShown`, `:1021`);
  - `issue_matches.rejected_card_id` (V39) and `status_reason` (V40), shown by `GET /v1/drafts/{id}/issues`.
- An alternate not shown is dropped and logged (`:811`). No retry call.
- **Tests.** `ShortlistOnlyValidationTest` (6): on-shortlist kept; off-shortlist → none + flag + stored id + warning +
  partner line; alternate dropped; shortlist disabled → as today; titles-only counts as shown. `IssueMatchingAgentTest`
  expectations updated (below).

### Guardrail 3: a ready draft outside its validity is not used

- `service/matching/ReadyDraftValidity.java:100` (`check`) tests three parts from structured fields only:
  - **period**: every month of the issue period must sit inside one template version's `effective_from`/`effective_to`
    and inside the card's `period_from`/`period_to`; "spans versions" when only versions together cover it;
  - **section**: card `stages` `scn_73` / `scn_74` restrict a show cause notice to Section 73 / 74; `generic_scn` and
    `other` do not restrict; Section 74A takes either;
  - **stage**: the card's `stages` against the shortlister's stage table for the header's resolved stage, the 73/74
    split left to the section part.

  A part with no data passes and is listed.
- `TemplateFillService.selectTemplate` (`TemplateFillService.java:329`) now returns a version only when it covers the
  whole period, otherwise no template with the reason. The nearest-version and latest-version branches and the
  crossing warning are gone. A new `templateVersions(cardId)` lists the versions.
- **Pipeline gate.** `V7DraftingPipelineService.applyValidityGate` (`:1720`, called at `:462`, after the stage
  correction and before the template-variable call, so a refused template costs nothing). It runs for every full or
  partial issue whose card has a ready draft. A failure makes the issue `none` with no card and adds the flag
  `ready_draft_not_valid: <card>: <part: reason>`.

  That flag drives:
  - a WARNING finding per issue (`DraftFindings.java:202`);
  - a partner note line;
  - `issue_matches.proposed_card_id` and `status_reason` = "ready draft not valid for this notice: …";
  - the writer's input: the issue JSON the new-issue writer already receives includes `flags`, so the reason reaches it
    as one factual line without any prompt change.

  The issue then follows the existing no-ready-draft path (new-issue writer). Such an issue is not saved to the learned
  library (`:669`), because it has a card.
- **Missing data.** One grouped WARNING per draft, `CHECK_READY_DRAFT_VALIDITY_RECORDED` (`:1785`), lists each entry
  used, its template and version, and which parts are not recorded. It never blocks.
- **Stage template.** It now always follows the header's resolved stage (`:695`). The earlier switch to a stage derived
  from the matcher's section is removed. A stage with no template keeps the blocking `FLAG_STAGE_TEMPLATE_MISSING`.
- **What happened to the earlier flags:**
  - `warn:template_window_mismatch` (FLAG_TEMPLATE_WINDOW_MISMATCH, blocking) and `warn:period_not_normalised`
    (FLAG_PERIOD_NOT_NORMALISED, blocking) are no longer raised for any new draft. The constants, finding messages and
    blocking severity stay because drafts made before this change hold them as stored findings, which an edit carries
    forward unchanged (documented in `FindingSeverity`).
  - `warn:period_crosses_template_version` is no longer raised; the constant is kept only so old references compile.
  - The Section 13 notes for these flags in `ReplyAssemblyService` are now unreachable for new drafts.
  - `STAGE_MISMATCH` (the matching-stage appeal/reply class check, blocking) is unchanged. It describes a card choice,
    not a template used out of validity.
- **Tests.**
  - `ReadyDraftValidityTest` (16): Rule 86B; covered; partly covered; spans two versions; card window; unreadable period;
    FY 2017-18; section mismatch; 74A / generic; section not tested outside an SCN; stage mismatch (DRC-01A, appeal),
    `other`; both parts reported; missing data; no template; notice context.
  - `ReadyDraftValidityPipelineTest` (5), on the synthetic Section 74 notice: **Rule 86B (valid from 01-01-2021, issue
    period January–March 2020) → `none` with the reason, proposed card stored, new-issue writer called with the flag,
    no template text in the reply, warning finding**; spanning versions; section mismatch; stage mismatch; valid use plus
    one grouped warning for missing data.
  - Existing selection tests updated (below).

### Guardrail 4: matching is measured

- **Capture.** `ApiUsageLogService.startCapture` (`ApiUsageLogService.java:95`) records the calls logged on the run's own
  thread; the process-wide listeners would mix concurrent drafts.
- **Matcher.** `IssueMatchingAgent.matchNoticeWithOcrText` (`:493`) wraps the work in a capture and times the title pass
  and the matching loop. `withTelemetry` (`:527`) attaches a `MatchingTelemetry` (new,
  `service/matching/MatchingTelemetry.java`) to the result. It holds the label score of every card shown (the same
  `CardShortlister.scores` as the shortlist), the cutoffs in force, and for each step:
  - model, number of calls, retried, input / output / cache-read / cache-write tokens;
  - `reasoning_tokens: null` with the note that the provider includes them in output tokens;
  - max_tokens, effort, duration;
  - INR cost split into input / output / cache from the configured prices (null when the model has no price).
- **Log.** `V7DraftingPipelineService.buildMatchingLog` (`:1458`) builds:
  - `shortlist`: shown = shortlist / catalogue; per card id, rank by label score, score, full or title-only, label pick,
    and title pass `kept` / `added` / `not named`, or why it was added;
  - `cutoffs`;
  - `calls`;
  - `issues`: rank and score of the chosen card and of each alternate, `chosen_top_scored`, rejected id;
  - `summary`.

  It is restored like everything else (`V7DraftPipelineService` restore) and stored by `V7DraftRunner.storeMatchingLog`
  (`:455`) in its own savepoint through `MatchingLogStore` (V42 `matching_logs`, row-level secured, under the tenant,
  linked to draft and notice).
- **Partner note.** Two lines: "Matching cost: Rs … (input …, output …, cache …); title pass …; matching call …" and
  "Chosen entry was the top-scored one for X of Y matched issues."
- **Route.** `GET /v1/drafts/{id}/matching-log` (`DraftController.java:433`): 404 for another firm's draft (checked
  first), 403 for a member, 404 when no log was recorded.
- **Never fails a draft.** A build failure or missing measurements (`buildMatchingLogSafely`, `:1421`), a placeholder
  left after restore, or a failed insert each give the WARNING `CHECK_MATCHING_LOG` with the reason
  (`DraftFindings.java:107`) and a log line. The draft is stored either way.
- **Tests.**
  - `MatchingLogTest` (4): real matcher and title pass on fake priced models; ranks, kept / added, cutoffs, both calls'
    tokens, the exact INR split, chosen-card ranks, "1 of 2", partner lines, no text in the log; a retry recorded;
    missing measurements → warning; store failure returned, never thrown.
  - `V7DraftRunnerMatchingLogTest` (2): the full website run stores one log under tenant / notice / draft with no
    placeholder, client detail or notice text; a failed insert keeps the draft and gives a warning finding.
  - `MatchingLogRouteTest` (4): admin 200, member 403, other firm 404, no log 404.
  - `ControllerSqlMatchesMigrationsTest`: new SQL statements checked against the migrations.
  - `GuardrailsOnPostgresTest`: on real Postgres.

### Migrations

- V39 `issue_matches.rejected_card_id`.
- V40 `issue_matches.proposed_card_id`, `status_reason`.
- V41 drops and re-adds `issue_matches_status_check` with `uncovered` (the V23 inline check's generated name; verified
  on Postgres 16).
- V42 `matching_logs` with RLS and the app grant.

No existing migration was edited. `ControllerSqlMatchesMigrationsTest` asserts the new columns and every new SQL
statement (`IssueMatchStore` INSERT/SELECT, `MatchingLogStore` INSERT/SELECT).

## Existing test expectations changed (the required behaviour changed)

- `IssueMatchingAgentTest` (2 assertions): an unknown primary id is also "not shown", so its flag list now has
  `card_not_shown: NDK-999` after `unknown_card_id`.
- `TemplateFillServiceTest`: three tests replaced:
  - overlap-only window → no template;
  - nearest version with warning → no template;
  - latest version for an unreadable period → no template, unless the version has no dates.

  The FY 2017-18 test is unchanged.
- `PeriodNormalizerTest`:
  - the five period cases that need both versions (FY 2020-21 written five ways) now expect no version;
  - the "crossing uses the end version with a warning" and "unreadable period uses the latest version" tests now expect
    no template.
- `V7Stage3PipelineTest`: the issue whose only template window misses FY 2019-20 is now refused and sent to the
  new-issue writer with the reason, instead of being filled from the nearest version.

## Golden drafts regenerated (commit 13bfe30)

- `notice_06`: its notice text is the placeholder "OCR Text". The partner note gains "Objections in the notice by code:
  0. Issues identified: 2. Uncovered: 0." and the "could not be counted" line.
- `notice_10`: the partner note gains "Objections in the notice by code: 3 … Uncovered: 0 (read from the notice's demand
  clauses)".
- `notice_07`: clause (c) "Penalty under Section 73(9) should not be imposed" has no issue in the fixture's matcher
  result.
  - It is now issue #3 with a marked gap in Section 04, a Section 01 line and a Section 13 line.
  - Section 02 says the notice raises 3 issues.
  - The marker list gains the gap.

  This is the intended behaviour: it is exactly the audit's failure mode.

Guardrails 2, 3 and 4 changed no golden draft. The Guardrail 4 warning for mocked matchers is added after Section 13 is
rendered.

## Validity fields the library carries today (for the library owner)

Read from the schema and the development seeds only; the real library is private and was not inspected.

| Part | Structured field today | Notes / missing |
|---|---|---|
| Period | `reply_templates.effective_from` / `effective_to` (DATE) | Dev seeds: 8 templates 2017-07-01 to 2099-12-31, one from 2024-04-01. A template with neither date passes with the grouped warning. |
| Period | `issue_cards.period_from` / `period_to` (**TEXT**) | Dev seed uses ISO dates. ISO and day-first dates are read; any other text is treated as not recorded. These should be DATE columns. |
| Stage | `issue_cards.stages` (JSON list) | Values seen: `scn_73`, `scn_74`, `generic_scn`, `drc_01a`, `asmt_10`, `rfd_08`, and in the stage table `order_appeal`, `refund`, `registration`, `recovery`, `inspection`, `audit`, `other`. A card with an empty list passes with the warning. |
| Section | none of its own | Inferred only from `stages` `scn_73` / `scn_74`. There is no `scn_74a` card stage and no field for "Section 73 / 74 / 74A / other proceeding". `issue_cards.sections` holds the card's legal provisions, not the proceeding, and is not read as a limit. |
| Template stage / section | none | `reply_templates` carries no stage or section; it inherits the card's. |
| "Not this if" | free text | Not parsed (by instruction). Limits written only there are not enforced. |

Requests to the library owner:
1. Give every card a non-empty `stages` list, and `period_from` / `period_to` as dates.
2. Give every template version real `effective_from` / `effective_to`, ending a version where the next begins, e.g. the
   Rule 86B entry from 01-01-2021.
3. Add explicit Section 74A entries where a card applies to them.
4. Consider a structured proceeding-section field.

## Decisions made without asking

1. "Shown" = the shortlist's full cards **and** its titles-only siblings. The prompt lists those by title and allows them
   as alternates; a titles-only primary is already lowered to partial.
2. An id that is not in the catalogue is also recorded as rejected (`card_not_shown`), keeping `unknown_card_id`.
3. Validity is checked against the issue's own `period` fact (the one the fill uses), not the header's tax period. An
   issue with no period keeps the existing `[[MISSING: period]]` path.
4. "Every month covered" is implemented as full containment of the period widened to whole months. The start is moved
   up to 1 July 2017 as before. The card's window and one template version's window must both contain it.
5. An unreadable issue period is **refused** when any version or the card has dates (it cannot be checked). It is used
   only when nothing is dated.
6. Section 74A notices accept cards limited to 73 or 74, following the shortlist's existing stage table. The section is
   tested only for show cause notices.
7. The gate covers full **and** partial matches, since a partial passes the template to its writer. Refused issues keep
   their alternates; their cards are cleared.
8. Without catalogue access (narrow unit tests) section and stage are not reported as "not recorded".
9. The stage template always follows the header's resolved stage. The previous switch based on the matcher's section
   reading was removed, as instructed.
10. Objection layouts are tried as headings, then demand clauses, then demand table. Clauses are not counted when
    headings exist, to avoid double counting with the demand-lines check.
11. A paragraph shared by several objections (the demand-clause paragraph) does not count for paragraph cover.
12. Defect issues never cover a demand objection and are not listed as "issues without an objection".
13. For clause / table layouts only, three extra cover rules apply:
    - an issue naming the clause's section;
    - the tax issues together when their sum equals the tax clause;
    - an amount-less interest clause once a tax objection is covered (consequential).

    Penalty clauses get no such relief.
14. An uncovered objection takes the next issue number after the matcher's and appears in Sections 01, 02, 04 and 13
    and in the Word layout.
15. Re-check closure: the gap marker must be gone **and** sections 04–07 must name the label, an amount or the heading.
    Deleting the marker alone keeps the finding open.
16. "Top-scored" means the chosen card's label score equals the highest score on the list and is above zero; ties
    count. Ranks and "X of Y" are only measured when a shortlist narrower than the catalogue was shown.
17. Cost split: each part (input, output, cache read + write) priced separately with the configured price; null and
    "not computable" when the model has no price.
18. `GET /matching-log`: tenant 404 first, then 403 for non-admins, then 404 when no log exists.
19. Fixed a latent bug I reused: `DemandTotals.amountOf` (`DemandTotals.java:43`) called itself when `IndianAmounts.parse`
    returned null (a stack overflow). It now returns null, which every caller already skips.

## Not done, or not verifiable without a live run

- No live run. The reader's precision on real OCR text (noise, broken lines, tables flattened by OCR, scanned Hindi) is
  untested. The 13 layouts are synthetic.
- The penalty-clause gap (as in golden 07) may fire often on clause-layout notices until the matcher lists consequential
  penalty as an issue. That is the next session's prompt work; measure it on the live set.
- Real token counts, cache reads and costs of the title pass and matching call come only from a live run. Thinking
  tokens cannot be separated with the current provider response; the log says so.
- Only the development seed library was read. Whether the private library's cards and templates carry `stages` and
  dates (and so how often the grouped warning fires) needs the library owner.
- The website's findings panel was not opened. The new findings use the existing finding shape, so they should show
  there unchanged.
- Migrations were verified on a local Postgres 16.16 with pgvector, not on the deployed database.
- Two tests remain skipped even with the database; they need private data or a live key.
