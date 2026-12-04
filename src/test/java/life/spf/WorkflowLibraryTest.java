package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowLibraryTest {
    @TempDir Path root;

    private ActionLoop loop(Path data, List<String> calls) throws Exception {
        Map<String,ActionLoop.Tool> tools = Map.of("reply", a -> { calls.add(a); return "sent " + a; });
        ActionLoop.RiskPolicy policy = t -> t.equals("reply") ? ActionLoop.Risk.CONFIRM : ActionLoop.Risk.FORBIDDEN;
        return new ActionLoop(data, tools, policy, 2);
    }

    @Test void humanAuthoredSpecInstallsAndReplays() throws Exception {
        Path project = Files.createDirectory(root.resolve("proj"));
        var calls = new ArrayList<String>();
        try (var loop = loop(root.resolve("db"), calls)) {
            var lib = new WorkflowLibrary(loop, project);
            var spec = new WorkflowLibrary.WorkflowSpec("greet", "打招呼", "greet-scenario",
                List.of(new WorkflowLibrary.WorkflowSpec.Step("reply", "group|你好", "问候")));
            lib.install(project, spec);
            assertTrue(loop.hasProcedure(project, "greet"));
            var plan = loop.replay(project, "greet", "run greet", Map.of());
            if ("proposed".equals(loop.step(plan.id(),0).state())) loop.confirm(plan.id(),0);
            assertEquals("done", loop.run(plan.id()).state());
            assertEquals(List.of("group|你好"), calls);
        }
    }

    @Test void capturedProcedureExportsThenReinstallsAndReplaysIdentically() throws Exception {
        Path project = Files.createDirectory(root.resolve("p2"));
        var calls = new ArrayList<String>();
        try (var loop = loop(root.resolve("db2"), calls)) {
            var lib = new WorkflowLibrary(loop, project);
            // Master a scenario so the plan auto-captures as "auto:report".
            for (int i = 0; i < 2; i++) {
                var p = loop.propose(project, "weekly", List.of(
                    new ActionLoop.StepRequest("reply", "group|本周进展", "周报", "report")));
                loop.confirm(p.id(), 0);
                loop.run(p.id());
            }
            assertTrue(loop.procedures(project).contains("auto:report"));

            // Export the self-captured workflow to a portable file.
            Path specFile = lib.export(project, "auto:report", "每周进展汇报");
            assertTrue(Files.exists(specFile));
            var spec = lib.read(specFile);
            assertEquals("report", spec.scenario());
            assertEquals("reply", spec.steps().get(0).tool());

            // Wipe it from the engine, then reinstall purely from the file — proving portability.
            loop.importProcedure(project, "auto:report", List.of(
                new ActionLoop.ProcedureStep("reply", "group|占位", "placeholder", "report"))); // overwrite
            lib.install(project, spec);  // restore from file
            calls.clear();
            var plan = loop.replay(project, "auto:report", "replay", Map.of());
            // scenario already mastered → self-confirms, runs with no model.
            assertEquals("done", loop.run(plan.id()).state());
            assertEquals(List.of("group|本周进展"), calls);
        }
    }

    @Test void installAllLoadsEverySpecInDirectory() throws Exception {
        Path project = Files.createDirectory(root.resolve("p3"));
        var calls = new ArrayList<String>();
        try (var loop = loop(root.resolve("db3"), calls)) {
            var lib = new WorkflowLibrary(loop, project);
            lib.install(project, new WorkflowLibrary.WorkflowSpec("a","A","sa",
                List.of(new WorkflowLibrary.WorkflowSpec.Step("reply","g|1","r"))));
            lib.export(project, "a", "A");           // write a.json
            var installed = lib.installAll(project);  // reload from disk
            assertTrue(installed.contains("a"), installed.toString());
        }
    }
}
