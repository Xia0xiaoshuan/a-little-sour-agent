package life.spf;

import life.spf.tree.RunStore;
import life.spf.tree.TaskRun;
import life.spf.tree.TaskTree;
import life.spf.tree.TreeRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 两条学习回路在**真树 + 真执行器**上的崩溃恢复：用「步骤里抛出 Error」模拟进程被杀
 * （执行器只接 {@code Exception}，{@code Error} 会直接穿透，和断电是同一种效果）。
 *
 * <p>要证的是三件事，而且都只看磁盘上的记录：
 * <ol>
 *   <li>崩在执行中的节点，重开之后还能接着做（靠 {@code recover} 收回）；</li>
 *   <li>已经做完的节点不会被重做；</li>
 *   <li>已经生效的外部副作用（写好的初稿、发出去的消息）不会被再做一遍——
 *       靠的是「幂等键在重跑时不变」+ 实现方按它去重。</li>
 * </ol>
 */
class LearningTreeDurabilityTest {
    @TempDir Path temp;

    /** 仓库里声明的那棵树，原样拿来跑：测的是真实结构，不是一份影子副本。 */
    private static TaskTree declared(String name) throws Exception {
        var spec = WorkflowLibrary.treeSpec(Path.of(".").toAbsolutePath().normalize(), name);
        assertNotNull(spec, "workflows/" + name + ".json 里应当声明了这棵树");
        return new TaskTree(name, spec.version(), "学习回路", spec.nodes());
    }

    private RunStore store() {
        return new RunStore(temp.resolve("runs"), temp.resolve("trees"), 3);
    }

    private static Coursework.Assignment homework(String workId, String title) {
        return new Coursework.Assignment("312", workId, "高等数学", title,
            java.time.Instant.now().plusSeconds(86_400).toString(), "举一个例子说明极限", false);
    }

    /** 数得清问了几次模型：它是「崩了不会重复起草」这条的度量。 */
    private static final class CountingWriter implements HomeworkLoop.Writer {
        final List<String> inputs = new ArrayList<>();
        @Override public String write(String modelId, String input, String instruction) {
            inputs.add(input);
            return "初稿 " + inputs.size();
        }
    }

    // ---- 树 A：草稿已经写好，进程在落状态之前被杀 ------------------------------------------------

    @Test void aCrashRightAfterTheDraftIsWrittenDoesNotAskTheModelAgain() throws Exception {
        var store = store();
        var tree = declared("homework-loop");
        var runner = new TreeRunner(50, 3);
        store.start("hw-crash", tree, "cli");

        var shelf = new HomeworkLoop.Reading() {
            @Override public List<Coursework.Assignment> pending() {
                return List.of(homework("88", "第三章习题"), homework("89", "第四章习题"));
            }
        };
        var data = temp.resolve("data");
        var writer = new CountingWriter();
        var loop = new HomeworkLoop(data, shelf, writer, "m");

        // 第一遍：前三个节点顺利，轮到「起草初稿」时初稿写进账本了，然后进程被杀。
        var reached = new ArrayList<String>();
        TreeRunner.KeyedStep doomed = (node, key) -> {
            reached.add(node.id() + "=" + key);
            if (node.capability().contains("homework_draft")) {
                loop.draftText("", "m");
                throw new AssertionError("初稿已写好，进程在这一刻被杀");
            }
            if (node.capability().contains("homework_delivered"))
                return TreeRunner.Outcome.waiting("等你报「我交了」");
            return TreeRunner.Outcome.done("做完了 " + node.goal());
        };
        var before = store.load("hw-crash").orElseThrow();
        assertThrows(Error.class, () -> runner.runKeyed(tree, before, doomed, store.runsDir(), null));

        var crashed = store.load("hw-crash").orElseThrow();
        var draftNode = tree.nodes().stream().filter(n -> n.capability().contains("homework_draft"))
            .findFirst().orElseThrow();
        assertEquals(TaskRun.Status.RUNNING, crashed.states().get(draftNode.id()), "崩溃现场要留在盘上");
        assertEquals(2, writer.inputs.size(), "第一遍确实为两份作业各问过一次模型");

        // 重启：重开收回了崩在执行中的那一步。
        var reopened = store.open("hw-crash");
        assertEquals(TaskRun.Status.EXECUTABLE, reopened.states().get(draftNode.id()),
            "崩在执行中的节点必须能接着做：" + reopened.states());

        // 接着做：这次不再崩，起草这一步命中账本，一个模型调用都不发。
        var executed = new ArrayList<String>();
        TreeRunner.KeyedStep healthy = (node, key) -> {
            executed.add(node.id());
            if (node.capability().contains("homework_draft")) {
                String text = loop.draftText("", "m");
                assertTrue(text.contains("没有需要新起草的作业"), "已经写好的初稿应当命中账本：" + text);
                return TreeRunner.Outcome.done(text);
            }
            if (node.capability().contains("homework_delivered"))
                return TreeRunner.Outcome.waiting("等你报「我交了」");
            return TreeRunner.Outcome.done("做完了 " + node.goal());
        };
        var report = runner.runKeyed(tree, reopened, healthy, store.runsDir(), null);

        assertEquals(2, writer.inputs.size(),
            "崩溃重放不该第二次问模型——这是幂等键与账本存在的理由：" + writer.inputs.size());
        assertTrue(executed.contains(draftNode.id()), "起草这一步重跑了一次：" + executed);
        assertFalse(executed.contains("n1"), "已经做完的节点不该被重做：" + executed);

        // 两棵根都在：读待办做完了，「交付留痕」还在等你（它本来就要人点头）。
        var finalRun = store.open("hw-crash");
        assertEquals(TaskRun.Status.DONE, finalRun.states().get("n1"));
        assertEquals(TaskRun.Status.WAITING_APPROVAL, finalRun.states().get("n6"));
    }

    // ---- 树 B：消息已经发出去，进程在记示例之前被杀 ------------------------------------------------

    @Test void aCrashRightAfterTheMessageIsSentDoesNotSendItTwice() throws Exception {
        var store = store();
        var tree = declared("qq-reply-loop");
        var runner = new TreeRunner(50, 3);
        store.start("qq-crash", tree, "cli");

        // 假发送器：按幂等键去重。真插件里这张表叫 qq_reply_receipt，语义一样。
        Map<String, String> sent = new LinkedHashMap<>();
        var crashedOnce = new boolean[] {false};
        // 「等你确认」先停一次；人放行之后执行器会把它再拿出来一次，那一次才算这一步真的过去了。
        var confirmAsked = new int[] {0};

        TreeRunner.KeyedStep step = (node, key) -> {
            if (node.capability().isEmpty()) {
                confirmAsked[0]++;
                return confirmAsked[0] == 1
                    ? TreeRunner.Outcome.waiting("等你确认这句要不要发")
                    : TreeRunner.Outcome.done("你确认了，这句可以发");
            }
            if (node.capability().contains("qq_reply_send")) {
                if (!sent.containsKey(key)) sent.put(key, "message_id=777");
                if (!crashedOnce[0]) {
                    crashedOnce[0] = true;
                    throw new AssertionError("消息已发出，进程在这一刻被杀");
                }
            }
            return TreeRunner.Outcome.done("做完了 " + node.goal());
        };

        // 第一遍：收件 → 研判 → 起草，然后停在「等你确认」。
        var first = runner.runKeyed(tree, store.load("qq-crash").orElseThrow(), step, store.runsDir(), null);
        assertEquals(TaskRun.Status.WAITING_APPROVAL, first.run().states().get("n4"));
        assertTrue(sent.isEmpty(), "没确认之前一个字都不该发出去：" + sent);

        // 用户确认之后才放行：发送这一步这才轮得到。
        var approved = store.record(first.run().approve(tree, "n4"), tree);
        assertThrows(Error.class, () -> runner.runKeyed(tree, approved, step, store.runsDir(), null));
        assertEquals(1, sent.size(), "确认之后确实发了一次：" + sent);
        var key = sent.keySet().iterator().next();
        assertEquals("qq-crash:n5", key, "幂等键的形态是 任务编号:节点编号");

        // 重启：发送这一步被收回，重跑时用同一个键——外部副作用不会发生第二次。
        var reopened = store.open("qq-crash");
        assertEquals(TaskRun.Status.EXECUTABLE, reopened.states().get("n5"));
        var report = runner.runKeyed(tree, reopened, step, store.runsDir(), null);

        assertEquals(1, sent.size(), "崩溃重放不能再发一遍：" + sent);
        assertEquals("message_id=777", sent.get(key), "回执仍然是第一次那一条");
        assertEquals(TaskRun.Status.DONE, report.run().states().get("n5"));
        assertEquals(TaskRun.Status.DONE, report.run().states().get("n6"), "示例回流排在发送之后");
        assertTrue(report.finished());
    }

    @Test void aCrashBeforeSendingLeavesTheNodeRunnableAndNothingSent() throws Exception {
        var store = store();
        var tree = declared("qq-reply-loop");
        var runner = new TreeRunner(50, 3);
        store.start("qq-early", tree, "cli");

        Map<String, String> sent = new LinkedHashMap<>();
        TreeRunner.KeyedStep fragile = (node, key) -> {
            if (node.capability().isEmpty()) throw new AssertionError("确认节点不该自动执行");
            if (node.capability().contains("qq_reply_draft")) throw new AssertionError("起草阶段就被杀了");
            return TreeRunner.Outcome.done("做完了 " + node.goal());
        };
        assertThrows(Error.class, () -> runner.runKeyed(tree, store.load("qq-early").orElseThrow(),
            fragile, store.runsDir(), null));
        assertTrue(sent.isEmpty(), "还没走到发送，什么都没发");

        var reopened = store.open("qq-early");
        assertEquals(TaskRun.Status.EXECUTABLE, reopened.states().get("n3"),
            "崩在起草这一步，重开之后它必须还能再跑：" + reopened.states());
        assertNotNull(reopened.result("n3"), "要说明为什么停在这里：" + reopened.result("n3"));
    }
}
