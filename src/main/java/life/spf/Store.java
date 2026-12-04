package life.spf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

/**
 * 本地存储的**唯一** owner：一条连接、一把锁（就是它自己的监视器）、一个写入口。
 *
 * <p>这个类是全仓唯一允许出现 {@code DriverManager} 的地方。原来 {@code Memory}、
 * {@code CoreInbox}、{@code JobStore}、{@code ToolMastery}、{@code ActionLoop}、
 * {@code JavaSymbols}、{@code HabitMiner}、{@code ReviewQueue} 和 QQ 插件的四处存储各自
 * 开一条连接到同一个 H2 文件——十二个 owner，谁都不知道别人握着什么状态。现在只有这里开连接，
 * 其余组件（包括插件）都是它的客户端。
 *
 * <p>三条性质，都是结构性的，不靠自觉：
 * <ul>
 *   <li>{@link #connection()} 会检查调用线程是否持有本对象的监视器。拿连接却不持锁 = 立即失败。</li>
 *   <li>{@link #transaction(life.spf.ext.Store.Change)} 在整个事务期间独占监视器，
 *       所以不存在「A 开着事务、B 的写入混进 A 的提交/回滚」——{@code autoCommit} 是 owner 的私有状态。</li>
 *   <li>建表只在 {@link #open(Path)} 里按 {@code schema_version} 跑一次；
 *       每个组件的构造器不再各自重放 DDL，也不知道库是第几版。</li>
 * </ul>
 *
 * <p>刻意不做的事：不加连接池（单用户并发度是个位数，一条受保护的连接比池更快也更简单）、
 * 不加 {@code AUTO_SERVER}（跨进程双开是另一个问题，见 docs/架构对照-开源实践.md P-27）。
 */
public final class Store implements life.spf.ext.Store, AutoCloseable {

    /** 当前 schema 版本：迁移列表里最大的那一版。 */
    static final int SCHEMA_VERSION = 2;

    private final Connection db;
    private final String url;
    /** 事务嵌套深度，由本对象监视器保护。 */
    private int depth;
    private boolean closed;

    /**
     * 打开（必要时创建并升级）一个数据目录。这是生产路径唯一的入口。
     *
     * <p>{@code WRITE_DELAY=0}：每次提交立刻写盘。默认值有 500ms 的写缓冲——对「随时可能被强制结束」
     * 的本地应用来说，这意味着最后半秒的写入会凭空消失。本地的对话记录和待办是不可再生的。
     */
    public static Store open(Path dataDirectory) throws SQLException {
        try {
            Files.createDirectories(dataDirectory);
            return new Store("jdbc:h2:file:" + dataDirectory.toRealPath().resolve("memory") + ";WRITE_DELAY=0");
        } catch (IOException unavailable) {
            throw new SQLException("数据目录不可用：" + dataDirectory, unavailable);
        }
    }

    /** 直接按 JDBC URL 打开：内存库与既有测试（{@code jdbc:h2:file:…}）走这里。 */
    static Store connect(String jdbcUrl) throws SQLException {
        return new Store(jdbcUrl);
    }

    private Store(String jdbcUrl) throws SQLException {
        this.url = jdbcUrl;
        // 全仓唯一一处 DriverManager。
        this.db = DriverManager.getConnection(jdbcUrl);
        try {
            migrate();
        } catch (SQLException broken) {
            db.close();
            throw broken;
        }
    }

    /** 当前库的 JDBC URL（诊断与日志用）。 */
    String url() { return url; }

    @Override
    public Connection connection() {
        // 锁的对象必须就是资源的对象：拿连接前必须持有 owner 的监视器。
        if (!Thread.holdsLock(this))
            throw new IllegalStateException("共享连接只能在 synchronized (store) 里使用");
        return db;
    }

    /** 内部使用：owner 自己的迁移与关闭不需要经过那条对外的检查。 */
    private Connection db() { return db; }

    @Override
    public void transaction(life.spf.ext.Store.Change change) throws Exception {
        synchronized (this) {
            if (depth > 0) {
                // 已经在外层事务里：并入它。嵌套提交会把半个事务提前落地。
                change.apply();
                return;
            }
            depth = 1;
            db.setAutoCommit(false);
            try {
                change.apply();
                db.commit();
            } catch (Exception | Error failure) {
                try {
                    db.rollback();
                } catch (SQLException alsoBroken) {
                    failure.addSuppressed(alsoBroken);
                }
                throw failure;
            } finally {
                depth = 0;
                try {
                    db.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // 连接已经没了（正在关闭）：没有可写的状态了，不需要再报。
                }
            }
        }
    }

    @Override
    public int schemaVersion() {
        synchronized (this) {
            try (var sql = db().createStatement();
                 var rows = sql.executeQuery("SELECT MAX(version) FROM schema_version")) {
                return rows.next() ? rows.getInt(1) : 0;
            } catch (SQLException unreadable) {
                return 0;
            }
        }
    }

    /**
     * 迁移执行器：20 行，够用了。
     *
     * <p>抄的是 Flyway 的**唯一核心思想**——一张 {@code schema_version} 表加一个按序执行的列表；
     * 不抄它的校验和、baseline、undo。旧库（没有任何 {@code schema_version} 行）的版本号是 0，
     * 于是从第一版开始补：每一版都是幂等的 DDL（{@code IF NOT EXISTS}），
     * 所以「在旧库上跑一遍」与「在新库上跑一遍」都是同一条路径。
     */
    private void migrate() throws SQLException {
        try (var sql = db().createStatement()) {
            sql.execute("""
                CREATE TABLE IF NOT EXISTS schema_version (
                    version INT PRIMARY KEY, applied TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
                """);
        }
        int applied = schemaVersion();
        for (var step : MIGRATIONS) {
            if (step.version() <= applied) continue;
            synchronized (this) {
                db().setAutoCommit(false);
                try (var sql = db().createStatement()) {
                    for (String ddl : step.statements()) sql.execute(ddl);
                    try (var mark = db().prepareStatement("INSERT INTO schema_version(version) VALUES(?)")) {
                        mark.setInt(1, step.version());
                        mark.executeUpdate();
                    }
                    db().commit();
                } catch (SQLException failure) {
                    db().rollback();
                    throw new SQLException("数据库升级到第 " + step.version() + " 版失败", failure);
                } finally {
                    db().setAutoCommit(true);
                }
            }
        }
    }

    private record Migration(int version, List<String> statements) { }

    /**
     * 迁移历史。加新版本时**只在末尾追加**，不要改已经发出去的版本。
     *
     * <p>v1 = 这个 owner 出现之前就存在的全部表（原样搬过来，全部幂等）；
     * v2 = 之后加过的列。旧库缺什么就补什么，已经有的是空操作。
     */
    private static final List<Migration> MIGRATIONS = List.of(
        new Migration(1, List.of(
            "CREATE TABLE IF NOT EXISTS project_registry (location VARCHAR(2048) PRIMARY KEY, scope VARCHAR(240) UNIQUE NOT NULL)",
            """
            CREATE TABLE IF NOT EXISTS conversation (
                project VARCHAR(240), session_id VARCHAR(120), turn_id BIGINT GENERATED BY DEFAULT AS IDENTITY,
                fingerprint VARCHAR(64), question VARCHAR(4000), answer TEXT,
                created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(project,session_id,turn_id))
            """,
            """
            CREATE TABLE IF NOT EXISTS workbench_chat (
                project VARCHAR(240) NOT NULL, id VARCHAR(120) NOT NULL,
                ordinal BIGINT GENERATED BY DEFAULT AS IDENTITY, PRIMARY KEY(project,id))
            """,
            """
            CREATE TABLE IF NOT EXISTS chat_digest(project VARCHAR(240), session_id VARCHAR(120),
            last_turn BIGINT, title VARCHAR(120), summary VARCHAR(600), PRIMARY KEY(project,session_id))
            """,
            """
            CREATE TABLE IF NOT EXISTS agent_message (
                project VARCHAR(240) NOT NULL, session_id VARCHAR(120) NOT NULL,
                seq BIGINT GENERATED BY DEFAULT AS IDENTITY, role VARCHAR(16) NOT NULL,
                body TEXT NOT NULL, tool_calls TEXT, tool_call_id VARCHAR(120),
                prompt_tokens INT, completion_tokens INT,
                created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(project,session_id,seq))
            """,
            """
            CREATE TABLE IF NOT EXISTS agent_usage (
                project VARCHAR(240) NOT NULL, session_id VARCHAR(120) NOT NULL,
                prompt_tokens INT NOT NULL, completion_tokens INT NOT NULL,
                updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(project,session_id))
            """,
            """
            CREATE TABLE IF NOT EXISTS revision (
                project VARCHAR(240), subject VARCHAR(240), version INT,
                body VARCHAR(4000) NOT NULL, origin VARCHAR(1000) NOT NULL,
                kind VARCHAR(32) NOT NULL, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY(project,subject,version))
            """,
            """
            CREATE TABLE IF NOT EXISTS identity_core (
                singleton INT PRIMARY KEY, twin_id UUID NOT NULL, name VARCHAR(80), version INT)
            """,
            """
            INSERT INTO identity_core SELECT 1, RANDOM_UUID(), 'SPF LifeTwin', 1
            WHERE NOT EXISTS (SELECT 1 FROM identity_core WHERE singleton=1)
            """,
            // 收件表归内核：渠道插件只调用 Inbox 端口，不再各建一份同样的 DDL。
            """
            CREATE TABLE IF NOT EXISTS inbound_message (
                channel VARCHAR(60) NOT NULL, msg_id VARCHAR(200) NOT NULL,
                sender VARCHAR(200), body VARCHAR(8000) NOT NULL,
                received TIMESTAMP NOT NULL, status VARCHAR(12) NOT NULL DEFAULT 'pending',
                kind VARCHAR(8) NOT NULL DEFAULT 'PRIVATE', dnd BOOLEAN NOT NULL DEFAULT FALSE,
                mention VARCHAR(8) NOT NULL DEFAULT 'DIRECT',
                ingested TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY(channel,msg_id))
            """,
            """
            CREATE TABLE IF NOT EXISTS tool_mastery (
                scope VARCHAR(240) NOT NULL,
                scenario VARCHAR(2000) NOT NULL,
                tool VARCHAR(120) NOT NULL,
                approvals INT NOT NULL DEFAULT 0,
                corrections INT NOT NULL DEFAULT 0,
                updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (scope, scenario))
            """,
            """
            CREATE TABLE IF NOT EXISTS scheduled_job (
                id VARCHAR(80) PRIMARY KEY, name VARCHAR(200) NOT NULL, prompt VARCHAR(4000) NOT NULL,
                role_id VARCHAR(80) NOT NULL, model_id VARCHAR(120), every_minutes INT NOT NULL,
                daily_at VARCHAR(10), allowed_tools VARCHAR(2000) NOT NULL, enabled BOOLEAN NOT NULL,
                last_run TIMESTAMP, next_run TIMESTAMP, last_result VARCHAR(4000))
            """,
            """
            CREATE TABLE IF NOT EXISTS action_plan (
                id UUID PRIMARY KEY, project VARCHAR(240) NOT NULL, goal VARCHAR(2000) NOT NULL,
                state VARCHAR(20) NOT NULL, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
            """,
            """
            CREATE TABLE IF NOT EXISTS action_step (
                plan_id UUID NOT NULL, seq INT NOT NULL, tool VARCHAR(120) NOT NULL,
                arguments VARCHAR(4000) NOT NULL, rationale VARCHAR(2000) NOT NULL,
                risk VARCHAR(10) NOT NULL, state VARCHAR(12) NOT NULL, result CLOB,
                scenario VARCHAR(160), confirmed_by VARCHAR(10),
                PRIMARY KEY(plan_id,seq))
            """,
            """
            CREATE TABLE IF NOT EXISTS scenario_mastery (
                scope VARCHAR(240) NOT NULL, scenario VARCHAR(160) NOT NULL,
                streak INT NOT NULL DEFAULT 0, approvals INT NOT NULL DEFAULT 0,
                corrections INT NOT NULL DEFAULT 0, updated TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY(scope,scenario))
            """,
            """
            CREATE TABLE IF NOT EXISTS procedure_step (
                scope VARCHAR(240) NOT NULL, name VARCHAR(160) NOT NULL, seq INT NOT NULL,
                tool VARCHAR(120) NOT NULL, arguments VARCHAR(4000) NOT NULL,
                rationale VARCHAR(2000) NOT NULL, scenario VARCHAR(160),
                PRIMARY KEY(scope,name,seq))
            """,
            """
            CREATE TABLE IF NOT EXISTS review_job (
                id UUID PRIMARY KEY, project_a VARCHAR(2048), project_b VARCHAR(2048),
                state VARCHAR(20), report CLOB, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
            """,
            """
            CREATE TABLE IF NOT EXISTS tool_habit(
                scope VARCHAR(240) NOT NULL, signature VARCHAR(1200) NOT NULL,
                tools VARCHAR(1200) NOT NULL, hits INT NOT NULL DEFAULT 0,
                proposed INT NOT NULL DEFAULT 0, last_seen TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY(scope, signature))
            """,
            "CREATE TABLE IF NOT EXISTS java_file(scope VARCHAR(2048),file VARCHAR(2048),digest CHAR(64),PRIMARY KEY(scope,file))",
            "CREATE TABLE IF NOT EXISTS java_symbol(scope VARCHAR(2048),file VARCHAR(2048),name VARCHAR(512),kind VARCHAR(40),line_no BIGINT,FOREIGN KEY(scope,file) REFERENCES java_file(scope,file) ON DELETE CASCADE)"
        )),
        new Migration(2, List.of(
            "ALTER TABLE conversation ADD COLUMN IF NOT EXISTS model VARCHAR(80)",
            "ALTER TABLE review_job ADD COLUMN IF NOT EXISTS last_error VARCHAR(240)"
        ))
    );

    @Override
    public void close() throws SQLException {
        synchronized (this) {
            if (closed) return;
            closed = true;
            db.close();
        }
    }
}
