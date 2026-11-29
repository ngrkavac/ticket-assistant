# Runbook

How to operate Resolva on Kubernetes. It covers the Helm chart in `deploy/helm/helpdesk`; the
local docker-compose stack is described in the README. Companion pages: [DB_RESTORE.md](DB_RESTORE.md)
(backups, restore drill) and [SECURITY.md](SECURITY.md) (threat model).

**Status of this page.** Everything below was written from the chart, the workflows and the code.
No step has been run against a real cluster yet (no cluster existed while this was written). Steps
that depend on behaviour of an operator or a cluster setup are marked **(unverified)**. Run each
procedure once in staging and correct this page where it differs.

Names assume the Helm release is called `helpdesk`; with another release name, replace the prefix.
Namespaces: `helpdesk-staging`, `helpdesk-production` (the `KUBE_NAMESPACE` variable of the GitHub
environment can change them). Set `NS` for the commands:

```sh
NS=helpdesk-staging
kubectl -n $NS get deploy,sts,pods
```

| Component | Workload | Port | Health (management) |
|---|---|---|---|
| assistant | Deployment `helpdesk-assistant` (HPA) | 8080 app, 9090 management | `:9090/actuator/health/readiness`, `/liveness`, `/actuator/prometheus` |
| ticket MCP server (Java) | Deployment `helpdesk-ticket-mcp-server` | 8081 (`/mcp`, actuator on the same port) | `:8081/actuator/health` |
| request-log MCP server | Deployment `helpdesk-request-log-mcp-server` | 8082 | `:8082/actuator/health` |
| Ollama | StatefulSet `helpdesk-ollama` (one PVC per pod) | 11434 | pod readiness |
| UI (nginx) | Deployment `helpdesk-ui` | 8080 | pod readiness |
| oauth2-proxy | Deployment `helpdesk-oauth2-proxy` | 4180 | pod readiness |
| databases | managed Postgres (`postgres.mode=external`, prod) or CloudNativePG clusters `helpdesk-tickets-db`, `helpdesk-request-log-db` (staging) | 5432 | |

The assistant is ready only when the ticket MCP server, Ollama (model present) and the knowledge
base are available. A "not ready" assistant therefore usually means one of those, not the assistant.

## 1. Deploy and roll back

### One-time setup (GitHub and cluster)

1. GitHub environments `staging` and `production` (Settings, Environments).
   - Both: secret `KUBE_CONFIG` (base64 of a kubeconfig that may install the chart in the
     namespace, and nothing more), optional variable `KUBE_NAMESPACE`.
   - `production`: **Required reviewers**. This is what makes the production deploy wait for a
     manual approval; without it the job runs straight after staging. Also limit it to the `main`
     branch and version tags.
   - `staging` additionally holds the nightly eval's secrets (section 8).
2. In the cluster, per namespace: the External Secrets Operator with a `ClusterSecretStore` named as
   in `values-<env>.yaml` (`externalSecrets.storeRef.name`) and the store entries from section 3;
   an ingress controller and cert-manager (`ingress`); a CNI that enforces NetworkPolicies;
   kube-prometheus-stack (PodMonitors, PrometheusRule); for staging the CloudNativePG operator; for
   production Ollama a GPU node pool with the NVIDIA device plugin.
3. Replace the placeholders in `values-staging.yaml` and `values-prod.yaml` (host names, OIDC issuer,
   database addresses, API server address, node selectors, store names, namespaces of the monitoring
   and ingress controllers). `helm template` refuses to render when a required value is empty.

### Release

1. Merge to `main`; CI is green. Move the **Unreleased** entries of [CHANGELOG.md](../CHANGELOG.md)
   under the new version and date in a commit on `main`. The release is the tag on a commit that is on `main`:
   ```sh
   git tag v1.4.0 && git push origin v1.4.0
   ```
   Only `vMAJOR.MINOR.PATCH` tags release.
2. `.github/workflows/release.yml` runs: Maven `verify` with `-Drevision=1.4.0`, then the images
   (`images.yml`: build, Trivy gate, push `1.4.0`, cosign signature, SBOM), then the chart
   (`helm package --version 1.4.0`, pushed to `ghcr.io/<owner>/<repo>/charts/helpdesk`, signed), then
   **staging** (automatic) and **production** (waits for approval).
3. `deploy.yml` verifies the signature of all five images, then runs
   `helm upgrade --install helpdesk <chart> -f values-<env>.yaml --set global.imageTag=1.4.0 --atomic --wait --timeout 30m`.
   `--atomic` rolls the release back to the previous revision when the new pods are not ready in
   time. Rolling updates keep at least one pod of every component up (PDB, `maxUnavailable: 1`).
4. Before approving production: check staging (`kubectl -n helpdesk-staging get pods`, the nightly or a
   manual eval run, the Grafana dashboard `deploy/observability/grafana-dashboard.json`) and the
   release's step summary. Approve in the run's "Review deployments" dialog.

If a staging deploy fails, production does not start. Fix forward with a new patch tag.

### Roll back

```sh
helm -n $NS history helpdesk                # find the last good revision
helm -n $NS rollback helpdesk <revision> --wait --timeout 30m
```

- The rollback restores the previous chart and images; values come from that revision.
- **Database migrations are not rolled back** (Flyway only moves forward). A release that added a
  migration must stay compatible with the previous app version for one release (add columns, do not
  drop or rename in the same release); otherwise restore the database (DB_RESTORE.md) instead.
  Check `ticket-mcp-server-java/src/main/resources/db/migration` and
  `request-log-mcp-server/src/main/resources/db/migration` in the diff before releasing.
- After an emergency rollback, publish a corrected version with a new tag; do not re-use a tag.
- The knowledge base is part of the release (ConfigMap), so it rolls back with it.

### Manual deploy (workflow unavailable)

```sh
helm pull oci://ghcr.io/<owner>/<repo>/charts/helpdesk --version 1.4.0
helm upgrade --install helpdesk helpdesk-1.4.0.tgz -n $NS \
  -f deploy/helm/helpdesk/values-prod.yaml --set global.imageTag=1.4.0 --atomic --wait --timeout 30m
```

Use the values files from the same tag. Do the same checks as above, and note it in the incident log.

### Day-to-day checks

```sh
kubectl -n $NS get pods                                       # all Ready?
kubectl -n $NS logs deploy/helpdesk-assistant --tail=100      # JSON (ECS) logs; fields requestId, traceId, customer, sub (hashed)
kubectl -n $NS port-forward deploy/helpdesk-assistant 9090:9090   # then curl localhost:9090/actuator/health/readiness
kubectl -n $NS get externalsecret,backup,cluster              # secrets synced? (backup/cluster: cloudnativepg only)
```

Follow one request through the services with its `traceId` (logs of the assistant and both MCP
servers carry it; traces are exported when `global.otlpEndpoint` is set).

## 2. Scaling and capacity (the rule to keep)

The assistant sends `maxConcurrentRequests` chats per pod to Ollama; Ollama serves `replicas x
numParallel` chats at once. The chart refuses to render when
`assistant pods (HPA max) x maxConcurrentRequests > ollama.capacity.replicas x numParallel`
(`ollama.enforceCapacity`). To scale, change both sides together; derive the numbers from the load
test (section 7), not from guesses. More assistant pods than Ollama can serve only lengthens every
answer. Extra requests above the per-pod limit get **429 "busy"** (not 503) with `Retry-After`;
each user is also limited to `rateLimitAsksPerMinute` asks per minute (also 429, different reason).

## 3. Rotating secrets

All credentials live in the secret store behind External Secrets (`<remotePrefix>/<entry>`); the
chart creates no Secret and no values file holds one. Pods read them as environment variables **at
start**, so a changed Secret takes effect only after the pods restart.

| Store entry | Properties | Used by |
|---|---|---|
| `mcp-tokens` | `tickets-token`, `request-log-token` | assistant (client) and the MCP servers (`MCP_SERVICE_TOKEN`) |
| `tickets-db`, `request-log-db` | `username`, `password` (application role); `migration-username`, `migration-password` (owner, runs Flyway) | the Java servers |
| `oauth2-proxy` | `client-id`, `client-secret`, `cookie-secret` | oauth2-proxy |
| `postgres-backup` | `ACCESS_KEY_ID`, `ACCESS_SECRET_KEY` | CloudNativePG backups (staging) |

General procedure for one entry:

1. Write the new value in the secret store (and at the system that checks it, see below).
2. Make the cluster read it: wait for `externalSecrets.refreshInterval` (1 h) or force it:
   `kubectl -n $NS annotate externalsecret <secret-name> force-sync=$(date +%s) --overwrite`.
   Check the Secret changed (`kubectl -n $NS get secret <name> -o jsonpath='{.metadata.resourceVersion}'`
   before and after; never print the value).
3. Restart what uses it: `kubectl -n $NS rollout restart deploy/<name>` (rolling, one pod at a time).
4. Check readiness and the alerts of section 5, then revoke the old value.

Specific cases:

- **MCP service tokens.** Each MCP server accepts exactly **one** token, and the assistant sends one.
  There is no overlap window, so rotation causes a short period of 401s between the first server pod
  and the last assistant pod restarting (readiness of the assistant drops, `AssistantNotReady` can
  fire). Do it in a quiet period: update the store, force-sync `mcp-tokens`, restart the MCP server
  Deployment(s) and the assistant back to back, then verify `/ask`. A two-token overlap would remove
  the gap; it is not implemented (the servers would have to accept a list of tokens).
- **Database passwords, external Postgres.** Change the role's password at the provider, update the
  store, force-sync, restart the Java server. The new password applies to new connections only; the
  restart drops the old pool.
- **Database passwords, CloudNativePG (staging)** **(unverified)**: the application role is a managed
  role whose password comes from the Secret `<name>`, which CloudNativePG reconciles after the Secret
  changes. The owner (migration) password is only read at bootstrap: change it with `ALTER ROLE` in
  the primary (`kubectl -n $NS exec <cluster>-1 -- psql -c ...`) in addition to the store.
- **oauth2-proxy client secret.** Rotate at the OIDC provider and in the store, force-sync,
  restart oauth2-proxy. **Cookie secret** (16, 24 or 32 bytes): a new value signs every user out once.
- **OIDC signing keys** are rotated by the identity provider; the assistant reads them from the JWKS
  endpoint, nothing to do here.
- **Object-store credentials** (`postgres-backup`): rotate in the store, force-sync, then check the next
  `kubectl get backup` is `completed` and the cluster's `ContinuousArchiving` condition is true.
- **Suspected leak of a token or password**: rotate immediately, then check the request log
  (`/requests`) and the assistant logs for use of the old one.

## 4. Upgrading the Ollama model

The model is pinned by tag (`ollama.model`; the chart refuses an untagged name or `:latest`). A
change goes through the eval, then staging, then production.

1. **Evaluate the candidate.** Put the new tag in `values-staging.yaml` (or `--set ollama.model=...`
   on a staging deploy) and deploy to staging. Then run the eval on that staging (section 8:
   workflow "Nightly LLM eval", "Run workflow"). Compare with the last good report (`pass_rate`,
   `critical_failed`; the report carries `model`). Run the load test (section 7) when the model is
   larger or slower: `ollama.contextLength`, memory limits and `numParallel` may need to change.
2. **Roll it out.** Change `ollama.model` (and, if needed, `contextLength`, `resources`, `storage.size`,
   capacity) in both values files in a PR, merge, tag a release. The StatefulSet rolls one pod at a
   time; the init container of each pod pulls the new model onto its PVC before the pod becomes
   ready (it skips the pull when the model is there already). The assistant Deployment rolls too,
   because `OLLAMA_MODEL` changed.
3. **During the roll** half of the Ollama capacity is away (PDB `maxUnavailable: 1`; with one replica,
   as in staging, Ollama is down while it restarts): expect `AssistantAsksRejected` (busy) and a
   not-ready assistant. Do production at a quiet hour.
4. **Afterwards**: the old model stays on the volume. Free space with
   `kubectl -n $NS exec helpdesk-ollama-0 -- ollama rm <old model>` (and `-1`, ...), or enlarge
   `ollama.storage.size` (a PVC can grow only if the storage class allows expansion).
5. **Rollback**: `helm rollback` restores the old model tag; its files are still on the volume unless
   removed, so the pod starts without a download. Air-gapped clusters (`ollama.pullModel=false`) must
   load the model onto the volumes first (`ollama pull` from a pod that has registry access, or copy
   `/models`).

Changing the **prompt** (`ChatConfig.SYSTEM`), `helpdesk.rag.top-k` or the similarity threshold needs
the same eval gate before release.

## 5. Alerts and what to do

Rules: `deploy/observability/prometheusrule.yaml`, installed by the chart as a `PrometheusRule`
(`monitoring.prometheusRule.enabled`; PodMonitors via `monitoring.podMonitors.enabled`, and
`networkPolicy.monitoring.from` must name Prometheus' namespace). Thresholds are the plan's starting
points; tune them after a few weeks of real traffic. Without kube-state-metrics, the
`Assistant*Ready*` alerts do not work.

| Alert (severity) | Meaning | First actions |
|---|---|---|
| `HelpdeskHigh5xxRate` (critical) | More than 2 % of one service's requests are 5xx for 10 min | Which `application` label? Logs of that service (`kubectl logs`, filter ERROR, take a `traceId`). If it began with a release, roll back (section 1). Assistant 5xx: check Ollama and the ticket server first. |
| `AssistantNotReady` (critical) | No assistant pod is ready: `/ask` is unavailable | `kubectl -n $NS describe pod <assistant>` and `/actuator/health` on the management port: `ticketsMcp` down means the ticket server (is it ready? token mismatch after a rotation? NetworkPolicy), `ollama` down means Ollama pod not ready or model missing (`kubectl logs sts/helpdesk-ollama -c pull-model`), `knowledgeBase` means KB indexing failed (assistant logs). |
| `AssistantReadinessFlapping` (warning) | Readiness changed more than 4 times in 15 min | The same three checks; usually Ollama memory pressure (OOMKilled: `kubectl describe pod helpdesk-ollama-0`; raise `ollama.resources.limits.memory` or lower `contextLength`/`numParallel`) or a ticket server restarting. |
| `AssistantAskLatencyHigh` (warning) | p95 of `/ask` above 30 s for 10 min | Is Ollama overloaded (more in-flight chats than `numParallel`; check capacity rule, section 2) or swapped (model unloaded: `OLLAMA_KEEP_ALIVE=-1` should prevent it)? On GPU: node under another workload? Slow ticket tools: ticket server latency and the DB pool alerts. Re-run the load test (section 7) after changing capacity. |
| `AssistantAsksRejected` (warning) | More than 6 429s a minute | `reason=busy`: the concurrency cap is reached: add Ollama replicas/`numParallel` and assistant pods together (section 2) after a load test; `reason=rate_limit`: find the user (`sub` hash in logs; request log) and talk to them; a script or a stuck client is typical. Raise `rateLimitAsksPerMinute` only for a documented reason. |
| `AssistantToolDenialsSpike` (warning) | More than 10 denied tool calls in 10 min | The model asked for another customer's data. Possible prompt injection or a user probing. Find the requests in the request log (`/requests` or the database) and the logs (WARN "Not allowed for this customer"), check which user (`sub` hash) and customer. Nothing leaked (the call was refused before the ticket server); decide about the user, and add the text as an eval question if it was a new attack (SECURITY.md). |
| `AssistantToolErrors` (warning) | More than 20 % of one tool's calls fail (not denials) | `kubectl logs` of the ticket server; its database (pool alerts, `postgres` health); recent migration or release? A burst of unknown ticket ids is harmless. |
| `RequestLogWritesLost` (warning) | Request-log writes `failed` or `dropped` | There is a gap in the audit trail. `failed`: request-log server or its database down (pods, `/actuator/health`, DB connectivity, token); `dropped`: write queue full, so the request-log server is too slow (DB pool alerts, `REQUEST_LOG_QUEUE_CAPACITY`). The request-log server is not in the readiness group, so this alert is the only signal. Note the time window for the audit. |
| `DatabaseConnectionPoolSaturated` (warning) | Hikari pool over 85 % for 5 min | Slow queries (database side), a burst of load, or a pool that is too small: `ticketServer.java.db.poolSize`, `requestLogServer.db.poolSize` times replicas must stay below Postgres `max_connections`. |
| `DatabaseConnectionsPending` (critical) | Threads wait for a connection for 5 min | The database is down or slow, or locks. Check Postgres first (managed console, or `kubectl get cluster`, `kubectl logs <cluster>-1`); restart the affected Deployment only after the database is healthy. |
| `RequestLogPurgeStalled` (warning) | No `requestlog_purged_rows_total` series | The request-log server is down or not scraped: pods, PodMonitor (`kubectl get podmonitor`), `networkPolicy.monitoring.from`. The purge job (ShedLock, daily, `requestLogServer.retention`) runs inside that server. |

Not covered by an alert (add them when Prometheus is wired): failed or missing database backups
(`kubectl get backup`, `Cluster` condition `ContinuousArchiving`; see DB_RESTORE.md), PVC filling up
(Ollama, databases), certificate expiry, pods in `CrashLoopBackOff`, and the nightly eval failing
(GitHub notifies the owner of the workflow).

## 6. Databases

Backups, restore drill and the two modes are in [DB_RESTORE.md](DB_RESTORE.md). Reminders:

- Production uses a managed Postgres: enable point-in-time recovery at the provider and do the restore
  drill there at least yearly. Staging runs CloudNativePG; do its drill quarterly.
- The Java servers run Flyway as the **migration user** and the application as a different **DML-only**
  user (the prod profile refuses to start otherwise). After each migration the migration user
  grants the application user its rights.
- Customers are added by an operator with SQL (`INSERT INTO customer (id) VALUES ('acme')` in the
  tickets database), there is no API for it. The prod profile loads no demo data.
- The request log keeps questions and answers for `requestLogServer.retention` (default 90 days,
  daily purge). Shorten it if questions may contain personal data (SECURITY.md).

## 7. Load test

`perf/README.md` describes the k6 test (`perf/ask.js`): steps of 1, 2, 4, 8 concurrent askers against
the staging assistant, with the per-user rate limit worked around by round-robin test users. Run it:

- before the first production release, and after any change of the model, GPU, `numParallel`,
  `maxConcurrentRequests`, HPA bounds or `contextLength`;
- against `kubectl port-forward` to the assistant Service (the public host takes no bearer tokens),
  with dedicated `load-NN` users and a staging-only token client that are **disabled when no test runs**;
- never against production.

Copy `perf/RESULTS_TEMPLATE.md`, fill it in, and set `assistant.maxConcurrentRequests`, the HPA
bounds and `ollama.capacity` from the highest step that passed its thresholds. It has not been run
on a real cluster yet; the production capacity numbers in `values-prod.yaml` are starting points.

## 8. LLM eval

`eval/README.md` describes the 30 golden questions and the runner (`uv run python run_eval.py`).

- **Nightly**: `.github/workflows/nightly-eval.yml` (02:17 UTC) runs it against staging through a
  port-forward, with two OIDC test users (writer, reader) whose tokens it fetches with the password
  grant. The report `eval-report.json` is attached to every run. Exit codes: 1 a regression (pass
  rate below 0.9, a failed critical question, or a skipped/errored question), 2 bad configuration,
  3 the assistant was unusable (an outage, not a model verdict).
- **Setup** in the `staging` environment: secrets `KUBE_CONFIG`, `EVAL_WRITER_USER`/`_PASSWORD`,
  `EVAL_READER_USER`/`_PASSWORD`, optional `EVAL_CLIENT_SECRET`; variables `EVAL_TOKEN_URL`,
  `EVAL_CLIENT_ID`. The staging ticket database needs the demo customers `acme`, `globex`, `initech`
  and tickets T-1001 to T-1010. The test client's access token must live for a whole run (the
  runner does not refresh it; a run on CPU takes tens of minutes, Keycloak's default is 5), so give
  that client a longer access-token lifespan. Keep the test users and client staging-only.
- **After a model, prompt or retrieval change**: run it manually (Actions, "Nightly LLM eval", Run
  workflow) before releasing, see section 4.
- **A failing question**: read the answer in the report. A question that fails every time on a correct
  answer needs its assertion fixed (not the threshold); a critical (`injection`, write gating) failure
  is a security finding: do not release.
- Not verified: no run against a live assistant and model yet, so the first runs will show which
  assertions need calibrating.

## 9. Knowledge base updates

The KB is the markdown in `deploy/helm/helpdesk/kb/*.md` (and identical `assistant/src/main/resources/kb`
for the image; `check.sh` fails when they differ), or per environment `assistant.kb.files` in the
values. Edit, run `deploy/helm/check.sh`, release. The ConfigMap's checksum is on the assistant pod
template, so the pods roll and re-index (embedding at start, up to about 3 minutes; the startup probe
allows it). The chart refuses a KB above `assistant.kb.maxBytes` (256 KiB) and the assistant logs a WARN
above `KB_MAX_CHUNKS_WARN` chunks: that is the signal to move to a vector database. Run the eval after
a KB change: some questions assert facts from it.

## 10. Common problems

| Symptom | Likely cause |
|---|---|
| Pod `CreateContainerConfigError` | A Secret key is missing: the ExternalSecret has not synced (`kubectl get externalsecret`) or the store entry lacks a property. |
| Java server `CrashLoopBackOff`, log "prod profile is missing required configuration" | The message lists the variables: the chart sets them all (`check.sh` verifies it), so a store property (`migration-username` and so on) is missing, or the migration user equals the application user. |
| Assistant never ready, Ollama pod `Init` | The model is downloading (5 GB for the default); `kubectl logs helpdesk-ollama-0 -c pull-model`. Blocked by the registry egress policy (`networkPolicy.ollamaRegistry`) shows as a timeout. |
| `helm template`/upgrade fails with a message | A chart guard (`validate.yaml`): the message says which value to change. |
| Prometheus has no targets | `networkPolicy.monitoring.from`, the PodMonitor labels against Prometheus' selector, Prometheus watching the namespace. **(unverified)** |
| Users get 401 from the UI | oauth2-proxy or the OIDC provider; cookie secret changed; token audience (`oidc.audience`) mismatch. |
| 403 on `/ask` for a customer | The user's `customers` claim does not include it (by design). |
