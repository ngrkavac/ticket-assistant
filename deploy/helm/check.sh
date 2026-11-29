#!/usr/bin/env bash
# Checks the Helm chart: helm lint and kubeconform (schema validation of the rendered manifests)
# for every environment, plus the chart's own guards. Used by CI (.github/workflows/helm.yml) and
# locally:
#   deploy/helm/check.sh
# Needs helm and kubeconform on PATH (or HELM / KUBECONFORM set to commands that run them).
# kubeconform downloads the Kubernetes JSON schemas, so it needs network access.
set -euo pipefail

cd "$(dirname "$0")"
HELM=${HELM:-helm}
KUBECONFORM=${KUBECONFORM:-kubeconform}
# Oldest Kubernetes version the chart supports (Chart.yaml kubeVersion is >=1.30).
K8S_VERSION=${K8S_VERSION:-1.30.0}
chart=helpdesk
# Schemas: Kubernetes' own, plus the community CRD catalog for the ExternalSecrets (external-secrets.io).
KC_ARGS="-strict -summary -kubernetes-version $K8S_VERSION -schema-location default -schema-location https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json"

for env in staging prod; do
  values="$chart/values-$env.yaml"
  echo "== $env: helm lint"
  $HELM lint --strict "$chart" -f "$values"
  echo "== $env: kubeconform"
  $HELM template helpdesk "$chart" -f "$values" --kube-version "$K8S_VERSION" \
    | $KUBECONFORM $KC_ARGS
done

# Each case must fail to render, with the expected message.
expect_failure() {
  local name=$1 pattern=$2
  shift 2
  local out
  if out=$($HELM template helpdesk "$chart" "$@" 2>&1); then
    echo "FAIL: $name rendered, but should have been refused"
    exit 1
  fi
  if ! grep -q -- "$pattern" <<<"$out"; then
    echo "FAIL: $name failed without the expected message ($pattern):"
    echo "$out"
    exit 1
  fi
  echo "ok: $name is refused"
}

echo "== guards"
expect_failure "defaults without an environment file" "is required"
expect_failure "Ollama capacity exceeded" "Ollama capacity exceeded" \
  -f "$chart/values-prod.yaml" --set assistant.hpa.maxReplicas=10
expect_failure "Rust ticket server" "must be java or python" \
  -f "$chart/values-prod.yaml" --set ticketServer.implementation=rust
expect_failure "python with several replicas" "must be 1 for the python" \
  -f "$chart/values-prod.yaml" --set ticketServer.implementation=python

expect_failure "NetworkPolicy without a Postgres destination" "networkPolicy.postgres.requestLog.to is required" \
  -f "$chart/values-prod.yaml" --set 'networkPolicy.postgres.requestLog.to=null'
expect_failure "tracing without an OTLP destination" "networkPolicy.otlp.to is required" \
  -f "$chart/values-prod.yaml" --set global.otlpEndpoint=http://otel:4318
expect_failure "Ingress timeout below oauth2-proxy's" "ingress.proxyTimeoutSeconds" \
  -f "$chart/values-prod.yaml" --set ingress.proxyTimeoutSeconds=120
expect_failure "ExternalSecrets without a store" "externalSecrets.storeRef.name is required" \
  -f "$chart/values-prod.yaml" --set externalSecrets.storeRef.name=

expect_failure "untagged Ollama model" "must carry a tag" \
  -f "$chart/values-prod.yaml" --set ollama.model=llama3.1
expect_failure "Ollama without a registry destination" "networkPolicy.ollamaRegistry.to is required" \
  -f "$chart/values-prod.yaml" --set 'networkPolicy.ollamaRegistry.to=null'
expect_failure "external Ollama without a URL" "ollama.url is required" \
  -f "$chart/values-prod.yaml" --set ollama.enabled=false
expect_failure "knowledge base over the size guard" "over assistant.kb.maxBytes" \
  -f "$chart/values-prod.yaml" --set assistant.kb.maxBytes=100
expect_failure "knowledge base file that is not markdown" "must end in .md" \
  -f "$chart/values-prod.yaml" --set 'assistant.kb.files.notes\.txt=hello'
expect_failure "unknown Postgres mode" "postgres.mode must be" \
  -f "$chart/values-prod.yaml" --set postgres.mode=rds
expect_failure "CloudNativePG without the API server address" "networkPolicy.kubeApi.to is required" \
  -f "$chart/values-prod.yaml" --set postgres.mode=cloudnativepg
expect_failure "CloudNativePG backups without a destination" "backup.destinationPath is required" \
  -f "$chart/values-staging.yaml" --set postgres.cloudnativepg.backup.destinationPath=
expect_failure "restore without a new archive name" "needs backup.serverNameSuffix" \
  -f "$chart/values-staging.yaml" --set postgres.cloudnativepg.recovery.enabled=true
expect_failure "prod profile without migration credentials" "migrationCredentials must be true" \
  -f "$chart/values-prod.yaml" --set externalSecrets.migrationCredentials=false
expect_failure "PodMonitors without a scraper allowed by the NetworkPolicies" "networkPolicy.monitoring.from is required" \
  -f "$chart/values-prod.yaml" --set 'networkPolicy.monitoring.from=null'

echo "== alerts and metrics"
# The chart's copy of the alert rules must stay identical to deploy/observability/prometheusrule.yaml.
if [ -f ../observability/prometheusrule.yaml ]; then
  diff ../observability/prometheusrule.yaml "$chart/alerts/prometheusrule.yaml" \
    || { echo "FAIL: $chart/alerts/prometheusrule.yaml differs from deploy/observability/prometheusrule.yaml"; exit 1; }
  echo "ok: chart alert rules equal deploy/observability/prometheusrule.yaml"
fi
rendered=$($HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --kube-version "$K8S_VERSION")
alerts_in_file=$(grep -c -- '- alert: ' ../observability/prometheusrule.yaml || true)
alerts_rendered=$(grep -c -- '- alert: ' <<<"$rendered" || true)
[ "$alerts_in_file" -gt 0 ] && [ "$alerts_in_file" = "$alerts_rendered" ] \
  || { echo "FAIL: $alerts_rendered of $alerts_in_file alerts rendered"; exit 1; }
echo "ok: PrometheusRule renders all $alerts_rendered alerts"
[ "$(grep -c '^kind: PodMonitor' <<<"$rendered")" = 3 ] || { echo "FAIL: expected 3 PodMonitors in prod"; exit 1; }
echo "ok: 3 PodMonitors (assistant, ticket server, request-log server)"
# The assistant gets the context size Ollama serves and the KB chunk warning (A21).
grep -A1 'name: OLLAMA_NUM_CTX' <<<"$rendered" | grep -q '"8192"' \
  || { echo "FAIL: OLLAMA_NUM_CTX is not 8192"; exit 1; }
grep -A1 'name: KB_MAX_CHUNKS_WARN' <<<"$rendered" | grep -q '"1000"' \
  || { echo "FAIL: KB_MAX_CHUNKS_WARN is not 1000"; exit 1; }
echo "ok: OLLAMA_NUM_CTX and KB_MAX_CHUNKS_WARN reach the assistant"
# Every variable the servers' ProdConfigGuards require must be in the rendered Deployments.
for var in OIDC_ISSUER_URI OIDC_AUDIENCE OLLAMA_URL TICKETS_MCP_URL TICKETS_MCP_TOKEN REQUEST_LOG_MCP_URL \
  REQUEST_LOG_MCP_TOKEN TICKETS_DB_URL TICKETS_DB_USER TICKETS_DB_PASSWORD TICKETS_DB_MIGRATION_USER \
  TICKETS_DB_MIGRATION_PASSWORD REQUEST_LOG_DB_URL REQUEST_LOG_DB_USER REQUEST_LOG_DB_PASSWORD \
  REQUEST_LOG_DB_MIGRATION_USER REQUEST_LOG_DB_MIGRATION_PASSWORD MCP_SERVICE_TOKEN; do
  grep -q "name: $var\$" <<<"$rendered" || { echo "FAIL: $var is not set by the chart (ProdConfigGuard)"; exit 1; }
done
echo "ok: the chart sets every variable of the ProdConfigGuards"

echo "== knowledge base"
# The chart's demo KB must stay identical to the one built into the assistant image.
if [ -d ../../assistant/src/main/resources/kb ]; then
  diff -r ../../assistant/src/main/resources/kb "$chart/kb" \
    || { echo "FAIL: $chart/kb differs from assistant/src/main/resources/kb"; exit 1; }
  echo "ok: chart KB equals the image KB"
fi
# A KB change must change the checksum that rolls the assistant pods.
before=$($HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" | grep 'checksum/kb')
after=$($HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --set 'assistant.kb.files.faq\.md=# FAQ' | grep 'checksum/kb')
[ -n "$before" ] && [ "$before" != "$after" ] || { echo "FAIL: KB change did not change checksum/kb"; exit 1; }
echo "ok: a KB change changes checksum/kb"

echo "== Ollama and Postgres variants"
echo "-- in-cluster Postgres in prod, backups, restore"
$HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --kube-version "$K8S_VERSION" \
  --set postgres.mode=cloudnativepg --set 'networkPolicy.kubeApi.to[0].ipBlock.cidr=10.96.0.1/32' \
  --set postgres.cloudnativepg.backup.destinationPath=s3://bucket/prod \
  | $KUBECONFORM $KC_ARGS
$HELM template helpdesk "$chart" -f "$chart/values-staging.yaml" --kube-version "$K8S_VERSION" \
  --set postgres.cloudnativepg.recovery.enabled=true --set postgres.cloudnativepg.backup.serverNameSuffix=-r1 \
  --set 'postgres.cloudnativepg.recovery.targetTime=2026-12-01 08:15:00+00' \
  | $KUBECONFORM $KC_ARGS
# CloudNativePG: the owner is the migration user (own Secret), the application is a managed role.
cnpg=$($HELM template helpdesk "$chart" -f "$chart/values-staging.yaml" --kube-version "$K8S_VERSION")
for want in "name: helpdesk-tickets-db-owner" "name: helpdesk-request-log-db-owner" "managed:" "name: tickets_app" "name: requestlog_app"; do
  grep -q -- "$want" <<<"$cnpg" || { echo "FAIL: CloudNativePG render lacks '$want'"; exit 1; }
done
echo "ok: CloudNativePG owner Secrets and application roles"
echo "-- external Ollama"
$HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --kube-version "$K8S_VERSION" \
  --set ollama.enabled=false --set ollama.url=http://ollama.ollama:11434 \
  | $KUBECONFORM $KC_ARGS
echo "-- Ollama without a model pull, knowledge base from the image"
$HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --kube-version "$K8S_VERSION" \
  --set ollama.pullModel=false --set assistant.kb.enabled=false \
  | $KUBECONFORM $KC_ARGS

echo "== security settings"
# Every container must run non-root with a read-only root filesystem and no capabilities.
rendered=$($HELM template helpdesk "$chart" -f "$chart/values-prod.yaml" --kube-version "$K8S_VERSION")
for setting in "readOnlyRootFilesystem: true" "allowPrivilegeEscalation: false" "runAsNonRoot: true" \
  "automountServiceAccountToken: false"; do
  deployments=$(grep -c '^kind: Deployment' <<<"$rendered")
  found=$(grep -c -- "$setting" <<<"$rendered")
  # Pod-level and container-level settings appear once per Deployment (the ServiceAccounts add
  # one more automountServiceAccountToken each).
  if [ "$found" -lt "$deployments" ]; then
    echo "FAIL: '$setting' found $found times for $deployments Deployments"
    exit 1
  fi
  echo "ok: $setting ($found)"
done

echo "== without NetworkPolicies, Ingress and ExternalSecrets"
$HELM template helpdesk "$chart" -f "$chart/values-staging.yaml" --kube-version "$K8S_VERSION" \
  --set networkPolicy.enabled=false --set ingress.enabled=false --set externalSecrets.enabled=false \
  | $KUBECONFORM $KC_ARGS

echo "== python variant"
$HELM template helpdesk "$chart" -f "$chart/values-staging.yaml" --kube-version "$K8S_VERSION" \
  --set ticketServer.implementation=python \
  | $KUBECONFORM $KC_ARGS
