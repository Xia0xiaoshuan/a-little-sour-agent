package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TriggerEngineTest {
    @TempDir Path project;
    private ActionLoop loop;
    private final List<String> sent = new ArrayList<>();

    @BeforeEach void setup() throws Exception {
        // One AUTO echo tool so firing is observable without a live QQ bridge.
        Map<String,ActionLoop.Tool> tools = Map.of("echo", arg -> { sent.add(arg); return "echoed:" + arg; });
        loop = new ActionLoop(project.resolve("db"), tools, t -> ActionLoop.Risk.AUTO);
        Files.createDirectories(project.resolve("workflows"));
    }
    @AfterEach void teardown() throws Exception { loop.close(); }

    private WorkflowLibrary.WorkflowSpec spec(String pattern, List<String> captures) {
        return new WorkflowLibrary.WorkflowSpec("greet", "打招呼", "greet",
            new WorkflowLibrary.WorkflowSpec.Trigger("qq-private", pattern, captures),
            List.of(new WorkflowLibrary.WorkflowSpec.Step("echo", "你好 {{who}}", "reply")));
    }

    @Test void firesMatchingWorkflowAndSubstitutesCaptures() throws Exception {
        var lib = new WorkflowLibrary(loop, project);
        lib.install(project, spec("你好我是(?<who>\\S+)", List.of("who")));
        var engine = new TriggerEngine(loop, project);
        assertTrue(engine.arm(spec("你好我是(?<who>\\S+)", List.of("who"))));

        var fired = engine.observe("qq-private", "你好我是小明");
        assertEquals(TriggerEngine.State.DONE, fired.state());
        assertEquals("greet", fired.workflow());
        assertEquals(List.of("你好 小明"), sent, "capture must fill the {{who}} placeholder");
    }

    @Test void noMatchWhenSourceDiffers() throws Exception {
        new WorkflowLibrary(loop, project).install(project, spec("ping", List.of()));
        var engine = new TriggerEngine(loop, project);
        engine.arm(spec("ping", List.of()));
        assertEquals(TriggerEngine.State.NO_MATCH, engine.observe("qq-group", "ping").state());
        assertTrue(sent.isEmpty());
    }

    @Test void noMatchWhenPatternDiffers() throws Exception {
        new WorkflowLibrary(loop, project).install(project, spec("ping", List.of()));
        var engine = new TriggerEngine(loop, project);
        engine.arm(spec("ping", List.of()));
        assertEquals(TriggerEngine.State.NO_MATCH, engine.observe("qq-private", "完全无关的内容").state());
    }

    @Test void confirmTierWaitsForUserUntilMastered() throws Exception {
        // A CONFIRM tool must not auto-execute on first fire — it blocks for confirmation.
        Map<String,ActionLoop.Tool> tools = Map.of("act", arg -> "did:" + arg);
        try (var gated = new ActionLoop(project.resolve("db2"), tools, t -> ActionLoop.Risk.CONFIRM)) {
            var s = new WorkflowLibrary.WorkflowSpec("task", "做事", "do-task",
                new WorkflowLibrary.WorkflowSpec.Trigger("*", "办一下", List.of()),
                List.of(new WorkflowLibrary.WorkflowSpec.Step("act", "x", "r")));
            new WorkflowLibrary(gated, project).install(project, s);
            var engine = new TriggerEngine(gated, project);
            engine.arm(s);
            var fired = engine.observe("anything", "帮我办一下");
            assertEquals(TriggerEngine.State.AWAITING_CONFIRMATION, fired.state());
        }
    }

    @Test void triggerlessSpecIsNotArmed() {
        var engine = new TriggerEngine(loop, project);
        assertFalse(engine.arm(new WorkflowLibrary.WorkflowSpec("x", "d", "s",
            List.of(new WorkflowLibrary.WorkflowSpec.Step("echo", "a", "r")))));
        assertTrue(engine.triggers().isEmpty());
    }

    @Test void sourceWildcardMatchesAny() {
        assertTrue(TriggerEngine.sourceMatches("*", "qq-group"));
        assertTrue(TriggerEngine.sourceMatches("", "whatever"));
        assertTrue(TriggerEngine.sourceMatches("any", "x"));
        assertTrue(TriggerEngine.sourceMatches("qq-private", "QQ-PRIVATE"));
        assertFalse(TriggerEngine.sourceMatches("qq-private", "qq-group"));
    }
}
