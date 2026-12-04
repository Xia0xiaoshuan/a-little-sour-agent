package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.Usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 智能体草稿：先建、再发布。
 *
 * <p>这条是为修一个实测里暴露的问题——智能体排查问题时顺手建的临时档案，写进去就是正式记录，
 * 只能删不能撤回。现在新建一律是草稿，草稿能出现在配置页里，但派活时找不到它。
 */
class AgentDraftLifecycleTest {

    @TempDir Path root;

    private static final ChatModel ECHO = (model, messages, tools) ->
        new ChatReply("好", null, new Usage(1, 1), false);

    private ToolRegistry registry(LifeAgent agent) {
        var tools = new ToolRegistry();
        new TeamTools(() -> agent, new AgentStore(agent.memory()), "test-model").registerInto(tools);
        return tools;
    }

    private LifeAgent open(String name) throws Exception {
        Path project = root.resolve(name + "-project");
        java.nio.file.Files.createDirectories(project);
        return LifeAgent.open(root.resolve(name + "-data"), project, ECHO, "test-model",
            Gate.ALLOW_ALL, AgentLoop.Config.defaults(), Role.ASSISTANT);
    }

    @Test
    void 新建的智能体先是草稿且不能派活() throws Exception {
        try (var agent = open("p1")) {
            var tools = registry(agent);
            var manage = tools.find("agent_manage").orElseThrow();
            var run = tools.find("team_run").orElseThrow();

            String reply = manage.execute("""
                {"action":"save","id":"probe-test","name":"临时","purpose":"调试用","role":"researcher","workflows":"*"}
                """);
            assertTrue(reply.contains("草稿"), reply);

            var refusal = assertThrows(IllegalArgumentException.class, () -> run.execute("""
                {"tasks":[{"agent":"probe-test","instruction":"看看"}]}
                """));
            assertTrue(refusal.getMessage().contains("已启用"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("草稿"), refusal.getMessage());
        }
    }

    @Test
    void 发布之后就能派活() throws Exception {
        try (var agent = open("p2")) {
            var tools = registry(agent);
            var manage = tools.find("agent_manage").orElseThrow();

            manage.execute("""
                {"action":"save","id":"helper","name":"帮手","purpose":"干活","role":"researcher","workflows":"*"}
                """);
            String published = manage.execute("{\"action\":\"publish\",\"id\":\"helper\"}");
            assertTrue(published.contains("可以派活"), published);

            var store = new AgentStore(agent.memory());
            assertTrue(store.getPublished("helper").isPresent());
            assertFalse(store.get("helper").orElseThrow().draft());
        }
    }

    @Test
    void 丢弃草稿之后彻底消失而发布过的不许丢() throws Exception {
        try (var agent = open("p3")) {
            var tools = registry(agent);
            var manage = tools.find("agent_manage").orElseThrow();
            var store = new AgentStore(agent.memory());

            manage.execute("""
                {"action":"save","id":"tmp","name":"临时","purpose":"x","role":"researcher","workflows":"*"}
                """);
            assertTrue(store.get("tmp").isPresent());
            String discarded = manage.execute("{\"action\":\"discard\",\"id\":\"tmp\"}");
            assertTrue(discarded.contains("已丢弃"), discarded);
            assertTrue(store.get("tmp").isEmpty(), "草稿丢弃后不该留下任何记录");

            manage.execute("""
                {"action":"save","id":"keep","name":"正式","purpose":"x","role":"researcher","workflows":"*"}
                """);
            manage.execute("{\"action\":\"publish\",\"id\":\"keep\"}");
            assertThrows(IllegalArgumentException.class,
                () -> manage.execute("{\"action\":\"discard\",\"id\":\"keep\"}"));
            assertTrue(store.getPublished("keep").isPresent());
        }
    }

    @Test
    void 改一个已发布的智能体不会把它降级回草稿() throws Exception {
        try (var agent = open("p4")) {
            var tools = registry(agent);
            var manage = tools.find("agent_manage").orElseThrow();
            var store = new AgentStore(agent.memory());

            manage.execute("""
                {"action":"save","id":"live","name":"在用","purpose":"v1","role":"researcher","workflows":"*"}
                """);
            manage.execute("{\"action\":\"publish\",\"id\":\"live\"}");

            String edited = manage.execute("""
                {"action":"save","id":"live","name":"在用","purpose":"v2","role":"coder","workflows":""}
                """);
            assertTrue(edited.contains("已启用"), edited);
            var profile = store.getPublished("live").orElseThrow();
            assertEquals("v2", profile.purpose());
            assertEquals("coder", profile.roleId());
        }
    }

    @Test
    void 内置智能体天生是已发布的() throws Exception {
        try (var agent = open("p5")) {
            var store = new AgentStore(agent.memory());
            for (var profile : AgentProfile.builtins())
                assertFalse(profile.draft(), "内置的 " + profile.id() + " 不该是草稿");
            assertEquals(3, store.published().size());
        }
    }
}
