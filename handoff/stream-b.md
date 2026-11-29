# Stream b handoff – 2026-11-29
## Done this session
- B13 (T6.4) – branch `prod/b13-k6-load-test` (base `main` at 17b2537). The earlier chore `prod/b-python-package-refresh` is merged (PR #54).

## Ready to push
### Branch `prod/b13-k6-load-test` (base: `main`)
**PR title:** k6 load test for POST /ask with results template (B13, T6.4)

**PR body:**
Adds `perf/` (stream B owns `perf/**`); no other module changes.

- `perf/ask.js`: k6 script. Runs in steps (`STEPS`, default 1,2,4,8 concurrent askers, `STEP_DURATION` 5m each, as separate scenarios tagged per step) so the results show where latency and busy-rejections start to grow.
- Rate limit (A11, 20 asks per user per minute): asks go round robin over the users in `users.json`, and each VU waits so that no user exceeds `RATE_LIMIT x PACING_FACTOR` (20 x 0.8) per minute; `setup()` warns when there are fewer users than the largest step. 429 is split by problem detail into `ask_rate_limited` (user limit, threshold `count==0`, otherwise the run is invalid) and `ask_busy` (assistant concurrency cap, capacity signal). Neither counts as an error; `ask_error_rate` is everything that is not 200 or 429.
- Thresholds in `options` (per step): p95 of `ask_duration` below `ASK_P95_MS` (60 s default), `ask_error_rate` below 2%, `ask_busy_rate` below 5%; run-wide: no rate-limited asks, no token failures, checks above 98%. All overridable by env var.
- Tokens: password grant per user with refresh (`TOKEN_URL`, `CLIENT_ID`, optional `CLIENT_SECRET`), or a ready `token` per user. `handleSummary` prints one row per step and writes `results/summary.json`.
- `perf/README.md`: prerequisites (test users, staging-only token client, `kubectl port-forward` to the assistant service because the public host is behind oauth2-proxy and takes no bearer tokens), env vars, how to run and read the result. `perf/RESULTS_TEMPLATE.md`: run, configuration, per-step table, conclusion with the settings to change (`maxConcurrentRequests`, HPA, `numParallel`). `perf/users.example.json`; `perf/.gitignore` keeps `users.json` and run output out of git.

Verified: k6 is not installed locally, so with `grafana/k6:0.57.0` in Docker: `k6 inspect` (options and thresholds parse), and a 2-step, 20 s run against a local mock (200 and 429-busy answers, password-grant token endpoint): per-step summary printed, tokens refreshed, busy rate threshold correctly crossed with the mock's 20% busy. **Not run against staging** (placeholder host; needs test users and a token client).

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
none – B13 is the last stream B task. Remaining plan item for it: tick B13 after the merge, and run the real test against staging (see notes).

## Blocked on
nothing

## Needs from stream C / ops
- Needs from stream C: staging needs (a) 8+ dedicated `load-NN` users in the realm with role `helpdesk-agent` and a `customers` claim naming existing customers, and (b) a staging-only test OIDC client with direct access grants (password grant) for k6, or tokens handed out another way. The chart and `deploy/keycloak/realm-helpdesk.json` create neither (the realm is local-only). Not a blocker for merging B13, only for running it.
- Chart comment in `deploy/helm/helpdesk/values.yaml` (`maxConcurrentRequests`) says extra requests get 503 with Retry-After; the assistant code returns 429 ("busy"). Stream A/C may want to fix the comment.

## Notes for the next session
- The real run is the user's: port-forward the assistant service (not the public host), `cd perf`, see `perf/README.md`. Results go into a copy of `perf/RESULTS_TEMPLATE.md`; then set `maxConcurrentRequests`, HPA and `numParallel` from them (values files belong to stream C).
- k6 via Docker: `docker run --rm -v "$PWD":/perf -w /perf grafana/k6:0.57.0 inspect -e USERS_FILE=users.example.json ask.js`.
- Per-step thresholds use the tag `step:<n>vu`; the summary table relies on the `count>=0` dummy thresholds that keep those sub-metrics. Rename a step tag in all three places (`stepTag`, thresholds, summary use it).
- Earlier B notes still hold: MCP servers use stateless Streamable HTTP (K6), Rust stays on SSE; contract tests on port 18081 as described in git history of this file; no local Rust toolchain (use Docker).
