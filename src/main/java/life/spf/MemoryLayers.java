package life.spf;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Explicit layers for durable user-confirmed commitments and project records. */
public final class MemoryLayers {
    public enum Layer { WORKING, EPISODIC, SEMANTIC, SKILL, IDENTITY, PROSPECTIVE }
    public record Item(String subject,int version,String content,String source,String kind) {}
    private final Memory memory;
    MemoryLayers(Memory memory) { this.memory = memory; }

    private static Layer layer(Memory.Fact fact) {
        return switch (fact.kind()) {
            case "task-checkpoint" -> Layer.WORKING;
            case "reported-experience","verified-review","executed-action" -> Layer.EPISODIC;
            case "verified-navigation" -> Layer.SKILL;
            case "commitment-open","commitment-active","commitment-done" -> Layer.PROSPECTIVE;
            case "learned-preference" -> Layer.SEMANTIC;
            default -> Layer.SEMANTIC;
        };
    }

    public List<Item> list(Path project, Layer requested) throws Exception {
        var items = requested == Layer.IDENTITY ? memory.current("@identity")
            : memory.current(memory.projectScope(project.toRealPath().toString()));
        return items.stream().filter(f -> requested == Layer.IDENTITY || layer(f) == requested)
            .map(f -> new Item(f.subject(),f.version(),display(f),f.origin(),f.kind())).toList();
    }

    /** Learned preferences are stored as JSON; show them as readable text with their reinforcement count. */
    private static String display(Memory.Fact fact) {
        if (!"learned-preference".equals(fact.kind())) return fact.body();
        try {
            var node = new tools.jackson.databind.ObjectMapper().readTree(fact.body());
            int count = node.path("count").asInt(1);
            return node.path("text").asText(fact.body()) + (count > 1 ? "（已强化 ×" + count + "）" : "");
        } catch (Exception keepRaw) { return fact.body(); }
    }

    public int promise(Path project,String name,int expected,Instant due,String action) throws Exception {
        if (name.isBlank() || action.isBlank()) throw new IllegalArgumentException("Provide a commitment name and action");
        return memory.append(memory.projectScope(project.toRealPath().toString()),"commitment/" + name,
            expected,due + "\n" + action,"local user","commitment-open");
    }

    public int complete(Path project,String name,int expected) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        String subject = "commitment/" + name;
        var prior = memory.latest(scope,subject).orElseThrow();
        if (!open(prior.kind())) throw new IllegalStateException("Commitment is not open");
        return memory.append(scope,subject,expected,prior.body(),"local user","commitment-done");
    }

    public List<Item> due(Path project,Instant through) throws Exception {
        return list(project,Layer.PROSPECTIVE).stream().filter(item -> open(item.kind()))
            .filter(item -> !Instant.parse(item.content().lines().findFirst().orElseThrow()).isAfter(through)).toList();
    }

    private static boolean open(String kind) {
        return kind.equals("commitment-open") || kind.equals("commitment-active");
    }
}
