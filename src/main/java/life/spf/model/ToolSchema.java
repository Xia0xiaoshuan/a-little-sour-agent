package life.spf.model;

import java.util.Map;

/**
 * The declaration handed to the model so it knows a tool exists and how to call it. {@code parameters}
 * is a JSON Schema object ({@code type: object}, {@code properties}, {@code required}).
 */
public record ToolSchema(String name, String description, Map<String, Object> parameters) {
    public ToolSchema {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("工具缺少名称");
        if (description == null) description = "";
        if (parameters == null) parameters = Map.of("type", "object", "properties", Map.of());
    }
}
