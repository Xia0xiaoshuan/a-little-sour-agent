package life.spf;

import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.*;

/**
 * Lets the user point the agent at a folder and have it work and develop there. Selecting a workspace
 * is persisted (survives restart). A natural-language instruction is turned by the model into a short
 * plan of workspace tool steps (list/read = AUTO, write/run = CONFIRM) and proposed through an
 * {@link ActionLoop} scoped to that folder — so reads run immediately, while every write and command
 * waits for the user's confirmation and the whole thing is path-guarded inside the folder.
 *
 * <p>Mastery still applies: once a scenario is approved enough times its CONFIRM steps self-confirm.
 * The model only plans; execution, gating and path safety are deterministic Java.
 */
public final class WorkspaceAgent {
    private static final String KEY = "@workspace";
    private final LifeTwinRuntime runtime;
    private final Path project;
    private final Path data;
    private final Workbench.ChatModel model;
    private final ObjectMapper json = new ObjectMapper();

    public WorkspaceAgent(LifeTwinRuntime runtime, Path project, Path data, Workbench.ChatModel model) {
        this.runtime = runtime;
        this.project = project;
        this.data = data;
        this.model = model;
    }

    public record Selected(String path, boolean ok, String detail) {}
    public record Planned(String planId, String goal, List<StepView> steps, String note) {}
    public record StepView(int seq, String tool, String arguments, String risk, String state, String result) {}

    /** The folder the agent currently works in, or null if none selected yet. */
    public String current() throws Exception {
        // 不再 synchronized (runtime)：锁的对象是存储 owner，Memory 每个方法自己就在它的监视器里。
        String scope = runtime.store().projectScope(project.toString());
        return runtime.store().latest(scope, KEY).map(Memory.Fact::body).orElse(null);
    }

    /** Select a folder as the workspace. Validates it is an existing directory, then persists it. */
    public Selected select(String folder) throws Exception {
        if (folder == null || folder.isBlank()) return new Selected(folder, false, "请输入文件夹路径");
        Path dir;
        try { dir = Path.of(folder.trim()).toRealPath(); }
        catch (Exception bad) { return new Selected(folder, false, "路径不存在或无法访问: " + folder); }
        if (!Files.isDirectory(dir)) return new Selected(folder, false, "不是文件夹: " + folder);
        String scope = runtime.store().projectScope(project.toString());
        int v = runtime.store().latest(scope, KEY).map(Memory.Fact::version).orElse(0);
        runtime.store().append(scope, KEY, v, dir.toString(), "local user", "workspace");
        return new Selected(dir.toString(), true, "已选定工作区");
    }

    /** Turn an instruction into a gated plan inside the current workspace and run the AUTO steps. */
    public Planned act(String modelId, String instruction) throws Exception {
        return act(modelId,instruction,"");
    }

    public Planned act(String modelId,String instruction,String previous) throws Exception {
        String folder = current();
        if (folder == null) throw new IllegalStateException("还没有选定工作区文件夹");
        if (instruction == null || instruction.isBlank()) throw new IllegalArgumentException("请说明要做什么");
        var tools = new WorkspaceTools(Path.of(folder));
        try (var loop = new ActionLoop(runtime.database(), tools.registry(), WorkspaceTools.POLICY)) {
            String context = "";
            if (!previous.isBlank()) {
                var prior = scopedPlan(loop, folder, previous);
                var evidence = new StringBuilder(prior.goal());
                for (var step : view(loop, previous, prior.state()).steps())
                    evidence.append("\n").append(step.tool()).append(" ").append(step.state()).append(": ").append(step.result());
                context = evidence.substring(0, Math.min(16000, evidence.length()));
            }
            var steps = planSteps(modelId, folder, instruction, tools, context);
            if (steps.isEmpty()) throw new IllegalStateException("模型没有给出可执行步骤");
            var plan = loop.propose(Path.of(folder), instruction, steps);
            var run = loop.run(plan.id()); // AUTO steps execute; first CONFIRM step blocks
            return view(loop, plan.id(), run.state());
        }
    }

    /** Confirm every pending CONFIRM step of a plan and run it (builds mastery toward autonomy). */
    public Planned confirm(String planId) throws Exception {
        String folder = current();
        if (folder == null) throw new IllegalStateException("还没有选定工作区文件夹");
        var tools = new WorkspaceTools(Path.of(folder));
        try (var loop = new ActionLoop(runtime.database(), tools.registry(), WorkspaceTools.POLICY)) {
            scopedPlan(loop,folder,planId);
            for (var s : loop.steps(planId))
                if ("proposed".equals(s.state()) && s.risk() == ActionLoop.Risk.CONFIRM) { loop.confirm(planId, s.seq()); break; }
            var run = loop.run(planId);
            return view(loop, planId, run.state());
        }
    }

    private ActionLoop.Plan scopedPlan(ActionLoop loop,String folder,String id) throws Exception {
        var plan = loop.plan(id);
        if (!plan.project().equals(runtime.store().projectScope(folder)))
            throw new IllegalArgumentException("计划属于其他工作区");
        return plan;
    }

    /** Ask the model for a step plan using the workspace listing as grounding. */
    private List<ActionLoop.StepRequest> planSteps(String modelId, String folder, String instruction, WorkspaceTools tools,String context) throws Exception {
        String listing;
        try { listing = tools.list(""); } catch (Exception e) { listing = "(无法列出)"; }
        String evidence = "工作区文件夹: " + folder + "\n顶层内容:\n" + listing
            + "\n上一轮目标与执行结果：" + context + "\n可用工具: list(相对路径), read-file(相对路径[:起-止]), write-file(路径|内容), run-command(命令行)。";
        String reply = model.answer(modelId, evidence, "逐轮完成开发任务。修改已有代码前先读取相关源码，需要依据读取结果安排的修改留到下一轮，修改后验证。当前要求：" + instruction
            + "\n只输出一个 JSON 数组，每个元素 {\"tool\":..., \"arguments\":..., \"rationale\":...}。"
            + "写文件用 write-file，参数是 路径|完整内容；跑测试/命令用 run-command。不要输出 Markdown 围栏或解释。");
        String clean = reply.strip().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        var out = new ArrayList<ActionLoop.StepRequest>();
        JsonNode arr = json.readTree(clean);
        if (!arr.isArray()) throw new IllegalStateException("模型未返回步骤数组");
        for (JsonNode n : arr) {
            String tool = n.path("tool").asText("");
            if (tool.isBlank()) continue;
            out.add(new ActionLoop.StepRequest(tool, n.path("arguments").asText(""),
                n.path("rationale").asText(""), "workspace:" + tool));
        }
        return out;
    }

    private Planned view(ActionLoop loop, String planId, String planState) throws Exception {
        var views = new ArrayList<StepView>();
        boolean pending = false;
        for (var s : loop.steps(planId)) {
            views.add(new StepView(s.seq(), s.tool(), s.arguments(), s.risk().name(), s.state(),
                s.result() == null ? "" : (s.result().length() > 2000 ? s.result().substring(0, 2000) + "…" : s.result())));
            if ("proposed".equals(s.state()) && s.risk() == ActionLoop.Risk.CONFIRM) pending = true;
        }
        String note = pending ? "有步骤需要你确认后才会执行（写文件 / 运行命令）。"
            : "done".equals(planState) ? "已全部执行完成。" : "计划状态: " + planState;
        return new Planned(planId, loop.plan(planId).goal(), views, note);
    }

    private life.spf.ext.Store workspaceDb() { return runtime.database(); }
}
