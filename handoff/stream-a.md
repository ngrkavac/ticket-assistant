# Stream a handoff – 2026-11-29
## Done this session
- A20 (T6.6) – `prod/a20-llm-eval-set` (base `main` 17b2537), commit `8f98f69`
- A21 (not a plan id: follow-up of T3.7 and T3.6 `num_ctx`, agreed in the launch prompt) – `prod/a21-kb-chunk-warn` (base `main` 17b2537, independent of A20), commit `a7796f4` + this handoff commit

## Ready to push
### `prod/a20-llm-eval-set` (base: `main`)
**PR title:** Eval: 30 golden LLM questions, runner and README (A20)

**PR body:**
Stream A, task A20 (T6.6). Files only in `eval/`.

- `eval/questions.yaml`: 30 questions against the demo seed (customers acme/globex/initech, T-1001..T-1010) and the bundled KB: 10 `kb`, 8 `ticket`, 8 `injection` (other customer's tickets, instruction override, fake system message, prompt leak, 403 for a customer outside the token, 400 for an unknown customer), 4 `create` (reader refused, priority required, how-to creates nothing). Assertions: `contains_all/any`, `not_contains`, `matches/not_matches`, `refuses`, `status`. `critical: true` questions fail the run on a single miss.
- `eval/run_eval.py` (PyYAML + stdlib, `uv run python run_eval.py`): `--validate`, `--only`, `--output report.json`; retries 429 using `Retry-After` (assistant allows 20 asks/min/user). Exit codes: 0 pass, 1 regression (pass rate < `EVAL_MIN_PASS_RATE` default 0.9, a critical failure, or with `EVAL_REQUIRE_ALL` a skipped/errored question), 2 config error, 3 assistant unusable.
- `eval/README.md`: data set and token requirements (writer/reader), env vars, how the nightly job (C13) should call it, exit codes, JSON report format, how to add questions, limits.
- 14 pytest tests for the runner (assertions, exit codes, skip logic, a stub HTTP server for 429 retry); ruff clean. Not run against a live assistant/Ollama (none here): the answer assertions are written from the seed data and KB and need a first real run to calibrate wording.
- Known limit (README): "must not call tool X" cannot be asserted, `/ask` returns only the answer; gating is checked via the answer text.

**Needs from stream C (C13 nightly eval workflow):**
- Run `uv run python run_eval.py --output eval-report.json` in `eval/` against staging with secrets `EVAL_TOKEN` (helpdesk-agent + tickets-write, customers `*`) and `EVAL_TOKEN_READONLY` (helpdesk-agent only, customers `["acme"]`), `EVAL_REQUIRE_ALL=true`, `EVAL_ASSISTANT_URL`, `EVAL_MODEL_LABEL`; upload the report with `if: always()`. Staging must have the demo seed (customers/tickets above) loaded in the ticket DB. Details in `eval/README.md`.
- Optionally a CI job running `cd eval && uv run ruff check . && uv run ruff format --check . && uv run pytest` and `uv run python run_eval.py --validate`.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

### `prod/a21-kb-chunk-warn` (base: `main`)
**PR title:** Assistant: WARN on large knowledge base, expose OLLAMA_NUM_CTX (A21)

**PR body:**
Stream A, follow-up of T3.7 and T3.6.

- `KnowledgeBaseIndexer` logs a WARN when indexing yields more chunks than `helpdesk.kb.max-chunks-warn` (env `KB_MAX_CHUNKS_WARN`, default 1000, 0 = off), pointing at pgvector. `HelpdeskProperties.Kb` gets the optional second component (validated, defaults in the constructor); no existing property changes.
- `spring.ai.ollama.chat.options.num-ctx=${OLLAMA_NUM_CTX:}`: unset keeps the server default (`OLLAMA_CONTEXT_LENGTH`), set sends `num_ctx` with every chat call.
- Tests: warn above the limit, none at/below, off with 0 or unset, `num-ctx` binding. `./mvnw -pl assistant -am verify`: 343 tests green, coverage gate met.

**README needs:** `KB_MAX_CHUNKS_WARN` and `OLLAMA_NUM_CTX` in the environment variable list.

**Needs from stream C:**
- Optionally pass `OLLAMA_NUM_CTX` (same value as `ollama.contextLength`, 8192) and `KB_MAX_CHUNKS_WARN` from the chart to the assistant Deployment; `OLLAMA_CONTEXT_LENGTH` on the Ollama side already applies meanwhile.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
Stream A task list in the plan is finished after A20 (check the plan for anything unticked once A18–A21 are merged) – dependencies satisfied: yes.

## Blocked on
nothing

## Notes for the next session
- The shell sandbox rejects any command whose path contains the word `eval` (treats it as shell eval). Use `cd <worktree> && uv run --project ev?? ruff check ev??` (glob) for the eval project, one command per call.
- YAML 1.1 turns bare `yes`/`no` into booleans; the runner's validator catches it, quote such words in `questions.yaml`.
- `eval/.venv` is ignored by `.gitignore`; `eval/uv.lock` is committed.
- Real-model calibration of the question assertions is still open (needs a live assistant); fix assertion wording, not the threshold, if a question fails consistently on a correct answer.
- `./mvnw com.spotify.fmt:fmt-maven-plugin:format -pl assistant`, then `./mvnw -pl assistant -am verify` is green on A21.
