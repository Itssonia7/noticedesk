# Python backend removal

The Python FastAPI backend (`apps/api`, port 8000) was removed on branch `chore/remove-python-backend`. The Java
backend (`noticedesk-java`, port 9090) is the only backend; the website already called only Java.

**Recovering the old code:** `apps/api` last existed at commit
`7870f1a6dfc179d1dd3fe4ebcc723dd0606a6d76` (also present at `80fd039`, the starting point, which is on `main`).

```bash
git checkout 7870f1a6dfc179d1dd3fe4ebcc723dd0606a6d76 -- apps/api
```

## Not carried over to Java

Python behaviour that Java does not reproduce one-for-one. Nothing here was ported.

| Python feature | In Java now |
|---|---|
| Citation whitelist in one-shot drafting: the regime guidance block listed the canonical authorities for the regime | Partly: `RegimeGuidance` gives the regime/court line only; `agent/CitationWhitelist` holds canonical cases but is not put into the one-shot prompt |
| Citation whitelist short-circuit in citation verification | Covered: `CitationVerificationAgent` skips its own whitelist before calling IndianKanoon |
| The audited one-shot prompt (`agents/prompts/drafting_v4.md`, Nov 2026: REGIME GUIDANCE / REPLY FORMAT placeholders, s.73(8) / DRC-01A / s.155 fixes) | Partly: one-shot uses `prompts/drafting_v1.md` + `RegimeGuidance` blocks; Java's `drafting_v4.md` is a different prompt |
| Document-checklist e-mail to the client after triage (with HTML/text templates) | Not covered: `EmailService` exists, triage does not call it |
| Google Document AI and Azure Document Intelligence OCR providers | Not covered: `OcrFactory` falls back to the stub; Java has `local` and `gemini` |
| Clerk auth provider (unfinished in Python) and the Python dev-header auth | Covered differently: Java's own session sign-in; dev headers behind `AUTH_DEV_HEADERS_ENABLED` |
| Temporal workflow definitions / dispatcher | Not covered: `WorkflowDispatcher` runs inline (TODO for Temporal) |
| Parsing and drafting eval runners with fixtures | Not covered |
| Demo/ops scripts: pre-seed a demo draft, end-to-end demo walk, live-provider preflight, re-route inbox | Not covered |
| Confidence tiers for RAG-guided drafting (`cascade_router`) | Covered: `RagStoreService` confidence assessment |
| OpenAI LLM provider | Covered: `OpenAiLlmProvider` |
| Sentry initialisation when `SENTRY_DSN` is set | Partly: Java reads `noticedesk.sentry-dsn` and has the Sentry dependency; not verified end to end |
| Inbound portal-connector abstraction (email / no-op) | Covered by the upload route and `EmailController` (`POST /v1/email/inbound`) |
| `make db-reset` (legacy SQL migrations + demo seed into the dev DB) | Covered differently: Flyway on startup + `seed_demo.sql` (README, "1. Database setup") |

## Final report

### Commits

| Commit | What |
|---|---|
| `7870f1a` | Repoint the two local `.env` readers away from `apps/api`; add a Java test that no source reads a path under `apps/api` |
| `fb0db45` | Remove `apps/api` |
| `47a0389` | CI, Makefile and web env example: Python job/targets removed, CI `api` job becomes a `db` schema-test job, web build uses port 9090 |
| `a32a78d` | Docs describe one backend (Java); Python-only live-provider guide removed; sprint records marked historical |
| (this commit) | This file |

### Files deleted

123: the 122 tracked files under `apps/api`, plus `docs/LIVE-PROVIDERS.md`.

### Step 1 — what referenced `apps/api`

Nothing in `apps/web`, `packages` or `noticedesk-java` called the Python backend, imported it or read its prompts,
templates or data. There are no Dockerfiles or compose files. Found:

- **Readers of a file under `apps/api`:** `ClaudeTestingPdfPipelineRunnerTest` (Java, live test, off by default) and
  `scripts/benchmark_sonnet_vs_opus.py` both read the local, untracked `apps/api/.env` for an API key.
- **CI** (`.github/workflows/ci.yml`): the `api` job (pip install, ruff, mypy, pytest) also ran the `packages/db`
  schema tests; the web build set `NEXT_PUBLIC_API_BASE_URL=http://localhost:8000`.
  `deploy-staging.yml` placeholder text mentioned an `apps/api` image.
- **Makefile:** `api-test`, ruff/mypy lines in `fmt`/`lint`/`typecheck`, `db-reset` (dev DB for Python),
  `demo-prep`, `demo-preseed-draft`, `demo-walk`, `demo-live-install`, `demo-preflight`; `ci-local` ran `api-test`.
- **Env example:** `apps/web/.env.example` comment on the Python backend.
- **Docs:** README, `docs/DEMO.md`, `docs/LIVE-PROVIDERS.md`, `docs/PRODUCTION-CONFIG.md`, `docs/architecture.md`,
  `infra/README.md`, `packages/db/README.md`; history-only mentions in ADRs, sprint acceptance records,
  `PROGRESS.md`, `docs/base-triage-privacy-report.md`.
- **Comments only:** `packages/shared/src/inbox.ts`; Java comments in `RegimeGuidance`, `RegimeGuidanceTest`,
  `VirtualThreadConfig`.

### Step 2 — moved

No file had to move: Java has its own prompts and canned stubs under `noticedesk-java/src/main/resources`, and the
migrations do not read anything under `apps/api`. The two `.env` readers now read `noticedesk-java/.env` (the
benchmark script reads `ANTHROPIC_API_KEY` from the environment first). Proof: new `NoPythonBackendPathTest`
(fails on any quoted `apps/api` path in Java sources/resources; it matched the old line before the change), and a
local check of the script's new `load_api_key()` with a temporary `.env` (environment first, then file, then empty).

### Verification

- `noticedesk-java`: `mvn -q test` passes: 944 tests, 0 failures, 0 errors, 2 skipped (943 at the start + 1 new
  guard test; no tests deleted or weakened).
- `apps/web`: typecheck, lint (no warnings) and build pass; `packages/shared` typecheck passes.
- All four workflow files parse as YAML; every path they use exists (`packages/db/tests/run_all.sh`,
  `noticedesk-java`, `infra`, `scripts/check_sensitive_data.sh`, the npm workspaces). `make -n` resolves every target.
- `scripts/check_sensitive_data.sh --commits 80fd039..HEAD` passes after every commit.
- The new CI `db` job and the `make db-test` target were not run here (no Postgres in this environment).

### Decisions made without asking

1. **`packages/db` kept** (migrations, schema tests, demo seed). Its README said it served only the Python backend,
   but the goal is to leave the migrations working and they are the reference the Flyway files were ported from.
   Its schema tests keep running in a new CI `db` job (the steps lifted out of the old `api` job).
2. **`make db-reset` removed**: it loaded the legacy SQL into the dev DB for the Python backend; with Java, Flyway
   owns the dev schema. `make db-test` stays.
3. **`packages/agents` kept**: an empty Python placeholder outside `apps/api` that nothing uses; out of scope.
4. **Root Python bits kept**: `.gitignore` Python entries, `scripts/*.py` and `generate_novel_notice.py` are
   standalone scripts not tied to `apps/api`. There was no root pyproject/ruff/mypy config.
5. **`.env` readers repointed** to `noticedesk-java/.env`, the file the same Java test already read for the Gemini key.
6. **`docs/LIVE-PROVIDERS.md` deleted**: every step installed into, started or ran scripts of `apps/api`, and
   its Google Document AI path is not implemented in Java. `docs/PRODUCTION-CONFIG.md` now says so and drops the
   Python install, eval, Clerk and worker steps (and the Clerk row in the cost table).
7. **Historical records left as written** (ADRs, sprint acceptance, `PROGRESS.md`, earlier reports); the three
   sprint acceptance files got a one-line "historical record" banner. Java comments mentioning `apps/api` left as
   they are (no Java change beyond the test).
8. `deploy-staging.yml` placeholder text now names the Java backend instead of the Python image.
9. Commits carry no trailers, as the task required.

### Not done

- No Python feature ported (out of scope); see the table above.
- CI not observed on GitHub; Postgres-backed `db-test` not run locally.
- No pull request opened.
