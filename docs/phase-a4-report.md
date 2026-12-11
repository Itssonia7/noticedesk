# Phase A4 report: the matcher may answer "unsure"

Branch `phase-a/a4-unsure`, from `phase-a/a3-guardrails` (8887c1b). No pull request was opened.

**No paid call was made.** No real model and no IndianKanoon call ran in this session; every model answer in the tests
is a fake. The code paths for an unsure answer are tested; **whether a real model answers "unsure" where it should, and
only there, is unverified** until the paid run of `docs/website-live-test.md` (section "Phase A4 paid test").

## Commits

| Commit | What |
|---|---|
| `e5f8d32` | Matching prompt v4 (default, `MATCHING_PROMPT`; v3 kept): the forcing passages replaced by status `unsure`; parser and records read unsure answers; unknown status handling; candidates not shown dropped and reduced; v4 user message carries the objections block |
| `cac2876` | An unsure issue is not written: marked gap, "reply awaited", partner note, counts line; candidates through the ready-draft validity gate and reduction; V43; one blocking finding per unsure issue; candidates' rank and score in the matching log; goldens 06, 07, 10 regenerated |
| `97117f0` | `GET /v1/drafts/{id}/issues` returns candidates, deciding facts and the CA's choice; real-Postgres test of the route |
| `cb31da2` | `POST /v1/drafts/{id}/issues/{issue_no}/choose` (API only, no regeneration, no model call) |
| `898d4be` | Offline evaluation of the v3 and v4 prompts on two new synthetic notices |
| `d781362` | Runbook for the paid test of this branch |
| (this commit) | This report |

## Test counts

| Run | Tests | Failures / errors | Skipped |
|---|---|---|---|
| Start (8887c1b), no database, as given | 1272 | 0 | 21 |
| End, no database (`mvn -q test`) | 1317 | 0 | 25 (the 21 real-Postgres tests skipped at the start, plus the 4 new ones in `UnsureOnPostgresTest`) |
| End, local Postgres 16.15 + pgvector (`NOTICEDESK_TEST_PG_URL` set) | 1317 | 0 | 2 (need private data or a live key: `ShortlistDryRunTest`, `V7PdfPipelineRunnerTest`) |

The full suite ran before every push (with the local Postgres from the second push on; the first push was checked
without a database: 1284 run, 0 failures, 21 skipped). `scripts/check_sensitive_data.sh --commits 8887c1b..HEAD` passed
before every push. No existing test was deleted or weakened. Changed expectations: the three golden drafts below.

## The forcing passages (`issue_matching_v3.md`, quoted) and their replacements

The audit's three passages, confirmed at the reported lines:

- **Line 43** (rule 2): "Do not return a list of candidates as the answer. Being unsure between two sibling cards is NOT a
  reason to leave `card_id` null or to call the match partial: pick the one whose DECISIVE facts match and put the other in
  `alternates`."
- **Line 78** (Partial discipline, end): "If every DECISIVE fact is present, the status is `"full"` even when the notice's
  amounts, DIN, dates of hearing or annexures are missing, and even when alternates exist. Doubt, a shortlist, a missing
  amount, a missing annexure or an absent CLIENT fact is never a reason for `"partial"`."
- **Line 246** (self-check 8): "every issue whose DECISIVE facts are all present is `"full"`."

Replacements in `issue_matching_v4.md`:

- Line 43: "Never guess between siblings. When two or three shown cards plausibly fit and the notice does not state the
  fact that decides between them, the status is `"unsure"`: `card_id` null, `alternates` `[]`, `candidates` = 2 or 3
  `{"card_id", "why"}`, most likely first, `why` one short line on why it might fit, and `deciding_facts` = the fact(s) that
  would settle the choice, each a question a CA can answer from the client's file ("Was the credit reversed before the
  notice was issued?"). Never prefer a card because it is listed first, more general or more specific."
- Line 79: "If every DECISIVE fact is stated and no shown sibling fits equally, the status is `"full"` even when the
  notice's amounts, DIN, dates of hearing or annexures are missing. Doubt between siblings is `"unsure"`, never
  `"partial"`; a shortlist, a missing amount, a missing annexure or an absent CLIENT fact is never a reason for
  `"partial"`."
- Line 248 (self-check 8): "every issue whose DECISIVE facts are all stated, no sibling left open, is `"full"`; a guess
  between siblings is `"unsure"`."

Other small, local edits that the rule needs (all in v4 only):

- Line 39, rule 2 heading: "One primary card per issue, up to two alternates; or `unsure`."
- Line 70, `full`: "DECISIVE facts are ALL **stated** in the notice" (was "present").
- Line 73, new status bullet: "`"unsure"`: siblings fit and the deciding fact is not in the notice (rule 2). `card_id` is
  `null`." `none` and `partial` are word for word as in v3.
- Line 76 (untestable NOT THIS IF rules) and line 98 (a date boundary the notice does not state): both also pushed a pick
  when the untestable fact is the one that separates two siblings. Added: "... unless it names a shown sibling ("use
  NDK-xxx") that fits: then the ground is `"unsure"` between the two" and "...; when a shown sibling sits on the other side of
  that boundary, the ground is `"unsure"`".
- Line 95: boundary lines are also written for each unsure candidate.
- Line 129, output contract: "An `"unsure"` issue has `"card_id": null`, `"alternates": []`, `"candidates": [{"card_id":
  "...", "why": "..."}, ...]`, `"deciding_facts": ["...?"]` and `client_facts_to_confirm` `[]`; other issues omit
  `candidates` and `deciding_facts`."
- Line 243, self-check 3: "... every issue with status `"none"` or `"unsure"` has `card_id` null; every `"unsure"` has 2 or 3
  shown `candidates` and at least one `deciding_facts` question."

No requirement to quote evidence was added.

## Prompt sizes

| Prompt | Characters | Estimated tokens (chars / 4) |
|---|---|---|
| `issue_matching_v3.md` | 38,937 | ~9,734 |
| `issue_matching_v4.md` | 40,058 | ~10,014 |
| Growth | +1,121 (+2.88%) | ~+280 |

The rules are the cached system prompt; the growth is paid once per cache write. The objections block is per call
(user message): for the synthetic Section 73 notice it is 7 lines plus the instruction line, about 1,200 characters
(~300 tokens, uncached).

## What changed, item by item

### 1. "Unsure" is a legal answer

- Prompt: `noticedesk-java/src/main/resources/prompts/issue_matching_v4.md` (lines above); v3 kept unchanged.
- Selection: `matching.prompt` / env `MATCHING_PROMPT` (`application.yml:174`, `AppProperties.java` `Matching.prompt`),
  default `issue_matching_v4`; `IssueMatchingAgent.promptFile()` (`IssueMatchingAgent.java:463`) returns v3 only for
  `issue_matching_v3` / `v3`, anything else is v4 (unknown values with a warning). The prompt version in use is recorded in
  the matching log (`shortlist.cutoffs.prompt`, `IssueMatchingAgent.java:701`).
- Records: `MatchedIssue` gains `candidates` and `decidingFacts` (`IssueMatchingAgent.java:101`), `UnsureCandidate(cardId,
  reason, readyDraftNotValid)` (`:215`), statuses `STATUS_FULL/PARTIAL/NONE/UNSURE` (`:240`), copy helpers `withFlags`,
  `withNumbers`, `withCandidates` that keep the candidates (the code-defect merge now uses them, `CodeDefectMerger.java:120, 168`).
- Parser: `IssueMatchingAgent.java:944` (unknown status) and `:958` (unsure). Statuses are read case-insensitively. An
  unknown status is `unsure` when it names at least two shown cards, else `none`, with the flag `unknown_status: <raw>`
  (never a crash; a number or any text is handled). An unsure answer keeps 2 or 3 shown candidates in the model's order
  (`readCandidates` `:1138`: the `candidates` array of objects or bare ids, else `card_id` + `alternates`) and the
  `deciding_facts` (`:1163`); no primary card. A candidate not shown is dropped (flag `unsure_candidate_not_shown: X`);
  one left makes the issue `partial` on it, none makes it `none` (flag `reduced_from_unsure: <why>`).
- Tests: `UnsureMatchingAgentTest` (12 tests: default v4 / v3 selectable; unsure kept with reasons, order and deciding
  facts; at most three candidates; card + alternates form; not-shown reduction to partial and to none; unknown status to
  unsure and to none; record copies keep candidates).

### 2. The matcher is told the objections the code counted

- `IssueMatchingAgent.objectionsBlock` (`IssueMatchingAgent.java:493`) renders the code's reading
  (`NoticeObjections.read`, the same reading the pipeline's coverage check uses) as "OBJECTIONS COUNTED BY CODE IN THIS NOTICE
  (n):", one line per objection: label as written | paragraphs | "heading" | amounts by kind, then the instruction line
  `OBJECTIONS_INSTRUCTION`. `noticePart` (`:1328`) puts it at the head of the notice part of the **user message**, under v4
  only; omitted when the code counted nothing. The system prompt never carries it. The coverage check
  (`ObjectionCoverage`) and the grouped reverse warning are unchanged and remain the enforcement.
- Tests: `UnsureMatchingAgentTest.theMatcherIsGivenTheObjectionsTheCodeCounted_inTheUserMessage` (captures the call: all
  seven objections of the A3 synthetic notice, not in the system prompt, before the notice text) and
  `theObjectionsBlockIsOmitted_whenTheCodeCountedNothing_orUnderV3`; `MatchingPromptV4OfflineEvalTest` (item 5).

### 3. What happens to an unsure issue

- Pipeline (`V7DraftingPipelineService.java`): `applyUnsureGate` (`:914`, called at `:464`, before the ready-draft validity
  gate) tests every candidate's ready draft with the same test as the validity gate (period / section / stage); a candidate
  not valid stays listed with `ready_draft_not_valid`; fewer than two usable candidates: one → `partial` on it (flag
  `reduced_from_unsure: ready draft not valid for NDK-x (...); partial on NDK-y`, written by the partial writer), none →
  `none` (flag, plus `ready_draft_not_valid` naming the first candidate so the row keeps it as the proposed entry; the
  new-issue path). A partner note line for each reduction.
- Not written: no template fill (`notFilled`, `:499`, `:858`), no writer call (`:518`, writer `partner`), so no cost.
- Reply (`ReplyAssemblyService.java`): `IssueMode.UNSURE` (`:134`); Section 04 (07 for a defect issue) carries only the
  marked gap (`appendUnsureGap` `:832`, called at `:268` and `:410`) in the existing convention, e.g. `[[MISSING: reply to
  Issue 1 — awaiting CA choice between NDK-901 and NDK-902. To decide: Was the supplier's registration cancelled before or
  after the dates of the invoices?]]` (text in `UnsureIssues.marker`); Section 06 has nothing for it (`:391`); Section 01:
  "Reply awaited: a CA is to choose between NDK-901 and NDK-902 (see the marked gap at para ...)" (`:316`); Section 13 issue
  line: "Match Status=unsure ... Written by=nobody (awaiting a CA's choice of entry; no AI cost spent)" and "Candidates:
  NDK-901: <reason>; NDK-902: <reason> [ready draft not valid: ...]. To decide: ..." (`:579`); plus a Stage 3 note naming the
  candidates by id and title (`unsureEntries` `:880`).
- Counts line in the partner note: "Matched: a. Partial: b. Unsure: c. No entry: d. Uncovered: e." after the objection
  count line (`:1781`, `UnsureIssues.countsLine`).
- Stored: V43 (`db/migration/V43__issue_matches_unsure_status.sql`) adds statuses `unsure`, `chosen`, `chosen_new` and the
  columns `candidates` (JSONB: card_id, reason, ready_draft_not_valid), `deciding_facts` (JSONB), `chosen_card_id`,
  `chosen_by` (references users), `chosen_at`, `chosen_note`. `IssueMatchRecord` carries the candidates and deciding facts
  (`candidatesForStorage` `:76`; status reason "awaiting a CA's choice between ..." / "reduced from unsure: ..." `:100`);
  `IssueMatchStore` insert / select (`:31`, `:36`); `GET /v1/drafts/{id}/issues` returns them (`DraftController.java:418`).
- Blocking finding: `CHECK_UNSURE_RESOLVED`, one per unsure issue (`DraftCheckService.unsureResolvedCheck` `:537`; message in
  `DraftFindings.java:97`): "Issue #1 needs a CA's choice: the system could not decide between NDK-901 (title) and NDK-902
  (title), because the notice does not state the fact that decides between them, so no reply was drafted for it. To decide:
  .... Choose the entry (POST /v1/drafts/{id}/issues/1/choose) and write the reply at the marked gap in Section 04."
  Blocking (`FindingSeverity.java:48`), re-checked on edit (`DraftFindings.java:38`, `DraftFindingsService.java:111`): it
  closes when the marker is gone and the part under the issue's "Issue #N" heading in Section 04 (07 for a defect) has at
  least 12 words of reply text (`replyWords` `:560`), or by admin override.
- Warnings for the reductions and odd answers (`IssueFlags.java:19`, messages in `DraftFindings.java:225`):
  `REDUCED_FROM_UNSURE` and `UNKNOWN_STATUS` (warning), `UNSURE_CANDIDATE_NOT_SHOWN` (info).
- Matching log: per unsure issue, `candidates` with each card's rank and label score (`V7DraftingPipelineService.java:1677`)
  and `summary.unsure_issues` (`:1698`).
- Tests: `UnsureIssuePipelineTest` (7: gap, summary, partner note, no writer call, no fill, stored row, three blocking
  findings, every-issue check not doubled; closes on an edit that writes the reply but not on one that only deletes the
  marker; closes by override and export then allowed; a candidate with an invalid ready draft stays listed and marked;
  reduction to partial written by the partial writer with a warning; reduction to none on the new-issue path; candidates'
  rank and score in the matching log); `UnsureOnPostgresTest` (4, real Postgres: unsure row with candidates and deciding
  facts under the tenant, invisible to another firm; chosen / chosen_new allowed, other statuses refused; the issues route;
  the choice); `ControllerSqlMatchesMigrationsTest` (new columns, insert / select, choice SQL).
- Golden drafts regenerated (each gains exactly one line, the counts line in the Stage 3 notes; nothing else changed):
  `notice_06`: "Matched: 2. Partial: 0. Unsure: 0. No entry: 0. Uncovered: 0."; `notice_07`: "Matched: 1. Partial: 1.
  Unsure: 0. No entry: 0. Uncovered: 1."; `notice_10`: "Matched: 0. Partial: 0. Unsure: 0. No entry: 1. Uncovered: 0."

### 4. Resolving an unsure issue (API only)

- `POST /v1/drafts/{id}/issues/{issue_no}/choose` (`IssueChoiceController.java:42`) with `{"card_id": "...", "note": "..."}`
  or `{"new_issue": true, "note": "..."}`. Any signed-in member of the firm (401 when not signed in). Service:
  `IssueChoiceService.choose` (`IssueChoiceService.java:105`):
  - 404 for a draft of another firm (every statement names the tenant; row-level security as well) or an issue not on the
    draft; 409 for an issue that is not `unsure` (a choice may be remade on `chosen` / `chosen_new`); 422 for a body with
    neither or both of a card and `new_issue`;
  - a card must be among the issue's candidates or the entries shown for the draft (its matching log's shortlist; the
    whole catalogue when the log says the catalogue was shown) (`shownForDraft` `:207`), else 422;
  - a card whose ready draft is not valid for the notice is refused (422) with the reason: the stored reason of a candidate,
    else the same validity test run now on the notice text (`readyDraftNotValid` `:227`);
  - records status `chosen` / `chosen_new`, `chosen_card_id`, `chosen_by`, `chosen_at`, `chosen_note` (`CHOOSE_SQL` `:58`) and
    an audit event `draft.issue_chosen`;
  - regenerates nothing and calls no model; returns what a regeneration would need (`regeneration` `:177`): the writer
    (`template_code` when the card has a valid ready draft for the period, with its id and version; `ai_partial` for a card
    without one; `ai_new_issue` for a new issue), card, period, notice paragraphs, facts, deciding facts, the CA's note, and
    that the blocking finding stays open until the reply text exists.
- Tests: `IssueChoiceRouteTest` (13: staff member allowed and the update recorded; valid ready draft → template; new issue;
  other firm 404; unknown issue 404; card not shown refused; shown non-candidate accepted; candidate with invalid ready
  draft refused with the reason; shown card whose ready draft is not valid for the notice refused with the reason; non-unsure
  409; bad bodies 422; re-choice; not signed in 401); `UnsureOnPostgresTest` (the choice on real Postgres, another firm 404,
  an id that is not a user of the firm stored without a chooser).

**`POST /v1/drafts/{id}/regenerate-issue/{issue_no}` (not built).** What it would take: a single-flight lock and the
per-draft cost guard (`DraftRunGuard`) as for a draft run; re-anonymise the notice text with the run's mapping; for a
chosen card with a valid ready draft, fill its template by code (no model); otherwise call the partial writer (chosen card
without a ready draft) or the new-issue writer (`chosen_new`) for that issue only, with the CA's note and the answered
deciding facts as partner instructions; verify any new AI case citations (IndianKanoon, same per-issue limit); splice the
issue's Section 04 / 06 blocks, its Section 01 line and Section 13 line into a new draft version; restore real values; then
the edit re-check (`DraftFindingsService.carryForEdit`) closes `CHECK_UNSURE_RESOLVED` for that issue; update the
issue_matches row's writer and status; tests for each path and a cost-cap refusal.

### 5. Offline evaluation, no paid calls

- `MatchingPromptV4OfflineEvalTest` (7 tests, beside `MatchingEvalRunnerOfflineTest`): renders the full system prompt and
  user message (`IssueMatchingAgent.renderPrompts`, `IssueMatchingAgent.java:1340`, the same code path as the call) for the
  two new synthetic notices with a synthetic sibling shortlist rendered by `CatalogueService.renderShortlistText`:
  - `src/test/resources/synthetic/notice_s73_godavari.txt`: Section 73, seven numbered objections, the seventh on penalty,
    three sibling-pair ambiguities (Objections 1-3);
  - `src/test/resources/synthetic/notice_s74_tapti.txt`: Section 74, five grounds, two visible defects (DIN placeholder, no
    hearing).
  It asserts the three forcing passages are in v3 and absent from v4; the unsure contract is in v4; `none` / `partial`
  unchanged; v4 keeps every other v3 line (10 changed, 2 added); the objections block is in the v4 user message only and
  lists all seven objections (five grounds, not the defects); v3's user message is exactly as before; v4 ≤ +3%.
- Pipeline tests with fake answers: listed under items 1-4 (`UnsureMatchingAgentTest`, `UnsureIssuePipelineTest`,
  `IssueChoiceRouteTest`, `UnsureOnPostgresTest`). Test support: `SyntheticUnsureNotices`.
- SQL check: every new statement (`IssueMatchStore.INSERT_SQL` / `SELECT_FOR_DRAFT_SQL`, `IssueChoiceService.DRAFT_SQL` /
  `ISSUE_SQL` / `USER_SQL` / `CHOOSE_SQL`) is checked against the migrations, and `IssueChoiceService.java` is in the
  file-wide scan.

### 6. Runbook

`docs/website-live-test.md`, section "Phase A4 paid test": the branch, the two synthetic notices (made into PDFs), what
to look for (objection count and counts lines, unsure issues with candidates and deciding facts, citations block, total
demand, matching cost lines, `GET /v1/drafts/{id}/issues` and `/matching-log`), resolving an unsure issue by the API, a
comparison run with `MATCHING_PROMPT=issue_matching_v3`, and `ALLOW_DRAFT_CARDS=true` while the private cards carry no
`active` status. Placeholders only.

## Decisions taken without asking

1. v3 stays byte-for-byte; the constants `PROMPT_FILE` / `PROMPT_VERSION` still name v3 (existing tests check them);
   v4 has `PROMPT_FILE_V4` / `PROMPT_VERSION_V4` (`issue_matching_v4_0`). The v3 rule tests (`MatchingPromptRulesTest`)
   keep guarding v3; v4's other rules are guarded by "v4 keeps every other v3 line".
2. Beyond the three reported passages, I also changed lines 76 and 98 (an untestable NOT THIS IF rule or an unstated
   date boundary that separates two shown siblings): left as they were, they still told the model to keep a full match or
   pick by boundary when the deciding fact is not in the notice.
3. The objections block goes into the user message under v4 only; with `MATCHING_PROMPT=issue_matching_v3` the matcher
   runs exactly as before this branch, so a comparison run has a true baseline.
4. The block is built inside the matcher from the notice text with the same code the pipeline uses
   (`NoticeObjections.read`), rather than passed in from the pipeline: same result, no change to the matcher's signature.
5. The instruction line adds where to name the objection ("in that issue's notice_paras or why"). It permits one
   `consequential` issue per kind even where system-prompt rule 4(b) would fold interest / penalty into the demand issue;
   I did not edit rule 4(b), to keep the cached prompt small. The paid run should show whether this tension matters.
6. A missing or blank status stays `none` without a flag (as before); only a status that is present and not one of the
   four is "unknown". An unknown status naming one shown card is `none` with that card kept as an alternate.
7. An unsure answer naming only one candidate is reduced like one with a candidate not shown (partial on it). More than
   three candidates: the first three are kept. No deciding fact: an informational flag, and the marker / finding tell the
   CA to compare the candidates' decisive facts with the client's file.
8. A candidate with no ready draft, or with no period on the issue, counts as usable (nothing to refuse), as in the
   validity gate. When none is usable, the first candidate is kept as the proposed entry (`ready_draft_not_valid` flag).
9. The finding closes when the marker is gone and the issue's own part of Section 04 (07 for a defect) has at least 12
   words of reply text. The draft-level `CHECK_MARKERS_LIST` / `CHECK_NO_UNRESOLVED_PLACEHOLDERS` findings also see the
   `[[MISSING]]` marker, as they do for an uncovered objection's gap; `CHECK_EVERY_ISSUE_ANSWERED` does not report the
   unsure issue again (its heading is there).
10. "No entry" in the counts line counts every matcher issue with status `none` (defects with no card included);
    "Uncovered" counts the objections no issue covers.
11. The choice route is a new controller (`IssueChoiceController`) so `DraftController`'s constructor (used by many tests)
    is unchanged. The note is optional. A choice may be remade while the issue is `unsure` / `chosen` / `chosen_new`.
    When no matching log exists, only the candidates are accepted.
12. `chosen_by` references `users`; a caller id that is not a user of the firm (e.g. a development header) is stored as
    NULL rather than failing the request; the audit event keeps the caller id.
13. `V7DraftingPipelineService.buildMatchingLog` was made public for a test.
14. To run the real-Postgres tests I installed `postgresql-16-pgvector` in this session's container and ran a throwaway
    local Postgres 16.15; nothing of it is committed.

## What the paid test must confirm

- A real model answers `unsure` on the Section 73 notice's three sibling objections (or, if it picks, gives a deciding fact
  that the notice states), with 2-3 shown candidates and deciding facts phrased as questions for a CA; and it does **not**
  answer unsure where a stated fact decides (no over-use: Objections 4-7 and the Section 74 grounds should be full /
  partial / none as before).
- The objections block makes the matcher account for every objection, including the penalty Objection 7: "Uncovered: 0"
  on both notices, and no rise in the "issues that map to no objection" warning.
- The output still parses with v4 (no `matching_parse_failed`, no `unknown_status`), the defect checklist and
  `para_stance` are still filled, and the two defects of the Section 74 notice are still raised.
- Cost: matching input tokens rise by roughly the prompt growth (~280 tokens, cached) plus the block (~300 uncached);
  unsure issues spend nothing on writers.
- Optionally, the same notice with `MATCHING_PROMPT=issue_matching_v3` to compare statuses and cost.

## Not done

- The regeneration route (out of scope; what it would take is above). No website screen (out of scope).
- No real-model check of the new instructions (no paid calls in this session).
- The objections block is not shown to the model under v3 (decision 3).
