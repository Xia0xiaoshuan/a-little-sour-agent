package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import life.spf.model.ToolCall;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 让一个智能体把活分给一队智能体，各自带着自己的角色和自己的套路并行干。
 *
 * <p>并行用虚拟线程：每个成员是一次独立的模型循环，等待网络时线程成本可以忽略。成员之间不共享
 * 对话，只看得到交给它的那一句任务，所以派活时必须自带完整背景。
 *
 * <p><b>授权范围是明确的</b>：{@code team_run} 需要你批准一次，批准的含义是"这一队成员可以在各自
 * 角色的权限内使用全部工具，包括写文件和执行命令，不再逐条询问"。硬红线（强制推送、递归删除等）
 * 仍然拦截。要完全不写东西，把成员设成只读角色即可。
 */
final class TeamTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_MEMBERS = 6;
    private static final long TIMEOUT_SECONDS = 600;

    private final java.util.function.Supplier<LifeAgent> parent;
    private final AgentStore agents;
    private final String modelId;

    TeamTools(java.util.function.Supplier<LifeAgent> parent, AgentStore agents, String modelId) {
        this.parent = parent;
        this.agents = agents;
        this.modelId = modelId;
    }

    record Task(String agentId, String instruction) { }

    record Outcome(String agentId, String name, boolean ok, String result, int steps, long millis) { }

    void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("agent_list")
                .description("列出可选派的智能体：名字、职责、用的角色、绑定了哪些工作流。派活前先看一次。")
                .risk(ToolSpec.Risk.AUTO)
                .handler(arguments -> describe(agents.all()))                .build())
            .add(ToolSpec.of("team_run")
                .description("把任务分给多个智能体并行处理，汇总各自的结论。每个成员用自己的角色工具和绑定工作流，"
                    + "互相看不到对方的对话，所以每条的 instruction 要自带背景。"
                    + "批准这一调用即表示：成员可以在各自角色权限内使用全部工具（含写文件、执行命令），"
                    + "不再逐条确认；硬红线仍会拦截。成员若声明了只读（readonly），写操作仍会被拒绝。"
                    + "只想调研就把成员设成 researcher 类角色或 readonly。")
                .parameters(Map.of(
                    "type", "object",
                    "properties", Map.of(
                        "tasks", Map.of(
                            "type", "array",
                            "description", "每批最多 6 个任务，同时运行最多 3 个",
                            "items", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                    "agent", Map.of("type", "string",
                                        "description", "智能体 id，取自 agent_list"),
                                    "instruction", Map.of("type", "string",
                                        "description", "交给它的完整任务，它看不到当前对话")),
                                "required", List.of("agent", "instruction")))),
                    "required", List.of("tasks")))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(24_000)
                .handler(this::run)
                .build())
            .add(ToolSpec.of("agent_manage")
                .description("定义团队成员：action=save 新建或覆盖一个智能体（名字、职责、角色、绑定的工作流、"
                    + "是否只读），新建的一律先是草稿；action=publish 发布草稿使它可被派活；"
                    + "action=discard 丢弃一个草稿；action=reset 恢复内置定义。"
                    + "workflows 留空表示一个工作流都不能用，填 * 表示目录内全部可用。"
                    + "readonly=true 会让它连写文件和执行命令都做不到（硬约束，不只是职责描述）。"
                    + "改的是你自己的团队编制，会持久化。草稿不会被派活，适合先试再启用。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("action", "string", "save、publish、discard 或 reset"),
                    ToolSpec.Param.optional("id", "string", "智能体 id，如 github-scout"),
                    ToolSpec.Param.optional("name", "string", "显示名"),
                    ToolSpec.Param.optional("purpose", "string", "一句话职责，会写进它的任务背景"),
                    ToolSpec.Param.optional("role", "string", "用哪个角色：assistant/coder/researcher"),
                    ToolSpec.Param.optional("workflows", "string", "绑定的工作流名，逗号分隔；* 表示全部；留空表示一个都不用"),
                    ToolSpec.Param.optional("readonly", "boolean", "true 表示禁止一切写操作"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .handler(this::manage)
                .build());
    }

    private String manage(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String action = args.path("action").asText("").strip().toLowerCase(Locale.ROOT);
        String id = args.path("id").asText("").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("需要 id");

        if (action.equals("reset")) {
            agents.reset(id);
            return "已把智能体 " + id + " 恢复为内置定义（若没有内置定义则被移除）。";
        }
        if (action.equals("publish")) {
            var existing = agents.get(id).orElseThrow(() ->
                new IllegalArgumentException("没有这个智能体：" + id));
            agents.upsert(existing.published());
            return "已发布智能体「" + existing.name() + "」（" + id + "），现在可以派活给它了。";
        }
        if (action.equals("discard")) {
            var existing = agents.get(id);
            if (existing.isEmpty()) return "没有这个智能体：" + id;
            if (!existing.get().draft())
                throw new IllegalArgumentException("「" + id + "」已经发布了，不能用 discard 丢掉；"
                    + "确实要移除请用 action=reset");
            agents.reset(id);
            return "已丢弃草稿「" + existing.get().name() + "」（" + id + "）。";
        }
        if (!action.equals("save"))
            throw new IllegalArgumentException("action 只能是 save、publish、discard 或 reset");

        var workflows = new ArrayList<String>();
        for (String name : args.path("workflows").asText("").split(","))
            if (!name.isBlank()) workflows.add(name.strip());
        boolean readOnly = args.path("readonly").asBoolean(false);
        var previous = agents.get(id);
        // 新建的一律先是草稿；改一个已发布的智能体不把它降级回草稿。
        boolean draft = previous.map(profile -> profile.draft()).orElse(true);
        var profile = new AgentProfile(id,
            args.path("name").asText(id), args.path("purpose").asText(""),
            args.path("role").asText("researcher"), workflows, readOnly, draft);
        // Overwriting an existing agent must not require a manual reset first.
        agents.upsert(profile);
        return "已定义智能体「" + profile.name() + "」（" + profile.id() + "）：角色 "
            + profile.roleId()
            + "，工作流 " + (profile.allWorkflows() ? "全部（*）"
                : workflows.isEmpty() ? "无（一个都不能用）" : String.join("、", workflows))
            + (readOnly ? "，只读（禁止写文件与执行命令）" : "，可写（受角色权限约束）")
            + (profile.draft()
                ? "。当前是草稿，还不能派活；确认无误后用 action=publish 发布。"
                : "。已启用。");
    }

    // ---- Tools -----------------------------------------------------------------------------------

    private String describe(List<AgentProfile> profiles) {
        if (profiles.isEmpty()) return "还没有定义智能体。";
        var out = new StringBuilder("共 " + profiles.size() + " 个智能体：\n");
        for (var profile : profiles) {
            out.append("\n• ").append(profile.id()).append(" — ").append(profile.name())
               .append("\n  角色：").append(profile.roleId())
               .append("\n  职责：").append(profile.purpose().isBlank() ? "（未写明）" : profile.purpose())
               .append("\n  工作流：").append(profile.allWorkflows() ? "全部（*）"
                   : profile.workflows().isEmpty() ? "无" : String.join("、", profile.workflows()))
               .append(profile.readOnly() ? "\n  只读：是（禁止写文件与执行命令）" : "")
               .append(profile.draft() ? "\n  状态：草稿（还不能派活，需要先 publish）" : "");
        }
        return out.toString();
    }

    private String run(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        var node = args.path("tasks");
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("tasks 必须是非空数组，每项含 agent 和 instruction");
        if (node.size() > MAX_MEMBERS)
            throw new IllegalArgumentException("一次最多派 " + MAX_MEMBERS + " 个成员，收到 " + node.size());

        var tasks = new ArrayList<Task>();
        var unknown = new ArrayList<String>();
        for (var item : node) {
            String agentId = item.path("agent").asText("").strip();
            String instruction = item.path("instruction").asText("").strip();
            if (agentId.isEmpty() || instruction.isEmpty())
                throw new IllegalArgumentException("每个任务都需要 agent 和 instruction");
            if (agents.getPublished(agentId).isEmpty()) { unknown.add(agentId); continue; }
            tasks.add(new Task(agentId, instruction));
        }
        if (!unknown.isEmpty())
            throw new IllegalArgumentException("没有这些已启用的智能体：" + String.join("、", unknown)
                + "。可用：" + String.join("、", agents.published().stream().map(AgentProfile::id).toList())
                + "（草稿不能用，需要先发布）");

        long started = System.nanoTime();
        var outcomes = new ArrayList<Outcome>();
        // 先告诉界面这一队有几个成员，界面才能显示 "2/3 完成"，而不是只看到一串活动芯片。
        parent.get().progress().event(Map.of("team", Map.of(
            "total", tasks.size(),
            "members", tasks.stream().map(Task::agentId).toList())));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<Outcome>>(tasks.size());
            for (var task : tasks) futures.add(executor.submit(() -> runOne(task)));
            for (var future : futures) {
                try {
                    var outcome = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    outcomes.add(outcome);
                    parent.get().progress().event(Map.of("teamDone", Map.of(
                        "member", outcome.agentId(), "name", outcome.name(),
                        "ok", outcome.ok(), "finished", outcomes.size(),
                        "total", tasks.size())));
                } catch (Exception failure) {
                    var failed = new Outcome("?", "?", false,
                        "等待结果失败：" + failure.getClass().getSimpleName(), 0, 0);
                    outcomes.add(failed);
                    parent.get().progress().event(Map.of("teamDone", Map.of(
                        "member", "?", "name", "?", "ok", false,
                        "finished", outcomes.size(), "total", tasks.size())));
                }
            }
        }
        return report(outcomes, (System.nanoTime() - started) / 1_000_000);
    }

    private Outcome runOne(Task task) {
        long start = System.nanoTime();
        String agentId = task.agentId();
        try {
            var profile = agents.getPublished(agentId).orElseThrow();
            var owner = parent.get();
            var role = owner.roleStore().get(profile.roleId()).orElse(Role.RESEARCHER);
            // The single team_run approval covers every member's own role permissions.
            try (var slot = ChildWorkers.acquire(); var child = owner.spawn(profile, role, Math.min(role.maxSteps(), 20), Gate.ALLOW_ALL)) {
                // Forward each member's activity to the caller's stream: a silent 60-second wait reads
                // exactly like a hang, so every tool call is announced as it happens.
                child.loop().listener(new life.spf.agent.AgentLoop.Listener() {
                    @Override
                    public void onToolCall(ToolCall call, ToolSpec.Risk risk, String result) {
                        owner.progress().event(Map.of(
                            "member", profile.id(),
                            "memberName", profile.name(),
                            "tool", Map.of("name", call.name(), "risk", risk.name(),
                                "result", abbreviate(result, 300))));
                    }
                });
                var outcome = child.ask("team-" + profile.id() + "-" + UUID.randomUUID(), life.spf.agent.ExecutionModel.current(modelId),
                    task.instruction() + "\n\n（你是团队里的「" + profile.name() + "」，职责："
                        + (profile.purpose().isBlank() ? "按任务要求完成" : profile.purpose())
                        + "。你看不到其他人的对话和主对话，请独立完成并直接交付结论与依据。）");
                return new Outcome(agentId, profile.name(), true, outcome.text(), outcome.steps(),
                    (System.nanoTime() - start) / 1_000_000);
            }
        } catch (Exception failure) {
            return new Outcome(agentId, agentId, false,
                "失败：" + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : " " + failure.getMessage()),
                0, (System.nanoTime() - start) / 1_000_000);
        }
    }

    private static String report(List<Outcome> outcomes, long millis) {
        int ok = (int) outcomes.stream().filter(Outcome::ok).count();
        var out = new StringBuilder("团队执行完成：" + ok + "/" + outcomes.size() + " 成功，耗时 "
            + millis + " ms\n");
        int index = 0;
        for (var outcome : outcomes) {
            index++;
            out.append("\n──────── ").append(index).append(". ").append(outcome.name())
               .append("（").append(outcome.agentId()).append("）")
               .append(outcome.ok() ? " · " + outcome.steps() + " 步 · " + outcome.millis() + " ms" : " · 失败")
               .append('\n');
            out.append(outcome.result()).append('\n');
        }
        return out.toString();
    }

    private static String abbreviate(String text, int limit) {
        String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
    }

    /** 供能力页展示的契约说明。 */
    static List<String> contract() {
        return List.of(
            "一次最多 6 个成员并行，默认超时 600 秒",
            "成员只看到交给它的那一句任务，看不到主对话和其他成员",
            "批准 team_run 即授权成员在其角色权限内使用全部工具（硬红线仍拦截）",
            "成员不能再派发下一层团队");
    }
}
