package life.spf;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 待办与记忆是同一套东西，而且智能体能自己写。
 *
 * <p>之前「任务」只活在界面里、「记忆」只有后台会写，智能体对两者都只能看不能改，
 * 于是「回头提醒你」永远只是一句话。这些用例盯住：记下来能出现在待办视图里、勾掉有状态、
 * 记住的事进知识视图而不混进待办。
 */
class MemoryToolsTest {
    @TempDir Path root;

    private ToolRegistry registry(Memory memory, String scope) {
        var registry = new ToolRegistry();
        new MemoryTools(memory, scope).registerInto(registry);
        return registry;
    }

    @Test void todoLandsInTheCommitmentViewWithAPlainTitle() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("todo"))) {
            var tools = registry(memory, "scope");

            String receipt = tools.find("memory_write").orElseThrow()
                .execute("{\"action\":\"todo\",\"text\":\"明天把验收清单跑一遍\",\"group\":\"long\"}");

            assertTrue(receipt.contains("已记为长期待办"), receipt);
            var commitments = memory.commitments("scope");
            assertEquals(1, commitments.size());
            assertEquals("明天把验收清单跑一遍", commitments.get(0).body(), "正文就是标题，不要再加 open: 前缀");
            assertEquals("commitment-open", commitments.get(0).kind());
            assertTrue(commitments.get(0).subject().startsWith("task/long/"), commitments.get(0).subject());
        }
    }

    @Test void doneClosesTheItemButKeepsItsHistory() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("done"))) {
            var tools = registry(memory, "scope");
            tools.find("memory_write").orElseThrow()
                .execute("{\"action\":\"todo\",\"text\":\"交周报\"}");
            String id = memory.commitments("scope").get(0).subject();

            String receipt = tools.find("memory_write").orElseThrow()
                .execute("{\"action\":\"done\",\"id\":\"" + id + "\"}");

            assertTrue(receipt.contains("已勾掉"), receipt);
            assertEquals("commitment-done", memory.commitments("scope").get(0).kind());
            assertEquals(2, memory.history("scope", id).size(), "历史版本要留着，能回溯是谁改的");
            assertTrue(tools.find("memory_list").orElseThrow().execute("{}").contains("已完成"));
        }
    }

    @Test void droppedItemsLeaveTheBoard() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("drop"))) {
            var tools = registry(memory, "scope");
            tools.find("memory_write").orElseThrow()
                .execute("{\"action\":\"todo\",\"text\":\"这件事不用做了\"}");
            String id = memory.commitments("scope").get(0).subject();

            tools.find("memory_write").orElseThrow()
                .execute("{\"action\":\"drop\",\"id\":\"" + id + "\"}");

            String board = tools.find("memory_list").orElseThrow().execute("{}");
            assertFalse(board.contains("这件事不用做了"), "丢掉的不该再出现在待办里：" + board);
        }
    }

    @Test void rememberGoesToKnowledgeNotToTodos() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("remember"))) {
            var tools = registry(memory, "scope");
            var write = tools.find("memory_write").orElseThrow();

            write.execute("{\"action\":\"remember\",\"text\":\"入口在 src/main.ts\",\"kind\":\"fact\"}");
            write.execute("{\"action\":\"remember\",\"text\":\"用户偏好先给结论再讲理由\",\"kind\":\"preference\"}");

            assertTrue(memory.commitments("scope").isEmpty(), "记住的内容不该变成待办");
            assertEquals(1, memory.knowledge("scope").size(), "事实进知识视图");
            assertEquals("document", memory.knowledge("scope").get(0).kind());
            // 偏好有独立小节（已学到的偏好），所以既不进待办也不进知识——它自己一条线。
            assertEquals(1, memory.current("scope").stream()
                .filter(f -> f.kind().equals(LearningLoop.KIND)).count());
        }
    }

    @Test void badUsageSaysWhatIsWrongInsteadOfThrowingJargon() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("errors"))) {
            var tools = registry(memory, "scope");
            var write = tools.find("memory_write").orElseThrow();

            var noText = assertThrows(IllegalArgumentException.class,
                () -> write.execute("{\"action\":\"todo\"}"));
            assertTrue(noText.getMessage().contains("需要 text"), noText.getMessage());

            var noId = assertThrows(IllegalArgumentException.class,
                () -> write.execute("{\"action\":\"done\"}"));
            assertTrue(noId.getMessage().contains("需要 id"), noId.getMessage());

            var unknown = assertThrows(IllegalArgumentException.class,
                () -> write.execute("{\"action\":\"done\",\"id\":\"task/short/nope\"}"));
            assertTrue(unknown.getMessage().contains("没有这个待办"), unknown.getMessage());
        }
    }

    @Test void legacyTaskRowsStillReadAsTodos() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("legacy"))) {
            // 老格式：kind=task-checkpoint，正文带 "open: " 前缀
            memory.append("scope", "task/short/legacy-1", 0, "open: 老格式的任务", "local user", "task-checkpoint");
            var tools = registry(memory, "scope");

            String board = tools.find("memory_list").orElseThrow().execute("{}");

            assertTrue(board.contains("老格式的任务"), board);
            assertFalse(board.contains("open:"), "前缀要在展示时剥掉：" + board);
            assertEquals("老格式的任务", MemoryTools.body("open: 老格式的任务"));
        }
    }
}
