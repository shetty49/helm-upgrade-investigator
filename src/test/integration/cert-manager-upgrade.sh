#!/bin/sh
set -eu

if [ "${HELM_INSPECTOR_DESTRUCTIVE_TEST:-}" != "yes" ] \
    || [ "${HELM_INSPECTOR_TEST_CONTEXT:-}" != "kind-helm-investigator-ci" ] \
    || [ -z "${KUBECONFIG:-}" ] || [ -z "${RUNNER_TEMP:-}" ]; then
  echo "This test modifies a disposable kind-helm-investigator-ci cluster; explicit test settings are required." >&2
  exit 1
fi
compare_context=${HELM_INSPECTOR_COMPARE_TEST_CONTEXT:-}
if [ -n "$compare_context" ] && [ "$compare_context" != "kind-helm-investigator-compare-ci" ]; then
  echo "The comparison test requires the disposable kind-helm-investigator-compare-ci context." >&2
  exit 1
fi

verify_kind_context() {
  identity_filter='.clusters[0].cluster | select((.server | type == "string" and length > 0) and
    (."certificate-authority-data" | type == "string" and length > 0)) |
    [.server, ."certificate-authority-data"] | @tsv'
  actual=$(kubectl config view --raw --minify --context "$1" -o json | jq -er "$identity_filter") || {
    echo "Cannot verify test context $1." >&2
    exit 1
  }
  expected=$(kind get kubeconfig --name "$2" | kubectl --kubeconfig=/dev/stdin config view --raw --minify -o json \
    | jq -er "$identity_filter") || {
    echo "Cannot verify local kind cluster $2." >&2
    exit 1
  }
  if [ "$actual" != "$expected" ]; then
    echo "Test context $1 does not point to local kind cluster $2." >&2
    exit 1
  fi
}
verify_kind_context "$HELM_INSPECTOR_TEST_CONTEXT" helm-investigator-ci
if [ -n "$compare_context" ]; then
  verify_kind_context "$compare_context" helm-investigator-compare-ci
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

jq -n --arg manifest "$PWD/src/test/resources/cert-manager/duplicate.yaml" \
  '{cases: [{name: "duplicate-dns", manifest: $manifest, expected: {outcome: "accepted"}}]}' \
  > "$RUNNER_TEMP/runtime-before.json"
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --webhook-tests "$RUNNER_TEMP/runtime-before.json" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
  --format json --allow-unknown > "$RUNNER_TEMP/runtime-before-report.json"
jq -e '.cases[0].primary.outcome == "accepted" and .cases[0].primary.matchesExpected == true' \
  "$RUNNER_TEMP/runtime-before-report.json" > /dev/null

if [ -n "$compare_context" ]; then
  helm --kube-context "$compare_context" install cert-manager "$new/cert-manager" \
    --namespace cert-manager --create-namespace -f src/test/resources/cert-manager/values.yaml --wait --timeout 5m
  jq '.cases[0].compareExpected = {outcome: "denied", webhook: "webhook.cert-manager.io"}' \
    "$RUNNER_TEMP/runtime-before.json" > "$RUNNER_TEMP/runtime-compare.json"
  status=0
  java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
    --webhook-tests "$RUNNER_TEMP/runtime-compare.json" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
    --compare-context "$compare_context" --format json --allow-unknown > "$RUNNER_TEMP/runtime-compare-report.json" || status=$?
  if [ "$status" -ne 1 ]; then
    echo "Expected a runtime outcome change (exit 1); received $status." >&2
    exit 1
  fi
  jq -e '.cases[0].primary.outcome == "accepted" and .cases[0].primary.matchesExpected == true and
    .cases[0].comparison.outcome == "denied" and .cases[0].comparison.matchesExpected == true and
    any(.findings[]; .code == "WEBHOOK_RUNTIME_OUTCOME_CHANGED")' \
    "$RUNNER_TEMP/runtime-compare-report.json" > /dev/null
fi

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
jq -e '.renderHelm == true and .targetCrdCount == 6 and .targetWebhookConfigurationCount > 0 and
  .complete == false and any(.findings[]; .code == "SPEC_CHANGED") and
  any(.findings[]; .code == "HELM_RENDER_SCOPE") and
  any(.findings[]; .code == "WEBHOOK_BEHAVIOR_UNKNOWN") and
  any(.findings[]; .code == "WEBHOOK_CLUSTER_COVERAGE")' \
  "$RUNNER_TEMP/cert-manager-before-report.json" > /dev/null

kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" get validatingwebhookconfiguration cert-manager-webhook -o json \
  | jq -e 'if (.webhooks | length) == 0 then error("missing webhook") else
      .webhooks[0].failurePolicy = (if .webhooks[0].failurePolicy == "Fail" then "Ignore" else "Fail" end)
    end' > "$RUNNER_TEMP/changed-webhook.json"
status=0
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --target "$RUNNER_TEMP/changed-webhook.json" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
  --format json > "$RUNNER_TEMP/changed-webhook-report.json" || status=$?
if [ "$status" -ne 3 ]; then
  echo "Expected an incomplete webhook analysis (exit 3); received $status." >&2
  exit 1
fi
jq -e '.targetWebhookConfigurationCount == 1 and
  any(.findings[]; .code == "WEBHOOK_CONFIGURATION_CHANGED" and (.message | contains(".failurePolicy"))) and
  any(.findings[]; .code == "WEBHOOK_BEHAVIOR_UNKNOWN")' \
  "$RUNNER_TEMP/changed-webhook-report.json" > /dev/null

helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" upgrade cert-manager "$new/cert-manager" \
  --namespace cert-manager --reset-then-reuse-values --wait --timeout 5m
kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" -n cert-manager rollout status \
  deployment/cert-manager-webhook --timeout=120s
ready=no
for attempt in 1 2 3 4 5 6; do
  if kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" --request-timeout=15s create --dry-run=server \
      -f src/test/resources/cert-manager/after.yaml > "$RUNNER_TEMP/webhook-readiness.txt" 2>&1; then
    ready=yes
    break
  fi
  if ! grep -E 'failed calling webhook|context deadline exceeded|connection refused|no endpoints available' \
      "$RUNNER_TEMP/webhook-readiness.txt" > /dev/null; then
    cat "$RUNNER_TEMP/webhook-readiness.txt" >&2
    exit 1
  fi
  echo "Waiting for the upgraded webhook (attempt $attempt)." >&2
  sleep 5
done
if [ "$ready" != "yes" ]; then
  cat "$RUNNER_TEMP/webhook-readiness.txt" >&2
  exit 1
fi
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
jq '.cases[0].expected = {outcome: "denied", webhook: "webhook.cert-manager.io"}' \
  "$RUNNER_TEMP/runtime-before.json" > "$RUNNER_TEMP/runtime-after.json"
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --webhook-tests "$RUNNER_TEMP/runtime-after.json" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
  --format json --allow-unknown > "$RUNNER_TEMP/runtime-after-report.json"
jq -e '.cases[0].primary.outcome == "denied" and .cases[0].primary.matchesExpected == true' \
  "$RUNNER_TEMP/runtime-after-report.json" > /dev/null
