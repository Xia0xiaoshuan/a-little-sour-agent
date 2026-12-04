package life.spf;

import life.spf.ext.Inbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * I2 的回归：一条收件行、一个事务、一次派生。
 *
 * <p>改造前渠道侧是三步三提交（写收件行 → 写待办 → 标处理完），三步之间崩溃就会留下两种半状态：
 * 「消息收下了、待办没有」和「消息标了已处理、待办没建」。两种事后都无法判断该重试哪一步——
 * 前者会漏掉待办，后者会让同一件事做两遍。
 *
 * <p>现在 {@link Inbox#acceptAnd} 把「收下这条」和「由它派生的待办 + 新状态」放进同一个事务，
 * 于是这两种半状态在结构上不可能出现。下面第一条用例用一个故意抛异常的派生模拟「写到一半被杀」，
 * 然后**重新打开库**——不是在同一进程里检查内存状态，而是像真崩溃之后那样从磁盘读回来。
 */
class InboxAtomicityTest {
    @TempDir Path root;

    private static Inbox.Inbound fromQQ(String externalId, String body) {
        return new Inbox.Inbound("qq", externalId, "friendA", body,
            Instant.parse("2026-11-28T09:00:00Z"), Inbox.Kind.PRIVATE, false, Inbox.Mention.DIRECT);
    }

    @Test void 派生失败时收件行一起回滚_重开之后没有半状态() throws Exception {
        Path data = root.resolve("db");
        String scope = "scope-atomic";

        try (var store = Store.open(data); var memory = new Memory(store)) {
            var inbox = new CoreInbox(store);
            var thrown = assertThrows(IllegalStateException.class, () -> inbox.acceptAnd(fromQQ("1", "周五前把方案发我"),
                accepted -> {
                    // 派生：给它建一条待办（写的是同一个存储 owner）
                    memory.append(scope, "task/short/msg-qq-1", 0,
                        "回应 friendA: " + accepted.message().body(), "message:qq", "commitment-open");
                    // 然后进程在这里没了（模拟 accept 与派生之间被杀）
                    throw new IllegalStateException("模拟崩溃");
                }));
            assertTrue(thrown.getMessage().contains("模拟崩溃"), thrown.getMessage());
        }

        // 重新打开库：崩溃之后看到的东西必须要么全有、要么全没有。
        try (var store = Store.open(data); var memory = new Memory(store)) {
            var inbox = new CoreInbox(store);
            assertTrue(inbox.pending("qq", 10).isEmpty(),
                "不该留下「收下了但没派生」的收件行");
            assertTrue(memory.current(scope).isEmpty(),
                "也不该留下「派生了但没收下」的半截待办");

            // 同一份投递在重试时必须被当成新的一条，并且能完整走完。
            var derived = new AtomicInteger();
            boolean fresh = inbox.acceptAnd(fromQQ("1", "周五前把方案发我"), accepted -> {
                memory.append(scope, "task/short/msg-qq-1", 0,
                    "回应 friendA: " + accepted.message().body(), "message:qq", "commitment-open");
                derived.incrementAndGet();
                return Inbox.Status.HANDLED;
            });
            assertTrue(fresh, "回滚之后的重新投递就是一条新消息");
            assertEquals(1, derived.get());
            assertTrue(inbox.pending("qq", 10).isEmpty(), "派生里给出的新状态要和收件同一个事务落地");
            assertEquals(1, memory.current(scope).size(), "待办跟着收件行一起落地了");
        }
    }

    @Test void 派生成功时收件行与待办一起落地并且重复投递只派生一次() throws Exception {
        Path data = root.resolve("db2");
        String scope = "scope-once";
        try (var store = Store.open(data); var memory = new Memory(store)) {
            var inbox = new CoreInbox(store);
            var derived = new AtomicInteger();
            Inbox.Derived derive = accepted -> {
                memory.append(scope, "task/short/msg-qq-7", 0,
                    "回应 friendA: " + accepted.message().body(), "message:qq", "commitment-open");
                derived.incrementAndGet();
                return Inbox.Status.HANDLED;
            };
            assertTrue(inbox.acceptAnd(fromQQ("7", "在吗"), derive));
            // 同一条消息再投一次：收件行已经在了，派生**不该**再跑一遍。
            assertFalse(inbox.acceptAnd(fromQQ("7", "在吗"), derive));
            assertEquals(1, derived.get(), "重复投递不许产生第二次派生");
            assertEquals(1, memory.current(scope).size());
            // 标成 handled 之后就不在待处理里了（收件行本身还在，作为记录）。
            assertTrue(inbox.pending("qq", 10).isEmpty());
        }
    }
}
