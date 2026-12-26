package dev.helminspector;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ReliabilityTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private String crd(String versions, String status) {
        return "apiVersion: apiextensions.k8s.io/v1\nkind: CustomResourceDefinition\n"
                + "metadata:\n  name: widgets.example.com\nspec:\n  group: example.com\n"
                + "  names:\n    kind: Widget\n    plural: widgets\n  scope: Namespaced\n  versions:\n"
                + versions + (status == null ? "" : "status:\n  storedVersions: [" + status + "]\n");
    }

    private String version(String name, boolean served, boolean storage, String schema) {
        return "  - name: " + name + "\n    served: " + served + "\n    storage: " + storage + "\n"
                + (schema == null ? "" : "    schema:\n      openAPIV3Schema:\n" + schema);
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

    @Test public void detectsStoppedVersionAndNestedFieldChanges() throws Exception {
        String oldSchema = "        type: object\n        properties:\n          list:\n"
                + "            type: array\n            items:\n              type: object\n"
                + "              properties:\n                oldField:\n                  type: string\n";
        String newSchema = "        type: object\n        properties:\n          list:\n"
                + "            type: array\n            items:\n              type: object\n"
                + "              properties:\n                newField:\n                  type: string\n";
        String oldVersions = version("v1", true, true, oldSchema) + version("v1beta1", true, false, oldSchema);
        String newVersions = version("v1", true, true, newSchema) + version("v1beta1", false, false, newSchema);
        List<Finding> findings = new Analyzer().compare(
                Input.read(file("old.yaml", crd(oldVersions, "v1"))),
                Input.read(file("new.yaml", crd(newVersions, null))), false);
        assertTrue(has(findings, "VERSION_NOT_SERVED"));
        assertTrue(has(findings, "SCHEMA_FIELD_REMOVED"));
        assertFalse(has(findings, "VERSION_REMOVED"));
        for (Finding finding : findings) {
            if ("SCHEMA_FIELD_REMOVED".equals(finding.code)) {
                assertTrue(finding.message.contains("$.list[].oldField"));
                assertTrue(finding.message.contains("stored objects and clients"));
            }
        }
    }

    @Test public void renderedListsAndHookCrdsRemainUncertain() throws Exception {
        String hook = crd(version("v1", true, true, "        type: object\n"), null)
                .replace("  name: widgets.example.com\n",
                        "  name: widgets.example.com\n  annotations:\n    helm.sh/hook: pre-upgrade\n");
        Input input = Input.rendered("apiVersion: v1\nkind: List\nitems: []\n---\n" + hook, "chart");
        assertEquals(1, input.crds.size());
        assertTrue(has(input.limitations, "HELM_RENDER_SCOPE"));
        assertTrue(has(input.limitations, "RENDERED_LIST_SKIPPED"));
        assertTrue(has(input.limitations, "RENDERED_HOOK_CRD"));
        try {
            Input.rendered(hook + "---\n" + hook, "chart");
            fail("duplicate rendered CRDs must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("duplicate CRD"));
        }
    }

    @Test public void schemaTypeFindingIncludesEvidenceAndAction() throws Exception {
        String oldSchema = "        type: object\n        properties:\n          foo:\n            type: string\n";
        String newSchema = oldSchema.replace("type: string", "type: integer");
        List<Finding> findings = new Analyzer().compare(
                Input.read(file("old.yaml", crd(version("v1", true, true, oldSchema), "v1"))),
                Input.read(file("new.yaml", crd(version("v1", true, true, newSchema), "v1"))), false);
        for (Finding finding : findings) {
            if ("SCHEMA_TYPE_CHANGED".equals(finding.code)) {
                assertTrue(finding.message.contains("v1 $.foo"));
                assertTrue(finding.message.contains("string to integer"));
                assertTrue(finding.message.contains("existing objects and clients"));
                return;
            }
        }
        fail("Expected schema type change finding");
    }

    @Test public void missingSchemasAndUnmatchedCrdsStayUnknown() throws Exception {
        String version = version("v1", true, true, null);
        Path old = file("old.yaml", crd(version, null));
        Path same = file("same.yaml", crd(version, null));
        List<Finding> findings = new Analyzer().compare(Input.read(old), Input.read(same), false);
        assertTrue(has(findings, "SCHEMA_MISSING"));
        assertTrue(has(findings, "STORED_VERSIONS_UNKNOWN"));
        Path other = file("other.yaml", crd(version, null).replace("widgets.example.com", "gadgets.example.com"));
        findings = new Analyzer().compare(Input.read(old), Input.read(other), false);
        assertTrue(has(findings, "BASELINE_MISSING"));
        assertTrue(has(findings, "TARGET_MISSING"));
    }

    @Test public void omittedConversionAndExplicitNoneAreEquivalent() throws Exception {
        String schema = "        type: object\n";
        String withoutConversion = crd(version("v1", true, true, schema), "v1");
        String withDefaultConversion = withoutConversion.replace("  scope: Namespaced\n",
                "  scope: Namespaced\n  conversion:\n    strategy: None\n");
        Input omitted = Input.read(file("omitted.yaml", withoutConversion));
        Input explicit = Input.read(file("explicit.yaml", withDefaultConversion));
        Input nullConversion = Input.read(file("null.yaml", withoutConversion.replace("  scope: Namespaced\n",
                "  scope: Namespaced\n  conversion: null\n")));
        for (List<Finding> findings : java.util.Arrays.asList(
                new Analyzer().compare(omitted, explicit, false),
                new Analyzer().compare(explicit, omitted, true),
                new Analyzer().compare(nullConversion, explicit, false))) {
            assertFalse(has(findings, "SPEC_CHANGED"));
            assertFalse(has(findings, "CONVERSION_CHANGED"));
        }
        assertTrue(explicit.crds.get("widgets.example.com").spec.containsKey("conversion"));
        assertTrue(nullConversion.crds.get("widgets.example.com").spec.containsKey("conversion"));
    }

    @Test public void chartLifecycleWarningRequiresRealSpecDifference() throws Exception {
        String base = crd(version("v1", true, true, "        type: object\n"), "v1");
        Input live = Input.read(file("live.yaml", base.replace("  scope: Namespaced\n",
                "  scope: Namespaced\n  conversion:\n    strategy: None\n")));
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: example\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("crds"));
        Path target = chart.resolve("crds/widget.yaml");
        Files.write(target, base.getBytes(StandardCharsets.UTF_8));
        List<Finding> findings = new Analyzer().compare(live, Input.read(chart), true);
        assertFalse(has(findings, "HELM_CRDS_LIFECYCLE"));
        Files.write(target, base.replace("scope: Namespaced", "scope: Cluster").getBytes(StandardCharsets.UTF_8));
        findings = new Analyzer().compare(live, Input.read(chart), true);
        assertTrue(has(findings, "HELM_CRDS_LIFECYCLE"));
    }

    @Test public void conversionAndOtherSpecChangesAreNotHiddenByDefaulting() throws Exception {
        String schema = "        type: object\n";
        String base = crd(version("v1", true, true, schema), "v1");
        Input omitted = Input.read(file("omitted.yaml", base));
        Input webhook = Input.read(file("webhook.yaml", base.replace("  scope: Namespaced\n",
                "  scope: Namespaced\n  conversion:\n    strategy: Webhook\n")));
        List<Finding> findings = new Analyzer().compare(omitted, webhook, false);
        assertTrue(has(findings, "SPEC_CHANGED"));
        assertTrue(has(findings, "CONVERSION_CHANGED"));

        Input extra = Input.read(file("extra.yaml", base.replace("  scope: Namespaced\n",
                "  scope: Namespaced\n  conversion:\n    strategy: None\n    extra: value\n")));
        findings = new Analyzer().compare(omitted, extra, false);
        assertTrue(has(findings, "SPEC_CHANGED"));
        assertTrue(has(findings, "CONVERSION_CHANGED"));

        Input otherChange = Input.read(file("other.yaml", base.replace("  scope: Namespaced\n",
                "  scope: Cluster\n  conversion:\n    strategy: None\n")));
        findings = new Analyzer().compare(omitted, otherChange, false);
        assertTrue(has(findings, "SPEC_CHANGED"));
        assertFalse(has(findings, "CONVERSION_CHANGED"));
    }

    @Test public void rejectsInvalidCrdVersionsAndDuplicateYamlKeys() throws Exception {
        String invalidVersion = version("v1", true, false, null);
        Path noStorage = file("no-storage.yaml", crd(invalidVersion, null));
        assertInvalid(noStorage, "exactly one storage version");
        Path duplicate = file("duplicate-version.yaml",
                crd(version("v1", true, true, null) + version("v1", true, false, null), null));
        assertInvalid(duplicate, "duplicate version");
        Path duplicateKey = file("duplicate-key.yaml",
                crd(version("v1", true, true, null), null).replace("  scope: Namespaced\n",
                        "  scope: Namespaced\n  scope: Cluster\n"));
        assertInvalid(duplicateKey, "Invalid YAML");
    }

    private void assertInvalid(Path path, String message) throws Exception {
        try {
            Input.read(path);
            fail("Expected invalid input: " + path);
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }

    @Test public void invalidArchiveProducesAnErrorNotASuccess() throws Exception {
        Path chart = temp.newFolder("chart").toPath();
        Files.write(chart.resolve("Chart.yaml"), "name: root\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(chart.resolve("charts"));
        Files.write(chart.resolve("charts/broken.tgz"), "not a gzip archive".getBytes(StandardCharsets.UTF_8));
        Path baseline = file("old.yaml", crd(version("v1", true, true, null), null));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int exit = Main.run(new String[]{"--baseline", baseline.toString(), "--target", chart.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
        assertEquals(2, exit);
        assertTrue(errors.toString("UTF-8").contains("Error:"));
    }

    @Test public void reusedAnalyzerDoesNotLeakPreviousResults() throws Exception {
        String schema = "        type: object\n        properties:\n          foo:\n            type: string\n";
        Path original = file("old.yaml", crd(version("v1", true, true, schema), "v1"));
        Path changed = file("new.yaml", crd(version("v1", true, true, schema.replace("type: string", "type: integer")), "v1"));
        Input oldInput = Input.read(original);
        Analyzer analyzer = new Analyzer();
        List<Finding> first = analyzer.compare(oldInput, Input.read(changed), false);
        assertTrue(has(first, "SCHEMA_TYPE_CHANGED"));
        int firstCount = first.size();
        List<Finding> second = analyzer.compare(oldInput, oldInput, false);
        assertFalse(has(second, "SCHEMA_TYPE_CHANGED"));
        assertTrue(has(first, "SCHEMA_TYPE_CHANGED"));
        assertEquals(firstCount, first.size());
    }
}
