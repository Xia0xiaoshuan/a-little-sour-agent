package life.spf.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作树的持久性：崩溃之后能不能接着做、会不会把做过的事再做一遍、停了之后说不说得清为什么。
 *
 * <p>这些用例针对的是一个此前已验证的缺陷：节点在执行中被杀，状态停在 {@code RUNNING}，
 * 而「可执行」只认 {@code EXECUTABLE}，于是那个节点永远不会再被选中，整条依赖链永久停摆。
 * 这里用「步骤里抛出 Error」来模拟进程被杀——{@code TreeRunner} 只接 {@code Exception}，
 * {@code Error} 会直接穿透出去，和断电、被任务管理器结束是同一种效果：
 * 意图已落盘（执行中 + 第几次尝试），执行没回来。
 */
class TreeDurabilityTest {
    @TempDir Path root;

    private RunStore store(int maxAttempts) {
        return new RunStore(root.resolve("runs"), root.resolve("trees"), maxAttempts);
    }

    private static TaskTree.Node node(String id, String... deps) {
        return new TaskTree.Node(id, "子目标 " + id, List.of(deps), List.of("read_file"),
            "通过标准 " + id, TaskTree.Kind.SEQ);
    }

    private static TaskTree chain() {
        return new TaskTree("brief", 1, "会前简报",
            List.of(node("a"), node("b", "a"), node("c", "b")));
    }

    /** 模拟「这一步跑到一半进程没了」：Error 不会被执行器当成失败结果，而是直接穿透。 */
    private static TreeRunner.Step crash(String why) {
        return ignored -> { throw new AssertionError(why); };
    }

    private static TreeRunner.Step healthy(List<String> log) {
        return node -> {
            log.add(node.id());
            return TreeRunner.Outcome.done("做完了 " + node.id());
        };
    }

    // ---- P0：崩溃之后节点还能再跑 ----------------------------------------------------------------

    @Test void aNodeThatCrashedMidStepIsRunnableAgainAfterReopen() throws Exception {
        var store = store(3);
        var tree = chain();
        var runner = new TreeRunner(50, 3);
        store.start("task-crash", tree, "cli");

        // 第一次跑：a 开始执行，进程「被杀」。
        var first = store.load("task-crash").orElseThrow();
        assertThrows(Error.class, () -> runner.run(tree, first, crash("进程被杀"), store.runsDir(), null));

        // 崩溃现场必须留在盘上：状态是执行中，而且知道这是第 1 次尝试。
        var afterCrash = store.load("task-crash").orElseThrow();
        assertEquals(TaskRun.Status.RUNNING, afterCrash.states().get("a"),
            "崩溃之后记录里应当是「执行中」：" + afterCrash.states());
        assertEquals(1, afterCrash.attemptOf("a"), "要记下这是第几次尝试");

        // 重开（就是重启之后做的第一件事）：停在执行中的节点必须被收回成可执行。
        var reopened = store.open("task-crash");
        assertEquals(TaskRun.Status.EXECUTABLE, reopened.states().get("a"),
            "重开之后崩溃的节点必须重新可跑，否则整条依赖链永久停摆：" + reopened.states());
        assertEquals(List.of("a"), reopened.ready(tree), "收回之后它就该是下一个要跑的节点");

        // 接着做：不需要重建任务，做完剩下的两步。
        var executed = new ArrayList<String>();
        var report = runner.run(tree, reopened, healthy(executed), store.runsDir(), null);
        assertEquals(List.of("a", "b", "c"), executed, "从崩溃的地方接着做，不是从头来");
        assertTrue(report.finished());
    }

    @Test void theRunnerReclaimsStaleNodesBeforeItStartsEvenWithoutReopeningFirst() throws Exception {
        var store = store(3);
        var tree = chain();
        var runner = new TreeRunner(50, 3);
        store.start("task-reclaim", tree, "cli");

        // 崩一次，然后**不**经过 store.open，直接把盘上那条记录交给执行器：
        // 执行器自己会先收回，所以任何调用点都不会再踩「永久停摆」这个坑。
        var crashed = store.load("task-reclaim").orElseThrow();
        assertThrows(Error.class, () -> runner.run(tree, crashed, crash("进程被杀"), store.runsDir(), null));

        var executed = new ArrayList<String>();
        var report = runner.run(tree, store.load("task-reclaim").orElseThrow(), healthy(executed),
            store.runsDir(), null);
        assertEquals(List.of("a"), report.reclaimed(), "报告里要说清这次收回了哪个节点");
        assertEquals(List.of("a", "b", "c"), executed);
    }

    @Test void aNodeThatAlwaysCrashesGivesUpWithAnExplanationInsteadOfLoopingForever() throws Exception {
        var store = store(3);
        var tree = chain();
        var runner = new TreeRunner(50, 3);
        store.start("task-loop", tree, "cli");

        // 连续崩三次：三次都停在执行中，每次都被收回来。
        for (int round = 1; round <= 3; round++) {
            final int attempt = round;
            var run = store.open("task-loop");
            assertEquals(TaskRun.Status.EXECUTABLE, run.states().get("a"),
                "第 " + attempt + " 次自动重试之前，节点应当是可执行的");
            assertThrows(Error.class, () -> runner.run(tree, run, crash("又崩了"), store.runsDir(), null),
                "第 " + attempt + " 次仍然崩");
        }

        // 第四次打开：达到上限，记失败并写明原因——不是无限重试，也不是沉默停摆。
        var exhausted = store.open("task-loop");
        assertEquals(TaskRun.Status.FAILED, exhausted.states().get("a"),
            "连续崩到上限之后必须记失败：" + exhausted.states());
        String why = exhausted.result("a");
        assertTrue(why.contains("上限"), "结论里要写清是「尝试次数用完」：" + why);
        assertEquals(3, exhausted.attemptOf("a"), "失败时仍能查到最后用了几次：" + exhausted.attemptOf("a"));

        var verdict = TreeRunner.verdict(tree, exhausted);
        assertTrue(verdict.contains("尝试次数已用完"), "结论要解释为什么放弃：" + verdict);
        assertTrue(verdict.contains("子目标 a"), "结论要指明是哪个节点：" + verdict);
        assertTrue(verdict.contains("重试"), "结论要给出下一步能做什么：" + verdict);
        assertFalse(exhausted.ready(tree).contains("a"), "放弃之后不再自动选中它");

        // 人接手之后仍然能救：手动重试把自动计数清零，节点重新可跑。
        var rescued = exhausted.retry(tree, "a");
        assertEquals(TaskRun.Status.EXECUTABLE, rescued.states().get("a"));
        assertEquals(0, rescued.attemptOf("a"), "人接手了，自动上限不该再挡着它");
    }

    @Test void waitingRepeatedlyIsNotMistakenForACrashLoop() throws Exception {
        var store = store(2);
        var tree = new TaskTree("brief", 1, "等确认", List.of(node("a")));
        var runner = new TreeRunner(50, 2);
        store.start("task-wait", tree, "qq");

        // 反复「等人确认」五次：这是有意暂停，不该把尝试计数攒到上限。
        for (int round = 1; round <= 5; round++) {
            final int nth = round;
            var run = store.open("task-wait");
            runner.run(tree, run, n -> TreeRunner.Outcome.waiting("等你确认发送对象 " + nth),
                store.runsDir(), null);
            var waiting = store.open("task-wait");
            assertEquals(TaskRun.Status.WAITING_APPROVAL, waiting.states().get("a"));
            assertEquals(0, waiting.attemptOf("a"), "等人之后连续尝试计数应当清零");
            store.record(waiting.approve(tree, "a"), tree);
        }

        // 全部放行之后一次真崩溃，仍然应当是可重做的，而不是直接判失败。
        var beforeCrash = store.open("task-wait");
        assertThrows(Error.class, () -> runner.run(tree, beforeCrash, crash("这次真的崩了"),
            store.runsDir(), null));
        var reopened = store.open("task-wait");
        assertEquals(TaskRun.Status.EXECUTABLE, reopened.states().get("a"),
            "等人不算崩溃，之后第一次崩溃仍应可重做：" + reopened.states());
    }

    @Test void aSingleNodeTreeThatCrashesToTheCapStillExplainsItself() throws Exception {
        // 单节点树的「崩到放弃」是结束态（剩下的全是终态），很容易掉进「全部完成」那一支——
        // 那样用户会看到「跑完了」，而实际上什么都没做成。
        var store = store(1);
        var tree = new TaskTree("brief", 1, "只做一件事", List.of(node("a")));
        var runner = new TreeRunner(50, 1);
        store.start("task-single", tree, "cli");

        assertThrows(Error.class, () -> runner.run(tree, store.open("task-single"), crash("崩"),
            store.runsDir(), null));
        var exhausted = store.open("task-single");
        assertEquals(TaskRun.Status.FAILED, exhausted.states().get("a"));
        assertTrue(exhausted.finished(), "只剩一个终态节点时，这条运行确实结束了");

        var verdict = TreeRunner.verdict(tree, exhausted);
        assertTrue(verdict.contains("尝试次数已用完"), verdict);
        assertFalse(verdict.contains("全部节点完成"), "不能把「崩到放弃」说成完成：" + verdict);
        assertTrue(verdict.contains("下一步"), verdict);
    }

    // ---- 幂等：做过的事不会被再做一遍 --------------------------------------------------------------

    @Test void aStepGetsAStableIdempotencyKeySoSideEffectsCanBeDeduplicated() throws Exception {
        var store = store(3);
        var tree = new TaskTree("brief", 1, "发消息", List.of(node("a")));
        var runner = new TreeRunner(50, 3);
        store.start("task-key", tree, "qq");

        var keys = new ArrayList<String>();
        var effects = new ArrayList<String>();
        // 这一步的副作用按幂等键去重：重放时同一个键不会再做一次。
        TreeRunner.KeyedStep step = (n, key) -> {
            keys.add(key);
            if (!effects.contains(key)) effects.add(key);
            if (keys.size() == 1) throw new AssertionError("副作用做完之后进程被杀");
            return TreeRunner.Outcome.done("消息已发出：" + key);
        };

        var first = store.load("task-key").orElseThrow();
        assertThrows(Error.class, () -> runner.runKeyed(tree, first, step, store.runsDir(), null));

        var reopened = store.open("task-key");
        var report = runner.runKeyed(tree, reopened, step, store.runsDir(), null);

        assertEquals(2, keys.size(), "节点确实重跑了一次：" + keys);
        assertEquals(keys.get(0), keys.get(1), "重跑必须拿到同一个幂等键，否则去重无从谈起：" + keys);
        assertEquals("task-key:a", keys.get(0), "键的形态是 任务编号:节点编号，不含尝试次数");
        assertEquals(1, effects.size(), "外部副作用只发生一次——这正是幂等键存在的理由：" + effects);
        assertEquals(2, report.run().attemptOf("a"), "记录里仍看得到一共试了两次");
    }

    @Test void replayNeverExecutesNodesThatAlreadyFinished() throws Exception {
        var store = store(3);
        var tree = chain();
        var runner = new TreeRunner(50, 3);
        store.start("task-replay", tree, "cli");

        var first = store.load("task-replay").orElseThrow();
        var done = new ArrayList<String>();
        var firstReport = runner.run(tree, first, healthy(done), store.runsDir(), null);
        assertTrue(firstReport.finished());
        assertEquals(List.of("a", "b", "c"), done);

        // 重启之后又点了一次「继续」：已完成的节点一步都不能重跑。
        var executed = new ArrayList<String>();
        var replay = runner.run(tree, store.open("task-replay"), healthy(executed), store.runsDir(), null);

        assertEquals(List.of(), executed, "已经做完的节点不该被重做：" + executed);
        assertEquals(List.of(), replay.reclaimed());
        assertTrue(replay.finished());
        assertEquals("做完了 c", replay.run().result("c"), "结论仍然留在记录里（结果记忆）");
    }

    // ---- 记录：跑了什么、什么时候、结果、为什么停 --------------------------------------------------

    @Test void stepResultsAndTheHumanReadableRecordSurviveARestart() throws Exception {
        var store = store(3);
        var tree = chain();
        store.start("task-record", tree, "qq:private:42");

        var first = store.load("task-record").orElseThrow();
        // 走 RunStore.advance：跑完同时刷新人读记录（界面、命令行、智能体工具走的都是这一条）。
        store.advance(first, n -> n.id().equals("b")
                ? TreeRunner.Outcome.waiting("缺一份附件：周三的会议材料")
                : TreeRunner.Outcome.done("读到了 3 份材料"),
            null);

        // 结论要落盘：以前 Outcome.detail 只进界面，重开之后谁也不知道这一步为什么算过。
        var reopened = store.open("task-record");
        assertEquals("读到了 3 份材料", reopened.result("a"), "成功的结论要留在记录里");
        assertEquals("缺一份附件：周三的会议材料", reopened.result("b"), "停下的原因也要留在记录里");

        Path record = store.recordFile("task-record");
        assertTrue(Files.isRegularFile(record), "要有一份人读的运行记录：" + record);
        String text = Files.readString(record);
        assertTrue(text.contains("会前简报"), "记录要写清任务目标：" + text);
        assertTrue(text.contains("qq:private:42"), "记录要写清渠道：" + text);
        assertTrue(text.contains("读到了 3 份材料"), "记录要写清结果：" + text);
        assertTrue(text.contains("缺一份附件"), "记录要写清为什么停：" + text);
        assertTrue(text.contains("结论："), "记录要写清结论（为什么停在这里）：" + text);
        assertTrue(text.contains("流水"), "记录要带时间流水：" + text);
        assertTrue(text.contains("等你确认"), "记录要能看出停在哪个状态：" + text);

        // 机器读的那份也还在，并且带上了 attempts/details/log（老格式的超集）。
        String json = Files.readString(root.resolve("runs").resolve("task-record.json"));
        assertTrue(json.contains("\"attempts\""), json);
        assertTrue(json.contains("\"details\""), json);
        assertTrue(json.contains("\"log\""), json);
    }

    @Test void everyTerminalStateSaysWhyItStoppedAndWhatToDoNext() throws Exception {
        var tree = chain();

        // 1) 全部完成
        var allDone = TaskRun.start("t-done", tree, "cli")
            .advance(tree, "a", TaskRun.Status.RUNNING).advance(tree, "a", TaskRun.Status.DONE)
            .advance(tree, "b", TaskRun.Status.RUNNING).advance(tree, "b", TaskRun.Status.DONE)
            .advance(tree, "c", TaskRun.Status.RUNNING).advance(tree, "c", TaskRun.Status.DONE);
        var done = TreeRunner.verdict(tree, allDone);
        assertTrue(done.contains("全部节点完成"), done);
        assertTrue(done.contains("下一步"), "完成的结论也要给下一步（复核成果）：" + done);

        // 2) 有失败：要指名道姓，并说下游为什么停着
        var failed = TaskRun.start("t-fail", tree, "cli")
            .advance(tree, "a", TaskRun.Status.RUNNING)
            .advance(tree, "a", TaskRun.Status.FAILED).withDetail("a", "材料目录不存在");
        var failedVerdict = TreeRunner.verdict(tree, failed);
        assertTrue(failedVerdict.contains("子目标 a"), failedVerdict);
        assertTrue(failedVerdict.contains("材料目录不存在"), "要说清失败原因：" + failedVerdict);
        assertTrue(failedVerdict.contains("重试"), "要给出下一步：" + failedVerdict);

        // 3) 等确认
        var waiting = TaskRun.start("t-wait", tree, "cli")
            .advance(tree, "a", TaskRun.Status.RUNNING)
            .advance(tree, "a", TaskRun.Status.WAITING_APPROVAL).withDetail("a", "要不要发给老师");
        var waitingVerdict = TreeRunner.verdict(tree, waiting);
        assertTrue(waitingVerdict.contains("等你"), waitingVerdict);
        assertTrue(waitingVerdict.contains("放行"), "等确认的下一步是放行：" + waitingVerdict);

        // 4) 停在上次执行中断处
        var stale = TaskRun.start("t-stale", tree, "cli")
            .advance(tree, "a", TaskRun.Status.RUNNING);
        var staleVerdict = TreeRunner.verdict(tree, stale);
        assertTrue(staleVerdict.contains("中断"), "要说明是上次执行中断：" + staleVerdict);
        assertTrue(staleVerdict.contains("收回"), "要说明重开会收回重做：" + staleVerdict);

        // 5) 什么都没得推：也必须有话说，不能只说「没有可推进的节点」
        var blocked = TaskRun.start("t-blocked", tree, "cli")
            .advance(tree, "a", TaskRun.Status.RUNNING)
            .advance(tree, "a", TaskRun.Status.FAILED)
            .advance(tree, "b", TaskRun.Status.WAITING_APPROVAL)
            .advance(tree, "b", TaskRun.Status.FAILED);
        var blockedVerdict = TreeRunner.verdict(tree, blocked);
        assertTrue(blockedVerdict.contains("子目标 c"), "要指出卡住的节点：" + blockedVerdict);
        assertTrue(blockedVerdict.contains("下一步"), "即使卡住也要给下一步：" + blockedVerdict);
    }

    @Test void anApprovedWaitingNodeCanBeResumedWithoutRebuildingTheTask() throws Exception {
        var tree = new TaskTree("brief", 1, "写简报", List.of(node("a"), node("b", "a")));
        var runner = new TreeRunner();
        var run = TaskRun.start("t-approve", tree, "qq");

        var paused = runner.run(tree, run, n -> TreeRunner.Outcome.waiting("等你确认"), null, null);
        assertEquals(TaskRun.Status.WAITING_APPROVAL, paused.run().states().get("a"));

        // 用户点了「确认」：节点回到可执行，接着推进，不用重建任务。
        var approved = paused.run().approve(tree, "a");
        assertEquals(TaskRun.Status.EXECUTABLE, approved.states().get("a"));

        var executed = new ArrayList<String>();
        var finished = runner.run(tree, approved, healthy(executed), null, null);
        assertEquals(List.of("a", "b"), executed);
        assertTrue(finished.finished());

        // 已结束的节点再「放行」要说清为什么不适用，而不是默默无反应。
        var refused = assertThrows(IllegalStateException.class, () -> finished.run().approve(tree, "a"));
        assertTrue(refused.getMessage().contains("已完成"), refused.getMessage());
    }

    // ---- 兼容与边界 ------------------------------------------------------------------------------

    @Test void anOldRecordWithoutAttemptsDetailsOrLogStillLoads() throws Exception {
        // 老版本写下的记录只有 states/receipt：升级不能把历史任务变成打不开的文件。
        Path runs = root.resolve("runs");
        Files.createDirectories(runs);
        Files.writeString(runs.resolve("task-old.json"), """
            {
              "taskId": "task-old",
              "treeId": "brief",
              "treeVersion": 1,
              "channel": "qq",
              "goal": "老记录",
              "receipt": "",
              "states": { "a": "DONE", "b": "WAITING_MATERIAL", "c": "WAITING_MATERIAL" }
            }
            """);
        var tree = chain();
        new TaskTree("brief", 1, "会前简报", tree.nodes()).save(root.resolve("trees"));

        var loaded = store(3).open("task-old");
        assertEquals(TaskRun.Status.DONE, loaded.states().get("a"), "老记录的状态必须原样读回");
        assertEquals(0, loaded.attemptOf("a"));
        assertEquals("", loaded.result("a"));
        assertEquals(List.of("b"), loaded.ready(tree), "老记录也能接着推");
    }

    @Test void resumingWithAMissingTreeVersionSaysSoInsteadOfGuessingTheLatestOne() throws Exception {
        var store = store(3);
        store.start("task-version", chain(), "cli");
        // 树定义被人删了（或换了版本）：不能拿「现在最新的一棵树」去续一条旧运行。
        Files.delete(root.resolve("trees").resolve("brief.v1.json"));

        var failure = assertThrows(IllegalArgumentException.class, () -> store.open("task-version"));
        assertTrue(failure.getMessage().contains("brief v1"), failure.getMessage());
        assertTrue(failure.getMessage().contains("钉住"), "要解释为什么不能凑合用最新版：" + failure.getMessage());
    }

    @Test void aTaskIdCannotEscapeTheRunsDirectory() {
        // P-26：任务编号会进路径。接到模型或命令行输入之后，未校验的 id 就是任意路径写。
        var store = store(3);
        assertThrows(IllegalArgumentException.class, () -> store.load("../../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> store.load("a/b"));
        assertTrue(store.load("ok-id").isEmpty(), "正常编号不存在时返回空，不抛异常");
    }
}
