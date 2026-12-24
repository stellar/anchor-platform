#!/usr/bin/env bash
#
# Lints, renders and validates every chart in helm-charts/. Needs helm and kubeconform.
#
# Usage: scripts/ci/check-helm-charts.sh [charts-dir]

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHARTS_DIR="${1:-$(cd "$SCRIPT_DIR/../.." && pwd)/helm-charts}"
GATEWAY_VALUES="$SCRIPT_DIR/helm-gateway-values.yaml"
KUBERNETES_VERSION="1.34.0"
# Schemas of the Gateway API and external-secrets resources, pinned to a commit.
CRD_SCHEMAS="https://raw.githubusercontent.com/datreeio/CRDs-catalog/949aa8790a8382b195262b7b0655f7c91989fb62/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json"

RENDERED="$(mktemp)"
trap 'rm -f "$RENDERED"' EXIT

# check <chart> <helm values flags...>
check() {
  local chart="$1"
  shift
  helm lint --strict "$chart" "$@" || return 1
  helm template --debug "$chart" "$@" >"$RENDERED" || { cat "$RENDERED"; return 1; }
  if ! grep -q '^kind: ' "$RENDERED"; then
    echo "No resource was rendered"
    return 1
  fi
  # Read from stdin: kubeconform silently skips files without a .yaml or .json extension.
  # A wrong type, such as a boolean env value, is valid YAML: only the schema catches it.
  kubeconform -strict -summary -kubernetes-version "$KUBERNETES_VERSION" \
    -schema-location default -schema-location "$CRD_SCHEMAS" - <"$RENDERED"
}

check_gateway() {
  check "$@" || return 1
  local kind
  for kind in Gateway HTTPRoute; do
    if ! grep -qx "kind: $kind" "$RENDERED"; then
      echo "No $kind was rendered with $GATEWAY_VALUES"
      return 1
    fi
  done
}

failed=()
found=0
# Every directory is a chart: one without a Chart.yaml fails the lint instead of being skipped.
for chart in "$CHARTS_DIR"/*/; do
  [ -d "$chart" ] || continue
  found=1
  chart="${chart%/}"
  name="$(basename "$chart")"
  flags=(-f "$chart/values.yaml")

  # Required secrets have no committed default: generate them, as helm-charts/README.md does.
  for secret in $(sed -nE 's/^([a-z0-9_]+_secret): ""$/\1/p' "$chart/values.yaml"); do
    flags+=(--set-string "$secret=$(openssl rand -hex 32)")
  done

  echo "=== $name"
  check "$chart" "${flags[@]}" || failed+=("$name")

  if grep -q '^httpRoute:' "$chart/values.yaml"; then
    echo "=== $name (Gateway API)"
    check_gateway "$chart" "${flags[@]}" -f "$GATEWAY_VALUES" || failed+=("$name (Gateway API)")

    echo "=== $name (HTTPRoute on an existing Gateway)"
    check "$chart" "${flags[@]}" -f "$GATEWAY_VALUES" --set httpRoute.gateway.enabled=false ||
      failed+=("$name (HTTPRoute on an existing Gateway)")
  fi
done

if [ "$found" -eq 0 ]; then
  echo "No chart found in $CHARTS_DIR"
  exit 1
fi
if [ "${#failed[@]}" -gt 0 ]; then
  printf 'FAILED: %s\n' "${failed[@]}"
  exit 1
fi
echo "All charts passed"
