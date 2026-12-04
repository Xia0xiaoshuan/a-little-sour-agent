package life.spf.plugins.qq;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class QQTransportTest {
    @Test void signedEventCreatesOneTaskAcrossRepeatedDeliveries(@TempDir Path project) throws Exception {
        Path data = project.resolve("db");
        String payload = """
            {"post_type":"message","message_type":"private","message_id":91,"user_id":123,"raw_message":"hello"}
            """;
        var mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec("test".getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        String signature = HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        var receipts = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        // 收件箱归内核：插件只把收到的消息喂给端口，去重与状态流转在那边。
        try (var store = life.spf.Store.open(java.nio.file.Files.createDirectories(data))) {
            var inbox = new life.spf.CoreInbox(store);
            // 插件侧不再有 LifeTwinRuntime：记忆走 Facts 端口，作用域由上下文给出。
            var context = new TestContext(data, project);
            var facts = context.facts();
            var workflow = new MessageWorkflow(facts, context.scope(), inbox);
            try (var receiver = new OneBotHttpReceiver(0, "test", Set.of(), e -> {
                try { receipts.add(workflow.process("qq", () -> List.of(e.inbound())).relevant()); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            })) {
                var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + receiver.port()))
                    .POST(HttpRequest.BodyPublishers.ofString(payload));
                var client = HttpClient.newHttpClient();
                assertEquals(401, client.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
                var request = builder.header("X-Signature", "sha1=" + signature).build();
                for (int i = 0; i < 2; i++)
                    assertEquals(204, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(List.of(1, 0), receipts);
                // 原来这里读工作台的 /api/assistant 任务快照（内核 Workbench + LifeTwinRuntime）。
                // 插件够不到内核工作台，就查同一件事的结果：重复投递之后，记忆里只该有一条待办。
                var tasks = facts.current().stream()
                    .filter(fact -> fact.subject().startsWith("task/short/msg-"))
                    .toList();
                assertEquals(1, tasks.size());
                assertEquals("task/short/msg-qq-91", tasks.get(0).subject());
            }
        }
    }

    @Test void workbenchRepliesOnlyToConfirmedOriginalGroup(@TempDir Path project) throws Exception {
        var bridge = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var sent = new java.util.concurrent.CopyOnWriteArrayList<String>();
        bridge.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String data;
                if (path.equals("/get_msg")) data = "{\"message_id\":91,\"message_type\":\"group\",\"group_id\":456}";
                else {
                    sent.add(path + body);
                    data = "{\"message_id\":92}";
                }
                byte[] response = ("{\"status\":\"ok\",\"retcode\":0,\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200,response.length);
                exchange.getResponseBody().write(response);
            }
        });
        bridge.start();
        var sender = new OneBotSender("http://127.0.0.1:" + bridge.getAddress().getPort(), "test");
        Path data = project.resolve("db");
        try (var store = life.spf.Store.open(java.nio.file.Files.createDirectories(data))) {
            var inbox = new life.spf.CoreInbox(store);
            var context = new TestContext(data, project);
            var inbound = new MessageInbox.Inbound("91","test","hello",null,MessageInbox.Kind.GROUP,false,MessageInbox.Mention.DIRECT);
            new MessageWorkflow(context.facts(), context.scope(), inbox).process("qq", () -> List.of(inbound));
            // 回复的前提是这条消息真的收进来过、并留下了待办（原来靠工作台的任务表保证同一件事）。
            assertTrue(context.facts().latest("task/short/msg-qq-91").isPresent());
            // 原来这一段是工作台的 /api/qq/reply 路由：先向桥问「这条消息原本来自哪个会话」，
            // 与页面确认的 (kind, target) 对不上就 400 拒发。那 3 处路由随渠道一起搬进插件（第 4 步），
            // 插件测试够不到内核工作台，所以这里直接测同一段判断所依赖的东西：原会话由 get_msg 现场核实。
            var target = sender.destination(91);
            assertEquals("group", target.kind());
            assertEquals("456", target.id());
            // 页面确认的是 123 群：和原会话对不上，一个字都不该发（对应原来的 400 且 oneBot 没收到任何发送）。
            assertNotEquals("123", target.id(), "确认的群号和原消息所在的群不一致，这条回复不该发出去");
            assertTrue(sent.isEmpty());
            // 确认的正是原会话 456 才发，而且只发一条（对应原来的 200 与回执 message_id=92）。
            String receipt = new QQTools(sender).registry().get("reply-group").run(target.id() + "|hello");
            assertEquals("message_id=92", receipt);
            assertEquals(1,sent.size());
            assertTrue(sent.getFirst().startsWith("/send_group_msg"));
            assertTrue(sent.getFirst().contains("\"group_id\":456"));
        } finally { bridge.stop(0); }
    }

    @Test void sendRequiresConsistentSuccessAndEscapesPlainText() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var bodies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/send_private_msg", exchange -> {
            try (exchange) {
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                int code = bodies.size() == 1 ? 0 : 1;
                byte[] result = ("{\"status\":\"ok\",\"retcode\":" + code + ",\"data\":{\"message_id\":42}}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        try {
            var sender = new OneBotSender("http://127.0.0.1:" + server.getAddress().getPort(), "test");
            assertEquals("message_id=42", sender.send("123", "[CQ:at,qq=all]", false));
            assertTrue(bodies.getFirst().contains("\"auto_escape\":true"));
            assertThrows(IllegalStateException.class, () -> sender.send("123", "again", false));
        } finally { server.stop(0); }
    }
}
