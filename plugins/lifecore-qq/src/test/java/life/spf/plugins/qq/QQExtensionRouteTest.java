package life.spf.plugins.qq;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 第 4 步的接线用例：命令、三条工作台路由，以及后台学措辞的那条线程。
 *
 * <p>为什么要假桥（{@link FakeBridge}）：真桥要一个跑着的 NapCat。把「问桥」抽成
 * {@link QQBridge} 之后，这里能验证「会话变了就一个字都不发」「原消息不在本项目里就拒答」
 * 这些真正容易出事的判断，而不必去动环境变量或者起一个 OneBot 实现。
 * 只有「真 {@link OneBotSender} 也能当桥用」这一条，用一个本地假 HTTP 桥来验（见最后一个用例）。
 */
class QQExtensionRouteTest {
    @TempDir Path root;

    /** 共享数据根，相当于本体传入的 {@code .lifetwin}。 */
    private Path data;
    private Path project;
    private TestContext context;
    private QQExtension extension;
    private FakeBridge bridge;
    private RecordingSender sender;
    /** 存储 owner：内核交出来的那一个，用例负责创建与关闭。 */
    private life.spf.ext.Store store;

    @BeforeEach void setUp() throws Exception {
        data = Files.createDirectories(root.resolve("data"));
        project = Files.createDirectories(root.resolve("project"));
        // 上下文拿到的是插件自己的目录（内核里 dataDirectory() = 数据根/qq），QQ 的存储要用它的上一层。
        // 现在这一层由内核的存储 owner 提供（{@link life.spf.ext.ExtensionContext#database()}）。
        store = life.spf.Store.open(data);
        context = new TestContext(data.resolve("qq"), project, SCOPE).database(store);
        bridge = new FakeBridge();
        sender = new RecordingSender();
        extension = new QQExtension();
        extension.wire(context, sender, bridge);
    }

    @AfterEach void tearDown() throws Exception {
        extension.close();
        store.close();
    }

    // ── 命令 ───────────────────────────────────────────────────────────────────

    @Test void commandTakesQQAndLeavesEverythingElseToTheKernel() throws Exception {
        assertFalse(extension.command(null), "没有参数就不是 qq 命令");
        assertFalse(extension.command(new String[] {"help"}), "内置命令不该被插件抢走");
        assertFalse(extension.command(new String[] {"qq"}), "只有 qq 两个字时没有子命令可执行");
        // 有真 token 时不在这里跑：qq listen 会真去连 NapCat 并一直收消息。
        Assumptions.assumeTrue(blank(System.getenv("LIFETWIN_QQ_TOKEN")), "本机有真 token，跳过命令用例");
        var refused = assertThrows(IllegalArgumentException.class,
            () -> extension.command(new String[] {"qq", "listen", project.toString(), "3001"}));
        // 参数形状必须是 qq 在前的整条命令：QQCommand 按 args[1]=动词、args[2]=项目目录取参数。
        assertTrue(refused.getMessage().contains("LIFETWIN_QQ_TOKEN"), refused.getMessage());
        // 认不出的子命令也归 QQCommand 管（没有 token 时它先停在「怎么拿到 token」这句提示上），
        // 而不会被本体报成「没有这个命令」。
        var unknown = assertThrows(IllegalArgumentException.class, () -> extension.command(new String[] {"qq", "nope"}));
        assertTrue(unknown.getMessage().contains("LIFETWIN_QQ_TOKEN"), unknown.getMessage());
    }

    // ── /target ───────────────────────────────────────────────────────────────

    @Test void targetReportsTheOriginalConversationAndItsCachedDraft() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        context.composer(input -> "在的。");

        var before = post("/api/ext/qq/target", "{\"id\":\"task/short/msg-qq-555\"}");
        assertEquals(200, before.status());
        assertEquals("application/json", before.type());
        assertTrue(before.body().contains("\"id\":\"888\""), before.body());
        assertTrue(before.body().contains("\"kind\":\"private\""), before.body());
        assertTrue(before.body().contains("\"draft\":\"\""), before.body());

        post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"m\"}");
        var after = post("/api/ext/qq/target", "{\"id\":\"task/short/msg-qq-555\"}");
        assertTrue(after.body().contains("\"draft\":\"在的。\""), after.body());
    }

    // ── /draft ────────────────────────────────────────────────────────────────

    @Test void draftAsksTheModelOnceThenServesTheCachedCopy() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        context.voice("主人说话简短。");
        context.composer(input -> "在的。");

        var first = post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"model-x\"}");
        assertEquals(200, first.status());
        assertEquals("application/json", first.type());
        // 界面按行读 JSON：一行带换行的 {"draft":…} 就够它解析了。
        assertTrue(first.body().endsWith("\n"), first.body());
        assertTrue(first.body().contains("\"draft\":\"在的。\""), first.body());

        var call = context.composed().getFirst();
        assertEquals("model-x", call.model());
        assertEquals("写一条简短自然的中文聊天回复，只给可直接发送的正文。"
            + "对方调侃时可轻松回应，不编造双方身份和经历，不照抄示例里的事实或承诺。"
            + "主人说话简短。", call.instruction());
        assertTrue(call.input().contains("对方发来的话"), call.input());
        assertTrue(call.input().contains("在吗"), call.input());
        assertTrue(call.input().contains("同一会话已确认的措辞示例"), call.input());

        // 第二次走新前缀也认：命中库里的草稿，不再问模型（否则每刷一次界面就多一次模型调用）。
        var second = post("/api/ext/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"model-x\"}");
        assertEquals(200, second.status());
        assertTrue(second.body().contains("\"draft\":\"在的。\""), second.body());
        assertEquals(1, context.composed().size(), "第二次起草不该再问模型");
    }

    @Test void draftRefreshesPrivateHistoryBeforeAskingTheModel() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        // 本地还没有这一路的措辞样例，桥上有：起草前应该先去补一次。
        bridge.history = List.of(new OneBotSender.Line("501", true, "刚看到，我马上回你"));
        context.composer(input -> "在的。");

        assertEquals(200, post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"m\"}").status());
        assertEquals(List.of("888"), bridge.historyAsked, "私聊才去读历史");
        assertTrue(context.composed().getFirst().input().contains("刚看到，我马上回你"),
            "补回来的历史要进起草材料：" + context.composed().getFirst().input());
    }

    @Test void draftRefusesWhenTheModelGivesNothingUsable() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        context.composer(input -> "   ");

        var refused = post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"m\"}");
        assertEquals(400, refused.status());
        assertTrue(refused.body().contains("模型未返回可用草稿"), refused.body());
        // 没存草稿：下次还能重试。
        assertEquals("", draftInStore("555"));
    }

    @Test void draftRefusesAMessageThatIsNotATaskOfThisProject() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(556, "private", "888");

        var refused = post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-556\",\"model\":\"m\"}");
        assertEquals(400, refused.status());
        assertTrue(refused.body().contains("未找到原消息"), refused.body());
        assertTrue(context.composed().isEmpty(), "找不到原消息就不该去问模型");
    }

    @Test void draftLetsModelUnavailableFailuresReachTheKernel() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        // 没给 composer：TestContext 的 compose 抛 UnsupportedOperationException，和命令行进程一致。
        // 这不在 400 的两种范围内，应该往上抛给内核记日志——插件不替它把话说圆。
        assertThrows(UnsupportedOperationException.class,
            () -> post("/api/qq/draft", "{\"id\":\"task/short/msg-qq-555\",\"model\":\"m\"}"));
    }

    @Test void rejectsIdsThatAreNotQQTasksAndMalformedBodies() throws Exception {
        var wrongId = post("/api/qq/draft", "{\"id\":\"task/short/msg-xuexitong-1\",\"model\":\"m\"}");
        assertEquals(400, wrongId.status());
        assertTrue(wrongId.body().contains("找不到该 QQ 任务"), wrongId.body());

        var malformed = post("/api/qq/draft", "not json");
        assertEquals(400, malformed.status());
        assertTrue(malformed.body().contains("不是合法的 JSON"), malformed.body());
    }

    // ── /reply ────────────────────────────────────────────────────────────────

    @Test void replyRefusesWhenTheConversationChangedWhileTheDraftWasOnScreen() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");

        var refused = post("/api/qq/reply", "{\"id\":\"task/short/msg-qq-555\","
            + "\"kind\":\"private\",\"target\":\"999\",\"message\":\"在的。\"}");
        assertEquals(400, refused.status());
        assertTrue(refused.body().contains("原会话已变更，请重新确认"), refused.body());
        assertTrue(sender.sent.isEmpty(), "对不上就一个字都不该发");

        // 连会话类型对不上也算变了（群里的消息被当成私聊回，是最容易出的事故）。
        var wrongKind = post("/api/qq/reply", "{\"id\":\"task/short/msg-qq-555\","
            + "\"kind\":\"group\",\"target\":\"888\",\"message\":\"在的。\"}");
        assertEquals(400, wrongKind.status());
        assertTrue(sender.sent.isEmpty());
    }

    @Test void replySendsAndRemembersTheApprovedWording() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");

        var sent = post("/api/qq/reply", "{\"id\":\"task/short/msg-qq-555\","
            + "\"kind\":\"private\",\"target\":\"888\",\"message\":\"  在的。 \"}");
        assertEquals(200, sent.status());
        assertEquals(List.of("private:888|在的。"), sender.sent);
        assertTrue(sent.body().contains("\"receipt\":\"message_id=777\""), sent.body());
        assertTrue(sent.body().contains("；已记住本会话的回复示例"), sent.body());
        // 示例按「会话」记：同一场会话下次起草时借的就是这句的语气。
        assertEquals("在的。", exampleInStore("private:888"));
    }

    @Test void groupReplyGoesThroughTheGroupTool() throws Exception {
        seedMessage("556", "开会了", "GROUP", 60);
        bridge.answer(556, "group", "456");

        var sent = post("/api/qq/reply", "{\"id\":\"task/short/msg-qq-556\","
            + "\"kind\":\"group\",\"target\":\"456\",\"message\":\"我看看日程\"}");
        assertEquals(200, sent.status());
        assertEquals(List.of("group:456|我看看日程"), sender.sent);
    }

    /**
     * 内核否决的出站消息：这条路由一个字都发不出去，并把原因交给调用方。
     *
     * <p>这条路由直接调工具、不经过 {@code ActionLoop}，所以它必须自己问一次内核的门——
     * 插件里不该存在第二条没门的出站路（{@code QQCommand} 那三处也接上了同一道门）。
     */
    @Test void replyTheKernelRefusesNeverReachesTheSender() throws Exception {
        seedMessage("555", "在吗", "PRIVATE", 60);
        bridge.answer(555, "private", "888");
        context.guard((tool, arguments) -> "内核不许可这条出站消息");

        var refused = post("/api/qq/reply", "{\"id\":\"task/short/msg-qq-555\","
            + "\"kind\":\"private\",\"target\":\"888\",\"message\":\"在的。\"}");

        assertEquals(400, refused.status(), refused.body());
        assertTrue(refused.body().contains("内核不许可这条出站消息"), refused.body());
        assertTrue(sender.sent.isEmpty(), "内核否决之后一条都不许发出去：" + sender.sent);
    }

    // ── 只接该接的路由 ────────────────────────────────────────────────────────

    @Test void doesNotClaimPathsOrMethodsItDoesNotServe() throws Exception {
        assertEquals(false, extension.route("/api/qq/unknown", "POST", new byte[0], refuseReply()));
        assertEquals(false, extension.route("/api/ext/xuexitong/draft", "POST", new byte[0], refuseReply()));
        assertEquals(false, extension.route("/api/qq/draft", "GET", new byte[0], refuseReply()));
        assertEquals(false, extension.route(null, "POST", new byte[0], refuseReply()));
    }

    // ── 后台学措辞 ────────────────────────────────────────────────────────────

    @Test void backgroundWorkerDraftsForPrivateMessagesOnly() throws Exception {
        seedLearningMessage("555", "在吗", 60);
        bridge.answer(555, "private", "888");
        context.composer(input -> "在的。");

        extension.learnInBackground();
        assertEquals(1, context.composed().size());
        assertEquals("在的。", draftInStore("555"));
        // 草稿只写给私聊：桥说是群聊时一句都不该生成（群里语气和人选都不同，得由用户决定）。
        seedLearningMessage("556", "开会了", 30);
        bridge.answer(556, "group", "456");
        extension.learnInBackground();
        assertEquals(1, context.composed().size());
        assertEquals("", draftInStore("556"));
    }

    @Test void backgroundWorkerSkipsSilentlyWhenTheProcessHasNoModel() throws Exception {
        seedLearningMessage("555", "在吗", 60);
        bridge.answer(555, "private", "888");
        // 命令行进程：compose 抛 UnsupportedOperationException。
        assertDoesNotThrow(() -> extension.learnInBackground());
        assertTrue(context.loggedMessages().stream().anyMatch(line -> line.contains("没有可用模型")),
            "应该提示一次：" + context.loggedMessages());
        int logged = context.loggedMessages().size();
        assertDoesNotThrow(() -> extension.learnInBackground());
        assertEquals(logged, context.loggedMessages().size(), "同一条提示不该每分钟刷一遍");
    }

    // ── 真桥也能当桥用 ────────────────────────────────────────────────────────

    @Test void realOneBotSenderAnswersTheSameQuestionsAsTheFake() throws Exception {
        var napCat = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        napCat.createContext("/get_msg", exchange -> {
            try (exchange) {
                byte[] response = ("{\"status\":\"ok\",\"retcode\":0,\"data\":"
                    + "{\"message_id\":555,\"message_type\":\"private\",\"sender\":{\"user_id\":888}}}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        napCat.start();
        try {
            seedMessage("555", "在吗", "PRIVATE", 60);
            var oneBot = new OneBotSender("http://127.0.0.1:" + napCat.getAddress().getPort(), "test");
            // 生产路径就是这个形状：同一个 OneBotSender 既当发送器又当桥。
            // 用一份新的上下文，因为同一张注册表不允许同名工具注册两次（reply_private/reply_group）。
            // 存储 owner 仍然用这一个（数据目录只有一个，第二个 owner 正是要消灭的东西）。
            var ownContext = new TestContext(data.resolve("qq"), project, SCOPE).database(store);
            var wired = new QQExtension();
            wired.wire(ownContext, oneBot, oneBot);
            try {
                ownContext.composer(input -> "在的。");
                var target = post(wired, "/api/qq/target", "{\"id\":\"task/short/msg-qq-555\"}");
                assertEquals(200, target.status());
                assertTrue(target.body().contains("\"id\":\"888\""), target.body());
                assertTrue(target.body().contains("\"kind\":\"private\""), target.body());
            } finally {
                wired.close();
            }
        } finally {
            napCat.stop(0);
        }
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────

    private static final String SCOPE = "scope-qq";

    private record Response(int status, String type, String body) { }

    private Response post(String path, String json) throws Exception {
        return post(extension, path, json);
    }

    private static Response post(QQExtension extension, String path, String json) throws Exception {
        var captured = new Response[1];
        boolean handled = extension.route(path, "POST", json.getBytes(StandardCharsets.UTF_8),
            (status, type, body) -> captured[0] =
                new Response(status, type, body == null ? "" : new String(body, StandardCharsets.UTF_8)));
        assertTrue(handled, "插件应该接住 " + path);
        assertNotNull(captured[0], "接住了就得写响应：" + path);
        return captured[0];
    }

    /** 「不该写响应」的回调：路由没接住时用它，顺便断言插件没有偷偷答一句。 */
    private static life.spf.ext.Extension.RouteReply refuseReply() {
        return (status, type, body) -> {
            throw new AssertionError("不该接住这条请求");
        };
    }

    /** 假桥：只答「这条消息原本来自哪场会话」和一份私聊历史，不联网。 */
    private static final class FakeBridge implements QQBridge {
        private final Map<Long, OneBotSender.Destination> destinations = new LinkedHashMap<>();
        private final List<String> historyAsked = new ArrayList<>();
        private List<OneBotSender.Line> history = List.of();

        FakeBridge answer(long messageId, String kind, String id) {
            destinations.put(messageId, new OneBotSender.Destination(kind, id));
            return this;
        }

        @Override public OneBotSender.Destination destination(long messageId) {
            var found = destinations.get(messageId);
            if (found == null) throw new IllegalStateException("假桥没有这条消息：" + messageId);
            return found;
        }

        @Override public List<OneBotSender.Line> privateHistory(String peer) {
            historyAsked.add(peer);
            return history;
        }
    }

    /** 记下发了什么，不真的发。 */
    private static final class RecordingSender implements QQTools.Sender {
        private final List<String> sent = new ArrayList<>();

        @Override public String send(String target, String text, boolean group) {
            sent.add((group ? "group:" : "private:") + target + "|" + text);
            return "message_id=777";
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    // ── 库里的摆盘与读取 ──────────────────────────────────────────────────────

    private java.sql.Connection connect() throws Exception {
        return java.sql.DriverManager.getConnection(
            "jdbc:h2:file:" + data.toRealPath().resolve("memory"));
    }

    /**
     * 放一条 QQ 消息，并按本体的形状补上它的短任务。
     *
     * <p>为什么直接用 JDBC：{@code projectQQ} 只认「本项目里真的建过任务的」消息（内核用 revision 表记账），
     * 这个前提在插件里造不出来，只能照本体的表结构摆进去——和收件箱归内核这件事是一致的。
     */
    private void seedMessage(String messageId, String body, String kind, int secondsAgo) throws Exception {
        seedMessage(messageId, body, kind, secondsAgo, false);
    }

    /** 同上，另外补一条「正在学措辞」的长期任务：只有它才让后台线程愿意自动起草。 */
    private void seedLearningMessage(String messageId, String body, int secondsAgo) throws Exception {
        seedMessage(messageId, body, "PRIVATE", secondsAgo, true);
    }

    private void seedMessage(String messageId, String body, String kind, int secondsAgo, boolean learning)
            throws Exception {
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
            var at = Instant.now().minusSeconds(secondsAgo);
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
            if (!learning) return;
            // 学习任务要比来件更早创建：needsReplyDraft 只认「这个学习任务开始之后收到的」消息。
            // 同一个库里只留一条学习任务（它本来就是长期任务），所以用 WHERE NOT EXISTS 而不是直接插。
            try (var ins = db.prepareStatement(
                    "INSERT INTO revision(project,subject,version,body,origin,kind,created)"
                        + " SELECT ?,?,1,'active: 学怎么回私聊','agent','long',?"
                        + " WHERE NOT EXISTS(SELECT 1 FROM revision WHERE project=? AND subject=?)")) {
                ins.setString(1, SCOPE);
                ins.setString(2, MessageInbox.LEARN_SUBJECT);
                ins.setTimestamp(3, java.sql.Timestamp.from(at.minusSeconds(120)));
                ins.setString(4, SCOPE);
                ins.setString(5, MessageInbox.LEARN_SUBJECT);
                ins.executeUpdate();
            }
        }
    }

    private String draftInStore(String messageId) throws Exception {
        try (var store = new MessageInbox(data)) {
            return store.cachedDraft(SCOPE, messageId);
        }
    }

    private String exampleInStore(String peer) throws Exception {
        try (var store = new MessageInbox(data)) {
            return store.example(SCOPE, peer, null);
        }
    }
}
