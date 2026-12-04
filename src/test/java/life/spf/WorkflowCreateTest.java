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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 按用户需求生成工作流：写完必须回读校验，坏的工作流一个字符都不许留在盘上。
 *
 * <p>一个写坏的 JSON 在界面上只会安静地消失，用户会以为"我明明让它加了"。
 * 所以这里的重点不是"能创建"，而是"创建失败时不留残骸、且说清楚为什么"。
 */
class WorkflowCreateTest {

    @TempDir Path root;

    private static final ChatModel ECHO = (model, messages, tools) ->
        new ChatReply("好", null, new Usage(1, 1), false);

    private record Fixture(LifeAgent agent, ToolRegistry tools) implements AutoCloseable {
        @Override public void close() { try { agent.close(); } catch (Exception ignored) { } }
    }

    /** 真正把智能体的整个工具集装起来，这样 workflow_create 里的工具校验才是真的。 */
    private Fixture open(String name) throws Exception {
        Path project = root.resolve(name);
        Files.createDirectories(project.resolve("workflows"));
        var agent = LifeAgent.open(root.resolve(name + "-data"), project, ECHO, "test-model",
            Gate.ALLOW_ALL, AgentLoop.Config.defaults(), Role.ASSISTANT);
        return new Fixture(agent, agent.allTools());
    }

    private static String create(ToolRegistry tools, String json) throws Exception {
        return tools.find("workflow_create").orElseThrow().execute(json);
    }

    @Test
    void 生成的工作流能落盘并通过回读校验() throws Exception {
        try (var f = open("p1")) {
            String reply = create(f.tools(), """
                {"name":"morning-brief","description":"每天开工前看一眼工作区有什么",
                 "steps":[
                   {"tool":"list_dir","arguments":"{\\"path\\":\\".\\"}","rationale":"先看有哪些文件"},
                   {"tool":"read_file","arguments":"{\\"path\\":\\"a.txt\\"}","rationale":"读当天的说明"}
                 ]}
                """);
            assertTrue(reply.contains("已创建并校验通过"), reply);
            Path file = root.resolve("p1/workflows/morning-brief.json");
            assertTrue(Files.exists(file), "文件应当存在");
            String body = Files.readString(file);
            assertTrue(body.contains("morning-brief"));
            assertTrue(body.contains("list_dir"));
            // 生成之后立刻能用：列表里能看到
            String listing = f.tools().find("workflow_list").orElseThrow().execute("{}");
            assertTrue(listing.contains("morning-brief"), listing);
            assertFalse(listing.contains("❌"), listing);
        }
    }

    @Test
    void 工具名不存在时拒绝并列出可用工具() throws Exception {
        try (var f = open("p2")) {
            var failure = assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"bad-tool","description":"x",
                 "steps":[{"tool":"no_such_tool","arguments":"{}","rationale":"试试"}]}
                """));
            assertTrue(failure.getMessage().contains("不存在"), failure.getMessage());
            assertTrue(failure.getMessage().contains("list_dir"), "要告诉它有哪些可用：" + failure.getMessage());
            assertFalse(Files.exists(root.resolve("p2/workflows/bad-tool.json")), "失败不能留残骸");
        }
    }

    @Test
    void 参数对不上时拒绝() throws Exception {
        try (var f = open("p3")) {
            var failure = assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"bad-args","description":"x",
                 "steps":[{"tool":"read_file","arguments":"{\\"wrong_field\\":\\"a\\"}","rationale":"试试"}]}
                """));
            assertTrue(failure.getMessage().contains("缺少必填参数"), failure.getMessage());
            assertTrue(failure.getMessage().contains("path"), "要指出缺哪个参数：" + failure.getMessage());
            assertFalse(Files.exists(root.resolve("p3/workflows/bad-args.json")));
        }
    }

    @Test
    void 角色不存在时拒绝并列出可用角色() throws Exception {
        try (var f = open("p4")) {
            var failure = assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"bad-role","description":"x","roles":"wizard",
                 "steps":[{"tool":"list_dir","arguments":"{}","rationale":"看看"}]}
                """));
            assertTrue(failure.getMessage().contains("没有角色"), failure.getMessage());
            assertTrue(failure.getMessage().contains("assistant"), failure.getMessage());
        }
    }

    @Test
    void 名字格式与必填项都被校验() throws Exception {
        try (var f = open("p5")) {
            assertTrue(assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"Morning Brief","description":"x",
                 "steps":[{"tool":"list_dir","arguments":"{}","rationale":"r"}]}
                """)).getMessage().contains("小写字母"));

            assertTrue(assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"no-desc","steps":[{"tool":"list_dir","arguments":"{}","rationale":"r"}]}
                """)).getMessage().contains("description"));

            assertTrue(assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"no-steps","description":"x","steps":[]}
                """)).getMessage().contains("非空数组"));

            assertTrue(assertThrows(Exception.class, () -> create(f.tools(), """
                {"name":"no-rationale","description":"x",
                 "steps":[{"tool":"list_dir","arguments":"{}"}]}
                """)).getMessage().contains("rationale"));
        }
    }

    @Test
    void 重名默认拒绝覆盖时把旧版本备份() throws Exception {
        try (var f = open("p6")) {
            String body = """
                {"name":"dup","description":"v1",
                 "steps":[{"tool":"list_dir","arguments":"{}","rationale":"r"}]}
                """;
            create(f.tools(), body);

            var failure = assertThrows(Exception.class, () -> create(f.tools(), body));
            assertTrue(failure.getMessage().contains("已经存在"), failure.getMessage());

            create(f.tools(), """
                {"name":"dup","description":"v2","overwrite":true,
                 "steps":[{"tool":"list_dir","arguments":"{}","rationale":"r2"}]}
                """);
            String written = Files.readString(root.resolve("p6/workflows/dup.json"));
            assertTrue(written.contains("v2"), written);

            Path history = root.resolve("p6/extensions/.versions/workflows");
            assertTrue(Files.isDirectory(history), "旧版本要被备份");
            try (var files = Files.list(history)) {
                var backups = files.toList();
                assertEquals(1, backups.size());
                assertTrue(Files.readString(backups.get(0)).contains("v1"), "备份应当是旧内容");
            }
        }
    }

    @Test
    void 生成的工作流可以直接执行() throws Exception {
        try (var f = open("p7")) {
            Files.writeString(root.resolve("p7/note.txt"), "hello");
            create(f.tools(), """
                {"name":"read-note","description":"读一下 note.txt","roles":"assistant",
                 "steps":[{"tool":"read_file","arguments":"{\\"path\\":\\"note.txt\\"}","rationale":"读它"}]}
                """);
            String run = f.tools().find("workflow_run").orElseThrow()
                .execute("{\"name\":\"read-note\"}");
            assertTrue(run.contains("hello"), run);
        }
    }

    @Test
    void 跑工作流本身不再要二次确认但每一步各自过门() throws Exception {
        try (var f = open("p8")) {
            // workflow_run 自身是只读风险：真正的闸门在它每一步的 gate.decide 里。
            // 原来设成 CONFIRM 等于同一个决定问两遍，实测里跑一个纯只读工作流也要先批一次。
            assertEquals(life.spf.agent.ToolSpec.Risk.AUTO,
                f.tools().find("workflow_run").orElseThrow().risk());

            Files.writeString(root.resolve("p8/note.txt"), "hello");
            create(f.tools(), """
                {"name":"writes","description":"会写文件","roles":"assistant",
                 "steps":[{"tool":"write_file",
                           "arguments":"{\\"path\\":\\"out.txt\\",\\"content\\":\\"x\\"}",
                           "rationale":"写一个文件"}]}
                """);

            // 用一个只会说"否"的确认器跑同一个工作流：写的那一步必须被拦下
            var lookup = f.tools();
            var denying = new WorkflowTools(root.resolve("p8"), lookup,
                new Gate((tool, arguments, reason) -> false), Role.ASSISTANT, List.of("*"), null);
            var only = new ToolRegistry();
            denying.registerInto(only);

            String run = only.find("workflow_run").orElseThrow().execute("{\"name\":\"writes\"}");
            assertTrue(run.contains("拒绝") || run.contains("⏹"), run);
            assertFalse(Files.exists(root.resolve("p8/out.txt")), "被拒绝的步骤不能真的写文件");
        }
    }
}
