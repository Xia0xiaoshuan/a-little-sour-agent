package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ReviewQueueTest {
    @TempDir Path root;
    @Test void restartBudgetCancelAndRetry() throws Exception {
        Path a = Files.createDirectory(root.resolve("a"));
        Path b = Files.createDirectory(root.resolve("b"));
        Path data = root.resolve("db");
        String id;
        try (var q = new ReviewQueue(data)) {
            id = q.enqueue(a,b);
            String cancelled = q.enqueue(b,a);
            q.cancel(cancelled);
            assertEquals("cancelled",q.run(cancelled).state());
        }
        try (var q = new ReviewQueue(data)) {
            assertThrows(IllegalArgumentException.class, () -> q.drain(21));
            assertEquals(1,q.drain(1));
            assertEquals("done",q.run(id).state());
            assertTrue(Files.readString(Path.of(q.status(id).artifact())).contains("# a"));
            assertEquals(0,q.drain(1));
        }
    }
    @Test void blockedOutputDoesNotStarveNextJobAndRetryUsesSavedDraft() throws Exception {
        Path a = Files.createDirectory(root.resolve("one"));
        Path b = Files.createDirectory(root.resolve("two"));
        Path data = root.resolve("data");
        String blocked;
        try (var runtime = new LifeTwinRuntime(data); var q = new ReviewQueue(data)) {
            blocked = q.enqueue(a,b);
            var target = Path.of(q.status(blocked).artifact());
            Files.writeString(target,"existing artifact");
            String other = q.enqueue(b,a);
            assertEquals(1,q.drain(2));
            assertEquals("done",q.status(other).state());
            assertEquals("failed",q.status(blocked).state());
            assertNotNull(q.status(blocked).error());
            assertEquals("existing artifact",Files.readString(target));
            Files.delete(target);
            Files.writeString(a.resolve("package.json"),"{}");
        }
        try (var q = new ReviewQueue(data)) {
            var done = q.retry(blocked);
            assertEquals("done",done.state());
            assertFalse(Files.readString(Path.of(done.artifact())).contains("package.json"));
        }
    }}
