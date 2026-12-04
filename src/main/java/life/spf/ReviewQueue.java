package life.spf;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.UUID;

/**
 * Durable local evidence-review jobs. Requested inputs and output directory are fixed on enqueue.
 *
 * <p>连接来自存储 owner（{@link Store}）：原来它先 {@code new Memory(database)} 建表、再自己开一条连接，
 * 一次构造就制造两个 owner。建表已经搬到 {@link Store} 的迁移里。
 */
public final class ReviewQueue implements AutoCloseable {
    public record Job(String id, String state, String projectA, String projectB, String artifact, String error) {}
    private final life.spf.ext.Store store;
    /** 共享 owner 上的记忆视图，只用来列出项目文档证据（{@link ProjectReview}）。 */
    private final Memory memory;
    private final boolean ownsStore;
    private final Path reports;

    /** 共享 owner：生产路径用的构造。 */
    public ReviewQueue(life.spf.ext.Store store, Path data) throws Exception {
        this(store, data, false);
    }

    /** 自己开一个 owner（命令行与既有测试用）。 */
    public ReviewQueue(Path data) throws Exception {
        this(Store.open(data), data, true);
    }

    private ReviewQueue(life.spf.ext.Store store, Path data, boolean ownsStore) throws Exception {
        this.store = store;
        this.ownsStore = ownsStore;
        this.memory = new Memory(store);
        Files.createDirectories(data);
        Path root = data.toRealPath();
        reports = Files.createDirectories(root.resolve("reports")).toRealPath();
        if (!reports.getParent().equals(root)) throw new IllegalArgumentException("Invalid reports directory");
    }

    public String enqueue(Path a, Path b) throws Exception {
        Path first = a.toRealPath(), second = b.toRealPath();
        if (!Files.isDirectory(first) || !Files.isDirectory(second) || first.equals(second))
            throw new IllegalArgumentException("Expected two distinct project directories");
        String id = UUID.randomUUID().toString();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("INSERT INTO review_job(id,project_a,project_b,state) VALUES(?,?,?,'pending')")) {
                sql.setString(1,id);
                sql.setString(2,first.toString());
                sql.setString(3,second.toString());
                sql.executeUpdate();
            }
        }
        return id;
    }

    public Job status(String id) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT state,project_a,project_b,last_error FROM review_job WHERE id=?")) {
                sql.setString(1,UUID.fromString(id).toString());
                try (var rows = sql.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("Unknown job");
                    String canonical = UUID.fromString(id).toString();
                    return new Job(canonical,rows.getString(1),rows.getString(2),rows.getString(3),reports.resolve(canonical + ".md").toString(),rows.getString(4));
                }
            }
        }
    }

    public void cancel(String id) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE review_job SET state='cancelled' WHERE id=? AND state IN ('pending','ready','failed')")) {
                sql.setString(1,id);
                if (sql.executeUpdate() != 1) throw new IllegalStateException("Job is already finished or cancelled");
            }
        }
    }

    public Job run(String id) throws Exception {
        Job job = status(id);
        try {
            return execute(job);
        } catch (Exception failure) {
            synchronized (store) {
                try (var sql = store.connection().prepareStatement("UPDATE review_job SET state='failed',last_error=? WHERE id=? AND state IN ('pending','ready')")) {
                    sql.setString(1,failure.getClass().getSimpleName());
                    sql.setString(2,job.id());
                    sql.executeUpdate();
                }
            }
            throw failure;
        }
    }

    public Job retry(String id) throws Exception {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE review_job SET state=CASE WHEN report IS NULL THEN 'pending' ELSE 'ready' END,last_error=NULL WHERE id=? AND state='failed'")) {
                sql.setString(1,id);
                if (sql.executeUpdate() != 1) throw new IllegalStateException("Only failed jobs can be retried");
            }
        }
        return run(id);
    }

    private Job execute(Job job) throws Exception {
        String id = job.id();
        if (job.state().equals("pending")) {
            String report = ProjectReview.compare(memory,Path.of(job.projectA()),Path.of(job.projectB()));
            synchronized (store) {
                try (var sql = store.connection().prepareStatement("UPDATE review_job SET state='ready',report=? WHERE id=? AND state='pending'")) {
                    sql.setString(1,report);
                    sql.setString(2,id);
                    sql.executeUpdate();
                }
            }
        }
        // Store the exact draft before publishing so restart never changes the artifact.
        store.transaction(() -> {
            var db = store.connection();
            try (var sql = db.prepareStatement("SELECT state,report FROM review_job WHERE id=? FOR UPDATE")) {
                sql.setString(1,id);
                try (var rows = sql.executeQuery()) {
                    rows.next();
                    if (rows.getString(1).equals("ready")) {
                        String content = rows.getString(2);
                        Path target = Path.of(job.artifact());
                        publish(target,content);
                        try (var done = db.prepareStatement("UPDATE review_job SET state='done' WHERE id=?")) {
                            done.setString(1,id);
                            done.executeUpdate();
                        }
                    }
                }
            }
        });
        return status(id);
    }

    private static void publish(Path target, String content) throws Exception {
        Path temp = Files.createTempFile(target.getParent(),"review-", ".tmp");
        try {
            Files.writeString(temp,content,StandardCharsets.UTF_8);
            try {
                Files.createLink(target,temp);
            } catch (FileAlreadyExistsException existing) {
                if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS) || Files.mismatch(target,temp) != -1)
                    throw new IllegalStateException("Another artifact occupies " + target);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public int drain(int budget) throws Exception {
        if (budget < 1 || budget > 20) throw new IllegalArgumentException("Budget must be 1..20 jobs");
        var ids = new java.util.ArrayList<String>();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("SELECT id FROM review_job WHERE state IN ('ready','pending') ORDER BY created,id LIMIT ?")) {
                sql.setInt(1,budget);
                try (var rows = sql.executeQuery()) { while (rows.next()) ids.add(rows.getString(1)); }
            }
        }
        int completed = 0;
        for (String id : ids) {
            try {
                if (run(id).state().equals("done")) completed++;
            } catch (Exception failure) {
                if (!status(id).state().equals("failed")) throw failure;
            }
        }
        return completed;
    }

    public void close() throws SQLException {
        if (ownsStore) store.close();
    }
}
