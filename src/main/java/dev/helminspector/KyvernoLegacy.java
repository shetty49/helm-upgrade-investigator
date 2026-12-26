package dev.helminspector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class KyvernoLegacy {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int OUTPUT_LIMIT = 12 * 1024 * 1024;
    private static final Resource[] RESOURCES = {
        new Resource("ClusterPolicy", "clusterpolicies", "Cluster", "v1", "v2beta1"),
        new Resource("Policy", "policies", "Namespaced", "v1", "v2beta1"),
        new Resource("CleanupPolicy", "cleanuppolicies", "Namespaced", "v2", "v2beta1", "v2alpha1"),
        new Resource("ClusterCleanupPolicy", "clustercleanuppolicies", "Cluster", "v2", "v2beta1", "v2alpha1"),
        new Resource("PolicyException", "policyexceptions", "Namespaced", "v2", "v2beta1", "v2alpha1")
    };

    static String targetVersion(Path target) throws IOException {
        if (!Files.isDirectory(target)) {
            throw new IllegalArgumentException("--check-kyverno-legacy-policies requires an unpacked Kyverno target chart.");
        }
        Map<String, Object> chart = Input.readSingleDocument(target.resolve("Chart.yaml"));
        if (!"kyverno".equals(chart.get("name"))) {
            throw new IllegalArgumentException("--check-kyverno-legacy-policies requires a target chart named kyverno.");
        }
        Object version = chart.get("appVersion");
        return version instanceof String && !((String) version).trim().isEmpty() ? (String) version : null;
    }

    static List<Finding> check(String context, String targetVersion) throws IOException, InterruptedException {
        List<Finding> findings = new ArrayList<Finding>();
        findings.add(new Finding("UNKNOWN", "KYVERNO_LEGACY_SCOPE", null,
                "Only the five legacy kyverno.io policy CRDs and a snapshot of their resources are checked. "
                        + "The target chart's effective values, Helm lookup and hook behavior, and upgrade outcome are not established."));
        if (targetVersion == null) {
            findings.add(new Finding("UNKNOWN", "KYVERNO_TARGET_VERSION_UNKNOWN", null,
                    "The target chart has no usable appVersion; verify the target Kyverno version and upgrade guidance."));
        }
        boolean found = false;
        boolean incomplete = false;
        for (Resource resource : RESOURCES) {
            String crdName = resource.plural + ".kyverno.io";
            Command crdResult = Command.run(Arrays.asList("kubectl", "--context=" + context, "get", "crd",
                    crdName, "--ignore-not-found", "-o", "json", "--request-timeout=20s"),
                    "kubectl for " + crdName, OUTPUT_LIMIT, 30);
            if (crdResult.exitCode != 0) {
                unknown(findings, resource.kind, "Could not read the CRD: " + diagnostic(crdResult));
                incomplete = true;
                continue;
            }
            if (!crdResult.stderr.isEmpty()) {
                diagnostic(findings, resource.kind, crdResult.stderr);
            }
            if (crdResult.stdout.isEmpty()) continue;
            JsonNode crd = parse(crdResult.stdout, findings, resource.kind);
            if (crd == null) {
                incomplete = true;
                continue;
            }
            String version = resource.servedVersion(crd);
            if (version == null) {
                unknown(findings, resource.kind, "The CRD identity, scope, or supported served versions could not be verified.");
                incomplete = true;
                continue;
            }
            String path = "/apis/kyverno.io/" + version + "/" + resource.plural + "?limit=1";
            Command listResult = Command.run(Arrays.asList("kubectl", "--context=" + context, "get",
                    "--raw", path, "--request-timeout=20s"), "kubectl list for " + resource.kind, OUTPUT_LIMIT, 30);
            if (listResult.exitCode != 0) {
                unknown(findings, resource.kind, "Could not list resources across the cluster: " + diagnostic(listResult));
                incomplete = true;
                continue;
            }
            if (!listResult.stderr.isEmpty()) {
                diagnostic(findings, resource.kind, listResult.stderr);
            }
            JsonNode list = parse(listResult.stdout, findings, resource.kind);
            if (list == null || !("kyverno.io/" + version).equals(list.path("apiVersion").asText())
                    || !(resource.kind + "List").equals(list.path("kind").asText())
                    || !list.path("metadata").isObject()
                    || !list.path("metadata").path("resourceVersion").isTextual()
                    || list.path("metadata").path("resourceVersion").asText().isEmpty()
                    || (list.path("metadata").has("continue") && !list.path("metadata").path("continue").isTextual())
                    || !list.path("items").isArray() || list.path("items").size() > 1
                    || (list.path("items").isEmpty() && !list.path("metadata").path("continue").asText("").isEmpty())
                    || (!list.path("items").isEmpty() && !resource.validItem(list.path("items").get(0)))) {
                if (list != null) unknown(findings, resource.kind, "The resource list response could not be verified.");
                incomplete = true;
                continue;
            }
            if (!list.path("items").isEmpty()) {
                found = true;
                String target = targetVersion == null ? "unknown" : targetVersion;
                findings.add(new Finding("WARNING", "KYVERNO_LEGACY_POLICY_FOUND", resource.kind,
                        "At least one legacy " + resource.kind + " exists. Kyverno v1.20.0 no longer executes legacy "
                                + "policies, and its default chart guard blocks upgrades while they exist. "
                                + "Target chart appVersion: " + target + ". Verify target-specific behavior, effective "
                                + "values and migration guidance before upgrading."));
            }
        }
        if (!found && !incomplete) {
            findings.add(new Finding("INFO", "KYVERNO_LEGACY_NONE_FOUND", null,
                    "No resources were returned by the five legacy kyverno.io policy checks at this time. "
                            + "Review any kubectl diagnostics for limitations."));
        }
        return findings;
    }

    private static JsonNode parse(String text, List<Finding> findings, String kind) {
        try {
            JsonNode result = JSON.readTree(text);
            if (result != null && result.isObject()) return result;
        } catch (JsonProcessingException e) {
            unknown(findings, kind, "kubectl returned invalid JSON: " + e.getOriginalMessage());
            return null;
        }
        unknown(findings, kind, "kubectl returned an empty or invalid JSON object.");
        return null;
    }

    private static void unknown(List<Finding> findings, String kind, String message) {
        findings.add(new Finding("UNKNOWN", "KYVERNO_LEGACY_CHECK_UNKNOWN", kind, message));
    }

    private static void diagnostic(List<Finding> findings, String kind, String message) {
        findings.add(new Finding("UNKNOWN", "KYVERNO_LEGACY_DIAGNOSTIC", kind, "kubectl reported: " + message));
    }

    private static String diagnostic(Command result) {
        String text = result.stderr.isEmpty() ? result.stdout : result.stderr;
        return "kubectl exited " + result.exitCode + (text.isEmpty() ? "." : ": " + text);
    }

    private static final class Resource {
        final String kind;
        final String plural;
        final String scope;
        final List<String> versions;

        Resource(String kind, String plural, String scope, String... versions) {
            this.kind = kind;
            this.plural = plural;
            this.scope = scope;
            this.versions = Arrays.asList(versions);
        }

        String servedVersion(JsonNode crd) {
            if (!"apiextensions.k8s.io/v1".equals(crd.path("apiVersion").asText())
                    || !"CustomResourceDefinition".equals(crd.path("kind").asText())
                    || !(plural + ".kyverno.io").equals(crd.path("metadata").path("name").asText())
                    || !"kyverno.io".equals(crd.path("spec").path("group").asText())
                    || !plural.equals(crd.path("spec").path("names").path("plural").asText())
                    || !kind.equals(crd.path("spec").path("names").path("kind").asText())
                    || !scope.equals(crd.path("spec").path("scope").asText())
                    || !crd.path("spec").path("versions").isArray()) return null;
            for (String candidate : versions) {
                for (JsonNode version : crd.path("spec").path("versions")) {
                    if (candidate.equals(version.path("name").asText()) && version.path("served").isBoolean()
                            && version.path("served").asBoolean()) return candidate;
                }
            }
            return null;
        }

        boolean validItem(JsonNode item) {
            JsonNode metadata = item.path("metadata");
            return item.isObject() && metadata.path("name").isTextual()
                    && !metadata.path("name").asText().isEmpty()
                    && (!"Namespaced".equals(scope) || (metadata.path("namespace").isTextual()
                    && !metadata.path("namespace").asText().isEmpty()));
        }
    }
}
