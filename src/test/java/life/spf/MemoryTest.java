package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MemoryTest {
    @TempDir Path dir;

    @Test void correctionSurvivesRestartAndStaysInScope() throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("memory");
        Path parent = Files.createDirectory(dir.resolve("game"));
        Path child = Files.createDirectory(parent.resolve("harbor"));
        Files.writeString(parent.resolve("README.md"), "parent claim");
        Files.writeString(child.resolve("README.md"), "child claim");
        String id;
        String project;
        try (var db = new Memory(url)) {
            id = db.identity();
            project = db.projectScope(parent.toRealPath().toString());
            ProjectEvidence.capture(db, parent, "entry", 1);
            ProjectEvidence.capture(db, parent, "entry", 1);
            ProjectEvidence.capture(db, child, "entry", 1);
            assertEquals(1, db.history(project, "entry").size());
            db.append(project, "entry", 1, "correct entry", "user", "user-confirmed");
        }
        try (var db = new Memory(url)) {
            assertEquals(id, db.identity());
            String result = ConversationService.recall(db, project);
            assertTrue(result.contains("correct entry"));
            assertFalse(result.contains("parent claim"));
            assertFalse(result.contains("child claim"));
            assertTrue(ConversationService.recall(db, db.projectScope(child.toRealPath().toString())).contains("child claim"));
            assertEquals(2, db.history(project, "entry").size());
            assertThrows(IllegalStateException.class, () -> db.append(project,"entry",1,"stale","user","user-confirmed"));
            assertThrows(IllegalStateException.class, () -> ProjectEvidence.capture(db, parent, "entry", 1));
            assertTrue(db.context(project, 3).isEmpty());
            db.move(parent.toRealPath().toString(),"moved");
            assertEquals(project, db.projectScope("moved"));
            // 契约已经改成「隐去值并继续」：一次误判不该让整轮对话或整条记忆写不进去。
            db.append(project,"config",0,"token=sample-value","fixture","document");
            String stored = db.latest(project,"config").orElseThrow().body();
            assertFalse(stored.contains("sample-value"), "键值不该被原样存下来：" + stored);
            assertTrue(stored.contains("[已隐去]"), stored);
        }
    }

    /**
     * P-06 回归：写对话的路径必须「隐去而不是拒绝」。
     *
     * <p>用户问一句「token=abcdefg 是什么意思」，模型已经答完了，写库时才命中凭据正则：
     * 以前这里调 {@code checkText} 直接抛，整轮回答丢在最后一步，用户看到 400 和一行红字。
     * 现在和智能体路径（{@code appendAgentMessages}）一样走 {@code redact}。
     */
    @Test void saveTurnRedactsCredentialShapedTextInsteadOfRejectingTheTurn() throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("turns");
        try (var db = new Memory(url)) {
            assertDoesNotThrow(() -> db.saveTurn("project-a", "@workbench", "fp",
                "token=abcdefg 是什么意思", "这看起来像一个密钥", "deepseek"));

            var stored = db.messages("project-a", "@workbench");
            assertEquals(2, stored.size(), "整轮对话必须都落库：" + stored);
            String question = stored.get(0).content();
            assertTrue(question.contains("token="), "键名要留下：" + question);
            assertTrue(question.contains("[已隐去]"), "值要被隐去：" + question);
            assertFalse(question.contains("abcdefg"), "原值不该被存下来：" + question);
        }
    }
}
