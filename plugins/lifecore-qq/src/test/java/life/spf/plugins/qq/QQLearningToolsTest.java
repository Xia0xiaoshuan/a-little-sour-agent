package life.spf.plugins.qq;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.ext.Inbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * QQ 私信回复这条学习回路（{@code workflows/qq-reply-loop.json}）的三条不变量。
 *
 * <p>全部离线：假桥、假发送器、假收件端口、内存里的假模型。要证的是**出事时**的行为，
 * 而这些事（重复投递、崩在发送与示例之间、桥超时）真跑一遍反而造不出来。
 */
class QQLearningToolsTest {
    @TempDir Path root;

    private Path data;
    private Path project;
    private TestContext context;
    private QQExtension extension;
    private FakeBridge bridge;
    private RecordingSender sender;
    private FakeInbox inbox;
    private life.spf.ext.Store store;

    private static final String SCOPE = "scope-qq";

    @BeforeEach void setUp() throws Exception {
        data = Files.createDirectories(root.resolve("data"));
        project = Files.createDirectories(root.resolve("project"));
        store = life.spf.Store.open(data);
        inbox = new FakeInbox();
        context = new TestContext(data.resolve("qq"), project, SCOPE).database(store).inbox(inbox);
        bridge = new FakeBridge();
        sender = new RecordingSender();
        extension = new QQExtension();
        extension.wire(context, sender, bridge);
    }

    @AfterEach void tearDown() throws Exception {
        extension.close();
        store.close();
    }

    private String run(String tool, String arguments) throws Exception {
        return context.registry().find(tool).orElseThrow(() -> new AssertionError("没有工具 " + tool))
            .execute(arguments);
    }

    private ToolSpec spec(String tool) {
        return context.registry().find(tool).orElseThrow(() -> new AssertionError("没有工具 " + tool));
    }

    // ---- 不变量一：不确认不发，而且只有一条能发的路 ------------------------------------------------

    @Test void theFiveStepsAreRegisteredAndOnlyTheSendNeedsAHuman() {
        for (String name : List.of("qq_reply_accept", "qq_reply_intent", "qq_reply_draft",
            "qq_reply_send", "qq_reply_example")) {
            assertTrue(context.registry().names().contains(name), "学习回路缺工具 " + name
                + "，现有：" + context.registry().names());
        }
        assertEquals(ToolSpec.Risk.CONFIRM, spec("qq_reply_send").risk(),
            "给真人发消息是不可撤回的对外动作，必须逐条问");
        for (String name : List.of("qq_reply_accept", "qq_reply_intent", "qq_reply_draft", "qq_reply_example"))
            assertEquals(ToolSpec.Risk.AUTO, spec(name).risk(), name + " 不对外发东西，不该每步都拦人");
    }

    @Test void draftingAndAcceptingNeverSendAnything() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        context.composer(input -> "在的。");

        run("qq_reply_accept", "{\"id\":\"555\",\"body\":\"在吗\",\"sender\":\"老师\"}");
        run("qq_reply_intent", "{\"id\":\"555\"}");
        String draft = run("qq_reply_draft", "{\"id\":\"555\"}");
        assertTrue(draft.contains("在的。"), draft);
        assertTrue(draft.contains("不确认就不发"), "起草这一步要明说自己没有发：" + draft);
        assertTrue(sender.sent.isEmpty(), "收件/研判/起草一步都不该碰发送器：" + sender.sent);
    }

    // ---- 收件幂等（按外部编号） ------------------------------------------------------------------

    @Test void acceptingTheSameMessageTwiceDerivesNothingTheSecondTime() throws Exception {
        String first = run("qq_reply_accept", "{\"id\":\"700\",\"body\":\"作业交了吗\",\"sender\":\"老师\"}");
        assertTrue(first.contains("新收下"), first);
        assertTrue(first.contains("来意："), "收件时就给出一次判定，省得下一步再猜：" + first);
        int stored = inbox.size();

        String again = run("qq_reply_accept", "{\"id\":\"700\",\"body\":\"作业交了吗\",\"sender\":\"老师\"}");
        assertTrue(again.contains("幂等"), again);
        assertEquals(stored, inbox.size(), "同一个外部编号只能有一条收件行：" + stored);
        // 端口确实被问了第二次（每次投递都要问它该不该收），但去重由它裁决，所以只收下一条。
        assertEquals(2, inbox.acceptCalls, "去重必须发生在收件端口，而不是调用方自己先猜一遍");
    }

    // ---- 起草只问一次模型 ------------------------------------------------------------------------

    @Test void theSameMessageIsNeverDraftedTwice() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        context.voice("说话简短。");
        context.composer(input -> "在的。");

        run("qq_reply_draft", "{\"id\":\"555\"}");
        String second = run("qq_reply_draft", "{\"id\":\"555\"}");
        assertEquals(1, context.composed().size(), "同一条消息重复起草等于每刷一次就多一次模型调用");
        assertTrue(second.contains("已经有草稿"), second);
    }

    // ---- 不变量二：崩在发送之后不再发一遍 ----------------------------------------------------------

    @Test void aCrashBetweenSendingAndRecordingTheExampleDoesNotSendTwice() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");

        String sent = run("qq_reply_send", "{\"id\":\"555\",\"text\":\"在的。\","
            + "\"idempotencyKey\":\"qq-reply-555:n5\"}");
        assertEquals(List.of("private:888|在的。"), sender.sent, sent);
        assertTrue(sent.contains("回执"), sent);

        // 崩在「记示例」之前：同一棵树重放，节点拿着同一个幂等键又来了。
        String replay = run("qq_reply_send", "{\"id\":\"555\",\"text\":\"在的。\","
            + "\"idempotencyKey\":\"qq-reply-555:n5\"}");
        assertEquals(1, sender.sent.size(), "崩溃重放不能再发一遍：" + sender.sent);
        assertTrue(replay.contains("已经发过了"), replay);

        // 重放之后示例照样能补上：正文来自那条回执，不来自这次的调用参数。
        String example = run("qq_reply_example", "{\"id\":\"555\"}");
        assertTrue(example.contains("措辞示例"), example);
        assertEquals("在的。", exampleInStore("private:888"));
    }

    @Test void anUncertainSendIsNeverRetriedOnItsOwn() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        sender.failNext = new IllegalStateException("桥超时");

        var uncertain = assertThrows(IllegalStateException.class, () -> run("qq_reply_send",
            "{\"id\":\"555\",\"text\":\"在的。\",\"idempotencyKey\":\"qq-reply-555:n5\"}"));
        assertTrue(uncertain.getMessage().contains("结果不确定"), uncertain.getMessage());
        assertEquals(1, sender.attempts, "只试了一次");

        // 同一个幂等键再来：不自动重发，而是要求人先去 QQ 里核对。
        var refused = assertThrows(IllegalStateException.class, () -> run("qq_reply_send",
            "{\"id\":\"555\",\"text\":\"在的。\",\"idempotencyKey\":\"qq-reply-555:n5\"}"));
        assertTrue(refused.getMessage().contains("可能已经发出去了"), refused.getMessage());
        assertEquals(1, sender.attempts, "不许自动重发：" + sender.attempts);

        // 用户核对过、确认没发出去：显式 retry 才允许再发一次。
        sender.failNext = null;
        String retried = run("qq_reply_send", "{\"id\":\"555\",\"text\":\"在的。\","
            + "\"idempotencyKey\":\"qq-reply-555:n5\",\"retry\":true}");
        assertTrue(retried.contains("已发出"), retried);
        assertEquals(2, sender.attempts);
        assertEquals(List.of("private:888|在的。"), sender.sent);
    }

    @Test void aSendWithoutAnIdempotencyKeyIsRefused() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        var refused = assertThrows(IllegalArgumentException.class,
            () -> run("qq_reply_send", "{\"id\":\"555\",\"text\":\"在的。\"}"));
        assertTrue(refused.getMessage().contains("idempotencyKey"), refused.getMessage());
        assertTrue(sender.sent.isEmpty(), "没有幂等键就证明不了发过没有，一次都不该发");
    }

    // ---- 不变量三：只有真发出去的正文才能当措辞示例 -------------------------------------------------

    @Test void wordingThatWasNeverSentCannotBecomeAnExample() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        context.composer(input -> "在的。");
        run("qq_reply_draft", "{\"id\":\"555\"}");

        var refused = assertThrows(IllegalStateException.class,
            () -> run("qq_reply_example", "{\"id\":\"555\"}"));
        assertTrue(refused.getMessage().contains("没有「确实发出去」的回执"), refused.getMessage());
        assertEquals("", exampleInStore("private:888"), "没发出去的话不能进人设");
    }

    @Test void theExampleUsesTheApprovedWordingFromTheReceiptNotTheLatestCall() throws Exception {
        seedMessage("555", "在吗", "PRIVATE");
        bridge.answer(555, "private", "888");
        run("qq_reply_send", "{\"id\":\"555\",\"text\":\"  在的。 \",\"idempotencyKey\":\"k-1\"}");
        run("qq_reply_example", "{\"id\":\"555\"}");
        assertEquals("在的。", exampleInStore("private:888"), "回流的是真正发出去的那一句（去掉首尾空白）");
    }

    // ---- 夹具 -----------------------------------------------------------------------------------

    /** 假收件端口：语义与内核一致——同一个外部编号只收一次，重复投递不跑派生。 */
    private static final class FakeInbox implements Inbox {
        private final Map<String, Inbound> rows = new LinkedHashMap<>();
        int acceptCalls;

        int size() { return rows.size(); }

        @Override public boolean accept(Inbound message) {
            try {
                return acceptAnd(message, null);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception other) {
                throw new IllegalStateException(other);
            }
        }

        @Override public boolean acceptAnd(Inbound message, Derived derive) throws Exception {
            acceptCalls++;
            if (rows.containsKey(message.externalId())) return false;
            rows.put(message.externalId(), message);
            if (derive != null) derive.derive(new Stored(message, Status.PENDING));
            return true;
        }

        @Override public void mark(String channel, String externalId, Status status) { }

        @Override public List<Stored> pending(String channel, int limit) {
            var out = new ArrayList<Stored>();
            for (var row : rows.values()) {
                if (!row.channel().equals(channel)) continue;
                out.add(new Stored(row, Status.PENDING));
                if (out.size() >= limit) break;
            }
            return out;
        }
    }

    /** 假桥：只答「这条消息原本来自哪场会话」。 */
    private static final class FakeBridge implements QQBridge {
        private final Map<Long, OneBotSender.Destination> destinations = new LinkedHashMap<>();

        FakeBridge answer(long messageId, String kind, String id) {
            destinations.put(messageId, new OneBotSender.Destination(kind, id));
            return this;
        }

        @Override public OneBotSender.Destination destination(long messageId) {
            var found = destinations.get(messageId);
            if (found == null) throw new IllegalStateException("假桥没有这条消息：" + messageId);
            return found;
        }

        @Override public List<OneBotSender.Line> privateHistory(String peer) { return List.of(); }
    }

    /** 记下发了什么；`failNext` 用来模拟「桥超时，结果不确定」。 */
    private static final class RecordingSender implements QQTools.Sender {
        final List<String> sent = new ArrayList<>();
        int attempts;
        RuntimeException failNext;

        @Override public String send(String target, String text, boolean group) {
            attempts++;
            if (failNext != null) {
                var failure = failNext;
                failNext = null;
                throw failure;
            }
            sent.add((group ? "group:" : "private:") + target + "|" + text);
            return "message_id=777";
        }
    }

    // ---- 库里的摆盘与读取 ------------------------------------------------------------------------

    private java.sql.Connection connect() throws Exception {
        return java.sql.DriverManager.getConnection(
            "jdbc:h2:file:" + data.toRealPath().resolve("memory"));
    }

    /** 摆一条「本项目里真的建过任务」的 QQ 消息：起草那一步的投影只认这种。 */
    private void seedMessage(String messageId, String body, String kind) throws Exception {
        try (var db = connect()) {
            try (var sql = db.createStatement()) {
                sql.execute("""
                    CREATE TABLE IF NOT EXISTS inbound_message (
                        channel VARCHAR(60) NOT NULL, msg_id VARCHAR(200) NOT NULL,
                        sender VARCHAR(200), body VARCHAR(8000) NOT NULL,
                        received TIMESTAMP NOT NULL, status VARCHAR(12) NOT NULL DEFAULT 'pending',
                        kind VARCHAR(8) NOT NULL DEFAULT 'PRIVATE', dnd BOOLEAN NOT NULL DEFAULT FALSE,
                        mention VARCHAR(8) NOT NULL DEFAULT 'DIRECT',
                        ingested TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY(channel,msg_id))
                    """);
                sql.execute("""
                    CREATE TABLE IF NOT EXISTS revision (
                        project VARCHAR(240), subject VARCHAR(240), version INT,
                        body VARCHAR(4000) NOT NULL, origin VARCHAR(1000) NOT NULL,
                        kind VARCHAR(32) NOT NULL, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY(project,subject,version))
                    """);
            }
            var at = Instant.now().minusSeconds(30);
            try (var ins = db.prepareStatement(
                    "INSERT INTO inbound_message(channel,msg_id,sender,body,received,status,kind,dnd,mention,ingested)"
                        + " VALUES('qq',?,?,?,?,'pending',?,FALSE,'DIRECT',?)")) {
                ins.setString(1, messageId);
                ins.setString(2, "老师");
                ins.setString(3, body);
                ins.setTimestamp(4, java.sql.Timestamp.from(at));
                ins.setString(5, kind);
                ins.setTimestamp(6, java.sql.Timestamp.from(at));
                ins.executeUpdate();
            }
            try (var ins = db.prepareStatement(
                    "INSERT INTO revision(project,subject,version,body,origin,kind) VALUES(?,?,1,?,'message:qq','short')")) {
                ins.setString(1, SCOPE);
                ins.setString(2, "task/short/msg-qq-" + messageId);
                ins.setString(3, "待回复：" + body);
                ins.executeUpdate();
            }
        }
    }

    private String exampleInStore(String peer) throws Exception {
        try (var tables = new MessageInbox(data)) {
            return tables.example(SCOPE, peer, null);
        }
    }
}
