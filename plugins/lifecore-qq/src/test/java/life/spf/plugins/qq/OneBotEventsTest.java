package life.spf.plugins.qq;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OneBotEventsTest {
    @TempDir Path root;

    @Test void parsesPrivateGroupMentionAndMutedFlag() throws Exception {
        Set<Long> muted = Set.of(222L);

        String priv = """
            {"post_type":"message","message_type":"private","message_id":"1","self_id":100,
             "time":1764316800,"user_id":55,"sender":{"user_id":55,"nickname":"导师"},
             "raw_message":"周一来办公室","message":"周一来办公室"}""";
        var p = OneBotEvents.parse(priv, muted).orElseThrow();
        assertEquals(MessageInbox.Kind.PRIVATE, p.inbound().kind());
        assertEquals(MessageInbox.Mention.DIRECT, p.inbound().mention());
        assertEquals("导师", p.inbound().sender());
        assertEquals("周一来办公室", p.inbound().body());

        // Group @me (array form) in a non-muted group → DIRECT.
        String atMe = """
            {"post_type":"message","message_type":"group","message_id":"2","self_id":100,
             "group_id":333,"sender":{"user_id":7,"card":"组长"},
             "message":[{"type":"at","data":{"qq":"100"}},{"type":"text","data":{"text":" 看下方案"}}]}""";
        var g = OneBotEvents.parse(atMe, muted).orElseThrow();
        assertEquals(MessageInbox.Kind.GROUP, g.inbound().kind());
        assertEquals(MessageInbox.Mention.DIRECT, g.inbound().mention());
        assertFalse(g.inbound().dnd());
        assertEquals(333L, g.groupId());
        assertTrue(g.inbound().body().contains("看下方案"));

        // Group @all in a MUTED group → ALL + dnd true.
        String atAll = """
            {"post_type":"message","message_type":"group","message_id":"3","self_id":100,
             "group_id":222,"sender":{"user_id":7,"card":"班长"},
             "message":[{"type":"at","data":{"qq":"all"}},{"type":"text","data":{"text":"全体注意"}}]}""";
        var a = OneBotEvents.parse(atAll, muted).orElseThrow();
        assertEquals(MessageInbox.Mention.ALL, a.inbound().mention());
        assertTrue(a.inbound().dnd());

        // Non-message events are ignored.
        assertTrue(OneBotEvents.parse("{\"post_type\":\"meta_event\"}", muted).isEmpty());
        // CQ-code string form, @me.
        String cq = """
            {"post_type":"message","message_type":"group","message_id":"4","self_id":100,
             "group_id":444,"sender":{"user_id":7,"nickname":"a"},
             "raw_message":"[CQ:at,qq=100] hi","message":"[CQ:at,qq=100] hi"}""";
        assertEquals(MessageInbox.Mention.DIRECT, OneBotEvents.parse(cq, muted).orElseThrow().inbound().mention());
    }

    @Test void httpReceiverFeedsTheInbox() throws Exception {
        Path data = root.resolve("db");
        // 收件箱归内核：这里拿到的是端口实现，插件自己不建表、不写表。
        try (var store = life.spf.Store.open(data)) {
            var inbox = new life.spf.CoreInbox(store);
            var queue = new LinkedBlockingQueue<MessageInbox.Inbound>();
            try (var receiver = new OneBotHttpReceiver(0, "secret", Set.of(222L), parsed -> queue.add(parsed.inbound()))) {
                String url = "http://127.0.0.1:" + receiver.port() + "/";
                var client = HttpClient.newHttpClient();
                String event = """
                    {"post_type":"message","message_type":"private","message_id":"9","self_id":100,
                     "user_id":55,"sender":{"user_id":55,"nickname":"friend"},
                     "raw_message":"在吗","message":"在吗"}""";

                // Missing token → 401.
                var noAuth = client.send(HttpRequest.newBuilder(URI.create(url))
                    .POST(HttpRequest.BodyPublishers.ofString(event)).build(), HttpResponse.BodyHandlers.discarding());
                assertEquals(401, noAuth.statusCode());

                // With token → accepted and delivered to the sink.
                var ok = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer secret")
                    .POST(HttpRequest.BodyPublishers.ofString(event)).build(), HttpResponse.BodyHandlers.discarding());
                assertEquals(204, ok.statusCode());

                var got = queue.poll(2, TimeUnit.SECONDS);
                assertNotNull(got);
                assertEquals("在吗", got.body());
                // Feed it into the inbox to prove the whole receive path works end to end locally.
                inbox.accept(new life.spf.ext.Inbox.Inbound("qq", got.id(), got.sender(), got.body(), got.at(),
                    life.spf.ext.Inbox.Kind.PRIVATE, got.dnd(), life.spf.ext.Inbox.Mention.DIRECT));
                assertEquals(1, inbox.pending("qq", 10).size());
            }
        }
    }
}
