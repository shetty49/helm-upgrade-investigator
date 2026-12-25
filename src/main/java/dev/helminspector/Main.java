package dev.helminspector;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Main {
    private static final String USAGE = "Usage: java -jar helm-upgrade-investigator.jar "
            + "--target <chart-directory|crd.yaml> (--baseline <chart-directory|crd.yaml> | --context <kube-context>) "
            + "[--format text|json] [--fail-on-unknown | --allow-unknown]";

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
                } else if ("--target".equals(arg) || "--baseline".equals(arg) || "--context".equals(arg) || "--format".equals(arg)) {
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
            Input target = Input.read(Paths.get(options.get("--target")));
            Input baseline = context == null ? Input.read(Paths.get(options.get("--baseline"))) : Cluster.read(target, context);
            List<Finding> findings = new Analyzer().compare(baseline, target, context != null);
            boolean warnings = false;
            boolean unknowns = false;
            for (Finding finding : findings) {
                warnings |= "WARNING".equals(finding.severity);
                unknowns |= "UNKNOWN".equals(finding.severity);
            }
            Map<String, Object> report = new LinkedHashMap<String, Object>();
            report.put("schemaVersion", 1);
            report.put("mode", context == null ? "offline" : "cluster");
            if (context != null) {
                report.put("context", context);
            }
            report.put("target", options.get("--target"));
            if (context == null) {
                report.put("baseline", options.get("--baseline"));
            }
            report.put("targetCrdCount", target.crds.size());
            report.put("findings", findings);
            report.put("complete", !unknowns);
            if ("json".equals(format)) {
                out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report));
            } else {
                out.println("Helm Upgrade Investigator (read-only)");
                out.println("Mode: " + (context == null ? "offline" : "cluster; context: " + context));
                out.println("Target CRDs: " + target.crds.size());
                for (Finding finding : findings) {
                    out.println("[" + finding.severity + "] " + finding.code
                            + (finding.resource == null ? "" : " (" + finding.resource + ")") + ": " + finding.message);
                }
                out.println("No upgrade safety guarantee. No changes were made.");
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
}
