package life.spf.plugins.qq;

import life.spf.ext.Credentials;
import life.spf.ext.Store;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A user-configured recurring report: when a message in a specific group matches a trigger, the
 * assistant proposes a fixed template reply for that group. Unlike a free-form group reply, the text
 * is a template the user wrote and approved, so it is safe to route through the normal confirm →
 * mastery path and let it become autonomous after the user has confirmed it enough times.
 *
 * <p>Example: in the dorm-leader group, a message like "各室长报一下今晚人数" triggers the template
 * "501 寝室 4 人全到". Deterministic and model-free; config lives in the shared H2 store per project.
 */
public final class StandingReport implements AutoCloseable {
    public record Rule(String scenario, long groupId, String trigger, String template, boolean enabled, boolean autoSend) {}
    public record Match(String scenario, long groupId, String template, boolean autoSend) {}

    private final Store store;
    private final boolean ownsStore;
    private final String scope;

    /**
     * @param store 存储 owner（内核交出来的那一个；插件不再自己开连接到同一个 H2 文件）
     * @param scope 项目作用域，由本体给出（{@link life.spf.ext.ExtensionContext#scope()}）
     */
    public StandingReport(Store store, String scope) {
        if (scope == null || scope.isBlank()) throw new IllegalArgumentException("需要项目作用域");
        this.store = store;
        this.ownsStore = false;
        this.scope = scope;
        createTable();
    }

    /**
     * @param data  数据根目录（和本体的记忆同一个 H2 文件）
     * @param scope 项目作用域，由本体给出（{@link life.spf.ext.ExtensionContext#scope()}）
     */
    public StandingReport(Path data, String scope) throws Exception {
        if (scope == null || scope.isBlank()) throw new IllegalArgumentException("需要项目作用域");
        this.store = life.spf.Store.open(data);
        this.ownsStore = true;
        this.scope = scope;
        createTable();
    }

    private void createTable() {
        synchronized (store) {
            try (var sql = store.connection().createStatement()) {
                sql.execute("""
                    CREATE TABLE IF NOT EXISTS standing_report (
                        scope VARCHAR(240) NOT NULL, scenario VARCHAR(160) NOT NULL,
                        group_id BIGINT NOT NULL, trigger_pattern VARCHAR(400) NOT NULL,
                        template VARCHAR(2000) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE,
                        updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(scope,scenario))
                    """);
                // Per-report opt-in to send immediately without the confirm→mastery ramp.
                sql.execute("ALTER TABLE standing_report ADD COLUMN IF NOT EXISTS auto_send BOOLEAN NOT NULL DEFAULT FALSE");
            } catch (SQLException unavailable) {
                if (ownsStore) {
                    try { store.close(); } catch (Exception ignored) { }
                }
                throw new IllegalStateException("固定汇报表不可用：" + unavailable.getMessage(), unavailable);
            }
        }
    }

    /** Define or update a standing report (confirm-first). {@code trigger} is a regex matched against the body. */
    public void configure(String scenario, long groupId, String trigger, String template) throws Exception {
        configure(scenario, groupId, trigger, template, false);
    }

    /** Define or update a standing report. {@code autoSend=true} sends the template immediately on each match. */
    public void configure(String scenario, long groupId, String trigger, String template, boolean autoSend) throws Exception {
        if (scenario == null || scenario.isBlank() || scenario.length() > 160) throw new IllegalArgumentException("scenario 1..160 chars");
        if (groupId <= 0) throw new IllegalArgumentException("groupId must be positive");
        if (trigger == null || trigger.isBlank() || trigger.length() > 400) throw new IllegalArgumentException("trigger 1..400 chars");
        if (template == null || template.isBlank() || template.length() > 2000) throw new IllegalArgumentException("template 1..2000 chars");
        try { Pattern.compile(trigger); } catch (PatternSyntaxException bad) { throw new IllegalArgumentException("Invalid trigger regex: " + bad.getMessage()); }
        Credentials.check(template);
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO standing_report(scope,scenario,group_id,trigger_pattern,template,enabled,auto_send,updated)
                    KEY(scope,scenario) VALUES(?,?,?,?,?,TRUE,?,CURRENT_TIMESTAMP)
                    """)) {
                sql.setString(1, scope); sql.setString(2, scenario); sql.setLong(3, groupId);
                sql.setString(4, trigger); sql.setString(5, template); sql.setBoolean(6, autoSend);
                sql.executeUpdate();
            }
        }
    }

    public void disable(String scenario) throws Exception {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("UPDATE standing_report SET enabled=FALSE WHERE scope=? AND scenario=?")) {
                sql.setString(1, scope); sql.setString(2, scenario);
                sql.executeUpdate();
            }
        }
    }

    /** The first enabled rule whose group and trigger match this group message, if any. */
    public Optional<Match> match(long groupId, String body) throws Exception {
        if (groupId <= 0) return Optional.empty();
        String text = body == null ? "" : body;
        for (Rule rule : rules()) {
            if (!rule.enabled() || rule.groupId() != groupId) continue;
            if (Pattern.compile(rule.trigger()).matcher(text).find())
                return Optional.of(new Match(rule.scenario(), rule.groupId(), rule.template(), rule.autoSend()));
        }
        return Optional.empty();
    }

    public List<Rule> rules() throws Exception {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT scenario,group_id,trigger_pattern,template,enabled,auto_send FROM standing_report WHERE scope=? ORDER BY scenario")) {
                sql.setString(1, scope);
                var out = new ArrayList<Rule>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) out.add(new Rule(rows.getString(1), rows.getLong(2), rows.getString(3),
                        rows.getString(4), rows.getBoolean(5), rows.getBoolean(6)));
                }
                return out;
            }
        }
    }

    public void close() throws SQLException {
        if (ownsStore) store.close();
    }
}
