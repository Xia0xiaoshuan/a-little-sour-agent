package life.spf.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作树内核：结构校验、依赖顺序、等待状态、以及「旧工作流能不能原样变成一棵树」。
 *
 * <p>这些用例不需要 QQ、不需要模型——第 1 步交付的验收条件就是这个：内核能独立被测。
 */
class TaskTreeTest {
    @TempDir Path root;

    private static TaskTree.Node node(String id, String... deps) {
        return new TaskTree.Node(id, "子目标 " + id, List.of(deps), List.of("read_file"),
            "通过标准 " + id, TaskTree.Kind.SEQ);
    }

    @Test void aHealthyTreeHasNoProblems() {
        var tree = new TaskTree("brief", 1, "会前简报",
            List.of(node("a"), node("b", "a"), node("c", "b")));
        assertEquals(List.of(), tree.problems());
        assertNull(tree.cycle());
    }

    @Test void circularDependenciesAreNamedNotJustRejected() {
        var tree = new TaskTree("loop", 1, "打转",
            List.of(node("a", "c"), node("b", "a"), node("c", "b")));

        var problems = tree.problems();
        assertFalse(problems.isEmpty());
        var cycle = tree.cycle();
        assertNotNull(cycle, "必须指出环");
        assertTrue(cycle.contains("→"), "环要可读，能看出怎么绕回来的：" + cycle);
    }

    @Test void unknownDependenciesAndSelfLoopsAreCaught() {
        var tree = new TaskTree("bad", 1, "缺东西",
            List.of(node("a", "ghost")));
        assertTrue(tree.problems().stream().anyMatch(p -> p.contains("不存在的节点")), tree.problems().toString());

        var selfLoop = new TaskTree("self", 1, "自依赖", List.of(node("a", "a")));
        assertTrue(selfLoop.problems().stream().anyMatch(p -> p.contains("不能依赖自己")),
            selfLoop.problems().toString());
    }

    @Test void everyNodeMustSayHowItPasses() {
        var tree = new TaskTree("vague", 1, "含糊",
            List.of(new TaskTree.Node("a", "做点事", List.of(), List.of(), "", TaskTree.Kind.SEQ)));
        assertTrue(tree.problems().stream().anyMatch(p -> p.contains("缺少通过标准")),
            "没有通过标准的节点等于没有验收：" + tree.problems());
    }

    @Test void oldLinearWorkflowBecomesASequentialChain() throws Exception {
        var tree = TaskTree.fromSteps("coursework-pending", "看还有哪些作业没交",
            List.of("coursework_list", "read_file"), List.of("列出未交", ""));

        assertEquals(List.of(), tree.problems());
        assertEquals(2, tree.nodes().size());
        assertEquals(List.of(), tree.nodes().get(0).deps(), "第一步没有前置");
        assertEquals(List.of("n1"), tree.nodes().get(1).deps(), "第二步等第一步");
        assertEquals(List.of("coursework_list"), tree.nodes().get(0).capability(),
            "能力要求要跟着节点走，替换子树时靠它校验");
    }

    @Test void runsRespectDependenciesAndWaitInsteadOfSpinning() {
        var tree = new TaskTree("t", 1, "三步",
            List.of(node("a"), node("b", "a"), node("c", "b")));
        var run = TaskRun.start("task-1", tree, "qq:private:123");

        assertEquals(List.of("a"), run.ready(tree), "只有无前置的节点可以先跑");
        assertFalse(run.finished());

        var afterA = run.advance(tree, "a", TaskRun.Status.DONE);
        assertEquals(List.of("b"), afterA.ready(tree), "a 完成才放行 b");
        assertEquals(TaskRun.Status.WAITING_MATERIAL, afterA.advance(tree, "c", TaskRun.Status.RUNNING)
            .advance(tree, "c", TaskRun.Status.WAITING_MATERIAL).states().get("c"));
    }

    @Test void cannotMarkDoneBeforeItsDependency() {
        var tree = new TaskTree("t", 1, "顺序", List.of(node("a"), node("b", "a")));
        var run = TaskRun.start("t1", tree, "cli");

        var refused = assertThrows(IllegalStateException.class,
            () -> run.advance(tree, "b", TaskRun.Status.DONE));
        assertTrue(refused.getMessage().contains("前置 a"), refused.getMessage());
    }

    @Test void waitingIsAFirstClassStateNotAFailure() {
        var tree = new TaskTree("t", 1, "等确认", List.of(node("send")));
        var run = TaskRun.start("t1", tree, "qq")
            .advance(tree, "send", TaskRun.Status.RUNNING)
            .advance(tree, "send", TaskRun.Status.WAITING_APPROVAL);

        assertEquals(TaskRun.Status.WAITING_APPROVAL, run.states().get("send"));
        assertFalse(run.finished(), "等确认不算结束——重启后要能接着做");
        assertTrue(run.describe(tree).contains("等你确认"), run.describe(tree));
    }

    @Test void definitionAndRunAreStoredSeparately() throws Exception {
        Path trees = root.resolve("trees");
        Path runs = root.resolve("runs");
        var tree = TaskTree.fromSteps("brief", "会前简报", List.of("read_file"), List.of("读材料"));
        tree.save(trees);

        var run = TaskRun.start("task-9", tree, "qq");
        run.withReceipt("已送达 msg-id 42").save(runs);

        assertTrue(Files.isRegularFile(tree.file(trees)), "定义单独存 v 文件");
        assertTrue(Files.isRegularFile(runs.resolve("task-9.json")), "运行记录按任务编号存");
        assertTrue(Files.readString(runs.resolve("task-9.json")).contains("已送达"),
            "回执要留在运行记录里——断线之后靠它判断有没有发出去");
    }

    @Test void aRunningTaskKeepsItsOwnVersionWhenTheTreeChanges() {
        var v1 = new TaskTree("brief", 1, "会前简报", List.of(node("a")));
        var run = TaskRun.start("task-2", v1, "qq");
        var v2 = new TaskTree("brief", 2, "会前简报（改）", List.of(node("a"), node("b", "a")));

        assertEquals(1, run.treeVersion(), "运行钉住启动时的版本");
        assertNotEquals(v1.version(), v2.version(), "新版本单独验收，不回溯改旧运行");
    }
}
