package life.spf.tree;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 工作树执行器：按依赖推进节点，把「谁现在能跑」变成「谁跑过了、凭什么是这个结果」。
 *
 * <p>它自己<strong>不调用任何工具</strong>。真正跑一步的动作由调用方注入（{@link Step}）——
 * 这样同一件内核既能被 QQ 适配器驱动、也能被工作台按钮驱动、也能被测试驱动，
 * 而风险门始终在注入的那一侧生效。内核只管顺序、状态与记录。
 *
 * <p>四条不变量：
 * <ul>
 *   <li><b>只跑可执行的节点。</b>{@link TaskRun#ready} 说了算，前置没完成的一律不碰。</li>
 *   <li><b>失败就地停住，不连坐。</b>一个节点失败，它的下游保持「等材料」，与它无关的分支照常推进。</li>
 *   <li><b>先落意图，再动手；每步之后落盘。</b>进入一步之前先把「执行中 + 第几次尝试」写进记录，
 *       这样断电之后才判得出「是在这里断的」。只写结果不写意图，崩溃就变成不可检测的沉默。</li>
 *   <li><b>重开就能接着做。</b>开跑前先把上次断在执行中的节点收回来（{@link TaskRun#recover}）；
 *       一个每次都把进程带走的节点会按尝试上限记失败并写明原因，而不是无限重试或永久停摆。</li>
 * </ul>
 */
public final class TreeRunner {

    /** 跑一步的结果：成功、失败、还是需要停下来等人。 */
    public record Outcome(boolean ok, String detail, boolean waiting) {
        public static Outcome done(String detail) { return new Outcome(true, detail, false); }
        public static Outcome failed(String detail) { return new Outcome(false, detail, false); }

        /** 需要等材料或等确认：节点停在等待态，不算失败，下次还能接着做。 */
        public static Outcome waiting(String detail) { return new Outcome(false, detail, true); }
    }

    /** 执行一个节点的动作，由调用方注入（通常是「让智能体用工具完成这个子目标」）。 */
    @FunctionalInterface
    public interface Step {
        Outcome run(TaskTree.Node node) throws Exception;
    }

    /**
     * 带幂等键的步骤：{@link #run(TaskTree.Node, String)} 的第二个参数是
     * {@link TaskRun#idempotencyKey}，同一个节点无论重跑几次都是同一个值。
     *
     * <p>凡是外部可见且不可逆的动作（发消息、提交、写外部系统），实现方必须拿这个键去重：
     * 崩溃重放时「这一步已经做过」是唯一能被证明的东西，光靠状态记录证明不了
     * （状态落盘和副作用生效之间永远有一个窗口）。
     */
    @FunctionalInterface
    public interface KeyedStep {
        Outcome run(TaskTree.Node node, String idempotencyKey) throws Exception;

        /** 不关心幂等键的老步骤照常能用。 */
        static KeyedStep of(Step step) {
            return (node, key) -> step.run(node);
        }
    }

    /** 一次推进的结果。{@code reclaimed} 是开跑前从「执行中」收回来的节点（上次崩溃留下的）。 */
    public record Report(TaskRun run, List<String> executed, List<String> failed, List<String> waiting,
                         List<String> reclaimed) {
        public boolean finished() { return run.finished(); }
    }

    /** 每推进一个节点就通知一次，界面据此显示进度。 */
    @FunctionalInterface
    public interface Listener {
        void onNode(TaskTree.Node node, TaskRun.Status status, String detail);
        Listener NONE = (node, status, detail) -> { };
    }

    /** 一个节点最多被自动尝试几次；超过就记失败并说明原因，而不是无限撞同一个墙。 */
    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    private final int maxSteps;
    private final int maxAttempts;

    public TreeRunner() { this(50, DEFAULT_MAX_ATTEMPTS); }

    public TreeRunner(int maxSteps) { this(maxSteps, DEFAULT_MAX_ATTEMPTS); }

    public TreeRunner(int maxSteps, int maxAttempts) {
        this.maxSteps = Math.max(1, maxSteps);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    public int maxAttempts() { return maxAttempts; }

    /**
     * 一直推进到没有可执行节点为止（全部完成、或全部卡在等待/失败）。
     *
     * @param runDir 运行记录目录；为 null 则不落盘（测试用）
     */
    public Report run(TaskTree tree, TaskRun run, Step step, Path runDir, Listener listener)
            throws Exception {
        return runKeyed(tree, run, KeyedStep.of(step), runDir, listener);
    }

    /**
     * 同上，但把幂等键交给步骤。
     *
     * <p>开跑第一件事是「收回上次断掉的节点」，不是直接跑：不先收回，那些停在
     * {@link TaskRun.Status#RUNNING} 的节点会既不被选中也不被清除，整棵树僵在那里。
     */
    public Report runKeyed(TaskTree tree, TaskRun run, KeyedStep step, Path runDir, Listener listener)
            throws Exception {
        Listener notify = listener == null ? Listener.NONE : listener;
        KeyedStep action = step == null ? (node, key) -> Outcome.failed("没有注入执行动作") : step;
        var executed = new ArrayList<String>();
        var failed = new ArrayList<String>();
        var waiting = new ArrayList<String>();
        var reclaimed = new ArrayList<String>();

        var current = run == null ? TaskRun.start("task-" + System.currentTimeMillis(), tree, "") : run;
        // 崩溃恢复：把上次停在「执行中」的节点收回来（可能记成失败，若已用满尝试上限）。
        var recovered = current.recover(tree, maxAttempts);
        for (var node : tree.nodes()) {
            if (current.states().get(node.id()) == TaskRun.Status.RUNNING
                    && recovered.states().get(node.id()) != TaskRun.Status.RUNNING) {
                reclaimed.add(node.id());
                notify.onNode(node, recovered.states().get(node.id()),
                    recovered.result(node.id()));
            }
        }
        current = recovered;
        if (runDir != null) current.save(runDir);

        int guard = 0;
        while (guard++ < maxSteps) {
            var ready = current.ready(tree);
            if (ready.isEmpty()) break;
            String nodeId = ready.get(0);
            var node = tree.node(nodeId);

            // 先落意图：进入这一步之前就把「执行中 + 第几次尝试」写下去。
            current = current.advance(tree, nodeId, TaskRun.Status.RUNNING);
            if (runDir != null) current.save(runDir);
            notify.onNode(node, TaskRun.Status.RUNNING, "");

            String key = current.idempotencyKey(nodeId);
            Outcome outcome;
            try {
                outcome = action.run(node, key);
            } catch (Exception failure) {
                outcome = Outcome.failed(failure.getClass().getSimpleName() + " "
                    + (failure.getMessage() == null ? "" : failure.getMessage()));
            }
            if (outcome == null) outcome = Outcome.failed("没有返回结果");

            if (outcome.waiting()) {
                current = current.advance(tree, nodeId, TaskRun.Status.WAITING_APPROVAL)
                    .withDetail(nodeId, outcome.detail());
                waiting.add(nodeId);
                notify.onNode(node, TaskRun.Status.WAITING_APPROVAL, outcome.detail());
            } else if (outcome.ok()) {
                current = current.advance(tree, nodeId, TaskRun.Status.DONE)
                    .withDetail(nodeId, outcome.detail());
                executed.add(nodeId);
                notify.onNode(node, TaskRun.Status.DONE, outcome.detail());
            } else {
                current = current.advance(tree, nodeId, TaskRun.Status.FAILED)
                    .withDetail(nodeId, outcome.detail());
                failed.add(nodeId);
                notify.onNode(node, TaskRun.Status.FAILED, outcome.detail());
            }
            // 每一步的结论都要落盘：以前 Outcome.detail 只进界面，重开之后谁也不知道这步为什么算过。
            if (runDir != null) current.save(runDir);
        }
        if (runDir != null) current.save(runDir);
        return new Report(current, List.copyOf(executed), List.copyOf(failed), List.copyOf(waiting),
            List.copyOf(reclaimed));
    }

    /**
     * 一次运行结束了吗，以及为什么没结束——给用户的一句话，外加下一步该做什么。
     *
     * <p>把「跑到哪、为什么停下」说清楚，比给一个百分比有用：停在「等你确认」和停在「失败」
     * 需要完全不同的下一步动作。每一种终态都要有话说，包括「尝试用完了」这种以前只会
     * 显示成「没有可推进的节点」的情形——那句话等于什么都没说。
     */
    public static String verdict(TaskTree tree, TaskRun run) {
        var exhausted = new ArrayList<String>();
        var failedOther = new ArrayList<String>();
        var stale = new ArrayList<String>();
        var waiting = new ArrayList<String>();
        var verifying = new ArrayList<String>();
        var blocked = new ArrayList<String>();
        var failedIds = new java.util.LinkedHashSet<String>();
        for (var node : tree.nodes()) {
            if (run.states().get(node.id()) == TaskRun.Status.FAILED) failedIds.add(node.id());
        }
        for (var node : tree.nodes()) {
            var status = run.states().get(node.id());
            String why = run.result(node.id());
            if (status == TaskRun.Status.FAILED) {
                // 「尝试用尽」和「这一步做不成」要分开说：前者要改的是崩溃本身，后者要改的是做法。
                if (why.contains("上限")) exhausted.add(node.goal());
                else failedOther.add(node.goal() + (why.isBlank() ? "" : "（" + why + "）"));
            } else if (status == TaskRun.Status.RUNNING) {
                stale.add(node.goal() + (why.isBlank() ? "" : "（" + why + "）"));
            } else if (status == TaskRun.Status.WAITING_APPROVAL) {
                waiting.add(node.goal() + (why.isBlank() ? "" : "（" + why + "）"));
            } else if (status == TaskRun.Status.VERIFY) {
                verifying.add(node.goal() + (why.isBlank() ? "" : "（" + why + "）"));
            } else if (status == TaskRun.Status.WAITING_MATERIAL) {
                for (var dep : node.deps()) {
                    if (!failedIds.contains(dep)) continue;
                    var upstream = tree.node(dep);
                    blocked.add(node.goal() + "（等「" + (upstream == null ? dep : upstream.goal()) + "」）");
                    break;
                }
            }
        }
        var runnable = new ArrayList<String>();
        for (var id : run.ready(tree)) {
            var node = tree.node(id);
            if (node != null) runnable.add(node.goal());
        }
        String exhaustedLine = "尝试次数已用完，放弃自动重试：" + String.join("；", exhausted)
            + "（同一步每次都在执行中中断，多半是它一跑就把进程带走）。"
            + "下一步：先修掉崩溃原因，再对这一步手动重试（自动计数会清零），或换一种做法";

        if (run.finished()) {
            // 单节点树「崩到放弃」也是结束态，不能掉进「全部完成」那一支。
            if (!exhausted.isEmpty())
                return "跑完了，但没做成——" + exhaustedLine;
            if (failedOther.isEmpty()) return "全部节点完成。下一步：复核成果；要留作下次的做法，可以把这棵树另存一版";
            return "跑完了，但 " + failedOther.size() + " 个节点失败：" + String.join("；", failedOther)
                + "。下一步：修好之后重试这些节点（与其无关的分支已经完成，不会重跑），或换一种做法";
        }
        var text = new StringBuilder();
        if (!exhausted.isEmpty()) text.append(exhaustedLine).append('\n');
        if (!failedOther.isEmpty()) {
            text.append("有节点失败，它的下游先停着：").append(String.join("；", failedOther))
                .append("。下一步：修好后重试该节点，无关分支不受影响\n");
        }
        if (!stale.isEmpty()) {
            text.append("有节点停在上次执行中断处：").append(String.join("；", stale))
                .append("。下一步：重新打开这条任务会把它收回重做\n");
        }
        if (!waiting.isEmpty()) {
            text.append("停在这里等你：").append(String.join("；", waiting))
                .append("。下一步：确认之后「放行」这个节点，它会从当前步骤接着做\n");
        }
        if (!verifying.isEmpty()) {
            text.append("等你核验：").append(String.join("；", verifying))
                .append("。下一步：核验通过就放行，不通过就重试这一步\n");
        }
        if (!runnable.isEmpty()) {
            text.append("还有可执行节点没跑：").append(String.join("；", runnable))
                .append("。下一步：继续推进\n");
        }
        if (!blocked.isEmpty()) {
            text.append("这些节点在等一个已经失败的节点：").append(String.join("；", blocked))
                .append("。下一步：先把上游重试好，它们才会重新轮到自己\n");
        }
        if (text.isEmpty()) {
            return "没有可推进的节点（既没有可执行的，也没有在等人的）。"
                + "下一步：看上面的节点状态，重试或换一种做法";
        }
        return text.toString().strip();
    }

    /** 给「任务计划」页和记录文件用的一行摘要：完成几个、卡在哪儿。 */
    public static String progress(TaskTree tree, TaskRun run) {
        int done = 0;
        for (var node : tree.nodes())
            if (run.states().get(node.id()) == TaskRun.Status.DONE) done++;
        return done + "/" + tree.nodes().size() + " 个节点完成" + (run.finished() ? "（已结束）" : "（未结束）");
    }
}
