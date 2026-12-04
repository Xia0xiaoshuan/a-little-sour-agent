package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FsToolsTest {
    @TempDir Path root;
    @TempDir Path trash;
    private ToolRegistry tools;
    private Workspace workspace;

    @BeforeEach void setUp() throws Exception {
        workspace = new Workspace(root, trash);
        tools = new ToolRegistry();
        new FsTools(workspace).registerInto(tools);
    }

    private String call(String name, String json) throws Exception {
        return tools.find(name).orElseThrow().execute(json);
    }

    @Test void writingRequiresAPriorFullRead() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello\nworld\n");

        var refused = assertThrows(IllegalStateException.class,
            () -> call("write_file", "{\"path\":\"a.txt\",\"content\":\"replaced\"}"));
        assertTrue(refused.getMessage().contains("拒绝覆盖"), refused.getMessage());
        assertEquals("hello\nworld\n", Files.readString(root.resolve("a.txt")));

        call("read_file", "{\"path\":\"a.txt\"}");
        String written = call("write_file", "{\"path\":\"a.txt\",\"content\":\"replaced\"}");
        assertTrue(written.contains("覆盖"), written);
        assertEquals("replaced", Files.readString(root.resolve("a.txt")));
    }

    @Test void editingFromAStaleReadIsRefused() throws Exception {
        Path file = root.resolve("a.txt");
        Files.writeString(file, "original\n");
        call("read_file", "{\"path\":\"a.txt\"}");

        Files.writeString(file, "someone else changed this\n");

        var stale = assertThrows(IllegalStateException.class,
            () -> call("edit_file", "{\"path\":\"a.txt\",\"old_text\":\"original\",\"new_text\":\"mine\"}"));
        assertTrue(stale.getMessage().contains("已被改动"), stale.getMessage());
        assertEquals("someone else changed this\n", Files.readString(file));
    }

    @Test void editReplacesAUniqueOccurrence() throws Exception {
        Files.writeString(root.resolve("a.txt"), "alpha\nbeta\ngamma\n");
        call("read_file", "{\"path\":\"a.txt\"}");

        String result = call("edit_file",
            "{\"path\":\"a.txt\",\"old_text\":\"beta\",\"new_text\":\"BETA\\ninserted\"}");

        assertTrue(result.contains("精确匹配"), result);
        assertEquals("alpha\nBETA\ninserted\ngamma\n", Files.readString(root.resolve("a.txt")));
    }

    @Test void ambiguousEditIsAnErrorNotAGuess() throws Exception {
        Files.writeString(root.resolve("a.txt"), "same\nother\nsame\n");
        call("read_file", "{\"path\":\"a.txt\"}");

        var ambiguous = assertThrows(IllegalArgumentException.class,
            () -> call("edit_file", "{\"path\":\"a.txt\",\"old_text\":\"same\",\"new_text\":\"different\"}"));
        assertTrue(ambiguous.getMessage().contains("不唯一"), ambiguous.getMessage());
        assertEquals("same\nother\nsame\n", Files.readString(root.resolve("a.txt")));
    }

    @Test void editToleratesIndentationDrift() throws Exception {
        Files.writeString(root.resolve("a.java"), "class A {\n    void f() {\n        return;\n    }\n}\n");
        call("read_file", "{\"path\":\"a.java\"}");

        // The patch is written with no indentation, as a model often does.
        String result = call("edit_file", "{\"path\":\"a.java\",\"old_text\":\"void f() {\\nreturn;\\n}\","
            + "\"new_text\":\"void f() {\\n    log();\\n}\"}");

        assertTrue(result.contains("忽略缩进差异"), result);
        String updated = Files.readString(root.resolve("a.java"));
        assertTrue(updated.contains("log();"), updated);
        assertFalse(updated.contains("return;"), updated);
    }

    @Test void pathEscapeIsRejectedForReadAndWrite() {
        assertThrows(IllegalArgumentException.class, () -> call("read_file", "{\"path\":\"../outside.txt\"}"));
        assertThrows(IllegalArgumentException.class, () -> call("write_file", "{\"path\":\"../evil.txt\",\"content\":\"x\"}"));
        assertThrows(IllegalArgumentException.class, () -> call("list_dir", "{\"path\":\"..\"}"));
    }

    @Test void deleteMovesIntoTrashInsteadOfUnlinking() throws Exception {
        Path file = root.resolve("gone.txt");
        Files.writeString(file, "keep me");

        String result = call("delete_file", "{\"path\":\"gone.txt\"}");

        assertFalse(Files.exists(file));
        assertTrue(result.contains("回收目录"), result);
        try (var files = Files.list(trash)) {
            assertEquals(1, files.count());
        }
    }

    @Test void listingHidesDependencyAndBuildDirectories() throws Exception {
        Files.createDirectory(root.resolve("src"));
        Files.createDirectory(root.resolve("node_modules"));
        Files.createDirectory(root.resolve("target"));
        Files.createDirectory(root.resolve(".git"));
        Files.writeString(root.resolve("README.md"), "# hi");

        String listing = call("list_dir", "{}");

        assertTrue(listing.contains("src/"), listing);
        assertTrue(listing.contains("README.md"), listing);
        assertFalse(listing.contains("node_modules"), listing);
        assertFalse(listing.contains("target/"), listing);
        assertFalse(listing.contains(".git"), listing);
    }

    @Test void readingReportsLineNumbersAndRecordsTheRead() throws Exception {
        Files.writeString(root.resolve("a.txt"), "one\ntwo\nthree\n");

        String content = call("read_file", "{\"path\":\"a.txt\",\"from\":2,\"to\":3}");

        assertTrue(content.contains("2| two"), content);
        assertTrue(content.contains("3| three"), content);
        assertFalse(content.contains("1| one"), content);
        assertTrue(workspace.wasRead(root.resolve("a.txt")));
        assertFalse(workspace.wasFullyRead(root.resolve("a.txt")), "只读了区间，不算读完");
    }

    @Test void wholeFileReadMarksItFullyRead() throws Exception {
        Files.writeString(root.resolve("a.txt"), "one\ntwo\n");
        call("read_file", "{\"path\":\"a.txt\"}");
        assertTrue(workspace.wasFullyRead(root.resolve("a.txt")));
    }

    @Test void toolsDeclareTheirOwnRiskTier() {
        assertEquals(ToolSpec.Risk.AUTO, tools.find("read_file").orElseThrow().risk());
        assertEquals(ToolSpec.Risk.AUTO, tools.find("list_dir").orElseThrow().risk());
        assertEquals(ToolSpec.Risk.CONFIRM, tools.find("write_file").orElseThrow().risk());
        assertEquals(ToolSpec.Risk.CONFIRM, tools.find("edit_file").orElseThrow().risk());
        assertEquals(ToolSpec.Risk.CONFIRM, tools.find("delete_file").orElseThrow().risk());
    }
}
