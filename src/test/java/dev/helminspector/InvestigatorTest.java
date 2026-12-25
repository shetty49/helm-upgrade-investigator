package dev.helminspector;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.InputStream;
import java.util.List;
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
        assertEquals(0, Main.run(args, new PrintStream(output), new PrintStream(errors)));
        assertTrue(output.toString("UTF-8").contains("\"complete\" : false"));
        assertTrue(output.toString("UTF-8").contains("STORED_VERSIONS_UNKNOWN"));
        String[] strict = {"--target", newInput.toString(), "--baseline", oldInput.toString(), "--fail-on-unknown"};
        assertEquals(3, Main.run(strict, new PrintStream(output), new PrintStream(errors)));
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
        assertEquals(1, clusterProcess(target, "fixture"));
        assertEquals(0, clusterProcess(target, "missing"));
        assertEquals(2, clusterProcess(target, "forbidden"));
    }

    private int clusterProcess(Path target, String context) throws Exception {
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
        if ("fixture".equals(context)) assertTrue(text, text.contains("SCHEMA_TYPE_CHANGED"));
        if ("missing".equals(context)) assertTrue(text, text.contains("NOT_INSTALLED"));
        if ("forbidden".equals(context)) assertTrue(text, text.contains("fixture authorization denied"));
        return exit;
    }
}
