package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProjectDigestTest {
    @TempDir Path root;

    @Test void firstSentenceStripsMarginsAndStopsAtPeriod() {
        String doc = "\n * Does one thing well. Then a second sentence that should be dropped.\n ";
        assertEquals("Does one thing well.", ProjectDigest.firstSentence(doc));
    }

    @Test void firstSentenceHandlesChineseStop() {
        assertEquals("这个类负责记账。", ProjectDigest.firstSentence(" 这个类负责记账。后面不要。"));
    }

    @Test void notesInExtractsDocumentedTypes() {
        String src = """
            package life.spf;
            /** The autonomous reply pipeline. More detail here. */
            public final class AutoReplyWorkflow {}
            /** Durable draft lifecycle. */
            final class DraftQueue {}
            // not documented
            class Helper {}
            """;
        var notes = ProjectDigest.notesIn(src);
        assertEquals(2, notes.size());
        assertEquals("AutoReplyWorkflow", notes.get(0).name());
        assertEquals("The autonomous reply pipeline.", notes.get(0).summary());
        assertEquals("DraftQueue", notes.get(1).name());
    }

    @Test void buildProducesGroupedSelfPortrait() throws Exception {
        Path pkg = Files.createDirectories(root.resolve("src/main/java/life/spf"));
        Files.writeString(pkg.resolve("Foo.java"), "/** Foo does X. */\npublic class Foo {}");
        Files.writeString(pkg.resolve("Bar.java"), "/** Bar does Y. */\nfinal class Bar {}");
        Files.createDirectories(root.resolve("docs"));
        Files.writeString(root.resolve("docs/总体架构.md"), "# 总体架构\n内容");
        String portrait = new ProjectDigest().build(root);
        assertTrue(portrait.contains("共 2 个类"), portrait);
        assertTrue(portrait.contains("**Foo** — Foo does X."), portrait);
        assertTrue(portrait.contains("**Bar** — Bar does Y."), portrait);
        assertTrue(portrait.contains("docs/总体架构.md"), portrait);
        assertTrue(portrait.contains("总体架构"), portrait);
    }
}
