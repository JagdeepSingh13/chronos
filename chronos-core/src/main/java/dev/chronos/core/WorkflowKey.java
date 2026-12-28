package dev.chronos.core;

public record WorkflowKey(String name, int version) {
    public WorkflowKey {
        if (name.isBlank() || version < 1) {
            throw new IllegalArgumentException("A workflow needs a name and a positive version");
        }
    }
}
