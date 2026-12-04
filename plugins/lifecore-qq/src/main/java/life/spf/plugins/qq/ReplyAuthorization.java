package life.spf.plugins.qq;

import life.spf.ext.Store;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * The user's explicit grant of which (contact, scenario) pairs LifeTwin may ever reply to
 * autonomously. This is the first gate of the "consequence × mastery" rule: no auto-send is even
 * considered unless the user has switched that contact and scenario on here. Revoking takes effect
 * immediately — a draft already queued stops being eligible for auto-send the moment authorization
 * is withdrawn — because every send path re-checks {@link #isAuthorized} at decision time.
 *
 * <p>Deterministic and model-free; state lives in the shared H2 store, scoped per project.
 */
public final class ReplyAuthorization implements AutoCloseable {
    public record Grant(String contact, String scenario, boolean enabled) {}

    private final Store store;
    private final boolean ownsStore;
    private final String scope;

    /**
     * @param store 存储 owner（内核交出来的那一个；插件不再自己开连接到同一个 H2 文件）
     * @param scope 项目作用域，由本体给出（{@link life.spf.ext.ExtensionContext#scope()}）。
     *              这是唯一还属于「本体才知道」的东西：路径到作用域的映射不该每个渠道各写一遍。
     */
    public ReplyAuthorization(Store store, String scope) {
        if (scope == null || scope.isBlank()) throw new IllegalArgumentException("需要项目作用域");
        this.store = store;
        this.ownsStore = false;
        this.scope = scope;
        createTable();
    }

    /**
     * @param data  数据根目录（和本体的记忆同一个 H2 文件，用户在一处就能备份）
     * @param scope 项目作用域，由本体给出
     */
    public ReplyAuthorization(Path data, String scope) throws Exception {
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
                    CREATE TABLE IF NOT EXISTS reply_authorization (
                        scope VARCHAR(240) NOT NULL, contact VARCHAR(120) NOT NULL, scenario VARCHAR(160) NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT TRUE, updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY(scope,contact,scenario))
                    """);
            } catch (SQLException unavailable) {
                if (ownsStore) {
                    try { store.close(); } catch (Exception ignored) { }
                }
                throw new IllegalStateException("授权表不可用：" + unavailable.getMessage(), unavailable);
            }
        }
    }

    /** Grant autonomous-reply permission for one contact in one scenario. */
    public void authorize(String contact, String scenario) throws Exception {
        set(contact, scenario, true);
    }

    /** Withdraw permission. Takes effect immediately for any pending or future send decision. */
    public void revoke(String contact, String scenario) throws Exception {
        set(contact, scenario, false);
    }

    /** True only if the user currently permits autonomous replies to this contact in this scenario. */
    public boolean isAuthorized(String contact, String scenario) throws Exception {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT enabled FROM reply_authorization WHERE scope=? AND contact=? AND scenario=?")) {
                sql.setString(1, scope); sql.setString(2, contact); sql.setString(3, scenario);
                try (var rows = sql.executeQuery()) { return rows.next() && rows.getBoolean(1); }
            }
        }
    }

    /** All grants on this project (enabled and revoked), for display and audit. */
    public List<Grant> list() throws Exception {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT contact,scenario,enabled FROM reply_authorization WHERE scope=? ORDER BY contact,scenario")) {
                sql.setString(1, scope);
                var out = new ArrayList<Grant>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) out.add(new Grant(rows.getString(1), rows.getString(2), rows.getBoolean(3)));
                }
                return out;
            }
        }
    }

    private void set(String contact, String scenario, boolean enabled) throws SQLException {
        if (contact == null || contact.isBlank() || contact.length() > 120) throw new IllegalArgumentException("Contact must be 1..120 chars");
        if (scenario == null || scenario.isBlank() || scenario.length() > 160) throw new IllegalArgumentException("Scenario must be 1..160 chars");
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO reply_authorization(scope,contact,scenario,enabled,updated)
                    KEY(scope,contact,scenario) VALUES(?,?,?,?,CURRENT_TIMESTAMP)
                    """)) {
                sql.setString(1, scope); sql.setString(2, contact); sql.setString(3, scenario); sql.setBoolean(4, enabled);
                sql.executeUpdate();
            }
        }
    }

    public void close() throws SQLException {
        if (ownsStore) store.close();
    }
}
