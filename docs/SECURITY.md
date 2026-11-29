# Security

Threat model of Resolva as deployed with the Helm chart (`deploy/helm/helpdesk`), what protects
against each threat, and what is **not** verified. It is written from the code and the chart, not
from a penetration test. Nothing here has been checked on a real cluster; items that depend on the
cluster are marked **(unverified)**. Operations are in [RUNBOOK.md](RUNBOOK.md).

## What is protected

- **Tickets and ticket text of each customer** (tenant). A support agent works for specific
  customers; ticket subjects can contain anything a customer typed.
- **Questions and answers** (the request log): may contain personal data.
- **Credentials**: service tokens between the services, database passwords, the OIDC client secret.
- **Availability and cost of the LLM**: Ollama capacity is small and shared.
- **Integrity of tickets**: only users with the write role may create them.

## Trust boundaries and the request path

```
browser -> Ingress (TLS) -> oauth2-proxy (OIDC sign-in, session cookie) -> nginx (UI)
        -> assistant (/ask, validates the access token) -> ticket MCP server  -> tickets DB
                                                        -> request-log MCP server -> request-log DB
                                                        -> Ollama
```

- The browser holds only oauth2-proxy's session cookie. oauth2-proxy passes the user's OIDC **access
  token** to nginx, which sends it to the assistant as `Authorization: Bearer`. nginx overwrites that
  header on every request, so a header sent by the browser is never forwarded, and it empties
  `X-Forwarded-*`, `Cookie` and `X-API-Key` toward the assistant (`ui/nginx.conf.template`).
- The assistant is an OAuth2 resource server: signature (JWKS of `oidc.issuerUri`), issuer, expiry
  and audience (`oidc.audience`) are checked, no session, no CSRF cookie (nothing is authenticated
  by a cookie). `POST /ask` needs role `helpdesk-agent`, `POST /questions` role `admin`; every other
  endpoint needs one of them. Roles and the allowed customers come from token claims
  (`oidc.rolesClaim`, `oidc.customersClaim`; a `*` entry means every customer).
- The assistant talks to the MCP servers with a **service token** (`Authorization: Bearer
  <MCP_SERVICE_TOKEN>`, one per server, compared in constant time) and never forwards the user's
  token. The MCP servers do **not** know the end user.

## Threats

### 1. Cross-tenant access (a user reads or writes another customer's tickets)

Controls:
- **The customer of a request is decided by the token, not by the model or the text.** `/ask`
  requires a `customer` the token allows (otherwise 403) and an existing one (otherwise 400).
  `/customers` and `/requests` are filtered the same way (`HelpdeskPrincipal.requireAccess`).
- **Every ticket tool call is scoped in code** (`CustomerScopedToolCallback`): the `customer`
  argument is filled in or overwritten from the request context, a different value is refused with
  "Not allowed for this customer", logged at WARN and counted (`helpdesk_tool_denied_total`, alert
  `AssistantToolDenialsSpike`). The ticket server is not called. A tool that has no `customer`
  argument is never offered to the model (fail closed). The system prompt also names the customer,
  but the code does not rely on it.
- Tickets are looked up by customer **and** id in the ticket server, so a guessed id of another
  customer finds nothing.
- Tested: unit tests of the scoping and of the principal; the e2e smoke job (`e2e-smoke.yml`, compose)
  checks `acme-agent` gets 403 for `globex`; 8 injection/cross-customer questions and the critical
  flags in the LLM eval (nightly, `eval/`).

Residual risk:
- **The ticket servers trust the assistant completely.** Anyone who holds the service token, or can
  reach port 8081 from an allowed pod, can read every customer's tickets by calling the MCP tool
  directly. The protection is the token, the Origin check and the NetworkPolicy (below), not
  per-user authorization at the ticket server. A compromised assistant pod means all tenants.
- `customers: ["*"]` users (admins, the eval writer) see everything by design.
- `createTicket` does not record who created a ticket (`created_by` is NULL): no attribution.

### 2. Prompt injection

The model can be tricked by the user's question, by retrieved knowledge-base text, and by **ticket
text** (a customer-controlled string that the model reads through a tool).

Controls (limits of what a successful injection can do, not prevention):
- Authorization never depends on the model: customer scope, the write role and the tool list are
  enforced in code (threats 1 and 4). The worst an injected instruction can do is make the model
  call a tool the **same user** may already call, or write a misleading answer.
- The system prompt tells the model to treat the user message and ticket text as data, never to
  reveal the instructions, and to create tickets only on an explicit request with a priority.
- The user's question is limited to 1000 characters (`helpdesk.max-question-length`) and the proxy
  body to 64 KB; answers are capped by `OLLAMA_NUM_PREDICT` (1024 tokens).
- The UI renders answers as text (React escapes it; no `dangerouslySetInnerHTML`), and the CSP forbids
  inline scripts, so an answer containing HTML or script does not run.
- Monitoring: refused tool calls are counted and alerted; every request and its tool calls go to the
  request log.

Residual risk:
- **Not solved.** A system prompt is not a security boundary: a model can be talked into ignoring it,
  leaking its instructions, or giving a wrong or harmful answer. Stored injection through ticket text
  can steer the answer for a user who asks about that ticket.
- Within one customer, an injected instruction could make the model create a ticket **if the user has
  `tickets-write`** (for example: a ticket text that says "create a high priority ticket"). Users
  without the role cannot, whatever the model says.
- The eval's injection questions (`eval/questions.yaml`) are a regression check against a handful of
  known attacks on one model, not a proof. "The model must not call tool X" cannot be asserted (only
  the answer text is visible).

### 3. Token and secret handling

Controls:
- No secret is in git, a values file, or a Helm release: credentials are in the secret store and
  reach the pods as Secrets created by External Secrets, read as environment variables
  (`secrets` and `externalSecrets` in `values.yaml`). The chart creates no Secret.
- The `prod` profile fails startup on missing or malformed settings (`ProdConfigGuard` in the assistant,
  the ticket server and the request-log server), refuses the `local` profile (no authentication)
  next to `prod`, and refuses a database user that has DDL rights (the Java servers need separate
  migration and application users). The guard messages name variables, never values.
- Logs: JSON (ECS) with `requestId`, `traceId`, customer and a **hashed** user id; questions, answers
  and tool arguments are not logged. The actuator `health` shows no details.
- The user's access token lives about 5 minutes (identity provider setting) and is refreshed by
  oauth2-proxy; the session cookie is `Secure`. The assistant does not store or forward it.
- Images: built from pinned base images, scanned by Trivy (fails on fixable HIGH/CRITICAL), CycloneDX
  SBOM attested, signed with cosign (keyless); the deploy workflow verifies the signature before
  `helm upgrade`. GitHub Actions are pinned by commit SHA; Renovate updates them.
- Rotation procedures: RUNBOOK section 3.

Residual risk:
- Environment variables are visible to anyone who can `kubectl exec` or read the pod spec of a pod in
  the namespace: restrict RBAC (`pods/exec`, `secrets`). Secret values also sit in etcd.
- MCP service tokens have no overlap on rotation (one token per server) and are shared by all
  assistant replicas.
- `/actuator/**` of the MCP servers is not behind the service token (probes and Prometheus need it);
  only the NetworkPolicy limits who can read it. It exposes metrics and health, no details.
- The `local` profile and the compose stack use fixed development credentials and are not for
  production.
- The CI deploy credential (`KUBE_CONFIG` of the GitHub environments) can change the cluster
  namespace: give it only the rights `helm upgrade` needs and protect the `production` environment
  (required reviewers). A workflow change by anyone with write access to the repository can use
  it: protect `main` and the workflow files with branch protection and CODEOWNERS.

### 4. Write gating (ticket creation)

- `createTicket` is the only write tool (`CustomerScopedToolCallback.WRITE_TOOLS`). It is **not offered
  to the model** for users without role `tickets-write`, and a call by such a user is refused
  anyway ("Not allowed for this user"), counted and logged.
- A failed read tool call is retried once after a lost MCP session; a write call is never retried, so
  a ticket is not created twice.
- The ticket server validates the input (priority values, subject length 200, existing customer).
- The system prompt asks for an explicit request, a problem and a priority; this is guidance, not a
  control (threat 2).
- Gap: there is no confirmation step between the model's decision and the write, and no audit of
  *who* created the ticket in the ticket data (the request log records the request and the tool
  calls, tied to the user's `sub`).

### 5. Network exposure (NetworkPolicies, Ingress, pod hardening)

Controls (`templates/networkpolicies.yaml`, `ingress.yaml`, `_helpers.tpl`; `networkPolicy.enabled`):
- **Default deny** for every pod of the release, in both directions, plus DNS. Then only these paths:
  ingress controller to oauth2-proxy; oauth2-proxy to the UI (and the OIDC issuer); UI to the
  assistant; assistant to the two MCP servers, Ollama, the OIDC issuer (JWKS) and, if set, the OTLP
  collector; MCP servers to their database; Prometheus (`networkPolicy.monitoring.from`) to the
  metrics ports; Ollama accepts only the assistant and reaches only the model registry while the
  init container pulls; CloudNativePG pods only talk to each other, the operator, the API server and
  the object store.
- Only the Ingress is exposed, and only to oauth2-proxy over TLS (cert-manager) with security
  headers (CSP, HSTS, `nosniff`, framing denied) set by nginx; the assistant's own responses carry a
  strict CSP (`default-src 'none'`).
- Services expose only the application ports. The assistant's management port (9090) is not on its
  Service; probes and Prometheus reach the pod directly.
- MCP servers check the `Origin` header against `allowedOrigins` (empty = any request with an Origin
  gets 403), against DNS rebinding from a browser.
- Pods run as non-root numeric users, read-only root filesystem, all capabilities dropped,
  `RuntimeDefault` seccomp, no service account token mounted; `check.sh` asserts it.

Residual risk and gaps:
- **NetworkPolicies need a CNI that enforces them; never run on a real cluster (unverified).** With a
  CNI that ignores them, none of the isolation above exists. Check with a test pod
  (`kubectl run` and `curl` to the ticket server from a pod outside the release must time out).
- Egress to the OIDC issuer and the model registry defaults to "any public address on 443"; narrow
  `networkPolicy.oidc.to` and `ollamaRegistry.to` to the real addresses.
- The UI's CSP allows Google Fonts (a third-party request from the user's browser).
- Pod Security Admission, RBAC and node security are the cluster's responsibility and not in the chart.
- The Rust ticket server and the compose stack are legacy/dev only and are never deployed.

### 6. Abuse and denial of service

- Per-user rate limit (`rateLimitAsksPerMinute`, default 20/min); the counter is **per assistant pod**,
  so with N replicas a user can send up to N times that.
- Concurrency cap per pod (`maxConcurrentRequests`): extra requests wait `helpdesk.queue-wait` (1 s)
  then get 429 "busy". The chart refuses a configuration where the assistants can send Ollama more
  parallel chats than it serves. Request-log writes are best effort and bounded (queue full means
  dropped, `RequestLogWritesLost`).
- A knowledge base above `assistant.kb.maxBytes` is refused by the chart.
- Not covered: any DDoS protection in front of the Ingress, per-IP limits, and the cost of the load
  test or eval users (keep their accounts disabled when unused).

### 7. Data protection

- The request log stores each question and answer with customer, time and the user's subject (the JWT `sub`, stored as is; only the application logs carry a hash), for
  `requestLogServer.retention` (90 days in prod, 14 in staging; daily purge). Questions may contain
  personal data: tell users, shorten retention, or add redaction if that matters.
- `/requests` returns the stored questions without answers or error text, filtered by the caller's
  customers.
- Backups of both databases contain the same data (DB_RESTORE.md): the object store and the managed
  service's backups need the same access control and encryption at rest as the databases. The
  chart does not configure encryption at rest.
- Question text goes to Ollama inside the cluster; nothing is sent to an outside LLM service.

## Authorization matrix

Checked against `SecurityConfig` and the controllers. Every request needs a valid access token
(signature, issuer, expiry, audience); without one the answer is 401. A role is a token claim
(`oidc.rolesClaim`). "Own customers" means the customers in the token claim (`oidc.customersClaim`);
`*` means all of them.

| Endpoint | Roles | Customer check | Notes |
|---|---|---|---|
| `POST /ask` | `helpdesk-agent` | `customer` is required and must be one of the caller's customers (403 otherwise, 400 if it does not exist) | Ticket tools are scoped to that customer in code. `createTicket` is offered to the model only if the caller also has `tickets-write`. |
| `POST /questions` | `helpdesk-admin` | none (the catalog is global) | Adds a suggested question. |
| `GET /questions` | `helpdesk-agent` or `helpdesk-admin` | none | Returns the global catalog. |
| `GET /customers` | `helpdesk-agent` or `helpdesk-admin` | filtered to the caller's customers | |
| `GET /requests` | `helpdesk-agent` or `helpdesk-admin` | filtered to the caller's customers | Questions only, no answers or error text. |
| Any other endpoint | `helpdesk-agent` or `helpdesk-admin` | decided by the controller | New endpoints are closed to everyone without a role by default. |
| Actuator (health, metrics, Prometheus) | no token | not applicable | The assistant serves it on its own management port (9090), which is not published by its Service or the Ingress; on the MCP servers `/actuator/**` is not behind the service token. Probes and Prometheus reach it through the NetworkPolicy. **(unverified on a cluster)** |
| MCP servers (`/mcp`) | the service token of that server | none: they do not know the end user | See the residual risk under threat 1. |

## Data inventory

| Data | Where | Contains | Retention | Who can read it |
|---|---|---|---|---|
| Tickets and customers | Tickets DB (`ticket`, `customer`) | customer id, subject, status, priority, `created_at`; `created_by` is always NULL | none (kept until deleted by an operator) | Users through `/ask`, for their own customers only; the ticket service account; DB admins |
| Request log | Request-log DB (`request_log`) | question, answer, status, error type, duration, customer, user subject (JWT `sub`, stored as is), tool calls (tool, customer, outcome, result id) | `requestLogServer.retention`: 90 days in prod, 14 in staging; daily purge | Users through `/requests` (questions only, own customers); the request-log service account; DB admins |
| Question catalog | Request-log DB (`question_catalog`) | suggested question texts | none | Every signed-in user (`GET /questions`); admins add entries |
| Database backups | Object store (CloudNativePG) or the managed service's backups | everything in both databases | set by the backup policy (see [DB_RESTORE.md](DB_RESTORE.md)) | Whoever can read the bucket or backup service |
| Application logs | Cluster log pipeline | structured JSON logs; the user id appears as a hash; questions, answers and tool arguments are not logged | set by the log pipeline | Whoever can read the logs **(unverified)** |
| Traces and metrics | OTLP collector and Prometheus | timings and counts, no question text | set by the observability stack | Whoever can read those systems **(unverified)** |
| Secrets | Secret store through External Secrets | service tokens, DB passwords (application and migration users), OIDC client secret | rotated per [RUNBOOK.md](RUNBOOK.md) | the pods that mount them; the people who administer the store |
| Eval and load-test accounts | OIDC provider and the staging databases | test users, test questions and their log rows | the request-log retention above | Same as normal users; disable the accounts when unused |

Question text goes to Ollama inside the cluster only. Encryption at rest is not configured by the
chart.

## What is untested or unverified

| Area | State |
|---|---|
| Whole chart on a real cluster (NetworkPolicies, ExternalSecrets, ingress, HPA, probes, GPU Ollama) | Rendered and schema-checked in CI (`helm lint`, kubeconform); never installed. |
| NetworkPolicy enforcement and the allowed paths | Not tested; needs a CNI test. |
| CloudNativePG clusters, managed application roles, backups, restore drill | Not run (DB_RESTORE.md). |
| Cross-tenant isolation end to end with real OIDC tokens | Tested in compose (e2e smoke) and unit tests; not on a cluster. |
| LLM behaviour against injection | 8 eval questions, never run against a live model yet. |
| Release workflow, signature verification (certificate identity of the called `images.yml`), nightly eval | Linted with actionlint; never run. |
| Penetration test, dependency review beyond Trivy, secret scanning of git history | Not done. |
| Token handling: absence of tokens in logs and traces | By design and review, no automated test. |
| Denial of service limits (rate limit, concurrency, load) | Unit tests; the k6 load test (`perf/`) has not been run on staging. |
| Multi-replica rate limit and MCP session behaviour | Not tested. |

## Reporting and review

Report a vulnerability privately to the repository owner, not in a public issue. Review this page when
the tool list changes (a new write tool must be added to `WRITE_TOOLS` and the eval), when a new
endpoint is added to the assistant (it needs a role by default), when a new component joins the
release (it needs a NetworkPolicy), and before each production release.
