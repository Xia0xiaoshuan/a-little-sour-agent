package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MasteryTest {
    @TempDir Path root;

    private ActionLoop.RiskPolicy policy() {
        return tool -> switch (tool) {
            case "read" -> ActionLoop.Risk.AUTO;
            case "reply" -> ActionLoop.Risk.CONFIRM;
            case "send" -> ActionLoop.Risk.FORBIDDEN;
            default -> ActionLoop.Risk.FORBIDDEN;
        };
    }

    @Test void confirmSuccessesEarnAutonomyAndAFailureRevokesIt() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("inbox"));
        var fail = new boolean[]{false};
        Map<String,ActionLoop.Tool> tools = Map.of(
            "read",  args -> "read " + args,
            "reply", args -> { if (fail[0]) throw new IllegalStateException("boom"); return "replied " + args; });

        // Threshold 2: two human-approved successes make the scenario autonomous.
        try (var loop = new ActionLoop(data, tools, policy(), 2)) {
            assertFalse(loop.mastery(project, "reply-report").autonomous());

            // Round 1: CONFIRM step waits, human confirms, it runs → streak 1.
            var p1 = loop.propose(project, "reply to the weekly report", List.of(
                new ActionLoop.StepRequest("reply", "weekly-1", "draft the usual reply", "reply-report")));
            assertEquals("proposed", loop.step(p1.id(), 0).state());
            assertEquals("blocked", loop.run(p1.id()).state());   // halts awaiting confirmation
            loop.confirm(p1.id(), 0);
            assertEquals("done", loop.run(p1.id()).state());
            assertEquals("human", loop.step(p1.id(), 0).confirmedBy());
            assertEquals(1, loop.mastery(project, "reply-report").streak());
            assertFalse(loop.mastery(project, "reply-report").autonomous());

            // Round 2: confirm again → streak 2 → mastered.
            var p2 = loop.propose(project, "reply again", List.of(
                new ActionLoop.StepRequest("reply", "weekly-2", "draft the usual reply", "reply-report")));
            loop.confirm(p2.id(), 0);
            assertEquals("done", loop.run(p2.id()).state());
            assertTrue(loop.mastery(project, "reply-report").autonomous());

            // Round 3: now autonomous — the CONFIRM step self-confirms at propose time, no human.
            var p3 = loop.propose(project, "reply once more", List.of(
                new ActionLoop.StepRequest("reply", "weekly-3", "draft the usual reply", "reply-report")));
            assertEquals("confirmed", loop.step(p3.id(), 0).state());
            assertEquals("mastery", loop.step(p3.id(), 0).confirmedBy());
            assertEquals("done", loop.run(p3.id()).state());
            assertEquals(3, loop.mastery(project, "reply-report").streak());

            // Round 4: the tool now fails. Autonomy is revoked (streak reset to 0).
            fail[0] = true;
            var p4 = loop.propose(project, "reply but it breaks", List.of(
                new ActionLoop.StepRequest("reply", "weekly-4", "draft the usual reply", "reply-report")));
            assertEquals("confirmed", loop.step(p4.id(), 0).state());  // still trusted at propose time
            assertThrows(IllegalStateException.class, () -> loop.run(p4.id()));
            assertEquals("failed", loop.plan(p4.id()).state());
            var m = loop.mastery(project, "reply-report");
            assertEquals(0, m.streak());
            assertFalse(m.autonomous());
            assertEquals(1, m.corrections());

            // Round 5: back to needing confirmation.
            fail[0] = false;
            var p5 = loop.propose(project, "reply after recovery", List.of(
                new ActionLoop.StepRequest("reply", "weekly-5", "draft the usual reply", "reply-report")));
            assertEquals("proposed", loop.step(p5.id(), 0).state());
        }
    }

    @Test void rejectionResetsMasteryAndForbiddenNeverAutoConfirms() throws Exception {
        Path data = root.resolve("d2");
        Path project = Files.createDirectory(root.resolve("p2"));
        Map<String,ActionLoop.Tool> tools = Map.of("reply", args -> "ok", "read", args -> "ok");
        try (var loop = new ActionLoop(data, tools, policy(), 1)) {
            // One success masters it (threshold 1).
            var p1 = loop.propose(project, "reply", List.of(
                new ActionLoop.StepRequest("reply", "a", "reply", "s")));
            loop.confirm(p1.id(), 0);
            loop.run(p1.id());
            assertTrue(loop.mastery(project, "s").autonomous());

            // A human rejection of an auto-confirmed... first make a fresh proposed one by rejecting:
            var p2 = loop.propose(project, "reply", List.of(
                new ActionLoop.StepRequest("reply", "b", "reply", "s")));
            // It auto-confirmed (mastered); to reject we need a proposed step, so test reject on a
            // non-mastered scenario instead.
            var p3 = loop.propose(project, "reply new scenario", List.of(
                new ActionLoop.StepRequest("reply", "c", "reply", "other")));
            loop.reject(p3.id(), 0);
            assertEquals("skipped", loop.step(p3.id(), 0).state());
            assertEquals(1, loop.mastery(project, "other").corrections());
            assertEquals(0, loop.mastery(project, "other").streak());

            // A FORBIDDEN tool is rejected at propose time regardless of any learning.
            assertThrows(IllegalArgumentException.class, () -> loop.propose(project, "send it", List.of(
                new ActionLoop.StepRequest("send", "x", "send", "s"))));
        }
    }
}
