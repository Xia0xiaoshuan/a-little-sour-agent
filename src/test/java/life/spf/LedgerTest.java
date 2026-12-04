package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LedgerTest {
    @TempDir Path root;

    @Test void appendsMarkdownAndCommitsToItsOwnRepo() throws Exception {
        Path dir = root.resolve("ledger");
        var ledger = new Ledger(dir);
        String c1 = ledger.record(new Ledger.Entry("propose", "reply-report", "CONFIRM", "human", "draft weekly reply", "awaiting confirmation"));
        String c2 = ledger.record(new Ledger.Entry("execute", "reply-report", "CONFIRM", "mastery", "sent draft", "done"));

        String md = Files.readString(ledger.file());
        assertTrue(md.contains("# LifeTwin 自主台账"));
        assertTrue(md.contains("propose"));
        assertTrue(md.contains("reply-report"));
        assertTrue(md.contains("决定方: mastery"));

        if (ledger.committing()) {
            assertNotNull(c1);
            assertNotNull(c2);
            assertNotEquals(c1, c2);
            // The ledger owns its own repo under its own directory.
            assertTrue(Files.isDirectory(dir.resolve(".git")));
            // Exactly the ledger file is tracked — nothing from any parent project.
            var p = new ProcessBuilder("git", "-C", dir.toRealPath().toString(), "ls-files")
                .redirectErrorStream(true).start();
            String tracked = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            assertEquals("LEDGER.md", tracked);
        }
    }

    @Test void worksWithoutGitWhenCommitDisabled() throws Exception {
        Path dir = root.resolve("nogit");
        var ledger = new Ledger(dir, false);
        assertFalse(ledger.committing());
        assertNull(ledger.record(new Ledger.Entry("confirm", "s", "CONFIRM", "human", "ok", "confirmed")));
        assertTrue(Files.readString(ledger.file()).contains("confirm"));
        assertFalse(Files.isDirectory(dir.resolve(".git")));
    }
}
