package dev.helminspector;

public final class Finding {
    public final String severity;
    public final String code;
    public final String resource;
    public final String message;

    Finding(String severity, String code, String resource, String message) {
        this.severity = severity;
        this.code = code;
        this.resource = resource;
        this.message = message;
    }
}
