package life.spf;

import life.spf.model.ChatMessage;
import life.spf.model.ChatReply;
import life.spf.model.ChatModel;
import life.spf.model.ToolCall;
import life.spf.model.ToolSchema;
import life.spf.model.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-09 回归：{@code close()} 必须等在飞的请求收尾再关数据库。
 *
 * <p>原来 {@code requests.shutdownNow()} 之后不等，紧接着就 {@code runtime.close()}：
 * 4 个请求线程里可能正有一个在跑 40 步的工具循环，它接下来每一次写库都会撞上
 * {@code SQLException: object is already closed}，而 close() 的调用者以为已经收干净了
 * （测试里的 {@code @TempDir} 删不掉目录就是同一件事的另一面）。
 *
 * <p>这里用一个「中断也不放手」的模型把请求按在半路：它在第一步停住，
 * 只有等到 close() 期间才会被放行。放行之后智能体必须还能把这一步写进库里
 * ——那才会去问模型第二步。所以「第二步被问到了」等价于「关库之前请求已经收尾」。
 */
class WorkbenchShutdownTest {
    @TempDir Path root;

    /** 同时实现两套契约，工作台才会走智能体路径。 */
    private static final class HeldModel implements Workbench.ChatModel, ChatModel {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean reachedSecondCall = new AtomicBoolean();
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public String answer(String id, String evidence, String question) {
            return "{\"title\":\"摘要\",\"summary\":\"摘要\"}";
        }

        @Override
        public ChatReply chat(String id, List<ChatMessage> messages, List<ToolSchema> tools) {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                // 中断也不放手：真实模型调用不会因为 shutdownNow 就立刻返回。
                while (true) {
                    try {
                        if (release.await(30, TimeUnit.SECONDS)) break;
                    } catch (InterruptedException ignored) {
                        // 故意吞掉中断，模拟「请求线程还在干活」。
                    }
                }
                return new ChatReply("", List.of(new ToolCall("c1", "list_dir", "{\"path\":\".\"}")),
                    new Usage(10, 2), false);
            }
            reachedSecondCall.set(true);
            return ChatReply.of("目录看过了");
        }
    }

    @Test void closeWaitsForAnInFlightRequestBeforeClosingTheDatabase() throws Exception {
        Path project = Files.createDirectories(root.resolve("project"));
        Path assets = Files.createDirectories(root.resolve("assets"));
        Files.writeString(assets.resolve("index.html"), "<html><body>ok</body></html>");
        Files.writeString(project.resolve("notes.md"), "入口是 src/main.ts\n");

        var model = new HeldModel();
        var web = new Workbench(root.resolve("db"), project, assets, 0, model);
        String base = "http://127.0.0.1:" + web.port();

        var chat = HttpRequest.newBuilder(URI.create(base + "/api/chat"))
            .header("Content-Type", "application/json")
            .header("Origin", base)
            .POST(HttpRequest.BodyPublishers.ofString(
                "{\"model\":\"m\",\"message\":\"看看目录\",\"session\":\"@workbench\"}"))
            .build();
        var finished = new AtomicBoolean();
        var request = Thread.ofVirtual().start(() -> {
            try {
                HttpClient.newHttpClient().send(chat, HttpResponse.BodyHandlers.ofString());
            } catch (Exception disconnected) {
                // 服务端关停期间连接被断掉是预期的；我们要断言的不是这个响应。
            } finally {
                finished.set(true);
            }
        });

        try {
            assertTrue(model.entered.await(15, TimeUnit.SECONDS), "请求必须已经进到模型调用里");
            // 半秒之后才放行：那时 close() 早该开始等它了。
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                model.release.countDown();
            });

            web.close();

            assertTrue(model.reachedSecondCall.get(),
                "close() 返回时请求还在飞：数据库被提前关掉了，工具循环的下一步写不进库。");
            // 同一件事的另一面：关完之后立刻删目录必须成功（@TempDir 清理失败的根因）。
            deleteTree(root.resolve("db"));
            assertFalse(Files.exists(root.resolve("db")), "关库之后目录应当可以立刻删除");
        } finally {
            model.release.countDown();
            request.join(5_000);
        }
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (var entries = Files.walk(dir)) {
            for (var entry : entries.sorted(java.util.Comparator.reverseOrder()).toList())
                Files.deleteIfExists(entry);
        }
    }
}
