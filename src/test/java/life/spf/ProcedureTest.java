package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProcedureTest {
    @TempDir Path root;

    @Test void captureOnceThenReplayWithoutTheModel() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of(
            "read",  a -> { calls.add("read:" + a); return "ok"; },
            "reply", a -> { calls.add("reply:" + a); return "sent " + a; });
        ActionLoop.RiskPolicy policy = t -> switch (t) {
            case "read" -> ActionLoop.Risk.AUTO;
            case "reply" -> ActionLoop.Risk.CONFIRM;
            default -> ActionLoop.Risk.FORBIDDEN;
        };

        try (var loop = new ActionLoop(data, tools, policy, 2)) {
            // 1) Model proposes a plan once; human confirms the CONFIRM step; it runs.
            var p1 = loop.propose(project, "reply to weekly report", List.of(
                new ActionLoop.StepRequest("read",  "inbox/weekly-1",         "read the report", null),
                new ActionLoop.StepRequest("reply", "weekly-1: 收到，本周进展见附件", "draft the standard reply", "reply-report")));
            loop.confirm(p1.id(), 1);
            assertEquals("done", loop.run(p1.id()).state());

            // 2) Capture that run as a reusable procedure (argument templated with {{id}} / {{body}}).
            //    Re-capture with placeholder args by re-proposing a templated plan is overkill here;
            //    instead capture the concrete plan, then show replay substitutes fresh values.
            loop.captureProcedure(p1.id(), "weekly-reply");
            assertTrue(loop.hasProcedure(project, "weekly-reply"));

            calls.clear();
            // 3) Replay deterministically — NO model call. Still needs confirmation (not yet mastered).
            var r1 = loop.replay(project, "weekly-reply", "reply to weekly report (replay)", Map.of());
            assertEquals(2, loop.steps(r1.id()).size());
            assertEquals("read", loop.steps(r1.id()).get(0).tool());
            assertEquals("proposed", loop.step(r1.id(), 1).state());  // CONFIRM still gated
            loop.confirm(r1.id(), 1);
            assertEquals("done", loop.run(r1.id()).state());
            assertEquals(List.of("read:inbox/weekly-1", "reply:weekly-1: 收到，本周进展见附件"), calls);

            // Two successful confirmations → scenario mastered.
            assertTrue(loop.mastery(project, "reply-report").autonomous());

            // 4) Replay again: now fully autonomous AND model-free — the CONFIRM step self-confirms.
            calls.clear();
            var r2 = loop.replay(project, "weekly-reply", "reply to weekly report (auto)", Map.of());
            assertEquals("confirmed", loop.step(r2.id(), 1).state());
            assertEquals("mastery", loop.step(r2.id(), 1).confirmedBy());
            assertEquals("done", loop.run(r2.id()).state());  // ran with zero human, zero model
            assertEquals(2, calls.size());
        }
    }

    @Test void replaySubstitutesPlaceholdersAndRejectsUnknownProcedure() throws Exception {
        Path data = root.resolve("d2");
        Path project = Files.createDirectory(root.resolve("p2"));
        var calls = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of("note", a -> { calls.add(a); return "ok"; });
        ActionLoop.RiskPolicy policy = t -> t.equals("note") ? ActionLoop.Risk.AUTO : ActionLoop.Risk.FORBIDDEN;

        try (var loop = new ActionLoop(data, tools, policy)) {
            var p = loop.propose(project, "note something", List.of(
                new ActionLoop.StepRequest("note", "log for {{day}}", "record the day", null)));
            loop.run(p.id());
            loop.captureProcedure(p.id(), "daily-note");

            calls.clear();
            var r = loop.replay(project, "daily-note", "note for monday", Map.of("day", "Monday"));
            loop.run(r.id());
            assertEquals(List.of("log for Monday"), calls);  // placeholder filled

            assertThrows(IllegalArgumentException.class,
                () -> loop.replay(project, "no-such-procedure", "x", Map.of()));
        }
    }
}
