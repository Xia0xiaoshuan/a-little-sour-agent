package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.ContextEngine;
import life.spf.agent.Gate;
import life.spf.agent.Mastery;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolResult;
import life.spf.agent.ToolSpec;
import life.spf.agent.Transcript;
import life.spf.model.ChatModel;
import life.spf.model.ToolCall;
import life.spf.tree.TaskTree;
import life.spf.tree.TreeRunner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 把模型塞进工作树的一步：树说「现在轮到谁」，这里问模型「用这个节点声明的工具把它做完」。
 *
 * <p>为什么需要这一层：树以前只到「现在该做这一步」为止，真正动手的是人（或者握着工具的智能体）。
 * 于是每做一步都要人喊一句 {@code tree done}——树记住了结构，却没省下任何力气。
 * 这一层补的就是那口气：**一步的问题只问一步**，不把整棵树塞进对话，也不让它顺手做别的步。
 *
 * <p>四条边界，都是为了让「自动推进」不等于「自动放行」：
 * <ol>
 *   <li><b>工具只给这个节点声明的那些。</b>声明之外的调不动（注册表里就没有），
 *       于是「这一步越权做下一步的事」在结构上不成立。</li>
 *   <li><b>每一次工具调用照样过内核 {@link Gate}。</b>这里不新开一条执行路径，
 *       只是把 {@code AgentLoop} 的工具集合收窄；硬红线、永久禁止、风险档全都不变。</li>
 *   <li><b>需要人点头就地停下，绝不代点头。</b>本该「问人」的调用在这里一律不被批准，
 *       而是把节点判成「等你确认」并写清要等什么。掌握度攒够的场景仍然照旧放行——
 *       那是一次次人工批准攒下来的，不是驱动器自己给自己的授权。</li>
 *   <li><b>不挂工具的节点不是「一次自动执行」，而是一次停顿。</b>这是树里「等你确认」那一类节点的
 *       表达方式（{@code workflows/qq-reply-loop.json} 的 n4 就是这样），拿模型去跑它等于给它一条
 *       自动通过的路。</li>
 * </ol>
 */
public final class TreeStep implements TreeRunner.KeyedStep {

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    /** 一个节点里最多允许模型走几步工具调用。一步的活儿不该需要一长串调用；超了就当这一步没做成。 */
    public static final int DEFAULT_NODE_STEPS = 8;

    private static final String SYSTEM = """
        你是工作树的执行者，一次只做树里的一步。

        规则：
        1. 只做当前这一步，不要顺手做别的步，也不要替用户决定下一步做什么。
        2. 只能调用给你的那些工具；没有给你的工具，就当它不存在。
        3. 做完之后用一两句话写清「做出了什么」，并说明这一步的通过标准凭什么算满足。
        4. 做不成时直接说卡在哪、缺什么——不要编一个看起来成功的结果。
        5. 需要人先点头的事，把「要确认什么」写清楚，不要自己替人决定。
        """;

    private final ChatModel model;
    private final String modelId;
    private final ToolRegistry tools;
    private final Gate gate;
    private final Mastery mastery;
    private final Path spillDirectory;
    private final int nodeSteps;
    /** 当前角色允许哪些工具。角色白名单对「驱动一步」同样有效——不给它一条绕开权限的路。 */
    private final java.util.function.Predicate<String> allowed;

    public TreeStep(ChatModel model, String modelId, ToolRegistry tools, Gate gate, Mastery mastery,
                    Path spillDirectory) {
        this(model, modelId, tools, gate, mastery, spillDirectory, DEFAULT_NODE_STEPS, null);
    }

    public TreeStep(ChatModel model, String modelId, ToolRegistry tools, Gate gate, Mastery mastery,
                    Path spillDirectory, int nodeSteps) {
        this(model, modelId, tools, gate, mastery, spillDirectory, nodeSteps, null);
    }

    public TreeStep(ChatModel model, String modelId, ToolRegistry tools, Gate gate, Mastery mastery,
                    Path spillDirectory, java.util.function.Predicate<String> allowed) {
        this(model, modelId, tools, gate, mastery, spillDirectory, DEFAULT_NODE_STEPS, allowed);
    }

    /**
     * @param allowed 当前角色允许的工具（null 表示不按角色收窄，测试与无角色的入口用它）
     */
    public TreeStep(ChatModel model, String modelId, ToolRegistry tools, Gate gate, Mastery mastery,
                    Path spillDirectory, int nodeSteps, java.util.function.Predicate<String> allowed) {
        this.model = model;
        this.modelId = modelId;
        this.tools = tools == null ? new ToolRegistry() : tools;
        this.gate = gate == null ? new Gate(Gate.DENY_ALL) : gate;
        this.mastery = mastery == null ? Mastery.NONE : mastery;
        this.spillDirectory = spillDirectory;
        this.nodeSteps = Math.max(1, nodeSteps);
        this.allowed = allowed;
    }

    /** 有的进程（纯命令行 tree 命令、没有配模型的入口）根本驱动不了：说清楚，不假装能跑。 */
    public boolean usable() { return model != null; }

    @Override
    public TreeRunner.Outcome run(TaskTree.Node node, String idempotencyKey) throws Exception {
        if (model == null)
            return TreeRunner.Outcome.failed("这个进程没有可用的模型，驱动不了这一步（在工作台里跑，或配好模型再来）");

        var declared = new ArrayList<ToolSpec>();
        for (String name : node.capability()) {
            var spec = tools.find(name);
            if (spec.isEmpty())
                return TreeRunner.Outcome.failed("这一步要用「" + name + "」，但当前进程没有这个工具"
                    + "（插件没装、或者当前角色没有它），所以这一步做不了");
            if (allowed != null && !allowed.test(name))
                return TreeRunner.Outcome.failed("当前角色没有「" + name + "」这个工具，这一步做不了"
                    + "（角色白名单对驱动器同样有效：驱动一步不等于放开权限）");
            // 静态判定也走同一道门：永久禁止的工具连试都不试，理由原样写进结论。
            var decision = gate.decide(spec.get(), "{}");
            if (decision.verdict() == Gate.Verdict.DENY)
                return TreeRunner.Outcome.failed("内核风险门否决了这一步：" + decision.reason()
                    + "（未执行，也不会自动重试）");
            declared.add(spec.get());
        }

        if (declared.isEmpty()) {
            // 不挂工具 = 一次停顿，不是一次自动执行（群里发不发、这份东西要不要交，只有人知道）。
            // 这一步的「执行者」就是人：所以下一步是把它记成完成，不是点「放行」——
            // 放行只是把它放回可执行，驱动器再跑一次仍然会停在这里。
            return TreeRunner.Outcome.waiting("这一步不挂工具，是留给你的一次停顿：" + node.accept()
                + "。驱动不会替你点头。下一步：确认之后把它记成完成（工作台「标记完成」，"
                + "或 tree done <任务编号> " + node.id() + " \"确认了什么\"），再 drive 一次就接着做");
        }

        var trace = new ArrayList<Trace>();
        var blocked = new ArrayList<Blocked>();
        var asked = new ArrayList<String[]>();
        var narrowed = new ToolRegistry();
        for (var spec : declared) narrowed.add(watched(spec, trace, idempotencyKey));

        // 本该问人的调用：在这里一律不批准，只记下「要问什么」。
        // 掌握度不动它：驱动器没有替人拒绝，就不该把人工攒下的批准次数清零。
        var driveGate = new Gate((tool, arguments, reason) -> {
            asked.add(new String[] {tool, arguments, reason});
            return false;
        }, standing(mastery));

        var loop = new AgentLoop(model, narrowed, driveGate, Transcript.inMemory(), ContextEngine.of(SYSTEM),
            new AgentLoop.Config(nodeSteps, 0, 8_000), spillDirectory);
        loop.parallelTools(false);
        loop.listener(new AgentLoop.Listener() {
            @Override public void onBlocked(ToolCall call, String reason, String kind) {
                blocked.add(new Blocked(call.name(), reason, kind));
            }
        });

        AgentLoop.Outcome produced;
        try {
            produced = loop.run("tree/" + idempotencyKey, modelId, prompt(node, idempotencyKey));
        } catch (Exception failure) {
            return TreeRunner.Outcome.failed("问模型/调工具的时候出错：" + describe(failure));
        }
        if (produced == null) return TreeRunner.Outcome.failed("模型没有返回结果");
        String said = produced.text() == null ? "" : produced.text().strip();

        // 1) 需要人：先看这一条。它排在最前面，因为「被否决」和「做不成」都不是它的名字。
        if (!asked.isEmpty()) {
            String[] first = asked.get(0);
            return TreeRunner.Outcome.waiting("这一步要你确认：" + first[0] + " " + abbreviate(first[1], 200)
                + " —— " + first[2] + "。这一步没有执行。下一步：这次调用得你点头——在对话里让它做这一步"
                + "（你当场确认），批准过的同类调用攒够次数之后驱动才能自己做；或者你亲手做完再标记完成");
        }
        // 2) 被内核风险门否决：判失败、原因可见、不重试（失败节点不会再次出现在可执行里）。
        for (var veto : blocked) {
            if ("denied".equals(veto.kind()))
                return TreeRunner.Outcome.failed("内核风险门否决了这一步：" + veto.reason()
                    + "（未执行，也不会自动重试）");
        }
        // 3) 工具自己失败：失败原因原样留下，别把它说成「做完了」。
        for (var item : trace) {
            if (!item.ok()) return TreeRunner.Outcome.failed("工具「" + item.tool() + "」失败：" + item.detail());
        }
        // 4) 一个工具都没调：这一步什么都没做成。
        if (trace.isEmpty()) {
            boolean confirmTier = declared.stream().anyMatch(spec -> spec.risk() == ToolSpec.Risk.CONFIRM);
            if (confirmTier)
                return TreeRunner.Outcome.waiting("这一步要用 " + String.join("、", node.capability())
                    + "，它会改磁盘或对外发东西，没有你的确认驱动不会替你动。下一步：这一步得你点头——"
                    + "在对话里让它做（你当场确认），或者你亲手做完再标记完成"
                    + (said.isBlank() ? "" : "。模型说：" + abbreviate(said, 300)));
            return TreeRunner.Outcome.failed("模型没有调用任何工具，这一步没有做"
                + (said.isBlank() ? "" : "：" + abbreviate(said, 400)));
        }
        // 5) 工具有成功调用：这一步算过，结论 = 模型说清了什么（说不清就给出工具结果摘要）。
        return TreeRunner.Outcome.done(said.isBlank() ? summary(trace) : said);
    }

    /**
     * 给模型的那句话：一步的目标、通过标准、幂等键、以及它能用的工具。
     *
     * <p>幂等键必须给它：{@code qq_reply_send} 这类工具要拿它去重，而「重跑同一步用同一个键」
     * 是崩溃重放时唯一能被证明的事。
     */
    private static String prompt(TaskTree.Node node, String idempotencyKey) {
        var text = new StringBuilder("现在只做这一步：\n  ").append(node.goal());
        if (!node.accept().isBlank()) text.append("\n通过标准：").append(node.accept());
        text.append("\n幂等键：").append(idempotencyKey)
            .append("（需要幂等键的工具请原样传这个值；重跑同一步必须用同一个键）");
        if (!node.capability().isEmpty())
            text.append("\n这一步能用的工具只有：").append(String.join("、", node.capability()));
        text.append("\n\n做完用一两句话说明：做出了什么、通过标准凭什么算满足。");
        return text.toString();
    }

    /**
     * 一次真实工具调用的记录：这一步到底动没动手、成没成，从包装层如实得知，不靠猜结果文本。
     *
     * <p>为什么包装而不是读结果字符串：工具失败与「工具返回了一段说失败的文字」在文本上长得很像，
     * 猜错一次就会把失败记成成功——那正是崩溃恢复最不能接受的错。
     *
     * <p>顺手在这里守住幂等键：需要 {@code idempotencyKey} 的工具（发消息那类），
     * 传进来的键必须**就是**这一步的键。换了键，「这一步已经做过」在库里就查不到，
     * 重放时消息会再发一遍——那不是模型的小失误，是重复发送。
     */
    private static ToolSpec watched(ToolSpec spec, List<Trace> trace, String expectedKey) {
        return ToolSpec.of(spec.name())
            .description(spec.description())
            .parameters(spec.parameters())
            .risk(spec.risk())
            .maxResultChars(spec.maxResultChars())
            .imageHandler(arguments -> {
                String wrongKey = wrongKey(spec, arguments, expectedKey);
                if (wrongKey != null) {
                    trace.add(new Trace(spec.name(), false, wrongKey));
                    throw new IllegalArgumentException(wrongKey);
                }
                try {
                    var result = spec.result(arguments);
                    trace.add(new Trace(spec.name(), true, result == null ? "" : result.text()));
                    return result == null ? ToolResult.of("") : result;
                } catch (Exception failure) {
                    trace.add(new Trace(spec.name(), false, describe(failure)));
                    throw failure;
                }
            })
            .build();
    }

    /** 这个工具要不要幂等键（声明里 required 含 {@code idempotencyKey}）。 */
    private static boolean needsKey(ToolSpec spec) {
        if (!(spec.parameters().get("required") instanceof java.util.Collection<?> names)) return false;
        for (Object name : names) if ("idempotencyKey".equals(String.valueOf(name))) return true;
        return false;
    }

    /** 键不对就说清为什么不对；对就返回 null。 */
    private static String wrongKey(ToolSpec spec, String arguments, String expected) {
        if (!needsKey(spec)) return null;
        String given;
        try {
            given = JSON.readTree(arguments).path("idempotencyKey").asText("");
        } catch (Exception unreadable) {
            return "参数不是合法 JSON，幂等键无从核对：" + abbreviate(arguments, 200);
        }
        if (expected.equals(given)) return null;
        return "幂等键必须是「" + expected + "」，这次给的是「" + given
            + "」——换个键就等于没有去重，重放时这一步会被再做一遍；所以这次没有执行";
    }

    /**
     * 驱动器看到的掌握度：能不能直接放行照旧（那是人工批准攒出来的），
     * 但**拒绝不计**——驱动器没有替人拒绝，就不该把人工的批准记录清零。
     */
    private static Mastery standing(Mastery real) {
        return new Mastery() {
            @Override public boolean mastered(String scenario) { return real.mastered(scenario); }
            @Override public int approvals(String scenario) { return real.approvals(scenario); }
            @Override public void recordApproval(String scenario) { real.recordApproval(scenario); }
            @Override public void recordRefusal(String scenario) { /* 驱动器不代人行拒绝 */ }
        };
    }

    private static String summary(List<Trace> trace) {
        var out = new ArrayList<String>();
        for (var item : trace) out.add("「" + item.tool() + "」成功：" + abbreviate(item.detail(), 240));
        return String.join("；", out);
    }

    private static String describe(Exception failure) {
        return failure.getClass().getSimpleName()
            + (failure.getMessage() == null ? "" : " " + failure.getMessage());
    }

    private static String abbreviate(String value, int limit) {
        if (value == null) return "";
        String text = value.strip();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    private record Trace(String tool, boolean ok, String detail) { }

    private record Blocked(String tool, String reason, String kind) { }
}
