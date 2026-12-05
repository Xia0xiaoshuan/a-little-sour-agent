package life.spf;

import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class ChildWorkersTest {
    @Test void fourthWorkerWaitsUntilOneOfThreeFinishes() throws Exception {
        var entered = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var first = ChildWorkers.acquire(); var second = ChildWorkers.acquire()) {
            Future<Boolean> waiting;
            try (var third = ChildWorkers.acquire()) {
                waiting = executor.submit(() -> {
                    entered.countDown();
                    try (var fourth = ChildWorkers.acquire()) { return true; }
                });
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> waiting.get(100, TimeUnit.MILLISECONDS));
            }
            assertTrue(waiting.get(2, TimeUnit.SECONDS));
        }
    }
}
