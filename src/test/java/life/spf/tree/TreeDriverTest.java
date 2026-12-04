package life.spf.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 驱动器：让树自己往前走，同时守住「有界、可停、可接、只准一个」这四件事。
 *
 * <p>这里全部用**假步骤**（{@link TreeRunner.KeyedStep}），一个模型都不调：要证的正是
 * 「驱动器本身」的行为——预算、墙钟、租约、取消、崩溃之后接着做。真模型那一段在
 * {@code TreeStepTest} 里，用假模型覆盖。
 */
class TreeDriverTest {
    @TempDir Path root;

    private RunStore store() { return new RunStore(root.resolve("runs"), root.resolve("trees"), 3); }

    private static TaskTree.Node node(String id, String... deps) {
        return new TaskTree.Node(id, "子目标 " + id, List.of(deps), List.of("read_file"),
            "通过标准 " + id, TaskTree.Kind.SEQ);
    }

    /** 一条 a → b → c 的链：预算和崩溃的用例都靠它，「推了几步」才数得清。 */
    private static TaskTree chain() {
        return new TaskTree("brief", 1, "会前简报",
            List.of(node("a"), node("b", "a"), node("c", "b")));
    }

    private static TreeRunner.KeyedStep healthy(List<String> log) {
        return (node, key) -> {
            log.add(node.id());
            return TreeRunner.Outcome.done("做完了 " + node.id() + "（键 " + key + "）");
        };
    }

    private static final TreeRunner.Listener QUIET = null;

    // ---- 一路推到头 --------------------------------------------------------------------------------

    @Test void theDriverAdvancesTheWholeTreeWithoutAnyoneTypingDone() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-advance", tree, "cli");

        var executed = new ArrayList<String>();
        var result = new TreeDriver(store, healthy(executed), "用例", Clock.systemUTC())
            .drive("t-advance", TreeDriver.Limits.defaults(), QUIET);

        assertEquals(List.of("a", "b", "c"), executed, "一次驱动就该把整条链走完");
        assertTrue(result.finished());
        assertTrue(result.verdict().contains("全部节点完成"), result.verdict());
        assertEquals(3, result.steps(), "记录里要能说出这次推进了几步");
        // 结论落在盘上：关掉进程再打开，仍然知道每一步做出了什么。
        var onDisk = store.load("t-advance").orElseThrow();
        assertEquals(TaskRun.Status.DONE, onDisk.states().get("c"));
        assertEquals("做完了 c（键 t-advance:c）", onDisk.result("c"), "幂等键仍按「任务:节点」给出");
    }

    @Test void finishedNodesAreNeverDoneTwiceEvenIfTheDriverRunsAgain() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-again", tree, "cli");
        var driver = new TreeDriver(store, healthy(new ArrayList<>()), "用例", Clock.systemUTC());
        driver.drive("t-again", TreeDriver.Limits.defaults(), QUIET);

        var second = new ArrayList<String>();
        var again = new TreeDriver(store, healthy(second), "用例", Clock.systemUTC())
            .drive("t-again", TreeDriver.Limits.defaults(), QUIET);

        assertEquals(List.of(), second, "已经做完的节点一步都不该重跑：" + second);
        assertTrue(again.finished());
    }

    // ---- 停在人面前 --------------------------------------------------------------------------------

    @Test void aNodeThatNeedsAHumanStopsTheDriverAndSaysWhatToDo() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-human", tree, "cli");

        var executed = new ArrayList<String>();
        TreeRunner.KeyedStep step = (node, key) -> {
            if (node.id().equals("b")) return TreeRunner.Outcome.waiting("这句话要不要发？");
            executed.add(node.id());
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
        var result = new TreeDriver(store, step, "用例", Clock.systemUTC())
            .drive("t-human", TreeDriver.Limits.defaults(), QUIET);

        assertEquals(List.of("a"), executed, "停下来的那一步不执行，后面的也不许越过它");
        var onDisk = store.load("t-human").orElseThrow();
        assertEquals(TaskRun.Status.WAITING_APPROVAL, onDisk.states().get("b"));
        assertEquals(TaskRun.Status.WAITING_MATERIAL, onDisk.states().get("c"), "下游保持等材料");
        assertTrue(result.stop().contains("等你"), result.stop());
        assertTrue(result.stop().contains("点头"), "要说清它没有替你决定：" + result.stop());
        assertTrue(result.stop().contains("子目标 b"), "要指名是哪个节点：" + result.stop());
        // 停止原因写进运行记录（不只是内存里的返回值）：重开之后仍然看得出上次为什么停。
        assertEquals(result.stop(), onDisk.drive().stop(), "停止原因必须落盘");
        String record = Files.readString(store.recordFile("t-human"));
        assertTrue(record.contains("驱动"), "人读记录里要能看出驱动这件事：" + record);

        // 人确认之后接着推：从 b 继续，a 不重做。
        store.record(onDisk.approve(tree, "b"), tree);
        var resumed = new ArrayList<String>();
        var after = new TreeDriver(store, healthy(resumed), "用例", Clock.systemUTC())
            .drive("t-human", TreeDriver.Limits.defaults(), QUIET);
        assertEquals(List.of("b", "c"), resumed);
        assertTrue(after.finished());
    }

    // ---- 有界：步数预算与墙钟 ----------------------------------------------------------------------

    @Test void theStepBudgetStopsTheDriverAndIsWrittenIntoTheRunRecord() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-budget", tree, "cli");

        var executed = new ArrayList<String>();
        var result = new TreeDriver(store, healthy(executed), "用例", Clock.systemUTC())
            .drive("t-budget", TreeDriver.Limits.of(1), QUIET);

        assertEquals(List.of("a"), executed, "预算 1 步就只准推一步");
        assertTrue(result.stop().contains("步数预算"), result.stop());
        assertTrue(result.stop().contains("--max-steps"), "要告诉人怎么放宽：" + result.stop());
        var onDisk = store.load("t-budget").orElseThrow();
        assertTrue(onDisk.drive().stop().contains("步数预算"), "预算停在记录里也要有：" + onDisk.drive());
        assertFalse(onDisk.finished(), "只是预算用完，不是任务结束");

        // 再 drive 一次就接着做：预算不是「这一步死了」。
        var more = new ArrayList<String>();
        var next = new TreeDriver(store, healthy(more), "用例", Clock.systemUTC())
            .drive("t-budget", TreeDriver.Limits.defaults(), QUIET);
        assertEquals(List.of("b", "c"), more);
        assertTrue(next.finished());
    }

    @Test void theWallClockCapStopsTheDriverAndIsWrittenIntoTheRunRecord() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-clock", tree, "cli");

        // 一步就把时钟推过上限：墙钟是「停下来并说清楚」的界限，测试里不能真睡十分钟。
        var clock = new TickingClock();
        var executed = new ArrayList<String>();
        TreeRunner.KeyedStep step = (node, key) -> {
            executed.add(node.id());
            clock.advance(Duration.ofMinutes(6));
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
        var result = new TreeDriver(store, step, "用例", clock)
            .drive("t-clock", new TreeDriver.Limits(10, Duration.ofMinutes(5)), QUIET);

        assertEquals(List.of("a"), executed, "墙钟到点之后不再开新的节点");
        assertTrue(result.stop().contains("墙钟"), result.stop());
        assertTrue(result.stop().contains("5 分钟"), "要说清上限是多少：" + result.stop());
        var onDisk = store.load("t-clock").orElseThrow();
        assertTrue(onDisk.drive().stop().contains("墙钟"), "墙钟停止也要落盘：" + onDisk.drive());
        assertEquals(TaskRun.Status.EXECUTABLE, onDisk.states().get("b"), "停下时不该有节点被劈成两半");
    }

    // ---- 只准一个驱动器 ----------------------------------------------------------------------------

    @Test void aSecondDriverOnTheSameRunIsRefusedAndCanTryAgainAfterTheFirstStops() throws Exception {
        var store = store();
        var tree = new TaskTree("brief", 1, "抢一条运行", List.of(node("only")));
        store.start("t-lock", tree, "cli");

        var refusal = new String[1];
        var loser = new TreeDriver(store, (node, key) -> {
            // 第一个驱动器推到一半时，第二个（比如另一个标签页）也想推同一条运行。
            try {
                new TreeDriver(store, (n, k) -> TreeRunner.Outcome.done("不该跑到这里"), "第二个驱动器",
                    Clock.systemUTC()).drive("t-lock", TreeDriver.Limits.defaults(), QUIET);
                refusal[0] = "竟然没被拒绝";
            } catch (IllegalStateException refused) {
                refusal[0] = refused.getMessage();
            }
            return TreeRunner.Outcome.done("第一个驱动器做完了");
        }, "第一个驱动器", Clock.systemUTC());

        var result = loser.drive("t-lock", TreeDriver.Limits.defaults(), QUIET);

        assertNotNull(refusal[0]);
        assertTrue(refusal[0].contains("已经有驱动器"), "第二个驱动器必须被明确拒绝：" + refusal[0]);
        assertTrue(refusal[0].contains("第一个驱动器"), "要说得清是谁在推：" + refusal[0]);
        assertTrue(refusal[0].contains("接着做"), "要告诉人怎么收场：" + refusal[0]);
        assertTrue(result.finished(), "被拒绝的那一方不该影响正在跑的这一步");

        // 第一个驱动器结束之后，租约松开，别人可以接着推（运行记录没被写坏）。
        assertFalse(TreeDriver.driving(store, "t-lock"), "跑完之后不该还挂着「正在驱动」");
        var afterwards = new TreeDriver(store, (node, key) -> TreeRunner.Outcome.done("又推了一步"),
            "用例", Clock.systemUTC()).drive("t-lock", TreeDriver.Limits.defaults(), QUIET);
        assertTrue(afterwards.finished(), "没有可推进的节点：上一个驱动器已经把它做完了");
    }

    /**
     * 被拒绝的那一方**不能顺手把正在跑的那一方的取消信号摘掉**。
     *
     * <p>两个标签页点同一个「往前推」时：第二个被文件锁挡住、明确报错，这没问题；
     * 但如果它在退出时把「谁在驱动」这条登记删了，正在跑的那个就从「可叫停」变成「叫不停」——
     * 恰恰是最需要叫停的时候。这条注册必须由拿到租约的那一方独占。
     */
    @Test void aRefusedSecondDriverDoesNotStealTheCancelSignalOfTheOneThatIsDriving() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-signal", tree, "cli");

        var executed = new ArrayList<String>();
        var refusal = new String[1];
        TreeRunner.KeyedStep step = (node, key) -> {
            executed.add(node.id());
            if (node.id().equals("a")) {
                try {
                    new TreeDriver(store, (n, k) -> TreeRunner.Outcome.done("不该跑到这里"), "第二个驱动器",
                        Clock.systemUTC()).drive("t-signal", TreeDriver.Limits.defaults(), QUIET);
                    refusal[0] = "竟然没被拒绝";
                } catch (IllegalStateException refused) {
                    refusal[0] = refused.getMessage();
                }
                assertTrue(TreeDriver.driving(store, "t-signal"),
                    "被拒绝的那个不能把正在跑的那个的「正在驱动」抹掉——否则界面上的「叫停」永远是灰的");
                assertTrue(TreeDriver.cancel(store, "t-signal"),
                    "被拒绝之后仍然要能叫停正在跑的那一个");
            }
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
        var result = new TreeDriver(store, step, "第一个驱动器", Clock.systemUTC())
            .drive("t-signal", TreeDriver.Limits.defaults(), QUIET);

        assertNotNull(refusal[0]);
        assertTrue(refusal[0].contains("已经有驱动器"), refusal[0]);
        assertEquals(List.of("a"), executed, "取消在节点之间生效：这一步做完就停");
        assertTrue(result.stop().contains("取消"), result.stop());
    }

    // ---- 崩溃与取消：停了能接，已完成的不会重做 ----------------------------------------------------

    @Test void aCrashMidStepIsRecoveredOnTheNextDriveWithoutRedoingFinishedNodes() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-crash", tree, "cli");

        var reached = new ArrayList<String>();
        var crashed = new boolean[] {false};
        TreeRunner.KeyedStep fragile = (node, key) -> {
            reached.add(node.id());
            if (node.id().equals("b") && !crashed[0]) {
                crashed[0] = true;
                // 和断电同一种效果：执行器只接 Exception，Error 会直接穿透出去。
                throw new AssertionError("进程在 b 这一步被杀");
            }
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
        assertThrows(Error.class, () -> new TreeDriver(store, fragile, "用例", Clock.systemUTC())
            .drive("t-crash", TreeDriver.Limits.defaults(), QUIET));

        // 崩溃现场留在盘上，而且驱动器没把自己的收尾写成「这一步做完了」。
        var afterCrash = store.load("t-crash").orElseThrow();
        assertEquals(TaskRun.Status.RUNNING, afterCrash.states().get("b"), "崩溃现场必须留在盘上");
        assertEquals(TaskRun.Status.DONE, afterCrash.states().get("a"), "已经完成的仍是完成");

        // 重启：重开收回 b，接着做 b、c，a 一步都不重跑。
        var resumed = new ArrayList<String>();
        var result = new TreeDriver(store, healthy(resumed), "用例", Clock.systemUTC())
            .drive("t-crash", TreeDriver.Limits.defaults(), QUIET);
        assertEquals(List.of("b", "c"), resumed, "从断点接着做，不是从头来：" + resumed);
        assertTrue(result.finished());
        assertEquals(List.of("a", "b"), reached, "a 只跑过一次：" + reached);
    }

    @Test void cancellingStopsBetweenNodesAndLeavesTheRunResumable() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-cancel", tree, "cli");

        var executed = new ArrayList<String>();
        TreeRunner.KeyedStep step = (node, key) -> {
            executed.add(node.id());
            // 用户在这一步之后点了「取消」（或者按了 Ctrl-C 的干净版本）。
            TreeDriver.cancel(store, "t-cancel");
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
        var result = new TreeDriver(store, step, "用例", Clock.systemUTC())
            .drive("t-cancel", TreeDriver.Limits.defaults(), QUIET);

        assertEquals(List.of("a"), executed, "取消发生在节点之间：当前这一步做完就停");
        assertTrue(result.stop().contains("取消"), result.stop());
        assertTrue(store.load("t-cancel").orElseThrow().drive().stop().contains("取消"), "取消也要落盘");
        assertFalse(TreeDriver.driving(store, "t-cancel"), "取消之后不该还挂着「正在驱动」");

        var resumed = new ArrayList<String>();
        new TreeDriver(store, healthy(resumed), "用例", Clock.systemUTC())
            .drive("t-cancel", TreeDriver.Limits.defaults(), QUIET);
        assertEquals(List.of("b", "c"), resumed, "取消不等于放弃：接着做就好");
    }

    @Test void cancellingARunThatIsNotDrivingSaysSoInsteadOfPretending() {
        var store = store();
        assertFalse(TreeDriver.cancel(store, "never-started"), "没有在驱动就不要假装取消成功");
    }

    // ---- 失败了不装作做完，也不在循环里重试 --------------------------------------------------------

    @Test void aFailedStepIsNotRetriedByLaterDrives() throws Exception {
        var store = store();
        var tree = chain();
        store.start("t-fail", tree, "cli");

        var calls = new ArrayList<String>();
        TreeRunner.KeyedStep step = (node, key) -> {
            calls.add(node.id());
            return TreeRunner.Outcome.failed("材料目录不存在");
        };
        var first = new TreeDriver(store, step, "用例", Clock.systemUTC())
            .drive("t-fail", TreeDriver.Limits.defaults(), QUIET);
        assertTrue(first.verdict().contains("材料目录不存在"), first.verdict());

        new TreeDriver(store, step, "用例", Clock.systemUTC())
            .drive("t-fail", TreeDriver.Limits.defaults(), QUIET);

        assertEquals(List.of("a"), calls, "失败节点不会被自动重跑（要人先 retry）：" + calls);
        assertEquals(TaskRun.Status.WAITING_MATERIAL, store.load("t-fail").orElseThrow().states().get("b"),
            "它的下游保持等材料");
    }

    // ---- 工具件 ------------------------------------------------------------------------------------

    /** 会走的时钟：墙钟上限的用例不能真睡十分钟，但也不能假装时间是别的样子。 */
    private static final class TickingClock extends Clock {
        private Instant now = Instant.parse("2026-12-02T09:00:00Z");

        void advance(Duration by) { now = now.plus(by); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
