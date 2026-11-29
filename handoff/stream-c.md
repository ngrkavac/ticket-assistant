# Stream c handoff – 2026-11-29
## Done this session
- C11b [L] – `prod/c11b-security-network-ingress` (from `main` at cb4e4b8; C11a is merged)
- Earlier, already merged: C11a (PR #57, plan ticked in #58).

## Ready to push
### `prod/c11b-security-network-ingress` (base: `main`)
**PR title:** Helm: security contexts, ServiceAccounts, NetworkPolicies, Ingress with TLS, External Secrets, nginx security headers (C11b)

**PR body:**
Stream C, task C11b (T5.4, T5.5, T5.6, T5.7). No contract change (K1–K9 untouched).

**T5.4 security context and ServiceAccounts**
- `global.podSecurityContext` (`runAsNonRoot`, seccomp `RuntimeDefault`) and `global.securityContext` (no privilege escalation, `readOnlyRootFilesystem`, drop `ALL`) apply to every component. A component's own `podSecurityContext`/`securityContext` are merged over them (`mergeOverwrite`), so one key can be overridden. The images already use numeric non-root users (10001 Java/Python, 101 nginx, 65532 oauth2-proxy), so `runAsNonRoot` is verifiable by the kubelet.
- One ServiceAccount per component (`templates/serviceaccounts.yaml`), with `automountServiceAccountToken: false` on both the ServiceAccount and the pod.
- Read-only root: `/tmp` is already an `emptyDir` (C11a, not `noexec`). The UI also gets `emptyDir` mounts at `/var/cache/nginx` and `/etc/nginx/conf.d` (the entrypoint renders `default.conf` there).

**T5.5 NetworkPolicies** (`templates/networkpolicies.yaml`, `networkPolicy.enabled`, default on)
- Default deny (ingress and egress) for every pod of the release, plus DNS egress.
- Ingress controller → oauth2-proxy:4180 → ui:8080 → assistant:8080 → ticket:8081 and request-log:8082. The assistant also reaches Ollama, OTLP (only when `global.otlpEndpoint` is set) and the OIDC issuer. oauth2-proxy reaches the OIDC issuer. The Java ticket server and the request-log server reach Postgres. The Python ticket server has no egress at all.
- Destinations outside the release are values: `networkPolicy.{dns,ingressController,monitoring,oidc,ollama,otlp,postgres}`. Defaults: kube-dns in `kube-system`, `ingress-nginx` namespace, OIDC = any public address on 443 (private ranges excluded; narrow it or override it for an internal IdP), Ollama = namespace `ollama`. `monitoring.from` is empty (nobody may scrape) until A19 says who scrapes.
- The chart refuses to render when a needed destination is empty (Postgres, OTLP with an endpoint, ingress controller), so a policy never silently cuts a connection. `values-staging.yaml` and `values-prod.yaml` carry placeholder Postgres pod selectors (C11c replaces them).

**T5.6 Ingress and headers**
- `templates/ingress.yaml`: `publicHost` over TLS to `<release>-oauth2-proxy:4180`. `ingress.tls.clusterIssuer` sets the cert-manager annotation (`letsencrypt-staging`/`letsencrypt-prod` placeholders in the env files). For ingress-nginx: `proxy-read/send-timeout` 200 s, ssl-redirect, body size 64k.
- Timeout chain is now enforced by `validate.yaml`: `ingress.proxyTimeoutSeconds` (200) ≥ `oauth2Proxy.upstreamTimeout` (190s) ≥ nginx `proxy_read_timeout` (180s, unchanged).
- UI nginx (`ui/security-headers.conf`, included at server level and in the two locations that set their own `add_header`): CSP `default-src 'self'` (plus `script-src 'self'`, Google Fonts for `style-src`/`font-src`, `img-src 'self' data:`, `connect-src 'self'`, `object-src 'none'`, `base-uri`, `form-action`, `frame-ancestors 'none'`), `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: strict-origin-when-cross-origin`, `Permissions-Policy`, and HSTS (`max-age=15552000`, no `includeSubDomains`; browsers ignore it on plain-HTTP localhost). Headers the assistant sets itself are hidden on the API location (`proxy_hide_header`), so each header has one value.
- The inline theme script in `index.html` moved to `ui/public/theme-init.js`, so the CSP needs no `'unsafe-inline'` or hash.

**T5.7 External Secrets** (`templates/externalsecrets.yaml`, `externalSecrets.enabled`, default on)
- One `ExternalSecret` (`external-secrets.io/v1`, configurable) per Secret named under `secrets`: MCP tokens, request-log DB, tickets DB (Java only), oauth2-proxy. Each reads the store entry `<remotePrefix>/<entry>` (`mcp-tokens`, `request-log-db`, `tickets-db`, `oauth2-proxy`) with the property names from `values.yaml`. The migration users are fetched only with `externalSecrets.migrationCredentials=true`. `storeRef.name` and `remotePrefix` are required (set per environment). Set `externalSecrets.enabled=false` to provide the Secrets another way (Sealed Secrets, by hand). Nothing secret is in any values file.

**CI** (`deploy/helm/check.sh`): kubeconform now also uses the community CRD catalog for the ExternalSecrets, and the script gains four more guard cases (no Postgres destination, OTLP without destination, Ingress timeout too low, ExternalSecrets without a store), a check that every Deployment has the security settings, and a render with NetworkPolicies/Ingress/ExternalSecrets off.

**Verified locally**
- `deploy/helm/check.sh` (helm 3.17.3, kubeconform 0.7.0 via Docker, as in CI): lint clean; 33/33 resources valid for staging and prod, 32/32 for the Python variant, 21/21 with the new features off; all 8 guards refuse as expected.
- Built the UI image and ran it with `--read-only`, all capabilities dropped and writable tmpfs mounts only for `/tmp`, `/var/cache/nginx`, `/etc/nginx/conf.d`: nginx starts, all headers are present on `/`, `/assets`, `/healthz` and error responses. Loaded it in a browser: page renders, no CSP violation in the console (only the expected 502s from a fake assistant).
- Built the assistant image and ran it with `--read-only`, caps dropped and an exec-enabled `/tmp`: "Started AssistantApplication". The Python ticket server also starts read-only. oauth2-proxy runs read-only as 65532.
- `cd ui && npm run lint && npm test && npm run build` pass (24 tests).
- Not verified: no real cluster, so the NetworkPolicies, ExternalSecrets and cert-manager flow have not run against a CNI/ESO. The Java MCP images were not run read-only (same base image and `/tmp` as the assistant, and no natives).

**Needs from other streams / notes**
- Prometheus scraping (A19/B): set `networkPolicy.monitoring.from` to the monitoring namespace, otherwise nothing may reach 9090/8081/8082.
- Operators must have ESO (CRD `external-secrets.io/v1`, ESO ≥ 0.16, else set `externalSecrets.apiVersion`) and cert-manager installed.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

## In progress
none

## Next task
C11c – dependencies satisfied: yes (C11b is on its branch; merge it first, or branch from `prod/c11b-security-network-ingress` and say so in the PR text, because C11c edits the same chart files).

## Blocked on
nothing for C11c. C13 needs C11a/C11b (chart) and A20 (nightly eval). C14 is better after C11 and A19.

## Notes for the next session
- **Chart layout:** `deploy/helm/helpdesk/` (components, `serviceaccounts.yaml`, `networkpolicies.yaml`, `ingress.yaml`, `externalsecrets.yaml`, `_helpers.tpl`, `validate.yaml`), `deploy/helm/check.sh`, `.github/workflows/helm.yml`. Run the check locally without installing tools:
  `cd deploy/helm && HELM="docker run --rm -i -v $PWD:/w -w /w alpine/helm:3.17.3" KUBECONFORM="docker run --rm -i ghcr.io/yannh/kubeconform:v0.7.0" ./check.sh`
  Each new `fail`/`required` needs a guard case in `check.sh`.
- **C11c must update the NetworkPolicies** when it adds Ollama and Postgres: replace `networkPolicy.ollama.to` with the StatefulSet's pod selector (helper selectorLabels), and `networkPolicy.postgres.*.to` and the placeholder selectors in both env files with the real Postgres pods; add an ingress rule for the Ollama and Postgres pods (they get default-deny too, since they carry the chart's labels) and extend the `kubeconform` run if CRDs (CloudNativePG) are used. The Ollama StatefulSet needs the same `/tmp`/read-only thinking, and a writable model volume.
- **Docker tmpfs gotcha:** `docker run --tmpfs` is `noexec` by default; onnxruntime then fails with "failed to map segment from shared object". Use `--tmpfs /tmp:mode=1777,exec` for local read-only tests (Kubernetes `emptyDir` is exec and mode 0777).
- The inline theme script is now `ui/public/theme-init.js`; any new inline script or style in the UI breaks under the CSP (`script-src 'self'`; styles only from self and fonts.googleapis.com). Self-hosting the Inter font would let the Google Fonts exceptions go (optional follow-up).
- **C15 (README/HOW_IT_WORKS), collected from merged PRs:**
  - `/sse` became `/mcp`: the curl and MCP Inspector examples change to `http://localhost:8081/mcp` and `http://localhost:8082/mcp`.
  - The Rust server is a legacy SSE reference (D2): not deployed, and only usable with SSE clients and the contract tests.
  - Document `OLLAMA_NUM_PREDICT` (default 1024; -1 = no cap).
  - The `Customer:` line, and the model calling `listCustomers` (A8).
  - `createTicket` needs the `tickets-write` role (A9).
  - The assistant starts without the MCP servers (lazy start, reconnects by itself, A15).
  - The Helm chart (`deploy/helm/helpdesk`, `check.sh`), its security model (NetworkPolicies, External Secrets, Ingress) and the UI security headers/CSP.
- **Optional compose follow-ups:** drop the assistant's `depends_on: request-log-mcp-server` (lazy MCP start, A15). The E2E smoke could set `OLLAMA_NUM_PREDICT=256` for the assistant.
- The worktree guard rejects compound Bash commands (`&&` chains with heredocs, python heredocs). Use the Write/Edit tools for files and keep Bash commands simple.
- Docker images `alpine/helm:3.17.3`, `ghcr.io/yannh/kubeconform:v0.7.0` and `rhysd/actionlint:1.7.7` are pulled locally. The `ui/node_modules` of this worktree is ignored by git.
