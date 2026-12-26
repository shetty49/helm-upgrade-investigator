package dev.helminspector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Analyzer {
    private List<Finding> findings;

    List<Finding> compare(Input baseline, Input target, boolean live) {
        findings = new ArrayList<Finding>();
        findings.addAll(baseline.limitations);
        findings.addAll(target.limitations);
        findings.add(new Finding("UNKNOWN", "ANALYSIS_SCOPE", null,
                "Only selected version, conversion and schema changes are checked; compatibility, migration, hooks and runtime behavior are not proven."));
        if (target.crds.isEmpty()) {
            findings.add(new Finding("UNKNOWN", "NO_TARGET_CRDS", null, "No supported target CRDs were found."));
        }
        for (Crd next : target.crds.values()) {
            Crd previous = baseline.crds.get(next.name);
            if (previous == null) {
                add("UNKNOWN", live ? "NOT_INSTALLED" : "BASELINE_MISSING", next.name,
                        live ? "CRD was not found in the selected cluster; installation depends on the upgrade workflow."
                                : "CRD is absent from the supplied baseline; its live installation state is unknown.");
                continue;
            }
            if (!comparableSpec(previous.spec).equals(comparableSpec(next.spec))) {
                add("WARNING", "SPEC_CHANGED", next.name,
                        "CRD specs differ; compare the baseline and target specs before upgrading. "
                                + "Differences can include defaults or ordering and do not alone prove incompatibility.");
                if ("chart-crds".equals(next.origin)) {
                    add("WARNING", "HELM_CRDS_LIFECYCLE", next.name,
                            "Target is in the chart's crds/ directory. Helm does not upgrade existing CRDs through this mechanism; external tooling or hooks may act separately.");
                }
            }
            if (!previous.storageVersion().equals(next.storageVersion())) {
                add("WARNING", "STORAGE_VERSION_CHANGED", next.name,
                        "Storage version changes from " + previous.storageVersion() + " to " + next.storageVersion()
                                + "; existing objects require a separate migration.");
            }
            if (!conversionsEqual(previous.spec.get("conversion"), next.spec.get("conversion"))) {
                add("WARNING", "CONVERSION_CHANGED", next.name,
                        "Conversion configuration differs; review webhook availability and version migration.");
            }
            for (Map.Entry<String, Map<String, Object>> entry : previous.versions.entrySet()) {
                String version = entry.getKey();
                Map<String, Object> nextVersion = next.versions.get(version);
                if (nextVersion == null) {
                    add("WARNING", "VERSION_REMOVED", next.name, "Target removes API version " + version + "; verify clients and stored objects are migrated.");
                } else {
                    if (Boolean.TRUE.equals(entry.getValue().get("served")) && Boolean.FALSE.equals(nextVersion.get("served"))) {
                        add("WARNING", "VERSION_NOT_SERVED", next.name, "Target stops serving API version " + version
                                + "; identify and migrate clients using it before the upgrade.");
                    }
                    compareSchema(next.name, version, entry.getValue(), nextVersion);
                }
            }
            if (!previous.storedVersionsKnown) {
                add("UNKNOWN", "STORED_VERSIONS_UNKNOWN", next.name,
                        "Baseline does not include status.storedVersions; stored-object migration cannot be checked.");
            } else {
                for (String version : previous.storedVersions) {
                    if (!next.versions.containsKey(version)) {
                        add("WARNING", "STORED_VERSION_REMOVED", next.name,
                                "Live or supplied status still lists " + version + ", which the target removes. Verify and complete migration before removal.");
                    }
                }
            }
        }
        for (Crd previous : baseline.crds.values()) {
            if (!target.crds.containsKey(previous.name)) {
                add("UNKNOWN", "TARGET_MISSING", previous.name,
                        "CRD is absent from target input; this alone does not establish whether it will be deleted.");
            }
        }
        if (live) {
            add("UNKNOWN", "WEBHOOK_CLUSTER_COVERAGE", null,
                    "Only target webhook configurations are read from the cluster; configurations absent from the target cannot be identified as removed.");
        }
        if (!baseline.webhooks.isEmpty() || !target.webhooks.isEmpty()) {
            add("UNKNOWN", "WEBHOOK_BEHAVIOR_UNKNOWN", null,
                    "Webhook configuration comparison cannot detect changes in webhook server code or prove admission behavior.");
        }
        for (WebhookConfig next : target.webhooks.values()) {
            WebhookConfig previous = baseline.webhooks.get(next.key());
            if (previous == null) {
                add("WARNING", "WEBHOOK_CONFIGURATION_ADDED", next.key(),
                        live ? "Webhook configuration was not found in the selected cluster; review its admission rules and failure behavior before installation."
                                : "Webhook configuration is absent from the supplied baseline; review its admission rules and failure behavior. Its live state is unknown.");
            } else if (!previous.webhooks.equals(next.webhooks)) {
                add("WARNING", "WEBHOOK_CONFIGURATION_CHANGED", next.key(),
                        "Webhook configuration differs (" + next.changesFrom(previous)
                                + "); review the affected rules, selectors, endpoints, policies and CA bundles. "
                                + "Server defaults or injected values may account for differences; this does not establish a behavior change.");
            }
        }
        for (WebhookConfig previous : baseline.webhooks.values()) {
            if (!target.webhooks.containsKey(previous.key())) {
                add("WARNING", "WEBHOOK_CONFIGURATION_REMOVED", previous.key(),
                        "Webhook configuration is absent from the supplied target; review admission coverage. This does not establish whether it will be deleted.");
            }
        }
        return findings;
    }

    private Map<String, Object> comparableSpec(Map<String, Object> spec) {
        Map<String, Object> comparable = new java.util.LinkedHashMap<String, Object>(spec);
        if (isDefaultConversion(comparable.get("conversion"))) {
            comparable.remove("conversion");
        }
        return comparable;
    }

    private boolean conversionsEqual(Object before, Object after) {
        return java.util.Objects.equals(before, after)
                || (isDefaultConversion(before) && isDefaultConversion(after));
    }

    private boolean isDefaultConversion(Object conversion) {
        return conversion == null || java.util.Collections.singletonMap("strategy", "None").equals(conversion);
    }

    private void compareSchema(String name, String version, Map<String, Object> before, Map<String, Object> after) {
        Object oldSchema = before.get("schema");
        Object newSchema = after.get("schema");
        if (oldSchema == null || newSchema == null) {
            add("UNKNOWN", "SCHEMA_MISSING", name, "Schema for " + version
                    + " is missing; supply complete CRD schemas before assessing compatibility.");
            return;
        }
        Map<String, Object> oldWrapper = Crd.map(oldSchema, "old schema");
        Map<String, Object> newWrapper = Crd.map(newSchema, "target schema");
        if (!(oldWrapper.get("openAPIV3Schema") instanceof Map) || !(newWrapper.get("openAPIV3Schema") instanceof Map)) {
            add("UNKNOWN", "SCHEMA_MISSING", name, "OpenAPI schema for " + version + " is missing or malformed.");
            return;
        }
        schemaNode(name, version, "$", Crd.map(oldWrapper.get("openAPIV3Schema"), "old OpenAPI schema"),
                Crd.map(newWrapper.get("openAPIV3Schema"), "target OpenAPI schema"));
    }

    private void schemaNode(String name, String version, String path, Map<String, Object> before, Map<String, Object> after) {
        if (before.get("type") != null && after.get("type") != null && !before.get("type").equals(after.get("type"))) {
            Object oldType = before.get("type");
            Object newType = after.get("type");
            String change = oldType instanceof String && newType instanceof String
                    ? "type changed from " + oldType + " to " + newType
                    : "type changed";
            add("WARNING", "SCHEMA_TYPE_CHANGED", name, version + " " + path + ": " + change
                    + "; check existing objects and clients for compatibility.");
        }
        Set<String> oldRequired = stringSet(before.get("required"), "required");
        Set<String> newRequired = stringSet(after.get("required"), "required");
        newRequired.removeAll(oldRequired);
        for (String field : new java.util.TreeSet<String>(newRequired)) {
            add("WARNING", "SCHEMA_REQUIRED_ADDED", name, version + " " + path + ": field " + field
                    + " is newly required; check existing objects and defaulting for validation failures.");
        }
        Map<String, Object> oldProperties = properties(before);
        Map<String, Object> newProperties = properties(after);
        for (Map.Entry<String, Object> field : oldProperties.entrySet()) {
            String childPath = path + "." + field.getKey();
            if (!newProperties.containsKey(field.getKey())) {
                add("WARNING", "SCHEMA_FIELD_REMOVED", name, version + " " + childPath
                        + ": field is no longer defined and existing data may be pruned; review stored objects and clients.");
            } else {
                schemaNode(name, version, childPath, Crd.map(field.getValue(), "old schema property"),
                        Crd.map(newProperties.get(field.getKey()), "target schema property"));
            }
        }
        if (before.get("items") instanceof Map && after.get("items") instanceof Map) {
            schemaNode(name, version, path + "[]", Crd.map(before.get("items"), "old schema items"),
                    Crd.map(after.get("items"), "target schema items"));
        }
    }

    private Map<String, Object> properties(Map<String, Object> schema) {
        if (!schema.containsKey("properties")) {
            return java.util.Collections.emptyMap();
        }
        return Crd.map(schema.get("properties"), "schema properties");
    }

    private Set<String> stringSet(Object value, String label) {
        Set<String> result = new HashSet<String>();
        if (value == null) {
            return result;
        }
        if (!(value instanceof List)) {
            throw new IllegalArgumentException("schema " + label + " must be a list");
        }
        for (Object item : (List<?>) value) {
            result.add(Crd.string(item, "schema " + label + " entry"));
        }
        return result;
    }

    private void add(String severity, String code, String resource, String message) {
        findings.add(new Finding(severity, code, resource, message));
    }
}
