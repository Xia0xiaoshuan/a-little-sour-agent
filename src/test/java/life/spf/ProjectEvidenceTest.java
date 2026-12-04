package life.spf;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProjectEvidenceTest {
    @TempDir Path root;

    @Test void verifyReportsFileChangesWithoutCreatingRevisions() throws Exception {
        Path file = root.resolve("README.md");
        Files.writeString(file, "entry");
        try (var memory = new Memory("jdbc:h2:mem:verify")) {
            String project = memory.projectScope(root.toRealPath().toString());
            ProjectEvidence.capture(memory, root, "entry", 1);
            assertTrue(ProjectEvidence.verify(memory, root, "entry").startsWith("UNCHANGED "));
            Files.writeString(file, "entry\nnew paragraph");
            assertTrue(ProjectEvidence.verify(memory, root, "entry").startsWith("FILE_CHANGED "));
            Files.delete(file);
            assertTrue(ProjectEvidence.verify(memory, root, "entry").startsWith("FILE_MISSING "));
            assertEquals(1, memory.history(project, "entry").size());
            memory.append(project, "entry", 1, "corrected", "user", "user-confirmed");
            assertTrue(ProjectEvidence.verify(memory, root, "entry").startsWith("NO_DOCUMENT_SOURCE "));
            assertThrows(IllegalArgumentException.class, () -> ProjectEvidence.verify(memory, root, "unknown"));
        }
    }
}
