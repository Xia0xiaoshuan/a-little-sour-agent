package life.spf;

import java.nio.file.Path;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ConversationTest {
    @TempDir Path root;

    @Test void boundsLongHistoryAndKeepsOlderExcerptsScoped() throws Exception {
        String url = "jdbc:h2:file:" + root.resolve("compressed");
        String fingerprint;
        try (var db = new Memory(url)) {
            db.append("game", "entry", 0, "old evidence", "README.md", "document");
            fingerprint = ConversationService.prepare(db, "game", "session", "next", null).fingerprint();
            for (int i = 1; i <= 14; i++) {
                db.saveTurn("game", "session", fingerprint, "question-" + i + "?",
                    "answer-" + i + " " + "🙂".repeat(3_500) + "tail-" + i, "test-model");
            }
            db.saveTurn("game", "other", fingerprint, "different session", "answer");
            db.saveTurn("other", "session", fingerprint, "different project", "answer");
            db.saveTurn("game", "session", "superseded", "different fingerprint", "answer");
            db.saveTurn("game", "session", fingerprint, "expired question", "answer");
        }
        try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE conversation SET created=DATEADD('DAY',-8,CURRENT_TIMESTAMP) WHERE question='expired question'");
        }
        try (var db = new Memory(url)) {
            String history = db.previousTurns("game", "session", fingerprint);
            assertTrue(history.length() <= 6000);
            assertFalse(history.codePoints().anyMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE));
            assertTrue(history.startsWith("较早对话摘录\n"));
            assertFalse(history.contains("question-2?"));
            assertFalse(history.contains("tail-10"));
            int recent = history.indexOf("本会话近期对话\n");
            assertTrue(history.indexOf("question-3?") < history.indexOf("question-10?"));
            assertTrue(history.contains("LifeTwin: answer-10 "));
            assertTrue(history.indexOf("question-10?") < recent);
            for (int i = 11; i <= 14; i++) {
                assertTrue(history.indexOf("question-" + i + "?") > recent);
                assertTrue(history.contains("LifeTwin: answer-" + i + " "));
            }
            assertFalse(history.contains("different") || history.contains("expired question"));
            ConversationService.ask(db, "game", "session", "next", (context, question) -> {
                assertTrue(context.endsWith(history));
                return "next answer";
            });
            assertTrue(db.messages("game", "session").stream().anyMatch(message -> message.content().endsWith("tail-14")));
            db.append("game", "entry", 1, "new evidence", "user", "user-confirmed");
            String corrected = ConversationService.prepare(db, "game", "session", "next", null).context();
            assertTrue(corrected.contains("new evidence"));
            assertFalse(corrected.contains("较早对话摘录") || corrected.contains("question-14?"));
        }
    }

    @Test void restartCorrectionAndForget() throws Exception {
        String url = "jdbc:h2:file:" + root.resolve("state");
        try (var db = new Memory(url)) {
            db.append("@identity","style",0,"concise","user","user-confirmed");
            db.append("@profile","language",0,"Chinese","user","user-confirmed");
            db.append("game","task/review",0,"active: inspect entry","user","task-checkpoint");
            db.append("game","entry",0,"old.html","README.md:L5","document");
            ConversationService.ask(db,"game","session","where?",(e,q) -> {
                assertTrue(e.contains("concise") && e.contains("Chinese") && e.contains("active: inspect entry"));
                return "old.html";
            });
        }
        try (var db = new Memory(url)) {
            ConversationService.ask(db,"game","session","continue",(e,q) -> {
                assertTrue(e.contains("User: where?"));
                return "old evidence";
            });
            ConversationService.ask(db,"game","other","new session",(e,q) -> {
                assertFalse(e.contains("User: where?"));
                return "other";
            });
            db.append("game","entry",1,"new.html","user","user-confirmed");
            ConversationService.ask(db,"game","session","entry?",(e,q) -> {
                assertFalse(e.contains("old.html") || e.contains("old evidence"));
                assertTrue(e.contains("new.html"));
                return "new.html";
            });
            assertThrows(IllegalArgumentException.class, () -> ConversationService.ask(db,"game","session","password=sample",(e,q) -> fail()));
            db.forget("game","entry");
            assertTrue(db.history("game","entry").isEmpty());
            ConversationService.ask(db,"game","session","status?",(e,q) -> {
                assertFalse(e.contains("new.html"));
                assertTrue(e.contains("active: inspect entry"));
                return "active";
            });
        }
    }
}
