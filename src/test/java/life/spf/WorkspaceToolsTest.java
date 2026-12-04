package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceToolsTest {
    @Test void listReadWriteStayInsideFolder(@TempDir Path ws) throws Exception {
        Files.writeString(ws.resolve("a.txt"), "hello\nworld");
        Files.createDirectory(ws.resolve("sub"));
        var tools = new WorkspaceTools(ws);

        assertTrue(tools.registry().containsKey("write-file"));
        String listing = tools.list("");
        assertTrue(listing.contains("a.txt"));
        assertTrue(listing.contains("sub/"), "dirs end with /");

        assertTrue(tools.readFile("a.txt").contains("1| hello"));

        String w = tools.writeFile("notes/new.md|# 标题\n正文");
        assertTrue(w.contains("已写入"));
        assertEquals("# 标题\n正文", Files.readString(ws.resolve("notes/new.md")));
    }

    @Test void pathEscapeIsRejected(@TempDir Path ws) throws Exception {
        var tools = new WorkspaceTools(ws);
        assertThrows(IllegalArgumentException.class, () -> tools.readFile("../outside.txt"));
        assertThrows(IllegalArgumentException.class, () -> tools.writeFile("../evil.txt|x"));
        assertThrows(IllegalArgumentException.class, () -> tools.list(".."));
    }

    @Test void riskPolicyGatesWritesAndRuns() {
        assertEquals(ActionLoop.Risk.AUTO, WorkspaceTools.POLICY.tierOf("list"));
        assertEquals(ActionLoop.Risk.AUTO, WorkspaceTools.POLICY.tierOf("read-file"));
        assertEquals(ActionLoop.Risk.CONFIRM, WorkspaceTools.POLICY.tierOf("write-file"));
        assertEquals(ActionLoop.Risk.CONFIRM, WorkspaceTools.POLICY.tierOf("run-command"));
        assertEquals(ActionLoop.Risk.FORBIDDEN, WorkspaceTools.POLICY.tierOf("rm-rf"));
    }

    @Test void runCommandCapturesOutput(@TempDir Path ws) throws Exception {
        var tools = new WorkspaceTools(ws, 30);
        String r = tools.runCommand("echo sandbox-run-ok");
        assertTrue(r.contains("exit=0"), r);
        assertTrue(r.contains("sandbox-run-ok"), r);
    }
}
