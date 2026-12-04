package life.spf;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CodingToolsTest {
    @TempDir Path root;

    @Test void readLocateAndSymbolDriveAnActionLoopOverRealFiles() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        Files.writeString(project.resolve("Foo.java"), """
            package demo;
            class Foo {
                int bar() { return 41; }
            }
            """);
        Files.createDirectories(data);
        // 符号索引和别的东西共用同一个存储 owner（原来每次查询都新开一条连接）。
        try (var store = Store.open(data)) {
            var coding = new CodingTools(project, store);
            assertEquals(ActionLoop.Risk.AUTO, CodingTools.POLICY.tierOf("read-file"));
            assertEquals(ActionLoop.Risk.CONFIRM, CodingTools.POLICY.tierOf("write-file"));
            assertEquals(ActionLoop.Risk.FORBIDDEN, CodingTools.POLICY.tierOf("git-push"));

            // Direct tool behaviour.
            assertTrue(coding.readFile("Foo.java").contains("2| class Foo {"));
            assertTrue(coding.readFile("Foo.java:3-3").trim().startsWith("3|"));
            assertTrue(coding.locate("bar").contains("Foo.java:3"));
            assertTrue(coding.symbol("Foo").contains("Foo.java:2"));
            assertEquals("(no matches)", coding.locate("nonexistent_token_xyz"));
            assertThrows(IllegalArgumentException.class, () -> coding.readFile("../escape.txt"));

            // Drive them through the loop: all AUTO, so a single run completes.
            try (var loop = new ActionLoop(data, coding.registry(), CodingTools.POLICY)) {
                var plan = loop.propose(project, "understand Foo.bar", List.of(
                    new ActionLoop.StepRequest("symbol",    "Foo",      "find the class"),
                    new ActionLoop.StepRequest("read-file", "Foo.java", "read it"),
                    new ActionLoop.StepRequest("locate",    "bar",      "find the method use")));
                var done = loop.run(plan.id());
                assertEquals("done", done.state());
                var steps = loop.steps(plan.id());
                assertTrue(steps.get(0).result().contains("Foo.java:2"));
                assertTrue(steps.get(1).result().contains("int bar()"));
                assertEquals("executed", steps.get(2).state());
            }
        }
    }
}
