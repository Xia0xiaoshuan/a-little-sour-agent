package life.spf;

import life.spf.tree.TaskTree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 两棵「学习回路」是仓库里的真实文件（{@code workflows/homework-loop.json} 与
 * {@code workflows/qq-reply-loop.json}），而且必须能被 {@code tree start <名字>} 直接开起来。
 *
 * <p>这里验的不是文字，是**结构上的不变量**：节点齐不齐、有没有一条能把「发送」绕过「等你确认」的路、
 * 有没有一个节点长得像「提交作业」。这些是 JSON 与状态机就能证的事，不需要模型、不需要联网。
 */
class LearningTreeSpecsTest {
    /** 仓库根目录：workflows/ 就在这里。 */
    private static final Path REPO = Path.of(".").toAbsolutePath().normalize();

    @TempDir Path temp;

    private static WorkflowLibrary.TreeSpec spec(String name) throws Exception {
        var found = WorkflowLibrary.treeSpec(REPO, name);
        assertNotNull(found, "workflows/ 里应当声明了树 " + name + "；现有："
            + WorkflowLibrary.treeSpecs(REPO).stream().map(WorkflowLibrary.TreeSpec::name).toList());
        return found;
    }

    private static List<String> goals(WorkflowLibrary.TreeSpec spec) {
        return spec.nodes().stream().map(TaskTree.Node::goal).toList();
    }

    private static TaskTree.Node node(WorkflowLibrary.TreeSpec spec, java.util.function.Predicate<TaskTree.Node> what) {
        return spec.nodes().stream().filter(what).findFirst()
            .orElseThrow(() -> new AssertionError("树里没有那样的节点：" + goals(spec)));
    }

    /** 一个节点全部（传递）前置：只有这些节点真的完成了，它才轮得到。 */
    private static Set<String> transitiveDeps(WorkflowLibrary.TreeSpec spec, String nodeId) {
        var seen = new LinkedHashSet<String>();
        var queue = new ArrayList<String>();
        queue.add(nodeId);
        while (!queue.isEmpty()) {
            String id = queue.remove(0);
            var current = spec.nodes().stream().filter(n -> n.id().equals(id)).findFirst().orElse(null);
            if (current == null) continue;
            for (var dep : current.deps()) if (seen.add(dep)) queue.add(dep);
        }
        return seen;
    }

    // ---- 树 A：学习通作业 ------------------------------------------------------------------------

    @Test void theHomeworkTreeMirrorsTheHonestPipeline() throws Exception {
        var spec = spec("homework-loop");
        assertEquals(List.of("n1", "n2", "n3", "n4", "n5", "n6"),
            spec.nodes().stream().map(TaskTree.Node::id).toList(), "节点顺序就是这条流水线的形状");
        assertTrue(goals(spec).get(0).contains("读取待办作业"), goals(spec).toString());
        assertTrue(goals(spec).get(1).contains("归一化"), goals(spec).toString());
        assertTrue(goals(spec).get(2).contains("判断"), goals(spec).toString());
        assertTrue(goals(spec).get(3).contains("起草初稿"), goals(spec).toString());
        assertTrue(goals(spec).get(3).contains("绝不代交"), "「绝不代交」必须写在节点的目标里，不能只写在文档里");
        assertTrue(goals(spec).get(4).contains("截止"), goals(spec).toString());
        assertTrue(goals(spec).get(5).contains("交付留痕"), goals(spec).toString());
        assertTrue(goals(spec).get(5).contains("你自己交的"), goals(spec).toString());
        for (var each : spec.nodes()) {
            assertFalse(each.accept().isBlank(), each.id() + " 缺通过标准");
            assertFalse(each.goal().isBlank(), each.id() + " 缺子目标");
        }
        assertEquals(List.of(), new TaskTree("homework-loop", spec.version(), "x", spec.nodes()).problems());
    }

    @Test void theHomeworkTreeHasNoWayToSubmitAnything() throws Exception {
        var spec = spec("homework-loop");
        for (var each : spec.nodes()) {
            for (var tool : each.capability()) {
                assertFalse(tool.matches("(?i).*(submit|hand ?in|交).*"),
                    "节点 " + each.id() + " 挂着提交类工具 " + tool + "：代交是红线，只能靠没有这条路来实现");
            }
        }
        var delivered = node(spec, n -> n.capability().contains("homework_delivered"));
        assertEquals("n6", delivered.id(), "交付留痕必须是单独一步，且只记用户自己交的");
    }

    @Test void theHomeworkTreeSplitsIntoBranchesInsteadOfOneLongLine() throws Exception {
        var spec = spec("homework-loop");
        var due = node(spec, n -> n.capability().contains("homework_due"));
        assertEquals(List.of("n2"), due.deps(), "截止跟踪只需要归一化之后的材料，不必等初稿写完");
        var delivered = node(spec, n -> n.id().equals("n6"));
        assertEquals(List.of("n1"), delivered.deps(), "你已经交掉的那些，不必等初稿那一支跑完");
    }

    // ---- 树 B：QQ 私信回复 -----------------------------------------------------------------------

    @Test void theQQTreeMirrorsTheReplyLoop() throws Exception {
        var spec = spec("qq-reply-loop");
        assertEquals(6, spec.nodes().size());
        assertTrue(goals(spec).get(0).contains("收件"), goals(spec).toString());
        assertTrue(goals(spec).get(1).contains("来意研判"), goals(spec).toString());
        assertTrue(goals(spec).get(2).contains("起草"), goals(spec).toString());
        assertTrue(goals(spec).get(3).contains("确认"), goals(spec).toString());
        assertTrue(goals(spec).get(4).contains("发送"), goals(spec).toString());
        assertTrue(goals(spec).get(5).contains("措辞示例"), goals(spec).toString());
        assertEquals(List.of(), new TaskTree("qq-reply-loop", spec.version(), "x", spec.nodes()).problems());
    }

    @Test void sendingIsOnlyReachableThroughTheConfirmationNode() throws Exception {
        var spec = spec("qq-reply-loop");
        var approval = node(spec, n -> n.capability().isEmpty());
        assertTrue(approval.goal().contains("确认"), "不挂工具的节点只该是「等你确认」：" + approval.goal());
        var send = node(spec, n -> n.capability().contains("qq_reply_send"));
        assertEquals(1, spec.nodes().stream().filter(n -> n.capability().contains("qq_reply_send")).count(),
            "发消息只能有一个入口");
        assertEquals(Set.of("n1", "n2", "n3", approval.id()), transitiveDeps(spec, send.id()),
            "发送的全部传递前置必须正好是「收件→研判→起草→确认」这一条链："
                + "少一个「确认」就等于存在一条不问人也能发出去的路");
    }

    @Test void theExampleNodeOnlyComesAfterTheMessageActuallyWentOut() throws Exception {
        var spec = spec("qq-reply-loop");
        var example = node(spec, n -> n.capability().contains("qq_reply_example"));
        var send = node(spec, n -> n.capability().contains("qq_reply_send"));
        assertTrue(transitiveDeps(spec, example.id()).contains(send.id()),
            "回流示例必须排在发送之后：没发出去的正文不能变成措辞示例");
        assertTrue(example.accept().contains("没发出去"), example.accept());
    }

    // ---- 入口：命令行、工作台、智能体工具读的都是同一份记录 -----------------------------------------

    @Test void bothTreesCanBeStartedByNameThroughTheTreeEntryPoint() throws Exception {
        Path data = Files.createDirectories(temp.resolve("entry"));
        var trees = new TreeTools(data, REPO);

        String started = trees.startText("", "homework-loop", List.of(), "hw-1");
        assertTrue(started.contains("hw-1"), started);
        assertTrue(started.contains("6 个节点"), "要按声明的结构建树，而不是压成一条线：" + started);
        assertTrue(Files.isRegularFile(data.resolve("trees/homework-loop.v1.json")), "树定义要落盘");

        // 一开始只有「读待办」轮得到；它做完之后，「归一化」与「交付留痕」两支同时放行。
        String next = trees.nextText("hw-1");
        assertTrue(next.contains("读取待办作业"), next);
        assertTrue(next.contains("hw-1:n1"), "要给出幂等键：" + next);
        trees.stepText("hw-1", "n1", "done", "读到 3 项待办作业");
        String after = trees.nextText("hw-1");
        assertTrue(after.contains("归一化"), after);
        assertTrue(after.contains("交付留痕"), "两条分支同时可走，不是一条直线：" + after);

        String qq = trees.startText("", "qq-reply-loop", List.of(), "qq-1");
        assertTrue(qq.contains("收件"), qq);
        String qqNext = trees.nextText("qq-1");
        assertTrue(qqNext.contains("qq-1:n1"), "要给出幂等键：" + qqNext);
    }

    @Test void theTreesDoNotPoseAsWorkflowsThatRunInOneShot() throws Exception {
        // 这两份文件是树，不是「一串工具调用」：workflow_list 里不该出现它们，
        // 否则用户会以为 workflow_run 能一次跑完一条需要停下来等人的回路。
        var names = WorkflowLibrary.catalog(REPO).stream().map(WorkflowLibrary.Summary::name).toList();
        assertFalse(names.contains("homework-loop"), "它是树，不是能一次跑完的工作流：" + names);
        assertFalse(names.contains("qq-reply-loop"), "它是树，不是能一次跑完的工作流：" + names);
    }

    @Test void aTypoInTheTreeNameListsBothKindsOfNames() throws Exception {
        Path data = Files.createDirectories(temp.resolve("typo"));
        var failure = assertThrows(IllegalArgumentException.class,
            () -> new TreeTools(data, REPO).startText("目标", "homework-lop", List.of(), "typo-1"));
        assertTrue(failure.getMessage().contains("homework-loop"), "可选名字里要包含树：" + failure.getMessage());
        assertTrue(failure.getMessage().contains("self-improve"), "也要包含普通工作流：" + failure.getMessage());
    }
}
