package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.tree.RunStore;
import life.spf.tree.TaskRun;
import life.spf.tree.TaskTree;
import life.spf.tree.TreeDriver;
import life.spf.tree.TreeRunner;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 工作树（任务树）的入口：让智能体、工作台和命令行操作同一份运行记录。
 *
 * <p>为什么要做成工具而不是又一套接口：工作树的核心是**跨轮次、跨重启地把一件事做完**。
 * 做完一步的主体是智能体自己（它才是握着工具的那一方），内核负责的是「现在轮到谁、
 * 这一步凭什么算过、崩溃之后从哪接上」。于是这里只暴露这几件事：
 * <ol>
 *   <li>{@code tree_start} —— 把做法钉成一棵树，开一条运行记录；</li>
 *   <li>{@code tree_next} —— 现在该做哪一步（顺便把上次崩溃留下的节点收回来）；</li>
 *   <li>{@code tree_step} —— 这一步的结果（完成／失败／等人／重做／放行）；</li>
 *   <li>{@code tree_drive} —— 让驱动器自己往前推，不必每一步都由人喊一句 done；</li>
 *   <li>{@code tree_list} / {@code tree_show} —— 跑到哪了、为什么停、下一步做什么。</li>
 * </ol>
 *
 * <p>大部分是 {@link ToolSpec.Risk#AUTO}：它们只改数据目录里的运行记录，不碰项目文件、不发消息。
 * {@code tree_drive} 也是 AUTO：它推进的是记录，真正有后果的动作仍然发生在各节点自己的工具调用里，
 * 照样过风险门——驱动一步的模型只能用该节点声明的工具，需要人点头的调用一律停在「等你确认」。
 * 这样「树」就不会变成一条绕过审批的暗道。
 */
final class TreeTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 运行记录里的时间戳：只到秒，文件名和记录里都好读。 */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final RunStore store;
    private final Path projectRoot;
    /** 驱动器；没有模型/没有工具的进程（纯命令行入口）为 null，此时 tree_drive 会说明为什么驱动不了。 */
    private final TreeDriver driver;

    TreeTools(Path dataDir, Path projectRoot) {
        this(new RunStore(dataDir), projectRoot, null);
    }

    TreeTools(RunStore store, Path projectRoot) {
        this(store, projectRoot, null);
    }

    TreeTools(Path dataDir, Path projectRoot, TreeDriver driver) {
        this(new RunStore(dataDir), projectRoot, driver);
    }

    TreeTools(RunStore store, Path projectRoot, TreeDriver driver) {
        this.store = store;
        this.projectRoot = projectRoot;
        this.driver = driver;
    }

    /** 换一个驱动器：命令行入口先开智能体（模型 + 工具 + 风险门），再把驱动器接进来。 */
    TreeTools withDriver(TreeDriver value) { return new TreeTools(store, projectRoot, value); }

    void registerInto(ToolRegistry target) {
        target
            .add(ToolSpec.of("tree_list")
                .description("列出所有工作树运行记录：任务编号、目标、进度、以及「为什么停在这里」。"
                    + "要接着做某件事时先看它，别凭记忆重建上下文。")
                .risk(ToolSpec.Risk.AUTO)
                .handler(arguments -> listText())
                .build())
            .add(ToolSpec.of("tree_show")
                .description("看一条工作树运行记录的全文：每个节点的状态、尝试过几次、结论，以及完整流水。"
                    + "汇报进展、解释「为什么没做完」时用它，不要靠回忆。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("taskId", "string", "任务编号，先用 tree_list 查看"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(16_000)
                .handler(arguments -> showText(requiredTaskId(arguments)))
                .build())
            .add(ToolSpec.of("tree_start")
                .description("把一件事拆成工作树并开始一次运行。节点按顺序依赖前一步；"
                    + "可以按已有的工作流（workflows/*.json）建，也可以直接给一串子目标。"
                    + "建完之后用 tree_next 拿下一步，做完用 tree_step 记结果。"
                    + "只有需要跨多轮、可能被打断的长任务才值得建树；一次就能做完的事直接做。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("goal", "string", "这件事最终要交付什么，写给人看"),
                    ToolSpec.Param.optional("workflow", "string",
                        "用哪个工作流的步骤建树（先用 workflow_list 查看）；给了它就不用给 steps"),
                    ToolSpec.Param.optional("steps", "array",
                        "子目标清单，按顺序给，每项一句话；给了它就不用给 workflow"),
                    ToolSpec.Param.optional("taskId", "string",
                        "任务编号；留空自动生成（树名-时间戳）。同一个编号只能有一条运行记录"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> {
                    var args = JSON.readTree(arguments);
                    String goal = args.path("goal").asText("").strip();
                    if (goal.isEmpty()) throw new IllegalArgumentException("需要 goal：这件事最终要交付什么");
                    return startText(goal, args.path("workflow").asText(""),
                        textList(args.path("steps")), args.path("taskId").asText(""));
                })
                .build())
            .add(ToolSpec.of("tree_next")
                .description("取这条运行里现在该做的节点（可能多个），带上子目标、通过标准、需要的工具和幂等键。"
                    + "打开运行记录时会把上次执行中断的节点自动收回，所以重启之后先调它就能接着做。"
                    + "返回里还带一句「为什么停在这里 / 下一步做什么」。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("taskId", "string", "任务编号"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> nextText(requiredTaskId(arguments)))
                .build())
            .add(ToolSpec.of("tree_step")
                .description("给某一步记结果。action 只能是："
                    + "done（这一步做完了，detail 写清做出什么）、"
                    + "fail（做不成，detail 写清为什么）、"
                    + "wait（需要用户确认或缺材料，停下等人）、"
                    + "retry（把失败或崩过的节点放回可执行，自动尝试次数清零）、"
                    + "approve（用户确认之后放行一个等待中的节点）。"
                    + "每记一次都会立刻落盘，并且同时写一份人读的运行记录。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("taskId", "string", "任务编号"),
                    ToolSpec.Param.required("node", "string", "节点编号，tree_next 会给"),
                    ToolSpec.Param.required("action", "string", "done / fail / wait / retry / approve"),
                    ToolSpec.Param.optional("detail", "string",
                        "结论：做完了什么，或为什么做不成。会写进运行记录，重开之后仍然查得到"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> {
                    var args = JSON.readTree(arguments);
                    return stepText(args.path("taskId").asText(""), args.path("node").asText(""),
                        args.path("action").asText(""), args.path("detail").asText(""));
                })
                .build())
            .add(ToolSpec.of("tree_drive")
                .description("让驱动器把这条运行自己往前推：树说轮到哪个节点，就去问模型用这个节点声明的工具做完它，"
                    + "做完记进运行记录，接着推下一个，直到推不动为止。"
                    + "三种情况会停下并把原因写进记录：需要你确认（它不会替你点头）、有节点失败、"
                    + "或者本次步数/时间预算用完。中途被打断也不会坏：已完成的不会重做，断在半路的那一步下次接着做。"
                    + "只有「一步已经不用你盯」的长任务才需要它——一步就能做完的事直接做。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("taskId", "string", "任务编号，先用 tree_list 查看"),
                    ToolSpec.Param.optional("maxSteps", "integer",
                        "这次最多推进几个节点（默认 " + AGENT_DRIVE_STEPS + "；一步要问一次模型，别一次推太多）"),
                    ToolSpec.Param.optional("maxMinutes", "integer",
                        "这次最多花几分钟（默认 " + AGENT_DRIVE_MINUTES + "）"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(12_000)
                .handler(arguments -> {
                    var args = JSON.readTree(arguments);
                    String taskId = args.path("taskId").asText("").strip();
                    if (taskId.isEmpty()) throw new IllegalArgumentException("需要 taskId，先用 tree_list 查看");
                    return driveText(taskId,
                        args.path("maxSteps").asInt(AGENT_DRIVE_STEPS),
                        args.path("maxMinutes").asInt(AGENT_DRIVE_MINUTES));
                })
                .build());
    }

    /**
     * 智能体工具里的缺省预算比命令行小：这一步是**同步**的，一次工具调用把整轮对话顶住，
     * 二十步就是十几分钟没有人说话。命令行/工作台可以给大一点，因为那里等待是可见的。
     */
    private static final int AGENT_DRIVE_STEPS = 5;
    private static final int AGENT_DRIVE_MINUTES = 5;

    // ---- Tools -----------------------------------------------------------------------------------

    /** 工具入口与命令行入口共用同一段文字：两边看到的东西必须一模一样，否则用户会以为它们不是一件事。 */
    String listText() throws Exception {
        var runs = store.all();
        if (runs.isEmpty()) return "还没有任何工作树运行记录（" + store.runsDir() + "）。要开一条用 tree_start。";
        var out = new StringBuilder("共 " + runs.size() + " 条工作树运行记录：\n");
        for (var run : runs) {
            TaskTree tree;
            try {
                tree = store.treeOf(run);
            } catch (Exception missing) {
                out.append("\n• ").append(run.taskId()).append("｜").append(run.goal())
                    .append("｜打不开：").append(missing.getMessage());
                continue;
            }
            out.append("\n• ").append(store.summary(run, tree));
        }
        out.append("\n\n要看细节用 tree_show，接着做用 tree_next。");
        return out.toString();
    }

    String showText(String taskId) throws Exception {
        var run = store.open(taskId);
        return store.report(run, store.treeOf(run));
    }

    /**
     * 崩溃恢复的可见形态：打开一条运行，并报出这次收回了哪些节点、它们去了哪儿。
     *
     * <p>「重启就能接着做」如果不说出来，用户看到的变化只是状态从「执行中」变成「可执行」，
     * 既不知道发生过什么，也不知道还能不能再崩一次。
     */
    String openText(String taskId) throws Exception {
        var before = store.load(taskId).orElse(null);
        var run = store.open(taskId);
        var tree = store.treeOf(run);
        var out = new StringBuilder("已打开运行记录 ").append(run.taskId()).append('\n');
        if (before == null) {
            out.append("（这份记录上次读不出来，已按收回后的状态显示）\n");
        } else {
            boolean any = false;
            for (var node : tree.nodes()) {
                if (before.states().get(node.id()) != TaskRun.Status.RUNNING) continue;
                var now = run.states().get(node.id());
                if (now == TaskRun.Status.RUNNING) continue;
                any = true;
                out.append("  收回 ").append(node.id()).append(" → ").append(TaskRun.label(now))
                    .append("：").append(run.result(node.id())).append('\n');
            }
            if (!any) out.append("  没有上次中断的节点，可以按下面的进度接着做。\n");
        }
        out.append('\n').append(run.describe(tree));
        out.append('\n').append(TreeRunner.verdict(tree, run));
        return out.toString();
    }

    String startText(String goal, String workflow, List<String> steps, String taskId) throws Exception {
        TaskTree tree;
        String source = taskId == null ? "" : taskId.strip();
        if (workflow != null && !workflow.isBlank()) {
            tree = fromWorkflow(projectRoot, workflow.strip(), goal);
        } else if (steps != null && !steps.isEmpty()) {
            tree = fromGoals(goal, steps);
        } else {
            throw new IllegalArgumentException("需要 workflow（用已有工作流的步骤）或 steps（一串子目标），两选一");
        }
        var problems = tree.problems();
        if (!problems.isEmpty()) throw new IllegalArgumentException("这棵树还不能跑：" + String.join("；", problems));

        if (source.isEmpty()) source = tree.id() + "-" + LocalDateTime.now().format(STAMP);
        var run = store.start(source, tree, "agent");
        var out = new StringBuilder("已开始工作树运行：").append(source).append('\n');
        out.append("目标：").append(goal).append('\n');
        out.append("工作树：").append(tree.id()).append(" v").append(tree.version())
            .append("，").append(tree.nodes().size()).append(" 个节点\n");
        for (var node : tree.nodes()) out.append("  ").append(node.id()).append("  ").append(node.goal()).append('\n');
        out.append("\n").append(TreeRunner.verdict(tree, run));
        out.append("\n下一步：用 tree_next 取现在该做的节点。");
        return out.toString();
    }

    String nextText(String taskId) throws Exception {
        // open() 会先把上次断在执行中的节点收回来：重启之后这一句就是「接着做」的全部。
        var run = store.open(taskId);
        var tree = store.treeOf(run);
        var ready = run.ready(tree);
        var out = new StringBuilder();
        if (ready.isEmpty()) {
            out.append("现在没有可执行的节点。\n");
        } else {
            out.append("现在该做 ").append(ready.size()).append(" 个节点：\n");
            for (var id : ready) {
                var node = tree.node(id);
                out.append("\n• ").append(id).append("  ").append(node.goal()).append('\n');
                out.append("  通过标准：").append(node.accept()).append('\n');
                if (!node.capability().isEmpty())
                    out.append("  需要的工具：").append(String.join("、", node.capability())).append('\n');
                if (run.attemptOf(id) > 0)
                    out.append("  已经试过 ").append(run.attemptOf(id)).append(" 次\n");
                out.append("  幂等键：").append(run.idempotencyKey(id))
                    .append("（重跑同一步沿用同一个键，外部副作用要靠它去重）\n");
            }
        }
        out.append("\n").append(TreeRunner.verdict(tree, run));
        out.append("\n做完之后用 tree_step 记结果（action=done 或 fail 或 wait）。");
        return out.toString();
    }

    String stepText(String taskId, String nodeId, String action, String detail) throws Exception {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("需要 taskId");
        if (nodeId == null || nodeId.isBlank()) throw new IllegalArgumentException("需要 node（节点编号，tree_next 会给）");
        String verb = action == null ? "" : action.strip().toLowerCase(java.util.Locale.ROOT);
        String why = detail == null ? "" : detail.strip();

        var run = store.open(taskId.strip());
        var tree = store.treeOf(run);
        if (tree.node(nodeId.strip()) == null)
            throw new IllegalArgumentException("这棵树里没有节点 " + nodeId + "。现有：" + String.join("、",
                tree.nodes().stream().map(TaskTree.Node::id).toList()));

        String node = nodeId.strip();
        TaskRun updated = switch (verb) {
            case "done" -> run.advance(tree, node, TaskRun.Status.DONE).withDetail(node, why);
            case "fail" -> run.advance(tree, node, TaskRun.Status.FAILED).withDetail(node, why);
            case "wait" -> run.advance(tree, node, TaskRun.Status.WAITING_APPROVAL).withDetail(node, why);
            case "retry" -> run.retry(tree, node);
            case "approve" -> run.approve(tree, node);
            default -> throw new IllegalArgumentException(
                "action 只能是 done、fail、wait、retry、approve，收到：" + action);
        };
        store.saveWithRecord(updated, tree);

        var out = new StringBuilder("已记下：").append(node).append(" → ")
            .append(TaskRun.label(updated.states().get(node))).append('\n');
        if (!why.isBlank() && !verb.equals("retry") && !verb.equals("approve"))
            out.append("结论：").append(why).append('\n');
        out.append('\n').append(updated.describe(tree));
        out.append('\n').append(TreeRunner.verdict(tree, updated));
        if (!updated.ready(tree).isEmpty())
            out.append("\n下一步：用 tree_next 取下一个节点。");
        return out.toString();
    }

    // ---- 驱动器 ----------------------------------------------------------------------------------

    /**
     * 让驱动器自己往前推。命令行、工作台、智能体工具共用这一段文字：三处看到的必须是同一件事。
     *
     * <p>没有驱动器（没有模型、或没有工具表的入口）时**明确说清**，不静默退化成「什么也没做」：
     * 用户点了一下「往前推」，界面回一句「已更新」而实际一步没走，比报错更糟。
     */
    String driveText(String taskId, int maxSteps, int maxMinutes) throws Exception {
        if (driver == null)
            throw new IllegalStateException("这个进程没有驱动器（没有可用模型或没有工具），"
                + "推不动任何一步。在工作台里点「让它自己往前推」，或者用 tree next / tree step 手动推进");
        var limits = new TreeDriver.Limits(Math.max(1, maxSteps),
            java.time.Duration.ofMinutes(Math.max(1, maxMinutes)));
        var result = driver.drive(taskId, limits, null);
        var out = new StringBuilder(result.text());
        if (!result.run().ready(store.treeOf(result.run())).isEmpty())
            out.append("\n下一步：再 drive 一次，或者用 tree_next 看现在轮到谁。");
        return out.toString();
    }

    /** 取消一条正在驱动的运行（同一进程内）。没有在驱动就照实说，不假装取消成功。 */
    /**
     * 取消一条正在驱动的运行。信号只在**本进程**内有效（见 {@link TreeDriver} 的说明）：
     * 工作台的「叫停」和这条 HTTP 入口天然在同一个进程里，所以它们真的叫得停；
     * 跨进程的停法是关窗口 / Ctrl-C，由 {@code recover} 兜底。
     */
    static String cancelText(RunStore store, String taskId) {
        if (!TreeDriver.cancel(store, taskId))
            throw new IllegalStateException("这条运行现在没有在驱动，没什么可取消的（它已经停着了）。"
                + "如果它是由另一个进程（另一个命令行窗口、或别处的工作台）推着的，这里叫不停它："
                + "那个进程关掉就好——已完成的不会重做，断在执行中的那一步下次 drive 会先被收回来");
        return "已通知驱动器停止：它会在当前这一步之后停下。已完成的节点不会重做，"
            + "下次 drive 会接着做——记录不会因为取消而变坏。";
    }

    // ---- 工具参数解析 ------------------------------------------------------------------------------

    private static String requiredTaskId(String argumentsJson) throws Exception {
        String taskId = JSON.readTree(argumentsJson).path("taskId").asText("").strip();
        if (taskId.isEmpty()) throw new IllegalArgumentException("需要 taskId，先用 tree_list 查看");
        return taskId;
    }


    // ---- 建树 ------------------------------------------------------------------------------------

    /**
     * 同上，但不带实例状态：工作台的新建入口也走这一条，两处建出来的树必须一样。
     *
     * <p>两条来源，同一条入口：文件里声明了 {@code nodes} 就按它建（学习回路就是这样——
     * 它有分叉、有「等你确认」这一等状态，一步一个节点的线性映射表达不了）；
     * 没声明就退回「工作流的每一步就是一个节点」。
     * 两种形态住在同一个目录里，`tree start <名字>` 对两者一视同仁。
     */
    static TaskTree fromWorkflow(Path projectRoot, String workflow, String goal) throws Exception {
        var declared = WorkflowLibrary.treeSpec(projectRoot, workflow);
        if (declared != null) {
            String why = goal == null || goal.isBlank()
                ? (declared.description().isBlank() ? workflow : declared.description()) : goal;
            return new TaskTree(safeTreeId(workflow, workflow), declared.version(), why, declared.nodes());
        }
        var catalog = WorkflowLibrary.catalog(projectRoot);
        var summary = catalog.stream()
            .filter(spec -> spec.name().equals(workflow))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("没有这个工作流或树：" + workflow
                + "。可选：" + String.join("、", availableNames(projectRoot))));
        return TaskTree.fromSteps(safeTreeId(workflow, workflow), goal, summary.steps(), List.of());
    }

    /** 报「没有这个工作流」时要能报全：可选的名字里既有工作流，也有只声明了结构的树。 */
    private static List<String> availableNames(Path projectRoot) {
        var names = new ArrayList<String>();
        try {
            for (var summary : WorkflowLibrary.catalog(projectRoot)) names.add(summary.name());
            for (var spec : WorkflowLibrary.treeSpecs(projectRoot)) if (!names.contains(spec.name())) names.add(spec.name());
        } catch (Exception unreadable) {
            // 读不到目录不该把「没有这个工作流」变成另一个异常：能报几个是几个。
        }
        return names;
    }

    /** 直接给一串子目标：一步一个节点，依次依赖前一步。 */
    static TaskTree fromGoals(String goal, List<String> steps) {
        var nodes = new ArrayList<TaskTree.Node>(steps.size());
        for (int i = 0; i < steps.size(); i++) {
            String nodeId = "n" + (i + 1);
            nodes.add(new TaskTree.Node(nodeId, steps.get(i),
                i == 0 ? List.of() : List.of("n" + i), List.of(),
                "这一步完成，且结果符合：" + steps.get(i), TaskTree.Kind.SEQ));
        }
        return new TaskTree(safeTreeId(goal, "task"), 1, goal, nodes);
    }

    /**
     * 树编号要能当文件名用，而中文目标不能。用「可读前缀 + 目标哈希」而不是纯哈希：
     * 目录里一眼还能看出这条运行是关于什么的。
     */
    static String safeTreeId(String readable, String fallback) {
        String cleaned = readable == null ? "" : readable.replaceAll("[^A-Za-z0-9._-]+", "-")
            .replaceAll("-+", "-").replaceAll("^-|-$", "");
        if (cleaned.isBlank()) cleaned = fallback;
        cleaned = cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
        return cleaned.isBlank() ? "task" : cleaned;
    }

    private static List<String> textList(tools.jackson.databind.JsonNode array) {
        var out = new ArrayList<String>();
        for (var item : array) {
            String text = item.asText("").strip();
            if (!text.isEmpty()) out.add(text);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("steps 里没有有效的子目标");
        return out;
    }
}
