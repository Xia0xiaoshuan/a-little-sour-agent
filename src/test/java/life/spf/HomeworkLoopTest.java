package life.spf;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 学习回路之一（学习通作业）的三条不变量，都在这里验。
 *
 * <p>为什么要在「工具层」而不只在「树层」验：树只记得住「轮到哪一步、这一步过没过」，
 * 「绝不代交」「同内容版本只起草一次」这种性质必须钉在**真的动了一下手**的那一侧，
 * 否则换一条入口（命令行、工作台、智能体）就又是一套行为。
 */
class HomeworkLoopTest {
    @TempDir Path data;

    /** 一份能作答的作业题面（分类器判 DOABLE）。 */
    private static Coursework.Assignment homework(String workId, String title, String instructions) {
        return new Coursework.Assignment("312", workId, "高等数学", title,
            Instant.now().plus(3, ChronoUnit.DAYS).toString(), instructions, false);
    }

    /** 记事本式的作业来源：测试自己往里摆作业，不用真库。 */
    private static final class Shelf implements HomeworkLoop.Reading {
        private final List<Coursework.Assignment> rows = new ArrayList<>();
        Shelf add(Coursework.Assignment assignment) { rows.add(assignment); return this; }
        @Override public List<Coursework.Assignment> pending() { return List.copyOf(rows); }
    }

    /** 数得清问了几次模型的「写手」：它是「不会重复起草」这条不变量的度量工具。 */
    private static final class CountingWriter implements HomeworkLoop.Writer {
        private final List<String> inputs = new ArrayList<>();
        private String failOn = "";
        @Override public String write(String modelId, String input, String instruction) {
            if (!failOn.isBlank() && input.contains(failOn))
                throw new IllegalStateException("模型超时（测试里故意失败）");
            inputs.add(input);
            return "初稿 " + inputs.size();
        }
    }

    private static String run(ToolRegistry registry, String tool, String arguments) throws Exception {
        return registry.find(tool).orElseThrow(() -> new AssertionError("没有工具 " + tool)).execute(arguments);
    }

    private static ToolRegistry registry(HomeworkLoop loop) {
        var registry = new ToolRegistry();
        loop.registerInto(registry);
        return registry;
    }

    // ---- 读取与归一化 ----------------------------------------------------------------------------

    @Test void theScanNormalizesCourseTitleAndDueAndNeverInventsATime() throws Exception {
        var shelf = new Shelf()
            .add(homework("88", "第三章习题", "举一个例子说明极限"))
            .add(new Coursework.Assignment("312", "89", "高等数学", "第四章习题", "", "简述导数的意义", false));
        var out = run(registry(new HomeworkLoop(data, shelf, new CountingWriter(), "m")), "homework_scan", "{}");

        assertTrue(out.contains("高等数学"), out);
        assertTrue(out.contains("第三章习题"), out);
        assertTrue(out.contains("312/88"), "要给出作业编号，后面的步骤全靠它指认：" + out);
        assertTrue(out.contains("幂等键 homework:312/88@v"), "幂等键要能看见，否则去重无从核对：" + out);
        assertTrue(out.contains("截止待确认"), "平台没给时间就写待确认，不能猜一个具体时刻：" + out);
        assertTrue(out.contains("需要初稿"), out);
    }

    @Test void nothingToDoIsStatedAsAClearConclusionRatherThanAnEmptyList() throws Exception {
        var loop = new HomeworkLoop(data, new Shelf(), new CountingWriter(), "m");
        var scan = run(registry(loop), "homework_scan", "{}");
        assertTrue(scan.contains("没有未交的学习通作业"), scan);
        assertTrue(scan.contains("下一步"), "空结果也要给人下一步：" + scan);

        var draft = run(registry(loop), "homework_draft", "{}");
        assertTrue(draft.contains("没有需要新起草的作业"), draft);
    }

    // ---- 不变量二：同一份作业、同一个内容版本，只起草一次 --------------------------------------------

    @Test void theSameHomeworkIsDraftedOncePerContentVersion() throws Exception {
        var shelf = new Shelf().add(homework("88", "第三章习题", "举一个例子说明极限"));
        var writer = new CountingWriter();
        var loop = new HomeworkLoop(data, shelf, writer, "m");
        var tools = registry(loop);

        assertTrue(run(tools, "homework_draft", "{}").contains("新写好 1 份初稿"));
        assertEquals(1, writer.inputs.size());

        // 第二次（换一条运行、换一天都一样）：账本里有这个内容版本的初稿，不再问模型。
        assertTrue(run(tools, "homework_draft", "{}").contains("没有需要新起草的作业"));
        assertEquals(1, writer.inputs.size(), "同内容版本重复起草等于每跑一次就白烧一次模型");

        // 只是截止时间变了：题面没变，仍然不该重新起草。
        shelf.rows.set(0, new Coursework.Assignment("312", "88", "高等数学", "第三章习题",
            Instant.now().plus(1, ChronoUnit.DAYS).toString(), "举一个例子说明极限", false));
        run(tools, "homework_draft", "{}");
        assertEquals(1, writer.inputs.size(), "改截止时间不该让初稿作废");

        // 题面真的变了：内容版本变了，才重新起草。
        shelf.rows.set(0, homework("88", "第三章习题", "举两个例子说明极限，并比较两者"));
        assertTrue(run(tools, "homework_draft", "{}").contains("新写好 1 份初稿"));
        assertEquals(2, writer.inputs.size(), "题面变了才需要新初稿");
    }

    @Test void anAssignmentThatCannotBeDraftedIsRecordedNotFaked() throws Exception {
        var shelf = new Shelf().add(homework("90", "第五题", "第 12 页第 3 题"));
        var writer = new CountingWriter();
        var tools = registry(new HomeworkLoop(data, shelf, writer, "m"));

        var scan = run(tools, "homework_scan", "{}");
        assertTrue(scan.contains("需要你本人做"), "引用了题面里没有的课本内容，就该说清不能做：" + scan);
        assertTrue(scan.contains("课本页码"), scan);
        assertTrue(run(tools, "homework_draft", "{}").contains("没有需要新起草的作业"));
        assertEquals(0, writer.inputs.size(), "不能做的题不该去问模型编一个答案");
    }

    // ---- 不变量三：崩在中途，已经写好的不会再问一次模型 ----------------------------------------------

    @Test void aCrashMidDraftResumesWithoutCallingTheModelAgainForWhatIsAlreadyWritten() throws Exception {
        var shelf = new Shelf()
            .add(homework("88", "第三章习题", "举一个例子说明极限"))
            .add(homework("89", "第四章习题", "简述导数的意义"));
        var writer = new CountingWriter();
        writer.failOn = "简述导数的意义";     // 第二份写到一半「进程没了」

        var first = new HomeworkLoop(data, shelf, writer, "m");
        var failed = assertThrows(IllegalStateException.class,
            () -> run(registry(first), "homework_draft", "{}"));
        assertTrue(failed.getMessage().contains("没写成"), failed.getMessage());
        assertEquals(1, writer.inputs.size(), "第一份应该已经写好了");

        // 重启：新的实例、只有磁盘上的账本可用。
        writer.failOn = "";
        var restarted = new HomeworkLoop(data, shelf, writer, "m");
        var again = run(registry(restarted), "homework_draft", "{}");

        assertTrue(again.contains("新写好 1 份初稿"), "只补写缺的那一份：" + again);
        assertEquals(2, writer.inputs.size(),
            "崩之前已经写好的那份必须命中账本，否则每崩一次就重复问一次模型：" + writer.inputs.size());
        assertFalse(first.draftOf(shelf.rows.get(0)).isBlank(), "初稿要真的留在盘上");
    }

    @Test void draftsSurviveOnDiskEvenWhenTheProcessDiesRightAfterThem() throws Exception {
        var shelf = new Shelf().add(homework("88", "第三章习题", "举一个例子说明极限"));
        run(registry(new HomeworkLoop(data, shelf, new CountingWriter(), "m")), "homework_draft", "{}");

        assertTrue(java.nio.file.Files.isRegularFile(data.resolve("learning/homework.json")),
            "账本要在数据目录里，重启之后才读得回来");
        var reopened = new HomeworkLoop(data, shelf, new CountingWriter(), "m");
        assertEquals("初稿 1", reopened.draftOf(shelf.rows.get(0)));
    }

    // ---- 不变量一：绝不代交 ----------------------------------------------------------------------

    @Test void theAgentCannotDeclareAHomeworkSubmittedOnTheUsersBehalf() throws Exception {
        var shelf = new Shelf().add(homework("88", "第三章习题", "举一个例子说明极限"));
        var loop = new HomeworkLoop(data, shelf, new CountingWriter(), "m");
        var tools = registry(loop);

        // 代理自己说的话不算数：这一栏只收「你本人交的」。
        for (String impostor : List.of("agent", "assistant", "代理")) {
            var refused = assertThrows(IllegalArgumentException.class, () -> run(tools, "homework_delivered",
                "{\"id\":\"312/88\",\"receipt\":\"我交了\",\"by\":\"" + impostor + "\"}"));
            assertTrue(refused.getMessage().contains("只记你自己交的"), refused.getMessage());
        }
        // 没有凭据也不收：编一个「已提交」比不写更糟。
        var noReceipt = assertThrows(IllegalArgumentException.class,
            () -> run(tools, "homework_delivered", "{\"id\":\"312/88\",\"receipt\":\"  \"}"));
        assertTrue(noReceipt.getMessage().contains("凭据"), noReceipt.getMessage());

        // 用户本人报的交才记下来。
        var recorded = run(tools, "homework_delivered",
            "{\"id\":\"312/88\",\"receipt\":\"2026-12-04 21:30 平台回执 #7788\"}");
        assertTrue(recorded.contains("是你自己交的"), recorded);
        assertTrue(recorded.contains("完成状态没有改动"), recorded);

        // 记下之后再扫：这一项不再出现在待办里，但作业记录的 done 仍然是 false——代理没碰过它。
        var scan = run(tools, "homework_scan", "{}");
        assertFalse(scan.contains("第三章习题"), "已报交的不该继续占待办：" + scan);
        assertFalse(shelf.rows.get(0).done(), "代理没有也不该有办法把作业标成已交");
    }

    @Test void thereIsNoToolThatCouldSubmitAHomework() throws Exception {
        var registry = registry(new HomeworkLoop(data, new Shelf(), new CountingWriter(), "m"));
        for (String name : registry.names()) {
            assertFalse(name.matches("(?i).*(submit|hand ?in|交).*"),
                "工作树里不能出现提交类工具：" + name + "（代交是红线，只能靠没有这条路来实现）");
        }
        // 交付留痕本身也只写本地账本，而且必须由人确认。
        var delivered = registry.find("homework_delivered").orElseThrow();
        assertEquals(life.spf.agent.ToolSpec.Risk.CONFIRM, delivered.risk(),
            "「我交了」这句话要人点头，代理不能替你说");
        for (String name : List.of("homework_scan", "homework_draft", "homework_due"))
            assertEquals(life.spf.agent.ToolSpec.Risk.AUTO, registry.find(name).orElseThrow().risk(),
                name + " 只读本地记录/只写本地初稿，不该每一步都拦人");
    }

    // ---- 截止跟踪 --------------------------------------------------------------------------------

    @Test void dueTrackingSplitsOverdueSoonAndUnknown() throws Exception {
        var shelf = new Shelf()
            .add(new Coursework.Assignment("312", "70", "高等数学", "已经过了的",
                Instant.now().minus(2, ChronoUnit.DAYS).toString(), "举一个例子", false))
            .add(new Coursework.Assignment("312", "71", "高等数学", "今天就到期的",
                Instant.now().plus(3, ChronoUnit.HOURS).toString(), "举一个例子", false))
            .add(new Coursework.Assignment("312", "72", "高等数学", "时间不知道的", "", "举一个例子", false))
            .add(new Coursework.Assignment("312", "73", "高等数学", "下周才到期的",
                Instant.now().plus(6, ChronoUnit.DAYS).toString(), "举一个例子", false));
        var out = run(registry(new HomeworkLoop(data, shelf, new CountingWriter(), "m")), "homework_due", "{}");

        assertTrue(out.contains("已经逾期（1 项）"), out);
        assertTrue(out.contains("24 小时内到期（1 项）"), out);
        assertTrue(out.contains("截止未知（待确认）（1 项）"), out);
        assertTrue(out.contains("还早（1 项）"), out);
        assertTrue(out.contains("由你决定"), "提醒不是替用户联系谁：" + out);
    }
}
