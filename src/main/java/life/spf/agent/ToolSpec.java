package life.spf.agent;

import life.spf.model.ToolSchema;

import java.util.Map;

/**
 * One callable capability: its declaration (what the model sees) and its implementation (what actually
 * runs). The risk tier is declared here, never inferred from the arguments, so a model cannot talk its
 * way into a lower tier.
 *
 * <p>{@link Risk#AUTO} runs unattended, {@link Risk#CONFIRM} waits for a human, {@link Risk#FORBIDDEN}
 * is declared but never executed. A tool whose handler throws still produces a tool result — the loop
 * reports the failure to the model instead of ending the turn.
 */
public final class ToolSpec {
    public enum Risk { AUTO, CONFIRM, FORBIDDEN }

    @FunctionalInterface
    public interface Handler {
        /** @param argumentsJson the raw JSON object the model produced, already validated for shape */
        String run(String argumentsJson) throws Exception;
    }

    /** A handler that can also return images (the difference matters only to vision-capable models). */
    @FunctionalInterface
    public interface RichHandler {
        ToolResult run(String argumentsJson) throws Exception;
    }

    private final String name;
    private final String description;
    private final Map<String, Object> parameters;
    private final Risk risk;
    private final RichHandler handler;
    private final int maxResultChars;

    private ToolSpec(Builder builder) {
        this.name = builder.name;
        this.description = builder.description == null ? "" : builder.description;
        this.parameters = builder.parameters == null ? emptyParameters() : builder.parameters;
        this.risk = builder.risk == null ? Risk.CONFIRM : builder.risk;
        this.handler = builder.handler;
        this.maxResultChars = builder.maxResultChars;
    }

    public static Builder of(String name) { return new Builder(name); }

    private static Map<String, Object> emptyParameters() {
        return Map.of("type", "object", "properties", Map.of());
    }

    public String name() { return name; }
    public String description() { return description; }
    public Map<String, Object> parameters() { return parameters; }
    public Risk risk() { return risk; }
    public int maxResultChars() { return maxResultChars; }

    public ToolSchema schema() { return new ToolSchema(name, description, parameters); }

    public String execute(String argumentsJson) throws Exception {
        return result(argumentsJson).text();
    }

    public ToolResult result(String argumentsJson) throws Exception {
        if (handler == null) throw new IllegalStateException("工具没有实现: " + name);
        return handler.run(argumentsJson);
    }

    public static final class Builder {
        private final String name;
        private String description;
        private Map<String, Object> parameters;
        private Risk risk;
        private RichHandler handler;
        private int maxResultChars = 24_000;

        private Builder(String name) {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("工具需要名称");
            this.name = name;
        }

        public Builder description(String value) { this.description = value; return this; }

        public Builder parameters(Map<String, Object> value) { this.parameters = value; return this; }

        public Builder risk(Risk value) { this.risk = value; return this; }

        public Builder handler(Handler value) {
            this.handler = arguments -> ToolResult.of(value.run(arguments));
            return this;
        }

        /** For tools that return images alongside their text. */
        public Builder imageHandler(RichHandler value) {
            this.handler = value;
            return this;
        }

        public Builder maxResultChars(int value) { this.maxResultChars = value; return this; }

        public ToolSpec build() {
            if (handler == null) throw new IllegalArgumentException("工具 " + name + " 缺少实现");
            return new ToolSpec(this);
        }
    }

    /** Builds a JSON Schema object argument list from alternating name/description/type triples. */
    public static Map<String, Object> objectSchema(java.util.List<Param> params) {
        var properties = new java.util.LinkedHashMap<String, Object>();
        var required = new java.util.ArrayList<String>();
        for (var param : params) {
            var property = new java.util.LinkedHashMap<String, Object>();
            property.put("type", param.type());
            property.put("description", param.description());
            properties.put(param.name(), property);
            if (param.required()) required.add(param.name());
        }
        var schema = new java.util.LinkedHashMap<String, Object>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    public record Param(String name, String type, String description, boolean required) {
        public static Param required(String name, String type, String description) {
            return new Param(name, type, description, true);
        }

        public static Param optional(String name, String type, String description) {
            return new Param(name, type, description, false);
        }
    }
}
