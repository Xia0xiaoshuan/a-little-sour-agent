package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceAgentTest {
    @Test void selectPersistsAndRejectsNonFolders(@TempDir Path root) throws Exception {
        Path project = Files.createDirectory(root.resolve("project"));
        Path folder = Files.createDirectory(root.resolve("ws"));
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var agent = new WorkspaceAgent(runtime, project, root.resolve("db"), (m,c,q) -> "[]");
            assertNull(agent.current());
            assertFalse(agent.select("C:/definitely/not/here/xyz").ok());
            var ok = agent.select(folder.toString());
            assertTrue(ok.ok());
            assertEquals(folder.toRealPath().toString(), agent.current());
        }
        // Persists across restart.
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var agent = new WorkspaceAgent(runtime, project, root.resolve("db"), (m,c,q) -> "[]");
            assertEquals(folder.toRealPath().toString(), agent.current());
        }
    }

    @Test void actRunsAutoStepsAndHoldsWritesForConfirmation(@TempDir Path root) throws Exception {
        Path project = Files.createDirectory(root.resolve("project"));
        Path folder = Files.createDirectory(root.resolve("ws"));
        Files.writeString(folder.resolve("readme.txt"), "existing");
        // Model plans one read (AUTO) + one write (CONFIRM).
        Workbench.ChatModel model = (m,c,q) -> """
            [ {"tool":"read-file","arguments":"readme.txt","rationale":"看看现状"},
              {"tool":"write-file","arguments":"out.txt|生成的内容","rationale":"写结果"} ]""";
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var agent = new WorkspaceAgent(runtime, project, root.resolve("db"), model);
            agent.select(folder.toString());
            var planned = agent.act("deepseek-v4-flash", "读 readme 再写 out.txt");

            assertEquals(2, planned.steps().size());
            var read = planned.steps().get(0);
            assertEquals("read-file", read.tool());
            assertEquals("executed", read.state(), "AUTO read should have run");
            assertTrue(read.result().contains("existing"));
            var write = planned.steps().get(1);
            assertEquals("write-file", write.tool());
            assertEquals("proposed", write.state(), "CONFIRM write must wait");
            assertFalse(Files.exists(folder.resolve("out.txt")), "write must NOT happen before confirm");

            var confirmed = agent.confirm(planned.planId());
            assertEquals("executed", confirmed.steps().get(1).state());
            assertEquals("生成的内容", Files.readString(folder.resolve("out.txt")));
        }
    }

    @Test void actWithoutWorkspaceFails(@TempDir Path root) throws Exception {
        Path project = Files.createDirectory(root.resolve("project"));
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var agent = new WorkspaceAgent(runtime, project, root.resolve("db"), (m,c,q) -> "[]");
            assertThrows(IllegalStateException.class, () -> agent.act("x", "做点事"));
        }
    }
}
