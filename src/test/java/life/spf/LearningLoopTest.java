package life.spf;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LearningLoopTest {
    private Memory open(Path root) throws Exception {
        return new Memory("jdbc:h2:file:" + root.resolve("store"));
    }

    @Test void capturesExplicitPreferenceAndRecallsIt(@TempDir Path root) throws Exception {
        try (var memory = open(root)) {
            var loop = new LearningLoop(memory);
            String scope = "proj";
            var p = loop.observe(scope, "记住：回复要简短，先给结论", "workbench");
            assertNotNull(p);
            assertTrue(p.text().contains("简短"));
            assertEquals(1, p.count());
            String recalled = loop.recall(scope, 5);
            assertTrue(recalled.contains("简短"), recalled);
        }
    }

    @Test void reinforcesRepeatedPreferenceWithCount(@TempDir Path root) throws Exception {
        try (var memory = open(root)) {
            var loop = new LearningLoop(memory);
            String scope = "proj";
            loop.observe(scope, "我喜欢用中文回答", "workbench");
            loop.observe(scope, "我喜欢 用中文 回答。", "workbench"); // same after normalization
            var all = loop.all(scope);
            assertEquals(1, all.size(), "same preference must not duplicate");
            assertEquals(2, all.getFirst().count(), "repeat must reinforce the count");
        }
    }

    @Test void ignoresPlainChatWithNoSignal(@TempDir Path root) throws Exception {
        try (var memory = open(root)) {
            var loop = new LearningLoop(memory);
            assertNull(loop.observe("proj", "今天天气怎么样？", "workbench"));
            assertNull(loop.observe("proj", "帮我看看这段代码", "workbench"));
            assertTrue(loop.all("proj").isEmpty());
        }
    }

    @Test void capturesNegativePreference(@TempDir Path root) throws Exception {
        try (var memory = open(root)) {
            var loop = new LearningLoop(memory);
            var p = loop.observe("proj", "不要用markdown标题", "workbench");
            assertNotNull(p);
            assertTrue(p.text().startsWith("不要："), p.text());
        }
    }

    @Test void strongerPreferencesSortFirst(@TempDir Path root) throws Exception {
        try (var memory = open(root)) {
            var loop = new LearningLoop(memory);
            String scope = "proj";
            loop.observe(scope, "记住：第一条", "workbench");
            loop.observe(scope, "记住：第二条", "workbench");
            loop.observe(scope, "记住：第二条", "workbench"); // reinforce second
            var all = loop.all(scope);
            assertEquals("第二条", all.getFirst().text());
            assertEquals(2, all.getFirst().count());
        }
    }
}
