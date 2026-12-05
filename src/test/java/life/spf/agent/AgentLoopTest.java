package life.spf.agent;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {
    @TempDir Path spill;

    /** Replays a scripted list of replies and records what the loop actually sent. */
    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();
        final List<Integer> toolCounts = new ArrayList<>();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            toolCounts.add(tools.size());
            if (replies.isEmpty()) throw new IllegalStateException("模型脚本已耗尽");
            return replies.poll();
        }

        List<ChatMessage> lastRequest() { return requests.get(requests.size() - 1); }
    }

    private static ChatReply calls(ToolCall... toolCalls) {
        return new ChatReply("", List.of(toolCalls), new Usage(120, 20), false);
    }

    private static ToolSpec autoTool(String name, ToolSpec.Handler handler) {
        return ToolSpec.of(name).description(name + " 工具").risk(ToolSpec.Risk.AUTO).handler(handler).build();
    }

    private static ToolSpec confirmTool(String name, ToolSpec.Handler handler) {
        return ToolSpec.of(name).description(name + " 工具").risk(ToolSpec.Risk.CONFIRM).handler(handler).build();
    }

    private AgentLoop loop(ChatModel model, ToolRegistry tools, Gate.Confirmer confirmer, AgentLoop.Config config)
            throws Exception {
        return new AgentLoop(model, tools, new Gate(confirmer), Transcript.inMemory(),
            ContextEngine.of("测试用系统提示"), config, spill);
    }

    @Test void everyReceiptPrecedesPicturesInAMixedBatch() throws Exception {
        var model = new ScriptedModel().then(calls(new ToolCall("a","picture","{}"),
            new ToolCall("b","echo","{}"), new ToolCall("c","picture","{}")))
            .then(new ChatReply("完成", null, Usage.NONE, false));
        var image = new ChatMessage.Image("image/png",new byte[]{1});
        var tools = new ToolRegistry().add(ToolSpec.of("picture").description("image")
            .risk(ToolSpec.Risk.AUTO).imageHandler(args -> ToolResult.of("picture",image)).build())
            .add(autoTool("echo", args -> "ok"));
        loop(model, tools, Gate.DENY_ALL, AgentLoop.Config.defaults()).run("mixed","model","检查");
        var batch = model.lastRequest();
        assertEquals(List.of("a","b","c"),batch.subList(3,6).stream().map(ChatMessage::toolCallId).toList());
        assertEquals(2,batch.subList(6,8).stream().filter(m -> !m.images().isEmpty()).count());
    }

    @Test void runsToolsAcrossStepsThenAnswers() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "echo", "{\"text\":\"ping\"}")))
            .then(new ChatReply("已完成", null, new Usage(200, 30), false));
        var sawArguments = new ArrayList<String>();
        var tools = new ToolRegistry().add(autoTool("echo", arguments -> {
            sawArguments.add(arguments);
            return "pong";
        }));
        var transcript = new Transcript.MemoryTranscript();
        var loop = new AgentLoop(model, tools, new Gate(Gate.DENY_ALL), transcript,
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);

        var outcome = loop.run("s1", "deepseek-v4-pro", "请 ping 一下");

        assertEquals("已完成", outcome.text());
        assertEquals(2, outcome.steps());
        assertFalse(outcome.exhausted());
        assertEquals(List.of("{\"text\":\"ping\"}"), sawArguments);

        // The second request must carry the assistant tool call and its matching result.
        var second = model.requests.get(1);
        assertTrue(second.stream().anyMatch(m -> m.role() == ChatMessage.Role.ASSISTANT && !m.toolCalls().isEmpty()));
        var toolResult = second.stream().filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertEquals("c1", toolResult.toolCallId());
        assertEquals("pong", toolResult.text());

        // user, assistant(tool call), tool(pong), assistant(answer)
        assertEquals(4, transcript.all().size());
        assertEquals(ChatMessage.Role.USER, transcript.all().get(0).role());
        assertEquals(ChatMessage.Role.TOOL, transcript.all().get(2).role());
    }

    @Test void unknownToolBecomesAResultInsteadOfEndingTheTurn() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "no-such-tool", "{}")))
            .then(ChatReply.of("改用别的办法"));
        var loop = loop(model, new ToolRegistry(), Gate.ALLOW_ALL, AgentLoop.Config.defaults());

        var outcome = loop.run("s1", "m", "试试");

        assertEquals("改用别的办法", outcome.text());
        var result = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("不存在工具"), result.text());
        assertEquals("c1", result.toolCallId());
    }

    @Test void hardlineFloorRefusesEvenWhenTheConfirmerWouldAllow() throws Exception {
        var approvals = new AtomicInteger();
        var executed = new AtomicInteger();
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "run_command", "{\"command\":\"git push --force origin main\"}")))
            .then(ChatReply.of("好的，不推"));
        var tools = new ToolRegistry().add(confirmTool("run_command", arguments -> {
            executed.incrementAndGet();
            return "should not happen";
        }));
        var loop = loop(model, tools, (tool, arguments, reason) -> {
            approvals.incrementAndGet();
            return true;
        }, AgentLoop.Config.defaults());

        loop.run("s1", "m", "强推");

        assertEquals(0, executed.get(), "硬红线必须在确认之前拦截");
        assertEquals(0, approvals.get(), "硬红线不应向用户提问");
        var result = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("已拒绝执行"), result.text());
        assertTrue(result.text().contains("硬红线"), result.text());
    }

    @Test void userRefusalIsReportedBackToTheModel() throws Exception {
        var executed = new AtomicInteger();
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "write_file", "{\"path\":\"a.txt\"}")))
            .then(ChatReply.of("那我不写"));
        var tools = new ToolRegistry().add(confirmTool("write_file", arguments -> {
            executed.incrementAndGet();
            return "written";
        }));
        var loop = loop(model, tools, Gate.DENY_ALL, AgentLoop.Config.defaults());

        loop.run("s1", "m", "写个文件");

        assertEquals(0, executed.get());
        var result = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("用户拒绝"), result.text());
    }

    @Test void exhaustingTheStepBudgetAsksForAToollessSummary() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "echo", "{}")))
            .then(calls(new ToolCall("c2", "echo", "{}")))
            .then(ChatReply.of("做了两次 echo，没有别的进展"));
        var tools = new ToolRegistry().add(autoTool("echo", arguments -> "ok"));
        var loop = loop(model, tools, Gate.ALLOW_ALL, new AgentLoop.Config(2, 40, 24_000));

        var outcome = loop.run("s1", "m", "一直调用");

        assertTrue(outcome.exhausted());
        assertEquals(3, model.requests.size());
        assertEquals(0, model.toolCounts.get(2), "收尾请求不得再带工具");
        assertTrue(outcome.text().contains("两次 echo"));
    }

    @Test void oversizedToolOutputIsTruncatedAndSpilledToDisk() throws Exception {
        String big = "x".repeat(5000);
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "dump", "{}")))
            .then(ChatReply.of("看完了"));
        var tools = new ToolRegistry().add(autoTool("dump", arguments -> big));
        var loop = loop(model, tools, Gate.ALLOW_ALL, new AgentLoop.Config(40, 40, 600));

        loop.run("s1", "m", "dump");

        var result = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("结果已截断"), result.text());
        assertTrue(result.text().length() < big.length());
        try (var files = Files.list(spill)) {
            var spilled = files.toList();
            assertEquals(1, spilled.size());
            assertEquals(big, Files.readString(spilled.get(0)));
        }
    }

    @Test void toolFailureIsReportedInsteadOfThrown() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "boom", "{}")))
            .then(ChatReply.of("工具坏了"));
        var tools = new ToolRegistry().add(autoTool("boom", arguments -> {
            throw new java.io.IOException("磁盘满了");
        }));
        var loop = loop(model, tools, Gate.ALLOW_ALL, AgentLoop.Config.defaults());

        var outcome = loop.run("s1", "m", "跑一下");

        assertEquals("工具坏了", outcome.text());
        var result = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(result.text().contains("工具执行失败"), result.text());
        assertTrue(result.text().contains("磁盘满了"), result.text());
    }

    @Test void forbiddenToolsAreWithheldFromTheModel() throws Exception {
        var tools = new ToolRegistry()
            .add(autoTool("safe", arguments -> "ok"))
            .add(ToolSpec.of("danger").description("x").risk(ToolSpec.Risk.FORBIDDEN)
                .handler(arguments -> "never").build());
        assertEquals(List.of("safe"), tools.schemas().stream().map(ToolSchema::name).toList());
        assertEquals(Gate.Verdict.DENY, new Gate(Gate.ALLOW_ALL)
            .decide(tools.find("danger").orElseThrow(), "{}").verdict());
    }

    @Test void anOverflowingPromptIsCompactedAndRetriedOnce() throws Exception {
        var attempts = new AtomicInteger();
        ChatModel model = (id, messages, tools) -> {
            if (attempts.incrementAndGet() == 1)
                throw new IllegalStateException(
                    "DeepSeek HTTP 400：This model's maximum context length is 65536 tokens");
            return ChatReply.of("压缩后正常回答");
        };
        var history = new Transcript.MemoryTranscript();
        for (int i = 0; i < 30; i++) history.append("s1", List.of(ChatMessage.user("旧消息 " + i)));

        var shrinking = new ContextEngine() {
            @Override public String systemPrompt(String session) { return "sys"; }
            @Override public boolean shouldCompact(Usage lastUsage, List<ChatMessage> messages) { return false; }
            @Override public List<ChatMessage> compact(String session, List<ChatMessage> messages, Usage usage) {
                return List.of(messages.get(0), messages.get(messages.size() - 1));
            }
        };
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL), history,
            shrinking, AgentLoop.Config.defaults(), spill);

        var outcome = loop.run("s1", "m", "现在的问题");

        assertEquals("压缩后正常回答", outcome.text());
        assertEquals(2, attempts.get(), "溢出后应压缩并只重试一次");
    }

    @Test void overflowWithoutCompressibleHistoryWritesCheckpointAndResumes() throws Exception {
        var attempts = new AtomicInteger();
        ChatModel model = (id, messages, tools) -> {
            if (attempts.incrementAndGet() == 1)
                throw new IllegalStateException("maximum context length exceeded");
            assertTrue(messages.getLast().text().contains("task-tail"));
            return ChatReply.of("continued");
        };
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL),
            Transcript.inMemory(), ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);
        String task = "x".repeat(12000) + "task-tail";
        assertEquals("continued", loop.run("same-session", "parent", task).text());
        try (var files = java.nio.file.Files.list(spill)) {
            var checkpoint = files.filter(path -> path.toString().endsWith(".md")).findFirst().orElseThrow();
            assertTrue(java.nio.file.Files.readString(checkpoint).contains(task));
        }
    }

    @Test void aNonOverflowFailureIsNotRetried() throws Exception {
        var attempts = new AtomicInteger();
        ChatModel model = (id, messages, tools) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("DeepSeek HTTP 401：invalid api key");
        };
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL),
            Transcript.inMemory(), ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);

        var failure = assertThrows(IllegalStateException.class, () -> loop.run("s1", "m", "问题"));
        assertTrue(failure.getMessage().contains("invalid api key"), failure.getMessage());
        assertEquals(1, attempts.get(), "非溢出错误不应重试");
    }

    @Test void forceWithLeaseIsConfirmNotForbidden() throws Exception {
        // 无保护的强推是硬红线；带租约的强推是有保护的替代，应当留给人来批准。
        var tool = ToolSpec.of("run_command").description("跑命令").risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> "ok").build();
        var gate = new Gate(Gate.DENY_ALL);

        assertEquals(Gate.Verdict.DENY,
            gate.decide(tool, "{\"command\":\"git push --force origin main\"}").verdict());
        assertEquals(Gate.Verdict.DENY,
            gate.decide(tool, "{\"command\":\"git push -f origin main\"}").verdict());
        assertEquals(Gate.Verdict.ASK,
            gate.decide(tool, "{\"command\":\"git push --force-with-lease origin main\"}").verdict(),
            "--force-with-lease 应当只要求确认，不该被硬红线禁死");
    }

    @Test void systemPromptAndHistoryArePrepended() throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好的"));
        var transcript = new Transcript.MemoryTranscript();
        transcript.append("s1", List.of(ChatMessage.user("早前的问题"),
            ChatMessage.assistant("早前的回答", null)));
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL), transcript,
            ContextEngine.of("我是 LifeTwin"), AgentLoop.Config.defaults(), spill);

        loop.run("s1", "m", "新问题");

        var request = model.lastRequest();
        assertEquals(ChatMessage.Role.SYSTEM, request.get(0).role());
        assertEquals("我是 LifeTwin", request.get(0).text());
        assertEquals(4, request.size(), "system + 两轮历史 + 新问题");
        assertEquals("新问题", request.get(3).text());
    }
}
