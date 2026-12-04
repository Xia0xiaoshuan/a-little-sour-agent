package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.Usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 加装也要留后路：每次覆盖都自动备份，出问题能一键退回去。
 *
 * <p>这条和"本体只读"是一对。本体改不了所以不会变砖；加装区能改，所以必须能回退。
 * 两者加起来才敢让它自己动东西。
 */
class WorkflowVersionTest {

    @TempDir Path root;

    private static final ChatModel ECHO = (model, messages, tools) ->
        new ChatReply("好", null, new Usage(1, 1), false);

    private record Fixture(LifeAgent agent, ToolRegistry tools) implements AutoCloseable {
        @Override public void close() { try { agent.close(); } catch (Exception ignored) { } }
    }

    private Fixture open(String name) throws Exception {
        Path project = root.resolve(name);
        Files.createDirectories(project.resolve("workflows"));
        var agent = LifeAgent.open(root.resolve(name + "-data"), project, ECHO, "test-model",
            Gate.ALLOW_ALL, AgentLoop.Config.defaults(), Role.ASSISTANT);
        return new Fixture(agent, agent.allTools());
    }

    private static String v(String description) {
        return """
            {"name":"brief","description":"%s","overwrite":true,
             "steps":[{"tool":"list_dir","arguments":"{}","rationale":"看看"}]}
            """.formatted(description);
    }

    @Test
    void 覆盖之后能看到历史并能回退() throws Exception {
        try (var f = open("p1")) {
            var create = f.tools().find("workflow_create").orElseThrow();
            create.execute(v("v1"));
            create.execute(v("v2"));
            create.execute(v("v3"));

            String listing = f.tools().find("workflow_versions").orElseThrow()
                .execute("{\"name\":\"brief\"}");
            assertTrue(listing.contains("brief"), listing);
            assertTrue(listing.contains("时间"), listing);

            String rolled = f.tools().find("workflow_rollback").orElseThrow()
                .execute("{\"name\":\"brief\"}");
            assertTrue(rolled.contains("已把工作流"), rolled);

            String now = Files.readString(root.resolve("p1/workflows/brief.json"));
            assertFalse(now.contains("v3"), "应当退回到上一个版本：" + now);
            assertTrue(now.contains("v2") || now.contains("v1"), now);
        }
    }

    @Test
    void 回退本身也会先备份所以可以再退回来() throws Exception {
        try (var f = open("p2")) {
            var create = f.tools().find("workflow_create").orElseThrow();
            var rollback = f.tools().find("workflow_rollback").orElseThrow();
            create.execute(v("first"));
            create.execute(v("second"));

            rollback.execute("{\"name\":\"brief\"}");
            String afterFirstRollback = Files.readString(root.resolve("p2/workflows/brief.json"));
            assertTrue(afterFirstRollback.contains("first"), afterFirstRollback);

            // 再回退一次：这一次的"上一版"是刚才被备份下来的 second
            rollback.execute("{\"name\":\"brief\"}");
            String afterSecond = Files.readString(root.resolve("p2/workflows/brief.json"));
            assertTrue(afterSecond.contains("second"), afterSecond);
        }
    }

    @Test
    void 指定时间戳可以退到更早的版本() throws Exception {
        try (var f = open("p3")) {
            var create = f.tools().find("workflow_create").orElseThrow();
            create.execute(v("v1"));
            create.execute(v("v2"));
            create.execute(v("v3"));

            String listing = f.tools().find("workflow_versions").orElseThrow()
                .execute("{\"name\":\"brief\"}");
            // 备份文件名形如 brief.<stamp>.json，取最早的那个时间戳
            var stamps = new java.util.ArrayList<String>();
            for (var line : listing.split("\n")) {
                int at = line.indexOf("时间 ");
                if (at < 0) continue;
                String rest = line.substring(at + 3).trim();
                int space = rest.indexOf(' ');
                stamps.add(space < 0 ? rest : rest.substring(0, space));
            }
            assertTrue(stamps.size() >= 2, listing);
            String oldest = stamps.get(stamps.size() - 1);

            String rolled = f.tools().find("workflow_rollback").orElseThrow()
                .execute("{\"name\":\"brief\",\"stamp\":\"" + oldest + "\"}");
            assertTrue(rolled.contains("已把工作流"), rolled);
            assertTrue(Files.readString(root.resolve("p3/workflows/brief.json")).contains("v1"));
        }
    }

    @Test
    void 没有备份时回退给出可执行的原因() throws Exception {
        try (var f = open("p4")) {
            var failure = assertThrows(Exception.class,
                () -> f.tools().find("workflow_rollback").orElseThrow()
                    .execute("{\"name\":\"never-existed\"}"));
            assertTrue(failure.getMessage().contains("没有可回退的备份"), failure.getMessage());

            var listing = f.tools().find("workflow_versions").orElseThrow()
                .execute("{\"name\":\"never-existed\"}");
            assertTrue(listing.contains("还没有备份"), listing);
        }
    }

    @Test
    void 备份放在加装区里符合只许写加装区的规则() throws Exception {
        try (var f = open("p5")) {
            f.tools().find("workflow_create").orElseThrow().execute(v("v1"));
            f.tools().find("workflow_create").orElseThrow().execute(v("v2"));
            assertTrue(Files.isDirectory(root.resolve("p5/extensions/.versions/workflows")),
                "备份目录应当在加装区里");
            assertNull(life.spf.selfdev.SelfGuard.blockReason("extensions/.versions/workflows/brief.1.json"));
        }
    }
}
