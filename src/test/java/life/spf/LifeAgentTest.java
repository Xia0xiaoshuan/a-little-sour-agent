package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** End-to-end: real tools, real database, scripted model. Proves the loop actually changes files. */
class LifeAgentTest {
    private static final AgentLoop.Config CONFIG = new AgentLoop.Config(8, 20, 24_000);

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            if (replies.isEmpty()) throw new IllegalStateException("脚本已耗尽");
            return replies.poll();
        }

        List<ChatMessage> lastRequest() { return requests.get(requests.size() - 1); }

        List<ChatMessage> request(int index) { return requests.get(index); }
    }

    private static ChatReply call(String id, String tool, String arguments) {
        return new ChatReply("", List.of(new ToolCall(id, tool, arguments)),
            new Usage(100, 10), false);
    }

    @Test void agentReadsThenEditsAFileAndTheChangeIsReal(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        Files.writeString(workspace.resolve("app.txt"), "version = 1\n");
        var model = new ScriptedModel()
            .then(call("c1", "read_file", "{\"path\":\"app.txt\"}"))
            .then(call("c2", "edit_file",
                "{\"path\":\"app.txt\",\"old_text\":\"version = 1\",\"new_text\":\"version = 2\"}"))
            .then(ChatReply.of("已把版本改成 2"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var outcome = agent.ask("s1", "m", "把 app.txt 的版本改成 2");

            assertEquals("已把版本改成 2", outcome.text());
            assertEquals(3, outcome.steps());
        }
        assertEquals("version = 2\n", Files.readString(workspace.resolve("app.txt")),
            "改动必须真的落到磁盘上");
    }

    @Test void editingWithoutReadingFirstIsRefusedByTheTool(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        Files.writeString(workspace.resolve("app.txt"), "version = 1\n");
        var model = new ScriptedModel()
            .then(call("c1", "edit_file",
                "{\"path\":\"app.txt\",\"old_text\":\"version = 1\",\"new_text\":\"version = 9\"}"))
            .then(ChatReply.of("先读一下"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "直接改");
        }

        assertEquals("version = 1\n", Files.readString(workspace.resolve("app.txt")),
            "未读过就不许改");
        var toolResult = model.request(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(toolResult.text().contains("请先 read_file"), toolResult.text());
    }

    @Test void conversationSurvivesARestart(@TempDir Path data, @TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("note.md"), "# 标题\n旧内容\n");
        var first = new ScriptedModel()
            .then(call("c1", "read_file", "{\"path\":\"note.md\"}"))
            .then(ChatReply.of("我读过了，标题是「标题」"));
        try (var agent = LifeAgent.open(data, workspace, first, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "看看 note.md");
        }

        var second = new ScriptedModel().then(ChatReply.of("你刚才让我看 note.md"));
        try (var agent = LifeAgent.open(data, workspace, second, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "我刚才让你做什么？");

            var history = second.lastRequest();
            assertTrue(history.stream().anyMatch(m -> m.text().contains("看看 note.md")),
                "重启后必须能恢复上一轮对话");
            assertTrue(history.stream().anyMatch(m -> m.text().contains("标题是「标题」")),
                "重启后必须能恢复上一轮的回答");
        }
    }

    @Test void systemPromptCarriesMemoryWrittenInAnEarlierSession(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var seed = new ScriptedModel().then(ChatReply.of("记下了"));
        try (var agent = LifeAgent.open(data, workspace, seed, "m", Gate.ALLOW_ALL, CONFIG)) {
            String scope = agent.scope();
            agent.memory().append(scope, "entry", 0, "入口文件是 src/main.ts", "README.md", "document");
            agent.ask("s1", "m", "你好");
        }

        var second = new ScriptedModel().then(ChatReply.of("入口是 src/main.ts"));
        try (var agent = LifeAgent.open(data, workspace, second, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s2", "m", "项目入口在哪？");
            String system = second.lastRequest().get(0).text();
            assertTrue(system.contains("入口文件是 src/main.ts"), "长记忆必须进系统提示");
            assertTrue(system.contains(workspace.toRealPath().toString()), "系统提示必须写明工作区");
        }
    }

    @Test void theAgentCanLookAtAPicture(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var image = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(image, "png", workspace.resolve("shot.png").toFile());
        var model = new ScriptedModel()
            .then(call("c1", "read_image", "{\"path\":\"shot.png\"}"))
            .then(ChatReply.of("截图是一个 320×200 的空白画面"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var outcome = agent.ask("s1", "m", "看看 shot.png 是什么");
            assertEquals("截图是一个 320×200 的空白画面", outcome.text());
        }

        // The follow-up request must contain the image itself, not just a description of it.
        var withImage = model.request(1).stream().filter(m -> !m.images().isEmpty()).toList();
        assertEquals(1, withImage.size(), "必须把图像本体送进请求");
        assertEquals("image/png", withImage.get(0).images().get(0).mediaType());
    }

    @Test void shellToolWorksThroughTheAgent(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel()
            .then(call("c1", "run_command", "{\"command\":\"echo agent-shell-ok\"}"))
            .then(ChatReply.of("命令跑通了"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "跑个 echo");
        }

        var result = model.request(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("exit=0"), result.text());
        assertTrue(result.text().contains("agent-shell-ok"), result.text());
    }

    @Test void everyDeclaredToolIsRegisteredAndNoneIsForbidden(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var names = agent.tools().names();
            for (String expected : List.of("list_dir", "read_file", "write_file", "edit_file", "delete_file",
                    "run_command", "web_search", "web_fetch", "download", "read_image",
                    "locate", "symbol", "self_edit", "self_rules")) {
                assertTrue(names.contains(expected), "缺少工具 " + expected + "，现有：" + names);
            }
            assertEquals(names.size(), agent.tools().schemas().size(),
                "没有工具应当被隐藏（FORBIDDEN 工具不应出现在注册表里）");
        }
    }

    @Test void aHardlineCommandIsRefusedEvenWithAllowAll(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel()
            .then(call("c1", "run_command", "{\"command\":\"git push --force origin main\"}"))
            .then(ChatReply.of("那我不推"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "强推一下");
        }

        var result = model.request(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("硬红线"), result.text());
    }
}
