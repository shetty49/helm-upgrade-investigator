package dev.helminspector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WebhookRuntime {
    private static final int LIMIT = 10 * 1024 * 1024;
    private static final int TOTAL_LIMIT = 32 * 1024 * 1024;
    private static final Pattern DENIAL = Pattern.compile("admission webhook \"([^\"\\r\\n]+)\" denied the request");

    static Result run(Path file, String context, String compareContext)
            throws IOException, InterruptedException {
        List<Case> cases = readCases(file, compareContext != null);
        List<Finding> findings = new ArrayList<Finding>();
        findings.add(new Finding("UNKNOWN", "WEBHOOK_RUNTIME_SCOPE", null,
                "Only the supplied CREATE cases were tested. Acceptance does not prove a specific webhook ran; "
                        + "dry runs can invoke webhooks and external side effects."));
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        for (Case test : cases) {
            Observation first = execute(test, context);
            evaluate(test.name, context, test.expected, first, findings);
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("name", test.name);
            entry.put("manifest", test.path.toString());
            entry.put("primary", first.report(test.expected));
            if (compareContext != null) {
                Observation second = execute(test, compareContext);
                evaluate(test.name, compareContext, test.compareExpected, second, findings);
                entry.put("comparison", second.report(test.compareExpected));
                if (!"unknown".equals(first.outcome) && !"unknown".equals(second.outcome)
                        && (!first.outcome.equals(second.outcome)
                        || !java.util.Objects.equals(first.webhook, second.webhook))) {
                    findings.add(new Finding("WARNING", "WEBHOOK_RUNTIME_OUTCOME_CHANGED", test.name,
                            "Observed CREATE outcome differs between contexts; review the reported outcomes."));
                }
            }
            results.add(entry);
        }
        Map<String, Object> report = new LinkedHashMap<String, Object>();
        report.put("schemaVersion", 1);
        report.put("mode", "webhook-runtime");
        report.put("context", context);
        if (compareContext != null) report.put("compareContext", compareContext);
        report.put("cases", results);
        report.put("findings", findings);
        report.put("complete", false);
        return new Result(report, findings, results);
    }

    private static List<Case> readCases(Path file, boolean compare) throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        Map<String, Object> root = Input.readSingleDocument(absolute);
        keys(root, "case file", "cases");
        Object rawCases = root.get("cases");
        if (!(rawCases instanceof List) || ((List<?>) rawCases).isEmpty() || ((List<?>) rawCases).size() > 100) {
            throw new IllegalArgumentException("case file: cases must contain between 1 and 100 entries");
        }
        List<Case> cases = new ArrayList<Case>();
        Set<String> names = new HashSet<String>();
        int total = 0;
        for (Object raw : (List<?>) rawCases) {
            Map<String, Object> entry = Crd.map(raw, "case");
            keys(entry, "case", "name", "manifest", "expected", "compareExpected");
            String name = Crd.string(entry.get("name"), "case name");
            if (!names.add(name)) throw new IllegalArgumentException("duplicate case name: " + name);
            Path manifest = absolute.getParent().resolve(Crd.string(entry.get("manifest"), "case manifest")).normalize();
            byte[] data = readManifest(manifest);
            if (data.length > TOTAL_LIMIT - total) {
                throw new IllegalArgumentException("case file: combined manifests exceed size limit");
            }
            total += data.length;
            Map<String, Object> object = Input.readSingleDocument(new ByteArrayInputStream(data), manifest.toString());
            Crd.string(object.get("apiVersion"), manifest + ": apiVersion");
            String kind = Crd.string(object.get("kind"), manifest + ": kind");
            if (kind.endsWith("List")) {
                throw new IllegalArgumentException(manifest + ": list resources are not supported");
            }
            Crd.string(Crd.map(object.get("metadata"), manifest + ": metadata").get("name"),
                    manifest + ": metadata.name");
            Expectation expected = expectation(entry.get("expected"), name + " expected");
            if (compare != entry.containsKey("compareExpected")) {
                throw new IllegalArgumentException(name + ": compareExpected is required only with --compare-context");
            }
            Expectation second = compare ? expectation(entry.get("compareExpected"), name + " compareExpected") : null;
            cases.add(new Case(name, manifest, data, expected, second));
        }
        return cases;
    }

    private static byte[] readManifest(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException(path + ": expected a regular file");
        try (InputStream input = Files.newInputStream(path); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > LIMIT - output.size()) throw new IllegalArgumentException(path + ": manifest exceeds size limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static Expectation expectation(Object value, String label) {
        Map<String, Object> object = Crd.map(value, label);
        keys(object, label, "outcome", "webhook");
        String outcome = Crd.string(object.get("outcome"), label + " outcome");
        if ("accepted".equals(outcome)) {
            if (object.containsKey("webhook")) throw new IllegalArgumentException(label + ": accepted cannot specify a webhook");
            return new Expectation(outcome, null);
        }
        if ("denied".equals(outcome)) {
            return new Expectation(outcome, Crd.string(object.get("webhook"), label + " webhook"));
        }
        throw new IllegalArgumentException(label + ": outcome must be accepted or denied");
    }

    private static void keys(Map<String, Object> object, String label, String... allowed) {
        Set<String> permitted = new HashSet<String>(Arrays.asList(allowed));
        for (String key : object.keySet()) {
            if (!permitted.contains(key)) throw new IllegalArgumentException(label + ": unknown field " + key);
        }
    }

    private static Observation execute(Case test, String context) throws IOException, InterruptedException {
        List<String> command = Arrays.asList("kubectl", "--context=" + context, "create", "--dry-run=server",
                "-f", "-", "-o", "name", "--request-timeout=20s");
        Command result = Command.run(command, "kubectl dry-run for " + test.name, LIMIT, 30, test.data);
        if (result.exitCode == 0) {
            return new Observation("accepted", null, result.stderr);
        }
        Matcher denial = DENIAL.matcher(result.stderr);
        if (denial.find()) return new Observation("denied", denial.group(1), result.stderr);
        return new Observation("unknown", null, "kubectl exited " + result.exitCode
                + (result.stderr.isEmpty() ? " without diagnostics" : ": " + result.stderr));
    }

    private static void evaluate(String name, String context, Expectation expected, Observation actual, List<Finding> findings) {
        if ("unknown".equals(actual.outcome)) {
            findings.add(new Finding("UNKNOWN", "WEBHOOK_RUNTIME_ERROR", name,
                    "Could not classify the result in context " + context + ": " + actual.diagnostic));
        } else {
            if ("accepted".equals(actual.outcome) && !actual.diagnostic.isEmpty()) {
                findings.add(new Finding("UNKNOWN", "WEBHOOK_RUNTIME_DIAGNOSTIC", name,
                        "kubectl reported in context " + context + ": " + actual.diagnostic));
            }
            if (!expected.outcome.equals(actual.outcome) || !java.util.Objects.equals(expected.webhook, actual.webhook)) {
                findings.add(new Finding("WARNING", "WEBHOOK_RUNTIME_EXPECTATION_MISMATCH", name,
                        "Observed outcome in context " + context + " differs from the expected outcome; review the case result."));
            }
        }
    }

    private static final class Case {
        final String name;
        final Path path;
        final byte[] data;
        final Expectation expected;
        final Expectation compareExpected;
        Case(String name, Path path, byte[] data, Expectation expected, Expectation compareExpected) {
            this.name = name;
            this.path = path;
            this.data = data;
            this.expected = expected;
            this.compareExpected = compareExpected;
        }
    }

    private static final class Expectation {
        final String outcome;
        final String webhook;
        Expectation(String outcome, String webhook) {
            this.outcome = outcome;
            this.webhook = webhook;
        }
    }

    private static final class Observation {
        final String outcome;
        final String webhook;
        final String diagnostic;
        Observation(String outcome, String webhook, String diagnostic) {
            this.outcome = outcome;
            this.webhook = webhook;
            this.diagnostic = diagnostic;
        }
        Map<String, Object> report(Expectation expected) {
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("expectedOutcome", expected.outcome);
            if (expected.webhook != null) result.put("expectedWebhook", expected.webhook);
            result.put("outcome", outcome);
            if (webhook != null) result.put("webhook", webhook);
            if ("denied".equals(outcome)) result.put("diagnostic", diagnostic);
            result.put("matchesExpected", "unknown".equals(outcome) ? null
                    : expected.outcome.equals(outcome) && java.util.Objects.equals(expected.webhook, webhook));
            return result;
        }
    }

    static final class Result {
        final Map<String, Object> report;
        final List<Finding> findings;
        final List<Map<String, Object>> cases;

        Result(Map<String, Object> report, List<Finding> findings, List<Map<String, Object>> cases) {
            this.report = report;
            this.findings = findings;
            this.cases = cases;
        }
    }
}
