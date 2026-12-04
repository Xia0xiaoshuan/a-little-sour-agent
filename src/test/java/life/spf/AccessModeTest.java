package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolSpec;
import life.spf.model.ChatReply;
import life.spf.model.ToolCall;
import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ToolSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「完全放开」和「被拦下要说话」两条规则。
 *
 * <p>完全放开放开的只有**审批**：硬红线在地板那层，开了也照样拒绝；
 * 本体只读是 SelfGuard 那层，同样不受影响。这两条是产品的核心承诺，不能被一个开关带走。
 */
class AccessModeTest {
    @TempDir Path data;

    @Test void missingFileMeansApprovalIsRequired() {
        assertFalse(new AccessMode(data).full(), "读不到开关时默认要审批——安全方向");
    }

    @Test void switchIsPersistedAcrossInstances() throws Exception {
        assertTrue(new AccessMode(data).set(true));
        assertTrue(new AccessMode(data).full(), "重启之后仍然生效");
        assertFalse(new AccessMode(data).set(false));
        assertFalse(new AccessMode(data).full());
        assertTrue(Files.isRegularFile(data.resolve("access-mode.txt")), "状态存在数据目录里，不进数据库");
    }

    @Test void garbledFileFallsBackToApproval() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve("access-mode.txt"), "SOMETHING_ELSE");
        assertFalse(new AccessMode(data).full(), "认不出来的值一律当「要审批」");
    }

    @Test void fullAccessStillCannotBypassTheHardlineFloors() throws Exception {
        // 完全放开 = 把 Confirmer 换成 ALLOW_ALL。注意 Gate.decide 不看 Confirmer：
        // 它对 CONFIRM 级工具照旧给 ASK，是调用方随后问 confirmer；放开的就是这一步。
        var gate = new Gate(Gate.ALLOW_ALL);
        var risky = ToolSpec.of("run_command").description("跑命令")
            .risk(ToolSpec.Risk.CONFIRM).handler(arguments -> "ok").build();

        var ordinary = gate.decide(risky, "{\"command\":\"echo hi\"}");
        assertEquals(Gate.Verdict.ASK, ordinary.verdict(), "普通写操作仍然走「问一句」这条路");
        assertTrue(gate.confirm("run_command", "{\"command\":\"echo hi\"}", ordinary.reason()),
            "但完全放开时这一问自动答「是」");
        assertTrue("完全放开".length() > 0);

        assertEquals(Gate.Verdict.DENY, gate.decide(risky, "{\"command\":\"git push --force\"}").verdict(),
            "强推在完全放开时依然拒绝——地板在确认之前");
        assertEquals(Gate.Verdict.DENY, gate.decide(risky, "{\"command\":\"rm -rf /\"}").verdict(),
            "删根在完全放开时依然拒绝");
    }

    @Test void blockedCallsAreReportedWithAReason() throws Exception {
        var loop = new life.spf.agent.AgentLoop(
            new ScriptedModel(), new life.spf.agent.ToolRegistry(),
            new Gate(Gate.DENY_ALL), life.spf.agent.Transcript.inMemory(),
            life.spf.agent.ContextEngine.of("sys"),
            life.spf.agent.AgentLoop.Config.defaults(), data.resolve("spill"));

        var kinds = new java.util.ArrayList<String>();
        loop.listener(new life.spf.agent.AgentLoop.Listener() {
            @Override public void onBlocked(ToolCall call, String reason, String kind) {
                kinds.add(kind + ":" + call.name());
            }
        });
        loop.run("s", "m", "开始");

        assertEquals(List.of("unknown:ghost"), kinds,
            "调用了不存在的工具要上报成 unknown，界面才能提议「加装这个能力」");
    }

    private static final class ScriptedModel implements ChatModel {
        private int step;
        @Override public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            step++;
            if (step == 1) {
                return new ChatReply("", List.of(new ToolCall("c1", "ghost", "{}")),
                    new life.spf.model.Usage(10, 5), false);
            }
            return ChatReply.of("好");
        }
    }
}
