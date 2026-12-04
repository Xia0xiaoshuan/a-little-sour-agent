package life.spf.plugins.qq;

import java.nio.file.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MessageTriageTest {
    @TempDir Path root;

    private MessageInbox.Stored msg(String body, MessageInbox.Kind kind, boolean dnd, MessageInbox.Mention mention) {
        return new MessageInbox.Stored("qq", "id", "sender", body, Instant.now(), "pending", kind, dnd, mention);
    }

    @Test void memoryCorroborationSurfacesRelevantMessagesEvenInMutedGroups() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        // 插件拿不到内核的 Memory，也不再自己打开运行时：判定只看 Facts 端口里的事实，作用域由上下文给出。
        var ctx = new TestContext(data, project);
        var facts = ctx.facts();
        String scope = ctx.scope();
        // The user has an open task about a "方案" (proposal) for project "tideline".
        facts.seed("task/plan", "active: 周五前交 tideline 方案初稿", "task-checkpoint", "local user");

        var triage = new MessageTriage(facts, scope);

        // Muted group, @everyone, but it echoes the user's own task → RELEVANT.
        var hit = triage.assess(msg("各位周五前把 tideline 方案发群里", MessageInbox.Kind.GROUP, true, MessageInbox.Mention.ALL));
        assertEquals(MessageTriage.Relevance.RELEVANT, hit.relevance());
        assertTrue(hit.matchedMemory().contains("tideline"), hit.matchedMemory().toString());
        assertTrue(hit.reason().contains("印证"));

        // Muted group, @everyone, unrelated content → NOISE.
        var noise = triage.assess(msg("今晚食堂有活动欢迎参加", MessageInbox.Kind.GROUP, true, MessageInbox.Mention.ALL));
        assertEquals(MessageTriage.Relevance.NOISE, noise.relevance());
        assertTrue(noise.matchedMemory().isEmpty());

        // Non-muted group @everyone, unrelated → MAYBE (worth a glance).
        var maybe = triage.assess(msg("通知:明天停电", MessageInbox.Kind.GROUP, false, MessageInbox.Mention.ALL));
        assertEquals(MessageTriage.Relevance.MAYBE, maybe.relevance());

        // Direct @ in a muted group → always RELEVANT.
        var direct = triage.assess(msg("@你 这个你看下", MessageInbox.Kind.GROUP, true, MessageInbox.Mention.DIRECT));
        assertEquals(MessageTriage.Relevance.RELEVANT, direct.relevance());

        // Private message → always RELEVANT.
        var priv = triage.assess(msg("在吗", MessageInbox.Kind.PRIVATE, false, MessageInbox.Mention.DIRECT));
        assertEquals(MessageTriage.Relevance.RELEVANT, priv.relevance());

        // Plain muted group chatter with no mention → NOISE.
        var chatter = triage.assess(msg("哈哈哈哈", MessageInbox.Kind.GROUP, true, MessageInbox.Mention.NONE));
        assertEquals(MessageTriage.Relevance.NOISE, chatter.relevance());
    }

    @Test void aTaskBornFromAMessageCannotCorroborateItself() throws Exception {
        Path data = root.resolve("db2");
        Path project = Files.createDirectory(root.resolve("proj2"));
        var ctx = new TestContext(data, project);
        var facts = ctx.facts();
        String scope = ctx.scope();
        // 系统自己从群消息里长出来的任务：origin 以 message: 开头
        // （旧用例写进内核 Memory，现在写进插件看到的 Facts 端口，来源标记照样带着）。
        facts.seed("task/short/msg-qq-1", "回应 12-516肖玲: 12516齐了", "commitment-open", "message:qq");

        var triage = new MessageTriage(facts, scope);
        var similar = triage.assess(msg("12517齐了", MessageInbox.Kind.GROUP, false, MessageInbox.Mention.NONE));

        assertNotEquals(MessageTriage.Relevance.RELEVANT, similar.relevance(),
            "自己产出的任务不能当证据，否则同类群消息会互相印证、无限生成任务");
        assertTrue(similar.matchedMemory().isEmpty(), similar.matchedMemory().toString());
    }

    @Test void onlyMessagesThatAddressYouDeserveATask() {
        assertTrue(MessageWorkflow.worthATask(msg("在吗", MessageInbox.Kind.PRIVATE, false, MessageInbox.Mention.DIRECT)),
            "私聊要回");
        assertTrue(MessageWorkflow.worthATask(msg("@你 看下这个", MessageInbox.Kind.GROUP, false, MessageInbox.Mention.DIRECT)),
            "群里点你名要回");
        assertFalse(MessageWorkflow.worthATask(msg("12516齐了", MessageInbox.Kind.GROUP, false, MessageInbox.Mention.NONE)),
            "宿舍群报人数不是找你的，别进任务池");
        assertFalse(MessageWorkflow.worthATask(msg("通知：明天停电", MessageInbox.Kind.GROUP, false, MessageInbox.Mention.ALL)),
            "@全体成员也不是找你的");
    }
}
