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

Inputs are a CRD YAML/JSON file (multiple YAML documents supported) or an unpacked Helm chart directory containing `Chart.yaml`. For a chart directory, **only the root `crds/` directory is read**. Chart templates, subcharts, hooks, external managers and packaged charts are not analyzed.

To compare target CRDs against a cluster, provide an explicit context:

```sh
java -jar target/helm-upgrade-investigator-0.1.0-SNAPSHOT.jar \
  --target ./unpacked-chart --context my-cluster-context --format json
```

This runs `kubectl get crd` for each target CRD and makes no cluster changes. Only use trusted kubeconfig files: Kubernetes authentication plugins can execute local commands. Accessing a cluster sends requests to its API server; credentials remain under kubectl's control. Offline mode does not contact a cluster.

## Findings and limitations

The checker reports changed specs, removed or unserved API versions, storage version and conversion changes, removed stored versions, and selected OpenAPI schema changes (property removal, property type changes, and newly required fields). It also reports missing information and incomplete chart coverage as `UNKNOWN`. Chart CRDs under `crds/` have special Helm lifecycle behavior; templated CRDs can behave differently.

This is not a full Kubernetes schema compatibility validator. It does not evaluate CEL, defaults, enums, `additionalProperties`, list semantics, all pruning rules, custom-resource instances, conversion webhook availability, chart values, controller behavior, GitOps policies or release-specific instructions. Schema comparisons can contain false positives or miss breaking changes. `storedVersions` is not an inventory of actual objects. Always consult the chart's exact version upgrade guide and test backups and upgrades separately.

JSON output includes `schemaVersion`, `mode`, input paths, `targetCrdCount`, `findings` and `complete`. `complete` is false when any uncertainty is reported. A report without warnings is **not** an assurance of safety. CRD specs can themselves contain sensitive data; avoid sharing generated reports without reviewing them.

Exit codes:

- `0`: no warnings detected; unknowns may still exist.
- `1`: one or more warnings detected.
- `2`: invalid input, permissions, tool failure, or another execution error.
- `3`: unknowns detected when `--fail-on-unknown` is set (takes precedence over warnings).

No telemetry, AI provider, or automatic upgrade is included. This project is not affiliated with Helm or Kubernetes.
