# Load test for `POST /ask` (k6)

`ask.js` finds how many concurrent `/ask` requests the staging stack answers with acceptable latency (T6.4). The result sets `assistant.maxConcurrentRequests`, the assistant HPA and `ollama.capacity.numParallel` (see `RESULTS_TEMPLATE.md`).

## How it works

- The test runs in **steps**, one after the other (default `STEPS=1,2,4,8` concurrent askers, `STEP_DURATION=5m` each). The highest step that passes its thresholds is the maximum sustainable load for the configuration under test.
- **The per-user rate limit does not decide the result.** The assistant allows 20 asks per user per minute (`RATE_LIMIT_ASKS_PER_MINUTE`, A11). Each ask goes to the next user of `users.json` in round robin, and each virtual user waits so that no user gets more than `RATE_LIMIT x PACING_FACTOR` (default 20 x 0.8) asks a minute. Use at least as many users as the largest step; with fewer, `setup()` warns and the largest steps ask less often than their name says.
- **429 is reported separately and is not an error.** The problem detail tells the two apart: "too many questions" is the user's own limit (`ask_rate_limited`, must be 0, otherwise the run is invalid: add users or lower `RATE_LIMIT`), anything else is the assistant's concurrency cap (`ask_busy`, a capacity signal). Any other non-200 answer, and timeouts, count as errors (`ask_error_rate`).
- Latency (`ask_duration`) is measured on answered asks (200) only.

## Prerequisites

1. [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/) 0.50 or newer (or `docker run --rm -i -v "$PWD":/perf -w /perf grafana/k6 run ...`).
2. **Test users on staging**, as many as the largest step (8 by default), each with the `customers` claim set to a customer that exists in the ticket data and the `helpdesk-agent` role. Use dedicated `load-NN` users, never real ones. The repo creates none: the realm file `deploy/keycloak/realm-helpdesk.json` is for local development only.
3. **A way to get tokens** (see below).
4. **Access to the assistant, not to the public host.** The public host sits behind oauth2-proxy (browser session cookies) and does not accept bearer tokens. Reach the assistant service directly:

   ```bash
   kubectl -n helpdesk-staging get svc            # find the assistant service (<release>-...-assistant)
   kubectl -n helpdesk-staging port-forward svc/<assistant-service> 8080:8080
   ```

   then use `BASE_URL=http://localhost:8080` (or run k6 in the cluster against the service DNS name). A port-forward is one TCP stream to one pod; with several assistant replicas, run k6 in the cluster against the service to include load balancing.

## Users and token acquisition

Copy `users.example.json` to `users.json` (git-ignored). Each entry has a `customer` and either:

- `username` + `password`: k6 fetches and refreshes the access token itself with the OAuth2 password grant (access tokens live about 5 minutes). Set `TOKEN_URL` (the realm's `.../protocol/openid-connect/token`) and `CLIENT_ID` (and `CLIENT_SECRET` for a confidential client). This needs a staging-only test client with direct access grants enabled; the local `helpdesk-dev-cli` client must **not** be created outside local development. Keep that client and the `load-NN` users disabled when no test is running.
- `token`: a ready access token. Simplest for a short run, but it expires after about 5 minutes, so it only fits one step of at most that length (`STEPS=2 STEP_DURATION=3m`). To get one for a local Keycloak: `curl -s localhost:8180/realms/helpdesk/protocol/openid-connect/token -d grant_type=password -d client_id=helpdesk-dev-cli -d username=acme-agent -d password=local-only-password | jq -r .access_token`.

Never commit `users.json`, tokens or results containing them.

## Run

```bash
cd perf
cp users.example.json users.json     # then edit it

k6 run \
  -e BASE_URL=http://localhost:8080 \
  -e TOKEN_URL=https://sso.staging.example.com/realms/helpdesk/protocol/openid-connect/token \
  -e CLIENT_ID=<staging load-test client> \
  ask.js
```

Check the script and its options without sending any request: `k6 inspect -e USERS_FILE=users.example.json ask.js`.

Before the first run, read the assistant settings that apply: `RATE_LIMIT_ASKS_PER_MINUTE` (pass the same number as `RATE_LIMIT`), `assistant.maxConcurrentRequests`, replicas, `ollama.capacity.numParallel` and the GPU, and write them into the results.

### Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| `BASE_URL` | `http://localhost:8080` | Assistant base URL (no `/ask`). |
| `USERS_FILE` | `users.json` | Users file, relative to the script or absolute. |
| `TOKEN_URL`, `CLIENT_ID`, `CLIENT_SECRET` | empty | Password grant for users with `username`/`password`. |
| `STEPS` | `1,2,4,8` | Concurrent askers (VUs) per step, run one after the other. |
| `STEP_DURATION` | `5m` | Length of each step (`30s`, `5m`, `1h`). Use at least 5 minutes on a slow model so each step has enough answers for a p95. |
| `RATE_LIMIT` | `20` | The per-user asks per minute the assistant is configured with. |
| `PACING_FACTOR` | `0.8` | Share of that limit the script uses per user. |
| `REQUEST_TIMEOUT` | `120s` | Client timeout per ask. Keep it below the ingress timeout (`ingress.proxyTimeoutSeconds`). |
| `ASK_P95_MS` | `60000` | Threshold: p95 of answered asks per step. The alert in T4.5 uses 30 s; use `30000` to test against it. |
| `MAX_ERROR_RATE` | `0.02` | Threshold: share of asks that fail (not 200, not 429) per step. |
| `MAX_BUSY_RATE` | `0.05` | Threshold: share of asks rejected as busy per step. |
| `SUMMARY_FILE` | `results/summary.json` | Where the full k6 summary is written (git-ignored). |

### Thresholds

Per step (a failed step shows as `ask_duration{step:4vu}` and so on): `ask_duration` p95 below `ASK_P95_MS`, `ask_error_rate` below `MAX_ERROR_RATE`, `ask_busy_rate` below `MAX_BUSY_RATE`. For the whole run: `ask_rate_limited` equals 0, `token_failures` equals 0, and `checks` above 98%. k6 exits with code 99 when a threshold is crossed. The run keeps going through all steps, so you see where it breaks.

## Reading the result

The end of the run prints one row per step: answers, busy 429s, errors, p50/p95/max latency, answers per minute. Copy it into `RESULTS_TEMPLATE.md` (one copy per run, named e.g. `results/2026-12-01-staging.md`; `results/*` is git-ignored, so commit the final figures where the team keeps them).

While a run is going, watch the assistant dashboard (`deploy/observability/`): in-flight requests, `helpdesk_ask_rejected_total{reason}`, Ollama CPU/GPU and queue. If the busy 429s appear while Ollama is idle, `maxConcurrentRequests` is the limit; if latency grows without busy 429s, Ollama is.

## Notes

- Load on staging uses the real model and the real tickets and request-log servers; the questions are written to the request log (staging keeps them 14 days).
- This repo has not run the test against a real staging yet; the script was only checked with `k6 inspect` and a short run against a local mock that answers 200/429.
