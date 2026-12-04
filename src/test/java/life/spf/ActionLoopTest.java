package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ActionLoopTest {
    @TempDir Path root;

    private ActionLoop.RiskPolicy policy() {
        return tool -> switch (tool) {
            case "read", "test" -> ActionLoop.Risk.AUTO;
            case "write" -> ActionLoop.Risk.CONFIRM;
            case "deploy" -> ActionLoop.Risk.FORBIDDEN;
            default -> ActionLoop.Risk.FORBIDDEN;
        };
    }

    @Test void gatesByRiskRecordsAuditAndResumesAfterRestart() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("project"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "read",  args -> { calls.add("read:" + args); return "contents of " + args; },
            "test",  args -> { calls.add("test:" + args); return "BUILD SUCCESS"; },
            "write", args -> { calls.add("write:" + args); return "wrote " + args; });

        String planId;
        try (var loop = new ActionLoop(data, tools, policy())) {
            // A forbidden tool rejects the whole plan and persists nothing.
            assertThrows(IllegalArgumentException.class, () -> loop.propose(project, "ship it",
                List.of(new ActionLoop.StepRequest("deploy", "prod", "release"))));
            // An unknown tool is likewise rejected.
            assertThrows(IllegalArgumentException.class, () -> loop.propose(project, "x",
                List.of(new ActionLoop.StepRequest("mystery", "", "no such tool"))));

            var plan = loop.propose(project, "add a method and verify", List.of(
                new ActionLoop.StepRequest("read",  "Foo.java",      "understand current code"),
                new ActionLoop.StepRequest("write", "Foo.java:+bar",  "add the method"),
                new ActionLoop.StepRequest("test",  "mvn test",       "verify the change")));
            planId = plan.id();
            assertEquals("proposed", plan.state());

            var steps = loop.steps(planId);
            assertEquals(ActionLoop.Risk.AUTO, steps.get(0).risk());
            assertEquals("confirmed", steps.get(0).state());   // AUTO pre-confirmed
            assertEquals("proposed", steps.get(1).state());    // CONFIRM waits
            assertEquals("confirmed", steps.get(2).state());

            // First run executes the AUTO read, then halts at the unconfirmed write.
            var afterFirst = loop.run(planId);
            assertEquals("blocked", afterFirst.state());
            assertEquals(List.of("read:Foo.java"), calls);
            assertEquals("executed", loop.step(planId, 0).state());
            assertEquals("proposed", loop.step(planId, 1).state());
        }

        // Restart: a fresh instance must resume without re-running the executed read.
        try (var loop = new ActionLoop(data, tools, policy())) {
            loop.confirm(planId, 1);
            var done = loop.run(planId);
            assertEquals("done", done.state());
            assertEquals(List.of("read:Foo.java", "write:Foo.java:+bar", "test:mvn test"), calls);

            // Re-running a finished plan is a no-op (idempotent).
            assertEquals("done", loop.run(planId).state());
            assertEquals(3, calls.size());

            // Every executed step left an episodic audit record.
            var audit = loop.steps(planId);
            assertEquals("BUILD SUCCESS", audit.get(2).result());
            var episodic = new MemoryLayers(new Memory("jdbc:h2:file:" + data.toRealPath().resolve("memory")))
                .list(project, MemoryLayers.Layer.EPISODIC);
            long actions = episodic.stream().filter(i -> i.kind().equals("executed-action")).count();
            assertEquals(3, actions);
        }
    }

    @Test void confirmingAnAutoStepFailsAndSkipKeepsItOutOfTheRun() throws Exception {
        Path data = root.resolve("d2");
        Path project = Files.createDirectory(root.resolve("p2"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "read",  args -> { calls.add("read"); return "ok"; },
            "write", args -> { calls.add("write"); return "ok"; });
        try (var loop = new ActionLoop(data, tools, policy())) {
            var plan = loop.propose(project, "edit", List.of(
                new ActionLoop.StepRequest("write", "a", "first edit"),
                new ActionLoop.StepRequest("read",  "b", "read back")));
            String id = plan.id();
            // An AUTO step is already confirmed; confirming it again is invalid.
            assertThrows(IllegalStateException.class, () -> loop.confirm(id, 1));
            // Skip the CONFIRM step; the run should complete running only the AUTO read.
            loop.skip(id, 0);
            assertEquals("done", loop.run(id).state());
            assertEquals(List.of("read"), calls);
            assertEquals("skipped", loop.step(id, 0).state());
        }
    }
}
