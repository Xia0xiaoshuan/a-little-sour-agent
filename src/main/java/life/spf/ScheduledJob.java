package life.spf;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

/**
 * One recurring job the twin runs by itself.
 *
 * <p>{@code allowedTools} is the whole safety story for unattended work: a job may only execute a
 * CONFIRM-tier tool if that tool's name appears here. Read-only tools always run, because they were
 * already free in an interactive session. There is no "trust the model" path — an unlisted write is
 * refused and recorded, exactly like a user clicking no.
 */
public record ScheduledJob(String id, String name, String prompt, String roleId, String modelId,
                           int everyMinutes, String dailyAt, List<String> allowedTools,
                           boolean enabled, Instant lastRun, Instant nextRun, String lastResult) {
    public ScheduledJob {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("任务需要 id");
        if (name == null || name.isBlank()) name = id;
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("定时任务需要 prompt");
        roleId = roleId == null || roleId.isBlank() ? "assistant" : roleId;
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
        everyMinutes = Math.max(0, everyMinutes);
    }

    /** True when this job runs on an interval, a wall-clock time, or neither (manual only). */
    public boolean recurring() { return everyMinutes > 0 || (dailyAt != null && !dailyAt.isBlank()); }

    public boolean allows(String tool) { return allowedTools.contains(tool); }

    /** Next fire time after {@code from}, or null for a manual-only job. */
    public Instant nextFrom(Instant from) {
        if (everyMinutes > 0) return from.plus(Duration.ofMinutes(everyMinutes));
        if (dailyAt == null || dailyAt.isBlank()) return null;
        try {
            var time = LocalTime.parse(dailyAt.strip());
            var zone = ZoneId.systemDefault();
            var today = from.atZone(zone).toLocalDate().atTime(time).atZone(zone).toInstant();
            return today.isAfter(from) ? today : today.plus(Duration.ofDays(1));
        } catch (Exception invalid) {
            return null;
        }
    }
}
