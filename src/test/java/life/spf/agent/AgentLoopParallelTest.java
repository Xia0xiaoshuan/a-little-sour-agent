package life.spf.agent;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 一批只读工具可以并发跑，但顺序、结果配对与风险语义都不能变。
 *
 * <p>并发只在一个很窄的条件里发生：整批调用都是 AUTO 风险，并且都通过了风险门的硬红线检查。
 * 这条规则的意义是——会改磁盘或执行命令的调用一定需要人确认，而人不会同时回答三张卡片，
 * 所以那种批次必须保持串行。
 */
class AgentLoopParallelTest {

    @TempDir Path spill;

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            if (replies.isEmpty()) throw new IllegalStateException("模型脚本已耗尽");
            return replies.poll();
        }
    }

    private static ChatReply calls(ToolCall... toolCalls) {
        return new ChatReply("", List.of(toolCalls), new Usage(100, 10), false);
    }

    private static ToolSpec tool(String name, ToolSpec.Risk risk, ToolSpec.Handler handler) {
        return ToolSpec.of(name).description(name).risk(risk).handler(handler).build();
    }

    private AgentLoop loop(ChatModel model, ToolRegistry tools) throws Exception {
        return new AgentLoop(model, tools, new Gate(Gate.DENY_ALL), Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);
    }

    @Test
    void 三个只读工具真的同时在跑() throws Exception {
        int count = 3;
        var started = new CountDownLatch(count);
        // 每个工具都要等到三个都起跑才放行——串行执行时这里会超时
        var allStarted = new CountDownLatch(count);
        var elapsed = new AtomicLong();
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "slow", "{\"i\":1}"),
                        new ToolCall("c2", "slow", "{\"i\":2}"),
                        new ToolCall("c3", "slow", "{\"i\":3}")))
            .then(ChatReply.of("都完成了"));
        var tools = new ToolRegistry().add(tool("slow", ToolSpec.Risk.AUTO, arguments -> {
            started.countDown();
            allStarted.countDown();
            boolean together = allStarted.await(5, TimeUnit.SECONDS);
            if (!together) throw new IllegalStateException("没能同时起跑：说明是串行执行的");
            Thread.sleep(120);
            return "ok " + arguments;
        }));

        long begin = System.nanoTime();
        var outcome = loop(model, tools).run("s1", "m", "并发跑");
        elapsed.set((System.nanoTime() - begin) / 1_000_000);

        assertEquals("都完成了", outcome.text());
        assertTrue(started.await(1, TimeUnit.SECONDS), "三个工具都应已执行");
        // 串行时每个至少 120ms，三个就要 360ms 以上；并发应当在 300ms 内完成
        assertTrue(elapsed.get() < 300, "耗时 " + elapsed.get() + "ms，看起来没有并发");
    }

    @Test
    void 并发之后结果仍按调用顺序配给每个调用() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "read", "{\"n\":1}"),
                        new ToolCall("c2", "read", "{\"n\":2}"),
                        new ToolCall("c3", "read", "{\"n\":3}")))
            .then(ChatReply.of("好了"));
        // 让先发起的反而最慢，顺序一旦靠完成时间就会错位
        var tools = new ToolRegistry().add(tool("read", ToolSpec.Risk.AUTO, arguments -> {
            int n = Integer.parseInt(arguments.replaceAll("\\D", ""));
            Thread.sleep((4 - n) * 40L);
            return "结果" + n;
        }));

        loop(model, tools).run("s1", "m", "读三个");

        var toolMessages = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL)
            .toList();
        assertEquals(3, toolMessages.size());
        assertEquals(List.of("c1", "c2", "c3"), toolMessages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("结果1", "结果2", "结果3"), toolMessages.stream().map(ChatMessage::text).toList());
    }

    @Test
    void 含需要确认的调用时整批退回串行() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "read", "{}"),
                        new ToolCall("c2", "write", "{\"path\":\"a\"}")))
            .then(ChatReply.of("写完"));
        var events = new CopyOnWriteArrayList<String>();
        var tools = new ToolRegistry()
            .add(tool("read", ToolSpec.Risk.AUTO, arguments -> {
                events.add("read");
                return "r";
            }))
            .add(tool("write", ToolSpec.Risk.CONFIRM, arguments -> {
                events.add("write");
                return "w";
            }));
        var batches = new AtomicInteger();
        var loop = new AgentLoop(model, tools, new Gate(Gate.ALLOW_ALL), Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill)
            .listener(new AgentLoop.Listener() {
                @Override public void onToolBatch(int count) { batches.incrementAndGet(); }
            });

        loop.run("s1", "m", "读一个写一个");

        assertEquals(0, batches.get(), "含确认的批次不应并发");
        assertEquals(List.of("read", "write"), events, "串行时顺序必须与调用顺序一致");
    }

    @Test
    void 关闭开关后不再并发() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "read", "{\"n\":1}"),
                        new ToolCall("c2", "read", "{\"n\":2}")))
            .then(ChatReply.of("好"));
        var order = new CopyOnWriteArrayList<String>();
        var tools = new ToolRegistry().add(tool("read", ToolSpec.Risk.AUTO, arguments -> {
            order.add(arguments);
            return "ok";
        }));
        var batches = new AtomicInteger();
        var loop = new AgentLoop(model, tools, new Gate(Gate.ALLOW_ALL), Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill)
            .parallelTools(false)
            .listener(new AgentLoop.Listener() {
                @Override public void onToolBatch(int count) { batches.incrementAndGet(); }
            });

        loop.run("s1", "m", "读两个");

        assertEquals(0, batches.get());
        assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), order);
    }

    @Test
    void 命中硬红线的只读工具批次也不并发() throws Exception {
        // 假设有个 AUTO 工具，但参数里带了破坏性命令：硬红线必须先挡，整批也就不该并发
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "inspect", "{\"cmd\":\"git push --force origin main\"}"),
                        new ToolCall("c2", "inspect", "{\"cmd\":\"ls\"}")))
            .then(ChatReply.of("被拦了"));
        var executed = new AtomicInteger();
        var tools = new ToolRegistry().add(tool("inspect", ToolSpec.Risk.AUTO, arguments -> {
            executed.incrementAndGet();
            return "不该跑";
        }));
        var batches = new AtomicInteger();
        var loop = new AgentLoop(model, tools, new Gate(Gate.ALLOW_ALL), Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill)
            .listener(new AgentLoop.Listener() {
                @Override public void onToolBatch(int count) { batches.incrementAndGet(); }
            });

        loop.run("s1", "m", "检查");

        assertEquals(0, batches.get(), "命中硬红线的批次不应并发");
        assertEquals(1, executed.get(), "只有干净的那个调用应当执行，命中红线的必须被拦下");
        var toolMessages = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).toList();
        assertEquals(2, toolMessages.size(), "每个调用都要有配对结果");
        assertTrue(toolMessages.get(0).text().contains("已拒绝执行"), toolMessages.get(0).text());
        assertEquals("不该跑", toolMessages.get(1).text());
    }

    @Test
    void 并发中某个工具抛异常只影响它自己() throws Exception {
        var model = new ScriptedModel()
            .then(calls(new ToolCall("c1", "read", "{\"ok\":\"1\"}"),
                        new ToolCall("c2", "read", "{\"boom\":\"1\"}")))
            .then(ChatReply.of("一个失败一个成功"));
        var tools = new ToolRegistry().add(tool("read", ToolSpec.Risk.AUTO, arguments -> {
            if (arguments.contains("boom")) throw new IllegalStateException("读坏了");
            return "读好了";
        }));

        record Progress(String phaseId, String id, String callId, String status) { }
        var progress = new CopyOnWriteArrayList<Progress>();
        var outcome = loop(model, tools).listener(new AgentLoop.Listener() {
            @Override public void onPhaseProgress(String id, List<ToolCall> calls, String status) {
                progress.add(new Progress(id, id, "", status));
            }
            @Override public void onToolProgress(String phaseId, String id, ToolCall call, String status) {
                progress.add(new Progress(phaseId, id, call.id(), status));
            }
        }).run("s1", "m", "读两个");

        assertEquals("一个失败一个成功", outcome.text());
        var toolMessages = model.requests.get(1).stream()
            .filter(m -> m.role() == ChatMessage.Role.TOOL).toList();
        assertEquals(2, toolMessages.size());
        assertEquals("读好了", toolMessages.get(0).text());
        assertTrue(toolMessages.get(1).text().contains("工具执行失败"), toolMessages.get(1).text());
        assertTrue(toolMessages.get(1).text().contains("读坏了"), toolMessages.get(1).text());
        assertEquals(List.of("running", "planned", "planned"),
            progress.subList(0, 3).stream().map(Progress::status).toList());
        assertEquals("failed", progress.getLast().status());
        assertEquals(1, progress.stream().map(Progress::phaseId).distinct().count());
        assertEquals(3, progress.stream().map(Progress::id).distinct().count());
        assertEquals(List.of("planned", "running", "succeeded"), progress.stream()
            .filter(event -> event.callId().equals("c1")).map(Progress::status).toList());
        assertEquals(List.of("planned", "running", "failed"), progress.stream()
            .filter(event -> event.callId().equals("c2")).map(Progress::status).toList());
        assertEquals(1, progress.stream().filter(event -> event.callId().equals("c2"))
            .map(Progress::id).distinct().count());
    }
}
