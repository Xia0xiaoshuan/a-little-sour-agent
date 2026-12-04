package life.spf;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowReflectionTest {
    @Test void reflectOnlyAfterClosureAndRebindInputs(@TempDir Path project) throws Exception {
        var seen = new ArrayList<String>();
        Map<String,ActionLoop.Tool> tools = Map.of("read", a -> "read ok", "notify", a -> "sent");
        try (var loop = new ActionLoop(project.resolve("db"), tools, t -> ActionLoop.Risk.CONFIRM, 1)
                .withReflector((trace, question) -> { seen.add(trace); return "Verify delivery before reuse"; })) {
            var plan = loop.propose(project, "course reminder", List.of(
                new ActionLoop.StepRequest("read", "old-course", "collect", "read-course"),
                new ActionLoop.StepRequest("notify", "old-recipient", "notify", "notify-course")));
            loop.confirm(plan.id(), 0);
            assertEquals("blocked", loop.run(plan.id()).state());
            assertTrue(loop.procedures(project).isEmpty());
            assertThrows(IllegalStateException.class, () -> loop.reflect(plan.id()));
            loop.confirm(plan.id(), 1);
            loop.run(plan.id());
            assertEquals("Verify delivery before reuse", loop.reflect(plan.id()));
            assertEquals(1, seen.size());
            assertTrue(seen.getFirst().contains("read ok"));
            var next = loop.reuseReviewed(project, plan.id(), "next reminder", List.of("new-course","new-recipient"));
            assertEquals("new-recipient",loop.step(next.id(),1).arguments());
            assertEquals("proposed",loop.step(next.id(),1).state());
        }
    }
}
