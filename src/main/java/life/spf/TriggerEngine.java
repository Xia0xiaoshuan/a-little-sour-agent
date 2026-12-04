package life.spf;

import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;

/**
 * The general trigger layer: the piece that lets any pluggable workflow fire on its own when its
 * scenario actually occurs, not just the one hardcoded standing report. Each registered workflow
 * carries a declarative {@link WorkflowLibrary.WorkflowSpec.Trigger} (source + regex + named
 * captures). When an event is observed, the engine finds every workflow whose source matches and
 * whose pattern matches the event text, extracts the named groups as replay params, and replays the
 * workflow through {@link ActionLoop#replay} — so the risk gate and mastery ramp still apply exactly
 * as for a model-made plan. FORBIDDEN steps never fire; an unmastered CONFIRM step waits for the user.
 *
 * <p>Fully deterministic and model-free: matching is pure regex, firing is procedure replay. This is
 * what turns "the agent learned a procedure" into "the agent does it automatically next time".
 */
public final class TriggerEngine {
    /** One armed trigger: a workflow name bound to a compiled match condition. */
    public record Armed(String workflow, String source, Pattern pattern, List<String> captures, String scenario) {}
    /** What happened when an event was observed. */
    public enum State { NO_MATCH, AWAITING_CONFIRMATION, DONE, FAILED }
    public record Fired(State state, String workflow, String planId, String detail) {}

    private final ActionLoop loop;
    private final Path project;
    private final List<Armed> armed = new ArrayList<>();

    public TriggerEngine(ActionLoop loop, Path project) {
        this.loop = loop;
        this.project = project;
    }

    /** Arm a workflow's trigger. Ignored (returns false) if the spec has no trigger or no pattern. */
    public boolean arm(WorkflowLibrary.WorkflowSpec spec) {
        if (spec == null || spec.trigger() == null) return false;
        var t = spec.trigger();
        if (t.pattern() == null || t.pattern().isBlank()) return false;
        var captures = t.captures() == null ? List.<String>of() : List.copyOf(t.captures());
        armed.add(new Armed(spec.name(), t.source() == null ? "" : t.source(),
            Pattern.compile(t.pattern()), captures, spec.scenario()));
        return true;
    }

    /** Arm every trigger-bearing spec in a library. Returns the names armed. */
    public List<String> armAll(WorkflowLibrary library) throws Exception {
        var names = new ArrayList<String>();
        for (String f : library.available()) {
            try { if (arm(library.read(library.dir().resolve(f)))) names.add(f); }
            catch (Exception bad) {
                System.getLogger(TriggerEngine.class.getName())
                    .log(System.Logger.Level.WARNING, "skip bad trigger spec " + f + ": " + bad.getMessage());
            }
        }
        return names;
    }

    public List<Armed> triggers() { return List.copyOf(armed); }

    /**
     * Observe an event. Fires the FIRST workflow whose source and pattern match (specs are armed in
     * directory order, so ordering is stable and declarable). Returns NO_MATCH if none apply.
     */
    public Fired observe(String source, String text) throws Exception {
        if (text == null) return new Fired(State.NO_MATCH, null, null, "no text");
        for (Armed a : armed) {
            if (!sourceMatches(a.source(), source)) continue;
            Matcher m = a.pattern().matcher(text);
            if (!m.find()) continue;
            var params = new LinkedHashMap<String,String>();
            for (String cap : a.captures()) {
                try { String v = m.group(cap); if (v != null) params.put(cap, v); }
                catch (IllegalArgumentException noGroup) { /* capture not in pattern: skip */ }
            }
            return fire(a, params);
        }
        return new Fired(State.NO_MATCH, null, null, "no trigger matched");
    }

    private Fired fire(Armed a, Map<String,String> params) throws Exception {
        var plan = loop.replay(project, a.workflow(), "触发：" + a.workflow(), params);
        var run = loop.run(plan.id());
        return switch (run.state()) {
            case "done" -> new Fired(State.DONE, a.workflow(), plan.id(), "已自动执行完成");
            case "blocked" -> new Fired(State.AWAITING_CONFIRMATION, a.workflow(), plan.id(),
                "等待确认 → qq confirm " + project + " " + plan.id());
            default -> new Fired(State.FAILED, a.workflow(), plan.id(), "执行状态: " + run.state());
        };
    }

    /** Empty / "*" / "any" source in a trigger matches everything; else case-insensitive equality. */
    static boolean sourceMatches(String triggerSource, String eventSource) {
        if (triggerSource == null || triggerSource.isBlank()
            || triggerSource.equals("*") || triggerSource.equalsIgnoreCase("any")) return true;
        return triggerSource.equalsIgnoreCase(eventSource == null ? "" : eventSource);
    }
}
