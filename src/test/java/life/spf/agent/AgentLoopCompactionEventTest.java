package life.spf.agent;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 压缩必须让用户看得见。
 *
 * <p>这些用例只盯一件事：循环确实把「刚刚压过、从多少压到多少」播报出来了，而且只播一次——
 * 同一次压缩被反复播报，和完全不播报一样糟。
 */
class AgentLoopCompactionEventTest {
    @TempDir Path spill;

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }
        @Override public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            if (replies.isEmpty()) return ChatReply.of("done");
            return replies.poll();
        }
    }

    /** 记录播报次数与数值的 context。 */
    private static final class ReportingContext implements ContextEngine {
        private Compaction pending;
        int compactCalls;

        @Override public String systemPrompt(String session) { return "sys"; }

        @Override public boolean shouldCompact(Usage lastUsage, List<ChatMessage> messages) {
            return messages.size() > 3;
        }

        @Override public List<ChatMessage> compact(String session, List<ChatMessage> messages, Usage lastUsage) {
            compactCalls++;
            // 装成压缩有效：只留系统消息和最后一条。
            var out = new ArrayList<ChatMessage>();
            out.add(messages.get(0));
            out.add(messages.get(messages.size() - 1));
            pending = new Compaction(1_000, 200);
            return out;
        }

        @Override public Optional<Compaction> takeCompaction() {
            var taken = pending;
            pending = null;
            return Optional.ofNullable(taken);
        }
    }

    @Test void compactionIsAnnouncedOnceWithBeforeAndAfter() throws Exception {
        var model = new ScriptedModel();
        // 先跑一轮工具调用：单次就回答的话，循环在压缩检查之前就返回了。
        model.then(new ChatReply("", List.of(new ToolCall("c1", "ping", "{}")), new Usage(100, 10), false));
        model.then(ChatReply.of("done"));

        var contexts = new ReportingContext();
        var registry = new ToolRegistry();
        registry.add(ToolSpec.of("ping").description("ping").risk(ToolSpec.Risk.AUTO)
            .handler(args -> "pong").build());
        var loop = new AgentLoop(model, registry, new Gate(Gate.ALLOW_ALL), Transcript.inMemory(),
            contexts, AgentLoop.Config.defaults(), spill);

        var announced = new ArrayList<int[]>();
        loop.listener(new AgentLoop.Listener() {
            @Override public void onCompacted(int before, int after) { announced.add(new int[]{before, after}); }
        });

        loop.run("s", "m", "开始");

        assertEquals(1, contexts.compactCalls, "只有一次压缩");
        assertEquals(1, announced.size(), "只播报一次：" + announced.size());
        assertArrayEquals(new int[]{1_000, 200}, announced.get(0));
    }

    @Test void noCompactionMeansNoAnnouncement() throws Exception {
        var model = new ScriptedModel();
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.ALLOW_ALL), Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);

        var announced = new ArrayList<int[]>();
        loop.listener(new AgentLoop.Listener() {
            @Override public void onCompacted(int before, int after) { announced.add(new int[]{before, after}); }
        });

        loop.run("s", "m", "开始");

        assertTrue(announced.isEmpty(), "没有压缩就不该有播报");
    }

    @Test void compactionRecordIsConsumedNotRepeated() {
        var contexts = new ReportingContext();
        assertTrue(contexts.takeCompaction().isEmpty(), "没压过就没有记录");
        contexts.pending = new ContextEngine.Compaction(10, 5);
        assertEquals(Optional.of(new ContextEngine.Compaction(10, 5)), contexts.takeCompaction());
        assertTrue(contexts.takeCompaction().isEmpty(), "取走一次就必须清空");
    }
}
