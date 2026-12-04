package life.spf.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作树执行器：顺序、失败不连坐、等待可恢复、每步落盘。
 *
 * <p>这个类不含任何工具调用——真正跑一步的动作由外部注入。测试注入的是记账用的假动作，
 * 所以「内核逻辑对不对」可以和「模型听不听话」完全分开评判。
 */
class TreeRunnerTest {
    @TempDir Path root;

    private static TaskTree.Node node(String id, String... deps) {
        return new TaskTree.Node(id, "子目标 " + id, List.of(deps), List.of("read_file"),
            "通过标准 " + id, TaskTree.Kind.SEQ);
    }

    private static TaskTree chain() {
        return new TaskTree("brief", 1, "会前简报",
            List.of(node("a"), node("b", "a"), node("c", "b")));
    }

    @Test void runsNodesInDependencyOrderNotDeclarationOrder() throws Exception {
        var tree = new TaskTree("t", 1, "顺序", List.of(node("c", "b"), node("a"), node("b", "a")));
        var order = new ArrayList<String>();

        var report = new TreeRunner().run(tree, TaskRun.start("task-1", tree, "cli"),
            n -> { order.add(n.id()); return TreeRunner.Outcome.done("ok"); }, null, null);

        assertEquals(List.of("a", "b", "c"), order, "必须按依赖跑，不是按写在文件里的顺序");
        assertTrue(report.finished());
        assertEquals(3, report.executed().size());
    }

    @Test void aFailureStopsItsOwnBranchButNotTheOther() throws Exception {
        var tree = new TaskTree("t", 1, "两条分支",
            List.of(node("collect"), node("draft", "collect"), node("notify", "draft"),
                node("side"), node("side2", "side")));

        var report = new TreeRunner().run(tree, TaskRun.start("task-2", tree, "cli"),
            n -> n.id().equals("collect")
                ? TreeRunner.Outcome.failed("材料目录不存在")
                : TreeRunner.Outcome.done("ok"), null, null);

        assertEquals(List.of("collect"), report.failed());
        assertTrue(report.executed().containsAll(List.of("side", "side2")),
            "另一条分支不该被连坐：" + report.executed());
        assertFalse(report.run().states().get("draft") == TaskRun.Status.DONE,
            "下游不能被凭空推进");
        assertFalse(report.finished(), "有失败就不算跑完");
        assertTrue(TreeRunner.verdict(tree, report.run()).contains("失败")
            || TreeRunner.verdict(tree, report.run()).contains("没有可推进"), TreeRunner.verdict(tree, report.run()));
    }

    @Test void waitingIsResumableNotTerminal() throws Exception {
        var tree = new TaskTree("t", 1, "等确认", List.of(node("a"), node("b", "a")));
        var runner = new TreeRunner();

        var first = runner.run(tree, TaskRun.start("task-3", tree, "qq"),
            n -> n.id().equals("a") ? TreeRunner.Outcome.waiting("等用户确认发送对象")
                : TreeRunner.Outcome.done("ok"), null, null);

        assertEquals(List.of("a"), first.waiting());
        assertEquals(TaskRun.Status.WAITING_APPROVAL, first.run().states().get("a"));
        assertFalse(first.finished());

        // 用户确认之后，同一个任务接着跑，不用从头来。
        var confirmed = first.run().advance(tree, "a", TaskRun.Status.DONE);
        var second = runner.run(tree, confirmed,
            n -> TreeRunner.Outcome.done("ok"), null, null);

        assertEquals(List.of("b"), second.executed(), "从停下的地方接着做");
        assertTrue(second.finished());
    }

    @Test void everyStepIsPersistedSoARestartKeepsProgress(@TempDir Path ignored) throws Exception {
        Path runs = root.resolve("runs");
        var tree = chain();

        new TreeRunner().run(tree, TaskRun.start("task-4", tree, "qq"),
            n -> n.id().equals("b") ? TreeRunner.Outcome.waiting("缺一份附件")
                : TreeRunner.Outcome.done("ok"), runs, null);

        assertTrue(Files.isRegularFile(runs.resolve("task-4.json")), "运行记录必须落盘");
        String saved = Files.readString(runs.resolve("task-4.json"));
        assertTrue(saved.contains("WAITING_APPROVAL"), saved);
        assertTrue(saved.contains("DONE"), "已完成的节点要留在记录里：" + saved);
        assertTrue(saved.contains("\"a\""), "节点 a 的状态必须在记录里：" + saved);
    }

    @Test void listenerSeesEveryTransition() throws Exception {
        var tree = new TaskTree("t", 1, "一条", List.of(node("a")));
        var seen = new ArrayList<String>();

        new TreeRunner().run(tree, TaskRun.start("task-5", tree, "cli"),
            n -> TreeRunner.Outcome.done("ok"), null,
            (node, status, detail) -> seen.add(node.id() + ":" + status));

        assertEquals(List.of("a:RUNNING", "a:DONE"), seen);
    }

    @Test void verdictSaysWhyItStopped() {
        var tree = new TaskTree("t", 1, "x", List.of(node("a"), node("b", "a")));
        var run = TaskRun.start("t1", tree, "cli")
            .advance(tree, "a", TaskRun.Status.WAITING_APPROVAL);

        var why = TreeRunner.verdict(tree, run);
        assertTrue(why.contains("等你"), why);
        assertTrue(why.contains("子目标 a"), "要说清卡在哪个节点：" + why);
    }

    @Test void stepLimitPreventsAnEndlessLoop(@TempDir Path ignored) throws Exception {
        var tree = new TaskTree("t", 1, "很多步",
            List.of(node("a"), node("b"), node("c")));
        // 每一步都返回「等待」，如果执行器不设上限就会一直转
        var report = new TreeRunner(2).run(tree, TaskRun.start("t2", tree, "cli"),
            n -> TreeRunner.Outcome.waiting("永远等你"), null, null);

        assertEquals(2, report.waiting().size(), "上限生效，不会无限循环");
        assertTrue(report.run().states().containsValue(TaskRun.Status.EXECUTABLE),
            "没跑到的节点仍是可执行，下次接着跑");
    }
}
