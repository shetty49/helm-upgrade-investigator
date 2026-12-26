package dev.helminspector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

final class WebhookConfig {
    final String kind;
    final String name;
    final List<?> webhooks;
    final Map<String, Map<String, Object>> entries = new LinkedHashMap<String, Map<String, Object>>();

    WebhookConfig(Map<String, Object> object, String origin) {
        kind = Crd.string(object.get("kind"), origin + ": kind");
        if (!"admissionregistration.k8s.io/v1".equals(object.get("apiVersion"))
                || !isWebhookKind(kind)) {
            throw new IllegalArgumentException(origin + ": expected an admissionregistration.k8s.io/v1 webhook configuration");
        }
        name = Crd.string(Crd.map(object.get("metadata"), origin + ": metadata").get("name"),
                origin + ": metadata.name");
        Object raw = object.get("webhooks");
        if (raw != null && !(raw instanceof List)) {
            throw new IllegalArgumentException(origin + ": webhooks must be a list");
        }
        webhooks = raw == null ? java.util.Collections.emptyList() : (List<?>) raw;
        for (Object item : webhooks) {
            Map<String, Object> webhook = Crd.map(item, origin + ": webhook");
            String webhookName = Crd.string(webhook.get("name"), origin + ": webhook name");
            if (entries.put(webhookName, webhook) != null) {
                throw new IllegalArgumentException(origin + ": duplicate webhook " + webhookName);
            }
        }
    }

    static boolean isWebhookKind(Object kind) {
        return "ValidatingWebhookConfiguration".equals(kind) || "MutatingWebhookConfiguration".equals(kind);
    }

    String key() {
        return kind + "/" + name;
    }

    String resourceType() {
        return "ValidatingWebhookConfiguration".equals(kind)
                ? "validatingwebhookconfigurations" : "mutatingwebhookconfigurations";
    }

    String changesFrom(WebhookConfig previous) {
        Set<String> changes = new TreeSet<String>();
        Set<String> names = new TreeSet<String>(previous.entries.keySet());
        names.addAll(entries.keySet());
        for (String webhookName : names) {
            Map<String, Object> before = previous.entries.get(webhookName);
            Map<String, Object> after = entries.get(webhookName);
            if (before == null || after == null) {
                changes.add(webhookName + (before == null ? " (added)" : " (removed)"));
            } else {
                Set<String> fields = new TreeSet<String>(before.keySet());
                fields.addAll(after.keySet());
                for (String field : fields) {
                    if (before.containsKey(field) != after.containsKey(field)
                            || !Objects.equals(before.get(field), after.get(field))) {
                        changes.add(webhookName + "." + field);
                    }
                }
            }
        }
        if (entries.keySet().equals(previous.entries.keySet())
                && !new ArrayList<String>(entries.keySet()).equals(new ArrayList<String>(previous.entries.keySet()))) {
            changes.add("webhook order");
        }
        return String.join(", ", changes);
    }
}
