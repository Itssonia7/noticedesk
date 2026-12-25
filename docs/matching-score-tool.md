# The matching score tool

Branch `matching/score-tool`, from `phase-a/a4-unsure` (8a6d9c7). No pull request was opened.

**No paid call was made while building this.** `ENABLE_E2E_TESTS` was never set, no API key was used and IndianKanoon was
not called. All the new rules are tested offline with fake matcher answers. Whether the numbers look right on a real
model's answers is **not yet checked**: that needs the paid run described below.

The tool is the existing matching evaluation runner (`MatchingEvalRunnerTest`). It was extended, not replaced. No
production code, prompt, matching logic, shortlister or triage was changed: `git diff 8a6d9c7..HEAD -- noticedesk-java/src/main`
is empty.

## What it measures

For every notice in a set (the committed dummy testbench, and/or your private notices in `$PRIVATE_SEED_DIR/notices`)
the runner asks the matcher which reply card fits each issue. It then compares the answer with the notice's answer key
and reports:

1. **Outcomes per issue**: for each issue in the answer key, one of the outcomes in the next section.
2. **Objections**: how many objections the notice has, counted by code; how many the matcher's issues cover; how many it
   left uncovered.
3. **Cost and tokens**: every billed call (the shortlist title pass, matching attempts and failed calls), in INR and
   tokens.
4. **Side by side**: with two prompts named, the same notices run under each one, and one table compares them.

The older figures (wrong full-match rate, partial/none flagged, fact accuracy, para coverage, issue count match, cache
hits, defect checks, client facts) are still printed and stored as before.

## What each outcome means

Only the **primary card** counts. A card that appears only in the shortlist or the alternates does not earn a "correct".
Before scoring, expected issues with the same set of cards are treated as one issue (for example interest listed
separately on the main issue's card).

| Outcome | Results JSON key | Meaning |
|---|---|---|
| correct | `issues_correct_primary` | Same status as the key, and the primary card is one of the key's cards (status `none` needs no card). |
| confident wrong card | `issues_wrong` | The matcher committed to a card (full, partial or none) that is not one of the key's cards, and that card is not among its alternates either. |
| unsure, expected card among candidates | `issues_unsure_expected_among_candidates` | The matcher answered `unsure` (v4 prompt) and one of its 2 or 3 candidates is the expected card. A CA choosing from the candidates can get it right. |
| unsure, expected card not among candidates | `issues_unsure_expected_not_among_candidates` | The matcher answered `unsure` and no candidate is the expected card. Also used when the key expects no card (`none`) and the matcher answered unsure. |
| right card only in alternates | `issues_right_card_in_alternates` | A confident answer whose primary is wrong but whose alternates include the expected card. |
| missed | `issues_missed` | No returned issue was left to pair with this expected issue. |
| extra | `issues_extra` | Returned issues beyond the number of expected issues. This is a count per notice, not an outcome of one issue. |
| primary right, status wrong | `issues_primary_right_status_wrong` | Kept from before: the primary card is right and the status differs. |

An `unsure` answer is **never** counted as correct and **never** as a confident wrong card. A notice is "all correct" only
when every expected issue is correct and nothing is extra.

How a returned issue is paired with an expected issue: exact matches (correct) are found first. Then, over all the
remaining expected issues together, the tool looks for, in this order: the right primary card with the wrong status; the
right card in alternates; an unsure answer naming the right card. Whatever is left is paired with the next unused
returned issue. That gives "unsure, not among candidates" if the returned issue is unsure, and "confident wrong card"
otherwise. If no returned issue is left, the expected issue is "missed". Each returned issue is used once.

Printed per notice:

```
  syn_multi_05 outcomes: expected=5 correct=3 confident_wrong=0 unsure_expected_among_candidates=1 unsure_expected_not_among_candidates=0 right_card_only_in_alternates=0 missed=1 extra=0 primary_right_status_wrong=0
```

and per set as `Outcomes (private set): ...` with the same names.

## Objections counted by code

For each notice, the tool runs the same code the pipeline uses to count objections (`NoticeObjections.read`) and to
check that the matcher's issues cover them (`ObjectionCoverage.check`). The reading uses numbered headings (Objection /
Issue / Ground / Para ...), otherwise the lettered "show cause why" clauses, otherwise the rows of the demand table.

```
  syn_multi_07 objections: by_code=7 (layout heading) covered=6 uncovered=1 [Objection 7] | key expected_objections=7: match
```

- `by_code`: objections the code found. `layout`: where it found them (`heading`, `demand_clause`, `demand_table`, or
  `none` when it could not count).
- `covered` / `uncovered`: as the pipeline's coverage check decides. Only the labels of uncovered objections are
  printed, never their titles or any notice text.
- Key comparison: against `expected_objections` when the answer key has it, else against `expected_issues` (shown as
  `key expected_issues=...`). `DIFFERS` means the code's count and the key's count are different.
- Set totals: `Objections by code (private set): total=... | covered by the matcher=... | uncovered=... | notices with an
  uncovered objection=... | count equals the key's on X of Y notice(s) with a count`.

Note: the pipeline runs this check after its own code steps (code-found defects added, stage correction, the unsure and
validity gates). The tool runs it on the matcher's issues as returned. Those steps keep each issue's paragraphs, and
defect issues never cover an objection, so the coverage should be the same. This was checked on the test fixtures, not
on real runs.

## Running it on a laptop

You need a local Postgres (`noticedesk_dev` on `127.0.0.1:5432`, user and password `noticedesk`) holding the private
catalogue (load it as `docs/PRIVATE_DATA.md` describes), your private folder outside any git tree, and an API key. The
runner allows draft cards by itself, so `ALLOW_DRAFT_CARDS` is not needed here. The
example below runs the private set only. Replace everything in `<...>`.

```bash
cd noticedesk-java
export PRIVATE_SEED_DIR=<path-to-your-private-folder>     # outside the repository
export ANTHROPIC_API_KEY=<your-key>
export LLM_MODEL_MATCHING=<matching-model-id>             # must have a price in application.yml
export MATCHING_EVAL_SETS=private                         # both | dummy | private
export MATCHING_EVAL_NOTICES=<notice_a.json>,<notice_b.json>   # optional; default = every file in notices/
export LIVE_MAX_RUN_COST_INR=<rupees>                     # cap for the WHOLE run (default 50)
export LIVE_MAX_NOTICE_COST_INR=<rupees>                  # cap per notice per prompt (default 30)
export LIVE_EXPECTED_COMMIT=<first 7+ characters of the commit you mean to run>   # optional, refuses a wrong checkout
export ENABLE_E2E_TESTS=true                              # this is what allows paid calls
mvn -q test -Dtest=MatchingEvalRunnerTest
```

Other settings that still work: `LIVE_SMOKE=true` (runs one notice only), `MATCHING_EVAL_SHOW_WHY=true` (prints the
model's reasons, for synthetic notices only), `LLM_MODEL_SHORTLIST`, `LIVE_MAX_CONSECUTIVE_FAILURES`.

Without `ENABLE_E2E_TESTS=true` the runner prints `Skipping MatchingEvalRunnerTest` and makes no call. `mvn -q test` on
its own never makes a paid call.

## How the cost is capped, and how to estimate it first

- **Before the first call** the runner prints the plan:
  `Estimated calls before the first call: 5 notice(s) x 2 prompt(s) = 10 matching run(s); billed calls at least 20, at most 40 (with retries) | spend at most INR 50 (run cap INR 50 across all prompts, notice cap INR 30)`.
  Each matching run makes one matching call, plus one retry if the first answer is unusable. With the AI title pass on,
  it also makes the title call and possibly its retry. The spend line is the smaller of the run cap and (runs × notice cap).
- **Run cap** (`LIVE_MAX_RUN_COST_INR`): covers the whole run, across both sets **and across all prompts**. Before each
  notice the runner checks what has been spent; once the cap is reached, the rest is not run (`SAFETY CAP REACHED`), and
  those notices show as `not_run` in the comparison table.
- **Notice cap**: before each call, the call's worst-case cost is checked against the smaller of the notice cap and what
  is left of the run cap. A call that would not fit is refused without being made.
- Every billed call is printed as a `[call]` line with tokens and INR, and the total is printed at the end.
- **To estimate the cost before a paid run**: (a) run with `LIVE_SMOKE=true` and a low `LIVE_MAX_RUN_COST_INR`, read the
  per-notice cost, then multiply by notices × prompts; or (b) take `cost_inr` per notice from an earlier results JSON.
  Then set `LIVE_MAX_RUN_COST_INR` to a little above that figure. The printed "spend at most" is a hard ceiling, not a
  forecast.

## Comparing two prompts

```bash
export MATCHING_EVAL_PROMPTS=issue_matching_v3,issue_matching_v4    # or v3,v4
mvn -q test -Dtest=MatchingEvalRunnerTest      # with the settings above
```

- The names are checked before any call. An unknown or repeated name stops the run (`REFUSED: ...`). Without
  `MATCHING_EVAL_PROMPTS`, the one prompt in `MATCHING_PROMPT` (default `issue_matching_v4`) runs as before.
- The prompts run one after the other on the same notices, in the order given, using the same model, catalogue and caps.
  The v4 user message also carries the objections block; v3 runs exactly as before Phase A4.
- At the end, one table, printed and saved (see below). It has one row per notice per prompt, then one `TOTAL` row per
  set per prompt:

```
| set | notice | prompt | status | expected | correct | confident_wrong | unsure_expected_among_candidates | unsure_expected_not_among_candidates | right_card_only_in_alternates | missed | extra | objections_by_code | objections_uncovered | cost_inr | tokens |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| private | syn_multi_03 | issue_matching_v3 | ok | 3 | 2 | 1 | 0 | 0 | 0 | 0 | 0 | 3 | 1 | 4.0000 | 2000 |
| private | syn_multi_03 | issue_matching_v4 | ok | 3 | 2 | 0 | 1 | 0 | 0 | 0 | 0 | 3 | 0 | 4.2000 | 2100 |
| private | TOTAL | issue_matching_v3 | ok | ... |
```

  (Figures are illustrative.) `status` is `ok`, `error` (the matching call failed), or `not_run` (cost cap or abort).
  `tokens` is input + cache read + cache write + output over every billed call for that notice. `cost_inr` in a
  `TOTAL` row is the set's whole cost, including failed calls.

## The report files

Both files go to `testbench/results/` at the repository root. That folder is git-ignored, and the commit hook refuses
any file under it. They hold notice ids, statuses, card ids and numbers only: never the notice text or the model's
reasons.

- `eval_matching_<timestamp>.json` (for scripts):
  - `dummy` / `private`: the set summaries as before (for the first prompt when several ran). New set keys:
    `prompt`, `issues_unsure_expected_among_candidates`, `issues_unsure_expected_not_among_candidates`,
    `objections_by_code`, `objections_covered`, `objections_uncovered`, `notices_with_uncovered_objection`,
    `objection_counts_compared`, `objection_counts_matching_key`.
  - `notices[]` in each set, with new keys: the two unsure counts, `objections_by_code`, `objections_layout`,
    `objections_covered`, `objections_uncovered`, `objections_uncovered_labels`, and (when the key has a count)
    `objections_expected`, `objections_expected_field`, `objections_count_matches_key`. Also `billed_calls`,
    `billed_input_tokens`, `billed_cache_read_tokens`, `billed_cache_write_tokens`, `billed_output_tokens`,
    `billed_tokens`. A notice whose matching failed now has its own entry with `"error": true` (previously it had none).
  - `prompt_names`, `prompts` (prompt → set → summary), `comparison` (the table rows, keys as the column names),
    `estimate` (`notices`, `prompts`, `min_calls`, `max_calls`, `worst_case_inr`), `run_cost_inr`.
- `eval_matching_<timestamp>_comparison.md` (for a person): a heading with model, prompts and run cost, then the
  comparison table. Each row is one line of `|`-separated cells with the same number of cells as the header, so a script
  can split it too.

## Preparing the five synthetic notices (1, 3, 5, 7 and 10 issues)

The runner reads one JSON per notice: `notice_id`, `document_type`, `full_ocr_text`, `answer_key`. Nothing existed to
turn a PDF plus an answer key into that JSON. The PDF pipeline runner reads and anonymises the text locally, but then
calls triage (paid) and writes no answer key. So a small local converter was added, `SyntheticNoticeConverter`. It
makes no model call.

1. Put the files in your private folder (never in the repository):
   ```
   $PRIVATE_SEED_DIR/synthetic/syn_multi_01.pdf   + syn_multi_01.md      (or syn_multi_01.answer.json)
   $PRIVATE_SEED_DIR/synthetic/syn_multi_03.pdf   + syn_multi_03.md
   ... 05, 07, 10
   ```
   Give the files neutral names: the notice id defaults to the file name.
2. Write each answer key in the Markdown shape below (or as JSON, next section).
3. Convert:
   ```bash
   cd noticedesk-java
   NOTICE_CONVERT=true PRIVATE_SEED_DIR=<path-to-your-private-folder> mvn -q test -Dtest=SyntheticNoticeConverter
   ```
   It writes `$PRIVATE_SEED_DIR/notices/<name>.json` and prints, per file, the document type, the issue count and the
   text length, never the text. The text is read from the PDF's text layer (PDFBox). A scanned page is read with
   `tesseract` if it is installed, otherwise the file is refused. The text is anonymised by default, as the pipeline does
   before a model sees a notice; `NOTICE_ANONYMISE=off` keeps it as read. An existing notice file is kept unless
   `NOTICE_CONVERT_OVERWRITE=true`. The converter refuses to run if `PRIVATE_SEED_DIR` is inside a git working tree. A
   PDF without an answer key is skipped.
4. Run them: `MATCHING_EVAL_SETS=private MATCHING_EVAL_NOTICES=syn_multi_01.json,syn_multi_03.json,syn_multi_05.json,syn_multi_07.json,syn_multi_10.json`.

**Markdown answer key** (one table, one row per expected issue; the `key: value` lines are optional):

```markdown
notice_id: syn_multi_03
document_type: scn_73
expected_objections: 3
para_count: 5

| Issue | Status | Expected card | Acceptable alternative | Notice paras | Note |
|---|---|---|---|---|---|
| 1 | full | NDK-xxx | NDK-yyy | 2 | the main ground |
| 2 | partial | NDK-zzz | — | 3 | part of the ground fits |
| 3 | none | — | | 4 | no card in the catalogue for this ground |
```

- Columns are found by header words, ignoring case: "status", "card" (the expected card), "acceptable" or
  "alternative", "para", "issue" or "#", "kind". Other columns, such as notes, are ignored.
- Status: `full`, `partial` or `none` ("no card" / "no match" are read as none).
- **An issue with no card**: status `none` and the card cell `—`, `-`, empty or `none`. A `none` row with a card, or
  a full / partial row without one, is refused, and the error names the line.
- **An acceptable-alternative card**: put it in the "Acceptable alternative" column; separate several with commas.
  The converter writes the expected card first in `card_ids` and the alternatives after it. The runner counts any of
  them as the right primary card, and also uses them to judge whether an unsure answer's candidates include the right
  card.
- `document_type` missing: `scn_74` if the opening text names Section 74, else `scn_73`. Better to state it.

**The firm's own Markdown keys were not available in this session.** If they are laid out differently, either reshape
them into this table or write the JSON form below.

## Answer-key JSON shape for a multi-issue notice

```json
{
  "notice_id": "syn_multi_05",
  "document_type": "scn_73",
  "full_ocr_text": "…the notice text…",
  "answer_key": {
    "expected_issues": 5,
    "expected_objections": 5,
    "para_count": 9,
    "issues": [
      {"issue_no": 1, "status": "full",    "card_ids": ["NDK-xxx"],            "notice_paras": ["2"]},
      {"issue_no": 2, "status": "full",    "card_ids": ["NDK-yyy", "NDK-yya"], "notice_paras": ["3"]},
      {"issue_no": 3, "status": "partial", "card_ids": ["NDK-zzz"],            "notice_paras": ["4"]},
      {"issue_no": 4, "status": "none",    "card_ids": [],                     "notice_paras": ["5"]},
      {"issue_no": 5, "status": "full",    "card_ids": ["NDK-www"],            "kind": "consequential"}
    ]
  }
}
```

- `card_ids`: the expected card first, then any acceptable alternatives. Any of them counts as correct. `[]` with
  status `none` means no card fits this ground.
- `expected_issues`: the issue count the matcher should return (already used by "Issue Count Match").
  `expected_objections`: the count the code should find. Optional; without it the objection count is compared with
  `expected_issues`. They can differ: a visible defect is an issue but not an objection.
- `para_count`: optional, used only by the older "Para Coverage" figure (it defaults to 1).
- `notice_paras`, `kind`, `key_facts`: optional and not scored. They are for the person reading the key.
- For `<name>.answer.json` the converter accepts either the `answer_key` object alone, or an object holding
  `answer_key` with an optional `notice_id` and `document_type`.

## Changes in behaviour of existing figures (read before comparing with old runs)

- `issues_wrong` no longer includes unsure answers. Before this branch, an unsure answer was paired as a wrong card,
  because it has no primary card. Runs from before and after differ by exactly the unsure count.
- Pairing of non-exact matches now runs over all expected issues together instead of one expected issue at a time.
  With one issue per notice, results are identical. With several, a later expected issue can now keep the returned
  issue that names its card, where before an earlier issue's fallback could have taken it.
- The "got" column shows an unsure answer's candidates (`demand:unsure[] cand[NDK-x, NDK-y]`).
- A failed notice now has an entry in `notices[]` (`"error": true`).

## Tests

All offline, with invented notices and card ids (`TST-...`), and no network:

| Test class | What it covers |
|---|---|
| `MatchingEvalUnsureScoreTest` (7) | unsure with and without the expected card, expected none answered unsure, pairing to the issue whose card the unsure answer names, a seven-issue notice with every outcome, extra unsure answers, old scores unchanged |
| `MatchingEvalObjectionsTest` (5) | count, coverage, uncovered labels, comparison with `expected_objections` / `expected_issues`, unsure issues cover by paragraph, same figures as the pipeline's check on the A3 synthetic notice, uncountable notice |
| `MatchingEvalPromptComparisonTest` (5) | prompt names and refusals, the estimate, table rows (per notice, `not_run`, totals) and Markdown, a fake two-prompt run where the run cap stops the second prompt and the estimate comes before the first call, the report JSON and Markdown file shape |
| `SyntheticNoticeConverterTest` (7) | Markdown key to answer key (no-card issue, acceptable alternative), acceptable alternative scored correct, refusals with line numbers, lenient reading, folder run with a PDF made in the test (notice JSON written, objections countable, existing file kept), JSON key, refusal inside a git tree |

The existing `MatchingEvalCardScoreTest` and `MatchingEvalRunnerOfflineTest` pass unchanged.

`cd noticedesk-java && mvn -q test`: 1341 tests, 0 failures, 0 errors, 25 skipped (the real-Postgres tests and the two
runners that need private data or a live key). At the start (8a6d9c7): 1317 tests, 0 failures, 25 skipped. The
converter runs only when named (`-Dtest=SyntheticNoticeConverter`), so the full suite does not include it.
`scripts/check_sensitive_data.sh --commits 8a6d9c7..HEAD` passed before every push.

## What was not done

- **No paid run.** The new outcomes, objection figures and comparison were checked against fake answers only. The first
  paid run should be small (`LIVE_SMOKE=true`, low `LIVE_MAX_RUN_COST_INR`) and read alongside its `[call]` lines.
- **The five synthetic notices were not converted or run.** Their PDFs and Markdown keys live outside the repository
  and were not available here. The converter's Markdown format is my own design (above). If the firm's keys use other
  headings, the converter will say which line it cannot read.
- **The expected status `unsure` is not supported in an answer key.** A key states the right card (plus acceptable
  alternatives). An unsure answer is then measured by whether its candidates include it.
- **No cost estimate in rupees from prompt sizes.** The printed figure is the call count and the hard ceiling from the
  caps. A per-call worst case is logged by the call budget (`[call-check]` lines) once the run starts.
- **The objection figures are on the matcher's issues, not on the issues after the pipeline's own code steps.** See the
  note in "Objections counted by code".
- No production bug was found that needed a note. One observation, unchanged: the matcher quietly uses v4 (with a log
  warning) for an unknown `MATCHING_PROMPT`. The runner now refuses unknown names in `MATCHING_EVAL_PROMPTS` before any
  call, so a comparison cannot silently run v4 twice.
