package life.spf.plugins.qq;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * QQ 插件只剩自己那几张表。
 *
 * <p>收件表（{@code inbound_message}）的归属搬走了：内核的 {@code Inbox} 端口是它唯一的 writer，
 * 插件既不再建它、也不再往里写。这个用例固定两件事：
 * <ol>
 *   <li>插件自己的表（草稿缓存、措辞样例）照旧读写；</li>
 *   <li>插件**只读**内核写下的收件行，而且读的是同一条连接、同一个 owner。</li>
 * </ol>
 */
class MessageInboxTest {
    @TempDir Path root;

    private static final String SCOPE = "scope-msg-inbox";

    /** 内核收下一条 QQ 私聊消息，并给它派生一条待办（插件投影要靠这两张表连起来）。 */
    private static long acceptWithTask(life.spf.ext.Store store, String msgId, String body) throws Exception {
        var inbox = new life.spf.CoreInbox(store);
        inbox.accept(new life.spf.ext.Inbox.Inbound("qq", msgId, "friendA", body,
            Instant.parse("2026-11-28T09:00:00Z"), life.spf.ext.Inbox.Kind.PRIVATE, false,
            life.spf.ext.Inbox.Mention.DIRECT));
        synchronized (store) {
            // 待办（revision）由本体写；这里模拟「内核已经写好了派生」，插件只负责读。
            try (var ins = store.connection().prepareStatement(
                    "INSERT INTO revision(project,subject,version,body,origin,kind) VALUES(?,?,1,?,'message:qq','commitment-open')")) {
                ins.setString(1, SCOPE);
                ins.setString(2, "task/short/msg-qq-" + msgId);
                ins.setString(3, "回应 friendA: " + body);
                ins.executeUpdate();
            }
        }
        return Long.parseLong(msgId);
    }

    @Test void 插件只读内核的收件行并维护自己的草稿与示例() throws Exception {
        Path data = root.resolve("db");
        try (var store = life.spf.Store.open(data)) {
            acceptWithTask(store, "7", "周五前把方案发我");
            var qq = new MessageInbox(store);

            // 投影：内核收下的原文能读回来（插件不写这张表，但读得到）。
            var rows = qq.projectQQ(SCOPE, false, "7");
            assertEquals(1, rows.size(), rows.toString());
            assertEquals("周五前把方案发我", rows.getFirst().body());

            // 自己的表照旧：草稿缓存与措辞样例。
            assertTrue(qq.cachedDraft(SCOPE, "7").isEmpty(), "还没有草稿");
            qq.storeDraft(SCOPE, "7", "好的，周五前发你");
            assertEquals("好的，周五前发你", qq.cachedDraft(SCOPE, "7"));
            qq.example(SCOPE, "private:7", "收到，我周五交");
            assertEquals("收到，我周五交", qq.example(SCOPE, "private:7", null));

            // 收件行还是只有内核写的那一条：插件全程没有插过任何一行。
            synchronized (store) {
                try (var sql = store.connection().prepareStatement(
                        "SELECT COUNT(*) FROM inbound_message WHERE channel='qq'");
                     var rows2 = sql.executeQuery()) {
                    rows2.next();
                    assertEquals(1, rows2.getInt(1), "插件不许再往收件表里写");
                }
            }
        }
    }

    @Test void 同一条消息重复收下不会变成两条() throws Exception {
        Path data = root.resolve("db2");
        try (var store = life.spf.Store.open(data)) {
            var inbox = new life.spf.CoreInbox(store);
            var message = new life.spf.ext.Inbox.Inbound("qq", "42", "friendB", "在吗",
                Instant.parse("2026-11-28T09:05:00Z"), life.spf.ext.Inbox.Kind.PRIVATE, false,
                life.spf.ext.Inbox.Mention.DIRECT);
            assertTrue(inbox.accept(message), "第一次是新收下的");
            assertFalse(inbox.accept(message), "第二次是重复投递，不算新建");
            assertEquals(1, inbox.pending("qq", 10).size());
        }
    }
}
