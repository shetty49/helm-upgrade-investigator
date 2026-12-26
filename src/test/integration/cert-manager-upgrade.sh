#!/bin/sh
set -eu

if [ "${HELM_INSPECTOR_DESTRUCTIVE_TEST:-}" != "yes" ] \
    || [ "${HELM_INSPECTOR_TEST_CONTEXT:-}" != "kind-helm-investigator-ci" ] \
    || [ -z "${KUBECONFIG:-}" ] || [ -z "${RUNNER_TEMP:-}" ]; then
  echo "This test modifies a disposable kind-helm-investigator-ci cluster; explicit test settings are required." >&2
  exit 1
fi

old="$RUNNER_TEMP/cert-manager-old"
new="$RUNNER_TEMP/cert-manager-new"
mkdir -p "$old" "$new"
chart=oci://quay.io/jetstack/charts/cert-manager
download=$(helm pull "$chart" --version v1.21.4 --untar --untardir "$old" 2>&1) || {
  printf '%s\n' "$download" >&2
  exit 1
}
printf '%s\n' "$download"
printf '%s\n' "$download" | grep -Fx 'Digest: sha256:098dbf33a43a89d87e9cdaf4037f1b16c5b827de88ab7bb8a29459d2860a9f3b'
download=$(helm pull "$chart" --version v1.22.0 --untar --untardir "$new" 2>&1) || {
  printf '%s\n' "$download" >&2
  exit 1
}
printf '%s\n' "$download"
printf '%s\n' "$download" | grep -Fx 'Digest: sha256:dbc23aaa355e78f3c7e0d4d0fdeb677935bcd5d999b02675d05ee57a7c134016'

helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" install cert-manager "$old/cert-manager" \
  --namespace cert-manager --create-namespace -f src/test/resources/cert-manager/values.yaml --wait --timeout 5m
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" apply -f src/test/resources/cert-manager/before.yaml
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" wait --for=condition=Ready --timeout=120s certificate/before-upgrade
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" create --dry-run=server -f src/test/resources/cert-manager/duplicate.yaml

check_report() {
  status=0
  java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
    --target "$new/cert-manager" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
    --render-helm --release cert-manager --namespace cert-manager --kube-version 1.36.4 \
    --target-values src/test/resources/cert-manager/values.yaml --format json > "$1" || status=$?
  if [ "$status" -ne 3 ]; then
    echo "Expected an incomplete analysis (exit 3); received $status." >&2
    exit 1
  fi
}
check_report "$RUNNER_TEMP/cert-manager-before-report.json"
jq -e '.renderHelm == true and .targetCrdCount == 6 and .complete == false and
  any(.findings[]; .code == "SPEC_CHANGED") and any(.findings[]; .code == "HELM_RENDER_SCOPE")' \
  "$RUNNER_TEMP/cert-manager-before-report.json" > /dev/null

helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" upgrade cert-manager "$new/cert-manager" \
  --namespace cert-manager --reset-then-reuse-values --wait --timeout 5m
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" apply -f src/test/resources/cert-manager/after.yaml
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" wait --for=condition=Ready --timeout=120s \
  certificate/before-upgrade certificate/after-upgrade
check_report "$RUNNER_TEMP/cert-manager-after-report.json"
jq -e '.targetCrdCount == 6 and all(.findings[]; .code != "SPEC_CHANGED")' \
  "$RUNNER_TEMP/cert-manager-after-report.json" > /dev/null
if kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" create --dry-run=server \
    -f src/test/resources/cert-manager/duplicate.yaml > "$RUNNER_TEMP/duplicate-check.txt" 2>&1; then
  echo "Expected the upgraded webhook to reject duplicate DNS names." >&2
  exit 1
fi
if ! grep -F 'spec.dnsNames[1]: Duplicate value' "$RUNNER_TEMP/duplicate-check.txt"; then
  cat "$RUNNER_TEMP/duplicate-check.txt" >&2
  exit 1
fi
