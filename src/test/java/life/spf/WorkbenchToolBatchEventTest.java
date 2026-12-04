package life.spf;

import life.spf.model.ChatReply;
import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ToolCall;
import life.spf.model.ToolSchema;
import life.spf.model.Usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作台这一层只负责把 AgentLoop 的进度回调翻译成 NDJSON 事件。
 *
 * <p>这里要盯住的是「并发批次事件真的发出去了」——界面靠 {@code toolBatch} 这一条
 * 才能显示"正在并行执行 N 个只读工具"，而不是干等一个转圈。
 * 事件名一旦改动，前端读不到不会有任何报错，只会静默少一行提示，所以必须有测试守住。
 */
class WorkbenchToolBatchEventTest {

    @TempDir Path root;

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            if (replies.isEmpty()) throw new IllegalStateException("模型脚本已耗尽");
            return replies.poll();
        }
    }

    @Test
    void 并行只读批次会发出一条toolBatch事件() throws Exception {
        var model = new ScriptedModel()
            .then(new ChatReply("", List.of(
                new ToolCall("c1", "list_dir", "{\"path\":\".\",\"token\":\"unlisted-secret\"}"),
                new ToolCall("c2", "list_dir", "{}"),
                new ToolCall("c3", "list_dir", "{}")), new Usage(100, 10), false))
            .then(ChatReply.of("目录都看过了"));

        Path data = root.resolve("data");
        Path project = root.resolve("project");
        java.nio.file.Files.createDirectories(project);

        var events = new ArrayList<Map<String, Object>>();
        try (var runtime = new LifeTwinRuntime(data);
             var agent = new WorkbenchAgent(data, project, model, "test-model", runtime)) {
            var reply = agent.reply("test-model", "看看这三个目录", "s1", "assistant", events::add);
            assertEquals("目录都看过了", reply.answer());
        }

        var batch = events.stream().filter(e -> e.containsKey("toolBatch")).toList();
        assertEquals(1, batch.size(), "应当只有一条批次事件，实际事件：" + events);
        assertEquals(3, batch.get(0).get("toolBatch"));

        var tools = events.stream().filter(e -> e.containsKey("tool")).toList();
        assertEquals(3, tools.size(), "三个调用各自要有一条 tool 事件");

        var phases = events.stream().map(e -> e.get("phaseProgress"))
            .filter(Map.class::isInstance).map(Map.class::cast).toList();
        assertEquals(2, phases.size());
        assertEquals("查看目录", phases.getFirst().get("label"));
        assertEquals("running", phases.getFirst().get("status"));
        assertEquals("succeeded", phases.getLast().get("status"));

        var progress = events.stream().map(e -> e.get("toolProgress"))
            .filter(Map.class::isInstance).map(Map.class::cast).toList();
        assertEquals(9, progress.size());
        assertEquals(".", progress.getFirst().get("target"));
        assertTrue(progress.stream().allMatch(event -> phases.getFirst().get("id").equals(event.get("phaseId"))));
        assertFalse(progress.toString().contains("unlisted-secret"));
    }

    @Test
    void 串行批次不会发toolBatch事件() throws Exception {
        var model = new ScriptedModel()
            .then(new ChatReply("", List.of(new ToolCall("c1", "list_dir", "{}")),
                new Usage(100, 10), false))
            .then(ChatReply.of("看过了"));

        Path data = root.resolve("data2");
        Path project = root.resolve("project2");
        java.nio.file.Files.createDirectories(project);

        var events = new ArrayList<Map<String, Object>>();
        try (var runtime = new LifeTwinRuntime(data);
             var agent = new WorkbenchAgent(data, project, model, "test-model", runtime)) {
            agent.reply("test-model", "看一个目录", "s1", "assistant", events::add);
        }

        assertTrue(events.stream().noneMatch(e -> e.containsKey("toolBatch")),
            "单个调用不该说是并行，实际事件：" + events);
        assertEquals(1, events.stream().filter(e -> e.containsKey("tool")).count());
    }

    @Test
    void 计划会原样转发到事件流供界面渲染() throws Exception {
        var model = new ScriptedModel()
            .then(new ChatReply("", List.of(new ToolCall("c1", "plan_update", """
                {"steps":[{"title":"看清截图里的报错","status":"done"},
                          {"title":"改成隐去并补测试","status":"in_progress"}],"note":"先复现再动代码"}
                """)), new Usage(100, 10), false))
            .then(ChatReply.of("计划已列出"));
        Path project = root.resolve("project3");
        java.nio.file.Files.createDirectories(project);

        var events = new ArrayList<Map<String, Object>>();
        try (var runtime = new LifeTwinRuntime(root.resolve("data3"));
             var agent = new WorkbenchAgent(root.resolve("data3"), project, model, "test-model", runtime)) {
            agent.reply("test-model", "这个报错怎么办", "s1", "assistant", events::add);
        }

        var plans = events.stream().map(e -> e.get("plan"))
            .filter(Map.class::isInstance).map(Map.class::cast).toList();
        assertEquals(1, plans.size(), "计划应当转发出去了，实际事件：" + events);
        @SuppressWarnings("unchecked")
        var steps = (java.util.List<Map<String, Object>>) plans.get(0).get("steps");
        assertEquals(2, steps.size());
        assertEquals("看清截图里的报错", steps.get(0).get("title"));
        assertEquals("in_progress", steps.get(1).get("status"));
    }
}
