package life.spf;

import life.spf.model.ChatReply;
import life.spf.model.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 走真实的「保存作业」路径，确认安全课正文能存进去。
 *
 * <p>之前只测了 {@code Memory.checkText} 本身，没覆盖 Coursework 把作业序列化成 JSON
 * 之后再校验这一步，于是漏了转义形态导致的误判。
 */
class CourseworkSaveTest {
    private static final ChatModel QUIET = (model, messages, tools) -> ChatReply.of("ok");

    private static Coursework.Assignment assignment(String workId, String title, String instructions) {
        return new Coursework.Assignment("266698073", workId, "信息内容安全", title, "", instructions, false);
    }

    @Test void securityHomeworkTextWithSqlSamplesCanBeSaved(@TempDir Path root) throws Exception {
        Path project = java.nio.file.Files.createDirectories(root.resolve("project"));
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var coursework = new Coursework(runtime, project);

            String[] texts = {
                "SELECT * FROM users WHERE username = 'admin' AND password = '1' OR '1'='1'",
                "1' OR '1'='1",
                "tokenizer = Tokenizer(num_words=1000, oov_token=\"<OOV>\")",
                "token=\"<OOV>\")",
                "token=abcd",
                "model.compile(optimizer='adam', loss='binary_crossentropy')",
            };
            int index = 0;
            var failures = new java.util.ArrayList<String>();
            for (String text : texts) {
                index++;
                try {
                    var entry = coursework.save(assignment("w" + index, "安全作业" + index, text), 0);
                    assertEquals(text, entry.assignment().instructions(), "正文要原样保留：" + text);
                } catch (IllegalArgumentException refused) {
                    failures.add(text + "  ->  " + refused.getMessage());
                }
            }
            assertTrue(failures.isEmpty(), "这些正文不该被拦：\n" + String.join("\n", failures));
        }
    }

    @Test void aGenuineSecretIsRedactedInsteadOfBlockingTheSave(@TempDir Path root) throws Exception {
        Path project = java.nio.file.Files.createDirectories(root.resolve("project"));
        try (var runtime = new LifeTwinRuntime(root.resolve("db"))) {
            var coursework = new Coursework(runtime, project);
            // 契约改了：以前这里直接抛异常，导致整份作业存不进去；
            // 现在把口令值隐去之后照常保存，作业不会因为一句口令就写不了。
            coursework.save(assignment("w9", "存下来", "我的 password=hunter2 别忘了"), 0);
            String stored = coursework.list().toString();
            assertFalse(stored.contains("hunter2"), "口令值不该被存下来：" + stored);
        }
    }
}
