package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.Gate;
import life.spf.model.ChatModel;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Runs the twin while nobody is watching.
 *
 * <p>Three rules make unattended work safe enough to leave on:
 * <ol>
 *   <li>A job declares the CONFIRM-tier tools it may use. Anything else is refused at the gate and
 *       recorded in the run result, so the audit shows what it wanted to do and was not allowed to.</li>
 *   <li>Each run is a fresh agent with the job's role, its own session, and a bounded step count.</li>
 *   <li>A run advances the schedule before it starts, so a crash cannot turn one job into a tight loop.</li>
 * </ol>
 *
 * <p>存储不再自己开：定时任务表和角色解析原来各开一条连接（还各 new 一个 runtime），
 * 现在都用调用方给的 {@link Store}。一个数据目录在一个进程里仍然只有一个 owner。
 */
public final class Scheduler implements AutoCloseable {
    /** Resolve a role id to a role without holding a runtime open. */
    @FunctionalInterface
    public interface Roles {
        Role find(String id);
    }

    public interface Listener {
        default void onRun(ScheduledJob job, String result, boolean ok) { }
    }

    private static final int TICK_SECONDS = 30;

    private final life.spf.ext.Store database;
    private final Memory memory;
    private final boolean ownsStore;
    private final Path data;
    private final Path workspace;
    private final ChatModel model;
    private final String defaultModelId;
    private final JobStore store;
    private final Roles roles;
    private final ScheduledExecutorService ticker;
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
    private Listener listener = new Listener() { };

    /** 自己开 owner（命令行与既有测试用）。 */
    public Scheduler(Path data, Path workspace, ChatModel model, String defaultModelId) throws Exception {
        this(Store.open(data), data, workspace, model, defaultModelId, null, true);
    }

    /** 自己开 owner，指定角色解析。 */
    public Scheduler(Path data, Path workspace, ChatModel model, String defaultModelId, Roles roles)
            throws Exception {
        this(Store.open(data), data, workspace, model, defaultModelId, roles, true);
    }

    /** 共享 owner：生产路径用的构造。 */
    public Scheduler(life.spf.ext.Store store, Path data, Path workspace, ChatModel model, String defaultModelId) {
        this(store, data, workspace, model, defaultModelId, null, false);
    }

    /** 共享 owner，指定角色解析。 */
    public Scheduler(life.spf.ext.Store store, Path data, Path workspace, ChatModel model, String defaultModelId,
                     Roles roles) {
        this(store, data, workspace, model, defaultModelId, roles, false);
    }

    private Scheduler(life.spf.ext.Store database, Path data, Path workspace, ChatModel model, String defaultModelId,
                      Roles roles, boolean ownsStore) {
        this.database = database;
        this.memory = new Memory(database);
        this.ownsStore = ownsStore;
        this.data = data;
        this.workspace = workspace;
        this.model = model;
        this.defaultModelId = defaultModelId;
        // 角色解析不再新开 runtime：同一个 owner 上的记忆就够了（原来每次解析都开一个库）。
        this.roles = roles != null ? roles : id -> {
            try {
                return new RoleStore(memory).get(id).orElse(Role.ASSISTANT);
            } catch (Exception unavailable) {
                return Role.ASSISTANT;
            }
        };
        this.store = new JobStore(database);
        this.ticker = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "lifetwin-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    public Scheduler listener(Listener value) {
        this.listener = value == null ? new Listener() { } : value;
        return this;
    }

    /** Begin ticking. Idempotent, and called by {@link #add} so a fresh job starts running at once. */
    public Scheduler start() {
        if (started.compareAndSet(false, true))
            ticker.scheduleWithFixedDelay(this::tick, 2, TICK_SECONDS, TimeUnit.SECONDS);
        return this;
    }

    public List<ScheduledJob> all() throws Exception {
        return store.all();
    }

    public Optional<ScheduledJob> find(String id) throws Exception {
        return store.find(id);
    }

    public ScheduledJob add(String name, String prompt, String roleId, String modelId,
                            int everyMinutes, String dailyAt, List<String> allowedTools) throws Exception {
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("定时任务需要说明要做什么");
        if (everyMinutes <= 0 && (dailyAt == null || dailyAt.isBlank()))
            throw new IllegalArgumentException("请给出执行间隔（分钟）或每天的执行时间（HH:mm）");
        String id = slug(name, prompt);
        var job = new ScheduledJob(id, name == null || name.isBlank() ? id : name, prompt, roleId,
            modelId == null || modelId.isBlank() ? defaultModelId : modelId,
            everyMinutes, dailyAt, allowedTools, true, null,
            new ScheduledJob(id, id, prompt, roleId, modelId, everyMinutes, dailyAt, allowedTools, true,
                null, null, null).nextFrom(Instant.now()), null);
        store.save(job);
        start();
        return job;
    }

    public ScheduledJob pause(String id, boolean enabled) throws Exception {
        var job = store.find(id).orElseThrow(() -> new IllegalArgumentException("没有这个定时任务：" + id));
        var updated = new ScheduledJob(job.id(), job.name(), job.prompt(), job.roleId(), job.modelId(),
            job.everyMinutes(), job.dailyAt(), job.allowedTools(), enabled, job.lastRun(),
            enabled ? job.nextFrom(Instant.now()) : null, job.lastResult());
        store.save(updated);
        return updated;
    }

    public void remove(String id) throws Exception {
        store.remove(id);
    }

    /** Run one job now, regardless of schedule. Records the outcome like a scheduled run would. */
    public String runNow(String id) throws Exception {
        var job = find(id).orElseThrow(() -> new IllegalArgumentException("没有这个定时任务：" + id));
        var now = Instant.now();
        var next = job.recurring() ? job.nextFrom(now) : job.nextRun();
        try {
            String result = execute(job);
            store.recordOutcome(job.id(), now, next, result);
            listener.onRun(job, result, true);
            return result;
        } catch (Exception failure) {
            String message = "运行失败：" + failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : " " + failure.getMessage());
            store.recordOutcome(job.id(), now, next, message);
            listener.onRun(job, message, false);
            throw failure;
        }
    }

    private void tick() {
        if (!running.compareAndSet(false, true)) return;
        try {
            List<ScheduledJob> due = store.all();
            var now = Instant.now();
            for (var job : due) {
                if (!job.enabled() || !job.recurring()) continue;
                if (job.nextRun() != null && job.nextRun().isAfter(now)) continue;
                // Advance the schedule first: a crash mid-run must not re-fire the same job forever.
                var next = job.nextFrom(now);
                try {
                    store.recordOutcome(job.id(), now, next, "（运行中…）");
                    String result = execute(job);
                    store.recordOutcome(job.id(), now, next, result);
                    listener.onRun(job, result, true);
                } catch (Exception failure) {
                    String message = "运行失败：" + failure.getClass().getSimpleName()
                        + (failure.getMessage() == null ? "" : " " + failure.getMessage());
                    try { store.recordOutcome(job.id(), now, next, message); }
                    catch (Exception ignored) { }
                    listener.onRun(job, message, false);
                }
            }
        } catch (Exception ignored) {
            // A failing tick must never kill the scheduler thread.
        } finally {
            running.set(false);
        }
    }

    private String execute(ScheduledJob job) throws Exception {
        Role role = roles.find(job.roleId());
        var config = new AgentLoop.Config(Math.min(role.maxSteps(), 24), 6, 16_000);
        // The whitelist IS the approval policy when nobody is present.
        Gate.Confirmer unattended = (tool, arguments, reason) -> job.allows(tool);
        // 每次运行仍是一个新智能体（自己的会话、自己的步数上限），但存储是同一个 owner。
        try (var agent = LifeAgent.open(database, data, workspace, model, job.modelId(), unattended, config, role)) {
            var outcome = agent.ask("job-" + job.id(), job.modelId(),
                job.prompt() + "\n\n（这是无人值守的定时任务，没有人在看。只用你被允许的工具；"
                    + "被拒绝的工具不要重试。最后给出简要结论，说明做了什么、发现了什么。）");
            var text = outcome.text();
            if (outcome.exhausted()) text = text + "\n\n（注意：达到步数上限，任务未完整完成。）";
            return text;
        }
    }

    private static String slug(String name, String prompt) {
        String base = (name == null || name.isBlank() ? prompt : name).strip();
        String ascii = base.replaceAll("[^A-Za-z0-9]+", "-").replaceAll("(^-|-$)", "").toLowerCase(Locale.ROOT);
        String prefix = ascii.isBlank() ? "job" : ascii.substring(0, Math.min(24, ascii.length()));
        return prefix + "-" + Integer.toHexString(base.hashCode());
    }

    @Override
    public void close() {
        ticker.shutdownNow();
        try {
            store.close();
            // 共享 owner 归它的创建者关；自己开的才关。
            if (ownsStore) database.close();
        } catch (Exception ignored) {
            // The process is going away; the database is flushed by H2 on shutdown.
        }
    }
}
