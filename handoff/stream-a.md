# Stream a handoff – 2026-11-29
## Done this session
- A13 – `prod/a13-health-indicators` (base `main` cb4e4b8), commit `44a309e`
- A17 – `prod/a17-observability` (base `prod/a13-health-indicators`), one commit + this handoff commit

## Ready to push
### `prod/a13-health-indicators` (base: `main`)
**PR title:** Assistant: health indicators ticketsMcp, requestLogMcp, ollama and readiness group (A13)

**PR body:**
Stream A, task A13 (T3.3).

- New `HealthConfig` with three `HealthIndicator`s: `ticketsMcp` and `requestLogMcp` (`McpSyncClient.ping()`, repeated once if the server lost the MCP session, via `McpClientSupervisor`) and `ollama` (`GET <spring.ai.ollama.base-url>/api/tags`; up only if the configured chat model is listed, `llama3.1` matches `llama3.1:latest`).
- `CachedHealthIndicator` wraps each probe: 2 s timeout, result (also a failure) cached 10 s, so frequent probes cause at most one call per 10 s and a hanging server cannot hang `/actuator/health`. Only the exception class is reported, not its message.
- Readiness group = `readinessState, knowledgeBase, ticketsMcp, ollama`. The request log is deliberately not in readiness (logging is best effort); `requestLogMcp` is in `/actuator/health` for alerting (status UNKNOWN when `REQUEST_LOG_ENABLED=false`). Details stay hidden (`show-details=never`).
- With lazy MCP init (A15) the first ping opens the session, so readiness turns UP as soon as the ticket server is reachable, without a user request.
- Tests: `CachedHealthIndicatorTests`, `HealthConfigTests` (in-process MCP server: up, down, wrong token, restart-free recovery; fake Ollama: model present/missing/HTTP 500/garbage/no server; bean wiring from properties), `ActuatorSecurityTests` (readiness 503 without the dependencies, liveness 200). 322 tests, coverage gate met.

**README needs:**
- Readiness (`/actuator/health/readiness` on the management port) needs the ticket MCP server and Ollama with the model pulled; the request-log server is only in `/actuator/health` (component `requestLogMcp`).

**Needs from stream C:**
- Helm/compose: the assistant's readiness probe now depends on Ollama having the model (T3.6 pre-pull Job) and on the ticket server being up. Use a generous `startupProbe`/`initialDelay`; liveness is unchanged.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

### `prod/a17-observability` (base: `prod/a13-health-indicators`)
**Branched from `prod/a13-health-indicators` (A13), merge after it** (both edit `application.properties`; after A13 is merged GitHub retargets this PR to `main`).

**PR title:** Assistant: JSON logs in prod, OpenTelemetry tracing and business metrics (A17)

**PR body:**
Stream A, task A17 (T4.1, T4.2, T4.4).

- **Logs (T4.1):** new `application-prod.properties` with `logging.structured.format.console=ecs` (JSON, one object per line; MDC fields `requestId`, `traceId`, `spanId` and, during an ask, `customer` and `sub` = first 12 hex chars of the SHA-256 of the JWT subject). No question or answer text is logged. A18 extends this file with the fail-fast checks.
- **Tracing (T4.2):** `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp` (versions from the Boot BOM). `management.tracing.sampling.probability=${TRACING_SAMPLING_PROBABILITY:0.1}`. `OtlpTracingConfig` (same as stream B's servers): OTLP export only when `OTEL_EXPORTER_OTLP_ENDPOINT` (collector base URL) is set. Incoming `traceparent` is continued; Spring AI chat/tool observations become spans.
- **traceparent to the MCP servers:** the MCP client does not send it, so `McpTracePropagation` wraps the service-token customizer (the MCP auto-configuration takes one customizer) and injects the current span's `traceparent`. Test against a real MCP transport: `initialize` and `tools/list`/`tools/call` made on the request thread carry the trace; the `initialized` notification and the GET event stream are sent from SDK threads and carry none (they are session setup, not part of a tool call).
- **Metrics (T4.4, K9):** `helpdesk_ask_seconds{outcome=ok|error}` (timer with histogram buckets; only asks that reached the model), `helpdesk_tool_calls_total{tool,outcome=success|error|denied}` (new), `helpdesk_ask_rejected_total{reason=busy}` for the concurrency limit (next to A11's `reason=rate_limit`), `helpdesk_tool_denied_total{tool}` (existing). `http_server_requests_seconds` has histogram buckets; every series gets `application=assistant`. Spring AI's `gen_ai_client_*` metrics come from its default observations (no switch needed).
- Tests: `AssistantServiceTests` (timer by outcome, busy counter, MDC set only during the ask and hashed), `CustomerScopedToolCallbackTests` (calls by outcome), `McpTracePropagationTests`, `OtlpTracingConfigTests`. 333 tests, coverage gate met.

**README needs:**
- `TRACING_SAMPLING_PROBABILITY` (default 0.1) and `OTEL_EXPORTER_OTLP_ENDPOINT` (blank = no export) for the assistant; `SPRING_PROFILES_ACTIVE=prod` gives JSON logs.
- Metric list above (K9) for the alerts.

**Needs from stream C:**
- Helm: set `SPRING_PROFILES_ACTIVE=prod`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `TRACING_SAMPLING_PROBABILITY` on the assistant (K8). Nothing else.
- B13/k6: asks rejected as busy are now visible as `helpdesk_ask_rejected_total{reason="busy"}`.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
A18 (T5.8, `application-prod.properties` fail-fast validation) – dependencies satisfied: yes. Branch from `prod/a17-observability` (it created `application-prod.properties`) unless A17 is merged by then. Then A19 (needs B11, merged), A20.

## Blocked on
nothing

## Notes for the next session
- `assistant/src/main/resources/application-prod.properties` now exists (A17, only the ECS logging line). A18 must add to it, not replace it. If A17 is unmerged, branch A18 from `prod/a17-observability`.
- `AssistantService` constructor now takes a `MeterRegistry` (last parameter). `HelpdeskProperties` still has 11 components (A11 added `rateLimit`).
- `CustomerScopedToolCallback.record` counts `helpdesk_tool_calls_total` on every outcome, including denied (which also counts `helpdesk_tool_denied_total`).
- Health: `HealthConfig` beans are named `ticketsMcp`, `requestLogMcp`, `ollama`; `ActuatorSecurityTests` contexts have none of them up, so a test that expects readiness UP must provide fakes.
- `TestMcpServer` now also records `traceparents` and `methods` per request.
- Context propagation (`spring.reactor.context-propagation=auto`) made no difference for the MCP calls, so it is not set.
- The worktree sandbox rejects long compound shell commands (heredoc + other commands): use Write/Edit, and run each command on its own.
- `./mvnw com.spotify.fmt:fmt-maven-plugin:format -pl assistant`, then `./mvnw -pl assistant -am verify`: 333 tests, green.
