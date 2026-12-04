package life.spf;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作树的接入口：智能体（也是命令行走的那条路）能不能开一条运行、取下一步、记结果、看结论。
 *
 * <p>这一层不执行任何工具，也没有模型参与：它只动数据目录里的运行记录。所以「树」不会变成
 * 绕过风险门的通道——真正有后果的动作仍然发生在各节点的工具调用里，照样过 Gate。
 */
class TreeToolsTest {
    @TempDir Path data;
    @TempDir Path project;

    private TreeTools trees() { return new TreeTools(data, project); }

    private ToolRegistry registry(TreeTools trees) {
        var registry = new ToolRegistry();
        trees.registerInto(registry);
        return registry;
    }

    private static String run(ToolRegistry registry, String tool, String arguments) throws Exception {
        return registry.find(tool).orElseThrow(() -> new AssertionError("没有工具 " + tool)).execute(arguments);
    }

    @Test void theFiveTreeToolsAreRegisteredAtAutoRisk() {
        var registry = registry(trees());
        for (String name : List.of("tree_list", "tree_show", "tree_start", "tree_next", "tree_step")) {
            var spec = registry.find(name).orElseThrow(() -> new AssertionError("缺少工具 " + name));
            assertEquals(life.spf.agent.ToolSpec.Risk.AUTO, spec.risk(),
                name + " 只改运行记录，不该每步都要人确认");
        }
    }

    @Test void aRunCanBeStartedAdvancedAndInspectedFromTheTools() throws Exception {
        var registry = registry(trees());

        String started = run(registry, "tree_start",
            "{\"goal\":\"把材料整理成会前简报\",\"steps\":[\"收集材料\",\"写简报\"],\"taskId\":\"brief-1\"}");
        assertTrue(started.contains("brief-1"), started);
        assertTrue(started.contains("收集材料"), started);

        String next = run(registry, "tree_next", "{\"taskId\":\"brief-1\"}");
        assertTrue(next.contains("收集材料"), next);
        assertTrue(next.contains("brief-1:n1"), "要给出幂等键（任务:节点，不含尝试次数）：" + next);
        assertFalse(next.contains("写简报"), "第二步要等第一步做完：" + next);

        String done = run(registry, "tree_step",
            "{\"taskId\":\"brief-1\",\"node\":\"n1\",\"action\":\"done\",\"detail\":\"拿到 3 份材料\"}");
        assertTrue(done.contains("拿到 3 份材料"), done);
        assertTrue(done.contains("已完成"), done);

        String after = run(registry, "tree_next", "{\"taskId\":\"brief-1\"}");
        assertTrue(after.contains("写简报"), "做完一步之后轮到下一步：" + after);

        String listing = run(registry, "tree_list", "{}");
        assertTrue(listing.contains("brief-1"), listing);
        assertTrue(listing.contains("1/2"), "列表要能一眼看出进度：" + listing);

        String record = run(registry, "tree_show", "{\"taskId\":\"brief-1\"}");
        assertTrue(record.contains("拿到 3 份材料"), "运行记录要留住每一步的结论：" + record);
        assertTrue(Files.isRegularFile(data.resolve("runs/brief-1.md")), "人读记录要真的落盘");
    }

    @Test void aTreeCanBeBuiltFromAnExistingWorkflow() throws Exception {
        Files.createDirectories(project.resolve("workflows"));
        Files.writeString(project.resolve("workflows/weekly.json"), """
            {"name":"weekly","description":"每周汇报","steps":[
                {"tool":"read_file","arguments":"a.md","rationale":"读上周记录"},
                {"tool":"locate","arguments":"结论","rationale":"找结论"}]}
            """);

        // 没给目标时用工作流的说明当目标（命令行就是这么调的）。
        String started = trees().startText("每周汇报", "weekly", List.of(), "weekly-1");
        assertTrue(started.contains("weekly-1"), started);
        assertTrue(started.contains("read_file"), "节点要带上工作流里的工具：" + started);
        assertTrue(Files.isRegularFile(data.resolve("trees/weekly.v1.json")), "树定义要落盘");
    }

    @Test void anUnknownWorkflowListsWhatIsAvailable() {
        Files.exists(project);
        var failure = assertThrows(IllegalArgumentException.class,
            () -> trees().startText("目标", "no-such-workflow", List.of(), "t1"));
        assertTrue(failure.getMessage().contains("没有这个工作流"), failure.getMessage());
    }

    @Test void theSameTaskIdCannotBeStartedTwice() throws Exception {
        var trees = trees();
        trees.startText("目标", "", List.of("第一步"), "dup-1");
        var failure = assertThrows(IllegalArgumentException.class,
            () -> trees.startText("目标", "", List.of("第一步"), "dup-1"));
        assertTrue(failure.getMessage().contains("已经有一条运行记录"), failure.getMessage());
        assertTrue(failure.getMessage().contains("放行"), "要告诉用户还能怎么接着做：" + failure.getMessage());
    }

    @Test void aFailedStepSaysWhyAndKeepsItsDownstreamWaiting() throws Exception {
        var trees = trees();
        trees.startText("写一份周报", "", List.of("收集数据", "写周报"), "weekly-9");

        trees.stepText("weekly-9", "n1", "fail", "数据目录不存在");
        String next = trees.nextText("weekly-9");
        assertTrue(next.contains("没有可执行的节点"), next);
        assertTrue(next.contains("数据目录不存在"), "要保留失败原因：" + next);
        assertTrue(next.contains("重试"), "要给出下一步：" + next);

        // 人修好之后重试：节点回到可执行，下游跟着放行。
        String retried = trees.stepText("weekly-9", "n1", "retry", "");
        assertTrue(retried.contains("可执行"), retried);
        assertTrue(trees.nextText("weekly-9").contains("收集数据"));
    }

    @Test void waitingThenApprovingIsHowAConfirmationResumes() throws Exception {
        var trees = trees();
        trees.startText("发消息给老师", "", List.of("写草稿", "发送"), "send-1");

        trees.stepText("send-1", "n1", "done", "草稿写好了");
        trees.stepText("send-1", "n2", "wait", "要发给班主任还是任课老师");
        String waiting = trees.nextText("send-1");
        assertTrue(waiting.contains("等你"), waiting);

        String approved = trees.stepText("send-1", "n2", "approve", "");
        assertTrue(approved.contains("可执行"), approved);
        assertTrue(trees.nextText("send-1").contains("发送"), "确认之后从当前步骤接着做");
    }

    @Test void aTaskIdThatTriesToEscapeTheDirectoryIsRefused() {
        var failure = assertThrows(IllegalArgumentException.class,
            () -> trees().stepText("../evil", "n1", "done", "x"));
        assertTrue(failure.getMessage().contains("任务编号"), failure.getMessage());
    }
}
