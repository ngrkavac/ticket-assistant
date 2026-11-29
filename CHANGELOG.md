# Changelog

All notable changes to Resolva. The format follows [Keep a Changelog](https://keepachangelog.com/),
and releases use [Semantic Versioning](https://semver.org/). A release is a `vMAJOR.MINOR.PATCH` git
tag (see [docs/RUNBOOK.md](docs/RUNBOOK.md#release)).

How to maintain it: add a line under **Unreleased** in the pull request that makes the change. When
you tag a release, rename **Unreleased** to the version and date and start a new empty
**Unreleased** section above it.

## [Unreleased]

First production-ready version (no release has been tagged yet). The work was planned in
`PRODUCTION_READINESS_PLAN.md`; nothing below has run on a real cluster yet, see "Known limits" in
the [README](README.md).

### Added

- **Authentication and authorization:** the assistant is an OAuth2 resource server. Roles
  `helpdesk-agent`, `helpdesk-admin` and `tickets-write`, and per-user customer scoping from token
  claims. Ticket tools are scoped to the request's customer in code, and `createTicket` is only
  offered to users with `tickets-write`. oauth2-proxy and Keycloak for the UI and local development.
- **MCP:** Streamable HTTP transport (`/mcp`) with a service token per MCP server, and tolerance for
  an MCP server that is not up yet.
- **Data:** the Java ticket server stores tickets in PostgreSQL (Flyway). Request log: user subject
  and tool-call audit columns, retention purge, Testcontainers tests, Hikari and query timeouts,
  separate migration and application database users.
- **Operations:** health indicators and readiness group, JSON logs and OpenTelemetry tracing,
  business and per-server metrics, 11 Prometheus alerts and a Grafana dashboard, per-user rate
  limiting and a concurrency cap, the `prod` profile with fail-fast configuration checks, build info
  in each service.
- **Deployment:** Helm chart (`deploy/helm/helpdesk`) with security contexts, NetworkPolicies,
  Ingress with TLS, External Secrets, Ollama StatefulSet with model pull, knowledge base ConfigMap,
  CloudNativePG with backups, PodMonitors and the alert rules; image pipeline with signing and SBOM;
  release workflow (tag, images, chart, staging, production with approval).
- **Quality:** UI lint and tests, hardened CI, end-to-end smoke job, 30-question LLM eval set with
  a nightly workflow (`eval/`), k6 load test (`perf/`).
- **Configuration:** `OLLAMA_NUM_CTX` and `KB_MAX_CHUNKS_WARN` (warning when the knowledge base
  produces too many chunks).
- **Documentation:** `docs/RUNBOOK.md`, `docs/SECURITY.md` (threat model, authorization matrix, data
  inventory), `docs/DB_RESTORE.md`, an updated README and `HOW_IT_WORKS.md`.

### Changed

- The UI shows the answer to each question.
- The knowledge base can be read from a ConfigMap (`KB_LOCATION=file:/kb/*.md`); a change rolls the
  assistant pods.
- The embedding model is baked into the assistant image.
- The queue wait and `Retry-After` are configurable, the request-log executor is bounded, and an
  incoming `X-Request-Id` is accepted when it is valid.

### Fixed

- The catalog question length limit and the Dockerfile jar glob.

### Security

- Every request needs a valid access token; the customer of a request is decided by the token, not
  by the model. See [docs/SECURITY.md](docs/SECURITY.md).

### Known gaps

- Each MCP server accepts one service token, so rotating it causes a short window of 401s.
- `createTicket` does not record who created the ticket.
- The rate limit is per assistant pod.
