package dev.helminspector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Crd {
    final String name;
    final String origin;
    final Map<String, Object> spec;
    final Map<String, Map<String, Object>> versions;
    final List<String> storedVersions;
    final boolean storedVersionsKnown;

    Crd(Map<String, Object> object, String origin) {
        this.origin = origin;
        if (!"apiextensions.k8s.io/v1".equals(object.get("apiVersion"))
                || !"CustomResourceDefinition".equals(object.get("kind"))) {
            throw new IllegalArgumentException(origin + ": expected an apiextensions.k8s.io/v1 CRD");
        }
        Map<String, Object> metadata = map(object.get("metadata"), origin + ": metadata");
        name = string(metadata.get("name"), origin + ": metadata.name");
        spec = map(object.get("spec"), origin + ": spec");
        Object rawVersions = spec.get("versions");
        if (!(rawVersions instanceof List) || ((List<?>) rawVersions).isEmpty()) {
            throw new IllegalArgumentException(origin + ": spec.versions must be a non-empty list");
        }
        versions = new LinkedHashMap<String, Map<String, Object>>();
        int storageCount = 0;
        for (Object value : (List<?>) rawVersions) {
            Map<String, Object> version = map(value, origin + ": version");
            String versionName = string(version.get("name"), origin + ": version name");
            if (!(version.get("served") instanceof Boolean) || !(version.get("storage") instanceof Boolean)) {
                throw new IllegalArgumentException(origin + ": version " + versionName + " must have boolean served and storage");
            }
            if (versions.put(versionName, version) != null) {
                throw new IllegalArgumentException(origin + ": duplicate version " + versionName);
            }
            if (Boolean.TRUE.equals(version.get("storage"))) {
                storageCount++;
            }
        }
        if (storageCount != 1) {
            throw new IllegalArgumentException(origin + ": exactly one storage version is required");
        }
        storedVersions = new ArrayList<String>();
        Object statusObject = object.get("status");
        boolean foundStoredVersions = false;
        if (statusObject != null) {
            Map<String, Object> status = map(statusObject, origin + ": status");
            if (status.containsKey("storedVersions")) {
                foundStoredVersions = true;
                Object stored = status.get("storedVersions");
                if (!(stored instanceof List)) {
                    throw new IllegalArgumentException(origin + ": status.storedVersions must be a list");
                }
                for (Object value : (List<?>) stored) {
                    storedVersions.add(string(value, origin + ": stored version"));
                }
            }
        }
        storedVersionsKnown = foundStoredVersions;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value, String label) {
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException(label + " must be a mapping");
        }
        for (Object key : ((Map<?, ?>) value).keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException(label + " must have string keys");
            }
        }
        return (Map<String, Object>) value;
    }

    static String string(Object value, String label) {
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
            throw new IllegalArgumentException(label + " must be a non-empty string");
        }
        return (String) value;
    }

    String storageVersion() {
        for (Map.Entry<String, Map<String, Object>> version : versions.entrySet()) {
            if (Boolean.TRUE.equals(version.getValue().get("storage"))) {
                return version.getKey();
            }
        }
        throw new IllegalStateException("missing storage version");
    }
}
