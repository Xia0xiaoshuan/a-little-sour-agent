package life.spf;

import java.util.List;

/**
 * 一个可被派活的智能体：名字、职责、用哪个角色、能用哪些工作流、是否只读。
 *
 * <p>角色（{@link Role}）回答"它是什么身份、能动什么"，智能体档案回答"它负责哪摊事、会哪几个套路"。
 * 分开是因为同一个角色可以带不同的工作流：两个都是 researcher，一个专查 GitHub，一个专读本地仓库。
 *
 * <p>{@code workflows} 写 {@code "*"} 表示目录内全部可用，空列表表示一个都不能用——这两种意图必须
 * 能分开表达，否则"我让你别用工作流"会变成"你随便用"。
 *
 * <p>{@code readOnly} 是硬约束：它把成员的 Gate 直接降到只拒绝写操作，而不是靠职责描述里的字句自律。
 *
 * <p>{@code draft} 决定这个档案算不算"已经生效"。新建出来的一律是草稿：草稿会出现在配置页里，
 * 但派活时找不到它，因此它不会参与任何真实任务。这条是为了修一个实测里暴露的问题——
 * 智能体排查问题时顺手建的临时档案，一旦写进去就是审计链上的一条，只能删不能撤回。
 * 现在"建"和"启用"是两步：先草稿，确认没问题再发布。
 */
public record AgentProfile(String id, String name, String purpose, String roleId,
                           List<String> workflows, boolean readOnly, boolean draft) {
    public AgentProfile {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("智能体需要 id");
        if (name == null || name.isBlank()) name = id;
        if (purpose == null) purpose = "";
        if (roleId == null || roleId.isBlank()) roleId = "assistant";
        workflows = workflows == null ? List.of() : List.copyOf(workflows);
    }

    /** 默认不带只读约束、也不是草稿：写能力由角色决定，需要收紧时显式声明。 */
    public AgentProfile(String id, String name, String purpose, String roleId, List<String> workflows) {
        this(id, name, purpose, roleId, workflows, false, false);
    }

    public AgentProfile(String id, String name, String purpose, String roleId, List<String> workflows,
                        boolean readOnly) {
        this(id, name, purpose, roleId, workflows, readOnly, false);
    }

    /** 同一份定义的草稿副本（发布前）。 */
    public AgentProfile asDraft() {
        return new AgentProfile(id, name, purpose, roleId, workflows, readOnly, true);
    }

    /** 同一份定义的已发布副本。 */
    public AgentProfile published() {
        return new AgentProfile(id, name, purpose, roleId, workflows, readOnly, false);
    }

    public boolean allowsWorkflow(String name) {
        return workflows.contains("*") || workflows.contains(name);
    }

    public boolean allWorkflows() { return workflows.contains("*"); }

    public static final AgentProfile SCOUT = new AgentProfile("scout", "哨兵",
        "只做外部情报：查 GitHub、搜网页、读别人的实现，每条结论带链接。", "researcher",
        List.of("*"), true);

    public static final AgentProfile BUILDER = new AgentProfile("builder", "工匠",
        "只做本地实现：读代码、改代码、跑编译和测试，改完自己验证。", "coder",
        List.of("*"), false);

    public static final AgentProfile REVIEWER = new AgentProfile("reviewer", "审阅者",
        "只审阅不改：挑毛病、指出风险、给具体修改建议。", "researcher",
        List.of("*"), true);

    public static List<AgentProfile> builtins() { return List.of(SCOUT, BUILDER, REVIEWER); }
}
