package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AutoCaptureTest {
    @TempDir Path root;

    @Test void masteringAScenarioAutoCapturesAReusableWorkflow() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of("reply", a -> { calls.add(a); return "sent " + a; });
        ActionLoop.RiskPolicy policy = t -> t.equals("reply") ? ActionLoop.Risk.CONFIRM : ActionLoop.Risk.FORBIDDEN;

        try (var loop = new ActionLoop(data, tools, policy, 2)) {   // threshold 2
            assertTrue(loop.procedures(project).isEmpty());

            // Confirm the scenario twice → mastered → should auto-capture "auto:weekly".
            for (int i = 1; i <= 2; i++) {
                var p = loop.propose(project, "weekly note", List.of(
                    new ActionLoop.StepRequest("reply", "group|本周进展已更新", "周报", "weekly")));
                loop.confirm(p.id(), 0);
                loop.run(p.id());
            }
            assertTrue(loop.mastery(project, "weekly").autonomous());

            // The mastered task is now a reusable, model-free workflow.
            assertTrue(loop.procedures(project).contains("auto:weekly"), loop.procedures(project).toString());
            assertTrue(loop.hasProcedure(project, "auto:weekly"));

            // Replay it deterministically with no model and (now mastered) no confirmation.
            calls.clear();
            var replay = loop.replay(project, "auto:weekly", "replay weekly", Map.of());
            // Mastered scenario → the replayed step self-confirms at propose time, then runs with no model.
            assertEquals("confirmed", loop.step(replay.id(), 0).state());
            assertEquals("done", loop.run(replay.id()).state());
            assertEquals(List.of("group|本周进展已更新"), calls);
        }
    }

    @Test void autoCaptureCanBeDisabled() throws Exception {
        Path data = root.resolve("d2");
        Path project = Files.createDirectory(root.resolve("p2"));
        Map<String,ActionLoop.Tool> tools = Map.of("reply", a -> "ok");
        ActionLoop.RiskPolicy policy = t -> ActionLoop.Risk.CONFIRM;
        try (var loop = new ActionLoop(data, tools, policy, 1).withAutoCapture(false)) {
            var p = loop.propose(project, "x", List.of(new ActionLoop.StepRequest("reply", "g|hi", "r", "s")));
            loop.confirm(p.id(), 0);
            loop.run(p.id());
            assertTrue(loop.mastery(project, "s").autonomous());
            assertTrue(loop.procedures(project).isEmpty());  // capture disabled
        }
    }
}
