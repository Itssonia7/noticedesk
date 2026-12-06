# Base: triage privacy — report

Branch `base/triage-privacy`, started from `base/blocking-checks` at `23da387`. Java backend only
(`noticedesk-java`); `apps/api` and `apps/web` untouched. No real model API was called; every test uses fakes and
synthetic identifiers (the allow-listed placeholder GSTIN `27ZZZZZ9999Z1Z9`, a fictional client, officer and address).

## Commits

| Commit | What |
|---|---|
| `7957198` | Central outgoing-prompt guard in `LlmFactory` (privacy scope + fail-closed on unscoped website requests) |
| `cb5b15b` | Triage anonymised, guarded and restored; 503 with a clear reason when refused |
| `a383e3b` | Document parsing (upload, OCR retry, e-mail intake) anonymised, guarded and restored |
| `3f69fd8` | Legacy one-shot draft anonymised, guarded and restored |
| `8ed6472` | Evidence embedding sends anonymised chunks |
| `23b45f5` | OCR local-only switch documented and tested |
| (this commit) | This report |

## Test counts

`mvn -q test` from `noticedesk-java`: **943 tests, 0 failures, 0 errors, 2 skipped** (baseline at `23da387`:
925 tests, 0 failures, 2 skipped). `scripts/check_sensitive_data.sh --commits 23da387..HEAD`: clean, run before
every push.

New tests: `service/llm/LlmFactoryPrivacyScopeTest` (3), `agent/NoticeTriagePrivacyTest` (4),
`controller/TriageRoutesTest` (+3), `agent/DocumentParsingPrivacyTest` (2),
`workflow/LegacyOneShotDraftPrivacyTest` (2), `service/rag/EvidenceEmbeddingPrivacyTest` (2),
`service/ocr/OcrLocalOnlySwitchTest` (2), plus the shared fake `testsupport/CapturingLlmFactory` (the production
factory with only the provider client replaced, so the factory's own guard wrapping runs as in production and a
refused prompt is never recorded).

## Confirmed before the fix

`NoticeTriageAgent.buildUserPrompt` sent `"Notice context:\n" + noticeData`: the whole notice / client /
registration row loaded by `TriageController` — client legal name, PAN, the registration identifier (GSTIN),
DIN/RFN, `raw_extracted_json` (client name on the document, extracted PANs and GSTINs, authority) and the issue text —
always to Gemini (`getGeminiProviderForAgent("triage")`), with no anonymiser and no guard.

## Model call sites in `noticedesk-java/src/main` (outcome 4)

Paths are relative to `noticedesk-java/src/main/java/com/noticedesk/api/`. "Masked" means anonymised before the call
and checked by the outgoing-prompt guard.

| # | Call site | Provider | Reachable from | Masked before | Masked after |
|---|---|---|---|---|---|
| 1 | `agent/NoticeTriageAgent.java:92` | Gemini (forced) | `POST /v1/notices/{id}/triage` | **No** (whole DB row: name, PAN, GSTIN, DIN, parsed JSON) | **Yes**: anonymiser + known identifiers + guard; result restored |
| 2 | `agent/DocumentParsingAgent.java:107` (primary, then secondary) | `parsing` agent provider | `POST /v1/documents/upload` and `POST /v1/documents/inbox/{id}/retry-ocr` (inline via `ParseAndRouteWorkflow`); `InboxProcessingWorker` (scheduled) for inbox rows from upload / `POST /v1/email/inbound` | **No** (full OCR text and file name) | **Yes**: anonymiser layout pass (client not known yet) + guard; parsed fields restored |
| 3 | `workflow/WorkflowDispatcher.java:138` | `drafting` agent provider | `POST /v1/notices/{id}/draft` only with `drafting.legacy-one-shot=true` (default false) | **No** (name, PAN, GSTIN, state, OCR excerpt, partner instructions) | **Yes**: anonymiser + known identifiers + guard; sections and note restored |
| 4 | `agent/IssueMatchingAgent.java:533`; `agent/WriterCall.java:87-88` used by `PartialDraftingAgent.java:146`, `NewIssueDraftingAgent.java:155`, `HighStakesDraftingAgent.java:135`, `TemplateVariableAgent.java:138`, `ShortlistTitleAgent.java:195` | per-agent providers | `POST /v1/notices/{id}/draft` (default v7 run, `service/V7DraftPipelineService.java:241`) | Yes (earlier work) | Yes, unchanged; also covered by the factory fail-closed rule |
| 5 | `agent/DraftingAgent.java:351, 420, 505, 519, 614` (and secondary at 603) | extraction / opus / formatting / drafting | Only from `DraftingPipelineService` / `DraftingWorkflow`, which nothing in `src/main` calls | No | No (unreachable; a call on a request thread would now be refused) |
| 6 | `service/rag/RagStoreService.java:90` `embedDocuments` | `GeminiEmbeddingProvider` when `EMBEDDING_PROVIDER=gemini` (default `stub`) | `InboxProcessingWorker` (scheduled) indexing documents from upload / e-mail intake | **No** (raw OCR chunks) | **Yes**: chunks anonymised + guard; stored chunk text keeps real values |
| 7 | `service/rag/RagStoreService.java:159` `embedQuery` (`indexLegalChunk`) | embedding provider | Startup seeders (`LegalKnowledgeSeeder`: static legal text; `CorpusRagSeederService`: corpus drafts directory if present); `DraftingWorkflow` (unreachable) | No | No — not a website route; see open items |
| 8 | `service/rag/RagStoreService.java:215, 277` `embedQuery` (search) | embedding provider | `DraftingAgent.loadDraftingInput`, `DraftingPipelineService` (both unreachable) | No | No (unreachable) |
| 9 | `service/ocr/GeminiOcrProvider.java:71` | Gemini OCR when `OCR_PROVIDER_PRIMARY=gemini` (default `stub`) | Upload and retry-ocr (`controller/DocumentController.java:145`), `POST /v1/matters/{matter_id}/documents` (`controller/MatterDocumentController.java:102`), `POST /v1/email/inbound` (`controller/EmailController.java:112`); `workflow/DocumentOcrWorkflow.java:84` has no caller | **No** (original PDF / image) | **No** — cannot be masked before the call; open item, switch below |

AI section rewrite / edit routes: none calls a model. `PATCH /v1/drafts/{id}/section` stores the partner's edit and
re-runs the deterministic checks; `GET /api/v7/ai-sections` and `POST /api/v7/ai-sections/{id}/promote`
(`AiSectionController`) read and promote stored sections. No provider is constructed outside `LlmFactory`,
`EmbeddingFactory` and `OcrFactory` (checked by searching for the provider constructors and HTTP clients; the only
other outbound HTTP is IndianKanoon citation search, not a model provider).

## What changed, per outcome

1. **Triage is anonymised.** `agent/NoticeTriageAgent.java:85` masks the user prompt with the drafting step
   `V7DraftPipelineService.prepare` (the `NoticeAnonymiser` layout pass, then the `KnownIdentifiers` pass) and the
   firm's record plus the row's own client fields (`withRowIdentifiers`, `:99`). The call runs in a privacy scope
   (`:89`), so the provider guard refuses any prompt (system or user) still holding an identifier and nothing is sent.
   The controller loads the firm's record (`controller/TriageController.java:174`, reusing
   `V7DraftRunner.knownIdentifiers`, now public at `workflow/V7DraftRunner.java:201`) and answers a refusal with
   503 `triage_privacy_refused` and the reason (`TriageController.java:76-80`); nothing is written.
2. **Triage result is restored.** `NoticeTriageAgent.restore` (`:111`) puts the real values back into the summary and
   every checklist name / description with `PreparedNotice.restore`; if a placeholder is still there, triage is refused
   (`TriageRestoreException` → 503 `triage_restore_failed`, `TriageController.java:82-84`) so no token is stored.
3. **Triage logic unchanged.** Same system prompt and user-prompt rendering (only the rendered data is masked), same
   forced Gemini provider, same `generateText(..., 4000, 0.2)`, same parsing / remapping / fallback, same stored shape.
4. **Sweep.** Table above. Fixed besides triage: document parsing (`agent/DocumentParsingAgent.java:57-153`: OCR
   text and file name masked in one pass, `mask` `:81`; every parsed string restored before the existing validation,
   `restore` `:133`; a left placeholder fails the parse `:123`), legacy one-shot draft
   (`workflow/WorkflowDispatcher.java:129-177`: matter context and partner instructions masked with the client's known
   identifiers, `maskedUserPrompt` `:280`, `knownIdentifiers` `:293`; sections and note restored; 503
   `draft_privacy_refused` / `draft_restore_failed`, nothing stored), evidence embedding
   (`service/rag/RagStoreService.java:61`, `maskedForEmbedding`). OCR: `OCR_PROVIDER_PRIMARY=local`
   (`noticedesk.ocr.provider-primary`) already selects on-server OCR for every website OCR route (all use the primary
   provider; the fallback provider is never called); default (`stub`) unchanged; documented in
   `src/main/resources/application.yml:291` and tested (`OcrLocalOnlySwitchTest`).
5. **One central guard.** `service/llm/LlmFactory.java:116` (`guarded`): every provider the factory hands out inside a
   draft run or a privacy scope (`DraftRunContext.openPrivacyScope`, `service/llm/DraftRunContext.java:60`) checks every
   prompt. On a thread serving a website request with no scope open, any non-stub provider is handed out refusing every
   call (`PrivacyGuardedLlmProvider.refusingUnscoped`, `service/llm/PrivacyGuardedLlmProvider.java:33`), so a model call
   added to a route without anonymisation fails closed instead of sending client data. Embedding and OCR providers do
   not go through `LlmFactory`; the embedding path has its own guard check (row 6).
6. **Tests.** Listed above. The capturing fake records only what reaches the provider after the factory's guard. Seeded
   values (client legal name, trade name, PAN, GSTIN, address line, officer name, e-mail) are asserted absent from every
   outgoing prompt for triage, parsing, the legacy draft and embedding; stored / returned values are asserted to carry
   the real values and no `NOTICEE` / placeholder token; guard refusals are tested in `LlmFactoryPrivacyScopeTest` and
   `NoticeTriagePrivacyTest.theGuardRefusesTheCallWhenAnIdentifierSlipsThrough`, and the controller mapping in
   `TriageRoutesTest`.

## Decisions made without asking

1. Commit messages carry no trailers or session links (the task's rule), although the session's default attribution
   asks for them.
2. Reused the drafting classes as they are: `V7DraftPipelineService.prepare` / `PreparedNotice.restore` /
   `carriesPlaceholder`, `KnownIdentifiers`, `PromptPrivacyGuard`, `PrivacyGuardedLlmProvider`, `DraftRunContext`. No
   second anonymiser; the only additions are the privacy scope, the unscoped refusal and the per-call-site wiring.
3. The fail-closed rule for unscoped website requests has no switch to turn it off (a privacy off-switch is a risk of
   its own). The stub provider is exempt (it sends nothing).
4. The anonymiser's residual self-check (shape-based) does **not** block triage, parsing or the legacy draft; its
   counts are logged. Drafting's rule (refuse an untrusted provider when residual > 0) is unchanged. Blocking would
   likely stop triage on ordinary upper-case notice wording in the rendered row.
5. Triage masks the whole rendered user prompt (it is only `"Notice context:\n" + row`). The legacy draft masks only the
   matter context and partner instructions, so the regime guidance and format text are byte-for-byte unchanged.
   Parsing masks OCR text and file name in one pass (one mapping), split again on a lower-case marker line.
6. Refusals use 503 with new codes (`triage_privacy_refused`, `triage_restore_failed`, `draft_privacy_refused`,
   `draft_restore_failed`), matching the existing `triage_unavailable` style; the website shows the message as is, so
   no `apps/web` change.
7. A placeholder left after restoring refuses the result rather than storing it (same rule as the v7 draft).
8. Parsed fields are restored **before** the existing validation, so GSTIN / PAN checks and routing see real values.
9. Evidence embedding was fixed although it is reached through the scheduled worker, because the documents come from
   website upload and e-mail intake. Its guard can only trip if the masking code changes (same token pattern as the
   masking pass); it is kept as defence in depth.
10. No new OCR switch: `OCR_PROVIDER_PRIMARY=local` exists and is the switch.
11. `TriageRoutesTest` stubs changed from `generateTriage(anyMap())` to `generateTriage(anyMap(), any())` because the
    controller now passes the firm's record; no assertion removed. `V7DraftRunner.knownIdentifiers` made public.
12. The parsing scope has no tenant id (`ParseInput` carries none); only usage-log stamping could use it.

## Still open / not verifiable without a live run

- **Gemini OCR** (`OCR_PROVIDER_PRIMARY=gemini`) sends the original PDF / image with every identifier as printed.
  Not fixable by masking; use `OCR_PROVIDER_PRIMARY=local`.
- **Unlabelled addresses and officer names in database fields** are masked only if the anonymiser's layout rules find
  them: the `clients` table has no address column and there is no officer column, so the guard has no value to check.
  Example seen in testing: an address under a JSON key (`"address": "..."`) is not masked; with an `Address:` /
  `Principal Place of Business:` label or in a `To,` block it is. Today's parsed JSON has no address field, so this
  is a latent gap, not a known leak.
- **Parsing before routing**: the client is not known, so only the layout pass masks; a client name it misses is sent
  and the guard cannot know it. The file name is masked by the same pass.
- **Embedding chunk boundaries**: the chunker splits on sentences, so a name such as "X Pvt. Ltd." can be split; a
  fragment may reach the embedding model. `CorpusRagSeederService` embeds the local corpus drafts at startup, unmasked,
  when `EMBEDDING_PROVIDER=gemini` (not a website route).
- **Fail-closed scope** relies on Spring's request attributes being bound to the thread; work a request hands to
  another thread is covered only where a scope is opened explicitly (all current call sites do).
- **Not run live**: how a real Gemini / Anthropic response treats placeholders (re-casing is handled; paraphrase such
  as "the noticee company's" is not a token and would fail the restore check rather than leak), the new SQL on a real
  Postgres (checked against the migrations by `ControllerSqlMatchesMigrationsTest`), and the website flow end to end.
- The Python backend (`apps/api`) was not reviewed or changed.
