{{/*
Expand the name of the chart.
*/}}
{{- define "argus-agent.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully-qualified app name.
Truncates at 63 characters because some Kubernetes name fields are limited.
*/}}
{{- define "argus-agent.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Chart label: name-version
*/}}
{{- define "argus-agent.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels applied to every resource.
*/}}
{{- define "argus-agent.labels" -}}
helm.sh/chart: {{ include "argus-agent.chart" . }}
app.kubernetes.io/name: {{ include "argus-agent.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels (used in matchLabels — must be stable across upgrades).
*/}}
{{- define "argus-agent.selectorLabels" -}}
app.kubernetes.io/name: {{ include "argus-agent.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Image reference helper: registry/image:tag
*/}}
{{- define "argus-agent.image" -}}
{{- $reg := .Values.image.registry -}}
{{- $img := index .Values .component "image" -}}
{{- $tag := index .Values .component "tag" -}}
{{- if $reg -}}
{{- printf "%s/%s:%s" $reg $img $tag -}}
{{- else -}}
{{- printf "%s:%s" $img $tag -}}
{{- end -}}
{{- end }}
