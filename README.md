# Helm Upgrade Investigator

An experimental, offline-first Java 8 CLI for reviewing selected CRD and admission webhook configuration changes before a Helm upgrade. It **does not certify an upgrade as safe** and does not cover all upgrade failures.

## Requirements

- Java 8 or later and Maven to build; Java 8 or later to run the packaged JAR.
- Optional: `kubectl` and read permission for the specific cluster-scoped CRDs and admission webhook configurations being checked.
- Optional: Helm 3 on `PATH` for explicit `--render-helm` mode. Without it, Helm is not required.

## Build and run

Version `0.1.0-rc.1` is an experimental release candidate. Build it from source:

```sh
mvn clean verify
java -jar target/helm-upgrade-investigator-0.1.0-rc.1.jar \
  --baseline examples/before.yaml --target examples/after.yaml
```

For a downloaded JAR, verify its published SHA-256 checksum before running it:
use `shasum -a 256 helm-upgrade-investigator-0.1.0-rc.1.jar` on macOS, or
`sha256sum helm-upgrade-investigator-0.1.0-rc.1.jar` on Linux, and compare the
result with the checksum published alongside the release. A checksum detects
corruption; obtain it from a trusted source, since it does not by itself prove
authenticity. Then use `java -jar` with the downloaded JAR path and the options
shown below.

Inputs are a YAML/JSON file containing supported CRDs and/or `admissionregistration.k8s.io/v1` validating or mutating webhook configurations (multiple YAML documents supported), or an unpacked Helm chart directory containing `Chart.yaml`. By default, the checker reads the root `crds/` directory and CRDs from bundled subcharts in `charts/`, including `.tgz` subchart archives. Webhook configurations in templates require opt-in rendering. It does not evaluate dependency conditions, tags or values, so subchart enablement is unknown and related findings are conditional. A top-level `.tgz` must be unpacked first.

### Rendering chart templates

Charts such as cert-manager define CRDs in templates, so a default scan can report `NO_TARGET_CRDS`. To opt in to local Helm rendering, provide the release name and namespace:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-rc.1.jar \
  --baseline ./old-chart --target ./new-chart \
  --render-helm --release my-release --namespace my-namespace \
  --kube-version 1.36.4 \
  --baseline-values ./old-values.yaml --target-values ./new-values.yaml
```

The version and values files are optional; without them Helm uses its own defaults, not your release's stored values or cluster discovery. Each values option accepts one file. For a live baseline, replace `--baseline ./old-chart` with `--context my-cluster-context` and omit `--baseline-values`. File inputs remain supported.

Rendering runs the local `helm` executable and reads chart and values files. Use trusted Helm binaries and charts, and avoid sharing values or reports containing secrets. It uses `helm template --include-crds`: the baseline simulates an install and the target simulates an upgrade. It does not run hooks or contact the cluster for template lookups. Actual release history, API discovery, hook effects, controller behavior, and whether a rendered CRD came from `crds/` or a template are not established. Only top-level rendered CRDs and webhook configurations are inspected; hooks and Kubernetes `List` objects are flagged as uncertain. Rendering does not make the report complete or guarantee upgrade safety.

Alternatively, if a vendor publishes separate CRD manifests for the versions being compared, those manifests can be supplied as file inputs. File comparisons do not account for Helm values, templates, hooks or how the CRDs are managed; consult the vendor's upgrade guidance as well.

To compare target CRDs against a cluster, provide an explicit context:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-rc.1.jar \
  --target ./unpacked-chart --context my-cluster-context --format json
```

This runs `kubectl get` for each target CRD and webhook configuration and makes no cluster changes. The selected identity needs read access to those resources. Configurations absent from the target are not queried, so cluster mode cannot identify webhook configurations removed from the target. Only use trusted kubeconfig files: Kubernetes authentication plugins can execute local commands. Accessing a cluster sends requests to its API server; credentials remain under kubectl's control. Offline mode does not contact a cluster.

Successful `kubectl` diagnostics are included as `UNKNOWN` findings; command failures are reported as errors. Review diagnostics and reports before sharing them, as they may contain environment details.

### Opt-in Kyverno legacy policy check

When the target is an unpacked chart named `kyverno`, add `--check-kyverno-legacy-policies` to a cluster-mode comparison:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-rc.1.jar \
  --target ./kyverno-chart --context my-cluster-context \
  --check-kyverno-legacy-policies --format json
```

This read-only check looks for existing legacy `kyverno.io` ClusterPolicy, Policy, CleanupPolicy, ClusterCleanupPolicy and PolicyException resources across the cluster. It requires permission to get their CRDs and list each installed kind cluster-wide, including all namespaces. It requests at most one resource per kind and does not include resource names or specs in findings. Kubernetes still returns the resource to the local `kubectl` process; diagnostics can contain environment details.

If a resource is found, the report warns that Kyverno v1.20.0 no longer executes legacy policies and that its default chart guard blocks upgrades while they exist. This is a **conditional warning**, not confirmation that the selected target will block: check the chart's actual version, effective values and upgrade guidance. The chart's `appVersion` is reported as metadata, not independently verified. An unsupported CRD version, missing permission, or unrecognized response is reported as `UNKNOWN`, not as an empty result. If the check successfully finds none, it emits an `INFO` finding. The check is a point-in-time snapshot; it does not evaluate Helm lookups or hooks, establish the effective values, or guarantee an upgrade will succeed. It is not run without the flag.

Cluster comparison itself still needs its usual CRD and webhook read permissions; failures in those existing queries remain errors. Only use trusted kubeconfig files.

### Opt-in admission behavior tests

Runtime tests send user-supplied **CREATE** requests using `kubectl create --dry-run=server`. Run them only against trusted, disposable test clusters: dry runs invoke admission webhooks and other components that may have external side effects. They require the selected identity to have CREATE and API discovery permissions. A successful dry run does not prove that a particular webhook was invoked.

Create a cases file (YAML or JSON) and a single-resource manifest for each case. Paths are relative to the cases file; each resource must have `apiVersion`, `kind` and `metadata.name`, and list resources and multi-document files are rejected. Set `metadata.namespace` in namespaced manifests; otherwise the context's default namespace applies.

```yaml
cases:
  - name: duplicate-dns
    manifest: ./duplicate-certificate.yaml
    expected:
      outcome: accepted
```

Test one context:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-rc.1.jar \
  --webhook-tests ./cases.yaml --context old-test-cluster --format json
```

To compare two contexts, add `compareExpected` to every case:

```yaml
    compareExpected:
      outcome: denied
      webhook: webhook.cert-manager.io
```

Then add `--compare-context new-test-cluster`. The first expectation applies to `--context`, and `compareExpected` applies to `--compare-context`. Contexts are checked sequentially; verify they point to the intended clusters. The two-context report warns when observed outcomes differ, even if both match expectations.

An expectation is `accepted` or `denied`; a denial must name the expected admission webhook. Only explicit webhook-denial diagnostics are classified as denials. Permissions errors, schema errors, unavailable webhooks and other unclassified failures remain unknown, not successful rejections. Accepted cases cannot confirm that any particular webhook ran. Reports include denial diagnostics, which may contain sensitive data.

Cases are validated before any requests, limited to 100 cases, 10 MiB per manifest and 32 MiB combined. Runtime reports always include a scope unknown and default to exit `3`. `--allow-unknown` permits exit `0` for matching cases or `1` for mismatches/changed outcomes, but unclassified execution results still exit `3`. Invalid inputs and execution errors exit `2`. These tests cover only the supplied cases and do not establish upgrade safety.

For the optional live-cluster integration test, install `examples/before.yaml` as a CRD in a disposable test cluster, then run:

```sh
KUBECONFIG=/path/to/test-kubeconfig HELM_INSPECTOR_TEST_CONTEXT=your-test-context \
  mvn -Dtest=InvestigatorTest#readsCrdFromOptInLiveCluster test
```

The test only reads the cluster; setting up and removing the test CRD are separate operations. Never install test CRDs in a production cluster.

GitHub Actions runs the Java 8 build and tests on pushes and pull requests. A separate workflow validates all GitHub Actions workflows with a pinned `actionlint`; configure it as a required pull-request check to enforce validation before merging. Integration jobs create disposable kind clusters: one exercises a pinned cert-manager upgrade including certificate issuance and a webhook validation change; another checks a Kyverno legacy-policy warning, restricted permissions and the actual upgrade guard. The Kyverno test uses a reduced, non-HA admission-only installation. The jobs download public charts and container images; no AWS account or existing cluster credentials are required. These tests modify their disposable clusters and must never be pointed at a real environment.

## Findings and limitations

The checker reports changed specs, removed or unserved API versions, storage version and conversion changes, removed stored versions, and selected OpenAPI schema changes (property removal, property type changes, and newly required fields). It also reports missing information and incomplete chart coverage as `UNKNOWN`. Chart CRDs under `crds/` have special Helm lifecycle behavior; templated CRDs can behave differently.

For admission webhooks, the checker compares the `webhooks` lists of configurations with the same kind and name, and flags configurations present on only one side. Warnings identify changed webhook names and top-level fields without printing their values. Review changes to rules, selectors, endpoints, failure policy, timeouts and CA bundles. List ordering, API-server defaults and injected CA bundles can produce warnings without a meaningful behavior change. Conversely, unchanged configuration does **not** mean unchanged validation: webhook server code and admission behavior are not inspected. Test representative requests separately in a disposable environment.

For spec and conversion comparisons, an omitted or null `spec.conversion` is treated as equivalent to exactly `strategy: None`, matching Kubernetes' [CRD defaulting](https://github.com/kubernetes/kubernetes/blob/v1.37.0/staging/src/k8s.io/apiextensions-apiserver/pkg/apis/apiextensions/v1/defaults.go). Other server defaults and representation differences may still produce warnings.

This is not a full Kubernetes schema compatibility validator. It does not evaluate CEL, defaults, enums, `additionalProperties`, list semantics, all pruning rules, conversion webhook availability, controller behavior, GitOps policies or release-specific instructions. The optional Kyverno check only detects the presence of the specified legacy resources; it does not inspect their contents or inventory other custom-resource instances. Helm values only affect the opt-in rendering described above. Schema comparisons can contain false positives or miss breaking changes. `storedVersions` is not an inventory of actual objects. Always consult the chart's exact version upgrade guide and test backups and upgrades separately.

JSON output includes `schemaVersion`, `mode`, input paths, `targetCrdCount`, `targetWebhookConfigurationCount`, `findings` and `complete`. `complete` is false when any uncertainty is reported. A report without warnings is **not** an assurance of safety. CRD specs and diagnostics can contain sensitive data; avoid sharing generated reports without reviewing them.

Exit codes:

- `0`: no warnings or unknowns detected, or unknowns explicitly allowed.
- `1`: one or more warnings and no unknowns, or unknowns explicitly allowed.
- `2`: invalid input, permissions, tool failure, or another execution error.
- `3`: unknowns detected (takes precedence over warnings).

Use `--allow-unknown` only when intentionally accepting incomplete analysis; it restores exit codes `0` or `1` for reports containing unknowns. `--fail-on-unknown` remains accepted and is now the default. Since every report currently includes an analysis-scope unknown, the default exit code is always `3` for successful analyses. These codes are not safety guarantees.

No telemetry, AI provider, or automatic upgrade is included. This project is not affiliated with Helm or Kubernetes.

## Contributing

Build and run the offline suite with `mvn clean verify` on Java 8 or later. Set `HELM_INSPECTOR_TEST_HELM=yes` to include a local Helm rendering test. If `actionlint` is installed, run `actionlint -shellcheck= -pyflakes=` from the repository root to reproduce workflow validation. Add focused regression tests for changes, describe any remaining uncertainty, and avoid committing credentials or cluster reports. The live test is opt-in; the CI upgrade tests are intended only for their disposable kind clusters.

## License

This project is licensed under the [Apache License 2.0](LICENSE). The packaged
JAR also contains dependency licenses and notices in `META-INF`.
