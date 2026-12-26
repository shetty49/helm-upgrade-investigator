package dev.helminspector;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Main {
    private static final String USAGE = "Usage: java -jar helm-upgrade-investigator.jar "
            + "--target <chart-directory|crd.yaml> (--baseline <chart-directory|crd.yaml> | --context <kube-context>) "
            + "[--format text|json] [--fail-on-unknown | --allow-unknown] "
            + "[--check-kyverno-legacy-policies] "
            + "[--render-helm --release <name> --namespace <namespace> "
            + "[--kube-version <version>] [--baseline-values <file>] [--target-values <file>]]\n"
            + "   or: java -jar helm-upgrade-investigator.jar --webhook-tests <cases.yaml> --context <kube-context> "
            + "[--compare-context <kube-context>] [--format text|json] [--fail-on-unknown | --allow-unknown]";

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && "--help".equals(args[0])) {
                out.println(USAGE);
                return 0;
            }
            Map<String, String> options = new LinkedHashMap<String, String>();
            boolean failOnUnknown = false;
            boolean allowUnknown = false;
            boolean renderHelm = false;
            boolean checkKyvernoLegacyPolicies = false;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--fail-on-unknown".equals(arg)) {
                    if (failOnUnknown) {
                        throw new IllegalArgumentException("Duplicate option: " + arg);
                    }
                    failOnUnknown = true;
                } else if ("--allow-unknown".equals(arg)) {
                    if (allowUnknown) {
                        throw new IllegalArgumentException("Duplicate option: " + arg);
                    }
                    allowUnknown = true;
                } else if ("--render-helm".equals(arg)) {
                    if (renderHelm) throw new IllegalArgumentException("Duplicate option: " + arg);
                    renderHelm = true;
                } else if ("--check-kyverno-legacy-policies".equals(arg)) {
                    if (checkKyvernoLegacyPolicies) throw new IllegalArgumentException("Duplicate option: " + arg);
                    checkKyvernoLegacyPolicies = true;
                } else if ("--target".equals(arg) || "--baseline".equals(arg) || "--context".equals(arg)
                        || "--format".equals(arg) || "--release".equals(arg) || "--namespace".equals(arg)
                        || "--kube-version".equals(arg) || "--baseline-values".equals(arg) || "--target-values".equals(arg)
                        || "--webhook-tests".equals(arg) || "--compare-context".equals(arg)) {
                    if (options.containsKey(arg) || i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        throw new IllegalArgumentException("Missing value or duplicate option: " + arg);
                    }
                    options.put(arg, args[++i]);
                } else {
                    throw new IllegalArgumentException("Unknown option: " + arg);
                }
            }
            if (failOnUnknown && allowUnknown) {
                throw new IllegalArgumentException("--fail-on-unknown and --allow-unknown cannot be combined.");
            }
            if (options.containsKey("--webhook-tests")) {
                if (renderHelm) throw new IllegalArgumentException("--render-helm cannot be combined with --webhook-tests.");
                if (checkKyvernoLegacyPolicies) {
                    throw new IllegalArgumentException("--check-kyverno-legacy-policies cannot be combined with --webhook-tests.");
                }
                return runWebhookTests(options, allowUnknown, out);
            }
            if (options.containsKey("--compare-context")) {
                throw new IllegalArgumentException("--compare-context requires --webhook-tests.");
            }
            if (!options.containsKey("--target") || options.containsKey("--baseline") == options.containsKey("--context")) {
                throw new IllegalArgumentException("Specify --target and exactly one of --baseline or --context.");
            }
            String format = options.getOrDefault("--format", "text");
            if (!"text".equals(format) && !"json".equals(format)) {
                throw new IllegalArgumentException("Format must be text or json.");
            }
            String context = options.get("--context");
            if (context != null && context.trim().isEmpty()) {
                throw new IllegalArgumentException("Context must not be empty.");
            }
            String[] renderOptions = {"--release", "--namespace", "--kube-version", "--baseline-values", "--target-values"};
            for (String option : renderOptions) {
                if (options.containsKey(option) && !renderHelm) {
                    throw new IllegalArgumentException(option + " requires --render-helm.");
                }
                if (options.containsKey(option) && options.get(option).trim().isEmpty()) {
                    throw new IllegalArgumentException(option + " must not be empty.");
                }
            }
            Path targetPath = Paths.get(options.get("--target"));
            Path baselinePath = context == null ? Paths.get(options.get("--baseline")) : null;
            String kyvernoVersion = null;
            if (checkKyvernoLegacyPolicies) {
                if (context == null) {
                    throw new IllegalArgumentException("--check-kyverno-legacy-policies requires --context.");
                }
                kyvernoVersion = KyvernoLegacy.targetVersion(targetPath);
            }
            if (renderHelm) {
                String release = options.get("--release");
                if (release == null || release.length() > 53
                        || !release.matches("[a-z0-9]([-a-z0-9.]*[a-z0-9])?")) {
                    throw new IllegalArgumentException("--render-helm requires a valid --release name.");
                }
                if (!options.containsKey("--namespace")) {
                    throw new IllegalArgumentException("--render-helm requires --namespace.");
                }
                if (!Files.isDirectory(targetPath) && (baselinePath == null || !Files.isDirectory(baselinePath))) {
                    throw new IllegalArgumentException("--render-helm requires at least one chart directory.");
                }
                if (options.containsKey("--target-values") && !Files.isDirectory(targetPath)) {
                    throw new IllegalArgumentException("--target-values requires a target chart directory.");
                }
                if (options.containsKey("--baseline-values") && (baselinePath == null || !Files.isDirectory(baselinePath))) {
                    throw new IllegalArgumentException("--baseline-values requires a baseline chart directory.");
                }
            }
            Input target = readInput(targetPath, renderHelm, options, "--target-values", true);
            Input baseline = context == null ? readInput(baselinePath, renderHelm, options, "--baseline-values", false)
                    : Cluster.read(target, context);
            List<Finding> findings = new Analyzer().compare(baseline, target, context != null);
            if (checkKyvernoLegacyPolicies) {
                findings.addAll(KyvernoLegacy.check(context, kyvernoVersion));
            }
            boolean warnings = false;
            boolean unknowns = false;
            for (Finding finding : findings) {
                warnings |= "WARNING".equals(finding.severity);
                unknowns |= "UNKNOWN".equals(finding.severity);
            }
            Map<String, Object> report = new LinkedHashMap<String, Object>();
            report.put("schemaVersion", 1);
            report.put("mode", context == null ? "offline" : "cluster");
            if (renderHelm) report.put("renderHelm", true);
            if (checkKyvernoLegacyPolicies) report.put("checkKyvernoLegacyPolicies", true);
            if (context != null) {
                report.put("context", context);
            }
            report.put("target", options.get("--target"));
            if (context == null) {
                report.put("baseline", options.get("--baseline"));
            }
            report.put("targetCrdCount", target.crds.size());
            report.put("targetWebhookConfigurationCount", target.webhooks.size());
            report.put("findings", findings);
            report.put("complete", !unknowns);
            if ("json".equals(format)) {
                out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report));
            } else {
                out.println("Helm Upgrade Investigator (read-only)");
                out.println("Mode: " + (context == null ? "offline" : "cluster; context: " + context));
                out.println("Target CRDs: " + target.crds.size());
                out.println("Target webhook configurations: " + target.webhooks.size());
                for (Finding finding : findings) {
                    out.println("[" + finding.severity + "] " + finding.code
                            + (finding.resource == null ? "" : " (" + finding.resource + ")") + ": " + finding.message);
                }
                out.println("No upgrade safety guarantee. No cluster changes were made.");
            }
            if (!allowUnknown && unknowns) {
                return 3;
            }
            return warnings ? 1 : 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("Error: interrupted");
            return 2;
        } catch (Exception e) {
            err.println("Error: " + e.getMessage());
            err.println(USAGE);
            return 2;
        }
    }

    private static Input readInput(Path path, boolean render, Map<String, String> options, String valuesOption,
                                   boolean upgrade) throws IOException, InterruptedException {
        if (!render || !Files.isDirectory(path)) return Input.read(path);
        Path values = options.containsKey(valuesOption) ? Paths.get(options.get(valuesOption)) : null;
        return Helm.render(path, options.get("--release"), options.get("--namespace"), options.get("--kube-version"),
                values, upgrade);
    }

    private static int runWebhookTests(Map<String, String> options, boolean allowUnknown, PrintStream out)
            throws IOException, InterruptedException {
        for (String key : options.keySet()) {
            if (!"--webhook-tests".equals(key) && !"--context".equals(key)
                    && !"--compare-context".equals(key) && !"--format".equals(key)) {
                throw new IllegalArgumentException(key + " cannot be combined with --webhook-tests.");
            }
        }
        String context = options.get("--context");
        String compareContext = options.get("--compare-context");
        if (context == null || context.trim().isEmpty()) {
            throw new IllegalArgumentException("--webhook-tests requires a non-empty --context.");
        }
        if (compareContext != null && (compareContext.trim().isEmpty() || compareContext.equals(context))) {
            throw new IllegalArgumentException("--compare-context must be non-empty and different from --context.");
        }
        String format = options.getOrDefault("--format", "text");
        if (!"text".equals(format) && !"json".equals(format)) {
            throw new IllegalArgumentException("Format must be text or json.");
        }
        WebhookRuntime.Result result = WebhookRuntime.run(Paths.get(options.get("--webhook-tests")), context, compareContext);
        if ("json".equals(format)) {
            out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(result.report));
        } else {
            out.println("Webhook runtime tests (server-side CREATE dry runs)");
            for (Map<String, Object> test : result.cases) {
                out.println("Case: " + test.get("name"));
                out.println("  " + context + ": " + test.get("primary"));
                if (compareContext != null) out.println("  " + compareContext + ": " + test.get("comparison"));
            }
            for (Finding finding : result.findings) {
                out.println("[" + finding.severity + "] " + finding.code
                        + (finding.resource == null ? "" : " (" + finding.resource + ")") + ": " + finding.message);
            }
        }
        boolean warnings = false;
        boolean unknowns = false;
        boolean errors = false;
        for (Finding finding : result.findings) {
            warnings |= "WARNING".equals(finding.severity);
            unknowns |= "UNKNOWN".equals(finding.severity);
            errors |= "WEBHOOK_RUNTIME_ERROR".equals(finding.code);
        }
        if (errors || (!allowUnknown && unknowns)) return 3;
        return warnings ? 1 : 0;
    }
}
