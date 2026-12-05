package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

/**
 * Lets one role hand a bounded, <b>read-only</b> investigation to a child agent and wait for its findings.
 *
 * <p>The read-only part is not a suggestion to the model, it is enforced: the child runs behind a gate
 * that refuses every CONFIRM-tier tool, because a sub-agent has no human in front of it to approve a
 * write. So delegation buys parallel research — three roles reading different sources at once — while
 * anything that changes the world still comes back to the parent conversation where the user can see it.
 *
 * <p>Depth is capped at one level: a child cannot delegate again, which keeps a runaway fan-out from
 * turning into an unbounded recursive agent tree.
 */
final class DelegateTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Builds a child agent for a role. Injected so the tool stays testable without a real runtime. */
    @FunctionalInterface
    interface Factory {
        LifeAgent spawn(Role role, int maxSteps) throws Exception;
    }

    private final Factory factory;
    private final RoleStore roles;
    private final String modelId;
    private final boolean enabled;

    DelegateTools(Factory factory, RoleStore roles, String modelId, boolean enabled) {
        this.factory = factory;
        this.roles = roles;
        this.modelId = modelId;
        this.enabled = enabled;
    }

    void registerInto(ToolRegistry registry) {
        if (!enabled) return;
        registry.add(ToolSpec.of("delegate")
            .description("把一个独立的调研任务派给子智能体并行处理，返回它的结论。"
                + "子智能体只能使用只读工具（搜索、抓网页、查 GitHub、读文件），"
                + "不能写文件、不能执行命令、不能改代码——所有改动仍然由你自己在对话里做。"
                + "适合需要同时查多个来源的问题。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("task", "string", "交给子智能体的完整任务描述，它看不到当前对话，要说清楚背景"),
                ToolSpec.Param.optional("role", "string", "用哪个角色：researcher（默认）/coder/assistant"),
                ToolSpec.Param.optional("max_steps", "integer", "子智能体最多走几步，默认 8，最多 20"))))
            .risk(ToolSpec.Risk.AUTO)
            .maxResultChars(20_000)
            .handler(this::delegate)
            .build());
    }

    private String delegate(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String task = args.path("task").asText("").strip();
        if (task.isEmpty()) throw new IllegalArgumentException("需要 task 说明要查什么");
        String roleId = args.path("role").asText("researcher").strip();
        int maxSteps = Math.max(1, Math.min(20, args.path("max_steps").asInt(8)));

        Role role = roles.get(roleId).orElse(Role.RESEARCHER);
        try (var slot = ChildWorkers.acquire(); var child = factory.spawn(role, maxSteps)) {
            var outcome = child.ask("sub-" + UUID.randomUUID(), life.spf.agent.ExecutionModel.current(modelId),
                task + "\n\n（你是被派来调研的子智能体。只做只读查证，最后用要点清单交付结论和来源，"
                    + "不要提问、不要要求确认、不要尝试写任何东西。）");
            return "子智能体「" + role.name() + "」完成调研（" + outcome.steps() + " 步，"
                + (outcome.exhausted() ? "达到步数上限" : "正常结束") + "）：\n\n" + outcome.text();
        }
    }

    /** Shown by the capability page so the user can see what delegation actually allows. */
    static List<String> contract() {
        return List.of(
            "子智能体只能用只读工具：搜索、抓网页、查 GitHub、读本地文件",
            "子智能体不能写文件、执行命令或修改代码",
            "子智能体最多再派一层，防止无限递归",
            "子智能体的步数由派发时指定，用尽即返回已有结论");
    }
}
