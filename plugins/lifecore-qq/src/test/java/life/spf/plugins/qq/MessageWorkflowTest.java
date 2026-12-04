package life.spf.plugins.qq;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MessageWorkflowTest {
    @TempDir Path root;

    @Test void triagesAChannelIntoTasksNoiseAndThingsToGlanceAt() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        // 收件表现在只有内核一个 writer：插件拿到的是收件端口，不再是自己的表。
        try (var store = life.spf.Store.open(Files.createDirectories(data))) {
            var inbox = new life.spf.CoreInbox(store);
            // 插件侧不再有 LifeTwinRuntime：记忆走 Facts 端口，作用域由上下文给出。
            var ctx = new TestContext(data, project);
            var facts = ctx.facts();
            String scope = ctx.scope();
            facts.seed("task/plan", "active: 周五前交 tideline 方案", "task-checkpoint", "local user");

            var workflow = new MessageWorkflow(facts, scope, inbox);
            MessageInbox.Source qq = () -> List.of(
                // private → relevant → task
                new MessageInbox.Inbound("m1", "导师", "记得周一来办公室", Instant.parse("2026-11-28T08:00:00Z"),
                    MessageInbox.Kind.PRIVATE, false, MessageInbox.Mention.DIRECT),
                // muted group @everyone echoing a memory term → relevant → task
                new MessageInbox.Inbound("m2", "项目群", "各位把 tideline 方案发群里", Instant.parse("2026-11-28T08:01:00Z"),
                    MessageInbox.Kind.GROUP, true, MessageInbox.Mention.ALL),
                // muted group @everyone, unrelated → noise → ignored
                new MessageInbox.Inbound("m3", "班级群", "今晚食堂活动", Instant.parse("2026-11-28T08:02:00Z"),
                    MessageInbox.Kind.GROUP, true, MessageInbox.Mention.ALL),
                // live group @everyone, unrelated → maybe → left pending
                new MessageInbox.Inbound("m4", "通知群", "明天停电", Instant.parse("2026-11-28T08:03:00Z"),
                    MessageInbox.Kind.GROUP, false, MessageInbox.Mention.ALL));

            var digest = workflow.process("qq", qq);
            assertEquals(4, digest.ingested());
            assertEquals(2, digest.relevant());
            assertEquals(1, digest.noise());
            assertEquals(1, digest.maybe());

            // 只有「真的在找你」的才进任务池：私聊、或群里直接 @ 你。
            // m2 虽然因为和记忆相印证被判定为 RELEVANT，但那只是「值得看一眼」，
            // 不该在你的待办里占一行——否则宿舍群一句「齐了」也能堆成任务。
            var pending = inbox.pending("qq", 50).stream().map(s -> s.message().externalId()).toList();
            assertEquals(List.of("m2", "m4"), pending,
                "没点你名的群消息留在待确认里，由你自己决定要不要理");

            // 待办写在记忆里：原本查的是内核 Memory 的当前事实，现在查同一个 Facts 端口的当前快照。
            long tasks = facts.current().stream()
                .filter(f -> f.kind().equals("commitment-open") && f.subject().startsWith("task/short/msg-"))
                .count();
            assertEquals(1, tasks, "只有私聊那条生成了待办");

            // Re-processing the same source is idempotent (dedup in inbox): nothing new.
            var again = workflow.process("qq", qq);
            assertEquals(0, again.ingested());
        }
    }
}
