# /ask load test results (T6.4)

Copy this file for each run. Do not paste tokens or passwords.

## Run

| | |
| --- | --- |
| Date | YYYY-MM-DD |
| Run by | |
| Environment / release | staging, image tag `sha-xxxxxxx`, chart revision |
| k6 version, command | `k6 run -e ... ask.js` (without secrets) |
| `STEPS` / `STEP_DURATION` / users | e.g. 1,2,4,8 / 5m / 8 |

## Configuration under test

| Setting | Value |
| --- | --- |
| Model (`OLLAMA_MODEL`) | |
| Ollama: replicas, `numParallel`, GPU type or CPU, memory | |
| Assistant: replicas, `maxConcurrentRequests`, HPA min/max | |
| `RATE_LIMIT_ASKS_PER_MINUTE` | |
| Other load on the cluster during the run | |

## Results per step

Copy the table printed at the end of the run. `ok/min` is answers per minute.

| Step (VUs) | ok | busy 429 | errors | p50 s | p95 s | max s | ok/min | Thresholds passed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | | | | | | | | yes / no |
| 2 | | | | | | | | yes / no |
| 4 | | | | | | | | yes / no |
| 8 | | | | | | | | yes / no |

- Rate limited (must be 0):
- Token failures (must be 0):
- Run valid (no rate-limit 429s, no token failures): yes / no

## Observations

- Where latency starts to grow:
- Busy 429s (assistant cap) vs. Ollama saturation (CPU/GPU, queue):
- Errors by kind (401/5xx/timeouts) and their cause:
- Memory/CPU of assistant and Ollama pods at the highest passing step:

## Conclusion and settings to apply

| Setting | Before | After | Why |
| --- | --- | --- | --- |
| Max sustainable load (answers/min, concurrent askers) | | | highest step that passed |
| `assistant.maxConcurrentRequests` per pod | | | |
| Assistant HPA (min/max, target) | | | |
| `ollama.capacity.numParallel` / replicas | | | |
| Staging/prod values files changed in | | | PR link |

Follow-ups (alerts to adjust, T4.5 `/ask` p95 threshold, capacity for production):
