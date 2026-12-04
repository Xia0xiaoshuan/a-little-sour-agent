package life.spf.plugins.qq;

import life.spf.LifeAgent;
import life.spf.Role;
import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.agent.ToolSpec;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QQExtensionIT {
    @TempDir Path root;

    @Test
    void installedJarReadsOnlyPendingQQMessages() throws Exception {
        var data = root.resolve("data");
        var project = Files.createDirectory(root.resolve("project"));
        var workflows = Files.createDirectory(project.resolve("workflows"));
        Files.copy(Path.of("../../workflows/qq-recent-digest.json"), workflows.resolve("qq-recent-digest.json"));
        var jar = Path.of(System.getProperty("pluginJar"));
        var plugins = Files.createDirectories(project.resolve("extensions/lib"));
        var installed = plugins.resolve(jar.getFileName());

        try (var agent = open(data, project)) {
            assertTrue(agent.allTools().find("qq_recent").isEmpty());
        }
        Files.copy(jar, installed);
        try (var agent = open(data, project)) {
            var recent = agent.allTools().find("qq_recent").orElseThrow();
            assertEquals(ToolSpec.Risk.AUTO, recent.risk());
            assertTrue(recent.execute("{}").contains("qq listen"));

            var base = Instant.parse("2026-12-01T08:00:00Z");
            // 收件表归内核，这里直接写行：集成测试的类路径上**故意**没有插件自己的类
            // （failsafe 只放测试类，插件只能从 extensions/lib 的 jar 里来），所以不能借插件的存储类。
            seedInbox(data, base);

            var output = recent.execute("{\"limit\":10}");
            assertTrue(output.contains("[私聊] 老师：明天交作业 记得看要求"), output);
            assertTrue(output.contains("[群] 群主：开会了"), output);
            assertTrue(output.contains("不发消息"), output);
            assertFalse(output.contains("已经处理"), output);
            assertFalse(output.contains("wrong channel"), output);
            assertFalse(recent.execute("{\"private_only\":true}").contains("[群]"));
            assertTrue(recent.execute("{\"limit\":0}").contains("最近 1 条"));
            // 回复工具挂不挂载看环境里有没有 LIFETWIN_QQ_TOKEN（第 4 步起由 start 自己决定）：
            // 有桥才注册 reply_private/reply_group，没有就安静跳过——不是「插件不支持回复」。
            boolean tokenMissing = System.getenv("LIFETWIN_QQ_TOKEN") == null
                || System.getenv("LIFETWIN_QQ_TOKEN").isBlank();
            assertEquals(tokenMissing, agent.allTools().find("reply_group").isEmpty(),
                "有 token 时回复工具该在，没 token 时该安静地不在");
            assertEquals(tokenMissing, agent.allTools().find("reply_private").isEmpty());
            // 命令与路由归插件：这里只确认「没接住别的命令」这类判断不会把内置命令吃掉。
            var extension = agent.extensions().getFirst();
            assertFalse(extension.command(new String[] {"help"}), "help 是内置命令，插件不该抢");
            assertFalse(extension.command(new String[] {"qq"}), "只有 qq 两个字时没有子命令可执行");
            var listing = agent.allTools().find("workflow_list").orElseThrow().execute("{}");
            assertTrue(listing.contains("qq-recent-digest"), listing);
            assertFalse(listing.contains("❌"), listing);
        }
        Files.delete(installed);
        try (var agent = open(data, project)) {
            assertTrue(agent.allTools().find("qq_recent").isEmpty());
        }
    }

    /**
     * 往内核的收件表里放三条 QQ 消息、一条别的渠道的消息，并把第三条标成已处理。
     *
     * <p>直接用 JDBC 是有意的：这个测试要证明「jar 装上去之后，插件读到的是内核收件箱里的东西」，
     * 所以数据必须从插件够不着的地方写进去。
     *
     * <p>两个位置都写，是因为这一步把收件表的根目录定成了「上下文拿到的数据根」，
     * 而本地仓库里还躺着上一版内核（它会多往上跳一层）。等第 4 步重新构建内核、两种解析一致之后，
     * 这里应删掉多余的那份。
     */
    private static void seedInbox(Path data, Instant base) throws Exception {
        var roots = new java.util.LinkedHashSet<Path>();
        roots.add(data);
        if (data.getParent() != null) roots.add(data.getParent());
        for (var root : roots) seedInboxAt(root, base);
    }

    private static void seedInboxAt(Path root, Instant base) throws Exception {
        Files.createDirectories(root);
        var database = "jdbc:h2:file:" + root.toRealPath().resolve("memory");
        try (var db = java.sql.DriverManager.getConnection(database)) {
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
            }
            insert(db, "other", "1", "someone", "wrong channel", base, "PRIVATE", "DIRECT");
            insert(db, "qq", "1", "老师", "明天交作业\n记得看要求", base, "PRIVATE", "DIRECT");
            insert(db, "qq", "2", "群主", "开会了", base.plusSeconds(60), "GROUP", "ALL");
            insert(db, "qq", "3", "同学", "已经处理", base.plusSeconds(120), "PRIVATE", "DIRECT");
            try (var sql = db.prepareStatement("UPDATE inbound_message SET status='handled' WHERE channel='qq' AND msg_id='3'")) {
                sql.executeUpdate();
            }
        }
    }

    private static void insert(java.sql.Connection db, String channel, String id, String sender, String body,
                               Instant received, String kind, String mention) throws Exception {
        try (var sql = db.prepareStatement(
                "INSERT INTO inbound_message(channel,msg_id,sender,body,received,status,kind,dnd,mention) VALUES(?,?,?,?,?,'pending',?,FALSE,?)")) {
            sql.setString(1, channel); sql.setString(2, id); sql.setString(3, sender); sql.setString(4, body);
            sql.setTimestamp(5, java.sql.Timestamp.from(received));
            sql.setString(6, kind); sql.setString(7, mention);
            sql.executeUpdate();
        }
    }

    private static LifeAgent open(Path data, Path project) throws Exception {
        ChatModel model = (id, messages, tools) -> new ChatReply("好", null, new Usage(1, 1), false);
        return LifeAgent.open(data, project, model, "test-model", Gate.ALLOW_ALL,
            AgentLoop.Config.defaults(), Role.ASSISTANT);
    }
}
