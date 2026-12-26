# Helm Upgrade Investigator

An experimental, offline-first Java 8 CLI for reviewing selected CRD changes before a Helm upgrade. It **does not certify an upgrade as safe**. The first version focuses on CRDs, not all upgrade failures.

## Requirements

- Java 8 or later and Maven to build; Java 8 or later to run the packaged JAR.
- Optional: `kubectl` and read permission for the specific cluster-scoped CRDs being checked.
- Optional: Helm 3 on `PATH` for explicit `--render-helm` mode. Without it, Helm is not required.

```sh
mvn package
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --baseline examples/before.yaml --target examples/after.yaml
```

Inputs are a CRD YAML/JSON file (multiple YAML documents supported) or an unpacked Helm chart directory containing `Chart.yaml`. By default, the checker reads the root `crds/` directory and CRDs from bundled subcharts in `charts/`, including `.tgz` subchart archives. It does not evaluate dependency conditions, tags or values, so subchart enablement is unknown and related findings are conditional. A top-level `.tgz` must be unpacked first.

### Rendering chart templates

Charts such as cert-manager define CRDs in templates, so a default scan can report `NO_TARGET_CRDS`. To opt in to local Helm rendering, provide the release name and namespace:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --baseline ./old-chart --target ./new-chart \
  --render-helm --release my-release --namespace my-namespace \
  --kube-version 1.36.4 \
  --baseline-values ./old-values.yaml --target-values ./new-values.yaml
```

The version and values files are optional; without them Helm uses its own defaults, not your release's stored values or cluster discovery. Each values option accepts one file. For a live baseline, replace `--baseline ./old-chart` with `--context my-cluster-context` and omit `--baseline-values`. File inputs remain supported.

Rendering runs the local `helm` executable and reads chart and values files. Use trusted Helm binaries and charts, and avoid sharing values or reports containing secrets. It uses `helm template --include-crds`: the baseline simulates an install and the target simulates an upgrade. It does not run hooks or contact the cluster for template lookups. Actual release history, API discovery, hook effects, controller behavior, and whether a rendered CRD came from `crds/` or a template are not established. Only top-level rendered CRDs are inspected; hook CRDs and Kubernetes `List` objects are flagged as uncertain. Rendering does not make the report complete or guarantee upgrade safety.

Alternatively, if a vendor publishes separate CRD manifests for the versions being compared, those manifests can be supplied as file inputs. File comparisons do not account for Helm values, templates, hooks or how the CRDs are managed; consult the vendor's upgrade guidance as well.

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

GitHub Actions runs the Java 8 build and tests on pushes and pull requests. A separate job creates a disposable kind cluster, runs the live-cluster test, and exercises a pinned cert-manager upgrade including certificate issuance and a webhook validation change. It downloads public charts and container images; no AWS account or existing cluster credentials are required. The upgrade test modifies its disposable cluster and must never be pointed at a real environment.

## Findings and limitations

The checker reports changed specs, removed or unserved API versions, storage version and conversion changes, removed stored versions, and selected OpenAPI schema changes (property removal, property type changes, and newly required fields). It also reports missing information and incomplete chart coverage as `UNKNOWN`. Chart CRDs under `crds/` have special Helm lifecycle behavior; templated CRDs can behave differently.

For spec and conversion comparisons, an omitted or null `spec.conversion` is treated as equivalent to exactly `strategy: None`, matching Kubernetes' [CRD defaulting](https://github.com/kubernetes/kubernetes/blob/v1.37.0/staging/src/k8s.io/apiextensions-apiserver/pkg/apis/apiextensions/v1/defaults.go). Other server defaults and representation differences may still produce warnings.

This is not a full Kubernetes schema compatibility validator. It does not evaluate CEL, defaults, enums, `additionalProperties`, list semantics, all pruning rules, custom-resource instances, conversion webhook availability, controller behavior, GitOps policies or release-specific instructions. Helm values only affect the opt-in rendering described above. Schema comparisons can contain false positives or miss breaking changes. `storedVersions` is not an inventory of actual objects. Always consult the chart's exact version upgrade guide and test backups and upgrades separately.

JSON output includes `schemaVersion`, `mode`, input paths, `targetCrdCount`, `findings` and `complete`. `complete` is false when any uncertainty is reported. A report without warnings is **not** an assurance of safety. CRD specs can themselves contain sensitive data; avoid sharing generated reports without reviewing them.

Exit codes:

- `0`: no warnings or unknowns detected, or unknowns explicitly allowed.
- `1`: one or more warnings and no unknowns, or unknowns explicitly allowed.
- `2`: invalid input, permissions, tool failure, or another execution error.
- `3`: unknowns detected (takes precedence over warnings).

Use `--allow-unknown` only when intentionally accepting incomplete analysis; it restores exit codes `0` or `1` for reports containing unknowns. `--fail-on-unknown` remains accepted and is now the default. Since every report currently includes an analysis-scope unknown, the default exit code is always `3` for successful analyses. These codes are not safety guarantees.

No telemetry, AI provider, or automatic upgrade is included. This project is not affiliated with Helm or Kubernetes.

## Contributing

Build and run the offline suite with `mvn clean verify` on Java 8 or later. Set `HELM_INSPECTOR_TEST_HELM=yes` to include a local Helm rendering test. Add focused regression tests for changes, describe any remaining uncertainty, and avoid committing credentials or cluster reports. The live test is opt-in; the CI upgrade test is intended only for its disposable kind cluster.
