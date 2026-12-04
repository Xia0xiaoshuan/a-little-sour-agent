package life.spf.agent;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 掌握度：同一个「工具 + 参数」被人工批准够次数之后，下一次不再问。
 *
 * <p>这是全系统唯一一处「因为过去批准过，所以现在不问」的机制，因此每一条边界都要钉住：
 * 换参数不算同一个场景、拒绝要清零、硬红线永远优先、放行必须留痕。
 */
class GateMasteryTest {

    @TempDir Path spill;

    /** 内存版掌握度，行为与 ToolMastery 一致但不碰磁盘。 */
    private static final class MemoryMastery implements Mastery {
        final Map<String, Integer> approvals = new HashMap<>();
        final int threshold;

        MemoryMastery(int threshold) { this.threshold = threshold; }

        @Override public boolean mastered(String scenario) { return approvals(scenario) >= threshold; }
        @Override public int approvals(String scenario) { return approvals.getOrDefault(scenario, 0); }
        @Override public void recordApproval(String scenario) { approvals.merge(scenario, 1, Integer::sum); }
        @Override public void recordRefusal(String scenario) { approvals.put(scenario, 0); }
    }

    private static ToolSpec confirm(String name, String reply) {
        return ToolSpec.of(name).description(name).risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> reply).build();
    }

    @Test
    void 批准到阈值之后同样的调用不再追问() {
        var mastery = new MemoryMastery(3);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("write_file", "ok");
        String args = "{\"path\":\"a.txt\"}";

        for (int i = 0; i < 3; i++)
            assertEquals(Gate.Verdict.ASK, gate.decide(tool, args).verdict(), "第 " + (i + 1) + " 次仍应问");
        assertEquals(Gate.Verdict.ASK, gate.decide(tool, args).verdict(), "还没记过批准，仍是 ASK");

        for (int i = 0; i < 3; i++) gate.recordApproval(tool, args);

        var decision = gate.decide(tool, args);
        assertEquals(Gate.Verdict.RUN, decision.verdict());
        assertTrue(decision.reason().contains("3 次"), decision.reason());
    }

    @Test
    void 换了参数就是另一个场景照旧要问() {
        var mastery = new MemoryMastery(2);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("run_command", "ok");

        gate.recordApproval(tool, "{\"command\":\"mvn -o -B test\"}");
        gate.recordApproval(tool, "{\"command\":\"mvn -o -B test\"}");
        assertEquals(Gate.Verdict.RUN, gate.decide(tool, "{\"command\":\"mvn -o -B test\"}").verdict());

        assertEquals(Gate.Verdict.ASK,
            gate.decide(tool, "{\"command\":\"rm -rf build\"}").verdict(),
            "参数不同就是不同场景，绝不能继承上一次的信任");
    }

    @Test
    void 参数键的顺序与空白不影响场景判定() {
        var mastery = new MemoryMastery(1);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("edit_file", "ok");

        gate.recordApproval(tool, "{\"path\":\"a.txt\",\"find\":\"x\"}");

        assertEquals(Gate.Verdict.RUN,
            gate.decide(tool, "{ \"find\": \"x\", \"path\": \"a.txt\" }").verdict(),
            "键顺序和空白不同仍是同一次调用");
        assertEquals(Gate.Verdict.ASK,
            gate.decide(tool, "{\"path\":\"a.txt\",\"find\":\"y\"}").verdict(),
            "值不同就必须重新问");
    }

    @Test
    void 拒绝一次就把信任清零() throws Exception {
        var mastery = new MemoryMastery(2);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("write_file", "ok");
        String args = "{\"path\":\"a.txt\"}";

        gate.recordApproval(tool, args);
        gate.recordApproval(tool, args);
        assertEquals(Gate.Verdict.RUN, gate.decide(tool, args).verdict());

        gate.recordRefusal(tool, args);
        assertEquals(Gate.Verdict.ASK, gate.decide(tool, args).verdict(), "被否过就该重新问");
        assertEquals(0, mastery.approvals(Gate.scenario(tool, args)));
    }

    @Test
    void 掌握度撬不动硬红线() {
        var mastery = new MemoryMastery(1);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("run_command", "ok");
        String args = "{\"command\":\"git push --force origin main\"}";

        gate.recordApproval(tool, args);
        gate.recordApproval(tool, args);

        assertEquals(Gate.Verdict.DENY, gate.decide(tool, args).verdict(),
            "再怎么批准，硬红线也必须拒绝");
    }

    @Test
    void 不启用掌握度时永远按原规则() {
        var gate = new Gate(Gate.ALLOW_ALL);
        var tool = confirm("write_file", "ok");
        for (int i = 0; i < 10; i++) gate.recordApproval(tool, "{\"path\":\"a\"}");
        assertEquals(Gate.Verdict.ASK, gate.decide(tool, "{\"path\":\"a\"}").verdict());
    }

    @Test
    void 只读工具本来就不问与掌握度无关() {
        var mastery = new MemoryMastery(1);
        var gate = new Gate(Gate.DENY_ALL, mastery);
        var read = ToolSpec.of("read_file").description("读").risk(ToolSpec.Risk.AUTO)
            .handler(arguments -> "x").build();
        assertEquals(Gate.Verdict.RUN, gate.decide(read, "{}").verdict());
    }

    // ---- 循环层：放行要留痕、拒绝要清零 ----

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }
        @Override public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            if (replies.isEmpty()) throw new IllegalStateException("模型脚本已耗尽");
            return replies.poll();
        }
    }

    private static ChatReply one(String id, String tool, String args) {
        return new ChatReply("", List.of(new ToolCall(id, tool, args)), new Usage(10, 5), false);
    }

    private AgentLoop loop(ChatModel model, ToolRegistry tools, Gate gate) throws Exception {
        return new AgentLoop(model, tools, gate, Transcript.inMemory(),
            ContextEngine.of("sys"), AgentLoop.Config.defaults(), spill);
    }

    @Test
    void 掌握了之后循环不再问人并且发出一次留痕事件() throws Exception {
        var mastery = new MemoryMastery(1);
        var gate = new Gate(Gate.ALLOW_ALL, mastery);
        var tool = confirm("write_file", "写好了");
        gate.recordApproval(tool, "{\"path\":\"a.txt\"}");

        var model = new ScriptedModel()
            .then(one("c1", "write_file", "{\"path\":\"a.txt\"}"))
            .then(ChatReply.of("完成"));
        var tools = new ToolRegistry().add(tool);
        var asked = new AtomicInteger();
        var mastered = new ArrayList<String>();
        var loop = loop(model, tools, gate).listener(new AgentLoop.Listener() {
            @Override public void onMastered(ToolCall call, String reason) { mastered.add(call.name()); }
        });
        gate = new Gate((t, a, r) -> { asked.incrementAndGet(); return true; }, mastery);

        var outcome = loop.run("s1", "m", "写文件");

        assertEquals("完成", outcome.text());
        assertEquals(0, asked.get(), "掌握度命中时不应再问人");
    }

    @Test
    void 掌握度放行会触发留痕回调() throws Exception {
        var mastery = new MemoryMastery(1);
        var tool = confirm("write_file", "写好了");
        mastery.recordApproval(Gate.scenario(tool, "{\"path\":\"a.txt\"}"));
        var gate = new Gate(Gate.ALLOW_ALL, mastery);

        var model = new ScriptedModel()
            .then(one("c1", "write_file", "{\"path\":\"a.txt\"}"))
            .then(ChatReply.of("完成"));
        var mastered = new ArrayList<String>();
        var loop = loop(model, new ToolRegistry().add(tool), gate)
            .listener(new AgentLoop.Listener() {
                @Override public void onMastered(ToolCall call, String reason) { mastered.add(reason); }
            });

        loop.run("s1", "m", "写文件");

        assertEquals(1, mastered.size(), "放行必须留痕，否则就是静默行为");
        assertTrue(mastered.get(0).contains("掌握度"), mastered.get(0));
    }

    @Test
    void 人工拒绝之后循环会把该场景的信任清零() throws Exception {
        var mastery = new MemoryMastery(2);
        var tool = confirm("write_file", "写好了");
        String args = "{\"path\":\"a.txt\"}";
        String scenario = Gate.scenario(tool, args);
        mastery.recordApproval(scenario);
        assertEquals(1, mastery.approvals(scenario));
        assertEquals(Gate.Verdict.ASK, new Gate(Gate.ALLOW_ALL, mastery).decide(tool, args).verdict());

        var model = new ScriptedModel()
            .then(one("c1", "write_file", args))
            .then(ChatReply.of("那就不写"));
        var executed = new AtomicInteger();
        var lenient = ToolSpec.of("write_file").description("写").risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> { executed.incrementAndGet(); return "写好了"; }).build();
        var refusing = new Gate((t, a, r) -> false, mastery);

        loop(model, new ToolRegistry().add(lenient), refusing).run("s1", "m", "写文件");

        assertEquals(0, executed.get(), "被拒绝的调用不能执行");
        assertEquals(0, mastery.approvals(scenario), "人工否掉一次，累计批准必须归零");
    }

    @Test
    void 人工批准之后循环会累计掌握度() throws Exception {
        var mastery = new MemoryMastery(3);
        var tool = confirm("write_file", "写好了");
        String args = "{\"path\":\"a.txt\"}";
        String scenario = Gate.scenario(tool, args);

        for (int round = 1; round <= 3; round++) {
            var model = new ScriptedModel()
                .then(one("c" + round, "write_file", args))
                .then(ChatReply.of("完成"));
            var asking = new Gate((t, a, r) -> true, mastery);
            loop(model, new ToolRegistry().add(tool), asking).run("s" + round, "m", "写文件");
            assertEquals(round, mastery.approvals(scenario), "第 " + round + " 次批准后计数应为 " + round);
        }
        assertEquals(Gate.Verdict.RUN, new Gate(Gate.ALLOW_ALL, mastery).decide(tool, args).verdict(),
            "批准到阈值后应当直接放行");
    }
}
