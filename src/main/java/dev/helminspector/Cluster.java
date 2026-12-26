package dev.helminspector;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class Cluster {
    private static final int OUTPUT_LIMIT = 12 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    static Input read(Input target, String context) throws IOException, InterruptedException {
        Input baseline = new Input();
        for (String name : target.crds.keySet()) {
            Map<String, Object> result = readResource("crd", name, "CRD", context, baseline);
            if (result != null) {
                Crd crd = new Crd(result, "cluster");
                if (!name.equals(crd.name)) {
                    throw new IOException("kubectl returned an unexpected CRD name for " + name);
                }
                baseline.crds.put(name, crd);
            }
        }
        for (WebhookConfig targetWebhook : target.webhooks.values()) {
            Map<String, Object> result = readResource(targetWebhook.resourceType(), targetWebhook.name,
                    "webhook configuration", context, baseline);
            if (result != null) {
                WebhookConfig webhook = new WebhookConfig(result, "cluster");
                if (!targetWebhook.key().equals(webhook.key())) {
                    throw new IOException("kubectl returned an unexpected webhook configuration for " + targetWebhook.key());
                }
                baseline.webhooks.put(webhook.key(), webhook);
            }
        }
        return baseline;
    }

    private static Map<String, Object> readResource(String type, String name, String label, String context, Input baseline)
            throws IOException, InterruptedException {
        if (!name.matches("[a-z0-9]([-a-z0-9.]*[a-z0-9])?")) {
            throw new IllegalArgumentException("Invalid " + label + " name: " + name);
        }
        List<String> command = Arrays.asList("kubectl", "--context=" + context, "get", type,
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
        return result.stdout.isEmpty() ? null : Crd.map(JSON.readValue(result.stdout, Object.class), "kubectl result");
    }
}
