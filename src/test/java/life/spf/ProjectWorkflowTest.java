package life.spf;

import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProjectWorkflowTest {
    @TempDir Path temp;

    @Test void independentProjectsAndSourceBoundaries() throws Exception {
        Path parent = Files.createDirectory(temp.resolve("parent"));
        Path nested = Files.createDirectory(parent.resolve("nested"));
        Files.createDirectory(nested.resolve(".git"));
        Files.writeString(parent.resolve("README.md"),"alpha workflow");
        Files.writeString(nested.resolve("README.md"),"beta workflow");
        String url = "jdbc:h2:file:" + temp.resolve("store");
        try (var db = new Memory(url)) {
            ProjectEvidence.capture(db,parent,"entry",1);
            ProjectEvidence.capture(db,nested,"entry",1);
            Files.writeString(nested.resolve("README.md"),"revised workflow");
            var rendezvous = new java.util.concurrent.CyclicBarrier(2);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            String joined = ProjectReview.coordinated(db,parent,nested,(evidence,question) -> {
                calls.incrementAndGet();
                if (evidence.contains("## Investigator")) {
                    assertTrue(evidence.contains("alpha workflow") && evidence.contains("beta workflow"));
                    return "joined";
                }
                assertTrue(evidence.contains("alpha workflow") ^ evidence.contains("beta workflow"));
                rendezvous.await(5,java.util.concurrent.TimeUnit.SECONDS);
                return "branch";
            });
            assertEquals(3,calls.get());
            assertTrue(joined.contains("joined"));
            var report = ProjectReview.compare(db,parent,nested);
            String[] sections = report.split("# nested", 2);
            assertFalse(sections[0].contains("beta workflow"));
            assertTrue(sections[0].contains("UNCHANGED entry"));
            assertTrue(sections[1].contains("FILE_CHANGED entry"));
            assertThrows(IllegalArgumentException.class, () -> ProjectReview.compare(db,parent,parent));
            assertEquals(List.of("README.md:1"),SourceLookup.find(parent,"workflow"));
            assertTrue(SourceLookup.find(parent,"beta").isEmpty());
        }
    }
}
