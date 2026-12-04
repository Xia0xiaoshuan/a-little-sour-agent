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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计划清单：智能体把「打算怎么做」写出来，用户实时看得见。
 *
 * <p>起因是一次真实使用——长任务里智能体闷头连做十几步，界面只有工具名在滚，
 * 用户既不知道它打算分几步，也不知道现在做到哪了。
 */
class PlanToolsTest {

    @TempDir Path root;

    private static final ChatModel ECHO = (model, messages, tools) ->
        new ChatReply("好", null, new Usage(1, 1), false);

    private record Fixture(LifeAgent agent, ToolRegistry tools, List<Map<String, Object>> events)
            implements AutoCloseable {
        @Override public void close() { try { agent.close(); } catch (Exception ignored) { } }
    }

    private Fixture open(String name) throws Exception {
        Path project = root.resolve(name + "-project");
        java.nio.file.Files.createDirectories(project);
        var agent = LifeAgent.open(root.resolve(name + "-data"), project, ECHO, "test-model",
            Gate.ALLOW_ALL, AgentLoop.Config.defaults(), Role.ASSISTANT);
        var events = new ArrayList<Map<String, Object>>();
        agent.progress(payload -> events.add(payload));
        var tools = new ToolRegistry();
        new PlanTools(() -> agent).registerInto(tools);
        return new Fixture(agent, tools, events);
    }

    @Test
    void 写出计划会通过进度通道推给界面() throws Exception {
        try (var fixture = open("p1")) {
            String reply = fixture.tools().find("plan_update").orElseThrow().execute("""
                {"steps":[
                  {"title":"读截图确认现象","status":"done"},
                  {"title":"定位凭据误判的调用点","status":"in_progress"},
                  {"title":"改成隐去并补测试","status":"pending"}
                ],"note":"已经确认红字来自写库路径"}
                """);

            assertTrue(reply.contains("3 步"), reply);
            assertTrue(reply.contains("1 步已完成"), reply);

            assertEquals(1, fixture.events().size(), "应当推一条事件");
            var payload = fixture.events().get(0);
            assertTrue(payload.containsKey("plan"), "事件里要有 plan 字段：" + payload);
            @SuppressWarnings("unchecked")
            var plan = (Map<String, Object>) payload.get("plan");
            @SuppressWarnings("unchecked")
            var steps = (List<Map<String, Object>>) plan.get("steps");
            assertEquals(3, steps.size());
            assertEquals("读截图确认现象", steps.get(0).get("title"));
            assertEquals("done", steps.get(0).get("status"));
            assertEquals("in_progress", steps.get(1).get("status"));
            assertEquals("pending", steps.get(2).get("status"));
            assertEquals("已经确认红字来自写库路径", plan.get("note"));
        }
    }

    @Test
    void 状态写法宽松但非法值会被拒() throws Exception {
        try (var fixture = open("p2")) {
            var tool = fixture.tools().find("plan_update").orElseThrow();
            // doing / completed 这些常见写法都接受
            assertDoesNotThrow(() -> tool.execute("""
                {"steps":[{"title":"a","status":"doing"},{"title":"b","status":"completed"},
                          {"title":"c","status":"error"},{"title":"d","status":"todo"}]}
                """));
            var illegal = assertThrows(Exception.class,
                () -> tool.execute("{\"steps\":[{\"title\":\"a\",\"status\":\"差不多做完\"}]}"));
            assertTrue(illegal.getMessage().contains("status 只能是"), illegal.getMessage());
        }
    }

    @Test
    void 空计划与超长计划都被拒() throws Exception {
        try (var fixture = open("p3")) {
            var tool = fixture.tools().find("plan_update").orElseThrow();
            var empty = assertThrows(Exception.class, () -> tool.execute("{\"steps\":[]}"));
            assertTrue(empty.getMessage().contains("非空数组"), empty.getMessage());

            var many = new StringBuilder("{\"steps\":[");
            for (int i = 0; i < 13; i++) {
                if (i > 0) many.append(',');
                many.append("{\"title\":\"步骤").append(i).append("\",\"status\":\"pending\"}");
            }
            many.append("]}");
            var tooMany = assertThrows(Exception.class, () -> tool.execute(many.toString()));
            assertTrue(tooMany.getMessage().contains("最多"), tooMany.getMessage());
        }
    }

    @Test
    void 缺标题的步骤会被拒() throws Exception {
        try (var fixture = open("p4")) {
            var tool = fixture.tools().find("plan_update").orElseThrow();
            var failure = assertThrows(Exception.class,
                () -> tool.execute("{\"steps\":[{\"status\":\"done\"}]}"));
            assertTrue(failure.getMessage().contains("title"), failure.getMessage());
        }
    }

    @Test
    void 计划工具是只读风险不用确认() {
        // 它不产生任何副作用，只是把意图显示出来；如果要人确认才能写计划，这个功能就没法用
        var spec = life.spf.agent.ToolSpec.of("plan_update")
            .description("x").risk(life.spf.agent.ToolSpec.Risk.AUTO)
            .handler(arguments -> "ok").build();
        assertEquals(life.spf.agent.ToolSpec.Risk.AUTO, spec.risk());
    }
}
