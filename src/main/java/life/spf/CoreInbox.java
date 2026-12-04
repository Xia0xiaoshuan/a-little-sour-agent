package life.spf;

import life.spf.ext.Inbox;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 收件端口的内核实现：`inbound_message` 这张表归内核管，**只有这里能写**。
 *
 * <p>为什么这张表必须留在内核、而不是跟着渠道插件走：同一个外部 id 被重复投递算不算两条、
 * 已处理的会不会重启后又冒出来、免打扰群要不要区别对待——这些是**跨渠道的正确性**问题。
 * 每个渠道各写一份，等于每个渠道各错一遍。渠道只负责「怎么收到」。
 *
 * <p>这里刻意**不新造一套存储**：表名、字段、去重键都沿用已经在用的那张，
 * 端口只是给它一个稳定的形状。表本身由 {@link Store} 的迁移建起来（v1），
 * 插件侧原来那份一模一样的 DDL 已经删掉——同一张表两个 owner 的时代结束了。
 *
 * <p>连接来自 owner（{@link Store}）：每个方法都在 owner 的监视器里跑，
 * 于是收件与派生要么同一次提交，要么一起没有（见 {@link #acceptAnd}）。
 */
public final class CoreInbox implements Inbox {

    private static final int MAX_BODY = 8000;

    private final life.spf.ext.Store store;

    public CoreInbox(life.spf.ext.Store store) {
        this.store = store;
    }

    @Override public boolean accept(Inbound message) throws Exception {
        return acceptAnd(message, null);
    }

    @Override public boolean acceptAnd(Inbound message, Derived derive) throws Exception {
        if (message == null) throw new IllegalArgumentException("没有消息可收");
        String channel = require(message.channel(), "channel", 60);
        String externalId = require(message.externalId(), "externalId", 200);
        if (message.body() == null) throw new IllegalArgumentException("Message body is required");
        var fresh = new boolean[1];
        // 收件行、派生产物、状态流转在同一个事务里：崩溃不会留下「收下了但没派生」的半条状态。
        store.transaction(() -> {
            Stored stored = insert(message, channel, externalId);
            if (stored == null) return;          // 重复投递：幂等，派生不执行
            fresh[0] = true;
            Status next = derive == null ? null : derive.derive(stored);
            if (next == Status.HANDLED) setStatus(channel, externalId, "handled");
            else if (next == Status.IGNORED) setStatus(channel, externalId, "ignored");
        });
        return fresh[0];
    }

    /** 插入一条收件行；已存在时返回 null，表示这次不是新建。 */
    private Stored insert(Inbound message, String channel, String externalId) throws SQLException {
        var db = store.connection();
        // 去重只由主键裁决。这里先查后插之所以安全，是因为整段都在 owner 的监视器里
        // （同一进程内没有第二个 writer 能插进来），不需要靠「捕获主键冲突再猜」。
        if (exists(channel, externalId)) return null;
        String body = message.body().length() > MAX_BODY ? message.body().substring(0, MAX_BODY) : message.body();
        Instant received = message.received() == null ? Instant.now() : message.received();
        Kind kind = message.kind() == null ? Kind.PRIVATE : message.kind();
        Mention mention = message.mention() == null ? Mention.NONE : message.mention();
        try (var sql = db.prepareStatement(
                "INSERT INTO inbound_message(channel,msg_id,sender,body,received,status,kind,dnd,mention)"
                    + " VALUES(?,?,?,?,?,'pending',?,?,?)")) {
            sql.setString(1, channel); sql.setString(2, externalId);
            sql.setString(3, message.sender()); sql.setString(4, body);
            sql.setTimestamp(5, Timestamp.from(received));
            sql.setString(6, kind.name()); sql.setBoolean(7, message.doNotDisturb()); sql.setString(8, mention.name());
            sql.executeUpdate();
        }
        return new Stored(new Inbound(channel, externalId, message.sender(),
            body, received, kind, message.doNotDisturb(), mention), Status.PENDING);
    }

    @Override public void mark(String channel, String externalId, Status status) throws Exception {
        require(channel, "channel", 60);
        require(externalId, "externalId", 200);
        synchronized (store) {
            switch (status) {
                case HANDLED -> setStatus(channel, externalId, "handled");
                case IGNORED -> setStatus(channel, externalId, "ignored");
                case PENDING -> throw new IllegalArgumentException("不能把消息标回「待处理」");
            }
        }
    }

    @Override public List<Stored> pending(String channel, int limit) throws Exception {
        require(channel, "channel", 60);
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("Limit must be 1..500");
        synchronized (store) {
            try (var sql = store.connection().prepareStatement(
                    "SELECT channel,msg_id,sender,body,received,kind,dnd,mention FROM inbound_message"
                        + " WHERE channel=? AND status='pending' ORDER BY received,msg_id LIMIT ?")) {
                sql.setString(1, channel); sql.setInt(2, limit);
                return read(sql);
            }
        }
    }

    private boolean exists(String channel, String id) throws SQLException {
        try (var sql = store.connection().prepareStatement("SELECT 1 FROM inbound_message WHERE channel=? AND msg_id=?")) {
            sql.setString(1, channel); sql.setString(2, id);
            try (var rows = sql.executeQuery()) { return rows.next(); }
        }
    }

    private void setStatus(String channel, String id, String status) throws SQLException {
        try (var sql = store.connection().prepareStatement(
                "UPDATE inbound_message SET status=? WHERE channel=? AND msg_id=? AND status='pending'")) {
            sql.setString(1, status); sql.setString(2, channel); sql.setString(3, id);
            if (sql.executeUpdate() != 1) throw new IllegalStateException("No pending message with that id");
        }
    }

    private static List<Stored> read(PreparedStatement sql) throws SQLException {
        var out = new ArrayList<Stored>();
        try (var rows = sql.executeQuery()) {
            while (rows.next()) {
                var message = new Inbound(rows.getString(1), rows.getString(2), rows.getString(3),
                    rows.getString(4), rows.getTimestamp(5).toInstant(),
                    Kind.valueOf(rows.getString(6)), rows.getBoolean(7), Mention.valueOf(rows.getString(8)));
                out.add(new Stored(message, Status.PENDING));
            }
        }
        return out;
    }

    private static String require(String value, String name, int max) {
        if (value == null || value.isBlank() || value.length() > max)
            throw new IllegalArgumentException("需要 1.." + max + " 个字符的 " + name);
        return value;
    }
}
