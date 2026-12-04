package life.spf;

import life.spf.model.ChatMessage;
import life.spf.model.ChatReply;
import life.spf.model.ChatModel;
import life.spf.model.ToolSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-03 的回归：锁的对象必须就是资源的对象。
 *
 * <p>改造前的工作台：{@code Workbench} 自己 {@code new LifeTwinRuntime(data)} 并用它当锁
 * （{@code synchronized(runtime)}），而 {@code /api/chat} 写库走的是 {@code LifeAgent.open} 内部
 * **另建**的 runtime。于是同一个数据目录上有两个 {@code Memory}、两条连接、两把互不相干的锁，
 * 那些 {@code synchronized} 提供的是零互斥的虚假安全感——比没有更危险，因为它让 review 以为并发已被处理。
 *
 * <p>现在两个入口拿到的是同一个存储 owner（{@code Store}），锁它就是锁资源本身。
 * 下面第一条用例证明「同一个对象」，第二条用例证明「真的串行」。
 */
class StoreOwnershipTest {
    @TempDir Path root;

    /** 只回一段固定文本的模型：这里要验的是存储归属，不是模型。 */
    private static final class EchoModel implements ChatModel {
        @Override public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            return ChatReply.of("好的");
        }
    }

    @Test void 工作台与对话路径共用同一个存储owner() throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path project = Files.createDirectories(root.resolve("project"));
        try (var runtime = new LifeTwinRuntime(data);
             var agent = new WorkbenchAgent(data, project, new EchoModel(), "test-model", runtime)) {
            // 摘要线程走 runtime.store()，对话线程走 agent.memory()：必须是同一个 owner 上的视图。
            assertSame(runtime.database(), agent.memory().store(),
                "两个入口必须落在同一个存储 owner 上，否则锁的还是两个不相干的对象");
            assertEquals(System.identityHashCode(runtime.database()),
                System.identityHashCode(agent.memory().store()));
            // 同一条连接：owner 的监视器就是两边的锁。
            synchronized (runtime.database()) {
                assertSame(runtime.database().connection(), agent.memory().store().connection());
            }
        }
    }

    @Test void 两个入口同时自增同一条事实不会丢更新也不会撞版本() throws Exception {
        Path data = Files.createDirectories(root.resolve("data2"));
        Path project = Files.createDirectories(root.resolve("project2"));
        try (var runtime = new LifeTwinRuntime(data);
             var agent = new WorkbenchAgent(data, project, new EchoModel(), "test-model", runtime)) {
            Memory summaryPath = runtime.store();          // 摘要/后台线程那条入口
            Memory chatPath = agent.memory();              // /api/chat 那条入口
            String scope = summaryPath.projectScope(project.toString());
            int rounds = 100;
            var start = new CountDownLatch(1);
            var failures = new CopyOnWriteArrayList<Throwable>();

            // 两侧都是「读当前版本 → 写下一版」：只要不是同一把锁，就一定会撞 Stale version 或丢更新。
            var summaryWriter = new Thread(() -> countUp(summaryPath, scope, "summary", rounds, start, failures), "summary");
            var chatWriter = new Thread(() -> countUp(chatPath, scope, "chat", rounds, start, failures), "chat");
            summaryWriter.start();
            chatWriter.start();
            start.countDown();
            summaryWriter.join(120_000);
            chatWriter.join(120_000);
            assertTrue(failures.isEmpty(), "并发自增不该报任何错（Stale version / 主键冲突）：" + failures);

            var fact = summaryPath.latest(scope, "counter").orElseThrow();
            assertEquals(2 * rounds, fact.version(),
                "两个入口各写 " + rounds + " 次，版本号必须正好是 " + (2 * rounds) + "（一次都不许丢）");
            // 两个入口看到的是同一条事实，不是各写一份。
            assertEquals(fact.version(), chatPath.latest(scope, "counter").orElseThrow().version());
        }
    }

    /** 从同一个起点开始，在一个事务里读版本、写下一版；任何失败都记下来。 */
    private static void countUp(Memory memory, String scope, String who, int rounds,
                                CountDownLatch start, CopyOnWriteArrayList<Throwable> failures) {
        try {
            start.await(10, TimeUnit.SECONDS);
            for (int i = 0; i < rounds; i++) {
                int round = i;
                // 读-改-写必须在一个事务里：这正是「两个入口是否真的串行」要验的东西。
                memory.transaction(() -> {
                    int current = memory.latest(scope, "counter").map(Memory.Fact::version).orElse(0);
                    memory.append(scope, "counter", current, who + " 第 " + round + " 次", "test", "document");
                });
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Throwable failure) {
            failures.add(failure);
        }
    }
}
