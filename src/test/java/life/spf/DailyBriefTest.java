package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 每日巡检的「怎么想」和「怎么写」。
 *
 * <p>最要紧的两条：模型的输出不能直接信（认不出的 id 必须丢掉，不能凭它去做事），
 * 以及「对外发消息」永远归到「等你确认」，不能被当成它能自己干的事。
 */
class DailyBriefTest {
    @TempDir Path root;

    private List<Memory.Fact> todos(Memory memory, String scope) throws Exception {
        memory.append(scope, "task/short/a", 0, "把验收清单跑一遍", "local user", "commitment-open");
        memory.append(scope, "task/short/b", 0, "给导师回一条消息", "local user", "commitment-open");
        return memory.commitments(scope);
    }

    @Test void parsesDecisionsAndDropsUnknownIds() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("parse"))) {
            var facts = todos(memory, "s");
            String reply = """
                [{"id":"task/short/a","decision":"do","reason":"只读检查，能自己跑"},
                 {"id":"task/short/b","decision":"ask","reason":"要发消息给你确认"},
                 {"id":"task/short/ghost","decision":"do","reason":"不存在的条目"}]""";

            var plans = DailyBrief.parse(reply, facts);

            assertEquals(2, plans.size(), "不认识的 id 必须丢掉：" + plans);
            assertEquals("do", plans.get(0).decision());
            assertEquals("把验收清单跑一遍", plans.get(0).title());
            assertEquals("ask", plans.get(1).decision());
        }
    }

    @Test void garbageOrUnknownDecisionsDegradeToSkip() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("garbage"))) {
            var facts = todos(memory, "s");

            assertTrue(DailyBrief.parse("我觉得这些都挺重要的", facts).isEmpty(), "不是 JSON 就什么都不做");
            assertTrue(DailyBrief.parse("", facts).isEmpty());

            var odd = DailyBrief.parse("[{\"id\":\"task/short/a\",\"decision\":\"delete-everything\"}]", facts);
            assertEquals(1, odd.size());
            assertEquals("skip", odd.get(0).decision(), "认不出的决定一律降级成「先放着」");
        }
    }

    @Test void briefSeparatesWhatItDidFromWhatWaitsForYou() {
        var plans = List.of(
            new DailyBrief.Planned("task/short/a", "把验收清单跑一遍", "do", "只读检查"),
            new DailyBrief.Planned("task/short/b", "给导师回消息", "ask", "对外发消息要你确认"),
            new DailyBrief.Planned("task/short/c", "整理旧笔记", "skip", "不急，等有整块时间"));
        var done = List.of(new DailyBrief.Outcome("把验收清单跑一遍", true, "9 项全过"));
        var waiting = List.of("给导师回消息（对外发消息要你确认）");

        String text = DailyBrief.compose("2026-12-01", plans, done, waiting,
            List.of("list_dir → read_file（已做 3 次）"));

        assertTrue(text.contains("每日巡检 · 2026-12-01"), text);
        assertTrue(text.contains("已经做的") && text.contains("✅ 把验收清单跑一遍"), text);
        assertTrue(text.contains("等你一句话") && text.contains("给导师回消息"), text);
        assertTrue(text.contains("可以固化成工作流") && text.contains("list_dir"), text);
        // 「要你定」的那条只能出现在一处，否则简报会把同一件事说两遍。
        assertEquals(1, text.split("给导师回消息", -1).length - 1, text);
        assertTrue(text.contains("它自己判断先别动的") && text.contains("整理旧笔记"), text);
    }

    @Test void summaryKeepsOnlyTheConclusion() {
        var plans = List.of(new DailyBrief.Planned("t", "交周报", "do", ""));
        var done = List.of(new DailyBrief.Outcome("交周报", true, "写好了草稿放在 作业交付/周报.docx"));
        String summary = DailyBrief.summary("2026-12-01", plans, done, List.of());

        assertTrue(summary.contains("2026-12-01"), summary);
        assertTrue(summary.length() < 200, "记忆里只留结论，别放整篇简报：" + summary);
        assertFalse(summary.contains("草稿放在"), "细节留在对话里，不进每一轮的提示词");
    }

    @Test void dueOnlyOncePerDayAndOnlyAfterTheHour() {
        assertFalse(DailyBrief.due("2026-12-01", true, 8, 9), "今天跑过了就不再跑");
        assertFalse(DailyBrief.due("2026-12-01", false, 8, 7), "还没到点");
        assertTrue(DailyBrief.due("2026-12-01", false, 8, 8), "到点且没跑过");
        assertTrue(DailyBrief.due("2026-12-01", false, 8, 23), "晚开了也补一次");
    }

    @Test void promptListsIdsSoTheModelCanQuoteThemBack() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("render"))) {
            String rendered = DailyBrief.render(todos(memory, "s"));
            assertTrue(rendered.contains("id=task/short/a"), rendered);
            assertTrue(rendered.contains("把验收清单跑一遍"), rendered);
        }
    }
}
