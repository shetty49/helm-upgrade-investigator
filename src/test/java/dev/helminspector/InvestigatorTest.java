package dev.helminspector;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class InvestigatorTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private String crd(String versions, String status) {
        return "apiVersion: apiextensions.k8s.io/v1\nkind: CustomResourceDefinition\n"
                + "metadata:\n  name: widgets.example.com\nspec:\n  group: example.com\n"
                + "  names:\n    kind: Widget\n    plural: widgets\n  scope: Namespaced\n  versions:\n"
                + versions + (status == null ? "" : "status:\n  storedVersions: [" + status + "]\n");
    }

    private String version(String name, boolean served, boolean storage, String fieldType, String required) {
        return "  - name: " + name + "\n    served: " + served + "\n    storage: " + storage
                + "\n    schema:\n      openAPIV3Schema:\n        type: object\n"
                + (required == null ? "" : "        required: [" + required + "]\n")
                + "        properties:\n          foo:\n            type: " + fieldType + "\n";
    }

    private Path file(String name, String content) throws Exception {
        Path path = temp.getRoot().toPath().resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    private boolean has(List<Finding> findings, String code) {
        for (Finding finding : findings) {
            if (code.equals(finding.code)) return true;
        }
        return false;
    }

    @Test public void detectsVersionStorageAndSchemaRisks() throws Exception {
        String oldVersions = version("v1beta1", true, true, "string", null) + version("v1", true, false, "string", null);
        String newVersions = version("v1", true, true, "integer", "foo");
        Input oldInput = Input.read(file("old.yaml", crd(oldVersions, "v1beta1")));
        Input newInput = Input.read(file("new.yaml", crd(newVersions, null)));
        List<Finding> findings = new Analyzer().compare(oldInput, newInput, false);
        assertTrue(has(findings, "VERSION_REMOVED"));
        assertTrue(has(findings, "STORED_VERSION_REMOVED"));
        assertTrue(has(findings, "STORAGE_VERSION_CHANGED"));
        assertTrue(has(findings, "SCHEMA_TYPE_CHANGED"));
        assertTrue(has(findings, "SCHEMA_REQUIRED_ADDED"));
        assertFalse(has(findings, "STORED_VERSIONS_UNKNOWN"));
        for (Finding finding : findings) {
            if ("SCHEMA_REQUIRED_ADDED".equals(finding.code)) {
                assertTrue(finding.message.contains("field foo"));
                assertTrue(finding.message.contains("existing objects and defaulting"));
            }
        }
    }

    @Test public void warnsAboutChartLifecycleAndUnobservedStoredVersions() throws Exception {
        Path baseline = file("old.yaml", crd(version("v1", true, true, "string", null), null));
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: example\nversion: 1.0.0\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("crds"));
        Files.write(chart.resolve("crds/widget.yaml"), crd(version("v1", true, true, "integer", null), null).getBytes(StandardCharsets.UTF_8));
        List<Finding> findings = new Analyzer().compare(Input.read(baseline), Input.read(chart), false);
        assertTrue(has(findings, "HELM_CRDS_LIFECYCLE"));
        assertTrue(has(findings, "CHART_COVERAGE"));
        assertTrue(has(findings, "STORED_VERSIONS_UNKNOWN"));
    }

    @Test public void rejectsDuplicateDocumentsAndInvalidYaml() throws Exception {
        String one = crd(version("v1", true, true, "string", null), null);
        Path duplicate = file("duplicate.yaml", one + "---\n" + one);
        try {
            Input.read(duplicate);
            fail("duplicate CRDs must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("duplicate CRD"));
        }
        Path malformed = file("bad.yaml", "apiVersion: [\n");
        try {
            Input.read(malformed);
            fail("invalid YAML must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Invalid YAML"));
        }
        Path recursive = file("recursive.yaml", "apiVersion: apiextensions.k8s.io/v1\nkind: CustomResourceDefinition\n"
                + "metadata: {name: widgets.example.com}\nspec: &cycle {versions: *cycle}\n");
        try {
            Input.read(recursive);
            fail("recursive YAML must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Recursive YAML"));
        }
    }

    @Test public void jsonAndExitCodesReflectWarningsAndUnknowns() throws Exception {
        Path oldInput = file("old.yaml", crd(version("v1", true, true, "string", null), null));
        Path newInput = file("new.yaml", crd(version("v1", true, true, "string", null), null));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        String[] args = {"--target", newInput.toString(), "--baseline", oldInput.toString(), "--format", "json"};
        assertEquals(3, Main.run(args, new PrintStream(output), new PrintStream(errors)));
        assertTrue(output.toString("UTF-8").contains("\"complete\" : false"));
        assertTrue(output.toString("UTF-8").contains("STORED_VERSIONS_UNKNOWN"));
        String[] strict = {"--target", newInput.toString(), "--baseline", oldInput.toString(), "--fail-on-unknown"};
        assertEquals(3, Main.run(strict, new PrintStream(output), new PrintStream(errors)));
        String[] allowed = {"--target", newInput.toString(), "--baseline", oldInput.toString(), "--allow-unknown"};
        assertEquals(0, Main.run(allowed, new PrintStream(output), new PrintStream(errors)));
        Path changed = file("changed.yaml", crd(version("v1", true, true, "integer", null), null));
        String[] warningsAllowed = {"--target", changed.toString(), "--baseline", oldInput.toString(), "--allow-unknown"};
        assertEquals(1, Main.run(warningsAllowed, new PrintStream(output), new PrintStream(errors)));
        String[] conflicting = {"--target", newInput.toString(), "--baseline", oldInput.toString(), "--allow-unknown", "--fail-on-unknown"};
        assertEquals(2, Main.run(conflicting, new PrintStream(output), new PrintStream(errors)));
        assertEquals(2, Main.run(new String[]{"--target", "missing"}, new PrintStream(output), new PrintStream(errors)));
    }

    @Test public void clusterModeUsesExplicitContextAndSurfacesFailures() throws Exception {
        Path kubectl = temp.getRoot().toPath().resolve("kubectl");
        try (InputStream fixture = getClass().getResourceAsStream("/fake-kubectl")) {
            assertNotNull(fixture);
            Files.copy(fixture, kubectl);
        }
        assertTrue(kubectl.toFile().setExecutable(true));
        Path target = file("target.yaml", crd(version("v1", true, true, "integer", null), null));
        clusterProcess(target, "fixture", 3);
        clusterProcess(target, "fixture-warning", 3);
        clusterProcess(target, "missing", 3);
        clusterProcess(target, "forbidden", 2);
        clusterProcess(target, "bad-json", 2);
        clusterProcess(target, "wrong-name", 2);
    }

    @Test public void clusterModeComparesTargetWebhookConfigurations() throws Exception {
        Path kubectl = temp.getRoot().toPath().resolve("kubectl");
        try (InputStream fixture = getClass().getResourceAsStream("/fake-kubectl")) {
            assertNotNull(fixture);
            Files.copy(fixture, kubectl);
        }
        assertTrue(kubectl.toFile().setExecutable(true));
        Path target = file("target.yaml", crd(version("v1", true, true, "integer", null), null)
                + "---\napiVersion: admissionregistration.k8s.io/v1\nkind: ValidatingWebhookConfiguration\n"
                + "metadata:\n  name: validator\nwebhooks:\n- name: check.example.com\n  failurePolicy: Fail\n");
        String text = clusterProcess(target, "fixture", 3);
        assertTrue(text, text.contains("\"targetWebhookConfigurationCount\" : 1"));
        assertTrue(text, text.contains("WEBHOOK_CONFIGURATION_CHANGED"));
        assertTrue(text, text.contains("WEBHOOK_BEHAVIOR_UNKNOWN"));
        assertTrue(text, text.contains("WEBHOOK_CLUSTER_COVERAGE"));
        assertTrue(clusterProcess(target, "missing", 3).contains("WEBHOOK_CONFIGURATION_ADDED"));
        Path onlyWebhook = file("webhook.yaml", "apiVersion: admissionregistration.k8s.io/v1\n"
                + "kind: ValidatingWebhookConfiguration\nmetadata:\n  name: validator\nwebhooks: []\n");
        assertTrue(clusterProcess(onlyWebhook, "webhook-denied", 2).contains("fixture authorization denied"));
        assertTrue(clusterProcess(onlyWebhook, "webhook-wrong", 2).contains("unexpected webhook configuration"));
    }

    @Test public void optInHelmRenderingUsesReleaseContextAndSurfacesDiagnostics() throws Exception {
        Path helm = temp.getRoot().toPath().resolve("helm");
        try (InputStream fixture = getClass().getResourceAsStream("/fake-helm")) {
            assertNotNull(fixture);
            Files.copy(fixture, helm);
        }
        assertTrue(helm.toFile().setExecutable(true));
        Path oldChart = temp.newFolder("old-chart").toPath();
        Path newChart = temp.newFolder("new-chart").toPath();
        Path brokenChart = temp.newFolder("broken-chart").toPath();
        Path invalidChart = temp.newFolder("invalid-chart").toPath();
        Path oversizedChart = temp.newFolder("oversized-chart").toPath();
        for (Path chart : new Path[]{oldChart, newChart, brokenChart, invalidChart, oversizedChart}) {
            Files.write(chart.resolve("Chart.yaml"), "name: example\n".getBytes(StandardCharsets.UTF_8));
        }
        Path oldValues = file("old-values.yaml", "{}\n");
        Path newValues = file("new-values.yaml", "{}\n");
        String[] common = {"--target", newChart.toString(), "--baseline", oldChart.toString(), "--render-helm",
                "--release", "example", "--namespace", "team-a", "--kube-version", "1.36.4",
                "--baseline-values", oldValues.toString(), "--target-values", newValues.toString(), "--format", "json"};
        String output = cliProcess(common, 3);
        assertTrue(output, output.contains("\"targetCrdCount\" : 1"));
        assertTrue(output, output.contains("SCHEMA_TYPE_CHANGED"));
        assertTrue(output, output.contains("HELM_RENDER_SCOPE"));
        assertTrue(output, output.contains("HELM_RENDER_CONTEXT"));
        assertTrue(output, output.contains("HELM_DIAGNOSTIC"));
        assertFalse(output, output.contains("HELM_CRDS_LIFECYCLE"));

        String[] broken = {"--target", brokenChart.toString(), "--baseline", oldChart.toString(), "--render-helm",
                "--release", "example", "--namespace", "team-a", "--kube-version", "1.36.4",
                "--baseline-values", oldValues.toString(), "--target-values", newValues.toString()};
        assertTrue(cliProcess(broken, 2).contains("fixture Helm failure"));
        broken[1] = invalidChart.toString();
        assertTrue(cliProcess(broken, 2).contains("Invalid YAML"));
        broken[1] = oversizedChart.toString();
        assertTrue(cliProcess(broken, 2).contains("exceeded"));
    }

    @Test public void defaultChartScanDoesNotRenderTemplates() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: example\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("templates"));
        Files.write(chart.resolve("templates/widget.yaml"), crd(version("v1", true, true, "string", null), null)
                .getBytes(StandardCharsets.UTF_8));
        Input input = Input.read(chart);
        assertTrue(input.crds.isEmpty());
        assertTrue(has(new Analyzer().compare(input, input, false), "NO_TARGET_CRDS"));
    }

    @Test public void kyvernoLegacyCheckFindsPoliciesAcrossVersionsAndNamespaces() throws Exception {
        installFakeKubectl();
        Path chart = temp.newFolder("kyverno").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: kyverno\nappVersion: v1.20.0\n".getBytes(StandardCharsets.UTF_8));
        String[] args = {"--target", chart.toString(), "--context", "kyverno-found",
                "--check-kyverno-legacy-policies", "--format", "json", "--allow-unknown"};
        String output = cliProcess(args, 1);
        JsonNode report = new ObjectMapper().readTree(output);
        assertTrue(report.path("checkKyvernoLegacyPolicies").asBoolean());
        int found = 0;
        for (JsonNode finding : report.path("findings")) {
            if ("KYVERNO_LEGACY_POLICY_FOUND".equals(finding.path("code").asText())) found++;
        }
        assertEquals(2, found);
        assertTrue(output.contains("ClusterPolicy"));
        assertTrue(output.contains("Policy"));
        assertTrue(output.contains("v1.20.0"));
        assertTrue(output.contains("KYVERNO_LEGACY_SCOPE"));
        assertFalse(output.contains("other-namespace"));
        assertFalse(output.contains("KYVERNO_LEGACY_NONE_FOUND"));

        args[3] = "kyverno-empty";
        output = cliProcess(args, 0);
        assertTrue(output.contains("KYVERNO_LEGACY_NONE_FOUND"));
        assertFalse(output.contains("KYVERNO_LEGACY_POLICY_FOUND"));
        String[] strict = {"--target", chart.toString(), "--context", "kyverno-empty",
                "--check-kyverno-legacy-policies", "--format", "json"};
        assertTrue(cliProcess(strict, 3).contains("KYVERNO_LEGACY_SCOPE"));
    }

    @Test public void kyvernoLegacyCheckReportsUncertaintyAndRequiresExplicitOptIn() throws Exception {
        installFakeKubectl();
        Path chart = temp.newFolder("kyverno").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: kyverno\nappVersion: v1.20.0\n".getBytes(StandardCharsets.UTF_8));
        Path marker = temp.getRoot().toPath().resolve("runtime-marker");
        String[] withoutCheck = {"--target", chart.toString(), "--context", "kyverno-empty", "--allow-unknown"};
        cliProcess(withoutCheck, 0);
        assertFalse(Files.exists(marker));
        String[] args = {"--target", chart.toString(), "--context", "kyverno-denied",
                "--check-kyverno-legacy-policies", "--format", "json", "--allow-unknown"};
        for (String context : new String[]{"kyverno-denied", "kyverno-crd-denied", "kyverno-malformed",
                "kyverno-invalid-item", "kyverno-unsupported", "kyverno-missing-metadata", "kyverno-incomplete-list"}) {
            args[3] = context;
            String output = cliProcess(args, 0);
            assertTrue(output, output.contains("KYVERNO_LEGACY_CHECK_UNKNOWN"));
            assertFalse(output, output.contains("KYVERNO_LEGACY_NONE_FOUND"));
        }
        args[3] = "kyverno-diagnostic";
        String output = cliProcess(args, 0);
        assertTrue(output.contains("KYVERNO_LEGACY_DIAGNOSTIC"));
        assertTrue(output.contains("KYVERNO_LEGACY_NONE_FOUND"));
        assertFalse(output.contains("KYVERNO_LEGACY_CHECK_UNKNOWN"));
        Files.write(chart.resolve("Chart.yaml"), "name: kyverno\n".getBytes(StandardCharsets.UTF_8));
        args[3] = "kyverno-empty";
        assertTrue(cliProcess(args, 0).contains("KYVERNO_TARGET_VERSION_UNKNOWN"));

        String[] noContext = {"--target", chart.toString(), "--baseline", chart.toString(),
                "--check-kyverno-legacy-policies"};
        assertTrue(cliProcess(noContext, 2).contains("requires --context"));
        Files.write(chart.resolve("Chart.yaml"), "name: other\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(cliProcess(args, 2).contains("target chart named kyverno"));
        String[] runtime = {"--webhook-tests", "unused.yaml", "--context", "kyverno-empty",
                "--check-kyverno-legacy-policies"};
        assertTrue(cliProcess(runtime, 2).contains("cannot be combined"));
    }

    @Test public void webhookRuntimeTestsOneOrTwoContextsAndReportsExpectedOutcomes() throws Exception {
        installFakeKubectl();
        file("object.yaml", "apiVersion: example.com/v1\nkind: Widget\nmetadata:\n  name: test\n");
        Path one = file("one.yaml", "cases:\n- name: check\n  manifest: object.yaml\n"
                + "  expected: {outcome: accepted}\n");
        String[] single = {"--webhook-tests", one.toString(), "--context", "runtime-old", "--format", "json"};
        JsonNode report = new ObjectMapper().readTree(cliProcess(single, 3));
        assertEquals("webhook-runtime", report.path("mode").asText());
        assertEquals("accepted", report.at("/cases/0/primary/outcome").asText());
        assertTrue(report.at("/cases/0/primary/matchesExpected").asBoolean());
        String[] allowed = {"--webhook-tests", one.toString(), "--context", "runtime-old", "--format", "json", "--allow-unknown"};
        cliProcess(allowed, 0);
        allowed[3] = "runtime-warning";
        assertTrue(cliProcess(allowed, 0).contains("WEBHOOK_RUNTIME_DIAGNOSTIC"));

        Path two = file("two.yaml", "cases:\n- name: check\n  manifest: object.yaml\n"
                + "  expected: {outcome: accepted}\n"
                + "  compareExpected: {outcome: denied, webhook: check.example.com}\n");
        String[] comparison = {"--webhook-tests", two.toString(), "--context", "runtime-old",
                "--compare-context", "runtime-new", "--format", "json", "--allow-unknown"};
        String output = cliProcess(comparison, 1);
        report = new ObjectMapper().readTree(output);
        assertEquals("denied", report.at("/cases/0/comparison/outcome").asText());
        assertEquals("check.example.com", report.at("/cases/0/comparison/webhook").asText());
        assertTrue(report.at("/cases/0/comparison/matchesExpected").asBoolean());
        assertTrue(output.contains("WEBHOOK_RUNTIME_OUTCOME_CHANGED"));
        assertFalse(output.contains("WEBHOOK_RUNTIME_EXPECTATION_MISMATCH"));

        comparison[5] = "runtime-other";
        output = cliProcess(comparison, 1);
        assertTrue(output.contains("WEBHOOK_RUNTIME_EXPECTATION_MISMATCH"));
    }

    @Test public void webhookRuntimeDoesNotConfuseErrorsWithDenials() throws Exception {
        installFakeKubectl();
        file("object.yaml", "apiVersion: example.com/v1\nkind: Widget\nmetadata:\n  name: test\n");
        Path cases = file("cases.yaml", "cases:\n- name: check\n  manifest: object.yaml\n"
                + "  expected: {outcome: denied, webhook: check.example.com}\n");
        String[] args = {"--webhook-tests", cases.toString(), "--context", "runtime-fail", "--format", "json", "--allow-unknown"};
        String output = cliProcess(args, 3);
        JsonNode report = new ObjectMapper().readTree(output);
        assertEquals("unknown", report.at("/cases/0/primary/outcome").asText());
        assertTrue(report.at("/cases/0/primary/matchesExpected").isNull());
        assertTrue(output.contains("WEBHOOK_RUNTIME_ERROR"));
        assertTrue(output.contains("permission denied"));
        args[3] = "runtime-new";
        report = new ObjectMapper().readTree(cliProcess(args, 0));
        assertTrue(report.at("/cases/0/primary/matchesExpected").asBoolean());
    }

    @Test public void webhookRuntimeValidatesAllCasesBeforeContactingCluster() throws Exception {
        installFakeKubectl();
        file("object.yaml", "apiVersion: example.com/v1\nkind: Widget\nmetadata:\n  name: test\n");
        file("multiple.yaml", "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: first}\n---\n"
                + "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: second}\n");
        Path cases = file("cases.yaml", "cases:\n- name: first\n  manifest: object.yaml\n"
                + "  expected: {outcome: accepted}\n- name: second\n  manifest: multiple.yaml\n"
                + "  expected: {outcome: accepted}\n");
        String[] args = {"--webhook-tests", cases.toString(), "--context", "runtime-marker"};
        assertTrue(cliProcess(args, 2).contains("exactly one YAML document"));
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("runtime-marker")));
        Files.write(cases, ("cases:\n- name: check\n  manifest: object.yaml\n"
                + "  expected: {outcome: denied}\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(cliProcess(args, 2).contains("webhook must be a non-empty string"));
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("runtime-marker")));
        Files.write(cases, ("cases:\n- name: check\n  manifest: object.yaml\n"
                + "  expected: {outcome: accepted}\n").getBytes(StandardCharsets.UTF_8));
        String[] comparison = {"--webhook-tests", cases.toString(), "--context", "runtime-marker",
                "--compare-context", "runtime-new"};
        assertTrue(cliProcess(comparison, 2).contains("compareExpected is required"));
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("runtime-marker")));
    }

    private void installFakeKubectl() throws Exception {
        Path kubectl = temp.getRoot().toPath().resolve("kubectl");
        try (InputStream fixture = getClass().getResourceAsStream("/fake-kubectl")) {
            assertNotNull(fixture);
            Files.copy(fixture, kubectl);
        }
        assertTrue(kubectl.toFile().setExecutable(true));
    }

    @Test public void renderOptionsRequireExplicitValidContext() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: example\n".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(new ByteArrayOutputStream());
        PrintStream error = new PrintStream(errors);
        assertEquals(2, Main.run(new String[]{"--target", chart.toString(), "--baseline", chart.toString(),
                "--release", "example"}, output, error));
        assertTrue(errors.toString("UTF-8").contains("requires --render-helm"));
        errors.reset();
        assertEquals(2, Main.run(new String[]{"--target", chart.toString(), "--baseline", chart.toString(),
                "--render-helm", "--release", "-invalid", "--namespace", "default"}, output, error));
        assertTrue(errors.toString("UTF-8").contains("valid --release"));
        errors.reset();
        assertEquals(2, Main.run(new String[]{"--target", chart.toString(), "--baseline", chart.toString(),
                "--render-helm", "--release", "example"}, output, error));
        assertTrue(errors.toString("UTF-8").contains("requires --namespace"));
    }

    @Test public void rendersRealHelmTemplatesWithDifferentValues() throws Exception {
        org.junit.Assume.assumeTrue("yes".equals(System.getenv("HELM_INSPECTOR_TEST_HELM")));
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "apiVersion: v2\nname: example\nversion: 1.0.0\n"
                .getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("templates"));
        String template = "{{- if .Values.enabled }}\n"
                + crd(version("v1", true, true, "{{ .Values.fieldType }}", null), null)
                + "{{- end }}\n";
        Files.write(chart.resolve("templates/widget.yaml"), template.getBytes(StandardCharsets.UTF_8));
        Files.write(chart.resolve("templates/webhook.yaml"), ("apiVersion: admissionregistration.k8s.io/v1\n"
                + "kind: ValidatingWebhookConfiguration\nmetadata:\n  name: validator\n"
                + "webhooks:\n- name: check.example.com\n  failurePolicy: {{ .Values.failurePolicy }}\n")
                .getBytes(StandardCharsets.UTF_8));
        Path oldValues = file("old.yaml", "enabled: true\nfieldType: string\nfailurePolicy: Ignore\n");
        Path newValues = file("new.yaml", "enabled: true\nfieldType: integer\nfailurePolicy: Fail\n");
        Path disabledValues = file("disabled.yaml", "enabled: false\nfailurePolicy: Fail\n");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        String[] args = {"--target", chart.toString(), "--baseline", chart.toString(), "--render-helm",
                "--release", "example", "--namespace", "default", "--kube-version", "1.36.4",
                "--baseline-values", oldValues.toString(), "--target-values", newValues.toString(), "--format", "json"};
        assertEquals(errors.toString("UTF-8"), 3, Main.run(args, new PrintStream(output), new PrintStream(errors)));
        String text = output.toString("UTF-8");
        assertTrue(text, text.contains("\"targetCrdCount\" : 1"));
        assertTrue(text, text.contains("\"targetWebhookConfigurationCount\" : 1"));
        assertTrue(text, text.contains("SCHEMA_TYPE_CHANGED"));
        assertTrue(text, text.contains("WEBHOOK_CONFIGURATION_CHANGED"));
        assertTrue(text, text.contains("WEBHOOK_BEHAVIOR_UNKNOWN"));
        output.reset();
        errors.reset();
        args[14] = disabledValues.toString();
        assertEquals(errors.toString("UTF-8"), 3, Main.run(args, new PrintStream(output), new PrintStream(errors)));
        text = output.toString("UTF-8");
        assertTrue(text, text.contains("\"targetCrdCount\" : 0"));
        assertTrue(text, text.contains("NO_TARGET_CRDS"));
    }

    @Test public void readsCrdFromOptInLiveCluster() throws Exception {
        String context = System.getenv("HELM_INSPECTOR_TEST_CONTEXT");
        org.junit.Assume.assumeTrue(context != null && !context.trim().isEmpty());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int exit = Main.run(new String[]{"--target", "examples/after.yaml", "--context", context, "--format", "json"},
                new PrintStream(output), new PrintStream(errors));
        String text = output.toString("UTF-8");
        assertEquals(errors.toString("UTF-8"), 3, exit);
        assertTrue(text, text.contains("VERSION_REMOVED"));
        assertTrue(text, text.contains("STORED_VERSION_REMOVED"));
        assertTrue(text, text.contains("STORAGE_VERSION_CHANGED"));
        assertTrue(text, text.contains("SCHEMA_TYPE_CHANGED"));
        assertTrue(text, text.contains("SCHEMA_REQUIRED_ADDED"));
        assertFalse(text, text.contains("STORED_VERSIONS_UNKNOWN"));
        assertFalse(text, text.contains("CONVERSION_CHANGED"));

        Path missing = file("missing.yaml", crd(version("v1", true, true, "string", null), null)
                .replace("widgets.example.com", "missing-widgets.example.com"));
        output.reset();
        errors.reset();
        exit = Main.run(new String[]{"--target", missing.toString(), "--context", context, "--format", "json"},
                new PrintStream(output), new PrintStream(errors));
        text = output.toString("UTF-8");
        assertEquals(errors.toString("UTF-8"), 3, exit);
        assertTrue(text, text.contains("NOT_INSTALLED"));
    }

    @Test public void discoversUnpackedAndPackagedSubchartsWithUnknownEnablement() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Path subchart = chart.resolve("charts/unpacked");
        Files.createDirectories(subchart.resolve("crds"));
        Files.write(subchart.resolve("Chart.yaml"), "name: unpacked\n".getBytes(StandardCharsets.UTF_8));
        Files.write(subchart.resolve("crds/one.yaml"), crd(version("v1", true, true, "string", null), null).getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> archive = new LinkedHashMap<String, byte[]>();
        archive.put("packed/Chart.yaml", "name: packed\n".getBytes(StandardCharsets.UTF_8));
        archive.put("packed/crds/two.yaml", crd(version("v1", true, true, "string", null), null)
                .replace("widgets.example.com", "gadgets.example.com").getBytes(StandardCharsets.UTF_8));
        Files.write(chart.resolve("charts/packed.tgz"), archive(archive));
        Input input = Input.read(chart);
        assertTrue(input.crds.containsKey("widgets.example.com"));
        assertTrue(input.crds.containsKey("gadgets.example.com"));
        assertEquals(2, input.crds.size());
        int unknowns = 0;
        for (Finding finding : input.limitations) {
            if ("SUBCHART_ENABLEMENT_UNKNOWN".equals(finding.code)) unknowns++;
        }
        assertEquals(2, unknowns);
    }

    @Test public void rejectsUnsafePackagedSubchartPaths() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("charts"));
        Map<String, byte[]> archive = new LinkedHashMap<String, byte[]>();
        archive.put("packed/Chart.yaml", "name: packed\n".getBytes(StandardCharsets.UTF_8));
        archive.put("../outside.yaml", "bad".getBytes(StandardCharsets.UTF_8));
        Files.write(chart.resolve("charts/packed.tgz"), archive(archive));
        try {
            Input.read(chart);
            fail("unsafe archive paths must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unsafe archive path"));
        }
    }

    @Test public void discoversNestedPackagedSubcharts() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("charts"));
        Map<String, byte[]> nested = new LinkedHashMap<String, byte[]>();
        nested.put("nested/Chart.yaml", "name: nested\n".getBytes(StandardCharsets.UTF_8));
        nested.put("nested/crds/widget.yaml", crd(version("v1", true, true, "string", null), null).getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> parent = new LinkedHashMap<String, byte[]>();
        parent.put("parent/Chart.yaml", "name: parent\n".getBytes(StandardCharsets.UTF_8));
        parent.put("parent/charts/nested.tgz", archive(nested));
        Files.write(chart.resolve("charts/parent.tgz"), archive(parent));
        Input input = Input.read(chart);
        assertTrue(input.crds.containsKey("widgets.example.com"));
        int unknowns = 0;
        for (Finding finding : input.limitations) {
            if ("SUBCHART_ENABLEMENT_UNKNOWN".equals(finding.code)) unknowns++;
        }
        assertEquals(2, unknowns);
    }

    @Test public void oversizedPackagedCrdFailsExplicitly() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("charts"));
        Map<String, byte[]> archive = new LinkedHashMap<String, byte[]>();
        archive.put("packed/Chart.yaml", "name: packed\n".getBytes(StandardCharsets.UTF_8));
        archive.put("packed/crds/large.yaml", new byte[16 * 1024 * 1024 + 1]);
        Files.write(chart.resolve("charts/packed.tgz"), archive(archive));
        try {
            Input.read(chart);
            fail("oversized CRD archive entry must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("exceeds size limit"));
        }
    }

    @Test public void symlinkedCrdIsNotReadAndIsReported() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("crds"));
        Path external = file("outside.yaml", crd(version("v1", true, true, "string", null), null));
        try {
            Files.createSymbolicLink(chart.resolve("crds/link.yaml"), external);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
            org.junit.Assume.assumeNoException(e);
        }
        Input input = Input.read(chart);
        assertTrue(input.crds.isEmpty());
        assertTrue(has(input.limitations, "SYMLINK_SKIPPED"));
    }

    private byte[] archive(Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(output))) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry(file.getKey());
                entry.setSize(file.getValue().length);
                tar.putArchiveEntry(entry);
                tar.write(file.getValue());
                tar.closeArchiveEntry();
            }
        }
        return output.toByteArray();
    }

    private String clusterProcess(Path target, String context, int expectedExit) throws Exception {
        String javaCommand = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(javaCommand, "-cp", System.getProperty("surefire.test.class.path"),
                Main.class.getName(), "--target", target.toString(), "--context", context, "--format", "json");
        builder.environment().put("PATH", temp.getRoot().getAbsolutePath() + java.io.File.pathSeparator
                + System.getenv("PATH"));
        builder.redirectErrorStream(true);
        Process process = builder.start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        try (InputStream stream = process.getInputStream()) {
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        int exit = process.waitFor();
        String text = output.toString("UTF-8");
        if (context.startsWith("fixture")) assertTrue(text, text.contains("SCHEMA_TYPE_CHANGED"));
        if ("fixture-warning".equals(context)) {
            assertTrue(text, text.contains("fixture notice"));
            assertTrue(text, text.contains("KUBECTL_DIAGNOSTIC"));
        }
        if ("missing".equals(context)) assertTrue(text, text.contains("NOT_INSTALLED"));
        if ("forbidden".equals(context)) assertTrue(text, text.contains("fixture authorization denied"));
        if ("wrong-name".equals(context)) assertTrue(text, text.contains("unexpected CRD name"));
        assertEquals(text, expectedExit, exit);
        return text;
    }

    private String cliProcess(String[] args, int expectedExit) throws Exception {
        java.util.List<String> command = new java.util.ArrayList<String>();
        command.add(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path"));
        command.add(Main.class.getName());
        java.util.Collections.addAll(command, args);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("PATH", temp.getRoot().getAbsolutePath() + java.io.File.pathSeparator
                + System.getenv("PATH"));
        builder.environment().put("WEBHOOK_TEST_MARKER", temp.getRoot().toPath().resolve("runtime-marker").toString());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        try (InputStream stream = process.getInputStream()) {
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        int exit = process.waitFor();
        String text = output.toString("UTF-8");
        assertEquals(text, expectedExit, exit);
        return text;
    }
}
