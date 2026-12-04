package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 待办、偏好、知识各占独立预算。
 *
 * <p>回归现场：这三样原来抢同一个 4000 字额度，而待办是较新的条目——用户库里二十多条
 * 「回应某某：某宿舍齐了」把项目知识挤出了提示词，于是「记忆」看起来毫无用处。
 * 这些用例钉住：待办再多，也不许把知识挤没。
 */
class MemoryBudgetTest {
    @TempDir Path root;

    @Test void manyTodosCannotCrowdOutProjectKnowledge() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("budget"))) {
            memory.append("scope", "note/entry", 0, "入口文件是 src/main.ts，构建用 mvn -o -B test",
                "README.md", "document");
            for (int i = 0; i < 40; i++) {
                memory.append("scope", "task/short/qq-" + i, 0,
                    "回应 12-" + i + " 同学：某宿舍齐了，记得回一句", "local user", "commitment-open");
            }

            var commitments = Memory.render(memory.commitments("scope"), 1_200, true);
            var knowledge = Memory.render(memory.knowledge("scope"), 4_000, false);

            assertTrue(commitments.contains("齐了"), "待办自己那一节能看到");
            assertFalse(commitments.contains("src/main.ts"), "待办区不该混进知识");
            assertTrue(knowledge.contains("src/main.ts"), "知识必须还在，不能被待办挤掉：" + knowledge);
            assertFalse(knowledge.contains("齐了"), "知识区不该混进待办");
            assertTrue(commitments.length() <= 1_200, "待办预算要守住：" + commitments.length());
        }
    }

    @Test void preferencesHaveTheirOwnSection() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("prefs"))) {
            memory.append("scope", "learned/1", 0, "回复要先给结论", "local user", LearningLoop.KIND);
            memory.append("scope", "task/short/x", 0, "交周报", "local user", "commitment-open");
            memory.append("scope", "note/y", 0, "构建命令是 mvn test", "README.md", "document");

            assertTrue(Memory.render(memory.knowledge("scope"), 4_000, false).contains("mvn test"));
            assertFalse(Memory.render(memory.knowledge("scope"), 4_000, false).contains("先给结论"),
                "偏好走「已学到的偏好」那一节，不重复")
            ;
            assertEquals(1, memory.commitments("scope").size());
        }
    }

    @Test void legacyTaskCheckpointsJoinTheTodoView() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("legacyview"))) {
            memory.append("scope", "task/short/old", 0, "open: 老格式任务", "local user", "task-checkpoint");
            var todos = memory.commitments("scope");
            assertEquals(1, todos.size(), "老条目也得算待办，否则升级之后它们就消失了");
            assertTrue(Memory.isTaskLike(todos.get(0).kind()));
        }
    }
}
