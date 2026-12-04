package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.Mastery;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.ToolCall;
import life.spf.model.ToolSchema;
import life.spf.tree.RunStore;
import life.spf.tree.TaskRun;
import life.spf.tree.TaskTree;
import life.spf.tree.TreeDriver;
import life.spf.tree.TreeRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 把模型塞进树的一步：{@link TreeStep} 到底会不会「自动推进」变成「自动放行」。
 *
 * <p>用的全是假模型和假工具（不走网络）：这里要证的不是模型聪明不聪明，而是
 * <b>这一步的边界</b>——它只拿得到节点声明的工具、每次调用照样过风险门、
 * 该问人的地方就停下且绝不代点头、失败就如实判失败。
 */
class TreeStepTest {
    @TempDir Path root;

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private RunStore store() { return new RunStore(root.resolve("runs"), root.resolve("trees"), 3); }

    // ---- 假模型与假工具 ----------------------------------------------------------------------------

    /**
     * 按脚本回话的模型，同时记下三件事：问了几次、看到了哪些工具、最后一句提示词是什么。
     *
     * <p>「看到了哪些工具」就是「只给这个节点声明的工具」这条约束的证据——不是看代码，是看请求。
     */
    private static final class ScriptedModel implements ChatModel {
        private final List<ChatReply> replies = new ArrayList<>();
        private final List<List<String>> seenTools = new ArrayList<>();
        private final List<String> prompts = new ArrayList<>();
        int calls;

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        ScriptedModel thenSay(String text) { return then(ChatReply.of(text)); }

        @Override public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            seenTools.add(tools.stream().map(ToolSchema::name).toList());
            prompts.add(messages.get(messages.size() - 1).text());
            var reply = calls < replies.size() ? replies.get(calls) : ChatReply.of("（脚本用完了）");
            calls++;
            return reply;
        }

        List<String> lastPrompt() { return prompts.isEmpty() ? List.of() : List.of(prompts.get(prompts.size() - 1)); }
    }

    private static ChatReply call(String tool, String arguments) {
        return new ChatReply("", List.of(new ToolCall("call_1", tool, arguments)), null, false);
    }

    /** 假工具：把每次真实执行都记进 {@code ran}——「没执行」才是这几条不变量的关键。 */
    private static final class Ran {
        final List<String> calls = new ArrayList<>();
    }

    private static ToolRegistry registry(ToolSpec.Risk risk, Ran ran, String... names) {
        var registry = new ToolRegistry();
        for (String name : names) {
            registry.add(ToolSpec.of(name)
                .description("测试工具 " + name)
                .parameters(ToolSpec.objectSchema(List.of(ToolSpec.Param.optional("id", "string", "编号"))))
                .risk(risk)
                .maxResultChars(4_000)
                .handler(arguments -> {
                    ran.calls.add(name + " " + arguments);
                    return name + " 跑过了（" + arguments + "）";
                })
                .build());
        }
        return registry;
    }

    private static TaskTree.Node step(String id, String accept, String... capability) {
        return new TaskTree.Node(id, "子目标 " + id, List.of(), List.of(capability), accept, TaskTree.Kind.SEQ);
    }

    private TreeStep stage(ChatModel model, ToolRegistry tools) {
        return new TreeStep(model, "test-model", tools, new Gate(Gate.DENY_ALL), Mastery.NONE,
            root.resolve("spill"));
    }

    // ---- 不挂工具的节点就是一次停顿 ----------------------------------------------------------------

    @Test void aNodeThatDeclaresNoToolIsAPauseNotAnAutomaticPass() throws Exception {
        var model = new ScriptedModel();
        var outcome = stage(model, new ToolRegistry())
            .run(step("n4", "你亲口说发", new String[0]), "t:n4");

        assertTrue(outcome.waiting(), "不挂工具的节点必须停在等人，而不是自动通过：" + outcome);
        assertTrue(outcome.detail().contains("停顿"), outcome.detail());
        assertTrue(outcome.detail().contains("标记完成"), "要说清人该做什么（这一步的执行者就是人）：" + outcome.detail());
        assertTrue(outcome.detail().contains("n4"), "要指名是哪一步：" + outcome.detail());
        assertEquals(0, model.calls, "这一步根本不该去问模型——问了就等于给它一条自动通过的路");
    }

    // ---- 工具只给这个节点声明的那些 ----------------------------------------------------------------

    @Test void theModelSeesOnlyTheToolsThisNodeDeclares() throws Exception {
        var ran = new Ran();
        var tools = registry(ToolSpec.Risk.AUTO, ran, "t_one", "t_two");
        var model = new ScriptedModel().then(call("t_one", "{\"id\":\"1\"}")).thenSay("读到了 3 份材料");

        var outcome = stage(model, tools).run(step("n1", "报出每一项", "t_one"), "t:n1");

        assertTrue(outcome.ok(), outcome.detail());
        assertEquals(List.of("t_one"), model.seenTools.get(0), "声明之外的工不该出现在请求里：" + model.seenTools);
        assertEquals(1, ran.calls.size(), "工具真的执行了一次：" + ran.calls);
        assertTrue(outcome.detail().contains("读到了 3 份材料"), "结论用模型自己说的话：" + outcome.detail());
    }

    @Test void thePromptCarriesTheIdempotencyKeySoSideEffectsCanBeDeduplicated() throws Exception {
        var ran = new Ran();
        var model = new ScriptedModel().thenSay("我说清楚了，但没有动任何工具");
        stage(model, registry(ToolSpec.Risk.AUTO, ran, "t_one"))
            .run(step("n3", "有一条可直接发送的正文", "t_one"), "task-9:n3");

        String prompt = model.lastPrompt().get(0);
        assertTrue(prompt.contains("task-9:n3"), "幂等键必须交给模型（发消息那类工具要拿它去重）：" + prompt);
        assertTrue(prompt.contains("通过标准"), prompt);
        assertTrue(prompt.contains("t_one"), "要告诉它这一步能用什么：" + prompt);
    }

    /** 声明里 required 含 {@code idempotencyKey} 的工具：发消息、提交、扣款这一类。 */
    private static ToolRegistry keyed(ToolSpec.Risk risk, Ran ran) {
        return new ToolRegistry().add(ToolSpec.of("t_send")
            .description("对外发送（需要幂等键）")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("text", "string", "正文"),
                ToolSpec.Param.required("idempotencyKey", "string", "幂等键，任务:节点"))))
            .risk(risk)
            .handler(arguments -> {
                ran.calls.add("t_send " + arguments);
                return "发出去了（" + arguments + "）";
            })
            .build());
    }

    @Test void aWrongIdempotencyKeyIsRefusedBeforeAnythingIsSent() throws Exception {
        // 换个键就等于没有去重：重放时这一步会被再做一遍，而「发消息」重复一遍就是发了两条。
        var ran = new Ran();
        var model = new ScriptedModel()
            .then(call("t_send", "{\"text\":\"收到\",\"idempotencyKey\":\"我临时编的\"}"))
            .thenSay("好");

        var outcome = stage(model, keyed(ToolSpec.Risk.AUTO, ran))
            .run(step("n5", "真的发出去了", "t_send"), "qq-1:n5");

        assertFalse(outcome.ok(), outcome.detail());
        assertTrue(outcome.detail().contains("幂等键必须是「qq-1:n5」"), outcome.detail());
        assertEquals(List.of(), ran.calls, "键不对就不许发：" + ran.calls);
    }

    @Test void theRightIdempotencyKeyGoesThroughAndIsWhatTheToolSees() throws Exception {
        var ran = new Ran();
        var model = new ScriptedModel()
            .then(call("t_send", "{\"text\":\"收到\",\"idempotencyKey\":\"qq-1:n5\"}"))
            .thenSay("发出去了");

        var outcome = stage(model, keyed(ToolSpec.Risk.AUTO, ran))
            .run(step("n5", "真的发出去了", "t_send"), "qq-1:n5");

        assertTrue(outcome.ok(), outcome.detail());
        assertEquals(1, ran.calls.size(), ran.calls.toString());
        assertTrue(ran.calls.get(0).contains("qq-1:n5"), "工具拿到的就是这个键：" + ran.calls);
    }

    // ---- 需要人确认的地方就停下，绝不代点头 --------------------------------------------------------

    @Test void aConfirmTierToolStopsForTheHumanInsteadOfBeingAutoApproved() throws Exception {
        var ran = new Ran();
        var model = new ScriptedModel().then(call("t_send", "{\"text\":\"好\"}")).thenSay("我发不出去，需要你确认");
        var outcome = stage(model, registry(ToolSpec.Risk.CONFIRM, ran, "t_send"))
            .run(step("n5", "真的发出去了", "t_send"), "task:n5");

        assertTrue(outcome.waiting(), "该问人的调用必须停下：" + outcome.detail());
        assertTrue(outcome.detail().contains("要你确认"), outcome.detail());
        assertTrue(outcome.detail().contains("t_send"), "要指名是哪个工具：" + outcome.detail());
        assertTrue(outcome.detail().contains("没有执行"), "要说清它没被执行：" + outcome.detail());
        assertEquals(List.of(), ran.calls, "没有人的点头，这个工具一次都不该真的跑起来：" + ran.calls);
    }

    @Test void aMasteredScenarioStillRunsBecauseThatIsStandingHumanApproval() throws Exception {
        // 掌握度是「人已经批准过这个调用若干次」，不是驱动器自己给自己的授权。
        var ran = new Ran();
        var tools = registry(ToolSpec.Risk.CONFIRM, ran, "t_send");
        var model = new ScriptedModel().then(call("t_send", "{\"text\":\"好\"}")).thenSay("已发送");
        var mastered = new Mastery() {
            @Override public boolean mastered(String scenario) { return true; }
            @Override public int approvals(String scenario) { return 3; }
            @Override public void recordApproval(String scenario) { }
            @Override public void recordRefusal(String scenario) { }
        };
        var step = new TreeStep(model, "m", tools, new Gate(Gate.DENY_ALL), mastered, root.resolve("spill"));

        var outcome = step.run(step("n5", "真的发出去了", "t_send"), "task:n5");

        assertTrue(outcome.ok(), outcome.detail());
        assertEquals(1, ran.calls.size(), "掌握度攒够的调用照旧放行：" + ran.calls);
    }

    // ---- 内核风险门否决：判失败、原因可见、不重试 --------------------------------------------------

    @Test void aHardlineRefusalFailsTheNodeVisiblyAndNeverRunsTheTool() throws Exception {
        var ran = new Ran();
        var model = new ScriptedModel().then(call("t_run", "{\"command\":\"rm -rf /\"}")).thenSay("被拒了");
        var outcome = stage(model, registry(ToolSpec.Risk.AUTO, ran, "t_run"))
            .run(step("n1", "目录被清空", "t_run"), "task:n1");

        assertFalse(outcome.ok(), "被否决的一步不能算过：" + outcome);
        assertFalse(outcome.waiting(), "被否决不是「等人」，它就是没做成");
        assertTrue(outcome.detail().contains("内核风险门否决"), outcome.detail());
        assertTrue(outcome.detail().contains("硬红线"), "要说清是命中哪条底线：" + outcome.detail());
        assertTrue(outcome.detail().contains("不会自动重试"), outcome.detail());
        assertEquals(List.of(), ran.calls, "被否决的工具一次都不能执行：" + ran.calls);
    }

    @Test void aRefusedStepFailsTheNodeOnceAndIsNotRetriedByAnotherDrive() throws Exception {
        var store = store();
        var tree = new TaskTree("guard", 1, "不许删根", List.of(step("n1", "目录被清空", "t_run")));
        store.start("t-veto", tree, "cli");

        var ran = new Ran();
        var model = new ScriptedModel().then(call("t_run", "{\"command\":\"rm -rf /\"}")).thenSay("被拒了");
        var driver = new TreeDriver(store, stage(model, registry(ToolSpec.Risk.AUTO, ran, "t_run")),
            "用例", Clock.systemUTC());

        var result = driver.drive("t-veto", TreeDriver.Limits.defaults(), null);
        var onDisk = store.load("t-veto").orElseThrow();
        assertEquals(TaskRun.Status.FAILED, onDisk.states().get("n1"));
        assertTrue(onDisk.result("n1").contains("内核风险门否决"), "拒绝原因要留在记录里：" + onDisk.result("n1"));
        assertTrue(result.verdict().contains("内核风险门否决"), result.verdict());
        int asked = model.calls;
        assertEquals(2, asked, "一次驱动里问了两轮：提出被否决的调用、然后把拒绝结果交给它复述");

        // 再 drive 一次：失败节点不会重新出现在可执行里，所以模型不会再被问一遍。
        driver.drive("t-veto", TreeDriver.Limits.defaults(), null);
        assertEquals(asked, model.calls, "被否决的步骤不能在循环里重试：" + model.calls);
        assertEquals(List.of(), ran.calls);
    }

    // ---- 做不成 / 没做，都如实说 ----------------------------------------------------------------

    @Test void aToolThatThrowsFailsTheNodeWithItsOwnReason() throws Exception {
        var tools = new ToolRegistry().add(ToolSpec.of("t_read")
            .parameters(ToolSpec.objectSchema(List.of()))
            .risk(ToolSpec.Risk.AUTO)
            .handler(arguments -> { throw new IllegalStateException("初稿账本打不开"); })
            .build());
        var model = new ScriptedModel().then(call("t_read", "{}")).thenSay("读不到");

        var outcome = stage(model, tools).run(step("n1", "读到作业", "t_read"), "task:n1");

        assertFalse(outcome.ok(), outcome.detail());
        assertTrue(outcome.detail().contains("t_read"), outcome.detail());
        assertTrue(outcome.detail().contains("初稿账本打不开"), "失败原因照原样留下：" + outcome.detail());
    }

    @Test void aModelThatCallsNothingDoesNotGetMarkedDone() throws Exception {
        var ran = new Ran();
        var model = new ScriptedModel().thenSay("我觉得不用做。");
        var outcome = stage(model, registry(ToolSpec.Risk.AUTO, ran, "t_one"))
            .run(step("n1", "报出每一项", "t_one"), "task:n1");

        assertFalse(outcome.ok(), "什么都没做不能说成做完了：" + outcome);
        assertTrue(outcome.detail().contains("没有调用任何工具"), outcome.detail());
        assertTrue(outcome.detail().contains("我觉得不用做"), "把模型的话带上，人才知道它想干什么：" + outcome.detail());
    }

    @Test void aNodeThatNeedsAToolThisProcessDoesNotHaveSaysSo() throws Exception {
        var outcome = stage(new ScriptedModel(), new ToolRegistry())
            .run(step("n5", "真的发出去了", "qq_reply_send"), "task:n5");

        assertFalse(outcome.ok(), outcome.detail());
        assertTrue(outcome.detail().contains("qq_reply_send"), outcome.detail());
        assertTrue(outcome.detail().contains("没有这个工具"), outcome.detail());
    }

    @Test void aRoleThatLacksTheToolCannotBeDrivenPastIt() throws Exception {
        var ran = new Ran();
        var tools = registry(ToolSpec.Risk.AUTO, ran, "shell_run");
        var model = new ScriptedModel().then(call("shell_run", "{}")).thenSay("跑了");
        var stepper = new TreeStep(model, "m", tools, new Gate(Gate.DENY_ALL), Mastery.NONE,
            root.resolve("spill"), name -> !name.equals("shell_run"));

        var outcome = stepper.run(step("n1", "命令执行成功", "shell_run"), "task:n1");

        assertFalse(outcome.ok(), outcome.detail());
        assertTrue(outcome.detail().contains("当前角色"), "角色白名单对驱动器同样有效：" + outcome.detail());
        assertEquals(List.of(), ran.calls);
    }

    @Test void aProcessWithoutAModelSaysItCannotDrive() throws Exception {
        var stepper = new TreeStep(null, "m", new ToolRegistry(), new Gate(Gate.DENY_ALL), Mastery.NONE, null);
        assertFalse(stepper.usable());
        var outcome = stepper.run(step("n1", "通过标准", "t_one"), "task:n1");
        assertFalse(outcome.ok(), outcome.detail());
        assertTrue(outcome.detail().contains("没有可用的模型"), outcome.detail());
    }

    // ---- 真的那两棵树：停在「等你确认」那一步 ------------------------------------------------------

    /**
     * 仓库里声明的 QQ 私信回复树原样拿来跑（不是影子副本）：这是「驱动器会停在等你确认之前」的最好证据——
     * 收件、研判、起草三步自动做完，第四步是留给人的一次停顿，发送那一步一步都轮不到。
     */
    @Test void drivingTheRealQQTreeStopsAtTheConfirmationNodeAndSendsNothing() throws Exception {
        var store = store();
        var declared = WorkflowLibrary.treeSpec(Path.of(".").toAbsolutePath().normalize(), "qq-reply-loop");
        assertNotNull(declared, "workflows/qq-reply-loop.json 里应当声明了这棵树");
        var tree = new TaskTree("qq-reply-loop", declared.version(), "回老师这条私信", declared.nodes());
        store.start("qq-drive", tree, "cli");

        var ran = new Ran();
        var tools = new ToolRegistry();
        tools.addAll(registry(ToolSpec.Risk.AUTO, ran,
            "qq_reply_accept", "qq_reply_intent", "qq_reply_draft", "qq_reply_example"));
        tools.addAll(registry(ToolSpec.Risk.CONFIRM, ran, "qq_reply_send"));

        // 假模型：这一步给了哪些工具就调第一个（一步一个工具，正是这两棵树的样子）。
        var model = new ChatModel() {
            @Override public ChatReply chat(String m, List<ChatMessage> messages, List<ToolSchema> available) {
                if (available.isEmpty()) return ChatReply.of("这一步没有工具可用");
                var first = available.get(0).name();
                if (first.equals("qq_reply_send"))
                    return new ChatReply("", List.of(new ToolCall("c", first,
                        "{\"id\":\"555\",\"text\":\"收到\",\"idempotencyKey\":\"qq-drive:n5\"}")), null, false);
                return new ChatReply("", List.of(new ToolCall("c", first, "{\"id\":\"555\"}")), null, false);
            }
        };

        var result = new TreeDriver(store, stage(model, tools), "用例", Clock.systemUTC())
            .drive("qq-drive", TreeDriver.Limits.defaults(), null);

        var onDisk = store.load("qq-drive").orElseThrow();
        assertEquals(TaskRun.Status.DONE, onDisk.states().get("n1"), "收件做完了");
        assertEquals(TaskRun.Status.DONE, onDisk.states().get("n3"), "起草做完了");
        assertEquals(TaskRun.Status.WAITING_APPROVAL, onDisk.states().get("n4"),
            "「等你确认」那一步必须停住：" + onDisk.states());
        assertEquals(TaskRun.Status.WAITING_MATERIAL, onDisk.states().get("n5"), "发送一步都轮不到");
        assertTrue(result.stop().contains("等你"), result.stop());
        assertEquals(List.of(), ran.calls.stream().filter(call -> call.startsWith("qq_reply_send")).toList(),
            "没确认之前一个字都不该发：" + ran.calls);

        // 人确认「这句可以发」之后把停下来那一步记成完成（这一步的执行者就是人），
        // 再 drive：这时才轮到发送；而它自己仍然需要人确认（CONFIRM 级，掌握度没攒够）。
        store.record(onDisk.advance(tree, "n4", TaskRun.Status.DONE).withDetail("n4", "你确认了这句可以发"), tree);
        var sent = new Ran();
        var second = new ToolRegistry();
        second.addAll(registry(ToolSpec.Risk.AUTO, sent,
            "qq_reply_accept", "qq_reply_intent", "qq_reply_draft", "qq_reply_example"));
        second.addAll(registry(ToolSpec.Risk.CONFIRM, sent, "qq_reply_send"));
        var after = new TreeDriver(store, stage(model, second), "用例", Clock.systemUTC())
            .drive("qq-drive", TreeDriver.Limits.defaults(), null);

        var finalRun = store.load("qq-drive").orElseThrow();
        assertEquals(TaskRun.Status.WAITING_APPROVAL, finalRun.states().get("n5"),
            "确认过「这一步可以做」不等于放行发送：它自己还得过一次确认：" + finalRun.states());
        assertEquals(List.of(), sent.calls.stream().filter(call -> call.startsWith("qq_reply_send")).toList(),
            "驱动器仍然没有替人发：" + sent.calls);
        assertTrue(after.stop().contains("等你"), after.stop());
        assertTrue(finalRun.result("n5").contains("要你确认"), "要写清是哪一次调用在等你：" + finalRun.result("n5"));
    }

    // ---- 崩一次也只发一条 --------------------------------------------------------------------------

    /** 掌握度攒够的驱动器：这里要知道「发送真的发生了」，才谈得上「没有发生第二次」。 */
    private TreeStep stageMastered(ChatModel model, ToolRegistry tools) {
        var mastered = new Mastery() {
            @Override public boolean mastered(String scenario) { return true; }
            @Override public int approvals(String scenario) { return 3; }
            @Override public void recordApproval(String scenario) { }
            @Override public void recordRefusal(String scenario) { }
        };
        return new TreeStep(model, "m", tools, new Gate(Gate.DENY_ALL), mastered, root.resolve("spill"));
    }

    /**
     * 发消息那一步：**发出去之后、记成完成之前**进程被杀，重开再推一次，只能有一条发出去。
     *
     * <p>这是整个驱动器最贵的一条不变量：状态落盘和副作用生效之间永远有一个窗口，
     * 所以「这一步已经做过」不能靠状态证明，只能靠回执表的幂等键证明
     * （{@code MessageInbox} 的 {@code qq_reply_receipt} 就是这么做的）。
     * 这里用一张和它同语义的假回执表：键在表里就不再发，返回「已经发过了」。
     *
     * <p>三件事一起被证到：意图先落盘（崩了看得出断在哪一步）、{@code recover()} 会把它收回来重做、
     * 而重做时幂等键没有变（{@code 任务编号:节点编号} 不含尝试次数），于是第二次副作用被挡住。
     */
    @Test void aQQSendNodeNeverSendsTwiceAcrossACrashAndResume() throws Exception {
        var store = store();
        var tree = new TaskTree("qq-send", 1, "回老师这条私信",
            List.of(step("n5", "真的发出去了", "t_send")));
        store.start("qq-resume", tree, "cli");

        // 假回执表 + 两本账：调了几次、真发了几条。差一，就是重发。
        var attempts = new ArrayList<String>();
        var sent = new ArrayList<String>();
        var receipts = new java.util.HashMap<String, String>();
        var tools = new ToolRegistry().add(ToolSpec.of("t_send")
            .description("对外发送（需要幂等键）")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("text", "string", "正文"),
                ToolSpec.Param.required("idempotencyKey", "string", "幂等键，任务:节点"))))
            .risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> {
                String key = JSON.readTree(arguments).path("idempotencyKey").asText("");
                attempts.add(key);
                if (receipts.containsKey(key))
                    return "同一个幂等键已经发过了（回执：" + receipts.get(key) + "），这次没有重发";
                receipts.put(key, "r-" + (sent.size() + 1));
                sent.add(key);
                return "已发出（回执：r-" + sent.size() + "）";
            })
            .build());

        // 键就是 任务编号:节点编号，驱动器把它写进提示词（另有一条用例专门看这件事）。
        var model = new ScriptedModel()
            .then(call("t_send", "{\"text\":\"收到\",\"idempotencyKey\":\"qq-resume:n5\"}"))
            .thenSay("发出去了");

        // 第一次：真的发了一条，然后「进程被杀」——完成没有写下去。
        var stepper = stageMastered(model, tools);
        TreeRunner.KeyedStep diesRightAfterSending = (node, key) -> {
            stepper.run(node, key);
            throw new AssertionError("进程在把「完成」写下去之前被杀");
        };
        assertThrows(Error.class, () -> new TreeDriver(store, diesRightAfterSending, "用例",
            Clock.systemUTC()).drive("qq-resume", TreeDriver.Limits.defaults(), null));

        assertEquals(List.of("qq-resume:n5"), sent, "第一步确实发出去了（否则这条用例什么也没证到）");
        assertEquals(TaskRun.Status.RUNNING, store.load("qq-resume").orElseThrow().states().get("n5"),
            "发出去之后、记完成之前被杀：现场必须留在盘上，才收得回来");

        // 重启：同一个节点被收回来重做。幂等键没变，于是回执表挡住了第二次发送。
        var after = new TreeDriver(store,
            stageMastered(new ScriptedModel()
                .then(call("t_send", "{\"text\":\"收到\",\"idempotencyKey\":\"qq-resume:n5\"}"))
                .thenSay("发出去了"), tools), "用例", Clock.systemUTC())
            .drive("qq-resume", TreeDriver.Limits.defaults(), null);

        assertEquals(2, attempts.size(), "工具被调了两次（崩前一次、恢复后一次）：" + attempts);
        assertEquals(1, sent.size(), "跨一次恢复也只能发出一条：" + sent);
        assertEquals(List.of("qq-resume:n5"), sent, "两次用的必须是同一个键，否则回执表认不出来");
        var finalRun = store.load("qq-resume").orElseThrow();
        assertEquals(TaskRun.Status.DONE, finalRun.states().get("n5"), finalRun.toString());
        assertTrue(after.finished());
    }

    // ---- 三个入口都有它 ----------------------------------------------------------------------------

    @Test void treeDriveToolIsRegisteredAtAutoRiskAndDrivesTheRun() throws Exception {
        var store = store();
        var tree = new TaskTree("brief", 1, "会前简报", List.of(
            new TaskTree.Node("n1", "收集材料", List.of(), List.of("t_one"), "拿到材料", TaskTree.Kind.SEQ),
            new TaskTree.Node("n2", "写简报", List.of("n1"), List.of("t_one"), "写完简报", TaskTree.Kind.SEQ)));
        store.start("brief-drive", tree, "workbench");

        var ran = new Ran();
        var model = new ScriptedModel()
            .then(call("t_one", "{}")).thenSay("材料拿到了")
            .then(call("t_one", "{}")).thenSay("简报写完了");
        var driver = new TreeDriver(store, stage(model, registry(ToolSpec.Risk.AUTO, ran, "t_one")),
            "智能体", Clock.systemUTC());

        var registry = new ToolRegistry();
        new TreeTools(store, root, driver).registerInto(registry);
        var tool = registry.find("tree_drive").orElseThrow(() -> new AssertionError("缺少 tree_drive"));
        assertEquals(ToolSpec.Risk.AUTO, tool.risk(), "tree_drive 只推进运行记录，真正的动作在各节点的工具里过门");
        assertTrue(tool.description().contains("确认"), "工具说明要讲清它会停在等你确认：" + tool.description());

        String text = tool.execute("{\"taskId\":\"brief-drive\",\"maxSteps\":5}");
        assertTrue(text.contains("2/2"), "工具要回报进度：" + text);
        assertTrue(text.contains("简报写完了"), "汇报里要带上每一步的结论：" + text);
        assertTrue(store.load("brief-drive").orElseThrow().finished());
    }

    @Test void driveTextRefusesToPretendWhenThisProcessHasNoDriver() {
        var tools = new TreeTools(store(), root);
        var failure = assertThrows(IllegalStateException.class,
            () -> tools.driveText("whatever", 3, 1));
        assertTrue(failure.getMessage().contains("没有驱动器"), failure.getMessage());
        assertTrue(failure.getMessage().contains("tree next"), "要告诉人还能怎么推进：" + failure.getMessage());
    }
}
