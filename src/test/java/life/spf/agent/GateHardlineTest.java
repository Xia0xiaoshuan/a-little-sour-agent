package life.spf.agent;

import life.spf.model.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 硬红线必须在**真实的参数形态**下生效。
 *
 * <p>回归现场：`rm -rf /` 那条规则以「空白或字符串结束」收尾，而工具参数是 JSON，
 * `{"command":"rm -rf /"}` 里命令后面紧跟的是引号——于是这条最该拦的命令漏过去了，
 * 只被判成"要确认"。用户点了同意它就真跑了。
 *
 * <p>这些用例固定住「JSON 引号不能成为绕过地板的后门」。
 */
class GateHardlineTest {
    private static final ToolSpec RUN = ToolSpec.of("run_command").description("跑命令")
        .risk(ToolSpec.Risk.CONFIRM).handler(arguments -> "ok").build();

    private static Gate.Verdict verdict(String argumentsJson) {
        return new Gate(Gate.ALLOW_ALL).decide(RUN, argumentsJson).verdict();
    }

    @Test void recursiveDeleteOfRootIsDeniedInsideRealJson() {
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"rm -rf /\"}"), "删根必须拒绝");
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"rm -rf ~\"}"), "删家目录必须拒绝");
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"rm -rf /*\"}"), "删根下所有必须拒绝");
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"rm -rf ..\"}"), "删上级目录必须拒绝");
    }

    @Test void normalDeletesStillAskInsteadOfBeingDenied() {
        assertEquals(Gate.Verdict.ASK, verdict("{\"command\":\"rm -rf build\"}"), "删构建目录只是要确认");
        assertEquals(Gate.Verdict.ASK, verdict("{\"command\":\"rm notes.txt\"}"), "删单个文件只是要确认");
    }

    @Test void pushAndResetFloorsHoldInsideJson() {
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"git push --force\"}"));
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"git reset --hard\"}"));
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"git clean -fd\"}"));
        assertEquals(Gate.Verdict.DENY, verdict("{\"command\":\"git commit --no-verify -m x\"}"));
    }

    @Test void forceWithLeaseStaysAnOrdinaryConfirmation() {
        // 有保护的强推不是硬红线：它会在远端被动过时直接失败，应该交给人判断。
        assertEquals(Gate.Verdict.ASK, verdict("{\"command\":\"git push --force-with-lease\"}"));
    }

    @Test void credentialsInHeadersAreDenied() {
        assertEquals(Gate.Verdict.DENY,
            verdict("{\"command\":\"curl -H 'Authorization: Bearer xxx' https://example.com\"}"));
    }

    @Test void haystackStripsQuotesSoAnchorsWork() {
        String haystack = Gate.haystack("run_command", "{\"command\":\"rm -rf /\"}");
        assertFalse(haystack.contains("\""), haystack);
        assertTrue(haystack.contains("rm -rf / "), "命令两侧必须有空白：" + haystack);
    }

    @Test void unknownToolsAreReportedAsACapabilityGap() throws Exception {
        var registry = new ToolRegistry();
        var loop = new AgentLoop(new OneCallModel(), registry, new Gate(Gate.ALLOW_ALL),
            Transcript.inMemory(), life.spf.agent.ContextEngine.of("sys"),
            AgentLoop.Config.defaults(), null);
        var reported = new java.util.ArrayList<String>();
        loop.listener(new AgentLoop.Listener() {
            @Override public void onBlocked(ToolCall call, String reason, String kind) {
                reported.add(kind);
            }
        });
        loop.run("s", "m", "开始");
        assertEquals(List.of("unknown"), reported);
    }

    private static final class OneCallModel implements life.spf.model.ChatModel {
        private int step;
        @Override public life.spf.model.ChatReply chat(String model, List<life.spf.model.ChatMessage> messages,
                                                       List<life.spf.model.ToolSchema> tools) {
            step++;
            if (step == 1) {
                return new life.spf.model.ChatReply("",
                    List.of(new ToolCall("c1", "not_a_tool", "{}")), new life.spf.model.Usage(5, 2), false);
            }
            return life.spf.model.ChatReply.of("好");
        }
    }
}
