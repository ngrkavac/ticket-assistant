# How it works: MCP tools and RAG

Summary of how the two features are wired in this project. Neither is called directly from application code: Spring AI discovers them and plugs them into the `ChatClient`, and they run as part of each `/ask` request. Around them sit sign-in and tenancy ([Who may ask what](#who-may-ask-what)); operations are in [docs/RUNBOOK.md](docs/RUNBOOK.md) and the threat model in [docs/SECURITY.md](docs/SECURITY.md).

## MCP tools (`TicketTools`)

The ticket tools (`listCustomers`, `getTicket`, `listOpenTickets`, `listTickets`, `createTicket`) are never called directly (only `TicketToolsTests` does). They are found by reflection and exposed over MCP.

**On the server (`ticket-mcp-server-java`)**
- `TicketServerApplication` defines a `ToolCallbackProvider` bean: `MethodToolCallbackProvider.builder().toolObjects(tools).build()`.
- It scans `TicketTools` for `@Tool` methods. Each becomes a tool definition: name = method name, description = `@Tool(description=...)`, argument JSON schema generated from parameter types and `@ToolParam`.
- The `spring-ai-starter-mcp-server-webmvc` auto-configuration registers all `ToolCallbackProvider` beans with the MCP server. It runs the **Streamable HTTP** transport in stateless mode (`spring.ai.mcp.server.protocol=STATELESS`) at `POST /mcp`: no session id, every request is answered on its own, so any replica behind a Kubernetes Service can serve any call. The old SSE endpoints (`/sse`, `/mcp/message`) are gone.
- `McpServiceAuthConfig` rejects every MCP request without `Authorization: Bearer <MCP_SERVICE_TOKEN>` (401) and every request with an unlisted `Origin` header (403); the actuator stays open.

**On the client (`assistant`)**
- `spring-ai-starter-mcp-client` is configured with `spring.ai.mcp.client.streamable-http.connections.tickets` (and `requestlog`): base URL from `TICKETS_MCP_URL`, endpoint `/mcp`. The service token is added to every request (`McpServiceTokens`). The client is **lazy** (`initialized=false`): nothing is contacted at startup, the session is opened on the first call and again after a server restart (`McpClientSupervisor` repeats a read call once when it hits a lost session). A down ticket server shows as readiness DOWN and 503, not as a failed start.
- Spring AI's own tool provider is switched off. `ChatConfig.mcpToolCallbacks` lists the tools of the ticket connection only (the request-log tools are filtered out), and `ModelTools` wraps each one in a `CustomerScopedToolCallback` for every request. A tool without a `customer` argument is never offered.

**Per request** ("What is the status of globex ticket T-1003?")
```
POST /ask {"question": ..., "customer": "globex"}
  -> ChatClient sends to the LLM: system prompt (names the customer) + question + the tools this user may use
  -> the model replies with a tool call: getTicket {"customer":"globex","id":"T-1003"}
  -> Spring AI's tool-calling loop finds the matching callback
  -> CustomerScopedToolCallback fills in / checks "customer" against the request's customer (a different one is refused, the server is not called)
  -> MCP client sends JSON-RPC "tools/call" over HTTP (POST /mcp, with the service token) to the server (port 8081)
  -> server does Method.invoke(ticketTools, "globex", "T-1003")
  -> result serialised to JSON and returned to the model
  -> the model writes the final answer
```
Exceptions thrown by a tool (e.g. `IllegalArgumentException` for a bad id) become an MCP error result that the model can read.

Tickets are stored per customer, and every ticket tool takes the customer name. `getTicket` answers `Ticket <id> not found` when the ticket belongs to a different customer, so one customer's tickets are never visible through another. `createTicket` only accepts known customers and assigns the next global id. The Java server keeps tickets in PostgreSQL (Flyway schema; in the `local` profile an in-memory H2 with demo data), so they survive restarts; the Python and Rust servers keep them in memory. `createTicket` is a **write tool**: the model is offered it, and the assistant accepts it, only for users with the `tickets-write` role, and it is never retried automatically.

**Python and Rust versions.** `ticket-mcp-server-python` serves the same tools on the same port and the same Streamable HTTP endpoint, so the client side above does not change. `ticket-mcp-server-rust` is a **legacy SSE reference** (decision D2): it speaks only the old SSE transport, so the assistant cannot use it, and it is never deployed. Neither uses reflection. The tool definitions (names, descriptions, JSON schemas) are written out by hand to match what Spring AI generates from the `@Tool` annotations. The Python server uses the MCP SDK's low-level `Server` instead of FastMCP, because FastMCP adds an `Error executing tool ...` prefix to error messages. The Rust server implements the SSE transport itself on axum, because the official Rust SDK (`rmcp`) no longer has a server for it. `ticket-mcp-contract-tests` checks that all three behave identically (over Streamable HTTP for Java and Python, over SSE for Rust).

**Consequences**
- Descriptions are the API contract: the model only knows what a tool does from `@Tool`/`@ToolParam` text. This matters more with small local models.
- Renaming a method changes the tool name seen by clients.
- Only `@Tool` methods are exposed.
- Debug with `logging.level.org.springframework.ai=DEBUG`.

## RAG (knowledge base)

**Indexing (once, at startup)**
- `RagConfig` defines an `ApplicationRunner` that calls `KnowledgeBaseIndexer.index()`.
- Files matching `helpdesk.kb.location` (default `classpath:kb/*.md`, override with `KB_LOCATION`, e.g. `file:/data/kb/*.md`) are read into `Document`s with a `source` metadata field.
- `TokenTextSplitter` cuts them into chunks; `vectorStore.add(chunks)` embeds each chunk with the local ONNX `EmbeddingModel` and keeps text + vector in an in-memory `SimpleVectorStore`.
- Nothing is persisted: the store is rebuilt on every start. If no files match, readiness stays DOWN.

**Wiring (`ChatConfig`)**
```java
.defaultAdvisors(QuestionAnswerAdvisor.builder(vectorStore)
    .searchRequest(SearchRequest.builder().topK(3).similarityThreshold(0.3).build())
    .build())
```
An advisor is an interceptor around the model call. As a default advisor it runs on every `/ask`.

**Per request** ("My VPN keeps dropping, what should I try?")
```
POST /ask -> AssistantService -> chat.prompt().user(question).call()
  -> QuestionAnswerAdvisor, before the model is called:
       1. embeds the question with the same embedding model
       2. similarity search: top 3 chunks scoring >= 0.3
       3. appends their text to the user message as context
  -> the LLM gets: system prompt + question + retrieved context (+ tool definitions)
```
The model never searches anything; it only sees the extra text pasted into the prompt.

**Consequences**
- `topK` and `similarityThreshold` decide quality. If nothing scores above the threshold, no context is added and the system prompt makes the model say the KB doesn't cover the question.
- Chunking is coarse: short files stay whole, so "top 3" means up to three whole files.
- The index is in memory and rebuilt on every start; a KB that yields more than `KB_MAX_CHUNKS_WARN` chunks (default 1000) makes the indexer log a WARN, the signal to move to a vector database. In Kubernetes the KB files come from a ConfigMap, and editing it rolls the pods.
- The context window matters too: system prompt, the retrieved text, the tool schemas and the answer must fit `OLLAMA_NUM_CTX`, and the answer is capped by `OLLAMA_NUM_PREDICT`.
- Sources are not returned in the response (open improvement: expose the retrieved documents' `source`).
- `AssistantIntegrationTests` uses a fake chat model that echoes its prompt to prove retrieved text reaches the prompt.

## How they combine

Both are attached to the same `ChatClient`:

| | RAG | MCP tools |
|---|---|---|
| Triggered by | the advisor, automatically, before the model call | the model, during generation |
| Runs on | every request | only when the model decides to call a tool |
| Data | static markdown knowledge base | live ticket data |

For "What open tickets does acme have, and how do I fix the first one?", the fix instructions come from RAG and the ticket list from the `listOpenTickets` MCP tool.

## Request log (`request-log-mcp-server`)

Every `/ask` request that reaches the model is stored in Postgres through a second MCP server.

- `AssistantService.ask` calls `RequestLogClient.record(...)` in a `finally` block, so both successes and failures are logged.
- `RequestLogClient` calls the `logRequest` MCP tool **directly from code**, from a bounded background queue (`REQUEST_LOG_WRITE_THREADS` writers, `REQUEST_LOG_QUEUE_CAPACITY` waiting). A slow or failing log server never delays or fails the user's request; failures are only logged as warnings, without the question text, and writes that do not fit the queue are dropped and counted (`helpdesk_requestlog_writes_total{outcome}`).
- The row is keyed by the same id the client receives in the `X-Request-Id` response header (`RequestIdFilter`). `logRequest` is idempotent per request id.
- `ChatConfig.hideInternalTools` (an `McpToolFilter`) hides all request-log tools from the LLM. Otherwise a user could ask the model to read other users' questions or forge log entries.
- Requests rejected before `AssistantService` (401 missing or invalid token, 400 validation, 403 customer not allowed, 429 rate limit or busy) are **not** logged.

Table `request_log` (Flyway `V1__request_log.sql`, `V2__customer_and_questions.sql`, `V3__user_subject_and_tool_calls.sql`): `id`, `request_id` (unique), `question`, `answer`, `status` (`SUCCESS`/`ERROR`), `error_type`, `duration_ms`, `customer` (nullable), `user_subject` (the JWT `sub`, nullable), `tool_calls` (JSON audit of the ticket tool calls: tool, customer, outcome `success`/`error`/`denied`), `created_at`. A daily job (`RetentionPurgeJob`, 03:17 UTC, `REQUEST_LOG_RETENTION`, default `P90D`) deletes older rows; `V4__shedlock.sql` holds the lock that makes it safe with several replicas.

### Customers and the question list (UI)

- `/ask` takes a required `customer`. The controller first checks it against the token's `customers` claim (403), then `TicketDirectoryClient` checks that it exists with the ticket server's `listCustomers` tool (called from code, not by the model; the list is cached for a minute; 400 if unknown). The customer is a parameter of the **system prompt** ("you work for the customer ..."), never part of the user text, and goes into the tool context that `CustomerScopedToolCallback` enforces. The user message is the question as typed, and the log stores it as typed, with the customer in its own column.
- `GET /requests?customer=acme&limit=5` filters on that column (`listRecentRequests` with `customer`) after checking the token; leaving the customer out is allowed only for users with all customers. The UI shows the last 5 for the selected customer.
- The UI's questions live in table `question_catalog` (seeded with customer-neutral questions in V2) and are read and added through the `listQuestions` and `addQuestion` tools, behind `GET` and `POST /questions` on the assistant (`POST` needs the `helpdesk-admin` role). `addQuestion` is idempotent per text.

## Who may ask what

The assistant is an OAuth2 resource server; nothing on its application port is reachable without a valid token (deny by default).

```
browser --cookie--> oauth2-proxy (OIDC sign-in) --access token--> ui (nginx) --Authorization: Bearer--> assistant
```

- **Token.** `SecurityConfig` validates the JWT (signature from the issuer's keys, issuer, expiry, audience `helpdesk-assistant`). `HelpdeskJwtConverter` reads the roles from the `roles` claim and the allowed customers from the `customers` claim (`*` = all) into a `HelpdeskPrincipal`. The claim names are configurable (`OIDC_ROLES_CLAIM`, `OIDC_CUSTOMERS_CLAIM`).
- **Roles.** `helpdesk-agent` may `POST /ask` and read; `helpdesk-admin` may `POST /questions`; `tickets-write` additionally lets the model create tickets for that user. Every other path needs one of the first two roles.
- **Customer.** `HelpdeskPrincipal.requireAccess` is checked for `/ask` and `/requests`, and `/customers` is filtered. Inside the request, `CustomerScopedToolCallback` makes the same decision again for every tool call the model emits: it fills in or checks the `customer` argument, refuses another customer or a write tool without the role, and records the call. What the model says cannot widen what the user may do.
- **Rate limit.** `AskRateLimiter` allows `RATE_LIMIT_ASKS_PER_MINUTE` (20) asks per user (`sub`) per minute and pod, then answers 429 with `Retry-After`. A separate semaphore (`helpdesk.max-concurrent-requests`) limits parallel LLM calls per pod and answers 429 "busy" after `HELPDESK_QUEUE_WAIT`.
- **MCP servers.** The assistant calls them with a service token, not the user's token, so they do not know the user; the tool-call audit in the request log is the record of who did what.
- **`local` profile.** Replaces all of this with an optional `X-API-Key` and gives the caller every role and every customer. It is for development only, and the `prod` profile refuses to start together with it.

## Tutorial: send a request and verify it was stored

### The flow

```
curl ──POST /ask──▶ assistant (:8080)
                      │ 1. RAG: QuestionAnswerAdvisor adds matching KB chunks to the prompt
                      │ 2. LLM (Ollama llama3.1) gets the prompt + ticket tool definitions
                      │ 3. model may call a tool ──MCP──▶ ticket-mcp-server-{java|python} (:8081)
                      │                                   ticket tools (getTicket, listTickets, ...)
                      │ 4. model writes the answer ──▶ response + X-Request-Id header
                      │ 5. in the background, app code (not the model) calls
                      └──MCP logRequest──▶ request-log-mcp-server (:8082) ──▶ Postgres request_log
```

### The roles of MCP

| Who calls | Server | Tools | Why |
|---|---|---|---|
| The LLM, when it decides to (scoped to the request's customer) | `tickets` | `getTicket`, `listOpenTickets`, `listTickets`, `createTicket` (the last only for users with `tickets-write`) | Live ticket data the model doesn't have, and creating tickets on request |
| Assistant code (`TicketDirectoryClient`) | `tickets` | `listCustomers` | Validate the customer, fill the UI's dropdown. Not offered to the model |
| Assistant code, on every request (`RequestLogClient`) | `requestlog` | `logRequest` | Audit trail: question, answer, status, duration, user, tool calls |
| Assistant code, for the UI | `requestlog` | `listRecentRequests`, `listQuestions`, `addQuestion` | History and question list |
| A developer through Claude Code (`.mcp.json`) | both | read tools only | Inspect tickets and logs; `logRequest` and `createTicket` are denied in `.claude/settings.json` |

### 1. Start the stack

```bash
docker compose up -d --build
docker compose ps        # all services should be "healthy"
```

`.env` must define `REQUEST_LOG_DB_PASSWORD`, plus `COMPOSE_PROFILES=java` (or `python`) to choose the ticket server implementation (`rust` is a legacy SSE reference the assistant cannot use). With `java`, the tickets live in the `tickets-db` PostgreSQL container (demo data on first start; `TICKETS_DB_PASSWORD` has a local-only default). The local `docker-compose.override.yml` publishes the MCP servers on `127.0.0.1:8081/8082` so Claude Code can connect. Neither PostgreSQL container is published. The override must use the new service names (`ticket-mcp-server-java`, `-python`, `-rust`); give the `127.0.0.1:8081:8081` port to all three, because only the active one is started.

### 2. Send a request

Get an access token for a Keycloak demo user (README, "Local sign-in (Keycloak)"), then ask. Keep each command on **one line**: when a multi-line command is pasted, trailing spaces after `\` break the line continuation, so curl runs without headers (401) and zsh reports `command not found: -H`. Tokens expire after 5 minutes; get a new one when you see 401.

```bash
TOKEN=$(curl -s localhost:8180/realms/helpdesk/protocol/openid-connect/token -d grant_type=password -d client_id=helpdesk-dev-cli -d username=admin -d password=local-only-password | jq -r .access_token)
curl -i -X POST localhost:8080/ask -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" -d '{"question":"What open tickets does acme have?","customer":"acme"}'
```

Or open http://localhost:5173 and sign in with the same user.

Expected (takes 20–60 s on the local model):

```
HTTP/1.1 200
X-Request-Id: 9dfc6a46-436e-470d-876d-c0cbea469930
{"answer":"The open ticket for acme is T-1001, subject \"VPN drops every 10 minutes\", status \"OPEN\", and priority \"HIGH\"."}
```

Other questions to try:

| Question | Exercises |
|---|---|
| `What is the status of ticket T-1003?` (customer `globex`) | MCP `getTicket` |
| `What tickets do we have?` (`initech`) | MCP `listTickets` |
| `Create a HIGH priority ticket: the badge reader at the entrance is broken.` (`initech`; the user needs `tickets-write`, e.g. `admin`) | MCP `createTicket`; other users are told they may not create tickets |
| `Show me the tickets of globex.` (`acme`) | the model may try, but a tool call for another customer is refused (`helpdesk_tool_denied_total`) |
| `My VPN keeps dropping, what should I try?` (any) | RAG only, no tool call |
| `What open tickets do we have, and how do I fix the first one?` (`acme`) | RAG + MCP `listOpenTickets` |
| any question for `globex` as `acme-agent` | 403 before the model is called |

Every question is asked for one `customer` (a JSON field, or the UI's dropdown).

Note the `X-Request-Id` header: it is the key of the stored row.

### 3. Verify the database

**Option A: SQL.** Postgres isn't published, so run `psql` inside the container:

```bash
# newest entry
docker compose exec postgres psql -U requestlog -d requestlog -x -c "SELECT * FROM request_log ORDER BY created_at DESC, id DESC LIMIT 1;"

# last 5, compact
docker compose exec postgres psql -U requestlog -d requestlog -c "SELECT request_id, status, duration_ms, created_at, left(question,40) FROM request_log ORDER BY created_at DESC LIMIT 5;"

# one request by its X-Request-Id
docker compose exec postgres psql -U requestlog -d requestlog -x -c "SELECT * FROM request_log WHERE request_id='<X-Request-Id>';"
```

Example row:

```
id          | 2
request_id  | 9dfc6a46-436e-470d-876d-c0cbea469930
question    | What open tickets does acme have?
answer      | The open ticket for acme is T-1001, ...
status      | SUCCESS
error_type  |
duration_ms | 23415
created_at  | 2026-11-15 12:30:17.593903+00
```

**Option B: MCP from Claude Code.** With `.mcp.json` enabled, ask Claude "show the last item in the request log" (calls `listRecentRequests`) or "get request `<id>`" (calls `getRequest`).

### Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `/mcp` lists no project servers | `.claude/settings.local.json` has `disabledMcpjsonServers`. Replace it with `enabledMcpjsonServers: ["tickets", "requestlog"]`, or run `claude mcp reset-project-choices`, then restart Claude Code. |
| MCP tool calls from Claude Code fail with 401 or time out | `.mcp.json` sends `Authorization: Bearer ${TICKETS_MCP_TOKEN}` / `${REQUEST_LOG_MCP_TOKEN}`: export the same values as compose (defaults `local-only-tickets-mcp-token`, `local-only-request-log-mcp-token`) before starting Claude Code. After a container restart, select the server in `/mcp` and choose **Reconnect**. |
| `401 Unauthorized` | Token missing, expired (5 minutes) or for another audience; get a new one. A broken multi-line paste also drops the header (see step 2). |
| `403 Forbidden` on `/ask` | The user's `customers` claim does not include that customer, or the role `helpdesk-agent` is missing. |
| `429 Too Many Requests` | Either the per-user limit (20 per minute) or all LLM slots are busy; wait for `Retry-After`. |
| Request answered but no row in `request_log` | Check `docker compose logs assistant` for `Request ... not stored` warnings. |

## Developer Q&A notes

- **`AssistantService.ask` visibility:** the method is `public`, but the class is package-private, so it is only reachable from other packages if the class is made public too. Least-visibility is the default style; widen it if another package needs the service or an interface is extracted.
- **KB path:** originally hardcoded; now externalised as `helpdesk.kb.location` so docs can be mounted without a rebuild.
- **Alternatives to `ApplicationRunner`:** `CommandLineRunner` (raw args), `@EventListener(ApplicationReadyEvent)`, `@PostConstruct`/`SmartInitializingSingleton` (runs before the web server starts, so no empty-store window but slower startup), persisting `SimpleVectorStore` to a file, or a real vector store (e.g. pgvector) with a separate ingestion job.
