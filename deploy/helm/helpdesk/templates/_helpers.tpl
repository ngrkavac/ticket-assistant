{{/* Chart name. */}}
{{- define "helpdesk.name" -}}
{{- .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{/* Release-scoped base name; component names append "-<component>". */}}
{{- define "helpdesk.fullname" -}}
{{- if contains .Chart.Name .Release.Name -}}
{{- .Release.Name | trunc 40 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name .Chart.Name | trunc 40 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{/* Name of one component's objects. Call with (dict "root" $ "component" "assistant"). */}}
{{- define "helpdesk.componentName" -}}
{{- printf "%s-%s" (include "helpdesk.fullname" .root) .component | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "helpdesk.selectorLabels" -}}
app.kubernetes.io/name: {{ include "helpdesk.name" .root }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "helpdesk.labels" -}}
{{ include "helpdesk.selectorLabels" . }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version | replace "+" "_" }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
app.kubernetes.io/part-of: helpdesk
{{- end -}}

{{/*
Image reference. Call with (dict "root" $ "image" .Values.x.image).
image.repository (full) wins over global.imageRegistry/image.name. A digest wins over the default
tags; only the component's own image.tag is kept next to it, for readability (repo:tag@digest).
*/}}
{{- define "helpdesk.image" -}}
{{- $repo := .image.repository | default (printf "%s/%s" .root.Values.global.imageRegistry .image.name) -}}
{{- if .image.digest -}}
{{- if .image.tag -}}
{{- printf "%s:%s@%s" $repo .image.tag .image.digest -}}
{{- else -}}
{{- printf "%s@%s" $repo .image.digest -}}
{{- end -}}
{{- else -}}
{{- printf "%s:%s" $repo (.image.tag | default .root.Values.global.imageTag | default .root.Chart.AppVersion) -}}
{{- end -}}
{{- end -}}

{{/* Env var from an existing Secret. Call with (dict "name" "X" "secret" "s" "key" "k" "optional" false). */}}
{{- define "helpdesk.secretEnv" -}}
- name: {{ .name }}
  valueFrom:
    secretKeyRef:
      name: {{ .secret }}
      key: {{ .key }}
      {{- if .optional }}
      optional: true
      {{- end }}
{{- end -}}

{{/* Tracing env (K8) shared by the Java services. */}}
{{- define "helpdesk.tracingEnv" -}}
- name: TRACING_SAMPLING_PROBABILITY
  value: {{ .Values.global.tracingSamplingProbability | quote }}
{{- with .Values.global.otlpEndpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ . | quote }}
{{- end }}
{{- end -}}

{{/*
Startup, readiness and liveness probes on the health groups (K7, T5.2).
Call with (dict "port" "http" "values" .Values.x); a missing startupProbe in values means none.
*/}}
{{- define "helpdesk.actuatorProbes" -}}
{{- with .values.startupProbe }}
startupProbe:
  httpGet: {path: /actuator/health/liveness, port: {{ $.port }}}
  periodSeconds: {{ .periodSeconds }}
  failureThreshold: {{ .failureThreshold }}
  timeoutSeconds: 3
{{- end }}
readinessProbe:
  httpGet: {path: /actuator/health/readiness, port: {{ .port }}}
  periodSeconds: {{ .values.readinessProbe.periodSeconds }}
  failureThreshold: {{ .values.readinessProbe.failureThreshold }}
  timeoutSeconds: 3
livenessProbe:
  httpGet: {path: /actuator/health/liveness, port: {{ .port }}}
  periodSeconds: {{ .values.livenessProbe.periodSeconds }}
  failureThreshold: {{ .values.livenessProbe.failureThreshold }}
  timeoutSeconds: 3
{{- end -}}

{{/* preStop pause, so endpoints drop the pod before it stops accepting connections. */}}
{{- define "helpdesk.lifecycle" -}}
{{- if .preStopSleepSeconds }}
lifecycle:
  preStop:
    sleep: {seconds: {{ .preStopSleepSeconds }}}
{{- end }}
{{- end -}}

{{/*
Pod-level settings shared by every component.
Call with (dict "root" $ "component" "assistant" "values" .Values.assistant).
*/}}
{{- define "helpdesk.podSpecCommon" -}}
{{- with .root.Values.global.imagePullSecrets }}
imagePullSecrets:
  {{- toYaml . | nindent 2 }}
{{- end }}
terminationGracePeriodSeconds: {{ .values.terminationGracePeriodSeconds }}
# T5.4: one ServiceAccount per component, with no API token mounted (no pod calls the API server).
serviceAccountName: {{ include "helpdesk.componentName" . }}
automountServiceAccountToken: false
securityContext:
  {{- include "helpdesk.podSecurityContext" . | nindent 2 }}
{{- with .values.nodeSelector }}
nodeSelector:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- with .values.tolerations }}
tolerations:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- with .values.affinity }}
affinity:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- if .root.Values.global.spreadAcrossNodes }}
topologySpreadConstraints:
  - maxSkew: 1
    topologyKey: kubernetes.io/hostname
    whenUnsatisfiable: ScheduleAnyway
    labelSelector:
      matchLabels:
        {{- include "helpdesk.selectorLabels" . | nindent 8 }}
{{- end }}
{{- end -}}

{{/*
Pod and container security contexts (T5.4): global.podSecurityContext / global.securityContext
(non-root, RuntimeDefault seccomp, no privilege escalation, read-only root filesystem, no
capabilities) with the component's own podSecurityContext / securityContext merged over them.
Call with (dict "root" $ "component" "assistant" "values" .Values.assistant).
*/}}
{{- define "helpdesk.podSecurityContext" -}}
{{- toYaml (mergeOverwrite (deepCopy .root.Values.global.podSecurityContext) (deepCopy (.values.podSecurityContext | default dict))) -}}
{{- end -}}

{{- define "helpdesk.securityContext" -}}
{{- toYaml (mergeOverwrite (deepCopy .root.Values.global.securityContext) (deepCopy (.values.securityContext | default dict))) -}}
{{- end -}}

{{/*
Ingress rule that lets the monitoring system scrape the given ports (networkPolicy.monitoring.from).
Renders nothing when that list is empty. Call with (dict "np" .Values.networkPolicy "ports" (list 9090)).
*/}}
{{- define "helpdesk.monitoringIngress" -}}
{{- if .np.monitoring.from -}}
- from:
    {{- toYaml .np.monitoring.from | nindent 4 }}
  ports:
    {{- range .ports }}
    - {protocol: TCP, port: {{ . }}}
    {{- end }}
{{- end -}}
{{- end -}}

{{/* ServiceAccount of one component. Call with (dict "root" $ "component" "assistant"). */}}
{{- define "helpdesk.serviceAccount" -}}
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: {{ include "helpdesk.componentName" . }}
  labels:
    {{- include "helpdesk.labels" . | nindent 4 }}
automountServiceAccountToken: false
{{- end -}}

{{/*
Writable /tmp for every container. It is a plain emptyDir, which Kubernetes does not mount noexec:
onnxruntime (assistant) unpacks and maps a native library there, which fails on a noexec /tmp.
It also keeps /tmp writable with readOnlyRootFilesystem (T5.4).
*/}}
{{- define "helpdesk.tmpVolume" -}}
- name: tmp
  emptyDir: {}
{{- end -}}

{{- define "helpdesk.tmpVolumeMount" -}}
- name: tmp
  mountPath: /tmp
{{- end -}}

{{/* PodDisruptionBudget. Call with (dict "root" $ "component" "assistant" "values" .Values.assistant). */}}
{{- define "helpdesk.pdb" -}}
{{- if .values.pdb.enabled }}
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ include "helpdesk.componentName" . }}
  labels:
    {{- include "helpdesk.labels" . | nindent 4 }}
spec:
  maxUnavailable: {{ .values.pdb.maxUnavailable }}
  selector:
    matchLabels:
      {{- include "helpdesk.selectorLabels" . | nindent 6 }}
{{- end }}
{{- end -}}

{{/* Service URLs inside the cluster. MCP clients use the base URL; the assistant appends /mcp (K6). */}}
{{- define "helpdesk.assistantUrl" -}}
http://{{ include "helpdesk.componentName" (dict "root" . "component" "assistant") }}:8080
{{- end -}}

{{- define "helpdesk.ticketServerUrl" -}}
http://{{ include "helpdesk.componentName" (dict "root" . "component" "ticket-mcp-server") }}:8081
{{- end -}}

{{- define "helpdesk.requestLogServerUrl" -}}
http://{{ include "helpdesk.componentName" (dict "root" . "component" "request-log-mcp-server") }}:8082
{{- end -}}

{{- define "helpdesk.uiUrl" -}}
http://{{ include "helpdesk.componentName" (dict "root" . "component" "ui") }}:8080
{{- end -}}

{{/* T3.6: Ollama URL the assistant uses: the in-chart Service, or ollama.url when ollama.enabled=false. */}}
{{- define "helpdesk.ollamaUrl" -}}
{{- if .Values.ollama.enabled -}}
http://{{ include "helpdesk.componentName" (dict "root" . "component" "ollama") }}:11434
{{- else -}}
{{- required "ollama.url is required when ollama.enabled=false" .Values.ollama.url -}}
{{- end -}}
{{- end -}}

{{/*
T2.7: JDBC URL of the tickets / request-log database: the in-chart CloudNativePG cluster
(postgres.mode=cloudnativepg; its read-write Service is "<name>-rw"), or the URL from the values
(postgres.mode=external, a managed Postgres).
*/}}
{{- define "helpdesk.ticketsDbUrl" -}}
{{- if eq .Values.postgres.mode "cloudnativepg" -}}
jdbc:postgresql://{{ include "helpdesk.componentName" (dict "root" . "component" "tickets-db") }}-rw:5432/tickets
{{- else -}}
{{- required "ticketServer.java.db.url is required" .Values.ticketServer.java.db.url -}}
{{- end -}}
{{- end -}}

{{- define "helpdesk.requestLogDbUrl" -}}
{{- if eq .Values.postgres.mode "cloudnativepg" -}}
jdbc:postgresql://{{ include "helpdesk.componentName" (dict "root" . "component" "request-log-db") }}-rw:5432/requestlog
{{- else -}}
{{- required "requestLogServer.db.url is required" .Values.requestLogServer.db.url -}}
{{- end -}}
{{- end -}}

{{/* Ollama settings shared by the server and the model-pull init container (read-only root filesystem: HOME is /tmp). */}}
{{- define "helpdesk.ollamaCommonEnv" -}}
- {name: HOME, value: /tmp}
- {name: OLLAMA_MODELS, value: /models}
{{- end -}}

{{/* Ollama resources, plus the GPUs when ollama.gpu.enabled. Call with .Values.ollama. */}}
{{- define "helpdesk.ollamaResources" -}}
{{- $r := deepCopy .resources -}}
{{- if .gpu.enabled -}}
{{- $limits := $r.limits | default dict -}}
{{- $_ := set $limits .gpu.resourceName (.gpu.count | int) -}}
{{- $_ := set $r "limits" $limits -}}
{{- end -}}
{{- toYaml $r -}}
{{- end -}}

{{/*
NetworkPolicy peers of a database: the CloudNativePG pods, or networkPolicy.postgres.<key>.to
(managed Postgres). Call with (dict "root" $ "key" "tickets" "component" "tickets-db").
*/}}
{{- define "helpdesk.postgresTo" -}}
{{- if eq .root.Values.postgres.mode "cloudnativepg" -}}
- podSelector:
    matchLabels:
      cnpg.io/cluster: {{ include "helpdesk.componentName" (dict "root" .root "component" .component) }}
{{- else -}}
{{- toYaml (index .root.Values.networkPolicy.postgres .key).to -}}
{{- end -}}
{{- end -}}

{{- define "helpdesk.postgresPort" -}}
{{- if eq .root.Values.postgres.mode "cloudnativepg" -}}5432{{- else -}}{{ (index .root.Values.networkPolicy.postgres .key).port }}{{- end -}}
{{- end -}}
