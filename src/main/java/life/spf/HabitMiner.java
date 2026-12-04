package life.spf;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 从「怎么用」里长出能力：同一套工具按同样的顺序反复出现，就提议把它固化成工作流。
 *
 * <p>为什么这件事值得做：本地跑的模型通常没那么强，硬拼通用智力是拼不过的。
 * 但一个人反复做的事其实高度重复——「先列目录、再读几个文件、再跑一次测试」这种套路，
 * 每次都要模型重新想一遍、重新花 token，还可能顺序记岔。把它固化成工作流之后，
 * 同样的模型第二次执行这套事就变快了、也稳了。<b>能力不是来自更大的模型，而是来自积累。</b>
 *
 * <p>三条克制：
 * <ul>
 *   <li>只在整段对话「用了两个以上工具」时才记——单步操作不值得做成工作流。</li>
 *   <li>同一套序列第 2 次出现才提议，之后每多 3 次再提一次，不唠叨。</li>
 *   <li>已经存在同样步骤的工作流就不再提。</li>
 * </ul>
 *
 * <p>它只**提议**，不自动加装：固化成工作流会往 {@code workflows/} 写文件，
 * 那一步仍然要用户点一下（或者让智能体在对话里用 {@code workflow_create} 走确认流程）。
 *
 * <p>连接来自存储 owner（{@link Store}）：原来这里靠 {@code Memory.connection()} 借一条裸连接，
 * 谁都不知道自己该不该加锁；现在锁就是 owner 本身。
 */
final class HabitMiner {
    /** 一次提议之后，再攒够这么多次才重新提。 */
    private static final int RENOTIFY_STEP = 3;
    private static final int MAX_TOOLS = 12;

    /** 一套重复出现的操作。{@code tools} 是工具名序列，签名就是它的可读形式。 */
    record Habit(String signature, List<String> tools, int hits) {
        String readable() { return String.join(" → ", tools); }
    }

    private final life.spf.ext.Store store;

    HabitMiner(life.spf.ext.Store store) {
        this.store = store;
    }

    /**
     * 记一次「这一轮按顺序用了哪些工具」。
     *
     * @return 如果这次刚好该提议了，返回那套操作；否则 empty
     */
    Optional<Habit> record(String scope, List<String> toolNames) throws SQLException {
        if (toolNames == null || toolNames.size() < 2) return Optional.empty();
        List<String> tools = toolNames.size() > MAX_TOOLS ? toolNames.subList(0, MAX_TOOLS) : toolNames;
        String signature = String.join(">", tools);
        if (signature.length() > 1150) return Optional.empty();

        synchronized (store) {
            var db = store.connection();
            int hits;
            int proposed;
            try (var read = db.prepareStatement("""
                    SELECT hits, proposed FROM tool_habit WHERE scope=? AND signature=?""")) {
                read.setString(1, scope);
                read.setString(2, signature);
                try (var rows = read.executeQuery()) {
                    if (rows.next()) {
                        hits = rows.getInt(1);
                        proposed = rows.getInt(2);
                    } else {
                        hits = 0;
                        proposed = 0;
                    }
                }
            }
            hits++;
            boolean due = hits >= 2 && (proposed == 0 || hits - proposed >= RENOTIFY_STEP);
            try (var write = db.prepareStatement("""
                    MERGE INTO tool_habit(scope, signature, tools, hits, proposed, last_seen)
                    KEY(scope, signature) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)""")) {
                write.setString(1, scope);
                write.setString(2, signature);
                write.setString(3, String.join(",", tools));
                write.setInt(4, hits);
                write.setInt(5, due ? hits : proposed);
                write.executeUpdate();
            }
            return due ? Optional.of(new Habit(signature, List.copyOf(tools), hits)) : Optional.empty();
        }
    }

    /** 已经攒到该提议、但还没提过的那些（界面打开时补一次，避免错过）。 */
    List<Habit> pending(String scope) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT signature, tools, hits FROM tool_habit
                     WHERE scope=? AND hits>=2 AND (proposed=0 OR hits-proposed>=?)
                     ORDER BY hits DESC""")) {
                sql.setString(1, scope);
                sql.setInt(2, RENOTIFY_STEP);
                return read(sql);
            }
        }
    }

    /** 用户说「不再提这套」，把已提议水位顶到当前次数。 */
    void dismiss(String scope, String signature) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "UPDATE tool_habit SET proposed=hits WHERE scope=? AND signature=?")) {
                sql.setString(1, scope);
                sql.setString(2, signature);
                sql.executeUpdate();
            }
        }
    }

    /** 有哪些序列（诊断与测试用）。 */
    List<Habit> all(String scope) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT signature, tools, hits FROM tool_habit WHERE scope=? ORDER BY hits DESC")) {
                sql.setString(1, scope);
                return read(sql);
            }
        }
    }

    private static List<Habit> read(PreparedStatement sql) throws SQLException {
        var out = new ArrayList<Habit>();
        try (ResultSet rows = sql.executeQuery()) {
            while (rows.next()) {
                out.add(new Habit(rows.getString(1), List.of(rows.getString(2).split(",")), rows.getInt(3)));
            }
        }
        return out;
    }

    void close() { /* 连接的生命周期归 owner，这里没有可关的东西。 */ }
}
