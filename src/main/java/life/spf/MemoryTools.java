package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 让智能体自己维护记忆与待办。
 *
 * <p>为什么要有这个工具：原来「记忆」和「任务」是两套东西——记忆只有人在后台写，任务只活在界面里，
 * 智能体对两者都只能看不能改。于是它只能嘴上答应「回头我提醒你」，实际什么也没留下。
 * 现在待办就是记忆里的一类条目，而它可以自己写：
 *
 * <ul>
 *   <li>{@code action=todo} 记一件「还没做完的事」——写进记忆，界面上同时出现在任务计划里；</li>
 *   <li>{@code action=done} 把一件待办勾掉（保留历史版本，可回溯）；</li>
 *   <li>{@code action=drop} 丢掉一件不再需要的待办；</li>
 *   <li>{@code action=remember} 记一条事实/偏好，供以后每一轮参考。</li>
 * </ul>
 *
 * <p>风险等级是 AUTO：它只写本地记忆表，不碰磁盘也不跑命令，而且每次写入都是带版本的追加，
 * 写错了能回退。真正危险的操作仍然要过风险门。
 */
final class MemoryTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> GROUPS = List.of("short", "long", "future");
    private static final int MAX_TEXT = 400;

    private final Memory memory;
    private final String scope;

    MemoryTools(Memory memory, String scope) {
        this.memory = memory;
        this.scope = scope;
    }

    void registerInto(ToolRegistry registry) {
        registry.add(ToolSpec.of("memory_write")
            .description("维护你自己的记忆与待办。action=todo 记一件还没做完的事（会在任务计划里出现），"
                + "action=done 勾掉某件待办，action=drop 丢掉某件待办，"
                + "action=remember 记一条事实或偏好（以后每轮都会看到）。"
                + "用户说「回头再说」「明天提醒我」这类话时用它，别只在嘴上答应。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("action", "string", "todo / done / drop / remember"),
                ToolSpec.Param.optional("text", "string", "待办内容或要记住的内容（todo/remember 必填）"),
                ToolSpec.Param.optional("id", "string", "要勾掉或丢掉的待办 id（done/drop 必填，先用 memory_list 查）"),
                ToolSpec.Param.optional("group", "string", "短期 short（默认）/ 长期 long / 未来 future"),
                ToolSpec.Param.optional("kind", "string",
                    "remember 时用：fact（事实，默认）/ preference（我的偏好）/ experience（经验教训）"))))
            .risk(ToolSpec.Risk.AUTO)
            .maxResultChars(4_000)
            .handler(this::write)
            .build())
            .add(ToolSpec.of("memory_list")
                .description("列出当前的待办和最近记住的事，用来确认 id 或回顾。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("what", "string", "todos（默认）/ facts / all"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(this::list)
                .build());
    }

    private String write(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String action = text(args, "action", "todo").strip().toLowerCase(java.util.Locale.ROOT);
        String text = text(args, "text", "").strip();
        String id = text(args, "id", "").strip();

        return switch (action) {
            case "todo" -> addTodo(text, text(args, "group", "short").strip());
            case "done" -> close(id, "commitment-done", "已勾掉");
            case "drop" -> close(id, "commitment-dropped", "已丢掉");
            case "remember" -> remember(text, text(args, "kind", "fact").strip());
            default -> throw new IllegalArgumentException(
                "action 只能是 todo、done、drop 或 remember，收到：" + action);
        };
    }

    private String addTodo(String text, String group) throws Exception {
        if (text.isBlank()) throw new IllegalArgumentException("todo 需要 text：一件还没做完的事");
        if (text.length() > MAX_TEXT) throw new IllegalArgumentException("待办太长了，控制在 " + MAX_TEXT + " 字以内");
        String bucket = GROUPS.contains(group) ? group : "short";
        String subject = "task/" + bucket + "/" + UUID.randomUUID();
        memory.append(scope, subject, 0, text, "agent", "commitment-open");
        return "已记为" + groupLabel(bucket) + "待办：" + text + "（id=" + subject + "）";
    }

    private String close(String id, String kind, String verb) throws Exception {
        if (id.isBlank()) throw new IllegalArgumentException(verb + "需要 id，先用 memory_list 查");
        var prior = memory.latest(scope, id);
        if (prior.isEmpty()) throw new IllegalArgumentException("没有这个待办：" + id);
        var fact = prior.get();
        if (!Memory.isTaskLike(fact.kind()))
            throw new IllegalArgumentException("「" + id + "」不是待办，不能勾掉");
        if (fact.kind().equals(kind)) return "这件事已经是「" + verb + "」状态了：" + body(fact.body());
        memory.append(scope, id, fact.version(), fact.body(), "agent", kind);
        return verb + "：" + body(fact.body());
    }

    private String remember(String text, String kind) throws Exception {
        if (text.isBlank()) throw new IllegalArgumentException("remember 需要 text：要记住什么");
        if (text.length() > MAX_TEXT) throw new IllegalArgumentException("内容太长了，控制在 " + MAX_TEXT + " 字以内");
        String mapped = switch (kind) {
            case "preference", "偏好" -> LearningLoop.KIND;
            case "experience", "经验" -> "reported-experience";
            default -> "document";
        };
        String subject = switch (mapped) {
            case LearningLoop.KIND -> "learned/" + Integer.toHexString(text.hashCode() & 0x7fffffff);
            case "reported-experience" -> "experience/" + Integer.toHexString(text.hashCode() & 0x7fffffff);
            default -> "note/" + Integer.toHexString(text.hashCode() & 0x7fffffff);
        };
        int version = memory.latest(scope, subject).map(Memory.Fact::version).orElse(0);
        memory.append(scope, subject, version, text, "agent", mapped);
        return "记住了（" + label(mapped) + "）：" + text;
    }

    private String list(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String what = text(args, "what", "todos").strip();
        var out = new StringBuilder();
        if (!what.equals("facts")) {
            var todos = memory.commitments(scope).stream()
                .filter(fact -> !fact.kind().equals("commitment-dropped")).toList();
            out.append("待办 ").append(todos.size()).append(" 条：\n");
            if (todos.isEmpty()) out.append("（没有待办）\n");
            for (var fact : todos) {
                out.append("• [").append(status(fact.kind())).append("] ")
                   .append(body(fact.body())).append("\n  id=").append(fact.subject()).append('\n');
            }
        }
        if (!what.equals("todos")) {
            var facts = memory.knowledge(scope);
            out.append("\n记住的事 ").append(facts.size()).append(" 条：\n");
            for (var fact : facts) {
                out.append("• ").append(body(fact.body())).append("（").append(fact.kind()).append("）\n");
            }
        }
        return out.toString();
    }

    /** 待办正文可能是新格式（纯标题）也可能是老格式（"open: 标题"）。 */
    static String body(String raw) {
        int split = raw.indexOf(": ");
        if (split > 0 && split <= 8) {
            String head = raw.substring(0, split);
            if (List.of("open", "active", "done", "cancelled").contains(head)) return raw.substring(split + 2);
        }
        return raw;
    }

    private static String status(String kind) {
        return switch (kind) {
            case "commitment-done" -> "已完成";
            case "commitment-active" -> "进行中";
            case "commitment-dropped" -> "已丢掉";
            default -> "待办";
        };
    }

    private static String label(String kind) {
        return switch (kind) {
            case LearningLoop.KIND -> "偏好";
            case "reported-experience" -> "经验";
            default -> "事实";
        };
    }

    private static String groupLabel(String group) {
        return switch (group) {
            case "long" -> "长期";
            case "future" -> "未来";
            default -> "短期";
        };
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }
}
