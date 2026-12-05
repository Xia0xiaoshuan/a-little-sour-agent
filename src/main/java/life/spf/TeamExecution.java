package life.spf;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Collect worker completions promptly while keeping the final report in submission order. */
final class TeamExecution {
    static List<TeamTools.Outcome> run(List<TeamTools.Task> tasks, Duration timeout,
            Function<TeamTools.Task, TeamTools.Outcome> worker,
            BiConsumer<TeamTools.Outcome, Integer> progress) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var completed = new ExecutorCompletionService<TeamTools.Outcome>(executor);
        var pending = new LinkedHashMap<Future<TeamTools.Outcome>, Integer>();
        var results = new TeamTools.Outcome[tasks.size()];
        int finished = 0;
        try {
            for (var task : tasks)
                pending.put(completed.submit(() -> worker.apply(task)), pending.size());
            while (!pending.isEmpty()) {
                var future = completed.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (future == null) break;
                int index = pending.remove(future);
                try {
                    results[index] = future.get();
                } catch (ExecutionException failure) {
                    results[index] = failed(tasks.get(index), failure.getCause().toString());
                }
                progress.accept(results[index], ++finished);
            }
            for (var entry : pending.entrySet()) {
                int index = entry.getValue();
                entry.getKey().cancel(true);
                results[index] = failed(tasks.get(index), "团队执行已超时，已请求取消");
                progress.accept(results[index], ++finished);
            }
            return List.of(results);
        } finally {
            for (var future : pending.keySet()) future.cancel(true);
            executor.shutdownNow();
        }
    }

    private static TeamTools.Outcome failed(TeamTools.Task task, String reason) {
        return new TeamTools.Outcome(task.agentId(), task.agentId(), false, reason, 0, 0);
    }
}
