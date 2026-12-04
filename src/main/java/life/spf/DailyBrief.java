package life.spf;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 每日巡检：把「待办清单」变成「今天做了什么 + 明天该做什么」。
 *
 * <p>为什么值得做：待办本来只是个列表，用户看它一眼并不会让事情变少。真正的闭环是——
 * 每天早上它自己把待办过一遍，**能自己做的先做掉**，做不了的整理成「等你一句话」，
 * 再把这一轮的经验写回记忆、把重复的套路提成工作流。这样「私人助理」才不只是个聊天窗口。
 *
 * <p>边界（用户明确选过）：只读、整理、起草可以自己来；**对外发消息一律逐条等你确认**。
 * 无人值守时没人可问，所以那些动作不会被执行，而是排进「待你确认」清单——
 * 假装问过再自己点同意，比不问更糟。
 *
 * <p>这个类只负责「怎么想」和「怎么写」：解析模型的判断、拼出简报。真正跑工具的是调用方。
 */
final class DailyBrief {
    /** 一条待办的处理决定。{@code decision} 只有三种：do（自己能做）、ask（要你决定）、skip（先放着）。 */
    record Planned(String id, String title, String decision, String reason) { }

    /** 一条待办跑完的结果。 */
    record Outcome(String title, boolean ok, String detail) { }

    record Brief(String date, List<Planned> plans, List<Outcome> done, List<String> waiting,
                 List<String> habits, String text) { }

    private DailyBrief() { }

    /**
     * 解析模型对这批待办的判断。
     *
     * <p>模型的输出永远不能直接信：认不出的 id 丢掉，认不出的决定当成 skip，
     * 缺理由就补一句。宁可少做一件事，也不要因为解析出错去做一件没被授权的事。
     */
    static List<Planned> parse(String reply, List<Memory.Fact> todos) {
        var byId = new java.util.LinkedHashMap<String, String>();
        for (var fact : todos) byId.put(fact.subject(), MemoryTools.body(fact.body()));

        var text = reply == null ? "" : reply.strip()
            .replaceFirst("^" + "```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        var out = new ArrayList<Planned>();
        try {
            var node = new tools.jackson.databind.ObjectMapper().readTree(text);
            if (!node.isArray()) return out;
            for (var item : node) {
                String id = item.path("id").asText("").strip();
                String title = byId.get(id);
                if (title == null) continue;                       // 不认识的 id 一律丢弃
                String decision = item.path("decision").asText("skip").strip().toLowerCase(java.util.Locale.ROOT);
                if (!List.of("do", "ask", "skip").contains(decision)) decision = "skip";
                String reason = item.path("reason").asText("").strip();
                out.add(new Planned(id, title, decision, reason));
            }
        } catch (Exception unparsable) {
            return List.of();
        }
        return out;
    }

    /** 拼简报正文。它会被写成对话里的一条消息，所以用 markdown，人能一眼扫完。 */
    static String compose(String date, List<Planned> plans, List<Outcome> done, List<String> waiting,
                          List<String> habits) {
        var text = new StringBuilder("**每日巡检 · ").append(date).append("**\n\n");
        if (plans.isEmpty()) {
            text.append("今天没有待办。\n");
        } else {
            int willDo = (int) plans.stream().filter(p -> p.decision().equals("do")).count();
            int needYou = (int) plans.stream().filter(p -> p.decision().equals("ask")).count();
            text.append("待办 ").append(plans.size()).append(" 条：自己能做 ").append(willDo)
                .append(" 条，要你定 ").append(needYou).append(" 条。\n");
        }
        if (!done.isEmpty()) {
            text.append("\n**已经做的**\n");
            for (var outcome : done) {
                text.append(outcome.ok() ? "- ✅ " : "- ⚠️ ").append(outcome.title())
                    .append("：").append(oneLine(outcome.detail(), 160)).append('\n');
            }
        }
        if (!waiting.isEmpty()) {
            text.append("\n**等你一句话**\n");
            for (var item : waiting) text.append("- ⏸ ").append(oneLine(item, 160)).append('\n');
        }
        // 只列「先放着」的：要你定的那些已经在上面「等你一句话」里了，重复一遍只会让简报更长。
        var own = plans.stream().filter(p -> p.decision().equals("skip")).toList();
        if (!own.isEmpty()) {
            text.append("\n**它自己判断先别动的**\n");
            for (var plan : own) {
                text.append("- ").append(plan.title());
                if (!plan.reason().isBlank()) text.append("（").append(oneLine(plan.reason(), 80)).append("）");
                text.append('\n');
            }
        }
        if (!habits.isEmpty()) {
            text.append("\n**可以固化成工作流**\n");
            for (var habit : habits) text.append("- ").append(habit).append('\n');
        }
        text.append("\n想知道细节就问我，或者直接说下一步做什么。");
        return text.toString();
    }

    /** 存进记忆的一段摘述（简报正文太长，记忆里只留结论）。 */
    static String summary(String date, List<Planned> plans, List<Outcome> done, List<String> waiting) {
        return date + " 巡检：待办 " + plans.size() + " 条，完成 " + done.size()
            + " 条，待你确认 " + waiting.size() + " 条。"
            + (done.isEmpty() ? "" : "已做：" + String.join("；", done.stream().map(Outcome::title).toList()) + "。")
            + (waiting.isEmpty() ? "" : "等你：" + String.join("；", waiting.stream().map(w -> oneLine(w, 40)).toList()));
    }

    static String oneLine(String text, int limit) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    /** 判断「今天该不该跑了」：没有今天的记录、且已经到了设定的小时。 */
    static boolean due(String today, boolean alreadyRan, int hour, int nowHour) {
        return !alreadyRan && nowHour >= hour;
    }

    static String today() { return LocalDate.now().toString(); }

    /** 待办 id → 标题，给提示词用。 */
    static String render(List<Memory.Fact> todos) {
        var text = new StringBuilder();
        for (var fact : todos) {
            text.append("- id=").append(fact.subject()).append("  ")
                .append(oneLine(MemoryTools.body(fact.body()), 120)).append('\n');
        }
        return text.toString();
    }
}
