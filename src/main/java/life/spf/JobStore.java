package life.spf;

import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Durable storage for scheduled jobs, on the same connection as everything else.
 *
 * <p>连接来自存储 owner（{@link Store}）：定时任务表原来是又一个自己开连接的组件。
 * 建表已经在 {@link Store} 的迁移里，这里只读写。
 */
final class JobStore implements AutoCloseable {
    private final life.spf.ext.Store store;
    private final boolean ownsStore;

    /** 共享 owner：生产路径用的构造。 */
    JobStore(life.spf.ext.Store store) {
        this(store, false);
    }

    private JobStore(life.spf.ext.Store store, boolean ownsStore) {
        this.store = store;
        this.ownsStore = ownsStore;
    }

    /** 自己开一个 owner（既有测试与单进程命令用）。 */
    static JobStore open(Path dataDirectory) throws SQLException {
        return new JobStore(Store.open(dataDirectory), true);
    }

    List<ScheduledJob> all() throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().createStatement();
                 var rows = sql.executeQuery("SELECT * FROM scheduled_job ORDER BY id")) {
                var jobs = new ArrayList<ScheduledJob>();
                while (rows.next()) jobs.add(read(rows));
                return List.copyOf(jobs);
            }
        }
    }

    Optional<ScheduledJob> find(String id) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT * FROM scheduled_job WHERE id=?")) {
                sql.setString(1, id);
                try (var rows = sql.executeQuery()) {
                    return rows.next() ? Optional.of(read(rows)) : Optional.empty();
                }
            }
        }
    }

    void save(ScheduledJob job) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO scheduled_job(id,name,prompt,role_id,model_id,every_minutes,daily_at,
                        allowed_tools,enabled,last_run,next_run,last_result)
                    KEY(id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""")) {
                sql.setString(1, job.id());
                sql.setString(2, job.name());
                sql.setString(3, job.prompt());
                sql.setString(4, job.roleId());
                sql.setString(5, job.modelId());
                sql.setInt(6, job.everyMinutes());
                sql.setString(7, job.dailyAt());
                sql.setString(8, String.join(",", job.allowedTools()));
                sql.setBoolean(9, job.enabled());
                sql.setTimestamp(10, job.lastRun() == null ? null : Timestamp.from(job.lastRun()));
                sql.setTimestamp(11, job.nextRun() == null ? null : Timestamp.from(job.nextRun()));
                sql.setString(12, truncate(job.lastResult(), 4000));
                sql.executeUpdate();
            }
        }
    }

    void recordOutcome(String id, Instant runAt, Instant nextRun, String result) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "UPDATE scheduled_job SET last_run=?, next_run=?, last_result=? WHERE id=?")) {
                sql.setTimestamp(1, Timestamp.from(runAt));
                sql.setTimestamp(2, nextRun == null ? null : Timestamp.from(nextRun));
                sql.setString(3, truncate(result, 4000));
                sql.setString(4, id);
                sql.executeUpdate();
            }
        }
    }

    void remove(String id) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("DELETE FROM scheduled_job WHERE id=?")) {
                sql.setString(1, id);
                sql.executeUpdate();
            }
        }
    }

    private static ScheduledJob read(ResultSet rows) throws SQLException {
        String tools = Objects.toString(rows.getString("allowed_tools"), "");
        Timestamp lastRun = rows.getTimestamp("last_run");
        Timestamp nextRun = rows.getTimestamp("next_run");
        return new ScheduledJob(
            rows.getString("id"),
            rows.getString("name"),
            rows.getString("prompt"),
            rows.getString("role_id"),
            rows.getString("model_id"),
            rows.getInt("every_minutes"),
            rows.getString("daily_at"),
            tools.isBlank() ? List.of() : List.of(tools.split(",")),
            rows.getBoolean("enabled"),
            lastRun == null ? null : lastRun.toInstant(),
            nextRun == null ? null : nextRun.toInstant(),
            rows.getString("last_result"));
    }

    private static String truncate(String text, int limit) {
        if (text == null) return null;
        return text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
    }

    @Override
    public void close() throws SQLException {
        if (ownsStore) store.close();
    }
}
