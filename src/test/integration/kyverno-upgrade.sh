#!/bin/sh
set -eu
umask 077

if [ "${HELM_INSPECTOR_DESTRUCTIVE_TEST:-}" != "yes" ] \
    || [ "${HELM_INSPECTOR_TEST_CONTEXT:-}" != "kind-helm-investigator-kyverno-ci" ] \
    || [ -z "${KUBECONFIG:-}" ] || [ -z "${RUNNER_TEMP:-}" ]; then
  echo "This test modifies a disposable kind-helm-investigator-kyverno-ci cluster; explicit test settings are required." >&2
  exit 1
fi

identity_filter='.clusters[0].cluster | select((.server | type == "string" and length > 0) and
  (."certificate-authority-data" | type == "string" and length > 0)) |
  [.server, ."certificate-authority-data"] | @tsv'
actual=$(kubectl config view --raw --minify --context "$HELM_INSPECTOR_TEST_CONTEXT" -o json \
  | jq -er "$identity_filter") || {
  echo "Cannot verify the test context." >&2
  exit 1
}
expected=$(kind get kubeconfig --name helm-investigator-kyverno-ci \
  | kubectl --kubeconfig=/dev/stdin config view --raw --minify -o json | jq -er "$identity_filter") || {
  echo "Cannot verify the local Kyverno test cluster." >&2
  exit 1
}
if [ -z "$actual" ] || [ -z "$expected" ] || [ "$actual" != "$expected" ]; then
  echo "The test context does not point to the local Kyverno test cluster." >&2
  exit 1
fi

work=$(mktemp -d "$RUNNER_TEMP/kyverno-legacy.XXXXXX")
trap 'rm -f "$work/limited-kubeconfig"' 0
mkdir -p "$work/charts" "$work/old" "$work/new"
helm pull kyverno --repo https://kyverno.github.io/kyverno --version 3.9.2 --destination "$work/charts"
helm pull kyverno --repo https://kyverno.github.io/kyverno --version 3.10.0 --destination "$work/charts"
printf '%s  %s\n' f6fe7184544d5e2ee33a77808c09e67aa603ce6560cc197038fde31d727c861e \
  "$work/charts/kyverno-3.9.2.tgz" | shasum -a 256 -c
printf '%s  %s\n' 55961392dc0821eb367323f0e9585c061dd4407ef7ada921bd56ea1642c2a301 \
  "$work/charts/kyverno-3.10.0.tgz" | shasum -a 256 -c
tar -xzf "$work/charts/kyverno-3.9.2.tgz" -C "$work/old"
tar -xzf "$work/charts/kyverno-3.10.0.tgz" -C "$work/new"

helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" install kyverno "$work/old/kyverno" \
  --namespace kyverno --create-namespace -f src/test/resources/kyverno/values.yaml --wait --timeout 5m

check_report() {
  status=0
  java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
    --target "$work/new/kyverno" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
    --render-helm --release kyverno --namespace kyverno --kube-version 1.35.8 \
    --target-values src/test/resources/kyverno/values.yaml --check-kyverno-legacy-policies \
    --format json > "$1" || status=$?
  if [ "$status" -ne 3 ]; then
    echo "Expected an incomplete analysis (exit 3); received $status." >&2
    exit 1
  fi
}

check_report "$work/empty-report.json"
jq -e '.renderHelm == true and .checkKyvernoLegacyPolicies == true and .targetCrdCount == 22 and
  .complete == false and any(.findings[]; .code == "KYVERNO_LEGACY_NONE_FOUND") and
  all(.findings[]; .code != "KYVERNO_LEGACY_CHECK_UNKNOWN" and .code != "KYVERNO_LEGACY_POLICY_FOUND")' \
  "$work/empty-report.json" > /dev/null || {
  echo "The empty-policy report did not match expectations." >&2
  exit 1
}
echo "Verified empty legacy-policy check."

kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" create -f src/test/resources/kyverno/legacy-policy.yaml
check_report "$work/found-report.json"
jq -e 'any(.findings[]; .code == "KYVERNO_LEGACY_POLICY_FOUND" and .severity == "WARNING" and
    .resource == "ClusterPolicy" and (.message | contains("v1.20.0"))) and
  all(.findings[]; .code != "KYVERNO_LEGACY_CHECK_UNKNOWN" and .code != "KYVERNO_LEGACY_NONE_FOUND")' \
  "$work/found-report.json" > /dev/null || {
  echo "The legacy-policy warning did not match expectations." >&2
  exit 1
}
echo "Verified legacy-policy warning."

kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" create -f src/test/resources/kyverno/limited-reader.yaml
kubectl config view --raw --minify --context "$HELM_INSPECTOR_TEST_CONTEXT" -o json \
  | jq '{apiVersion: "v1", kind: "Config", clusters: .clusters,
      contexts: [.contexts[] | .context.user = "kyverno-check-reader"],
      "current-context": ."current-context", users: []}' > "$work/limited-kubeconfig"
token=$(kubectl --context "$HELM_INSPECTOR_TEST_CONTEXT" -n default create token kyverno-check-reader --duration=10m)
kubectl --kubeconfig "$work/limited-kubeconfig" config set-credentials kyverno-check-reader --token="$token" > /dev/null
unset token
if [ "$(kubectl --kubeconfig "$work/limited-kubeconfig" --context "$HELM_INSPECTOR_TEST_CONTEXT" \
    auth can-i list clusterpolicies.kyverno.io)" != "no" ]; then
  echo "The restricted identity must not be able to list legacy policies." >&2
  exit 1
fi
admin_kubeconfig=$KUBECONFIG
KUBECONFIG=$work/limited-kubeconfig
export KUBECONFIG
check_report "$work/limited-report.json"
KUBECONFIG=$admin_kubeconfig
export KUBECONFIG
jq -e 'any(.findings[]; .code == "KYVERNO_LEGACY_CHECK_UNKNOWN" and .severity == "UNKNOWN" and
    .resource == "ClusterPolicy" and (.message | contains("forbidden"))) and
  all(.findings[]; .code != "KYVERNO_LEGACY_NONE_FOUND")' "$work/limited-report.json" > /dev/null || {
  echo "The restricted-permission report did not match expectations." >&2
  exit 1
}
echo "Verified denied permissions are unknown."

status=0
helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" upgrade kyverno "$work/new/kyverno" \
  --namespace kyverno -f src/test/resources/kyverno/values.yaml --wait --timeout 3m \
  > "$work/upgrade-output.txt" 2>&1 || status=$?
if [ "$status" -eq 0 ]; then
  echo "Expected the Kyverno upgrade to be blocked by the legacy policy." >&2
  exit 1
fi
if ! grep -F 'Found 1 legacy kyverno.io policy resource(s)' "$work/upgrade-output.txt" \
    || ! grep -F 'require-app-label-legacy' "$work/upgrade-output.txt"; then
  echo "The upgrade failed for an unexpected reason:" >&2
  cat "$work/upgrade-output.txt" >&2
  exit 1
fi
helm --kube-context "$HELM_INSPECTOR_TEST_CONTEXT" list --namespace kyverno -o json \
  | jq -e 'any(.[]; .name == "kyverno" and .status == "deployed" and .chart == "kyverno-3.9.2")' > /dev/null || {
  echo "The old Kyverno release is not deployed after the blocked upgrade." >&2
  exit 1
}
echo "Verified the real upgrade guard and retained release."
