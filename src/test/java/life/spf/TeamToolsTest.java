package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 一队智能体并行干活，每个带自己的角色、自己的工作流、自己的写权限。 */
class TeamToolsTest {
    @TempDir Path data;
    @TempDir Path workspace;

    /** 按请求内容回答，所以并行顺序不影响断言。 */
    private static final class EchoModel implements ChatModel {
        final AtomicInteger calls = new AtomicInteger();
        final Set<String> seenRoles = ConcurrentHashMap.newKeySet();

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            calls.incrementAndGet();
            String system = messages.getFirst().text();
            String user = messages.getLast().text();
            int marker = system.indexOf("当前角色：");
            if (marker >= 0) seenRoles.add(system.substring(marker + 5, Math.min(marker + 12, system.length())));
            String head = user.replaceAll("\\s+", " ").strip();
            return ChatReply.of("结论：" + head.substring(0, Math.min(30, head.length())));
        }
    }

    private LifeAgent agent(ChatModel model) throws Exception {
        return LifeAgent.open(data, workspace, model, "m", Gate.ALLOW_ALL);
    }

    private ToolRegistry teamRegistry(LifeAgent agent) throws Exception {
        var registry = new ToolRegistry();
        new TeamTools(() -> agent, new AgentStore(agent.memory()), "m").registerInto(registry);
        return registry;
    }

    @Test void customAgentProfilesPersistAndOverrideBuiltins() throws Exception {
        try (var agent = agent(new EchoModel())) {
            var store = new AgentStore(agent.memory());
            assertEquals(3, store.all().size(), "三个内置智能体");

            store.save(new AgentProfile("git-scout", "GitHub 哨兵",
                "只查 GitHub 上的 Java 项目", "researcher", List.of("inspect")), 0);
            var loaded = store.get("git-scout").orElseThrow();
            assertEquals("GitHub 哨兵", loaded.name());
            assertEquals(List.of("inspect"), loaded.workflows());
            assertTrue(loaded.allowsWorkflow("inspect"));
            assertFalse(loaded.allowsWorkflow("other"), "未绑定的工作流不可用");
            assertFalse(loaded.readOnly(), "默认不强制只读");

            store.save(new AgentProfile("scout", "我的哨兵", "自定义", "researcher", List.of()), 0);
            assertEquals("我的哨兵", store.get("scout").orElseThrow().name(), "覆盖内置");
            store.reset("scout");
            assertEquals("哨兵", store.get("scout").orElseThrow().name(), "重置回内置");
        }
    }

    @Test void aTeamRunsMembersInParallelAndAggregates() throws Exception {
        var model = new EchoModel();
        try (var agent = agent(model)) {
            var run = teamRegistry(agent).find("team_run").orElseThrow();
            assertEquals(ToolSpec.Risk.CONFIRM, run.risk(), "派团队必须是一次明确授权");

            String report = run.execute("""
                {"tasks":[
                  {"agent":"scout","instruction":"查一下 GitHub 上 Java 的 MCP 实现"},
                  {"agent":"reviewer","instruction":"挑一下这个设计的毛病"}]}
                """);

            assertTrue(report.contains("2/2 成功"), report);
            assertTrue(report.contains("哨兵"), report);
            assertTrue(report.contains("审阅者"), report);
            assertTrue(report.contains("结论："), report);
            assertEquals(2, model.calls.get(), "两个成员各一次模型调用");
        }
    }

    @Test void membersUseTheirOwnRoleNotTheParents() throws Exception {
        var model = new EchoModel();
        try (var agent = agent(model)) {
            teamRegistry(agent).find("team_run").orElseThrow().execute("""
                {"tasks":[{"agent":"scout","instruction":"查外部资料"}]}
                """);

            // 父是 assistant；成员 scout 的角色是 researcher，系统提示必须写成员自己的角色。
            assertTrue(model.seenRoles.stream().anyMatch(role -> role.startsWith("研究员")),
                "成员必须用自己的角色：" + model.seenRoles);
        }
    }

    @Test void unknownAgentsAndOversizedTeamsAreRejected() throws Exception {
        try (var agent = agent(new EchoModel())) {
            var run = teamRegistry(agent).find("team_run").orElseThrow();

            var unknown = assertThrows(IllegalArgumentException.class,
                () -> run.execute("{\"tasks\":[{\"agent\":\"nobody\",\"instruction\":\"x\"}]}"));
            assertTrue(unknown.getMessage().contains("没有这些已启用的智能体"), unknown.getMessage());

            assertThrows(IllegalArgumentException.class, () -> run.execute("{\"tasks\":[]}"));
            var tooMany = assertThrows(IllegalArgumentException.class, () -> run.execute(
                "{\"tasks\":[" + String.join(",", java.util.Collections.nCopies(7,
                    "{\"agent\":\"scout\",\"instruction\":\"x\"}")) + "]}"));
            assertTrue(tooMany.getMessage().contains("最多派"), tooMany.getMessage());
        }
    }

    @Test void agentListShowsRoleWorkflowsAndReadOnly() throws Exception {
        try (var agent = agent(new EchoModel())) {
            String listing = teamRegistry(agent).find("agent_list").orElseThrow().execute("{}");

            assertTrue(listing.contains("scout"), listing);
            assertTrue(listing.contains("哨兵"), listing);
            assertTrue(listing.contains("researcher"), listing);
            assertTrue(listing.contains("全部（*）"), listing);
            assertTrue(listing.contains("只读：是"), listing);
        }
    }

    @Test void anEmptyWorkflowListMeansNoneNotAll() throws Exception {
        try (var agent = agent(new EchoModel())) {
            var store = new AgentStore(agent.memory());
            var none = new AgentProfile("plain", "素人", "不用任何工作流", "assistant", List.of());
            assertFalse(none.allWorkflows());
            assertFalse(none.allowsWorkflow("anything"), "空列表必须表示一个都不能用");
            store.save(none, 0);
            assertEquals(0, store.get("plain").orElseThrow().workflows().size());

            var all = new AgentProfile("omni", "全能", "全用", "assistant", List.of("*"));
            assertTrue(all.allWorkflows());
            assertTrue(all.allowsWorkflow("audit"));
        }
    }

    @Test void aReadOnlyMemberCannotWriteEvenWhenTheTeamWasApproved() throws Exception {
        var calls = new AtomicInteger();
        ChatModel writer = (model, messages, tools) -> {
            if (calls.getAndIncrement() == 0)
                return new ChatReply("", List.of(new ToolCall("c1", "write_file",
                    "{\"path\":\"x.txt\",\"content\":\"x\"}")), new Usage(20, 2), false);
            String last = messages.getLast().text();
            return ChatReply.of(last.contains("用户拒绝") ? "被拒绝了" : "写成功了");
        };
        try (var agent = LifeAgent.open(data, workspace, writer, "m", Gate.ALLOW_ALL)) {
            var store = new AgentStore(agent.memory());
            // coder 角色本身有写权限，readonly 必须把它按住——职责描述不算约束。
            store.save(new AgentProfile("scribe", "只读匠", "只读", "coder", List.of("*"), true), 0);

            try (var child = agent.spawn(store.get("scribe").orElseThrow(), Role.CODER, 6, Gate.ALLOW_ALL)) {
                var outcome = child.ask("ro-1", "m", "随便写个文件");
                assertEquals("被拒绝了", outcome.text(), "只读成员必须被 gate 拦住");
            }
            assertFalse(Files.exists(workspace.resolve("x.txt")), "只读成员不得写文件");
        }
    }

    @Test void aWritableMemberWithTheSameRoleCanWrite() throws Exception {
        var calls = new AtomicInteger();
        ChatModel writer = (model, messages, tools) -> {
            if (calls.getAndIncrement() == 0)
                return new ChatReply("", List.of(new ToolCall("c1", "write_file",
                    "{\"path\":\"y.txt\",\"content\":\"y\"}")), new Usage(20, 2), false);
            return ChatReply.of("完成");
        };
        try (var agent = LifeAgent.open(data, workspace, writer, "m", Gate.ALLOW_ALL)) {
            var store = new AgentStore(agent.memory());
            store.save(new AgentProfile("hand", "工匠", "可写", "coder", List.of("*"), false), 0);

            try (var child = agent.spawn(store.get("hand").orElseThrow(), Role.CODER, 6, Gate.ALLOW_ALL)) {
                child.ask("rw-1", "m", "写个文件");
            }
            assertTrue(Files.exists(workspace.resolve("y.txt")), "非只读成员应当能写");
        }
    }

    @Test void aMembersWorkflowShortlistIsEnforced() throws Exception {
        Path dir = Files.createDirectories(workspace.resolve("workflows"));
        Files.writeString(dir.resolve("a.json"),
            "{\"name\":\"inspect\",\"steps\":[{\"tool\":\"read_file\",\"arguments\":\"x\",\"rationale\":\"r\"}]}");
        Files.writeString(dir.resolve("b.json"),
            "{\"name\":\"publish\",\"steps\":[{\"tool\":\"read_file\",\"arguments\":\"y\",\"rationale\":\"r\"}]}");

        try (var agent = agent(new EchoModel())) {
            var profile = new AgentProfile("narrow", "窄哨兵", "只做 inspect", "researcher", List.of("inspect"));
            try (var child = agent.spawn(profile, Role.RESEARCHER, 8, Gate.DENY_ALL)) {
                var registry = child.tools();
                assertTrue(registry.names().contains("workflow_run"));

                String listing = registry.find("workflow_list").orElseThrow().execute("{}");
                assertTrue(listing.contains("inspect"), listing);
                assertFalse(listing.contains("publish"), "未绑定的工作流不应出现在清单里：" + listing);

                var refused = assertThrows(IllegalArgumentException.class,
                    () -> registry.find("workflow_run").orElseThrow().execute("{\"name\":\"publish\"}"));
                assertTrue(refused.getMessage().contains("不在当前智能体的职责范围内"), refused.getMessage());
            }
        }
    }

    @Test void redefiningAnExistingAgentDoesNotNeedAReset() throws Exception {
        try (var agent = agent(new EchoModel())) {
            var manage = teamRegistry(agent).find("agent_manage").orElseThrow();

            manage.execute("""
                {"action":"save","id":"twin-helper","name":"初版","purpose":"v1","role":"researcher","workflows":"*"}
                """);
            // 同一 id 再存一次必须直接生效，而不是抛 Stale version。
            String second = manage.execute("""
                {"action":"save","id":"twin-helper","name":"二版","purpose":"v2","role":"coder","workflows":""}
                """);

            assertTrue(second.contains("二版"), second);
            var stored = new AgentStore(agent.memory()).get("twin-helper").orElseThrow();
            assertEquals("二版", stored.name());
            assertEquals("coder", stored.roleId());
            assertTrue(stored.workflows().isEmpty());
            assertEquals(2, new AgentStore(agent.memory()).versionOf("twin-helper"));
        }
    }

    @Test void agentManageCanDefineAndReset() throws Exception {
        try (var agent = agent(new EchoModel())) {
            var manage = teamRegistry(agent).find("agent_manage").orElseThrow();

            String created = manage.execute("""
                {"action":"save","id":"doc-reviewer","name":"文档审阅","purpose":"只挑文档毛病",
                 "role":"researcher","workflows":"inspect","readonly":true}
                """);
            assertTrue(created.contains("文档审阅"), created);
            assertTrue(created.contains("只读"), created);
            var stored = new AgentStore(agent.memory()).get("doc-reviewer").orElseThrow();
            assertTrue(stored.readOnly());
            assertEquals(List.of("inspect"), stored.workflows());

            assertTrue(manage.execute("{\"action\":\"reset\",\"id\":\"doc-reviewer\"}")
                .contains("恢复为内置"), "reset 应移除自定义定义");
            assertTrue(new AgentStore(agent.memory()).get("doc-reviewer").isEmpty());
        }
    }
}
