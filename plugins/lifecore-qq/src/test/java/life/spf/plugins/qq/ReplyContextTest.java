package life.spf.plugins.qq;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ReplyContextTest {
    @TempDir Path root;

    @Test void contextIsScopedToTheConversationAndCorroboratingTasksOnly() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        // 插件侧不再有 LifeTwinRuntime / Memory：会话历史、项目事实、人设措辞都从内核上下文端口取，
        // 作用域也由上下文给出（context.scope()），插件不自己拼一套记忆查询。
        var ctx = new TestContext(data, project);
        var facts = ctx.facts();
        String sessionA = "@qq/10001/private:55";
        String sessionB = "@qq/10001/private:66";

        // Two different conversations, each with its own turn.
        ctx.turn(sessionA, "user", "方案周五交吗").turn(sessionA, "assistant", "好的我周五交方案");
        ctx.turn(sessionB, "user", "周末去爬山吗").turn(sessionB, "assistant", "下周末有空");
        // A corroborating task and an unrelated one, plus a confirmed preference.
        facts.seed("task/plan", "active: 周五前交 tideline 方案", "task-checkpoint", "local user");
        facts.seed("task/other", "active: 修复登录 bug", "task-checkpoint", "local user");
        facts.seed("@pref/tone", "回复简洁、礼貌", "user-confirmed", "local user");

        var reply = new ReplyContext(ctx);
        var a = reply.assemble(sessionA, "方案进度怎么样了");

        // Conversation A's own turn is present; conversation B's content is NOT.
        assertTrue(a.text().contains("我周五交方案"), a.text());
        assertFalse(a.text().contains("爬山"), "other conversation leaked: " + a.text());
        assertFalse(a.text().contains("下周末有空"));

        // Corroborating task included; unrelated task excluded.
        assertTrue(a.text().contains("tideline 方案"));
        assertFalse(a.text().contains("登录 bug"));
        assertTrue(a.matchedTasks().contains("task/plan"));
        assertFalse(a.matchedTasks().contains("task/other"));

        // Confirmed preference included.
        assertTrue(a.text().contains("回复简洁"));
    }
}
