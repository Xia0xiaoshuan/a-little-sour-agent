package life.spf;

import life.spf.agent.ToolSpec;
import life.spf.agent.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 让智能体把「打算怎么做」显式写出来，并且一步一步更新状态。
 *
 * <p>这个工具本身不产生任何副作用，它唯一的用途是<b>把计划变成用户看得见的东西</b>。
 * 起因是一次真实使用：遇到长任务时智能体闷头连做十几步，界面只有一串工具名在滚，
 * 用户既不知道它打算分几步做完，也不知道现在做到哪了。
 *
 * <p>计划通过 {@link LifeAgent.Progress} 通道实时推给界面，和工作台的事件流是同一条路，
 * 因此不需要额外的前端接口。工具的返回值同时进轨迹，重开对话也能看到当时的拆解。
 */
final class PlanTools {

    /** 一步的状态。只允许这四种，避免界面要猜未知状态怎么显示。 */
    enum Status { PENDING, IN_PROGRESS, DONE, FAILED }

    record Step(String title, Status status) { }

    private static final int MAX_STEPS = 12;

    private final Supplier<LifeAgent> parent;

    PlanTools(Supplier<LifeAgent> parent) { this.parent = parent; }

    void registerInto(ToolRegistry registry) {
        registry.add(ToolSpec.of("plan_update")
            .description("把当前任务的拆解计划写出来，并更新每一步的状态。"
                + "遇到需要多步才能做完的任务时，先调用它列出 3 到 8 步，让用户一眼看到打算怎么做；"
                + "之后每完成一步就再调用一次，把该步状态改成 done。"
                + "status 只能是 pending、in_progress、done、failed。"
                + "这是给用户看的进度清单，不是待办事项存储。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("steps", "array",
                    "计划的全部步骤，按顺序给出。每项形如 {\"title\":\"读截图确认现象\",\"status\":\"done\"}"),
                ToolSpec.Param.optional("note", "string", "一句话说明当前整体进展或卡点"))))
            .risk(ToolSpec.Risk.AUTO)
            .handler(this::update)
            .build());
    }

    private String update(String argumentsJson) throws Exception {
        var args = new tools.jackson.databind.ObjectMapper().readTree(argumentsJson);
        var node = args.path("steps");
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("steps 必须是非空数组，每项含 title 与 status");
        if (node.size() > MAX_STEPS)
            throw new IllegalArgumentException("计划最多 " + MAX_STEPS + " 步，请把粒度合并一下");

        var steps = new ArrayList<Map<String, Object>>(node.size());
        for (var item : node) {
            String title = item.path("title").asText("").strip();
            if (title.isEmpty()) throw new IllegalArgumentException("每一步都需要 title");
            Status status = parseStatus(item.path("status").asText("pending"));
            steps.add(Map.of("title", title, "status", status.name().toLowerCase(Locale.ROOT)));
        }

        String note = args.path("note").asText("").strip();
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("steps", steps);
        if (!note.isEmpty()) payload.put("note", note);
        // 走和 team 进度同一条通道：工作台把 payload 原样写进 NDJSON，前端读 event.plan
        parent.get().progress().event(Map.of("plan", payload));

        long done = steps.stream().filter(s -> "done".equals(s.get("status"))).count();
        return "计划已更新给用户看：" + steps.size() + " 步，其中 " + done + " 步已完成"
            + (note.isEmpty() ? "" : "；当前说明：" + note);
    }

    private static Status parseStatus(String raw) {
        String text = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT)
            .replace('-', '_').replace(' ', '_');
        return switch (text) {
            case "", "pending", "todo" -> Status.PENDING;
            case "in_progress", "doing", "running" -> Status.IN_PROGRESS;
            case "done", "completed", "complete" -> Status.DONE;
            case "failed", "error" -> Status.FAILED;
            default -> throw new IllegalArgumentException(
                "status 只能是 pending、in_progress、done、failed，收到：" + raw);
        };
    }
}
