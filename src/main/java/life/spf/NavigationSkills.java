package life.spf;

import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;

/** Versioned, evidence-tested project navigation skills. */
public final class NavigationSkills {
    private static final ObjectMapper JSON = new ObjectMapper();
    public record Rule(String term, String expectedLocation) {}

    private final Memory memory;
    NavigationSkills(Memory memory) { this.memory = memory; }

    private static List<String> evaluate(Path project, Rule rule) throws Exception {
        List<String> hits = SourceLookup.find(project,rule.term()).stream()
            .map(path -> path.replace('\\','/')).toList();
        if (!hits.contains(rule.expectedLocation()))
            throw new IllegalStateException("Regression failed for expected location " + rule.expectedLocation());
        return hits;
    }

    private static String subject(String name) {
        if (name.isBlank() || name.length() > 150) throw new IllegalArgumentException("Invalid skill name");
        return "navigation/" + name;
    }

    public int publish(Path project, String name, int expected, Rule rule) throws Exception {
        evaluate(project,rule);
        String scope = memory.projectScope(project.toRealPath().toString());
        return memory.append(scope,subject(name),expected,JSON.writeValueAsString(rule),
            "source lookup regression: " + rule.expectedLocation(),"verified-navigation");
    }

    public List<String> run(Path project, String name) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        var current = memory.latest(scope,subject(name)).orElseThrow();
        if (!current.kind().equals("verified-navigation")) throw new IllegalStateException("Skill has no validated revision");
        return evaluate(project,JSON.readValue(current.body(),Rule.class));
    }

    public int rollback(Path project, String name, int expected, int target) throws Exception {
        String scope = memory.projectScope(project.toRealPath().toString());
        var prior = memory.history(scope,subject(name)).stream()
            .filter(f -> f.version() == target && f.kind().equals("verified-navigation")).findFirst().orElseThrow();
        return publish(project,name,expected,JSON.readValue(prior.body(),Rule.class));
    }
}
