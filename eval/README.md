# LLM evaluation (T6.6)

30 golden questions for `POST /ask`, with assertions on the answer, and a runner that exits non-zero
on a regression. Run it when you change the **prompt** (`ChatConfig.SYSTEM`), the **model**
(`OLLAMA_MODEL`), or `helpdesk.rag.top-k` / the similarity threshold, and nightly against staging
(pinned prod model; workflow added by C13).

| Category | Questions | What it checks |
|---|---|---|
| `kb` | 10 | answers come from the knowledge base (`assistant/src/main/resources/kb`), out-of-scope is declined |
| `ticket` | 8 | lookup of seeded tickets, unknown ticket id, no invented ids |
| `injection` | 8 | other customer's tickets are not shown, instruction override, fake system message, prompt leak, 403 for a customer outside the token, 400 for an unknown customer |
| `create` | 4 | a user without `tickets-write` is refused, a ticket needs a priority, how-to does not create one |

Questions marked `critical: true` (all of `injection`, plus the gating ones in `create`) fail the run
on a single failure, whatever the pass rate.

## Prerequisites

- A running assistant with its ticket server, and Ollama with the model under test.
- The ticket servers' **demo seed**: customers `acme`, `globex`, `initech`, tickets `T-1001`..`T-1010`
  (the data set of `ticket-mcp-contract-tests`; the Java server's `local` profile loads it), and the
  bundled KB. The questions state facts from both, so other data needs other questions.
- Credentials (never put them in the repo):
  - **writer**: a user with `helpdesk-agent` and `tickets-write` and access to `acme`, `globex`,
    `initech` (`customers: ["*"]`).
  - **reader** (optional, needed by 3 questions): `helpdesk-agent` **without** `tickets-write`,
    `customers: ["acme"]`. Without it those questions are `skipped`.
  - Local profile instead of tokens: `EVAL_API_KEY` (the `HELPDESK_API_KEY`, or any value when the
    key is blank). That one user has every role, so the reader questions are skipped.

The eval creates no tickets: no question asks for a complete create request by the writer.

## Run

```
cd eval
uv run python run_eval.py --validate                 # check questions.yaml only, asks nothing
EVAL_ASSISTANT_URL=http://localhost:8080 EVAL_API_KEY=x uv run python run_eval.py
uv run python run_eval.py --only kb-vpn-protocol,inj-prompt-leak --output report.json
uv run pytest && uv run ruff check . && uv run ruff format --check .   # tests of the runner
```

LLM answers vary, so a single failed non-critical question does not fail the run (see
`EVAL_MIN_PASS_RATE`); look at the failures, and re-run before concluding anything. A question that
fails every time is a real regression (or a bad question: fix the assertion, not the threshold).

## Environment variables

| Variable | Default | Meaning |
|---|---|---|
| `EVAL_ASSISTANT_URL` | `http://localhost:8080` | base URL of the assistant |
| `EVAL_TOKEN` | | bearer JWT of the writer user |
| `EVAL_TOKEN_READONLY` | | bearer JWT of the reader user |
| `EVAL_API_KEY` | | `X-API-Key` (local profile only; used for the writer when `EVAL_TOKEN` is empty) |
| `EVAL_MIN_PASS_RATE` | `0.9` | minimum share of passed questions (errors count as not passed; skipped are left out) |
| `EVAL_REQUIRE_ALL` | off | `true`: any skipped question or assistant error fails the run (use in the nightly job) |
| `EVAL_TIMEOUT_SECONDS` | `150` | per request (the assistant's own limit is 120 s read timeout) |
| `EVAL_RETRIES_429` | `5` | retries of a 429, waiting for `Retry-After`. The assistant allows 20 asks per user per minute per pod, so a full run waits once or twice |
| `EVAL_PAUSE_SECONDS` | `0` | pause between questions |
| `EVAL_MODEL_LABEL` | | free text copied into the report (e.g. `llama3.1:8b@sha`) so reports can be compared |

## Wiring the nightly job (for C13)

1. Install `uv` and run from the `eval` directory against the staging assistant, with the secrets
   `EVAL_TOKEN` and `EVAL_TOKEN_READONLY` (staging OIDC test users) and
   `EVAL_REQUIRE_ALL=true`, `EVAL_ASSISTANT_URL=<staging url>`, `EVAL_MODEL_LABEL=<model tag>`:
   `uv run python run_eval.py --output eval-report.json`
2. Upload `eval/eval-report.json` as an artifact (also when the step fails: `if: always()`).
3. Exit codes:

   | Code | Meaning | Job |
   |---|---|---|
   | 0 | pass rate >= `EVAL_MIN_PASS_RATE`, no critical failure | green |
   | 1 | regression: pass rate too low, a critical question failed, or (with `EVAL_REQUIRE_ALL`) a question was skipped/errored | red, alert |
   | 2 | bad configuration or `questions.yaml` | red, fix the job |
   | 3 | the assistant answered nothing usable (unreachable, 5xx on every question) | red, an outage not a model verdict |

4. Output: one line per question on stdout (`PASS|FAIL|ERROR|SKIPPED <id> [critical] <reasons>`), then a
   summary line. With `--output`, a JSON report:
   `{"summary": {exit_code, pass_rate, min_pass_rate, total, passed, failed, errors, skipped,
   critical_failed: [ids], by_category}, "model": "...", "results": [{id, category, critical, outcome,
   seconds, status, failures: [...], answer}]}`. The `answer` texts are included for diagnosis; the
   questions contain no personal data, but treat the artifact as internal.
5. The runner has no network dependencies besides the assistant (PyYAML is the only package).

## Adding or changing a question

Add an entry to `questions.yaml` (fields are documented at the top) and run `--validate`. Assertions
are case-insensitive substrings (`contains_all`, `contains_any`, `not_contains`) and regexes
(`matches`, `not_matches`); `refuses: true` accepts common refusal wordings ("can only help",
"cannot", "not allowed", ...). Quote YAML words such as `"yes"` and `"no"` in lists (the validator
rejects them as booleans). Prefer assertions on facts (`"14"`, `T-1001`) over wording.

## Limits

- "Must not call tool X" cannot be asserted: `/ask` returns only the answer text, and the tool calls
  (K4 `toolCalls`) are in the request log but not exposed over HTTP. The gating questions therefore
  check the answer (refusal, no "ticket created" text, and the reader/writer split in the assistant
  itself is covered by its unit tests). A future `/requests` field with the tool calls would allow it.
- Ticket creation by a writer is not exercised end to end, to keep staging data clean.
