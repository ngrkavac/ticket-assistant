# Stream c handoff – 2026-11-29
## Done this session
- C11c [L] – `prod/c11c-ollama-kb-postgres` (from `main` at 32294eb; C11a and C11b are merged)
- Earlier, already merged: C11a (PR #57), C11b (PR #61). The plan boxes for C11b (and C11c after merge) are ticked by the main session.

## Ready to push
### `prod/c11c-ollama-kb-postgres` (base: `main`)
**PR title:** Helm: Ollama StatefulSet with model pull, KB ConfigMap with checksum roll, CloudNativePG with backups (C11c)

**PR body:**
Stream C, task C11c (T3.6, T3.7, T2.7). No contract change (K1–K9 untouched).

**T3.6 Ollama** (`templates/ollama.yaml`, `ollama.enabled`, default on)
- StatefulSet with one PVC per replica (`ollama.storage`) plus a ClusterIP Service (chats spread over replicas) and a headless governing Service; PDB. Image pinned by tag and digest (same as docker-compose), model pinned by tag (the chart refuses an untagged name or `:latest`).
- Model pull: an init container in each pod starts a temporary `ollama serve`, runs `ollama pull` unless the model is already on the PVC, then stops it. This replaces the "pull Job" of the plan on purpose: every replica has its own PVC, which one Job cannot fill. `ollama.pullModel=false` for air-gapped clusters.
- `OLLAMA_NUM_PARALLEL` = `ollama.capacity.numParallel`, `OLLAMA_KEEP_ALIVE=-1`, `OLLAMA_CONTEXT_LENGTH` = `ollama.contextLength` (8192, the explicit num_ctx), `OLLAMA_MAX_LOADED_MODELS=1`. Replicas = `ollama.capacity.replicas`, so the existing capacity guard (assistant demand <= replicas x numParallel) now checks the real thing.
- GPU: `ollama.gpu` (resource `nvidia.com/gpu`, count) plus `nodeSelector`/`tolerations` for the GPU node pool (placeholders in `values-prod.yaml`; staging runs on CPU). Same security model as the other pods: non-root 10001 (`fsGroup` owns the PVC), read-only root, `HOME=/tmp`, `OLLAMA_MODELS=/models`.
- `ollama.url` is only used with `ollama.enabled=false` (an Ollama elsewhere; `networkPolicy.ollama.to` then required).
- NetworkPolicies: Ollama accepts the assistant only; egress only to the model registry (`networkPolicy.ollamaRegistry`, public addresses on 443 by default) while `pullModel` is true. The assistant's egress to Ollama selects the in-chart pods.

**T3.7 Knowledge base** (`templates/kb-configmap.yaml`, `assistant.kb`)
- ConfigMap `<release>-kb` mounted read-only at `/kb`; the assistant gets `KB_LOCATION=file:/kb/*.md`. Content: `assistant.kb.files` (name -> text) or, when empty, the chart's `kb/*.md`. `check.sh` fails if the chart's KB differs from `assistant/src/main/resources/kb`.
- The assistant pod template carries `checksum/kb` (hash of the rendered ConfigMap), so a KB edit replaces the pods and the new KB is indexed; `check.sh` tests that.
- Size guard: the chart refuses to render above `assistant.kb.maxBytes` (256 KiB; in-memory vector store, 1 MiB ConfigMap limit) with the advice to move to pgvector; file names must end in `.md`.

**T2.7 Postgres and backups** (`postgres.mode`, `templates/postgres.yaml`, `docs/DB_RESTORE.md`)
- `external` (default, preferred): a managed service; `values-prod.yaml` uses it (placeholder JDBC hosts, NetworkPolicy `ipBlock` placeholders). Backups, PITR and failover are the provider's.
- `cloudnativepg` (`values-staging.yaml`): two CloudNativePG `Cluster`s (`tickets-db`, `request-log-db`), database and owner bootstrapped from the existing Secrets (ExternalSecrets now gives them `type: kubernetes.io/basic-auth`; keys must be `username`/`password`, guarded). JDBC URLs point at `<name>-rw`. Continuous WAL archiving and a daily `ScheduledBackup` to S3-compatible storage (barman, retention 30d, 7d in staging); credentials from the new store entry `<prefix>/postgres-backup` (ExternalSecret). WAL on its own volume; one pod per node (preferred anti-affinity).
- Restore: `postgres.cloudnativepg.recovery` (optional `targetTime` for PITR) plus `backup.serverNameSuffix` (the new cluster must archive under a new name). The drill is documented in `docs/DB_RESTORE.md`.
- NetworkPolicies for the database pods (selected by `cnpg.io/cluster`, because the operator sets `app.kubernetes.io/name` itself): default deny, DNS, ingress from the one client, replicas, the operator (`networkPolicy.cnpgOperator`) and monitoring (9187); egress to replicas, the API server (`networkPolicy.kubeApi.to`, required, per cluster) and the object store (`networkPolicy.postgres.backup`). The placeholder `tickets-db`/`request-log-db` selectors in the env files are gone.

**CI** (`deploy/helm/check.sh`): 9 more guard cases (untagged model, no registry destination, external Ollama without URL, KB over size, KB file not `.md`, bad Postgres mode, no API server address, backups without destination, restore without a new archive name), KB equality and checksum tests, and extra renders through kubeconform: prod with `cloudnativepg`, restore with `targetTime`, external Ollama, no model pull and image KB. Staging now renders 47 resources, prod 39.

**Verified locally**
- `deploy/helm/check.sh` (helm 3.17.3, kubeconform 0.7.0 via Docker, as in CI): lint clean; staging 47/47, prod 39/39 and all variants valid (the CNPG `Cluster`/`ScheduledBackup` and ExternalSecret CRDs are validated against the community catalog, none skipped); all 17 guards refuse as expected.
- Ran the pinned Ollama image read-only, as 10001:10001, all capabilities dropped, tmpfs `/tmp` (exec) and `/models`: the init script's temporary server starts, pulls a tiny model (`all-minilm:22m`) and a second run finds it already present.
- Not verified: no real cluster, so the Ollama pod with a GPU and the real 8B model, the ConfigMap mount with `file:/kb/*.md` (ConfigMap files are symlinks into `..data`; the assistant's glob should follow them but has not been tried), the CloudNativePG clusters, backups and the restore drill, and the NetworkPolicies have not run. Run the restore drill once in staging.

**Needs from other streams / notes**
- Stream A (`assistant/**`): the "warn if more than N chunks" part of T3.7 belongs in `KnowledgeBaseIndexer` (log a WARN above a configurable chunk count, `helpdesk.kb.max-chunks-warn`). The chart guard covers the ConfigMap side only. Optionally expose `OLLAMA_NUM_CTX` as `spring.ai.ollama.chat.options.num-ctx`; the server-side `OLLAMA_CONTEXT_LENGTH` is the default for every request meanwhile.
- Prometheus (A19): the CloudNativePG pods expose metrics on 9187; set `networkPolicy.monitoring.from` to let the monitoring namespace in. Pin `postgres.cloudnativepg.imageName` by digest (Renovate) before production.
- Operators need the CloudNativePG operator (namespace `cnpg-system`) only for `postgres.mode=cloudnativepg`, and a GPU node pool with the NVIDIA device plugin for `ollama.gpu`.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
C13 – dependencies satisfied: partly. C11a, C11b and C11c are done (C11c on its branch: merge it first). The nightly eval part needs A20. C14 (RUNBOOK, SECURITY) is better after C11 and A19; C15 is last.

## Blocked on
nothing for the release-workflow part of C13; the nightly eval workflow needs A20.

## Notes for the next session
- **Chart layout:** `deploy/helm/helpdesk/` (components, `ollama.yaml`, `postgres.yaml`, `kb-configmap.yaml`, `serviceaccounts.yaml`, `networkpolicies.yaml`, `ingress.yaml`, `externalsecrets.yaml`, `_helpers.tpl`, `validate.yaml`), `kb/` (demo KB, must equal the image's), `deploy/helm/check.sh`, `.github/workflows/helm.yml`. Run the check locally without installing tools:
  `cd deploy/helm && HELM="docker run --rm -i -v $PWD:/w -w /w alpine/helm:3.17.3" KUBECONFORM="docker run --rm -i ghcr.io/yannh/kubeconform:v0.7.0" ./check.sh`
  Each new `fail`/`required` needs a guard case in `check.sh`. `values-staging.yaml` uses `cloudnativepg`, `values-prod.yaml` uses `external`.
- **C13 (release workflow)** should `helm upgrade` with `--set global.imageTag=...` and per-environment values; secrets come from ExternalSecrets, so the workflow needs no credentials for them. The chart's `version`/`appVersion` are set from the tag.
- **C14 runbook** should link `docs/DB_RESTORE.md`, and cover: model upgrade (change `ollama.model`, a rollout re-runs the init pull; eval gate first), KB update (`assistant.kb.files` or `kb/*.md`, the checksum rolls the pods), the drill results, and the Ollama capacity rule.
- **Docker gotchas:** `docker run --tmpfs` is `noexec` by default; use `--tmpfs /tmp:mode=1777,exec` for local read-only tests. The worktree guard rejects compound Bash commands (`cd && ...` with heredocs); use the Write/Edit tools and keep Bash commands simple. macOS `sed -i` needs a suffix argument: prefer Edit.
- **C15 (README/HOW_IT_WORKS), collected from merged PRs:**
  - `/sse` became `/mcp`: the curl and MCP Inspector examples change to `http://localhost:8081/mcp` and `http://localhost:8082/mcp`.
  - The Rust server is a legacy SSE reference (D2): not deployed, and only usable with SSE clients and the contract tests.
  - Document `OLLAMA_NUM_PREDICT` (default 1024; -1 = no cap).
  - The `Customer:` line, and the model calling `listCustomers` (A8).
  - `createTicket` needs the `tickets-write` role (A9).
  - The assistant starts without the MCP servers (lazy start, reconnects by itself, A15).
  - The Helm chart (`deploy/helm/helpdesk`, `check.sh`), its security model (NetworkPolicies, External Secrets, Ingress), the UI security headers/CSP, and the stateful parts (Ollama StatefulSet, KB ConfigMap, Postgres modes and `docs/DB_RESTORE.md`).
- **Optional compose follow-ups:** drop the assistant's `depends_on: request-log-mcp-server` (lazy MCP start, A15). The E2E smoke could set `OLLAMA_NUM_PREDICT=256` for the assistant.
- Docker images `alpine/helm:3.17.3`, `ghcr.io/yannh/kubeconform:v0.7.0`, `rhysd/actionlint:1.7.7` and the pinned `ollama/ollama:0.40.18` are pulled locally.
