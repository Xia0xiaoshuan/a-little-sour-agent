package life.spf;

import life.spf.agent.Mastery;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 落在本地库里的掌握度记录，按工作区隔离。
 *
 * <p>和旧的 {@link ActionLoop} 里那张 {@code scenario_mastery} 表分开存：
 * 那张表的场景是计划里人写好的字符串，这张表的场景是从一次工具调用自动算出来的，
 * 两者的语义和生命周期都不一样，混在一张表里以后没法解释。
 *
 * <p>放在这里而不是塞进 {@link Memory}，是因为它记的是「权限信任」，不是「事实」。
 * 两者的清理策略不同：事实可以压缩，信任只能被清零。
 *
 * <p>连接和锁都来自存储 owner（{@link Store}），自己不开连接——掌握度表原来是又一个 owner。
 */
public final class ToolMastery implements Mastery, AutoCloseable {

    private final life.spf.ext.Store store;
    private final String scope;
    private final int threshold;
    /** 只有自己开 owner 的那种构造才负责关它。 */
    private final boolean ownsStore;

    /** 共享 owner：生产路径用的构造。 */
    public ToolMastery(life.spf.ext.Store store, String scope, int threshold) {
        if (threshold < 1) throw new IllegalArgumentException("掌握度阈值至少为 1");
        this.store = store;
        this.ownsStore = false;
        this.scope = scope;
        this.threshold = threshold;
    }

    /** 自己开一个 owner（命令行与既有测试用）。 */
    public ToolMastery(Path dataDirectory, String scope, int threshold) throws Exception {
        this(openFor(dataDirectory, threshold), scope, threshold, true);
    }

    /** 先检查参数再开连接：否则一次「阈值不合法」会顺手漏掉一条连接。 */
    private static Store openFor(Path dataDirectory, int threshold) throws Exception {
        if (threshold < 1) throw new IllegalArgumentException("掌握度阈值至少为 1");
        return Store.open(dataDirectory);
    }

    private ToolMastery(life.spf.ext.Store store, String scope, int threshold, boolean ownsStore) {
        if (threshold < 1) throw new IllegalArgumentException("掌握度阈值至少为 1");
        this.store = store;
        this.ownsStore = ownsStore;
        this.scope = scope;
        this.threshold = threshold;
    }

    public int threshold() { return threshold; }

    @Override
    public boolean mastered(String scenario) {
        return approvals(scenario) >= threshold;
    }

    @Override
    public int approvals(String scenario) {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT approvals FROM tool_mastery WHERE scope=? AND scenario=?")) {
                sql.setString(1, scope);
                sql.setString(2, scenario);
                try (var rows = sql.executeQuery()) {
                    return rows.next() ? rows.getInt(1) : 0;
                }
            } catch (SQLException failure) {
                // 读不到就当没掌握：保守方向永远是不放行
                return 0;
            }
        }
    }

    @Override
    public void recordApproval(String scenario) {
        String tool = toolOf(scenario);
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO tool_mastery(scope, scenario, tool, approvals, corrections, updated)
                    KEY(scope, scenario) VALUES(?, ?, ?,
                        COALESCE((SELECT approvals FROM tool_mastery WHERE scope=? AND scenario=?), 0) + 1,
                        COALESCE((SELECT corrections FROM tool_mastery WHERE scope=? AND scenario=?), 0),
                        CURRENT_TIMESTAMP)
                    """)) {
                sql.setString(1, scope);
                sql.setString(2, scenario);
                sql.setString(3, tool);
                sql.setString(4, scope);
                sql.setString(5, scenario);
                sql.setString(6, scope);
                sql.setString(7, scenario);
                sql.executeUpdate();
            } catch (SQLException failure) {
                // 记不上就不记。掌握度是锦上添花，绝不能让它把一次正常审批拖垮。
            }
        }
    }

    @Override
    public void recordRefusal(String scenario) {
        String tool = toolOf(scenario);
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO tool_mastery(scope, scenario, tool, approvals, corrections, updated)
                    KEY(scope, scenario) VALUES(?, ?, ?, 0,
                        COALESCE((SELECT corrections FROM tool_mastery WHERE scope=? AND scenario=?), 0) + 1,
                        CURRENT_TIMESTAMP)
                    """)) {
                sql.setString(1, scope);
                sql.setString(2, scenario);
                sql.setString(3, tool);
                sql.setString(4, scope);
                sql.setString(5, scenario);
                sql.executeUpdate();
            } catch (SQLException failure) {
                // 同上
            }
        }
    }

    /** 一条掌握度记录，供界面显示与撤销。 */
    public record Entry(String scenario, String tool, int approvals, int corrections, boolean mastered) { }

    /** 当前工作区里所有攒了信任或吃过拒绝的场景。 */
    public List<Entry> entries() {
        var out = new ArrayList<Entry>();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT scenario, tool, approvals, corrections FROM tool_mastery
                    WHERE scope=? ORDER BY approvals DESC, updated DESC
                    """)) {
                sql.setString(1, scope);
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        int approvals = rows.getInt("approvals");
                        out.add(new Entry(rows.getString("scenario"), rows.getString("tool"),
                            approvals, rows.getInt("corrections"), approvals >= threshold));
                    }
                }
            } catch (SQLException failure) {
                return List.of();
            }
        }
        return out;
    }

    /** 撤销某个场景的信任：等价于人工拒绝一次。 */
    public boolean revoke(String scenario) {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "DELETE FROM tool_mastery WHERE scope=? AND scenario=?")) {
                sql.setString(1, scope);
                sql.setString(2, scenario);
                return sql.executeUpdate() > 0;
            } catch (SQLException failure) {
                return false;
            }
        }
    }

    /** 场景串的前半段就是工具名，界面要按工具归类时用得上。 */
    private static String toolOf(String scenario) {
        int cut = scenario.indexOf(life.spf.agent.Gate.SCENARIO_SEPARATOR);
        return cut < 0 ? scenario : scenario.substring(0, cut);
    }

    @Override
    public void close() throws SQLException {
        // 共享 owner 归它的创建者关；自己开的才关。
        if (ownsStore) store.close();
    }
}
