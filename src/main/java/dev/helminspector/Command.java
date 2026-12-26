package dev.helminspector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Command {
    final int exitCode;
    final String stdout;
    final String stderr;

    private Command(int exitCode, String stdout, String stderr) {
        this.exitCode = exitCode;
        this.stdout = stdout;
        this.stderr = stderr;
    }

    static Command run(List<String> args, String label, int limit, int timeoutSeconds)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(args).start();
        ExecutorService readers = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> output = readers.submit(() -> read(process.getInputStream(), limit, label));
            Future<byte[]> errors = readers.submit(() -> read(process.getErrorStream(), limit, label));
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new IOException(label + " timed out");
            }
            return new Command(process.exitValue(), result(output, label), result(errors, label));
        } finally {
            process.destroyForcibly();
            readers.shutdownNow();
        }
    }

    private static String result(Future<byte[]> future, String label) throws IOException, InterruptedException {
        try {
            return new String(future.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8).trim();
        } catch (ExecutionException e) {
            throw new IOException("Failed to read " + label + " output: " + e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("Timed out reading " + label + " output", e);
        }
    }

    private static byte[] read(InputStream stream, int limit, String label) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            boolean exceeded = false;
            while ((count = input.read(buffer)) != -1) {
                if (count <= limit - output.size()) {
                    output.write(buffer, 0, count);
                } else {
                    exceeded = true;
                }
            }
            if (exceeded) {
                throw new IOException(label + " output exceeded the " + limit + " byte limit");
            }
            return output.toByteArray();
        }
    }
}
