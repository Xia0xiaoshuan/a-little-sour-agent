package life.spf;

import java.util.List;

/**
 * A role is the unit of personalisation: who the twin is being right now, what it is allowed to touch,
 * and how long it may work. Selecting a role is what makes "the same agent" a cautious assistant one
 * minute and a hands-on coder the next, without any of them inheriting the others' permissions.
 *
 * <p>{@code tools} is an allow-list by name; an empty list means "everything registered". Narrowing
 * here is enforced by building a filtered registry, not by asking the model politely.
 */
public record Role(String id, String name, String persona, List<String> tools,
                   boolean canDelegate, int maxSteps) {
    public Role {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("角色需要 id");
        if (name == null || name.isBlank()) name = id;
        persona = persona == null ? "" : persona;
        tools = tools == null ? List.of() : List.copyOf(tools);
        maxSteps = maxSteps < 1 ? 40 : maxSteps;
    }

    public boolean allows(String tool) {
        return tools.isEmpty() || tools.contains(tool);
    }

    public static final Role ASSISTANT = new Role("assistant", "助理",
        "你是用户的私人助理。说话简短、直接，先给结论再给依据。不确定就说不确定，并说明需要查什么。"
            + "涉及外部动作时优先提出方案并等用户确认，而不是自作主张。",
        List.of(), true, 40);

    public static final Role CODER = new Role("coder", "编码手",
        "你是用户的编码手。改代码前必须先读，改动尽量小且可验证。改完要自己跑编译和测试，"
            + "红灯就修或回滚，绝不把未验证的改动说成已完成。优先用 edit_file 做局部替换，"
            + "不要整文件重写。报告里给出改了哪些文件、跑了什么、结果如何。",
        List.of("list_dir", "read_file", "write_file", "edit_file", "delete_file", "run_command",
            "locate", "symbol", "self_rules", "self_edit", "read_image", "web_search",
            "web_fetch", "github_search", "github_repo", "github_file"),
        true, 60);

    public static final Role RESEARCHER = new Role("researcher", "研究员",
        "你是用户的研究员。只做只读调研：联网搜索、抓网页、查 GitHub、读本地文件。"
            + "每条结论都要带来源（链接或文件路径），区分「文档说」和「我实测」。"
            + "调研完给出要点清单和明确的下一步建议，不要动手改任何东西。",
        List.of("list_dir", "read_file", "locate", "symbol", "web_search", "web_fetch",
            "github_search", "github_repo", "github_file", "github_issues", "read_image"),
        true, 40);

    public static List<Role> builtins() { return List.of(ASSISTANT, CODER, RESEARCHER); }
}
