package life.spf.agent;

import life.spf.model.ToolSchema;

import java.util.*;

/**
 * The single place that knows which tools exist. Order is insertion order so the declaration list sent
 * to the model is byte-stable across a session — that keeps a provider's prefix cache warm.
 */
public final class ToolRegistry {
    private final Map<String, ToolSpec> tools = new LinkedHashMap<>();

    public ToolRegistry add(ToolSpec spec) {
        if (tools.containsKey(spec.name()))
            throw new IllegalArgumentException("工具重复注册: " + spec.name());
        tools.put(spec.name(), spec);
        return this;
    }

    public ToolRegistry addAll(ToolRegistry other) {
        other.tools.values().forEach(this::add);
        return this;
    }

    public Optional<ToolSpec> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(tools.get(name));
    }

    public Collection<ToolSpec> all() { return Collections.unmodifiableCollection(tools.values()); }

    public int size() { return tools.size(); }

    public Set<String> names() { return Collections.unmodifiableSet(tools.keySet()); }

    /** A new registry containing only the tools the predicate keeps — how a role narrows capability. */
    public ToolRegistry filter(java.util.function.Predicate<ToolSpec> keep) {
        var narrowed = new ToolRegistry();
        for (var tool : tools.values()) if (keep.test(tool)) narrowed.add(tool);
        return narrowed;
    }

    /** Declarations for the request. {@link ToolSpec.Risk#FORBIDDEN} tools are withheld entirely. */
    public List<ToolSchema> schemas() {
        var out = new ArrayList<ToolSchema>();
        for (var tool : tools.values()) if (tool.risk() != ToolSpec.Risk.FORBIDDEN) out.add(tool.schema());
        return List.copyOf(out);
    }
}
