package dev.helminspector;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

final class Input {
    final Map<String, Crd> crds = new LinkedHashMap<String, Crd>();
    final List<Finding> limitations = new ArrayList<Finding>();

    static Input read(Path path) throws IOException {
        Input input = new Input();
        if (Files.isDirectory(path)) {
            if (!Files.isRegularFile(path.resolve("Chart.yaml"))) {
                throw new IllegalArgumentException(path + ": directory must be an unpacked Helm chart with Chart.yaml");
            }
            input.limitations.add(new Finding("UNKNOWN", "CHART_COVERAGE", null,
                    "Only the chart's root crds/ directory is analyzed. Templates, subcharts, hooks and external CRD managers are not analyzed."));
            Path crds = path.resolve("crds");
            if (Files.exists(crds)) {
                if (!Files.isDirectory(crds)) {
                    throw new IllegalArgumentException(crds + " is not a directory");
                }
                List<Path> files = new ArrayList<Path>();
                try (Stream<Path> stream = Files.walk(crds)) {
                    stream.filter(Files::isRegularFile).filter(Input::yamlFile).forEach(files::add);
                }
                Collections.sort(files);
                for (Path file : files) {
                    input.readFile(file, "chart-crds");
                }
            }
        } else if (Files.isRegularFile(path)) {
            input.readFile(path, "file");
        } else {
            throw new IllegalArgumentException(path + ": input does not exist or is not a regular file");
        }
        return input;
    }

    private static boolean yamlFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json");
    }

    private void readFile(Path file, String origin) throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(10 * 1024 * 1024);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        try (InputStream stream = Files.newInputStream(file)) {
            int index = 0;
            for (Object document : yaml.loadAll(stream)) {
                index++;
                if (document == null) {
                    continue;
                }
                validateTree(document, Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()),
                        Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()), 0);
                Map<String, Object> object = Crd.map(document, file + " document " + index);
                Crd crd = new Crd(object, origin);
                if (crds.put(crd.name, crd) != null) {
                    throw new IllegalArgumentException(file + ": duplicate CRD " + crd.name);
                }
            }
        } catch (org.yaml.snakeyaml.error.YAMLException e) {
            throw new IllegalArgumentException("Invalid YAML in " + file + ": " + e.getMessage(), e);
        }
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
