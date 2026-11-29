# Helpdesk Assistant

Small Spring Boot + Spring AI project to try **MCP** and **RAG** with a practical use case:
an IT helpdesk assistant.

| Module | Role |
|---|---|
| `ticket-mcp-server-java` / `-python` / `-rust` (port 8081) | **MCP server** exposing per-customer ticket tools `listCustomers`, `getTicket`, `listOpenTickets`, `listTickets` and `createTicket` (demo tickets for acme, globex and initech) over Streamable HTTP at `/mcp` (Rust: legacy SSE). Three implementations of the same contract; **Java is the production one** and stores tickets in PostgreSQL, Python and Rust keep them in memory (see [Ticket server implementations](#ticket-server-implementations)) |
| `request-log-mcp-server` (port 8082) | **MCP server** (Streamable HTTP at `/mcp`) backed by PostgreSQL (in-memory H2 only in the `local` profile) that stores every `/ask` request and purges old rows. Tools: `logRequest`, `getRequest`, `listRecentRequests`, plus `listQuestions` / `addQuestion` for the UI's question list |
| `assistant` (port 8080) | OAuth2 resource server, **MCP client** and **RAG**: validates the user's JWT, limits every ticket tool call to the customers in the token, embeds the markdown KB (`assistant/src/main/resources/kb`) locally (ONNX, no API key) into an in-memory `SimpleVectorStore`; a self-hosted Ollama model (llama3.1, free) answers via `QuestionAnswerAdvisor` and can call the ticket tools |
| `ui` | React + Vite single page, served by nginx behind oauth2-proxy (OIDC sign-in) |
| `deploy/helm/helpdesk` | Helm chart for Kubernetes (all services, Ollama, optional CloudNativePG, NetworkPolicies, Ingress with TLS, ExternalSecrets, PodMonitors and alerts) |
| `eval/`, `perf/` | LLM quality regression set (30 golden questions) and k6 load test |
| `docs/` | [RUNBOOK.md](docs/RUNBOOK.md) (operations), [SECURITY.md](docs/SECURITY.md) (threat model), [DB_RESTORE.md](docs/DB_RESTORE.md) (backups, restore drill) |

Stack: Java 21, Spring Boot 3.5, Spring AI 1.1.8, Maven, Ollama (no paid API). The alternative ticket servers use Python 3.12 + the MCP Python SDK (uv) and Rust + axum (cargo). How the pieces work together is in [HOW_IT_WORKS.md](HOW_IT_WORKS.md). The production-readiness work (what was changed and why) is in [PRODUCTION_READINESS_PLAN.md](PRODUCTION_READINESS_PLAN.md).

## Run

```bash
brew install ollama && ollama serve &   # or install the Ollama app
ollama pull llama3.1                      # ~5 GB, supports tool calling
SPRING_PROFILES_ACTIVE=local ./mvnw -q -pl ticket-mcp-server-java spring-boot:run # terminal 1 (or the Python server, see below); in-memory H2 with demo tickets
SPRING_PROFILES_ACTIVE=local ./mvnw -q -pl request-log-mcp-server spring-boot:run # terminal 2; in-memory H2 (or point REQUEST_LOG_DB_URL at PostgreSQL)
SPRING_PROFILES_ACTIVE=local ./mvnw -q -pl assistant spring-boot:run   # terminal 3 (first start downloads the embedding model)
```

The `local` profile is for development only. On the MCP servers it selects in-memory H2 (the ticket server also loads the demo customers and tickets); without it both servers refuse to start unless a PostgreSQL URL is given. A blank `MCP_SERVICE_TOKEN` switches the servers' token check off with a warning (startup fails in the `prod` profile instead). On the assistant it skips the token check (optionally guarded by `HELPDESK_API_KEY`, sent as `X-API-Key`; with a blank key the API is open and every caller has every role). `HELPDESK_API_KEY` has no effect in any other profile. Without `local` the assistant needs `OIDC_ISSUER_URI` and a bearer token on every request; see "Local sign-in (Keycloak)" below. The MCP connections are opened on first use, so the start order does not matter.

## Try it

```bash
# Local profile (see above); drop the X-API-Key header if HELPDESK_API_KEY is not set.
# Against compose, send "Authorization: Bearer $TOKEN" instead (see "Local sign-in (Keycloak)").
# "customer" is required: the question is always asked for one customer.
# RAG only (answer comes from KB)
curl -s localhost:8080/ask -H "X-API-Key: $HELPDESK_API_KEY" -H 'Content-Type: application/json' -d '{"question":"My VPN keeps dropping, what should I try?","customer":"acme"}'
# MCP only (live ticket data)
curl -s localhost:8080/ask -H "X-API-Key: $HELPDESK_API_KEY" -H 'Content-Type: application/json' -d '{"question":"What is the status of ticket T-1003?","customer":"globex"}'
# Both: RAG + MCP
curl -s localhost:8080/ask -H "X-API-Key: $HELPDESK_API_KEY" -H 'Content-Type: application/json' -d '{"question":"What open tickets do we have, and how do I fix the first one?","customer":"acme"}'
```

## Ticket server implementations

The ticket MCP server exists in three languages. Each one is its own module with its own build tool and Dockerfile. They have the same wire contract (server name `ticket-server`, tool names and schemas, compact JSON results, identical error texts, `/actuator/health/readiness`) and all listen on port 8081. Java and Python serve **Streamable HTTP** at `/mcp` (stateless: no session, so any replica can answer any request) and the assistant uses either; **Rust is a legacy SSE reference** (`GET /sse`) that the assistant cannot talk to (decision D2). Only the Java server is deployed: the chart can also run the Python one for a demo (one replica, in-memory tickets), never the Rust one. All three check `Authorization: Bearer <MCP_SERVICE_TOKEN>` on every MCP request when the variable is set, and refuse an `Origin` header that is not in `MCP_ALLOWED_ORIGINS` (empty by default).

| Module | Stack | Run locally | Test |
|---|---|---|---|
| `ticket-mcp-server-java` (**production**) | Spring AI (`@Tool` methods), Maven, PostgreSQL + Flyway | `SPRING_PROFILES_ACTIVE=local ./mvnw -q -pl ticket-mcp-server-java spring-boot:run` | `./mvnw -pl ticket-mcp-server-java verify` |
| `ticket-mcp-server-python` (reference) | MCP Python SDK (low-level server) + Starlette/uvicorn, uv | `cd ticket-mcp-server-python && uv run ticket-server` | `uv run ruff check . && uv run ruff format --check . && uv run pytest` |
| `ticket-mcp-server-rust` (**legacy**, SSE reference only, never deployed; see its [README](ticket-mcp-server-rust/README.md)) | axum + tokio, hand-written SSE transport, cargo | `cd ticket-mcp-server-rust && cargo run` | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test` |

`ticket-mcp-contract-tests/` is a black-box test suite that every implementation must pass (see its [README](ticket-mcp-contract-tests/README.md)). It connects the way the assistant does: Streamable HTTP by default, `TICKETS_MCP_TRANSPORT=sse` for the Rust server. Start any implementation on :8081, then run:

```bash
cd ticket-mcp-contract-tests && TICKETS_MCP_URL=http://localhost:8081 uv run pytest
# Rust: ... TICKETS_MCP_TRANSPORT=sse uv run pytest ; with a service token on the server: add MCP_SERVICE_TOKEN=<token>
```

### Tools

Tickets are stored per customer (customer name -> tickets). Customer names are matched case-insensitively after trimming. Ticket ids (`T-1001`, ...) are unique across all customers, but a ticket is only visible through its own customer.

| Tool | Arguments | Result |
|---|---|---|
| `listCustomers` | none | known customer names, sorted |
| `getTicket` | `customer`, `id` | the ticket; `Ticket <id> not found` if that customer has no such ticket (also when another customer owns it) |
| `listOpenTickets` | `customer` | the customer's OPEN and IN_PROGRESS tickets, by id |
| `listTickets` | `customer`, optional `status` (`OPEN`, `IN_PROGRESS`, `RESOLVED`) | all of the customer's tickets, optionally filtered |
| `createTicket` | `customer`, `subject` (max 200 characters), `priority` (`LOW`, `MEDIUM`, `HIGH`) | the new OPEN ticket; the server assigns the next id. Only known customers. Stored in PostgreSQL by the Java server (kept across restarts); lost on restart with the Python and Rust servers and with the Java server's in-memory `local` database |

The demo data is 10 tickets (T-1001..T-1010) for acme, globex and initech. The Java server loads it only in the `local` profile (and compose); the `prod` profile starts empty and customers are added by an operator. Through the assistant, `createTicket` is offered to the model only for users with the `tickets-write` role (see "Production notes"). It is denied for Claude Code in `.claude/settings.json`, so developers get read-only access like the request log.

The expected values come from the original Java server. They include its Java-specific details: `String.trim()` and `isBlank()` semantics, the ASCII-only `\d`, the coercion of JSON numbers and booleans to strings, and a JSON-RPC error for an unknown tool. The Python and Rust code copies these on purpose. CI builds each image, starts it, and runs this suite against it.

The Python and Rust servers read `PORT` (default `8081`) and `HOST` (default `0.0.0.0`).

## Web UI (`ui/`)

Minimal React + TypeScript (Vite) page, built from the Figma frame in `FIGMA_IMPLEMENTATION_PLAN.md` and extended in `CUSTOMER_QUESTIONS_UI_PLAN.md`:

- **Customer** dropdown, filled from `GET /customers` (the ticket server's customers that the signed-in user's token allows). Every question is asked for this customer.
- **Questions** checklist, loaded from the request-log database (`GET /questions`). Tick one or more and press **Add**: they are asked one after another, and each answer is shown in the **Answers** list with its state (waiting, asking, answered, failed).
- **New question**: type a question and press **Add to list**. It is stored in the database (`POST /questions`, admins only), so every browser sees it, and it is ticked, ready to ask.
- **History** (switchable) shows the last 5 requests for the selected customer (`GET /requests?customer=…&limit=5`): question and status, not the answer.

```bash
cd ui && npm install
npm run dev                          # http://localhost:5173, against an assistant in the `local` profile
npm run lint && npm test && npm run build   # ESLint, Vitest + Testing Library, type check and build (CI job `ui`)
```

The Vite dev server proxies `/ask`, `/requests`, `/customers` and `/questions` to the assistant (`ASSISTANT_URL`, default `http://localhost:8080`). There is no sign-in there, so run the assistant with the `local` profile; if it has a `HELPDESK_API_KEY`, set the same value for `npm run dev` (shell env or `ui/.env.local`) and the proxy adds it as `X-API-Key`. Without oauth2-proxy the UI shows no user menu.

In Docker Compose the UI is behind **oauth2-proxy** on http://localhost:5173 (loopback only), and you sign in with a Keycloak demo user (see "Local sign-in (Keycloak)"). The request path (contract K2):

```
browser --cookie--> oauth2-proxy :5173 --X-Forwarded-Access-Token--> ui (nginx) --Authorization: Bearer--> assistant
```

- oauth2-proxy (`quay.io/oauth2-proxy/oauth2-proxy`) signs the user in at Keycloak (client `helpdesk-ui`, authorization code + PKCE), keeps the tokens in an encrypted session cookie (`resolva_session`), refreshes the access token before it expires (`OAUTH2_PROXY_COOKIE_REFRESH=4m`, tokens live 5 minutes) and passes it upstream. The browser never sees a token.
- `ui/Dockerfile` builds the static files and serves them with unprivileged nginx. nginx forwards `/ask`, `/requests`, `/customers` and `/questions` to `assistant:8080` with `Authorization: Bearer <access token>` (`ui/nginx.conf.template`). It always overwrites `Authorization` and drops cookies, `X-API-Key` and the `X-Forwarded-*` user headers, but it trusts the token header it receives, so the `ui` service is not published: only oauth2-proxy may reach it.
- Without a session, page loads go straight to the Keycloak login page and API calls get 401. On a 401 the UI reloads through `/oauth2/sign_in?rd=<current page>` (at most once a minute, so a token the assistant rejects cannot cause a redirect loop).
- The user menu (top right) shows the name, e-mail and roles from `/oauth2/userinfo`. **Sign out** goes to `/oauth2/sign_out`, which clears the cookie and also ends the Keycloak session (`OAUTH2_PROXY_BACKEND_LOGOUT_URL`), so the next visit asks for the password again.
- Users without `helpdesk-admin` see the "New question" form disabled, because the assistant lets only admins add catalog questions (K3).

Stop `npm run dev` first if it is running, because both use port 5173.

API endpoints of the assistant (all need a bearer token, or the `local` profile; roles and customers come from the token, see "Authorization and tenancy" under "Production notes"):

| Endpoint | Needs | Returns |
|---|---|---|
| `POST /ask` `{"question", "customer"}` | role `helpdesk-agent`; `customer` in the token (403 otherwise) | `{"answer"}`. `customer` is required and must be known to the ticket server (400 `Unknown customer` otherwise). The customer goes into the system prompt (not the user text) and, in code, limits every ticket tool call; the log stores the question as typed plus the customer. Max `helpdesk.max-question-length` (1000) characters (400). 429 with `Retry-After` for the per-user rate limit or when all LLM slots are busy |
| `GET /requests?limit=20&customer=acme` | a helpdesk role; `customer` in the token | `requestId`, `question`, `status`, `customer`, `createdAt` of the newest requests (limit 1-100) for that customer (`listRecentRequests`). Leaving `customer` out is allowed only for users with all customers (`*`). Answers and error details are not returned |
| `GET /customers` | a helpdesk role | the ticket server's customer names (`listCustomers`) filtered to the token's customers (503 if the ticket server is down) |
| `GET /questions` | a helpdesk role | `[{"id", "text"}]` from the request-log server's `listQuestions` tool |
| `POST /questions` `{"text"}` | role `helpdesk-admin` | 201 with `{"id", "text"}` (`addQuestion`). Max `helpdesk.max-catalog-question-length` (1000) characters; adding the same text again returns the existing question |

The request-log endpoints return 503 if the log server is unavailable or logging is disabled. Errors are RFC 7807 problem documents.

## Request log

After every `/ask` that reaches the model, the assistant calls the `logRequest` tool on `request-log-mcp-server` (MCP connection `requestlog`) with the request id (same as the `X-Request-Id` header), question, customer, the asking user's subject (JWT `sub`), answer, status (`SUCCESS`/`ERROR`), error class, duration and an audit of the ticket tool calls made for the request (tool, customer, outcome). The call runs in a bounded background queue (`REQUEST_LOG_WRITE_THREADS`, `REQUEST_LOG_QUEUE_CAPACITY`): if the log server is slow or down, the user still gets the answer, the assistant logs a warning (without the question text), and writes that do not fit are dropped and counted (`helpdesk_requestlog_writes_total{outcome="dropped"}`). Requests rejected before the model call (401, 400, 403, 429) are not stored. `logRequest` is idempotent per request id.

The request-log tools are filtered out of the model's tool list, so users cannot read other users' questions or write fake entries through the chat. Read the log from any MCP client (e.g. MCP Inspector against `http://localhost:8082/mcp`, sending `Authorization: Bearer <REQUEST_LOG_MCP_TOKEN>`) with `getRequest` / `listRecentRequests` / `listQuestions`, or query the `request_log` and `question_catalog` tables directly. `addQuestion` is denied for Claude Code in `.claude/settings.json`, like `logRequest`. The schema is managed by Flyway (`request-log-mcp-server/src/main/resources/db/migration`).

**Retention.** Rows of `request_log` older than `REQUEST_LOG_RETENTION` (ISO-8601 duration, default `P90D`, at least `P1D`) are deleted by a daily job at 03:17 UTC, in batches (`RetentionPurgeJob`). A database lock (ShedLock) makes it safe with several replicas, and `requestlog_purged_rows_total` counts the deleted rows. The question catalog is not purged. Questions and answers can contain personal data: choose the retention accordingly (the chart sets it with `requestLogServer.retention`, 14 days in staging, 90 in prod).

Config: `REQUEST_LOG_MCP_URL` (assistant, default `http://localhost:8082`; a base URL, the client adds `/mcp`), `REQUEST_LOG_MCP_TOKEN` (the service token the server expects, `MCP_SERVICE_TOKEN` on its side), `REQUEST_LOG_ENABLED=false` to turn logging off (the connection is lazy, so nothing is contacted; the `prod` guard then does not require the URL or token), and on the server the database variables listed under "Production notes".

Add or edit `.md` files in `kb/` to change the knowledge base (re-indexed on each start). To use files outside the jar, set `KB_LOCATION` (`helpdesk.kb.location`), e.g. `KB_LOCATION='file:/data/kb/*.md'` with a mounted volume; no rebuild needed. The chart does this with a ConfigMap (`assistant.kb`). The index is in memory: the assistant logs a WARN at startup when the KB yields more than `KB_MAX_CHUNKS_WARN` chunks (default 1000, `0` = off), a sign to move to a vector database such as pgvector.

## Code formatting

Java code follows [Google Java Style](https://google.github.io/styleguide/javaguide.html), enforced by [google-java-format](https://github.com/google/google-java-format) (version pinned in `pom.xml` as `google-java-format.version`).

- **Pre-commit hook**: enable it once per clone with `git config core.hooksPath .githooks`. It formats the staged `.java` files and re-stages them. The first run downloads the formatter jar into `.git/gjf/`. Files that have both staged and unstaged changes are refused, so unstaged work never slips into a commit. Skip it for one commit with `SKIP_GJF=1 git commit ...`.
- **Format everything by hand**: `./mvnw com.spotify.fmt:fmt-maven-plugin:format`.
- **CI**: `./mvnw verify` runs `fmt-maven-plugin:check` and fails on any unformatted file.
- **Claude Code**: the `google-java-format` skill is in `.claude/skills/`.

## Production notes

What is in place in the code and the images. The Kubernetes side is under [Kubernetes (Helm chart)](#kubernetes-helm-chart), operations in [docs/RUNBOOK.md](docs/RUNBOOK.md), the threat model in [docs/SECURITY.md](docs/SECURITY.md).

| Area | What is in place |
|---|---|
| API | `POST /ask` with bean validation, configurable max length (`helpdesk.max-question-length`, 1000), RFC 7807 errors; upstream failures return a generic 503 (no internals leaked), our own bugs a generic 500. The API sends `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`, `Referrer-Policy: no-referrer` and HSTS |
| Authentication | Every endpoint on the application port needs a bearer JWT (deny by default) from `OIDC_ISSUER_URI` with audience `OIDC_AUDIENCE` (default `helpdesk-assistant`); signature, issuer, expiry and audience are checked. `OIDC_JWK_SET_URI` optionally fetches the keys from another URL (the issuer is still checked). The assistant is stateless (no session, no CSRF cookie). The UI signs users in through oauth2-proxy (see "Web UI"). `HELPDESK_API_KEY` (`X-API-Key`) only works in the `local` profile, which the `prod` profile refuses to run with |
| Authorization and tenancy | Roles come from the `roles` claim (`OIDC_ROLES_CLAIM`): `helpdesk-agent` may ask, `helpdesk-admin` may add catalog questions, `tickets-write` may create tickets. The `customers` claim (`OIDC_CUSTOMERS_CLAIM`; `*` = all) lists the customers a user may act for: `/ask`, `/customers` and `/requests` are checked against it (403), and **every ticket tool call the model makes is scoped in code** to the request's customer (`CustomerScopedToolCallback`): a different customer is refused, logged and counted (`helpdesk_tool_denied_total`), whatever the prompt says. Dotted claim names (`realm_access.roles`) read nested claims |
| Write gating | `createTicket` is offered to the model, and accepted, only for users with `tickets-write`. It is never retried automatically, so a ticket is not created twice. The tool calls of each request (tool, customer, outcome) are stored in the request log. `created_by` is not recorded on the ticket |
| MCP service auth | The assistant sends `Authorization: Bearer <token>` to each MCP server (`TICKETS_MCP_TOKEN`, `REQUEST_LOG_MCP_TOKEN`); the servers compare it with `MCP_SERVICE_TOKEN` and answer 401 otherwise; an `Origin` header not in `MCP_ALLOWED_ORIGINS` gets 403. The MCP servers do not know the end user and trust the assistant: keep them on a private network (compose does not publish them or PostgreSQL; the chart has NetworkPolicies). `/actuator/**` on the MCP servers needs no token |
| Prompt safety | System prompt treats user/ticket text as data; ticket tool inputs are validated; authorization never depends on the model (see above). This limits the damage of an injection, it does not prevent one: see [docs/SECURITY.md](docs/SECURITY.md) |
| Resilience | Virtual threads; at most `helpdesk.max-concurrent-requests` LLM calls per pod (default 8; the chart sets 2), extra requests wait `HELPDESK_QUEUE_WAIT` (1s) and then get 429 "busy" + `Retry-After`; **per-user rate limit** on `/ask` (`RATE_LIMIT_ASKS_PER_MINUTE`, default 20 per user per minute and per pod, 0 = off; 429 with `Retry-After`); `OLLAMA_NUM_PREDICT` caps the answer length (default 1024 tokens, -1 = no cap); HTTP connect/read timeouts for the LLM (5s/120s), 20s MCP request timeout, a 60s cache of the customer list, graceful shutdown. The assistant **starts without the MCP servers**: connections open on first use, and a lost session after a server restart is re-opened and the call repeated once (reads and `logRequest` only). Readiness covers the knowledge base, the ticket server and Ollama, not the request log. LLM/MCP failures map to 503 |
| Observability | Actuator on the assistant's own management port (`9090`, not published in compose): `health` (liveness/readiness), `metrics`, `prometheus`; the MCP servers serve `/actuator/health` and `/actuator/prometheus` on their app port (8081/8082). `X-Request-Id` header and request id in every log line; incoming W3C `traceparent` is continued and passed to the MCP servers; spans go to an OTLP collector only if `OTEL_EXPORTER_OTLP_ENDPOINT` is set (sampling `TRACING_SAMPLING_PROBABILITY`, default 0.1). In the `prod` profile logs are JSON (ECS format, with `requestId`, `traceId`, `spanId`, customer and a hashed user id); question and answer text is never logged (it is stored in the request-log database). Own metrics: `helpdesk_ask_seconds`, `helpdesk_ask_rejected_total{reason}`, `helpdesk_tool_calls_total`, `helpdesk_tool_denied_total`, `helpdesk_requestlog_writes_total{outcome}`, `requestlog_purged_rows_total`, plus HTTP, JVM, HikariCP and Spring AI (`gen_ai_client_*`) metrics. [`deploy/observability/prometheusrule.yaml`](deploy/observability/prometheusrule.yaml) has 11 alert rules and [`deploy/observability/grafana-dashboard.json`](deploy/observability/grafana-dashboard.json) a Grafana dashboard (neither was loaded into a real Prometheus or Grafana here) |
| Data | Tickets and the request log are in PostgreSQL (D1), with no in-memory fallback: the Java servers refuse to start without a database URL outside the `local` profile. Flyway runs as a **separate migration user** (DDL, owns the tables) and grants the application user DML only; the `prod` profile requires both users and that they differ. Connection pool of 5, 5s statement timeout. The request log is purged after `REQUEST_LOG_RETENTION` (see "Request log"). Backups and restore: [docs/DB_RESTORE.md](docs/DB_RESTORE.md) |
| Config | Via env, see [Configuration reference](#configuration-reference). **`prod` profile** (`SPRING_PROFILES_ACTIVE=prod`, what the chart sets): `ProdConfigGuard` in each Java service fails startup with one message listing every missing setting (it never echoes a value). The assistant needs `OIDC_ISSUER_URI`, `OIDC_AUDIENCE`, `OLLAMA_URL`, `TICKETS_MCP_URL` (as real environment variables, since the defaults point at localhost), `TICKETS_MCP_TOKEN` and, unless `REQUEST_LOG_ENABLED=false`, `REQUEST_LOG_MCP_URL` and `REQUEST_LOG_MCP_TOKEN`. The ticket server needs `TICKETS_DB_URL` (a `jdbc:postgresql:` URL), `TICKETS_DB_USER`, `TICKETS_DB_PASSWORD`, `TICKETS_DB_MIGRATION_USER` (not equal to the user), `TICKETS_DB_MIGRATION_PASSWORD` and `MCP_SERVICE_TOKEN`; the request-log server the same with `REQUEST_LOG_DB_*`. The chart's own check refuses to render when any of these would be missing |
| Packaging | Multi-stage `Dockerfile` for the Java modules (layered jar, non-root user, `--build-arg MODULE=...`, `REVISION` for release versions); `ticket-mcp-server-python/Dockerfile` and `ticket-mcp-server-rust/Dockerfile` (non-root); `ui/Dockerfile` (static build on unprivileged nginx with the API proxy and security headers); `docker-compose.yml` (Ollama, PostgreSQL for the request log and the tickets, request log, assistant, web UI behind oauth2-proxy, Keycloak, and the ticket server chosen by profile). Images: `.github/workflows/images.yml` builds `assistant`, `ticket-mcp-server-java`, `request-log-mcp-server`, `ticket-mcp-server-python` and `ui`, fails on HIGH/CRITICAL vulnerabilities with a fix (Trivy; exceptions, each with a reason and an expiry date, in `.github/trivyignore.yaml`) and makes a CycloneDX SBOM (workflow artifact). On `main` it pushes them to `ghcr.io/<owner>/<repo>/<image>` as `sha-<short>`; a release tag (see [Releases](#releases)) also pushes `1.2.3` and `1.2`. They are signed with cosign (keyless) and the SBOM is attested. Verify: `cosign verify ghcr.io/<owner>/<repo>/assistant@<digest> --certificate-oidc-issuer https://token.actions.githubusercontent.com --certificate-identity-regexp '^https://github.com/<owner>/<repo>/.github/workflows/(images\|release).yml@'` (and `cosign verify-attestation --type cyclonedx ...` for the SBOM) |
| Embeddings | The assistant image bakes in the ONNX model (all-MiniLM-L6-v2) and its tokenizer at `/opt/models/all-MiniLM-L6-v2/` (pinned to a Spring AI commit and sha256 checksums in the `Dockerfile`) and sets `EMBEDDING_MODEL_URI`/`EMBEDDING_TOKENIZER_URI` to those `file:` paths. It also bakes the DJL native libraries the embedding needs (PyTorch and tokenizers, checked against `deploy/docker/djl/natives-<arch>.sha256`) into `/opt/djl` and runs DJL offline (`DJL_CACHE_DIR`, `DJL_OFFLINE=true`). So containers and pods download nothing at startup; they only need a writable, exec-able `/tmp` (onnxruntime unpacks its library there). After a DJL or Spring AI upgrade the image build fails and prints the new natives manifest to commit. Outside a container (`spring-boot:run`) everything is downloaded on the first start: the model and tokenizer from Spring AI's GitHub into `EMBEDDING_CACHE_DIR`, the natives from `publish.djl.ai` |
| Tests | See [Testing](#testing) |

### Configuration reference

All values are environment variables; defaults in brackets.

- **assistant**: `OLLAMA_URL` (`http://localhost:11434`), `OLLAMA_MODEL` (`llama3.1`), `OLLAMA_NUM_PREDICT` (`1024`, `-1` = no cap), `OLLAMA_NUM_CTX` (unset = Ollama's own default, `OLLAMA_CONTEXT_LENGTH` on the Ollama side; set it to send `num_ctx` with every call: it must fit the system prompt, the retrieved KB text, the tool schemas and the answer), `TICKETS_MCP_URL` and `REQUEST_LOG_MCP_URL` (base URLs, defaults `http://localhost:8081` and `http://localhost:8082`; the client adds `/mcp`), `TICKETS_MCP_TOKEN`, `REQUEST_LOG_MCP_TOKEN`, `REQUEST_LOG_ENABLED` (`true`), `REQUEST_LOG_WRITE_THREADS` (`4`), `REQUEST_LOG_QUEUE_CAPACITY` (`1000`), `OIDC_ISSUER_URI`, `OIDC_AUDIENCE`, `OIDC_JWK_SET_URI`, `OIDC_ROLES_CLAIM` (`roles`), `OIDC_CUSTOMERS_CLAIM` (`customers`), `HELPDESK_API_KEY` (`local` profile only), `RATE_LIMIT_ASKS_PER_MINUTE` (`20`), `HELPDESK_QUEUE_WAIT` (`1s`), `HELPDESK_RETRY_AFTER` (`5s`), `HELPDESK_CUSTOMERS_CACHE_TTL` (`60s`), `KB_LOCATION` (`classpath:kb/*.md`), `KB_MAX_CHUNKS_WARN` (`1000`, `0` = off), `MANAGEMENT_PORT` (`9090`), `EMBEDDING_MODEL_URI`, `EMBEDDING_TOKENIZER_URI`, `EMBEDDING_CACHE_DIR`, `TRACING_SAMPLING_PROBABILITY` (`0.1`), `OTEL_EXPORTER_OTLP_ENDPOINT` (unset = no export).
- **Java ticket server**: `TICKETS_DB_URL`, `TICKETS_DB_USER`, `TICKETS_DB_PASSWORD` (required outside the `local` profile, where the URL defaults to in-memory H2), `TICKETS_DB_MIGRATION_USER`, `TICKETS_DB_MIGRATION_PASSWORD` (required in `prod`; when empty, Flyway uses the application user), `TICKETS_DB_POOL_SIZE` (`5`), `TICKETS_DB_STATEMENT_TIMEOUT` (`5s`), `MCP_SERVICE_TOKEN`, `MCP_ALLOWED_ORIGINS` (empty), `TRACING_SAMPLING_PROBABILITY`, `OTEL_EXPORTER_OTLP_ENDPOINT`.
- **request-log server**: `REQUEST_LOG_DB_URL`, `REQUEST_LOG_DB_USER`, `REQUEST_LOG_DB_PASSWORD`, `REQUEST_LOG_DB_MIGRATION_USER`, `REQUEST_LOG_DB_MIGRATION_PASSWORD` (as above), `REQUEST_LOG_DB_POOL_SIZE` (`5`), `REQUEST_LOG_DB_STATEMENT_TIMEOUT` (`5s`), `REQUEST_LOG_RETENTION` (`P90D`), `MCP_SERVICE_TOKEN`, `MCP_ALLOWED_ORIGINS`, `TRACING_SAMPLING_PROBABILITY`, `OTEL_EXPORTER_OTLP_ENDPOINT`.
- **Python and Rust ticket servers**: `PORT` (`8081`), `HOST` (`0.0.0.0`), `MCP_SERVICE_TOKEN`, `MCP_ALLOWED_ORIGINS`; Python also `LOG_FORMAT` (`text` or `json`).

Run everything in containers:

```bash
REQUEST_LOG_DB_PASSWORD=change-me-too COMPOSE_PROFILES=java docker compose up --build
open http://localhost:5173   # web UI: sign in as acme-agent / local-only-password
```

For curl, get a token first (see "Local sign-in (Keycloak)"). The assistant is published on `127.0.0.1:8080` only.

All images are pinned to a version tag plus digest (`docker-compose.yml`, `Dockerfile`, `ui/Dockerfile`), and Renovate updates them. Ollama pulls the fixed model tag `llama3.1:8b-instruct-q4_K_M` (the same model as `llama3.1`); change it for both `ollama-pull` and the assistant with `OLLAMA_MODEL`. Compose also sets the MCP service tokens `TICKETS_MCP_TOKEN` and `REQUEST_LOG_MCP_TOKEN` (local-only defaults); the ticket (Java and Python) and request-log servers require them as `MCP_SERVICE_TOKEN`, so `.mcp.json` needs the same values in `TICKETS_MCP_TOKEN` and `REQUEST_LOG_MCP_TOKEN` (the compose defaults are `local-only-tickets-mcp-token` and `local-only-request-log-mcp-token`). The Rust service gets no token and runs without the check.

`COMPOSE_PROFILES` picks the ticket server: `java`, `python` or `rust`. Exactly one must be active: the assistant starts without a ticket server, but it is not ready (readiness includes the ticket server) and compose waits for a healthy one.

- `java` (use this one): tickets in PostgreSQL, in the `tickets-db` service (database `tickets`, volume `ticketsdata`, not published). The server runs with `SPRING_PROFILES_ACTIVE=local`, so the demo customers and tickets are added on the first start. `TICKETS_DB_PASSWORD` defaults to the local-only `local-only-tickets-db-password`; set it before the volume is first created to use another one. `docker compose down -v` resets the tickets. Look at them with `docker compose exec tickets-db psql -U tickets -d tickets -c "SELECT id, customer, status, subject FROM ticket ORDER BY id;"`.
- `python`: demo tickets in memory, lost on restart.
- `rust`: **legacy** reference implementation (in memory, SSE transport only, never deployed). The assistant speaks Streamable HTTP and cannot use this server, so with this profile the assistant never becomes ready; use it only to run the contract tests (`TICKETS_MCP_TRANSPORT=sse`) and MCP Inspector against it.

Put `COMPOSE_PROFILES=java` in `.env` to make it the default, and override it per run with `COMPOSE_PROFILES=rust docker compose up --build`. Each implementation answers to the network alias `ticket-mcp-server`. To switch a running stack, run `docker compose down` first so the old server stops.

### Local sign-in (Keycloak)

Compose also starts Keycloak 26 in dev mode at http://localhost:8180 (loopback only), with the realm `helpdesk` from `deploy/keycloak/realm-helpdesk.json`. **Everything in it is for local development only**: the users, their password and the default secrets below are public. Never import this realm into a shared or production Keycloak.

| User | Roles | `customers` claim |
|---|---|---|
| `acme-agent` | `helpdesk-agent` | `acme` |
| `globex-agent` | `helpdesk-agent` | `globex` |
| `acme-writer` | `helpdesk-agent`, `tickets-write` | `acme` |
| `admin` | `helpdesk-agent`, `helpdesk-admin`, `tickets-write` | `*` (all customers) |

All four use the password `local-only-password`. Access tokens have `aud=helpdesk-assistant` and the claims `roles`, `customers`, `sub` and `preferred_username`. The issuer is always `http://localhost:8180/realms/helpdesk`, also when another container calls `http://keycloak:8080`; discovery then returns `http://keycloak:8080/...` for the JWKS and token endpoints.

- Clients: `helpdesk-ui` (confidential, authorization code + PKCE, for oauth2-proxy; secret `HELPDESK_UI_CLIENT_SECRET`, default `local-only-client-secret`), `helpdesk-dev-cli` (public, password grant, for curl and tests only) and `helpdesk-assistant` (the audience; no login).
- Admin console: http://localhost:8180/admin, user `admin`, password `KEYCLOAK_ADMIN_PASSWORD` (default `local-only-admin`). This `admin` is in the `master` realm and is not the `admin` demo user above.
- The realm is imported when the container is created; it is skipped if the realm already exists. After editing the JSON, recreate the container: `docker compose up -d --force-recreate keycloak`.

Get a token for a demo user:

```bash
curl -s localhost:8180/realms/helpdesk/protocol/openid-connect/token \
  -d grant_type=password -d client_id=helpdesk-dev-cli \
  -d username=acme-agent -d password=local-only-password | jq -r .access_token
```

Call the assistant with it:

```bash
TOKEN=$(curl -s localhost:8180/realms/helpdesk/protocol/openid-connect/token \
  -d grant_type=password -d client_id=helpdesk-dev-cli \
  -d username=acme-agent -d password=local-only-password | jq -r .access_token)
curl -s localhost:8080/ask -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"question":"How do I reset my password?","customer":"acme"}'
```

In compose the assistant validates the tokens with `OIDC_ISSUER_URI=http://localhost:8180/realms/helpdesk` and fetches the keys from `OIDC_JWK_SET_URI=http://keycloak:8080/realms/helpdesk/protocol/openid-connect/certs`, because the issuer URL is not reachable from inside the container.

The web UI signs in through oauth2-proxy with the `helpdesk-ui` client. oauth2-proxy skips OIDC discovery for the same reason: it sends the browser to `localhost:8180` to log in and calls `keycloak:8080` for the token, keys, user info and logout. Its local-only defaults: `HELPDESK_UI_CLIENT_SECRET` (shared with the realm) and `OAUTH2_PROXY_COOKIE_SECRET` (default `local-only-cookie-secret-32bytes`; it must be 16, 24 or 32 bytes). The realm only accepts the redirect URI `http://localhost:5173/oauth2/callback`, so open the UI on exactly that host and port.

**E2E smoke test.** `.github/e2e/smoke.sh` drives a running compose stack the way a browser does: it signs in as `acme-agent` through oauth2-proxy and the Keycloak login form, then checks `/customers`, `/ask`, the new row in `/requests`, the 403 for another customer (`globex`) and the 401 without a session. It needs `curl` and `jq`. CI runs it in `.github/workflows/e2e-smoke.yml` on pull requests that touch the wiring (compose, Dockerfiles, nginx, the realm, application properties, POMs) and on demand (Actions → E2E smoke → Run workflow, with the ticket server profile and model as inputs), with the tiny model `qwen2.5:0.5b`. Locally:

```bash
OLLAMA_MODEL=qwen2.5:0.5b COMPOSE_PROFILES=java docker compose up --build --detach --wait
bash .github/e2e/smoke.sh   # on other host ports: E2E_UI_PORT=... E2E_KEYCLOAK_PORT=...
```

## Kubernetes (Helm chart)

`deploy/helm/helpdesk` deploys everything except the identity provider and the secret store. **Status: the chart is linted and schema-checked in CI (`helm lint --strict`, kubeconform, 19 render guards that must refuse bad values) but has not been installed on a real cluster.** Everything in this section and in the runbook that depends on a cluster, an operator or the secret store is unverified until the first staging deploy; steps marked "(unverified)" in [docs/RUNBOOK.md](docs/RUNBOOK.md) and [docs/SECURITY.md](docs/SECURITY.md) say where.

- **Environments.** `values.yaml` holds the defaults, `values-staging.yaml` and `values-prod.yaml` the per-environment settings. Host names, issuer URLs, database addresses and the monitoring namespace in them are **placeholders** (`*.example.com`); replace them first. Install: `helm upgrade --install helpdesk deploy/helm/helpdesk -n <namespace> -f deploy/helm/helpdesk/values-<env>.yaml --set global.imageTag=<version>` (normally done by the release workflow).
- **Workloads.** assistant (HPA), ticket MCP server (Java, or Python for a demo), request-log MCP server, UI (nginx), oauth2-proxy, Ollama (StatefulSet). Two replicas of everything in prod, PodDisruptionBudgets, probes for slow starts (the assistant needs minutes to index the KB and load the embedding model), spread over nodes, graceful shutdown with a preStop pause.
- **Secrets.** The chart creates no Secret and holds no credential. External Secrets Operator creates them from the store entries `<remotePrefix>/mcp-tokens`, `tickets-db`, `request-log-db`, `oauth2-proxy` (and `postgres-backup`); with `externalSecrets.enabled=false` you provide Secrets of the same names. The `prod` profile needs a **migration user** next to the application user for both databases (`externalSecrets.migrationCredentials: true`, store properties `migration-username` and `migration-password`), and the chart refuses to render without it. Rotation: [RUNBOOK §3](docs/RUNBOOK.md#3-rotating-secrets).
- **Network and exposure.** Only oauth2-proxy is reachable from the Ingress (TLS for `publicHost`, certificate from a cert-manager ClusterIssuer, timeouts sized for slow answers). NetworkPolicies default-deny and allow each path (UI to assistant, assistant to MCP servers and Ollama, MCP servers to their database, Prometheus to the metrics ports); they need a CNI that enforces them. Pods run non-root with a read-only root filesystem, no capabilities and the runtime seccomp profile. The UI sends a CSP and other security headers.
- **Ollama.** A StatefulSet with one volume per replica; an init container pulls the pinned model (the chart refuses an untagged name or `:latest`) so a pod is ready only with the model present. `ollama.contextLength` (8192) sets `OLLAMA_CONTEXT_LENGTH` for Ollama and `OLLAMA_NUM_CTX` for the assistant; `ollama.numPredict` sets `OLLAMA_NUM_PREDICT`. GPU nodes are selected with `ollama.gpu`/`nodeSelector`/`tolerations`. **Capacity rule:** the chart refuses to render when assistant replicas (HPA maximum) x `assistant.maxConcurrentRequests` exceeds Ollama replicas x `numParallel`. The values are starting points; the real numbers come from the k6 load test (see Testing), which has not been run.
- **Knowledge base.** `assistant.kb` mounts the files as a ConfigMap (`KB_LOCATION=file:/kb/*.md`); editing it rolls the assistant pods. The chart refuses a KB over 256 KiB (`assistant.kb.maxBytes`) and the assistant warns above `assistant.kbMaxChunksWarn` chunks (`KB_MAX_CHUNKS_WARN`): beyond that, move to a vector database.
- **Databases.** `postgres.mode=external` (managed service, preferred: `values-prod.yaml`) or `cloudnativepg` (the release creates two clusters with daily base backups and WAL archiving to S3-compatible storage; `values-staging.yaml`). With CloudNativePG the owner is the migration user and the application user is a managed login role. Restore drill: [docs/DB_RESTORE.md](docs/DB_RESTORE.md). Not verified on a real operator.
- **Monitoring.** `monitoring.podMonitors` and `monitoring.prometheusRule` (Prometheus Operator CRDs; enabled in both environment files) scrape the assistant (9090), the MCP servers and the CloudNativePG clusters and load the 11 alerts. The `PrometheusRule` in the chart is a copy of `deploy/observability/prometheusrule.yaml` (`check.sh` fails if they differ). The labels must match your Prometheus's selectors (placeholder `release: kube-prometheus-stack`).
- **Checks.** `deploy/helm/check.sh` (also CI, `.github/workflows/helm.yml`) needs `helm` and `kubeconform`. It renders staging and prod, validates the manifests and asserts that every variable the `prod` guards need is set.

## Releases

A tag `vMAJOR.MINOR.PATCH` (plain versions only; `v1.2.3-rc1` does nothing) runs `.github/workflows/release.yml`:

1. `verify`: the tagged commit must be on `main`; `./mvnw verify -Drevision=<version>`.
2. `images`: `images.yml` builds, scans and pushes the five images tagged `<version>`, signs them (cosign) and attaches the SBOM.
3. `chart`: packages the chart with that version and pushes it to `ghcr.io/<owner>/<repo>/charts/helpdesk` (OCI), signed.
4. `staging`: `deploy.yml` verifies the image signatures and runs `helm upgrade --install ... -f values-staging.yaml --atomic --wait`.
5. `production`: the same with `values-prod.yaml`. It waits for a manual approval **only if** the GitHub environment `production` has required reviewers (a repository setting you must make).

Pushing the tag is done by a person (`git tag v1.2.3 && git push origin v1.2.3`). Each environment needs a `KUBE_CONFIG` secret; there is no application credential in the workflows. The setup, rollback (Flyway migrations are **not** rolled back), the nightly eval and every other procedure are in [docs/RUNBOOK.md](docs/RUNBOOK.md). **No workflow has been run yet** (no tag, cluster or secrets); the signature check in `deploy.yml` and the `REVISION` Docker build argument are unverified.

## Testing

| What | Command | Where it runs |
|---|---|---|
| Java (assistant, request-log, Java ticket server): unit and integration tests, 80% JaCoCo line coverage gate, google-java-format check | `./mvnw verify` | CI `java` |
| UI: ESLint, Vitest, type check and build | `cd ui && npm run lint && npm test && npm run build` | CI `ui` |
| Python ticket server | `cd ticket-mcp-server-python && uv run ruff check . && uv run ruff format --check . && uv run pytest` | CI `python` |
| Rust ticket server | `cd ticket-mcp-server-rust && cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test` | CI `rust` |
| Contract: one black-box suite for all three ticket servers (Java and Python over Streamable HTTP, Rust over SSE) | see "Ticket server implementations" | CI `contract` matrix |
| End to end: compose stack, Keycloak sign-in through oauth2-proxy, `/ask`, history, 403 for another customer, with a tiny model | `bash .github/e2e/smoke.sh` | `e2e-smoke.yml` on pull requests that touch the wiring |
| Helm chart: lint, kubeconform, guards | `deploy/helm/check.sh` | `helm.yml` |
| LLM quality: 30 golden questions (KB, tickets, injection, ticket creation) with assertions on the answers; critical ones fail the run on a single miss. Run it after changing the prompt, the model or the RAG settings. Runner tests and `--validate` run in CI `llm-eval` | `cd eval && uv run python run_eval.py` against a running assistant, see [eval/README.md](eval/README.md) | nightly against staging, `nightly-eval.yml` |
| Load test: k6 steps of concurrent askers, respecting the per-user rate limit; sizes `maxConcurrentRequests`, the HPA and Ollama's `numParallel` | `cd perf && k6 run -e BASE_URL=... ask.js`, see [perf/README.md](perf/README.md) and [perf/RESULTS_TEMPLATE.md](perf/RESULTS_TEMPLATE.md) | by hand against staging |

`./mvnw test` needs no LLM: the full-context tests use fake models. **Not yet done:** the eval's answer assertions are written from the seed data and have never run against a real model (the first runs may need wording fixes); the load test has not been run against staging.

## Known limits

- **Nothing has run on a real cluster.** The chart, the release and deploy workflows, the nightly eval, the alert rules, the CloudNativePG setup and the restore drill are written and checked statically (lint, schema validation, render guards, workflow lint) but unproven; the first staging deploy will find differences. The compose stack is covered by the e2e smoke workflow in CI; it was not run by hand while writing this documentation.
- **LLM quality is unmeasured.** The eval assertions have never run against a real model, and the capacity numbers (`maxConcurrentRequests`, HPA, Ollama `numParallel`) are starting points until the k6 test has run.
- **Tenancy relies on the assistant.** The ticket servers trust it completely: whoever holds the MCP service token, or can reach port 8081 from an allowed pod, can read every customer's tickets. A compromised assistant pod exposes all customers. Prompt injection cannot cross customers or create tickets for a user without `tickets-write`, but it can still make the model give a misleading answer ([docs/SECURITY.md](docs/SECURITY.md)).
- **Service tokens have no overlap window.** Each MCP server accepts exactly one token, so rotating one causes a short gap with failing MCP calls ([RUNBOOK §3](docs/RUNBOOK.md#3-rotating-secrets)).
- **Rate limit is per pod** (in memory): with N assistant replicas a user can send up to N times the limit.
- **Vector store is in memory** and re-indexed on each start (the KB is small). The chart refuses a KB over 256 KiB; the assistant warns above `KB_MAX_CHUNKS_WARN` chunks. Beyond that, use a vector database.
- **Request log retention** purges `request_log` rows only; the question catalog is kept. Pick `REQUEST_LOG_RETENTION` with the personal data in questions and answers in mind.
- **No ticket attribution:** `createTicket` does not record who created the ticket (it is in the request log's tool-call audit).
- **Rust ticket server** is a legacy SSE reference: not deployed, in memory, unusable by the assistant. The Python server is a contract-tested reference with in-memory tickets, not for production.
- **Single Ollama model, no answer sources:** responses carry no references to the KB documents they used, and answers on CPU-only Ollama are slow (the production values assume GPU nodes).
