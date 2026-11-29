# Stream a handoff – 2026-11-29
## Done this session
- A18 – `prod/a18-prod-profile-failfast` (base `main` 32294eb), commit `659505a`
- A19 – `prod/a19-alerts-dashboard` (base `main` 32294eb; independent of A18, no shared files except this handoff), one commit + this handoff commit

## Ready to push
### `prod/a18-prod-profile-failfast` (base: `main`)
**PR title:** Assistant: prod profile fails fast on missing required settings (A18)

**PR body:**
Stream A, task A18 (T5.8).

- New `ProdConfigGuard` (`@Profile("prod")`, a `BeanFactoryPostProcessor`, same pattern as the two Java servers' guards from B12). Startup fails before the security config, MCP clients or model are built, with one `IllegalStateException` listing every problem: `OIDC_ISSUER_URI` (absolute http(s) URL), `OIDC_AUDIENCE`, `OLLAMA_URL`, `TICKETS_MCP_URL`, `TICKETS_MCP_TOKEN` and, unless `REQUEST_LOG_ENABLED=false`, `REQUEST_LOG_MCP_URL` and `REQUEST_LOG_MCP_TOKEN` (K5/K8). `prod` together with `local` (no authentication) is refused.
- The three URLs are checked on the environment variables themselves, because `application.properties` defaults them to localhost (right for development, a silent misconfiguration in a cluster). The messages name variables only and never echo a value (also not credentials inside a URL).
- `application-prod.properties` documents the list (the logging line from A17 is kept).
- Tests: `ProdConfigGuardTests` (complete config passes, full list in one message, request log optional when disabled, URL shape, `local` rejected, no secrets in the message, and a real `SpringApplication` start with profile `prod` that fails with the list; skipped if one of the variables is set in the environment). Coverage gate met.

**README needs:**
- Required variables for `SPRING_PROFILES_ACTIVE=prod` (list above); startup fails with a list of what is missing.

**Needs from stream C:**
- Helm assistant Deployment must provide all the variables above (OIDC_ISSUER_URI, OIDC_AUDIENCE, OLLAMA_URL, TICKETS_MCP_URL, TICKETS_MCP_TOKEN, REQUEST_LOG_MCP_URL, REQUEST_LOG_MCP_TOKEN) when `SPRING_PROFILES_ACTIVE=prod`; `validate.yaml` can check the same names.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

### `prod/a19-alerts-dashboard` (base: `main`)
**PR title:** Observability: PrometheusRule alerts and Grafana dashboard (A19)

**PR body:**
Stream A, task A19 (T4.5). Files only in `deploy/observability/`.

- `prometheusrule.yaml` (Prometheus Operator `PrometheusRule`, 11 alerts): `HelpdeskHigh5xxRate` (> 2 %, traffic floor), `AssistantReadinessFlapping` and `AssistantNotReady` (kube-state-metrics), `AssistantAskLatencyHigh` (p95 > 30 s), `AssistantAsksRejected` (429, by reason busy/rate_limit), `AssistantToolDenialsSpike` (possible injection), `AssistantToolErrors`, `RequestLogWritesLost` (dropped or failed), `DatabaseConnectionPoolSaturated` (> 85 %) and `DatabaseConnectionsPending` (Hikari of the ticket and request-log servers; the Postgres connection saturation of T4.5), `RequestLogPurgeStalled` (no metrics from the request-log server). Rules select by the `application` tag (K9/B11), not by scrape job names.
- `grafana-dashboard.json` (import in Grafana, Prometheus data source picked by a variable): /ask rate and p50/p95/p99, 429s by reason, tool calls and denials, request-log writes and purged rows, 5xx ratio and p95 per service, MCP server 5xx, Hikari usage/pending/acquire time, heap, pods ready and restarts.
- Not run against a live Prometheus (no `promtool` here): YAML parses, expressions were checked by hand against the metric names in K9 and the code. Please run `promtool check rules` (extract `.spec`) or apply to staging.
- Set `metadata.labels` (default `release: kube-prometheus-stack`) to what your Prometheus' `ruleSelector` matches.

**Needs from stream C:**
- `networkPolicy.monitoring.from` is empty by default (C11b), so Prometheus cannot scrape the assistant (9090) or the MCP servers (8081/8082) until it is set, e.g. `[{namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: monitoring}}}]` in values-staging/prod. Without it every alert here stays silent (`RequestLogPurgeStalled` fires).
- Optionally ship `deploy/observability/prometheusrule.yaml` in the release (C13) or a ServiceMonitor/PodMonitor set for the three services; none exists in the chart yet.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
A20 (T6.6, LLM eval set `eval/questions.yaml`, runner, `eval/README.md`) – dependencies satisfied: yes. Branch from `main`. C13 adds the nightly eval workflow afterwards.

## Blocked on
nothing

## Notes for the next session
- `ProdConfigGuard` reads `OLLAMA_URL`, `TICKETS_MCP_URL`, `REQUEST_LOG_MCP_URL` as environment properties (raw env var names), the rest via the resolved Spring properties.
- The guard test that starts the full app in profile `prod` switches the logging system to ECS for later tests in the same JVM (JSON test logs); harmless.
- The dashboard JSON was generated by a throwaway script (not committed); edit the JSON directly or re-import after changes in Grafana.
- The worktree sandbox rejects compound shell commands (heredoc + other commands): use Write/Edit, run each command on its own. Grep tool is unavailable; use `grep` via Bash.
- `./mvnw com.spotify.fmt:fmt-maven-plugin:format -pl assistant`, then `./mvnw -pl assistant -am verify`: green after A18.
