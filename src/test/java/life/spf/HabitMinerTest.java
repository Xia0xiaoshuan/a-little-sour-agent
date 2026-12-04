package life.spf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 越用越会：重复的操作序列要被认出来，并且在合适的时候提议固化成工作流。
 *
 * <p>这些用例盯的是「别唠叨」和「别漏掉」两件事：第一次不提议（才见过一遍），
 * 第二次提；提过之后要再攒几次才提；单步操作永远不提；已经做过的工作流不再提。
 */
class HabitMinerTest {
    @TempDir Path root;

    private static final List<String> READ_THEN_TEST = List.of("list_dir", "read_file", "run_command");

    @Test void firstSightingDoesNotNagButTheSecondOneDoes() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("habit"))) {
            var miner = new HabitMiner(memory.store());

            assertTrue(miner.record("s", READ_THEN_TEST).isEmpty(), "只见过一次不该打扰");

            var second = miner.record("s", READ_THEN_TEST);
            assertTrue(second.isPresent(), "第二次就该提议了");
            assertEquals(2, second.get().hits());
            assertEquals("list_dir → read_file → run_command", second.get().readable());
        }
    }

    @Test void afterProposingItWaitsBeforeAskingAgain() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("reask"))) {
            var miner = new HabitMiner(memory.store());
            miner.record("s", READ_THEN_TEST);
            miner.record("s", READ_THEN_TEST);          // 第 2 次：提议
            assertTrue(miner.record("s", READ_THEN_TEST).isEmpty(), "刚提过不该再提");
            assertTrue(miner.record("s", READ_THEN_TEST).isEmpty(), "还是不该提");
            assertTrue(miner.record("s", READ_THEN_TEST).isPresent(), "攒够 3 次再提一次");
        }
    }

    @Test void singleStepWorkIsNeverAWorkflow() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("single"))) {
            var miner = new HabitMiner(memory.store());
            for (int i = 0; i < 10; i++) {
                assertTrue(miner.record("s", List.of("read_file")).isEmpty(), "单步操作不值得做成工作流");
            }
            assertTrue(miner.all("s").isEmpty(), "根本不该记下来");
        }
    }

    @Test void orderMatters() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("order"))) {
            var miner = new HabitMiner(memory.store());
            miner.record("s", List.of("read_file", "run_command"));
            miner.record("s", List.of("run_command", "read_file"));
            assertEquals(2, miner.all("s").size(), "顺序不同就是两套不同的做法");
        }
    }

    @Test void dismissedHabitsStayQuietUntilTheyGrowAgain() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("dismiss"))) {
            var miner = new HabitMiner(memory.store());
            miner.record("s", READ_THEN_TEST);
            var proposed = miner.record("s", READ_THEN_TEST).orElseThrow();
            miner.dismiss("s", proposed.signature());

            assertTrue(miner.pending("s").isEmpty(), "用户说过不用了，就别再列出来");
            assertTrue(miner.record("s", READ_THEN_TEST).isEmpty(), "刚说过不用，下一次不该马上又提");

            boolean askedAgain = false;
            for (int i = 0; i < 3; i++) askedAgain |= miner.record("s", READ_THEN_TEST).isPresent();
            assertTrue(askedAgain, "又攒了几次之后可以再提一次");
        }
    }

    @Test void habitsAreScopedPerProject() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("scoped"))) {
            var miner = new HabitMiner(memory.store());
            miner.record("a", READ_THEN_TEST);
            miner.record("a", READ_THEN_TEST);
            assertTrue(miner.pending("b").isEmpty(), "别的项目的习惯不该串到这儿");
        }
    }
}
