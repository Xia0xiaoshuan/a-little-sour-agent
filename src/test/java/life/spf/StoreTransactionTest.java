package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-08 的回归：{@code autoCommit} 是**连接级**状态，所以事务边界必须和锁是同一个东西。
 *
 * <p>改造前：{@code Memory}、收件箱、掌握度、定时任务各持一条到同一个 H2 文件的连接，
 * 而 {@code transaction()} 在共享连接上翻 {@code autoCommit}。线程 A 开着事务的那段时间里，
 * 线程 B 的写入会**加入 A 的事务**——A 提交就一起提交，A 回滚就一起丢。
 * 这类 bug 不会报错，只会让人在几天后发现「我明明做过的操作不见了」。
 *
 * <p>现在事务在整个过程中独占存储 owner 的监视器，下面两条用例分别固定两个方向：
 * A 的回滚不会带走 B 的写入；A 的事务视图里也不会混进 B 的写入。
 */
class StoreTransactionTest {
    @TempDir Path root;

    @Test void 回滚一个事务不会带走别的线程已经写好的行() throws Exception {
        try (var store = Store.open(root.resolve("db")); var memory = new Memory(store)) {
            String scope = "scope-rollback";
            int rounds = 200;
            var start = new CountDownLatch(1);
            var failures = new CopyOnWriteArrayList<Throwable>();

            // 一个线程不停地「写一条再故意失败」：每次都该把自己的那条回滚掉。
            var roller = new Thread(() -> {
                enter(start);
                for (int i = 0; i < rounds; i++) {
                    int round = i;
                    try {
                        memory.transaction(() -> {
                            memory.append(scope, "rollback/" + round, 0, "这条必须一起回滚", "test", "document");
                            throw new IllegalStateException("故意失败");
                        });
                    } catch (IllegalStateException expected) {
                        // 每一次都该走这里
                    } catch (Throwable other) {
                        failures.add(other);
                    }
                }
            }, "roller");

            // 另一个线程做正常写入：这些行一条都不许被对方的事务吞掉。
            var writer = new Thread(() -> {
                enter(start);
                for (int i = 0; i < rounds; i++) {
                    try {
                        memory.append(scope, "keep/" + i, 0, "这条必须留下来", "test", "document");
                    } catch (Throwable other) {
                        failures.add(other);
                    }
                }
            }, "writer");

            roller.start();
            writer.start();
            start.countDown();
            roller.join(120_000);
            writer.join(120_000);
            assertFalse(roller.isAlive(), "回滚线程没跑完（说明卡在锁上了）");
            assertFalse(writer.isAlive(), "写入线程没跑完（说明卡在锁上了）");
            assertTrue(failures.isEmpty(), "并发写入不该报错：" + failures);

            var current = memory.current(scope);
            long kept = current.stream().filter(f -> f.subject().startsWith("keep/")).count();
            long rolled = current.stream().filter(f -> f.subject().startsWith("rollback/")).count();
            assertEquals(rounds, kept, "正常写入的行被别人的回滚带走了：" + kept + "/" + rounds);
            assertEquals(0, rolled, "回滚的行居然被提交了：" + rolled);
        }
    }

    @Test void 事务期间别的线程写不进来() throws Exception {
        try (var store = Store.open(root.resolve("db2")); var memory = new Memory(store)) {
            String scope = "scope-exclusive";
            var bStarted = new CountDownLatch(1);
            var bFinished = new CountDownLatch(1);
            var bFailed = new CopyOnWriteArrayList<Throwable>();

            memory.transaction(() -> {
                memory.append(scope, "a", 0, "A 在事务里写的", "test", "document");
                var interloper = new Thread(() -> {
                    bStarted.countDown();
                    try {
                        memory.append(scope, "b", 0, "B 想插进来", "test", "document");
                    } catch (Throwable failure) {
                        bFailed.add(failure);
                    } finally {
                        bFinished.countDown();
                    }
                }, "interloper");
                interloper.start();
                assertTrue(await(bStarted, 5_000), "另一个线程没起来");
                // 它此刻应该被挡在监视器外：事务是独占的。
                assertFalse(await(bFinished, 300),
                    "A 的事务还没结束，B 就写进来了——事务不再独占，autoCommit 又变成共享状态了");
                assertTrue(memory.latest(scope, "b").isEmpty(), "B 的写入不该混进 A 的事务视图");
            });

            // A 提交之后，B 的写入才落地，而且是一条独立的写入。
            assertTrue(await(bFinished, 10_000), "A 提交之后 B 应该立刻写下");
            assertTrue(bFailed.isEmpty(), "B 的写入不该失败：" + bFailed);
            assertTrue(memory.latest(scope, "b").isPresent(), "A 提交之后 B 的写入必须落地");
            assertEquals(2, memory.current(scope).size());
        }
    }

    @Test void 不持锁拿共享连接会立刻失败() throws Exception {
        try (var store = Store.open(root.resolve("db3"))) {
            var thrown = assertThrows(IllegalStateException.class, store::connection,
                "锁的对象必须就是资源的对象：不持锁拿连接就该失败");
            assertTrue(thrown.getMessage().contains("synchronized"), thrown.getMessage());
            synchronized (store) {
                assertNotNull(store.connection(), "持有监视器时才能拿到连接");
            }
            // 重复关闭是安全的：工作台与智能体可能各关一次同一个 owner。
            store.close();
            store.close();
        }
    }

    /** 一次正常事务里写两行：提交后两行都在（对照组，证明上面的断言不是因为写不进去）。 */
    @Test void 正常事务提交后两行都在() throws Exception {
        try (var store = Store.open(root.resolve("db4")); var memory = new Memory(store)) {
            var count = new AtomicInteger();
            memory.transaction(() -> {
                memory.append("p", "x", 0, "一", "test", "document");
                memory.append("p", "y", 0, "二", "test", "document");
                count.incrementAndGet();
            });
            assertEquals(1, count.get());
            assertEquals(2, memory.current("p").size());
        }
    }

    private static void enter(CountDownLatch gate) {
        await(gate, 10_000);
    }

    /** 等一个闩；被中断就当作失败抛出（事务体里不能抛受检异常）。 */
    private static boolean await(CountDownLatch latch, long millis) {
        try {
            return latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待被中断", interrupted);
        }
    }
}
