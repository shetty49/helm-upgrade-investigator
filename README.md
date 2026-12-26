# Helm Upgrade Investigator

An experimental, offline-first Java 8 CLI for reviewing selected CRD changes before a Helm upgrade. It **does not certify an upgrade as safe**. The first version focuses on CRDs, not all upgrade failures.

## Requirements

- Java 8 or later and Maven to build; Java 8 or later to run the packaged JAR.
- Optional: `kubectl` and read permission for the specific cluster-scoped CRDs being checked. Helm is not required: chart directories must already be unpacked.

```sh
mvn package
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --baseline examples/before.yaml --target examples/after.yaml
```

Inputs are a CRD YAML/JSON file (multiple YAML documents supported) or an unpacked Helm chart directory containing `Chart.yaml`. The checker reads the root `crds/` directory and CRDs from bundled subcharts in `charts/`, including `.tgz` subchart archives. It does not evaluate dependency conditions, tags or values, so subchart enablement is unknown and related findings are conditional. It does not render templates or run hooks. A top-level `.tgz` must be unpacked first.

For charts that template CRDs, such as cert-manager, a direct chart scan can report `NO_TARGET_CRDS`. If the vendor publishes separate CRD manifests for the versions being compared, those manifests can be supplied as file inputs instead. File comparisons do not account for Helm values, templates, hooks or how the CRDs are managed; consult the vendor's upgrade guidance as well.

To compare target CRDs against a cluster, provide an explicit context:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --target ./unpacked-chart --context my-cluster-context --format json
```

This runs `kubectl get crd` for each target CRD and makes no cluster changes. Only use trusted kubeconfig files: Kubernetes authentication plugins can execute local commands. Accessing a cluster sends requests to its API server; credentials remain under kubectl's control. Offline mode does not contact a cluster.

Successful `kubectl` diagnostics are included as `UNKNOWN` findings; command failures are reported as errors. Review diagnostics and reports before sharing them, as they may contain environment details.

For the optional live-cluster integration test, install `examples/before.yaml` as a CRD in a disposable test cluster, then run:

```sh
KUBECONFIG=/path/to/test-kubeconfig HELM_INSPECTOR_TEST_CONTEXT=your-test-context \
  mvn -Dtest=InvestigatorTest#readsCrdFromOptInLiveCluster test
```

The test only reads the cluster; setting up and removing the test CRD are separate operations. Never install test CRDs in a production cluster.

GitHub Actions runs the Java 8 build and tests on pushes and pull requests. A separate job creates a disposable kind cluster and runs the live-cluster integration test; no AWS account or cluster credentials are required.

## Findings and limitations

The checker reports changed specs, removed or unserved API versions, storage version and conversion changes, removed stored versions, and selected OpenAPI schema changes (property removal, property type changes, and newly required fields). It also reports missing information and incomplete chart coverage as `UNKNOWN`. Chart CRDs under `crds/` have special Helm lifecycle behavior; templated CRDs can behave differently.

For spec and conversion comparisons, an omitted or null `spec.conversion` is treated as equivalent to exactly `strategy: None`, matching Kubernetes' [CRD defaulting](https://github.com/kubernetes/kubernetes/blob/v1.37.0/staging/src/k8s.io/apiextensions-apiserver/pkg/apis/apiextensions/v1/defaults.go). Other server defaults and representation differences may still produce warnings.

This is not a full Kubernetes schema compatibility validator. It does not evaluate CEL, defaults, enums, `additionalProperties`, list semantics, all pruning rules, custom-resource instances, conversion webhook availability, chart values, controller behavior, GitOps policies or release-specific instructions. Schema comparisons can contain false positives or miss breaking changes. `storedVersions` is not an inventory of actual objects. Always consult the chart's exact version upgrade guide and test backups and upgrades separately.

JSON output includes `schemaVersion`, `mode`, input paths, `targetCrdCount`, `findings` and `complete`. `complete` is false when any uncertainty is reported. A report without warnings is **not** an assurance of safety. CRD specs can themselves contain sensitive data; avoid sharing generated reports without reviewing them.

Exit codes:

- `0`: no warnings or unknowns detected, or unknowns explicitly allowed.
- `1`: one or more warnings and no unknowns, or unknowns explicitly allowed.
- `2`: invalid input, permissions, tool failure, or another execution error.
- `3`: unknowns detected (takes precedence over warnings).

Use `--allow-unknown` only when intentionally accepting incomplete analysis; it restores exit codes `0` or `1` for reports containing unknowns. `--fail-on-unknown` remains accepted and is now the default. Since every report currently includes an analysis-scope unknown, the default exit code is always `3` for successful analyses. These codes are not safety guarantees.

No telemetry, AI provider, or automatic upgrade is included. This project is not affiliated with Helm or Kubernetes.
