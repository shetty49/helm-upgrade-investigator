package dev.helminspector;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            ExecutorService reader = Executors.newSingleThreadExecutor();
            try {
                Future<byte[]> output = reader.submit(() -> readOutput(process.getInputStream()));
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("kubectl timed out for " + name);
                }
                byte[] bytes;
                try {
                    bytes = output.get(5, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    throw new IOException("Failed to read kubectl output for " + name, e.getCause());
                } catch (TimeoutException e) {
                    throw new IOException("Timed out reading kubectl output for " + name, e);
                }
                String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim();
                if (process.exitValue() != 0) {
                    throw new IOException("kubectl failed for " + name + " (exit " + process.exitValue() + "): " + text);
                }
                if (!text.isEmpty()) {
                    Object document = JSON.readValue(text, Object.class);
                    Crd crd = new Crd(Crd.map(document, "kubectl result"), "cluster");
                    if (!name.equals(crd.name)) {
                        throw new IOException("kubectl returned an unexpected CRD name for " + name);
                    }
                    baseline.crds.put(name, crd);
                }
            } finally {
                process.destroyForcibly();
                reader.shutdownNow();
            }
        }
        return baseline;
    }

    private static byte[] readOutput(InputStream stream) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            boolean exceeded = false;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count <= OUTPUT_LIMIT) {
                    output.write(buffer, 0, count);
                } else {
                    exceeded = true;
                }
            }
            if (exceeded) {
                throw new IOException("kubectl output exceeded the 12 MiB limit");
            }
            return output.toByteArray();
        }
    }
}
