package life.spf.plugins.qq;

import java.nio.file.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class GroupMessageRouterTest {
    @TempDir Path root;

    private MessageInbox.Stored groupMsg(String body, boolean dnd, MessageInbox.Mention mention) {
        return new MessageInbox.Stored("qq", "m" + body.hashCode(), "群友", body, Instant.now(), "pending",
            MessageInbox.Kind.GROUP, dnd, mention);
    }

    @Test void routesReportReplyRemindAndIgnoreByTheThreeJudges() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        long dorm = 100200300L;
        // 插件侧不再有 LifeTwinRuntime：固定汇报直接绑定上下文给的作用域，记忆走 Facts 端口。
        var ctx = new TestContext(data, project);
        var facts = ctx.facts();
        String scope = ctx.scope();
        try (var reports = new StandingReport(data, scope)) {
            facts.seed("task/plan", "active: 周五前交 tideline 方案", "task-checkpoint", "local user");
            reports.configure("dorm-headcount", dorm, "人数|到齐", "501 寝室 4 人全到");

            var router = new GroupMessageRouter(reports, new MessageTriage(facts, scope));

            // 1) Standing report match → AUTO_REPORT.
            assertEquals(GroupMessageRouter.Action.AUTO_REPORT,
                router.route(dorm, groupMsg("各室长报一下今晚人数", true, MessageInbox.Mention.ALL)).action());

            // 2) Directly @-ed, low consequence, relevant → DRAFT_REPLY.
            assertEquals(GroupMessageRouter.Action.DRAFT_REPLY,
                router.route(dorm, groupMsg("@你 收到了吗", false, MessageInbox.Mention.DIRECT)).action());

            // 3) Directly @-ed but high consequence (invite) → REMIND (never auto-answer).
            assertEquals(GroupMessageRouter.Action.REMIND,
                router.route(dorm, groupMsg("@你 周末一起吃饭吗", false, MessageInbox.Mention.DIRECT)).action());

            // 4) Muted group, @everyone, corroborates a task → relevant but let user glance → REMIND or draft.
            var corroborate = router.route(dorm, groupMsg("各位把 tideline 方案发群里", true, MessageInbox.Mention.ALL));
            assertNotEquals(GroupMessageRouter.Action.IGNORE, corroborate.action());

            // 5) Muted group chatter, unrelated, @everyone → IGNORE.
            assertEquals(GroupMessageRouter.Action.IGNORE,
                router.route(999L, groupMsg("今晚食堂有活动", true, MessageInbox.Mention.ALL)).action());
        }
    }
}
