package life.spf.ext;

import java.time.Instant;
import java.util.List;

/**
 * 渠道无关的收件端口。
 *
 * <p>为什么这个归内核，而不是各渠道自己写一份：**幂等、去重、状态流转是跨渠道的正确性问题**。
 * 同一个外部 id 被重复投递算不算两条？已处理的消息重启后会不会又冒出来？
 * 这些问题在每个插件里各写一遍，等于每个渠道各错一遍。
 *
 * <p>分工：插件负责「怎么收到」（协议、鉴权、长连接、重连），内核负责「收到之后算不算一条、存在哪、怎么流转」。
 *
 * <p>**`inbound_message` 这张表只有内核一个 writer**：渠道插件拿到的是这个端口，
 * 不是连接，也不是建表语句。
 */
public interface Inbox {

    /** 消息来自哪种会话。私聊和群聊的处理规则不同，所以要在端口层面就区分。 */
    enum Kind { PRIVATE, GROUP }

    /** 是否点名了用户。群里的普通闲聊和「@你」必须分开。 */
    enum Mention { NONE, ALL, DIRECT }

    /** 一条来件在生命周期里的位置。 */
    enum Status { PENDING, HANDLED, IGNORED }

    /**
     * 一条来件。
     *
     * @param externalId 渠道侧的消息 id；同一个 id 重复投递必须幂等
     */
    record Inbound(String channel, String externalId, String sender, String body,
                   Instant received, Kind kind, boolean doNotDisturb, Mention mention) { }

    /** 一条已存的来件，带它在库里的状态。 */
    record Stored(Inbound message, Status status) { }

    /**
     * 收下一条来件。
     *
     * @return true 表示这次新建了一条；false 表示同一个 externalId 已经存在（重复投递）
     */
    boolean accept(Inbound message) throws Exception;

    /** 把一条来件标成已处理 / 已忽略。渠道在决定「要不要建任务」之后调用。 */
    void mark(String channel, String externalId, Status status) throws Exception;

    /** 还没处理完的来件，按时间顺序。 */
    List<Stored> pending(String channel, int limit) throws Exception;

    /**
     * 「收下这条」与「由它派生的东西」在**同一个事务**里完成。
     *
     * <p>为什么必须有这一条：原来渠道侧是「先写收件行（一次提交）→ 再写待办（另一次提交）→ 再标处理完
     * （第三次提交）」，三步之间崩溃就会留下「消息收下了、待办没有」或者反过来的半状态，
     * 而且事后无法判断该重试哪一步。现在派生回调在收件行的事务里跑：
     * 回调抛异常 → 收件行一起回滚，库里不会留下半条状态。
     *
     * <p>回调里可以写「由这条消息派生的东西」（例如一条待办），
     * 返回值则是这条来件的新状态（{@code null} = 保持待处理）。
     *
     * @return true 表示这条是新建的（派生已经执行）；false 表示重复投递（派生**没有**执行）
     */
    boolean acceptAnd(Inbound message, Derived derive) throws Exception;

    /** 派生：写出来件引出的东西，并给出这条来件的新状态。 */
    @FunctionalInterface
    interface Derived {
        Status derive(Stored accepted) throws Exception;
    }
}
