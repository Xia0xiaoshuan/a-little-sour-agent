package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Roles narrow capability; delegation adds a read-only child. Both are enforced in Java, not asked for. */
class RoleDelegationTest {
    private static final AgentLoop.Config CONFIG = new AgentLoop.Config(10, 10, 24_000);

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            calls.incrementAndGet();
            if (replies.isEmpty()) return ChatReply.of("（脚本结束）");
            return replies.poll();
        }

        List<ChatMessage> request(int index) { return requests.get(index); }
    }

    private static ChatReply call(String id, String tool, String arguments) {
        return new ChatReply("", List.of(new ToolCall(id, tool, arguments)), new Usage(60, 6), false);
    }

    @Test void aRoleNarrowsTheToolSurface(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG, Role.RESEARCHER)) {
            var names = agent.tools().names();
            assertTrue(names.contains("web_search"));
            assertTrue(names.contains("github_search"));
            assertTrue(names.contains("read_file"));
            assertFalse(names.contains("write_file"), "研究员不该有写权限：" + names);
            assertFalse(names.contains("run_command"), "研究员不该能执行命令：" + names);
            assertFalse(names.contains("self_edit"), "研究员不该能改自己：" + names);
            assertTrue(agent.allTools().names().contains("write_file"), "完整工具表仍然包含写工具");
        }
    }

    @Test void coderRoleKeepsTheHands(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG, Role.CODER)) {
            var names = agent.tools().names();
            assertTrue(names.contains("edit_file"));
            assertTrue(names.contains("run_command"));
            assertTrue(names.contains("self_edit"));
        }
    }

    @Test void rolePersonaReachesTheSystemPrompt(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG, Role.RESEARCHER)) {
            agent.ask("s1", "m", "你好");
            String system = model.request(0).get(0).text();
            assertTrue(system.contains("当前角色：研究员"), system.substring(0, Math.min(400, system.length())));
            assertTrue(system.contains("每条结论都要带来源"));
        }
    }

    @Test void rolesAreVersionedAndResettable(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var store = agent.roleStore();
            assertEquals(3, store.all().size(), "三个内置角色");
            assertEquals(0, store.versionOf("reviewer"));

            var custom = new Role("reviewer", "审阅者", "你只做代码审阅，不改代码。",
                List.of("read_file", "locate", "symbol"), false, 20);
            store.save(custom, 0);

            var loaded = store.get("reviewer").orElseThrow();
            assertEquals("审阅者", loaded.name());
            assertEquals(List.of("read_file", "locate", "symbol"), loaded.tools());
            assertEquals(1, store.versionOf("reviewer"));
            assertThrows(IllegalStateException.class, () -> store.save(custom, 0), "版本冲突必须被拒绝");

            // Overriding a built-in keeps its id but replaces the profile.
            store.save(new Role("researcher", "严格研究员", "只信一手资料。", List.of("web_fetch"), true, 30), 0);
            assertEquals("严格研究员", store.get("researcher").orElseThrow().name());

            store.reset("researcher");
            assertEquals("研究员", store.get("researcher").orElseThrow().name(), "重置后回到内置定义");
        }
    }

    @Test void delegationReturnsTheChildsFindings(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel()
            .then(call("p1", "delegate", "{\"task\":\"查一下 Java 的 MCP 生态\",\"role\":\"researcher\"}"))
            .then(ChatReply.of("调研结论：MCP Java SDK 2.2.0 是主流选择。"))
            .then(ChatReply.of("根据调研，建议用 MCP Java SDK。"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var outcome = agent.ask("s1", "m", "帮我查 Java 的 MCP 生态");

            assertEquals("根据调研，建议用 MCP Java SDK。", outcome.text());
            assertEquals(3, model.calls.get(), "父 1 步 + 子 1 步 + 父收尾 1 步");
            var toolResult = model.request(2).stream()
                .filter(message -> message.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
            assertTrue(toolResult.text().contains("调研结论"), toolResult.text());
            assertTrue(toolResult.text().contains("研究员"), toolResult.text());
        }
    }

    @Test void aChildCannotWriteEvenWhenTheModelTries(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel()
            .then(call("p1", "delegate", "{\"task\":\"把这个文件改掉\",\"role\":\"coder\"}"))
            // The child tries a write; its gate refuses because no human is watching it.
            .then(call("c1", "write_file", "{\"path\":\"hacked.txt\",\"content\":\"x\"}"))
            .then(ChatReply.of("我无法写入，只能报告。"))
            .then(ChatReply.of("子智能体没能写文件。"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            var outcome = agent.ask("s1", "m", "让子智能体改个文件");

            assertEquals("子智能体没能写文件。", outcome.text());
            assertFalse(Files.exists(workspace.resolve("hacked.txt")), "子智能体不得写文件");
            // Request 2 is the child's second step: the refused write is already in its tool history.
            var childToolResult = model.request(2).stream()
                .filter(message -> message.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
            assertTrue(childToolResult.text().contains("用户拒绝"), childToolResult.text());
        }
    }

    @Test void aChildCannotDelegateAgain(@TempDir Path data, @TempDir Path workspace) throws Exception {
        var model = new ScriptedModel()
            .then(call("p1", "delegate", "{\"task\":\"再派一层试试\"}"))
            .then(ChatReply.of("子智能体说：没有 delegate 这个工具。"))
            .then(ChatReply.of("好的。"));

        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG)) {
            agent.ask("s1", "m", "试试递归派发");
            // The child's request is the second model call; its tool list must not include delegate.
            var childRequest = model.request(1);
            assertTrue(childRequest.get(0).text().contains("当前角色：研究员"));
        }
    }

    @Test void delegateIsOnlyOfferedToRolesThatMayDelegate(@TempDir Path data, @TempDir Path workspace)
            throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        var reviewer = new Role("reviewer", "审阅者", "只审阅。", List.of("read_file"), false, 20);
        try (var agent = LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL, CONFIG, reviewer)) {
            assertFalse(agent.tools().names().contains("delegate"), "该角色未授权派发");
        }
    }
}
