package life.spf.model;

/**
 * One tool invocation the model asked for. {@code arguments} is the raw JSON object string the model
 * produced — it is never trusted until validated against the tool's declared schema.
 */
public record ToolCall(String id, String name, String arguments) {
    public ToolCall {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("工具调用缺少名称");
        if (arguments == null || arguments.isBlank()) arguments = "{}";
        // A provider that omits ids still needs a stable handle for the matching tool result.
        if (id == null || id.isBlank()) id = "call_" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }
}
