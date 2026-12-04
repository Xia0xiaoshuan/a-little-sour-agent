package life.spf.plugins.qq;

import life.spf.agent.ToolSpec;
import life.spf.ext.Credentials;
import life.spf.ext.Extension;
import life.spf.ext.ExtensionContext;
import life.spf.ext.Inbox;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * QQ 渠道插件：只读视图 {@code qq_recent}、{@code qq ...} 命令，以及工作台要的三条路由。
 *
 * <p>它读的收件箱是**内核的** {@link Inbox} 端口，不是自己开表：同一个外部 id 重复投递算不算两条、
 * 已处理的会不会又冒出来，这些判断归内核，渠道只负责「怎么收到」。
 *
 * <p>界面那三条路由（{@code /api/ext/qq/target|draft|reply}，同时认老路径 {@code /api/qq/...}）
 * 是第 4 步从内核 {@code Workbench} 搬过来的。它们原来只能长在核心里，因为只有内核拿着
 * {@link OneBotSender}；现在桥归插件，内核只把请求转进来——**前端一行都不用改**。
 */
public final class QQExtension implements Extension {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter WHEN =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final String JSON_TYPE = "application/json";
    /** 界面传过来的任务 id 前缀：一条 QQ 消息在本体那边是一个短任务。 */
    private static final String TASK_PREFIX = "task/short/msg-qq-";
    /** 只接这三种子路径；别的（例如以后加的 /api/ext/qq/xxx）还回 false，让内核自己答。 */
    private static final List<String> ACTIONS = List.of("target", "draft", "reply");

    /**
     * 起草的固定要求（从内核逐字搬来）。
     *
     * <p>三句都是踩过的坑：不编造双方身份和经历（模型爱替人设定关系）、
     * 不照抄示例里的事实或承诺（示例只借语气，不借内容）、对方调侃时别一本正经。
     */
    private static final String DRAFT_INSTRUCTION =
        "写一条简短自然的中文聊天回复，只给可直接发送的正文。对方调侃时可轻松回应，"
            + "不编造双方身份和经历，不照抄示例里的事实或承诺。";
    /** 后台学措辞用哪档模型：这是件低风险的小活，不值得抢对话那档模型。 */
    private static final String LEARNING_MODEL = "deepseek-v4-flash";

    private volatile ExtensionContext context;
    private volatile QQTools.Sender sender;
    private volatile QQBridge bridge;
    /** 后台起草线程；{@link #close()} 必须把它收回去。 */
    private volatile ScheduledExecutorService worker;
    /** 已经在跑的上下文里没模型（命令行进程）：只提示一次，之后不再白试。 */
    private volatile boolean noModel;

    private final Object storeLock = new Object();
    private MessageInbox store;

    @Override public String id() { return "qq"; }

    @Override public String name() { return "QQ"; }

    @Override public void start(ExtensionContext context) {
        this.context = context;
        registerRecentTool(context);

        String token = System.getenv("LIFETWIN_QQ_TOKEN");
        if (token == null || token.isBlank()) {
            // 没有 token 不是错误：qq_recent 与 qq 命令照常可用，缺的东西由命令自己给出排查指引。
            context.log(System.Logger.Level.INFO,
                "没读到 LIFETWIN_QQ_TOKEN：QQ 的回复工具与界面接口暂不挂载（qq listen 需要它，见 qq 命令的提示）。");
            return;
        }
        var oneBot = new OneBotSender(baseUrl(), token);
        wire(context, oneBot, oneBot);
        startLearningWorker();
    }

    /**
     * 把桥与发送器接上：注册回复工具，以及「学习回路」那五个步骤工具。
     *
     * <p>生产路径由 {@link #start(ExtensionContext)} 用环境变量调它；用例直接调它，
     * 免得为了跑一条路由判定就去改环境变量，或者真起一个 NapCat。
     *
     * <p>学习回路（workflows/qq-reply-loop.json）的每一步都挂在这里注册的工具上：
     * 树负责「轮到哪一步」，这些工具负责每一步真的动一下手。它们和路由共用同一套
     * 桥/发送器/草稿缓存，所以不存在「第二条发消息的路」。
     */
    void wire(ExtensionContext context, QQTools.Sender sender, QQBridge bridge) {
        this.context = context;
        this.sender = sender;
        this.bridge = bridge;
        new ReplyTools(sender).registerInto(context.registry());
        new QQLearningTools(this).registerInto(context.registry());
    }

    @Override public boolean command(String[] args) throws Exception {
        if (args == null || args.length < 2 || !"qq".equals(args[0])) return false;
        // 这里必须把**整条**命令交给 QQCommand，包括开头的 qq：它自己的分支按
        // args[1]=动词、args[2]=项目目录来取参数（qq listen <项目> <端口>），
        // 少一个开头元素会让每条分支都错位一格。README 与提示语里的用法也是这个形状。
        new QQCommand(context).run(args);
        return true;
    }

    @Override public boolean route(String path, String method, byte[] body, Extension.RouteReply reply)
            throws Exception {
        String action = action(path);
        if (action == null) return false;
        // 只接 POST：查询式的读法不是这三条接口的形状，交给内核自己答 405/404。
        if (!"POST".equalsIgnoreCase(method)) return false;
        try {
            var request = read(body);
            long messageId = messageId(text(request, "id"));
            switch (action) {
                case "target" -> target(reply, messageId);
                case "draft" -> draft(reply, messageId, text(request, "model"));
                default -> confirmAndSend(reply, request, messageId);
            }
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            // 这两种是「调用方该看懂」的失败（会话变了、找不到原消息、模型没给出草稿），
            // 按 400 回一句人能读的话；其它异常照旧往上抛给内核记日志。
            reply.send(400, JSON_TYPE, JSON.writeValueAsBytes(Map.of("error", message(invalid))));
        }
        return true;
    }

    @Override public void close() {
        stopWorker();
        synchronized (storeLock) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception alreadyBroken) {
                    // 关不掉也只是句柄，进程要退出了；这里没有能让用户动作的补救办法。
                }
                store = null;
            }
        }
    }

    /** 停掉后台起草线程：中断即可，线程是守护线程，允许它把手里那一次起草做完就退出。 */
    private void stopWorker() {
        var running = worker;
        if (running == null) return;
        worker = null;
        running.shutdownNow();
    }

    // ── 路由的三条接口 ────────────────────────────────────────────────────────────

    /** {@code /target}：这条消息原本来自哪场会话，顺带把已经起好的草稿带回去。 */
    private void target(Extension.RouteReply reply, long messageId) throws Exception {
        var destination = bridge().destination(messageId);
        String cached;
        synchronized (storeLock) {
            cached = store().cachedDraft(scope(), Long.toString(messageId));
        }
        reply.send(200, JSON_TYPE, JSON.writeValueAsBytes(Map.of(
            "id", destination.id(),
            "kind", destination.kind(),
            "draft", cached)));
    }

    /**
     * {@code /draft}：让模型替主人想一句。
     *
     * <p>界面按行读 JSON（NDJSON）解析，答一行 {@code {"draft":"…"}} 也就够了，
     * 所以这里不假装流式，直接把结果写完。
     */
    private void draft(Extension.RouteReply reply, long messageId, String model) throws Exception {
        var destination = bridge().destination(messageId);
        String draft = prepareDraft(Long.toString(messageId), peer(destination), model);
        byte[] line = JSON.writeValueAsBytes(Map.of("draft", draft));
        byte[] body = new byte[line.length + 1];
        System.arraycopy(line, 0, body, 0, line.length);
        body[line.length] = '\n';
        reply.send(200, JSON_TYPE, body);
    }

    /**
     * {@code /reply}：发出去，并把这句话记成这场会话的措辞示例。
     *
     * <p>发之前必须现场再问一次桥「这条消息原本来自哪场会话」：页面上的群号/QQ 号可能是几分钟前
     * 的（甚至是被改过的），而消息一旦发出去收不回来。对不上就拒发，让用户重新确认。
     */
    private void confirmAndSend(Extension.RouteReply reply, JsonNode request, long messageId) throws Exception {
        var destination = bridge().destination(messageId);
        if (!destination.kind().equals(text(request, "kind")) || !destination.id().equals(text(request, "target")))
            throw new IllegalArgumentException("原会话已变更，请重新确认");
        String text = text(request, "message");
        String tool = "group".equals(destination.kind()) ? "reply-group" : "reply-private";
        // 这条路由直接调工具、不经过 ActionLoop，所以要自己过一遍内核的门——否则同一个插件里
        // 还留着一条没门的出站路（{@code QQCommand} 那三处已经接上了）。
        String refusal = context().guard().refuse(tool, destination.id() + "|" + text);
        if (refusal != null) throw new IllegalStateException("内核风险门否决了这条消息：" + refusal);
        String receipt = new QQTools(sender()).registry().get(tool).run(destination.id() + "|" + text);

        String learningNote;
        try {
            String approved = text.strip();
            synchronized (storeLock) {
                store().example(scope(), peer(destination), approved.substring(0, Math.min(4000, approved.length())));
            }
            learningNote = "；已记住本会话的回复示例";
        } catch (Exception notStored) {
            // 示例只是「学措辞」的素材，存不下不该把已发出去的消息说成失败。
            learningNote = "；示例未保存";
        }
        reply.send(200, JSON_TYPE, JSON.writeValueAsBytes(Map.of("receipt", receipt, "learningNote", learningNote)));
    }

    // ── 起草与后台学习 ───────────────────────────────────────────────────────────

    /**
     * 起草一句可以直接发出去的回复。命中库里的草稿就直接用，不再问模型。
     *
     * <p>整个方法串行执行：起草要读措辞样例、写草稿，两条并发起草会互相串样例；
     * 内核里这段原本也是 {@code synchronized} 的。
     */
    synchronized String prepareDraft(String id, String peer, String model) throws Exception {
        synchronized (storeLock) {
            var store = store();
            String cached = store.cachedDraft(scope(), id);
            if (!cached.isEmpty()) return cached;
            var rows = store.projectQQ(scope(), false, id);
            if (rows.isEmpty()) throw new IllegalArgumentException("未找到原消息");
            String history = store.recentStyle(scope(), peer);
            if (history.isEmpty() && peer.startsWith("private:")) {
                // 本地还没有这一路的措辞样例：问一次真桥的私聊历史再重新读。
                // （内核那版的条件写反了——只在历史**非空**时才去补，等于永远补不上。）
                try {
                    store.rememberHistory(scope(), peer, bridge().privateHistory(peer.substring("private:".length())));
                    history = store.recentStyle(scope(), peer);
                } catch (Exception unavailable) {
                    context().warn("QQ 近期历史暂不可用，用本地已有示例起草：" + describe(unavailable));
                }
            }
            String example = store.example(scope(), peer, null) + "\n" + history;
            String input = JSON.writeValueAsString(Map.of(
                "对方发来的话", rows.getFirst().body(),
                "同一会话已确认的措辞示例", example));
            var context = context();
            String draft = context.compose(model, input, DRAFT_INSTRUCTION + context.personaVoice());
            if (draft == null || draft.isBlank() || draft.length() > 4000)
                throw new IllegalStateException("模型未返回可用草稿");
            Credentials.check(draft);
            store.storeDraft(scope(), id, draft);
            return draft;
        }
    }

    /** 起后台起草线程：守护线程、5 秒后首跑、之后每 60 秒一次。 */
    void startLearningWorker() {
        stopWorker();
        var scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "qq-reply-learning");
            // 守护线程：起草只是锦上添花，不能因为它在等模型就把用户退出进程也拖住。
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::learnInBackground, 5, 60, TimeUnit.SECONDS);
        worker = scheduler;
    }

    /**
     * 后台学措辞：私聊里还没起草的消息，替主人先想一句放着。
     *
     * <p>失败一律只记日志、下次再来，绝不打扰对话——它在后台跑，用户不知道也不必知道。
     * 群聊不自动起草：一群人看着，语气和人选都不一样，让用户在界面上决定。
     */
    void learnInBackground() {
        var kernel = this.context;
        if (kernel == null || noModel) return;
        try {
            List<String> pending;
            synchronized (storeLock) {
                pending = store().needsReplyDraft(scope());
            }
            for (String id : pending) {
                try {
                    var destination = bridge().destination(Long.parseLong(id));
                    if (!"private".equals(destination.kind())) continue;
                    prepareDraft(id, peer(destination), LEARNING_MODEL);
                } catch (UnsupportedOperationException commandLine) {
                    // 命令行进程没有模型（ExtensionContext.compose 抛的就是它）：整条学习线程停手。
                    noModel = true;
                    kernel.log(System.Logger.Level.INFO,
                        "当前进程没有可用模型，QQ 自动起草跳过（qq listen 照常收消息，草稿在工作台里点）。");
                    return;
                } catch (Exception failure) {
                    kernel.warn("QQ 草稿未生成，下次检查时重试：" + describe(failure));
                }
            }
        } catch (Exception failure) {
            kernel.warn("QQ 学习任务检查失败：" + describe(failure));
        }
    }

    // ── 只读工具（行为不变） ───────────────────────────────────────────────────

    private void registerRecentTool(ExtensionContext context) {
        context.registry()
            .add(ToolSpec.of("qq_recent")
                .description("读本地收件箱里最近的 QQ 消息（不联网、不发消息）。"
                    + "用来回顾「刚才群里/私聊里说了什么」。要回复请让用户自己决定，本工具不发消息。")
                .parameters(ToolSpec.objectSchema(List.of(
                    ToolSpec.Param.optional("limit", "integer", "最多几条，默认 10，上限 30"),
                    ToolSpec.Param.optional("private_only", "boolean",
                        "只看私聊，默认 false（私聊和群聊都看）"))))
                .risk(ToolSpec.Risk.AUTO)
                .maxResultChars(8_000)
                .handler(arguments -> recentMessages(context, arguments))
                .build());
    }

    private String recentMessages(ExtensionContext context, String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        int limit = Math.min(30, Math.max(1, args.path("limit").asInt(10)));
        boolean privateOnly = args.path("private_only").asBoolean(false);

        var stored = context.inbox().pending("qq", limit * 4);
        var picked = new ArrayList<Inbox.Inbound>();
        for (var item : stored) {
            var message = item.message();
            if (privateOnly && message.kind() != Inbox.Kind.PRIVATE) continue;
            picked.add(message);
            if (picked.size() >= limit) break;
        }
        if (picked.isEmpty())
            return "本地收件箱里还没有 QQ 消息记录。"
                + "先让监听跑起来收一轮：.\\lifetwin.ps1 qq listen（需要 NapCat 在跑、小号已登录），"
                + "收到消息后再看这里。";
        var out = new StringBuilder("最近 ").append(picked.size()).append(" 条 QQ 消息：\n");
        for (var item : picked) {
            out.append("  ").append(WHEN.format(item.received()))
               .append("  ").append(item.kind() == Inbox.Kind.GROUP ? "[群]" : "[私聊]")
               .append(' ').append(item.sender()).append("：")
               .append(oneLine(item.body())).append('\n');
        }
        out.append("（只读本地记录；要用 QQ 回复别人请走 QQ 页面，本工具不发消息。）");
        return out.toString();
    }

    private static String oneLine(String body) {
        if (body == null) return "";
        String flat = body.replace('\n', ' ').replace('\r', ' ').strip();
        return flat.length() <= 80 ? flat : flat.substring(0, 80) + "…";
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────────

    /**
     * 从路由路径里取出子动作。同时认新前缀 {@code /api/ext/qq/}（内核转发用）和
     * 老前缀 {@code /api/qq/}（前端与脚本里已经写死的），这样搬迁对两边都是透明的。
     */
    private String action(String path) {
        if (path == null) return null;
        for (String prefix : new String[] {"/api/ext/" + id() + "/", "/api/" + id() + "/"}) {
            if (!path.startsWith(prefix)) continue;
            String rest = path.substring(prefix.length());
            return ACTIONS.contains(rest) ? rest : null;
        }
        return null;
    }

    /** 界面传的是本体的任务 id（{@code task/short/msg-qq-<消息编号>}），这里取出消息编号。 */
    private static long messageId(String taskId) {
        if (taskId == null || !taskId.startsWith(TASK_PREFIX))
            throw new IllegalArgumentException("当前项目中找不到该 QQ 任务");
        try {
            long messageId = Long.parseLong(taskId.substring(TASK_PREFIX.length()).strip());
            if (messageId <= 0) throw new NumberFormatException();
            return messageId;
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("当前项目中找不到该 QQ 任务");
        }
    }

    private static JsonNode read(byte[] body) {
        if (body == null || body.length == 0) return JSON.createObjectNode();
        try {
            var node = JSON.readTree(new String(body, StandardCharsets.UTF_8));
            return node == null || !node.isObject() ? JSON.createObjectNode() : node;
        } catch (RuntimeException malformed) {
            // 请求体不是 JSON 是调用方的错，按 400 说清楚；别让它变成内核日志里的一条 500。
            throw new IllegalArgumentException("请求体不是合法的 JSON");
        }
    }

    private static String text(JsonNode args, String name) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? "" : node.asText("");
    }

    private static String message(Throwable failure) {
        String text = failure.getMessage();
        return text == null || text.isBlank() ? failure.getClass().getSimpleName() : text;
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : " " + message.replace('\n', ' '));
    }

    private static String peer(OneBotSender.Destination destination) {
        return destination.kind() + ":" + destination.id();
    }

    /** 这场会话的措辞示例键（{@code private:号码} / {@code group:群号}）。学习回路也要用同一个键。 */
    static String peerOf(OneBotSender.Destination destination) {
        return peer(destination);
    }

    /** 上下文拿到的数据目录是**插件自己的**（{@code .lifetwin/qq}）；存储 owner 由上下文直接给（{@link ExtensionContext#database()}）。 */
    private static Path sharedDataRoot(ExtensionContext context) {
        var own = context.dataDirectory();
        var parent = own.getParent();
        return parent == null ? own : parent;
    }

    /** NapCat/OneBot 的 HTTP 地址：默认本地 3000 端口，可用环境变量改。 */
    private static String baseUrl() {
        return "http://127.0.0.1:" + System.getenv().getOrDefault("LIFETWIN_QQ_API_PORT", "3000");
    }

    /** 学习回路的步骤工具与路由共用同一份上下文、桥、发送器和表——不另起一条路。 */
    ExtensionContext context() {
        var context = this.context;
        if (context == null) throw new IllegalStateException("QQ 插件还没启动");
        return context;
    }

    String scope() {
        return context().scope();
    }

    QQTools.Sender sender() {
        var sender = this.sender;
        if (sender == null)
            throw new IllegalStateException("QQ 未连接：没读到 LIFETWIN_QQ_TOKEN，先让 qq listen 跑起来再回复。");
        return sender;
    }

    QQBridge bridge() {
        var bridge = this.bridge;
        if (bridge == null)
            throw new IllegalStateException("QQ 未连接：没读到 LIFETWIN_QQ_TOKEN，先让 qq listen 跑起来再查会话。");
        return bridge;
    }

    /**
     * QQ 自己的那几张表（草稿、措辞样例、聊天历史、发送回执）。
     *
     * <p>连接来自内核交出的存储 owner：插件不再自己开第二条连接到同一个 H2 文件。
     * 收件表也不在这里——它归内核的 {@code Inbox} 端口。
     */
    MessageInbox store() throws Exception {
        if (store == null) store = new MessageInbox(context().database());
        return store;
    }
}
