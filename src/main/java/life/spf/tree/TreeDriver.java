package life.spf.tree;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工作树的驱动器：让**它自己**把一条运行往前推，而不是每一步都由人喊一句 {@code tree done}。
 *
 * <p>它不新造执行引擎，只把已有的四件事接起来：
 * <ol>
 *   <li>{@link TreeRunner} 管「现在轮到谁、这一步算不算过、崩了从哪接上」（意图先落盘、尝试上限、{@code recover}）；</li>
 *   <li>注入的 {@link TreeRunner.KeyedStep} 管「这一步真的怎么做」——生产里是把模型塞进去让它用节点声明的工具做完这一步
 *       （{@code life.spf.TreeStep}），测试里是假步骤；</li>
 *   <li>内核风险门在<b>注入的那一侧</b>生效，驱动器自己没有任何「放行」的权力；</li>
 *   <li>{@link TaskRun} 记下谁在驱动、为什么停下。</li>
 * </ol>
 *
 * <p>四条只有驱动器才需要、因此写在这里的约束：
 * <ul>
 *   <li><b>有界。</b>一次驱动最多跑 {@link Limits#maxSteps()} 个节点、最多花 {@link Limits#maxWallClock()}，
 *       停下的原因写进运行记录并出现在结论里。一个「跑到明天早上」的驱动器和一个死循环没有区别。</li>
 *   <li><b>一条运行只有一个驱动器。</b>靠 {@code runs/<任务编号>.lock} 上的系统文件锁排他：
 *       两个工作台标签页、或者命令行与工作台同时点，第二个会被明确拒绝，而不是两边各推一步。</li>
 *   <li><b>停在人面前不装糊涂。</b>节点需要人（等确认）就地停下，把「你要做什么」写进结论；
 *       驱动器没有替人点头的路径。</li>
 *   <li><b>随时能停、停了能接。</b>取消（或 Ctrl-C）之后运行记录仍然可读：已完成的不重做，
 *       断在执行中的那一步下次开跑会被 {@code recover} 收回来。</li>
 * </ul>
 *
 * <p>为什么每推一个节点就重新落一次盘、而不是攒到最后一起写：驱动一个长任务时，进程被杀是常态
 * 而不是意外。记录落后于事实的那一刻，恢复就变成了猜。
 */
public final class TreeDriver {
    /** 一次驱动默认最多推进几个节点。够做完「读→写→核验」这类短链，又不会一次压上几十步。 */
    public static final int DEFAULT_MAX_STEPS = 20;
    /** 一次驱动默认最多花多久。模型每步几十秒，十分钟大约是二十步的量级。 */
    public static final Duration DEFAULT_MAX_WALL_CLOCK = Duration.ofMinutes(10);

    /** 一次驱动的预算。两个上限都是「停下来并把原因写清楚」的界限，不是重试策略。 */
    public record Limits(int maxSteps, Duration maxWallClock) {
        public Limits {
            if (maxSteps < 1) throw new IllegalArgumentException("maxSteps 至少为 1");
            if (maxWallClock == null || maxWallClock.isZero() || maxWallClock.isNegative())
                throw new IllegalArgumentException("maxWallClock 必须大于 0");
        }

        public static Limits defaults() { return new Limits(DEFAULT_MAX_STEPS, DEFAULT_MAX_WALL_CLOCK); }

        public static Limits of(int maxSteps) { return new Limits(maxSteps, DEFAULT_MAX_WALL_CLOCK); }
    }

    /**
     * 一次驱动的结果。
     *
     * @param stop 驱动器为什么停下（空串表示「没有可推进的节点了」，由树自己的结论解释）
     * @param steps 本次真正推进了几个节点（进终态或进等待态才算推进）
     */
    public record Result(TaskRun run, TaskTree tree, List<String> executed, List<String> failed,
                         List<String> waiting, String stop, int steps) {
        public boolean finished() { return run.finished(); }

        /** 结论：先说自己为什么停，再说这棵树停在哪、下一步该做什么。 */
        public String verdict() {
            var text = new StringBuilder();
            if (!stop.isBlank()) text.append("驱动停下：").append(stop).append('\n');
            text.append(TreeRunner.verdict(tree, run));
            return text.toString().strip();
        }

        /** 给人看的汇报（命令行、智能体工具、工作台共用这一段）。 */
        public String text() {
            var out = new StringBuilder();
            out.append("驱动 ").append(run.taskId()).append("：")
                .append(TreeRunner.progress(tree, run)).append('\n');
            if (executed.isEmpty() && failed.isEmpty() && waiting.isEmpty()) {
                out.append("本次没有推进任何节点。\n");
            } else {
                if (!executed.isEmpty()) out.append("本次完成：")
                    .append(String.join("；", goalsWithReason(executed))).append('\n');
                if (!failed.isEmpty()) out.append("本次失败：")
                    .append(String.join("；", goalsWithReason(failed))).append('\n');
                if (!waiting.isEmpty()) out.append("停在这里等你：")
                    .append(String.join("；", goalsWithReason(waiting))).append('\n');
            }
            out.append("本次推进 ").append(steps).append(" 步。\n");
            out.append('\n').append(verdict());
            return out.toString().strip();
        }

        private List<String> goalsWithReason(List<String> ids) {
            var out = new ArrayList<String>();
            for (String id : ids) {
                var node = tree.node(id);
                String why = run.result(id);
                // 结论可能是一整段模型的话：汇报里留一句话的长度，全文去运行记录里看。
                if (why.length() > 240) why = why.substring(0, 240) + "…";
                out.add((node == null ? id : node.goal()) + (why.isBlank() ? "" : "（" + why + "）"));
            }
            return out;
        }
    }

    /**
     * 正在驱动的运行：任务键 → 取消信号。
     *
     * <p>只在本进程内有效，而且刻意如此：跨进程「取消」要么需要一套信号文件、要么需要 IPC，
     * 两者都会长成一个假的控制面。跨进程的停法是关窗口 / Ctrl-C——那种停法由
     * {@code recover} 兜底，运行照样能接着做。
     */
    private static final Map<String, AtomicBoolean> SIGNALS = new ConcurrentHashMap<>();

    private final RunStore store;
    private final TreeRunner.KeyedStep step;
    private final String who;
    private final Clock clock;

    public TreeDriver(RunStore store, TreeRunner.KeyedStep step) {
        this(store, step, "驱动器", Clock.systemUTC());
    }

    /**
     * @param who   谁在驱动（「命令行」「工作台」「智能体」），会写进运行记录的租约里，
     *              两个入口同时点的时候，后来者从记录里就能看出前面那个是谁
     * @param clock 只为测试而注入：墙钟上限要在用例里瞬间过期，不能真睡十分钟
     */
    public TreeDriver(RunStore store, TreeRunner.KeyedStep step, String who, Clock clock) {
        this.store = store;
        this.step = step;
        this.who = who == null || who.isBlank() ? "驱动器" : who.strip();
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 取消一条正在驱动的运行。
     *
     * @return 这条运行此刻确实在驱动时返回 true；没有在驱动返回 false（调用方据此说清「现在没有可取消的」）
     */
    public static boolean cancel(RunStore store, String taskId) {
        var signal = SIGNALS.get(signalKey(store, taskId));
        if (signal == null) return false;
        signal.set(true);
        return true;
    }

    /** 这条运行现在有驱动器吗（同进程视角）。界面据此决定「取消」按钮要不要亮。 */
    public static boolean driving(RunStore store, String taskId) {
        return SIGNALS.containsKey(signalKey(store, taskId));
    }

    private static String signalKey(RunStore store, String taskId) {
        return store.runsDir().toAbsolutePath().normalize() + "|" + taskId;
    }

    /**
     * 把一条运行往前推，直到它推不动为止。
     *
     * @param listener 每推进一步就回调一次（界面进度）；可为 null
     * @throws IllegalStateException 这条运行已经有驱动器在推进（同一时刻只允许一个）
     */
    public Result drive(String taskId, Limits limits, TreeRunner.Listener listener) throws Exception {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("需要任务编号");
        Limits bounds = limits == null ? Limits.defaults() : limits;
        String key = signalKey(store, taskId);
        try (var lease = lock(taskId)) {
            // 拿到排他租约**之后**才登记「取消」信号，退出时也只摘自己那一条。
            //
            // 先登记再抢锁会留下一个很难看的坑：被拒绝的那个驱动器和正在跑的那个是同一个键，
            // 它在退出时顺手把那条登记删掉——于是「叫停」对一条真的在推进的运行永久失效，
            // 恰恰是最需要它的时候。登记的所有权必须跟着租约走。
            var signal = new AtomicBoolean();
            SIGNALS.put(key, signal);
            try {
                return advance(taskId, bounds, listener, signal);
            } finally {
                SIGNALS.remove(key, signal);
            }
        }
    }

    /** 真正往前推的那一段。调用方负责持着租约、登记好取消信号、并在结束时摘掉它。 */
    private Result advance(String taskId, Limits bounds, TreeRunner.Listener listener, AtomicBoolean signal)
            throws Exception {
        // 打开即恢复：上次断在执行中的节点在这里被收回来（可能是重做，也可能已经用满尝试上限）。
        var run = store.open(taskId);
        var tree = store.treeOf(run);
        String holder = who + "（进程 " + ProcessHandle.current().pid() + "）";
        Instant since = clock.instant();
        Instant until = since.plus(bounds.maxWallClock());
        // 先落「谁在驱动」，再动手：租约的可见性比它的强制性更重要——出问题时人要能看见是谁。
        run = store.record(run.withDrive(new TaskRun.Drive(holder, since, until, "")).note("[驱动] " + holder + " 开始驱动，上限 "
            + bounds.maxSteps() + " 步 / " + human(bounds.maxWallClock())), tree);

        var executed = new ArrayList<String>();
        var failed = new ArrayList<String>();
        var waiting = new ArrayList<String>();
        String stop = "";
        int used = 0;
        // 走到任何一个停下的理由（包括「没有可推进的节点」）就把这一位置成 false；
        // 它还是 true 说明这一轮是被中断的（异常／进程被结束），那也得有个说法，
        // 否则记录里「为什么停」是空的，下次开跑的人只能靠猜。
        boolean interrupted = true;
        // 一次只推一个节点：预算、墙钟、取消都在**节点之间**判定，
        // 于是「停下来」永远落在一个干净的边界上，不会把某一步劈成两半。
        var runner = new TreeRunner(1, store.maxAttempts());
        try {
            while (true) {
                if (signal.get()) {
                    stop = "收到取消，在节点之间停下了（已完成的不会重做；下次 drive 会接着做）";
                    break;
                }
                if (used >= bounds.maxSteps()) {
                    stop = "本次驱动已推进 " + used + " 步，达到步数预算 " + bounds.maxSteps()
                        + "。下一步：再 drive 一次接着做，或者给一个更大的 --max-steps";
                    break;
                }
                if (!clock.instant().isBefore(until)) {
                    stop = "墙钟到点（本次上限 " + human(bounds.maxWallClock()) + "，已推进 " + used
                        + " 步）。下一步：再 drive 一次接着做";
                    break;
                }
                var report = runner.runKeyed(tree, run, step, store.runsDir(), listener);
                run = report.run();
                // 每推进一步刷新人读记录：驱动一个跨天的任务时，「记录落后于事实」就等于恢复靠猜。
                store.saveWithRecord(run, tree);
                executed.addAll(report.executed());
                failed.addAll(report.failed());
                waiting.addAll(report.waiting());
                int moved = report.executed().size() + report.failed().size() + report.waiting().size();
                if (moved == 0) {
                    // 没有可推进的节点：全部完成、全部卡住、或者卡在一个已经失败的节点后面。
                    // 具体是哪种由树自己的结论说明，驱动器不替它编。
                    stop = "";
                    break;
                }
                used += moved;
                if (!report.waiting().isEmpty()) {
                    // 需要人：就地停下，把「你要做什么」写清楚。驱动器没有替你点头的路径。
                    // 具体该放行、还是该标记完成、还是该亲手做，写在那一步自己的结论里——
                    // 驱动器不替它猜（不同节点的停法不一样，猜错一次就等于指错方向）。
                    stop = "停在这里等你：" + names(tree, report.waiting())
                        + "。驱动没有替你点头；这一步该怎么做见它的结论"
                        + "（工作台的「放行 / 标记完成 / 重试」各管一种停法），处理完再 drive 一次就接着做";
                    break;
                }
            }
            interrupted = false;
        } finally {
            if (interrupted)
                stop = "驱动被中断（出错、或者进程被结束），没有走到任何一个停止点。"
                    + "断在执行中的那一步下次 drive 会先被收回来接着做，已完成的不会重做";
            // 无论怎么结束（正常停、取消、中断、还是被 Error 带走），都要把停止原因写下来。
            // 这里重读盘上的记录：崩溃时 TreeRunner 已经把「执行中」写进去了，
            // 拿内存里那份旧的覆盖回去会抹掉崩溃现场，恢复就再也认不出这一步。
            persistStop(taskId, run, tree, holder, until, stop);
        }
        var latest = store.load(taskId).orElse(run);
        return new Result(latest, tree, List.copyOf(executed), List.copyOf(failed),
            List.copyOf(waiting), stop, used);
    }

    /**
     * 收尾：把「谁在驱动（已松开）」和「为什么停下」写进记录。
     *
     * <p>写失败不能盖掉原来那个异常（如果是崩溃，那个异常比这条记录重要），所以这里只记日志。
     */
    private void persistStop(String taskId, TaskRun fallback, TaskTree tree, String holder,
                             Instant until, String stop) {
        try {
            var onDisk = store.load(taskId).orElse(fallback);
            var recorded = onDisk.drive();
            String reason = stop == null ? "" : stop;
            var updated = onDisk.withDrive(new TaskRun.Drive(holder, recorded.since(), until, reason));
            if (!reason.isBlank()) updated = updated.note("[驱动] 停下：" + reason);
            store.saveWithRecord(updated, tree);
        } catch (Exception ignored) {
            System.getLogger(TreeDriver.class.getName()).log(System.Logger.Level.WARNING,
                "驱动结束后没能写回运行记录 " + taskId, ignored);
        }
    }

    private static String names(TaskTree tree, List<String> ids) {
        var out = new ArrayList<String>();
        for (String id : ids) {
            var node = tree.node(id);
            out.add(node == null ? id : node.goal() + (node.accept().isBlank() ? "" : "（" + node.accept() + "）"));
        }
        return String.join("；", out);
    }

    /** 人话的时长：记录和结论里要写「十分钟」，不是「PT10M」。 */
    static String human(Duration value) {
        long seconds = value.toSeconds();
        if (seconds < 60) return seconds + " 秒";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " 分钟";
        long hours = minutes / 60;
        long rest = minutes % 60;
        // 整点不写成「1 小时 0 分钟」：堆在结论里的零头会让人以为这是个估算值。
        return rest == 0 ? hours + " 小时" : hours + " 小时 " + rest + " 分钟";
    }

    /**
     * 拿这条运行的驱动器租约。
     *
     * <p>用系统文件锁而不是记录里的时间戳：进程被杀、断电、被任务管理器结束，锁都由系统释放，
     * 不需要「租约过期」这种要靠时钟正确才成立的判断。同一进程里重复进入同一把锁会抛
     * {@link OverlappingFileLockException}，那正是「另一个标签页已经在推了」。
     */
    private Lease lock(String taskId) throws Exception {
        String safe = TaskRun.requireSafeId(taskId, "任务编号");
        Files.createDirectories(store.runsDir());
        Path file = store.runsDir().resolve(safe + ".lock");
        var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock held;
        try {
            held = channel.tryLock();
        } catch (OverlappingFileLockException sameProcess) {
            held = null;
        } catch (Exception failure) {
            try { channel.close(); } catch (Exception ignored) { /* 关不上也不会让错误隐身 */ }
            throw failure;
        }
        if (held == null) {
            try { channel.close(); } catch (Exception ignored) { /* 同上 */ }
            throw new IllegalStateException("这条运行已经有驱动器在推进：" + describeHolder(taskId)
                + "。同一条运行只允许一个驱动器（两个标签页同时推进会各推一步、把记录写乱）。"
                + "要它停下：等它跑完、在工作台点「取消」，或者直接关掉那个窗口——"
                + "关掉之后运行照样能接着做，不会坏");
        }
        return new Lease(file, channel, held);
    }

    /** 记录里写着谁在驱动；读不到就说读不到，不要编一个。 */
    private String describeHolder(String taskId) {
        try {
            var recorded = store.load(taskId).map(TaskRun::drive).orElse(TaskRun.Drive.NONE);
            if (recorded.holder().isBlank()) return "（记录里没有写谁，可能刚被拒绝）";
            return recorded.holder() + (recorded.until() == null ? "" : "，声称租约到 " + recorded.until());
        } catch (Exception unreadable) {
            return "（运行记录读不出来：" + unreadable.getClass().getSimpleName() + "）";
        }
    }

    /** 一次性租约：锁、通道、以及那个只为看得见而留下的 .lock 文件。 */
    private record Lease(Path file, FileChannel channel, FileLock held) implements AutoCloseable {
        @Override public void close() {
            try { held.release(); } catch (Exception ignored) { /* 系统已经收回 */ }
            try { channel.close(); } catch (Exception ignored) { /* 同上 */ }
            try { Files.deleteIfExists(file); } catch (Exception ignored) { /* 留一个空文件也无害 */ }
        }
    }
}
