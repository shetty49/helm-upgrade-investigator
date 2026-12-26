package dev.helminspector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

final class Input {
    private static final long MAX_ARCHIVE_BYTES = 128L * 1024 * 1024;
    private static final int MAX_ARCHIVE_ENTRY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CHART_DEPTH = 8;
    private static final int MAX_ARCHIVE_ENTRIES = 20000;
    final Map<String, Crd> crds = new LinkedHashMap<String, Crd>();
    final Map<String, WebhookConfig> webhooks = new LinkedHashMap<String, WebhookConfig>();
    final List<Finding> limitations = new ArrayList<Finding>();

    static Input read(Path path) throws IOException {
        Input input = new Input();
        if (Files.isDirectory(path)) {
            if (!Files.isRegularFile(path.resolve("Chart.yaml"))) {
                throw new IllegalArgumentException(path + ": directory must be an unpacked Helm chart with Chart.yaml");
            }
            input.limitations.add(new Finding("UNKNOWN", "CHART_COVERAGE", null,
                    "Chart templates, hooks, effective values and external CRD or webhook managers are not analyzed."));
            input.readChart(path, 0);
        } else if (Files.isRegularFile(path)) {
            input.readFile(path, "file");
        } else {
            throw new IllegalArgumentException(path + ": input does not exist or is not a regular file");
        }
        return input;
    }

    static Input rendered(String yaml, String label) {
        Input input = new Input();
        input.limitations.add(new Finding("UNKNOWN", "HELM_RENDER_SCOPE", null,
                "Only top-level CRDs and admission webhook configurations in Helm's offline output are compared. Hooks, runtime behavior, cluster lookups, "
                        + "API discovery and whether CRDs come from crds/ or templates are not established."));
        input.readStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)), "rendered-chart",
                "helm output for " + label, true);
        return input;
    }

    private void readChart(Path chart, int depth) throws IOException {
        if (depth > MAX_CHART_DEPTH) {
            throw new IllegalArgumentException(chart + ": chart nesting exceeds " + MAX_CHART_DEPTH);
        }
        Path crds = chart.resolve("crds");
        if (Files.exists(crds, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(crds) || !Files.isDirectory(crds, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(crds + ": expected a non-symlink directory");
            }
            List<Path> files = new ArrayList<Path>();
            try (Stream<Path> stream = Files.walk(crds)) {
                stream.forEach(files::add);
            }
            Collections.sort(files);
            for (Path file : files) {
                if (Files.isSymbolicLink(file)) {
                    limitations.add(new Finding("UNKNOWN", "SYMLINK_SKIPPED", null, "Skipped symlink in chart: " + file));
                } else if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && yamlFile(file)) {
                    readFile(file, "chart-crds");
                }
            }
        }
        Path charts = chart.resolve("charts");
        if (!Files.exists(charts, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(charts) || !Files.isDirectory(charts, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(charts + ": expected a non-symlink directory");
        }
        List<Path> children = new ArrayList<Path>();
        try (Stream<Path> stream = Files.list(charts)) {
            stream.forEach(children::add);
        }
        Collections.sort(children);
        for (Path child : children) {
            if (Files.isSymbolicLink(child)) {
                limitations.add(new Finding("UNKNOWN", "SYMLINK_SKIPPED", null, "Skipped symlink in chart: " + child));
            } else if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(child.resolve("Chart.yaml"), LinkOption.NOFOLLOW_LINKS)) {
                    limitations.add(new Finding("UNKNOWN", "SUBCHART_UNRECOGNIZED", null, "Directory is not an unpacked chart: " + child));
                    continue;
                }
                subchartUnknown(child.toString());
                readChart(child, depth + 1);
            } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)
                    && child.getFileName().toString().endsWith(".tgz")) {
                subchartUnknown(child.toString());
                try (InputStream stream = Files.newInputStream(child)) {
                    readArchive(stream, child.toString(), depth + 1);
                }
            } else {
                limitations.add(new Finding("UNKNOWN", "SUBCHART_UNRECOGNIZED", null, "Unsupported item in charts/: " + child));
            }
        }
    }

    private void subchartUnknown(String label) {
        limitations.add(new Finding("UNKNOWN", "SUBCHART_ENABLEMENT_UNKNOWN", null,
                "Subchart " + label + " was inspected, but its enablement is unknown; findings are conditional on its inclusion."));
    }

    private void readArchive(InputStream input, String label, int depth) throws IOException {
        if (depth > MAX_CHART_DEPTH) {
            throw new IllegalArgumentException(label + ": chart nesting exceeds " + MAX_CHART_DEPTH);
        }
        Map<String, byte[]> files = new TreeMap<String, byte[]>();
        long total = 0;
        int entries = 0;
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new GzipCompressorInputStream(input))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES || entry.getSize() < 0
                        || entry.getSize() > MAX_ARCHIVE_BYTES - total) {
                    throw new IllegalArgumentException(label + ": archive exceeds resource limits");
                }
                total += entry.getSize();
                String name = archivePath(entry.getName(), label);
                if (entry.isDirectory()) {
                    continue;
                }
                if (!entry.isFile()) {
                    limitations.add(new Finding("UNKNOWN", "ARCHIVE_ENTRY_SKIPPED", null, "Skipped non-file archive entry: " + label + "!" + name));
                    continue;
                }
                if (!name.endsWith("/Chart.yaml") && !name.contains("/crds/") && !name.endsWith(".tgz")) {
                    continue;
                }
                if (entry.getSize() > MAX_ARCHIVE_ENTRY_BYTES) {
                    throw new IllegalArgumentException(label + ": archive entry exceeds size limit: " + name);
                }
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = tar.read(buffer)) != -1) {
                    data.write(buffer, 0, count);
                }
                if (files.put(name, data.toByteArray()) != null) {
                    throw new IllegalArgumentException(label + ": duplicate archive path: " + name);
                }
            }
        }
        String root = null;
        for (String name : files.keySet()) {
            if (name.endsWith("/Chart.yaml") && name.indexOf('/') == name.lastIndexOf('/')) {
                if (root != null) {
                    throw new IllegalArgumentException(label + ": multiple chart roots in archive");
                }
                root = name.substring(0, name.indexOf('/'));
            }
        }
        if (root == null) {
            throw new IllegalArgumentException(label + ": archive has no root Chart.yaml");
        }
        readArchiveChart(files, root, label, depth);
    }

    private void readArchiveChart(Map<String, byte[]> files, String root, String label, int depth) throws IOException {
        if (depth > MAX_CHART_DEPTH) {
            throw new IllegalArgumentException(label + ": chart nesting exceeds " + MAX_CHART_DEPTH);
        }
        String crdPrefix = root + "/crds/";
        String chartsPrefix = root + "/charts/";
        Set<String> subcharts = new java.util.TreeSet<String>();
        for (Map.Entry<String, byte[]> item : files.entrySet()) {
            String name = item.getKey();
            if (name.startsWith(crdPrefix) && yamlFile(java.nio.file.Paths.get(name))) {
                readStream(new ByteArrayInputStream(item.getValue()), "chart-crds", label + "!" + name);
            } else if (name.startsWith(chartsPrefix)) {
                String remainder = name.substring(chartsPrefix.length());
                if (remainder.endsWith("/Chart.yaml") && remainder.indexOf('/') == remainder.lastIndexOf('/')) {
                    subcharts.add(remainder.substring(0, remainder.indexOf('/')));
                } else if (remainder.endsWith(".tgz") && remainder.indexOf('/') < 0) {
                    subchartUnknown(label + "!" + name);
                    readArchive(new ByteArrayInputStream(item.getValue()), label + "!" + name, depth + 1);
                }
            }
        }
        for (String child : subcharts) {
            String childRoot = chartsPrefix + child;
            subchartUnknown(label + "!" + childRoot);
            readArchiveChart(files, childRoot, label, depth + 1);
        }
    }

    private static String archivePath(String name, String label) {
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        if (name.startsWith("/") || name.contains("\\") || name.isEmpty()) {
            throw new IllegalArgumentException(label + ": unsafe archive path");
        }
        for (String part : name.split("/")) {
            if ("..".equals(part) || ".".equals(part)) {
                throw new IllegalArgumentException(label + ": unsafe archive path: " + name);
            }
        }
        return name;
    }

    private static boolean yamlFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json");
    }

    private void readFile(Path file, String origin) throws IOException {
        try (InputStream stream = Files.newInputStream(file)) {
            readStream(stream, origin, file.toString());
        }
    }

    private void readStream(InputStream stream, String origin, String label) {
        readStream(stream, origin, label, false);
    }

    private void readStream(InputStream stream, String origin, String label, boolean rendered) {
        Yaml yaml = yaml();
        try {
            int index = 0;
            for (Object document : yaml.loadAll(stream)) {
                index++;
                if (document == null) {
                    continue;
                }
                validateTree(document, Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()),
                        Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()), 0);
                Map<String, Object> object = Crd.map(document, label + " document " + index);
                if (WebhookConfig.isWebhookKind(object.get("kind"))) {
                    WebhookConfig webhook = new WebhookConfig(object, label + " document " + index);
                    if (rendered && hasHook(object)) {
                        limitations.add(new Finding("UNKNOWN", "RENDERED_HOOK_WEBHOOK", webhook.key(),
                                "This webhook configuration is a Helm hook; whether and when it runs is not established."));
                    }
                    if (webhooks.put(webhook.key(), webhook) != null) {
                        throw new IllegalArgumentException(label + ": duplicate webhook configuration " + webhook.key());
                    }
                    continue;
                }
                if (rendered && !"CustomResourceDefinition".equals(object.get("kind"))) {
                    if ("List".equals(object.get("kind"))) {
                        limitations.add(new Finding("UNKNOWN", "RENDERED_LIST_SKIPPED", null,
                                "A rendered Kubernetes List was not inspected; it may contain CRDs or webhook configurations."));
                    }
                    continue;
                }
                Crd crd = new Crd(object, origin);
                if (rendered && hasHook(object)) {
                    limitations.add(new Finding("UNKNOWN", "RENDERED_HOOK_CRD", crd.name,
                            "This CRD is a Helm hook; whether and when it runs is not established."));
                }
                if (crds.put(crd.name, crd) != null) {
                    throw new IllegalArgumentException(label + ": duplicate CRD " + crd.name);
                }
            }
        } catch (org.yaml.snakeyaml.error.YAMLException e) {
            throw new IllegalArgumentException("Invalid YAML in " + label + ": " + e.getMessage(), e);
        }
    }

    private static Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(10 * 1024 * 1024);
        return new Yaml(new SafeConstructor(options));
    }

    static Map<String, Object> readSingleDocument(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException(path + ": expected a regular file");
        }
        try (InputStream stream = Files.newInputStream(path)) {
            return readSingleDocument(stream, path.toString());
        }
    }

    static Map<String, Object> readSingleDocument(InputStream stream, String label) {
        Map<String, Object> result = null;
        try {
            for (Object document : yaml().loadAll(stream)) {
                if (document == null) {
                    continue;
                }
                if (result != null) {
                    throw new IllegalArgumentException(label + ": expected exactly one YAML document");
                }
                validateTree(document, Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()),
                        Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()), 0);
                result = Crd.map(document, label);
            }
        } catch (org.yaml.snakeyaml.error.YAMLException e) {
            throw new IllegalArgumentException("Invalid YAML in " + label + ": " + e.getMessage(), e);
        }
        if (result == null) {
            throw new IllegalArgumentException(label + ": expected exactly one YAML document");
        }
        return result;
    }

    private static boolean hasHook(Map<String, Object> object) {
        Object metadata = object.get("metadata");
        if (!(metadata instanceof Map)) return false;
        Object annotations = ((Map<?, ?>) metadata).get("annotations");
        return annotations instanceof Map && ((Map<?, ?>) annotations).containsKey("helm.sh/hook");
    }

    private static void validateTree(Object node, Set<Object> active, Set<Object> visited, int depth) {
        if (!(node instanceof Map) && !(node instanceof List)) {
            return;
        }
        if (depth > 128) {
            throw new IllegalArgumentException("YAML nesting exceeds the supported depth of 128");
        }
        if (active.contains(node)) {
            throw new IllegalArgumentException("Recursive YAML aliases are not supported");
        }
        if (visited.contains(node)) {
            return;
        }
        active.add(node);
        Iterable<?> children = node instanceof Map ? ((Map<?, ?>) node).values() : (List<?>) node;
        for (Object child : children) {
            validateTree(child, active, visited, depth + 1);
        }
        active.remove(node);
        visited.add(node);
    }
}
