package life.spf;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets the twin schedule its own recurring work — the difference between an assistant you talk to and
 * one that keeps going after you close the laptop.
 *
 * <p>Creating, pausing or running a job is CONFIRM-tier because each one manufactures future autonomous
 * work. Listing is free. Every job must name the tools it may use while unattended, so authorising a job
 * is also authorising a specific, visible capability set rather than open-ended access.
 */
final class ScheduleTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Scheduler scheduler;

    ScheduleTools(Scheduler scheduler) { this.scheduler = scheduler; }

    Scheduler scheduler() { return scheduler; }

    void registerInto(ToolRegistry registry) {
        registry
            .add(ToolSpec.of("schedule_list")
                .description("列出所有定时任务：名称、间隔、启用状态、上次结果。")
                .risk(ToolSpec.Risk.AUTO)
                .handler(arguments -> describe(scheduler.all()))
                .build())
            .add(ToolSpec.of("schedule_manage")
                .description("管理定时任务：add 新建、pause 暂停、resume 恢复、remove 删除、run_now 立刻跑一次。"
                    + "新建时必须指定 interval_minutes（如每 60 分钟）或 daily_at（如 09:00），"
                    + "并明确列出无人值守时允许使用的写工具（allowed_tools）；没列出的写操作会被拒绝。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.required("action", "string", "add / pause / resume / remove / run_now"),
                    ToolSpec.Param.optional("id", "string", "任务 id，pause/resume/remove/run_now 需要"),
                    ToolSpec.Param.optional("name", "string", "add 时的名称"),
                    ToolSpec.Param.optional("prompt", "string", "add 时要它每次做的事，写清楚背景，它看不到当前对话"),
                    ToolSpec.Param.optional("role", "string", "add 时用哪个角色：assistant/coder/researcher"),
                    ToolSpec.Param.optional("interval_minutes", "integer", "add 时的执行间隔分钟数"),
                    ToolSpec.Param.optional("daily_at", "string", "add 时每天的固定时间，HH:mm"),
                    ToolSpec.Param.optional("allowed_tools", "string", "add 时允许的写工具，逗号分隔，例如 write_file,run_command"))))
                .risk(ToolSpec.Risk.CONFIRM)
                .maxResultChars(12_000)
                .handler(this::manage)
                .build());
    }

    private String manage(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String action = text(args, "action", "").strip().toLowerCase(java.util.Locale.ROOT);
        return switch (action) {
            case "add" -> {
                var allowed = new ArrayList<String>();
                for (String name : text(args, "allowed_tools", "").split(","))
                    if (!name.isBlank()) allowed.add(name.strip());
                var job = scheduler.add(text(args, "name", ""), text(args, "prompt", ""),
                    text(args, "role", "assistant"), text(args, "model", ""),
                    args.path("interval_minutes").asInt(0), text(args, "daily_at", ""), allowed);
                yield "已创建定时任务 " + job.id() + "（" + schedule(job) + "）。"
                    + (allowed.isEmpty()
                        ? "它只能用只读工具，任何写操作都会被拒绝。"
                        : "无人值守时允许的工具：" + String.join("、", allowed) + "。");
            }
            case "pause" -> "已暂停 " + scheduler.pause(requireId(args), false).id();
            case "resume" -> "已恢复 " + scheduler.pause(requireId(args), true).id();
            case "remove" -> {
                String id = requireId(args);
                scheduler.remove(id);
                yield "已删除定时任务 " + id;
            }
            case "run_now" -> "手动运行结果：\n" + scheduler.runNow(requireId(args));
            default -> throw new IllegalArgumentException("action 必须是 add/pause/resume/remove/run_now");
        };
    }

    private static String requireId(JsonNode args) {
        String id = text(args, "id", "").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("需要任务 id，先用 schedule_list 查看");
        return id;
    }

    private static String describe(List<ScheduledJob> jobs) {
        if (jobs.isEmpty()) return "还没有定时任务。可以说「每天 9 点检查一遍仓库状态」来创建一个。";
        var out = new StringBuilder("共 " + jobs.size() + " 个定时任务：\n");
        for (var job : jobs) {
            out.append("\n• ").append(job.id()).append(" — ").append(job.name())
               .append(job.enabled() ? "" : "（已暂停）")
               .append("\n  频率：").append(schedule(job))
               .append(" · 角色：").append(job.roleId())
               .append("\n  允许的写工具：")
               .append(job.allowedTools().isEmpty() ? "无（只读）" : String.join("、", job.allowedTools()));
            if (job.nextRun() != null) out.append("\n  下次：").append(job.nextRun());
            if (job.lastResult() != null && !job.lastResult().isBlank())
                out.append("\n  上次结果：").append(job.lastResult().replaceAll("\\s+", " ")
                    .substring(0, Math.min(200, job.lastResult().replaceAll("\\s+", " ").length())));
        }
        return out.toString();
    }

    private static String schedule(ScheduledJob job) {
        if (job.everyMinutes() > 0) return "每 " + job.everyMinutes() + " 分钟";
        if (job.dailyAt() != null && !job.dailyAt().isBlank()) return "每天 " + job.dailyAt();
        return "仅手动";
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }
}
