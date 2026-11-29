# Stream C handoff – 2026-11-29
## Done this session
- C15 (T7.3) – `prod/c15-readme-final` (base `main` at d7c0995; C13 and C14 are merged). This was the last task of the plan.

## Ready to push
### `prod/c15-readme-final` (base: `main`)
**PR title:** README and HOW_IT_WORKS.md brought in line with the production setup (C15)

**PR body:**
Stream C, task C15 (T7.3). Documentation only (`README.md`, `HOW_IT_WORKS.md`, two sentences in `docs/SECURITY.md`); no code, chart or workflow change. Every claim was checked against the code, properties, compose file, chart values and workflows. The README had drifted well beyond the "no TLS" line.

README:
- Module table: Streamable HTTP at `/mcp` (Rust is the legacy SSE reference), Java is the production ticket server and stores tickets in PostgreSQL, request-log server is PostgreSQL (H2 only in `local`), plus `ui`, chart, `eval/`, `perf/`, `docs/`.
- Run/Try it: the Java servers need `SPRING_PROFILES_ACTIVE=local` (they refuse to start without a database URL), `customer` is **required** in `/ask`, MCP connections are lazy, what `local` does and does not do.
- Corrected stale statements: `/sse` to `/mcp` (with the service token), the model does not get a `Customer:` line (it is in the system prompt and enforced in code), `customer` is not optional, tickets are no longer in-memory for Java, the UI shows answers, `createTicket` needs `tickets-write`, compose tokens are now checked, the `rust` profile cannot work with the assistant.
- API table with the role and customer each endpoint needs.
- Request log: tool-call audit and user subject, bounded write queue and the `dropped` metric, **retention** (`REQUEST_LOG_RETENTION`, daily purge, ShedLock, what is not purged), `KB_MAX_CHUNKS_WARN`.
- "Production notes" rewritten: authentication, authorization and tenancy (roles, `customers` claim, per-call tool scoping), write gating, MCP service auth, rate limiting, resilience, observability (JSON logs, tracing, metrics, 11 alerts, dashboard), data (migration vs application DB user), `prod` profile and `ProdConfigGuard`, packaging and supply chain, embeddings. New **Configuration reference** (all env vars incl. `OLLAMA_NUM_CTX`, `OLLAMA_NUM_PREDICT`, `KB_MAX_CHUNKS_WARN`).
- New sections **Kubernetes (Helm chart)**, **Releases** (tag, verify, images, chart, staging, production approval; links to `docs/RUNBOOK.md` and `docs/SECURITY.md`) and **Testing** (Java, UI, Python, Rust, contract, e2e, Helm, `eval/`, `perf/`).
- **Known limits** replaced: the old line (no TLS, rate limiting or retention) was outdated; the new list is what is actually still limited, and says what is unverified.

HOW_IT_WORKS.md: Streamable HTTP stateless transport and service auth, lazy client and `McpClientSupervisor`, per-request `ModelTools`/`CustomerScopedToolCallback`, `listCustomers` is called from code and never offered to the model, Java tickets in PostgreSQL, Rust legacy, request-log columns (`user_subject`, `tool_calls`), retention, a new "Who may ask what" section, corrected tutorial (customer in every request, `.mcp.json` tokens, 403/429 rows).

`docs/SECURITY.md`: the request log stores the raw JWT `sub`, not a hash (only application logs hash it); two sentences corrected.

**Verified:** all relative links and anchors in README, HOW_IT_WORKS and `docs/`, `eval/`, `perf/` and the two ticket-server READMEs resolve (a throwaway script); every repo path named in backticks exists. Statements checked by reading `application*.properties`, `SecurityConfig`, controllers, `ChatConfig`, `AssistantService`, `ProdConfigGuard` (three modules), compose, `values*.yaml`, `validate.yaml`, the workflows and the migrations. **Not verified:** nothing was run (no build, no cluster); everything cluster-dependent is marked unverified in the text.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
none. C15 was the last task of the plan. What is left is the main session's housekeeping and the real-world verification below.

## Blocked on
nothing

## Notes for the next session
**Main session housekeeping:** after the merge tick C13, C14 and C15 in `PRODUCTION_READINESS_PLAN.md` (one commit, the plan's own rule). The T-numbered phase checkboxes (T0.1 to T7.3) in the plan are all still unticked even though their stream tasks are done; tick or drop them in the same commit.

**Final readiness gap list (open or unverified across the whole plan):**
1. **Nothing has run on a real cluster.** Unverified: the Helm chart install, ExternalSecrets, NetworkPolicies on a real CNI (including the Prometheus scrape path and the port-forward used by the nightly eval and k6), Ingress/TLS/cert-manager, CloudNativePG (managed roles, owner secret, backups, restore drill in `docs/DB_RESTORE.md`), PodMonitor labels against the real Prometheus selector, the Prometheus rules and the Grafana dashboard against real data, the Ollama StatefulSet and GPU scheduling. Every such step in `docs/RUNBOOK.md` and `docs/SECURITY.md` is marked "(unverified)".
2. **No workflow has been run end to end:** `release.yml`/`deploy.yml` (the cosign identity regex assumes called workflows show as `images.yml` or `release.yml` at `refs/tags/v<version>`; the `REVISION` Docker build arg was not built), `nightly-eval.yml`. GitHub settings still to do by hand: environments `staging` and `production` (secrets, variables, required reviewers on production), branch protection.
3. **LLM quality never measured:** the 30 eval questions (A20) have never run against a real model and may need assertion wording fixes; Ollama capacity (`maxConcurrentRequests`, HPA, `numParallel`, GPU sizing) is a starting point until the k6 run (B13, `perf/`) is done on staging and the results are written into the values files.
4. **Staging prerequisites not created:** a staging-only OIDC client for the password grant (eval and k6) with tokens that live long enough for an eval run, `load-NN` users, the demo seed in the staging ticket DB, store entries including `migration-username/-password`, real hostnames/issuer/DB addresses in `values-*.yaml` (all placeholders today).
5. **Open design gaps (documented, not fixed):** the MCP servers accept exactly one service token each, so rotation has a gap (stream B could accept a comma-separated list); the ticket servers trust the assistant completely (no per-user authz there); `createTicket` records no creator; rate limit is per pod; no encryption-at-rest configuration; no CHANGELOG (T6.7 lists one; none exists); `docs/SECURITY.md` has no table named "authz matrix" or "data inventory" as T7.2 words it (roles and data protection are covered in prose).
6. **Plan text drift:** the plan body still describes Streamable HTTP etc. as future work; fine as history, but the README is now the source of truth for current behaviour.
7. Dependency on the Rust server: decision D2 (legacy, SSE, not deployed) is documented in README and its own README; no work open.

**Useful:** `deploy/helm/check.sh` (Docker command in the earlier handoff: `cd deploy/helm && HELM="docker run --rm -i -v $PWD:/w -w /w alpine/helm:3.17.3" KUBECONFORM="docker run --rm -i ghcr.io/yannh/kubeconform:v0.7.0" ./check.sh`). `deploy/helm/helpdesk/alerts/prometheusrule.yaml` is a copy of `deploy/observability/prometheusrule.yaml` (check.sh fails if they differ).

SESSION LIMIT REACHED – start a fresh session for stream c
