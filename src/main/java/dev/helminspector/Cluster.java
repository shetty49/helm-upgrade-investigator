package dev.helminspector;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

final class Cluster {
    private static final int OUTPUT_LIMIT = 12 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    static Input read(Input target, String context) throws IOException, InterruptedException {
        Input baseline = new Input();
        for (String name : target.crds.keySet()) {
            if (!name.matches("[a-z0-9]([-a-z0-9.]*[a-z0-9])?")) {
                throw new IllegalArgumentException("Invalid CRD name: " + name);
            }
            List<String> command = Arrays.asList("kubectl", "--context=" + context, "get", "crd",
                    name, "--ignore-not-found", "-o", "json", "--request-timeout=20s");
            Command result = Command.run(command, "kubectl for " + name, OUTPUT_LIMIT, 30);
            if (result.exitCode != 0) {
                throw new IOException("kubectl failed for " + name + " (exit " + result.exitCode
                        + "): " + result.stderr + (result.stdout.isEmpty() ? "" : " " + result.stdout));
            }
            if (!result.stderr.isEmpty()) {
                baseline.limitations.add(new Finding("UNKNOWN", "KUBECTL_DIAGNOSTIC", name,
                        "kubectl reported: " + result.stderr));
            }
            if (!result.stdout.isEmpty()) {
                Object document = JSON.readValue(result.stdout, Object.class);
                Crd crd = new Crd(Crd.map(document, "kubectl result"), "cluster");
                if (!name.equals(crd.name)) {
                    throw new IOException("kubectl returned an unexpected CRD name for " + name);
                }
                baseline.crds.put(name, crd);
            }
        }
        return baseline;
    }
}
