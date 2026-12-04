package life.spf.plugins.qq;

import life.spf.ext.Facts;
import life.spf.ext.Inbox;

import java.util.*;

/**
 * Ties the message pieces into one loop: poll a channel, triage each new message against the user's
 * memory, then act on the verdict. RELEVANT messages become tasks and are marked handled; NOISE is
 * auto-ignored so muted-group chatter never piles up; MAYBE is left pending for the user to glance
 * at. This is the read→understand→record half of the QQ loop; replying (a write action) is proposed
 * separately through {@link life.spf.ActionLoop} so it stays under risk/mastery gating.
 *
 * <p>Deterministic and model-free. A connector supplies messages via {@link MessageInbox.Source}.
 *
 * <p>收件走内核的 {@link Inbox} 端口，不再走插件自己的表：原来这里三步三提交
 * （写收件行 → 写待办 → 标处理完），中间崩溃就会留下「消息收下了、待办没有」或者反过来的半状态。
 * 现在 {@link Inbox#acceptAnd} 把「收下这条」和「由它派生的待办 + 新状态」放进同一个事务，
 * 于是这两种半状态在结构上不可能出现。
 */
public final class MessageWorkflow {
    public record Triaged(MessageInbox.Stored message, MessageTriage.Verdict verdict, String taskSubject) {}
    public record Digest(int ingested, int relevant, int maybe, int noise, List<Triaged> items) {}

    private final Inbox inbox;
    private final MessageTriage triage;
    private final Facts facts;
    private final String scope;

    /**
     * @param facts 记忆端口：相关消息要变成一条待办，就得写进同一份记忆
     * @param scope 项目作用域，由本体给出
     * @param inbox 收件端口（内核实现）：去重、状态流转、事务边界都在那边，插件只负责把消息喂进来
     */
    public MessageWorkflow(Facts facts, String scope, Inbox inbox) {
        this.inbox = inbox;
        this.facts = facts;
        this.scope = scope;
        this.triage = new MessageTriage(facts, scope);
    }

    /**
     * Poll and triage one channel. RELEVANT → record a task + mark handled; NOISE → ignore;
     * MAYBE → leave pending. Returns a digest describing what was decided for each new message.
     */
    public Digest process(String channel, MessageInbox.Source source) throws Exception {
        var polled = source.poll();
        if (polled == null) return new Digest(0, 0, 0, 0, List.of());
        int relevant = 0, maybe = 0, noise = 0;
        var items = new ArrayList<Triaged>();
        for (var incoming : polled) {
            if (incoming == null || incoming.id() == null || incoming.id().isBlank() || incoming.id().length() > 200)
                throw new IllegalArgumentException("Each message needs a 1..200 char id");
            if (incoming.body() == null) throw new IllegalArgumentException("Message body is required");
            // 一条消息 = 一个事务：收件行、派生的待办、状态流转要么一起落地，要么一起没有。
            var item = new Triaged[1];
            boolean fresh = inbox.acceptAnd(asInbound(channel, incoming), accepted -> {
                var message = asStored(accepted.message());
                var verdict = triage.assess(message);
                String taskSubject = null;
                Inbox.Status next = null;
                switch (verdict.relevance()) {
                    case RELEVANT -> {
                        taskSubject = recordTask(scope, channel, message, verdict);
                        // 只有真的给它建了任务才算处理完；群里的普通消息留着让用户自己。
                        if (taskSubject != null) next = Inbox.Status.HANDLED;
                    }
                    case NOISE -> next = Inbox.Status.IGNORED;
                    case MAYBE -> { /* left pending for the user */ }
                }
                item[0] = new Triaged(message, verdict, taskSubject);
                return next;
            });
            if (!fresh) continue;   // 重复投递：幂等，派生没有执行
            var decided = item[0];
            switch (decided.verdict().relevance()) {
                case RELEVANT -> relevant++;
                case NOISE -> noise++;
                case MAYBE -> maybe++;
            }
            items.add(decided);
        }
        return new Digest(items.size(), relevant, maybe, noise, items);
    }

    /**
     * Record a relevant message as a short-term task so it shows up alongside other to-dos.
     *
     * <p>只有「真的在找你」的消息才进任务池：私聊，或者群里直接 @ 你。
     * 群里与你记忆相印证的普通消息只标成待你确认（MAYBE），不自动变成任务——
     * 否则宿舍群一句「12516齐了」也能在你的任务池里占一行。
     */
    private String recordTask(String scope, String channel, MessageInbox.Stored message,
                              MessageTriage.Verdict verdict) throws Exception {
        if (!worthATask(message)) return null;
        String subject = "task/short/msg-" + channel + "-" + message.id();
        String who = message.sender() == null || message.sender().isBlank() ? channel : message.sender();
        String title = "回应 " + who + ": " + oneLine(message.body());
        // origin 记成 message:<渠道>：这类任务不能再反过来当「印证新消息」的证据。
        facts.remember(subject, title, "commitment-open", "message:" + channel);
        return subject;
    }

    /** 插件侧的消息形状 → 收件端口的形状。 */
    private static Inbox.Inbound asInbound(String channel, MessageInbox.Inbound incoming) {
        return new Inbox.Inbound(channel, incoming.id(), incoming.sender(), incoming.body(), incoming.at(),
            incoming.kind() == MessageInbox.Kind.GROUP ? Inbox.Kind.GROUP : Inbox.Kind.PRIVATE,
            incoming.dnd(), mention(incoming.mention()));
    }

    /** 端口交回的已存来件 → 插件侧惯用的形状（判定与摘要接口保持原样）。 */
    private static MessageInbox.Stored asStored(Inbox.Inbound accepted) {
        return new MessageInbox.Stored(accepted.channel(), accepted.externalId(), accepted.sender(),
            accepted.body(), accepted.received(), "pending",
            accepted.kind() == Inbox.Kind.GROUP ? MessageInbox.Kind.GROUP : MessageInbox.Kind.PRIVATE,
            accepted.doNotDisturb(), mention(accepted.mention()));
    }

    private static MessageInbox.Mention mention(Inbox.Mention value) {
        if (value == null) return MessageInbox.Mention.NONE;
        return switch (value) {
            case DIRECT -> MessageInbox.Mention.DIRECT;
            case ALL -> MessageInbox.Mention.ALL;
            case NONE -> MessageInbox.Mention.NONE;
        };
    }

    private static Inbox.Mention mention(MessageInbox.Mention value) {
        if (value == null) return Inbox.Mention.NONE;
        return switch (value) {
            case DIRECT -> Inbox.Mention.DIRECT;
            case ALL -> Inbox.Mention.ALL;
            case NONE -> Inbox.Mention.NONE;
        };
    }

    /**
     * 这条消息配不配在你的任务池里占一行。
     *
     * <p>只有两种算数：私聊，或者群里直接 @ 你。其余一律不进任务池——
     * 宿舍群一句「12516齐了」跟你要做的事没有关系，把它塞进待办只会把真正的待办埋掉。
     */
    static boolean worthATask(MessageInbox.Stored message) {
        return message.kind() == MessageInbox.Kind.PRIVATE
            || message.mention() == MessageInbox.Mention.DIRECT;
    }

    private static String oneLine(String body) {
        String flat = body.replace("\r", " ").replace("\n", " ").strip();
        return flat.length() > 120 ? flat.substring(0, 120) + "…" : flat;
    }
}
