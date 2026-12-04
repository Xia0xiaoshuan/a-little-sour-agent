package life.spf;

import java.sql.*;
import java.util.*;

/**
 * 记忆：项目作用域、事实修订、对话与智能体轨迹。
 *
 * <p>它**不是**存储的 owner（那是 {@link Store}）：连接、锁、事务边界、建表都在 owner 里，
 * 这里只是它的一个客户端。每个读写方法都先 {@code synchronized (store)}——于是「锁的对象」就是
 * 「写入的那条连接所属的对象」，两条入口（工作台线程、对话线程）拿到的一定是同一把锁。
 */
final class Memory implements AutoCloseable {
    private static final int RECENT_TURNS = 4;
    private static final int EARLIER_TURNS = 8;
    private static final int HISTORY_BUDGET = 6000;
    private static final int EARLIER_TURN_BUDGET = 150;
    private static final tools.jackson.databind.ObjectMapper AGENT_JSON =
        new tools.jackson.databind.ObjectMapper();
    private static final tools.jackson.core.type.TypeReference<List<life.spf.model.ToolCall>> AGENT_CALLS =
        new tools.jackson.core.type.TypeReference<>() { };
    private final life.spf.ext.Store store;
    /** 只有自己开 Store 的那种构造才负责关它；共享 owner 的实例不许关别人的库。 */
    private final boolean ownsStore;

    /** 共享同一个 owner：生产路径唯一该用的构造。 */
    Memory(life.spf.ext.Store store) {
        this(store, false);
    }

    private Memory(life.spf.ext.Store store, boolean ownsStore) {
        this.store = store;
        this.ownsStore = ownsStore;
        synchronized (store) {
            try (var sql = store.connection().createStatement()) {
                // 建表已经搬到 Store 的迁移里（按 schema_version 只跑一次）。
                // 这里剩下的是**数据保留策略**，不是 DDL：7 天前的对话轮次不留。
                sql.execute("DELETE FROM conversation WHERE created <= DATEADD('DAY',-7,CURRENT_TIMESTAMP)");
            } catch (SQLException unavailable) {
                throw new IllegalStateException("记忆库不可用：" + unavailable.getMessage(), unavailable);
            }
        }
    }

    /** 自己开一个 owner（命令行与既有测试用）。{@link #close()} 会把它关掉。 */
    Memory(String url) throws SQLException {
        this(Store.connect(url), true);
    }

    /** 这个记忆所属的存储 owner。事务、插件、辅助组件都从这里拿连接。 */
    life.spf.ext.Store store() { return store; }

    String projectScope(String location) throws SQLException {
        synchronized (store) {
            var db = store.connection();
            try (var find = db.prepareStatement("SELECT scope FROM project_registry WHERE location=?")) {
                find.setString(1,location);
                try (var rows = find.executeQuery()) {
                    if (rows.next()) return rows.getString(1);
                }
            }
            // Preserve existing path-keyed memories when upgrading the first local database.
            String scope = java.util.UUID.randomUUID().toString();
            try (var old = db.prepareStatement("SELECT 1 FROM revision WHERE project=? LIMIT 1")) {
                old.setString(1,location);
                try (var rows = old.executeQuery()) {
                    if (rows.next()) scope = location;
                }
            }
            try (var insert = db.prepareStatement("INSERT INTO project_registry(location,scope) VALUES(?,?)")) {
                insert.setString(1,location);
                insert.setString(2,scope);
                insert.executeUpdate();
            }
            return scope;
        }
    }

    void move(String oldLocation, String newLocation) throws SQLException {
        synchronized (store) {
            try (var update = store.connection().prepareStatement("UPDATE project_registry SET location=? WHERE location=?")) {
                update.setString(1,newLocation);
                update.setString(2,oldLocation);
                if (update.executeUpdate() != 1) throw new IllegalArgumentException("Old project is not registered");
            }
        }
    }

    String identity() throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().createStatement();
                 var rows = sql.executeQuery("SELECT twin_id FROM identity_core WHERE singleton=1")) {
                rows.next();
                return rows.getString(1);
            }
        }
    }

    record Fact(String subject, int version, String body, String origin, String kind) {
        String display() {
            return "%s v%d [%s] %s (%s)".formatted(subject, version, kind, body, origin);
        }
    }

    List<Fact> history(String project, String subject) throws SQLException {
        return revisions(project, subject, false);
    }

    Optional<Fact> latest(String project, String subject) throws SQLException {
        return revisions(project, subject, true).stream().findFirst();
    }

    private List<Fact> revisions(String project, String subject, boolean latestOnly) throws SQLException {
        synchronized (store) {
            String query = "SELECT subject,version,body,origin,kind FROM revision WHERE project=? AND subject=? ORDER BY version DESC";
            if (latestOnly) query += " LIMIT 1";
            try (var sql = store.connection().prepareStatement(query)) {
                sql.setString(1, project);
                sql.setString(2, subject);
                return read(sql);
            }
        }
    }

    private List<Fact> read(PreparedStatement sql) throws SQLException {
        var facts = new ArrayList<Fact>();
        try (var rows = sql.executeQuery()) {
            while (rows.next()) facts.add(new Fact(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getString(4), rows.getString(5)));
        }
        return facts;
    }

    /**
     * 追加一条事实修订。
     *
     * <p>「读当前版本 → 比较 → 写入」必须是一个原子动作：两个入口（工作台摘要线程与对话线程）
     * 同时写同一条事实时，中间被插进来就会丢更新（或者抛 Stale version）。
     * 整个过程在 owner 的监视器里，所以不会交错。
     */
    int append(String project, String subject, int expected, String body, String origin, String kind) throws SQLException {
        if (project.isBlank() || subject.isBlank() || body.isBlank() || origin.isBlank() || expected < 0)
            throw new IllegalArgumentException("Project, subject, content, source and expected version are required");
        // 隐去而不是拒绝：一次误判不该让整条记忆写不进去。
        body = redact(body);
        origin = redact(origin);
        synchronized (store) {
            var prior = latest(project, subject);
            int current = prior.isEmpty() ? 0 : prior.get().version();
            if (current != expected) throw new IllegalStateException("Stale version; current version is " + current);
            if (!prior.isEmpty() && prior.get().equals(new Fact(subject, current, body, origin, kind))) return current;
            try (var sql = store.connection().prepareStatement("INSERT INTO revision(project,subject,version,body,origin,kind) VALUES(?,?,?,?,?,?)")) {
                sql.setString(1, project);
                sql.setString(2, subject);
                sql.setInt(3, current + 1);
                sql.setString(4, body);
                sql.setString(5, origin);
                sql.setString(6, kind);
                sql.executeUpdate(); // Composite primary key also rejects racing writers.
            }
            return current + 1;
        }
    }

    /**
     * 拦下看起来像凭据的文本，避免把密钥写进普通记忆。
     *
     * <p>规则本体在 {@link life.spf.ext.Credentials}：渠道插件也要过同一道检查，
     * 所以它必须有一份公开的实现，而不是每个调用方各抄一套正则。这里只是包内的便捷入口。
     */
    static void checkText(String text) { life.spf.ext.Credentials.check(text); }

    /** 文本里是否有看起来像凭据的东西。 */
    static boolean looksLikeCredential(String text) { return life.spf.ext.Credentials.looksLike(text); }

    /**
     * 把疑似凭据的<b>值</b>隐去，保留键名与上下文，其余内容一字不动。
     *
     * <p>写库路径一律走这里。它和 {@link #checkText} 的区别是「降级处理」而不是「拒绝」：
     * 智能体读到一个含口令的配置文件时，仍然应该能继续干活，只是那个值不该被长期保存、
     * 也不该在下一次请求里被当成正文发给模型。
     */
    static String redact(String text) { return life.spf.ext.Credentials.redact(text); }

    String previousTurns(String project, String session, String fingerprint) throws SQLException {
        var recent = new ArrayList<Turn>();
        var earlier = new ArrayDeque<String>();
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT question,LEFT(answer,?) FROM conversation
                    WHERE project=? AND session_id=? AND fingerprint=? AND created > DATEADD('DAY',-7,CURRENT_TIMESTAMP)
                    ORDER BY turn_id DESC LIMIT ?
                    """)) {
                sql.setInt(1, HISTORY_BUDGET);
                sql.setString(2, project);
                sql.setString(3, session);
                sql.setString(4, fingerprint);
                sql.setInt(5, RECENT_TURNS + EARLIER_TURNS);
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        var turn = new Turn(Objects.toString(rows.getString(1)), Objects.toString(rows.getString(2)));
                        if (recent.size() < RECENT_TURNS) recent.add(turn);
                        else earlier.addFirst(turn.format(EARLIER_TURN_BUDGET));
                    }
                }
            }
        }
        String excerpts = earlier.isEmpty() ? "" : "较早对话摘录\n" + String.join("\n", earlier) + "\n";
        String heading = "本会话近期对话\n";
        int budget = HISTORY_BUDGET - excerpts.length() - heading.length();
        int fullLength = recent.stream().mapToInt(turn -> turn.length() + 1).sum();
        var turns = new ArrayDeque<String>();
        for (var turn : recent) {
            int share = fullLength <= budget ? turn.length() : budget / (recent.size() - turns.size()) - 1;
            String formatted = turn.format(share);
            turns.addFirst(formatted);
            budget -= formatted.length() + 1;
            fullLength -= turn.length() + 1;
        }
        return excerpts + heading + String.join("\n", turns);
    }

    private record Turn(String question, String answer) {
        private static final String USER = "User: ";
        private static final String ASSISTANT = "\nLifeTwin: ";
        private static final int LABEL_LENGTH = USER.length() + ASSISTANT.length();

        int length() {
            return LABEL_LENGTH + question.length() + answer.length();
        }

        String format(int budget) {
            if (length() <= budget) return USER + question + ASSISTANT + answer;
            int available = budget - LABEL_LENGTH;
            String clippedQuestion = clip(question, available - Math.min(available / 2, answer.length()));
            return USER + clippedQuestion + ASSISTANT + clip(answer, available - clippedQuestion.length());
        }

        private static String clip(String text, int limit) {
            if (text.length() <= limit) return text;
            if (limit == 0) return "";
            int end = limit - 1;
            if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            return text.substring(0, end) + "…";
        }
    }

    void saveTurn(String project, String session, String fingerprint, String question, String answer) throws SQLException {
        saveTurn(project,session,fingerprint,question,answer,null);
    }

    void saveTurn(String project, String session, String fingerprint, String question, String answer, String model) throws SQLException {
        // 隐去而不是拒绝，和 appendAgentMessages 的写库路径保持一致。
        //
        // 这里原来是 checkText（命中即抛），于是「token=abcdefg 是什么意思」这种普通提问
        // 会在模型已经答完之后把整轮对话丢在写库这一步，用户看到的是 400 和一行红字。
        // 拒绝只留给「必须在入口拦下」的场合（下发/入站），落盘一律降级处理。
        String storedQuestion = redact(question);
        String storedAnswer = redact(answer);
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("INSERT INTO conversation(project,session_id,fingerprint,question,answer,model) VALUES(?,?,?,?,?,?)")) {
                sql.setString(1,project);
                sql.setString(2,session);
                sql.setString(3,fingerprint);
                sql.setString(4,storedQuestion);
                sql.setString(5,storedAnswer);
                sql.setString(6,model);
                sql.executeUpdate();
            }
        }
    }

    record Chat(String id,String title,String summary,boolean empty) {}

    // ---- Agent transcript --------------------------------------------------------------------
    // The agent loop persists every message before it runs a tool, so these rows are the recovery
    // record. Images are deliberately not stored: the loop writes a text marker instead, which keeps
    // the transcript small and model-agnostic.

    void appendAgentMessages(String project, String session, List<life.spf.model.ChatMessage> messages)
            throws SQLException {
        if (messages.isEmpty()) return;
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    INSERT INTO agent_message(project,session_id,role,body,tool_calls,tool_call_id)
                    VALUES(?,?,?,?,?,?)""")) {
                for (var message : messages) {
                    // 工具结果是本地文件里读出来的原文，里面出现 password=… 很常见。
                    // 这里隐去值继续存，绝不能抛异常把整轮对话打死。
                    String text = redact(message.text());
                    sql.setString(1, project);
                    sql.setString(2, session);
                    sql.setString(3, message.role().name());
                    sql.setString(4, text);
                    sql.setString(5, message.toolCalls().isEmpty() ? null
                        : AGENT_JSON.writeValueAsString(message.toolCalls()));
                    sql.setString(6, message.toolCallId());
                    sql.addBatch();
                }
                sql.executeBatch();
            } catch (tools.jackson.core.JacksonException invalid) {
                throw new SQLException("工具调用无法序列化", invalid);
            }
        }
    }

    List<life.spf.model.ChatMessage> agentMessages(String project, String session, int limit) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT role,body,tool_calls,tool_call_id FROM agent_message
                    WHERE project=? AND session_id=? ORDER BY seq DESC LIMIT ?""")) {
                sql.setString(1, project);
                sql.setString(2, session);
                sql.setInt(3, Math.max(1, limit));
                var messages = new ArrayDeque<life.spf.model.ChatMessage>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        var role = life.spf.model.ChatMessage.Role.valueOf(rows.getString(1));
                        String calls = rows.getString(3);
                        List<life.spf.model.ToolCall> toolCalls = calls == null ? List.of()
                            : AGENT_JSON.readValue(calls, AGENT_CALLS);
                        messages.addFirst(switch (role) {
                            case SYSTEM -> life.spf.model.ChatMessage.system(rows.getString(2));
                            case USER -> life.spf.model.ChatMessage.user(rows.getString(2));
                            case ASSISTANT -> life.spf.model.ChatMessage.assistant(rows.getString(2), toolCalls);
                            case TOOL -> life.spf.model.ChatMessage.tool(rows.getString(4), rows.getString(2));
                        });
                    }
                } catch (tools.jackson.core.JacksonException invalid) {
                    throw new SQLException("工具调用记录损坏", invalid);
                }
                return List.copyOf(messages);
            }
        }
    }

    void recordAgentUsage(String project, String session, life.spf.model.Usage usage) throws SQLException {
        if (usage == null || !usage.known()) return;
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    MERGE INTO agent_usage(project,session_id,prompt_tokens,completion_tokens,updated)
                    KEY(project,session_id) VALUES(?,?,?,?,CURRENT_TIMESTAMP)""")) {
                sql.setString(1, project);
                sql.setString(2, session);
                sql.setInt(3, usage.promptTokens());
                sql.setInt(4, usage.completionTokens());
                sql.executeUpdate();
            }
        }
    }

    String newChat(String project) throws SQLException {
        String id=UUID.randomUUID().toString();
        synchronized (store) {
            try(var sql=store.connection().prepareStatement("INSERT INTO workbench_chat(project,id) VALUES(?,?)")){
                sql.setString(1,project); sql.setString(2,id); sql.executeUpdate();
            }
        }
        return id;
    }

    /**
     * 侧栏的会话列表。
     *
     * <p>「第一句话」和「这条会话有没有内容」都以 {@code agent_message} 为准——{@link life.spf.agent.AgentLoop}
     * 这套新路径只写这张表，而 {@code conversation} 是它在之前的老表。原来这里只查老表，后果是：
     * 新架构下所有的对话 first 都是 null → 被当成空对话 → 前端按 empty 过滤掉 → 用户聊了一整天，
     * 侧栏里一个都看不到（数据其实一直在库里）。老表只作为兜底保留。
     */
    List<Chat> chats(String project) throws SQLException {
        var result=new ArrayList<Chat>();
        synchronized (store) {
            try(var sql=store.connection().prepareStatement("""
                SELECT s.id,d.title,d.summary,
                       COALESCE(
                         (SELECT LEFT(m.body,36) FROM agent_message m
                           WHERE m.project=? AND m.session_id=s.id AND LOWER(m.role)='user'
                             AND m.body NOT LIKE '【先前对话摘要】%'
                             AND m.created > DATEADD('DAY',-7,CURRENT_TIMESTAMP)
                           ORDER BY m.seq LIMIT 1),
                         (SELECT LEFT(c.question,36) FROM conversation c
                           WHERE c.project=? AND c.session_id=s.id AND c.model IS NOT NULL
                             AND c.created > DATEADD('DAY',-7,CURRENT_TIMESTAMP) ORDER BY c.turn_id LIMIT 1)
                       ) AS first,
                       (SELECT COUNT(*) FROM agent_message m2 WHERE m2.project=? AND m2.session_id=s.id) AS agent_rows
                FROM (SELECT id,ordinal FROM workbench_chat WHERE project=?
                      UNION ALL SELECT '@workbench',-1) s
                LEFT JOIN chat_digest d ON d.project=? AND d.session_id=s.id ORDER BY s.ordinal DESC
                """)){
                for(int n=1;n<=5;n++)sql.setString(n,project);
                try(var rows=sql.executeQuery()){
                    while(rows.next()){
                        String first=rows.getString(4), title=rows.getString(2);
                        boolean agentRows=rows.getInt(5)>0;
                        // 有 agent_message 就算有内容，哪怕第一句话已经被压缩进了检查点。
                        boolean empty=first==null&&!agentRows;
                        result.add(new Chat(rows.getString(1),first==null?"新对话":title==null?cleanTitle(first):title,
                            first==null?"":Objects.toString(rows.getString(3),""),empty));
                    }
                }
            }
        }
        return result;
    }

    record DigestBatch(long last,String model,String evidence) {}

    /**
     * 给侧栏标题用的对话素材。
     *
     * <p>同样改成读 {@code agent_message}：老表 {@code conversation} 只用来补一下「那次用的是哪个模型」。
     * 水位线借 {@code chat_digest.last_turn} 存 seq，语义不变（下次只取新消息）。
     */
    DigestBatch digestBatch(String project,String session) throws SQLException {
        String prior=null; long watermark=0;
        synchronized (store) {
            var db = store.connection();
            try(var sql=db.prepareStatement("SELECT last_turn,summary FROM chat_digest WHERE project=? AND session_id=?")){
                sql.setString(1,project);sql.setString(2,session);
                try(var rows=sql.executeQuery()){
                    if(rows.next()){watermark=rows.getLong(1);prior=rows.getString(2);}
                }
            }
            var text=new StringBuilder();
            if(prior!=null&&!prior.isBlank())text.append("此前摘要：").append(prior);
            long last=watermark; int userTurns=0;
            try(var sql=db.prepareStatement("""
                SELECT seq,role,body,tool_calls FROM agent_message
                 WHERE project=? AND session_id=? AND seq>? AND LOWER(role) IN ('user','assistant')
                 ORDER BY seq LIMIT 24
                """)){
                sql.setString(1,project);sql.setString(2,session);sql.setLong(3,watermark);
                try(var rows=sql.executeQuery()){
                    while(rows.next()){
                        long seq=rows.getLong(1);
                        String role=rows.getString(2), body=Objects.toString(rows.getString(3),"");
                        String calls=rows.getString(4);
                        // 角色在库里存的是枚举名（USER/ASSISTANT），比较必须忽略大小写。
                        if("user".equalsIgnoreCase(role)){
                            // 压缩检查点是系统写的，不是用户说的：喂给摘要器只会得到一个奇怪的标题。
                            if(body.startsWith(LifeContext.CHECKPOINT_MARKER))continue;
                            text.append("\n用户：").append(cut(body,480));
                            userTurns++;
                        }else if(!body.isBlank()){
                            text.append("\n助手：").append(cut(body,900));
                        }else if(calls!=null&&!calls.isBlank()){
                            text.append("\n助手：（本轮调用了工具）");
                        }
                        last=seq;
                    }
                }
            }
            if(userTurns==0)return null;
            return new DigestBatch(last,modelHint(project,session),text.toString());
        }
    }

    /**
     * 摘要还没生成时用的兜底标题。
     *
     * <p>直接把第一句原话搬上侧栏会很难看——用户的第一句常常是一个链接（「https://ctfd.tuctf.com/reg…」），
     * 或者一大段贴进来的日志。这里把链接换成「链接」、压掉空白、截断到 24 字，
     * 让「还没有摘要」看起来像还没概括，而不是像标题坏了。
     */
    static String cleanTitle(String first){
        if(first==null)return "新对话";
        // 只吃 ASCII 可见字符：链接后面紧跟的中文要留下（「https://…，去不了比赛」→「去不了比赛」）。
        String text=first.replaceAll("https?://[\\x21-\\x7E]+","链接")
            .replaceAll("\\s+"," ")
            .replaceAll("^[，,、。;；:：\\-\\s]+","")
            .strip();
        if(text.isEmpty()||text.equals("链接"))return "链接对话";
        return text.length()<=24?text:text.substring(0,24)+"…";
    }

    /** 摘要用哪个模型：沿用老表里那次回答用过的模型；没有就留空，由调用方决定。 */
    private String modelHint(String project,String session) throws SQLException {
        try(var sql=store.connection().prepareStatement("""
            SELECT model FROM conversation WHERE project=? AND session_id=? AND model IS NOT NULL
             ORDER BY turn_id DESC LIMIT 1
             """)){
            sql.setString(1,project);sql.setString(2,session);
            try(var rows=sql.executeQuery()){
                return rows.next()?Objects.toString(rows.getString(1),""):"";
            }
        }
    }

    private static String cut(String text,int limit){
        String flat=text==null?"":text.strip();
        return flat.length()<=limit?flat:flat.substring(0,limit)+"…";
    }
    void saveDigest(String project,String session,long last,String title,String summary) throws SQLException {
        synchronized (store) {
            try(var sql=store.connection().prepareStatement("MERGE INTO chat_digest(project,session_id,last_turn,title,summary) KEY(project,session_id) VALUES(?,?,?,?,?)")){
                sql.setString(1,project);sql.setString(2,session);sql.setLong(3,last);sql.setString(4,title);sql.setString(5,summary);sql.executeUpdate();
            }
        }
    }

    record Message(String role, String content, String model) {}

    /** The agent transcript reduced to what a chat bubble needs: user and assistant turns only. */
    List<Message> agentChatMessages(String project, String session, int limit) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT role,body FROM agent_message
                    WHERE project=? AND session_id=? AND role IN ('USER','ASSISTANT') AND body<>''
                    ORDER BY seq DESC LIMIT ?""")) {
                sql.setString(1, project);
                sql.setString(2, session);
                sql.setInt(3, Math.max(1, limit));
                var messages = new ArrayDeque<Message>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        String role = rows.getString(1).equals("USER") ? "user" : "assistant";
                        messages.addFirst(new Message(role, rows.getString(2), null));
                    }
                }
                return List.copyOf(messages);
            }
        }
    }

    /** 一条带时间戳的对话消息，用于把两种存储按时间合到一起。 */
    private record Timed(long at, String role, String content, String model) {}

    /**
     * History for the UI. Two storage shapes coexist: the old {@code conversation} table (Q&A pairs written
     * before the agent loop existed) and {@code agent_message} (everything written since).
     *
     * <p>这两者必须按时间合并，而不是「有新的就忽略旧的」——否则用户在一个老对话里发一句话，
     * 屏幕上之前的全部历史会突然消失。合并时按 created 排序，取最近的 limit 条。
     */
    List<Message> chatMessages(String project, String session, int limit) throws SQLException {
        int window = Math.max(1, limit);
        var legacy = new ArrayList<Timed>();
        var agent = new ArrayList<Timed>();
        synchronized (store) {
            var db = store.connection();
            try (var sql = db.prepareStatement("""
                    SELECT question,answer,created,model FROM conversation
                    WHERE project=? AND session_id=? AND model IS NOT NULL
                      AND created > DATEADD('DAY',-7,CURRENT_TIMESTAMP)
                    ORDER BY turn_id DESC LIMIT ?""")) {
                sql.setString(1, project);
                sql.setString(2, session);
                sql.setInt(3, window);
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        long at = stamp(rows.getTimestamp(3));
                        String question = Objects.toString(rows.getString(1), "");
                        String answer = Objects.toString(rows.getString(2), "");
                        String model = rows.getString(4);
                        // 这是倒序遍历（最新一轮在前），而且整段列表稍后会被翻转回正序，
                        // 所以这里先放回答再放问题，翻转之后才是「问在前、答在后」。
                        if (!answer.isBlank()) legacy.add(new Timed(at, "assistant", answer, model));
                        if (!question.isBlank()) legacy.add(new Timed(at, "user", question, model));
                    }
                }
            }
            try (var sql = db.prepareStatement("""
                    SELECT role,body,created FROM agent_message
                    WHERE project=? AND session_id=? AND role IN ('USER','ASSISTANT') AND body<>''
                    ORDER BY seq DESC LIMIT ?""")) {
                sql.setString(1, project);
                sql.setString(2, session);
                sql.setInt(3, window);
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        agent.add(new Timed(stamp(rows.getTimestamp(3)),
                            rows.getString(1).equals("USER") ? "user" : "assistant", rows.getString(2), null));
                    }
                }
            }
        }
        // 两个查询都是「取最近的 N 条」所以是倒序，各自翻转回正序再合并。
        // 同一轮问答的时间戳通常相同，稳定排序会保留翻转后的正确顺序。
        java.util.Collections.reverse(legacy);
        java.util.Collections.reverse(agent);
        var merged = new ArrayList<Timed>(legacy.size() + agent.size());
        merged.addAll(legacy);
        merged.addAll(agent);
        if (merged.isEmpty()) return List.of();
        merged.sort(Comparator.comparingLong(Timed::at));
        int from = Math.max(0, merged.size() - window);
        var out = new ArrayList<Message>(window);
        for (var item : merged.subList(from, merged.size()))
            out.add(new Message(item.role(), item.content(), item.model()));
        return List.copyOf(out);
    }

    private static long stamp(java.sql.Timestamp value) {
        return value == null ? 0L : value.getTime();
    }

    List<Message> messages(String project, String session) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT question,answer,model FROM conversation
                    WHERE project=? AND session_id=? AND model IS NOT NULL
                      AND created > DATEADD('DAY',-7,CURRENT_TIMESTAMP)
                    ORDER BY turn_id DESC LIMIT 50
                    """)) {
                sql.setString(1,project);
                sql.setString(2,session);
                var messages = new ArrayDeque<Message>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) {
                        messages.addFirst(new Message("assistant",rows.getString(2),rows.getString(3)));
                        messages.addFirst(new Message("user",rows.getString(1),rows.getString(3)));
                    }
                }
                return List.copyOf(messages);
            }
        }
    }

    List<String> documentSubjects(String project) throws SQLException {
        synchronized (store) {
            try (var sql = store.connection().prepareStatement("""
                    SELECT subject FROM revision r WHERE project=? AND kind='document'
                    AND version=(SELECT MAX(h.version) FROM revision h WHERE h.project=r.project AND h.subject=r.subject)
                    ORDER BY subject
                    """)) {
                sql.setString(1, project);
                var subjects = new ArrayList<String>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) subjects.add(rows.getString(1));
                }
                return subjects;
            }
        }
    }

    List<Fact> current(String project) throws SQLException {
        synchronized (store) {
            String query = """
                SELECT subject,version,body,origin,kind FROM revision r WHERE project=?
                AND version=(SELECT MAX(h.version) FROM revision h WHERE h.project=r.project AND h.subject=r.subject)
                ORDER BY CASE WHEN kind='user-confirmed' THEN 0 ELSE 1 END, subject
                """;
            try (var sql = store.connection().prepareStatement(query)) {
                sql.setString(1, project);
                return read(sql);
            }
        }
    }

    String context(String project, int budget) throws SQLException {
        return context(project,budget,true);
    }

    String context(String project, int budget, boolean includeTasks) throws SQLException {
        return render(current(project), budget, includeTasks);
    }

    /**
     * 待办视图：承诺类条目（未完成 / 进行中 / 已完成）。
     *
     * <p>任务本来就存在记忆里（subject 形如 {@code task/short/<uuid>}），所以「任务看板」不该是第三套存储，
     * 它只是这张表的一个视图。这样待办才能真正进到模型眼前——原来它只活在界面里。
     */
    List<Fact> commitments(String project) throws SQLException {
        return current(project).stream()
            .filter(fact -> fact.kind().startsWith("commitment-")
                || fact.kind().equals("task-checkpoint"))
            .toList();
    }

    /** 知识视图：除待办与学员偏好以外的条目。偏好另有专门的小节。 */
    List<Fact> knowledge(String project) throws SQLException {
        return current(project).stream()
            .filter(fact -> !fact.kind().startsWith("commitment-")
                && !fact.kind().equals("task-checkpoint")
                && !LearningLoop.KIND.equals(fact.kind()))
            .toList();
    }

    /**
     * 把一批事实渲染成提示词片段，超出预算就截断。
     *
     * <p>分块调用是刻意的：待办、偏好、项目知识各占独立预算，二十多条群消息待办不会再把
     * 项目知识挤出去——原来它们抢同一个 4000 字额度，谁在后面谁被丢。
     */
    static String render(List<Fact> facts, int budget, boolean includeTasks) {
        var result = new StringBuilder();
        for (var fact : facts) {
            if (!includeTasks && isTaskLike(fact.kind())) continue;
            String line = fact.display() + "\n";
            if (result.length() + line.length() <= budget) result.append(line);
        }
        return result.toString();
    }

    static boolean isTaskLike(String kind) {
        return kind.startsWith("commitment-") || kind.equals("task-checkpoint");
    }

    @FunctionalInterface
    interface Change { void apply() throws SQLException; }

    /**
     * 在一个独占事务里执行 {@code change}。
     *
     * <p>事务期间 {@code autoCommit} 由 owner 私有地翻转，而且整个期间独占 owner 的监视器——
     * 不会再出现「线程 A 开着事务、线程 B 的写入混进来被一起提交或被一起丢弃」。
     */
    void transaction(Change change) throws SQLException {
        try {
            store.transaction(change::apply);
        } catch (SQLException | RuntimeException failure) {
            throw failure;
        } catch (Exception other) {
            throw new SQLException(other.getMessage(), other);
        }
    }

    /**
     * 删掉一条记忆修订，以及同一项目里它的对话副本（dependent conversational copies，
     * 两者在同一个事务里删）。
     *
     * <p>对话行<b>永远按项目删</b>（{@code WHERE project=?}）。这里原来在 scope 以 {@code @}
     * 开头时退化成不带 WHERE 的 {@code DELETE FROM conversation}，于是
     * {@code lifetwin.ps1 persona forget <subject>}（scope 是 {@code @identity}）会一次清空
     * 所有项目的全部对话——那是不可恢复的全量数据丢失，而界面上看起来只是删了一条人设。
     *
     * <p>{@code @} 开头的 scope 是跨项目的全局 scope（{@code @identity} / {@code @profile} /
     * {@code @roles} …），本来就没有对应的对话行，所以直接不碰 {@code conversation}。
     */
    void forget(String project, String subject) throws SQLException {
        transaction(() -> {
            var db = store.connection();
            try (var revisions = db.prepareStatement("DELETE FROM revision WHERE project=? AND subject=?")) {
                revisions.setString(1, project);
                revisions.setString(2, subject);
                if (revisions.executeUpdate() == 0) throw new SQLException("Unknown subject");
            }
            if (project.startsWith("@")) return;
            try (var turns = db.prepareStatement("DELETE FROM conversation WHERE project=?")) {
                turns.setString(1, project);
                turns.executeUpdate();
            }
        });
    }

    public void close() throws SQLException {
        // 共享 owner 的生命周期归它的创建者；只有自己开的才关。
        if (ownsStore) store.close();
    }
}
