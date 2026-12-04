package life.spf.tree;

import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次执行的记录：某个任务，按某一版树，跑到哪了。
 *
 * <p>和 {@link TaskTree} 分开存是这条设计的核心约束：树会改，运行记录不能被改写。
 * 运行开始时钉住树版本；之后树出了 v2，这次运行仍然按 v1 走完，新版本单独验收。
 *
 * <p>「等待」在这里是**一等状态**，不是异常：等材料、等确认、待核验都是正常阶段。
 * 把等待当成失败或死循环，长任务就没法在中途停下来问人。
 *
 * <p>这份记录同时是**崩溃恢复的唯一依据**。所以除了状态，还留三样东西：
 * {@code attempts}（某个节点**连续**跑了几次都没收尾——用来认出「一直崩的节点」而不是无限重试；
 * 停下等人或手动重试都会清零，因为那不是崩溃）、
 * {@code details}（每一步的结论：成功说了什么、失败为什么——以前它只进界面，落盘之后重开也能查）、
 * 以及 {@code log}（带时间的流水，人直接读得懂）。三者都是老文件的缺省值，读旧记录不会失败。
 */
public record TaskRun(String taskId, String treeId, int treeVersion, String channel,
                      String goal, Map<String, Status> states, String receipt,
                      Map<String, Integer> attempts, Map<String, String> details,
                      List<String> log, Instant startedAt, Drive drive) {

    /**
     * 驱动器在一个运行上留下的两样东西：**谁在驱动**（租约）和**上一次为什么停下**。
     *
     * <p>为什么放进这条记录而不是另开一个文件：这条记录本来就是「为什么停在这里」的唯一依据。
     * 停止原因如果活在别处，重开之后看到的进度和读到的原因是两件事，用户没法判断该不该接着点。
     *
     * <p>租约是**可见性**（谁在推、推到什么时候），不是**强制力**：真正的排他由
     * {@code runs/<任务编号>.lock} 上的系统文件锁负责——进程被杀时锁由系统释放，
     * 而记录里那行字只用来解释「刚才那个驱动器是谁、还在不在」。
     */
    public record Drive(String holder, Instant since, Instant until, String stop) {
        /** 从来没被驱动过：老记录、以及只用命令行记结果的那些运行。 */
        public static final Drive NONE = new Drive("", null, null, "");

        public Drive {
            holder = holder == null ? "" : holder;
            stop = stop == null ? "" : stop;
        }

        /** 有没有内容值得写进文件（空记录不写，老格式因此保持干净）。 */
        public boolean present() { return !holder.isBlank() || !stop.isBlank(); }

        /** 这个租约在 now 这一刻还有人拿着吗。 */
        public boolean heldAt(Instant now) {
            return !holder.isBlank() && until != null && now != null && until.isAfter(now);
        }
    }

    /**
     * 节点状态。区分「可执行」和「执行中」是因为重启之后要靠它判断从哪接着做。
     *
     * <p>{@link #RUNNING} 的含义要读准：它表示「有一个执行器在这里开始过一步」，
     * 而不表示「现在一定有人在跑」。单进程单执行器下，重启之后看到 RUNNING
     * 就等于看到「上次是在这里断的」——{@link #recover} 就是把这批节点收回来。
     */
    public enum Status {
        EXECUTABLE, RUNNING, WAITING_MATERIAL, WAITING_APPROVAL, VERIFY, DONE, FAILED;

        public boolean terminal() { return this == DONE || this == FAILED; }
    }

    /** 一个人话名字，给界面、命令行和记录文件共用（不要再各自 switch 一遍）。 */
    public static String label(Status status) {
        return switch (status) {
            case DONE -> "已完成";
            case FAILED -> "失败";
            case RUNNING -> "执行中";
            case WAITING_APPROVAL -> "等你确认";
            case WAITING_MATERIAL -> "等材料";
            case VERIFY -> "待核验";
            case EXECUTABLE -> "可执行";
        };
    }

    public TaskRun {
        states = states == null ? Map.of() : Map.copyOf(states);
        receipt = receipt == null ? "" : receipt;
        channel = channel == null ? "" : channel;
        attempts = attempts == null ? Map.of() : Map.copyOf(attempts);
        details = clean(details);
        log = log == null ? List.of() : List.copyOf(log);
        startedAt = startedAt == null ? Instant.now() : startedAt;
        drive = drive == null ? Drive.NONE : drive;
    }

    /** 老调用点（7 个字段）照旧可用：新字段给缺省值，行为不变。 */
    public TaskRun(String taskId, String treeId, int treeVersion, String channel, String goal,
                   Map<String, Status> states, String receipt) {
        this(taskId, treeId, treeVersion, channel, goal, states, receipt,
            Map.of(), Map.of(), List.of(), Instant.now(), Drive.NONE);
    }

    /** {@code Map.copyOf} 不接受 null 值，而「这一步还没有结论」是常态，所以先滤掉空值。 */
    private static Map<String, String> clean(Map<String, String> source) {
        if (source == null || source.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, String>();
        source.forEach((key, value) -> {
            if (key != null && value != null) out.put(key, value);
        });
        return Map.copyOf(out);
    }

    /** 按树的初始状态建一条运行记录：没有依赖的节点立刻可执行，其余等前置。 */
    public static TaskRun start(String taskId, TaskTree tree, String channel) {
        var states = new LinkedHashMap<String, Status>();
        // 没有依赖的才可执行；有依赖的先标「等材料」——它们要等前置完成，release() 会按依赖放行。
        for (var node : tree.nodes()) {
            states.put(node.id(), node.deps().isEmpty() ? Status.EXECUTABLE : Status.WAITING_MATERIAL);
        }
        var started = Instant.now();
        return new TaskRun(taskId, tree.id(), tree.version(), channel == null ? "" : channel,
            tree.goal(), states, "", Map.of(), Map.of(),
            List.of(started + " [树] 任务开始：" + tree.goal()
                + "（" + tree.id() + " v" + tree.version() + "，" + tree.nodes().size() + " 个节点）"),
            started, Drive.NONE);
    }

    /**
     * 现在允许进入的节点：前置全部 DONE，且自己还没做完。
     *
     * <p>可执行的判定**包含 {@link Status#RUNNING}**，这是崩溃恢复的关键一步：
     * 上次执行到一半进程没了，那个节点就停在 RUNNING，而内存里已经没有任何执行器持有它。
     * 以前这里只认 EXECUTABLE，于是一个崩过的节点永远不会再被选中，整条依赖链永久停摆，
     * 用户只能重建任务。承认 RUNNING 可被接管之后，最少也有「重新跑一次」这个出口；
     * 到底跑了几次、什么时候该放弃，由 {@link #recover} 按 attempts 判定。
     */
    public List<String> ready(TaskTree tree) {
        var out = new ArrayList<String>();
        for (var node : tree.nodes()) {
            var status = states.get(node.id());
            if (status != Status.EXECUTABLE && status != Status.RUNNING) continue;
            boolean depsDone = true;
            for (var dep : node.deps()) {
                if (states.get(dep) != Status.DONE) { depsDone = false; break; }
            }
            if (depsDone) out.add(node.id());
        }
        return out;
    }

    /** 前置完成后，把还在等的节点放行。每次状态变化后调用。 */
    public TaskRun release(TaskTree tree) {
        var next = new LinkedHashMap<>(states);
        for (var node : tree.nodes()) {
            if (next.get(node.id()) != Status.WAITING_MATERIAL) continue;
            boolean depsDone = true;
            for (var dep : node.deps()) {
                if (next.get(dep) != Status.DONE) { depsDone = false; break; }
            }
            if (depsDone) next.put(node.id(), Status.EXECUTABLE);
        }
        return with(next, attempts, details, log);
    }

    /** 改一个节点的状态，带最小守卫：不能跳过前置直接标记完成。 */
    public TaskRun advance(TaskTree tree, String nodeId, Status status) {
        var node = tree.node(nodeId);
        if (node == null) throw new IllegalArgumentException("树里没有节点 " + nodeId);
        if (status == Status.DONE) {
            for (var dep : node.deps()) {
                if (states.get(dep) != Status.DONE)
                    throw new IllegalStateException(nodeId + " 的前置 " + dep + " 还没完成，不能标记完成");
            }
        }
        var next = new LinkedHashMap<>(states);
        var attemptCopy = new LinkedHashMap<>(attempts);
        var logCopy = new ArrayList<>(log);
        next.put(nodeId, status);
        if (status == Status.RUNNING) {
            // 先记「第几次尝试」，再动手：这样崩溃之后 recovery 才知道已经试过几回。
            int used = attemptCopy.getOrDefault(nodeId, 0) + 1;
            attemptCopy.put(nodeId, used);
            logCopy.add(Instant.now() + " [" + nodeId + "] 开始第 " + used + " 次尝试");
        } else if (status == Status.DONE) {
            logCopy.add(Instant.now() + " [" + nodeId + "] 已完成（第 "
                + attemptCopy.getOrDefault(nodeId, 0) + " 次尝试）");
        } else if (status == Status.FAILED) {
            logCopy.add(Instant.now() + " [" + nodeId + "] 失败（第 "
                + attemptCopy.getOrDefault(nodeId, 0) + " 次尝试）");
        } else if (status == Status.WAITING_APPROVAL) {
            // 「停下等人」是有意的暂停，不是崩溃：计数清零，否则反复确认攒到上限之后，
            // 一个完全正常的等待节点会被判成「一直崩」。
            attemptCopy.remove(nodeId);
            logCopy.add(Instant.now() + " [" + nodeId + "] 停下等人（连续尝试计数清零：这是有意暂停，不是崩溃）");
        }
        return with(next, attemptCopy, details, logCopy).release(tree);
    }

    /**
     * 记下这一步的结论。空字符串表示「没有结论」，直接清掉旧值。
     *
     * <p>这条是「结果记忆」的最小形态：重开之后仍然查得到某一步为什么算过、为什么没过，
     * 不必重新调一次模型去猜。
     */
    public TaskRun withDetail(String nodeId, String detail) {
        var copy = new LinkedHashMap<>(details);
        if (detail == null || detail.isBlank()) copy.remove(nodeId);
        else copy.put(nodeId, detail);
        return with(states, attempts, copy, log);
    }

    /**
     * 记下驱动器这一轮的租约与停止原因。
     *
     * <p>它不动任何节点状态：驱动器停了不等于某一步失败了。把「谁在推、推到哪儿、为什么停」
     * 单独放一层，是为了让「进度」和「解释进度」永远对得上——两者混在一个字段里，
     * 迟早会出现「状态说完成、原因说崩了」这种自相矛盾的记录。
     */
    public TaskRun withDrive(Drive value) {
        return new TaskRun(taskId, treeId, treeVersion, channel, goal, states, receipt,
            attempts, details, log, startedAt, value == null ? Drive.NONE : value);
    }

    /**
     * 追加一行带时间的流水。
     *
     * <p>驱动器用它记下「谁开始驱动」「为什么停下」。流水是人读的那份记录的正文，
     * 不写下来，重启之后没人说得清上一次驱动到底做了什么。
     */
    public TaskRun note(String line) {
        if (line == null || line.isBlank()) return this;
        var logCopy = new ArrayList<>(log);
        logCopy.add(Instant.now() + " " + line.strip());
        return with(states, attempts, details, logCopy);
    }

    /** 某一步留下的结论；没有记录返回空串。 */
    public String result(String nodeId) {
        String value = details.get(nodeId);
        return value == null ? "" : value;
    }

    /** 某个节点连续被尝试过几次（停下等人、手动重试都会清零）。 */
    public int attemptOf(String nodeId) {
        return attempts.getOrDefault(nodeId, 0);
    }

    /**
     * 崩溃恢复：把「上次断在执行中」的节点收回来。这是重启后能接着做的唯一入口。
     *
     * <p>三条去向，都写进记录里，用户看得见：
     * <ul>
     *   <li>前置还没完成 → 退回「等材料」（它本来也轮不到跑）；</li>
     *   <li>已经用满 {@code maxAttempts} 次 → 记 {@link Status#FAILED} 并写明原因，
     *       不能无限重试一个每次都把进程带走的节点；</li>
     *   <li>否则 → 放回 {@link Status#EXECUTABLE}，下次 run 会重新做这一步。</li>
     * </ul>
     * 注意这里**不动** {@link Status#DONE}：已完成的节点不会被恢复过程重新跑一遍，
     * 否则重启就等于把做过的事再做一次。
     */
    public TaskRun recover(TaskTree tree, int maxAttempts) {
        int cap = Math.max(1, maxAttempts);
        var next = new LinkedHashMap<>(states);
        var detailCopy = new LinkedHashMap<>(details);
        var logCopy = new ArrayList<>(log);
        boolean changed = false;
        for (var node : tree.nodes()) {
            if (next.get(node.id()) != Status.RUNNING) continue;
            changed = true;
            int used = attempts.getOrDefault(node.id(), 0);
            boolean depsDone = true;
            for (var dep : node.deps()) {
                if (next.get(dep) != Status.DONE) { depsDone = false; break; }
            }
            if (!depsDone) {
                next.put(node.id(), Status.WAITING_MATERIAL);
                detailCopy.put(node.id(), "上次执行中断，前置还没完成，退回等材料");
                logCopy.add(Instant.now() + " [" + node.id() + "] 上次执行中断，前置未完成，退回等材料");
            } else if (used >= cap) {
                next.put(node.id(), Status.FAILED);
                detailCopy.put(node.id(), "连续尝试 " + used + " 次都在执行中中断（崩溃/断电/被杀进程），"
                    + "已达上限 " + cap + " 次，不再自动重试；要接着做请对这个节点手动重试，或换一种做法");
                logCopy.add(Instant.now() + " [" + node.id() + "] 连续 " + used
                    + " 次尝试都中断，达到上限，记为失败");
            } else {
                next.put(node.id(), Status.EXECUTABLE);
                detailCopy.put(node.id(), "上次执行在第 " + used + " 次尝试中中断，已收回，下次会重做这一步");
                logCopy.add(Instant.now() + " [" + node.id() + "] 上次执行中断（连续第 " + used + " 次），收回待重做");
            }
        }
        // 即使这次没有需要收回的节点，也顺手把「前置已经完成、却还写着等材料」的节点放行：
        // recover 是恢复入口，它之后的状态必须是「马上可以接着跑」的。
        if (!changed) return release(tree);
        return with(next, attempts, detailCopy, logCopy).release(tree);
    }

    /**
     * 人手动重试一个节点：放回可执行，并把自动尝试次数清零。
     *
     * <p>清零是有意的：自动上限是为了挡住「一个必崩的节点把整棵树拖死」，
     * 人已经接手并决定再试一次，就不该继续被那个计数器挡着。
     */
    public TaskRun retry(TaskTree tree, String nodeId) {
        var node = tree.node(nodeId);
        if (node == null) throw new IllegalArgumentException("树里没有节点 " + nodeId);
        for (var dep : node.deps()) {
            if (states.get(dep) != Status.DONE)
                throw new IllegalStateException(nodeId + " 的前置 " + dep + " 还没完成，先重做前置再重试它");
        }
        var next = new LinkedHashMap<>(states);
        var attemptCopy = new LinkedHashMap<>(attempts);
        var detailCopy = new LinkedHashMap<>(details);
        var logCopy = new ArrayList<>(log);
        next.put(nodeId, Status.EXECUTABLE);
        attemptCopy.remove(nodeId);
        detailCopy.put(nodeId, "由人重试：自动尝试次数已清零");
        logCopy.add(Instant.now() + " [" + nodeId + "] 由人重试，自动尝试次数清零");
        return with(next, attemptCopy, detailCopy, logCopy).release(tree);
    }

    /**
     * 用户确认之后放行一个等待中的节点（等确认／等材料／待核验 → 可执行）。
     *
     * <p>没有这个入口时，一个停在「等你确认」的节点只能靠人工把状态改成别的，
     * 也就是说「等确认」实际上是个死状态——而它恰恰是最常停的那一个。
     */
    public TaskRun approve(TaskTree tree, String nodeId) {
        var node = tree.node(nodeId);
        if (node == null) throw new IllegalArgumentException("树里没有节点 " + nodeId);
        var status = states.get(nodeId);
        if (status == Status.EXECUTABLE || status == Status.RUNNING) return this;
        if (status == Status.DONE || status == Status.FAILED)
            throw new IllegalStateException(nodeId + " 现在是「" + label(status)
                + "」，不是等待中；要重做请用重试");
        var next = new LinkedHashMap<>(states);
        var detailCopy = new LinkedHashMap<>(details);
        var logCopy = new ArrayList<>(log);
        next.put(nodeId, Status.EXECUTABLE);
        detailCopy.put(nodeId, "用户已确认，放行继续");
        logCopy.add(Instant.now() + " [" + nodeId + "] 用户确认（原状态：" + label(status) + "），放行");
        return with(next, attempts, detailCopy, logCopy).release(tree);
    }

    /** 记一条回执（送达凭据等）。断线重连后要能核对是否已发送，避免重复发。 */
    public TaskRun withReceipt(String value) {
        return new TaskRun(taskId, treeId, treeVersion, channel, goal, states, value,
            attempts, details, log, startedAt, drive);
    }

    public boolean finished() {
        return states.values().stream().allMatch(Status::terminal);
    }

    /**
     * 这一步的幂等键：{@code 任务编号:节点编号}，**不含尝试次数**。
     *
     * <p>同一个节点无论重跑几次都拿到同一个键，外部副作用（发消息、提交、扣款）
     * 就能拿它去重：重放时「这一步已经做过了」是可判定的，而不是靠人记住。
     * 带上尝试次数就失去了意义——重试本来就会换一个键，等于没有去重。
     */
    public String idempotencyKey(String nodeId) {
        return taskId + ":" + nodeId;
    }

    /** 人话形式的进度，给「任务计划」页和简报用。 */
    public String describe(TaskTree tree) {
        var text = new StringBuilder(goal).append("（").append(treeId).append(" v").append(treeVersion).append("）\n");
        for (var node : tree.nodes()) {
            var status = states.getOrDefault(node.id(), Status.WAITING_MATERIAL);
            text.append("  ").append(marker(status)).append(' ').append(node.goal())
                .append(" — ").append(label(status));
            int used = attemptOf(node.id());
            if (used > 1) text.append("（第 ").append(used).append(" 次尝试）");
            String why = result(node.id());
            if (!why.isBlank() && (status == Status.FAILED || status == Status.WAITING_APPROVAL
                    || status == Status.RUNNING || status == Status.VERIFY))
                text.append("：").append(why);
            text.append('\n');
        }
        if (receipt != null && !receipt.isBlank()) text.append("  回执：").append(receipt).append('\n');
        // 上一次驱动器为什么停下：这句话比任何状态码都更能回答「我现在该做什么」。
        if (!drive.stop().isBlank()) text.append("  驱动：").append(drive.stop()).append('\n');
        return text.toString();
    }

    private static String marker(Status status) {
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

    /** 运行记录按任务编号存，与树的版本文件分目录。 */
    public void save(Path dir) throws Exception {
        var json = new ObjectMapper();
        Files.createDirectories(dir);
        var root = json.createObjectNode();
        root.put("taskId", taskId).put("treeId", treeId).put("treeVersion", treeVersion)
            .put("channel", channel).put("goal", goal).put("receipt", receipt)
            .put("startedAt", startedAt.toString())
            .put("savedAt", Instant.now().toString());
        var statesNode = root.putObject("states");
        states.forEach((id, status) -> statesNode.put(id, status.name()));
        var attemptsNode = root.putObject("attempts");
        attempts.forEach((id, used) -> attemptsNode.put(id, used.intValue()));
        var detailsNode = root.putObject("details");
        details.forEach((id, why) -> detailsNode.put(id, why));
        var logNode = root.putArray("log");
        log.forEach(line -> logNode.add(line));
        // 驱动器那一段只在真有内容时才写：只用命令行记结果的运行，文件格式和以前一模一样。
        if (drive.present()) {
            var driveNode = root.putObject("drive");
            driveNode.put("holder", drive.holder()).put("stop", drive.stop());
            if (drive.since() != null) driveNode.put("since", drive.since().toString());
            if (drive.until() != null) driveNode.put("until", drive.until().toString());
        }
        Files.writeString(file(dir), json.writerWithDefaultPrettyPrinter().writeValueAsString(root),
            java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 读回一条运行记录。
     *
     * <p>缺字段一律给缺省值：老版本写下的记录（没有 attempts/details/log）必须照样读得回来，
     * 否则升级本身的代价是「历史任务全部打不开」。
     */
    public static TaskRun load(Path dir, String taskId) throws Exception {
        var file = dir.resolve(requireSafeId(taskId, "任务编号") + ".json");
        if (!Files.isRegularFile(file))
            throw new java.nio.file.NoSuchFileException(file.toString(), null, "没有这条运行记录：" + taskId);
        var json = new ObjectMapper();
        var root = json.readTree(Files.readString(file, java.nio.charset.StandardCharsets.UTF_8));
        var states = new LinkedHashMap<String, Status>();
        var statesNode = root.path("states");
        for (String name : statesNode.propertyNames()) {
            try {
                states.put(name, Status.valueOf(statesNode.path(name).asText("")));
            } catch (IllegalArgumentException unknown) {
                // 不认识的状态不能当成 DONE：保守地按「等材料」处理，用户可以手动推进。
                states.put(name, Status.WAITING_MATERIAL);
            }
        }
        var attempts = new LinkedHashMap<String, Integer>();
        var attemptsNode = root.path("attempts");
        for (String name : attemptsNode.propertyNames())
            attempts.put(name, attemptsNode.path(name).asInt(0));
        var details = new LinkedHashMap<String, String>();
        var detailsNode = root.path("details");
        for (String name : detailsNode.propertyNames())
            details.put(name, detailsNode.path(name).asText(""));
        var log = new ArrayList<String>();
        var logNode = root.path("log");
        if (logNode.isArray()) for (var line : logNode) log.add(line.asText(""));
        Instant started;
        try {
            started = Instant.parse(root.path("startedAt").asText(""));
        } catch (Exception unreadable) {
            started = Instant.now();
        }
        var driveNode = root.path("drive");
        var drive = driveNode.isObject()
            ? new Drive(driveNode.path("holder").asText(""), instant(driveNode.path("since").asText("")),
                instant(driveNode.path("until").asText("")), driveNode.path("stop").asText(""))
            : Drive.NONE;
        return new TaskRun(root.path("taskId").asText(taskId), root.path("treeId").asText(""),
            root.path("treeVersion").asInt(1), root.path("channel").asText(""),
            root.path("goal").asText(""), states, root.path("receipt").asText(""),
            attempts, details, log, started, drive);
    }

    /** 时间戳读不回来不算错：租约过期正是靠「读不到就当没有」来处理。 */
    private static Instant instant(String text) {
        try {
            return text == null || text.isBlank() ? null : Instant.parse(text.strip());
        } catch (Exception unreadable) {
            return null;
        }
    }

    public Path file(Path dir) { return dir.resolve(requireSafeId(taskId, "任务编号") + ".json"); }

    /**
     * 文件名的唯一来源：任务编号会出现在路径里，必须挡住 {@code ../} 和盘符。
     *
     * <p>现在调用方都是可信的（目录由调用方给），但一旦接到模型或命令行输入，
     * 未校验的 id 就是任意路径写；这里先守住，比事后审计便宜。
     */
    static String requireSafeId(String id, String what) {
        if (id == null || !SAFE_ID.matcher(id).matches())
            throw new IllegalArgumentException(what + " 只能用字母、数字、点、下划线和连字符（1–80 个），收到：" + id);
        return id;
    }

    private static final java.util.regex.Pattern SAFE_ID =
        java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,80}");

    private TaskRun with(Map<String, Status> newStates, Map<String, Integer> newAttempts,
                         Map<String, String> newDetails, List<String> newLog) {
        return new TaskRun(taskId, treeId, treeVersion, channel, goal, newStates, receipt,
            newAttempts, newDetails, newLog, startedAt, drive);
    }
}
