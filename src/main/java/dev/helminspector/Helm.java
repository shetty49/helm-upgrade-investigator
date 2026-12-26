package dev.helminspector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class Helm {
    private static final int OUTPUT_LIMIT = 32 * 1024 * 1024;

    static Input render(Path chart, String release, String namespace, String kubeVersion,
                        Path values, boolean upgrade) throws IOException, InterruptedException {
        if (!Files.isDirectory(chart) || !Files.isRegularFile(chart.resolve("Chart.yaml"))) {
            throw new IllegalArgumentException(chart + ": expected an unpacked Helm chart directory");
        }
        if (values != null && !Files.isRegularFile(values)) {
            throw new IllegalArgumentException(values + ": values file does not exist or is not a regular file");
        }
        List<String> args = new ArrayList<String>();
        args.add("helm");
        args.add("template");
        args.add(release);
        args.add(chart.toAbsolutePath().toString());
        args.add("--include-crds");
        args.add("--namespace=" + namespace);
        if (upgrade) args.add("--is-upgrade");
        if (kubeVersion != null) args.add("--kube-version=" + kubeVersion);
        if (values != null) {
            args.add("--values");
            args.add(values.toAbsolutePath().toString());
        }
        Command result = Command.run(args, "helm template for " + chart, OUTPUT_LIMIT, 60);
        if (result.exitCode != 0) {
            throw new IOException("helm template failed for " + chart + " (exit " + result.exitCode + ")"
                    + (result.stderr.isEmpty() ? "; no diagnostic output" : ": " + result.stderr));
        }
        Input input = Input.rendered(result.stdout, chart.toString());
        input.limitations.add(new Finding("UNKNOWN", "HELM_RENDER_CONTEXT", null,
                "Rendered " + chart + " as " + (upgrade ? "an upgrade" : "an install") + " for release "
                        + release + " in namespace " + namespace + "; "
                        + (kubeVersion == null ? "Helm's default Kubernetes version was used."
                                : "Kubernetes version " + kubeVersion + " was requested.")));
        if (!result.stderr.isEmpty()) {
            input.limitations.add(new Finding("UNKNOWN", "HELM_DIAGNOSTIC", null, "helm reported: " + result.stderr));
        }
        return input;
    }
}
