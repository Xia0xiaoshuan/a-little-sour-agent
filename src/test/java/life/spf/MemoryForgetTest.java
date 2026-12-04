package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P-01 回归：「忘掉一条人设」不得顺手清空整张对话表。
 *
 * <p>{@code lifetwin.ps1 persona forget <subject>} / {@code profile forget <subject>} 的 scope 是
 * {@code @identity} / {@code @profile}，而 {@link Memory#forget} 原来在 scope 以 {@code @} 开头时
 * 执行的是<b>不带 WHERE</b> 的 {@code DELETE FROM conversation}——一条命令清掉所有项目的全部对话，
 * 界面上却只显示「忘掉了一条人设」。这里是不可恢复的全量数据丢失，所以必须有测试守着。
 */
class MemoryForgetTest {
    @TempDir Path dir;

    @Test void forgettingAPersonaScopeKeepsEveryProjectsConversations() throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("memory");
        try (var db = new Memory(url)) {
            db.append("@identity", "name", 0, "我叫 SPF", "local user", "user-confirmed");
            db.append("@profile", "local", 0, "偏好简洁", "local user", "user-confirmed");
            db.saveTurn("project-a", "@workbench", "fp", "A 的问题", "A 的回答", "deepseek");
            db.saveTurn("project-a", "@workbench", "fp", "A 的第二个问题", "A 的第二个回答", "deepseek");
            db.saveTurn("project-b", "@workbench", "fp", "B 的问题", "B 的回答", "deepseek");

            // persona forget：只该删掉那条人设修订。
            db.forget("@identity", "name");

            assertTrue(db.history("@identity", "name").isEmpty(), "人设修订本身应当被删掉");
            assertFalse(db.history("@profile", "local").isEmpty(), "别的人设 scope 不该被牵连");

            // 用户在看自己项目里的对话，一行都不能少（每轮问答 = 1 条问 + 1 条答）。
            assertEquals(4, db.messages("project-a", "@workbench").size(),
                "A 自己的对话必须还在：" + db.messages("project-a", "@workbench"));
            assertEquals(2, db.messages("project-b", "@workbench").size(),
                "B 的对话更不该被别的项目的 forget 影响：" + db.messages("project-b", "@workbench"));
        }
    }

    @Test void forgettingAProjectScopeOnlyClearsThatProjectsConversation() throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("memory2");
        try (var db = new Memory(url)) {
            db.append("project-a", "entry", 0, "入口在 A", "README.md", "document");
            db.saveTurn("project-a", "@workbench", "fp", "A 的问题", "A 的回答", "deepseek");
            db.saveTurn("project-b", "@workbench", "fp", "B 的问题", "B 的回答", "deepseek");

            db.forget("project-a", "entry");

            assertTrue(db.history("project-a", "entry").isEmpty());
            assertTrue(db.messages("project-a", "@workbench").isEmpty(),
                "项目级的 forget 仍然要清掉这个项目自己的对话副本");
            assertEquals(2, db.messages("project-b", "@workbench").size(),
                "删 A 的对话不能碰到 B：" + db.messages("project-b", "@workbench"));
        }
    }
}
