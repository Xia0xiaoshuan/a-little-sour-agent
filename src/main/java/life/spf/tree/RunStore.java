package life.spf.tree;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 运行记录仓库：树定义存一份、每次运行存一份，目录分开。
 *
 * <p>为什么要单独一个类：以前「运行记录存在哪个目录、崩溃之后从哪儿接上」散在调用方脑子里，
 * 于是没人写恢复入口——一条记录重启之后就只是一堆 JSON。把「存、读、收回、写人读记录」
 * 收在一处之后，命令行、工作台和智能体工具走的是同一条路径，行为不会三处各不相同。
 *
 * <p>目录约定（都在数据目录下，和项目目录分开）：
 * <ul>
 *   <li>{@code trees/<id>.v<version>.json} —— 任务结构，运行记录只认启动时钉住的版本；</li>
 *   <li>{@code runs/<任务编号>.json} —— 机器读的状态；</li>
 *   <li>{@code runs/<任务编号>.md} —— 人读的运行记录（跑了什么、什么时候、结果、为什么停）。</li>
 * </ul>
 * 两份记的是同一件事，但用途不同：界面和恢复读 JSON，人和「第二天早上的我」读 md。
 */
public final class RunStore {

    private final Path runsDir;
    private final Path treesDir;
    private final int maxAttempts;

    /** 数据目录下的默认布局：{@code <data>/runs} 与 {@code <data>/trees}。 */
    public RunStore(Path dataDir) {
        this(dataDir.resolve("runs"), dataDir.resolve("trees"), TreeRunner.DEFAULT_MAX_ATTEMPTS);
    }

    public RunStore(Path runsDir, Path treesDir) {
        this(runsDir, treesDir, TreeRunner.DEFAULT_MAX_ATTEMPTS);
    }

    public RunStore(Path runsDir, Path treesDir, int maxAttempts) {
        this.runsDir = runsDir;
        this.treesDir = treesDir;
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    public Path runsDir() { return runsDir; }

    public Path treesDir() { return treesDir; }

    public int maxAttempts() { return maxAttempts; }

    /** 记下一次运行的当前状态：树定义（按版本）与机器可读的 JSON。 */
    public void save(TaskRun run, TaskTree tree) throws Exception {
        if (tree != null) tree.save(treesDir);
        run.save(runsDir);
    }

    /** 记下状态，并同时刷新人读的运行记录。{@code tree} 为 null 时只写 JSON。 */
    public void saveWithRecord(TaskRun run, TaskTree tree) throws Exception {
        save(run, tree);
        if (tree != null) Files.writeString(recordFile(run.taskId()), report(run, tree),
            java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 人读记录的位置。 */
    public Path recordFile(String taskId) {
        return runsDir.resolve(TaskRun.requireSafeId(taskId, "任务编号") + ".md");
    }

    public Optional<TaskRun> load(String taskId) {
        // 先校验编号再碰路径：坏编号要当场报错，不能被「读不回来就返回空」吞成「这条记录不存在」。
        TaskRun.requireSafeId(taskId, "任务编号");
        try {
            return Optional.of(TaskRun.load(runsDir, taskId));
        } catch (java.nio.file.NoSuchFileException missing) {
            return Optional.empty();
        } catch (Exception unreadable) {
            return Optional.empty();
        }
    }

    /**
     * 重启入口：读回一条运行记录，并把它上次断在执行中的节点收回来。
     *
     * <p>这一句是整个崩溃恢复的全部：没有它，一个停在 RUNNING 的节点永远不会再被选中。
     * 收回的结果（重做 / 记失败+原因）会立刻落盘，所以即使打开之后又崩了，
     * 「已经试过几次」也不会丢——一个必崩的节点最多撞 {@code maxAttempts} 次就会被判失败。
     */
    public TaskRun open(String taskId) throws Exception {
        TaskRun run = load(taskId).orElse(null);
        if (run == null) {
            Path file = runsDir.resolve(TaskRun.requireSafeId(taskId, "任务编号") + ".json");
            throw new IllegalArgumentException(Files.isRegularFile(file)
                ? "运行记录 " + file.getFileName() + " 读不回来（内容坏了或不是我写的格式），请人工看一眼这份文件"
                : "没有这条运行记录：" + taskId + "（目录 " + runsDir + "）");
        }
        TaskTree tree = treeOf(run);
        var recovered = run.recover(tree, maxAttempts);
        if (!recovered.equals(run)) saveWithRecord(recovered, tree);
        return recovered;
    }

    /** 全部运行记录，最近更新的在前。坏文件跳过——一条读不回来的记录不该让整页空白。 */
    public List<TaskRun> all() {
        if (!Files.isDirectory(runsDir)) return List.of();
        var out = new ArrayList<TaskRun>();
        try (Stream<Path> files = Files.list(runsDir)) {
            files.filter(path -> path.getFileName().toString().endsWith(".json"))
                .sorted(Comparator.comparing((Path path) -> path.getFileName().toString()))
                .forEach(path -> {
                    String file = path.getFileName().toString();
                    String id = file.substring(0, file.length() - ".json".length());
                    load(id).ifPresent(out::add);
                });
        } catch (Exception unreadable) {
            return List.copyOf(out);
        }
        out.sort(Comparator.comparing(TaskRun::startedAt).reversed());
        return List.copyOf(out);
    }

    public List<String> ids() { return all().stream().map(TaskRun::taskId).toList(); }

    /**
     * 按运行记录钉住的版本去取树定义。
     *
     * <p>刻意不做「找不到就用最新版」：那等于拿改过的做法去续一条旧运行，
     * 记录与实际做的事就对不上了。找不到就明确说找不到。
     */
    public TaskTree treeOf(TaskRun run) throws Exception {
        String id = TaskRun.requireSafeId(run.treeId(), "树编号");
        Path file = treesDir.resolve(id + ".v" + run.treeVersion() + ".json");
        if (!Files.isRegularFile(file))
            throw new IllegalArgumentException("找不到工作树定义 " + run.treeId() + " v" + run.treeVersion()
                + "（" + file + "）。这次运行钉住的就是那个版本，改过的树不能拿来续旧运行");
        return TaskTree.load(file);
    }

    /** 开一次新运行：定义与运行记录一起落盘。 */
    public TaskRun start(String taskId, TaskTree tree, String channel) throws Exception {
        var problems = tree.problems();
        if (!problems.isEmpty())
            throw new IllegalArgumentException("这棵树还不能跑：" + String.join("；", problems));
        if (load(taskId).isPresent())
            throw new IllegalArgumentException("任务编号 " + taskId + " 已经有一条运行记录了；换个编号，"
                + "或者用「打开 / 放行」接着推进它");
        var run = TaskRun.start(taskId, tree, channel);
        saveWithRecord(run, tree);
        return run;
    }

    /** 推进之后的收尾：落盘并刷新人读记录。 */
    public TaskRun record(TaskRun run, TaskTree tree) throws Exception {
        saveWithRecord(run, tree);
        return run;
    }

    /**
     * 用执行器推进一条运行：开跑前恢复，每一步落 JSON，跑完把 JSON 与人读记录一起刷新。
     *
     * <p>「跑完再刷一次人读记录」不是偷懒：人读记录是**状态快照**（跑到哪、为什么停），
     * 而不是事件流——每推进一步重写一遍只会让它变成没人看得完的日志。
     */
    public TreeRunner.Report advance(TaskRun run, TreeRunner.Step step, TreeRunner.Listener listener)
            throws Exception {
        return advanceKeyed(run, TreeRunner.KeyedStep.of(step), listener);
    }

    public TreeRunner.Report advanceKeyed(TaskRun run, TreeRunner.KeyedStep step, TreeRunner.Listener listener)
            throws Exception {
        TaskTree tree = treeOf(run);
        var report = new TreeRunner(maxAttempts).runKeyed(tree, run, step, runsDir, listener);
        saveWithRecord(report.run(), tree);
        return report;
    }

    /**
     * 人读的运行记录。
     *
     * <p>四件事必须一眼看到：**跑了什么、什么时候、结果如何、为什么停在这里**。
     * 这也是「重启之后还能解释自己」的实现方式——解释不写下来，重启就等于失忆。
     */
    public String report(TaskRun run, TaskTree tree) {
        var text = new StringBuilder();
        text.append("# 工作树运行记录：").append(run.taskId()).append("\n\n");
        text.append("- 任务：").append(run.goal()).append('\n');
        text.append("- 工作树：").append(run.treeId()).append(" v").append(run.treeVersion()).append('\n');
        if (!run.channel().isBlank()) text.append("- 渠道：").append(run.channel()).append('\n');
        text.append("- 开始：").append(run.startedAt()).append('\n');
        text.append("- 更新：").append(Instant.now()).append('\n');
        text.append("- 进度：").append(TreeRunner.progress(tree, run)).append('\n');
        text.append("- 结论：").append(TreeRunner.verdict(tree, run).replace("\n", "\n  ")).append('\n');
        if (!run.receipt().isBlank()) text.append("- 回执：").append(run.receipt()).append('\n');

        text.append("\n## 节点\n");
        for (var node : tree.nodes()) {
            var status = run.states().getOrDefault(node.id(), TaskRun.Status.WAITING_MATERIAL);
            text.append("- ").append(marker(status)).append(' ').append(node.id()).append(' ')
                .append(node.goal()).append(" —— ").append(TaskRun.label(status));
            if (run.attemptOf(node.id()) > 0) text.append("，尝试 ").append(run.attemptOf(node.id())).append(" 次");
            String result = run.result(node.id());
            if (!result.isBlank()) text.append("；结果：").append(result);
            text.append('\n');
        }
        if (!run.log().isEmpty()) {
            text.append("\n## 流水\n");
            for (String line : run.log()) text.append("- ").append(line).append('\n');
        }
        return text.toString();
    }

    /** 列表页用的一行摘要：任务、树、进度、结论第一句。 */
    public String summary(TaskRun run, TaskTree tree) {
        String verdict = TreeRunner.verdict(tree, run);
        int cut = verdict.indexOf('\n');
        String first = cut < 0 ? verdict : verdict.substring(0, cut);
        return run.taskId() + "｜" + run.goal() + "（" + run.treeId() + " v" + run.treeVersion() + "）"
            + "｜" + TreeRunner.progress(tree, run) + "｜" + first;
    }

    private static String marker(TaskRun.Status status) {
        return switch (status) {
            case DONE -> "✓";
            case FAILED -> "✗";
            case RUNNING -> "▶";
            case WAITING_APPROVAL -> "⏸";
            case WAITING_MATERIAL -> "…";
            case VERIFY -> "?";
            case EXECUTABLE -> "·";
        };
    }
}
