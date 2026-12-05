package life.spf;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TeamExecutionTest {
    private static final List<TeamTools.Task> TASKS = List.of(
        new TeamTools.Task("a", "slow"), new TeamTools.Task("b", "fast"));

    @Test void completionEventsCanOvertakeWhileReportStaysOrdered() throws Exception {
        var release = new CountDownLatch(1);
        var events = new ArrayList<String>();
        var report = TeamExecution.run(TASKS, Duration.ofSeconds(3), task -> {
            if (task.agentId().equals("a")) {
                try { release.await(); }
                catch (InterruptedException failure) { throw new IllegalStateException(failure); }
            }
            return new TeamTools.Outcome(task.agentId(), task.agentId(), true, "", 1, 0);
        }, (outcome, finished) -> {
            events.add(outcome.agentId());
            release.countDown();
        });
        assertEquals(List.of("b", "a"), events);
        assertEquals(List.of("a", "b"), report.stream().map(TeamTools.Outcome::agentId).toList());
    }

    @Test void interruptingParentCancelsWorker() throws Exception {
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var parentInterrupted = new CountDownLatch(1);
        var parent = Thread.startVirtualThread(() -> {
            try {
                TeamExecution.run(TASKS.subList(0, 1), Duration.ofSeconds(30), task -> {
                    started.countDown();
                    try { new CountDownLatch(1).await(); }
                    catch (InterruptedException expected) { stopped.countDown(); }
                    return new TeamTools.Outcome("a", "a", false, "", 0, 0);
                }, (outcome, count) -> {});
            } catch (InterruptedException expected) {
                parentInterrupted.countDown();
            }
        });
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            parent.interrupt();
            assertTrue(parentInterrupted.await(2, TimeUnit.SECONDS));
            assertTrue(stopped.await(2, TimeUnit.SECONDS));
        } finally {
            parent.interrupt();
        }
    }

    @Test void timeoutCancelsWorkerAndKeepsIdentity() throws Exception {
        var interrupted = new CountDownLatch(1);
        var report = TeamExecution.run(TASKS.subList(0, 1), Duration.ofMillis(500), task -> {
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException expected) { interrupted.countDown(); }
            return new TeamTools.Outcome("a", "a", false, "", 0, 0);
        }, (outcome, count) -> {});
        assertFalse(report.getFirst().ok());
        assertEquals("a", report.getFirst().agentId());
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
    }
}
