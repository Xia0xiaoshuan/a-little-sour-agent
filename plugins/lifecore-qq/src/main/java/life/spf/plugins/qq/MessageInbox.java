package life.spf.plugins.qq;

import life.spf.ext.Credentials;
import life.spf.ext.Store;

import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * QQ 渠道自己的那几张表（草稿缓存、措辞样例、聊天历史），以及给起草用的只读投影。
 *
 * <p><b>收件表不归它管。</b>{@code inbound_message} 的建立、去重、状态流转全部归内核的
 * {@code Inbox} 端口：同一个外部 id 重复投递算不算两条，这是跨渠道的正确性问题，
 * 每个渠道各写一份等于每个渠道各错一遍。原来这个类里有一份和内核一模一样的
 * {@code CREATE TABLE inbound_message}，还有一套自己的 {@code ingest/exists/handle/ignore}——
 * 同一张表两个 writer，谁都不知道对方的锁和事务。（P0 级问题，见 docs/架构落地-目标形态.md I2。）
 *
 * <p>所以这里只剩两件事：自己那几张表的读写，和「这条消息原本说了什么」的**只读**投影
 * （{@link #projectQQ}，它读收件行但从不写）。连接来自内核交出的存储 owner
 * （{@link life.spf.ext.ExtensionContext#database()}），不再自己 {@code DriverManager.getConnection}。
 */
public final class MessageInbox implements AutoCloseable {
    /** A connector that supplies new messages for one logical channel. Implementations do the network I/O. */
    @FunctionalInterface
    public interface Source {
        List<Inbound> poll() throws Exception;
    }

    /** Whether a message arrived in a private chat or a group. */
    public enum Kind { PRIVATE, GROUP }
    /** How the message addresses the user: directly, @everyone, or not at all. */
    public enum Mention { DIRECT, ALL, NONE }

    public record Inbound(String id, String sender, String body, Instant at, Kind kind, boolean dnd, Mention mention) {
        public Inbound(String id, String sender, String body, Instant at) { this(id, sender, body, at, Kind.PRIVATE, false, Mention.DIRECT); }
    }
    public record Stored(String channel, String id, String sender, String body, Instant at, String status,
                         Kind kind, boolean dnd, Mention mention) {}

    /**
     * 「学习怎么回 QQ 私聊」这件长期任务的 subject。
     *
     * <p>这个键归渠道自己：它描述的是 QQ 私聊的学习进度，不是本体要知道的东西。
     */
    static final String LEARN_SUBJECT = "task/long/qq-reply-learning";

    private final Store store;
    /** 只有自己开 owner 的那种构造才负责关它（生产路径的 owner 归内核）。 */
    private final boolean ownsStore;

    /** 生产路径：内核把存储 owner 交过来，QQ 的表和收件表在同一个库、同一把锁上。 */
    public MessageInbox(Store store) {
        this(store, false);
    }

    /** 自己开 owner：只给单进程命令行与测试用。生产路径请用 {@link #MessageInbox(Store)}。 */
    public MessageInbox(Path data) throws Exception {
        this(life.spf.Store.open(data), true);
    }

    private MessageInbox(Store store, boolean ownsStore) {
        this.store = store;
        this.ownsStore = ownsStore;
    }

    /**
     * 这条 QQ 消息原来的正文与时间：起草要读，所以从收件行投影出来。
     *
     * <p>只读。写收件行的只能是内核。
     */
    List<Stored> projectQQ(String scope, boolean privateOnly, String messageId) throws SQLException {
        synchronized (store) {
            try(var sql=store.connection().prepareStatement("""
                SELECT m.channel,m.msg_id,m.sender,m.body,m.received,m.status,m.kind,m.dnd,m.mention
                FROM inbound_message m WHERE m.channel='qq'
                  AND EXISTS(SELECT 1 FROM revision r WHERE r.project=? AND r.origin='message:qq'
                    AND r.subject=CONCAT('task/short/msg-qq-',m.msg_id))
                """ + (privateOnly ? " AND m.kind='PRIVATE'" : "") + (messageId==null?"":" AND m.msg_id=?")
                + " ORDER BY m.received DESC,m.msg_id DESC LIMIT 8")) {
                sql.setString(1,scope);
                if(messageId!=null)sql.setString(2,messageId);
                return read(sql);
            }
        }
    }

    private void ensureReplyDrafts() throws SQLException {
        try(var sql=store.connection().createStatement()){
            sql.execute("CREATE TABLE IF NOT EXISTS qq_learning_draft(scope VARCHAR(240),msg_id VARCHAR(200),body VARCHAR(4000),PRIMARY KEY(scope,msg_id))");
        }
    }
    List<String> needsReplyDraft(String scope) throws SQLException {
        synchronized (store) {
            var db = store.connection();
            ensureReplyDrafts();
            try(var sql=db.prepareStatement("""
                SELECT m.msg_id FROM inbound_message m
                JOIN revision task ON task.project=? AND task.origin='message:qq' AND task.version=1
                    AND task.subject=CONCAT('task/short/msg-qq-',m.msg_id)
                JOIN revision learning ON learning.project=task.project AND learning.subject=?
                    AND learning.version=(SELECT MAX(v.version) FROM revision v WHERE v.project=task.project AND v.subject=learning.subject)
                WHERE m.channel='qq' AND m.kind='PRIVATE' AND learning.body LIKE 'active: %'
                    AND m.ingested>=learning.created
                    AND NOT EXISTS(SELECT 1 FROM qq_learning_draft d WHERE d.scope=task.project AND d.msg_id=m.msg_id)
                ORDER BY m.ingested LIMIT 8
                """)){
                sql.setString(1,scope);sql.setString(2,LEARN_SUBJECT);
                var out=new ArrayList<String>();
                try(var rows=sql.executeQuery()){while(rows.next())out.add(rows.getString(1));}
                return out;
            }
        }
    }
    String cachedDraft(String scope,String id) throws SQLException {
        synchronized (store) {
            ensureReplyDrafts();
            try(var sql=store.connection().prepareStatement("SELECT body FROM qq_learning_draft WHERE scope=? AND msg_id=?")){
                sql.setString(1,scope);sql.setString(2,id);
                try(var rows=sql.executeQuery()){return rows.next()?rows.getString(1):"";}
            }
        }
    }
    void storeDraft(String scope,String id,String body) throws SQLException {
        synchronized (store) {
            ensureReplyDrafts();
            try(var sql=store.connection().prepareStatement("MERGE INTO qq_learning_draft(scope,msg_id,body) KEY(scope,msg_id) VALUES(?,?,?)")){
                sql.setString(1,scope);sql.setString(2,id);sql.setString(3,body);sql.executeUpdate();
            }
        }
    }

    private void historyTable() throws SQLException {
        try(var stmt=store.connection().createStatement()){
            stmt.execute("CREATE TABLE IF NOT EXISTS qq_style_history(scope VARCHAR(240),peer VARCHAR(100),msg VARCHAR(80),body VARCHAR(1000),seq BIGINT GENERATED BY DEFAULT AS IDENTITY, PRIMARY KEY(scope,peer,msg))");
        }
    }
    int rememberHistory(String scope,String peer,List<OneBotSender.Line> lines) throws SQLException {
        synchronized (store) {
            historyTable();
            int total=0;
            try(var sql=store.connection().prepareStatement("MERGE INTO qq_style_history(scope,peer,msg,body) KEY(scope,peer,msg) VALUES(?,?,?,?)")){
                for(var line:lines){
                    if(!line.outgoing())continue;
                    try {Credentials.check(line.text());}catch(IllegalArgumentException sensitive){continue;}
                    sql.setString(1,scope);sql.setString(2,peer);sql.setString(3,line.id());sql.setString(4,line.text());sql.executeUpdate();total++;
                }
            }
            return total;
        }
    }
    String recentStyle(String scope,String peer) throws SQLException {
        synchronized (store) {
            historyTable();
            var out=new StringBuilder();
            try(var sql=store.connection().prepareStatement("SELECT body FROM qq_style_history WHERE scope=? AND peer=? ORDER BY seq DESC LIMIT 5")){
                sql.setString(1,scope);sql.setString(2,peer);
                try(var rows=sql.executeQuery()){while(rows.next())out.append(rows.getString(1)).append("\n");}
            }
            return out.toString();
        }
    }
    String example(String scope,String peer,String approved) throws SQLException {
        synchronized (store) {
            var db = store.connection();
            try(var schema=db.createStatement()){
                schema.execute("CREATE TABLE IF NOT EXISTS qq_reply_example(scope VARCHAR(240),peer VARCHAR(100),body VARCHAR(4000),PRIMARY KEY(scope,peer))");
            }
            if(approved!=null){
                try(var save=db.prepareStatement("MERGE INTO qq_reply_example(scope,peer,body) KEY(scope,peer) VALUES(?,?,?)")){
                    save.setString(1,scope);save.setString(2,peer);save.setString(3,approved);save.executeUpdate();
                }
            }
            try(var sql=db.prepareStatement("SELECT body FROM qq_reply_example WHERE scope=? AND peer=?")){
                sql.setString(1,scope);sql.setString(2,peer);
                try(var rows=sql.executeQuery()){return rows.next()?rows.getString(1):"";}
            }
        }
    }

    // ---- 发送回执：一条消息只发一次，靠这张表证明 ------------------------------------------------

    /**
     * 一次发送的凭据。键是**树的幂等键**（任务编号:节点编号），不是消息编号：
     * 同一条消息可能在不止一棵树里出现，而「这一步已经发过了」必须按「这一步」来认。
     */
    record Sent(String key, String messageId, String peer, String text, String status, String receipt) {
        /** 已经确认发出去了（回执在手）。 */
        boolean delivered() { return "SENT".equals(status); }
        /** 发过，但结果不确定（发出前后进程被杀、或桥超时）：绝不再自动重发。 */
        boolean unknown() { return !delivered(); }
    }

    private void receiptTable() throws SQLException {
        try(var sql=store.connection().createStatement()){
            sql.execute("""
                CREATE TABLE IF NOT EXISTS qq_reply_receipt(
                    scope VARCHAR(240) NOT NULL, idem_key VARCHAR(200) NOT NULL,
                    msg_id VARCHAR(200) NOT NULL, peer VARCHAR(100) NOT NULL, body VARCHAR(4000) NOT NULL,
                    status VARCHAR(10) NOT NULL, receipt VARCHAR(200),
                    created TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY(scope,idem_key))
                """);
        }
    }

    /** 这个幂等键的发送凭据；没有就是 empty（= 这一次真的可以发）。 */
    Optional<Sent> sentReceipt(String scope, String key) throws SQLException {
        synchronized (store) {
            receiptTable();
            try(var sql=store.connection().prepareStatement(
                "SELECT idem_key,msg_id,peer,body,status,receipt FROM qq_reply_receipt WHERE scope=? AND idem_key=?")){
                sql.setString(1,scope);sql.setString(2,key);
                try(var rows=sql.executeQuery()){
                    if(!rows.next())return Optional.empty();
                    return Optional.of(new Sent(rows.getString(1),rows.getString(2),rows.getString(3),
                        rows.getString(4),rows.getString(5),rows.getString(6)));
                }
            }
        }
    }

    /** 这条消息最近一次「确实发出去了」的回执；没有就是 empty。回流示例只认它。 */
    Optional<Sent> sentForMessage(String scope, String messageId) throws SQLException {
        synchronized (store) {
            receiptTable();
            try(var sql=store.connection().prepareStatement(
                "SELECT idem_key,msg_id,peer,body,status,receipt FROM qq_reply_receipt"
                    + " WHERE scope=? AND msg_id=? AND status='SENT' ORDER BY created DESC")){
                sql.setString(1,scope);sql.setString(2,messageId);
                try(var rows=sql.executeQuery()){
                    if(!rows.next())return Optional.empty();
                    return Optional.of(new Sent(rows.getString(1),rows.getString(2),rows.getString(3),
                        rows.getString(4),rows.getString(5),rows.getString(6)));
                }
            }
        }
    }

    /**
     * 「我要发了」——先落意图，再动手。
     *
     * <p>顺序不能反过来：先发再记，崩溃窗口里那条消息就既没记录也真的发出去了，
     * 下次投递会再发一遍。先记后发，最坏的结果是「记了但没发」，那是可以问人的；
     * 反过来「发了但没记」只能靠用户自己发现。
     */
    void claimSend(String scope, String key, String messageId, String peer, String text) throws SQLException {
        synchronized (store) {
            receiptTable();
            if (sentReceipt(scope, key).isPresent())
                throw new IllegalStateException("这个幂等键已经有一条发送记录了：" + key);
            try(var sql=store.connection().prepareStatement(
                "INSERT INTO qq_reply_receipt(scope,idem_key,msg_id,peer,body,status) VALUES(?,?,?,?,?,'SENDING')")){
                sql.setString(1,scope);sql.setString(2,key);sql.setString(3,messageId);
                sql.setString(4,peer);sql.setString(5,text.length()>4000?text.substring(0,4000):text);
                sql.executeUpdate();
            }
        }
    }

    /** 发送成功：记下回执。此后再拿同一个键来发，这里就是「已经发过了」的证据。 */
    void markSent(String scope, String key, String receipt) throws SQLException {
        synchronized (store) {
            receiptTable();
            try(var sql=store.connection().prepareStatement(
                "UPDATE qq_reply_receipt SET status='SENT',receipt=? WHERE scope=? AND idem_key=?")){
                sql.setString(1,receipt==null?"":receipt);sql.setString(2,scope);sql.setString(3,key);
                if(sql.executeUpdate()!=1)throw new IllegalStateException("没有这条待确认的发送记录：" + key);
            }
        }
    }

    /** 结果不确定（桥超时/连接断了）：留在表里，下次来问，绝不自动重发。 */
    void markUnknown(String scope, String key, String note) throws SQLException {
        synchronized (store) {
            receiptTable();
            try(var sql=store.connection().prepareStatement(
                "UPDATE qq_reply_receipt SET status='UNKNOWN',receipt=? WHERE scope=? AND idem_key=?")){
                sql.setString(1,note==null?"":note);sql.setString(2,scope);sql.setString(3,key);
                sql.executeUpdate();
            }
        }
    }

    /** 用户去 QQ 里看过、确认上次没发出去：删掉这条不确定的记录，才允许再发一次。 */
    void forgetReceipt(String scope, String key) throws SQLException {
        synchronized (store) {
            receiptTable();
            try(var sql=store.connection().prepareStatement(
                "DELETE FROM qq_reply_receipt WHERE scope=? AND idem_key=? AND status<>'SENT'")){
                sql.setString(1,scope);sql.setString(2,key);
                sql.executeUpdate();
            }
        }
    }

    private static List<Stored> read(PreparedStatement sql) throws SQLException {
        var list = new ArrayList<Stored>();
        try (var rows = sql.executeQuery()) {
            while (rows.next()) list.add(new Stored(rows.getString(1), rows.getString(2), rows.getString(3),
                rows.getString(4), rows.getTimestamp(5).toInstant(), rows.getString(6),
                Kind.valueOf(rows.getString(7)), rows.getBoolean(8), Mention.valueOf(rows.getString(9))));
        }
        return list;
    }

    @Override
    public void close() throws SQLException {
        // 内核交出来的 owner 归内核关；自己开的才关。
        if (ownsStore) store.close();
    }
}
