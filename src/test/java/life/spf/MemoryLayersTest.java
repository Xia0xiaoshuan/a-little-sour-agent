package life.spf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class MemoryLayersTest {
    @TempDir Path root;
    @Test void commitmentsSurviveRestartAndLeaveDueListAfterCompletion() throws Exception {
        var due = Instant.parse("2026-12-01T02:00:00Z");
        var project = Files.createDirectory(root.resolve("project"));
        try (var twin = new LifeTwinRuntime(root.resolve("data"))) {
            twin.layers().promise(project,"review",0,due,"prepare meeting");
            assertTrue(twin.layers().due(project,due.minusSeconds(1)).isEmpty());
        }
        try (var twin = new LifeTwinRuntime(root.resolve("data"))) {
            assertEquals(1,twin.layers().due(project,due).size());
            assertTrue(twin.layers().list(project,MemoryLayers.Layer.SEMANTIC).isEmpty());
            assertThrows(IllegalStateException.class,() -> twin.layers().complete(project,"review",0));
            twin.layers().complete(project,"review",1);
            assertTrue(twin.layers().due(project,due).isEmpty());
            assertEquals("commitment-done",twin.layers().list(project,MemoryLayers.Layer.PROSPECTIVE).getFirst().kind());
        }
    }
}
